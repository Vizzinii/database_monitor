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
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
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
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * W4.1 AgentMain × spool 集成单测（本机 HttpServer 模拟平台 /agent/report、/agent/heartbeat）：
 * 5xx/网络失败留在 spool 并指数退避；ACK 才删除；4xx 隔离不重试；重启恢复同 batchId 重放带 replay 字段；
 * 每 tick 重放限流；心跳带 spool 诊断但不含 payload。
 */
class AgentMainSpoolTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private HttpServer server;
    private ExecutorService pool;
    private final Queue<Integer> reportStatuses = new ConcurrentLinkedQueue<>();
    private final Queue<JsonNode> reportBodies = new ConcurrentLinkedQueue<>();
    private final Queue<JsonNode> heartbeats = new ConcurrentLinkedQueue<>();
    private final AtomicInteger reportRequests = new AtomicInteger();

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        pool = Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "spool-test-http");
            t.setDaemon(true);
            return t;
        });
        server.setExecutor(pool);
        server.createContext("/agent/report", ex -> {
            reportRequests.incrementAndGet();
            reportBodies.add(MAPPER.readTree(readBody(ex)));
            Integer st = reportStatuses.poll();
            int status = st == null ? 200 : st;
            if (status == 200) {
                respond(ex, 200, "{\"status\":\"ACCEPTED\",\"sampleCount\":1,\"configVersion\":1,\"late\":false}");
            } else {
                respond(ex, status, "{\"code\":\"INVALID_BATCH\",\"message\":\"bad sample\"}");
            }
        });
        server.createContext("/agent/heartbeat", ex -> {
            heartbeats.add(MAPPER.readTree(readBody(ex)));
            respond(ex, 200, "{\"configVersion\":1,\"heartbeatIntervalSec\":15,\"reportIntervalSec\":1}");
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

    private String baseUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    private static String readBody(HttpExchange ex) throws IOException {
        return new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
    }

    private static void respond(HttpExchange ex, int status, String json) throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("Content-Type", "application/json");
        ex.sendResponseHeaders(status, bytes.length);
        ex.getResponseBody().write(bytes);
        ex.close();
    }

    private AgentMain newMain(Path home, String... extra) throws Exception {
        Files.createDirectories(home.resolve("conf"));
        StringBuilder cfg = new StringBuilder();
        cfg.append("server.url=").append(baseUrl()).append('\n');
        cfg.append("agent.key=0123456789abcdef0123456789abcdef\n");
        cfg.append("agent.version=0.4.0-test\n");
        cfg.append("state.file=data/state.properties\n");
        cfg.append("spool.dir=data/spool\n");
        cfg.append("spool.retry.base.ms=1000\n");
        cfg.append("spool.retry.max.ms=4000\n");
        for (String line : extra) {
            cfg.append(line).append('\n');
        }
        Files.writeString(home.resolve("conf").resolve("agent.properties"), cfg.toString());
        AgentConfig config = AgentConfig.load(home);
        Constructor<AgentMain> c = AgentMain.class.getDeclaredConstructor(AgentConfig.class);
        c.setAccessible(true);
        AgentMain main = c.newInstance(config);
        setField(main, "agentId", "agent-1");
        return main;
    }

    private static void setField(AgentMain main, String name, Object value) throws Exception {
        Field f = AgentMain.class.getDeclaredField(name);
        f.setAccessible(true);
        f.set(main, value);
    }

    private static SpoolStore spool(AgentMain main) throws Exception {
        Field f = AgentMain.class.getDeclaredField("spool");
        f.setAccessible(true);
        return (SpoolStore) f.get(main);
    }

    private static void enqueue(AgentMain main, int samples) throws Exception {
        List<AgentSample> list = new java.util.ArrayList<>();
        for (int i = 0; i < samples; i++) {
            list.add(AgentSample.ok("host.stat", "HOST", 1L, "host.cpu.usage_percent", 10.0 + i, "%"));
        }
        Method m = AgentMain.class.getDeclaredMethod("enqueueReport", List.class);
        m.setAccessible(true);
        m.invoke(main, list);
    }

    private static void flush(AgentMain main, long now) throws Exception {
        Method m = AgentMain.class.getDeclaredMethod("flushPending", long.class);
        m.setAccessible(true);
        m.invoke(main, now);
    }

    @Test
    void retryableFailureStaysInSpoolThenAckDeletesWithReplayMarker(@TempDir Path home) throws Exception {
        reportStatuses.add(500);
        reportStatuses.add(200);
        AgentMain main = newMain(home);
        enqueue(main, 1);
        SpoolStore store = spool(main);
        assertEquals(1, store.size());
        long t0 = System.currentTimeMillis();
        flush(main, t0);
        assertEquals(1, reportRequests.get());
        assertEquals(1, store.size(), "5xx 可重试失败必须留在 spool");
        SpoolStore.Entry entry = store.entries().get(0);
        assertEquals(1, entry.attempts);
        assertTrue(entry.nextAttemptAtMs > t0, "指数退避：不是立即重试");
        assertTrue(store.due(t0).isEmpty());
        flush(main, t0);
        assertEquals(1, reportRequests.get(), "退避期内不重发");
        flush(main, entry.nextAttemptAtMs);
        assertEquals(2, reportRequests.get());
        assertEquals(0, store.size(), "仅 2xx ACK 后删除");
        assertEquals(0, reportRequests.get() - 2);
        JsonNode first = reportBodies.poll();
        JsonNode second = reportBodies.poll();
        assertEquals(first.path("batchId").asText(), second.path("batchId").asText(), "重试必须复用同一 batchId");
        assertFalse(first.has("replay"), "首次发送不是重放");
        assertTrue(second.path("replay").asBoolean(false), "重试批次带 replay 标识");
        assertEquals(first.path("collectedAt").asText(), second.path("originalCollectedAt").asText());
        assertEquals(first.path("samples").toString(), second.path("samples").toString());
    }

    @Test
    void clientErrorIsQuarantinedAndNeverRetried(@TempDir Path home) throws Exception {
        reportStatuses.add(400);
        AgentMain main = newMain(home);
        enqueue(main, 1);
        long t0 = System.currentTimeMillis();
        flush(main, t0);
        assertEquals(1, reportRequests.get());
        SpoolStore store = spool(main);
        assertEquals(0, store.size());
        assertEquals(1, store.getQuarantined());
        assertTrue(Files.isDirectory(store.quarantineDir()));
        try (var s = Files.list(store.quarantineDir())) {
            assertEquals(1, s.filter(Files::isRegularFile).count());
        }
        flush(main, t0 + 100000);
        assertEquals(1, reportRequests.get(), "4xx 校验失败不重试");
    }

    @Test
    void restartRecoversSpoolAndReplaysSameBatch(@TempDir Path home) throws Exception {
        AgentMain first = newMain(home);
        enqueue(first, 2);
        assertEquals(1, spool(first).size());
        String batchId = spool(first).entries().get(0).batchId;
        String collectedAt = spool(first).entries().get(0).collectedAt;
        // 未发送即“崩溃”，用同 home 新建实例模拟重启扫描恢复
        AgentMain second = newMain(home);
        SpoolStore recovered = spool(second);
        assertEquals(1, recovered.size());
        assertTrue(recovered.entries().get(0).recovered);
        assertEquals(batchId, recovered.entries().get(0).batchId);
        flush(second, System.currentTimeMillis());
        assertEquals(1, reportRequests.get());
        JsonNode sent = reportBodies.poll();
        assertEquals(batchId, sent.path("batchId").asText());
        assertTrue(sent.path("replay").asBoolean(false), "重启后重放带 replay 标识");
        assertEquals(collectedAt, sent.path("originalCollectedAt").asText());
        assertEquals(2, sent.path("samples").size());
        assertEquals(0, recovered.size());
    }

    @Test
    void replayRateIsBoundedPerTick(@TempDir Path home) throws Exception {
        AgentMain main = newMain(home, "spool.replay.max.batches.per.tick=2", "spool.replay.max.ms.per.tick=60000");
        for (int i = 0; i < 5; i++) {
            enqueue(main, 1);
        }
        assertEquals(5, spool(main).size());
        long t = System.currentTimeMillis();
        flush(main, t);
        assertEquals(2, reportRequests.get());
        assertEquals(3, spool(main).size());
        flush(main, t);
        assertEquals(4, reportRequests.get());
        assertEquals(1, spool(main).size());
        flush(main, t);
        assertEquals(5, reportRequests.get());
        assertEquals(0, spool(main).size());
    }

    @Test
    void heartbeatCarriesSpoolDiagnosticsWithoutPayload(@TempDir Path home) throws Exception {
        AgentMain main = newMain(home, "spool.max.batches=2");
        enqueue(main, 1);
        enqueue(main, 1);
        enqueue(main, 1); // 超出 2 批上限：淘汰最旧 → dropped=1
        SpoolStore store = spool(main);
        assertEquals(2, store.size());
        assertEquals(1, store.getDropped());
        Method hb = AgentMain.class.getDeclaredMethod("doHeartbeat");
        hb.setAccessible(true);
        hb.invoke(main);
        JsonNode body = heartbeats.poll();
        assertNotNull(body);
        assertEquals(2, body.path("spooled").asInt());
        assertEquals(1, body.path("dropped").asLong());
        assertEquals(0, body.path("quarantined").asLong());
        assertEquals(0, body.path("corrupt").asLong());
        assertTrue(body.path("spoolBytes").asLong() > 0);
        assertFalse(body.path("lastError").isMissingNode() || body.path("lastError").isNull());
        assertFalse(body.has("samples"), "心跳诊断不得携带样本 payload");
        assertFalse(body.toString().contains("host.cpu.usage_percent"));
    }
}
