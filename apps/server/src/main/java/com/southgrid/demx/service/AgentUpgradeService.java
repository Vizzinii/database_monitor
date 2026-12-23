package com.southgrid.demx.service;

import com.southgrid.demx.common.ApiException;
import com.southgrid.demx.common.TimeService;
import com.southgrid.demx.config.DemxProperties;
import com.southgrid.demx.model.Models.AgentNode;
import com.southgrid.demx.store.AgentStore;
import com.southgrid.demx.store.OpsStore;
import com.southgrid.demx.store.Rows;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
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
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * W4.3 Agent 升级编排（平台侧）：管理员登记升级任务（引用 W3.5 RESOURCE_PACKAGE）→ Agent 主动领取/下载 →
 * Agent 本地校验 SHA-256、暂存、替换、健康检查与失败回滚 → 回传终态。
 * 不反连 Agent；下载仍走 Agent 出站请求（X-Agent-Id/X-Agent-Key）。
 * 状态：PENDING → CLAIMED → SUCCEEDED / FAILED / ROLLED_BACK；未领取超过 EXPIRES_AT → EXPIRED。
 */
@Service
public class AgentUpgradeService {
    private static final Logger log = LoggerFactory.getLogger(AgentUpgradeService.class);
    public static final String PENDING = "PENDING";
    public static final String CLAIMED = "CLAIMED";
    public static final String SUCCEEDED = "SUCCEEDED";
    public static final String FAILED = "FAILED";
    public static final String ROLLED_BACK = "ROLLED_BACK";
    public static final String EXPIRED = "EXPIRED";
    public static final Set<String> ALL_STATUSES = Set.of(PENDING, CLAIMED, SUCCEEDED, FAILED, ROLLED_BACK, EXPIRED);
    public static final Set<String> TERMINAL = Set.of(SUCCEEDED, FAILED, ROLLED_BACK, EXPIRED);
    public static final Set<String> RESULT_STATUSES = Set.of(SUCCEEDED, FAILED, ROLLED_BACK);
    public static final String CAPABILITY_UPGRADE = "upgrade.v1";
    public static final int DEFAULT_EXPIRES_SEC = 1800;
    public static final int MIN_EXPIRES_SEC = 60;
    public static final int MAX_EXPIRES_SEC = 86400;
    /** CLAIMED 超过该时长未回传终态 → FAILED（升级进程被杀/平台重启后的兜底）。 */
    public static final int CLAIMED_TIMEOUT_SEC = 1800;
    public static final int MAX_ACTIVE_SWEEP = 200;

    private final JdbcTemplate jdbc;
    private final AgentStore agents;
    private final OpsStore ops;
    private final PermissionService permissions;
    private final AuditService audit;
    private final TimeService times;
    private final DemxProperties props;
    private final TransactionTemplate tx;

    public AgentUpgradeService(JdbcTemplate jdbc, AgentStore agents, OpsStore ops, PermissionService permissions,
                               AuditService audit, TimeService times, DemxProperties props,
                               PlatformTransactionManager txManager) {
        this.jdbc = jdbc;
        this.agents = agents;
        this.ops = ops;
        this.permissions = permissions;
        this.audit = audit;
        this.times = times;
        this.props = props;
        this.tx = new TransactionTemplate(txManager);
    }

    private static final String COLS = "ID, UPGRADE_ID, AGENT_ID, HOST_ID, PACKAGE_ID, TARGET_VERSION, FROM_VERSION, "
        + "STATUS, CREATED_BY, CREATED_AT, STARTED_AT, FINISHED_AT, EXPIRES_AT, RESULT_MESSAGE, RESULT_JSON, PACKAGE_SHA256";

    private Map<String, Object> map(java.sql.ResultSet rs, int i) throws java.sql.SQLException {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", rs.getLong("ID"));
        m.put("upgradeId", rs.getString("UPGRADE_ID"));
        m.put("agentId", rs.getString("AGENT_ID"));
        m.put("hostId", rs.getObject("HOST_ID"));
        m.put("packageId", rs.getLong("PACKAGE_ID"));
        m.put("targetVersion", rs.getString("TARGET_VERSION"));
        m.put("fromVersion", rs.getString("FROM_VERSION"));
        m.put("status", rs.getString("STATUS"));
        m.put("createdBy", rs.getObject("CREATED_BY"));
        m.put("createdAt", Rows.ldt(rs, "CREATED_AT"));
        m.put("startedAt", Rows.ldt(rs, "STARTED_AT"));
        m.put("finishedAt", Rows.ldt(rs, "FINISHED_AT"));
        m.put("expiresAt", Rows.ldt(rs, "EXPIRES_AT"));
        m.put("resultMessage", rs.getString("RESULT_MESSAGE"));
        m.put("resultJson", rs.getString("RESULT_JSON"));
        m.put("packageSha256", rs.getString("PACKAGE_SHA256"));
        return m;
    }

    private Map<String, Object> view(Map<String, Object> row) {
        Map<String, Object> m = new LinkedHashMap<>(row);
        for (String k : List.of("createdAt", "startedAt", "finishedAt", "expiresAt")) {
            Object v = m.get(k);
            if (v instanceof LocalDateTime dt) {
                m.put(k, times.iso(dt));
            }
        }
        String rj = (String) m.remove("resultJson");
        if (rj != null && !rj.isBlank()) {
            try {
                m.put("resultJson", new com.fasterxml.jackson.databind.ObjectMapper().readValue(rj, Object.class));
            } catch (Exception e) {
                m.put("resultJson", rj);
            }
        }
        return m;
    }

    /** 超长 result 的合法 JSON 摘要（丢弃原结构但保留长度、原首部类型与截断标记；永不返回半截 JSON）。 */
    static String truncateResult(String serializedJson) {
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("truncated", true);
        summary.put("originalLength", serializedJson == null ? 0 : serializedJson.length());
        summary.put("note", "result too large; omitted to stay within 4000-column limit");
        if (serializedJson != null && serializedJson.length() > 0) {
            char first = serializedJson.charAt(0);
            summary.put("originalType", first == '{' ? "object" : first == '[' ? "array" : "scalar");
        }
        try {
            return new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(summary);
        } catch (Exception e) {
            return "{\"truncated\":true}";
        }
    }

    private Map<String, Object> find(long id) {
        List<Map<String, Object>> rows = jdbc.query("SELECT " + COLS + " FROM AGENT_UPGRADE WHERE ID=?", this::map, id);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private Map<String, Object> findByUpgradeId(String upgradeId) {
        List<Map<String, Object>> rows = jdbc.query("SELECT " + COLS + " FROM AGENT_UPGRADE WHERE UPGRADE_ID=?", this::map, upgradeId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private Map<String, Object> resolve(String idOrUpgradeId) {
        if (idOrUpgradeId == null) {
            return null;
        }
        String k = idOrUpgradeId.trim();
        if (k.isEmpty() || k.length() > 80) {
            return null;
        }
        if (k.matches("[0-9]{1,18}")) {
            Map<String, Object> byId = find(Long.parseLong(k));
            if (byId != null) {
                return byId;
            }
        }
        return findByUpgradeId(k);
    }

    public static boolean supportsUpgrade(AgentNode agent) {
        if (agent == null || agent.capabilities() == null) {
            return false;
        }
        for (String p : agent.capabilities().split(",")) {
            if (CAPABILITY_UPGRADE.equals(p.trim())) {
                return true;
            }
        }
        return false;
    }

    /** 管理端：POST /api/hosts/{hostId}/upgrade {packageId, expiresInSec?}。 */
    public Map<String, Object> create(long hostId, Map<String, Object> body) {
        permissions.require("command.execute", "HOST", hostId);
        long nowUserId = permissions.currentUserId();
        AgentNode agent = agents.findAgentByHostId(hostId);
        if (agent == null) {
            throw ApiException.notFound("主机没有关联的 Agent");
        }
        if (body == null || body.get("packageId") == null) {
            throw ApiException.badRequest("packageId 必填");
        }
        long packageId;
        try {
            packageId = Long.parseLong(String.valueOf(body.get("packageId")));
        } catch (RuntimeException e) {
            throw ApiException.badRequest("packageId 必须为数字");
        }
        Map<String, Object> pkg = ops.findPackage(packageId);
        if (pkg == null) {
            throw ApiException.notFound("资源包不存在: " + packageId);
        }
        String platform = String.valueOf(pkg.getOrDefault("platform", "ANY")).toUpperCase(Locale.ROOT);
        if (!("ANY".equals(platform) || "LINUX".equals(platform))) {
            throw ApiException.badRequest("平台 " + platform + " 的资源包不能用于当前 Agent 升级（Agent 仅证明 Linux 升级；Windows 见 W4-KI）");
        }
        String filename = String.valueOf(pkg.get("filename"));
        if (!(filename.endsWith(".tar.gz") || filename.endsWith(".tgz"))) {
            throw ApiException.badRequest("Agent 升级资源包必须是 .tar.gz/.tgz 离线包");
        }
        if (!supportsUpgrade(agent)) {
            audit.failure("agent.upgrade.create", "HOST", hostId,
                Map.of("reason", "AGENT_UPGRADE_REQUIRED", "agentId", agent.agentId()));
            throw ApiException.conflict("AGENT_UPGRADE_REQUIRED", "Agent 未声明 upgrade.v1 能力，请先人工升级");
        }
        int expiresInSec = DEFAULT_EXPIRES_SEC;
        Object ex = body.get("expiresInSec");
        if (ex != null) {
            try {
                expiresInSec = Integer.parseInt(String.valueOf(ex));
            } catch (RuntimeException e) {
                throw ApiException.badRequest("expiresInSec 必须为数字");
            }
            if (expiresInSec < MIN_EXPIRES_SEC || expiresInSec > MAX_EXPIRES_SEC) {
                throw ApiException.badRequest("expiresInSec 范围 " + MIN_EXPIRES_SEC + "-" + MAX_EXPIRES_SEC);
            }
        }
        LocalDateTime now = times.now();
        long id = ops.nextId();
        String upgradeId = UUID.randomUUID().toString();
        String targetVersion = String.valueOf(pkg.get("version"));
        String fromVersion = agent.version();
        LocalDateTime upgradeExpiresAt = now.plusSeconds(expiresInSec);
        // R4.1：查活跃任务 + INSERT 放入同一事务，先对 AGENT_NODE 行 SELECT ... FOR UPDATE 串行化
        // 同一 Agent 的并发建单（此前两个并发请求都能查到空列表，插入两条 PENDING）。
        Map<String, Object> saved = tx.execute(status -> {
            jdbc.query("SELECT ID FROM AGENT_NODE WHERE AGENT_ID=? FOR UPDATE", rs -> { }, agent.agentId());
            List<Map<String, Object>> active = jdbc.query("SELECT " + COLS + " FROM AGENT_UPGRADE WHERE AGENT_ID=? AND STATUS IN ('PENDING','CLAIMED')",
                this::map, agent.agentId());
            if (!active.isEmpty()) {
                throw ApiException.conflict("UPGRADE_IN_PROGRESS",
                    "该 Agent 已有未完成的升级任务: " + active.get(0).get("upgradeId"));
            }
            jdbc.update("INSERT INTO AGENT_UPGRADE (ID, UPGRADE_ID, AGENT_ID, HOST_ID, PACKAGE_ID, TARGET_VERSION, FROM_VERSION, "
                    + "STATUS, CREATED_BY, CREATED_AT, EXPIRES_AT, PACKAGE_SHA256) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                id, upgradeId, agent.agentId(), hostId, packageId, targetVersion, fromVersion, PENDING,
                nowUserId >= 0 ? nowUserId : null, Rows.ts(now), Rows.ts(upgradeExpiresAt),
                String.valueOf(pkg.get("sha256")));
            return find(id);
        });
        audit.success("agent.upgrade.create", "HOST", hostId, dl("upgradeId", upgradeId, "agentId", agent.agentId(),
            "packageId", packageId, "targetVersion", targetVersion, "fromVersion", fromVersion));
        return view(saved);
    }

    public Map<String, Object> list(Long hostId, String status, Integer page, Integer size) {
        if (hostId != null) {
            permissions.require("command.view", "HOST", hostId);
        } else {
            permissions.require("command.view");
        }
        String st = status == null || status.isBlank() ? null : status.trim().toUpperCase(Locale.ROOT);
        if (st != null && !ALL_STATUSES.contains(st)) {
            throw ApiException.badRequest("status 不合法");
        }
        int p = page == null ? 1 : page;
        int s = size == null ? 20 : size;
        if (p < 1) {
            throw ApiException.badRequest("page 必须 >= 1");
        }
        if (s < 1 || s > 100) {
            throw ApiException.badRequest("size 范围 1-100");
        }
        Set<Long> visible = permissions.visibleHostIds();
        StringBuilder where = new StringBuilder(" WHERE 1=1");
        List<Object> args = new ArrayList<>();
        if (hostId != null) {
            where.append(" AND HOST_ID=?");
            args.add(hostId);
        }
        if (st != null) {
            where.append(" AND STATUS=?");
            args.add(st);
        }
        if (visible != null) {
            if (visible.isEmpty()) {
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("items", List.of());
                out.put("total", 0);
                out.put("page", p);
                out.put("size", s);
                return out;
            }
            where.append(" AND HOST_ID IN (");
            int i = 0;
            for (Long v : visible) {
                if (i++ > 0) {
                    where.append(',');
                }
                where.append('?');
                args.add(v);
            }
            where.append(')');
        }
        Long total = jdbc.queryForObject("SELECT COUNT(*) FROM AGENT_UPGRADE" + where, Long.class, args.toArray());
        // P0-1 修复（W4 复审）：内层 SELECT 也带 where 占位符，必须先把 where 的参数（hostId/status/visibleHostIds）
        // 一并传入，再追加外层分页的两个参数；此前漏传 args 导致筛选或非超管查询必然 SQL 参数不匹配 500。
        List<Object> qargs = new ArrayList<>(args);
        qargs.add(s + (long) (p - 1) * s);
        qargs.add((long) (p - 1) * s);
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> row : jdbc.query("SELECT " + COLS + " FROM (SELECT T.*, ROWNUM RN FROM (SELECT " + COLS
                + " FROM AGENT_UPGRADE" + where + " ORDER BY ID DESC) T WHERE ROWNUM <= ?) WHERE RN > ?",
            this::map, qargs.toArray())) {
            items.add(view(row));
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("items", items);
        out.put("total", total == null ? 0 : total);
        out.put("page", p);
        out.put("size", s);
        return out;
    }

    public Map<String, Object> get(String idOrUpgradeId) {
        Map<String, Object> row = resolve(idOrUpgradeId);
        if (row == null) {
            throw ApiException.notFound("升级任务不存在");
        }
        Long hostId = row.get("hostId") == null ? null : ((Number) row.get("hostId")).longValue();
        if (hostId != null) {
            permissions.require("command.view", "HOST", hostId);
        } else if (!permissions.isSuperAdmin()) {
            throw ApiException.forbidden("FORBIDDEN", "升级任务仅管理员可见");
        } else {
            permissions.require("command.view");
        }
        return view(row);
    }

    // ------------------------------------------------------------------ Agent 端

    /** GET /agent/upgrades/pending：本 Agent 的 PENDING 未过期升级（不改变状态；随后 claim）。 */
    public Map<String, Object> pendingForAgent(AgentNode agent) {
        if (agent == null) {
            throw ApiException.unauthorized("Agent 未认证");
        }
        LocalDateTime now = times.now();
        List<Map<String, Object>> rows = jdbc.query("SELECT " + COLS + " FROM AGENT_UPGRADE WHERE AGENT_ID=? AND STATUS='PENDING' AND EXPIRES_AT>? ORDER BY ID",
            this::map, agent.agentId(), Rows.ts(now));
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            Map<String, Object> v = view(r);
            v.remove("resultJson");
            v.remove("resultMessage");
            items.add(v);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("upgrades", items);
        out.put("serverTime", times.iso(now));
        return out;
    }

    /** POST /agent/upgrades/{upgradeId}/claim：PENDING→CLAIMED（条件 UPDATE，并发只有一个赢家；同 Agent 幂等）。 */
    public Map<String, Object> claimForAgent(AgentNode agent, String upgradeId) {
        if (agent == null) {
            throw ApiException.unauthorized("Agent 未认证");
        }
        Map<String, Object> row = findByUpgradeId(upgradeId);
        if (row == null || !agent.agentId().equals(row.get("agentId"))) {
            throw ApiException.notFound("升级任务不存在或不属于本 Agent");
        }
        LocalDateTime now = times.now();
        int updated = 0;
        if (PENDING.equals(row.get("status"))) {
            updated = jdbc.update("UPDATE AGENT_UPGRADE SET STATUS='CLAIMED', STARTED_AT=?, FROM_VERSION=? WHERE UPGRADE_ID=? AND STATUS='PENDING' AND EXPIRES_AT>?",
                Rows.ts(now), agent.version(), upgradeId, Rows.ts(now));
            row = findByUpgradeId(upgradeId);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("claimed", updated == 1);
        out.put("upgrade", view(row));
        return out;
    }

    /** 供 Agent 下载的升级包元信息（仅当归属本 Agent 且状态 CLAIMED）。 */
    public Map<String, Object> downloadMetaForAgent(AgentNode agent, String upgradeId) {
        if (agent == null) {
            throw ApiException.unauthorized("Agent 未认证");
        }
        Map<String, Object> row = findByUpgradeId(upgradeId);
        if (row == null || !agent.agentId().equals(row.get("agentId"))) {
            throw ApiException.notFound("升级任务不存在或不属于本 Agent");
        }
        if (!CLAIMED.equals(row.get("status"))) {
            throw ApiException.conflict("UPGRADE_NOT_CLAIMED", "升级任务状态为 " + row.get("status") + "，不能下载");
        }
        Map<String, Object> pkg = ops.findPackage(((Number) row.get("packageId")).longValue());
        if (pkg == null) {
            throw ApiException.notFound("资源包已删除");
        }
        Path root = Paths.get(props.getDataDir()).toAbsolutePath().normalize();
        Path file = root.resolve(String.valueOf(pkg.get("storagePath"))).normalize();
        if (!file.startsWith(root) || !Files.isRegularFile(file)) {
            throw ApiException.notFound("升级包文件不存在");
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("upgradeId", upgradeId);
        out.put("filename", pkg.get("filename"));
        out.put("version", row.get("targetVersion"));
        out.put("sha256", row.get("packageSha256"));
        out.put("sizeBytes", pkg.get("sizeBytes"));
        return out;
    }

    /** 解析升级包物理路径（供 controller 流式写出）。 */
    public Path packageFileForAgent(AgentNode agent, String upgradeId) {
        Map<String, Object> meta = downloadMetaForAgent(agent, upgradeId);
        Map<String, Object> row = findByUpgradeId(upgradeId);
        Map<String, Object> pkg = ops.findPackage(((Number) row.get("packageId")).longValue());
        Path root = Paths.get(props.getDataDir()).toAbsolutePath().normalize();
        Path file = root.resolve(String.valueOf(pkg.get("storagePath"))).normalize();
        if (!file.startsWith(root) || !Files.isRegularFile(file)) {
            throw ApiException.notFound("升级包文件不存在");
        }
        return file;
    }

    /** POST /agent/upgrades/{upgradeId}/result：CLAIMED→终态（仅当前任务归属 Agent；重复回执幂等返回）。 */
    public Map<String, Object> resultForAgent(AgentNode agent, String upgradeId, Map<String, Object> body) {
        if (agent == null) {
            throw ApiException.unauthorized("Agent 未认证");
        }
        if (body == null || body.get("status") == null) {
            throw ApiException.badRequest("status 必填（SUCCEEDED/FAILED/ROLLED_BACK）");
        }
        String target = String.valueOf(body.get("status")).trim().toUpperCase(Locale.ROOT);
        if (!RESULT_STATUSES.contains(target)) {
            throw ApiException.badRequest("status 只能是 SUCCEEDED/FAILED/ROLLED_BACK");
        }
        Map<String, Object> row = findByUpgradeId(upgradeId);
        if (row == null || !agent.agentId().equals(row.get("agentId"))) {
            throw ApiException.notFound("升级任务不存在或不属于本 Agent");
        }
        if (TERMINAL.contains(row.get("status"))) {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("upgrade", view(row));
            out.put("duplicate", true);
            return out;
        }
        if (!CLAIMED.equals(row.get("status"))) {
            throw ApiException.conflict("UPGRADE_STATE_CONFLICT", "升级任务当前状态不可回执: " + row.get("status"));
        }
        String message = body.get("message") == null ? null : String.valueOf(body.get("message"));
        if (message != null && message.length() > 1900) {
            message = message.substring(0, 1900);
        }
        String resultJson;
        try {
            Object rj = body.get("result");
            resultJson = rj == null ? null : new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(rj);
        } catch (Exception e) {
            throw ApiException.badRequest("result 无法序列化为 JSON");
        }
        // P1-6 修复（W4 复审）：超长 result 不得截断字符串（会变成非法 JSON），改用有界的合法 JSON 摘要。
        if (resultJson != null && resultJson.length() > 3900) {
            resultJson = truncateResult(resultJson);
        }
        LocalDateTime now = times.now();
        int updated = jdbc.update("UPDATE AGENT_UPGRADE SET STATUS=?, FINISHED_AT=?, RESULT_MESSAGE=?, RESULT_JSON=? WHERE UPGRADE_ID=? AND STATUS='CLAIMED'",
            target, Rows.ts(now), message, resultJson, upgradeId);
        Map<String, Object> after = findByUpgradeId(upgradeId);
        boolean success = SUCCEEDED.equals(target);
        Map<String, Object> detail = dl("upgradeId", upgradeId, "agentId", agent.agentId(), "hostId", row.get("hostId"),
            "targetVersion", row.get("targetVersion"), "fromVersion", row.get("fromVersion"), "status", target,
            "message", message == null ? null : message.length() > 300 ? message.substring(0, 300) : message);
        if (updated == 1) {
            if (success) {
                audit.success("agent.upgrade.result", "HOST", row.get("hostId"), detail);
            } else {
                audit.failure("agent.upgrade.result", "HOST", row.get("hostId"), detail);
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("upgrade", view(after == null ? row : after));
        out.put("duplicate", updated != 1);
        return out;
    }

    /** 后台扫描：PENDING 过期 → EXPIRED；CLAIMED 超时未回传 → FAILED。条件更新，幂等。 */
    public int sweep(LocalDateTime now) {
        int changed = 0;
        List<Map<String, Object>> active = jdbc.query("SELECT " + COLS + " FROM (SELECT T.*, ROWNUM RN FROM (SELECT " + COLS
                + " FROM AGENT_UPGRADE WHERE STATUS IN ('PENDING','CLAIMED') ORDER BY ID) T WHERE ROWNUM <= " + MAX_ACTIVE_SWEEP + ")", this::map);
        for (Map<String, Object> r : active) {
            try {
                LocalDateTime exp = (LocalDateTime) r.get("expiresAt");
                if (PENDING.equals(r.get("status")) && exp != null && !exp.isAfter(now)) {
                    int u = jdbc.update("UPDATE AGENT_UPGRADE SET STATUS='EXPIRED', FINISHED_AT=?, RESULT_MESSAGE=? WHERE UPGRADE_ID=? AND STATUS='PENDING'",
                        Rows.ts(now), "升级任务过期未被 Agent 领取", r.get("upgradeId"));
                    if (u == 1) {
                        changed++;
                        audit.failure("agent.upgrade.expire", "HOST", r.get("hostId"),
                            dl("upgradeId", r.get("upgradeId"), "agentId", r.get("agentId")));
                    }
                } else if (CLAIMED.equals(r.get("status")) && r.get("startedAt") instanceof LocalDateTime st
                    && st.plusSeconds(CLAIMED_TIMEOUT_SEC).isBefore(now)) {
                    int u = jdbc.update("UPDATE AGENT_UPGRADE SET STATUS='FAILED', FINISHED_AT=?, RESULT_MESSAGE=? WHERE UPGRADE_ID=? AND STATUS='CLAIMED'",
                        Rows.ts(now), "升级任务领取后超过 " + CLAIMED_TIMEOUT_SEC + "s 未回传结果（Agent 可能已失联或重启中）", r.get("upgradeId"));
                    if (u == 1) {
                        changed++;
                        audit.failure("agent.upgrade.timeout", "HOST", r.get("hostId"),
                            dl("upgradeId", r.get("upgradeId"), "agentId", r.get("agentId")));
                    }
                }
            } catch (RuntimeException e) {
                log.error("agent upgrade sweep failed upgradeId={}: {}", r.get("upgradeId"), e.getMessage());
            }
        }
        return changed;
    }

    private static Map<String, Object> dl(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) {
            m.put(String.valueOf(kv[i]), kv[i + 1]);
        }
        return m;
    }
}
