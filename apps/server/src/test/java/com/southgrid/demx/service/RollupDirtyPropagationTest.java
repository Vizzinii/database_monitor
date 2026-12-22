package com.southgrid.demx.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.southgrid.demx.common.TimeService;
import com.southgrid.demx.config.DemxProperties;
import com.southgrid.demx.model.RollupDtos.RawSampleRow;
import com.southgrid.demx.model.RollupDtos.RollupRow;
import com.southgrid.demx.model.RollupDtos.RollupWatermark;
import java.time.LocalDateTime;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * R2.2：汇总脏区间传播/版本/分块单测（纯内存 store + 可拨时钟）。
 * 验证：markDirty 只标 5m，5m 完成向上传播 1h、1h 完成传播 12h；
 * 同桶重标脏（ABA）时旧版本清脏失败、脏区间保留；大跨度脏区间按 catchupLimit 分块推进。
 */
class RollupDirtyPropagationTest {
    private static final LocalDateTime NOW = LocalDateTime.of(2026, 12, 19, 10, 3, 0);
    private static final String CPU = "host.cpu.usage_percent";

    private RollupJobTest.MutableTime time;
    private RollupJobTest.MemRollupStore store;
    private RollupJobTest.MemConfigStore configs;
    private RollupJobTest.MemJobLeaseStore leaseStore;
    private RollupService service;

    private static LocalDateTime at(int h, int m) {
        return LocalDateTime.of(2026, 12, 19, h, m, 0);
    }

    @BeforeEach
    void setUp() {
        time = new RollupJobTest.MutableTime(NOW);
        store = new RollupJobTest.MemRollupStore();
        configs = new RollupJobTest.MemConfigStore();
        leaseStore = new RollupJobTest.MemJobLeaseStore();
        service = new RollupService(store, new JobLeaseService(leaseStore, time), time, configs);
    }

    private RollupRow cpu(String gran, LocalDateTime bucket) {
        return store.get("HOST", 1L, CPU, gran, bucket);
    }

    /** 兼容旧代码红测：旧 RollupWatermark 无 dirtyVersion 方法时返回 -1（不编译失败）。 */
    private static long version(RollupWatermark wm) {
        if (wm == null) {
            return -1L;
        }
        try {
            Object v = wm.getClass().getMethod("dirtyVersion").invoke(wm);
            return v instanceof Number n ? n.longValue() : -1L;
        } catch (Exception e) {
            return -1L;
        }
    }

    @Test
    void markDirtyMarksOnly5mThenRecomputePropagatesTo1hAnd12h() {
        store.addRaw("HOST", 1L, CPU, at(9, 0), 10.0, null, "OK");
        store.addRaw("HOST", 1L, CPU, at(9, 5), 20.0, null, "OK");
        service.runAll(NOW, "owner-A");
        assertEquals(10.0, cpu("5m", at(9, 0)).avg(), 1e-12);
        assertEquals(15.0, cpu("1h", at(9, 0)).avg(), 1e-12);
        assertEquals(15.0, cpu("12h", at(0, 0)).avg(), 1e-12);

        // 迟到样本：只标 5m（1h/12h 在 5m 重算完成后由传播标脏，而不是 markDirty 直接标）。
        store.addRaw("HOST", 1L, CPU, at(9, 2), 100.0, null, "OK");
        assertEquals(1, service.markDirty(at(9, 2)));
        assertEquals(at(9, 0), store.watermark("5m").dirtyFrom());
        assertNull(store.watermark("1h").dirtyFrom(), "markDirty 只标 5m，1h 待 5m 完成后传播");
        assertNull(store.watermark("12h").dirtyFrom());

        service.runAll(NOW, "owner-A");
        // 5m 09:00：10、100 → 55；1h/12h 从 5m 重算（(10+100+20)/3 = 43.33）
        assertEquals(55.0, cpu("5m", at(9, 0)).avg(), 1e-12);
        assertEquals(130.0 / 3.0, cpu("1h", at(9, 0)).avg(), 1e-12);
        assertEquals(130.0 / 3.0, cpu("12h", at(0, 0)).avg(), 1e-12);
        assertEquals(3, cpu("12h", at(0, 0)).sampleCount());
        assertNull(store.watermark("5m").dirtyFrom(), "5m 脏区间完整重算后应清空");
        assertNull(store.watermark("1h").dirtyFrom(), "1h 传播脏区间应在本轮被处理清空");
        assertNull(store.watermark("12h").dirtyFrom(), "12h 传播脏区间应在本轮被处理清空");
    }

    /** 同桶再次 markDirty（区间不变、版本递增）→ 用旧版本清脏失败，脏区间保留到下一轮。 */
    static class ReMarkStore extends RollupJobTest.MemRollupStore {
        boolean armed;
        boolean fired;

        @Override
        public List<RawSampleRow> rawSamples(LocalDateTime from, LocalDateTime to) {
            if (armed && !fired) {
                fired = true;
                // 模拟重算期间同一桶又来一条迟到样本（区间不变但 DIRTY_VERSION 递增 → ABA）
                addRaw("HOST", 1L, CPU, at(9, 1), 50.0, null, "OK");
                markDirty("5m", at(9, 0), at(9, 0), NOW);
            }
            return super.rawSamples(from, to);
        }
    }

    @Test
    void sameBucketRemarkDirtyDuringRecomputeIsNotLostAndConvergesNextRound() {
        ReMarkStore s = new ReMarkStore();
        RollupService svc = new RollupService(s, new JobLeaseService(leaseStore, time), time, configs);
        s.addRaw("HOST", 1L, CPU, at(9, 0), 10.0, null, "OK");
        s.addRaw("HOST", 1L, CPU, at(9, 5), 20.0, null, "OK");
        svc.runAll(NOW, "owner-A");

        s.addRaw("HOST", 1L, CPU, at(9, 2), 100.0, null, "OK");
        assertEquals(1, svc.markDirty(at(9, 2)));
        long versionBefore = version(s.watermark("5m"));
        assertTrue(versionBefore > 0, "markDirty 必须递增 DIRTY_VERSION");

        s.armed = true;
        svc.runAll(NOW, "owner-A");
        RollupWatermark wm = s.watermark("5m");
        assertNotNull(wm.dirtyFrom(), "重算期间同桶版本递增（ABA）→ 旧版本清脏失败，脏区间必须保留");
        assertEquals(versionBefore + 1, version(wm), "版本应再次递增");
        assertEquals((10.0 + 100.0 + 50.0) / 3.0,
            s.get("HOST", 1L, CPU, "5m", at(9, 0)).avg(), 1e-12, "本轮已含重算期间新到的 50");

        // 下一轮：按新版本重新读取并重算（含新到的 50），清脏成功，上层也收敛
        svc.runAll(NOW, "owner-A");
        assertNull(s.watermark("5m").dirtyFrom());
        RollupRow five = s.get("HOST", 1L, CPU, "5m", at(9, 0));
        assertEquals((10.0 + 100.0 + 50.0) / 3.0, five.avg(), 1e-12);
        assertEquals(3, five.okCount());
        for (String g : List.of("5m", "1h", "12h")) {
            assertNull(s.watermark(g).dirtyFrom(), g + " 应最终收敛清脏");
        }
        // 1h/12h 也是三个样本 (10+100+50+20)/4 = 45
        assertEquals(45.0, s.get("HOST", 1L, CPU, "1h", at(9, 0)).avg(), 1e-12);
        assertEquals(45.0, s.get("HOST", 1L, CPU, "12h", at(0, 0)).avg(), 1e-12);
    }

    @Test
    void largeDirtyRangeIsChunkedByCatchupLimitWithVersionGuardedDirtyFromAdvance() {
        // 稳态：12 个 5m 桶（09:00..09:55）都已有值 10；1h / 12h 已物化
        for (int m = 0; m < 60; m += 5) {
            store.addRaw("HOST", 1L, CPU, at(9, m), 10.0, null, "OK");
        }
        service.runAll(NOW, "owner-A");
        assertEquals(10.0, cpu("5m", at(9, 0)).avg(), 1e-12);
        assertEquals(at(10, 0), store.watermark("5m").watermark());

        // 迟到样本落在全部 12 个 5m 桶 → 脏区间 09:00..09:55（跨 12 桶）
        for (int m = 0; m < 60; m += 5) {
            store.addRaw("HOST", 1L, CPU, at(9, m).plusSeconds(30), 20.0, null, "OK");
            assertEquals(1, service.markDirty(at(9, m).plusSeconds(30)));
        }
        assertEquals(at(9, 0), store.watermark("5m").dirtyFrom());
        assertEquals(at(9, 55), store.watermark("5m").dirtyTo());
        long version = version(store.watermark("5m"));

        configs.set(RollupService.CFG_CATCHUP, 2);
        int rounds = 0;
        while (store.watermark("5m").dirtyFrom() != null && rounds < 30) {
            service.runAll(NOW, "owner-A");
            rounds++;
            RollupWatermark after = store.watermark("5m");
            if (rounds == 1) {
                assertEquals(at(9, 10), after.dirtyFrom(), "第一块只推进 catchupLimit=2 个桶");
                assertEquals(at(9, 55), after.dirtyTo(), "未跑完整段不得提前清脏：DIRTY_TO 保持");
                // 第一块只重算 09:00、09:05 两桶
                assertEquals((10.0 + 20.0) / 2.0, cpu("5m", at(9, 0)).avg(), 1e-12);
                assertEquals((10.0 + 20.0) / 2.0, cpu("5m", at(9, 5)).avg(), 1e-12);
                assertEquals(10.0, cpu("5m", at(9, 10)).avg(), "未到块的桶本轮不动");
                assertTrue(version(after) >= version, "分块推进不清版本");
            }
        }
        assertNull(store.watermark("5m").dirtyFrom(), "多轮分块后 5m 脏区间最终清空");
        assertTrue(rounds >= 6, "12 个桶 / 每块 2 个至少 6 轮，实际 rounds=" + rounds);
        for (int m = 0; m < 60; m += 5) {
            assertEquals(15.0, cpu("5m", at(9, m)).avg(), 1e-12, "5m bucket 09:" + m);
        }
        assertEquals(15.0, cpu("1h", at(9, 0)).avg(), 1e-12);
        assertEquals(15.0, cpu("12h", at(0, 0)).avg(), 1e-12);
        assertNull(store.watermark("1h").dirtyFrom());
        assertNull(store.watermark("12h").dirtyFrom());
    }
}
