package com.southgrid.demx.common;

import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;

/**
 * 时间窗校验：平台接收时间与消息采集时间之差超过 min(5 分钟, mf_invalid_time)=180s 视为无效。
 * 本环境 maxSkewSec 由配置给出（默认 180）。
 */
public final class TimeWindow {
    private TimeWindow() {
    }

    public static Duration skew(OffsetDateTime collectedAt, Instant serverNow) {
        return Duration.between(collectedAt.toInstant(), serverNow).abs();
    }

    public static boolean within(OffsetDateTime collectedAt, Instant serverNow, int maxSkewSec) {
        if (collectedAt == null) {
            return false;
        }
        return skew(collectedAt, serverNow).compareTo(Duration.ofSeconds(maxSkewSec)) <= 0;
    }
}
