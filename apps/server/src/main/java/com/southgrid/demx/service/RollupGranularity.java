package com.southgrid.demx.service;

import java.time.Duration;
import java.time.LocalDateTime;

/**
 * 汇总粒度（只含落汇总表的 5m/1h/12h；raw 不落汇总表）。
 *
 * <p>桶边界按平台时区本地时间轴 floor（LocalDateTime 已是平台时区本地时间）：
 * 5m→分钟向下取 5；1h→整点；12h→00:00 / 12:00。不涉及 UTC 与 DST 换算（口径见 ADR-004）。</p>
 */
public enum RollupGranularity {
    FIVE_MINUTES("5m", Duration.ofMinutes(5)),
    ONE_HOUR("1h", Duration.ofHours(1)),
    TWELVE_HOURS("12h", Duration.ofHours(12));

    private final String code;
    private final Duration size;

    RollupGranularity(String code, Duration size) {
        this.code = code;
        this.size = size;
    }

    public String code() {
        return code;
    }

    public Duration size() {
        return size;
    }

    /** 返回 t 所属桶的起点。 */
    public LocalDateTime bucketStart(LocalDateTime t) {
        LocalDateTime base = t.withSecond(0).withNano(0);
        switch (this) {
            case FIVE_MINUTES:
                return base.withMinute((base.getMinute() / 5) * 5);
            case ONE_HOUR:
                return base.withMinute(0);
            case TWELVE_HOURS:
                return base.withHour((base.getHour() / 12) * 12).withMinute(0);
            default:
                throw new IllegalStateException("unknown granularity " + this);
        }
    }

    /** 下一个桶起点。 */
    public LocalDateTime next(LocalDateTime bucketStart) {
        return bucketStart.plus(size);
    }

    /** 按 code 精确匹配；不匹配返回 null（raw/auto/非法值均为 null）。 */
    public static RollupGranularity fromCode(String code) {
        if (code == null) {
            return null;
        }
        for (RollupGranularity g : values()) {
            if (g.code.equals(code)) {
                return g;
            }
        }
        return null;
    }

    /** 返回 [from, to) 覆盖的桶数量；两端需为桶边界且 from &lt;= to。 */
    public long bucketCount(LocalDateTime from, LocalDateTime to) {
        if (!from.isBefore(to)) {
            return 0;
        }
        return Duration.between(from, to).toMillis() / size.toMillis();
    }
}
