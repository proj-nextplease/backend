package com.nextplease.backend.service;

import com.nextplease.backend.controller.AdminDashboardController;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/**
 * Chụp số liệu ứng viên mỗi ngày vào admin_daily_metrics, để admin xem lại được
 * những ngày đã qua (V80__admin_daily_metrics.sql).
 *
 * Định nghĩa khớp các thẻ ở tab "Quản lý người dùng":
 * - ứng viên: còn tồn tại, có vai trò candidate_*;
 * - hoàn tất hồ sơ: profiles.onboarding_completed;
 * - đã xuất portfolio: export_count > 0 và có last_exported_at (ProfileService.isExported);
 * - hoạt động 7 ngày: last_active_date trong 7 ngày gần nhất, kể cả hôm nay.
 */
@Service
public class AdminMetricsSnapshotService {

    private static final Logger log = LoggerFactory.getLogger(AdminMetricsSnapshotService.class);
    private static final String VN_TODAY = "(now() at time zone 'Asia/Ho_Chi_Minh')::date";
    private static final String IS_CANDIDATE =
            "exists (select 1 from user_roles ur where ur.user_id = u.id and ur.role_code like 'candidate%')";

    private final NamedParameterJdbcTemplate jdbc;
    private volatile Boolean authSchemaReadable;

    public AdminMetricsSnapshotService(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Khi khởi động: chụp ngay hôm nay rồi điền bù ước tính cho những ngày trước đó. */
    @EventListener(ApplicationReadyEvent.class)
    public void onStartup() {
        captureToday();
        backfillEstimates();
    }

    /**
     * Mỗi giờ (phút 55) ghi đè dòng của hôm nay. Lần chạy 23:55 là số chốt của ngày;
     * chạy mỗi giờ để một lần deploy hay sự cố giữa ngày không làm mất cả ngày.
     */
    @Scheduled(cron = "0 55 * * * *", zone = "Asia/Ho_Chi_Minh")
    public void captureToday() {
        try {
            jdbc.update("""
                    insert into admin_daily_metrics
                        (metric_date, candidates, onboarded, exported, active_7d, is_estimate, captured_at)
                    select %1$s,
                           count(*),
                           count(*) filter (where p.onboarding_completed is true),
                           count(*) filter (where coalesce(p.export_count, 0) > 0 and p.last_exported_at is not null),
                           count(*) filter (where p.last_active_date >= %1$s - 6),
                           false,
                           now()
                    from app_users u
                    left join profiles p on p.user_id = u.id
                    where %2$s and %3$s
                    on conflict (metric_date) do update set
                        candidates  = excluded.candidates,
                        onboarded   = excluded.onboarded,
                        exported    = excluded.exported,
                        active_7d   = excluded.active_7d,
                        is_estimate = false,
                        captured_at = excluded.captured_at
                    """.formatted(VN_TODAY, IS_CANDIDATE, liveUser()), Map.of());
        } catch (Exception e) {
            log.error("Không chụp được số liệu ứng viên hôm nay: {}", e.getMessage(), e);
        }
    }

    /**
     * Điền những ngày trước lần chụp thật đầu tiên, đánh dấu is_estimate.
     * Chỉ dựng lại được hai chỉ số:
     * - ứng viên: tài khoản còn tồn tại tạo trước hoặc trong ngày đó (người đã xoá sau
     *   này không còn đếm được);
     * - đã xuất portfolio: SỐ TỐI THIỂU, theo first_exported_at, nếu không có thì
     *   last_exported_at (lần xuất gần nhất, có thể muộn hơn lần đầu).
     * Hoàn tất hồ sơ và hoạt động 7 ngày không có dấu thời gian cũ nên để null.
     * Không ghi đè ngày đã có dòng, nên chạy lại nhiều lần vẫn an toàn.
     */
    void backfillEstimates() {
        try {
            int rows = jdbc.update("""
                    with cand as (
                        select (u.created_at at time zone 'Asia/Ho_Chi_Minh')::date as created_d,
                               (coalesce(p.first_exported_at, p.last_exported_at)
                                    at time zone 'Asia/Ho_Chi_Minh')::date as exported_d,
                               coalesce(p.export_count, 0) > 0 and p.last_exported_at is not null as exported
                        from app_users u
                        left join profiles p on p.user_id = u.id
                        where %1$s and %2$s
                    ),
                    first_real as (
                        select min(metric_date) as d from admin_daily_metrics where not is_estimate
                    ),
                    days as (
                        select generate_series(
                                   (select min(created_d) from cand),
                                   (select d from first_real) - 1,
                                   interval '1 day')::date as d
                    )
                    insert into admin_daily_metrics (metric_date, candidates, exported, is_estimate)
                    select days.d,
                           count(*) filter (where cand.created_d <= days.d),
                           count(*) filter (where cand.exported and cand.exported_d <= days.d),
                           true
                    from days cross join cand
                    group by days.d
                    on conflict (metric_date) do nothing
                    """.formatted(IS_CANDIDATE, liveUser()), Map.of());
            if (rows > 0) log.info("Đã điền ước tính lịch sử chỉ số ứng viên cho {} ngày", rows);
        } catch (Exception e) {
            log.error("Không điền được lịch sử chỉ số ứng viên: {}", e.getMessage(), e);
        }
    }

    /** Toàn bộ lịch sử, cũ đến mới. Mỗi ngày một dòng nên dữ liệu nhỏ. */
    public List<Map<String, Object>> history() {
        return jdbc.queryForList("""
                select to_char(metric_date, 'YYYY-MM-DD') as "date",
                       candidates,
                       onboarded,
                       exported,
                       active_7d   as "active7d",
                       is_estimate as "isEstimate",
                       captured_at as "capturedAt"
                from admin_daily_metrics
                order by metric_date
                """, Map.of());
    }

    /* Cùng điều kiện "tài khoản còn tồn tại" với AdminDashboardController.liveUser(). */
    private String liveUser() {
        return canReadAuthSchema()
                ? AdminDashboardController.LIVE_USER + " and " + AdminDashboardController.AUTH_EXISTS
                : AdminDashboardController.LIVE_USER;
    }

    private boolean canReadAuthSchema() {
        Boolean cached = authSchemaReadable;
        if (cached != null) return cached;
        boolean ok;
        try {
            ok = Boolean.TRUE.equals(jdbc.queryForObject(
                    "select to_regclass('auth.users') is not null", Map.of(), Boolean.class))
                 && jdbc.queryForObject("select count(*) from auth.users", Map.of(), Long.class) != null;
        } catch (Exception e) {
            ok = false;
        }
        authSchemaReadable = ok;
        return ok;
    }
}
