package com.southgrid.demx.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * W1.6 collect.now 映射单测：ALL → 主机全部槽 + 全部已启用 DB 的全部族槽；HOST → 仅主机；
 * 触发只置“立即到期”并立即返回，不同步等待 JDBC；同族不重叠由 CollectionScheduler 保证。
 * 不依赖 /proc 真数据（不调用 HostCollector.collect，仅用假任务替代调度槽）。
 */
class AgentMainTest {
    private static AgentMain newMain(Path home) throws Exception {
        Files.createDirectories(home.resolve("conf"));
        Files.writeString(home.resolve("conf").resolve("agent.properties"), String.join("\n",
            "server.url=http://127.0.0.1:1",
            "agent.key=0123456789abcdef0123456789abcdef",
            "agent.enroll.key=enroll-key-12345678",
            "agent.version=0.2.0-test",
            "command.poll.interval.ms=5000",
            "state.file=data/state.properties"));
        AgentConfig config = AgentConfig.load(home);
        Constructor<AgentMain> c = AgentMain.class.getDeclaredConstructor(AgentConfig.class);
        c.setAccessible(true);
        return c.newInstance(config);
    }

    private static void setField(AgentMain main, String name, Object value) throws Exception {
        Field f = AgentMain.class.getDeclaredField(name);
        f.setAccessible(true);
        f.set(main, value);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> triggerCollect(AgentMain main, String target) throws Exception {
        Method m = AgentMain.class.getDeclaredMethod("triggerCollect", String.class);
        m.setAccessible(true);
        return (Map<String, Object>) m.invoke(main, target);
    }

    @Test
    void collectNowTriggersHostAndEnabledDbFamiliesWithoutWaitingForJdbc(@TempDir Path dir) throws Exception {
        AgentMain main = newMain(dir);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch blockingStarted = new CountDownLatch(1);
        Map<String, AtomicInteger> batches = new ConcurrentHashMap<>();
        CollectionScheduler.Listener listener = new CollectionScheduler.Listener() {
            @Override
            public void onSamples(String slotKey, List<AgentSample> samples) {
                batches.computeIfAbsent(slotKey, k -> new AtomicInteger()).incrementAndGet();
            }
        };
        CollectionScheduler scheduler = new CollectionScheduler(listener, 2, 16, 10);
        scheduler.setSlots(List.of(
            new CollectionScheduler.SlotSpec("HOST", "HOST", 0, () -> {
                batches.computeIfAbsent("HOST", k -> new AtomicInteger());
                return List.of(AgentSample.ok("host.stat", "HOST", 1, "host.cpu.usage_percent", 1.0, "%"));
            }),
            new CollectionScheduler.SlotSpec("DB:1:db.info", "DB:1", 0, () -> {
                batches.computeIfAbsent("DB:1:db.info", k -> new AtomicInteger());
                return List.of();
            }),
            new CollectionScheduler.SlotSpec("DB:1:db.stat", "DB:1", 0, () -> {
                // 阻塞的假 collector：只占 DB:1 工作线程，不阻塞调用方（collect.now 必须立即返回）
                blockingStarted.countDown();
                while (release.getCount() > 0) {
                    try {
                        release.await(50, TimeUnit.MILLISECONDS);
                    } catch (InterruptedException e) {
                        // 模拟不响应中断的慢 JDBC
                    }
                }
                batches.computeIfAbsent("DB:1:db.stat", k -> new AtomicInteger());
                return List.of();
            }),
            new CollectionScheduler.SlotSpec("DB:2:db.memory", "DB:2", 0, () -> {
                batches.computeIfAbsent("DB:2:db.memory", k -> new AtomicInteger());
                return List.of();
            }),
            // 已禁用 DB（不在 enabledDbIds）的槽不应被 collect.now 触发
            new CollectionScheduler.SlotSpec("DB:3:db.info", "DB:3", 0, () -> {
                batches.computeIfAbsent("DB:3:db.info", k -> new AtomicInteger());
                return List.of();
            })));
        scheduler.start();
        try {
            setField(main, "scheduler", scheduler);
            setField(main, "enabledDbIds", Set.of(1L, 2L));

            long t0 = System.currentTimeMillis();
            Map<String, Object> all = triggerCollect(main, "ALL");
            long elapsed = System.currentTimeMillis() - t0;
            assertTrue(elapsed < 500, "collect.now must return without waiting for JDBC (took " + elapsed + "ms)");
            assertEquals(true, all.get("triggered"));
            assertEquals(true, all.get("host"));
            assertEquals(2, all.get("databases"));
            // HOST(1) + DB:1 两个槽(info,stat) + DB:2 一个槽(memory) = 4；DB:3 已禁用不在范围内
            assertEquals(4, all.get("requestedSlots"));
            assertTrue(blockingStarted.await(2, TimeUnit.SECONDS), "blocking DB:1 slot should have started");
            release.countDown();
            assertTrue(scheduler.awaitIdle(3000), "all triggered slots should complete after the block is released");
            assertEquals(1, scheduler.health().get("HOST").runCount);
            assertEquals(1, scheduler.health().get("DB:1:db.info").runCount);
            assertEquals(1, scheduler.health().get("DB:1:db.stat").successCount);
            assertEquals(1, scheduler.health().get("DB:2:db.memory").runCount);
            assertEquals(0, scheduler.health().get("DB:3:db.info").runCount,
                "disabled DB must not be triggered by collect.now");
        } finally {
            release.countDown();
            scheduler.close();
        }
    }

    @Test
    void collectNowHostOnlyAndDisabledDbExcluded(@TempDir Path dir) throws Exception {
        AgentMain main = newMain(dir);
        CollectionScheduler scheduler = new CollectionScheduler((key, samples) -> { }, 1, 8, 10);
        AtomicInteger db1Runs = new AtomicInteger();
        AtomicInteger hostRuns = new AtomicInteger();
        scheduler.setSlots(List.of(
            new CollectionScheduler.SlotSpec("HOST", "HOST", 0, () -> {
                hostRuns.incrementAndGet();
                return List.of();
            }),
            new CollectionScheduler.SlotSpec("DB:1:db.info", "DB:1", 0, () -> {
                db1Runs.incrementAndGet();
                return List.of();
            }),
            new CollectionScheduler.SlotSpec("DB:3:db.info", "DB:3", 0, () -> List.of())));
        scheduler.start();
        try {
            setField(main, "scheduler", scheduler);
            setField(main, "enabledDbIds", Set.of(1L)); // DB:3 已禁用
            Map<String, Object> hostOnly = triggerCollect(main, "HOST");
            assertEquals(true, hostOnly.get("triggered"));
            assertEquals(true, hostOnly.get("host"));
            assertEquals(0, hostOnly.get("databases"));
            assertEquals(1, hostOnly.get("requestedSlots"));
            waitFor(() -> scheduler.health().get("HOST").successCount == 1, 2000);
            Thread.sleep(100);
            assertEquals(1, hostRuns.get());
            assertEquals(0, db1Runs.get(), "HOST target must not trigger DB families");

            Map<String, Object> all = triggerCollect(main, "ALL");
            assertEquals(2, all.get("requestedSlots"), "HOST + enabled DB:1 only");
            assertEquals(1, all.get("databases"));
            waitFor(() -> db1Runs.get() == 1 && scheduler.health().get("HOST").successCount == 2, 2000);
            assertEquals(1, db1Runs.get());
            assertEquals(2, hostRuns.get());
        } finally {
            scheduler.close();
        }
    }

    @Test
    void protocolCapabilitiesDeclareCommandsV1AndWhitelist() {
        assertTrue(AgentProtocol.CAPABILITIES.contains("commands.v1"));
        assertTrue(AgentProtocol.CAPABILITIES.contains("agent.ping"));
        assertTrue(AgentProtocol.CAPABILITIES.contains("agent.sync_config"));
        assertTrue(AgentProtocol.CAPABILITIES.contains("collect.now"));
        // 旧能力保留
        assertTrue(AgentProtocol.CAPABILITIES.containsAll(List.of("host", "db", "probe")));
        // W3 语义更新：script.run 作为受控脚本命令加入白名单（平台侧 agent_script_enabled 默认关，
        // 参数必须带 script+sha256 并由平台/Agent 双重校验）。
        // W4.2 语义更新（协议 v1.4）：process.start/stop/restart 进入白名单，但仅对本地白名单内的 systemd unit，
        // 且需 Agent 本地 agent.process.enabled=true + agent.process.services 与平台 agent_process_enabled 双重门禁；
        // 任意 shell/文件写仍不在白名单。
        assertEquals(Set.of("agent.ping", "agent.sync_config", "collect.now", "script.run",
            "process.start", "process.stop", "process.restart"), AgentProtocol.COMMANDS);
        assertEquals("1.4", AgentProtocol.PROTOCOL_VERSION);
        assertFalse(AgentProtocol.COMMANDS.contains("shell.run"));
        assertFalse(AgentProtocol.COMMANDS.contains("file.write"));
        assertTrue(AgentProtocol.COMMANDS.contains("process.start"));
        assertTrue(AgentProtocol.COMMANDS.contains("process.stop"));
        assertTrue(AgentProtocol.COMMANDS.contains("process.restart"));
        assertTrue(AgentProtocol.CAPABILITIES.contains("script.v1"));
        assertTrue(AgentProtocol.CAPABILITIES.contains("exec.v2"));
        assertTrue(AgentProtocol.CAPABILITIES.contains("proc.v1"));
    }

    private static void waitFor(java.util.function.BooleanSupplier c, long ms) throws Exception {
        long end = System.currentTimeMillis() + ms;
        while (System.currentTimeMillis() < end) {
            if (c.getAsBoolean()) {
                return;
            }
            Thread.sleep(10);
        }
        throw new AssertionError("timeout");
    }
}
