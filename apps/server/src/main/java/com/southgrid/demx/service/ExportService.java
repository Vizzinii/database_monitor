package com.southgrid.demx.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.southgrid.demx.common.ApiException;
import com.southgrid.demx.common.TimeService;
import com.southgrid.demx.model.IdentityDtos.GrantDto;
import com.southgrid.demx.model.IdentityDtos.RoleRequest;
import com.southgrid.demx.model.W2Models.TemplateRequest;
import com.southgrid.demx.model.W2Models.TemplateRuleRequest;
import com.southgrid.demx.model.W3Models.CustomMonitorRequest;
import com.southgrid.demx.model.W3Models.InspectTemplateRequest;
import com.southgrid.demx.store.InspectStore;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.springframework.stereotype.Service;

/**
 * W3.6 导入导出与报表：列表 CSV（UTF-8 BOM、CSV 注入防护、权限过滤、导出审计）、
 * 配置包 JSON 导出/导入（不导出任何口令/密钥/令牌）；导入先 dry-run，只新增不覆盖既有安全配置。
 */
@Service
public class ExportService {
    private static final int MAX_AUDIT_EXPORT = 10000;
    /** W3 审计整改 P1：安全相关系统开关不允许通过配置导入改写（防静默覆盖安全配置）。 */
    private static final java.util.Set<String> SECURITY_SENSITIVE_CONFIG_KEYS =
        java.util.Set.of("agent_script_enabled", "agent_process_enabled", "agent_process_services",
            "api_token_max_ttl_sec", "api_token_default_ttl_sec");
    private static final int MAX_EVENT_EXPORT = 1000;

    private final PlatformService platform;
    private final AlertEngine alerts;
    private final AuditService audit;
    private final IdentityService identity;
    private final IdentityStoreReader identityReader;
    private final AlertPlatformService alertPlatform;
    private final CustomMonitorService customMonitors;
    private final SystemConfigService systemConfig;
    private final PermissionService permissions;
    private final TimeService times;
    private final ObjectMapper json;
    private final InspectionService inspections;
    private final InspectStore inspectStore;

    /** 读取角色列表的薄接口（IdentityService 已暴露 listRoles）。 */
    public interface IdentityStoreReader {
        List<?> roles();
    }

    public ExportService(PlatformService platform, AlertEngine alerts, AuditService audit,
                         IdentityService identity, AlertPlatformService alertPlatform,
                         CustomMonitorService customMonitors, SystemConfigService systemConfig,
                         PermissionService permissions, TimeService times, ObjectMapper json,
                         InspectionService inspections, InspectStore inspectStore) {
        this.platform = platform;
        this.alerts = alerts;
        this.audit = audit;
        this.identity = identity;
        this.identityReader = () -> identity.listRoles();
        this.alertPlatform = alertPlatform;
        this.customMonitors = customMonitors;
        this.systemConfig = systemConfig;
        this.permissions = permissions;
        this.times = times;
        this.json = json;
        this.inspections = inspections;
        this.inspectStore = inspectStore;
    }

    public record CsvFile(String filename, byte[] bytes) {
    }

    // ------------------------------------------------------------------ CSV export

    public CsvFile exportCsv(String kind) {
        String k = kind == null ? "" : kind.trim().toLowerCase(Locale.ROOT);
        permissions.require(PermissionCatalog.EXPORT);
        switch (k) {
            case "hosts":
                return hostsCsv();
            case "db-instances":
            case "databases":
                return dbsCsv();
            case "alert-events":
                return alertEventsCsv();
            case "audit-logs":
                return auditLogsCsv(null, null, null, null, null, null, null);
            case "inspection-runs":
                return inspectionRunsCsv();
            default:
                throw ApiException.badRequest("不支持的导出类型: " + kind + "（hosts/db-instances/alert-events/audit-logs/inspection-runs）");
        }
    }

    private CsvFile hostsCsv() {
        permissions.require(PermissionCatalog.HOST_VIEW);
        List<String[]> rows = new ArrayList<>();
        rows.add(new String[] {"id", "name", "status", "agentId", "os", "osVersion", "arch", "cpuCores",
            "memTotalMb", "diskTotalMb", "innerIp", "outerIp", "lastHeartbeatAt", "registeredAt"});
        for (Map<String, Object> h : platform.listHosts()) {
            rows.add(new String[] {v(h.get("id")), v(h.get("name")), v(h.get("status")), v(h.get("agentId")),
                v(h.get("os")), v(h.get("osVersion")), v(h.get("arch")), v(h.get("cpuCores")), v(h.get("memTotalMb")),
                v(h.get("diskTotalMb")), v(h.get("innerIp")), v(h.get("outerIp")), v(h.get("lastHeartbeatAt")),
                v(h.get("registeredAt"))});
        }
        audit.success("export.csv", "HOST", "hosts", Map.of("rows", rows.size() - 1));
        return csv("hosts", rows);
    }

    private CsvFile dbsCsv() {
        permissions.require(PermissionCatalog.DB_VIEW);
        List<String[]> rows = new ArrayList<>();
        rows.add(new String[] {"id", "name", "hostId", "host", "port", "dbType", "instanceName", "status",
            "enabled", "version", "lastSuccessAt", "lastReportAt", "description"});
        for (Map<String, Object> d : platform.listDbInstances(null)) {
            rows.add(new String[] {v(d.get("id")), v(d.get("name")), v(d.get("hostId")), v(d.get("host")),
                v(d.get("port")), v(d.get("dbType")), v(d.get("instanceName")), v(d.get("status")),
                v(d.get("enabled")), v(d.get("version")), v(d.get("lastSuccessAt")), v(d.get("lastReportAt")),
                v(d.get("description"))});
        }
        audit.success("export.csv", "DB", "db-instances", Map.of("rows", rows.size() - 1));
        return csv("db-instances", rows);
    }

    private CsvFile alertEventsCsv() {
        List<Map<String, Object>> events = alerts.listEvents(null, null, null, null, MAX_EVENT_EXPORT);
        List<String[]> rows = new ArrayList<>();
        rows.add(new String[] {"id", "ruleId", "ruleName", "resourceType", "resourceId", "status", "severity",
            "startedAt", "resolvedAt", "triggerValue", "lastValue", "message"});
        for (Map<String, Object> e : events) {
            rows.add(new String[] {v(e.get("id")), v(e.get("ruleId")), v(e.get("ruleName")), v(e.get("resourceType")),
                v(e.get("resourceId")), v(e.get("status")), v(e.get("severity")), v(e.get("startedAt")),
                v(e.get("resolvedAt")), v(e.get("triggerValue")), v(e.get("lastValue")), v(e.get("message"))});
        }
        audit.success("export.csv", "ALERT_EVENT", "alert-events", Map.of("rows", rows.size() - 1));
        return csv("alert-events", rows);
    }

    public CsvFile auditLogsCsv(String from, String to, Long userId, String action, String result,
                                String resourceType, String resourceId) {
        permissions.require(PermissionCatalog.EXPORT);
        permissions.require(PermissionCatalog.AUDIT_VIEW);
        List<String[]> rows = new ArrayList<>();
        rows.add(new String[] {"id", "eventTime", "actorUserId", "actorName", "action", "result", "resourceType",
            "resourceId", "requestId", "clientIp", "detailJson"});
        int page = 1;
        int size = 200;
        int exported = 0;
        while (exported < MAX_AUDIT_EXPORT) {
            Map<String, Object> q = audit.query(from, to, userId, action, result, resourceType, resourceId, page, size);
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> items = (List<Map<String, Object>>) q.get("items");
            if (items == null || items.isEmpty()) {
                break;
            }
            for (Map<String, Object> a : items) {
                rows.add(new String[] {v(a.get("id")), v(a.get("eventTime")), v(a.get("actorUserId")), v(a.get("actorName")),
                    v(a.get("action")), v(a.get("result")), v(a.get("resourceType")), v(a.get("resourceId")),
                    v(a.get("requestId")), v(a.get("clientIp")), v(a.get("detail"))});
                exported++;
                if (exported >= MAX_AUDIT_EXPORT) {
                    break;
                }
            }
            if (items.size() < size) {
                break;
            }
            page++;
        }
        audit.success("export.csv", "AUDIT_LOG", "audit-logs", Map.of("rows", exported));
        return csv("audit-logs", rows);
    }

    private CsvFile inspectionRunsCsv() {
        permissions.require(PermissionCatalog.EXPORT);
        permissions.require(PermissionCatalog.INSPECT_VIEW);
        Map<String, Object> listing = inspections.listRuns(null, null, 200);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> runs = (List<Map<String, Object>>) listing.get("items");
        List<String[]> rows = new ArrayList<>();
        rows.add(new String[] {"id", "planId", "templateName", "triggerType", "targetType", "targetId", "targetName",
            "status", "startedAt", "finishedAt", "totalItems", "passCount", "warnCount", "failCount", "errorCount",
            "summary"});
        for (Map<String, Object> r : runs) {
            rows.add(new String[] {v(r.get("id")), v(r.get("planId")), v(r.get("templateName")), v(r.get("triggerType")),
                v(r.get("targetType")), v(r.get("targetId")), v(r.get("targetName")), v(r.get("status")),
                v(r.get("startedAt")), v(r.get("finishedAt")), v(r.get("totalItems")), v(r.get("passCount")),
                v(r.get("warnCount")), v(r.get("failCount")), v(r.get("errorCount")), v(r.get("summary"))});
        }
        audit.success("export.csv", "INSPECT_RUN", "inspection-runs", Map.of("rows", rows.size() - 1));
        return csv("inspection-runs", rows);
    }

    private static String v(Object o) {
        return o == null ? "" : String.valueOf(o);
    }

    /** CSV cell: 防公式注入（= + - @ 开头加前导单引号）；全字段双引号转义；内嵌换行保留。 */
    public static String csvCell(String raw) {
        String s = raw == null ? "" : raw;
        if (!s.isEmpty()) {
            char c = s.charAt(0);
            if (c == '=' || c == '+' || c == '-' || c == '@' || c == '\t' || c == '\r') {
                s = "'" + s;
            }
        }
        return "\"" + s.replace("\"", "\"\"") + "\"";
    }

    private CsvFile csv(String base, List<String[]> rows) {
        StringBuilder sb = new StringBuilder();
        for (String[] row : rows) {
            for (int i = 0; i < row.length; i++) {
                if (i > 0) {
                    sb.append(',');
                }
                sb.append(csvCell(row[i]));
            }
            sb.append("\r\n");
        }
        byte[] body = sb.toString().getBytes(StandardCharsets.UTF_8);
        byte[] withBom = new byte[body.length + 3];
        withBom[0] = (byte) 0xEF;
        withBom[1] = (byte) 0xBB;
        withBom[2] = (byte) 0xBF;
        System.arraycopy(body, 0, withBom, 3, body.length);
        String stamp = times.now().format(java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"));
        return new CsvFile(base + "-" + stamp + ".csv", withBom);
    }

    // ------------------------------------------------------------------ config export

    public ObjectNode exportConfig() {
        permissions.requireSuperAdmin(PermissionCatalog.ROLE_MANAGE);
        ObjectNode out = json.createObjectNode();
        out.put("schema", "demx-config-v1");
        out.put("exportedAt", times.isoNow());
        ArrayNode roles = out.putArray("roles");
        for (Object role : identityReader.roles()) {
            com.southgrid.demx.model.IdentityDtos.RoleView r = (com.southgrid.demx.model.IdentityDtos.RoleView) role;
            ObjectNode rn = roles.addObject();
            rn.put("code", r.code());
            rn.put("name", r.name());
            rn.put("description", r.description());
            ArrayNode perms = rn.putArray("permissions");
            for (String p : r.permissions()) {
                perms.add(p);
            }
            ArrayNode grants = rn.putArray("grants");
            for (GrantDto g : r.grants()) {
                ObjectNode gn = grants.addObject();
                gn.put("resourceType", g.resourceType());
                gn.put("resourceId", g.resourceId());
            }
            rn.put("builtin", r.builtin());
        }
        ArrayNode templates = out.putArray("alertTemplates");
        List<Map<String, Object>> templateItems = alertPlatform.listTemplates();
        if (templateItems != null) {
            for (Object o : templateItems) {
                if (o instanceof Map<?, ?> tm) {
                    Object id = tm.get("id");
                    if (id instanceof Number n) {
                        Map<String, Object> full = alertPlatform.getTemplate(n.longValue());
                        ObjectNode tn = json.valueToTree(full);
                        templates.add(tn);
                    }
                }
            }
        }
        ArrayNode monitors = out.putArray("customMonitors");
        Map<String, Object> ml = customMonitors.list();
        if (ml.get("items") instanceof List<?> list) {
            for (Object o : list) {
                if (o instanceof Map<?, ?> mm) {
                    ObjectNode mn = monitors.addObject();
                    mn.put("name", String.valueOf(mm.get("name")));
                    mn.put("monitorType", String.valueOf(mm.get("monitorType")));
                    mn.put("targetType", String.valueOf(mm.get("targetType")));
                    mn.put("targetId", ((Number) mm.get("targetId")).longValue());
                    mn.put("definition", String.valueOf(mm.get("definition")));
                    mn.put("intervalSec", ((Number) mm.get("intervalSec")).intValue());
                    mn.put("timeoutMs", ((Number) mm.get("timeoutMs")).intValue());
                    mn.put("enabled", Boolean.TRUE.equals(mm.get("enabled")));
                }
            }
        }
        ArrayNode cfg = out.putArray("systemConfig");
        for (Map<String, Object> c : systemConfig.list()) {
            if (Boolean.TRUE.equals(c.get("masked")) || "service_key".equals(c.get("configKey"))) {
                continue;
            }
            ObjectNode cn = cfg.addObject();
            cn.put("key", String.valueOf(c.get("configKey")));
            cn.put("value", String.valueOf(c.get("configValue")));
        }
        audit.success("config.export", "CONFIG", "demx-config-v1", Map.of("roles", roles.size(),
            "alertTemplates", templates.size(), "customMonitors", monitors.size(), "systemConfig", cfg.size()));
        return out;
    }

    // ------------------------------------------------------------------ config import

    public Map<String, Object> importConfig(JsonNode bundle, boolean dryRun) {
        permissions.requireSuperAdmin(PermissionCatalog.ROLE_MANAGE);
        if (bundle == null || !bundle.isObject()) {
            throw ApiException.badRequest("导入内容必须是 JSON 对象");
        }
        String schema = bundle.path("schema").asText("");
        if (!"demx-config-v1".equals(schema)) {
            throw ApiException.badRequest("不支持的配置包 schema: " + (schema.isEmpty() ? "(缺失)" : schema));
        }
        List<Map<String, Object>> actions = new ArrayList<>();
        int created = 0, skipped = 0, rejected = 0;

        // roles (no users / no passwords)
        JsonNode roles = bundle.path("roles");
        if (roles.isArray()) {
            for (JsonNode rn : roles) {
                String code = rn.path("code").asText("");
                Map<String, Object> act = new LinkedHashMap<>();
                act.put("kind", "role");
                act.put("code", code);
                try {
                    // W3 审计整改 P1：dryRun 也执行同样的校验（此前在校验前就 wouldCreate，坏包 rejected=0）。
                    List<String> perms = new ArrayList<>();
                    for (JsonNode p : rn.path("permissions")) {
                        if (!PermissionCatalog.exists(p.asText())) {
                            throw ApiException.badRequest("未知权限点: " + p.asText());
                        }
                        perms.add(p.asText());
                    }
                    List<GrantDto> grants = new ArrayList<>();
                    for (JsonNode g : rn.path("grants")) {
                        Long rid = g.path("resourceId").asLong(0);
                        if (rid <= 0) {
                            throw ApiException.badRequest("grant resourceId 不合法");
                        }
                        String gt = g.path("resourceType").asText("").trim().toUpperCase(Locale.ROOT);
                        if (!List.of("HOST", "DB", "PROCESS", "RESOURCE_GROUP").contains(gt)) {
                            throw ApiException.badRequest("grant resourceType 不合法: " + gt);
                        }
                        grants.add(new GrantDto(gt, rid));
                    }
                    RoleRequest rr = new RoleRequest(code, rn.path("name").asText(code),
                        rn.path("description").asText(null), perms, grants);
                    boolean exists = identity.listRoles().stream().anyMatch(r -> code.equals(r.code()));
                    if (exists || rn.path("builtin").asBoolean(false)) {
                        act.put("status", "skipped");
                        act.put("reason", "角色已存在（不覆盖）");
                        skipped++;
                    } else if (dryRun) {
                        act.put("status", "wouldCreate");
                        act.put("validated", true);
                        created++;
                    } else {
                        identity.createRole(rr);
                        act.put("status", "created");
                        created++;
                    }
                } catch (ApiException e) {
                    act.put("status", "rejected");
                    act.put("reason", e.getMessage());
                    rejected++;
                }
                actions.add(act);
            }
        }

        // alert templates (only create new names; skip existing; rules imported as part of template)
        JsonNode templates = bundle.path("alertTemplates");
        if (templates.isArray()) {
            for (JsonNode tn : templates) {
                String name = tn.path("name").asText("");
                Map<String, Object> act = new LinkedHashMap<>();
                act.put("kind", "alertTemplate");
                act.put("name", name);
                try {
                    List<TemplateRuleRequest> rules = new ArrayList<>();
                    for (JsonNode r : tn.path("rules")) {
                        rules.add(new TemplateRuleRequest(null, r.path("metric").asText(),
                            r.path("compareOp").asText(), r.path("thresholdValue").isMissingNode() ? null
                            : r.path("thresholdValue").asDouble(), r.path("windowSec").asInt(0),
                            r.path("aggFunc").asText("last"), r.path("consecutiveTimes").asInt(1),
                            r.path("durationSec").asInt(0), r.path("severity").asText("WARN"),
                            r.path("enabled").asBoolean(true), r.path("description").asText(null)));
                    }
                    TemplateRequest tr = new TemplateRequest(name, tn.path("description").asText(null),
                        tn.path("enabled").asBoolean(true), rules);
                    alertPlatform.validateTemplateForImport(tr);
                    boolean exists = alertPlatform.listTemplates().stream()
                        .anyMatch(t -> name.equals(String.valueOf(t.get("name"))));
                    if (exists) {
                        act.put("status", "skipped");
                        act.put("reason", "告警模板已存在（不覆盖）");
                        skipped++;
                    } else if (dryRun) {
                        act.put("status", "wouldCreate");
                        act.put("validated", true);
                        created++;
                    } else {
                        alertPlatform.createTemplate(tr);
                        act.put("status", "created");
                        created++;
                    }
                } catch (ApiException e) {
                    act.put("status", "rejected");
                    act.put("reason", e.getMessage());
                    rejected++;
                }
                actions.add(act);
            }
        }

        // custom monitors
        JsonNode monitors = bundle.path("customMonitors");
        if (monitors.isArray()) {
            for (JsonNode mn : monitors) {
                String name = mn.path("name").asText("");
                Map<String, Object> act = new LinkedHashMap<>();
                act.put("kind", "customMonitor");
                act.put("name", name);
                try {
                    CustomMonitorRequest cmr = new CustomMonitorRequest(name, mn.path("monitorType").asText(),
                        mn.path("targetType").asText(), mn.path("targetId").asLong(), mn.path("definition").asText(),
                        mn.path("intervalSec").asInt(60), mn.path("timeoutMs").asInt(10000),
                        mn.path("enabled").asBoolean(true));
                    Object citems = customMonitors.list().get("items");
                    boolean exists = citems instanceof List<?> clist && clist.stream()
                        .anyMatch(m -> m instanceof Map<?, ?> mm && name.equals(String.valueOf(mm.get("name"))));
                    if (exists) {
                        act.put("status", "skipped");
                        act.put("reason", "自定义监控已存在（不覆盖）");
                        skipped++;
                    } else if (dryRun) {
                        customMonitors.validateForImport(cmr);
                        act.put("status", "wouldCreate");
                        act.put("validated", true);
                        created++;
                    } else {
                        customMonitors.create(cmr);
                        act.put("status", "created");
                        created++;
                    }
                } catch (ApiException e) {
                    act.put("status", "rejected");
                    act.put("reason", e.getMessage());
                    rejected++;
                }
                actions.add(act);
            }
        }

        // system config: only whitelist non-secret keys, validated via SystemConfigService.validateValue
        JsonNode cfgs = bundle.path("systemConfig");
        if (cfgs.isArray()) {
            for (JsonNode cn : cfgs) {
                String key = cn.path("key").asText("");
                Map<String, Object> act = new LinkedHashMap<>();
                act.put("kind", "systemConfig");
                act.put("key", key);
                try {
                    // W3 审计整改 P1：用 masked 标志识别秘密项（不靠键名猜测）；安全相关开关不允许导入改写。
                    if (systemConfig.isMaskedKey(key) || "service_key".equals(key)) {
                        throw ApiException.badRequest("配置包不得包含密钥项: " + key);
                    }
                    if (!systemConfig.isKnownKey(key)) {
                        throw ApiException.badRequest("未知系统配置键: " + key);
                    }
                    String incoming = cn.path("value").asText("");
                    systemConfig.validateValue(key, incoming);
                    String current = systemConfig.effectiveValue(key);
                    if (current != null && current.equals(incoming)) {
                        act.put("status", "skipped");
                        act.put("reason", "值相同");
                        skipped++;
                    } else if (SECURITY_SENSITIVE_CONFIG_KEYS.contains(key)) {
                        throw ApiException.badRequest("安全相关配置不允许通过导入修改（请由管理员在系统配置页显式修改）: "
                            + key);
                    } else if (dryRun) {
                        act.put("status", "wouldUpdate");
                        act.put("validated", true);
                        created++;
                    } else {
                        systemConfig.update(key, new com.southgrid.demx.model.Models.SystemConfigUpdateRequest(incoming));
                        act.put("status", "updated");
                        created++;
                    }
                } catch (ApiException e) {
                    act.put("status", "rejected");
                    act.put("reason", e.getMessage());
                    rejected++;
                }
                actions.add(act);
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("dryRun", dryRun);
        out.put("schema", schema);
        out.put("created", created);
        out.put("skipped", skipped);
        out.put("rejected", rejected);
        out.put("actions", actions);
        if (!dryRun) {
            audit.success("config.import", "CONFIG", "demx-config-v1", Map.of("created", created, "skipped", skipped,
                "rejected", rejected));
        }
        return out;
    }
}
