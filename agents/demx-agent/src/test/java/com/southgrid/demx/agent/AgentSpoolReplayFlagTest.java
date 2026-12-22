package com.southgrid.demx.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * R2.2：Agent 断网/可重试失败后的重放标识。判定依据是该批是否经历过失败/断网等待（而不仅 attempts>0）；
 * 断网时已在队列的 #2..N（尚未尝试、attempts=0）恢复后也必须带 replay=true 与 originalCollectedAt；
 * 正常首次发送不带 replay。
 */
class AgentSpoolReplayFlagTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private HttpServer server;
    private ExecutorService pool;
    private final Queue<Integer> reportStatuses = new ConcurrentLinkedQueue<>();
    private final Queue<JsonNode> reportBodies = new ConcurrentLinkedQueue<>();

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        pool = Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "spool-replay-test-http");
            t.setDaemon(true);
            return t;
        });
        server.setExecutor(pool);
        server.createContext("/agent/report", ex -> {
            reportBodies.add(MAPPER.readTree(readBody(ex)));
            Integer st = reportStatuses.poll();
            int status = st == null ? 200 : st;
            if (status == 200) {
                respond(ex, 200, "{\"status\":\"ACCEPTED\",\"sampleCount\":1,\"configVersion\":1,\"late\":false}");
            } else {
                respond(ex, status, "{\"code\":\"TEMP_FAIL\",\"message\":\"try later\"}");
            }
        });
        server.createContext("/agent/heartbeat", ex -> respond(ex, 200,
            "{\"configVersion\":1,\"heartbeatIntervalSec\":15,\"reportIntervalSec\":1}"));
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

    private AgentMain newMain(Path home) throws Exception {
        Files.createDirectories(home.resolve("conf"));
        String cfg = "server.url=http://127.0.0.1:" + server.getAddress().getPort() + '\n'
            + "agent.key=0123456789abcdef0123456789abcdef\n"
            + "agent.version=0.4.0-test\n"
            + "state.file=data/state.properties\n"
            + "spool.dir=data/spool\n"
            + "spool.retry.base.ms=1000\n"
            + "spool.retry.max.ms=4000\n";
        Files.writeString(home.resolve("conf").resolve("agent.properties"), cfg);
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

    private static void enqueue(AgentMain main) throws Exception {
        List<AgentSample> list = new java.util.ArrayList<>();
        list.add(AgentSample.ok("host.stat", "HOST", 1L, "host.cpu.usage_percent", 10.0, "%"));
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
    void afterRetryableFailureAllQueuedBatches2ToNSendReplayAndOriginalCollectedAt(@TempDir Path home)
        throws Exception {
        reportStatuses.add(500); // 第一次（#1）可重试失败；其余恢复后应成功
        AgentMain main = newMain(home);
        enqueue(main);
        enqueue(main);
        enqueue(main);
        SpoolStore store = spool(main);
        assertEquals(3, store.size());
        long t0 = System.currentTimeMillis();

        flush(main, t0);
        assertEquals(1, reportBodies.size(), "第一轮只尝试 #1 后被 5xx 中断");
        JsonNode first = reportBodies.poll();
        assertFalse(first.has("replay"), "正常首次发送不带 replay");
        assertEquals(1, store.entries().get(0).attempts);

        // 退避到期再发：全部成功
        SpoolStore.Entry head = store.entries().get(0);
        flush(main, Math.max(t0 + 1, head.nextAttemptAtMs));
        assertEquals(0, store.size(), "恢复后队列清空");
        assertEquals(3, reportBodies.size());
        for (int i = 0; i < 3; i++) {
            JsonNode body = reportBodies.poll();
            assertTrue(body.path("replay").asBoolean(false), "断网恢复后第 " + (i + 1) + " 批必须带 replay");
            assertTrue(body.has("originalCollectedAt"), "第 " + (i + 1) + " 批必须带 originalCollectedAt");
            assertEquals(body.path("collectedAt").asText(), body.path("originalCollectedAt").asText(),
                "originalCollectedAt 是原始采集时间");
        }
    }

    @Test
    void nextNewBatchAfterRecoveryIsNotMarkedReplay(@TempDir Path home) throws Exception {
        reportStatuses.add(500);
        AgentMain main = newMain(home);
        enqueue(main);
        long t0 = System.currentTimeMillis();
        flush(main, t0);
        flush(main, t0 + 60_000L);
        assertEquals(0, spool(main).size());
        reportBodies.clear();

        enqueue(main);
        flush(main, System.currentTimeMillis() + 60_000L);
        assertEquals(1, reportBodies.size());
        JsonNode normal = reportBodies.poll();
        assertFalse(normal.has("replay"), "全部积压送达后新批次恢复为正常首次发送（不带 replay）");
    }
}
