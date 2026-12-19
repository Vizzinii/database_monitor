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
import com.southgrid.demx.model.MetricCatalog;
import com.southgrid.demx.service.ApiTokenService;
import com.southgrid.demx.service.AuditService;
import com.southgrid.demx.service.AuthContext;
import com.southgrid.demx.service.CustomMonitorService;
import com.southgrid.demx.service.DeepSnapshotService;
import com.southgrid.demx.service.IdentityService;
import com.southgrid.demx.service.MetricQueryService;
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
    private final PermissionService permissions;
    private final TimeService times;
    private final ObjectMapper json;

    public DemV2Controller(ApiTokenService tokens, PlatformService platform, MetricQueryService metricQuery,
                           DeepSnapshotService deepSnapshots, AlertPlatformService alertPlatform, AlertEngine alerts,
                           AuditService audit, IdentityService identity, SystemConfigService systemConfig,
                           ResourcePackageService packages, CustomMonitorService customMonitors,
                           PermissionService permissions, TimeService times, ObjectMapper json) {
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
                    "action " + action + " 未在本平台 W3 兼容层实现（不支持，不返回伪成功）", null, "-", start);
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
            case "alert" -> alert(action, p);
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

    private Object alert(String action, Map<String, Object> p) {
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
            case "getAlertRuleGroup" -> {
                long id = requiredLong(p, "id");
                Map<String, Object> t = alertPlatform.getTemplate(id);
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
                yield g;
            }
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
            default -> throw new ApiException(HttpStatus.NOT_IMPLEMENTED, "NOT_IMPLEMENTED", "action 未实现");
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
            long id = requiredLong(p, "id");
            Map<String, Object> q = audit.query(null, null, null, null, null, null, null, 1, 200);
            // no direct get by id API found; scan first page would be wrong → return 501-like notFound
            throw notFound("getAuditRecord 需要按 ID 精确查询；W3 仅实现列表分页");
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
                out.add(m);
            }
        }
        return pagedFromTotal(out, page, size, q.get("total") instanceof Number n ? n.longValue() : out.size());
    }

    private Object user(String action, Map<String, Object> p) {
        permissions.require(PermissionCatalog.USER_MANAGE);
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

    private Map<String, Object> userMap(UserView u) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", u.id());
        m.put("loginName", u.username());
        m.put("realName", u.displayName());
        m.put("enable", "ACTIVE".equals(u.status()));
        m.put("roleId", u.roleIds() == null || u.roleIds().isEmpty() ? null : u.roleIds().get(0));
        m.put("type", 2);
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
            long id = requiredLong(p, "id");
            packages.delete(id);
            return Map.of("deleted", id);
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
