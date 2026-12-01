package com.nextplease.backend.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nextplease.backend.exception.AppException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.core.namedparam.SqlParameterSource;
import org.springframework.stereotype.Service;

/**
 * Ghi nhận hành vi trên web và tính các chỉ số engagement theo định nghĩa của GA4
 * cho tab "GA4" của admin.
 *
 * <ul>
 *   <li>Page Views: số sự kiện page_view.</li>
 *   <li>Average Engagement Time: tổng thời gian trang ở tiền cảnh chia số người dùng.</li>
 *   <li>Scroll Depth: tỉ lệ lượt xem trang cuộn tới 25/50/75/90%.</li>
 *   <li>Click Events, File Downloads, Video Engagement: đếm sự kiện tương ứng.</li>
 *   <li>Engagement Rate: phiên kéo dài từ 10 giây, hoặc có từ 2 lượt xem trang, chia tổng số phiên.</li>
 * </ul>
 */
@Service
public class AnalyticsService {

    static final int MAX_EVENTS_PER_BATCH = 50;
    static final int MAX_ENGAGEMENT_MS = 30 * 60 * 1000;
    static final Set<String> EVENT_NAMES = Set.of(
            "page_view", "user_engagement", "scroll", "click", "file_download", "video_start", "video_complete");
    static final Set<Integer> SCROLL_STEPS = Set.of(25, 50, 75, 90);
    static final Set<Integer> RANGES = Set.of(7, 30, 90);
    private static final Pattern ID_PATTERN = Pattern.compile("^[A-Za-z0-9-]{8,64}$");
    private static final Pattern UUID_SEGMENT = Pattern.compile(
            "/[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}(?=/|$)");
    private static final Pattern NUMBER_SEGMENT = Pattern.compile("/\\d+(?=/|$)");
    private static final ZoneId VN = ZoneId.of("Asia/Ho_Chi_Minh");

    private final NamedParameterJdbcTemplate jdbc;
    private final ObjectMapper objectMapper;

    public AnalyticsService(NamedParameterJdbcTemplate jdbc, ObjectMapper objectMapper) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
    }

    /**
     * Nhận một lô sự kiện từ trình duyệt. Body là JSON gửi bằng navigator.sendBeacon
     * (kiểu text/plain để không cần preflight CORS), nên tự parse ở đây.
     * Sự kiện sai định dạng bị bỏ qua từng cái; trả về số sự kiện đã lưu.
     */
    public int ingest(String body) {
        JsonNode root;
        try {
            root = objectMapper.readTree(body == null ? "" : body);
        } catch (Exception e) {
            throw new AppException(HttpStatus.BAD_REQUEST, "Dữ liệu sự kiện không hợp lệ.");
        }
        if (root == null || !root.isObject()) {
            throw new AppException(HttpStatus.BAD_REQUEST, "Dữ liệu sự kiện không hợp lệ.");
        }
        String clientId = root.path("clientId").asText("");
        String sessionId = root.path("sessionId").asText("");
        if (!ID_PATTERN.matcher(clientId).matches() || !ID_PATTERN.matcher(sessionId).matches()) {
            throw new AppException(HttpStatus.BAD_REQUEST, "Thiếu mã phiên hợp lệ.");
        }
        JsonNode events = root.path("events");
        if (!events.isArray()) {
            return 0;
        }
        List<SqlParameterSource> rows = new ArrayList<>();
        for (JsonNode ev : events) {
            if (rows.size() >= MAX_EVENTS_PER_BATCH) {
                break;
            }
            Map<String, Object> row = sanitize(ev);
            if (row == null) {
                continue;
            }
            rows.add(new MapSqlParameterSource(row)
                    .addValue("clientId", clientId)
                    .addValue("sessionId", sessionId));
        }
        if (rows.isEmpty()) {
            return 0;
        }
        jdbc.batchUpdate("""
                insert into analytics_events (client_id, session_id, event_name, page_path, value_num, label)
                values (:clientId, :sessionId, :name, :path, :value, :label)
                """, rows.toArray(new SqlParameterSource[0]));
        return rows.size();
    }

    /** Kiểm tra và làm sạch một sự kiện; null nếu phải bỏ. */
    static Map<String, Object> sanitize(JsonNode ev) {
        if (ev == null || !ev.isObject()) {
            return null;
        }
        String name = ev.path("name").asText("");
        if (!EVENT_NAMES.contains(name)) {
            return null;
        }
        String path = normalizePath(ev.path("path").asText(""));
        if (path == null) {
            return null;
        }
        Integer value = null;
        if (ev.hasNonNull("value") && ev.get("value").canConvertToInt()) {
            value = ev.get("value").asInt();
        }
        if ("scroll".equals(name) && (value == null || !SCROLL_STEPS.contains(value))) {
            return null;
        }
        if ("user_engagement".equals(name)) {
            if (value == null || value <= 0) {
                return null;
            }
            value = Math.min(value, MAX_ENGAGEMENT_MS);
        }
        String label = ev.path("label").asText("").replaceAll("\\s+", " ").trim();
        if (label.length() > 120) {
            label = label.substring(0, 120);
        }
        Map<String, Object> row = new HashMap<>();
        row.put("name", name);
        row.put("path", path);
        row.put("value", value);
        row.put("label", label.isEmpty() ? null : label);
        return row;
    }

    /**
     * Bỏ query/hash, gộp các đoạn là id (UUID hoặc số) thành ":id" để trang chi tiết
     * không bị tách thành hàng trăm dòng. Trang admin không được ghi nhận.
     */
    static String normalizePath(String raw) {
        if (raw == null || !raw.startsWith("/")) {
            return null;
        }
        String path = raw;
        int cut = indexOfAny(path, '?', '#');
        if (cut >= 0) {
            path = path.substring(0, cut);
        }
        path = UUID_SEGMENT.matcher(path).replaceAll("/:id");
        path = NUMBER_SEGMENT.matcher(path).replaceAll("/:id");
        if (path.length() > 1 && path.endsWith("/")) {
            path = path.substring(0, path.length() - 1);
        }
        if (path.startsWith("/nextplease-admin-portal")) {
            return null;
        }
        return path.length() > 300 ? path.substring(0, 300) : path;
    }

    private static int indexOfAny(String s, char a, char b) {
        int i = s.indexOf(a);
        int j = s.indexOf(b);
        if (i < 0) {
            return j;
        }
        return j < 0 ? i : Math.min(i, j);
    }

    static double round1(double v) {
        return Math.round(v * 10.0) / 10.0;
    }

    static double pct(long part, long whole) {
        return whole <= 0 ? 0.0 : round1(part * 100.0 / whole);
    }

    /** Tổng hợp cho tab GA4 trong {@code days} ngày gần nhất (7, 30 hoặc 90). */
    public Map<String, Object> getOverview(int days) {
        if (!RANGES.contains(days)) {
            days = 30;
        }
        LocalDate today = LocalDate.now(VN);
        LocalDate firstDay = today.minusDays(days - 1L);
        Instant from = firstDay.atStartOfDay(VN).toInstant();
        MapSqlParameterSource p = new MapSqlParameterSource("from", Timestamp.from(from));

        Map<String, Object> s = jdbc.queryForMap("""
                with sess as (
                    select session_id,
                           max(client_id) as client_id,
                           count(*) filter (where event_name = 'page_view') as pv,
                           coalesce(sum(value_num) filter (where event_name = 'user_engagement'), 0) as eng_ms
                      from analytics_events
                     where created_at >= :from
                     group by session_id
                )
                select count(*) as sessions,
                       count(distinct client_id) as users,
                       count(*) filter (where pv >= 2 or eng_ms >= 10000) as engaged,
                       coalesce(sum(eng_ms), 0) as eng_ms,
                       coalesce(sum(pv), 0) as pv
                  from sess
                """, p);
        long sessions = num(s.get("sessions"));
        long users = num(s.get("users"));
        long engaged = num(s.get("engaged"));
        long engMs = num(s.get("eng_ms"));
        long pageViews = num(s.get("pv"));

        Map<String, Long> counts = new HashMap<>();
        jdbc.query("""
                select event_name, count(*) as c from analytics_events
                 where created_at >= :from group by event_name
                """, p, rs -> {
            counts.put(rs.getString("event_name"), rs.getLong("c"));
        });

        Map<Integer, Long> scrollCounts = new HashMap<>();
        jdbc.query("""
                select value_num, count(*) as c from analytics_events
                 where created_at >= :from and event_name = 'scroll' group by value_num
                """, p, rs -> {
            scrollCounts.put(rs.getInt("value_num"), rs.getLong("c"));
        });
        List<Map<String, Object>> scroll = new ArrayList<>();
        for (int step : new int[] {25, 50, 75, 90}) {
            long c = scrollCounts.getOrDefault(step, 0L);
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("percent", step);
            row.put("count", c);
            row.put("ratePct", pct(c, pageViews));
            scroll.add(row);
        }

        Map<LocalDate, Map<String, Object>> byDay = new HashMap<>();
        jdbc.query("""
                select (created_at at time zone 'Asia/Ho_Chi_Minh')::date as d,
                       count(*) filter (where event_name = 'page_view') as pv,
                       count(distinct client_id) as users,
                       count(distinct session_id) as sessions
                  from analytics_events
                 where created_at >= :from
                 group by 1
                """, p, rs -> {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("pageViews", rs.getLong("pv"));
            row.put("users", rs.getLong("users"));
            row.put("sessions", rs.getLong("sessions"));
            byDay.put(rs.getDate("d").toLocalDate(), row);
        });
        List<Map<String, Object>> daily = new ArrayList<>();
        for (LocalDate d = firstDay; !d.isAfter(today); d = d.plusDays(1)) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("date", d.toString());
            Map<String, Object> got = byDay.get(d);
            row.put("pageViews", got == null ? 0L : got.get("pageViews"));
            row.put("users", got == null ? 0L : got.get("users"));
            row.put("sessions", got == null ? 0L : got.get("sessions"));
            daily.add(row);
        }

        List<Map<String, Object>> topPages = jdbc.queryForList("""
                select page_path as "path",
                       count(*) filter (where event_name = 'page_view') as "views",
                       count(distinct client_id) filter (where event_name = 'page_view') as "users",
                       coalesce(sum(value_num) filter (where event_name = 'user_engagement'), 0) as "engagementMs"
                  from analytics_events
                 where created_at >= :from and event_name in ('page_view', 'user_engagement')
                 group by page_path
                having count(*) filter (where event_name = 'page_view') > 0
                 order by 2 desc, 1
                 limit 15
                """, p);
        for (Map<String, Object> row : topPages) {
            long views = num(row.get("views"));
            long ms = num(row.remove("engagementMs"));
            row.put("avgEngagementSec", views == 0 ? 0.0 : round1(ms / 1000.0 / views));
        }

        List<Map<String, Object>> topClicks = labelCounts("click", p);
        List<Map<String, Object>> downloads = labelCounts("file_download", p);
        List<Map<String, Object>> videos = jdbc.queryForList("""
                select coalesce(label, '(không tên)') as "label",
                       count(*) filter (where event_name = 'video_start') as "starts",
                       count(*) filter (where event_name = 'video_complete') as "completes"
                  from analytics_events
                 where created_at >= :from and event_name in ('video_start', 'video_complete')
                 group by 1
                 order by 2 desc, 1
                 limit 10
                """, p);

        List<Timestamp> first = jdbc.queryForList(
                "select min(created_at) from analytics_events", Map.of(), Timestamp.class);
        Timestamp firstEvent = first.isEmpty() ? null : first.get(0);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("days", days);
        out.put("from", firstDay.toString());
        out.put("to", today.toString());
        out.put("trackingSince", firstEvent == null ? null : firstEvent.toInstant().toString());
        out.put("pageViews", pageViews);
        out.put("users", users);
        out.put("sessions", sessions);
        out.put("engagedSessions", engaged);
        out.put("engagementRatePct", pct(engaged, sessions));
        out.put("avgEngagementSecPerUser", users == 0 ? 0.0 : round1(engMs / 1000.0 / users));
        out.put("avgEngagementSecPerSession", sessions == 0 ? 0.0 : round1(engMs / 1000.0 / sessions));
        out.put("pageViewsPerSession", sessions == 0 ? 0.0 : round1((double) pageViews / sessions));
        out.put("clicks", counts.getOrDefault("click", 0L));
        out.put("fileDownloads", counts.getOrDefault("file_download", 0L));
        out.put("videoStarts", counts.getOrDefault("video_start", 0L));
        out.put("videoCompletes", counts.getOrDefault("video_complete", 0L));
        out.put("scrollEvents", counts.getOrDefault("scroll", 0L));
        out.put("scroll", scroll);
        out.put("daily", daily);
        out.put("topPages", topPages);
        out.put("topClicks", topClicks);
        out.put("downloads", downloads);
        out.put("videos", videos);
        out.put("generatedAt", Instant.now().truncatedTo(ChronoUnit.SECONDS).toString());
        return out;
    }

    private List<Map<String, Object>> labelCounts(String eventName, MapSqlParameterSource base) {
        MapSqlParameterSource p = new MapSqlParameterSource(base.getValues()).addValue("name", eventName);
        return jdbc.queryForList("""
                select coalesce(label, '(không tên)') as "label", count(*) as "count"
                  from analytics_events
                 where created_at >= :from and event_name = :name
                 group by 1
                 order by 2 desc, 1
                 limit 10
                """, p);
    }

    private static long num(Object o) {
        return o instanceof Number n ? n.longValue() : 0L;
    }
}
