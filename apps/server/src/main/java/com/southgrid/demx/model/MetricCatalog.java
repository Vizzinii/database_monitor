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
    /** metric -> {中文名, 单位, 对象类型}；告警规则表单与页面标签共用。 */
    private static final Map<String, String[]> INFO = new LinkedHashMap<>();

    static {
        FAMILIES.put("host.stat", List.of(
            "host.cpu.usage_percent", "host.memory.usage_percent", "host.swap.usage_percent",
            "host.disk.usage_percent", "host.load.1m", "host.load.5m", "host.load.15m",
            "host.net.rx_kbps", "host.net.tx_kbps", "host.disk.read_kbps", "host.disk.write_kbps",
            "host.uptime_seconds", "host.disk.read_wait_ms_per_op", "host.disk.write_wait_ms_per_op"));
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
        FAMILIES.put("db.memory", List.of(
            "db.memory.buffer_pool_mb", "db.memory.buffer_pool_free_mb", "db.memory.buffer_pool_hit_percent",
            "db.memory.pool_used_mb", "db.memory.pool_total_mb", "db.memory.pool_used_percent"));
        FAMILIES.put("db.redo", List.of(
            "db.redo.total_mb", "db.redo.used_mb", "db.redo.free_mb", "db.redo.usage_percent"));
        FAMILIES.put("db.trx", List.of(
            "db.trx.active_count", "db.trx.deadlock_count"));
        FAMILIES.put("process.stat", List.of(
            "process.exists", "process.cpu.usage_percent", "process.memory.usage_percent",
            "process.threads", "process.uptime_seconds"));
        info("host.cpu.usage_percent", "CPU 使用率", "%", "HOST");
        info("host.memory.usage_percent", "内存使用率", "%", "HOST");
        info("host.swap.usage_percent", "交换区使用率", "%", "HOST");
        info("host.disk.usage_percent", "文件系统使用率", "%", "HOST");
        info("host.load.1m", "1 分钟平均负载", "count", "HOST");
        info("host.load.5m", "5 分钟平均负载", "count", "HOST");
        info("host.load.15m", "15 分钟平均负载", "count", "HOST");
        info("host.net.rx_kbps", "网络接收速率", "kbit/s", "HOST");
        info("host.net.tx_kbps", "网络发送速率", "kbit/s", "HOST");
        info("host.disk.read_kbps", "磁盘读速率", "KB/s", "HOST");
        info("host.disk.write_kbps", "磁盘写速率", "KB/s", "HOST");
        info("host.uptime_seconds", "主机运行时长", "s", "HOST");
        info("host.disk.read_wait_ms_per_op", "磁盘平均读等待", "ms/op", "HOST");
        info("host.disk.write_wait_ms_per_op", "磁盘平均写等待", "ms/op", "HOST");
        info("db.instance.open", "实例是否 OPEN", "bool", "DB");
        info("db.instance.mode", "实例模式", "text", "DB");
        info("db.instance.version", "数据库版本", "text", "DB");
        info("db.uptime_seconds", "实例运行时长", "s", "DB");
        info("db.license.days_remaining", "许可证到期剩余天数", "day", "DB");
        info("db.sessions.total", "会话总数", "count", "DB");
        info("db.sessions.active", "活跃会话数", "count", "DB");
        info("db.locks.total", "锁总数", "count", "DB");
        info("db.trx.wait_count", "等待事务数", "count", "DB");
        info("db.tps", "每秒事务数 TPS", "/s", "DB");
        info("db.qps", "每秒查询数 QPS", "/s", "DB");
        info("db.tablespace.usage_percent", "表空间总体使用率", "%", "DB");
        info("db.tablespace.max_usage_percent", "单表空间最高使用率", "%", "DB");
        info("db.tablespace.total_mb", "非临时表空间总容量", "MB", "DB");
        info("db.tablespace.used_mb", "表空间已用容量", "MB", "DB");
        info("db.tablespace.free_mb", "表空间空闲容量", "MB", "DB");
        info("db.tablespace.count", "表空间数", "count", "DB");
        info("db.archive.mode", "归档模式", "text", "DB");
        info("db.archive.enabled", "是否开启归档", "bool", "DB");
        info("db.archived_log.count", "归档日志记录数", "count", "DB");
        info("db.memory.buffer_pool_mb", "缓冲池总大小", "MB", "DB");
        info("db.memory.buffer_pool_free_mb", "缓冲池空闲页容量", "MB", "DB");
        info("db.memory.buffer_pool_hit_percent", "缓冲池命中率", "%", "DB");
        info("db.memory.pool_used_mb", "内存池已用数据区", "MB", "DB");
        info("db.memory.pool_total_mb", "内存池总大小", "MB", "DB");
        info("db.memory.pool_used_percent", "内存池数据区占用率", "%", "DB");
        info("db.redo.total_mb", "重做日志总空间", "MB", "DB");
        info("db.redo.used_mb", "重做日志已用空间", "MB", "DB");
        info("db.redo.free_mb", "重做日志可用空间", "MB", "DB");
        info("db.redo.usage_percent", "重做日志使用率", "%", "DB");
        info("db.trx.active_count", "活跃事务数", "count", "DB");
        info("db.trx.deadlock_count", "死锁累计次数", "count", "DB");
        info("process.exists", "受管进程是否存在", "bool", "PROCESS");
        info("process.cpu.usage_percent", "进程 CPU 使用率", "%", "PROCESS");
        info("process.memory.usage_percent", "进程内存占用率（RSS/主机内存）", "%", "PROCESS");
        info("process.threads", "进程线程数", "count", "PROCESS");
        info("process.uptime_seconds", "进程运行时长", "s", "PROCESS");
    }

    private static void info(String metric, String label, String unit, String targetType) {
        INFO.put(metric, new String[] {label, unit, targetType});
    }

    /** 明确为纯文本/枚举型、不能做数值阈值比较的指标（R2.1：AlertEngine 与 AlertPlatformService 共用）。 */
    private static final Set<String> TEXT_METRICS = Set.of("db.instance.mode", "db.instance.version", "db.archive.mode");

    /** R2.1：是否可作为数值/布尔阈值比较的指标（未知指标返回 false）。db.instance.open 等布尔指标为 true。 */
    public static boolean isNumeric(String metric) {
        return metric != null && familyOf(metric) != null && !TEXT_METRICS.contains(metric);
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

    public static List<Map<String, Object>> describeAll() {
        List<Map<String, Object>> list = new java.util.ArrayList<>();
        for (String family : FAMILIES.keySet()) {
            for (String metric : metricsOf(family)) {
                String[] info = INFO.getOrDefault(metric, new String[] {metric, "", "host.stat".equals(family) ? "HOST" : "DB"});
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("metric", metric);
                m.put("label", info[0]);
                m.put("unit", info[1]);
                m.put("targetType", info[2]);
                m.put("family", family);
                list.add(m);
            }
        }
        return list;
    }
}
