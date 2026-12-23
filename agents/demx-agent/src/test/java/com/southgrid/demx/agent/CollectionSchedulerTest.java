package com.southgrid.demx.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * W1.6 采集公平性单测：阻塞假 collector 证明心跳（独立循环线程）与其他族/其他 DB 仍正常；
 * 同族不重叠（跳过并累计 skipped）；周期 0 仅手动触发；关闭/重启线程池不泄漏。
 */
class CollectionSchedulerTest {
    private static final class RecordingListener implements CollectionScheduler.Listener {
        final Map<String, AtomicInteger> sampleBatches = new ConcurrentHashMap<>();
        final Map<String, AtomicInteger> errors = new ConcurrentHashMap<>();

        @Override
        public void onSamples(String slotKey, List<AgentSample> samples) {
            sampleBatches.computeIfAbsent(slotKey, k -> new AtomicInteger()).incrementAndGet();
        }

        @Override
        public void onError(String slotKey, Throwable error) {
            errors.computeIfAbsent(slotKey, k -> new AtomicInteger()).incrementAndGet();
        }

        int batches(String key) {
            AtomicInteger n = sampleBatches.get(key);
            return n == null ? 0 : n.get();
        }
    }

    private static AgentSample sample(String resourceType, long id, String family, String metric) {
        return AgentSample.ok(family, resourceType, id, metric, 1.0, "count");
    }

    private static void waitUntil(Check condition, long timeoutMs, String what) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (condition.ok()) {
                return;
            }
            Thread.sleep(10);
        }
        assertTrue(condition.ok(), "timeout waiting for " + what);
    }

    private interface Check {
        boolean ok();
    }

    private static boolean anyThreadAlive(String prefix) {
        for (Thread t : Thread.getAllStackTraces().keySet()) {
            if (t.isAlive() && t.getName().startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    @Test
    void blockingFamilyDoesNotBlockHeartbeatHostOrOtherDatabases() throws Exception {
        RecordingListener listener = new RecordingListener();
        CountDownLatch block = new CountDownLatch(1);
        CountDownLatch blockStarted = new CountDownLatch(1);
        AtomicInteger blockingActive = new AtomicInteger();

        List<CollectionScheduler.SlotSpec> slots = new ArrayList<>();
        slots.add(new CollectionScheduler.SlotSpec("HOST", "HOST", 30, () ->
            List.of(sample("HOST", 1, Metrics.HOST_FAMILY, "host.cpu.usage_percent"))));
        // 故意不响应中断的阻塞假 collector（模拟慢 JDBC：socketTimeout 到点前线程被占住）
        slots.add(new CollectionScheduler.SlotSpec("DB:1:db.stat", "DB:1", 30, () -> {
            blockingActive.incrementAndGet();
            blockStarted.countDown();
            try {
                while (block.getCount() > 0) {
                    try {
                        block.await(50, TimeUnit.MILLISECONDS);
                    } catch (InterruptedException e) {
                        // 故意忽略中断：模拟对 interrupt 不敏感的慢 JDBC
                    }
                }
                return List.of(sample("DB", 1, "db.stat", "db.sessions.total"));
            } finally {
                blockingActive.decrementAndGet();
            }
        }));
        slots.add(new CollectionScheduler.SlotSpec("DB:1:db.info", "DB:1", 30, () ->
            List.of(sample("DB", 1, "db.info", "db.instance.open"))));
        slots.add(new CollectionScheduler.SlotSpec("DB:2:db.stat", "DB:2", 30, () ->
            List.of(sample("DB", 2, "db.stat", "db.sessions.total"))));

        CollectionScheduler scheduler = new CollectionScheduler(listener, 2, 32, 20);
        scheduler.setSlots(slots);
        scheduler.start();

        // 心跳是 AgentMain 使用的同一个独立循环线程封装（AgentLoops），与采集池完全隔离。
        AtomicInteger heartbeats = new AtomicInteger();
        AgentLoops.Loop heartbeat = AgentLoops.start("test-heartbeat", 20, heartbeats::incrementAndGet);
        try {
            assertTrue(blockStarted.await(3000, TimeUnit.MILLISECONDS), "blocking collector should start");
            long deadline = System.currentTimeMillis() + 3000;
            while (System.currentTimeMillis() < deadline
                && !(listener.batches("HOST") >= 2 && listener.batches("DB:1:db.info") >= 2
                && listener.batches("DB:2:db.stat") >= 2)) {
                Thread.sleep(20);
            }
            // 阻塞 collector 仍未释放
            assertEquals(1L, block.getCount());
            assertTrue(listener.batches("HOST") >= 2, "host collection should continue while DB:1:db.stat blocks");
            assertTrue(listener.batches("DB:1:db.info") >= 2,
                "another family of the same DB should continue with its own pool slot/thread");
            assertTrue(listener.batches("DB:2:db.stat") >= 2,
                "another DB should not be serialized behind the blocked DB");
            assertTrue(heartbeats.get() >= 3, "heartbeat loop should keep beating while a collector is blocked");
            waitUntil(() -> scheduler.health().get("DB:1:db.stat").skippedCount >= 1, 3000,
                "non-overlapping skip on the blocked slot");
            assertTrue(blockingActive.get() <= 1, "blocking slot must never overlap itself");
            assertTrue(!listener.errors.containsKey("HOST"));
        } finally {
            block.countDown();
            assertTrue(scheduler.awaitIdle(3000), "scheduler should become idle after the block is released");
            heartbeat.close();
            scheduler.close();
        }
        assertTrue(heartbeats.get() >= 3);
        // 假 collector 即使不响应中断也不影响 close 返回，且 daemon 线程最终退出
        waitUntil(() -> !heartbeat.isAlive(), 2000, "heartbeat loop exit");
        waitUntil(() -> !anyThreadAlive("demx-collect-"), 2000, "collector threads exit");
        waitUntil(() -> !anyThreadAlive("test-heartbeat"), 2000, "heartbeat thread exit");
        CollectionScheduler.SlotHealth blockedHealth = scheduler.health().get("DB:1:db.stat");
        assertTrue(blockedHealth.successCount >= 1, "blocked slot should complete after release");
        assertTrue(blockedHealth.skippedCount >= 1);
        assertTrue(blockedHealth.queueRejectedCount == 0);
        assertTrue(blockedHealth.lastDurationMs >= 0);
    }

    @Test
    void sameSlotNeverOverlapsAndSkipsWhenPreviousRunIsSlow() throws Exception {
        RecordingListener listener = new RecordingListener();
        AtomicInteger active = new AtomicInteger();
        AtomicInteger maxActive = new AtomicInteger();
        List<CollectionScheduler.SlotSpec> slots = List.of(new CollectionScheduler.SlotSpec("DB:7:db.stat", "DB:7", 20, () -> {
            int now = active.incrementAndGet();
            maxActive.accumulateAndGet(now, Math::max);
            try {
                Thread.sleep(70);
            } finally {
                active.decrementAndGet();
            }
            return List.of(sample("DB", 7, "db.stat", "db.sessions.total"));
        }));
        CollectionScheduler scheduler = new CollectionScheduler(listener, 2, 16, 10);
        scheduler.setSlots(slots);
        scheduler.start();
        try {
            waitUntil(() -> scheduler.health().get("DB:7:db.stat").successCount >= 3, 3000, "three serial runs");
            CollectionScheduler.SlotHealth h = scheduler.health().get("DB:7:db.stat");
            assertEquals(1, maxActive.get(), "same slot must never run concurrently");
            assertTrue(h.skippedCount >= 1, "overdue ticks while running must be skipped, not queued");
            assertTrue(h.successCount >= 3);
        } finally {
            scheduler.close();
        }
        assertTrue(active.get() <= 1);
    }

    @Test
    void periodZeroSlotRunsOnlyWhenTriggered() throws Exception {
        RecordingListener listener = new RecordingListener();
        AtomicInteger runs = new AtomicInteger();
        List<CollectionScheduler.SlotSpec> slots = List.of(
            new CollectionScheduler.SlotSpec("HOST", "HOST", 0, () -> {
                runs.incrementAndGet();
                return List.of(sample("HOST", 1, Metrics.HOST_FAMILY, "host.cpu.usage_percent"));
            }),
            new CollectionScheduler.SlotSpec("DB:3:db.info", "DB:3", 0, () -> {
                runs.incrementAndGet();
                return List.of(sample("DB", 3, "db.info", "db.instance.open"));
            }));
        CollectionScheduler scheduler = new CollectionScheduler(listener, 2, 16, 10);
        scheduler.setSlots(slots);
        scheduler.start();
        try {
            Thread.sleep(200);
            assertEquals(0, runs.get(), "period=0 slots must not run automatically");
            assertTrue(scheduler.triggerNow("HOST"));
            waitUntil(() -> runs.get() == 1, 2000, "manual HOST trigger");
            Thread.sleep(120);
            assertEquals(1, runs.get(), "a period=0 slot runs once per trigger");
            assertEquals(1, scheduler.triggerGroup("DB:3"));
            waitUntil(() -> runs.get() == 2, 2000, "manual DB group trigger");
            assertTrue(!scheduler.triggerNow("NO_SUCH_SLOT"));
            assertTrue(scheduler.awaitIdle(2000));
            assertEquals(1, listener.batches("HOST"));
            assertEquals(1, listener.batches("DB:3:db.info"));
        } finally {
            scheduler.close();
        }
    }

    @Test
    void exceptionInOneFamilyIsReportedAsErrorAndDoesNotAffectOthers() throws Exception {
        RecordingListener listener = new RecordingListener();
        List<CollectionScheduler.SlotSpec> slots = List.of(
            new CollectionScheduler.SlotSpec("DB:5:db.redo", "DB:5", 20, () -> {
                throw new IllegalStateException("simulated slow JDBC timeout");
            }),
            new CollectionScheduler.SlotSpec("DB:5:db.trx", "DB:5", 20, () ->
                List.of(sample("DB", 5, "db.trx", "db.trx.active_count"))));
        CollectionScheduler scheduler = new CollectionScheduler(listener, 2, 16, 10);
        scheduler.setSlots(slots);
        scheduler.start();
        try {
            waitUntil(() -> scheduler.health().get("DB:5:db.redo").errorCount >= 2, 3000, "failing slot error count");
            assertTrue(listener.errors.get("DB:5:db.redo").get() >= 2);
            assertTrue(listener.batches("DB:5:db.trx") >= 2, "sibling family must keep collecting");
            CollectionScheduler.SlotHealth h = scheduler.health().get("DB:5:db.redo");
            assertTrue(h.consecutiveFailures >= 1);
            assertTrue(h.lastError != null && h.lastError.contains("simulated slow JDBC timeout"));
        } finally {
            scheduler.close();
        }
    }

    @Test
    void closeReturnsPromptlyAndStopsWorkerThreadsEvenWhenJdbcHangs() throws Exception {
        RecordingListener listener = new RecordingListener();
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger interrupts = new AtomicInteger();
        CollectionScheduler scheduler = new CollectionScheduler(listener, 1, 4, 10);
        scheduler.setSlots(List.of(new CollectionScheduler.SlotSpec("DB:9:db.info", "DB:9", 20, () -> {
            started.countDown();
            while (release.getCount() > 0) {
                try {
                    release.await(50, TimeUnit.MILLISECONDS);
                } catch (InterruptedException e) {
                    interrupts.incrementAndGet();
                }
            }
            return List.of(sample("DB", 9, "db.info", "db.instance.open"));
        })));
        scheduler.start();
        assertTrue(started.await(2000, TimeUnit.MILLISECONDS));
        long t0 = System.currentTimeMillis();
        scheduler.close();
        long elapsed = System.currentTimeMillis() - t0;
        assertTrue(elapsed < 3000, "close() must not block on a hanging JDBC worker (took " + elapsed + "ms)");
        scheduler.close(); // idempotent
        assertTrue(interrupts.get() >= 1, "shutdownNow should interrupt the hanging worker");
        release.countDown();
        waitUntil(() -> !anyThreadAlive("demx-collect-"), 3000, "collector threads exit after close/release");
        // 关闭后不再调度
        int runs = scheduler.health().get("DB:9:db.info").runCount;
        Thread.sleep(150);
        assertEquals(runs, scheduler.health().get("DB:9:db.info").runCount);
    }

    @Test
    void executorForRefusesToCreatePoolsAfterClose() throws Exception {
        CollectionScheduler scheduler = new CollectionScheduler(new RecordingListener(), 1, 4, 10000);
        scheduler.setSlots(List.of(new CollectionScheduler.SlotSpec("HOST", "HOST", 30000, () -> List.of())));
        scheduler.close();
        Method m = CollectionScheduler.class.getDeclaredMethod("executorFor", String.class);
        m.setAccessible(true);
        assertNull(m.invoke(scheduler, "HOST"), "已关闭的调度器不得再创建线程池（close 竞态泄漏）");
        assertNull(m.invoke(scheduler, "DB:77"), "未知组在 close 后同样返回 null");
        java.lang.reflect.Field f = CollectionScheduler.class.getDeclaredField("executors");
        f.setAccessible(true);
        assertTrue(((Map<?, ?>) f.get(scheduler)).isEmpty());
    }

    @Test
    void setSlotsRecomputesNextDueAtForRunningSlotAndZeroPeriodDisables() throws Exception {
        RecordingListener listener = new RecordingListener();
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CollectionScheduler scheduler = new CollectionScheduler(listener, 1, 4, 10);
        scheduler.setSlots(List.of(new CollectionScheduler.SlotSpec("DB:8:db.stat", "DB:8", 60000, () -> {
            started.countDown();
            release.await(5, TimeUnit.SECONDS);
            return List.of(sample("DB", 8, "db.stat", "db.sessions.total"));
        })));
        scheduler.start();
        try {
            assertTrue(started.await(2000, TimeUnit.MILLISECONDS));
            CollectionScheduler.SlotHealth before = scheduler.health().get("DB:8:db.stat");
            assertTrue(before.running);
            assertTrue(before.nextDueAt > System.currentTimeMillis() + 30000, "old 60s due time");
            // 运行中槽位改短周期：nextDueAt 必须按新周期重算，而不是等旧 60s
            scheduler.setSlots(List.of(new CollectionScheduler.SlotSpec("DB:8:db.stat", "DB:8", 1000, () -> List.of())));
            CollectionScheduler.SlotHealth after = scheduler.health().get("DB:8:db.stat");
            assertTrue(after.running);
            assertTrue(after.nextDueAt <= System.currentTimeMillis() + 1500,
                "running slot nextDueAt must be recomputed for the new period: " + after.nextDueAt);
            // 改成 0 → 停用（nextDueAt=MAX），在途完成后也不会再自动跑
            scheduler.setSlots(List.of(new CollectionScheduler.SlotSpec("DB:8:db.stat", "DB:8", 0, () -> List.of())));
            assertEquals(Long.MAX_VALUE, scheduler.health().get("DB:8:db.stat").nextDueAt);
            release.countDown();
            assertTrue(scheduler.awaitIdle(3000));
            Thread.sleep(150);
            assertEquals(1, listener.batches("DB:8:db.stat"), "only the already in-flight run reports; no new automatic run");
            assertEquals(1, scheduler.health().get("DB:8:db.stat").runCount, "period=0 must not be rescheduled");
        } finally {
            release.countDown();
            scheduler.close();
        }
    }

}
