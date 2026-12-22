package com.southgrid.demx.service;

import com.southgrid.demx.common.TimeService;
import com.southgrid.demx.config.DemxProperties;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * W3.1 系统状态（仅管理员可见；不返回任何密钥）。数据来自真实查询；未接入/不可用的项明确标注，
 * 不以 0 或“绿色”冒充成功。
 */
@Service
public class SystemStatusService {
    private final JdbcTemplate jdbc;
    private final PermissionService permissions;
    private final TimeService times;
    private final DemxProperties props;
    private final long startedAt = System.currentTimeMillis();
    /** R3.3：审计异步队列统计（可选项，旧单测无此依赖时为 null）。 */
    private AuditService auditService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setAuditService(AuditService auditService) {
        this.auditService = auditService;
    }

    public SystemStatusService(JdbcTemplate jdbc, PermissionService permissions, TimeService times,
                               DemxProperties props) {
        this.jdbc = jdbc;
        this.permissions = permissions;
        this.times = times;
        this.props = props;
    }

    public Map<String, Object> status() {
        permissions.requireSuperAdmin(PermissionCatalog.SYSTEM_CONFIG);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("serverTime", times.isoNow());
        out.put("uptimeSec", (System.currentTimeMillis() - startedAt) / 1000L);
        out.put("platformVersion", "0.1.0");

        // database
        Map<String, Object> db = new LinkedHashMap<>();
        try {
            Integer one = jdbc.queryForObject("SELECT 1 FROM DUAL", Integer.class);
            db.put("connected", one != null && one == 1);
        } catch (RuntimeException e) {
            db.put("connected", false);
            db.put("error", "数据库连接失败");
        }
        try {
            List<String> versions = jdbc.queryForList("SELECT VERSION FROM SCHEMA_VERSION ORDER BY VERSION", String.class);
            db.put("schemaVersion", versions.isEmpty() ? null : versions.get(versions.size() - 1));
            db.put("migrationCount", versions.size());
            db.put("schemaVersions", versions);
            Integer tables = jdbc.queryForObject("SELECT COUNT(*) FROM USER_TABLES WHERE TABLE_NAME NOT LIKE 'OLD_DEMX_%'", Integer.class);
            db.put("tableCount", tables);
        } catch (RuntimeException e) {
            db.put("schemaVersion", null);
            db.put("error", db.getOrDefault("error", "无法读取 schema 版本"));
        }
        out.put("database", db);

        // agents
        Map<String, Object> agents = new LinkedHashMap<>();
        try {
            Map<String, Object> row = jdbc.queryForMap("SELECT COUNT(*) AS TOTAL, SUM(CASE WHEN STATUS='ONLINE' THEN 1 ELSE 0 END) AS ONLINE "
                + "FROM AGENT_NODE");
            int total = row.get("TOTAL") == null ? 0 : ((Number) row.get("TOTAL")).intValue();
            int online = row.get("ONLINE") == null ? 0 : ((Number) row.get("ONLINE")).intValue();
            agents.put("total", total);
            agents.put("online", online);
            agents.put("offline", total - online);
            agents.put("versionDistribution", jdbc.queryForList(
                "SELECT VERSION AS VERSION, COUNT(*) AS CNT FROM AGENT_NODE GROUP BY VERSION"));
        } catch (RuntimeException e) {
            agents.put("error", "无法读取 Agent 状态");
        }
        out.put("agents", agents);

        // background jobs: last run from JOB_RUN_LOG + lease rows
        List<Map<String, Object>> jobs = new ArrayList<>();
        try {
            Map<String, Map<String, Object>> byJob = new LinkedHashMap<>();
            // W3 审计整改 P0-4：有界查询（ROWNUM 限制在 SQL），不再全表 ORDER BY 拉进 JVM。
            List<Map<String, Object>> logs = jdbc.queryForList(
                "SELECT * FROM (SELECT JOB_NAME, STATUS, STARTED_AT, FINISHED_AT, MESSAGE FROM JOB_RUN_LOG "
                    + "ORDER BY ID DESC) WHERE ROWNUM <= 500");
            int scanned = 0;
            for (Map<String, Object> l : logs) {
                if (++scanned > 500) {
                    break;
                }
                String name = String.valueOf(l.get("JOB_NAME"));
                Map<String, Object> j = byJob.computeIfAbsent(name, k -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("jobName", k);
                    return m;
                });
                if (!j.containsKey("lastSuccessAt") && "SUCCESS".equals(l.get("STATUS"))) {
                    j.put("lastSuccessAt", iso(l.get("FINISHED_AT")));
                }
                if (!j.containsKey("lastFailureAt") && "FAILURE".equals(l.get("STATUS"))) {
                    j.put("lastFailureAt", iso(l.get("FINISHED_AT")));
                    j.put("lastFailureMessage", l.get("MESSAGE"));
                }
                j.putIfAbsent("lastStatus", l.get("STATUS"));
                j.putIfAbsent("lastRunAt", iso(l.get("FINISHED_AT")));
            }
            jobs.addAll(byJob.values());
        } catch (RuntimeException e) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("jobName", "job_run_log");
            m.put("lastStatus", "UNAVAILABLE");
            jobs.add(m);
        }
        try {
            for (Map<String, Object> lease : jdbc.queryForList(
                "SELECT JOB_NAME, OWNER, LEASE_UNTIL, UPDATED_AT FROM JOB_LEASE ORDER BY JOB_NAME")) {
                String name = String.valueOf(lease.get("JOB_NAME"));
                Map<String, Object> target = null;
                for (Map<String, Object> j : jobs) {
                    if (name.equals(j.get("jobName"))) {
                        target = j;
                        break;
                    }
                }
                if (target == null) {
                    target = new LinkedHashMap<>();
                    target.put("jobName", name);
                    jobs.add(target);
                }
                target.put("leaseOwner", lease.get("OWNER"));
                target.put("leaseUntil", iso(lease.get("LEASE_UNTIL")));
            }
        } catch (RuntimeException ignored) {
        }
        out.put("jobs", jobs);

        // last times (real data; null when none)
        Map<String, Object> last = new LinkedHashMap<>();
        try {
            last.put("lastRollupAt", iso(maxTimestamp("SELECT MAX(UPDATED_AT) FROM METRIC_ROLLUP")));
        } catch (RuntimeException e) {
            last.put("lastRollupAt", null);
        }
        try {
            last.put("lastNotificationSentAt", iso(maxTimestamp("SELECT MAX(SENT_AT) FROM NOTIFY_RECORD")));
        } catch (RuntimeException e) {
            last.put("lastNotificationSentAt", null);
        }
        try {
            last.put("lastDeepSnapshotAt", iso(maxTimestamp("SELECT MAX(COLLECTED_AT) FROM DB_DEEP_SNAPSHOT")));
        } catch (RuntimeException e) {
            last.put("lastDeepSnapshotAt", null);
        }
        try {
            last.put("lastInspectionAt", iso(maxTimestamp("SELECT MAX(FINISHED_AT) FROM INSPECT_RUN")));
        } catch (RuntimeException e) {
            last.put("lastInspectionAt", null);
        }
        try {
            last.put("lastInspectionRun", lastInspectionRun());
        } catch (RuntimeException e) {
            last.put("lastInspectionRun", null);
        }
        out.put("lastTimes", last);

        // local storage summary (non-sensitive)
        Map<String, Object> storage = new LinkedHashMap<>();
        try {
            Path root = Paths.get(props.getDataDir()).toAbsolutePath().normalize();
            storage.put("dataDirConfigured", true);
            Files.createDirectories(root);
            storage.put("totalBytes", Files.getFileStore(root).getTotalSpace());
            storage.put("usableBytes", Files.getFileStore(root).getUsableSpace());
            storage.put("usedBytes", Files.getFileStore(root).getTotalSpace() - Files.getFileStore(root).getUsableSpace());
            long[] usage = new long[2];
            try (var stream = Files.walk(root, 6)) {
                stream.filter(Files::isRegularFile).forEach(p -> {
                    try {
                        if (usage[0] < 50000) {
                            usage[0]++;
                            usage[1] += Files.size(p);
                        }
                    } catch (IOException ignored) {
                    }
                });
            } catch (IOException ignored) {
            }
            storage.put("dataFiles", usage[0]);
            storage.put("dataBytes", usage[1]);
        } catch (IOException | RuntimeException e) {
            storage.put("dataDirConfigured", false);
            storage.put("error", "无法读取存储使用情况");
        }
        out.put("storage", storage);
        if (auditService != null) {
            out.put("auditQueue", auditService.statistics());
        }
        return out;
    }

    private LocalDateTime maxTimestamp(String sql) {
        Object o = jdbc.queryForObject(sql, Object.class);
        if (o instanceof java.sql.Timestamp ts) {
            return ts.toLocalDateTime();
        }
        return null;
    }

    private Map<String, Object> lastInspectionRun() {
        List<Map<String, Object>> rows = jdbc.queryForList(
            "SELECT * FROM (SELECT ID, STATUS, SUMMARY, STARTED_AT, FINISHED_AT FROM INSPECT_RUN ORDER BY ID DESC) "
                + "WHERE ROWNUM <= 1");
        if (rows.isEmpty()) {
            return null;
        }
        Map<String, Object> r = rows.get(0);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", r.get("ID"));
        m.put("status", r.get("STATUS"));
        m.put("summary", r.get("SUMMARY"));
        m.put("startedAt", iso(r.get("STARTED_AT")));
        m.put("finishedAt", iso(r.get("FINISHED_AT")));
        return m;
    }

    private String iso(Object ts) {
        if (ts == null) {
            return null;
        }
        if (ts instanceof java.sql.Timestamp t) {
            return times.iso(t.toLocalDateTime());
        }
        if (ts instanceof LocalDateTime ldt) {
            return times.iso(ldt);
        }
        return String.valueOf(ts);
    }
}