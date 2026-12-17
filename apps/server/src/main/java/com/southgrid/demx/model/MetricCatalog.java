package com.southgrid.demx.model;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * W0-B 指标字典（与 docs/metrics/metric-dictionary.md 一致）。
 * 平台入库时据此校验 metric 与 family 的归属；新增指标需同步维护。
 */
public final class MetricCatalog {
    private static final Map<String, List<String>> FAMILIES = new LinkedHashMap<>();

    static {
        FAMILIES.put("host.stat", List.of(
            "host.cpu.usage_percent", "host.memory.usage_percent", "host.swap.usage_percent",
            "host.disk.usage_percent", "host.load.1m", "host.load.5m", "host.load.15m",
            "host.net.rx_kbps", "host.net.tx_kbps", "host.disk.read_kbps", "host.disk.write_kbps",
            "host.uptime_seconds"));
        FAMILIES.put("db.info", List.of(
            "db.instance.open", "db.instance.mode", "db.instance.version", "db.uptime_seconds",
            "db.license.days_remaining"));
        FAMILIES.put("db.stat", List.of(
            "db.sessions.total", "db.sessions.active", "db.tps", "db.qps", "db.locks.total",
            "db.trx.wait_count"));
        FAMILIES.put("db.tablespace", List.of(
            "db.tablespace.usage_percent", "db.tablespace.max_usage_percent", "db.tablespace.total_mb",
            "db.tablespace.used_mb", "db.tablespace.free_mb", "db.tablespace.count"));
        FAMILIES.put("db.arch", List.of(
            "db.archive.mode", "db.archive.enabled", "db.archived_log.count"));
    }

    private MetricCatalog() {
    }

    public static Set<String> families() {
        return FAMILIES.keySet();
    }

    public static List<String> metricsOf(String family) {
        return FAMILIES.getOrDefault(family, List.of());
    }

    /** 返回 metric 所属 family；未知指标返回 null。 */
    public static String familyOf(String metric) {
        for (Map.Entry<String, List<String>> e : FAMILIES.entrySet()) {
            if (e.getValue().contains(metric)) {
                return e.getKey();
            }
        }
        return null;
    }

    public static Set<String> allMetrics() {
        Set<String> all = new LinkedHashSet<>();
        FAMILIES.values().forEach(all::addAll);
        return all;
    }
}
