package com.southgrid.demx.agent;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 数据库（DM8 EXAMDB）指标采集：JDBC 直连目标库，口径见 docs/metrics/metric-dictionary.md。
 * 失败时由调用方为指标族内每个指标生成 ERROR（value=null），绝不写 0；TPS/QPS 无基线或计数器回退时为 NO_DATA。
 */
public class DbCollector {
    // 2026-12-18 复审二轮：Agent 侧也执行与平台相同的 connectParams 白名单（纵深防御，旧数据/篡改配置不进入 JDBC URL）。
    private static final Set<String> ALLOWED_PARAM_KEYS = Set.of(
        "connecttimeout", "sockettimeout", "loginmode", "loginencrypt", "compatiblemode",
        "schema", "appname", "autocommit", "columnnameuppercase", "timezone", "time_zone");
    private static final java.util.regex.Pattern PARAM_KEY = java.util.regex.Pattern.compile("[A-Za-z][A-Za-z0-9_]{0,39}");
    private static final java.util.regex.Pattern PARAM_VALUE = java.util.regex.Pattern.compile("[A-Za-z0-9_.:+\\-/]{1,128}");
    static final int DEFAULT_CONNECT_TIMEOUT_MS = 5000;
    static final int DEFAULT_SOCKET_TIMEOUT_MS = 30000;

    public record DbTarget(long dbInstanceId, String host, int port, String username, String password,
                           String instanceName, String connectParams, Map<String, Integer> frequencies) {
        public String jdbcUrl() {
            if (!validHost(host)) {
                throw new IllegalArgumentException("invalid database host");
            }
            if (port < 1 || port > 65535) {
                throw new IllegalArgumentException("invalid database port");
            }
            String params = withTimeoutDefaults(normalizeParams(connectParams));
            return "jdbc:dm://" + host + ":" + port + (params.isEmpty() ? "" : "?" + params);
        }
    }

    /** 平台下发的 connectParams 白名单校验与规范化；非法抛 IllegalArgumentException（不拼进 URL）。 */
    static String normalizeParams(String raw) {
        if (raw == null) {
            return "";
        }
        String p = raw.trim();
        if (p.startsWith("?") || p.startsWith("&")) {
            p = p.substring(1).trim();
        }
        if (p.isEmpty()) {
            return "";
        }
        if (p.length() > 500) {
            throw new IllegalArgumentException("connectParams too long");
        }
        String[] pairs = p.split("&", -1);
        if (pairs.length > 16) {
            throw new IllegalArgumentException("too many connectParams");
        }
        Map<String, String> seen = new LinkedHashMap<>();
        StringBuilder out = new StringBuilder();
        for (String pair : pairs) {
            int eq = pair.indexOf('=');
            if (eq <= 0 || eq != pair.lastIndexOf('=')) {
                throw new IllegalArgumentException("connectParams must be key=value pairs");
            }
            String key = pair.substring(0, eq).trim();
            String value = pair.substring(eq + 1).trim();
            if (!PARAM_KEY.matcher(key).matches()) {
                throw new IllegalArgumentException("invalid connectParams key");
            }
            String lower = key.toLowerCase(java.util.Locale.ROOT);
            if (!ALLOWED_PARAM_KEYS.contains(lower)) {
                throw new IllegalArgumentException("connectParams key not allowed: " + key);
            }
            if (!PARAM_VALUE.matcher(value).matches()) {
                throw new IllegalArgumentException("invalid connectParams value for " + key);
            }
            validateParamValue(lower, key, value);
            if (seen.put(lower, value) != null) {
                throw new IllegalArgumentException("duplicate connectParams key: " + key);
            }
            if (out.length() > 0) {
                out.append('&');
            }
            out.append(key).append('=').append(value);
        }
        return out.toString();
    }

    private static void validateParamValue(String lowerKey, String key, String value) {
        switch (lowerKey) {
            case "connecttimeout":
            case "sockettimeout": {
                long n;
                try {
                    n = Long.parseLong(value);
                } catch (NumberFormatException e) {
                    throw new IllegalArgumentException(key + " must be integer milliseconds");
                }
                if (n < 1 || n > 3_600_000L) {
                    throw new IllegalArgumentException(key + " must be 1-3600000 ms");
                }
                break;
            }
            case "loginmode":
            case "loginencrypt":
            case "autocommit":
            case "columnnameuppercase":
                if (!value.matches("(?i)0|1|true|false")) {
                    throw new IllegalArgumentException(key + " must be 0/1/true/false");
                }
                break;
            case "compatiblemode":
                if (!value.matches("[0-4]")) {
                    throw new IllegalArgumentException(key + " must be 0-4");
                }
                break;
            case "schema":
                if (!value.matches("[A-Za-z_][A-Za-z0-9_$#]{0,127}")) {
                    throw new IllegalArgumentException("invalid schema name");
                }
                break;
            case "appname":
                if (!value.matches("[A-Za-z0-9_.-]{1,128}")) {
                    throw new IllegalArgumentException("invalid appName");
                }
                break;
            case "timezone":
            case "time_zone":
                if (!value.matches("[A-Za-z0-9_+/-]{1,64}")) {
                    throw new IllegalArgumentException("invalid timezone");
                }
                break;
            default:
                throw new IllegalArgumentException("connectParams key not allowed: " + key);
        }
    }

    private static boolean hasKey(String params, String key) {
        for (String pair : params.split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0 && pair.substring(0, eq).equalsIgnoreCase(key)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 未显式设置时注入默认 connectTimeout=5s、socketTimeout=30s（W1.6：JDBC 必须同时有连接超时与读写超时，
     * 避免慢/挂死连接无限占用采集槽）。显式配置的值原样保留。
     */
    static String withTimeoutDefaults(String normalized) {
        String p = normalized == null ? "" : normalized;
        // 保持调用方原有参数顺序；仅在缺失时依次追加 connectTimeout、socketTimeout（不改变已有值）。
        if (!hasKey(p, "connectTimeout")) {
            p = p.isEmpty() ? ("connectTimeout=" + DEFAULT_CONNECT_TIMEOUT_MS)
                : (p + "&connectTimeout=" + DEFAULT_CONNECT_TIMEOUT_MS);
        }
        if (!hasKey(p, "socketTimeout")) {
            p = p.isEmpty() ? ("socketTimeout=" + DEFAULT_SOCKET_TIMEOUT_MS)
                : (p + "&socketTimeout=" + DEFAULT_SOCKET_TIMEOUT_MS);
        }
        return p;
    }

    private static final class Baseline {
        long selectStat;
        long commitStat;
        long rollbackStat;
        long nanos;
    }

    private final Map<String, Baseline> baselines = new ConcurrentHashMap<>();
    private final int queryTimeoutSec;

    static {
        try {
            Class.forName("dm.jdbc.driver.DmDriver");
        } catch (ClassNotFoundException e) {
            throw new IllegalStateException("缺少 DM8 JDBC 驱动（lib/DmJdbcDriver.jar 是否在 classpath？）");
        }
    }

    public DbCollector() {
        this(5);
    }

    public DbCollector(int queryTimeoutSec) {
        this.queryTimeoutSec = queryTimeoutSec;
    }

    public List<AgentSample> collect(String family, DbTarget target) throws Exception {
        switch (family) {
            case "db.info":
                return collectInfo(target);
            case "db.stat":
                return collectStat(target);
            case "db.tablespace":
                return collectTablespace(target);
            case "db.arch":
                return collectArch(target);
            case "db.memory":
                return collectMemory(target);
            case "db.redo":
                return collectRedo(target);
            case "db.trx":
                return collectTrx(target);
            default:
                throw new IllegalArgumentException("未知指标族: " + family);
        }
    }

    private Connection connect(DbTarget t) throws SQLException {
        // R2.3：移除全局 DriverManager.setLoginTimeout；超时由 jdbcUrl 的 connectTimeout/socketTimeout 提供。
        return DriverManager.getConnection(t.jdbcUrl(), t.username(), t.password());
    }

    private Statement statement(Connection c) throws SQLException {
        Statement st = c.createStatement();
        st.setQueryTimeout(queryTimeoutSec);
        return st;
    }

    // ------------------------------------------------------------------ db.info

    private List<AgentSample> collectInfo(DbTarget t) throws SQLException {
        String fam = "db.info";
        long id = t.dbInstanceId();
        String instanceName;
        String status;
        String mode;
        String version;
        LocalDateTime startTime;
        try (Connection c = connect(t); Statement st = statement(c)) {
            try (ResultSet rs = st.executeQuery(
                "SELECT INSTANCE_NAME, STATUS$, MODE$, SVR_VERSION, START_TIME FROM V$INSTANCE")) {
                if (!rs.next()) {
                    throw new SQLException("V$INSTANCE 无返回行");
                }
                instanceName = rs.getString("INSTANCE_NAME");
                status = rs.getString("STATUS$");
                mode = rs.getString("MODE$");
                version = rs.getString("SVR_VERSION");
                Timestamp ts = rs.getTimestamp("START_TIME");
                startTime = ts == null ? null : ts.toLocalDateTime();
            }
            LocalDate expiry = null;
            try (ResultSet rs = st.executeQuery("SELECT EXPIRED_DATE FROM V$LICENSE")) {
                if (rs.next()) {
                    Timestamp ts = rs.getTimestamp(1);
                    if (ts != null) {
                        expiry = ts.toLocalDateTime().toLocalDate();
                    }
                }
            }
            List<AgentSample> out = new ArrayList<>();
            boolean open = "OPEN".equalsIgnoreCase(status == null ? "" : status.trim());
            out.add(AgentSample.okBoth(fam, "DB", id, "db.instance.open", open ? 1.0 : 0.0, status, "bool"));
            out.add(AgentSample.okText(fam, "DB", id, "db.instance.mode", mode, ""));
            out.add(AgentSample.okText(fam, "DB", id, "db.instance.version", version, ""));
            if (startTime == null) {
                out.add(AgentSample.noData(fam, "DB", id, "db.uptime_seconds", "s", "V$INSTANCE.START_TIME 为空"));
            } else {
                long sec = Math.max(0L, Duration.between(startTime, LocalDateTime.now()).toSeconds());
                out.add(AgentSample.ok(fam, "DB", id, "db.uptime_seconds", sec, "s"));
            }
            if (expiry == null) {
                out.add(AgentSample.noData(fam, "DB", id, "db.license.days_remaining", "day", "V$LICENSE.EXPIRED_DATE 为空"));
            } else {
                long days = java.time.temporal.ChronoUnit.DAYS.between(LocalDate.now(), expiry);
                out.add(AgentSample.ok(fam, "DB", id, "db.license.days_remaining", days, "day"));
            }
            return out;
        }
    }

    // ------------------------------------------------------------------ db.stat

    private List<AgentSample> collectStat(DbTarget t) throws SQLException {
        String fam = "db.stat";
        long id = t.dbInstanceId();
        long total;
        long active;
        long locks;
        long waits;
        Map<String, Long> sysstat = new LinkedHashMap<>();
        long nowNanos = System.nanoTime();
        try (Connection c = connect(t); Statement st = statement(c)) {
            total = 0;
            active = 0;
            try (ResultSet rs = st.executeQuery("SELECT STATE, COUNT(*) CNT FROM V$SESSIONS GROUP BY STATE")) {
                while (rs.next()) {
                    long cnt = rs.getLong("CNT");
                    total += cnt;
                    if ("ACTIVE".equalsIgnoreCase(rs.getString("STATE"))) {
                        active += cnt;
                    }
                }
            }
            locks = scalarLong(st, "SELECT COUNT(*) FROM V$LOCK");
            waits = scalarLong(st, "SELECT COUNT(*) FROM V$TRXWAIT");
            try (ResultSet rs = st.executeQuery("SELECT NAME, STAT_VAL FROM V$SYSSTAT WHERE NAME IN "
                + "('select statements','transaction commit count','transaction rollback count')")) {
                while (rs.next()) {
                    sysstat.put(rs.getString("NAME"), rs.getLong("STAT_VAL"));
                }
            }
        }
        long selectStat = sysstat.getOrDefault("select statements", 0L);
        long commitStat = sysstat.getOrDefault("transaction commit count", 0L);
        long rollbackStat = sysstat.getOrDefault("transaction rollback count", 0L);

        String key = t.dbInstanceId() + "|" + t.host() + "|" + t.port() + "|" + t.username();
        Baseline prev = baselines.get(key);
        String rateReason = null;
        double tps = 0;
        double qps = 0;
        boolean rateOk = false;
        if (prev == null) {
            rateReason = "首次采集，暂无速率基线";
        } else {
            long elapsedMs = (nowNanos - prev.nanos) / 1_000_000L;
            long dSelect = selectStat - prev.selectStat;
            long dCommit = commitStat - prev.commitStat;
            long dRollback = rollbackStat - prev.rollbackStat;
            if (elapsedMs < 100) {
                rateReason = "两次采集间隔过短，不计算速率";
            } else if (dSelect < 0 || dCommit < 0 || dRollback < 0) {
                rateReason = "计数器回退（实例可能重启），本次不计算速率";
            } else {
                tps = (dCommit + dRollback) * 1000.0 / elapsedMs;
                qps = dSelect * 1000.0 / elapsedMs;
                rateOk = true;
            }
        }
        Baseline nb = new Baseline();
        nb.selectStat = selectStat;
        nb.commitStat = commitStat;
        nb.rollbackStat = rollbackStat;
        nb.nanos = nowNanos;
        baselines.put(key, nb);

        List<AgentSample> out = new ArrayList<>();
        out.add(AgentSample.ok(fam, "DB", id, "db.sessions.total", total, "count"));
        out.add(AgentSample.ok(fam, "DB", id, "db.sessions.active", active, "count"));
        out.add(AgentSample.ok(fam, "DB", id, "db.locks.total", locks, "count"));
        out.add(AgentSample.ok(fam, "DB", id, "db.trx.wait_count", waits, "count"));
        if (rateOk) {
            out.add(AgentSample.ok(fam, "DB", id, "db.tps", HostCollector.round2(tps), "/s"));
            out.add(AgentSample.ok(fam, "DB", id, "db.qps", HostCollector.round2(qps), "/s"));
        } else {
            out.add(AgentSample.noData(fam, "DB", id, "db.tps", "/s", rateReason));
            out.add(AgentSample.noData(fam, "DB", id, "db.qps", "/s", rateReason));
        }
        return out;
    }

    private long scalarLong(Statement st, String sql) throws SQLException {
        try (ResultSet rs = st.executeQuery(sql)) {
            return rs.next() ? rs.getLong(1) : 0L;
        }
    }

    // ------------------------------------------------------------------ db.tablespace

    private List<AgentSample> collectTablespace(DbTarget t) throws SQLException {
        String fam = "db.tablespace";
        long id = t.dbInstanceId();
        Map<String, Integer> types = new LinkedHashMap<>();
        Map<String, Double> totals = new LinkedHashMap<>();
        Map<String, Double> frees = new LinkedHashMap<>();
        try (Connection c = connect(t); Statement st = statement(c)) {
            try (ResultSet rs = st.executeQuery("SELECT NAME, TYPE$ FROM V$TABLESPACE")) {
                while (rs.next()) {
                    types.put(rs.getString("NAME"), rs.getInt("TYPE$"));
                }
            }
            try (ResultSet rs = st.executeQuery(
                "SELECT TABLESPACE_NAME, SUM(BYTES)/1024/1024 MB FROM DBA_DATA_FILES GROUP BY TABLESPACE_NAME")) {
                while (rs.next()) {
                    totals.put(rs.getString("TABLESPACE_NAME"), rs.getDouble("MB"));
                }
            }
            try (ResultSet rs = st.executeQuery(
                "SELECT TABLESPACE_NAME, SUM(BYTES)/1024/1024 MB FROM DBA_FREE_SPACE GROUP BY TABLESPACE_NAME")) {
                while (rs.next()) {
                    frees.put(rs.getString("TABLESPACE_NAME"), rs.getDouble("MB"));
                }
            }
        }
        double sumTotal = 0;
        double sumFree = 0;
        double sumUsed = 0;
        double maxUsage = 0;
        int count = 0;
        StringBuilder summary = new StringBuilder();
        for (Map.Entry<String, Integer> e : types.entrySet()) {
            String name = e.getKey();
            if (e.getValue() != null && e.getValue() == 2) {
                continue; // TEMP 不计入使用率
            }
            double total = totals.getOrDefault(name, 0.0);
            if (total <= 0) {
                continue;
            }
            double free = frees.getOrDefault(name, 0.0);
            double used = Math.max(0.0, total - free);
            double pct = HostCollector.clampPercent(used * 100.0 / total);
            count++;
            sumTotal += total;
            sumFree += free;
            sumUsed += used;
            maxUsage = Math.max(maxUsage, pct);
            if (summary.length() > 0) {
                summary.append(", ");
            }
            summary.append(name).append(' ').append(HostCollector.round2(pct)).append('%');
        }
        List<AgentSample> out = new ArrayList<>();
        if (count == 0) {
            String reason = "没有可用的非临时表空间数据";
            for (String m : Metrics.metricsOf(fam)) {
                out.add(AgentSample.noData(fam, "DB", id, m, unitOf(m), reason));
            }
            return out;
        }
        double overall = HostCollector.clampPercent(sumUsed * 100.0 / sumTotal);
        String text = summary.length() > 480 ? summary.substring(0, 480) : summary.toString();
        out.add(AgentSample.okBoth(fam, "DB", id, "db.tablespace.usage_percent", HostCollector.round2(overall), text, "%"));
        out.add(AgentSample.okBoth(fam, "DB", id, "db.tablespace.max_usage_percent", HostCollector.round2(maxUsage), text, "%"));
        out.add(AgentSample.ok(fam, "DB", id, "db.tablespace.total_mb", HostCollector.round2(sumTotal), "MB"));
        out.add(AgentSample.ok(fam, "DB", id, "db.tablespace.used_mb", HostCollector.round2(sumUsed), "MB"));
        out.add(AgentSample.ok(fam, "DB", id, "db.tablespace.free_mb", HostCollector.round2(sumFree), "MB"));
        out.add(AgentSample.ok(fam, "DB", id, "db.tablespace.count", count, "count"));
        return out;
    }

    private static String unitOf(String metric) {
        switch (metric) {
            case "db.tablespace.usage_percent":
            case "db.tablespace.max_usage_percent":
                return "%";
            case "db.tablespace.total_mb":
            case "db.tablespace.used_mb":
            case "db.tablespace.free_mb":
                return "MB";
            case "db.tablespace.count":
                return "count";
            default:
                return "";
        }
    }

    // ------------------------------------------------------------------ db.arch

    private List<AgentSample> collectArch(DbTarget t) throws SQLException {
        String fam = "db.arch";
        long id = t.dbInstanceId();
        String archMode;
        long archived;
        try (Connection c = connect(t); Statement st = statement(c)) {
            try (ResultSet rs = st.executeQuery("SELECT ARCH_MODE FROM V$DATABASE")) {
                if (!rs.next()) {
                    throw new SQLException("V$DATABASE 无返回行");
                }
                archMode = rs.getString("ARCH_MODE");
            }
            archived = scalarLong(st, "SELECT COUNT(*) FROM V$ARCHIVED_LOG");
        }
        boolean enabled = "Y".equalsIgnoreCase(archMode == null ? "" : archMode.trim());
        List<AgentSample> out = new ArrayList<>();
        out.add(AgentSample.okText(fam, "DB", id, "db.archive.mode", archMode, ""));
        out.add(AgentSample.ok(fam, "DB", id, "db.archive.enabled", enabled ? 1.0 : 0.0, "bool"));
        out.add(AgentSample.ok(fam, "DB", id, "db.archived_log.count", archived, "count"));
        return out;
    }

    // ------------------------------------------------------------------ helpers

    // ------------------------------------------------------------------ db.memory（W1.4）

    /**
     * 数据库内存/缓冲池（W1.4，真实 DM8 实测口径见 docs/metrics/w1-metric-spec.md）：
     * <ul>
     *   <li>buffer_pool_mb：V$BUFFERPOOL 按 NAME 去重后 N_TOTAL_PAGES×PAGE_SIZE 合计（MB）。
     *       实机同一 NAME（如 NORMAL）有多行共享同页数，直接 SUM 会重复计；故每 NAME 取 MAX(N_TOTAL_PAGES)。</li>
     *   <li>buffer_pool_free_mb：同一去重口径的 FREE×PAGE_SIZE 合计（空缓冲页）。</li>
     *   <li>buffer_pool_hit_percent：每个 NAME 取逻辑读/物理读最大值汇总，
     *       hit = (1 - Σ物理读/Σ逻辑读)×100（仅逻辑读>0 的池；无逻辑读样本 → NO_DATA）。</li>
     *   <li>pool_used_mb = Σ V$MEM_POOL.DATA_SIZE（数据区占用，不是 OS RSS）；pool_total_mb =
     *       Σ V$MEM_POOL.TOTAL_SIZE；pool_used_percent = DATA_SIZE/TOTAL_SIZE×100（TOTAL_SIZE>0）。</li>
     * </ul>
     * 查询失败（连接/权限/视图不存在）由调用方转换为整族 ERROR；视图为空/分母为 0 → 对应指标 NO_DATA，不写 0。
     */
    private List<AgentSample> collectMemory(DbTarget t) throws SQLException {
        String fam = "db.memory";
        long id = t.dbInstanceId();
        List<AgentSample> out = new ArrayList<>();
        try (Connection c = connect(t); Statement st = statement(c)) {
            boolean bpOk = false;
            double bpMb = 0;
            double bpFreeMb = 0;
            long logic = 0;
            long phys = 0;
            boolean hasLogic = false;
            Map<String, long[]> byName = new LinkedHashMap<>();
            try (ResultSet rs = st.executeQuery(
                "SELECT NAME, N_TOTAL_PAGES, PAGE_SIZE, FREE, N_LOGIC_READS, N_PHY_READS64 FROM V$BUFFERPOOL")) {
                while (rs.next()) {
                    String name = rs.getString("NAME");
                    long pages = rs.getLong("N_TOTAL_PAGES");
                    long ps = rs.getLong("PAGE_SIZE");
                    long free = rs.getLong("FREE");
                    long lr = rs.getLong("N_LOGIC_READS");
                    // 审批整改：NULL 计数不能当作真实的 0 参与命中率计算（否则空/未初始化池被误算）。
                    if (rs.wasNull()) {
                        lr = -1;
                    }
                    long pr = rs.getLong("N_PHY_READS64");
                    if (rs.wasNull()) {
                        pr = -1;
                    }
                    if (pages <= 0 || ps <= 0) {
                        continue;
                    }
                    long[] cur = byName.get(name);
                    if (cur == null || pages > cur[0]) {
                        byName.put(name, new long[] {pages, ps, free, lr, pr});
                    } else if (lr > cur[3]) {
                        cur[3] = lr;
                        cur[4] = pr;
                    }
                }
            }
            for (long[] v : byName.values()) {
                bpOk = true;
                bpMb += v[0] * (double) v[1] / 1024.0 / 1024.0;
                bpFreeMb += Math.min(v[2], v[0]) * (double) v[1] / 1024.0 / 1024.0;
                if (v[3] > 0 && v[4] >= 0) {
                    hasLogic = true;
                    logic += v[3];
                    phys += v[4];
                }
            }
            if (!bpOk) {
                out.add(AgentSample.noData(fam, "DB", id, "db.memory.buffer_pool_mb", "MB", "V$BUFFERPOOL 无可用行"));
                out.add(AgentSample.noData(fam, "DB", id, "db.memory.buffer_pool_free_mb", "MB", "V$BUFFERPOOL 无可用行"));
                out.add(AgentSample.noData(fam, "DB", id, "db.memory.buffer_pool_hit_percent", "%", "V$BUFFERPOOL 无可用行"));
            } else {
                out.add(AgentSample.ok(fam, "DB", id, "db.memory.buffer_pool_mb", HostCollector.round2(bpMb), "MB"));
                out.add(AgentSample.ok(fam, "DB", id, "db.memory.buffer_pool_free_mb", HostCollector.round2(bpFreeMb), "MB"));
                if (!hasLogic) {
                    out.add(AgentSample.noData(fam, "DB", id, "db.memory.buffer_pool_hit_percent", "%",
                        "缓冲池无逻辑读计数，无法计算命中率"));
                } else {
                    // 审批整改：与 DM8 自带 RAT_HIT 口径一致 = 逻辑读 /(逻辑读 + 物理读)，
                    // 低命中率下不会出现 (1-phys/logic) 的负值被裁剪成 0 的偏差。
                    double hit = (double) logic / ((double) logic + (double) phys) * 100.0;
                    out.add(AgentSample.ok(fam, "DB", id, "db.memory.buffer_pool_hit_percent",
                        HostCollector.round2(Math.max(0.0, Math.min(100.0, hit))), "%"));
                }
            }

            double totalMb = 0;
            double usedMb = 0;
            boolean memOk = false;
            try (ResultSet rs = st.executeQuery("SELECT TOTAL_SIZE, DATA_SIZE FROM V$MEM_POOL")) {
                while (rs.next()) {
                    double total = rs.getDouble("TOTAL_SIZE");
                    boolean totalNull = rs.wasNull();
                    double data = rs.getDouble("DATA_SIZE");
                    boolean dataNull = rs.wasNull();
                    if (totalNull || dataNull || total < 0 || data < 0) {
                        continue;
                    }
                    memOk = true;
                    totalMb += total / 1048576.0;
                    usedMb += data / 1048576.0;
                }
            }
            if (!memOk || totalMb <= 0) {
                String reason = !memOk ? "V$MEM_POOL 无可用行" : "V$MEM_POOL.TOTAL_SIZE 合计为 0";
                out.add(AgentSample.noData(fam, "DB", id, "db.memory.pool_used_mb", "MB", reason));
                out.add(AgentSample.noData(fam, "DB", id, "db.memory.pool_total_mb", "MB", reason));
                out.add(AgentSample.noData(fam, "DB", id, "db.memory.pool_used_percent", "%", reason));
            } else {
                double pct = Math.max(0.0, Math.min(100.0, usedMb * 100.0 / totalMb));
                out.add(AgentSample.ok(fam, "DB", id, "db.memory.pool_used_mb", HostCollector.round2(usedMb), "MB"));
                out.add(AgentSample.ok(fam, "DB", id, "db.memory.pool_total_mb", HostCollector.round2(totalMb), "MB"));
                out.add(AgentSample.ok(fam, "DB", id, "db.memory.pool_used_percent", HostCollector.round2(pct), "%"));
            }
        }
        return out;
    }

    // ------------------------------------------------------------------ db.redo（W1.4）

    /**
     * 重做日志空间（W1.4 实测口径）：V$RLOG.TOTAL_SPACE 为固定总空间（字节），FREE_SPACE 随重做写入减少
     * （已在 EXAMDB 用 2×2000 行插入验证 FREE_SPACE 由 804855808 降到 803590144，TOTAL_SPACE 不变）。
     * used = TOTAL_SPACE − FREE_SPACE；free = FREE_SPACE（钳制在 [0,total] 保持 total=used+free）；
     * usage_percent = used/total×100。无行 / TOTAL_SPACE<=0 → 整族 NO_DATA。
     * 说明：不提供“切换次数”指标（实机 V$SYSSTAT 无 log switch 计数），用日志使用率口径。
     */
    private List<AgentSample> collectRedo(DbTarget t) throws SQLException {
        String fam = "db.redo";
        long id = t.dbInstanceId();
        double totalMb = 0;
        double usedMb = 0;
        double freeMb = 0;
        boolean ok = false;
        try (Connection c = connect(t); Statement st = statement(c)) {
            try (ResultSet rs = st.executeQuery("SELECT TOTAL_SPACE, FREE_SPACE FROM V$RLOG")) {
                if (rs.next()) {
                    double total = rs.getDouble("TOTAL_SPACE");
                    boolean totalNull = rs.wasNull();
                    double free = rs.getDouble("FREE_SPACE");
                    boolean freeNull = rs.wasNull();
                    // 审批整改：FREE_SPACE 为 NULL 时不能按 0 处理（会误报 used=total / 100% 占用），
                    // 归为无数据（整族 NO_DATA），不造 100% 占用。
                    if (!totalNull && !freeNull && total > 0) {
                        double freeClamped = Math.max(0.0, Math.min(total, free));
                        double used = Math.max(0.0, Math.min(total, total - freeClamped));
                        totalMb = total / 1048576.0;
                        usedMb = used / 1048576.0;
                        freeMb = freeClamped / 1048576.0;
                        ok = true;
                    }
                }
            }
        }
        List<AgentSample> out = new ArrayList<>();
        if (!ok) {
            String reason = "V$RLOG 无可用行或 TOTAL_SPACE<=0";
            out.add(AgentSample.noData(fam, "DB", id, "db.redo.total_mb", "MB", reason));
            out.add(AgentSample.noData(fam, "DB", id, "db.redo.used_mb", "MB", reason));
            out.add(AgentSample.noData(fam, "DB", id, "db.redo.free_mb", "MB", reason));
            out.add(AgentSample.noData(fam, "DB", id, "db.redo.usage_percent", "%", reason));
            return out;
        }
        out.add(AgentSample.ok(fam, "DB", id, "db.redo.total_mb", HostCollector.round2(totalMb), "MB"));
        out.add(AgentSample.ok(fam, "DB", id, "db.redo.used_mb", HostCollector.round2(usedMb), "MB"));
        out.add(AgentSample.ok(fam, "DB", id, "db.redo.free_mb", HostCollector.round2(freeMb), "MB"));
        out.add(AgentSample.ok(fam, "DB", id, "db.redo.usage_percent", HostCollector.round2(usedMb * 100.0 / totalMb), "%"));
        return out;
    }

    // ------------------------------------------------------------------ db.trx（W1.4）

    /**
     * 事务/锁（W1.4）：active_count = V$TRX 行数（DM8 V$TRX 显示当前活动事务；实机仅当前会话 1 行 ACTIVE）；
     * deadlock_count = V$SYSSTAT('transaction deadlock count')，实例启动以来的累计死锁次数（单调计数器）。
     * 等待事务沿用既有 db.stat 族 db.trx.wait_count（V$TRXWAIT 行数），新族不重复定义。
     */
    private List<AgentSample> collectTrx(DbTarget t) throws SQLException {
        String fam = "db.trx";
        long id = t.dbInstanceId();
        List<AgentSample> out = new ArrayList<>();
        try (Connection c = connect(t); Statement st = statement(c)) {
            Long active = null;
            try (ResultSet rs = st.executeQuery("SELECT COUNT(*) CNT FROM V$TRX WHERE STATUS='ACTIVE'")) {
                if (rs.next()) {
                    active = rs.getLong("CNT");
                }
            }
            if (active == null) {
                out.add(AgentSample.noData(fam, "DB", id, "db.trx.active_count", "count", "V$TRX 无返回行"));
            } else {
                out.add(AgentSample.ok(fam, "DB", id, "db.trx.active_count", active, "count"));
            }
            Long deadlock = null;
            try (ResultSet rs = st.executeQuery(
                "SELECT STAT_VAL FROM V$SYSSTAT WHERE NAME='transaction deadlock count'")) {
                if (rs.next()) {
                    deadlock = rs.getLong("STAT_VAL");
                }
            }
            if (deadlock == null) {
                out.add(AgentSample.noData(fam, "DB", id, "db.trx.deadlock_count", "count",
                    "V$SYSSTAT 缺少 transaction deadlock count"));
            } else {
                out.add(AgentSample.ok(fam, "DB", id, "db.trx.deadlock_count", deadlock, "count"));
            }
        }
        return out;
    }

    public void retainBaselines(Set<Long> validDbInstanceIds) {
        Set<String> prefix = new LinkedHashSet<>();
        for (Long id : validDbInstanceIds) {
            prefix.add(id + "|");
        }
        baselines.keySet().removeIf(k -> {
            for (String p : prefix) {
                if (k.startsWith(p)) {
                    return false;
                }
            }
            return true;
        });
    }

    public static String describe(Throwable t) {
        StringBuilder sb = new StringBuilder();
        Set<String> seen = new LinkedHashSet<>();
        Throwable cur = t;
        int depth = 0;
        while (cur != null && depth < 5) {
            String msg = cur.getMessage();
            if (msg != null && !msg.isBlank()) {
                String s = cur.getClass().getSimpleName() + ": " + msg.trim().replaceAll("\\s+", " ");
                if (seen.add(s)) {
                    if (sb.length() > 0) {
                        sb.append(" | ");
                    }
                    sb.append(s);
                }
            }
            cur = cur.getCause();
            depth++;
        }
        if (sb.length() == 0) {
            sb.append(t.getClass().getSimpleName());
        }
        return sb.length() > 800 ? sb.substring(0, 800) : sb.toString();
    }

    public static Connection openTestConnection(String host, int port, String username, String password,
                                                String connectParams) throws SQLException {
        if (!validHost(host)) {
            throw new SQLException("invalid database host");
        }
        if (port < 1 || port > 65535) {
            throw new SQLException("invalid database port");
        }
        String params;
        try {
            params = withTimeoutDefaults(normalizeParams(connectParams));
        } catch (IllegalArgumentException e) {
            throw new SQLException("invalid connectParams: " + e.getMessage());
        }
        try {
            Class.forName("dm.jdbc.driver.DmDriver");
        } catch (ClassNotFoundException e) {
            throw new IllegalStateException("缺少 DM8 JDBC 驱动");
        }
        return DriverManager.getConnection("jdbc:dm://" + host + ":" + port + (params.isEmpty() ? "" : "?" + params),
            username, password);
    }

    /**
     * 2026-12-18 复审：Agent 侧再做一次 host 校验（IPv4 或 RFC-1123 主机名），
     * 防止平台侧漏校验的旧数据把 URL 元字符（? & / : ; 等）带进 JDBC URL。
     */
    static boolean validHost(String host) {
        if (host == null) {
            return false;
        }
        String v = host.trim();
        if (v.isEmpty() || v.length() > 253 || !v.equals(host) || v.endsWith(".") || v.startsWith(".")) {
            return false;
        }
        for (int i = 0; i < v.length(); i++) {
            char c = v.charAt(i);
            if (!((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '.' || c == '-')) {
                return false;
            }
        }
        for (String label : v.split("\\.", -1)) {
            if (label.isEmpty() || label.length() > 63 || label.startsWith("-") || label.endsWith("-")) {
                return false;
            }
        }
        boolean allNumeric = true;
        for (String label : v.split("\\.", -1)) {
            if (!label.matches("[0-9]+")) {
                allNumeric = false;
                break;
            }
        }
        if (allNumeric || v.split("\\.", -1)[v.split("\\.", -1).length - 1].matches("[0-9]+")) {
            // 全数字/数字顶级标签不是合法主机名（挡住 999.999.999.999、0177.0.0.1 等；合法 IPv4 走数值校验）
            return validIpv4(v);
        }
        return true;
    }

    private static boolean validIpv4(String v) {
        String[] parts = v.split("\\.", -1);
        if (parts.length != 4) {
            return false;
        }
        for (String part : parts) {
            if (!part.matches("0|[1-9][0-9]{0,2}")) {
                return false;
            }
            if (Integer.parseInt(part) > 255) {
                return false;
            }
        }
        return true;
    }
}
