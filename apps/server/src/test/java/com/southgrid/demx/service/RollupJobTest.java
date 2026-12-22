package com.southgrid.demx.service;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.southgrid.demx.common.TimeService;
import com.southgrid.demx.config.DemxProperties;
import com.southgrid.demx.model.JobLeaseInfo;
import com.southgrid.demx.model.RollupDtos.RawSampleRow;
import com.southgrid.demx.model.RollupDtos.RetentionRunResult;
import com.southgrid.demx.model.RollupDtos.RollupRow;
import com.southgrid.demx.model.RollupDtos.RollupRunResult;
import com.southgrid.demx.model.RollupDtos.RollupWatermark;
import com.southgrid.demx.store.ConfigStore;
import com.southgrid.demx.store.JobLeaseStore;
import com.southgrid.demx.store.RollupStore;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * W1.3 汇总任务/租约/保留期单测（纯内存 store + 可拨时钟，不连 DM8）：
 * 原始→5m→1h→12h 端到端数值、空档/ERROR/NO_DATA/文本、跨小时与跨 12h 边界、
 * 幂等重跑、断点水位续跑（模拟重启）、迟到置脏重算、租约抢占/过期/释放、调度异常不外抛、保留期小批量清理。
 */
class RollupJobTest {
    private static final LocalDateTime NOW = LocalDateTime.of(2026, 12, 19, 10, 3, 0);
    private static final String CPU = "host.cpu.usage_percent";
    private static final String MODE = "db.instance.mode";

    private MutableTime time;
    private MemRollupStore store;
    private MemConfigStore configs;
    private MemJobLeaseStore leaseStore;
    private JobLeaseService leases;
    private RollupService service;

    private static LocalDateTime at(int day, int hour, int minute) {
        return LocalDateTime.of(2026, 12, day, hour, minute, 0);
    }

    @BeforeEach
    void setUp() {
        time = new MutableTime(NOW);
        store = new MemRollupStore();
        configs = new MemConfigStore();
        leaseStore = new MemJobLeaseStore();
        leases = new JobLeaseService(leaseStore, time);
        service = new RollupService(store, leases, time, configs);
    }

    private RollupRow cpu(String gran, LocalDateTime bucket) {
        return store.get("HOST", 1L, CPU, gran, bucket);
    }

    private RollupRow mode(String gran, LocalDateTime bucket) {
        return store.get("DB", 2L, MODE, gran, bucket);
    }

    // ------------------------------------------------------------ end-to-end pipeline

    @Test
    void pipeline_rawTo5mTo1hTo12h_gapsStatusesTextBoundaries_andIdempotentRerun() {
        // CPU 指标：跨 12h 边界（12-18 22:xx / 23:59 → 12-19 00:00 / 09:57 / 10:00），含 ERROR/NO_DATA。
        store.addRaw("HOST", 1L, CPU, at(18, 22, 0), 10.0, null, "OK");
        store.addRaw("HOST", 1L, CPU, at(18, 22, 1), 20.0, null, "OK");
        store.addRaw("HOST", 1L, CPU, at(18, 22, 2), 30.0, null, "OK");
        store.addRaw("HOST", 1L, CPU, at(18, 22, 3), 999.0, null, "ERROR");
        store.addRaw("HOST", 1L, CPU, at(18, 23, 59), null, null, "NO_DATA");
        store.addRaw("HOST", 1L, CPU, at(19, 0, 0), 40.0, null, "OK");
        store.addRaw("HOST", 1L, CPU, at(19, 9, 57), 50.0, null, "OK");
        store.addRaw("HOST", 1L, CPU, at(19, 9, 58), 60.0, null, "OK");
        store.addRaw("HOST", 1L, CPU, at(19, 10, 0), 100.0, null, "OK");
        // 文本指标：只有 LAST_TEXT，无数值统计；ERROR 文本不得进入 LAST_TEXT。
        store.addRaw("DB", 2L, MODE, at(19, 9, 57), null, "NORMAL", "OK");
        store.addRaw("DB", 2L, MODE, at(19, 9, 58), null, "PRIMARY", "OK");
        store.addRaw("DB", 2L, MODE, at(19, 9, 59), null, "err-text", "ERROR");

        RollupRunResult result = service.runAll(NOW, "owner-A");
        assertTrue(result.executed());
        assertTrue(result.leaseAcquired());
        assertEquals(Map.of("5m", 6, "1h", 6, "12h", 3), result.rowsByGranularity());
        assertEquals(15, result.totalRowsWritten());

        // -------- 5m
        RollupRow b2200 = cpu("5m", at(18, 22, 0));
        assertNotNull(b2200);
        assertEquals(20.0, b2200.avg(), 1e-12);   // (10+20+30)/3，ERROR 的 999 不计
        assertEquals(10.0, b2200.min(), 0.0);
        assertEquals(30.0, b2200.max(), 0.0);
        assertEquals(30.0, b2200.last(), 0.0);
        assertEquals(4, b2200.sampleCount());
        assertEquals(3, b2200.okCount());
        assertEquals(1, b2200.errorCount());
        assertEquals(0, b2200.noDataCount());
        assertNull(cpu("5m", at(18, 22, 5)), "空档不造点：22:05 桶无样本，不得有行");
        RollupRow b2355 = cpu("5m", at(18, 23, 55));
        assertNotNull(b2355, "只有 NO_DATA 的桶也是一行（计数可见），avg 为 null");
        assertNull(b2355.avg());
        assertEquals(1, b2355.sampleCount());
        assertEquals(0, b2355.okCount());
        assertEquals(1, b2355.noDataCount());
        assertEquals(40.0, cpu("5m", at(19, 0, 0)).avg(), 0.0);
        assertEquals(55.0, cpu("5m", at(19, 9, 55)).avg(), 0.0);
        assertEquals(2, cpu("5m", at(19, 9, 55)).okCount());
        assertEquals(100.0, cpu("5m", at(19, 10, 0)).avg(), 0.0);

        // -------- 1h（从 5m 加权）
        RollupRow h22 = cpu("1h", at(18, 22, 0));
        assertNotNull(h22);
        assertEquals(20.0, h22.avg(), 1e-12);
        assertEquals(10.0, h22.min(), 0.0);
        assertEquals(30.0, h22.max(), 0.0);
        assertEquals(30.0, h22.last(), 0.0);
        assertEquals(4, h22.sampleCount());
        assertEquals(3, h22.okCount());
        assertEquals(1, h22.errorCount());
        RollupRow h23 = cpu("1h", at(18, 23, 0));
        assertNotNull(h23);
        assertNull(h23.avg());
        assertEquals(1, h23.sampleCount());
        assertEquals(1, h23.noDataCount());
        assertNull(cpu("1h", at(19, 8, 0)), "空档不造点：08 时无样本，不得有 1h 行");
        assertEquals(40.0, cpu("1h", at(19, 0, 0)).avg(), 0.0);
        assertEquals(55.0, cpu("1h", at(19, 9, 0)).avg(), 0.0);
        assertEquals(100.0, cpu("1h", at(19, 10, 0)).avg(), 0.0);

        // -------- 12h（从 1h 加权；last 取最新非空桶）
        RollupRow t18 = cpu("12h", at(18, 12, 0));
        assertNotNull(t18);
        assertEquals(20.0, t18.avg(), 1e-12);
        assertEquals(10.0, t18.min(), 0.0);
        assertEquals(30.0, t18.max(), 0.0);
        assertEquals(30.0, t18.last(), 0.0);     // 最新非空 1h 桶是 22:00（23:00 只有 NO_DATA）
        assertEquals(5, t18.sampleCount());
        assertEquals(3, t18.okCount());
        assertEquals(1, t18.errorCount());
        assertEquals(1, t18.noDataCount());
        RollupRow t19 = cpu("12h", at(19, 0, 0));
        assertNotNull(t19);
        // 加权 (40*1 + 55*2 + 100*1)/4 = 62.5；等权小时均值 (40+55+100)/3=65 是错的。
        assertEquals(62.5, t19.avg(), 1e-12);
        assertEquals(40.0, t19.min(), 0.0);
        assertEquals(100.0, t19.max(), 0.0);
        assertEquals(100.0, t19.last(), 0.0);
        assertEquals(4, t19.sampleCount());
        assertEquals(4, t19.okCount());
        assertNull(cpu("12h", at(18, 0, 0)), "空档不造点：12-18 00:00 的 12h 桶无样本");

        // -------- 文本指标
        RollupRow m5 = mode("5m", at(19, 9, 55));
        assertNotNull(m5);
        assertNull(m5.avg());
        assertNull(m5.min());
        assertNull(m5.max());
        assertNull(m5.last());
        assertEquals("PRIMARY", m5.lastText());   // ERROR 的 "err-text" 不参与
        assertEquals(3, m5.sampleCount());
        assertEquals(0, m5.okCount());
        assertEquals(1, m5.errorCount());
        assertEquals("PRIMARY", mode("1h", at(19, 9, 0)).lastText());
        assertEquals("PRIMARY", mode("12h", at(19, 0, 0)).lastText());
        assertNull(mode("5m", at(18, 22, 0)), "文本指标无样本的桶不造点");

        // -------- 水位：完整桶上界（不含当前未结束桶）
        assertEquals(at(19, 10, 0), store.watermark("5m").watermark());
        assertEquals(at(19, 10, 0), store.watermark("1h").watermark());
        assertEquals(at(19, 0, 0), store.watermark("12h").watermark());
        assertNull(store.watermark("5m").dirtyFrom());

        // -------- 重复执行幂等：行集合与值完全不变（无重复、无丢失）
        Map<String, RollupRow> before = new LinkedHashMap<>(store.rollups);
        RollupRunResult again = service.runAll(NOW, "owner-A");
        assertTrue(again.executed());
        assertEquals(before, store.rollups);
        assertEquals(before.size(), store.rollups.size());
        assertEquals(15, store.rollups.size());
        assertEquals(at(19, 10, 0), store.watermark("5m").watermark());
    }

    // ------------------------------------------------------------ checkpoint / restart resume

    @Test
    void watermarkCatchupChunked_resumesAfterRestart_thenConvergesWithoutDuplicates() {
        store.addRaw("HOST", 1L, "m", at(19, 9, 0), 1.0, null, "OK");
        store.addRaw("HOST", 1L, "m", at(19, 9, 5), 2.0, null, "OK");
        store.addRaw("HOST", 1L, "m", at(19, 9, 10), 3.0, null, "OK");
        store.addRaw("HOST", 1L, "m", at(19, 9, 15), 4.0, null, "OK");
        store.addRaw("HOST", 1L, "m", at(19, 9, 20), 5.0, null, "OK");
        configs.set(RollupService.CFG_CATCHUP, 2);   // 每轮最多追 2 个 5m 桶

        RollupRunResult first = service.runAll(NOW, "owner-A");
        assertTrue(first.executed());
        // 首轮：只追了 09:00、09:05 两个完整桶；09:10 是水位（不含）
        assertEquals(at(19, 9, 10), store.watermark("5m").watermark());
        assertNotNull(store.get("HOST", 1L, "m", "5m", at(19, 9, 0)));
        assertNotNull(store.get("HOST", 1L, "m", "5m", at(19, 9, 5)));
        assertNull(store.get("HOST", 1L, "m", "5m", at(19, 9, 10)));
        assertEquals(1.0, store.get("HOST", 1L, "m", "5m", at(19, 9, 0)).avg(), 0.0);
        // 1h 首轮只有 5m 的 09:00、09:05 可用：09:00 桶暂为部分值（水位仍为 09:00，未算完成）
        assertEquals(at(19, 9, 0), store.watermark("1h").watermark());
        RollupRow partialHour = store.get("HOST", 1L, "m", "1h", at(19, 9, 0));
        assertNotNull(partialHour);
        assertEquals(1.5, partialHour.avg(), 1e-12);
        assertEquals(2, partialHour.okCount());

        // “重启”：新服务实例 + 新租约服务 + 新 owner，同一持久化 store / 水位。
        JobLeaseService leases2 = new JobLeaseService(leaseStore, time);
        RollupService restarted = new RollupService(store, leases2, time, configs);
        int runs = 0;
        while (runs < 20 && !(at(19, 10, 0).equals(store.watermark("5m").watermark())
            && at(19, 10, 0).equals(store.watermark("1h").watermark()))) {
            RollupRunResult r = restarted.runAll(time.now(), "owner-B-" + runs);
            assertTrue(r.executed(), "重启后的 owner 应能抢到已释放的租约");
            assertFalse(leases2.holds(RollupService.JOB_NAME, "owner-B-" + runs), "每轮 finally 释放租约");
            runs++;
        }
        assertTrue(runs < 20, "断点续跑应在有限轮次内追平");
        assertEquals(at(19, 10, 0), store.watermark("5m").watermark());
        assertEquals(at(19, 10, 0), store.watermark("1h").watermark());
        assertEquals(at(19, 0, 0), store.watermark("12h").watermark());

        // 追平后：5 个 5m 桶 + 1 个 1h + 1 个 12h，无重复且值完整
        assertEquals(7, store.rollups.size());
        for (int i = 0; i < 5; i++) {
            RollupRow row = store.get("HOST", 1L, "m", "5m", at(19, 9, i * 5));
            assertNotNull(row, "5m 桶 09:" + (i * 5) + " 应存在");
            assertEquals(i + 1.0, row.avg(), 0.0);
        }
        RollupRow hour = store.get("HOST", 1L, "m", "1h", at(19, 9, 0));
        assertEquals(3.0, hour.avg(), 1e-12);
        assertEquals(5, hour.sampleCount());
        assertEquals(5, hour.okCount());
        assertEquals(1.0, hour.min(), 0.0);
        assertEquals(5.0, hour.max(), 0.0);
        assertEquals(5.0, hour.last(), 0.0);
        RollupRow twelve = store.get("HOST", 1L, "m", "12h", at(19, 0, 0));
        assertEquals(3.0, twelve.avg(), 1e-12);
        assertEquals(5, twelve.sampleCount());
        assertEquals(5.0, twelve.last(), 0.0);

        // 已追平后再跑：值不变
        Map<String, RollupRow> snapshot = new LinkedHashMap<>(store.rollups);
        restarted.runAll(time.now(), "owner-final");
        assertEquals(snapshot, store.rollups);
    }

    // ------------------------------------------------------------ late sample / dirty range

    @Test
    void lateSample_markedDirty_recomputesAffectedBucketsAndClearsDirty_onlyAfterFullCoverage() {
        store.addRaw("HOST", 1L, "m", at(19, 9, 0), 10.0, null, "OK");
        store.addRaw("HOST", 1L, "m", at(19, 9, 5), 20.0, null, "OK");
        store.addRaw("HOST", 1L, "m", at(19, 9, 10), 30.0, null, "OK");
        store.addRaw("HOST", 1L, "m", at(19, 9, 15), 40.0, null, "OK");
        store.addRaw("HOST", 1L, "m", at(19, 9, 20), 50.0, null, "OK");
        service.runAll(NOW, "owner-A");
        assertEquals(10.0, store.get("HOST", 1L, "m", "5m", at(19, 9, 0)).avg(), 0.0);
        assertEquals(30.0, store.get("HOST", 1L, "m", "1h", at(19, 9, 0)).avg(), 0.0);
        assertEquals(30.0, store.get("HOST", 1L, "m", "12h", at(19, 0, 0)).avg(), 0.0);

        // 迟到样本（原采集时间 09:02，已属 5m/1h 的完整桶）→ 这两个粒度置脏到对应桶；
        // 09:02 仍在当前未结束的 12h 桶（00:00-12:00）内，按设计不置脏，由 recent 窗口每轮重算覆盖。
        store.addRaw("HOST", 1L, "m", at(19, 9, 2), 100.0, null, "OK");
        // R2.2：markDirty 只标 5m；1h 由 5m 重算完成后向上传播，12h 由 1h 传播（仅完整父桶）。
        assertEquals(1, service.markDirty(at(19, 9, 2)));
        assertEquals(at(19, 9, 0), store.watermark("5m").dirtyFrom());
        assertEquals(at(19, 9, 0), store.watermark("5m").dirtyTo());
        assertNull(store.watermark("1h").dirtyFrom());
        assertNull(store.watermark("12h").dirtyFrom());

        service.runAll(NOW, "owner-A");
        // 5m 09:00：10、100 → 平均 55；count 2 且 last 取 09:02 的 100
        RollupRow b0900 = store.get("HOST", 1L, "m", "5m", at(19, 9, 0));
        assertEquals(55.0, b0900.avg(), 1e-12);
        assertEquals(2, b0900.okCount());
        assertEquals(100.0, b0900.max(), 0.0);
        assertEquals(100.0, b0900.last(), 0.0);
        // 1h / 12h 从 5m 重算：6 个样本总和 250 → 250/6
        RollupRow hour = store.get("HOST", 1L, "m", "1h", at(19, 9, 0));
        assertEquals(250.0 / 6.0, hour.avg(), 1e-12);
        assertEquals(6, hour.okCount());
        assertEquals(6, hour.sampleCount());
        RollupRow twelve = store.get("HOST", 1L, "m", "12h", at(19, 0, 0));
        assertEquals(250.0 / 6.0, twelve.avg(), 1e-12);
        assertEquals(6, twelve.sampleCount());
        // 不在脏区间的桶不变
        assertEquals(20.0, store.get("HOST", 1L, "m", "5m", at(19, 9, 5)).avg(), 0.0);
        assertEquals(1, store.get("HOST", 1L, "m", "5m", at(19, 9, 5)).sampleCount());

        // 脏区间被完整重算后清空
        for (String g : List.of("5m", "1h", "12h")) {
            RollupWatermark wm = store.watermark(g);
            assertNull(wm.dirtyFrom(), g + " dirtyFrom 应在完整重算后清空");
            assertNull(wm.dirtyTo(), g + " dirtyTo 应在完整重算后清空");
        }

        // 重复执行：不再有变化，也不会清掉别的数据
        Map<String, RollupRow> snapshot = new LinkedHashMap<>(store.rollups);
        service.runAll(NOW, "owner-A");
        assertEquals(snapshot, store.rollups);

        // 当前未结束桶的迟到样本不置脏：由 recent 窗口每轮重算覆盖
        store.addRaw("HOST", 1L, "m", at(19, 10, 1), 7.0, null, "OK");
        assertEquals(0, service.markDirty(at(19, 10, 1)));
        assertNull(store.watermark("5m").dirtyFrom());
        service.runAll(NOW, "owner-A");
        RollupRow current = store.get("HOST", 1L, "m", "5m", at(19, 10, 0));
        assertNotNull(current, "当前桶应通过 recent 窗口重算出现");
        assertEquals(7.0, current.avg(), 0.0);
        RollupRow currentHour = store.get("HOST", 1L, "m", "1h", at(19, 10, 0));
        assertEquals(7.0, currentHour.avg(), 0.0);
        RollupRow current12 = store.get("HOST", 1L, "m", "12h", at(19, 0, 0));
        assertEquals((250.0 + 7.0) / 7.0, current12.avg(), 1e-12);
        assertEquals(7, current12.sampleCount());
        assertEquals(at(19, 10, 0), store.watermark("5m").watermark(), "当前未结束桶不推进水位");
    }

    @Test
    void dirtyRange_isKeptWhenCoverageIncomplete_andNotLostWhenChangedDuringRun() {
        store.addRaw("HOST", 1L, "m", at(19, 9, 0), 1.0, null, "OK");
        store.addRaw("HOST", 1L, "m", at(19, 9, 5), 2.0, null, "OK");
        store.addRaw("HOST", 1L, "m", at(19, 9, 10), 3.0, null, "OK");
        configs.set(RollupService.CFG_CATCHUP, 1);   // 5m 每轮只追 1 个桶，制造下层覆盖不足
        service.runAll(NOW, "owner-A");
        assertEquals(at(19, 9, 5), store.watermark("5m").watermark());

        // 迟到样本落在 5m 尚未追到的 09:10 桶：5m 会立刻重算并清脏；上层此时覆盖不足必须保留脏标记
        // （09:10 在当前 12h 桶内，12h 不置脏，由 recent 每轮重算）
        store.addRaw("HOST", 1L, "m", at(19, 9, 10), 99.0, null, "OK");
        assertEquals(1, service.markDirty(at(19, 9, 10)));
        service.runAll(NOW, "owner-A");
        assertNull(store.watermark("5m").dirtyFrom(), "5m 以 raw 为源，始终完整覆盖并清脏");
        assertNotNull(store.watermark("1h").dirtyFrom(), "1h 下层(5m)覆盖不足时脏区间必须保留");
        assertEquals(at(19, 9, 0), store.watermark("1h").dirtyFrom());
        assertNull(store.watermark("12h").dirtyFrom());

        // 继续跑直到追平：1h 脏区间最终被完整处理并清空，12h 通过 recent 同步得到完整值
        for (int i = 0; i < 20 && (store.watermark("1h").dirtyFrom() != null
            || store.watermark("5m").watermark() == null
            || store.watermark("5m").watermark().isBefore(at(19, 10, 0))); i++) {
            service.runAll(NOW, "owner-A");
        }
        assertNull(store.watermark("1h").dirtyFrom());
        assertEquals(at(19, 10, 0), store.watermark("5m").watermark());
        // 1h / 12h：(1 + 2 + 3 + 99) / 4 = 26.25
        RollupRow hour = store.get("HOST", 1L, "m", "1h", at(19, 9, 0));
        assertEquals(26.25, hour.avg(), 1e-12);
        assertEquals(4, hour.okCount());
        RollupRow twelve = store.get("HOST", 1L, "m", "12h", at(19, 0, 0));
        assertEquals(26.25, twelve.avg(), 1e-12);
        assertEquals(4, twelve.sampleCount());
    }

    // ------------------------------------------------------------ lease

    @Test
    void lease_blocksOtherOwner_untilExpired_thenNewOwnerRuns() {
        store.addRaw("HOST", 1L, "m", at(19, 9, 57), 50.0, null, "OK");
        store.addRaw("HOST", 1L, "m", at(19, 9, 58), 60.0, null, "OK");

        assertTrue(leases.tryAcquire(RollupService.JOB_NAME, "owner-A", 60_000L));
        // 同 owner 重入幂等（并延长租约）
        assertTrue(leases.tryAcquire(RollupService.JOB_NAME, "owner-A", 60_000L));
        assertTrue(leases.holds(RollupService.JOB_NAME, "owner-A"));

        RollupRunResult blocked = service.runAll(NOW, "owner-B");
        assertFalse(blocked.executed());
        assertFalse(blocked.leaseAcquired());
        assertEquals(0, blocked.totalRowsWritten());
        assertTrue(store.rollups.isEmpty(), "未抢到租约不得写入任何数据");
        assertNull(store.watermark("5m"), "未抢到租约不得推进水位");
        assertFalse(leases.release(RollupService.JOB_NAME, "owner-B"), "非持有者不能释放租约");
        assertTrue(leases.holds(RollupService.JOB_NAME, "owner-A"), "错误 owner 的 release 不得误伤当前租约");

        // 租约到期（60s）后 owner-B 可抢占并运行
        time.advance(Duration.ofSeconds(61));
        RollupRunResult taken = service.runAll(time.now(), "owner-B");
        assertTrue(taken.executed());
        assertTrue(taken.leaseAcquired());
        assertFalse(store.rollups.isEmpty());
        assertFalse(leases.holds(RollupService.JOB_NAME, "owner-B"), "finally 释放后不再持有");
        assertTrue(leases.tryAcquire(RollupService.JOB_NAME, "owner-C", 60_000L), "释放后其它 owner 可立即获取");
        assertTrue(leases.release(RollupService.JOB_NAME, "owner-C"));
    }

    @Test
    void lease_contract_renewRequiresUnexpiredOwnership() {
        assertTrue(leases.tryAcquire("job-x", "A", 10_000L));
        assertFalse(leases.tryAcquire("job-x", "B", 10_000L));
        assertFalse(leases.renew("job-x", "B", 10_000L), "非 owner 不可续期");
        assertTrue(leases.renew("job-x", "A", 20_000L), "owner 在有效期内可续期并延长");
        JobLeaseInfo info = leases.current("job-x");
        assertNotNull(info);
        assertEquals("A", info.owner());
        assertEquals(time.now().plusSeconds(20), info.leaseUntil());
        // 续期把到期时间延长：再过 15s 仍被占用
        time.advance(Duration.ofSeconds(15));
        assertFalse(leases.tryAcquire("job-x", "B", 10_000L), "续期后到期时间已延长");
        time.advance(Duration.ofSeconds(6));
        assertTrue(leases.tryAcquire("job-x", "B", 10_000L), "续期后的租约到期后可被抢占");
        assertTrue(leases.release("job-x", "B"));
        assertFalse(leases.release("job-x", "B"), "重复释放返回 false");
        assertFalse(leases.holds("job-x", "B"));
    }

    // ------------------------------------------------------------ scheduler

    @Test
    void scheduler_swallowsRollupFailure_andStillRunsRetention() {
        RollupService broken = new RollupService(store, leases, time, configs) {
            @Override
            public RollupRunResult runAll(LocalDateTime now, String owner) {
                throw new IllegalStateException("simulated rollup failure");
            }
        };
        RollupRetentionService retention = new RollupRetentionService(store, leases, time, configs);
        RollupScheduler scheduler = new RollupScheduler(broken, retention, time);
        assertDoesNotThrow(scheduler::tick, "后台任务异常不得逃出 @Scheduled 方法");
        JobLeaseInfo after = leaseStore.find(RollupRetentionService.JOB_NAME);
        assertNotNull(after, "汇总失败后清理任务仍应执行");
        assertEquals(0, after.leaseUntil().compareTo(time.now()), "清理任务执行完应释放租约");
        assertNull(leaseStore.find(RollupService.JOB_NAME), "汇总在抢租约前就抛错，不应留下永久占用");
    }

    @Test
    void scheduler_swallowsRetentionFailure_andStillRunsRollup() {
        store.addRaw("HOST", 1L, "m", at(19, 9, 57), 50.0, null, "OK");
        RollupRetentionService brokenRetention = new RollupRetentionService(store, leases, time, configs) {
            @Override
            public RetentionRunResult run(LocalDateTime now, String owner) {
                throw new IllegalStateException("simulated retention failure");
            }
        };
        RollupScheduler scheduler = new RollupScheduler(service, brokenRetention, time);
        assertDoesNotThrow(scheduler::tick);
        assertFalse(store.rollups.isEmpty(), "清理失败不影响汇总");
        assertEquals(0, leaseStore.find(RollupService.JOB_NAME).leaseUntil().compareTo(time.now()),
            "汇总任务执行完应释放租约");
    }

    // ------------------------------------------------------------ retention

    private static RollupRow seed(String gran, String type, long id, String metric, LocalDateTime bucket) {
        return new RollupRow(type, id, metric, gran, bucket, 1.0, 1.0, 1.0, 1.0, null, 1, 1, 0, 0);
    }

    @Test
    void retention_deletesOnlyExpiredBucketsByGranularityInSmallBatches_andRawByCollectedAt() {
        // 5m：3 个过期桶 + 1 个未过期桶；1h/12h 各 1 过期 1 未过期；raw 3 条过期 + 1 条未过期
        store.seedRollup(seed("5m", "HOST", 1L, "m", at(18, 8, 0)));
        store.seedRollup(seed("5m", "HOST", 1L, "m", at(18, 8, 5)));
        store.seedRollup(seed("5m", "HOST", 1L, "m", at(18, 8, 10)));
        store.seedRollup(seed("5m", "HOST", 1L, "m", at(18, 11, 0)));
        store.seedRollup(seed("1h", "HOST", 1L, "m", at(17, 8, 0)));
        store.seedRollup(seed("1h", "HOST", 1L, "m", at(17, 12, 0)));
        store.seedRollup(seed("12h", "HOST", 1L, "m", at(16, 0, 0)));
        store.seedRollup(seed("12h", "HOST", 1L, "m", at(16, 12, 0)));
        store.addRaw("HOST", 1L, "m", at(18, 8, 0), 1.0, null, "OK");
        store.addRaw("HOST", 1L, "m", at(18, 8, 1), 1.0, null, "OK");
        store.addRaw("HOST", 1L, "m", at(18, 8, 2), 1.0, null, "OK");
        store.addRaw("HOST", 1L, "m", at(18, 12, 0), 1.0, null, "OK");

        configs.set("metric_5m_retention_days", 1);
        configs.set("metric_1h_retention_days", 2);
        configs.set("metric_12h_retention_days", 3);
        configs.set("metric_raw_retention_days", 1);
        configs.set("metric_retention_batch", 1);
        configs.set("metric_retention_max_batches", 2);
        RollupRetentionService retention = new RollupRetentionService(store, leases, time, configs);

        // 租约被占用时跳过，不删任何数据
        assertTrue(leases.tryAcquire(RollupRetentionService.JOB_NAME, "other", 60_000L));
        RetentionRunResult skipped = retention.run(NOW, "me");
        assertFalse(skipped.executed());
        assertEquals(8, store.rollups.size());
        assertEquals(4, store.raw.size());
        assertTrue(leases.release(RollupRetentionService.JOB_NAME, "other"));

        // 第 1 轮：每粒度最多 2 批 × 每批 1 桶 → 5m 删 2 个过期桶；1h/12h 各删 1 个过量桶；raw 删 2 条
        RetentionRunResult r1 = retention.run(NOW, "me");
        assertTrue(r1.executed());
        assertEquals(Map.of("5m", 2, "1h", 1, "12h", 1), r1.deletedRollupByGranularity());
        assertEquals(4, r1.deletedRollupRows());
        assertEquals(2, r1.deletedRawRows());
        assertNull(store.get("HOST", 1L, "m", "5m", at(18, 8, 0)));
        assertNull(store.get("HOST", 1L, "m", "5m", at(18, 8, 5)));
        assertNotNull(store.get("HOST", 1L, "m", "5m", at(18, 8, 10)), "超出本轮批次的过期桶留待下一轮");
        assertNotNull(store.get("HOST", 1L, "m", "5m", at(18, 11, 0)), "未过期桶不得删除");
        assertNull(store.get("HOST", 1L, "m", "1h", at(17, 8, 0)));
        assertNotNull(store.get("HOST", 1L, "m", "1h", at(17, 12, 0)));
        assertNull(store.get("HOST", 1L, "m", "12h", at(16, 0, 0)));
        assertNotNull(store.get("HOST", 1L, "m", "12h", at(16, 12, 0)));
        assertEquals(2, store.raw.size());
        // 只按时间删除：未过期的 raw 12:00 仍在
        assertTrue(store.raw.stream().anyMatch(s -> s.collectedAt().equals(at(18, 12, 0))));

        // 第 2 轮：5m 删掉最后 1 个过期桶；raw 删掉最后 1 条过期；1h/12h 无可删
        RetentionRunResult r2 = retention.run(NOW, "me");
        assertEquals(Map.of("5m", 1, "1h", 0, "12h", 0), r2.deletedRollupByGranularity());
        assertEquals(1, r2.deletedRawRows());
        assertEquals(3, store.rollups.size());   // 只剩各粒度未过期的 1 行
        assertEquals(1, store.raw.size());

        // 第 3 轮：全部过期数据已删，无操作幂等
        RetentionRunResult r3 = retention.run(NOW, "me");
        assertEquals(0, r3.deletedRollupRows());
        assertEquals(0, r3.deletedRawRows());
        assertEquals(3, store.rollups.size());

        // 保留期配置为 0 时关闭该粒度清理（防误删全部）；其它粒度按各自配置
        store.seedRollup(seed("5m", "HOST", 1L, "m", at(18, 8, 0)));
        configs.set("metric_5m_retention_days", 0);
        RetentionRunResult r4 = retention.run(NOW, "me");
        assertEquals(0, r4.deletedRollupByGranularity().get("5m"));
        assertNotNull(store.get("HOST", 1L, "m", "5m", at(18, 8, 0)), "0 天保留期必须视为关闭，不得清空");
    }

    // ============================================================ in-memory fakes

    static class MutableTime extends TimeService {
        LocalDateTime now;

        MutableTime(LocalDateTime start) {
            super(new DemxProperties());
            this.now = start;
        }

        @Override
        public LocalDateTime now() {
            return now;
        }

        void advance(Duration d) {
            now = now.plus(d);
        }
    }

    static class MemConfigStore extends ConfigStore {
        final Map<String, Integer> values = new HashMap<>();

        MemConfigStore() {
            super(new JdbcTemplate());
        }

        MemConfigStore set(String key, int value) {
            values.put(key, value);
            return this;
        }

        @Override
        public int systemConfigInt(String key, int fallback) {
            Integer v = values.get(key);
            return v == null ? fallback : v;
        }
    }

    /** 内存版 JOB_LEASE：语义同 SQL（到期或同 owner 可抢占；renew 需未过期且同 owner；release 仅 owner）。 */
    static class MemJobLeaseStore extends JobLeaseStore {
        final Map<String, JobLeaseInfo> rows = new LinkedHashMap<>();

        MemJobLeaseStore() {
            super(new JdbcTemplate());
        }

        @Override
        public JobLeaseInfo find(String jobName) {
            return rows.get(jobName);
        }

        @Override
        public boolean tryAcquire(String jobName, String owner, LocalDateTime now, LocalDateTime leaseUntil) {
            JobLeaseInfo cur = rows.get(jobName);
            if (cur != null && cur.leaseUntil() != null && cur.leaseUntil().isAfter(now)
                && !cur.owner().equals(owner)) {
                return false;
            }
            rows.put(jobName, new JobLeaseInfo(jobName, owner, leaseUntil, now));
            return true;
        }

        @Override
        public boolean renew(String jobName, String owner, LocalDateTime now, LocalDateTime leaseUntil) {
            JobLeaseInfo cur = rows.get(jobName);
            if (cur == null || !cur.owner().equals(owner) || !cur.leaseUntil().isAfter(now)) {
                return false;
            }
            rows.put(jobName, new JobLeaseInfo(jobName, owner, leaseUntil, now));
            return true;
        }

        @Override
        public boolean release(String jobName, String owner, LocalDateTime now) {
            JobLeaseInfo cur = rows.get(jobName);
            if (cur == null || !cur.owner().equals(owner) || !cur.leaseUntil().isAfter(now)) {
                return false;
            }
            rows.put(jobName, new JobLeaseInfo(jobName, owner, now, now));
            return true;
        }
    }

    /** 内存版 RollupStore：与 RollupStore SQL 语义一致（upsert 主键覆盖、水位/脏区间、按时间查询/删除）。 */
    static class MemRollupStore extends RollupStore {
        final List<RawSampleRow> raw = new ArrayList<>();
        final Map<String, RollupRow> rollups = new LinkedHashMap<>();
        final Map<String, RollupWatermark> watermarks = new LinkedHashMap<>();
        long seq = 1;

        MemRollupStore() {
            super(new JdbcTemplate());
        }

        static String k(String type, long id, String metric, String gran, LocalDateTime bucket) {
            return type + "|" + id + "|" + metric + "|" + gran + "|" + bucket;
        }

        RawSampleRow addRaw(String type, long id, String metric, LocalDateTime at, Double value, String text,
                            String status) {
            RawSampleRow row = new RawSampleRow(type, id, metric, seq++, at, value, text, status);
            raw.add(row);
            return row;
        }

        void seedRollup(RollupRow row) {
            rollups.put(k(row.resourceType(), row.resourceId(), row.metric(), row.granularity(), row.bucketStart()),
                row);
        }

        RollupRow get(String type, long id, String metric, String gran, LocalDateTime bucket) {
            return rollups.get(k(type, id, metric, gran, bucket));
        }

        @Override
        public LocalDateTime earliestRawCollectedAt() {
            return raw.stream().map(RawSampleRow::collectedAt).min(Comparator.naturalOrder()).orElse(null);
        }

        @Override
        public LocalDateTime earliestBucket(String granularity) {
            return rollups.values().stream().filter(r -> r.granularity().equals(granularity))
                .map(RollupRow::bucketStart).min(Comparator.naturalOrder()).orElse(null);
        }

        @Override
        public List<RawSampleRow> rawSamples(LocalDateTime from, LocalDateTime to) {
            List<RawSampleRow> out = new ArrayList<>();
            for (RawSampleRow s : raw) {
                if (!s.collectedAt().isBefore(from) && s.collectedAt().isBefore(to)) {
                    out.add(s);
                }
            }
            out.sort(Comparator.comparing(RawSampleRow::resourceType).thenComparingLong(RawSampleRow::resourceId)
                .thenComparing(RawSampleRow::metric).thenComparing(RawSampleRow::collectedAt)
                .thenComparingLong(RawSampleRow::sampleId));
            return out;
        }

        @Override
        public List<RollupRow> rollupInputs(String sourceGranularity, LocalDateTime from, LocalDateTime to) {
            List<RollupRow> out = new ArrayList<>();
            for (RollupRow r : rollups.values()) {
                if (r.granularity().equals(sourceGranularity) && !r.bucketStart().isBefore(from)
                    && r.bucketStart().isBefore(to)) {
                    out.add(r);
                }
            }
            out.sort(Comparator.comparing(RollupRow::resourceType).thenComparingLong(RollupRow::resourceId)
                .thenComparing(RollupRow::metric).thenComparing(RollupRow::bucketStart));
            return out;
        }

        @Override
        public void upsertAll(List<RollupRow> rows, LocalDateTime now) {
            for (RollupRow r : rows) {
                seedRollup(r);
            }
        }

        @Override
        public RollupWatermark watermark(String granularity) {
            return watermarks.get(granularity);
        }

        @Override
        public void saveWatermark(String granularity, LocalDateTime watermark, LocalDateTime now) {
            RollupWatermark old = watermarks.get(granularity);
            watermarks.put(granularity, new RollupWatermark(granularity, watermark,
                old == null ? null : old.dirtyFrom(), old == null ? null : old.dirtyTo(), now, now,
                old == null ? 0L : old.dirtyVersion()));
        }

        @Override
        public void markDirty(String granularity, LocalDateTime from, LocalDateTime to, LocalDateTime now) {
            RollupWatermark old = watermarks.get(granularity);
            LocalDateTime df = old == null || old.dirtyFrom() == null ? from
                : (from.isBefore(old.dirtyFrom()) ? from : old.dirtyFrom());
            LocalDateTime dt = old == null || old.dirtyTo() == null ? to
                : (to.isAfter(old.dirtyTo()) ? to : old.dirtyTo());
            long version = (old == null ? 0L : old.dirtyVersion()) + 1;
            watermarks.put(granularity, new RollupWatermark(granularity, old == null ? null : old.watermark(),
                df, dt, old == null ? null : old.lastRunAt(), now, version));
        }

        @Override
        public boolean clearDirtyIfVersion(String granularity, LocalDateTime now, long expectedVersion) {
            RollupWatermark old = watermarks.get(granularity);
            if (old != null && old.dirtyVersion() == expectedVersion && old.dirtyFrom() != null) {
                watermarks.put(granularity, new RollupWatermark(granularity, old.watermark(), null, null,
                    old.lastRunAt(), now, old.dirtyVersion()));
                return true;
            }
            return false;
        }

        @Override
        public boolean advanceDirtyFromIfVersion(String granularity, LocalDateTime from, LocalDateTime to,
                                                 LocalDateTime newFrom, LocalDateTime now, long expectedVersion) {
            RollupWatermark old = watermarks.get(granularity);
            if (old != null && old.dirtyVersion() == expectedVersion && from.equals(old.dirtyFrom())
                && to.equals(old.dirtyTo())) {
                watermarks.put(granularity, new RollupWatermark(granularity, old.watermark(), newFrom, old.dirtyTo(),
                    old.lastRunAt(), now, old.dirtyVersion()));
                return true;
            }
            return false;
        }

        @Override
        public List<RawSampleRow> queryRaw(String resourceType, long resourceId, String metric, LocalDateTime from,
                                           LocalDateTime to, int maxRows) {
            List<RawSampleRow> out = new ArrayList<>();
            for (RawSampleRow s : raw) {
                if (s.resourceType().equals(resourceType) && s.resourceId() == resourceId
                    && s.metric().equals(metric) && !s.collectedAt().isBefore(from) && s.collectedAt().isBefore(to)) {
                    out.add(s);
                }
            }
            out.sort(Comparator.comparing(RawSampleRow::collectedAt).thenComparingLong(RawSampleRow::sampleId));
            return out.size() > maxRows ? new ArrayList<>(out.subList(0, maxRows)) : out;
        }

        @Override
        public List<RollupRow> queryRollups(String resourceType, long resourceId, String metric, String granularity,
                                            LocalDateTime from, LocalDateTime to, int maxRows) {
            List<RollupRow> out = new ArrayList<>();
            for (RollupRow r : rollups.values()) {
                if (r.resourceType().equals(resourceType) && r.resourceId() == resourceId
                    && r.metric().equals(metric) && r.granularity().equals(granularity)
                    && !r.bucketStart().isBefore(from) && r.bucketStart().isBefore(to)) {
                    out.add(r);
                }
            }
            out.sort(Comparator.comparing(RollupRow::bucketStart));
            return out.size() > maxRows ? new ArrayList<>(out.subList(0, maxRows)) : out;
        }

        @Override
        public boolean resourceExists(String resourceType, long resourceId) {
            return true;
        }

        @Override
        public int deleteRollupBucketsBefore(String granularity, LocalDateTime cutoff, int maxBuckets) {
            List<LocalDateTime> buckets = new ArrayList<>();
            for (RollupRow r : rollups.values()) {
                if (r.granularity().equals(granularity) && r.bucketStart().isBefore(cutoff)
                    && !buckets.contains(r.bucketStart())) {
                    buckets.add(r.bucketStart());
                }
            }
            buckets.sort(Comparator.naturalOrder());
            List<LocalDateTime> chosen = new ArrayList<>(buckets.subList(0, Math.min(maxBuckets, buckets.size())));
            int removed = 0;
            for (LocalDateTime b : chosen) {
                int before = rollups.size();
                rollups.values().removeIf(r -> r.granularity().equals(granularity) && r.bucketStart().equals(b));
                removed += before - rollups.size();
            }
            return removed;
        }

        @Override
        public int deleteRawBefore(LocalDateTime cutoff, int maxRows) {
            List<RawSampleRow> expired = new ArrayList<>();
            for (RawSampleRow s : raw) {
                if (s.collectedAt().isBefore(cutoff)) {
                    expired.add(s);
                }
            }
            expired.sort(Comparator.comparingLong(RawSampleRow::sampleId));
            List<RawSampleRow> chosen = expired.subList(0, Math.min(maxRows, expired.size()));
            raw.removeAll(chosen);
            return chosen.size();
        }
    }
}
