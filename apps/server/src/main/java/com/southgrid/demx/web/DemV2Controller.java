package com.southgrid.demx.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.southgrid.demx.common.ApiException;
import com.southgrid.demx.common.TimeService;
import com.southgrid.demx.common.WebRequestContext;
import com.southgrid.demx.model.Models.SystemConfigUpdateRequest;
import com.southgrid.demx.model.MetricQueryDtos.MetricQueryResponse;
import com.southgrid.demx.model.MetricQueryDtos.MetricPoint;
import com.southgrid.demx.model.IdentityDtos.RoleView;
import com.southgrid.demx.model.IdentityDtos.UserView;
import com.southgrid.demx.model.IdentityDtos.UserCreateRequest;
import com.southgrid.demx.model.IdentityDtos.UserUpdateRequest;
import com.southgrid.demx.model.IdentityDtos.ResetPasswordRequest;
import com.southgrid.demx.model.W2Models.AlertConfigRequest;
import com.southgrid.demx.model.W2Models.EventActionRequest;
import com.southgrid.demx.model.W2Models.TemplateRequest;
import com.southgrid.demx.model.W2Models.TemplateRuleRequest;
import com.southgrid.demx.model.Models.DbInstanceRequest;
import com.southgrid.demx.model.MetricCatalog;
import com.southgrid.demx.service.ApiTokenService;
import com.southgrid.demx.service.AuditService;
import com.southgrid.demx.service.AuthContext;
import com.southgrid.demx.service.CustomMonitorService;
import com.southgrid.demx.service.DeepSnapshotService;
import com.southgrid.demx.service.IdentityService;
import com.southgrid.demx.service.MetricQueryService;
import com.southgrid.demx.service.NotificationService;
import com.southgrid.demx.service.PermissionCatalog;
import com.southgrid.demx.service.PermissionService;
import com.southgrid.demx.service.PlatformService;
import com.southgrid.demx.service.ResourcePackageService;
import com.southgrid.demx.service.SystemConfigService;
import com.southgrid.demx.service.AlertPlatformService;
import com.southgrid.demx.service.AlertEngine;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * W3.7 DEM API v2 兼容层（P0 域）。入口：POST /api/v2/{domain}?action=...，token 请求头鉴权
 * （不使用浏览器 Cookie/CSRF）。统一响应 {data,successful,timestamp,duration,status,message} +
 * X-Api-Stage 响应头。已实现动作调用现有 service；未实现/实验动作返回 501 且 successful=false，
 * 不伪造成功。兼容矩阵见 docs/api/dem-v2-matrix.md。
 */
@RestController
@RequestMapping("/api/v2")
public class DemV2Controller {
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(DemV2Controller.class);
    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private final ApiTokenService tokens;
    private final PlatformService platform;
    private final MetricQueryService metricQuery;
    private final DeepSnapshotService deepSnapshots;
    private final AlertPlatformService alertPlatform;
    private final AlertEngine alerts;
    private final AuditService audit;
    private final IdentityService identity;
    private final SystemConfigService systemConfig;
    private final ResourcePackageService packages;
    private final CustomMonitorService customMonitors;
    private final NotificationService notifications;
    private final PermissionService permissions;
    private final TimeService times;
    private final ObjectMapper json;

    public DemV2Controller(ApiTokenService tokens, PlatformService platform, MetricQueryService metricQuery,
                           DeepSnapshotService deepSnapshots, AlertPlatformService alertPlatform, AlertEngine alerts,
                           AuditService audit, IdentityService identity, SystemConfigService systemConfig,
                           ResourcePackageService packages, CustomMonitorService customMonitors,
                           NotificationService notifications, PermissionService permissions, TimeService times,
                           ObjectMapper json) {
        this.tokens = tokens;
        this.platform = platform;
        this.metricQuery = metricQuery;
        this.deepSnapshots = deepSnapshots;
        this.alertPlatform = alertPlatform;
        this.alerts = alerts;
        this.audit = audit;
        this.identity = identity;
        this.systemConfig = systemConfig;
        this.packages = packages;
        this.customMonitors = customMonitors;
        this.notifications = notifications;
        this.permissions = permissions;
        this.times = times;
        this.json = json;
    }

    /** 已实现 P0 动作（domain:action）→ 响应头阶段。 */
    private static final Map<String, String> IMPLEMENTED = new LinkedHashMap<>();

    static {
        for (String a : List.of("getToken", "encrypt", "getSYSConfig", "modifySYSConfig")) {
            IMPLEMENTED.put("sysconfig:" + a, "GA");
        }
        IMPLEMENTED.put("sysstat:getSYSStatus", "GA");
        for (String a : List.of("getMainframes", "getMainframe", "getDatabases", "getDatabase", "getMetricGroups",
            "getMetrics", "getDatabaseSqlStatistic")) {
            IMPLEMENTED.put("resource:" + a, "GA");
        }
        for (String a : List.of("getAlertRuleGroups", "getAlertRuleGroup", "getAlertRuleItems", "getAlertHistories",
            "getAlertHistory")) {
            IMPLEMENTED.put("alert:" + a, "GA");
        }
        IMPLEMENTED.put("audit:getAuditRecords", "GA");
        // W3 审计整改 P0-5：getAuditRecord（按 ID 精确查询）未实现 → 不标 GA、不进入 IMPLEMENTED，统一走 501。

        IMPLEMENTED.put("user:getUsers", "GA");
        IMPLEMENTED.put("user:getUser", "GA");
        IMPLEMENTED.put("role:getRoles", "GA");
        IMPLEMENTED.put("role:getRole", "GA");
        IMPLEMENTED.put("resource_pkg:getResourcePkgs", "GA");
        IMPLEMENTED.put("resource_pkg:getResourcePkg", "GA");
        IMPLEMENTED.put("resource_pkg:deleteResourcePkgs", "GA");
        IMPLEMENTED.put("ud_sql:getUdSqls", "GA");
        IMPLEMENTED.put("ud_sql:getUdSql", "GA");
        IMPLEMENTED.put("ud_script:getUdScripts", "GA");
        IMPLEMENTED.put("ud_script:getUdScript", "GA");
        // ---- W4.5 收口（2026-12-20）：在既有 service 能力内补齐的 GA 动作；逐项依据见 docs/api/dem-v2-matrix.md
        IMPLEMENTED.put("audit:getAuditRecord", "GA");
        for (String a : List.of("getDatabaseSqls", "getDmIni", "deleteMainframe", "createDatabase", "modifyDatabase",
            "deleteDatabase")) {
            IMPLEMENTED.put("resource:" + a, "GA");
        }
        for (String a : List.of("getAlertConfigs", "getAlertConfig", "setAlertEnable", "markAlertHistories",
            "getAlertNotifications", "createAlertRuleGroup", "modifyAlertRuleGroup", "deleteAlertRuleGroups",
            "addAlertRulesForGroup", "removeAlertRulesFromGroup")) {
            IMPLEMENTED.put("alert:" + a, "GA");
        }
        IMPLEMENTED.put("ud_sql:deleteUdSqls", "GA");
        IMPLEMENTED.put("ud_script:deleteUdScripts", "GA");
        IMPLEMENTED.put("user:createUser", "GA");
        IMPLEMENTED.put("user:modifyUser", "GA");
    }

    /** 测试/盘点用只读视图：IMPLEMENTED 的 domain:action → X-Api-Stage。 */
    static Map<String, String> implementedActions() {
        return java.util.Collections.unmodifiableMap(IMPLEMENTED);
    }

    /** 测试/盘点用只读视图：官方文档出现过、已知的 action 名。 */
    static Set<String> knownActionNames() {
        return KNOWN_ACTIONS;
    }

    private static final Set<String> NO_AUTH_ACTIONS = Set.of("getToken", "encrypt");

    /** W3 整改：官方文档出现过的 domain 白名单；未知 domain 返回 400 INVALID_DOMAIN（不是 501）。 */
    private static final Set<String> DOMAINS = Set.of("sysconfig", "sysstat", "resource", "alert", "audit", "user",
        "role", "resource_pkg", "ud_sql", "ud_script", "development", "deploy", "base");

    /** 官方文档出现过的 action 名（不在 IMPLEMENTED 的返回 501；完全未知 action 返回 400）。 */
    private static final Set<String> KNOWN_ACTIONS = Set.of(
        "modifyCurrentUser", "getServerConnections", "getServerConnection", "createServerConnection",
        "modifyServerConnection", "deleteServerConnections", "getDatabaseUsers", "getDatabaseUser",
        "createDatabaseUser", "modifyDatabaseUserPassword", "modifyDatabaseUserPrivilege", "resetDatabaseUserPrivilege",
        "deleteDatabaseUser", "getObjectDDL", "executeSelect", "executeDDL", "executeDDLAsync", "querySqlAsyncTask",
        "cancelSqlAsyncTask", "getAlertRuleItems", "getAlertRuleGroups", "getAlertRuleGroup", "createAlertRuleGroup",
        "modifyAlertRuleGroup", "deleteAlertRuleGroups", "addAlertRulesForGroup", "removeAlertRulesFromGroup",
        "getAlertConfigs", "getAlertConfig", "createAlertConfig", "modifyAlertConfig", "deleteAlertConfigs",
        "addAlertRulesForConfig", "removeAlertRulesFromConfig", "addApplyRuleGroups", "removeApplyRuleGroups",
        "getAlertHistories", "getAlertHistory", "markAlertHistories", "getAlertNotifications", "setAlertEnable",
        "setMailNotifyEnable", "setCustomNotifyEnable", "addNotificationUsers", "removeNotificationUsers",
        "addApplyResources", "removeApplyResources", "getAuditRecords", "getAuditRecord", "getMainframes",
        "getMainframe", "deleteMainframe", "setMainframesNetCfg", "getDatabaseNodes", "getDatabases", "getDatabase",
        "getCluster", "createDatabase", "modifyDatabase", "deleteDatabase", "createCluster", "modifyCluster",
        "deleteCluster", "getMetricGroups", "getMetrics", "getTopMetricGroups", "getTopMetrics",
        "getDatabaseSqlStatistic", "getDatabaseSqls", "getDmIni", "getIniFileContent", "getResourcePkgs",
        "getResourcePkg", "deleteResourcePkgs", "getUdScripts", "getUdScript", "deleteUdScripts", "getUdSqls",
        "getUdSql", "deleteUdSqls", "deployDatabases", "startDatabases", "stopDatabases", "modifyInis",
        "redeployDatabases", "undeployDatabases", "getRoles", "getRole", "createRole", "modifyRole", "deleteRoles",
        "getDemModules", "getSYSObjectGrants", "addSYSObjectGrants", "deleteSYSObjectGrants", "getUsers", "getUser",
        "createUser", "modifyUser", "deleteUsers", "getSsoUsers", "getSsoUser", "createSsoUser", "modifySsoUser",
        "deleteSsoUsers", "encrypt", "getToken", "getSYSConfig", "modifySYSConfig", "getSYSStatus");

    @PostMapping("/{domain}")
    public ResponseEntity<Map<String, Object>> call(@PathVariable String domain,
                                                    @RequestParam Map<String, String> queryParams,
                                                    @RequestHeader(value = "token", required = false) String token,
                                                    @RequestBody(required = false) JsonNode body) {
        long start = System.nanoTime();
        String action = queryParams.getOrDefault("action", "").trim();
        Map<String, Object> params = new LinkedHashMap<>(queryParams);
        if (body != null && body.isObject()) {
            body.fields().forEachRemaining(e -> {
                JsonNode v = e.getValue();
                if (v.isNull()) {
                    // W3 审计整改 P0-5：JSON null 不能 asText() 成字符串 "null"（会破坏可选筛选/整型解析）。
                    return;
                }
                if (!v.isContainerNode()) {
                    params.put(e.getKey(), v.asText());
                } else if (!params.containsKey(e.getKey())) {
                    params.put("__body_" + e.getKey(), v);
                }
            });
        }
        String domLower = domain.toLowerCase(Locale.ROOT);
            if (!DOMAINS.contains(domLower)) {
                return envelope(HttpStatus.BAD_REQUEST, "INVALID_DOMAIN", "未知 domain: " + domain, null, "-", start);
            }
            String key = domLower + ":" + action;
        String stage = IMPLEMENTED.get(key);
        boolean authSet = false;
        String previousRequestId = null;
        try {
            if (action.isEmpty()) {
                return envelope(HttpStatus.BAD_REQUEST, "INVALID_ACTION", "缺少 action 参数", null, "-", start);
            }
            if (!KNOWN_ACTIONS.contains(action) && stage == null) {
                return envelope(HttpStatus.BAD_REQUEST, "UNKNOWN_ACTION", "未知 action: " + action, null, "-", start);
            }
            if (stage == null) {
                return envelope(HttpStatus.NOT_IMPLEMENTED, "NOT_IMPLEMENTED",
                    "action " + action + " 未在本平台 DEM API v2 兼容层实现（不支持，不返回伪成功）", null, "-", start);
            }
            if (NO_AUTH_ACTIONS.contains(action)) {
                if (!"sysconfig".equalsIgnoreCase(domain)) {
                    return envelope(HttpStatus.BAD_REQUEST, "INVALID_DOMAIN", "该 action 只能从 sysconfig 域调用", null,
                        stage, start);
                }
                Map<String, Object> data;
                if ("encrypt".equals(action)) {
                    data = null;
                    Map<String, Object> env = base(HttpStatus.OK, null, "successful", start, stage);
                    env.put("data", tokens.encryptForApi(params.get("content") == null ? null : String.valueOf(params.get("content"))));
                    return ResponseEntity.status(HttpStatus.OK).header("X-Api-Stage", stage).body(env);
                }
                Long ttl = parseLongOrNull(params.get("validTime"), "validTime");
                var issued = tokens.issue(params.get("demUser") == null ? null : String.valueOf(params.get("demUser")),
                    params.get("demPwd") == null ? null : String.valueOf(params.get("demPwd")), ttl);
                Map<String, Object> env = base(HttpStatus.OK, null, "successful", start, stage);
                env.put("data", issued.token());
                return ResponseEntity.status(HttpStatus.OK).header("X-Api-Stage", stage).body(env);
            }
            // ---- token auth (no browser cookie / CSRF)
            ApiTokenService.ValidatedToken vt = tokens.validate(token);
            if (vt == null) {
                return envelope(HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED", "token 缺失、无效、已过期或已吊销", null,
                    stage, start);
            }
            AuthContext.set(new AuthContext.Session(vt.user(), -vt.tokenId(), null));
            authSet = true;
            WebRequestContext.Meta prev = WebRequestContext.get();
            previousRequestId = prev == null ? null : prev.requestId();
            if (prev == null) {
                String rid = UUID.randomUUID().toString();
                WebRequestContext.set(rid, null);
            }
            Object data = dispatch(domain.toLowerCase(Locale.ROOT), action, params, body);
            Map<String, Object> env = base(HttpStatus.OK, null, "successful", start, stage);
            env.put("data", data);
            return ResponseEntity.status(HttpStatus.OK).header("X-Api-Stage", stage).body(env);
        } catch (ApiException e) {
            return envelope(e.status(), e.code(), e.getMessage(), null, stage == null ? "-" : stage, start);
        } catch (RuntimeException e) {
            // 记录异常类型和堆栈便于排障（不把异常消息回传客户端，避免泄漏内部细节/敏感值）。
            log.error("DEM API v2 action failed domain={} action={} type={}", domain, action,
                e.getClass().getSimpleName(), e);
            return envelope(HttpStatus.INTERNAL_SERVER_ERROR, "INTERNAL_ERROR", "服务端处理失败", null,
                stage == null ? "-" : stage, start);
        } finally {
            if (authSet) {
                AuthContext.clear();
            }
            if (previousRequestId == null) {
                WebRequestContext.clear();
            }
        }
    }

    // ------------------------------------------------------------------ envelope

    private Map<String, Object> base(HttpStatus status, Object unused, String unused2, long start, String stage) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("successful", true);
        m.put("timestamp", times.now().format(TS));
        m.put("duration", (int) Math.max(0, (System.nanoTime() - start) / 1_000_000L));
        m.put("status", status.value());
        m.put("message", "success");
        m.put("data", null);
        return m;
    }

    private ResponseEntity<Map<String, Object>> envelope(HttpStatus status, String code, String message, Object data,
                                                         String stage, long start) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("data", data);
        m.put("successful", status.is2xxSuccessful());
        m.put("timestamp", times.now().format(TS));
        m.put("duration", (int) Math.max(0, (System.nanoTime() - start) / 1_000_000L));
        m.put("status", status.value());
        m.put("message", message == null ? "" : message);
        if (!status.is2xxSuccessful()) {
            m.put("code", code);
        }
        return ResponseEntity.status(status).header("X-Api-Stage", stage == null ? "-" : stage).body(m);
    }

    // ------------------------------------------------------------------ dispatch

    private Object dispatch(String domain, String action, Map<String, Object> p, JsonNode body) {
        return switch (domain) {
            case "sysconfig" -> sysconfig(action, p, body);
            case "sysstat" -> sysstat(action);
            case "resource" -> resource(action, p);
            case "alert" -> alert(action, p, body);
            case "audit" -> audit(action, p);
            case "user" -> user(action, p);
            case "role" -> role(action, p);
            case "resource_pkg" -> resourcePkg(action, p);
            case "ud_sql" -> ud(action, p, "SQL");
            case "ud_script" -> ud(action, p, "SCRIPT");
            default -> throw new ApiException(HttpStatus.NOT_IMPLEMENTED, "NOT_IMPLEMENTED",
                "domain 未在 W3 兼容层实现: " + domain);
        };
    }

    private Object sysconfig(String action, Map<String, Object> p, JsonNode body) {
        return switch (action) {
            case "getSYSConfig" -> {
                permissions.require(PermissionCatalog.SYSTEM_CONFIG);
                String keyword = p.get("keyword") == null ? null : String.valueOf(p.get("keyword")).toLowerCase(Locale.ROOT);
                List<Map<String, Object>> out = new ArrayList<>();
                for (Map<String, Object> c : systemConfig.list()) {
                    String name = String.valueOf(c.get("configKey"));
                    String desc = c.get("description") == null ? "" : String.valueOf(c.get("description"));
                    if (keyword != null && !keyword.isBlank() && !name.toLowerCase(Locale.ROOT).contains(keyword)
                        && !desc.toLowerCase(Locale.ROOT).contains(keyword)) {
                        continue;
                    }
                    Map<String, Object> it = new LinkedHashMap<>();
                    it.put("group", c.get("group"));
                    it.put("name", name);
                    it.put("value", String.valueOf(c.get("configValue")));
                    it.put("desc", desc);
                    out.add(it);
                }
                yield out;
            }
            case "modifySYSConfig" -> {
                permissions.require(PermissionCatalog.SYSTEM_CONFIG);
                if (body == null || !body.isArray() || body.isEmpty()) {
                    throw ApiException.badRequest("请求体必须是非空数组 [{name,value}]");
                }
                int n = 0;
                for (JsonNode it : body) {
                    String name = it.path("name").asText("");
                    if (name.isBlank()) {
                        throw ApiException.badRequest("配置项 name 必填");
                    }
                    systemConfig.update(name, new SystemConfigUpdateRequest(it.path("value").asText(null)));
                    n++;
                }
                yield Map.of("updated", n);
            }
            default -> throw new ApiException(HttpStatus.NOT_IMPLEMENTED, "NOT_IMPLEMENTED", "action 未实现");
        };
    }

    private Object sysstat(String action) {
        permissions.requireSuperAdmin(PermissionCatalog.SYSTEM_CONFIG);
        Runtime rt = Runtime.getRuntime();
        long pid = ProcessHandle.current().pid();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("pid", pid);
        m.put("startTime", System.currentTimeMillis() - java.lang.management.ManagementFactory.getRuntimeMXBean().getUptime());
        m.put("startUser", System.getProperty("user.name"));
        java.lang.management.OperatingSystemMXBean osb = java.lang.management.ManagementFactory.getOperatingSystemMXBean();
        // W3 审计整改 P1：getProcessCpuLoad() 不可用时返回负数 → 输出 null（未知），不伪造成 0。
        Double cpuPct = null;
        if (osb instanceof com.sun.management.OperatingSystemMXBean c) {
            double load = c.getProcessCpuLoad();
            if (load >= 0) {
                cpuPct = load * 100;
            }
        }
        m.put("cpuPercent", cpuPct);
        m.put("memPercent", osb instanceof com.sun.management.OperatingSystemMXBean c2
            ? (rt.totalMemory() - rt.freeMemory()) * 100.0 / Math.max(1, c2.getTotalMemorySize()) : null);
        m.put("rss", osb instanceof com.sun.management.OperatingSystemMXBean c3 ? c3.getCommittedVirtualMemorySize() : null);
        m.put("threads", Thread.activeCount());
        m.put("sessionCount", null);
        m.put("sessionPoolStats", List.of());
        m.put("fillTime", System.currentTimeMillis());
        m.put("note", "仅返回本平台可真实测量的字段；未采集字段为 null，不伪造数值");
        return m;
    }

    private Object resource(String action, Map<String, Object> p) {
        return switch (action) {
            case "getMainframes" -> {
                permissions.require(PermissionCatalog.HOST_VIEW);
                List<Map<String, Object>> out = new ArrayList<>();
                String keyword = lower(p.get("keyword"));
                Set<String> statusFilter = new java.util.HashSet<>(split(p.get("status")));
                Map<String, String> agentVersion = agentVersions();
                for (Map<String, Object> h : platform.listHosts()) {
                    Map<String, Object> m = mainframe(h, agentVersion);
                    if (keyword != null && !String.valueOf(h.get("name")).toLowerCase(Locale.ROOT).contains(keyword)
                        && !String.valueOf(h.get("innerIp")).toLowerCase(Locale.ROOT).contains(keyword)
                        && !String.valueOf(h.get("outerIp")).toLowerCase(Locale.ROOT).contains(keyword)) {
                        continue;
                    }
                    if (!statusFilter.isEmpty() && !statusFilter.contains(String.valueOf(m.get("status")))) {
                        continue;
                    }
                    out.add(m);
                }
                yield out;
            }
            case "getMainframe" -> {
                permissions.require(PermissionCatalog.HOST_VIEW);
                long id = requiredLong(p, "id");
                Map<String, Object> h = findHost(id);
                if (h == null) {
                    throw notFound("主机不存在: " + id);
                }
                yield mainframe(h, agentVersions());
            }
            case "getDatabases" -> {
                permissions.require(PermissionCatalog.DB_VIEW);
                String keyword = lower(p.get("keyword"));
                Set<String> statusFilter = new java.util.HashSet<>(split(p.get("status")));
                List<Map<String, Object>> standalones = new ArrayList<>();
                for (Map<String, Object> d : platform.listDbInstances(null)) {
                    Map<String, Object> m = database(d);
                    if (keyword != null && !String.valueOf(d.get("name")).toLowerCase(Locale.ROOT).contains(keyword)
                        && !String.valueOf(d.get("host")).toLowerCase(Locale.ROOT).contains(keyword)) {
                        continue;
                    }
                    if (!statusFilter.isEmpty() && !statusFilter.contains(String.valueOf(m.get("status")))) {
                        continue;
                    }
                    standalones.add(m);
                }
                Map<String, Object> data = new LinkedHashMap<>();
                data.put("standalones", standalones);
                data.put("clusters", List.of());
                yield data;
            }
            case "getDatabase", "getDatabaseSqlStatistic" -> {
                if ("getDatabase".equals(action)) {
                    permissions.require(PermissionCatalog.DB_VIEW);
                    long id = requiredLong(p, "id");
                    Map<String, Object> d = findDb(id);
                    if (d == null) {
                        throw notFound("数据库不存在: " + id);
                    }
                    yield database(d);
                }
                long dbId = requiredLong(p, "dbId");
                if (dbId <= 0) {
                    throw ApiException.badRequest("dbId 必填（按 ip/port 定位不在 W3 实现范围）");
                }
                Map<String, Object> latest = deepSnapshots.latest(dbId, "SQL_STAT");
                Map<String, Object> data = new LinkedHashMap<>();
                data.put("dbId", dbId);
                Object rows = latest.get("rows");
                data.put("elements", rows == null ? List.of() : rows);
                data.put("hasData", latest.get("hasData"));
                yield data;
            }
            case "getMetricGroups" -> {
                String type = String.valueOf(p.getOrDefault("type", "")).trim().toUpperCase(Locale.ROOT);
                String target = switch (type) {
                    case "MF", "HOST" -> "HOST";
                    case "DB" -> "DB";
                    case "CLUSTER" -> throw ApiException.badRequest("CLUSTER 指标在 W3 无数据（不提供伪数据）");
                    default -> throw ApiException.badRequest("type 必填且为 MF/DB");
                };
                // W3 审计整改 P1：MF 需要 host.view、DB 需要 db.view（此前一律 DB_VIEW，纯主机用户被误拒）。
                permissions.require("HOST".equals(target) ? PermissionCatalog.HOST_VIEW : PermissionCatalog.DB_VIEW);
                Map<String, List<Map<String, Object>>> groups = new LinkedHashMap<>();
                for (Map<String, Object> m : MetricCatalog.describeAll()) {
                    if (!target.equals(String.valueOf(m.get("targetType")))) {
                        continue;
                    }
                    String family = String.valueOf(m.get("family"));
                    Map<String, Object> mk = new LinkedHashMap<>();
                    mk.put("key", m.get("metric"));
                    mk.put("name", m.get("label"));
                    mk.put("unit", m.get("unit") == null ? "" : m.get("unit"));
                    mk.put("description", m.get("label"));
                    groups.computeIfAbsent(family, k -> new ArrayList<>()).add(mk);
                }
                List<Map<String, Object>> gg = new ArrayList<>();
                for (Map.Entry<String, List<Map<String, Object>>> e : groups.entrySet()) {
                    Map<String, Object> g = new LinkedHashMap<>();
                    g.put("key", e.getKey());
                    g.put("name", e.getKey());
                    g.put("description", "");
                    g.put("metrics", e.getValue());
                    gg.add(g);
                }
                Map<String, Object> data = new LinkedHashMap<>();
                data.put("key", type);
                data.put("name", type);
                data.put("type", type);
                data.put("description", "DEMX 自研指标目录（MetricCatalog）");
                data.put("metricGroups", gg);
                yield data;
            }
            case "getMetrics" -> {
                String type = String.valueOf(p.getOrDefault("type", "")).trim().toUpperCase(Locale.ROOT);
                String rt = switch (type) {
                    case "MF", "HOST" -> "HOST";
                    case "DB" -> "DB";
                    default -> throw ApiException.badRequest("type 必填且为 MF/DB");
                };
                long id = requiredLong(p, "id");
                String fromRaw = String.valueOf(p.getOrDefault("startTime", ""));
                String toRaw = String.valueOf(p.getOrDefault("endTime", ""));
                String from = isoTimeParam(fromRaw, "startTime");
                String to = isoTimeParam(toRaw, "endTime");
                String metricKeys = p.get("metricKeys") == null ? "" : String.valueOf(p.get("metricKeys")).trim();
                List<String> keys = new ArrayList<>();
                if (!metricKeys.isEmpty()) {
                    for (String k : metricKeys.split(",")) {
                        if (!k.isBlank()) {
                            keys.add(k.trim());
                        }
                    }
                } else {
                    for (Map<String, Object> m : MetricCatalog.describeAll()) {
                        if (rt.equals(String.valueOf(m.get("targetType")))) {
                            keys.add(String.valueOf(m.get("metric")));
                        }
                    }
                }
                if (keys.size() > 60) {
                    throw ApiException.badRequest("metricKeys 过多（上限 60）");
                }
                List<Map<String, Object>> out = new ArrayList<>();
                for (String k : keys) {
                    MetricQueryResponse q = metricQuery.query(rt, id, k, from, to, "auto");
                    List<Map<String, Object>> values = new ArrayList<>();
                    String lastPointTime = null;
                    for (MetricPoint pt : q.points()) {
                        Double v = pt.last() != null ? pt.last() : pt.avg();
                        if (v == null) {
                            continue;
                        }
                        Map<String, Object> vv = new LinkedHashMap<>();
                        vv.put("value", v);
                        vv.put("labels", Map.of("timestamp", pt.t()));
                        values.add(vv);
                        lastPointTime = pt.t();
                    }
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("key", k);
                    // W3 审计整改 P0-5：timestamp 必须是时间字符串（此前误把 labels Map 赋给 timestamp）。
                    item.put("timestamp", lastPointTime);
                    item.put("values", values);
                    out.add(item);
                }
                yield out;
            }
            case "getDatabaseSqls" -> databaseSqls(p);
            case "getDmIni" -> dmIni(p);
            case "deleteMainframe" -> {
                long id = requiredLong(p, "id");
                platform.deleteHost(id);
                yield Map.of("deleted", true, "id", id);
            }
            case "createDatabase" -> createDatabase(p);
            case "modifyDatabase" -> modifyDatabase(p);
            case "deleteDatabase" -> {
                long id = requiredLong(p, "id");
                platform.deleteDbInstance(id);
                yield Map.of("deleted", true, "id", id);
            }
            default -> throw new ApiException(HttpStatus.NOT_IMPLEMENTED, "NOT_IMPLEMENTED", "action 未实现");
        };
    }

    private Map<String, String> agentVersions() {
        Map<String, String> out = new LinkedHashMap<>();
        for (Map<String, Object> a : platform.listAgents()) {
            Object id = a.get("agentId") != null ? a.get("agentId") : a.get("id");
            if (id != null && a.get("version") != null) {
                out.put(String.valueOf(id), String.valueOf(a.get("version")));
            }
        }
        return out;
    }

    private Map<String, Object> mainframe(Map<String, Object> h, Map<String, String> agentVersion) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", h.get("id"));
        m.put("outerIp", h.get("outerIp"));
        m.put("innerIp", h.get("innerIp"));
        List<Map<String, Object>> ips = new ArrayList<>();
        Object ipList = h.get("ipList");
        if (ipList instanceof List<?> list) {
            for (Object ip : list) {
                Map<String, Object> im = new LinkedHashMap<>();
                im.put("ip", ip);
                im.put("mac", null);
                ips.add(im);
            }
        }
        m.put("ips", ips);
        m.put("name", h.get("name"));
        m.put("status", "ONLINE".equals(h.get("status")) ? "success" : "unknown");
        m.put("osName", h.get("os"));
        m.put("osArch", h.get("arch"));
        m.put("cpuDesc", null);
        m.put("cpuCount", h.get("cpuCores"));
        Object mem = h.get("memTotalMb");
        m.put("menSize", mem instanceof Number n ? n.longValue() * 1024L * 1024L : null);
        m.put("agentVersion", agentVersion.get(String.valueOf(h.get("agentId"))));
        m.put("agentHome", null);
        m.put("gmtRegister", h.get("registeredAt"));
        m.put("gmtUpdate", h.get("lastHeartbeatAt"));
        return m;
    }

    private Map<String, Object> database(Map<String, Object> d) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", d.get("id"));
        m.put("instName", d.get("instanceName") != null ? d.get("instanceName") : d.get("name"));
        m.put("type", "DB");
        String st = String.valueOf(d.get("status"));
        m.put("status", "ONLINE".equals(st) ? "success" : ("ERROR".equals(st) || "OFFLINE".equals(st) ? "fail" : "unknown"));
        m.put("mfId", d.get("hostId"));
        m.put("outerIp", d.get("host"));
        m.put("innerIp", d.get("host"));
        m.put("port", d.get("port"));
        m.put("name", d.get("name"));
        m.put("connParams", d.get("connectParams"));
        m.put("serviceName", d.get("serviceName"));
        m.put("desc", d.get("description"));
        m.put("gmtRegister", d.get("createdAt"));
        m.put("gmtUpdate", d.get("lastReportAt"));
        m.put("svrVersion", d.get("version"));
        m.put("config", null);
        return m;
    }

    // ------------------------------------------------------------------ W4.5 resource additions

    /** 官方 getDatabaseSqls：只返回最近一次 SQL_DETAIL 快照（W2.7 能力边界），分页/关键词/analysisType 0|1。 */
    private Object databaseSqls(Map<String, Object> p) {
        String fromRaw = text(p, "startTime");
        String toRaw = text(p, "endTime");
        if (fromRaw == null || toRaw == null) {
            throw ApiException.badRequest("startTime/endTime 必填");
        }
        String from = isoTimeParam(fromRaw, "startTime");
        String to = isoTimeParam(toRaw, "endTime");
        if (OffsetDateTime.parse(from).isAfter(OffsetDateTime.parse(to))) {
            throw ApiException.badRequest("startTime 不能晚于 endTime");
        }
        long dbId = resolveDbId(p);
        String analysisRaw = text(p, "analysisType");
        int analysis = 0;
        if (analysisRaw != null) {
            if (!analysisRaw.matches("[0-9]+")) {
                throw ApiException.badRequest("analysisType 必须为整数 0/1/3");
            }
            try {
                analysis = Integer.parseInt(analysisRaw);
            } catch (NumberFormatException e) {
                throw ApiException.badRequest("analysisType 超出整数范围");
            }
            if (analysis != 0 && analysis != 1 && analysis != 3) {
                throw ApiException.badRequest("analysisType 仅支持 0/1/3");
            }
        }
        if (analysis == 3) {
            throw ApiException.badRequest("analysisType=3（错误SQL）不支持：SQL_DETAIL 快照没有错误标记");
        }
        String keyword = lower(p.get("keyword"));
        Map<String, Object> latest = deepSnapshots.latest(dbId, "SQL_DETAIL");
        List<Map<String, Object>> rows = new ArrayList<>();
        if (latest.get("rows") instanceof List<?> rl) {
            for (Object o : rl) {
                if (!(o instanceof Map<?, ?> rm)) {
                    continue;
                }
                String sqlText = rm.get("SQL_TEXT") == null ? "" : String.valueOf(rm.get("SQL_TEXT"));
                if (keyword != null && !sqlText.toLowerCase(Locale.ROOT).contains(keyword)) {
                    continue;
                }
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("sqlText", rm.get("SQL_TEXT"));
                m.put("sessId", longObj(rm.get("SESS_ID")));
                m.put("timeUsed", longObj(rm.get("EXEC_TIME")));
                Long end = epochFromDbTime(rm.get("FINISH_TIME"));
                Long used = longObj(rm.get("EXEC_TIME"));
                m.put("endTime", end);
                m.put("startTime", end != null && used != null ? end - used : null);
                m.put("userName", null);
                m.put("ip", null);
                m.put("appName", null);
                m.put("trxId", null);
                m.put("errorCode", null);
                m.put("updateCount", null);
                m.put("maxMemUsed", null);
                rows.add(m);
            }
        }
        if (analysis == 1) {
            rows.sort((a, b) -> Long.compare(longObj(b.get("timeUsed")) == null ? Long.MIN_VALUE : longObj(b.get("timeUsed")),
                longObj(a.get("timeUsed")) == null ? Long.MIN_VALUE : longObj(a.get("timeUsed"))));
        }
        Map<String, Object> data = pagedOfficial(rows, p);
        data.put("dbId", dbId);
        data.put("hasData", latest.get("hasData"));
        data.put("collectedAt", latest.get("collectedAt"));
        data.put("rowCount", latest.get("rowCount"));
        data.put("timeRangeNote", "仅返回该库最近一次 SQL_DETAIL 快照（最多 50 行）；不做历史区间检索");
        return data;
    }

    /** 官方 getDmIni：V$DM_INI 参数来自最近一次 INI 快照；列名由快照行 key 推导（缺失列为 null，不补假值）。 */
    private Object dmIni(Map<String, Object> p) {
        long dbId = requiredLong(p, "dbId");
        Map<String, Object> latest = deepSnapshots.latest(dbId, "INI");
        List<Map<String, Object>> rows = new ArrayList<>();
        java.util.LinkedHashSet<String> cols = new java.util.LinkedHashSet<>();
        if (latest.get("rows") instanceof List<?> rl) {
            for (Object o : rl) {
                if (o instanceof Map<?, ?> rm) {
                    Map<String, Object> row = new LinkedHashMap<>();
                    for (Map.Entry<?, ?> e : rm.entrySet()) {
                        String k = String.valueOf(e.getKey());
                        cols.add(k);
                        row.put(k, e.getValue());
                    }
                    rows.add(row);
                }
            }
        }
        Map<String, Object> data = pagedOfficial(rows, p);
        data.put("colNames", new ArrayList<>(cols));
        data.put("hasData", latest.get("hasData"));
        data.put("collectedAt", latest.get("collectedAt"));
        return data;
    }

    private long resolveDbId(Map<String, Object> p) {
        Long dbId = optionalLong(p, "dbId");
        if (dbId != null) {
            return dbId;
        }
        String ip = text(p, "ip");
        Long port = optionalLong(p, "port");
        if (ip != null && port != null) {
            List<Map<String, Object>> dbs = platform.listDbInstances(null);
            for (Map<String, Object> d : dbs) {
                if (ip.equals(String.valueOf(d.get("host"))) && d.get("port") instanceof Number n
                    && n.longValue() == port) {
                    return ((Number) d.get("id")).longValue();
                }
            }
            throw notFound("按 ip/port 未找到数据库监控对象: " + ip + ":" + port);
        }
        throw ApiException.badRequest("dbId 或 ip+port 必填");
    }

    private Object createDatabase(Map<String, Object> p) {
        String type = text(p, "type");
        if (type != null && !"DB".equalsIgnoreCase(type)) {
            throw ApiException.badRequest("仅支持 type=DB 单实例监控；集群/其他站点类型未实现");
        }
        rejectUnsupportedDatabaseFields(p);
        Long mfId = optionalLong(p, "mfId");
        String outerIp = text(p, "outerIp");
        Map<String, Object> host = null;
        if (mfId != null) {
            host = findHost(mfId);
            if (host == null) {
                throw notFound("主机不存在: " + mfId);
            }
        }
        Long portL = optionalLong(p, "port");
        if (portL == null || portL < 1 || portL > 65535) {
            throw ApiException.badRequest("port 必填且在 1-65535");
        }
        String userName = text(p, "userName");
        if (userName == null) {
            throw ApiException.badRequest("userName 必填");
        }
        String password = text(p, "password");
        if (password == null) {
            throw ApiException.badRequest("password 必填（只写不读）");
        }
        if (host == null) {
            if (outerIp == null) {
                throw ApiException.badRequest("mfId 或 outerIp 必填");
            }
            host = findHostByIp(outerIp);
            if (host == null) {
                throw ApiException.badRequest("无法根据 outerIp 定位已登记主机: " + outerIp);
            }
        }
        String hostAddr = outerIp != null ? outerIp : String.valueOf(host.get("innerIp"));
        if (hostAddr == null || hostAddr.isBlank() || "null".equals(hostAddr)) {
            throw ApiException.badRequest("主机未配置 IP，请提供 outerIp 或先配置主机网络");
        }
        String name = text(p, "name");
        if (name == null) {
            name = hostAddr + ":" + portL;
        }
        String desc = text(p, "desc");
        if (desc != null && desc.length() > 500) {
            throw ApiException.badRequest("desc 不能超过 500 字符");
        }
        DbInstanceRequest req = new DbInstanceRequest(((Number) host.get("id")).longValue(), name, "DM8",
            portL.intValue(), text(p, "instName"), text(p, "serviceName"), "DB", userName, decodeDbPassword(password),
            text(p, "connParams"), "agent", true, desc, hostAddr, null);
        Map<String, Object> created = platform.createDbInstance(req);
        if (!(created.get("id") instanceof Number n)) {
            throw new IllegalStateException("createDatabase 后未能重新读取数据库对象");
        }
        return database(platform.getDbInstance(n.longValue()));
    }

    private Object modifyDatabase(Map<String, Object> p) {
        long id = requiredLong(p, "id");
        String type = text(p, "type");
        if (type != null && !"DB".equalsIgnoreCase(type)) {
            throw ApiException.badRequest("仅支持 type=DB 单实例监控；集群/其他站点类型未实现");
        }
        rejectUnsupportedDatabaseFields(p);
        String desc = text(p, "desc");
        if (desc != null && desc.length() > 500) {
            throw ApiException.badRequest("desc 不能超过 500 字符");
        }
        Long mfId = optionalLong(p, "mfId");
        Long port = optionalLong(p, "port");
        String password = text(p, "password");
        DbInstanceRequest req = new DbInstanceRequest(mfId, text(p, "name"), null,
            port == null ? null : port.intValue(), text(p, "instName"), text(p, "serviceName"), "DB",
            text(p, "userName"), password == null ? null : decodeDbPassword(password), text(p, "connParams"),
            null, null, desc, text(p, "outerIp"), null);
        platform.updateDbInstance(id, req);
        return database(platform.getDbInstance(id));
    }

    private void rejectUnsupportedDatabaseFields(Map<String, Object> p) {
        for (String k : List.of("backupSeachPath", "startParam", "config")) {
            if (text(p, k) != null || p.get("__body_" + k) != null) {
                throw ApiException.badRequest("UNSUPPORTED_PARAMETER", "参数 " + k + " 在 DEMX DB_INSTANCE 模型无对应字段，不能假成功");
            }
        }
        Boolean autoRestart = boolParam(p, "autoRestart");
        if (Boolean.TRUE.equals(autoRestart)) {
            throw ApiException.badRequest("UNSUPPORTED_PARAMETER", "autoRestart 在 DEMX 无对应能力，不能假成功");
        }
    }

    /** DB 口令兼容：本平台 encrypt 生成的 hex 密文先解密；否则按明文（同 DEMX /api/db-instances 表单）。 */
    private String decodeDbPassword(String raw) {
        String s = raw.trim();
        if (s.length() >= 32 && s.length() % 2 == 0 && s.matches("[0-9A-Fa-f]+")) {
            try {
                return tokens.decryptApi(s);
            } catch (RuntimeException ignored) {
                // 不是本平台密文 → 按明文处理
            }
        }
        return raw;
    }

    private Map<String, Object> findHostByIp(String ip) {
        for (Map<String, Object> h : platform.listHosts()) {
            if (ip.equals(String.valueOf(h.get("innerIp"))) || ip.equals(String.valueOf(h.get("outerIp")))) {
                return h;
            }
            if (h.get("ipList") instanceof List<?> ips) {
                for (Object x : ips) {
                    if (ip.equals(String.valueOf(x))) {
                        return h;
                    }
                }
            }
        }
        return null;
    }

    private static Long epochFromDbTime(Object raw) {
        if (raw == null) {
            return null;
        }
        if (raw instanceof Number n) {
            return n.longValue();
        }
        String s = String.valueOf(raw).trim();
        if (s.isEmpty()) {
            return null;
        }
        try {
            return OffsetDateTime.parse(s).toInstant().toEpochMilli();
        } catch (RuntimeException ignored) {
        }
        String base = s.replace('T', ' ');
        if (base.length() > 19) {
            base = base.substring(0, 19);
        }
        try {
            return LocalDateTime.parse(base, DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"))
                .atZone(ZoneId.of("Asia/Shanghai")).toInstant().toEpochMilli();
        } catch (RuntimeException e) {
            return null;
        }
    }

    // ------------------------------------------------------------------ W4.5 alert additions

    private Object alert(String action, Map<String, Object> p, JsonNode body) {
        permissions.require(PermissionCatalog.ALERT_VIEW);
        return switch (action) {
            case "getAlertRuleGroups" -> {
                List<Map<String, Object>> all = alertPlatform.listTemplates();
                List<Map<String, Object>> items = new ArrayList<>();
                String keyword = lower(p.get("ruleName"));
                for (Map<String, Object> t : all) {
                    if (keyword != null && !String.valueOf(t.get("name")).toLowerCase(Locale.ROOT).contains(keyword)) {
                        continue;
                    }
                    Map<String, Object> g = new LinkedHashMap<>();
                    g.put("id", t.get("id"));
                    g.put("name", t.get("name"));
                    g.put("gid", 0);
                    g.put("gname", null);
                    g.put("creatorName", null);
                    g.put("gmtCreate", t.get("createdAt"));
                    g.put("desc", t.get("description"));
                    List<Map<String, Object>> rules = new ArrayList<>();
                    Object rawRules = t.get("rules");
                    if (rawRules instanceof List<?> rl) {
                        for (Object ro : rl) {
                            if (ro instanceof Map<?, ?> rm) {
                                rules.add(alertRule(rm));
                            }
                        }
                    }
                    g.put("rules", rules);
                    items.add(g);
                }
                yield paged(items, p);
            }
            case "getAlertRuleGroup" -> alertGroupView(alertPlatform.getTemplate(requiredLong(p, "id")));
            case "getAlertRuleItems" -> {
                String keyword = lower(p.get("keyword"));
                List<Map<String, Object>> out = new ArrayList<>();
                for (Map<String, Object> m : MetricCatalog.describeAll()) {
                    String name = String.valueOf(m.get("metric"));
                    if (keyword != null && !name.toLowerCase(Locale.ROOT).contains(keyword)
                        && !String.valueOf(m.get("label")).toLowerCase(Locale.ROOT).contains(keyword)) {
                        continue;
                    }
                    Map<String, Object> it = new LinkedHashMap<>();
                    it.put("id", name);
                    it.put("name", m.get("label") != null ? m.get("label") : name);
                    it.put("itemType", "int");
                    it.put("unit", m.get("unit"));
                    it.put("operators", List.of(">", ">=", "<", "<=", "=="));
                    it.put("resourceTypes", List.of(String.valueOf(m.get("targetType"))));
                    it.put("restorable", true);
                    it.put("unique", false);
                    out.add(it);
                }
                yield out;
            }
            case "getAlertHistories" -> {
                List<Map<String, Object>> events = alerts.listEvents(null, null, null, null, 200);
                String resourceId = p.get("resourceId") == null ? null : String.valueOf(p.get("resourceId"));
                String solved = p.get("solved") == null ? null : String.valueOf(p.get("solved")).toLowerCase(Locale.ROOT);
                List<Map<String, Object>> items = new ArrayList<>();
                for (Map<String, Object> e : events) {
                    if (resourceId != null && !resourceId.equals(String.valueOf(e.get("resourceId")))) {
                        continue;
                    }
                    Map<String, Object> h = new LinkedHashMap<>();
                    boolean isSolved = !"ACTIVE".equals(String.valueOf(e.get("status")));
                    if (solved != null && solved.equals("true") != isSolved) {
                        continue;
                    }
                    h.put("id", e.get("id"));
                    h.put("gmtCreate", e.get("startedAt"));
                    h.put("alertId", null);
                    h.put("alertName", e.get("ruleName"));
                    h.put("ruleId", e.get("ruleId"));
                    h.put("ruleName", e.get("ruleName"));
                    h.put("resId", e.get("resourceId"));
                    h.put("resName", null);
                    h.put("resType", e.get("resourceType"));
                    h.put("level", e.get("severity"));
                    h.put("message", e.get("message"));
                    h.put("ts", null);
                    h.put("solved", isSolved);
                    items.add(h);
                }
                yield paged(items, p);
            }
            case "getAlertHistory" -> {
                long id = requiredLong(p, "id");
                Map<String, Object> e = alerts.getEvent(id);
                Map<String, Object> h = new LinkedHashMap<>();
                h.put("id", e.get("id"));
                h.put("gmtCreate", e.get("startedAt"));
                h.put("ruleId", e.get("ruleId"));
                h.put("ruleName", e.get("ruleName"));
                h.put("resId", e.get("resourceId"));
                h.put("resType", e.get("resourceType"));
                h.put("level", e.get("severity"));
                h.put("message", e.get("message"));
                h.put("solved", !"ACTIVE".equals(String.valueOf(e.get("status"))));
                yield h;
            }
            // ---- W4.5 告警配置/事件/模板
            case "getAlertConfigs" -> {
                String keyword = lower(p.get("name"));
                Map<Long, String> ctypes = channelTypes();
                List<Map<String, Object>> items = new ArrayList<>();
                for (Map<String, Object> c : alertPlatform.listConfigs()) {
                    if (keyword != null && !String.valueOf(c.get("name")).toLowerCase(Locale.ROOT).contains(keyword)) {
                        continue;
                    }
                    items.add(alertConfigView(c, ctypes));
                }
                yield pagedOfficial(items, p);
            }
            case "getAlertConfig" -> alertConfigView(alertPlatform.getConfig(requiredLong(p, "id")), channelTypes());
            case "setAlertEnable" -> {
                // R1.1：写动作先鉴权，不能因配置不存在先返回 404 而泄露存在性/绕过审计。
                permissions.require(PermissionCatalog.ALERT_MANAGE);
                long id = requiredLong(p, "id");
                Boolean enable = boolParam(p, "enable");
                if (enable == null) {
                    throw ApiException.badRequest("enable 必填（true/false）");
                }
                Map<String, Object> existing = alertPlatform.getConfig(id);
                alertPlatform.updateConfig(id, configRequest(existing, enable));
                yield alertConfigView(alertPlatform.getConfig(id), channelTypes());
            }
            case "markAlertHistories" -> {
                // R1.1：即使事件已关闭会 0 条变更，也必须先校验 alert.manage（403+DENIED）。
                permissions.require(PermissionCatalog.ALERT_MANAGE);
                List<Long> ids = requiredIds(p, "ids", 100);
                int changed = 0;
                for (Long id : ids) {
                    Map<String, Object> ev = alerts.getEvent(id);
                    String st = String.valueOf(ev.get("status"));
                    if ("CLOSED".equals(st) || "RESOLVED".equals(st)) {
                        continue;
                    }
                    alertPlatform.close(id, new EventActionRequest("DEM API markAlertHistories"));
                    changed++;
                }
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("requested", ids.size());
                out.put("marked", changed);
                yield out;
            }
            case "getAlertNotifications" -> {
                Long eventId = optionalLong(p, "alertHistoryId");
                Map<Long, String> ctypes = channelTypes();
                List<Map<String, Object>> out = new ArrayList<>();
                for (Map<String, Object> r : notifications.listRecords(null, null, eventId, 500)) {
                    Map<String, Object> m = new LinkedHashMap<>();
                    Object evObj = r.get("eventId");
                    m.put("alertHistoryId", evObj);
                    m.put("userId", null);
                    m.put("userName", null);
                    Boolean solved = null;
                    if (evObj instanceof Number n) {
                        try {
                            Map<String, Object> ev = alerts.getEvent(n.longValue());
                            solved = !"ACTIVE".equals(String.valueOf(ev.get("status")));
                        } catch (ApiException ignored) {
                            // 事件已不可见 → solved 未知，返回 null 而不猜
                        }
                    }
                    m.put("solved", solved);
                    String channelType = r.get("channelId") instanceof Number n ? ctypes.get(n.longValue()) : null;
                    String status = notifyStatusLabel(r.get("status"));
                    m.put("mailNotificationStatus", "SMTP".equals(channelType) ? status : "NO");
                    m.put("customNotificationStatus", "WEBHOOK".equals(channelType) ? status : "NO");
                    out.add(m);
                }
                yield out;
            }
            case "createAlertRuleGroup" -> {
                permissions.require(PermissionCatalog.ALERT_MANAGE);
                yield alertGroupWrite(body, null);
            }
            case "modifyAlertRuleGroup" -> {
                permissions.require(PermissionCatalog.ALERT_MANAGE);
                yield alertGroupWrite(body, requiredLong(p, "id"));
            }
            case "deleteAlertRuleGroups" -> {
                permissions.require(PermissionCatalog.ALERT_MANAGE);
                List<Long> ids = requiredIds(p, "ids", 100);
                int n = 0;
                for (Long id : ids) {
                    alertPlatform.deleteTemplate(id);
                    n++;
                }
                yield Map.of("deleted", n);
            }
            case "addAlertRulesForGroup" -> {
                permissions.require(PermissionCatalog.ALERT_MANAGE);
                long id = requiredLong(p, "id");
                Map<String, Object> t = alertPlatform.getTemplate(id);
                List<TemplateRuleRequest> all = templateRuleRequests(t);
                all.addAll(officialTemplateRules(body == null ? null : body.get("rules"), null));
                if (all.size() > 100) {
                    throw ApiException.badRequest("模板规则最多 100 条");
                }
                updateTemplateRules(id, t, all);
                yield alertGroupView(alertPlatform.getTemplate(id));
            }
            case "removeAlertRulesFromGroup" -> {
                permissions.require(PermissionCatalog.ALERT_MANAGE);
                long id = requiredLong(p, "id");
                List<Long> removeIds = requiredIds(p, "ruleIds", 100);
                Map<String, Object> t = alertPlatform.getTemplate(id);
                List<TemplateRuleRequest> all = templateRuleRequests(t);
                int before = all.size();
                all.removeIf(r -> r.id() != null && removeIds.contains(r.id()));
                if (all.size() == before) {
                    throw ApiException.badRequest("ruleIds 未匹配该模板的任何规则");
                }
                if (all.isEmpty()) {
                    throw ApiException.badRequest("不能删除模板的全部规则（至少保留一条）");
                }
                updateTemplateRules(id, t, all);
                yield alertGroupView(alertPlatform.getTemplate(id));
            }
            default -> throw new ApiException(HttpStatus.NOT_IMPLEMENTED, "NOT_IMPLEMENTED", "action 未实现");
        };
    }

    /** 官方 AlertRuleGroup 形状（getAlertRuleGroup/create/modify/add/remove 共用）。 */
    private Map<String, Object> alertGroupView(Map<String, Object> t) {
        Map<String, Object> g = new LinkedHashMap<>();
        g.put("id", t.get("id"));
        g.put("name", t.get("name"));
        g.put("gid", 0);
        g.put("desc", t.get("description"));
        g.put("gmtCreate", t.get("createdAt"));
        List<Map<String, Object>> rules = new ArrayList<>();
        if (t.get("rules") instanceof List<?> rl) {
            for (Object ro : rl) {
                if (ro instanceof Map<?, ?> rm) {
                    rules.add(alertRule(rm));
                }
            }
        }
        g.put("rules", rules);
        return g;
    }

    /** create/modifyAlertRuleGroup：官方 rules[] → TemplateRequest；id 为空即新建。 */
    private Object alertGroupWrite(JsonNode body, Long id) {
        if (body == null || !body.isObject()) {
            throw ApiException.badRequest("请求体必须为 JSON 对象");
        }
        if (body.hasNonNull("gid") && body.get("gid").asLong(0) != 0) {
            throw ApiException.badRequest("告警模板分组 gid 不支持（DEMX 模板无分组；仅接受 0）");
        }
        String name = jsonText(body, "name");
        if (name == null) {
            throw ApiException.badRequest("name 必填");
        }
        String desc = jsonText(body, "desc");
        Map<String, Boolean> enabledById = new LinkedHashMap<>();
        if (id != null) {
            Map<String, Object> old = alertPlatform.getTemplate(id);
            for (TemplateRuleRequest r : templateRuleRequests(old)) {
                if (r.id() != null) {
                    enabledById.put(String.valueOf(r.id()), r.enabled());
                }
            }
        }
        List<TemplateRuleRequest> rules = officialTemplateRules(body.get("rules"), enabledById);
        if (id == null) {
            return alertGroupView(alertPlatform.createTemplate(new TemplateRequest(name, desc, null, rules)));
        }
        return alertGroupView(alertPlatform.updateTemplate(id, new TemplateRequest(name, desc, null, rules)));
    }

    private void updateTemplateRules(long id, Map<String, Object> t, List<TemplateRuleRequest> rules) {
        alertPlatform.updateTemplate(id, new TemplateRequest(strObj(t.get("name")), strObj(t.get("description")), null,
            rules));
    }

    private List<TemplateRuleRequest> templateRuleRequests(Map<String, Object> t) {
        List<TemplateRuleRequest> out = new ArrayList<>();
        if (t.get("rules") instanceof List<?> rl) {
            for (Object o : rl) {
                if (!(o instanceof Map<?, ?> rm)) {
                    continue;
                }
                out.add(new TemplateRuleRequest(
                    rm.get("id") instanceof Number n ? n.longValue() : null,
                    strObj(rm.get("metric")), strObj(rm.get("compareOp")),
                    rm.get("thresholdValue") instanceof Number n ? n.doubleValue() : null,
                    rm.get("windowSec") instanceof Number n ? n.intValue() : 0,
                    strObj(rm.get("aggFunc")),
                    rm.get("consecutiveTimes") instanceof Number n ? n.intValue() : 1,
                    rm.get("durationSec") instanceof Number n ? n.intValue() : 0,
                    strObj(rm.get("severity")),
                    rm.get("enabled") instanceof Boolean b ? b : Boolean.TRUE,
                    strObj(rm.get("description"))));
            }
        }
        return out;
    }

    /**
     * 官方 Rule[] → DEMX TemplateRuleRequest。DEMX 只支持单阈值、单样本最后值（window=0/agg=last/
     * consecutive=1/duration=0）；value2/strFilters/monItemId 等不自称支持，明确 400。
     * 既有规则按 id 保留原 enabled（官方规则无 enabled 字段）。
     */
    private List<TemplateRuleRequest> officialTemplateRules(JsonNode rules, Map<String, Boolean> enabledById) {
        if (rules == null || !rules.isArray() || rules.isEmpty()) {
            throw ApiException.badRequest("rules 必须是非空数组");
        }
        if (rules.size() > 100) {
            throw ApiException.badRequest("rules 最多 100 条");
        }
        List<TemplateRuleRequest> out = new ArrayList<>();
        int i = 0;
        for (JsonNode r : rules) {
            if (r == null || !r.isObject()) {
                throw ApiException.badRequest("rules[" + i + "] 必须为对象");
            }
            JsonNode item = r.get("itemId");
            if (item == null || item.isNull() || item.asText("").isBlank()) {
                throw ApiException.badRequest("rules[" + i + "].itemId 必填");
            }
            if (item.isNumber()) {
                throw ApiException.badRequest("rules[" + i + "].itemId 必须使用 getAlertRuleItems 返回的指标 key（DEMX id 为字符串 key）");
            }
            String metric = item.asText("").trim();
            JsonNode v2 = r.get("value2");
            if (v2 != null && !v2.isNull() && !v2.asText("").isBlank()) {
                throw ApiException.badRequest("rules[" + i + "].value2（双目阈值）不支持");
            }
            JsonNode sf = r.get("strFilters");
            if (sf != null && sf.isArray() && !sf.isEmpty()) {
                throw ApiException.badRequest("rules[" + i + "].strFilters 不支持");
            }
            JsonNode mon = r.get("monItemId");
            if (mon != null && !mon.isNull()) {
                long mv = 0;
                try {
                    mv = Long.parseLong(mon.asText("0"));
                } catch (NumberFormatException ignored) {
                }
                if (mv != 0) {
                    throw ApiException.badRequest("rules[" + i + "].monItemId（自定义监控告警项）不支持");
                }
            }
            JsonNode v1 = r.get("value1");
            if (v1 == null || v1.isNull() || v1.asText("").isBlank()) {
                throw ApiException.badRequest("rules[" + i + "].value1 必填");
            }
            double threshold;
            try {
                threshold = Double.parseDouble(v1.asText().trim());
            } catch (NumberFormatException e) {
                throw ApiException.badRequest("rules[" + i + "].value1 必须为数值（单位后缀阈值不支持）");
            }
            if (!Double.isFinite(threshold)) {
                throw ApiException.badRequest("rules[" + i + "].value1 非有限数值");
            }
            String level = jsonText(r, "level");
            String severity = officialLevel(level, i);
            Long rid = null;
            if (r.hasNonNull("id")) {
                try {
                    rid = r.get("id").asLong();
                } catch (RuntimeException e) {
                    throw ApiException.badRequest("rules[" + i + "].id 必须为整数");
                }
            }
            Boolean enabled = rid != null && enabledById != null ? enabledById.get(String.valueOf(rid)) : null;
            out.add(new TemplateRuleRequest(rid, metric, jsonText(r, "operation"), threshold, 0, "last", 1, 0,
                severity, enabled == null ? Boolean.TRUE : enabled, jsonText(r, "customMessage")));
            i++;
        }
        return out;
    }

    private static String officialLevel(String level, int i) {
        if (level == null) {
            return null;
        }
        return switch (level.trim().toLowerCase(Locale.ROOT)) {
            case "critical" -> "CRITICAL";
            case "warn", "warning" -> "WARN";
            case "info" -> "INFO";
            case "trivial" -> "INFO";
            default -> throw ApiException.badRequest("rules[" + i + "].level 仅支持 critical/info/trivial（DEMX 另接受 warn）");
        };
    }

    private Map<Long, String> channelTypes() {
        Map<Long, String> out = new LinkedHashMap<>();
        for (Map<String, Object> c : notifications.listChannels()) {
            if (c.get("id") instanceof Number n) {
                out.put(n.longValue(), strObj(c.get("type")));
            }
        }
        return out;
    }

    /** DEMX 告警配置（模板×单资源×渠道）→ 官方 AlertConfig 形状。 */
    private Map<String, Object> alertConfigView(Map<String, Object> c, Map<Long, String> channelTypes) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", c.get("id"));
        m.put("name", c.get("name"));
        m.put("gid", 0);
        m.put("gname", null);
        m.put("creatorId", c.get("createdBy"));
        m.put("creatorName", null);
        m.put("gmtCreate", c.get("createdAt"));
        m.put("description", c.get("description"));
        boolean mail = false;
        boolean custom = false;
        if (c.get("channelIds") instanceof List<?> ids) {
            for (Object id : ids) {
                if (id instanceof Number n) {
                    String t = channelTypes.get(n.longValue());
                    mail |= "SMTP".equals(t);
                    custom |= "WEBHOOK".equals(t);
                }
            }
        }
        m.put("mailNotification", mail);
        m.put("customNotification", custom);
        m.put("enable", c.get("enabled"));
        m.put("rules", List.of());
        List<Map<String, Object>> groups = new ArrayList<>();
        if (c.get("templateId") instanceof Number n) {
            try {
                groups.add(alertGroupView(alertPlatform.getTemplate(n.longValue())));
            } catch (ApiException ignored) {
                // 模板已删除：不伪造模板对象
            }
        }
        m.put("ruleGroups", groups);
        List<Map<String, Object>> resources = new ArrayList<>();
        Map<String, Object> res = new LinkedHashMap<>();
        String rt = strObj(c.get("targetType"));
        res.put("type", "HOST".equals(rt) ? "MF" : rt);
        res.put("id", c.get("targetId"));
        res.put("name", c.get("targetName"));
        resources.add(res);
        m.put("resources", resources);
        m.put("users", List.of());
        return m;
    }

    private AlertConfigRequest configRequest(Map<String, Object> existing, Boolean enable) {
        List<Long> channelIds = new ArrayList<>();
        if (existing.get("channelIds") instanceof List<?> ids) {
            for (Object id : ids) {
                if (id instanceof Number n) {
                    channelIds.add(n.longValue());
                }
            }
        }
        return new AlertConfigRequest(strObj(existing.get("name")), strObj(existing.get("description")),
            existing.get("templateId") instanceof Number n ? n.longValue() : null,
            strObj(existing.get("targetType")),
            existing.get("targetId") instanceof Number n ? n.longValue() : null,
            enable, channelIds);
    }

    private static String notifyStatusLabel(Object st) {
        String s = st == null ? "" : String.valueOf(st).trim().toUpperCase(Locale.ROOT);
        return switch (s) {
            case "SENT" -> "SUCCESS";
            case "PENDING", "SENDING" -> "PENDING";
            case "" -> "NO";
            default -> s;
        };
    }

    private Map<String, Object> alertRule(Map<?, ?> r) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", r.get("id"));
        m.put("itemId", r.get("metric"));
        m.put("itemName", r.get("metric"));
        m.put("operation", r.get("compareOp"));
        m.put("value1", r.get("thresholdValue") == null ? null : String.valueOf(r.get("thresholdValue")));
        m.put("value2", null);
        m.put("level", r.get("severity") == null ? "info" : String.valueOf(r.get("severity")).toLowerCase(Locale.ROOT));
        m.put("monItemId", null);
        m.put("customMessage", r.get("description"));
        return m;
    }

    private Object audit(String action, Map<String, Object> p) {
        permissions.require(PermissionCatalog.AUDIT_VIEW);
        if ("getAuditRecord".equals(action)) {
            // W4.5：按 ID 精确查询（AuditService.get 只读、不返回其他记录）；不存在给 404，不伪造成功。
            long id = requiredLong(p, "id");
            return auditRecordMap(audit.get(id));
        }
        int page = intParam(p, "pageNum", 1);
        int size = Math.min(intParam(p, "pageSize", 10), 200);
        String status = p.get("status") == null ? null : String.valueOf(p.get("status"));
        String resultFilter = "0".equals(status) ? "SUCCESS" : ("1".equals(status) ? "FAILURE" : null);
        Map<String, Object> q = audit.query(null, null, null, null, resultFilter, null, null, page, size);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> items = (List<Map<String, Object>>) q.get("items");
        List<Map<String, Object>> out = new ArrayList<>();
        if (items != null) {
            for (Map<String, Object> a : items) {
                out.add(auditRecordMap(a));
            }
        }
        return pagedFromTotal(out, page, size, q.get("total") instanceof Number n ? n.longValue() : out.size());
    }

    /** 官方 AuditRecord 形状（列表与按 ID 查询共用，避免两处字段漂移）。 */
    private Map<String, Object> auditRecordMap(Map<String, Object> a) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", a.get("id"));
        m.put("timestamp", epochMs(a.get("eventTime")));
        m.put("module", a.get("resourceType"));
        m.put("operation", a.get("action"));
        m.put("interfaceName", null);
        m.put("status", "SUCCESS".equals(String.valueOf(a.get("result"))) ? 0 : 1);
        m.put("errorMsg", null);
        m.put("loginUserId", a.get("actorUserId"));
        m.put("loginUserName", a.get("actorName"));
        m.put("loginIp", a.get("clientIp"));
        m.put("description", a.get("detail"));
        return m;
    }

    private Object user(String action, Map<String, Object> p) {
        permissions.require(PermissionCatalog.USER_MANAGE);
        if ("createUser".equals(action)) {
            String loginName = text(p, "loginName");
            String realName = text(p, "realName");
            String pwd = text(p, "pwd");
            Long roleId = optionalLong(p, "roleId");
            rejectUnsupportedUserFields(p);
            if (loginName == null || realName == null || pwd == null || roleId == null) {
                throw ApiException.badRequest("loginName/realName/pwd/roleId 必填");
            }
            Boolean enable = boolParam(p, "enable");
            UserView created = identity.createUser(new UserCreateRequest(loginName, realName,
                decodeDbPassword(pwd), List.of(roleId)));
            if (Boolean.FALSE.equals(enable)) {
                created = identity.updateUser(created.id(), new UserUpdateRequest(null, null, "DISABLED"));
            }
            return userMap(created);
        }
        if ("modifyUser".equals(action)) {
            long id = requiredLong(p, "id");
            String realName = text(p, "realName");
            Long roleId = optionalLong(p, "roleId");
            Boolean enable = boolParam(p, "enable");
            String pwd = text(p, "pwd");
            rejectUnsupportedUserFields(p);
            if (realName == null && roleId == null && enable == null && pwd == null) {
                throw ApiException.badRequest("至少提供一个可修改字段（realName/enable/roleId/pwd）");
            }
            UserView updated = identity.updateUser(id, new UserUpdateRequest(realName,
                roleId == null ? null : List.of(roleId), enable == null ? null : (enable ? "ACTIVE" : "DISABLED")));
            if (pwd != null) {
                identity.resetPassword(id, new ResetPasswordRequest(decodeDbPassword(pwd)));
                updated = identity.getUser(id);
            }
            return userMap(updated);
        }
        if ("getUser".equals(action)) {
            long id = requiredLong(p, "id");
            Object u = identity.getUser(id);
            if (u instanceof UserView uv) {
                return userMap(uv);
            }
            return u;
        }
        int page = intParam(p, "pageNum", 1);
        int size = Math.min(intParam(p, "pageSize", 10), 200);
        var pr = identity.listUsers(page, size);
        List<Map<String, Object>> out = new ArrayList<>();
        for (Object o : pr.items()) {
            out.add(userMap((UserView) o));
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("elements", out);
        data.put("page", pageObj(page, size, pr.total()));
        return data;
    }

    /** DEMX USER 表无 email/phone/description 列：官方请求带这些字段时明确 400，不静默丢弃。 */
    private static void rejectUnsupportedUserFields(Map<String, Object> p) {
        for (String k : List.of("email", "phone", "description")) {
            if (text(p, k) != null) {
                throw ApiException.badRequest("UNSUPPORTED_PARAMETER",
                    "字段 " + k + " 在 DEMX USER 模型无对应列，不能假成功（未落库）");
            }
        }
    }

    private Map<String, Object> userMap(UserView u) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", u.id());
        m.put("loginName", u.username());
        m.put("realName", u.displayName());
        m.put("enable", "ACTIVE".equals(u.status()));
        m.put("roleId", u.roleIds() == null || u.roleIds().isEmpty() ? null : u.roleIds().get(0));
        m.put("type", 2);
        m.put("email", null);
        m.put("phone", null);
        m.put("gmtCreate", u.createdAt());
        m.put("description", null);
        return m;
    }

    private Object role(String action, Map<String, Object> p) {
        permissions.require(PermissionCatalog.ROLE_MANAGE);
        if ("getRole".equals(action)) {
            long id = requiredLong(p, "id");
            RoleView r = identity.getRole(id);
            return roleMap(r);
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (RoleView r : identity.listRoles()) {
            out.add(roleMap(r));
        }
        return paged(out, p);
    }

    private Map<String, Object> roleMap(RoleView r) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", r.id());
        m.put("name", r.name());
        m.put("description", r.description());
        m.put("type", r.builtin() ? 1 : 2);
        m.put("code", r.code());
        return m;
    }

    private Object resourcePkg(String action, Map<String, Object> p) {
        if ("deleteResourcePkgs".equals(action)) {
            // 官方签名为 ids（逗号分隔）；W3 误用单 id。兼容旧调用：无 ids 时退回 id。
            List<Long> ids;
            if (p.get("ids") == null && p.get("__body_ids") == null && p.get("id") != null) {
                ids = List.of(requiredLong(p, "id"));
            } else {
                ids = requiredIds(p, "ids", 100);
            }
            for (Long id : ids) {
                packages.delete(id);
            }
            return Map.of("deleted", ids.size(), "ids", ids);
        }
        permissions.require(PermissionCatalog.PACKAGE_VIEW);
        if ("getResourcePkg".equals(action)) {
            return packageMap(packages.get(requiredLong(p, "id")));
        }
        List<Map<String, Object>> out = new ArrayList<>();
        String name = lower(p.get("name"));
        String ver = lower(p.get("fileVersion"));
        for (Map<String, Object> pkg : packages.list()) {
            if (name != null && !String.valueOf(pkg.get("name")).toLowerCase(Locale.ROOT).contains(name)) {
                continue;
            }
            if (ver != null && !String.valueOf(pkg.get("version")).toLowerCase(Locale.ROOT).contains(ver)) {
                continue;
            }
            out.add(packageMap(pkg));
        }
        return paged(out, p);
    }

    private Map<String, Object> packageMap(Map<String, Object> pk) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", pk.get("id"));
        m.put("name", pk.get("name"));
        m.put("version", pk.get("version"));
        m.put("type", 0);
        m.put("size", pk.get("sizeBytes"));
        m.put("sha256", pk.get("sha256"));
        m.put("creatorName", pk.get("uploadedBy"));
        m.put("description", pk.get("description"));
        m.put("gmtCreate", pk.get("createdAt"));
        m.put("platform", pk.get("platform"));
        m.put("arch", pk.get("arch"));
        return m;
    }

    private Object ud(String action, Map<String, Object> p, String type) {
        if ("deleteUdSqls".equals(action) || "deleteUdScripts".equals(action)) {
            String wantType = "deleteUdSqls".equals(action) ? "SQL" : "SCRIPT";
            if (!wantType.equals(type)) {
                throw ApiException.badRequest("该删除动作只能从 " + ("SQL".equals(wantType) ? "ud_sql" : "ud_script") + " domain 调用");
            }
            List<Long> ids = requiredIds(p, "ids", 50);
            int n = 0;
            for (Long id : ids) {
                Map<String, Object> m = customMonitors.get(id);
                if (!wantType.equals(String.valueOf(m.get("monitorType")))) {
                    throw notFound("该自定义监控不是 " + wantType + " 类型: " + id);
                }
                customMonitors.delete(id);
                n++;
            }
            return Map.of("deleted", n);
        }
        permissions.require(PermissionCatalog.CUSTOM_VIEW);
        // W3 审计整改 P0-5：type 是 "SQL"/"SCRIPT"（monitorType），此前与 "ud_sql"/"ud_script" 比较恒 false →
        // getUdSql/getUdScript 误走分页列表并忽略 id。此处按 monitorType 判断。
        if (("SQL".equals(type) && action.equals("getUdSql")) || ("SCRIPT".equals(type) && action.equals("getUdScript"))) {
            long id = requiredLong(p, "id");
            Map<String, Object> m = customMonitors.get(id);
            if (!type.equals(String.valueOf(m.get("monitorType")))) {
                throw notFound("该自定义监控不是 " + type + " 类型");
            }
            return udMap(m);
        }
        Map<String, Object> listing = customMonitors.list();
        List<Map<String, Object>> out = new ArrayList<>();
        if (listing.get("items") instanceof List<?> list) {
            for (Object o : list) {
                if (o instanceof Map<?, ?> mm && type.equals(String.valueOf(mm.get("monitorType")))) {
                    out.add(udMap((Map<String, Object>) mm));
                }
            }
        }
        return paged(out, p);
    }

    private Map<String, Object> udMap(Map<String, Object> m) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", m.get("id"));
        out.put("name", m.get("name"));
        out.put("content", m.get("definition"));
        out.put("description", null);
        out.put("gmtCreate", m.get("createdAt"));
        out.put("version", m.get("version"));
        return out;
    }

    // ------------------------------------------------------------------ helpers

    private static String text(Map<String, Object> p, String key) {
        Object o = p.get(key);
        if (o == null) {
            return null;
        }
        String t = String.valueOf(o).trim();
        return t.isEmpty() ? null : t;
    }

    private static String strObj(Object o) {
        return o == null ? null : String.valueOf(o);
    }

    private static Long longObj(Object o) {
        if (o == null) {
            return null;
        }
        if (o instanceof Number n) {
            return n.longValue();
        }
        try {
            String t = String.valueOf(o).trim();
            return t.isEmpty() ? null : Long.parseLong(t);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static String jsonText(JsonNode node, String field) {
        if (node == null || !node.hasNonNull(field)) {
            return null;
        }
        String t = node.get(field).asText("").trim();
        return t.isEmpty() ? null : t;
    }

    private static Boolean boolParam(Map<String, Object> p, String key) {
        Object o = p.get(key);
        if (o == null || String.valueOf(o).isBlank()) {
            return null;
        }
        if (o instanceof Boolean b) {
            return b;
        }
        String t = String.valueOf(o).trim().toLowerCase(Locale.ROOT);
        if ("true".equals(t) || "1".equals(t)) {
            return true;
        }
        if ("false".equals(t) || "0".equals(t)) {
            return false;
        }
        throw ApiException.badRequest(key + " 必须为 true/false");
    }

    private static Long optionalLong(Map<String, Object> p, String key) {
        return parseLongOrNull(p.get(key), key);
    }

    private static Integer optionalIntParam(Map<String, Object> p, String key, int def, int max) {
        Long v = parseLongOrNull(p.get(key), key);
        if (v == null) {
            return def;
        }
        if (v < 0 || v > max) {
            throw ApiException.badRequest(key + " 超出范围 0-" + max);
        }
        return v.intValue();
    }

    /** 官方 ids/ruleIds/objectIds 用逗号分隔字符串；同时兼容 JSON 数组（body 数组进入 __body_<key>）。 */
    private static List<Long> requiredIds(Map<String, Object> p, String key, int max) {
        java.util.LinkedHashSet<Long> out = new java.util.LinkedHashSet<>();
        Object raw = p.get(key);
        if (raw != null) {
            String s = String.valueOf(raw).trim();
            if (!s.isEmpty()) {
                for (String x : s.split(",")) {
                    String t = x.trim();
                    if (t.isEmpty()) {
                        continue;
                    }
                    try {
                        out.add(Long.parseLong(t));
                    } catch (NumberFormatException e) {
                        throw ApiException.badRequest(key + " 必须是逗号分隔的整数列表");
                    }
                }
            }
        }
        Object arr = p.get("__body_" + key);
        if (arr instanceof JsonNode n && n.isArray()) {
            for (JsonNode x : n) {
                if (x.isNumber()) {
                    out.add(x.asLong());
                } else if (x.isTextual()) {
                    try {
                        out.add(Long.parseLong(x.asText().trim()));
                    } catch (NumberFormatException e) {
                        throw ApiException.badRequest(key + " 必须是整数数组");
                    }
                } else {
                    throw ApiException.badRequest(key + " 必须是整数数组");
                }
            }
        }
        if (out.isEmpty()) {
            throw ApiException.badRequest(key + " 必填");
        }
        if (out.size() > max) {
            throw ApiException.badRequest(key + " 一次最多 " + max + " 项");
        }
        return new ArrayList<>(out);
    }

    /** 官方分页语义：pageSize 默认 10，0=不分页，最大 2000（与既有 paged() 的 200 上限区分）。 */
    private Map<String, Object> pagedOfficial(List<Map<String, Object>> all, Map<String, Object> p) {
        int page = intParam(p, "pageNum", 1);
        int size = optionalIntParam(p, "pageSize", 10, 2000);
        if (size == 0) {
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("elements", new ArrayList<>(all));
            Map<String, Object> pg = new LinkedHashMap<>();
            pg.put("totalCount", (long) all.size());
            pg.put("totalPage", all.isEmpty() ? 0L : 1L);
            pg.put("number", page);
            pg.put("size", 0);
            data.put("page", pg);
            return data;
        }
        long total = all.size();
        long offset = (long) (page - 1) * size;
        int from = (int) Math.min(offset, total);
        int to = (int) Math.min(offset + size, total);
        return pagedFromTotal(new ArrayList<>(all.subList(from, to)), page, size, total);
    }

    /** ISO-8601 带偏移时间 → epoch 毫秒（官方 AuditRecord.timestamp 为 Long）。 */
    private static Long epochMs(Object iso) {
        if (iso == null) {
            return null;
        }
        try {
            return java.time.OffsetDateTime.parse(String.valueOf(iso)).toInstant().toEpochMilli();
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static String lower(Object o) {
        if (o == null) {
            return null;
        }
        String s = String.valueOf(o).trim().toLowerCase(Locale.ROOT);
        return s.isEmpty() ? null : s;
    }

    private static List<String> split(Object o) {
        if (o == null) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        for (String s : String.valueOf(o).split(",")) {
            String t = s.trim().toLowerCase(Locale.ROOT);
            if (!t.isEmpty()) {
                out.add(t);
            }
        }
        return out;
    }

    private static long requiredLong(Map<String, Object> p, String key) {
        String raw = p.get(key) == null ? null : String.valueOf(p.get(key)).trim();
        if (raw == null || raw.isEmpty()) {
            throw ApiException.badRequest(key + " 必填");
        }
        try {
            return Long.parseLong(raw);
        } catch (NumberFormatException e) {
            throw ApiException.badRequest(key + " 必须是整数");
        }
    }

    private static Long parseLongOrNull(Object o, String field) {
        if (o == null || String.valueOf(o).isBlank()) {
            return null;
        }
        try {
            return Long.parseLong(String.valueOf(o).trim());
        } catch (NumberFormatException e) {
            throw ApiException.badRequest(field + " 必须是整数");
        }
    }

    private static int intParam(Map<String, Object> p, String key, int def) {
        Long v = parseLongOrNull(p.get(key), key);
        if (v == null) {
            return def;
        }
        if (v < 1 || v > 100000) {
            throw ApiException.badRequest(key + " 超出范围");
        }
        return v.intValue();
    }

    private static ApiException notFound(String message) {
        return new ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", message);
    }

    private static String isoTimeParam(String raw, String field) {
        if (raw == null || raw.isBlank()) {
            throw ApiException.badRequest(field + " 必填");
        }
        String s = raw.trim();
        try {
            return OffsetDateTime.parse(s).toString();
        } catch (DateTimeParseException ignored) {
        }
        try {
            LocalDateTime ldt = LocalDateTime.parse(s.replace('T', ' '),
                DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
            return ldt.atZone(ZoneId.of("Asia/Shanghai")).toOffsetDateTime().toString();
        } catch (DateTimeParseException e) {
            throw ApiException.badRequest(field + " 时间格式应为 yyyy-MM-dd HH:mm:ss 或 ISO-8601 带偏移");
        }
    }

    private Map<String, Object> findHost(long id) {
        for (Map<String, Object> h : platform.listHosts()) {
            if (h.get("id") instanceof Number n && n.longValue() == id) {
                return h;
            }
        }
        return null;
    }

    private Map<String, Object> findDb(long id) {
        for (Map<String, Object> d : platform.listDbInstances(null)) {
            if (d.get("id") instanceof Number n && n.longValue() == id) {
                return d;
            }
        }
        return null;
    }

    private Map<String, Object> paged(List<Map<String, Object>> items, Map<String, Object> p) {
        int page = intParam(p, "pageNum", 1);
        int size = Math.min(intParam(p, "pageSize", Math.max(10, items.size() == 0 ? 10 : items.size())), 200);
        int from = Math.min((page - 1) * size, items.size());
        int to = Math.min(from + size, items.size());
        return pagedFromTotal(new ArrayList<>(items.subList(from, to)), page, size, items.size());
    }

    private Map<String, Object> pagedFromTotal(List<Map<String, Object>> items, int page, int size, long total) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("elements", items);
        data.put("page", pageObj(page, size, total));
        return data;
    }

    private Map<String, Object> pageObj(int page, int size, long total) {
        Map<String, Object> pg = new LinkedHashMap<>();
        pg.put("totalCount", total);
        pg.put("totalPage", size <= 0 ? 0 : (total + size - 1) / size);
        pg.put("number", page);
        pg.put("size", size);
        return pg;
    }
}
