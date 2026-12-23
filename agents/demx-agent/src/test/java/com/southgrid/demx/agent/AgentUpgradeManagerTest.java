package com.southgrid.demx.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * R4.1：Agent 自升级防锁死 / 真健康检查单测。
 * 覆盖：非重试 4xx 清理本地状态并停止重试；5xx 保留重试；健康标记要求“升级开始后启动的新进程 + 已成功心跳”；
 * helper 启动失败清理 current.properties 并回传 FAILED；current.properties 记录 startedAfterMs。
 */
class AgentUpgradeManagerTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private HttpServer server;
    private ExecutorService pool;
    private final AtomicInteger resultStatus = new AtomicInteger(200);
    private final Queue<JsonNode> resultBodies = new ConcurrentLinkedQueue<>();
    private final AtomicReference<String> pendingJson = new AtomicReference<>("{\"upgrades\":[]}");
    private final AtomicReference<String> claimJson = new AtomicReference<>("{}");
    private final AtomicReference<byte[]> packageBytes = new AtomicReference<>(new byte[0]);
    private final AtomicInteger downloadHits = new AtomicInteger();

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        pool = Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "upgrade-test-http");
            t.setDaemon(true);
            return t;
        });
        server.setExecutor(pool);
        server.createContext("/agent/upgrades/pending", ex -> respond(ex, 200, pendingJson.get()));
        server.createContext("/agent/upgrades/", ex -> {
            String path = ex.getRequestURI().getPath();
            if (path.endsWith("/claim")) {
                respond(ex, 200, claimJson.get());
                return;
            }
            if (path.endsWith("/download")) {
                downloadHits.incrementAndGet();
                byte[] b = packageBytes.get();
                ex.sendResponseHeaders(200, b.length);
                ex.getResponseBody().write(b);
                ex.close();
                return;
            }
            if (path.endsWith("/result")) {
                resultBodies.add(MAPPER.readTree(ex.getRequestBody().readAllBytes()));
                respond(ex, resultStatus.get(), "{\"ok\":true}");
                return;
            }
            respond(ex, 404, "{\"code\":\"NOT_FOUND\"}");
        });
        server.start();
    }

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
        }
        if (pool != null) {
            pool.shutdownNow();
        }
    }

    private static void respond(HttpExchange ex, int status, String json) throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("Content-Type", "application/json");
        ex.sendResponseHeaders(status, bytes.length);
        ex.getResponseBody().write(bytes);
        ex.close();
    }

    private PlatformClient client() {
        return new PlatformClient("http://127.0.0.1:" + server.getAddress().getPort());
    }

    private AgentUpgradeManager manager(Path home, String currentVersion) {
        return new AgentUpgradeManager(client(), () -> "agent-up", () -> "0123456789abcdef0123456789abcdef",
            home, currentVersion, 1L);
    }

    private static void write(Path f, String s) throws IOException {
        Files.createDirectories(f.getParent());
        Files.writeString(f, s, StandardCharsets.UTF_8);
    }

    private static void seedUpgradeFiles(Path home, String uid) throws IOException {
        Path upg = home.resolve("data").resolve("upgrade");
        Files.createDirectories(upg);
        write(upg.resolve("result-" + uid + ".properties"),
            "status=SUCCEEDED\nfromVersion=1.0.0\ntoVersion=2.0.0\n");
        write(upg.resolve("message-" + uid + ".txt"), "upgraded");
        write(upg.resolve("health-" + uid + ".ok"), "version=2.0.0\n");
        write(upg.resolve("current.properties"), "upgradeId=" + uid + "\ntargetVersion=2.0.0\nfromVersion=1.0.0\n"
            + "startedAfterMs=1\n");
    }

    private static void setImporting(AgentUpgradeManager m, boolean v) throws Exception {
        java.lang.reflect.Field f = AgentUpgradeManager.class.getDeclaredField("importing");
        f.setAccessible(true);
        f.setBoolean(m, v);
    }

    @Test
    void nonRetryable4xxClearsLocalUpgradeStateAndStopsRetrying(@TempDir Path home) throws Exception {
        seedUpgradeFiles(home, "u-4xx");
        AgentUpgradeManager m = manager(home, "2.0.0");
        setImporting(m, true);
        resultStatus.set(409);
        m.pollOnce();
        Path upg = home.resolve("data").resolve("upgrade");
        assertFalse(Files.exists(upg.resolve("result-u-4xx.properties")), "4xx 后必须清 result，不能无限重试");
        assertFalse(Files.exists(upg.resolve("message-u-4xx.txt")));
        assertFalse(Files.exists(upg.resolve("health-u-4xx.ok")));
        assertFalse(Files.exists(upg.resolve("current.properties")), "4xx 后必须清 current 解锁后续升级");
        java.lang.reflect.Field f = AgentUpgradeManager.class.getDeclaredField("importing");
        f.setAccessible(true);
        assertFalse(f.getBoolean(m), "importing 必须复位");
        assertEquals(1, resultBodies.size(), "一轮只上报一次，不再循环重试");
    }

    @Test
    void retryable5xxKeepsLocalUpgradeStateForNextPoll(@TempDir Path home) throws Exception {
        seedUpgradeFiles(home, "u-5xx");
        AgentUpgradeManager m = manager(home, "2.0.0");
        resultStatus.set(503);
        m.pollOnce();
        Path upg = home.resolve("data").resolve("upgrade");
        assertTrue(Files.exists(upg.resolve("result-u-5xx.properties")), "5xx 必须保留结果等待重试");
        assertTrue(Files.exists(upg.resolve("current.properties")));
        assertEquals(1, resultBodies.size());
        assertTrue(AgentUpgradeManager.isRetryableResultStatus(500));
        assertTrue(AgentUpgradeManager.isRetryableResultStatus(429));
        assertTrue(AgentUpgradeManager.isRetryableResultStatus(408));
        assertFalse(AgentUpgradeManager.isRetryableResultStatus(400));
        assertFalse(AgentUpgradeManager.isRetryableResultStatus(404));
        assertFalse(AgentUpgradeManager.isRetryableResultStatus(409));
    }

    @Test
    void healthMarkerRequiresHeartbeatAndProcessStartedAfterUpgrade(@TempDir Path home) throws Exception {
        Path upg = home.resolve("data").resolve("upgrade");
        write(upg.resolve("current.properties"), "upgradeId=u-health\ntargetVersion=2.0.0\nfromVersion=2.0.0\n"
            + "startedAfterMs=" + (System.currentTimeMillis() + 60_000L) + "\n");
        AgentUpgradeManager old = manager(home, "2.0.0");
        old.pollOnce();
        assertFalse(Files.exists(upg.resolve("health-u-health.ok")), "旧进程不得在心跳前/升级开始前写 marker");
        old.onHeartbeatOk();
        old.pollOnce();
        assertFalse(Files.exists(upg.resolve("health-u-health.ok")),
            "同版本重装：在 startedAfterMs 之前启动的旧进程即使心跳成功也不能写 marker");

    }

    @Test
    void freshProcessWritesHealthMarkerOnlyAfterSuccessfulHeartbeat(@TempDir Path home) throws Exception {
        Path upg = home.resolve("data").resolve("upgrade");
        write(upg.resolve("current.properties"), "upgradeId=u-ok\ntargetVersion=2.0.0\nfromVersion=1.0.0\n"
            + "startedAfterMs=" + (System.currentTimeMillis() - 5_000L) + "\n");
        AgentUpgradeManager m = manager(home, "2.0.0");
        m.pollOnce();
        assertFalse(Files.exists(upg.resolve("health-u-ok.ok")), "真实新进程必须先完成一次有效心跳");
        m.onHeartbeatOk();
        m.pollOnce();
        assertTrue(Files.exists(upg.resolve("health-u-ok.ok")), "升级开始后启动 + 心跳成功 → 才写 marker");
    }

    private Path buildPackage(Path dir) throws Exception {
        Path stage = Files.createDirectories(dir.resolve("stage"));
        write(stage.resolve("demx-agent.jar"), "jar-bytes");
        write(stage.resolve("bin").resolve("upgrade-helper.sh"), "#!/bin/bash\nexit 0\n");
        Path tar = dir.resolve("pkg.tar.gz");
        Process p = new ProcessBuilder("/bin/tar", "-czf", tar.toString(), "-C", stage.toString(), ".")
            .redirectErrorStream(true).start();
        assertEquals(0, p.waitFor(), "tar build failed");
        return tar;
    }

    @Test
    void helperStartFailureClearsCurrentAndReportsFailed(@TempDir Path home, @TempDir Path pkgDir) throws Exception {
        AgentUpgradeManager m = manager(home, "1.0.0");
        m.helperLauncher = pb -> {
            throw new IOException("simulated helper start failure");
        };
        Path tar = buildPackage(pkgDir);
        byte[] tarBytes = Files.readAllBytes(tar);
        packageBytes.set(tarBytes);
        String sha = AgentUpgradeManager.sha256(tar);
        pendingJson.set("{\"upgrades\":[{\"upgradeId\":\"u-startfail\"}]}");
        claimJson.set("{\"upgrade\":{\"status\":\"CLAIMED\",\"targetVersion\":\"1.0.1\","
            + "\"packageSha256\":\"" + sha + "\",\"fromVersion\":\"1.0.0\"}}");

        m.pollOnce();

        Path upg = home.resolve("data").resolve("upgrade");
        assertFalse(Files.exists(upg.resolve("current.properties")),
            "helper 启动失败后 current.properties 必须删除，否则永远停在升级中");
        assertFalse(Files.exists(upg.resolve("health-u-startfail.ok")));
        java.lang.reflect.Field f = AgentUpgradeManager.class.getDeclaredField("importing");
        f.setAccessible(true);
        assertFalse(f.getBoolean(m), "importing 必须复位");
        JsonNode sent = resultBodies.poll();
        assertNotNull(sent, "启动失败必须回传 FAILED");
        assertEquals("FAILED", sent.path("status").asText());
        assertTrue(sent.path("message").asText().contains("HELPER_START_FAILED"), sent.toString());
        assertEquals("1.0.0", sent.path("result").path("fromVersion").asText());
        assertEquals("1.0.1", sent.path("result").path("toVersion").asText());
        assertEquals(1, downloadHits.get());
    }

    @Test
    void startUpgradeRecordsStartedAfterMsBeforeLaunchingHelper(@TempDir Path home, @TempDir Path pkgDir)
        throws Exception {
        AgentUpgradeManager m = manager(home, "1.0.0");
        m.helperLauncher = pb -> new ProcessBuilder("/bin/true").start();
        Path tar = buildPackage(pkgDir);
        packageBytes.set(Files.readAllBytes(tar));
        String sha = AgentUpgradeManager.sha256(tar);
        pendingJson.set("{\"upgrades\":[{\"upgradeId\":\"u-record\"}]}");
        claimJson.set("{\"upgrade\":{\"status\":\"CLAIMED\",\"targetVersion\":\"1.0.1\","
            + "\"packageSha256\":\"" + sha + "\",\"fromVersion\":\"1.0.0\"}}");
        m.pollOnce();
        Path cur = home.resolve("data").resolve("upgrade").resolve("current.properties");
        assertTrue(Files.exists(cur));
        String text = Files.readString(cur);
        assertTrue(text.contains("startedAfterMs="), "current.properties 必须记下 startedAfterMs: " + text);
        long startedAfter = Long.parseLong(text.lines().filter(l -> l.startsWith("startedAfterMs="))
            .findFirst().orElseThrow().substring("startedAfterMs=".length()).trim());
        assertTrue(startedAfter > 0 && startedAfter <= System.currentTimeMillis());
    }

}
