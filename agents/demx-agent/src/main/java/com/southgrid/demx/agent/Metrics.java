package com.southgrid.demx.agent;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Agent 侧指标清单（与平台端 com.southgrid.demx.model.MetricCatalog、docs/metrics/metric-dictionary.md 一致）。 */
public final class Metrics {
    public static final String HOST_FAMILY = "host.stat";
    public static final String PROCESS_FAMILY = "process.stat";
    public static final List<String> PROCESS_METRICS = List.of("process.exists",
        "process.cpu.usage_percent", "process.memory.usage_percent", "process.threads", "process.uptime_seconds");
    public static final List<String> DB_FAMILIES = List.of("db.info", "db.stat", "db.tablespace", "db.arch",
        "db.memory", "db.redo", "db.trx");

    public static final List<String> HOST_METRICS = List.of(
        "host.cpu.usage_percent", "host.memory.usage_percent", "host.swap.usage_percent",
        "host.disk.usage_percent", "host.load.1m", "host.load.5m", "host.load.15m",
        "host.net.rx_kbps", "host.net.tx_kbps", "host.disk.read_kbps", "host.disk.write_kbps",
        "host.uptime_seconds", "host.disk.read_wait_ms_per_op", "host.disk.write_wait_ms_per_op");

    private static final Map<String, List<String>> FAMILY_METRICS = new LinkedHashMap<>();

    static {
        FAMILY_METRICS.put(HOST_FAMILY, HOST_METRICS);
        FAMILY_METRICS.put("db.info", List.of(
            "db.instance.open", "db.instance.mode", "db.instance.version", "db.uptime_seconds",
            "db.license.days_remaining"));
        FAMILY_METRICS.put("db.stat", List.of(
            "db.sessions.total", "db.sessions.active", "db.tps", "db.qps", "db.locks.total",
            "db.trx.wait_count"));
        FAMILY_METRICS.put("db.tablespace", List.of(
            "db.tablespace.usage_percent", "db.tablespace.max_usage_percent", "db.tablespace.total_mb",
            "db.tablespace.used_mb", "db.tablespace.free_mb", "db.tablespace.count"));
        FAMILY_METRICS.put("db.arch", List.of(
            "db.archive.mode", "db.archive.enabled", "db.archived_log.count"));
        FAMILY_METRICS.put("db.memory", List.of(
            "db.memory.buffer_pool_mb", "db.memory.buffer_pool_free_mb", "db.memory.buffer_pool_hit_percent",
            "db.memory.pool_used_mb", "db.memory.pool_total_mb", "db.memory.pool_used_percent"));
        FAMILY_METRICS.put("db.redo", List.of(
            "db.redo.total_mb", "db.redo.used_mb", "db.redo.free_mb", "db.redo.usage_percent"));
        FAMILY_METRICS.put("db.trx", List.of(
            "db.trx.active_count", "db.trx.deadlock_count"));
        FAMILY_METRICS.put(PROCESS_FAMILY, PROCESS_METRICS);
    }

    private static final Map<String, String> UNITS = new LinkedHashMap<>();

    static {
        UNITS.put("host.cpu.usage_percent", "%");
        UNITS.put("host.memory.usage_percent", "%");
        UNITS.put("host.swap.usage_percent", "%");
        UNITS.put("host.disk.usage_percent", "%");
        UNITS.put("host.load.1m", "count");
        UNITS.put("host.load.5m", "count");
        UNITS.put("host.load.15m", "count");
        UNITS.put("host.net.rx_kbps", "kbit/s");
        UNITS.put("host.net.tx_kbps", "kbit/s");
        UNITS.put("host.disk.read_kbps", "KB/s");
        UNITS.put("host.disk.write_kbps", "KB/s");
        UNITS.put("host.uptime_seconds", "s");
        UNITS.put("host.disk.read_wait_ms_per_op", "ms/op");
        UNITS.put("host.disk.write_wait_ms_per_op", "ms/op");
        UNITS.put("db.instance.open", "bool");
        UNITS.put("db.instance.mode", "");
        UNITS.put("db.instance.version", "");
        UNITS.put("db.uptime_seconds", "s");
        UNITS.put("db.license.days_remaining", "day");
        UNITS.put("db.sessions.total", "count");
        UNITS.put("db.sessions.active", "count");
        UNITS.put("db.tps", "/s");
        UNITS.put("db.qps", "/s");
        UNITS.put("db.locks.total", "count");
        UNITS.put("db.trx.wait_count", "count");
        UNITS.put("db.tablespace.usage_percent", "%");
        UNITS.put("db.tablespace.max_usage_percent", "%");
        UNITS.put("db.tablespace.total_mb", "MB");
        UNITS.put("db.tablespace.used_mb", "MB");
        UNITS.put("db.tablespace.free_mb", "MB");
        UNITS.put("db.tablespace.count", "count");
        UNITS.put("db.archive.mode", "");
        UNITS.put("db.archive.enabled", "bool");
        UNITS.put("db.archived_log.count", "count");
        UNITS.put("db.memory.buffer_pool_mb", "MB");
        UNITS.put("db.memory.buffer_pool_free_mb", "MB");
        UNITS.put("db.memory.buffer_pool_hit_percent", "%");
        UNITS.put("db.memory.pool_used_mb", "MB");
        UNITS.put("db.memory.pool_total_mb", "MB");
        UNITS.put("db.memory.pool_used_percent", "%");
        UNITS.put("db.redo.total_mb", "MB");
        UNITS.put("db.redo.used_mb", "MB");
        UNITS.put("db.redo.free_mb", "MB");
        UNITS.put("db.redo.usage_percent", "%");
        UNITS.put("db.trx.active_count", "count");
        UNITS.put("db.trx.deadlock_count", "count");
        UNITS.put("process.exists", "bool");
        UNITS.put("process.cpu.usage_percent", "%");
        UNITS.put("process.memory.usage_percent", "%");
        UNITS.put("process.threads", "count");
        UNITS.put("process.uptime_seconds", "s");
    }

    private Metrics() {
    }

    public static String unitOf(String metric) {
        return UNITS.getOrDefault(metric, "");
    }

    public static boolean isProcessMetric(String metric) {
        return PROCESS_METRICS.contains(metric);
    }

    public static List<String> metricsOf(String family) {
        return FAMILY_METRICS.getOrDefault(family, List.of());
    }

    public static int defaultDbFreq(String key) {
        switch (key) {
            case "gather_db_info_freq":
                return 60;
            case "gather_db_stat_freq":
                return 60;
            case "gather_db_tablespace_freq":
                return 600;
            case "gather_db_arch_freq":
                return 60;
            case "gather_db_memory_freq":
                return 60;
            case "gather_db_redo_freq":
                return 60;
            case "gather_db_trx_freq":
                return 60;
            default:
                return 60;
        }
    }

    public static String freqKeyOf(String family) {
        switch (family) {
            case "db.info":
                return "gather_db_info_freq";
            case "db.stat":
                return "gather_db_stat_freq";
            case "db.tablespace":
                return "gather_db_tablespace_freq";
            case "db.arch":
                return "gather_db_arch_freq";
            case "db.memory":
                return "gather_db_memory_freq";
            case "db.redo":
                return "gather_db_redo_freq";
            case "db.trx":
                return "gather_db_trx_freq";
            default:
                return null;
        }
    }
}
