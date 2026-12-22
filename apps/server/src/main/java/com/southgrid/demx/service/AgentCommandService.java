package com.southgrid.demx.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.southgrid.demx.common.ApiException;
import com.southgrid.demx.common.TimeService;
import com.southgrid.demx.config.CryptoService;
import com.southgrid.demx.model.AgentCommandModels.AgentCommandRow;
import com.southgrid.demx.model.AgentCommandModels.CommandClaimRequest;
import com.southgrid.demx.model.AgentCommandModels.CommandCreateRequest;
import com.southgrid.demx.model.AgentCommandModels.CommandLeaseRequest;
import com.southgrid.demx.model.AgentCommandModels.CommandResultRequest;
import com.southgrid.demx.model.Models.AgentNode;
import com.southgrid.demx.model.Models.Host;
import com.southgrid.demx.store.AgentCommandStore;
import com.southgrid.demx.store.AgentStore;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

/**
 * W1.6 最小远程命令通道（协议 v1.2）：白名单命令、状态机、原子 claim/租约重领、幂等 result、
 * 后台过期/超时扫描，以及权限/对象范围校验与审计。
 *
 * <p>状态机：PENDING → CLAIMED → RUNNING → SUCCEEDED/FAILED/TIMEOUT；任意非终态可被管理员
 * CANCELLED；expiresAt 到期置 EXPIRED；租约到期可重领（attempts 上限 3），重领耗尽或服务端判定
 * 执行超时置 TIMEOUT。所有迁移通过 {@link AgentCommandStore} 的条件 UPDATE（affected rows）完成，
 * 并发 claim/重复 result/取消与终态竞争只有一个赢家，终态不被覆盖。
 *
 * <p>权限：管理端 list/get 用 command.view，create/cancel 用 command.execute，并叠加主机范围
 * （PermissionService.require(permission,"HOST",hostId) / visibleHostIds）；Agent 端无浏览器会话，
 * 只按 X-Agent-Id/Key 鉴权后的 AgentNode 归属校验（命令只属于本 Agent）。
 */
@Service
public class AgentCommandService {
    private static final Logger log = LoggerFactory.getLogger(AgentCommandService.class);

    public static final String PENDING = "PENDING";
    public static final String CLAIMED = "CLAIMED";
    public static final String RUNNING = "RUNNING";
    public static final String SUCCEEDED = "SUCCEEDED";
    public static final String FAILED = "FAILED";
    public static final String TIMEOUT = "TIMEOUT";
    public static final String CANCELLED = "CANCELLED";
    public static final String EXPIRED = "EXPIRED";
    public static final Set<String> ALL_STATUSES = Set.of(PENDING, CLAIMED, RUNNING, SUCCEEDED, FAILED, TIMEOUT,
        CANCELLED, EXPIRED);
    public static final Set<String> TERMINAL_STATUSES = Set.of(SUCCEEDED, FAILED, TIMEOUT, CANCELLED, EXPIRED);
    public static final Set<String> RESULT_STATUSES = Set.of(SUCCEEDED, FAILED, TIMEOUT);

    /**
     * 命令白名单（平台/Agent 双重校验）。W1 仅 agent.ping/sync_config/collect.now；
     * W3 按计划新增受控 script.run：必须系统配置 agent_script_enabled=1、Agent 声明 script.v1、
     * 参数 script+sha256 校验、超时 ≤ 120s、输出由 Agent 截断；仍不开放任意 shell 会话/文件写/进程控制。
     */
    public static final Set<String> COMMAND_TYPES = Set.of("agent.ping", "agent.sync_config", "collect.now",
        "script.run", "process.start", "process.stop", "process.restart");
    /** W4.2 受管服务控制命令（systemd unit 名白名单；平台开关 agent_process_enabled 默认 0）。 */
    public static final Set<String> PROCESS_TYPES = Set.of("process.start", "process.stop", "process.restart");
    public static final String SCRIPT_RUN = "script.run";
    public static final String CAPABILITY_SCRIPT = "script.v1";
    /** W4.2：script.run 增强参数（args/cwd/env/outputLimit）要求的能力。 */
    public static final String CAPABILITY_EXEC_V2 = "exec.v2";
    /** W4.2：process.start/stop/restart 要求的能力。 */
    public static final String CAPABILITY_PROCESS = "proc.v1";
    public static final String PROCESS_ENABLED_CONFIG = "agent_process_enabled";
    public static final String PROCESS_SERVICES_CONFIG = "agent_process_services";
    /** systemd unit 名白名单正则：首字符必须字母/数字（杜绝 - 选项注入），不允许 / 空白/元字符。 */
    public static final String SERVICE_NAME_REGEX = "[A-Za-z0-9][A-Za-z0-9_.@-]{0,79}";
    public static final int MAX_PROCESS_TIMEOUT_SEC = 60;
    public static final int MAX_PROCESS_PARAMS_JSON_CHARS = 1000;
    public static final Set<String> SCRIPT_PARAM_KEYS = Set.of("script", "sha256", "interpreter", "label",
        "args", "cwd", "env", "outputLimit");
    public static final int MAX_SCRIPT_ARGS = 32;
    public static final int MAX_SCRIPT_ARG_CHARS = 512;
    public static final int MAX_SCRIPT_ARGS_TOTAL_CHARS = 2000;
    public static final int MAX_SCRIPT_CWD_CHARS = 512;
    public static final Set<String> SCRIPT_ENV_KEYS = Set.of("LANG", "LC_ALL", "TZ");
    public static final int MAX_SCRIPT_ENV_KEYS = 8;
    public static final int MAX_SCRIPT_ENV_VALUE_CHARS = 64;
    public static final int MIN_SCRIPT_OUTPUT_LIMIT = 256;
    public static final int MAX_SCRIPT_OUTPUT_LIMIT = 3000;
    public static final int MAX_SCRIPT_CHARS = 4000;
    public static final int MAX_SCRIPT_PARAMS_JSON_CHARS = 10000;
    public static final int MAX_SCRIPT_TIMEOUT_SEC = 120;
    public static final Set<String> COLLECT_TARGETS = Set.of("ALL", "HOST");
    public static final String CAPABILITY_COMMANDS = "commands.v1";
    public static final String BEARER_CAPABILITY_PREFIX = CAPABILITY_COMMANDS;

    public static final int DEFAULT_TIMEOUT_SEC = 30;
    public static final int MAX_TIMEOUT_SEC = 300;
    public static final int DEFAULT_EXPIRES_IN_SEC = 300;
    public static final int MIN_EXPIRES_IN_SEC = 10;
    public static final int MAX_EXPIRES_IN_SEC = 86400;
    public static final int MAX_ATTEMPTS = 3;
    /** 租约 = 执行超时 + 宽限；给 Agent 预留回传结果的时间，避免正常执行中被重领。 */
    public static final int LEASE_GRACE_SEC = 15;
    public static final int MAX_PARAMS_JSON_CHARS = 1000;
    public static final int MAX_RESULT_JSON_CHARS = 4000;
    public static final int MAX_PAGE_SIZE = 100;
    public static final int DEFAULT_PAGE_SIZE = 20;
    public static final int MAX_ACTIVE_PER_SWEEP = 200;
    /** W4.2：每次 claim/取消查询最多下发的取消通知条数（避免无界响应）。 */
    public static final int MAX_CANCEL_NOTICES = 20;

    /** 审计动作名（供 lead 集成审计查询/断言）。 */
    public static final class Actions {
        private Actions() {
        }

        public static final String CREATE = "command.create";
        public static final String CLAIM = "command.claim";
        public static final String RESULT = "command.result";
        public static final String CANCEL = "command.cancel";
        public static final String TIMEOUT = "command.timeout";
        public static final String EXPIRE = "command.expire";
    }

    private final AgentCommandStore store;
    private final AgentStore agents;
    private final TimeService times;
    private final PermissionService permissions;
    private final AuditService auditService;
    private final ObjectMapper json;
    private SystemConfigProxy systemConfig;

    public AgentCommandService(AgentCommandStore store, AgentStore agents, TimeService times,
                               PermissionService permissions, AuditService auditService, ObjectMapper json) {
        this.store = store;
        this.agents = agents;
        this.times = times;
        this.permissions = permissions;
        this.auditService = auditService;
        this.json = json;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setSystemConfig(SystemConfigProxy systemConfig) {
        this.systemConfig = systemConfig;
    }

    private boolean scriptEnabled() {
        return systemConfig != null && systemConfig.getInt("agent_script_enabled", 0) == 1;
    }

    private boolean processEnabled() {
        return systemConfig != null && systemConfig.getInt(PROCESS_ENABLED_CONFIG, 0) == 1;
    }

    /** 平台侧服务白名单（agent_process_services 逗号分隔）；非法条目忽略（fail closed）。 */
    private Set<String> allowedServices() {
        if (systemConfig == null) {
            return Set.of();
        }
        String raw = systemConfig.getString(PROCESS_SERVICES_CONFIG, "");
        if (raw == null || raw.isBlank()) {
            return Set.of();
        }
        Set<String> out = new java.util.LinkedHashSet<>();
        for (String part : raw.split(",")) {
            String s = part.trim();
            if (!s.isEmpty() && s.matches(SERVICE_NAME_REGEX)) {
                out.add(s);
            }
        }
        return out;
    }

    public static boolean isProcessType(String type) {
        return type != null && PROCESS_TYPES.contains(type);
    }

    /** script.run 是否使用 W4.2 增强参数（要求 exec.v2 能力）。 */
    public static boolean hasEnhancedScriptParams(Map<String, Object> params) {
        return params != null && (params.containsKey("args") || params.containsKey("cwd")
            || params.containsKey("env") || params.containsKey("outputLimit"));
    }

    public static boolean supportsCapability(AgentNode agent, String capability) {
        if (agent == null || agent.capabilities() == null || capability == null) {
            return false;
        }
        for (String part : agent.capabilities().split(",")) {
            if (capability.equals(part.trim())) {
                return true;
            }
        }
        return false;
    }

    // ------------------------------------------------------------------ capabilities

    /** 是否声明 commands.v1 能力（旧 v1.1 Agent 没有该能力：不进入命令路径，由管理端显示待升级）。 */
    public static boolean supportsCommands(AgentNode agent) {
        if (agent == null || agent.capabilities() == null) {
            return false;
        }
        for (String part : agent.capabilities().split(",")) {
            if (CAPABILITY_COMMANDS.equals(part.trim())) {
                return true;
            }
        }
        return false;
    }

    public static boolean supportsCommands(String capabilitiesCsv) {
        if (capabilitiesCsv == null) {
            return false;
        }
        for (String part : capabilitiesCsv.split(",")) {
            if (CAPABILITY_COMMANDS.equals(part.trim())) {
                return true;
            }
        }
        return false;
    }

    // ------------------------------------------------------------------ management API

    public Map<String, Object> create(long hostId, CommandCreateRequest req) {
        return create(hostId, req, times.now());
    }

    /** 创建命令（POST /api/hosts/{hostId}/commands）；201 由控制器设置。 */
    public Map<String, Object> create(long hostId, CommandCreateRequest req, LocalDateTime now) {
        permissions.require("command.execute", "HOST", hostId);
        Host host = agents.findHostById(hostId);
        if (host == null) {
            throw ApiException.notFound("主机不存在");
        }
        AgentNode agent = agents.findAgentByHostId(hostId);
        if (agent == null) {
            audit(false, Actions.CREATE, "HOST", hostId, detail("reason", "AGENT_NOT_FOUND", "hostId", hostId));
            throw ApiException.notFound("主机没有关联的 Agent");
        }
        String type;
        String paramsJson;
        int timeoutSec;
        int expiresInSec;
        String idempotencyKey;
        try {
            if (req == null) {
                throw ApiException.badRequest("请求体不能为空");
            }
            type = trimToNull(req.type());
            if (type == null) {
                throw ApiException.badRequest("type 必填");
            }
            if (!COMMAND_TYPES.contains(type)) {
                throw ApiException.badRequest("命令类型不在白名单: " + type);
            }
            Map<String, Object> params = req.params() == null ? Map.of() : req.params();
            if (SCRIPT_RUN.equals(type)) {
                if (!scriptEnabled()) {
                    throw ApiException.badRequest("SCRIPT_DISABLED", "脚本命令未开启（需管理员先置 agent_script_enabled=1）");
                }
                if (!supportsCapability(agent, CAPABILITY_SCRIPT)) {
                    throw ApiException.conflict("AGENT_UPGRADE_REQUIRED", "该 Agent 未声明 script.v1 能力，请升级");
                }
                if (hasEnhancedScriptParams(params) && !supportsCapability(agent, CAPABILITY_EXEC_V2)) {
                    throw ApiException.conflict("AGENT_UPGRADE_REQUIRED",
                        "该 Agent 未声明 exec.v2 能力，不能使用 script.run 增强参数（args/cwd/env/outputLimit）");
                }
            } else if (PROCESS_TYPES.contains(type)) {
                if (!processEnabled()) {
                    throw ApiException.badRequest("PROCESS_DISABLED",
                        "进程/服务控制命令未开启（需管理员先置 agent_process_enabled=1）");
                }
                if (!supportsCapability(agent, CAPABILITY_PROCESS)) {
                    throw ApiException.conflict("AGENT_UPGRADE_REQUIRED", "该 Agent 未声明 proc.v1 能力，请升级");
                }
            }
            validateParams(type, params);
            if (PROCESS_TYPES.contains(type) && !allowedServices().contains(String.valueOf(params.get("service")))) {
                throw ApiException.badRequest("SERVICE_NOT_ALLOWED",
                    "服务不在平台白名单 agent_process_services 中: " + params.get("service"));
            }
            try {
                paramsJson = json.writeValueAsString(params);
            } catch (Exception e) {
                throw ApiException.badRequest("params 不是合法 JSON 对象");
            }
            if (paramsJson == null) {
                paramsJson = "{}";
            }
            int paramsLimit = SCRIPT_RUN.equals(type) ? MAX_SCRIPT_PARAMS_JSON_CHARS
                : (PROCESS_TYPES.contains(type) ? MAX_PROCESS_PARAMS_JSON_CHARS : MAX_PARAMS_JSON_CHARS);
            if (paramsJson.length() > paramsLimit) {
                throw ApiException.badRequest("params 过大（JSON 序列化后需 <= " + paramsLimit + " 字符）");
            }
            timeoutSec = req.timeoutSec() == null ? DEFAULT_TIMEOUT_SEC : req.timeoutSec();
            int maxTimeout = SCRIPT_RUN.equals(type) ? MAX_SCRIPT_TIMEOUT_SEC
                : (PROCESS_TYPES.contains(type) ? MAX_PROCESS_TIMEOUT_SEC : MAX_TIMEOUT_SEC);
            if (timeoutSec < 1 || timeoutSec > maxTimeout) {
                throw ApiException.badRequest("timeoutSec 范围 1-" + maxTimeout);
            }
            expiresInSec = req.expiresInSec() == null ? DEFAULT_EXPIRES_IN_SEC : req.expiresInSec();
            if (expiresInSec < MIN_EXPIRES_IN_SEC || expiresInSec > MAX_EXPIRES_IN_SEC) {
                throw ApiException.badRequest("expiresInSec 范围 " + MIN_EXPIRES_IN_SEC + "-" + MAX_EXPIRES_IN_SEC);
            }
            if (expiresInSec < timeoutSec) {
                throw ApiException.badRequest("expiresInSec 必须 >= timeoutSec");
            }
            idempotencyKey = trimToNull(req.idempotencyKey());
            if (idempotencyKey != null) {
                if (idempotencyKey.length() > 128 || !idempotencyKey.matches("[A-Za-z0-9_.:-]+")) {
                    throw ApiException.badRequest("idempotencyKey 仅允许字母、数字、_ . : -，长度 1-128");
                }
                // 审批整改：auto: 前缀是服务端为“未提供幂等键”的命令生成的占位键，客户端不得占用。
                if (idempotencyKey.startsWith("auto:")) {
                    throw ApiException.badRequest("IDEMPOTENCY_KEY_RESERVED", "idempotencyKey 不能以保留前缀 auto: 开头");
                }
            }
        } catch (ApiException e) {
            audit(false, Actions.CREATE, "HOST", hostId, detail("reason", e.code(), "message", e.getMessage(),
                "agentId", agent.agentId()));
            throw e;
        }
        if (!supportsCommands(agent)) {
            audit(false, Actions.CREATE, "HOST", hostId, detail("reason", "AGENT_UPGRADE_REQUIRED",
                "message", "Agent 协议版本不支持远程命令", "agentId", agent.agentId(),
                "agentVersion", agent.version(), "capabilities", agent.capabilities()));
            throw ApiException.conflict("AGENT_UPGRADE_REQUIRED",
                "Agent 协议版本不支持远程命令，请升级至 v1.2（缺少 capabilities: commands.v1）");
        }
        if (idempotencyKey != null) {
            AgentCommandRow existing = store.findByIdempotencyKey(agent.agentId(), idempotencyKey);
            if (existing != null) {
                if (!existing.type().equals(type)) {
                    throw ApiException.conflict("IDEMPOTENCY_KEY_REUSED",
                        "idempotencyKey 已被该 Agent 的另一条命令使用: " + existing.commandId());
                }
                return commandView(existing);
            }
        }
        long id = store.nextId();
        String commandId = UUID.randomUUID().toString();
        if (idempotencyKey == null) {
            // DM8 唯一索引把多个 NULL 视为相等：(AGENT_ID, IDEMPOTENCY_KEY) 上多次插入无幂等键的命令
            // 会触发 UX_AGENT_COMMAND_IDEMPOTENCY。未提供幂等键时用命令自身的唯一 auto 键占位，
            // 语义仍是“每次创建都是一条新命令”。
            idempotencyKey = "auto:" + commandId;
        }
        long actorId = permissions.currentUserId();
        AgentCommandRow row = new AgentCommandRow(id, commandId, agent.agentId(), hostId, type, paramsJson, PENDING,
            idempotencyKey, actorId >= 0 ? actorId : null, now, now.plusSeconds(expiresInSec), null, null, null, null,
            timeoutSec, 0, null, null, null, 0, null);
        try {
            store.insert(row);
        } catch (DuplicateKeyException e) {
            // 并发相同 idempotencyKey：唯一索引保证只有一个插入成功，失败方读取赢家返回（幂等）。
            if (idempotencyKey != null && !idempotencyKey.startsWith("auto:")) {
                AgentCommandRow existing = store.findByIdempotencyKey(agent.agentId(), idempotencyKey);
                if (existing != null) {
                    if (!existing.type().equals(type)) {
                        throw ApiException.conflict("IDEMPOTENCY_KEY_REUSED",
                            "idempotencyKey 已被该 Agent 的另一条命令使用: " + existing.commandId());
                    }
                    return commandView(existing);
                }
            }
            throw e;
        }
        AgentCommandRow saved = store.findById(id);
        audit(true, Actions.CREATE, "HOST", hostId, detail("commandId", commandId, "type", type,
            "agentId", agent.agentId(), "timeoutSec", timeoutSec, "expiresAt", times.iso(row.expiresAt()),
            "createdBy", row.createdBy(), "hostId", hostId));
        return commandView(saved == null ? row : saved);
    }

    private static void validateParams(String type, Map<String, Object> params) {
        if (SCRIPT_RUN.equals(type)) {
            validateScriptParams(params);
            return;
        }
        if (PROCESS_TYPES.contains(type)) {
            for (String key : params.keySet()) {
                if (!"service".equals(key)) {
                    throw ApiException.badRequest(type + " 仅支持参数 service");
                }
            }
            Object svc = params.get("service");
            if (!(svc instanceof String name) || !name.matches(SERVICE_NAME_REGEX)) {
                throw ApiException.badRequest(type + ".service 必须匹配 " + SERVICE_NAME_REGEX
                    + "（1-80 位，首字符须字母或数字）");
            }
            return;
        }
        if ("collect.now".equals(type)) {
            for (String key : params.keySet()) {
                if (!"target".equals(key)) {
                    throw ApiException.badRequest("collect.now 仅支持参数 target（ALL/HOST）");
                }
            }
            if (params.containsKey("target")) {
                Object target = params.get("target");
                if (!(target instanceof String) || !COLLECT_TARGETS.contains(target)) {
                    throw ApiException.badRequest("collect.now.target 只能是 ALL 或 HOST");
                }
            }
            return;
        }
        if (!params.isEmpty()) {
            throw ApiException.badRequest("命令 " + type + " 不接受参数");
        }
    }

    /** W4.2 script.run 参数校验：旧参数保持兼容；args 按 argv 传递（不拼 shell 字符串），cwd/env/outputLimit 受限。 */
    private static void validateScriptParams(Map<String, Object> params) {
        for (String key : params.keySet()) {
            if (!SCRIPT_PARAM_KEYS.contains(key)) {
                throw ApiException.badRequest("script.run 未知参数: " + key
                    + "（支持 script/sha256/interpreter/label/args/cwd/env/outputLimit）");
            }
        }
        Object scriptObj = params.get("script");
        if (!(scriptObj instanceof String script) || script.isBlank()) {
            throw ApiException.badRequest("script.run.script 必填且为字符串");
        }
        if (script.length() > MAX_SCRIPT_CHARS) {
            throw ApiException.badRequest("script 长度不能超过 " + MAX_SCRIPT_CHARS + " 字符");
        }
        if (script.indexOf('\0') >= 0) {
            throw ApiException.badRequest("script 不能包含 NUL 字符");
        }
        Object hashObj = params.get("sha256");
        if (!(hashObj instanceof String hash) || !hash.matches("[0-9a-fA-F]{64}")) {
            throw ApiException.badRequest("script.run.sha256 必须是 64 位十六进制");
        }
        if (!CryptoService.constantTimeEquals(hash.toLowerCase(Locale.ROOT),
            com.southgrid.demx.config.CryptoService.sha256Hex(script))) {
            throw ApiException.badRequest("script.run.sha256 与 script 内容不一致");
        }
        Object interp = params.get("interpreter");
        if (interp != null && (!(interp instanceof String s) || !"sh".equals(s))) {
            throw ApiException.badRequest("script.run.interpreter 仅支持 sh");
        }
        Object label = params.get("label");
        if (label != null && (!(label instanceof String s) || s.length() > 80)) {
            throw ApiException.badRequest("script.run.label 必须为字符串且 <= 80 字符");
        }
        if (params.containsKey("args")) {
            Object argsObj = params.get("args");
            if (!(argsObj instanceof List<?> args)) {
                throw ApiException.badRequest("script.run.args 必须是字符串数组");
            }
            if (args.size() > MAX_SCRIPT_ARGS) {
                throw ApiException.badRequest("script.run.args 最多 " + MAX_SCRIPT_ARGS + " 项");
            }
            int total = 0;
            for (Object o : args) {
                if (!(o instanceof String arg)) {
                    throw ApiException.badRequest("script.run.args 每项必须是字符串");
                }
                if (arg.length() > MAX_SCRIPT_ARG_CHARS) {
                    throw ApiException.badRequest("script.run.args 单项不能超过 " + MAX_SCRIPT_ARG_CHARS + " 字符");
                }
                if (hasControlChar(arg)) {
                    throw ApiException.badRequest("script.run.args 不能包含控制字符");
                }
                total += arg.length();
            }
            if (total > MAX_SCRIPT_ARGS_TOTAL_CHARS) {
                throw ApiException.badRequest("script.run.args 总长度不能超过 " + MAX_SCRIPT_ARGS_TOTAL_CHARS + " 字符");
            }
        }
        if (params.containsKey("cwd")) {
            Object cwdObj = params.get("cwd");
            if (!(cwdObj instanceof String cwd) || cwd.isBlank() || cwd.length() > MAX_SCRIPT_CWD_CHARS) {
                throw ApiException.badRequest("script.run.cwd 必须是 1-" + MAX_SCRIPT_CWD_CHARS + " 字符的绝对路径");
            }
            if (!cwd.startsWith("/") || hasControlChar(cwd)) {
                throw ApiException.badRequest("script.run.cwd 必须是绝对路径且不含控制字符");
            }
            for (String seg : cwd.split("/", -1)) {
                if ("..".equals(seg)) {
                    throw ApiException.badRequest("script.run.cwd 不允许路径穿越（..）");
                }
            }
        }
        if (params.containsKey("env")) {
            Object envObj = params.get("env");
            if (!(envObj instanceof Map<?, ?> env)) {
                throw ApiException.badRequest("script.run.env 必须是 JSON 对象");
            }
            if (env.size() > MAX_SCRIPT_ENV_KEYS) {
                throw ApiException.badRequest("script.run.env 最多 " + MAX_SCRIPT_ENV_KEYS + " 项");
            }
            for (Map.Entry<?, ?> e : env.entrySet()) {
                if (!(e.getKey() instanceof String k) || !SCRIPT_ENV_KEYS.contains(k)) {
                    throw ApiException.badRequest("script.run.env 仅允许白名单键: " + String.join(", ", SCRIPT_ENV_KEYS));
                }
                if (!(e.getValue() instanceof String v) || v.length() > MAX_SCRIPT_ENV_VALUE_CHARS
                    || !v.matches("[A-Za-z0-9_./:+-]*")) {
                    throw ApiException.badRequest("script.run.env." + k + " 值仅允许字母数字 _ . / : + - 且 <= "
                        + MAX_SCRIPT_ENV_VALUE_CHARS + " 字符");
                }
            }
        }
        if (params.containsKey("outputLimit")) {
            Object ol = params.get("outputLimit");
            if (!(ol instanceof Number n) || n.doubleValue() != Math.rint(n.doubleValue())) {
                throw ApiException.badRequest("script.run.outputLimit 必须是整数");
            }
            long v = n.longValue();
            if (v < MIN_SCRIPT_OUTPUT_LIMIT || v > MAX_SCRIPT_OUTPUT_LIMIT) {
                throw ApiException.badRequest("script.run.outputLimit 范围 " + MIN_SCRIPT_OUTPUT_LIMIT + "-"
                    + MAX_SCRIPT_OUTPUT_LIMIT);
            }
        }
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

    /** 管理端列表：GET /api/commands?hostId=&status=&type=&page=&size= → {items,total,page,size}（page 1-based）。 */
    public Map<String, Object> list(Long hostId, String status, String type, Integer page, Integer size) {
        if (hostId != null) {
            permissions.require("command.view", "HOST", hostId);
        } else {
            permissions.require("command.view");
        }
        String statusFilter = trimToNull(status);
        if (statusFilter != null) {
            statusFilter = statusFilter.toUpperCase(Locale.ROOT);
            if (!ALL_STATUSES.contains(statusFilter)) {
                throw ApiException.badRequest("status 不合法（" + String.join("/", orderedStatuses()) + "）");
            }
        }
        String typeFilter = trimToNull(type);
        if (typeFilter != null && !COMMAND_TYPES.contains(typeFilter)) {
            throw ApiException.badRequest("type 不在白名单: " + typeFilter);
        }
        int p = page == null ? 1 : page;
        int s = size == null ? DEFAULT_PAGE_SIZE : size;
        if (p < 1) {
            throw ApiException.badRequest("page 必须 >= 1（1-based）");
        }
        if (s < 1 || s > MAX_PAGE_SIZE) {
            throw ApiException.badRequest("size 范围 1-" + MAX_PAGE_SIZE);
        }
        Set<Long> visible = permissions.visibleHostIds();
        long total = store.count(null, hostId, statusFilter, typeFilter, visible);
        List<Map<String, Object>> items = new ArrayList<>();
        long offsetLong = (long) (p - 1) * (long) s;
        if (total > 0 && offsetLong < total && offsetLong <= Integer.MAX_VALUE) {
            for (AgentCommandRow row : store.list(null, hostId, statusFilter, typeFilter, visible, s, (int) offsetLong)) {
                items.add(commandView(row));
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("items", items);
        out.put("total", total);
        out.put("page", p);
        out.put("size", s);
        return out;
    }

    private static List<String> orderedStatuses() {
        return List.of(PENDING, CLAIMED, RUNNING, SUCCEEDED, FAILED, TIMEOUT, CANCELLED, EXPIRED);
    }

    /** GET /api/commands/{id}：{id} 接受数字 ID 或 commandId（UUID）。 */
    public Map<String, Object> get(String idOrCommandId) {
        AgentCommandRow row = resolve(idOrCommandId);
        if (row == null) {
            throw ApiException.notFound("命令不存在");
        }
        requireHostScoped("command.view", row);
        return commandView(row);
    }

    /** POST /api/commands/{id}/cancel：仅非终态可取消；终态 409。返回更新后的命令。 */
    public Map<String, Object> cancel(String idOrCommandId) {
        return cancel(idOrCommandId, times.now());
    }

    public Map<String, Object> cancel(String idOrCommandId, LocalDateTime now) {
        AgentCommandRow row = resolve(idOrCommandId);
        if (row == null) {
            throw ApiException.notFound("命令不存在");
        }
        requireHostScoped("command.execute", row);
        if (TERMINAL_STATUSES.contains(row.status())) {
            throw ApiException.conflict("COMMAND_ALREADY_FINISHED", "命令已处于终态: " + row.status());
        }
        int updated = store.cancel(row.id(), now);
        AgentCommandRow after = store.findById(row.id());
        if (updated != 1) {
            String current = after == null ? "?" : after.status();
            if (after != null && TERMINAL_STATUSES.contains(after.status())) {
                throw ApiException.conflict("COMMAND_ALREADY_FINISHED", "命令已处于终态: " + current);
            }
            throw ApiException.conflict("COMMAND_CANCEL_FAILED", "命令当前状态不可取消: " + current);
        }
        audit(true, Actions.CANCEL, "COMMAND", row.commandId(), detail("commandId", row.commandId(),
            "agentId", row.agentId(), "hostId", row.hostId(), "type", row.type(), "previousStatus", row.status(),
            "status", CANCELLED, "attempts", row.attempts()));
        return commandView(after == null ? row : after);
    }

    private AgentCommandRow resolve(String idOrCommandId) {
        String key = trimToNull(idOrCommandId);
        if (key == null || key.length() > 80) {
            return null;
        }
        if (key.matches("[0-9]{1,18}")) {
            AgentCommandRow byId = store.findById(Long.parseLong(key));
            if (byId != null) {
                return byId;
            }
        }
        return store.findByCommandId(key);
    }

    private void requireHostScoped(String permission, AgentCommandRow row) {
        if (row.hostId() != null) {
            permissions.require(permission, "HOST", row.hostId());
        } else if (permissions.isSuperAdmin()) {
            permissions.require(permission);
        } else {
            // W1 审批整改（P1）：主机删除后命令的 hostId 为 NULL，不能再对任意 command.view/execute 放行（IDOR）。
            permissions.require(permission);
            throw ApiException.forbidden("FORBIDDEN", "主机已删除的历史命令仅管理员可查看/操作");
        }
    }

    // ------------------------------------------------------------------ agent API: claim

    /** POST /agent/commands/claim：旧 v1.1 Agent（无 commands.v1 能力）直接返回 {command:null}，不进入命令路径。 */
    public Map<String, Object> claim(AgentNode agent, CommandClaimRequest req) {
        return claim(agent, req, times.now());
    }

    public Map<String, Object> claim(AgentNode agent, CommandClaimRequest req, LocalDateTime now) {
        if (agent == null) {
            throw ApiException.unauthorized("Agent 未认证");
        }
        if (!supportsCommands(agent)) {
            Map<String, Object> empty = new LinkedHashMap<>();
            empty.put("command", null);
            empty.put("serverTime", times.iso(now));
            return empty;
        }
        // 先查候选，再逐条条件 UPDATE；只有一个并发请求能赢得同一条命令（affected rows == 1）。
        for (int round = 0; round < 8; round++) {
            List<AgentCommandRow> candidates = store.findClaimCandidates(agent.agentId(), now, MAX_ATTEMPTS, 8);
            if (candidates.isEmpty()) {
                break;
            }
            boolean lostRace = false;
            for (AgentCommandRow c : candidates) {
                if (TERMINAL_STATUSES.contains(c.status())) {
                    continue;
                }
                // W4 复审 P1-4：领取前复核平台策略（管理员可能在入队后关闭开关/改白名单）。
                // PENDING 行此前误用 store.complete()（其 WHERE 仅 CLAIMED/RUNNING）导致 0 行更新、滞留队列；
                // 现在 PENDING 用 failPending 条件更新为 FAILED，CLAIMED/RUNNING 仍走 complete（按 attempt 条件）。
                String[] denial = claimPolicyDenial(c);
                if (denial != null) {
                    boolean pendingDeny = PENDING.equals(c.status());
                    int denied = pendingDeny
                        ? store.failPending(c.id(), now, denial[0], denial[1])
                        : store.complete(c.id(), FAILED, now, denial[0], denial[1], null, c.attempts());
                    if (denied == 1) {
                        audit(false, Actions.RESULT, "COMMAND", c.commandId(), detail("commandId", c.commandId(),
                            "agentId", agent.agentId(), "hostId", c.hostId(), "type", c.type(), "status", FAILED,
                            "resultCode", denial[0], "reason", "claim-time policy denial (" + c.status() + ")",
                            "attempt", c.attempts()));
                    }
                    continue;
                }
                boolean pending = PENDING.equals(c.status());
                LocalDateTime leaseUntil = now.plusSeconds(leaseSeconds(c));
                int updated = pending ? store.claimPending(c.id(), now, leaseUntil)
                    : store.reclaimExpired(c.id(), now, leaseUntil, MAX_ATTEMPTS);
                if (updated == 1) {
                    AgentCommandRow claimed = store.findById(c.id());
                    if (claimed == null) {
                        continue;
                    }
                    audit(true, Actions.CLAIM, "COMMAND", claimed.commandId(), detail("commandId", claimed.commandId(),
                        "agentId", agent.agentId(), "hostId", claimed.hostId(), "type", claimed.type(),
                        "attempt", claimed.attempts(), "reclaimed", !pending, "leaseUntil", times.iso(claimed.leaseUntil())));
                    Map<String, Object> command = new LinkedHashMap<>();
                    command.put("id", claimed.id());
                    command.put("commandId", claimed.commandId());
                    command.put("type", claimed.type());
                    command.put("params", parseJson(claimed.paramsJson(), Map.of()));
                    command.put("timeoutSec", effectiveTimeoutSec(claimed));
                    command.put("leaseUntil", times.iso(claimed.leaseUntil()));
                    command.put("attempt", claimed.attempts());
                    Map<String, Object> resp = new LinkedHashMap<>();
                    resp.put("command", command);
                    resp.put("serverTime", times.iso(now));
                    resp.put("cancelled", cancelledViews(agent.agentId()));
                    return resp;
                }
                lostRace = true;
            }
            if (!lostRace) {
                break;
            }
        }
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("command", null);
        resp.put("serverTime", times.iso(now));
        resp.put("cancelled", cancelledViews(agent.agentId()));
        return resp;
    }

    /**
     * W4 复审 P1-4：claim 时的服务端策略复核（返回 {resultCode, message}，null 表示允许执行）。
     * script.run 需 agent_script_enabled=1；process.* 需 agent_process_enabled=1 且 service 仍在
     * agent_process_services 白名单内（创建后管理员可能关闭/移出）。
     */
    private String[] claimPolicyDenial(AgentCommandRow c) {
        if (SCRIPT_RUN.equals(c.type()) && !scriptEnabled()) {
            return new String[] {"SCRIPT_DISABLED", "脚本命令已被管理员禁用"};
        }
        if (PROCESS_TYPES.contains(c.type())) {
            if (!processEnabled()) {
                return new String[] {"PROCESS_DISABLED", "进程/服务控制命令已被管理员禁用"};
            }
            String svc = null;
            try {
                JsonNode n = json.readTree(c.paramsJson() == null ? "{}" : c.paramsJson()).get("service");
                if (n != null && n.isTextual()) {
                    svc = n.asText();
                }
            } catch (Exception ignored) {
                svc = null;
            }
            if (svc == null || !allowedServices().contains(svc)) {
                return new String[] {"SERVICE_NOT_ALLOWED", "服务不在平台白名单 agent_process_services 中"};
            }
        }
        return null;
    }

    private static int effectiveTimeoutSec(AgentCommandRow row) {
        Integer t = row.timeoutSec();
        if (t == null || t < 1) {
            return DEFAULT_TIMEOUT_SEC;
        }
        return Math.min(t, MAX_TIMEOUT_SEC);
    }

    private static int leaseSeconds(AgentCommandRow row) {
        return Math.max(30, effectiveTimeoutSec(row) + LEASE_GRACE_SEC);
    }

    // ------------------------------------------------------------------ agent API: lease renewal (W4.2)

    /**
     * POST /agent/commands/{commandId}/lease：仅当前 attempt、非终态且未过期可续期（条件 UPDATE）。
     * 续期把 leaseUntil 推到 now + max(30, timeoutSec+15)，并递增 leaseRenewals（sweep 据此不按 startedAt 误判超时）。
     * 终态 → 409 COMMAND_ALREADY_FINISHED；attempt 过期 → 409 STALE_COMMAND_ATTEMPT；未领取 → 409 COMMAND_NOT_CLAIMED。
     */
    public Map<String, Object> renewLease(AgentNode agent, String commandId, CommandLeaseRequest req) {
        return renewLease(agent, commandId, req, times.now());
    }

    public Map<String, Object> renewLease(AgentNode agent, String commandId, CommandLeaseRequest req,
                                           LocalDateTime now) {
        if (agent == null) {
            throw ApiException.unauthorized("Agent 未认证");
        }
        if (!supportsCommands(agent)) {
            throw ApiException.forbidden("AGENT_UPGRADE_REQUIRED", "当前 Agent 版本未声明 commands.v1 能力");
        }
        String key = trimToNull(commandId);
        if (key == null || key.length() > 64) {
            throw ApiException.badRequest("commandId 不合法");
        }
        AgentCommandRow row = store.findByCommandId(key);
        if (row == null || !row.agentId().equals(agent.agentId())) {
            throw ApiException.notFound("命令不存在或不属于本 Agent");
        }
        if (TERMINAL_STATUSES.contains(row.status())) {
            throw ApiException.conflict("COMMAND_ALREADY_FINISHED", "命令已处于终态: " + row.status());
        }
        if (PENDING.equals(row.status())) {
            throw ApiException.conflict("COMMAND_NOT_CLAIMED", "命令尚未被领取，不能续期");
        }
        if (req == null || req.attempt() == null || req.attempt() != row.attempts()) {
            throw ApiException.conflict("STALE_COMMAND_ATTEMPT",
                "续期 attempt=" + (req == null ? null : req.attempt()) + " 已过期（当前 attempt=" + row.attempts() + "）");
        }
        if (row.expiresAt() != null && !row.expiresAt().isAfter(now)) {
            throw ApiException.conflict("COMMAND_EXPIRED", "命令已过有效期，不能续期");
        }
        LocalDateTime leaseUntil = now.plusSeconds(leaseSeconds(row));
        if (store.renewLease(row.id(), row.attempts(), leaseUntil, now) != 1) {
            AgentCommandRow latest = store.findById(row.id());
            if (latest != null && TERMINAL_STATUSES.contains(latest.status())) {
                throw ApiException.conflict("COMMAND_ALREADY_FINISHED", "命令已处于终态: " + latest.status());
            }
            if (latest != null && latest.attempts() != row.attempts()) {
                throw ApiException.conflict("STALE_COMMAND_ATTEMPT", "续期 attempt 已过期（当前 attempt="
                    + latest.attempts() + "）");
            }
            throw ApiException.conflict("COMMAND_LEASE_RENEW_FAILED", "命令当前状态不可续期");
        }
        AgentCommandRow after = store.findById(row.id());
        LocalDateTime renewed = after != null && after.leaseUntil() != null ? after.leaseUntil() : leaseUntil;
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("id", row.id());
        resp.put("commandId", row.commandId());
        resp.put("status", after == null ? row.status() : after.status());
        resp.put("attempt", row.attempts());
        resp.put("leaseUntil", times.iso(renewed));
        resp.put("leaseRenewals", after == null ? 1 : after.leaseRenewals());
        resp.put("duplicate", false);
        resp.put("serverTime", times.iso(now));
        return resp;
    }

    // ------------------------------------------------------------------ agent API: cancellation delivery (W4.2)

    /** GET /agent/commands/cancelled：返回本 Agent 已领取过、尚未确认的 CANCELLED 命令（最多 MAX_CANCEL_NOTICES 条）。 */
    public Map<String, Object> cancelled(AgentNode agent) {
        return cancelled(agent, times.now());
    }

    public Map<String, Object> cancelled(AgentNode agent, LocalDateTime now) {
        if (agent == null) {
            throw ApiException.unauthorized("Agent 未认证");
        }
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("cancelled", supportsCommands(agent) ? cancelledViews(agent.agentId()) : List.of());
        resp.put("serverTime", times.iso(now));
        return resp;
    }

    private List<Map<String, Object>> cancelledViews(String agentId) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (AgentCommandRow r : store.findCancelledUnacked(agentId, MAX_CANCEL_NOTICES)) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("commandId", r.commandId());
            m.put("attempt", r.attempts());
            m.put("type", r.type());
            m.put("cancelledAt", times.iso(r.finishedAt()));
            m.put("resultCode", r.resultCode());
            out.add(m);
        }
        return out;
    }

    // ------------------------------------------------------------------ agent API: result

    /**
     * POST /agent/commands/{commandId}/result：幂等。已终态 → 200 且不覆盖（duplicate=true）；
     * 过期 attempt 的迟到回执 → 409 STALE_COMMAND_ATTEMPT；命中当前 attempt → 记录 RUNNING→终态并审计。
     */
    public Map<String, Object> postResult(AgentNode agent, String commandId, CommandResultRequest req) {
        return postResult(agent, commandId, req, times.now());
    }

    public Map<String, Object> postResult(AgentNode agent, String commandId, CommandResultRequest req, LocalDateTime now) {
        if (agent == null) {
            throw ApiException.unauthorized("Agent 未认证");
        }
        if (!supportsCommands(agent)) {
            throw ApiException.forbidden("AGENT_UPGRADE_REQUIRED", "当前 Agent 版本未声明 commands.v1 能力");
        }
        if (req == null || trimToNull(req.status()) == null) {
            throw ApiException.badRequest("status 必填（SUCCEEDED/FAILED/TIMEOUT）");
        }
        String targetStatus = req.status().trim().toUpperCase(Locale.ROOT);
        if (!RESULT_STATUSES.contains(targetStatus)) {
            throw ApiException.badRequest("status 只能是 SUCCEEDED/FAILED/TIMEOUT");
        }
        String key = trimToNull(commandId);
        if (key == null || key.length() > 64) {
            throw ApiException.badRequest("commandId 不合法");
        }
        AgentCommandRow row = store.findByCommandId(key);
        if (row == null || !row.agentId().equals(agent.agentId())) {
            throw ApiException.notFound("命令不存在或不属于本 Agent");
        }
        // 幂等：已终态的命令重复回执一律 200，不覆盖终态、不重复审计、不重复副作用。
        if (TERMINAL_STATUSES.contains(row.status())) {
            if (CANCELLED.equals(row.status()) && req.attempt() != null && req.attempt() == row.attempts()) {
                // W4.2 + R2.3：只有与当前 attempt 一致的回执才作为取消已送达的确认，停止重复下发；
                // 旧 attempt 的迟到回执不确认新 attempt。
                store.markCancelAck(row.id(), now, row.attempts());
            }
            return resultResponse(row, true, now);
        }
        // 审批整改：未领取（PENDING）的命令不能被“回执”直接推进终态（避免未领取/并发重领时误报 duplicate=true）。
        if (PENDING.equals(row.status())) {
            throw ApiException.conflict("COMMAND_NOT_CLAIMED", "命令尚未被领取，不能回执");
        }
        // 审批整改：回执必须携带与当前 attempt 一致的 attempt，缺省不再绕过旧尝试拦截。
        if (req.attempt() == null || req.attempt() != row.attempts()) {
            throw ApiException.conflict("STALE_COMMAND_ATTEMPT",
                "回执 attempt=" + req.attempt() + " 已过期（当前 attempt=" + row.attempts() + "），结果未生效");
        }
        if (req.durationMs() != null && req.durationMs() < 0) {
            throw ApiException.badRequest("durationMs 必须 >= 0");
        }
        String resultCode = trimToNull(req.resultCode());
        if (resultCode == null) {
            resultCode = SUCCEEDED.equals(targetStatus) ? "OK" : targetStatus;
        }
        if (resultCode.length() > 64 || !resultCode.matches("[A-Za-z0-9_.:-]+")) {
            throw ApiException.badRequest("resultCode 仅允许字母、数字、_ . : -，长度 1-64");
        }
        String message = req.message();
        if (message != null && message.length() > 1000) {
            message = message.substring(0, 1000);
        }
        LocalDateTime startedAt = parseAgentTime(req.startedAt(), "startedAt");
        LocalDateTime finishedAt = parseAgentTime(req.finishedAt(), "finishedAt");
        if (startedAt != null && finishedAt != null && finishedAt.isBefore(startedAt)) {
            throw ApiException.badRequest("finishedAt 不能早于 startedAt");
        }
        LocalDateTime effectiveFinished = finishedAt == null ? now : finishedAt;
        LocalDateTime effectiveStart = startedAt != null ? startedAt
            : (row.startedAt() != null ? row.startedAt() : (row.claimedAt() != null ? row.claimedAt() : now));
        String resultJson;
        if (req.result() == null) {
            resultJson = null;
        } else {
            try {
                resultJson = json.writeValueAsString(req.result());
            } catch (Exception e) {
                throw ApiException.badRequest("result 无法序列化为 JSON");
            }
            if (resultJson.length() > MAX_RESULT_JSON_CHARS) {
                throw ApiException.badRequest("result 过大（JSON 序列化后需 <= " + MAX_RESULT_JSON_CHARS + " 字符）");
            }
        }
        int attempt = row.attempts();
        // CLAIMED → RUNNING（记录开始时间；只有当前 attempt 的 CLAIMED 才能进入 RUNNING）。
        if (CLAIMED.equals(row.status())) {
            store.markRunning(row.id(), effectiveStart, attempt);
        }
        // RUNNING/CLAIMED → 终态；只有当前 attempt 且仍未终态时成功（取消/超时/过期可能已抢先）。
        int completed = store.complete(row.id(), targetStatus, effectiveFinished, resultCode, message, resultJson, attempt);
        AgentCommandRow after = store.findById(row.id());
        if (completed == 1) {
            Map<String, Object> detail = detail("commandId", row.commandId(), "agentId", row.agentId(),
                "hostId", row.hostId(), "type", row.type(), "status", targetStatus, "resultCode", resultCode,
                "attempt", attempt, "startedAt", times.iso(effectiveStart), "finishedAt", times.iso(effectiveFinished),
                "durationMs", req.durationMs());
            audit(SUCCEEDED.equals(targetStatus), Actions.RESULT, "COMMAND", row.commandId(), detail);
            return resultResponse(after == null ? row : after, false, now);
        }
        // 并发竞争失败或已被取消/超时/过期：若是终态则返回当前终态（幂等），否则报状态冲突（不吞掉未完成状态）。
        AgentCommandRow latest = after == null ? row : after;
        if (TERMINAL_STATUSES.contains(latest.status())) {
            if (CANCELLED.equals(latest.status()) && latest.attempts() == attempt) {
                store.markCancelAck(latest.id(), now, attempt);
            }
            return resultResponse(latest, true, now);
        }
        throw ApiException.conflict("COMMAND_STATE_CONFLICT", "命令当前状态不可回执: " + latest.status());
    }

    private Map<String, Object> resultResponse(AgentCommandRow row, boolean duplicate, LocalDateTime now) {
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("id", row.id());
        resp.put("commandId", row.commandId());
        resp.put("status", row.status());
        resp.put("duplicate", duplicate);
        resp.put("serverTime", times.iso(now));
        return resp;
    }

    private LocalDateTime parseAgentTime(String text, String field) {
        String s = trimToNull(text);
        if (s == null) {
            return null;
        }
        try {
            return times.toLocal(times.parseOffset(s));
        } catch (RuntimeException e) {
            throw ApiException.badRequest(field + " 需为带时区偏移的 ISO-8601 时间");
        }
    }

    // ------------------------------------------------------------------ background sweep

    /**
     * 后台扫描（独立 @Scheduled 调用，本地锁避免重叠）：非终态命令按 expiresAt → EXPIRED；
     * RUNNING 且 startedAt + timeoutSec 已过 → TIMEOUT；租约到期且 attempts 达上限 → TIMEOUT。
     * 每条迁移都带条件（并发 result/cancel 抢先则 affected rows=0，不审计、不覆盖）。返回本次迁移条数。
     */
    public int sweep(LocalDateTime now) {
        int changed = 0;
        List<AgentCommandRow> active;
        try {
            active = store.findActive(now, MAX_ACTIVE_PER_SWEEP);
        } catch (RuntimeException e) {
            log.error("Agent command sweep query failed: {}", e.getMessage(), e);
            return 0;
        }
        for (AgentCommandRow row : active) {
            if (row == null || TERMINAL_STATUSES.contains(row.status()) || row.finishedAt() != null) {
                continue;
            }
            try {
                if (row.expiresAt() != null && !row.expiresAt().isAfter(now)) {
                    if (store.markExpired(row.id(), now) == 1) {
                        changed++;
                        audit(false, Actions.EXPIRE, "COMMAND", row.commandId(), sweepDetail(row, EXPIRED,
                            "EXPIRED", "命令已过期（未被领取完成）"));
                    }
                    continue;
                }
                if (RUNNING.equals(row.status()) && row.startedAt() != null && row.leaseRenewals() == 0) {
                    int timeoutSec = effectiveTimeoutSec(row);
                    LocalDateTime cutoff = now.minusSeconds(timeoutSec);
                    if (!row.startedAt().isAfter(cutoff)) {
                        if (store.markRunningTimedOut(row.id(), cutoff, now, "EXECUTION_TIMEOUT",
                            "命令执行超时（服务端判定，超过 " + timeoutSec + "s 未回传结果）") == 1) {
                            changed++;
                            audit(false, Actions.TIMEOUT, "COMMAND", row.commandId(), sweepDetail(row, TIMEOUT,
                                "EXECUTION_TIMEOUT", "RUNNING 超过 timeoutSec=" + timeoutSec + "s 未回传结果"));
                        }
                        continue;
                    }
                }
                if ((CLAIMED.equals(row.status()) || RUNNING.equals(row.status()))
                    && row.leaseUntil() != null && row.leaseUntil().isBefore(now)
                    && row.attempts() >= MAX_ATTEMPTS) {
                    if (store.markLeaseExhausted(row.id(), now, MAX_ATTEMPTS, "LEASE_EXHAUSTED",
                        "租约到期且重试次数已用尽（" + MAX_ATTEMPTS + " 次）") == 1) {
                        changed++;
                        audit(false, Actions.TIMEOUT, "COMMAND", row.commandId(), sweepDetail(row, TIMEOUT,
                            "LEASE_EXHAUSTED", "租约到期且 attempts 达上限 " + MAX_ATTEMPTS));
                    }
                }
            } catch (RuntimeException e) {
                log.error("Agent command sweep failed: commandId={} error={}", row.commandId(), e.getMessage(), e);
            }
        }
        return changed;
    }

    private Map<String, Object> sweepDetail(AgentCommandRow row, String newStatus, String resultCode, String message) {
        return detail("commandId", row.commandId(), "agentId", row.agentId(), "hostId", row.hostId(),
            "type", row.type(), "previousStatus", row.status(), "status", newStatus, "resultCode", resultCode,
            "attempts", row.attempts(), "message", message);
    }

    // ------------------------------------------------------------------ view / audit / utils

    /** 命令视图（camelCase；params 为已解析 JSON 对象，resultJson 为已解析 JSON 值）。 */
    public Map<String, Object> commandView(AgentCommandRow row) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", row.id());
        m.put("commandId", row.commandId());
        m.put("hostId", row.hostId());
        m.put("agentId", row.agentId());
        m.put("type", row.type());
        m.put("params", parseJson(row.paramsJson(), Map.of()));
        m.put("status", row.status());
        m.put("idempotencyKey", row.idempotencyKey());
        m.put("createdBy", row.createdBy());
        m.put("createdAt", times.iso(row.createdAt()));
        m.put("expiresAt", times.iso(row.expiresAt()));
        m.put("claimedAt", times.iso(row.claimedAt()));
        m.put("leaseUntil", times.iso(row.leaseUntil()));
        m.put("startedAt", times.iso(row.startedAt()));
        m.put("finishedAt", times.iso(row.finishedAt()));
        m.put("timeoutSec", effectiveTimeoutSec(row));
        m.put("attempts", row.attempts());
        m.put("leaseRenewals", row.leaseRenewals());
        m.put("cancelAckAt", times.iso(row.cancelAckAt()));
        m.put("resultCode", row.resultCode());
        m.put("resultMessage", row.resultMessage());
        m.put("resultJson", parseJson(row.resultJson(), null));
        return m;
    }

    private Object parseJson(String text, Object fallback) {
        if (text == null || text.isBlank()) {
            return fallback;
        }
        try {
            return json.readValue(text, Object.class);
        } catch (Exception e) {
            return text;
        }
    }

    private void audit(boolean success, String action, String resourceType, Object resourceId,
                       Map<String, Object> detail) {
        try {
            if (success) {
                auditService.success(action, resourceType, resourceId, detail);
            } else {
                auditService.failure(action, resourceType, resourceId, detail);
            }
        } catch (RuntimeException e) {
            // 审计失败不回滚已提交的状态迁移，只记录错误（与告警评估不影响入库的原则一致）
            log.error("Agent command audit failed: action={} resource={} {} error={}", action, resourceType,
                resourceId, e.getMessage());
        }
    }

    private static Map<String, Object> detail(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) {
            m.put(String.valueOf(kv[i]), kv[i + 1]);
        }
        return m;
    }

    private static String trimToNull(String s) {
        if (s == null) {
            return null;
        }
        String t = s.trim();
        return t.isEmpty() ? null : t;
    }
}
