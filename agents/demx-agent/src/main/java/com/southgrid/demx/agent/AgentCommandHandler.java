package com.southgrid.demx.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;
import java.security.MessageDigest;
import java.util.HexFormat;

/**
 * Agent 端最小远程命令执行器（协议 v1.2，W1.6）。
 *
 * <p>只认白名单 agent.ping / agent.sync_config / collect.now；不执行任何 shell/脚本/文件写/进程控制。
 * 命令在独立单线程执行器上运行，按服务端下发的 timeoutSec 取结果（超时回传 TIMEOUT）；
 * 结果回传失败（网络/5xx）时暂存重试，重试仍使用同一 commandId/attempt，服务端按幂等处理。
 * 本类只做一次轮询（claim→执行→result）；周期调度由 AgentMain 的独立命令线程负责，绝不占用心跳线程。
 */
public final class AgentCommandHandler implements AutoCloseable {
    /** Agent 侧命令动作；实现应快速返回（collect.now 只触发调度，不同步等待 JDBC）。 */
    public interface Actions {
        Map<String, Object> ping();

        Map<String, Object> syncConfig();

        Map<String, Object> collectNow(String target);
    }

    /** 命令执行结果（status 仅 SUCCEEDED/FAILED/TIMEOUT）。 */
    public record Outcome(String status, String resultCode, String message, Object result) {
        public static Outcome success(String resultCode, String message, Object result) {
            return new Outcome("SUCCEEDED", resultCode, message, result);
        }

        public static Outcome failed(String resultCode, String message) {
            return new Outcome("FAILED", resultCode, message, null);
        }

        public static Outcome timeout(String resultCode, String message) {
            return new Outcome("TIMEOUT", resultCode, message, null);
        }
    }

    private static final int MAX_PENDING_RESULTS = 20;
    private static final int MAX_RESULT_JSON_CHARS = 3500;

    private final PlatformClient client;
    private final Supplier<String> agentId;
    private final Supplier<String> agentKey;
    private final Actions actions;
    private final java.util.function.BooleanSupplier scriptAllowed;
    private final ObjectMapper mapper = new ObjectMapper();
    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "demx-command-exec");
        t.setDaemon(true);
        return t;
    });
    private final List<PendingResult> pendingResults = new ArrayList<>();
    private volatile boolean unsupported;
    private volatile boolean closed;
    private boolean loggedUnsupported;

    private static final class PendingResult {
        final String commandId;
        final int attempt;
        final Map<String, Object> body;

        PendingResult(String commandId, int attempt, Map<String, Object> body) {
            this.commandId = commandId;
            this.attempt = attempt;
            this.body = body;
        }
    }

    public AgentCommandHandler(PlatformClient client, Supplier<String> agentId, Supplier<String> agentKey,
                               Actions actions) {
        this(client, agentId, agentKey, actions, () -> false);
    }

    /** W3 审计整改 P0-3：带 Agent 本地脚本开关（agent.exec.allowScripts，默认 false）。 */
    public AgentCommandHandler(PlatformClient client, Supplier<String> agentId, Supplier<String> agentKey,
                               Actions actions, java.util.function.BooleanSupplier scriptAllowed) {
        this.client = client;
        this.agentId = agentId;
        this.agentKey = agentKey;
        this.actions = actions;
        this.scriptAllowed = scriptAllowed == null ? () -> false : scriptAllowed;
    }

    /** 若平台未提供命令端点（旧服务端 404/405），Agent 视为不支持并停止轮询。 */
    public boolean isUnsupported() {
        return unsupported;
    }

    /** 轮询一次：先补发未确认 result，再 claim 一条命令并执行/回传。异常只记日志不抛出。 */
    public void pollOnce() {
        if (closed || unsupported) {
            return;
        }
        retryPendingResults();
        if (closed || unsupported) {
            return;
        }
        JsonNode command;
        try {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("capabilities", AgentProtocol.CAPABILITIES);
            PlatformClient.Resp r = client.claimCommands(agentId.get(), agentKey.get(), body);
            if (r.status() == 404 || r.status() == 405) {
                unsupported = true;
                if (!loggedUnsupported) {
                    loggedUnsupported = true;
                    Log.info("Platform does not expose /agent/commands/claim (older server); command polling disabled");
                }
                return;
            }
            if (!r.ok()) {
                Log.warn("Command claim failed: HTTP " + r.status() + " code=" + r.body().path("code").asText("?")
                    + " message=" + r.body().path("message").asText(""));
                return;
            }
            command = r.body().path("command");
            if (command == null || command.isMissingNode() || command.isNull()) {
                return;
            }
        } catch (Exception e) {
            Log.warn("Command claim failed: " + e.getMessage());
            return;
        }
        try {
            handleCommand(command);
        } catch (Exception e) {
            Log.error("Command handling failed", e);
        }
    }

    private void handleCommand(JsonNode c) {
        String commandId = c.path("commandId").asText("");
        if (commandId.isBlank() || commandId.length() > 64 || !commandId.matches("[A-Za-z0-9_.:-]+")) {
            Log.warn("Command ignored: invalid commandId");
            return;
        }
        String type = c.path("type").asText("");
        int timeoutSec = clamp(c.path("timeoutSec").asInt(30), 1, 300);
        int attempt = Math.max(0, c.path("attempt").asInt(0));
        JsonNode params = c.path("params");
        String startedAt = isoNow();
        long t0 = System.currentTimeMillis();
        Outcome out;
        String paramError = validateParams(type, params);
        if (paramError != null) {
            out = Outcome.failed(AgentProtocol.COMMANDS.contains(type) ? "INVALID_PARAMS" : "UNSUPPORTED_COMMAND",
                paramError);
        } else {
            out = executeWithTimeout(type, params, timeoutSec);
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("status", out.status());
        body.put("resultCode", truncate(out.resultCode(), 64));
        body.put("message", truncate(out.message(), 500));
        body.put("result", out.result());
        body.put("startedAt", startedAt);
        body.put("finishedAt", isoNow());
        body.put("durationMs", Math.max(0L, System.currentTimeMillis() - t0));
        body.put("attempt", attempt);
        Log.info("Command executed: commandId=" + commandId + " type=" + type + " attempt=" + attempt
            + " status=" + out.status() + " resultCode=" + out.resultCode()
            + " durationMs=" + body.get("durationMs"));
        sendResult(commandId, attempt, body, true);
    }

    private Outcome executeWithTimeout(String type, JsonNode params, int timeoutSec) {
        Future<Outcome> future;
        try {
            future = executor.submit(() -> {
                SCRIPT_TIMEOUT.set(timeoutSec);
                try {
                    return execute(type, params);
                } finally {
                    SCRIPT_TIMEOUT.remove();
                }
            });
        } catch (RejectedExecutionException e) {
            return Outcome.failed("AGENT_BUSY", "命令执行队列不可用");
        }
        try {
            return future.get(timeoutSec * 1000L, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            future.cancel(true);
            return Outcome.timeout("EXECUTION_TIMEOUT", "命令执行超时（超过 " + timeoutSec + "s）");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            future.cancel(true);
            return Outcome.failed("INTERRUPTED", "命令执行被中断");
        } catch (ExecutionException e) {
            Throwable cause = e.getCause() == null ? e : e.getCause();
            return Outcome.failed("AGENT_ERROR", "命令执行失败：" + DbCollector.describe(cause));
        }
    }

    private Outcome execute(String type, JsonNode params) {
        switch (type) {
            case "agent.ping": {
                Map<String, Object> result = actions.ping();
                return Outcome.success("PONG", "pong", result);
            }
            case "agent.sync_config": {
                Map<String, Object> result = actions.syncConfig();
                return Outcome.success("SYNC_REQUESTED", "config refresh requested", result);
            }
            case "collect.now": {
                String target = collectTarget(params);
                Map<String, Object> result = actions.collectNow(target);
                return Outcome.success("COLLECT_TRIGGERED", "collection triggered", result);
            }
            case "script.run": {
                if (!scriptAllowed.getAsBoolean()) {
                    return Outcome.failed("SCRIPT_DISABLED",
                        "Agent 本地脚本开关 agent.exec.allowScripts 未开启（默认关闭）");
                }
                // W4.4：Windows 没有 /bin/sh；本版本明确不支持并给出稳定错误码，不改变 Linux 行为。
                if (HostFacts.isWindows()) {
                    return Outcome.failed("SCRIPT_UNSUPPORTED_ON_WINDOWS",
                        "Windows Agent 不支持 script.run（仅 Linux /bin/sh）；未执行任何脚本");
                }
                String script = params.path("script").asText("");
                int timeoutMs = Math.max(1000, Math.min(120000, timeoutSecOf(params) * 1000));
                CustomMonitorExecutor.Execution ex = CustomMonitorExecutor.executeScript(script, timeoutMs,
                    System.currentTimeMillis());
                Map<String, Object> result = new LinkedHashMap<>();
                result.put("output", ex.resultText());
                result.put("exitStatus", ex.status());
                if ("SUCCESS".equals(ex.status())) {
                    return Outcome.success("SCRIPT_OK", "script completed", result);
                }
                if ("TIMEOUT".equals(ex.status())) {
                    return Outcome.timeout("SCRIPT_TIMEOUT", ex.errorText());
                }
                return Outcome.failed("SCRIPT_FAILED", ex.errorText() == null ? "script failed" : ex.errorText());
            }
            default:
                return Outcome.failed("UNSUPPORTED_COMMAND", "命令类型不在白名单: " + type);
        }
    }

    /** 返回参数校验错误文本；null 表示通过。 */
    static String validateParams(String type, JsonNode params) {
        if (!AgentProtocol.COMMANDS.contains(type)) {
            return "命令类型不在白名单: " + type;
        }
        if ("script.run".equals(type)) {
            if (params == null || !params.isObject()) {
                return "script.run params 必须是 JSON 对象";
            }
            Iterator<String> fields = params.fieldNames();
            while (fields.hasNext()) {
                String f = fields.next();
                if (!Set.of("script", "sha256", "interpreter", "label").contains(f)) {
                    return "script.run 未知参数: " + f;
                }
            }
            JsonNode scriptNode = params.get("script");
            if (scriptNode == null || !scriptNode.isTextual() || scriptNode.asText().isBlank()) {
                return "script.run.script 必填";
            }
            String script = scriptNode.asText();
            if (script.length() > 4000) {
                return "script.run.script 过长（<= 4000）";
            }
            JsonNode hashNode = params.get("sha256");
            if (hashNode == null || !hashNode.isTextual() || !hashNode.asText().matches("[0-9a-fA-F]{64}")) {
                return "script.run.sha256 必须是 64 位十六进制";
            }
            if (!sha256Hex(script).equalsIgnoreCase(hashNode.asText())) {
                return "script.run.sha256 与 script 内容不一致";
            }
            JsonNode interp = params.get("interpreter");
            if (interp != null && !interp.isNull() && (!interp.isTextual() || !"sh".equals(interp.asText()))) {
                return "script.run.interpreter 仅支持 sh";
            }
            JsonNode label = params.get("label");
            if (label != null && !label.isNull() && (!label.isTextual() || label.asText().length() > 80)) {
                return "script.run.label 非法";
            }
            return null;
        }
        boolean absent = params == null || params.isMissingNode() || params.isNull();
        if (absent) {
            return null;
        }
        if (!params.isObject()) {
            return "params 必须是 JSON 对象";
        }
        Iterator<String> names = params.fieldNames();
        while (names.hasNext()) {
            String name = names.next();
            if (!"collect.now".equals(type)) {
                return "命令 " + type + " 不接受参数: " + name;
            }
            if (!"target".equals(name)) {
                return "collect.now 未知参数: " + name;
            }
            JsonNode v = params.get(name);
            if (!v.isTextual() || !AgentProtocol.COLLECT_TARGETS.contains(v.asText())) {
                return "collect.now.target 只能是 ALL 或 HOST";
            }
        }
        return null;
    }

    private static final java.lang.ThreadLocal<Integer> SCRIPT_TIMEOUT = new java.lang.ThreadLocal<>();

    private static int timeoutSecOf(JsonNode params) {
        Integer v = SCRIPT_TIMEOUT.get();
        return v == null ? 30 : Math.max(1, Math.min(120, v));
    }

    static String sha256Hex(String s) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(s.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    static String collectTarget(JsonNode params) {
        if (params != null && params.isObject() && params.has("target") && params.get("target").isTextual()) {
            return params.get("target").asText();
        }
        return "ALL";
    }

    private void sendResult(String commandId, int attempt, Map<String, Object> body, boolean mayRequeue) {
        if (closed) {
            return;
        }
        try {
            PlatformClient.Resp r = client.commandResult(agentId.get(), agentKey.get(), commandId, body);
            if (r.ok()) {
                Log.info("Command result accepted: commandId=" + commandId + " status=" + body.get("status"));
                return;
            }
            String code = r.body().path("code").asText("?");
            if (retryableStatus(r.status())) {
                if (mayRequeue) {
                    enqueuePending(new PendingResult(commandId, attempt, body));
                }
                Log.warn("Command result failed (will retry): commandId=" + commandId + " HTTP=" + r.status()
                    + " code=" + code);
            } else {
                Log.warn("Command result rejected (dropped): commandId=" + commandId + " HTTP=" + r.status()
                    + " code=" + code + " message=" + r.body().path("message").asText(""));
            }
        } catch (Exception e) {
            if (mayRequeue) {
                enqueuePending(new PendingResult(commandId, attempt, body));
            }
            Log.warn("Command result failed (platform unreachable, will retry): commandId=" + commandId
                + " :: " + e.getMessage());
        }
    }

    private static boolean retryableStatus(int status) {
        return status >= 500 || status == 408 || status == 429;
    }

    private void enqueuePending(PendingResult pr) {
        synchronized (pendingResults) {
            for (PendingResult old : pendingResults) {
                if (old.commandId.equals(pr.commandId) && old.attempt == pr.attempt) {
                    return;
                }
            }
            pendingResults.add(pr);
            while (pendingResults.size() > MAX_PENDING_RESULTS) {
                PendingResult dropped = pendingResults.remove(0);
                Log.warn("Pending command results exceeded " + MAX_PENDING_RESULTS + "; dropped commandId="
                    + dropped.commandId + " attempt=" + dropped.attempt);
            }
        }
    }

    private void retryPendingResults() {
        List<PendingResult> snapshot;
        synchronized (pendingResults) {
            if (pendingResults.isEmpty()) {
                return;
            }
            snapshot = new ArrayList<>(pendingResults);
        }
        for (PendingResult pr : snapshot) {
            if (closed) {
                return;
            }
            boolean drop = false;
            try {
                PlatformClient.Resp r = client.commandResult(agentId.get(), agentKey.get(), pr.commandId, pr.body);
                if (r.ok()) {
                    drop = true;
                } else if (!retryableStatus(r.status())) {
                    drop = true; // 409（旧 attempt）/400（已终态或非法）等不再重试，服务端保证幂等
                }
            } catch (Exception e) {
                // 仍不可达：保留重试
            }
            if (drop) {
                synchronized (pendingResults) {
                    pendingResults.remove(pr);
                }
            }
        }
    }

    private static String isoNow() {
        return OffsetDateTime.now().format(DateTimeFormatter.ISO_OFFSET_DATE_TIME);
    }

    private static int clamp(int v, int min, int max) {
        return Math.max(min, Math.min(max, v));
    }

    private static String truncate(String s, int max) {
        if (s == null) {
            return null;
        }
        return s.length() <= max ? s : s.substring(0, max);
    }

    /** 将结果对象转换成 JSON 字符串；仅用于长度保护，失败时退化为简短错误对象。 */
    String resultJson(Object result) {
        try {
            String json = mapper.writeValueAsString(result);
            if (json != null && json.length() > MAX_RESULT_JSON_CHARS) {
                String cut = json.substring(0, MAX_RESULT_JSON_CHARS - 2) + "\"}";
                return cut;
            }
            return json;
        } catch (Exception e) {
            return "{\"error\":\"result serialization failed\"}";
        }
    }

    @Override
    public void close() {
        closed = true;
        executor.shutdownNow();
        try {
            executor.awaitTermination(500, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}