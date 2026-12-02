package com.nextplease.backend.service;

import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.HikariPoolMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryUsage;
import java.lang.management.OperatingSystemMXBean;
import java.lang.management.RuntimeMXBean;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * Số liệu cho tab "Vận hành kỹ thuật" của admin và biểu đồ đăng ký theo khoảng ngày.
 * Mỗi khối được đọc độc lập: một khối hỏng thì trả null cho khối đó, không làm
 * hỏng cả trang.
 */
@Service
public class AdminSystemService {

    private static final Logger log = LoggerFactory.getLogger(AdminSystemService.class);
    private static final ZoneId VN = ZoneId.of("Asia/Ho_Chi_Minh");
    static final int MAX_RANGE_DAYS = 366;
    private static final String LIVE_USER = "u.status <> 'DELETED' and u.deleted_at is null and "
            + com.nextplease.backend.controller.AdminDashboardController.NOT_TEST_ORG_ONLY;

    private final NamedParameterJdbcTemplate jdbc;
    private final DataSource dataSource;
    private final Environment env;

    public AdminSystemService(NamedParameterJdbcTemplate jdbc, DataSource dataSource, Environment env) {
        this.jdbc = jdbc;
        this.dataSource = dataSource;
        this.env = env;
    }

    // ------------------------------------------------------------------
    // Đăng ký theo khoảng ngày
    // ------------------------------------------------------------------

    /** Chuẩn hoá khoảng ngày: thiếu thì lấy 30 ngày gần nhất, đảo ngược thì đổi chỗ, tối đa 366 ngày. */
    static LocalDate[] normalizeRange(String from, String to, LocalDate today) {
        LocalDate end = parseOr(to, today);
        LocalDate start = parseOr(from, end.minusDays(29));
        if (start.isAfter(end)) {
            LocalDate t = start;
            start = end;
            end = t;
        }
        if (end.isAfter(today)) end = today;
        if (start.isAfter(end)) start = end;
        if (start.plusDays(MAX_RANGE_DAYS - 1).isBefore(end)) start = end.minusDays(MAX_RANGE_DAYS - 1);
        return new LocalDate[] {start, end};
    }

    private static LocalDate parseOr(String s, LocalDate fallback) {
        if (s == null || s.isBlank()) return fallback;
        try {
            return LocalDate.parse(s.trim());
        } catch (Exception e) {
            return fallback;
        }
    }

    public Map<String, Object> getSignups(String from, String to) {
        LocalDate[] r = normalizeRange(from, to, LocalDate.now(VN));
        LocalDate start = r[0];
        LocalDate end = r[1];
        long days = end.toEpochDay() - start.toEpochDay() + 1;
        LocalDate prevStart = start.minusDays(days);

        Map<String, Integer> counts = new LinkedHashMap<>();
        for (Map<String, Object> row : jdbc.queryForList("""
                select to_char(u.created_at at time zone 'Asia/Ho_Chi_Minh', 'YYYY-MM-DD') as d, count(*) as c
                from app_users u
                where u.created_at >= cast(:start as date)::timestamp at time zone 'Asia/Ho_Chi_Minh'
                  and u.created_at <  (cast(:end as date) + 1)::timestamp at time zone 'Asia/Ho_Chi_Minh'
                  and %s
                group by d
                """.formatted(LIVE_USER), new MapSqlParameterSource().addValue("start", start.toString()).addValue("end", end.toString()))) {
            counts.put((String) row.get("d"), ((Number) row.get("c")).intValue());
        }
        List<Map<String, Object>> daily = new ArrayList<>();
        int total = 0;
        for (LocalDate d = start; !d.isAfter(end); d = d.plusDays(1)) {
            int c = counts.getOrDefault(d.toString(), 0);
            total += c;
            Map<String, Object> p = new LinkedHashMap<>();
            p.put("date", d.toString());
            p.put("count", c);
            daily.add(p);
        }
        Integer prev = jdbc.queryForObject("""
                select count(*) from app_users u
                where u.created_at >= cast(:start as date)::timestamp at time zone 'Asia/Ho_Chi_Minh'
                  and u.created_at <  cast(:end as date)::timestamp at time zone 'Asia/Ho_Chi_Minh'
                  and %s
                """.formatted(LIVE_USER),
                new MapSqlParameterSource().addValue("start", prevStart.toString()).addValue("end", start.toString()),
                Integer.class);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("from", start.toString());
        out.put("to", end.toString());
        out.put("daily", daily);
        out.put("total", total);
        out.put("previousTotal", prev == null ? 0 : prev);
        return out;
    }

    // ------------------------------------------------------------------
    // Vận hành kỹ thuật
    // ------------------------------------------------------------------

    public Map<String, Object> getSystemStatus() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("serverTime", Instant.now().toString());
        out.put("database", safe("database", this::database));
        out.put("migrations", safe("migrations", this::migrations));
        out.put("pool", safe("pool", this::pool));
        out.put("runtime", safe("runtime", this::runtime));
        out.put("tables", safe("tables", this::tables));
        out.put("aiVerification", safe("aiVerification", this::aiVerification));
        out.put("activity", safe("activity", this::activity));
        return out;
    }

    private interface Block {
        Object get() throws Exception;
    }

    private Object safe(String name, Block block) {
        try {
            return block.get();
        } catch (Exception e) {
            log.warn("System status block '{}' failed: {}", name, e.getMessage());
            return null;
        }
    }

    private Map<String, Object> database() {
        Map<String, Object> m = new LinkedHashMap<>();
        long t0 = System.nanoTime();
        boolean up;
        try {
            Integer ping = jdbc.queryForObject("select 1", Map.of(), Integer.class);
            up = ping != null && ping == 1;
        } catch (Exception e) {
            up = false;
        }
        m.put("up", up);
        m.put("latencyMs", Math.round((System.nanoTime() - t0) / 100_000.0) / 10.0);
        if (up) {
            m.put("version", jdbc.queryForObject("select current_setting('server_version')", Map.of(), String.class));
            m.put("sizeBytes", jdbc.queryForObject("select pg_database_size(current_database())", Map.of(), Long.class));
            m.put("connections", jdbc.queryForObject(
                    "select count(*) from pg_stat_activity where datname = current_database()", Map.of(), Integer.class));
            m.put("maxConnections", Integer.valueOf(
                    jdbc.queryForObject("select current_setting('max_connections')", Map.of(), String.class)));
        }
        return m;
    }

    private Map<String, Object> migrations() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("total", jdbc.queryForObject(
                "select count(*) from flyway_schema_history where version is not null", Map.of(), Integer.class));
        m.put("failed", jdbc.queryForObject(
                "select count(*) from flyway_schema_history where success = false", Map.of(), Integer.class));
        List<Map<String, Object>> recent = jdbc.queryForList("""
                select version, description, installed_on as "installedOn", execution_time as "executionMs", success
                from flyway_schema_history
                where version is not null
                order by installed_rank desc
                limit 6
                """, Map.of());
        m.put("recent", recent);
        if (!recent.isEmpty()) {
            m.put("currentVersion", String.valueOf(recent.get(0).get("version")));
            m.put("ok", Boolean.TRUE.equals(recent.get(0).get("success")));
        }
        return m;
    }

    private Map<String, Object> pool() throws Exception {
        if (!dataSource.isWrapperFor(HikariDataSource.class)) return null;
        HikariDataSource ds = dataSource.unwrap(HikariDataSource.class);
        HikariPoolMXBean bean = ds.getHikariPoolMXBean();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("name", ds.getPoolName());
        m.put("max", ds.getMaximumPoolSize());
        m.put("minIdle", ds.getMinimumIdle());
        if (bean != null) {
            m.put("active", bean.getActiveConnections());
            m.put("idle", bean.getIdleConnections());
            m.put("total", bean.getTotalConnections());
            m.put("waiting", bean.getThreadsAwaitingConnection());
        }
        return m;
    }

    private Map<String, Object> runtime() {
        RuntimeMXBean rt = ManagementFactory.getRuntimeMXBean();
        OperatingSystemMXBean os = ManagementFactory.getOperatingSystemMXBean();
        MemoryUsage heap = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("uptimeSeconds", rt.getUptime() / 1000);
        m.put("startedAt", Instant.ofEpochMilli(rt.getStartTime()).toString());
        m.put("javaVersion", System.getProperty("java.version"));
        m.put("javaVendor", System.getProperty("java.vendor"));
        m.put("processors", os.getAvailableProcessors());
        m.put("systemLoad", os.getSystemLoadAverage() < 0 ? null : Math.round(os.getSystemLoadAverage() * 100) / 100.0);
        m.put("heapUsedBytes", heap.getUsed());
        m.put("heapCommittedBytes", heap.getCommitted());
        m.put("heapMaxBytes", heap.getMax() < 0 ? null : heap.getMax());
        m.put("threads", ManagementFactory.getThreadMXBean().getThreadCount());
        m.put("timezone", ZoneId.systemDefault().getId());
        String[] profiles = env.getActiveProfiles();
        m.put("profiles", profiles.length == 0 ? List.of("default") : Arrays.asList(profiles));
        return m;
    }

    private List<Map<String, Object>> tables() {
        return jdbc.queryForList("""
                select relname as "name",
                       n_live_tup as "rows",
                       pg_total_relation_size(relid) as "sizeBytes"
                from pg_stat_user_tables
                where schemaname = 'public'
                order by pg_total_relation_size(relid) desc
                limit 10
                """, Map.of());
    }

    private Map<String, Object> aiVerification() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("byAiStatus", jdbc.queryForList("""
                select coalesce(ai_status, 'NONE') as "status", count(*) as "count"
                from experiences where deleted_at is null
                group by 1 order by 2 desc
                """, Map.of()));
        m.put("lastProcessedAt", jdbc.queryForObject("""
                select max(updated_at) from experiences
                where deleted_at is null and ai_status is not null and ai_status <> 'PENDING'
                """, Map.of(), java.sql.Timestamp.class));
        return m;
    }

    private Map<String, Object> activity() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("auditLogs24h", jdbc.queryForObject(
                "select count(*) from audit_logs where created_at >= now() - interval '24 hours'", Map.of(), Integer.class));
        m.put("lastAuditAt", jdbc.queryForObject("select max(created_at) from audit_logs", Map.of(), java.sql.Timestamp.class));
        try {
            m.put("trackingEvents24h", jdbc.queryForObject(
                    "select count(*) from analytics_events where created_at >= now() - interval '24 hours'", Map.of(), Integer.class));
            m.put("lastTrackingAt", jdbc.queryForObject(
                    "select max(created_at) from analytics_events", Map.of(), java.sql.Timestamp.class));
        } catch (Exception e) {
            m.put("trackingEvents24h", null);
        }
        m.put("signups24h", jdbc.queryForObject(
                "select count(*) from app_users u where u.created_at >= now() - interval '24 hours' and " + LIVE_USER,
                Map.of(), Integer.class));
        return m;
    }
}
