package com.southgrid.demx.service;

import com.southgrid.demx.common.ApiException;
import com.southgrid.demx.common.TimeService;
import com.southgrid.demx.config.DemxProperties;
import com.southgrid.demx.model.Models.AgentNode;
import com.southgrid.demx.model.Models.DbInstance;
import com.southgrid.demx.model.W3Models.CustomMonitorRequest;
import com.southgrid.demx.model.W3Models.CustomResultBatch;
import com.southgrid.demx.model.W3Models.CustomResultRequest;
import com.southgrid.demx.store.AgentStore;
import com.southgrid.demx.store.ConfigStore;
import com.southgrid.demx.store.OpsStore;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * W3.3 自定义监控：定义 CRUD、通过 configVersion 下发 Agent（不在命令表里每周期建行）、
 * Agent 专用结果端点入库（monitorId+executionId 幂等）、历史查询、脚本开关与审计。
 */
@Service
public class CustomMonitorService {
    private static final Logger log = LoggerFactory.getLogger(CustomMonitorService.class);
    public static final Set<String> TYPES = Set.of("SQL", "SCRIPT");
    public static final Set<String> TARGET_TYPES = Set.of("HOST", "DB");
    public static final Set<String> RESULT_STATUSES = Set.of("SUCCESS", "FAILED", "TIMEOUT", "ERROR");
    public static final int MAX_DEFINITION_CHARS = 4000;
    public static final int MAX_BATCH_RESULTS = 50;

    private final OpsStore ops;
    private final ConfigStore configs;
    private final AgentStore agents;
    private final PermissionService permissions;
    private final AuditService audit;
    private final SystemConfigProxy systemConfig;
    private final ConfigVersionBumper bbox;
    private final TimeService times;
    private final DemxProperties props;

    /** 增量的配置版本 bump 回调（AgentService 与 ConfigStore 共用 CONFIG_STATE）。 */
    public interface ConfigVersionBumper {
        long bump();
    }

    public CustomMonitorService(OpsStore ops, ConfigStore configs, AgentStore agents, PermissionService permissions,
                                AuditService audit, SystemConfigProxy systemConfig, TimeService times,
                                DemxProperties props) {
        this.ops = ops;
        this.configs = configs;
        this.agents = agents;
        this.permissions = permissions;
        this.audit = audit;
        this.systemConfig = systemConfig;
        this.times = times;
        this.props = props;
        this.bbox = () -> configs.bumpConfigVersion(times.now().truncatedTo(ChronoUnit.SECONDS));
    }

    private LocalDateTime now() {
        return times.now().truncatedTo(ChronoUnit.SECONDS);
    }

    private String actor() {
        PermissionService.CurrentUser u = permissions.current();
        return u == null ? "system" : u.username();
    }

    private Map<String, Object> view(Map<String, Object> row) {
        Map<String, Object> m = new LinkedHashMap<>(row);
        for (String k : List.of("createdAt", "updatedAt", "lastRunAt")) {
            if (m.get(k) instanceof LocalDateTime ldt) {
                m.put(k, times.iso(ldt));
            }
        }
        return m;
    }

    // ------------------------------------------------------------------ CRUD

    public Map<String, Object> list() {
        permissions.require(PermissionCatalog.CUSTOM_VIEW);
        Set<Long> vHosts = permissions.visibleHostIds();
        Set<Long> vDbs = permissions.visibleDbIds();
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> m : ops.listMonitors()) {
            String tt = String.valueOf(m.get("targetType"));
            long tid = ((Number) m.get("targetId")).longValue();
            Set<Long> scope = "HOST".equals(tt) ? vHosts : vDbs;
            if (scope == null || scope.contains(tid)) {
                items.add(view(m));
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("items", items);
        out.put("total", items.size());
        out.put("scriptEnabled", systemConfig.getInt("agent_script_enabled", 0) == 1);
        return out;
    }

    public Map<String, Object> get(long id) {
        Map<String, Object> m = requireMonitor(id);
        permissions.require(PermissionCatalog.CUSTOM_VIEW, String.valueOf(m.get("targetType")),
            ((Number) m.get("targetId")).longValue());
        return view(m);
    }

    private Map<String, Object> requireMonitor(long id) {
        Map<String, Object> m = ops.findMonitor(id);
        if (m == null) {
            throw ApiException.notFound("自定义监控不存在: " + id);
        }
        return m;
    }

    public Map<String, Object> create(CustomMonitorRequest req) {
        permissions.require(PermissionCatalog.CUSTOM_MANAGE);
        Validated v = validate(req, null);
        long id = ops.nextId();
        ops.insertMonitor(id, v.name, v.type, v.targetType, v.targetId, v.definition, v.intervalSec, v.timeoutMs,
            v.enabled, actor(), now());
        bbox.bump();
        audit.success("custom.monitor.create", "CUSTOM_MONITOR", id, detail(v));
        return get(id);
    }

    public Map<String, Object> update(long id, CustomMonitorRequest req) {
        permissions.require(PermissionCatalog.CUSTOM_MANAGE);
        Map<String, Object> old = requireMonitor(id);
        permissions.require(PermissionCatalog.CUSTOM_MANAGE, String.valueOf(old.get("targetType")),
            ((Number) old.get("targetId")).longValue());
        Validated v = validate(req, id);
        ops.updateMonitor(id, v.name, v.type, v.targetType, v.targetId, v.definition, v.intervalSec, v.timeoutMs,
            v.enabled, now());
        bbox.bump();
        audit.success("custom.monitor.update", "CUSTOM_MONITOR", id, detail(v));
        return get(id);
    }

    public Map<String, Object> delete(long id) {
        permissions.require(PermissionCatalog.CUSTOM_MANAGE);
        Map<String, Object> old = requireMonitor(id);
        permissions.require(PermissionCatalog.CUSTOM_MANAGE, String.valueOf(old.get("targetType")),
            ((Number) old.get("targetId")).longValue());
        ops.deleteMonitor(id);
        bbox.bump();
        audit.success("custom.monitor.delete", "CUSTOM_MONITOR", id,
            Map.of("name", String.valueOf(old.get("name"))));
        return Map.of("deleted", true, "id", id);
    }

    private Map<String, Object> detail(Validated v) {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("name", v.name);
        d.put("monitorType", v.type);
        d.put("targetType", v.targetType);
        d.put("targetId", v.targetId);
        d.put("intervalSec", v.intervalSec);
        d.put("timeoutMs", v.timeoutMs);
        d.put("definitionSha256", InspectionService.sha256Hex(v.definition.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        d.put("definitionLength", v.definition.length());
        return d;
    }

    private static final class Validated {
        String name;
        String type;
        String targetType;
        long targetId;
        String definition;
        int intervalSec;
        int timeoutMs;
        boolean enabled;
    }

    /** W3 整改：导入 dry-run 复用的校验（不写库）。 */
    public void validateForImport(CustomMonitorRequest req) {
        validate(req, null);
    }

    private Validated validate(CustomMonitorRequest req, Long excludeId) {
        if (req == null) {
            throw ApiException.badRequest("请求体不能为空");
        }
        String name = req.name() == null ? null : req.name().trim();
        if (name == null || name.isEmpty() || name.length() > 200) {
            throw ApiException.badRequest("名称必填且 <= 200 字符");
        }
        if (ops.monitorNameTaken(name, excludeId)) {
            throw ApiException.conflict("MONITOR_NAME_EXISTS", "自定义监控名称已存在: " + name);
        }
        String type = req.monitorType() == null ? null : req.monitorType().trim().toUpperCase(Locale.ROOT);
        if (type == null || !TYPES.contains(type)) {
            throw ApiException.badRequest("monitorType 只能是 SQL 或 SCRIPT");
        }
        String tt = req.targetType() == null ? null : req.targetType().trim().toUpperCase(Locale.ROOT);
        if (tt == null || !TARGET_TYPES.contains(tt)) {
            throw ApiException.badRequest("targetType 只能是 HOST 或 DB");
        }
        if (req.targetId() == null) {
            throw ApiException.badRequest("targetId 必填");
        }
        permissions.require(PermissionCatalog.CUSTOM_MANAGE, tt, req.targetId());
        String def = req.definition() == null ? null : req.definition().trim();
        if (def == null || def.isEmpty()) {
            throw ApiException.badRequest("definition 必填");
        }
        if (def.length() > MAX_DEFINITION_CHARS) {
            throw ApiException.badRequest("definition 过长（<= " + MAX_DEFINITION_CHARS + " 字符）");
        }
        if ("SQL".equals(type)) {
            DirectQueryExecutor.requireReadOnlySql(def, "definition");
            if ("HOST".equals(tt)) {
                throw ApiException.badRequest("SQL 类型自定义监控只能选择 DB 目标（Agent 使用平台下发的数据库凭据执行）");
            }
        } else {
            if (systemConfig.getInt("agent_script_enabled", 0) != 1) {
                throw ApiException.badRequest("SCRIPT_DISABLED", "脚本类自定义监控未开启（需管理员先置 agent_script_enabled=1）");
            }
            if (def.contains("\u0000")) {
                throw ApiException.badRequest("definition 含非法字符");
            }
        }
        int interval = req.intervalSec() == null ? 60 : req.intervalSec();
        if (interval < 10 || interval > 86400) {
            throw ApiException.badRequest("intervalSec 范围 10-86400");
        }
        int timeout = req.timeoutMs() == null ? 10000 : req.timeoutMs();
        if (timeout < 500 || timeout > 30000) {
            throw ApiException.badRequest("timeoutMs 范围 500-30000");
        }
        Validated v = new Validated();
        v.name = name;
        v.type = type;
        v.targetType = tt;
        v.targetId = req.targetId();
        v.definition = def;
        v.intervalSec = interval;
        v.timeoutMs = timeout;
        v.enabled = req.enabled() == null || req.enabled();
        return v;
    }

    // ------------------------------------------------------------------ agent config / results

    /** Agent 配置下发的监控列表：只含该 Agent 的主机及其 DB 上启用的定义（SQL 定义+DB 凭据由既有 databases 段提供）。 */
    public List<Map<String, Object>> listForAgent(String agentId) {
        List<Map<String, Object>> out = new ArrayList<>();
        List<DbInstance> dbs = new ArrayList<>();
        com.southgrid.demx.model.Models.Host host = agents.findHostByAgentId(agentId);
        if (host == null) {
            return out;
        }
        for (DbInstance d : configs.listDbsByHost(host.id())) {
            dbs.add(d);
        }
        boolean scriptsOn = systemConfig.getInt("agent_script_enabled", 0) == 1;
        for (Map<String, Object> m : ops.listEnabledMonitors()) {
            // W3 审计整改 P0-3：脚本开关关闭时不再向 Agent 下发 SCRIPT 定义（配置版本 bump 后立即生效）。
            if ("SCRIPT".equals(String.valueOf(m.get("monitorType"))) && !scriptsOn) {
                continue;
            }
            String tt = String.valueOf(m.get("targetType"));
            long tid = ((Number) m.get("targetId")).longValue();
            boolean inScope = "HOST".equals(tt) ? tid == host.id()
                : dbs.stream().anyMatch(d -> d.id() == tid);
            if (!inScope) {
                continue;
            }
            Map<String, Object> c = new LinkedHashMap<>();
            c.put("id", m.get("id"));
            c.put("name", m.get("name"));
            c.put("type", m.get("monitorType"));
            c.put("targetType", tt);
            c.put("targetId", tid);
            c.put("definition", m.get("definition"));
            c.put("intervalSec", m.get("intervalSec"));
            c.put("timeoutMs", m.get("timeoutMs"));
            c.put("version", m.get("version"));
            out.add(c);
        }
        return out;
    }

    public Map<String, Object> acceptResults(AgentNode agent, CustomResultBatch batch) {
        if (batch == null || batch.results() == null || batch.results().isEmpty()) {
            throw ApiException.badRequest("results 不能为空");
        }
        if (batch.results().size() > MAX_BATCH_RESULTS) {
            throw ApiException.badRequest("单次最多 " + MAX_BATCH_RESULTS + " 条自定义监控结果");
        }
        com.southgrid.demx.model.Models.Host host = agents.findHostByAgentId(agent.agentId());
        if (host == null) {
            throw ApiException.notFound("Agent 没有对应主机");
        }
        int accepted = 0, duplicate = 0, rejected = 0;
        List<Map<String, Object>> items = new ArrayList<>();
        for (CustomResultRequest r : batch.results()) {
            Map<String, Object> item = new LinkedHashMap<>();
            try {
                if (r == null) {
                    throw ApiException.badRequest("result 项为空");
                }
                long monitorId = parseMonitorId(r.monitorId());
                Map<String, Object> m = ops.findMonitor(monitorId);
                if (m == null) {
                    throw ApiException.notFound("监控不存在: " + monitorId);
                }
                String tt = String.valueOf(m.get("targetType"));
                long tid = ((Number) m.get("targetId")).longValue();
                boolean allowed = "HOST".equals(tt) ? tid == host.id()
                    : (configs.findDb(tid) != null && configs.findDb(tid).hostId() == host.id());
                if (!allowed) {
                    throw ApiException.forbidden("AGENT_SCOPE", "监控不属于该 Agent 的主机范围");
                }
                String execId = r.executionId() == null ? null : r.executionId().trim();
                if (execId == null || execId.isEmpty() || execId.length() > 64 || !execId.matches("[A-Za-z0-9_.:-]+")) {
                    throw ApiException.badRequest("executionId 必填且仅允许 [A-Za-z0-9_.:-]，长度 <= 64");
                }
                String status = r.status() == null ? "" : r.status().trim().toUpperCase(Locale.ROOT);
                if (!RESULT_STATUSES.contains(status)) {
                    throw ApiException.badRequest("status 只能是 SUCCESS/FAILED/TIMEOUT/ERROR");
                }
                String resultText = cut(r.resultText(), 4000);
                String errorText = cut(r.errorText(), 2000);
                if (resultText == null && "SUCCESS".equals(status)) {
                    resultText = "";
                }
                if (ops.findCustomRunByExecution(monitorId, execId) != null) {
                    duplicate++;
                    item.put("monitorId", monitorId);
                    item.put("executionId", execId);
                    item.put("duplicate", true);
                    items.add(item);
                    continue;
                }
                try {
                    ops.insertCustomRun(monitorId, execId, r.version(), ldt(r.startedAt()), ldt(r.finishedAt()), status,
                        r.value(), resultText, errorText, r.elapsedMs(), now());
                    ops.touchMonitorRun(monitorId, now());
                    accepted++;
                    item.put("monitorId", monitorId);
                    item.put("executionId", execId);
                    item.put("duplicate", false);
                } catch (org.springframework.dao.DuplicateKeyException dup) {
                    duplicate++;
                    item.put("monitorId", monitorId);
                    item.put("executionId", execId);
                    item.put("duplicate", true);
                }
                items.add(item);
            } catch (ApiException e) {
                rejected++;
                item.put("error", e.code());
                item.put("message", e.getMessage());
                items.add(item);
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("accepted", accepted);
        out.put("duplicate", duplicate);
        out.put("rejected", rejected);
        out.put("items", items);
        return out;
    }

    private static long parseMonitorId(String raw) {
        if (raw == null || raw.isBlank()) {
            throw ApiException.badRequest("monitorId 必填");
        }
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException e) {
            throw ApiException.badRequest("monitorId 必须是数字");
        }
    }

    private LocalDateTime ldt(Long epochMs) {
        if (epochMs == null || epochMs <= 0) {
            return null;
        }
        // W3 审计整改 P2：统一走 TimeService 时区（此前 ZoneId.systemDefault() 可能和平台时区不一致）。
        return LocalDateTime.ofInstant(java.time.Instant.ofEpochMilli(epochMs), times.zone());
    }

    private static String cut(String s, int max) {
        if (s == null) {
            return null;
        }
        return s.length() <= max ? s : s.substring(0, max);
    }

    public Map<String, Object> listRuns(Long monitorId, Integer limit) {
        permissions.require(PermissionCatalog.CUSTOM_VIEW);
        if (monitorId != null) {
            Map<String, Object> m = requireMonitor(monitorId);
            permissions.require(PermissionCatalog.CUSTOM_VIEW, String.valueOf(m.get("targetType")),
                ((Number) m.get("targetId")).longValue());
        }
        Set<Long> vHosts = permissions.visibleHostIds();
        Set<Long> vDbs = permissions.visibleDbIds();
        // W3 审计整改 P1：先在内存算出可见的 monitorId 集合，再下推到 SQL（而不是 SQL 先 limit 后过滤）。
        Set<Long> allowed = new LinkedHashSet<>();
        if (monitorId != null) {
            allowed.add(monitorId);
        } else {
            for (Map<String, Object> m : ops.listMonitors()) {
                String tt = String.valueOf(m.get("targetType"));
                long tid = ((Number) m.get("targetId")).longValue();
                Set<Long> scope = "HOST".equals(tt) ? vHosts : vDbs;
                if (scope == null || scope.contains(tid)) {
                    allowed.add(((Number) m.get("id")).longValue());
                }
            }
        }
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> r : ops.listCustomRuns(monitorId, allowed, limit)) {
            Map<String, Object> v = new LinkedHashMap<>(r);
            for (String k : List.of("startedAt", "finishedAt", "receivedAt")) {
                if (v.get(k) instanceof LocalDateTime ldt) {
                    v.put(k, times.iso(ldt));
                }
            }
            items.add(v);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("items", items);
        out.put("total", items.size());
        return out;
    }
}