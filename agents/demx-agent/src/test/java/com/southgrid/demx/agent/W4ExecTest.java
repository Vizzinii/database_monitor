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
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

/**
 * W4.2 Agent 侧完整执行引擎单测：script.run 增强参数（argv 非 shell 拼接）、超时/取消杀进程树、
 * 租约续期、取消下发、输出有界且为合法 JSON、持久化去重（重启后不重复执行/续发回执）、process.* 白名单。
 */
@EnabledOnOs(value = OS.LINUX, disabledReason = "W4.2 script.run/process.* 仅 Linux；Windows 明确 SCRIPT_UNSUPPORTED_ON_WINDOWS（见 W4.4）")
class W4ExecTest {
    private HttpServer server;
    private ExecutorService httpPool;
    private final ObjectMapper mapper = new ObjectMapper();
    private final AtomicReference<String> claimResponse = new AtomicReference<>("{\"command\":null}");
    private final BlockingQueue<JsonNode> claimBodies = new LinkedBlockingQueue<>();
    private final BlockingQueue<JsonNode> resultRequests = new LinkedBlockingQueue<>();
    private final BlockingQueue<String> resultPaths = new LinkedBlockingQueue<>();
    private final ConcurrentLinkedQueue<Integer> forcedResultStatuses = new ConcurrentLinkedQueue<>();
    private final ConcurrentLinkedQueue<JsonNode> leaseRequests = new ConcurrentLinkedQueue<>();
    private final AtomicReference<String> cancelledJson = new AtomicReference<>("{\"cancelled\":[]}");
    private final AtomicInteger cancelPolls = new AtomicInteger();
    private final List<AgentCommandHandler> handlers = new ArrayList<>();
    private AgentCommandHandler.Actions actions;

    private static final class DummyActions implements AgentCommandHandler.Actions {
        @Override
        public Map<String, Object> ping() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("pong", true);
            return m;
        }

        @Override
        public Map<String, Object> syncConfig() {
            return Map.of("refreshRequested", true);
        }

        @Override
        public Map<String, Object> collectNow(String target) {
            return Map.of("triggered", true);
        }
    }

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        httpPool = Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "test-w4-http-" + System.nanoTime());
            t.setDaemon(true);
            return t;
        });
        server.setExecutor(httpPool);
        server.createContext("/agent/commands/claim", ex -> {
            claimBodies.add(mapper.readTree(readBody(ex)));
            respond(ex, 200, claimResponse.get());
        });
        server.createContext("/agent/commands/cancelled", ex -> {
            cancelPolls.incrementAndGet();
            respond(ex, 200, cancelledJson.get());
        });
        server.createContext("/agent/commands/", ex -> {
            String path = ex.getRequestURI().getPath();
            if (path.endsWith("/lease")) {
                leaseRequests.add(mapper.readTree(readBody(ex)));
                respond(ex, 200, "{\"duplicate\":false,\"status\":\"RUNNING\",\"attempt\":1,\"leaseUntil\":\"2026-12-18T22:01:00+08:00\"}");
                return;
            }
            JsonNode body = mapper.readTree(readBody(ex));
            resultRequests.add(body);
            resultPaths.add(path);
            Integer forced = forcedResultStatuses.poll();
            int status = forced == null ? 200 : forced;
            respond(ex, status, status == 200 ? "{\"ok\":true}" : "{\"code\":\"TEMP_UNAVAILABLE\"}");
        });
        server.start();
        actions = new DummyActions();
    }

    @AfterEach
    void tearDown() {
        for (AgentCommandHandler h : handlers) {
            try {
                h.close();
            } catch (RuntimeException ignored) {
            }
        }
        handlers.clear();
        server.stop(0);
        httpPool.shutdownNow();
    }

    private String baseUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    private AgentCommandHandler newHandler(AgentCommandHandler.Options options) {
        AgentCommandHandler h = new AgentCommandHandler(new PlatformClient(baseUrl()), () -> "agent-w4",
            () -> "0123456789abcdef0123456789abcdef", actions, options);
        handlers.add(h);
        return h;
    }

    private AgentCommandHandler.Options scriptOptions(Path stateDir) {
        AgentCommandHandler.Options o = new AgentCommandHandler.Options();
        o.scriptAllowed = () -> true;
        o.stateDir = stateDir;
        o.cancelPollIntervalMs = 100;
        return o;
    }

    private static String sha(String script) {
        return AgentCommandHandler.sha256Hex(script);
    }

    private void offerCommand(String commandId, String type, Map<String, Object> params, int timeoutSec, int attempt,
                              Map<String, Object> extra) throws Exception {
        Map<String, Object> command = new LinkedHashMap<>();
        command.put("id", 1);
        command.put("commandId", commandId);
        command.put("type", type);
        command.put("params", params);
        command.put("timeoutSec", timeoutSec);
        command.put("leaseUntil", "2026-12-18T22:00:00+08:00");
        command.put("attempt", attempt);
        if (extra != null) {
            command.putAll(extra);
        }
        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("command", command);
        claimResponse.set(mapper.writeValueAsString(envelope));
    }

    private void offerScript(String commandId, String script, List<String> args, Integer outputLimit,
                             int timeoutSec, int attempt) throws Exception {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("script", script);
        params.put("sha256", sha(script));
        params.put("interpreter", "sh");
        params.put("label", "w4-test");
        if (args != null) {
            params.put("args", args);
        }
        if (outputLimit != null) {
            params.put("outputLimit", outputLimit);
        }
        offerCommand(commandId, "script.run", params, timeoutSec, attempt, null);
    }

    private JsonNode nextResult() throws Exception {
        JsonNode r = resultRequests.poll(8, TimeUnit.SECONDS);
        assertNotNull(r, "expected a result POST to /agent/commands/{id}/result");
        return r;
    }

    private JsonNode nextResultFor(String commandId, int attempt) throws Exception {
        long end = System.currentTimeMillis() + 8000;
        while (System.currentTimeMillis() < end) {
            JsonNode r = resultRequests.poll(200, TimeUnit.MILLISECONDS);
            String p = resultPaths.poll();
            if (r != null && p != null && p.contains("/" + commandId + "/result")) {
                if (r.path("attempt").asInt() == attempt) {
                    return r;
                }
                // 非本 attempt 的取消确认（服务端 duplicate 语义）：忽略，继续等当前 attempt 的回执。
            }
        }
        throw new AssertionError("expected a result POST for " + commandId + " attempt=" + attempt);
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

    private static boolean alive(long pid) {
        return ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false);
    }

    private static void waitDead(long pid, long ms) throws Exception {
        long end = System.currentTimeMillis() + ms;
        while (System.currentTimeMillis() < end) {
            if (!alive(pid)) {
                return;
            }
            Thread.sleep(30);
        }
        assertFalse(alive(pid), "child process should have been killed (pid=" + pid + ")");
    }

    // ------------------------------------------------------------------ script.run v2

    @Test
    void scriptArgsArePassedAsSeparateArgvNotShellInterpretedAndRunWithMinimalEnv(@TempDir Path dir) throws Exception {
        Path marker = dir.resolve("injected");
        Path envOut = dir.resolve("env.txt");
        String script = "printf '%s' \"$1\"; printf '%s' \"$2\" >&2; env > " + envOut + "; exit 7";
        AgentCommandHandler h = newHandler(scriptOptions(dir.resolve("state")));
        List<String> args = List.of("a b c", "$(touch " + marker + ")");
        offerScript("cmd-argv-1", script, args, null, 10, 1);
        h.pollOnce();
        JsonNode r = nextResult();
        assertEquals("FAILED", r.path("status").asText());
        assertEquals("SCRIPT_FAILED", r.path("resultCode").asText());
        assertEquals("a b c", r.path("result").path("output").asText());
        assertEquals("$(touch " + marker + ")", r.path("result").path("stderr").asText(),
            "args must never be re-parsed by a shell");
        assertEquals(7, r.path("result").path("exitCode").asInt());
        assertEquals("FAILED", r.path("result").path("exitStatus").asText());
        assertFalse(Files.exists(marker), "shell metacharacters in args must not run");
        // 最小环境：不透传 Agent 进程的密钥/其他变量；PATH/LANG/HOME 保留
        String envText = Files.readString(envOut);
        assertTrue(envText.contains("PATH="), envText);
        assertTrue(envText.contains("LANG=C.UTF-8"), envText);
        assertFalse(envText.contains("AGENT_KEY"), envText);
        assertEquals(1, (int) envText.lines().filter(l -> l.startsWith("PATH=")).count());
    }

    @Test
    void scriptShaMismatchAndUnknownOrInjectedParamsAreRejectedWithoutExecution(@TempDir Path dir) throws Exception {
        AgentCommandHandler h = newHandler(scriptOptions(dir.resolve("state")));
        Path marker = dir.resolve("should-not-exist");
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("script", "touch " + marker);
        params.put("sha256", "0".repeat(64));
        offerCommand("cmd-hash-bad", "script.run", params, 10, 1, null);
        h.pollOnce();
        JsonNode r = nextResult();
        assertEquals("FAILED", r.path("status").asText());
        assertEquals("INVALID_PARAMS", r.path("resultCode").asText());
        assertFalse(Files.exists(marker));

        // 参数层拒绝注入：cwd ..、env PATH、args 控制字符、outputLimit 越界、process 服务名带 ;
        assertNotNull(AgentCommandHandler.validateParams("script.run",
            mapper.readTree("{\"script\":\"echo x\",\"sha256\":\"" + sha("echo x")
                + "\",\"cwd\":\"/tmp/../etc\"}")));
        assertNotNull(AgentCommandHandler.validateParams("script.run",
            mapper.readTree("{\"script\":\"echo x\",\"sha256\":\"" + sha("echo x")
                + "\",\"env\":{\"PATH\":\"/tmp\"}}")));
        assertNotNull(AgentCommandHandler.validateParams("script.run",
            mapper.readTree("{\"script\":\"echo x\",\"sha256\":\"" + sha("echo x")
                + "\",\"args\":[\"a\\nB\"]}")));
        assertNotNull(AgentCommandHandler.validateParams("script.run",
            mapper.readTree("{\"script\":\"echo x\",\"sha256\":\"" + sha("echo x")
                + "\",\"outputLimit\":5000}")));
        assertNotNull(AgentCommandHandler.validateParams("process.start",
            mapper.readTree("{\"service\":\"nginx.service;touch /tmp/x\"}")));
        assertNotNull(AgentCommandHandler.validateParams("process.start",
            mapper.readTree("{\"service\":\"-H\"}")));
        assertNotNull(AgentCommandHandler.validateParams("process.start",
            mapper.readTree("{\"service\":\"nginx.service\",\"cmd\":\"id\"}")));
        assertNull(AgentCommandHandler.validateParams("process.restart",
            mapper.readTree("{\"service\":\"demx-agent.service\"}")));
        // args 含 $(...) 是合法的字面量（不会执行）
        assertNull(AgentCommandHandler.validateParams("script.run",
            mapper.readTree("{\"script\":\"echo x\",\"sha256\":\"" + sha("echo x")
                + "\",\"args\":[\"$(id)\",\"a b\"]}")));
    }

    @Test
    void cwdIsOnlyAllowedInsideConfiguredRootsAndRejectsSymlinkEscape(@TempDir Path dir) throws Exception {
        AgentCommandHandler.Options o = scriptOptions(dir.resolve("state"));
        Path root = Files.createDirectories(dir.resolve("allowed"));
        Path inside = Files.createDirectories(root.resolve("work"));
        Path outside = Files.createDirectories(dir.resolve("outside"));
        Path link = Files.createSymbolicLink(root.resolve("escape"), outside);
        o.scriptCwdRoots = List.of(root);
        AgentCommandHandler h = newHandler(o);
        Map<String, Object> params = new LinkedHashMap<>();
        String script = "pwd";
        params.put("script", script);
        params.put("sha256", sha(script));
        params.put("cwd", inside.toString());
        offerCommand("cmd-cwd-ok", "script.run", params, 10, 1, null);
        h.pollOnce();
        JsonNode ok = nextResult();
        assertEquals("SUCCEEDED", ok.path("status").asText());
        assertTrue(ok.path("result").path("output").asText().trim().endsWith("allowed/work"));

        Map<String, Object> escape = new LinkedHashMap<>(params);
        escape.put("cwd", link.toString());
        offerCommand("cmd-cwd-escape", "script.run", escape, 10, 1, null);
        h.pollOnce();
        JsonNode bad = nextResult();
        assertEquals("FAILED", bad.path("status").asText());
        assertEquals("INVALID_PARAMS", bad.path("resultCode").asText());
        // 未配置 cwd 根 → fail closed
        AgentCommandHandler h2 = newHandler(scriptOptions(dir.resolve("state2")));
        offerCommand("cmd-cwd-noroot", "script.run", params, 10, 1, null);
        h2.pollOnce();
        JsonNode noroot = nextResult();
        assertEquals("FAILED", noroot.path("status").asText());
        assertEquals("INVALID_PARAMS", noroot.path("resultCode").asText());
    }

    @Test
    void largeAndQuotedOutputIsBoundedAndAlwaysValidJson(@TempDir Path dir) throws Exception {
        AgentCommandHandler h = newHandler(scriptOptions(dir.resolve("state")));
        String script = "i=0; while [ $i -lt 10000 ]; do printf 'abcdefghij'; i=$((i+1)); done";
        offerScript("cmd-big-1", script, null, 256, 10, 1);
        h.pollOnce();
        JsonNode r = nextResult();
        assertEquals("SUCCEEDED", r.path("status").asText());
        String out = r.path("result").path("output").asText();
        assertEquals(256, out.length());
        assertTrue(r.path("result").path("stdoutTruncated").asBoolean());
        assertTrue(mapper.writeValueAsString(r.path("result")).length() <= 3500);

        // 大引号输出：JSON 转义膨胀后必须仍 <= 3500 且可解析（旧实现会截断 JSON 字符串 → 非法 JSON）
        String quoted = "i=0; while [ $i -lt 2000 ]; do printf '\"'; i=$((i+1)); done";
        offerScript("cmd-big-2", quoted, null, 3000, 10, 1);
        h.pollOnce();
        JsonNode r2 = nextResult();
        assertEquals("SUCCEEDED", r2.path("status").asText());
        String json = mapper.writeValueAsString(r2.path("result"));
        assertTrue(json.length() <= 3500, "result JSON must fit the server limit: " + json.length());
        assertTrue(r2.path("result").path("stdoutTruncated").asBoolean());
        // 特殊字符/中文/emoji 安全往返
        String special = "printf '中文 \\\"quote\\\" \\\\ slash $(no-run) \\\n second'";
        offerScript("cmd-special-1", special, null, 1000, 10, 1);
        h.pollOnce();
        JsonNode r3 = nextResult();
        assertEquals("SUCCEEDED", r3.path("status").asText());
        assertTrue(r3.path("result").path("output").asText().contains("中文"));
        assertTrue(r3.path("result").path("output").asText().contains("$(no-run)"));
    }

    // ------------------------------------------------------------------ timeout / cancel / lease

    @Test
    void scriptTimeoutKillsWholeProcessTreeAndReportsTimeout(@TempDir Path dir) throws Exception {
        AgentCommandHandler h = newHandler(scriptOptions(dir.resolve("state")));
        Path pidFile = dir.resolve("child.pid");
        String script = "sleep 120 & echo $! > " + pidFile + "; wait";
        offerScript("cmd-to-1", script, null, 1000, 1, 1);
        long t0 = System.currentTimeMillis();
        h.pollOnce();
        JsonNode r = nextResult();
        long elapsed = System.currentTimeMillis() - t0;
        assertEquals("TIMEOUT", r.path("status").asText());
        assertEquals("SCRIPT_TIMEOUT", r.path("resultCode").asText());
        assertTrue(r.path("result").path("timedOut").asBoolean());
        assertTrue(elapsed < 5000, "timeout should fire quickly, took " + elapsed);
        assertTrue(Files.exists(pidFile), "child pid file should have been written");
        long pid = Long.parseLong(Files.readString(pidFile).trim());
        waitDead(pid, 3000);
    }

    @Test
    void cancelNoticeTerminatesRunningScriptTreeAndReportsCancelled(@TempDir Path dir) throws Exception {
        AgentCommandHandler h = newHandler(scriptOptions(dir.resolve("state")));
        Path pidFile = dir.resolve("child.pid");
        String script = "sleep 120 & echo $! > " + pidFile + "; wait";
        offerScript("cmd-cancel-1", script, null, 1000, 30, 1);
        Thread canceller = new Thread(() -> {
            try {
                Thread.sleep(400);
                cancelledJson.set("{\"cancelled\":[{\"commandId\":\"cmd-cancel-1\",\"attempt\":1,\"type\":\"script.run\"}]}");
            } catch (InterruptedException ignored) {
            }
        });
        canceller.setDaemon(true);
        canceller.start();
        long t0 = System.currentTimeMillis();
        h.pollOnce();
        JsonNode r = nextResult();
        long elapsed = System.currentTimeMillis() - t0;
        assertEquals("FAILED", r.path("status").asText());
        assertEquals("CANCELLED", r.path("resultCode").asText());
        assertTrue(elapsed < 10000, "cancel should terminate the script quickly, took " + elapsed);
        assertTrue(cancelPolls.get() > 0);
        long pid = Long.parseLong(Files.readString(pidFile).trim());
        waitDead(pid, 3000);
    }

    @Test
    void cancelNoticeForAnotherAttemptDoesNotCancelRunningCommand(@TempDir Path dir) throws Exception {
        AgentCommandHandler h = newHandler(scriptOptions(dir.resolve("state")));
        cancelledJson.set("{\"cancelled\":[{\"commandId\":\"cmd-cancel-other\",\"attempt\":1}]}");
        String script = "sleep 0.3; echo ok";
        offerScript("cmd-cancel-other", script, null, 1000, 10, 2);
        h.pollOnce();
        // 该通知对应旧 attempt：Agent 会回一条取消确认（服务端按 duplicate 处理），不影响当前 attempt。
        JsonNode r = nextResultFor("cmd-cancel-other", 2);
        assertTrue(r.path("status").asText().equals("SUCCEEDED") || r.path("status").asText().equals("FAILED"));
        assertEquals("SUCCEEDED", r.path("status").asText(),
            "a cancel notice for another attempt must not cancel this attempt");
        assertEquals(2, r.path("attempt").asInt());
    }

    @Test
    void leaseIsRenewedPeriodicallyWithCurrentAttemptDuringLongCommand(@TempDir Path dir) throws Exception {
        AgentCommandHandler.Options o = scriptOptions(dir.resolve("state"));
        o.leaseRenewIntervalMs = 200;
        AgentCommandHandler h = newHandler(o);
        String script = "sleep 1.2; echo done";
        offerScript("cmd-lease-1", script, null, 1000, 10, 3);
        h.pollOnce();
        JsonNode r = nextResult();
        assertEquals("SUCCEEDED", r.path("status").asText());
        assertEquals("done", r.path("result").path("output").asText().trim());
        assertTrue(leaseRequests.size() >= 2, "expected several lease renewals, got " + leaseRequests.size());
        for (JsonNode lease : leaseRequests) {
            assertEquals(3, lease.path("attempt").asInt());
        }
    }

    // ------------------------------------------------------------------ persistent ledger / restart semantics

    @Test
    void sameAttemptClaimAfterRestartResendsResultWithoutReexecutingSideEffect(@TempDir Path dir) throws Exception {
        Path stateDir = dir.resolve("state");
        Path sideEffect = dir.resolve("runs.txt");
        String script = "echo run >> " + sideEffect + "; echo done";
        AgentCommandHandler h1 = newHandler(scriptOptions(stateDir));
        offerScript("cmd-dedupe-1", script, null, null, 10, 1);
        h1.pollOnce();
        JsonNode first = nextResult();
        assertEquals("SUCCEEDED", first.path("status").asText());
        assertEquals(1, Files.readAllLines(sideEffect).size());
        h1.close();

        // 重启：同一 commandId/attempt 再次被（重）领取 → 只重发回执，不再执行副作用
        AgentCommandHandler h2 = newHandler(scriptOptions(stateDir));
        offerScript("cmd-dedupe-1", script, null, null, 10, 1);
        h2.pollOnce();
        JsonNode dup = nextResult();
        assertEquals("SUCCEEDED", dup.path("status").asText());
        assertEquals("SCRIPT_OK", dup.path("resultCode").asText());
        assertEquals(1, Files.readAllLines(sideEffect).size(), "same attempt must not re-execute after restart");
        assertEquals(1, dup.path("attempt").asInt());

        // 租约到期后服务端重领 → 新 attempt 是服务端授权的重试，允许再执行（且结果独立）
        offerScript("cmd-dedupe-1", script, null, null, 10, 2);
        h2.pollOnce();
        JsonNode retry = nextResult();
        assertEquals("SUCCEEDED", retry.path("status").asText());
        assertEquals(2, retry.path("attempt").asInt());
        assertEquals(2, Files.readAllLines(sideEffect).size(), "a new attempt is an explicit server-authorized retry");
    }

    @Test
    void pendingResultIsPersistedAndRetriedAfterAgentRestart(@TempDir Path dir) throws Exception {
        Path stateDir = dir.resolve("state");
        AgentCommandHandler h1 = newHandler(scriptOptions(stateDir));
        forcedResultStatuses.add(500);
        Map<String, Object> ping = new LinkedHashMap<>();
        offerCommand("cmd-pending-1", "agent.ping", ping, 10, 1, null);
        h1.pollOnce();
        JsonNode first = nextResult();
        assertEquals("SUCCEEDED", first.path("status").asText());
        assertEquals("PONG", first.path("resultCode").asText());
        h1.close(); // 回执未被接受（500）即“重启”

        AgentCommandHandler h2 = newHandler(scriptOptions(stateDir));
        claimResponse.set("{\"command\":null}");
        h2.pollOnce();
        JsonNode retried = nextResult();
        assertEquals(first, retried, "persisted result body must be resent byte-for-byte after restart");
        assertEquals(first.path("attempt").asInt(), retried.path("attempt").asInt());
        h2.pollOnce();
        assertNull(resultRequests.poll(300, TimeUnit.MILLISECONDS), "delivered result must not be resent");
    }

    @Test
    void ledgerEntryStartedBeforeCrashIsNotReExecutedOnSameAttempt(@TempDir Path dir) throws Exception {
        Path stateDir = dir.resolve("state");
        Path sideEffect = dir.resolve("runs.txt");
        CommandLedger ledger = new CommandLedger(stateDir, 200);
        ledger.begin("cmd-crash-1", 1, "script.run", "hash");
        AgentCommandHandler h = newHandler(scriptOptions(stateDir));
        String script = "echo run >> " + sideEffect + "; echo done";
        offerScript("cmd-crash-1", script, null, null, 10, 1);
        h.pollOnce();
        JsonNode r = nextResult();
        assertEquals("FAILED", r.path("status").asText());
        assertEquals("AGENT_RESTARTED", r.path("resultCode").asText());
        assertFalse(Files.exists(sideEffect), "a STARTED attempt without a result must not be re-executed");
    }

    @Test
    void ledgerIsBoundedAndPrefersDroppingDeliveredEntries(@TempDir Path dir) throws Exception {
        Path stateDir = dir.resolve("state");
        CommandLedger ledger = new CommandLedger(stateDir, 3);
        ledger.begin("a", 1, "agent.ping", "h");
        ledger.finish("a", 1, Map.of("status", "SUCCEEDED"));
        ledger.markDelivered("a", 1);
        ledger.begin("b", 1, "agent.ping", "h");
        ledger.finish("b", 1, Map.of("status", "SUCCEEDED"));
        ledger.markDelivered("b", 1);
        ledger.begin("c", 1, "agent.ping", "h");
        ledger.finish("c", 1, Map.of("status", "FAILED")); // pending
        assertTrue(ledger.size() <= 4);
        // 第 4 条触发清理：先删已送达的 a；pending 的 c 与 STARTED 记录保留
        ledger.begin("d", 1, "script.run", "h");
        assertTrue(ledger.size() <= 3, "ledger must stay bounded: " + ledger.size());
        assertNotNull(ledger.get("c", 1));
        assertNotNull(ledger.get("d", 1));
        assertEquals(1, ledger.pending().size());
        // 重新加载后仍保留 pending 回执（重启续发）
        CommandLedger again = new CommandLedger(stateDir, 3);
        assertEquals(1, again.pending().size());
        assertEquals("c", again.pending().get(0).commandId);
    }

    // ------------------------------------------------------------------ process.* (systemd unit whitelist)

    @Test
    void processControlIsDisabledByDefaultAndRequiresLocalWhitelist(@TempDir Path dir) throws Exception {
        AgentCommandHandler h = newHandler(scriptOptions(dir.resolve("state")));
        offerCommand("cmd-proc-off", "process.start", Map.of("service", "nginx.service"), 10, 1, null);
        h.pollOnce();
        JsonNode off = nextResult();
        assertEquals("FAILED", off.path("status").asText());
        assertEquals("PROCESS_DISABLED", off.path("resultCode").asText());

        AgentCommandHandler.Options o = scriptOptions(dir.resolve("state2"));
        o.processControlAllowed = true;
        o.processServices = Set.of("nginx.service");
        AgentCommandHandler h2 = newHandler(o);
        offerCommand("cmd-proc-notallowed", "process.stop", Map.of("service", "sshd.service"), 10, 1, null);
        h2.pollOnce();
        JsonNode na = nextResult();
        assertEquals("FAILED", na.path("status").asText());
        assertEquals("SERVICE_NOT_ALLOWED", na.path("resultCode").asText());
        offerCommand("cmd-proc-inject", "process.stop", Map.of("service", "nginx.service;id"), 10, 1, null);
        h2.pollOnce();
        JsonNode inj = nextResult();
        assertEquals("FAILED", inj.path("status").asText());
        assertEquals("INVALID_PARAMS", inj.path("resultCode").asText());
    }

    @Test
    void processControlInvokesSystemctlAsArgvWithoutShell(@TempDir Path dir) throws Exception {
        Path log = dir.resolve("argv.txt");
        Path fake = dir.resolve("fake-systemctl");
        Files.writeString(fake, "#!/bin/sh\nprintf '%s\\n' \"$@\" > " + log + "\necho started-ok\n");
        fake.toFile().setExecutable(true);
        AgentCommandHandler.Options o = scriptOptions(dir.resolve("state"));
        o.processControlAllowed = true;
        o.processServices = Set.of("nginx.service");
        o.systemctlPath = fake.toString();
        AgentCommandHandler h = newHandler(o);
        offerCommand("cmd-proc-ok", "process.restart", Map.of("service", "nginx.service"), 10, 1, null);
        h.pollOnce();
        JsonNode r = nextResult();
        assertEquals("SUCCEEDED", r.path("status").asText());
        assertEquals("PROCESS_OK", r.path("resultCode").asText());
        assertEquals("restart\nnginx.service\n", Files.readString(log),
            "systemctl must receive action and unit as two separate argv elements");
        assertEquals("started-ok", r.path("result").path("output").asText().trim());
        assertEquals("restart", r.path("result").path("action").asText());
        assertEquals("nginx.service", r.path("result").path("service").asText());
    }

    @Test
    void processControlFailsWhenSystemctlMissing(@TempDir Path dir) throws Exception {
        AgentCommandHandler.Options o = scriptOptions(dir.resolve("state"));
        o.processControlAllowed = true;
        o.processServices = Set.of("nginx.service");
        o.systemctlPath = dir.resolve("no-such-systemctl").toString();
        AgentCommandHandler h = newHandler(o);
        offerCommand("cmd-proc-nosys", "process.start", Map.of("service", "nginx.service"), 10, 1, null);
        h.pollOnce();
        JsonNode r = nextResult();
        assertEquals("FAILED", r.path("status").asText());
        assertEquals("PROCESS_FAILED", r.path("resultCode").asText());
        assertEquals(-1, r.path("result").path("exitCode").asInt());
    }
}
