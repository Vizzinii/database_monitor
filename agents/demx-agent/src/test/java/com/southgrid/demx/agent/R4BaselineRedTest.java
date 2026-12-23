package com.southgrid.demx.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * R4 基线红测：只用基线 4acd200 已存在的 API 断言 R4 行为要求，旧代码可编译但会失败。
 * 修复后同一测试通过（保留在套件中防回归）。
 */
class R4BaselineRedTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static void write(Path f, String s) throws IOException {
        Files.createDirectories(f.getParent());
        Files.writeString(f, s, StandardCharsets.UTF_8);
    }

    @Test
    void fourXxUpgradeResultClearsFilesInsteadOfRetryingForever(@TempDir Path home) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        ExecutorService pool = Executors.newCachedThreadPool();
        server.setExecutor(pool);
        server.createContext("/agent/upgrades/", ex -> {
            byte[] b = "{\"code\":\"UPGRADE_NOT_CLAIMED\"}".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(ex.getRequestURI().getPath().endsWith("/result") ? 409 : 200, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        server.start();
        try {
            Path upg = home.resolve("data").resolve("upgrade");
            write(upg.resolve("result-u1.properties"), "status=SUCCEEDED\nfromVersion=1.0\ntoVersion=2.0\n");
            write(upg.resolve("message-u1.txt"), "upgraded");
            write(upg.resolve("current.properties"), "upgradeId=u1\ntargetVersion=2.0\n");
            AgentUpgradeManager m = new AgentUpgradeManager(
                new PlatformClient("http://127.0.0.1:" + server.getAddress().getPort()),
                () -> "agent-r4", () -> "0123456789abcdef0123456789abcdef", home, "2.0", 1L);
            m.pollOnce();
            assertFalse(Files.exists(upg.resolve("result-u1.properties")),
                "4xx 永久拒绝后必须清 result，否则无限重试/锁死");
            assertFalse(Files.exists(upg.resolve("current.properties")), "4xx 后必须清 current 解锁");
        } finally {
            server.stop(0);
            pool.shutdownNow();
        }
    }

    @Test
    void sameVersionReinstallMustNotWriteHealthMarkerWithoutFreshHeartbeat(@TempDir Path home) throws Exception {
        Path upg = home.resolve("data").resolve("upgrade");
        write(upg.resolve("current.properties"), "upgradeId=u-same\ntargetVersion=2.0\nfromVersion=2.0\n");
        AgentUpgradeManager m = new AgentUpgradeManager(new PlatformClient("http://127.0.0.1:1"),
            () -> "agent-r4", () -> "0123456789abcdef0123456789abcdef", home, "2.0", 1L);
        m.pollOnce();
        assertFalse(Files.exists(upg.resolve("health-u-same.ok")),
            "旧同版本进程在心跳成功前/升级开始前不得写健康标记（防同版本重装假健康）");
    }

    @Test
    void schedulerRefusesToCreateExecutorsAfterClose() throws Exception {
        CollectionScheduler s = new CollectionScheduler((k, samples) -> { }, 1, 4, 10000);
        s.setSlots(List.of(new CollectionScheduler.SlotSpec("HOST", "HOST", 30000, () -> List.of())));
        s.close();
        Method m = CollectionScheduler.class.getDeclaredMethod("executorFor", String.class);
        m.setAccessible(true);
        assertNull(m.invoke(s, "HOST"), "关闭后的调度器不得再 new ThreadPoolExecutor（close 竞态泄漏）");
    }

    @Test
    void processMemoryMustUseVmRssKbInsteadOfPageCount(@TempDir Path tmp) throws Exception {
        Path proc = tmp.resolve("proc");
        Path pid = Files.createDirectories(proc.resolve("1234"));
        Files.writeString(proc.resolve("meminfo"), "MemTotal:       1024000 kB\n");
        Files.writeString(proc.resolve("uptime"), "2000.00 1000.00\n");
        Files.writeString(pid.resolve("stat"),
            "1234 (dmserver) S 1 1 0 0 0 0 0 0 0 0 200 100 0 0 20 0 7 0 1000 0 256\n");
        Files.writeString(pid.resolve("cmdline"), "dmserver\0");
        Files.writeString(pid.resolve("status"), "Name:\tdmserver\nVmRSS:\t    2048 kB\n");
        ProcessCollector pc = new ProcessCollector(proc);
        Map<String, AgentSample> m = pc.collect(61L, "NAME", "dmserver", null, 1L).stream()
            .collect(java.util.stream.Collectors.toMap(AgentSample::metric, x -> x));
        assertEquals(0.2, m.get("process.memory.usage_percent").value(), 0.01,
            "必须优先用 VmRSS(kB) → 2048/1024000*100=0.2%；按页计算旧值 0.1% 即 ARM64 少算 16 倍");
    }

    @Test
    void nullOptionalScriptParamsAcceptedAsAbsent() throws Exception {
        String script = "echo hi";
        String json = "{\"script\":\"" + script + "\",\"sha256\":\"" + AgentCommandHandler.sha256Hex(script)
            + "\",\"args\":null,\"cwd\":null,\"env\":null,\"outputLimit\":null}";
        assertNull(AgentCommandHandler.validateParams("script.run", MAPPER.readTree(json)),
            "JSON null 的可选字段应视为未提供");
    }

    @Test
    void runningSlotRecomputesNextDueAtWhenPeriodShrinks(@TempDir Path dir) throws Exception {
        java.util.concurrent.CountDownLatch started = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        CollectionScheduler s = new CollectionScheduler((k, samples) -> { }, 1, 4, 10);
        s.setSlots(List.of(new CollectionScheduler.SlotSpec("DB:8:db.stat", "DB:8", 60000, () -> {
            started.countDown();
            release.await(5, java.util.concurrent.TimeUnit.SECONDS);
            return List.of();
        })));
        s.start();
        try {
            assertTrue(started.await(2000, java.util.concurrent.TimeUnit.MILLISECONDS));
            s.setSlots(List.of(new CollectionScheduler.SlotSpec("DB:8:db.stat", "DB:8", 1000, () -> List.of())));
            CollectionScheduler.SlotHealth h = s.health().get("DB:8:db.stat");
            assertTrue(h.nextDueAt <= System.currentTimeMillis() + 1500,
                "运行中槽改短周期必须立即按新周期重算 nextDueAt（旧值仍是 60s 后）");
        } finally {
            release.countDown();
            s.close();
        }
    }
}
