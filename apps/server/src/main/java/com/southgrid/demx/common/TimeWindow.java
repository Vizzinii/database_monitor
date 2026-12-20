package com.southgrid.demx.common;

import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;

/**
 * 时间窗校验。
 *
 * <p>W0-B 语义（保留）：{@link #within} 对 abs(serverNow - collectedAt) > min(5 分钟, mf_invalid_time)=180s 视为无效。
 * W4.1 起 {@link #classify} 区分未来时钟偏差与过去迟到：</p>
 * <ul>
 *   <li>{@link Verdict#FUTURE}：collectedAt 超前平台时间超过 maxClockSkewSec → 严格拒绝（TIME_OUT_OF_WINDOW）；</li>
 *   <li>{@link Verdict#REALTIME}：|delay| <= maxClockSkewSec（含轻微超前/轻微落后）；</li>
 *   <li>{@link Verdict#LATE}：过去样本延迟在 (maxClockSkewSec, maxReplayAgeSec] → 接收并按迟到处理；</li>
 *   <li>{@link Verdict#TOO_OLD}：过去样本延迟超过 maxReplayAgeSec → 拒绝（TIME_TOO_OLD），记隔离统计。</li>
 * </ul>
 */
public final class TimeWindow {
    private TimeWindow() {
    }

    /** W4.1 时间窗分类。 */
    public enum Verdict { REALTIME, LATE, TOO_OLD, FUTURE }

    public static Duration skew(OffsetDateTime collectedAt, Instant serverNow) {
        return Duration.between(collectedAt.toInstant(), serverNow).abs();
    }

    public static boolean within(OffsetDateTime collectedAt, Instant serverNow, int maxSkewSec) {
        if (collectedAt == null) {
            return false;
        }
        return skew(collectedAt, serverNow).compareTo(Duration.ofSeconds(maxSkewSec)) <= 0;
    }

    /**
     * W4.1：用平台自己的时间（serverNow）对 collectedAt 分类。
     * 允许的过去迟到上限为 maxReplayAgeSec（<=0 时视为等同 maxClockSkewSec，关闭补传）。
     */
    public static Verdict classify(OffsetDateTime collectedAt, Instant serverNow, int maxClockSkewSec,
                                   int maxReplayAgeSec) {
        if (collectedAt == null) {
            return Verdict.TOO_OLD;
        }
        Duration delay = Duration.between(collectedAt.toInstant(), serverNow); // 正数 = 过去
        Duration skewLimit = Duration.ofSeconds(Math.max(0, maxClockSkewSec));
        Duration replayLimit = Duration.ofSeconds(Math.max(maxClockSkewSec, maxReplayAgeSec));
        if (delay.isNegative()) {
            return delay.negated().compareTo(skewLimit) <= 0 ? Verdict.REALTIME : Verdict.FUTURE;
        }
        if (delay.compareTo(skewLimit) <= 0) {
            return Verdict.REALTIME;
        }
        if (delay.compareTo(replayLimit) <= 0) {
            return Verdict.LATE;
        }
        return Verdict.TOO_OLD;
    }
}
