package com.nextplease.backend.controller;

import com.nextplease.backend.dto.response.ApiResponse;
import com.nextplease.backend.dto.response.MeResponse;
import com.nextplease.backend.exception.AppException;
import com.nextplease.backend.service.CurrentUserService;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import java.util.UUID;


/**
 * Controller providing comprehensive system stats, user listings, postings,
 * and system logs for users with the 'admin' role.
 */
@RestController
@RequestMapping("/api/v1/admin/dashboard")
public class AdminDashboardController {

    private static final Logger log = LoggerFactory.getLogger(AdminDashboardController.class);

    private final CurrentUserService currentUserService;
    private final NamedParameterJdbcTemplate jdbcTemplate;
    private final com.nextplease.backend.service.CredentialService credentialService;
    private final com.nextplease.backend.service.SupabaseAdminService supabaseAdminService;
    private final com.nextplease.backend.service.NotificationService notificationService;
    private final com.nextplease.backend.service.AdminFinanceService adminFinanceService;
    private final com.nextplease.backend.service.AnalyticsService analyticsService;
    private final com.nextplease.backend.service.AdminSystemService adminSystemService;
    private final com.nextplease.backend.service.AdminMetricsSnapshotService adminMetricsSnapshotService;

    public AdminDashboardController(
            CurrentUserService currentUserService,
            NamedParameterJdbcTemplate jdbcTemplate,
            com.nextplease.backend.service.CredentialService credentialService,
            com.nextplease.backend.service.SupabaseAdminService supabaseAdminService,
            com.nextplease.backend.service.NotificationService notificationService,
            com.nextplease.backend.service.AdminFinanceService adminFinanceService,
            com.nextplease.backend.service.AnalyticsService analyticsService,
            com.nextplease.backend.service.AdminSystemService adminSystemService,
            com.nextplease.backend.service.AdminMetricsSnapshotService adminMetricsSnapshotService
    ) {
        this.currentUserService = currentUserService;
        this.jdbcTemplate = jdbcTemplate;
        this.credentialService = credentialService;
        this.supabaseAdminService = supabaseAdminService;
        this.notificationService = notificationService;
        this.adminFinanceService = adminFinanceService;
        this.analyticsService = analyticsService;
        this.adminSystemService = adminSystemService;
        this.adminMetricsSnapshotService = adminMetricsSnapshotService;
    }

    /** Notify the post owner about an admin moderation decision (fail-soft). */
    private void notifyPostOwner(String table, java.util.UUID postId, boolean approved, String reason) {
        try {
            Map<String, Object> row = jdbcTemplate.queryForMap(
                    "select created_by, title from " + table + " where id = :id", Map.of("id", postId));
            Object owner = row.get("created_by");
            if (!(owner instanceof java.util.UUID ownerId)) return;
            String title = (String) row.get("title");
            boolean isQuest = "quests".equals(table);
            String label = isQuest ? "Quest" : "Tin tuyển dụng";
            notificationService.notify(ownerId, "POST_MODERATION",
                    approved ? label + " đã được duyệt ✅" : label + " bị từ chối",
                    "\"" + title + "\" " + (approved ? "đã được duyệt và hiển thị công khai."
                            : "đã bị từ chối." + (reason != null && !reason.isBlank() ? " Lý do: " + reason : "")),
                    "/businesses/dashboard", true);
        } catch (Exception e) {
            log.warn("Failed to notify post owner for {} {}: {}", table, postId, e.getMessage());
        }
    }

    /**
     * Verifies that the currently authenticated user has the 'admin' role in the DB.
     * Throws 403 Forbidden if not authorized.
     */
    private MeResponse requireAdmin() {
        return currentUserService.requireAdmin();
    }

    /**
     * GET /api/v1/admin/dashboard/stats
     * Returns overall system statistics counters.
     */
    /* Điều kiện "tài khoản còn tồn tại", dùng chung cho mọi truy vấn trong
       trang admin. Bí danh bảng phải là `u`.

       Có BA kiểu tài khoản đã biến mất mà vẫn để lại dòng trong app_users:
         1. xoá mềm qua admin  → status='DELETED', deleted_at có giá trị;
         2. bị khoá vĩnh viễn  → không tính là xoá, vẫn phải hiện;
         3. xoá thẳng bên Supabase Auth → dòng app_users KHÔNG hề bị đụng tới.

       Kiểu 3 chỉ phát hiện được bằng cách đọc chéo sang schema `auth` của
       Supabase. Người đó không còn đăng nhập được nữa, nên để họ nằm trong
       danh sách và trong các con số thống kê là sai — admin sẽ đếm nhầm. */
    public static final String LIVE_USER = "u.status <> 'DELETED' and u.deleted_at is null";

    /* supabase_user_id NULL = tài khoản seed bằng script, chưa từng gắn Auth.
       Không phải mồ côi, nên vẫn tính là còn tồn tại. */
    /**
     * Vế WHERE loại tài khoản CHỈ dùng cho tổ chức test (làm chủ một tổ chức is_test và
     * không có vai trò ứng viên). Dùng alias u cho app_users. Những tài khoản này vẫn đăng
     * nhập được để demo, nhưng không hiện trong danh sách, biểu đồ và nhật ký của admin.
     */
    public static final String NOT_TEST_ORG_ONLY =
            "not (exists (select 1 from companies tc where tc.owner_user_id = u.id and tc.is_test)"
            + " and not exists (select 1 from user_roles tr where tr.user_id = u.id and tr.role_code like 'candidate%'))";

    public static final String AUTH_EXISTS =
            "(u.supabase_user_id is null"
            + " or exists (select 1 from auth.users a where a.id = u.supabase_user_id))";

    /* Vai DB mặc định ở đây là `postgres` nên đọc được schema `auth`. Nhưng môi
       trường khác có thể dùng vai hẹp hơn, hoặc chạy Postgres thường không có
       schema đó — cả hai đều không được làm sập trang admin. Dò một lần rồi
       nhớ kết quả: nếu không đọc được thì bỏ qua vế kiểm tra Auth, danh sách
       quay về hành vi cũ chứ không lỗi. */
    private volatile Boolean authSchemaReadable;

    private boolean canReadAuthSchema() {
        Boolean cached = authSchemaReadable;
        if (cached != null) return cached;
        boolean ok;
        try {
            ok = Boolean.TRUE.equals(jdbcTemplate.queryForObject(
                    "select to_regclass('auth.users') is not null", Map.of(), Boolean.class))
                 && jdbcTemplate.queryForObject(
                    "select count(*) from auth.users", Map.of(), Long.class) != null;
        } catch (Exception e) {
            log.warn("Không đọc được auth.users, bỏ qua bước loại tài khoản mồ côi: {}", e.getMessage());
            ok = false;
        }
        authSchemaReadable = ok;
        return ok;
    }

    /* Danh sách người dùng KHÔNG dùng liveUser(): tài khoản xoá mềm vẫn phải
       liệt kê được (admin có nút bật/tắt xem chúng). Chỉ loại tài khoản mồ côi,
       vì với chúng thì không còn gì để admin thao tác. */
    private String authExistsClause() {
        return canReadAuthSchema() ? AUTH_EXISTS : "(true)";
    }

    /** Vế WHERE loại mọi tài khoản đã xoá, kể cả xoá thẳng bên Supabase Auth. */
    private String liveUser() {
        return canReadAuthSchema() ? LIVE_USER + " and " + AUTH_EXISTS : LIVE_USER;
    }

    /** GET /api/v1/admin/dashboard/metrics-history — số liệu ứng viên theo từng ngày (AdminMetricsSnapshotService). */
    @GetMapping("/metrics-history")
    public ApiResponse<List<Map<String, Object>>> getMetricsHistory() {
        requireAdmin();
        return ApiResponse.success(adminMetricsSnapshotService.history());
    }

    @GetMapping("/stats")
    public ApiResponse<Map<String, Object>> getStats() {
        requireAdmin();

        /* count(DISTINCT user_id), không phải count(*).
           user_roles có khoá chính (user_id, role_code) nên một người giữ cả
           candidate_free lẫn candidate_premium sẽ thành HAI dòng và bị đếm hai
           lần. Hiện premium theo dõi bằng app_users.premium_until nên chưa xảy
           ra, nhưng đếm số dòng vai trò rồi gọi nó là "số ứng viên" thì sai
           đơn vị ngay từ đầu.
           Và phải join app_users để loại tài khoản đã xoá: nút "Xoá tài khoản"
           của admin là XOÁ MỀM (status='DELETED'), nó KHÔNG gỡ vai trò — nên
           người đã xoá vẫn nằm nguyên trong user_roles. */
        Integer totalCandidates = jdbcTemplate.queryForObject(
                "select count(distinct ur.user_id) from user_roles ur "
                        + "join app_users u on u.id = ur.user_id "
                        + "where ur.role_code in ('candidate_free', 'candidate_premium') "
                        + "  and " + liveUser(),
                Map.of(),
                Integer.class
        );

        Integer totalCompanies = jdbcTemplate.queryForObject(
                "select count(*) from companies where company_type = 'SME' and verification_status = 'APPROVED' and deleted_at is null and is_test = false",
                Map.of(),
                Integer.class
        );

        Integer totalClubs = jdbcTemplate.queryForObject(
                "select count(*) from companies where company_type = 'CLUB' and verification_status = 'APPROVED' and deleted_at is null and is_test = false",
                Map.of(),
                Integer.class
        );

        // Đếm ĐÚNG bằng định nghĩa của hàng chờ duyệt thật (xem AdminB2bService.getPendingRegistrations):
        // chỉ tính công ty PENDING đã thực sự nộp hồ sơ và có chủ sở hữu, bỏ qua các bản ghi rỗng/nháp.
        Integer totalPendingB2b = jdbcTemplate.queryForObject(
                "select count(*) from companies c " +
                "join app_users u on c.owner_user_id = u.id " +
                "where c.verification_status = 'PENDING' and c.deleted_at is null and c.is_test = false " +
                "  and (c.tax_code is not null or c.document_url is not null or c.representative_name is not null)",
                Map.of(),
                Integer.class
        );

        Integer totalJobs = jdbcTemplate.queryForObject(
                "select count(*) from jobs where deleted_at is null and company_id not in (select id from companies where is_test)",
                Map.of(),
                Integer.class
        );

        Integer totalQuests = jdbcTemplate.queryForObject(
                "select count(*) from quests where deleted_at is null and company_id not in (select id from companies where is_test)",
                Map.of(),
                Integer.class
        );

        Integer totalLogs = jdbcTemplate.queryForObject(
                "select count(*) from audit_logs",
                Map.of(),
                Integer.class
        );

        Map<String, Object> stats = new HashMap<>();
        stats.put("totalCandidates", totalCandidates != null ? totalCandidates : 0);
        stats.put("totalCompanies", totalCompanies != null ? totalCompanies : 0);
        stats.put("totalClubs", totalClubs != null ? totalClubs : 0);
        stats.put("totalPendingB2b", totalPendingB2b != null ? totalPendingB2b : 0);
        stats.put("totalJobs", totalJobs != null ? totalJobs : 0);
        stats.put("totalQuests", totalQuests != null ? totalQuests : 0);
        stats.put("totalLogs", totalLogs != null ? totalLogs : 0);

        // Breakdown: tin tuyển dụng theo trạng thái
        Map<String, Integer> jobsByStatus = new java.util.LinkedHashMap<>();
        for (Map<String, Object> r : jdbcTemplate.queryForList(
                "select status, count(*) as c from jobs where deleted_at is null and company_id not in (select id from companies where is_test) group by status", Map.of())) {
            jobsByStatus.put((String) r.get("status"), ((Number) r.get("c")).intValue());
        }
        stats.put("jobsByStatus", jobsByStatus);

        // Breakdown: quest theo trạng thái
        Map<String, Integer> questsByStatus = new java.util.LinkedHashMap<>();
        for (Map<String, Object> r : jdbcTemplate.queryForList(
                "select status, count(*) as c from quests where deleted_at is null and company_id not in (select id from companies where is_test) group by status", Map.of())) {
            questsByStatus.put((String) r.get("status"), ((Number) r.get("c")).intValue());
        }
        stats.put("questsByStatus", questsByStatus);

        // Xu hướng: người dùng mới 7 ngày gần nhất (theo giờ VN)
        Map<String, Integer> signupMap = new java.util.HashMap<>();
        for (Map<String, Object> r : jdbcTemplate.queryForList(
                "select to_char(u.created_at at time zone 'Asia/Ho_Chi_Minh','YYYY-MM-DD') as d, count(*) as c " +
                "from app_users u where u.created_at >= now() - interval '7 days' and " + liveUser()
                + " group by d", Map.of())) {
            signupMap.put((String) r.get("d"), ((Number) r.get("c")).intValue());
        }
        java.util.List<Map<String, Object>> signupsLast7Days = new java.util.ArrayList<>();
        java.time.LocalDate today = java.time.LocalDate.now(java.time.ZoneId.of("Asia/Ho_Chi_Minh"));
        for (int i = 6; i >= 0; i--) {
            String key = today.minusDays(i).toString();
            Map<String, Object> m = new java.util.LinkedHashMap<>();
            m.put("date", key);
            m.put("count", signupMap.getOrDefault(key, 0));
            signupsLast7Days.add(m);
        }
        stats.put("signupsLast7Days", signupsLast7Days);

        // So sánh: người dùng mới 7 ngày trước đó (để tính % tăng trưởng)
        Integer signupsPrevious7Days = jdbcTemplate.queryForObject(
                "select count(*) from app_users u " +
                "where u.created_at >= now() - interval '14 days' and u.created_at < now() - interval '7 days' " +
                "  and " + liveUser(),
                Map.of(),
                Integer.class
        );
        stats.put("signupsPrevious7Days", signupsPrevious7Days != null ? signupsPrevious7Days : 0);

        // Tăng trưởng theo kỳ: số bản ghi MỚI trong 7 ngày gần nhất so với 7 ngày liền trước.
        // FE dùng cặp {last7, prev7} này để hiển thị mũi tên +/-% trên từng thẻ KPI.
        Map<String, Object> deltas = new java.util.LinkedHashMap<>();
        /* Mỗi mũi tên % phải đo ĐÚNG tập mà con số bên cạnh nó đang đếm.
           Trước đây thẻ SME đếm company_type='SME' AND verification_status='APPROVED'
           còn phần trăm của nó lại tính company_type='SME' không lọc APPROVED —
           mũi tên nhảy trong khi con số đứng yên. */
        deltas.put("candidates", growthWindow(
                "app_users u join user_roles ur on ur.user_id = u.id " +
                "where ur.role_code in ('candidate_free','candidate_premium') and " + liveUser(),
                "u.created_at", true));
        deltas.put("companies", growthWindow(
                "companies where company_type = 'SME' and verification_status = 'APPROVED' and deleted_at is null and is_test = false", "created_at", false));
        deltas.put("clubs", growthWindow(
                "companies where company_type = 'CLUB' and verification_status = 'APPROVED' and deleted_at is null and is_test = false", "created_at", false));
        deltas.put("jobs", growthWindow(
                "jobs where deleted_at is null and company_id not in (select id from companies where is_test)", "created_at", false));
        deltas.put("quests", growthWindow(
                "quests where deleted_at is null and company_id not in (select id from companies where is_test)", "created_at", false));
        stats.put("deltas", deltas);

        // Minh chứng kinh nghiệm theo trạng thái duyệt (thay khối "Nội dung hệ thống"
        // khi chưa có tin đăng thật nào).
        Map<String, Integer> evidence = new java.util.LinkedHashMap<>();
        for (Map<String, Object> r : jdbcTemplate.queryForList(
                "select verification_status as s, count(*) as c from experiences where deleted_at is null group by 1",
                Map.of())) {
            evidence.put(String.valueOf(r.get("s")), ((Number) r.get("c")).intValue());
        }
        stats.put("evidenceByStatus", evidence);

        return ApiResponse.success(stats);
    }

    /**
     * Đếm số bản ghi mới trong 7 ngày gần nhất và 7 ngày liền trước đó cho một
     * bảng/điều kiện bất kỳ, trả về {@code {last7, prev7}} để FE tính % tăng trưởng.
     *
     * @param fromWhere phần "table [join...] where <điều kiện>" (không gồm ràng buộc thời gian)
     * @param tsColumn  cột thời gian dùng để so sánh (vd "created_at" hoặc "u.created_at")
     * @param distinctUser đếm distinct u.id (dùng khi join làm nhân bản dòng), ngược lại count(*)
     */
    private Map<String, Integer> growthWindow(String fromWhere, String tsColumn, boolean distinctUser) {
        String countExpr = distinctUser ? "count(distinct u.id)" : "count(*)";
        Integer last7 = jdbcTemplate.queryForObject(
                "select " + countExpr + " from " + fromWhere +
                        " and " + tsColumn + " >= now() - interval '7 days'",
                Map.of(), Integer.class);
        Integer prev7 = jdbcTemplate.queryForObject(
                "select " + countExpr + " from " + fromWhere +
                        " and " + tsColumn + " >= now() - interval '14 days'" +
                        " and " + tsColumn + " < now() - interval '7 days'",
                Map.of(), Integer.class);
        Map<String, Integer> m = new java.util.LinkedHashMap<>();
        m.put("last7", last7 != null ? last7 : 0);
        m.put("prev7", prev7 != null ? prev7 : 0);
        return m;
    }

    /**
     * GET /api/v1/admin/dashboard/health
     * Trạng thái vận hành thời gian thực cho dashboard: kết nối DB, phiên bản
     * migration Flyway hiện tại, và thời gian hoạt động của tiến trình.
     */
    @GetMapping("/health")
    public ApiResponse<Map<String, Object>> getHealth() {
        requireAdmin();

        Map<String, Object> health = new java.util.LinkedHashMap<>();

        boolean dbUp;
        try {
            Integer ping = jdbcTemplate.queryForObject("select 1", Map.of(), Integer.class);
            dbUp = ping != null && ping == 1;
        } catch (Exception e) {
            dbUp = false;
            log.warn("DB health ping failed: {}", e.getMessage());
        }
        health.put("dbUp", dbUp);

        String migrationVersion = null;
        boolean migrationsOk = false;
        try {
            Map<String, Object> mig = jdbcTemplate.queryForMap(
                    "select version, success from flyway_schema_history " +
                    "where version is not null order by installed_rank desc limit 1", Map.of());
            migrationVersion = String.valueOf(mig.get("version"));
            Object ok = mig.get("success");
            migrationsOk = Boolean.TRUE.equals(ok) || "t".equals(String.valueOf(ok)) || "true".equalsIgnoreCase(String.valueOf(ok));
        } catch (Exception e) {
            log.warn("Flyway health lookup failed: {}", e.getMessage());
        }
        health.put("migrationVersion", migrationVersion);
        health.put("migrationsOk", migrationsOk);

        long uptimeMs = java.lang.management.ManagementFactory.getRuntimeMXBean().getUptime();
        health.put("uptimeSeconds", uptimeMs / 1000);

        return ApiResponse.success(health);
    }

    /** GET /api/v1/admin/dashboard/signups?from=YYYY-MM-DD&to=YYYY-MM-DD — mặc định 30 ngày gần nhất. */
    @GetMapping("/signups")
    public ApiResponse<Map<String, Object>> getSignups(
            @RequestParam(required = false) String from,
            @RequestParam(required = false) String to) {
        requireAdmin();
        return ApiResponse.success(adminSystemService.getSignups(from, to));
    }

    /** GET /api/v1/admin/dashboard/system — số liệu cho tab Vận hành kỹ thuật. */
    @GetMapping("/system")
    public ApiResponse<Map<String, Object>> getSystemStatus() {
        requireAdmin();
        return ApiResponse.success(adminSystemService.getSystemStatus());
    }

    /**
     * GET /api/v1/admin/dashboard/users
     * Returns a list of all registered users with their roles.
     */
    @GetMapping("/users")
    public ApiResponse<List<Map<String, Object>>> getUsers() {
        MeResponse currentAdmin = requireAdmin();

        /* KHÔNG join thẳng sang user_roles và companies rồi group by.
           Cách đó tạo tích Descartes: một người sở hữu N tổ chức sẽ nhân số
           dòng vai trò lên N lần, và vì group by có cả c.verification_status
           với c.company_type nên chính người đó còn bị TÁCH THÀNH NHIỀU DÒNG
           khi các tổ chức của họ khác trạng thái.
           Quan sát được trên dữ liệu thật: admin1@nextplease.vn hiện hai lần,
           một dòng roles = "admin", dòng kia = "admin, admin, admin, admin,
           admin" — năm lần cùng một vai trò, đúng bằng số tổ chức trong nhóm.
           Dùng truy vấn con: mỗi app_users cho đúng một dòng, dù sở hữu bao
           nhiêu tổ chức. */
        List<Map<String, Object>> users = jdbcTemplate.queryForList("""
                select u.id,
                       u.email,
                       u.display_name as "displayName",
                       u.status as "userStatus",
                       u.created_at as "createdAt",
                       u.auth_provider as "authProvider",
                       u.student_email_verified as "studentEmailVerified",
                       u.premium_until as "premiumUntil",
                       u.last_login_at as "lastLoginAt",
                       u.deleted_at as "deletedAt",
                       coalesce((
                           select string_agg(distinct ur.role_code, ', ')
                           from user_roles ur where ur.user_id = u.id
                       ), 'none') as "roles",
                       (select count(*) from companies c where c.owner_user_id = u.id) as "companyCount",
                       -- Tổ chức mới nhất làm đại diện; companyCount cho biết còn tổ chức khác.
                       (select c.verification_status from companies c
                        where c.owner_user_id = u.id
                        order by c.created_at desc nulls last limit 1) as "companyStatus",
                       (select c.company_type from companies c
                        where c.owner_user_id = u.id
                        order by c.created_at desc nulls last limit 1) as "companyType",
                       -- profiles.user_id là unique nên mỗi người tối đa một dòng.
                       coalesce((select p.onboarding_completed from profiles p
                                 where p.user_id = u.id), false) as "onboardingCompleted",
                       -- Cùng quy tắc với ProfileService.isExported.
                       coalesce((select coalesce(p.export_count, 0) > 0 and p.last_exported_at is not null
                                 from profiles p where p.user_id = u.id), false) as "portfolioExported",
                       -- Ngày ứng viên mở dashboard gần nhất (GamificationService.ping); 'YYYY-MM-DD' theo giờ VN.
                       -- app_users.last_login_at không được ghi ở đâu nên không dùng.
                       (select to_char(p.last_active_date, 'YYYY-MM-DD') from profiles p
                         where p.user_id = u.id) as "lastActiveDate"
                from app_users u
                where """ + authExistsClause() + " and " + NOT_TEST_ORG_ONLY + """
                /* Tài khoản đã xoá xuống cuối. KHÔNG loại hẳn: admin vẫn cần
                   tra được ai đã bị xoá và lúc nào. Việc giấu chúng khỏi danh
                   sách mặc định do FE lo, bằng deletedAt/userStatus. */
                order by (u.status = 'DELETED' or u.deleted_at is not null), u.created_at desc
                """, Map.of());

        try {
            jdbcTemplate.update("""
                    insert into audit_logs (actor_user_id, action, entity_type, metadata)
                    values (
                        :adminUserId,
                        'admin.users_list.viewed',
                        'app_user',
                        jsonb_build_object('records_returned', :count)
                    )
                    """, Map.of(
                    "adminUserId", currentAdmin.appUserId(),
                    "count", users.size()
            ));
        } catch (Exception e) {
            log.warn("Failed to write users list view audit log: {}", e.getMessage());
        }

        return ApiResponse.success(users);
    }

    /**
     * GET /api/v1/admin/dashboard/jobs
     * Returns all jobs and quests combined.
     */
    @GetMapping("/jobs")
    public ApiResponse<List<Map<String, Object>>> getJobs() {
        MeResponse admin = requireAdmin();

        List<Map<String, Object>> jobs = jdbcTemplate.queryForList("""
                select j.id,
                       j.title,
                       j.job_type as "jobType",
                       j.status,
                       j.content_flag as "contentFlag",
                       j.created_at as "createdAt",
                       c.name as "companyName",
                       c.company_type as "companyType",
                       'JOB' as "postType",
                       j.capacity as "capacity",
                       j.deadline_at as "deadlineAt",
                       ar.claimed_by_admin_id as "claimedByAdminId",
                       admin_u.display_name as "claimedByAdminName",
                       (ar.claimed_by_admin_id is not null and ar.claimed_by_admin_id = :me) as "claimedByMe",
                       ar.claimed_at as "claimedAt",
                       ar.internal_notes as "internalNotes"
                from jobs j
                join companies c on j.company_id = c.id
                left join admin_reviews ar on ar.item_id = j.id and ar.item_type = 'JOB'
                left join app_users admin_u on ar.claimed_by_admin_id = admin_u.id
                where j.deleted_at is null
                  -- Tin của tổ chức test chỉ hiện khi đang chờ duyệt; duyệt xong thì ẩn khỏi danh sách
                  and (c.is_test = false or j.status = 'PENDING')

                union all

                select q.id,
                       q.title,
                       q.category as "jobType",
                       q.status,
                       q.content_flag as "contentFlag",
                       q.created_at as "createdAt",
                       c.name as "companyName",
                       c.company_type as "companyType",
                       'QUEST' as "postType",
                       q.capacity as "capacity",
                       q.ends_at as "deadlineAt",
                       ar.claimed_by_admin_id as "claimedByAdminId",
                       admin_u.display_name as "claimedByAdminName",
                       (ar.claimed_by_admin_id is not null and ar.claimed_by_admin_id = :me) as "claimedByMe",
                       ar.claimed_at as "claimedAt",
                       ar.internal_notes as "internalNotes"
                from quests q
                join companies c on q.company_id = c.id
                left join admin_reviews ar on ar.item_id = q.id and ar.item_type = 'JOB'
                left join app_users admin_u on ar.claimed_by_admin_id = admin_u.id
                where q.deleted_at is null
                  and (c.is_test = false or q.status = 'PENDING')

                order by "createdAt" desc
                """, Map.of("me", admin.appUserId()));

        return ApiResponse.success(jobs);
    }

    /**
     * GET /api/v1/admin/dashboard/audit-logs
     * Returns system logs.
     */
    /**
     * GET /api/v1/admin/dashboard/finance
     * Tiền vào hệ thống: nạp NP qua cổng thanh toán thật, phí NP đã thu, biểu đồ theo ngày và tháng.
     */
    @GetMapping("/finance")
    public ApiResponse<Map<String, Object>> getFinance() {
        requireAdmin();
        return ApiResponse.success(adminFinanceService.getOverview());
    }

    /**
     * GET /api/v1/admin/dashboard/analytics?days=7|30|90
     * Chỉ số engagement kiểu GA4 từ sự kiện web tự ghi nhận (bảng analytics_events).
     */
    @GetMapping("/analytics")
    public ApiResponse<Map<String, Object>> getAnalytics(@RequestParam(defaultValue = "30") int days) {
        requireAdmin();
        return ApiResponse.success(analyticsService.getOverview(days));
    }

    /** POST /api/v1/admin/dashboard/finance/test-accounts  body: { "email": "..." } hoặc { "userId": "..." } */
    @PostMapping("/finance/test-accounts")
    public ApiResponse<List<Map<String, Object>>> addFinanceTestAccount(@RequestBody Map<String, Object> body) {
        MeResponse admin = requireAdmin();
        Object email = body == null ? null : body.get("email");
        Object userId = body == null ? null : body.get("userId");
        return ApiResponse.success(adminFinanceService.addTestAccount(
                email == null ? null : email.toString(),
                userId == null ? null : userId.toString(),
                admin.appUserId()));
    }

    /** DELETE /api/v1/admin/dashboard/finance/test-accounts/{userId} */
    @org.springframework.web.bind.annotation.DeleteMapping("/finance/test-accounts/{userId}")
    public ApiResponse<List<Map<String, Object>>> removeFinanceTestAccount(@PathVariable String userId) {
        MeResponse admin = requireAdmin();
        return ApiResponse.success(adminFinanceService.removeTestAccount(userId, admin.appUserId()));
    }

    @GetMapping("/audit-logs")
    public ApiResponse<List<Map<String, Object>>> getAuditLogs() {
        requireAdmin();

        List<Map<String, Object>> logs = jdbcTemplate.queryForList("""
                select al.id,
                       al.action,
                       al.entity_type as "entityType",
                       al.entity_id as "entityId",
                       al.metadata::text as metadata,
                       al.created_at as "createdAt",
                       u.email as "actorEmail",
                       u.display_name as "actorName",
                       coalesce(
                           (select string_agg(ur.role_code, ', ') from user_roles ur where ur.user_id = al.actor_user_id),
                           'none'
                       ) as "actorRoles"
                from audit_logs al
                left join app_users u on al.actor_user_id = u.id
                -- Bỏ lượt admin mở trang (mỗi lần tải trang ghi 2 dòng): chúng chiếm hết
                -- giới hạn và đẩy hoạt động thật của người dùng ra khỏi danh sách.
                where al.action not like 'admin.%%.viewed'
                  -- Ẩn nhật ký của tài khoản đã xoá (dòng vẫn còn trong DB)
                  and (u.id is null or (u.status is distinct from 'DELETED' and u.deleted_at is null))
                  -- Ẩn mọi hoạt động liên quan tới tổ chức test: của chính tài khoản tổ chức test,
                  -- và các thao tác (kể cả admin duyệt) trên tổ chức, tin đăng của tổ chức test
                  and (u.id is null or %s)
                  and (al.entity_id is null or al.entity_id not in (
                        select id from companies where is_test
                        union all select j.id from jobs j join companies c on c.id = j.company_id where c.is_test
                        union all select q.id from quests q join companies c on c.id = q.company_id where c.is_test))
                order by al.created_at desc
                limit 3000
                """.formatted(NOT_TEST_ORG_ONLY), Map.of());

        return ApiResponse.success(logs);
    }

    @PostMapping("/jobs/{id}/approve")
    public ApiResponse<String> approveJob(@PathVariable UUID id) {
        MeResponse currentAdmin = requireAdmin();

        int rows = jdbcTemplate.update("""
                update jobs
                set status = 'OPEN',
                    updated_at = now()
                where id = :jobId
                """, Map.of("jobId", id));

        if (rows == 0) {
            rows = jdbcTemplate.update("""
                    update quests
                    set status = 'OPEN',
                        updated_at = now()
                    where id = :jobId
                    """, Map.of("jobId", id));

            if (rows == 0) {
                throw new AppException(HttpStatus.NOT_FOUND, "Không tìm thấy tin tuyển dụng hoặc quest này.");
            }

            try {
                jdbcTemplate.update("""
                        insert into audit_logs (actor_user_id, action, entity_type, entity_id)
                        values (:adminUserId, 'quest.approved', 'quest', :jobId)
                        """, Map.of(
                        "adminUserId", currentAdmin.appUserId(),
                        "jobId", id
                ));
            } catch (Exception e) {
                log.warn("Failed to write quest approval audit log: {}", e.getMessage());
            }

            notifyPostOwner("quests", id, true, null);
            notificationService.notifyMatchAlertSubscribers(id, true);
            return ApiResponse.success("Đã duyệt quest thành công!");
        }

        try {
            jdbcTemplate.update("""
                    insert into audit_logs (actor_user_id, action, entity_type, entity_id)
                    values (:adminUserId, 'job.approved', 'job', :jobId)
                    """, Map.of(
                    "adminUserId", currentAdmin.appUserId(),
                    "jobId", id
            ));
        } catch (Exception e) {
            log.warn("Failed to write job approval audit log: {}", e.getMessage());
        }

        notifyPostOwner("jobs", id, true, null);
        notificationService.notifyMatchAlertSubscribers(id, false);
        return ApiResponse.success("Đã duyệt tin tuyển dụng thành công!");
    }

    @PostMapping("/jobs/{id}/reject")
    public ApiResponse<String> rejectJob(
            @PathVariable UUID id,
            @RequestParam(required = false) String reason
    ) {
        MeResponse currentAdmin = requireAdmin();

        int rows = jdbcTemplate.update("""
                update jobs
                set status = 'REJECTED',
                    rejection_reason = :reason,
                    updated_at = now()
                where id = :jobId
                """, Map.of("jobId", id, "reason", reason != null ? reason : ""));

        if (rows == 0) {
            rows = jdbcTemplate.update("""
                    update quests
                    set status = 'REJECTED',
                        rejection_reason = :reason,
                        updated_at = now()
                    where id = :jobId
                    """, Map.of("jobId", id, "reason", reason != null ? reason : ""));

            if (rows == 0) {
                throw new AppException(HttpStatus.NOT_FOUND, "Không tìm thấy tin tuyển dụng hoặc quest này.");
            }

            try {
                jdbcTemplate.update("""
                        insert into audit_logs (actor_user_id, action, entity_type, entity_id, metadata)
                        values (:adminUserId, 'quest.rejected', 'quest', :jobId, jsonb_build_object('reason', :reason))
                        """, Map.of(
                        "adminUserId", currentAdmin.appUserId(),
                        "jobId", id,
                        "reason", reason != null ? reason : ""
                ));
            } catch (Exception e) {
                log.warn("Failed to write quest rejection audit log: {}", e.getMessage());
            }

            notifyPostOwner("quests", id, false, reason);
            return ApiResponse.success("Đã từ chối quest!");
        }

        try {
            jdbcTemplate.update("""
                    insert into audit_logs (actor_user_id, action, entity_type, entity_id, metadata)
                    values (:adminUserId, 'job.rejected', 'job', :jobId, jsonb_build_object('reason', :reason))
                    """, Map.of(
                    "adminUserId", currentAdmin.appUserId(),
                    "jobId", id,
                    "reason", reason != null ? reason : ""
            ));
        } catch (Exception e) {
            log.warn("Failed to write job rejection audit log: {}", e.getMessage());
        }

        notifyPostOwner("jobs", id, false, reason);
        return ApiResponse.success("Đã từ chối tin tuyển dụng!");
    }

    // ── Verification Queue ───────────────────────────────────────────────────

    /** GET /api/v1/admin/dashboard/verification-queue — all PENDING proof submissions */
    @GetMapping("/verification-queue")
    public ApiResponse<List<Map<String, Object>>> getVerificationQueue() {
        MeResponse admin = requireAdmin();
        return ApiResponse.success(credentialService.getPendingQueue(admin.appUserId()));
    }

    /** GET /api/v1/admin/dashboard/verification-queue/all — every submission, all statuses */
    @GetMapping("/verification-queue/all")
    public ApiResponse<List<Map<String, Object>>> getAllVerificationSubmissions() {
        MeResponse admin = requireAdmin();
        return ApiResponse.success(credentialService.getAllSubmissions(admin.appUserId()));
    }

    /** GET /api/v1/admin/dashboard/verification-queue/{id}/proof-images — ảnh minh chứng của 1 mục (tải khi mở chi tiết) */
    @GetMapping("/verification-queue/{id}/proof-images")
    public ApiResponse<List<String>> getVerificationProofImages(@PathVariable UUID id) {
        requireAdmin();
        return ApiResponse.success(credentialService.getProofImages(id));
    }

    /** POST /api/v1/admin/dashboard/verification-queue/{id}/approve */
    @PostMapping("/verification-queue/{id}/approve")
    public ApiResponse<String> approveCredential(
            @PathVariable UUID id,
            @RequestParam(required = false) String note
    ) {
        MeResponse admin = requireAdmin();
        credentialService.approve(id, admin.appUserId(), note);
        return ApiResponse.success("Đã phê duyệt minh chứng và cộng EXP/RS cho ứng viên.");
    }

    /** POST /api/v1/admin/dashboard/verification-queue/{id}/reject */
    @PostMapping("/verification-queue/{id}/reject")
    public ApiResponse<String> rejectCredential(
            @PathVariable UUID id,
            @RequestParam String reason
    ) {
        MeResponse admin = requireAdmin();
        credentialService.reject(id, admin.appUserId(), reason);
        return ApiResponse.success("Đã từ chối minh chứng.");
    }

    // ── User Moderation ──────────────────────────────────────────────────────

    /** PATCH /api/v1/admin/dashboard/users/{id}/status — freeze, ban, or unfreeze a user */
    @PatchMapping("/users/{id}/status")
    public ApiResponse<String> updateUserStatus(
            @PathVariable UUID id,
            @RequestBody UserStatusRequest body
    ) {
        MeResponse admin = requireAdmin();
        List<String> allowed = List.of("FROZEN", "BANNED", "ACTIVE");
        if (!allowed.contains(body.status())) {
            throw new AppException(HttpStatus.BAD_REQUEST, "Trạng thái không hợp lệ: " + body.status());
        }

        // Prevent admin from modifying themselves
        if (id.equals(admin.appUserId())) {
            throw new AppException(HttpStatus.FORBIDDEN, "Không thể thay đổi trạng thái tài khoản của chính mình.");
        }

        int rows = jdbcTemplate.update("""
                update app_users
                set status = :status, updated_at = now()
                where id = :userId
                """, Map.of("status", body.status(), "userId", id));

        if (rows == 0) {
            throw new AppException(HttpStatus.NOT_FOUND, "Không tìm thấy người dùng.");
        }

        String actionVerb = switch (body.status()) {
            case "FROZEN" -> "đóng băng";
            case "BANNED"  -> "cấm";
            case "ACTIVE"  -> "kích hoạt lại";
            default -> "cập nhật";
        };

        try {
            jdbcTemplate.update("""
                    insert into audit_logs (actor_user_id, action, entity_type, entity_id, metadata)
                    values (:adminId, :action, 'app_user', :targetId,
                            jsonb_build_object('new_status', :status, 'reason', :reason))
                    """, new MapSqlParameterSource()
                    .addValue("adminId", admin.appUserId())
                    .addValue("action", "admin.user." + body.status().toLowerCase())
                    .addValue("targetId", id)
                    .addValue("status", body.status())
                    .addValue("reason", body.reason() != null ? body.reason() : ""));
        } catch (Exception e) {
            log.warn("Failed to write user status audit log: {}", e.getMessage());
        }

        return ApiResponse.success("Đã " + actionVerb + " tài khoản người dùng.");
    }

    /**
     * DELETE /api/v1/admin/dashboard/users/{id} — Admin xóa tài khoản người dùng.
     * Cách an toàn: thu hồi mọi quyền tổ chức + đánh dấu status=DELETED + xóa tài khoản Supabase Auth
     * (không đăng nhập được nữa). KHÔNG purge vật lý toàn bộ dữ liệu để tránh phá vỡ ràng buộc/lịch sử.
     * Chặn: tự xóa mình, xóa admin khác, xóa người đang là OWNER của một tổ chức (phải chuyển quyền trước).
     */
    @org.springframework.web.bind.annotation.DeleteMapping("/users/{id}")
    @org.springframework.transaction.annotation.Transactional
    public ApiResponse<String> deleteUser(@PathVariable UUID id) {
        MeResponse admin = requireAdmin();
        if (id.equals(admin.appUserId())) {
            throw new AppException(HttpStatus.FORBIDDEN, "Không thể xóa tài khoản của chính mình.");
        }

        try {
            java.util.UUID supabaseUserId;
            try {
                supabaseUserId = jdbcTemplate.queryForObject(
                        "select supabase_user_id from app_users where id = :id", Map.of("id", id), java.util.UUID.class);
            } catch (org.springframework.dao.EmptyResultDataAccessException e) {
                throw new AppException(HttpStatus.NOT_FOUND, "Không tìm thấy người dùng.");
            }

            List<String> targetRoles = jdbcTemplate.queryForList(
                    "select role_code from user_roles where user_id = :id", Map.of("id", id), String.class);
            if (targetRoles.contains("admin")) {
                throw new AppException(HttpStatus.FORBIDDEN, "Không thể xóa tài khoản Quản trị viên khác.");
            }

            Integer ownsCompanies = jdbcTemplate.queryForObject(
                    "select count(*) from companies where owner_user_id = :id", Map.of("id", id), Integer.class);
            if (ownsCompanies != null && ownsCompanies > 0) {
                throw new AppException(HttpStatus.CONFLICT,
                        "Người dùng đang là Chủ sở hữu của một tổ chức. Hãy chuyển quyền sở hữu (hoặc xử lý tổ chức đó) trước khi xóa.");
            }

            // Thu hồi mọi quyền truy cập tổ chức (đã cấp / đang chờ)
            jdbcTemplate.update("""
                    update authority_nodes set status = 'REJECTED', deleted_at = now(), updated_at = now()
                    where user_id = :id and status <> 'REJECTED' and deleted_at is null
                    """, Map.of("id", id));

            // Đánh dấu tài khoản đã xóa (login bị chặn ở BE vì status != ACTIVE)
            jdbcTemplate.update("""
                    update app_users set status = 'DELETED', deleted_at = now(), updated_at = now()
                    where id = :id
                    """, Map.of("id", id));

            // Xóa tài khoản trên Supabase Auth để không thể đăng nhập lại
            try {
                if (supabaseUserId != null) {
                    supabaseAdminService.deleteUser(supabaseUserId);
                }
            } catch (Exception e) {
                log.warn("Failed to delete Supabase Auth user {}: {}", supabaseUserId, e.getMessage());
            }

            try {
                jdbcTemplate.update("""
                        insert into audit_logs (actor_user_id, action, entity_type, entity_id, metadata)
                        values (:adminId, 'admin.user.deleted', 'app_user', :targetId, '{}'::jsonb)
                        """, Map.of("adminId", admin.appUserId(), "targetId", id));
            } catch (Exception e) {
                log.warn("Failed to write user delete audit log: {}", e.getMessage());
            }

            return ApiResponse.success("Đã xóa tài khoản người dùng và thu hồi mọi quyền truy cập.");
        } catch (AppException ae) {
            throw ae;
        } catch (Exception e) {
            log.error("deleteUser failed for id={}", id, e);
            throw new AppException(HttpStatus.INTERNAL_SERVER_ERROR,
                    "Không thể xóa tài khoản: " + e.getClass().getSimpleName() + " - " + e.getMessage());
        }
    }

    /** POST /api/v1/admin/dashboard/users/{id}/fraud-flag — flag a user for fraud */
    @PostMapping("/users/{id}/fraud-flag")
    public ApiResponse<String> createFraudFlag(
            @PathVariable UUID id,
            @RequestBody FraudFlagRequest body
    ) {
        MeResponse admin = requireAdmin();

        jdbcTemplate.update("""
                insert into fraud_flags
                    (user_id, created_by, reason_code, severity, evidence, status)
                values
                    (:userId, :createdBy, :reasonCode, :severity, :evidence::jsonb, 'ACTIVE')
                """, new MapSqlParameterSource()
                .addValue("userId", id)
                .addValue("createdBy", admin.appUserId())
                .addValue("reasonCode", body.reasonCode())
                .addValue("severity", body.severity() != null ? body.severity() : "LOW")
                .addValue("evidence", body.evidence() != null ? body.evidence() : "{}"));

        return ApiResponse.success("Đã gắn cờ gian lận cho người dùng.");
    }

    /** GET /api/v1/admin/dashboard/fraud-flags — list active fraud flags */
    @GetMapping("/fraud-flags")
    public ApiResponse<List<Map<String, Object>>> getActiveFraudFlags() {
        requireAdmin();

        List<Map<String, Object>> flags = jdbcTemplate.queryForList("""
                select
                    ff.id,
                    ff.reason_code   as "reasonCode",
                    ff.severity,
                    ff.status,
                    ff.evidence,
                    ff.created_at    as "createdAt",
                    u.id             as "userId",
                    u.email          as "userEmail",
                    u.display_name   as "userName",
                    u.status         as "userStatus",
                    r.email          as "reportedByEmail"
                from fraud_flags ff
                join app_users u on u.id = ff.user_id
                left join app_users r on r.id = ff.created_by
                where ff.status = 'ACTIVE'
                order by ff.created_at desc
                limit 100
                """, Map.of());

        return ApiResponse.success(flags);
    }

    /** PATCH /api/v1/admin/dashboard/fraud-flags/{id}/resolve */
    @PatchMapping("/fraud-flags/{id}/resolve")
    public ApiResponse<String> resolveFraudFlag(
            @PathVariable UUID id,
            @RequestParam(defaultValue = "RESOLVED") String resolution
    ) {
        requireAdmin();
        List<String> allowed = List.of("RESOLVED", "FALSE_POSITIVE");
        if (!allowed.contains(resolution)) {
            throw new AppException(HttpStatus.BAD_REQUEST, "Kết quả không hợp lệ: " + resolution);
        }

        int rows = jdbcTemplate.update("""
                update fraud_flags set status = :status, updated_at = now()
                where id = :id
                """, Map.of("id", id, "status", resolution));

        if (rows == 0) {
            throw new AppException(HttpStatus.NOT_FOUND, "Không tìm thấy fraud flag.");
        }

        return ApiResponse.success("Đã cập nhật fraud flag → " + resolution);
    }

    // ── Request records ───────────────────────────────────────────────────────

    record UserStatusRequest(String status, String reason) {}
    record FraudFlagRequest(String reasonCode, String severity, String evidence) {}
}

