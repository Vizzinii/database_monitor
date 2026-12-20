package com.southgrid.demx.common;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;

/** W4.1 TimeWindow.classify：未来仍严格拒绝；过去在补传时限内为 LATE，超时限 TOO_OLD；旧 within 语义保留。 */
class TimeWindowW4Test {
    private static final Instant NOW = Instant.parse("2026-12-20T03:00:00Z");
    private static final int SKEW = 180;
    private static final int REPLAY = 604800;

    private static OffsetDateTime at(long plusMillis) {
        return OffsetDateTime.ofInstant(NOW.plusMillis(plusMillis), ZoneOffset.UTC);
    }

    private static TimeWindow.Verdict c(long plusMillis) {
        return TimeWindow.classify(at(plusMillis), NOW, SKEW, REPLAY);
    }

    @Test
    void realtimeWindowIsSymmetricWithinClockSkew() {
        assertEquals(TimeWindow.Verdict.REALTIME, c(0));
        assertEquals(TimeWindow.Verdict.REALTIME, c(-180_000));
        assertEquals(TimeWindow.Verdict.REALTIME, c(180_000));
        assertEquals(TimeWindow.Verdict.FUTURE, c(181_000));
        assertEquals(TimeWindow.Verdict.LATE, c(-181_000));
    }

    @Test
    void futureIsStrictlyRejectedBeyondSkew() {
        assertEquals(TimeWindow.Verdict.FUTURE, c(3_600_000));
        assertEquals(TimeWindow.Verdict.FUTURE, c(604_800_000L));
        assertFalse(TimeWindow.within(at(3_600_000), NOW, SKEW));
    }

    @Test
    void pastIsLateWithinReplayAgeAndTooOldBeyond() {
        assertEquals(TimeWindow.Verdict.LATE, c(-3600_000L));
        assertEquals(TimeWindow.Verdict.LATE, c(-604_800_000L));
        assertEquals(TimeWindow.Verdict.TOO_OLD, c(-604_800_001L));
        assertEquals(TimeWindow.Verdict.TOO_OLD, c(-30L * 24 * 3600 * 1000));
    }

    @Test
    void nullAndEdgeConfigurationAreSafe() {
        assertEquals(TimeWindow.Verdict.TOO_OLD, TimeWindow.classify(null, NOW, SKEW, REPLAY));
        // maxReplayAgeSec <= maxClockSkewSec：补传关闭（只有 skew 内才是 REALTIME）
        assertEquals(TimeWindow.Verdict.TOO_OLD, TimeWindow.classify(at(-200_000), NOW, SKEW, 0));
        assertEquals(TimeWindow.Verdict.REALTIME, TimeWindow.classify(at(-100_000), NOW, SKEW, 0));
    }

    @Test
    void legacyWithinKeepsOriginalSafetyAssertion() {
        OffsetDateTime now = OffsetDateTime.ofInstant(NOW, ZoneOffset.UTC);
        assertTrue(TimeWindow.within(now.minusSeconds(100), NOW, 180));
        assertFalse(TimeWindow.within(now.minusSeconds(181), NOW, 180));
        assertTrue(TimeWindow.within(now.plusSeconds(170), NOW, 180));
        assertFalse(TimeWindow.within(now.plusSeconds(181), NOW, 180));
        assertEquals(181, TimeWindow.skew(now.minusSeconds(181), NOW).toSeconds());
    }
}
