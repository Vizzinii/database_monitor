package com.southgrid.demx.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/**
 * Agent 端远程命令执行器（协议 v1.2 → v1.4）。
 *
 * <p>白名单：agent.ping / agent.sync_config / collect.now、W3 script.run（sha256 校验 + 本地开关）与
 * W4.2 process.start/stop/restart（仅本地白名单内的 systemd unit，argv 无 shell）。命令在独立单线程执行器上
 * 串行运行；心跳/采集/上报在各自线程不受影响。
 *
 * <p>W4.2 可靠性：执行前把 (commandId, attempt) 落盘 STARTED（{@link CommandLedger}），终态写 DONE+回执体；
 * 结果回执在 5xx/网络失败时重启后继续补发；同一 (commandId, attempt) 重复领取只重发回执、不重复执行；
 * 服务端租约到期重领会生成新的 attempt（服务端授权的重试，允许再次执行）。执行期间由独立 watchdog 线程续租并
 * 查询取消通知（GET /agent/commands/cancelled）；超时/取消/租约失效时中断执行并杀整棵进程树。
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

        public static Outcome failed(String resultCode, String message, Object result) {
            return new Outcome("FAILED", resultCode, message, result);
        }

        public static Outcome timeout(String resultCode, String message) {
            return new Outcome("TIMEOUT", resultCode, message, null);
        }

        public static Outcome timeout(String resultCode, String message, Object result) {
            return new Outcome("TIMEOUT", resultCode, message, result);
        }
    }

    /** W4.2 执行策略（由 AgentConfig 装配；既有构造器默认全关，保持旧行为）。 */
    public static final class Options {
        public BooleanSupplier scriptAllowed = () -> false;
        public boolean processControlAllowed = false;
        public Set<String> processServices = Set.of();
        public List<Path> scriptCwdRoots = List.of();
        /** 命令台账目录；null = 仅内存（单元测试/旧构造器）。 */
        public Path stateDir;
        public int maxEntries = 200;
        public int maxPendingResults = 20;
        /** 0 = 自动：max(1s, min(10s, timeoutSec/3))。测试可设小值。 */
        public long leaseRenewIntervalMs = 0;
        public long cancelPollIntervalMs = 1000;
        /** null = 自动探测 /usr/bin/systemctl 等绝对路径。 */
        public String systemctlPath;
    }

    private static final int MAX_RESULT_JSON_CHARS = 3500;
    private static final Set<String> SCRIPT_KEYS = Set.of("script", "sha256", "interpreter", "label",
        "args", "cwd", "env", "outputLimit");
    private static final Set<String> SCRIPT_ENV_KEYS = Set.of("LANG", "LC_ALL", "TZ");

    private final PlatformClient client;
    private final Supplier<String> agentId;
    private final Supplier<String> agentKey;
    private final Actions actions;
    private final Options options;
    private final ObjectMapper mapper = new ObjectMapper();
    private final CommandLedger ledger;
    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "demx-command-exec");
        t.setDaemon(true);
        return t;
    });
    private final ScheduledExecutorService watchdog = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "demx-command-watchdog");
        t.setDaemon(true);
        return t;
    });
    private volatile boolean unsupported;
    private volatile boolean closed;
    private boolean loggedUnsupported;
    private volatile Active active;

    /** 正在执行的命令（watchdog 续租/取消/租约失效时使用）。 */
    private static final class Active {
        final String commandId;
        final int attempt;
        final int timeoutSec;
        final long leaseIntervalMs;
        final long cancelPollMs;
        final CountDownLatch finished = new CountDownLatch(1);
        volatile Future<Outcome> future;
        volatile boolean cancelRequested;
        volatile boolean leaseLost;
        volatile long nextLeaseAt;
        volatile long nextCancelPollAt;

        Active(String commandId, int attempt, int timeoutSec, long leaseIntervalMs, long cancelPollMs) {
            this.commandId = commandId;
            this.attempt = attempt;
            this.timeoutSec = timeoutSec;
            this.leaseIntervalMs = leaseIntervalMs;
            this.cancelPollMs = cancelPollMs;
        }
    }

    public AgentCommandHandler(PlatformClient client, Supplier<String> agentId, Supplier<String> agentKey,
                               Actions actions) {
        this(client, agentId, agentKey, actions, defaultOptions(() -> false));
    }

    /** W3 审计整改 P0-3：带 Agent 本地脚本开关（agent.exec.allowScripts，默认 false）。 */
    public AgentCommandHandler(PlatformClient client, Supplier<String> agentId, Supplier<String> agentKey,
                               Actions actions, BooleanSupplier scriptAllowed) {
        this(client, agentId, agentKey, actions, defaultOptions(scriptAllowed));
    }

    private static Options defaultOptions(BooleanSupplier scriptAllowed) {
        Options o = new Options();
        o.scriptAllowed = scriptAllowed == null ? () -> false : scriptAllowed;
        return o;
    }

    /** W4.2：完整策略（脚本开关、进程白名单、cwd 根、持久化台账、续租/取消轮询间隔）。 */
    public AgentCommandHandler(PlatformClient client, Supplier<String> agentId, Supplier<String> agentKey,
                               Actions actions, Options options) {
        this.client = client;
        this.agentId = agentId;
        this.agentKey = agentKey;
        this.actions = actions;
        this.options = options == null ? defaultOptions(() -> false) : options;
        if (this.options.scriptAllowed == null) {
            this.options.scriptAllowed = () -> false;
        }
        this.ledger = new CommandLedger(this.options.stateDir, this.options.maxEntries);
        this.watchdog.scheduleWithFixedDelay(this::watchdogTick, 100, 100, TimeUnit.MILLISECONDS);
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
            // 二次复审 P3-1：claim 请求体与注册/心跳使用同一份“运行期能力”列表（含 OS 过滤与 W4 能力），
            // 不再直接使用仅含 W1/W2 基础项的 AgentProtocol.CAPABILITIES（服务端仍以注册落库能力为准）。
            body.put("capabilities", AgentProtocol.registrationCapabilities(HostFacts.isWindows()));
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
            // W4.2：claim 响应携带本 Agent 未确认的取消通知（空闲轮询路径的取消确认）。
            handleCancelledNotices(r.body().path("cancelled"));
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
        // R4.2：attempt 下限统一为 1（与 CommandLedger.load 丢弃 attempt<1 的记录对齐）。
        int attempt = Math.max(1, c.path("attempt").asInt(1));
        JsonNode params = c.path("params");
        String startedAt = isoNow();
        long t0 = System.currentTimeMillis();
        String paramsHash = sha256Hex(params == null || params.isMissingNode() || params.isNull()
            ? "{}" : params.toString());

        // W4.2 持久化去重：同一个 (commandId, attempt) 已执行/已完成时绝不再次执行副作用。
        CommandLedger.Entry prior = ledger.get(commandId, attempt);
        if (prior != null && CommandLedger.DONE.equals(prior.state) && prior.resultBody != null) {
            Log.info("Duplicate command claim (same attempt already executed): commandId=" + commandId
                + " attempt=" + attempt + " -> resend stored result only");
            deliverBody(commandId, attempt, prior.resultBody);
            return;
        }
        if (prior != null && CommandLedger.STARTED.equals(prior.state)) {
            // 上次进程在执行中退出：结果未知。为避免重复副作用，同一 attempt 不重放，只回传失败。
            Outcome restarted = Outcome.failed("AGENT_RESTARTED",
                "上一次执行未确认完成（Agent 重启/中断）；为避免重复副作用，同一 attempt 不重新执行");
            Map<String, Object> body = resultBody(restarted, attempt, startedAt, t0);
            ledger.finish(commandId, attempt, body);
            capPending();
            Log.info("Command attempt already STARTED before restart; not re-executed: commandId=" + commandId
                + " attempt=" + attempt);
            deliverBody(commandId, attempt, body);
            return;
        }
        ledger.begin(commandId, attempt, type, paramsHash);

        long leaseInterval = options.leaseRenewIntervalMs > 0 ? options.leaseRenewIntervalMs
            : Math.max(1000L, Math.min(10000L, timeoutSec * 1000L / 3L));
        Active act = new Active(commandId, attempt, timeoutSec, leaseInterval,
            Math.max(50L, options.cancelPollIntervalMs));
        long now = System.currentTimeMillis();
        act.nextLeaseAt = now + Math.max(100L, leaseInterval);
        act.nextCancelPollAt = now + Math.max(50L, act.cancelPollMs);
        active = act;
        Outcome out;
        try {
            String paramError = validateParams(type, params);
            if (paramError != null) {
                out = Outcome.failed(AgentProtocol.COMMANDS.contains(type) ? "INVALID_PARAMS" : "UNSUPPORTED_COMMAND",
                    paramError);
            } else {
                Outcome pre = preconditionFailure(type, params);
                if (pre != null) {
                    out = pre;
                } else {
                    out = executeWithTimeout(act, type, params, timeoutSec);
                }
            }
            Map<String, Object> body = resultBody(out, attempt, startedAt, t0);
            ledger.finish(commandId, attempt, body);
            capPending();
            Log.info("Command executed: commandId=" + commandId + " type=" + type + " attempt=" + attempt
                + " status=" + out.status() + " resultCode=" + out.resultCode()
                + " durationMs=" + body.get("durationMs"));
            deliverBody(commandId, attempt, body);
        } finally {
            active = null;
            act.finished.countDown();
        }
    }

    private static Map<String, Object> resultBody(Outcome out, int attempt, String startedAt, long t0) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("status", out.status());
        body.put("resultCode", truncate(out.resultCode(), 64));
        body.put("message", truncate(out.message(), 500));
        body.put("result", out.result());
        body.put("startedAt", startedAt);
        body.put("finishedAt", isoNow());
        body.put("durationMs", Math.max(0L, System.currentTimeMillis() - t0));
        body.put("attempt", attempt);
        return body;
    }

    /** 本地前置条件（开关/白名单/cwd 根）：返回 FAILED Outcome；null 表示可执行。 */
    private Outcome preconditionFailure(String type, JsonNode params) {
        if ("script.run".equals(type)) {
            if (!options.scriptAllowed.getAsBoolean()) {
                return Outcome.failed("SCRIPT_DISABLED",
                    "Agent 本地脚本开关 agent.exec.allowScripts 未开启（默认关闭）");
            }
            if (params.has("cwd")) {
                String error = checkCwd(params.get("cwd").asText());
                if (error != null) {
                    return Outcome.failed("INVALID_PARAMS", error);
                }
            }
            return null;
        }
        if (type.startsWith("process.")) {
            if (!options.processControlAllowed) {
                return Outcome.failed("PROCESS_DISABLED",
                    "Agent 本地进程控制开关 agent.process.enabled 未开启（默认关闭）");
            }
            String service = params.path("service").asText("");
            Set<String> allowed = options.processServices == null ? Set.of() : options.processServices;
            if (!allowed.contains(service)) {
                return Outcome.failed("SERVICE_NOT_ALLOWED",
                    "服务不在 Agent 本地白名单 agent.process.services 中: " + service);
            }
            return null;
        }
        return null;
    }

    /**
     * cwd 必须在 agent.exec.cwd.roots 白名单根内（realpath 判定，防符号链接逃逸；拒绝 ..）。
     * 返回解析后的真实路径（realPath）；失败抛 IllegalArgumentException（消息即错误文本）。
     * R4.2：执行脚本时直接使用该 realPath 作为 ProcessBuilder 的工作目录，避免校验后路径被替换的 TOCTOU。
     */
    private Path resolveCwd(String cwd) {
        List<Path> roots = options.scriptCwdRoots;
        if (roots == null || roots.isEmpty()) {
            throw new IllegalArgumentException("script.run.cwd 未启用（Agent 未配置 agent.exec.cwd.roots）");
        }
        try {
            Path p = Paths.get(cwd);
            if (!p.isAbsolute()) {
                throw new IllegalArgumentException("script.run.cwd 必须是绝对路径");
            }
            for (Path seg : p) {
                if ("..".equals(seg.toString())) {
                    throw new IllegalArgumentException("script.run.cwd 不允许路径穿越（..）");
                }
            }
            Path normalized = p.normalize();
            if (!Files.isDirectory(normalized)) {
                throw new IllegalArgumentException("script.run.cwd 不存在或不是目录");
            }
            Path real = normalized.toRealPath();
            for (Path root : roots) {
                try {
                    if (Files.isDirectory(root) && real.startsWith(root.toRealPath())) {
                        return real;
                    }
                } catch (IOException ignored) {
                    // 无效根忽略
                }
            }
            throw new IllegalArgumentException("script.run.cwd 不在 Agent 白名单根目录（agent.exec.cwd.roots）内");
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalArgumentException("script.run.cwd 非法");
        }
    }

    private String checkCwd(String cwd) {
        try {
            resolveCwd(cwd);
            return null;
        } catch (IllegalArgumentException e) {
            return e.getMessage();
        }
    }

    private Outcome executeWithTimeout(Active act, String type, JsonNode params, int timeoutSec) {
        Future<Outcome> future;
        try {
            future = executor.submit(() -> {
                SCRIPT_TIMEOUT.set(timeoutSec);
                try {
                    return execute(type, params);
                } finally {
                    SCRIPT_TIMEOUT.remove();
                    act.finished.countDown();
                }
            });
        } catch (RejectedExecutionException e) {
            return Outcome.failed("AGENT_BUSY", "命令执行队列不可用");
        }
        act.future = future;
        if (act.cancelRequested) {
            future.cancel(true);
        }
        try {
            return future.get(timeoutSec * 1000L, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            act.cancelRequested = true;
            future.cancel(true);
            awaitFinished(act);
            return Outcome.timeout("EXECUTION_TIMEOUT", "命令执行超时（超过 " + timeoutSec + "s）");
        } catch (CancellationException e) {
            awaitFinished(act);
            if (act.leaseLost) {
                return Outcome.failed("LEASE_LOST", "命令租约已失效（attempt 已被重领或已终态），本地执行已终止");
            }
            return Outcome.failed("CANCELLED", "命令已被管理员取消，本地执行已终止");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            future.cancel(true);
            awaitFinished(act);
            return Outcome.failed("INTERRUPTED", "命令执行被中断");
        } catch (ExecutionException e) {
            Throwable cause = e.getCause() == null ? e : e.getCause();
            return Outcome.failed("AGENT_ERROR", "命令执行失败：" + DbCollector.describe(cause));
        }
    }

    private static void awaitFinished(Active act) {
        try {
            act.finished.await(3000, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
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
            case "script.run":
                return executeScript(params);
            case "process.start":
            case "process.stop":
            case "process.restart":
                return executeProcess(type.substring("process.".length()), params);
            default:
                return Outcome.failed("UNSUPPORTED_COMMAND", "命令类型不在白名单: " + type);
        }
    }

    private Outcome executeScript(JsonNode params) {
        if (HostFacts.isWindows()) {
            // W4.4：Windows 没有 /bin/sh；本版本明确不支持并给出稳定错误码，不改变 Linux 行为。
            return Outcome.failed("SCRIPT_UNSUPPORTED_ON_WINDOWS",
                "Windows Agent 不支持 script.run（仅 Linux /bin/sh）；未执行任何脚本");
        }
        String script = params.path("script").asText("");
        List<String> args = new ArrayList<>();
        JsonNode argsNode = params.get("args");
        if (argsNode != null && argsNode.isArray()) {
            for (JsonNode n : argsNode) {
                args.add(n.asText());
            }
        }
        Path cwd = null;
        if (params.has("cwd") && !params.get("cwd").isNull()) {
            try {
                // R4.2：工作目录用 realPath 直接传给 ProcessBuilder（不经校验时的原路径）；
                // 若校验后到执行前符号链接被替换，这里再次解析并按真实路径判定。
                cwd = resolveCwd(params.get("cwd").asText());
            } catch (IllegalArgumentException e) {
                return Outcome.failed("INVALID_PARAMS", e.getMessage());
            }
        }
        Map<String, String> env = new LinkedHashMap<>();
        JsonNode envNode = params.get("env");
        if (envNode != null && envNode.isObject()) {
            Iterator<Map.Entry<String, JsonNode>> it = envNode.fields();
            while (it.hasNext()) {
                Map.Entry<String, JsonNode> e = it.next();
                env.put(e.getKey(), e.getValue().asText());
            }
        }
        int outputLimit = params.has("outputLimit") ? params.get("outputLimit").asInt(3000) : 3000;
        int timeoutSec = timeoutSecOf(params);
        int timeoutMs = Math.max(100, timeoutSec * 1000 - 250);
        ScriptExecutor.Result r = ScriptExecutor.runScript(script, args, cwd, env, timeoutMs, outputLimit);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("output", r.stdout());
        result.put("stderr", r.stderr());
        // 兼容 W3 的 exitStatus（状态串）；新增数值 exitCode 与截断/超时标识。
        result.put("exitStatus", r.status());
        result.put("exitCode", r.exitCode());
        result.put("timedOut", r.timedOut());
        result.put("stdoutTruncated", r.stdoutTruncated());
        result.put("stderrTruncated", r.stderrTruncated());
        result = boundedResult(result);
        if ("SUCCESS".equals(r.status())) {
            return Outcome.success("SCRIPT_OK", "script completed", result);
        }
        if ("TIMEOUT".equals(r.status())) {
            return Outcome.timeout("SCRIPT_TIMEOUT", "脚本执行超时（超过 " + timeoutSec + "s）", result);
        }
        if ("CANCELLED".equals(r.status())) {
            return Outcome.failed("CANCELLED", "脚本执行已被终止", result);
        }
        String se = r.stderr() == null ? "" : r.stderr();
        String msg = r.exitCode() >= 0 ? "exit=" + r.exitCode() : (r.error() == null ? "script failed" : r.error());
        if (!se.isBlank()) {
            msg = msg + " " + truncate(se.trim(), 300);
        }
        return Outcome.failed("SCRIPT_FAILED", msg, result);
    }

    private String systemctlPath() {
        if (options.systemctlPath != null && !options.systemctlPath.isBlank()) {
            return options.systemctlPath;
        }
        for (String c : new String[] {"/usr/bin/systemctl", "/bin/systemctl", "/usr/sbin/systemctl",
            "/sbin/systemctl"}) {
            if (Files.isExecutable(Paths.get(c))) {
                return c;
            }
        }
        return null;
    }

    private Outcome executeProcess(String action, JsonNode params) {
        String service = params.path("service").asText("");
        String systemctl = systemctlPath();
        if (systemctl == null) {
            return Outcome.failed("SYSTEMCTL_NOT_FOUND", "本机未找到 systemctl，无法执行服务控制");
        }
        int timeoutSec = timeoutSecOf(params);
        int timeoutMs = Math.max(100, timeoutSec * 1000 - 250);
        // argv 数组直传（无 shell）：systemctl <start|stop|restart> <unit>；unit 已通过白名单正则校验。
        List<String> argv = List.of(systemctl, action, service);
        Map<String, String> env = new LinkedHashMap<>();
        env.put("LC_ALL", "C");
        ScriptExecutor.Result r = ScriptExecutor.runArgv(argv, null, env, timeoutMs, 3000);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("service", service);
        result.put("action", action);
        result.put("exitStatus", r.status());
        result.put("exitCode", r.exitCode());
        result.put("output", r.stdout());
        result.put("stderr", r.stderr());
        result.put("timedOut", r.timedOut());
        result.put("stdoutTruncated", r.stdoutTruncated());
        result.put("stderrTruncated", r.stderrTruncated());
        result = boundedResult(result);
        if ("SUCCESS".equals(r.status())) {
            return Outcome.success("PROCESS_OK", "systemctl " + action + " " + service + " completed", result);
        }
        if ("TIMEOUT".equals(r.status())) {
            return Outcome.timeout("PROCESS_TIMEOUT", "systemctl " + action + " 超时（超过 " + timeoutSec + "s）", result);
        }
        if ("CANCELLED".equals(r.status())) {
            return Outcome.failed("CANCELLED", "服务控制命令已被取消", result);
        }
        String se = r.stderr() == null ? "" : r.stderr();
        String msg = "systemctl " + action + " 失败（exit=" + r.exitCode() + "）"
            + (se.isBlank() ? "" : " " + truncate(se.trim(), 300));
        return Outcome.failed("PROCESS_FAILED", msg, result);
    }

    /** 返回参数校验错误文本；null 表示通过（平台/Agent 双重校验，Agent 侧不信任平台已校验）。 */
    static String validateParams(String type, JsonNode params) {
        if (type == null || !AgentProtocol.COMMANDS.contains(type)) {
            return "命令类型不在白名单: " + type;
        }
        if ("script.run".equals(type)) {
            return validateScriptParams(params);
        }
        if (type.startsWith("process.")) {
            if (params == null || !params.isObject()) {
                return type + " params 必须是 JSON 对象";
            }
            Iterator<String> fields = params.fieldNames();
            while (fields.hasNext()) {
                String f = fields.next();
                if (!"service".equals(f)) {
                    return type + " 未知参数: " + f;
                }
            }
            JsonNode svc = params.get("service");
            if (svc == null || !svc.isTextual() || !svc.asText().matches(AgentProtocol.SERVICE_NAME_REGEX)) {
                return type + ".service 非法（需匹配 " + AgentProtocol.SERVICE_NAME_REGEX + "）";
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

    private static String validateScriptParams(JsonNode params) {
        if (params == null || !params.isObject()) {
            return "script.run params 必须是 JSON 对象";
        }
        Iterator<String> fields = params.fieldNames();
        while (fields.hasNext()) {
            String f = fields.next();
            if (!SCRIPT_KEYS.contains(f)) {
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
        if (script.indexOf('\0') >= 0) {
            return "script.run.script 不能包含 NUL 字符";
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
        JsonNode argsNode = params.get("args");
        if (argsNode != null && !argsNode.isNull()) {
            if (!argsNode.isArray()) {
                return "script.run.args 必须是字符串数组";
            }
            if (argsNode.size() > 32) {
                return "script.run.args 最多 32 项";
            }
            int total = 0;
            for (JsonNode n : argsNode) {
                if (!n.isTextual()) {
                    return "script.run.args 每项必须是字符串";
                }
                String a = n.asText();
                if (a.length() > 512) {
                    return "script.run.args 单项不能超过 512 字符";
                }
                if (hasControlChar(a)) {
                    return "script.run.args 不能包含控制字符";
                }
                total += a.length();
            }
            if (total > 2000) {
                return "script.run.args 总长度不能超过 2000 字符";
            }
        }
        JsonNode cwdNode = params.get("cwd");
        if (cwdNode != null && !cwdNode.isNull()) {
            if (!cwdNode.isTextual() || cwdNode.asText().isBlank() || cwdNode.asText().length() > 512) {
                return "script.run.cwd 必须是 1-512 字符的绝对路径";
            }
            String cwd = cwdNode.asText();
            if (!cwd.startsWith("/") || hasControlChar(cwd)) {
                return "script.run.cwd 必须是绝对路径且不含控制字符";
            }
            for (String seg : cwd.split("/", -1)) {
                if ("..".equals(seg)) {
                    return "script.run.cwd 不允许路径穿越（..）";
                }
            }
        }
        JsonNode envNode = params.get("env");
        if (envNode != null && !envNode.isNull()) {
            if (!envNode.isObject()) {
                return "script.run.env 必须是 JSON 对象";
            }
            if (envNode.size() > 8) {
                return "script.run.env 最多 8 项";
            }
            Iterator<Map.Entry<String, JsonNode>> it = envNode.fields();
            while (it.hasNext()) {
                Map.Entry<String, JsonNode> e = it.next();
                if (!SCRIPT_ENV_KEYS.contains(e.getKey())) {
                    return "script.run.env 仅允许白名单键: LANG, LC_ALL, TZ";
                }
                JsonNode v = e.getValue();
                if (!v.isTextual() || v.asText().length() > 64
                    || !v.asText().matches("[A-Za-z0-9_./:+-]*")) {
                    return "script.run.env." + e.getKey() + " 非法（仅允许字母数字 _ . / : + - 且 <= 64 字符）";
                }
            }
        }
        JsonNode ol = params.get("outputLimit");
        if (ol != null && !ol.isNull()) {
            if (!ol.isNumber() || ol.doubleValue() != Math.rint(ol.doubleValue())) {
                return "script.run.outputLimit 必须是整数";
            }
            double v = ol.doubleValue();
            if (v < 256 || v > 3000) {
                return "script.run.outputLimit 范围 256-3000";
            }
        }
        return null;
    }

    private static boolean hasControlChar(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < 0x20 || c == 0x7f) {
                return true;
            }
        }
        return false;
    }

    private static final ThreadLocal<Integer> SCRIPT_TIMEOUT = new ThreadLocal<>();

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

    // ------------------------------------------------------------------ W4.2 watchdog: lease + cancel + result delivery

    private void watchdogTick() {
        if (closed || unsupported) {
            return;
        }
        Active act = active;
        if (act == null) {
            return;
        }
        try {
            long now = System.currentTimeMillis();
            if (now >= act.nextCancelPollAt) {
                act.nextCancelPollAt = now + Math.max(50L, act.cancelPollMs);
                pollCancelledForActive(act);
            }
            now = System.currentTimeMillis();
            if (now >= act.nextLeaseAt) {
                act.nextLeaseAt = now + Math.max(100L, act.leaseIntervalMs);
                renewLease(act);
            }
        } catch (Exception e) {
            Log.warn("Command watchdog error: " + e.getMessage());
        }
    }

    private void renewLease(Active act) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("attempt", act.attempt);
        PlatformClient.Resp r;
        try {
            r = client.commandLease(agentId.get(), agentKey.get(), act.commandId, body);
        } catch (Exception e) {
            return; // 网络不可达：下一次 tick 再试（租约足够长，通常仍有效）
        }
        if (r.ok()) {
            return;
        }
        int st = r.status();
        if (st == 404 || st == 405) {
            act.leaseLost = false;
            // 旧服务端没有续租端点：不阻断执行（退化为旧租约语义）。用 leaseRenewIntervalMs 置无穷避免刷请求。
            act.nextLeaseAt = Long.MAX_VALUE;
            return;
        }
        if (st == 409) {
            String code = r.body().path("code").asText("");
            Log.warn("Lease renewal conflict: commandId=" + act.commandId + " attempt=" + act.attempt
                + " code=" + code + " -> abort local execution");
            act.leaseLost = true;
            requestCancel(act);
            return;
        }
        Log.warn("Lease renewal failed: commandId=" + act.commandId + " HTTP=" + st
            + " code=" + r.body().path("code").asText("?"));
    }

    private void pollCancelledForActive(Active act) {
        PlatformClient.Resp r;
        try {
            r = client.cancelledCommands(agentId.get(), agentKey.get());
        } catch (Exception e) {
            return;
        }
        if (!r.ok()) {
            if (r.status() == 404 || r.status() == 405) {
                act.nextCancelPollAt = Long.MAX_VALUE; // 旧服务端无取消下发端点
            }
            return;
        }
        JsonNode arr = r.body().path("cancelled");
        if (!arr.isArray()) {
            return;
        }
        for (JsonNode n : arr) {
            String cid = n.path("commandId").asText("");
            int att = n.path("attempt").asInt(-1);
            if (cid.isEmpty() || att < 1) {
                continue;
            }
            if (act.commandId.equals(cid) && act.attempt == att) {
                Log.info("Cancel notice received for running command: commandId=" + cid + " attempt=" + att);
                requestCancel(act);
            } else {
                handleCancellationNotice(cid, att);
            }
        }
    }

    private void handleCancelledNotices(JsonNode arr) {
        if (arr == null || !arr.isArray()) {
            return;
        }
        for (JsonNode n : arr) {
            String cid = n.path("commandId").asText("");
            int att = n.path("attempt").asInt(-1);
            if (cid.isEmpty() || att < 1) {
                continue;
            }
            Active act = active;
            if (act != null && act.commandId.equals(cid) && act.attempt == att) {
                requestCancel(act);
            } else {
                handleCancellationNotice(cid, att);
            }
        }
    }

    /** 收到非本进程正在执行的取消通知：若本地有该 attempt 的终态回执就补发，否则回一条终态回执作为确认（服务端 200 duplicate）。 */
    private void handleCancellationNotice(String commandId, int attempt) {
        if (closed) {
            return;
        }
        CommandLedger.Entry e = ledger.get(commandId, attempt);
        if (e != null && CommandLedger.DONE.equals(e.state) && e.resultBody != null) {
            deliverBody(commandId, attempt, e.resultBody);
            return;
        }
        ackCancellation(commandId, attempt);
    }

    private void ackCancellation(String commandId, int attempt) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("status", "FAILED");
        body.put("resultCode", "CANCELLED");
        body.put("message", "命令已在服务端取消（本地无运行中任务）");
        body.put("result", null);
        body.put("attempt", attempt);
        try {
            PlatformClient.Resp r = client.commandResult(agentId.get(), agentKey.get(), commandId, body);
            if (!r.ok() && r.status() != 409) {
                Log.warn("Cancel ack failed: commandId=" + commandId + " HTTP=" + r.status());
            }
        } catch (Exception e) {
            Log.warn("Cancel ack failed (platform unreachable): commandId=" + commandId + " :: " + e.getMessage());
        }
    }

    private static void requestCancel(Active act) {
        act.cancelRequested = true;
        Future<Outcome> f = act.future;
        if (f != null) {
            f.cancel(true);
        }
    }

    // ------------------------------------------------------------------ result delivery (persistent retry)

    private void capPending() {
        while (ledger.pending().size() > Math.max(1, options.maxPendingResults)) {
            CommandLedger.Entry oldest = ledger.pending().get(0);
            Log.warn("Pending command results exceeded " + options.maxPendingResults + "; dropping commandId="
                + oldest.commandId + " attempt=" + oldest.attempt);
            ledger.markDelivered(oldest.commandId, oldest.attempt);
        }
    }

    private void deliverBody(String commandId, int attempt, Map<String, Object> body) {
        if (closed) {
            return;
        }
        try {
            PlatformClient.Resp r = client.commandResult(agentId.get(), agentKey.get(), commandId, body);
            if (r.ok()) {
                Log.info("Command result accepted: commandId=" + commandId + " status=" + body.get("status")
                    + " duplicate=" + r.body().path("duplicate").asBoolean(false));
                ledger.markDelivered(commandId, attempt);
                return;
            }
            String code = r.body().path("code").asText("?");
            if (retryableStatus(r.status())) {
                Log.warn("Command result failed (will retry): commandId=" + commandId + " HTTP=" + r.status()
                    + " code=" + code);
            } else {
                Log.warn("Command result rejected (dropped): commandId=" + commandId + " HTTP=" + r.status()
                    + " code=" + code + " message=" + r.body().path("message").asText(""));
                ledger.markDelivered(commandId, attempt);
            }
        } catch (Exception e) {
            Log.warn("Command result failed (platform unreachable, will retry): commandId=" + commandId
                + " :: " + e.getMessage());
        }
    }

    private static boolean retryableStatus(int status) {
        return status >= 500 || status == 408 || status == 429;
    }

    private void retryPendingResults() {
        List<CommandLedger.Entry> snapshot = ledger.pending();
        for (CommandLedger.Entry e : snapshot) {
            if (closed) {
                return;
            }
            if (e.resultBody != null) {
                deliverBody(e.commandId, e.attempt, e.resultBody);
            }
        }
    }

    // ------------------------------------------------------------------ result bounding / utils

    /** 结果对象必须可被服务端接受：序列化后 <= 3500 字符且始终是合法 JSON（不再截断 JSON 字符串）。 */
    @SuppressWarnings("unchecked")
    private Map<String, Object> boundedResult(Map<String, Object> result) {
        try {
            String json = mapper.writeValueAsString(result);
            if (json.length() <= MAX_RESULT_JSON_CHARS) {
                return result;
            }
            Map<String, Object> m = new LinkedHashMap<>(result);
            for (int i = 0; i < 64; i++) {
                json = mapper.writeValueAsString(m);
                if (json.length() <= MAX_RESULT_JSON_CHARS) {
                    return m;
                }
                String out = m.get("output") instanceof String s ? s : "";
                String err = m.get("stderr") instanceof String s ? s : "";
                if (out.isEmpty() && err.isEmpty()) {
                    break;
                }
                boolean trimOut = out.length() >= err.length() && !out.isEmpty();
                String current = trimOut ? out : err;
                int cut = Math.max(1, Math.max(json.length() - MAX_RESULT_JSON_CHARS + 32, current.length() / 4));
                String next = truncate(current, Math.max(0, current.length() - cut));
                if (trimOut) {
                    m.put("output", next);
                    m.put("stdoutTruncated", true);
                } else {
                    m.put("stderr", next);
                    m.put("stderrTruncated", true);
                }
            }
            if (mapper.writeValueAsString(m).length() <= MAX_RESULT_JSON_CHARS) {
                return m;
            }
        } catch (Exception ignored) {
            // fall through
        }
        Map<String, Object> fallback = new LinkedHashMap<>();
        fallback.put("truncated", true);
        try {
            fallback.put("originalChars", mapper.writeValueAsString(result).length());
        } catch (Exception e) {
            fallback.put("originalChars", -1);
        }
        fallback.put("message", "result exceeded transport limit; truncated");
        return fallback;
    }

    /** 将结果对象转换成 JSON 字符串；仅用于长度保护，失败时退化为简短错误对象（合法 JSON）。 */
    String resultJson(Object result) {
        try {
            if (result instanceof Map<?, ?> map) {
                return mapper.writeValueAsString(boundedResult((Map<String, Object>) map));
            }
            String json = mapper.writeValueAsString(result);
            if (json != null && json.length() > MAX_RESULT_JSON_CHARS) {
                return mapper.writeValueAsString(boundedResult(Map.of("preview", json)));
            }
            return json;
        } catch (Exception e) {
            return "{\"error\":\"result serialization failed\"}";
        }
    }

    private static String isoNow() {
        return OffsetDateTime.now().format(DateTimeFormatter.ISO_OFFSET_DATE_TIME);
    }

    private static int clamp(int v, int min, int max) {
        return Math.max(min, Math.min(max, v));
    }

    /** 码点安全截断（不切断代理对）。 */
    private static String truncate(String s, int max) {
        if (s == null) {
            return null;
        }
        if (max <= 0) {
            return "";
        }
        if (s.length() <= max) {
            return s;
        }
        int cps = s.codePointCount(0, s.length());
        if (cps <= max) {
            return s;
        }
        return s.substring(0, s.offsetByCodePoints(0, max));
    }

    @Override
    public void close() {
        closed = true;
        Active act = active;
        if (act != null) {
            act.cancelRequested = true;
            Future<Outcome> f = act.future;
            if (f != null) {
                f.cancel(true);
            }
        }
        watchdog.shutdownNow();
        executor.shutdownNow();
        try {
            executor.awaitTermination(500, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
