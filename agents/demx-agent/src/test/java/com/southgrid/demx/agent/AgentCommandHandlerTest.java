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
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * W1.6 Agent 命令执行器单测：用本机 HttpServer 模拟平台 /agent/commands/claim 与 /result，
 * 验证白名单、参数校验、超时、回执字段与失败重试（同一 commandId/attempt）、旧服务端自动停用。
 */
class AgentCommandHandlerTest {
    private HttpServer server;
    private ExecutorService httpPool;
    private final ObjectMapper mapper = new ObjectMapper();
    private final AtomicReference<String> claimResponse = new AtomicReference<>("{\"command\":null}");
    private final AtomicInteger claimStatus = new AtomicInteger(200);
    private final AtomicInteger claimRequests = new AtomicInteger();
    private final BlockingQueue<JsonNode> claimBodies = new LinkedBlockingQueue<>();
    private final BlockingQueue<JsonNode> resultRequests = new LinkedBlockingQueue<>();
    private final BlockingQueue<String> resultPaths = new LinkedBlockingQueue<>();
    private final ConcurrentLinkedQueue<Integer> forcedResultStatuses = new ConcurrentLinkedQueue<>();
    private final ConcurrentLinkedQueue<JsonNode> leaseRequests = new ConcurrentLinkedQueue<>();
    private final AtomicInteger cancelPolls = new AtomicInteger();
    private AgentCommandHandler handler;
    private FakeActions actions;

    private static final class FakeActions implements AgentCommandHandler.Actions {
        final List<String> collectTargets = Collections.synchronizedList(new ArrayList<>());
        final AtomicInteger syncCount = new AtomicInteger();
        final AtomicInteger pings = new AtomicInteger();
        volatile long pingSleepMs = 0;

        @Override
        public Map<String, Object> ping() {
            pings.incrementAndGet();
            if (pingSleepMs > 0) {
                try {
                    Thread.sleep(pingSleepMs);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("pong", true);
            m.put("version", "test");
            return m;
        }

        @Override
        public Map<String, Object> syncConfig() {
            syncCount.incrementAndGet();
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("refreshRequested", true);
            return m;
        }

        @Override
        public Map<String, Object> collectNow(String target) {
            collectTargets.add(target);
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("triggered", true);
            m.put("target", target);
            return m;
        }
    }

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        httpPool = Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "test-http-" + System.nanoTime());
            t.setDaemon(true);
            return t;
        });
        server.setExecutor(httpPool);
        server.createContext("/agent/commands/claim", ex -> {
            claimRequests.incrementAndGet();
            claimBodies.add(mapper.readTree(readBody(ex)));
            int status = claimStatus.get();
            respond(ex, status, status == 200 ? claimResponse.get()
                : "{\"code\":\"NOT_FOUND\",\"message\":\"no endpoint\"}");
        });
        server.createContext("/agent/commands/cancelled", ex -> {
            cancelPolls.incrementAndGet();
            respond(ex, 200, "{\"cancelled\":[],\"serverTime\":\"2026-12-18T22:00:00+08:00\"}");
        });
        server.createContext("/agent/commands/", ex -> {
            if (ex.getRequestURI().getPath().endsWith("/lease")) {
                // W4.2 租约续期：与 result 分开记录，避免旧断言把 lease 请求当作 result。
                leaseRequests.add(mapper.readTree(readBody(ex)));
                respond(ex, 200, "{\"duplicate\":false,\"leaseUntil\":\"2026-12-18T22:01:00+08:00\"}");
                return;
            }
            JsonNode body = mapper.readTree(readBody(ex));
            resultRequests.add(body);
            resultPaths.add(ex.getRequestURI().getPath());
            Integer forced = forcedResultStatuses.poll();
            int status = forced == null ? 200 : forced;
            respond(ex, status, status == 200
                ? "{\"ok\":true}" : "{\"code\":\"TEMP_UNAVAILABLE\",\"message\":\"try again\"}");
        });
        server.start();
        actions = new FakeActions();
        String base = "http://127.0.0.1:" + server.getAddress().getPort();
        handler = new AgentCommandHandler(new PlatformClient(base), () -> "agent-1", () -> "0123456789abcdef0123456789abcdef",
            actions);
    }

    @AfterEach
    void tearDown() {
        if (handler != null) {
            handler.close();
        }
        if (server != null) {
            server.stop(0);
        }
        if (httpPool != null) {
            httpPool.shutdownNow();
        }
    }

    private static String readBody(HttpExchange ex) throws IOException {
        return new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
    }

    private static void respond(HttpExchange ex, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("Content-Type", "application/json;charset=UTF-8");
        ex.sendResponseHeaders(status, bytes.length);
        ex.getResponseBody().write(bytes);
        ex.close();
    }

    private void offerCommand(String commandId, String type, String paramsJson, int timeoutSec, int attempt)
        throws Exception {
        JsonNode params = paramsJson == null ? null : mapper.readTree(paramsJson);
        Map<String, Object> command = new LinkedHashMap<>();
        command.put("id", 1);
        command.put("commandId", commandId);
        command.put("type", type);
        if (params != null) {
            command.put("params", params);
        }
        command.put("timeoutSec", timeoutSec);
        command.put("leaseUntil", "2026-12-18T22:00:00+08:00");
        command.put("attempt", attempt);
        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("command", command);
        claimResponse.set(mapper.writeValueAsString(envelope));
    }

    private JsonNode nextResult() throws Exception {
        JsonNode r = resultRequests.poll(3, TimeUnit.SECONDS);
        assertNotNull(r, "expected a result POST to /agent/commands/{id}/result");
        return r;
    }

    @Test
    void pingCommandExecutesAndReportsResultFields() throws Exception {
        offerCommand("cmd-ping-1", "agent.ping", "{}", 5, 1);
        handler.pollOnce();
        JsonNode result = nextResult();
        assertEquals("SUCCEEDED", result.path("status").asText());
        assertEquals("PONG", result.path("resultCode").asText());
        assertEquals(1, result.path("attempt").asInt());
        assertTrue(result.path("result").path("pong").asBoolean());
        assertEquals("test", result.path("result").path("version").asText());
        assertFalse(result.path("startedAt").asText().isBlank());
        assertFalse(result.path("finishedAt").asText().isBlank());
        assertTrue(result.path("durationMs").asLong(-1) >= 0);
        assertEquals("/agent/commands/cmd-ping-1/result", resultPaths.poll());
        assertEquals(1, actions.pings.get());
        JsonNode claim = claimBodies.poll();
        assertNotNull(claim);
        boolean hasCommandsCap = false;
        for (JsonNode c : claim.path("capabilities")) {
            if ("commands.v1".equals(c.asText())) {
                hasCommandsCap = true;
            }
        }
        assertTrue(hasCommandsCap);
        // 二次复审 P3-1：claim 请求体的 capabilities 必须与注册时的运行期能力完全一致（同一 helper 生成）。
        List<String> expectedClaimCaps = AgentProtocol.registrationCapabilities(HostFacts.isWindows());
        assertEquals(expectedClaimCaps.size(), claim.path("capabilities").size());
        for (String expected : expectedClaimCaps) {
            boolean found = false;
            for (JsonNode c : claim.path("capabilities")) {
                if (expected.equals(c.asText())) {
                    found = true;
                }
            }
            assertTrue(found, "claim capabilities missing " + expected);
        }
        if (!HostFacts.isWindows()) {
            assertTrue(claim.path("capabilities").toString().contains("upgrade.v1"));
            assertTrue(claim.path("capabilities").toString().contains("os.linux"));
        } else {
            assertFalse(claim.path("capabilities").toString().contains("script.v1"));
            assertFalse(claim.path("capabilities").toString().contains("upgrade.v1"));
        }
    }

    @Test
    void collectNowPassesValidatedTargetAndRejectsInvalidParams() throws Exception {
        offerCommand("cmd-collect-1", "collect.now", "{\"target\":\"HOST\"}", 5, 2);
        handler.pollOnce();
        JsonNode ok = nextResult();
        assertEquals("SUCCEEDED", ok.path("status").asText());
        assertEquals("COLLECT_TRIGGERED", ok.path("resultCode").asText());
        assertEquals("HOST", ok.path("result").path("target").asText());
        assertEquals(List.of("HOST"), actions.collectTargets);

        // 非法参数：Agent 侧也拒绝（不调用动作），回传 FAILED INVALID_PARAMS
        offerCommand("cmd-collect-2", "collect.now", "{\"target\":\"/etc/passwd\"}", 5, 1);
        handler.pollOnce();
        JsonNode bad = nextResult();
        assertEquals("FAILED", bad.path("status").asText());
        assertEquals("INVALID_PARAMS", bad.path("resultCode").asText());
        assertEquals(1, actions.collectTargets.size(), "invalid params must not trigger collection");
    }

    @Test
    void syncConfigTriggersActionAndRejectsUnknownParams() throws Exception {
        offerCommand("cmd-sync-1", "agent.sync_config", null, 5, 1);
        handler.pollOnce();
        JsonNode ok = nextResult();
        assertEquals("SUCCEEDED", ok.path("status").asText());
        assertEquals(1, actions.syncCount.get());
        offerCommand("cmd-sync-2", "agent.sync_config", "{\"force\":true}", 5, 1);
        handler.pollOnce();
        JsonNode bad = nextResult();
        assertEquals("FAILED", bad.path("status").asText());
        assertEquals("INVALID_PARAMS", bad.path("resultCode").asText());
        assertEquals(1, actions.syncCount.get());
    }

    @Test
    void nonWhitelistedCommandsAreNeverExecuted() throws Exception {
        offerCommand("cmd-shell-1", "shell.run", "{\"cmd\":\"id\"}", 5, 1);
        handler.pollOnce();
        JsonNode r = nextResult();
        assertEquals("FAILED", r.path("status").asText());
        assertEquals("UNSUPPORTED_COMMAND", r.path("resultCode").asText());
        assertEquals(0, actions.pings.get());
        assertEquals(0, actions.syncCount.get());
        assertTrue(actions.collectTargets.isEmpty());
    }

    @Test
    void slowCommandReturnsTimeoutStatus() throws Exception {
        actions.pingSleepMs = 2500;
        offerCommand("cmd-timeout-1", "agent.ping", "{}", 1, 1);
        long t0 = System.currentTimeMillis();
        handler.pollOnce();
        JsonNode r = nextResult();
        long elapsed = System.currentTimeMillis() - t0;
        assertEquals("TIMEOUT", r.path("status").asText());
        assertEquals("EXECUTION_TIMEOUT", r.path("resultCode").asText());
        assertEquals(1, r.path("attempt").asInt());
        assertTrue(elapsed >= 900 && elapsed < 2400, "timeout should fire around timeoutSec=1, took " + elapsed);
    }

    @Test
    void oldServerWithoutCommandEndpointDisablesPolling() {
        claimStatus.set(404);
        handler.pollOnce();
        assertTrue(handler.isUnsupported());
        int before = claimRequests.get();
        handler.pollOnce();
        handler.pollOnce();
        assertEquals(before, claimRequests.get(), "polling must stop after 404 (v1.1 server)");
        assertEquals(1, before);
    }

    @Test
    void failedResultDeliveryIsRetriedWithSameCommandAndAttempt() throws Exception {
        forcedResultStatuses.add(500);
        offerCommand("cmd-retry-1", "agent.ping", "{}", 5, 3);
        handler.pollOnce();
        JsonNode first = nextResult();
        assertEquals("SUCCEEDED", first.path("status").asText());
        assertEquals(3, first.path("attempt").asInt());
        // 第一次回执 500：暂存；下一轮先补发（不重新 claim 新命令覆盖）
        claimResponse.set("{\"command\":null}");
        handler.pollOnce();
        JsonNode second = nextResult();
        assertEquals(first, second, "retry must resend the identical result body");
        assertEquals("/agent/commands/cmd-retry-1/result", resultPaths.poll());
        assertEquals("/agent/commands/cmd-retry-1/result", resultPaths.poll());
        // 第二次补发成功 → 不再重发
        handler.pollOnce();
        assertNull(resultRequests.poll(200, TimeUnit.MILLISECONDS));
    }

    @Test
    void parameterValidationHelpersCoverTypeAndShape() throws Exception {
        assertNull(AgentCommandHandler.validateParams("agent.ping", mapper.readTree("{}")));
        assertNull(AgentCommandHandler.validateParams("agent.ping", mapper.nullNode()));
        assertNull(AgentCommandHandler.validateParams("collect.now", mapper.readTree("{\"target\":\"ALL\"}")));
        assertNotNull(AgentCommandHandler.validateParams("agent.ping", mapper.readTree("{\"x\":1}")));
        assertNotNull(AgentCommandHandler.validateParams("agent.ping", mapper.readTree("[]")));
        assertNotNull(AgentCommandHandler.validateParams("collect.now", mapper.readTree("{\"target\":1}")));
        assertNotNull(AgentCommandHandler.validateParams("collect.now", mapper.readTree("{\"other\":\"ALL\"}")));
        assertNotNull(AgentCommandHandler.validateParams("script.run", mapper.readTree("{}")));
        // W3: script.run 必须带内容匹配的 sha256，且仅允许白名单参数
        String script = "echo 42";
        String good = "{\"script\":\"echo 42\",\"sha256\":\"" + AgentCommandHandler.sha256Hex(script) + "\",\"interpreter\":\"sh\"}";
        assertNull(AgentCommandHandler.validateParams("script.run", mapper.readTree(good)));
        String badHash = "{\"script\":\"echo 42\",\"sha256\":\"" + "0".repeat(64) + "\"}";
        assertNotNull(AgentCommandHandler.validateParams("script.run", mapper.readTree(badHash)));
        String badInterp = "{\"script\":\"echo 42\",\"sha256\":\"" + AgentCommandHandler.sha256Hex(script) + "\",\"interpreter\":\"bash\"}";
        assertNotNull(AgentCommandHandler.validateParams("script.run", mapper.readTree(badInterp)));
        // W4.2 语义更新：cwd 成为 script.run 的合法增强参数（需 exec.v2 能力 + Agent 本地 agent.exec.cwd.roots 白名单）；
        // 未知字段仍拒绝，cwd 的路径穿越/相对路径仍在参数层拒绝，根目录白名单由执行前 precondition 校验。
        String cwdGood = "{\"script\":\"echo 42\",\"sha256\":\"" + AgentCommandHandler.sha256Hex(script) + "\",\"cwd\":\"/tmp\"}";
        assertNull(AgentCommandHandler.validateParams("script.run", mapper.readTree(cwdGood)));
        String cwdTraversal = "{\"script\":\"echo 42\",\"sha256\":\"" + AgentCommandHandler.sha256Hex(script) + "\",\"cwd\":\"/tmp/../etc\"}";
        assertNotNull(AgentCommandHandler.validateParams("script.run", mapper.readTree(cwdTraversal)));
        String badField = "{\"script\":\"echo 42\",\"sha256\":\"" + AgentCommandHandler.sha256Hex(script) + "\",\"other\":\"/tmp\"}";
        assertNotNull(AgentCommandHandler.validateParams("script.run", mapper.readTree(badField)));
        assertEquals("ALL", AgentCommandHandler.collectTarget(mapper.readTree("{}")));
        assertEquals("HOST", AgentCommandHandler.collectTarget(mapper.readTree("{\"target\":\"HOST\"}")));
    }

    @Test
    void explicitJsonNullOptionalScriptFieldsAreTreatedAsAbsent() throws Exception {
        String script = "echo hi";
        String json = "{\"script\":\"" + script + "\",\"sha256\":\"" + AgentCommandHandler.sha256Hex(script)
            + "\",\"args\":null,\"cwd\":null,\"env\":null,\"outputLimit\":null,\"interpreter\":null,\"label\":null}";
        assertNull(AgentCommandHandler.validateParams("script.run", mapper.readTree(json)),
            "JSON null optional fields must be accepted as omitted (old code rejected args/cwd/env/outputLimit null)");
    }

    @Test
    void attemptZeroIsFlooredToOneToMatchCommandLedgerLoad() throws Exception {
        offerCommand("cmd-attempt-zero", "agent.ping", "{}", 5, 0);
        handler.pollOnce();
        JsonNode r = nextResult();
        assertEquals("SUCCEEDED", r.path("status").asText());
        assertEquals(1, r.path("attempt").asInt(),
            "attempt < 1 must be normalized to 1; CommandLedger.load drops attempt<1 entries");
    }

}
