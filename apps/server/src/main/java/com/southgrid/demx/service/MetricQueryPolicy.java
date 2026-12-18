package com.southgrid.demx.service;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 查询自动粒度阈值（集中配置；ADR-004 记录默认值）。
 * 通过 {@code @ConfigurationPropertiesScan} 注册为 bean（与 DemxProperties 同型）。
 *
 * <p>默认（按请求跨度 span = to - from，闭区间上界包含）：</p>
 * <ul>
 *   <li>{@code span <= rawMaxHours(6h)} → raw（原始样本，每个样本一点）</li>
 *   <li>{@code span <= fiveMinMaxHours(24h)} → 5m</li>
 *   <li>{@code span <= oneHourMaxDays(7d)} → 1h</li>
 *   <li>更长 → 12h</li>
 * </ul>
 *
 * <p>可在 application.yml 用 {@code demx.metric-query.*} 覆盖（例如
 * {@code demx.metric-query.raw-max-hours: 6}）。{@code maxPoints} 为单次查询返回点数硬上限，
 * 超过返回 400（RANGE_TOO_LARGE），避免显式大跨度 raw/5m 查询拖垮服务。</p>
 */
@ConfigurationProperties(prefix = "demx.metric-query")
public class MetricQueryPolicy {
    /** 自动选 raw 的最大跨度（小时，含）。 */
    private int rawMaxHours = 6;
    /** 自动选 5m 的最大跨度（小时，含）。 */
    private int fiveMinMaxHours = 24;
    /** 自动选 1h 的最大跨度（天，含）；更长选 12h。 */
    private int oneHourMaxDays = 7;
    /** 单次查询返回点数的硬上限（含）；超过返回 400。 */
    private int maxPoints = 50_000;

    /** 按查询跨度选择实际粒度：raw / 5m / 1h / 12h。 */
    public String choose(Duration span) {
        long millis = span == null || span.isNegative() ? 0L : span.toMillis();
        if (millis <= Duration.ofHours(Math.max(1, rawMaxHours)).toMillis()) {
            return "raw";
        }
        if (millis <= Duration.ofHours(Math.max(1, fiveMinMaxHours)).toMillis()) {
            return "5m";
        }
        if (millis <= Duration.ofDays(Math.max(1, oneHourMaxDays)).toMillis()) {
            return "1h";
        }
        return "12h";
    }

    public int getRawMaxHours() {
        return rawMaxHours;
    }

    public void setRawMaxHours(int rawMaxHours) {
        this.rawMaxHours = rawMaxHours;
    }

    public int getFiveMinMaxHours() {
        return fiveMinMaxHours;
    }

    public void setFiveMinMaxHours(int fiveMinMaxHours) {
        this.fiveMinMaxHours = fiveMinMaxHours;
    }

    public int getOneHourMaxDays() {
        return oneHourMaxDays;
    }

    public void setOneHourMaxDays(int oneHourMaxDays) {
        this.oneHourMaxDays = oneHourMaxDays;
    }

    public int getMaxPoints() {
        return maxPoints;
    }

    public void setMaxPoints(int maxPoints) {
        this.maxPoints = maxPoints;
    }
}
