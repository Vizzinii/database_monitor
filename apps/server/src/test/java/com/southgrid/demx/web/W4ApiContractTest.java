package com.southgrid.demx.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.southgrid.demx.common.ApiException;
import com.southgrid.demx.common.TimeService;
import com.southgrid.demx.config.DemxProperties;
import com.southgrid.demx.model.IdentityDtos.RoleRef;
import com.southgrid.demx.model.IdentityDtos.UserCreateRequest;
import com.southgrid.demx.model.IdentityDtos.UserUpdateRequest;
import com.southgrid.demx.model.IdentityDtos.UserView;
import com.southgrid.demx.model.Models.DbInstanceRequest;
import com.southgrid.demx.model.W2Models.AlertConfigRequest;
import com.southgrid.demx.model.W2Models.EventActionRequest;
import com.southgrid.demx.model.W2Models.TemplateRequest;
import com.southgrid.demx.model.W2Models.TemplateRuleRequest;
import com.southgrid.demx.service.AlertEngine;
import com.southgrid.demx.service.AlertPlatformService;
import com.southgrid.demx.service.ApiTokenService;
import com.southgrid.demx.service.AuditService;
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
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.ResponseEntity;

/**
 * W4.5 W4ApiContractTest：新增 DEM API v2 动作的响应形状/分页/错误语义/权限调用断言。
 * <p>不启动 Spring 上下文；直接构造 DemV2Controller + Mockito 服务桩，验证统一 envelope 与 X-Api-Stage。</p>
 */
class W4ApiContractTest {
    private ApiTokenService tokens;
    private PlatformService platform;
    private MetricQueryService metricQuery;
    private DeepSnapshotService deepSnapshots;
    private AlertPlatformService alertPlatform;
    private AlertEngine alerts;
    private AuditService audit;
    private IdentityService identity;
    private SystemConfigService systemConfig;
    private ResourcePackageService packages;
    private CustomMonitorService customMonitors;
    private NotificationService notifications;
    private PermissionService permissions;
    private TimeService times;
    private final ObjectMapper json = new ObjectMapper();
    private DemV2Controller controller;

    @BeforeEach
    void setUp() {
        tokens = mock(ApiTokenService.class);
        platform = mock(PlatformService.class);
        metricQuery = mock(MetricQueryService.class);
        deepSnapshots = mock(DeepSnapshotService.class);
        alertPlatform = mock(AlertPlatformService.class);
        alerts = mock(AlertEngine.class);
        audit = mock(AuditService.class);
        identity = mock(IdentityService.class);
        systemConfig = mock(SystemConfigService.class);
        packages = mock(ResourcePackageService.class);
        customMonitors = mock(CustomMonitorService.class);
        notifications = mock(NotificationService.class);
        permissions = mock(PermissionService.class);
        times = new TimeService(new DemxProperties());
        when(tokens.validate("tok")).thenReturn(new ApiTokenService.ValidatedToken(7L, PermissionService.syntheticAdmin()));
        controller = new DemV2Controller(tokens, platform, metricQuery, deepSnapshots, alertPlatform, alerts, audit,
            identity, systemConfig, packages, customMonitors, notifications, permissions, times, json);
    }

    private ResponseEntity<Map<String, Object>> call(String domain, String action, Map<String, String> extra,
                                                     String token, JsonNode body) {
        Map<String, String> p = new LinkedHashMap<>();
        if (action != null) {
            p.put("action", action);
        }
        if (extra != null) {
            p.putAll(extra);
        }
        return controller.call(domain, p, token, body);
    }

    private ResponseEntity<Map<String, Object>> ok(String domain, String action, Map<String, String> extra) {
        return call(domain, action, extra, "tok", null);
    }

    private JsonNode json(String text) throws Exception {
        return json.readTree(text);
    }

    // ------------------------------------------------------------------ 全量盘点/集合一致性

    @Test
    void implementedSetMatchesW45MatrixAndContainsNoExperimentalAction() {
        Map<String, String> impl = DemV2Controller.implementedActions();
        assertEquals(50, impl.size(), "W4.5 收口后 IMPLEMENTED 应为 50 个 domain:action");
        Set<String> known = DemV2Controller.knownActionNames();
        assertEquals(110, known.size(), "官方去重 action 数应为 110");
        for (Map.Entry<String, String> e : impl.entrySet()) {
            assertTrue(e.getKey().contains(":"));
            String action = e.getKey().substring(e.getKey().indexOf(':') + 1);
            assertTrue(known.contains(action), "IMPLEMENTED 必须是官方出现的 action: " + action);
            assertEquals("GA", e.getValue(), "只把正式接口放进 IMPLEMENTED: " + e.getKey());
        }
        // 19 个 Beta 实验接口（api.md 生命周期阶段 Beta）一律不得进入 IMPLEMENTED。
        for (String beta : List.of("getServerConnections", "getServerConnection", "createServerConnection",
            "modifyServerConnection", "deleteServerConnections", "getDatabaseUsers", "getDatabaseUser",
            "createDatabaseUser", "modifyDatabaseUserPassword", "modifyDatabaseUserPrivilege",
            "resetDatabaseUserPrivilege", "deleteDatabaseUser", "getObjectDDL", "executeSelect",
            "executeDDL", "executeDDLAsync", "querySqlAsyncTask", "cancelSqlAsyncTask", "getDatabaseNodes")) {
            for (String key : impl.keySet()) {
                assertFalse(key.endsWith(":" + beta), "实验动作不得标 GA: " + key);
            }
        }
        // W4.5 新增动作在集合中（逐项）。
        for (String key : List.of("audit:getAuditRecord", "resource:getDatabaseSqls", "resource:getDmIni",
            "resource:deleteMainframe", "resource:createDatabase", "resource:modifyDatabase",
            "resource:deleteDatabase", "alert:getAlertConfigs", "alert:getAlertConfig", "alert:setAlertEnable",
            "alert:markAlertHistories", "alert:getAlertNotifications", "alert:createAlertRuleGroup",
            "alert:modifyAlertRuleGroup", "alert:deleteAlertRuleGroups", "alert:addAlertRulesForGroup",
            "alert:removeAlertRulesFromGroup", "ud_sql:deleteUdSqls", "ud_script:deleteUdScripts",
            "user:createUser", "user:modifyUser")) {
            assertEquals("GA", impl.get(key), "W4.5 新增 GA 动作缺失: " + key);
        }
    }

    @Test
    void unimplementedKnownActionReturns501AndUnknownReturns400WithStructuredEnvelope() {
        ResponseEntity<Map<String, Object>> r = ok("alert", "createAlertConfig", null);
        assertEquals(501, r.getStatusCode().value());
        assertEquals(false, r.getBody().get("successful"));
        assertEquals("NOT_IMPLEMENTED", r.getBody().get("code"));
        assertEquals("-", r.getHeaders().getFirst("X-Api-Stage"));

        ResponseEntity<Map<String, Object>> u = ok("alert", "totallyUnknownAction", null);
        assertEquals(400, u.getStatusCode().value());
        assertEquals("UNKNOWN_ACTION", u.getBody().get("code"));
        assertEquals(false, u.getBody().get("successful"));

        ResponseEntity<Map<String, Object>> noTok = call("resource", "getMainframes", null, null, null);
        assertEquals(401, noTok.getStatusCode().value());
        assertEquals("UNAUTHENTICATED", noTok.getBody().get("code"));
        assertFalse((Boolean) noTok.getBody().get("successful"));
        ResponseEntity<Map<String, Object>> dom = ok("nosuchdomain", "getMainframes", null);
        assertEquals(400, dom.getStatusCode().value());
        assertEquals("INVALID_DOMAIN", dom.getBody().get("code"));
    }

    // ------------------------------------------------------------------ audit:getAuditRecord

    @Test
    void getAuditRecordReturnsSingleOfficialShapedRecordAnd404WhenMissing() {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", 42L);
        row.put("eventTime", "2026-12-20T10:00:00+08:00");
        row.put("actorUserId", 9L);
        row.put("actorName", "admin");
        row.put("action", "user.create");
        row.put("result", "SUCCESS");
        row.put("resourceType", "USER");
        row.put("resourceId", "12");
        row.put("detail", Map.of("k", "v"));
        row.put("clientIp", "127.0.0.1");
        when(audit.get(42L)).thenReturn(row);
        ResponseEntity<Map<String, Object>> r = ok("audit", "getAuditRecord", Map.of("id", "42"));
        assertEquals(200, r.getStatusCode().value());
        assertEquals("GA", r.getHeaders().getFirst("X-Api-Stage"));
        assertEquals(true, r.getBody().get("successful"));
        assertEquals("success", r.getBody().get("message"));
        @SuppressWarnings("unchecked")
        Map<String, Object> d = (Map<String, Object>) r.getBody().get("data");
        assertEquals(42L, d.get("id"));
        assertEquals("user.create", d.get("operation"));
        assertEquals("USER", d.get("module"));
        assertEquals(0, d.get("status"));
        assertEquals("admin", d.get("loginUserName"));
        assertNotNull(d.get("timestamp"));
        assertTrue(d.get("timestamp") instanceof Long);
        verify(permissions).require(PermissionCatalog.AUDIT_VIEW);

        when(audit.get(99L)).thenThrow(ApiException.notFound("审计记录不存在: 99"));
        ResponseEntity<Map<String, Object>> nf = ok("audit", "getAuditRecord", Map.of("id", "99"));
        assertEquals(404, nf.getStatusCode().value());
        assertFalse((Boolean) nf.getBody().get("successful"));
        assertEquals("NOT_FOUND", nf.getBody().get("code"));
        assertEquals(400, ok("audit", "getAuditRecord", null).getStatusCode().value());
    }

    @Test
    void getAuditRecordRespectsPermissionDenial() {
        doThrow(ApiException.forbidden("FORBIDDEN", "nope")).when(permissions).require("audit.view");
        ResponseEntity<Map<String, Object>> r = ok("audit", "getAuditRecord", Map.of("id", "42"));
        assertEquals(403, r.getStatusCode().value());
        assertFalse((Boolean) r.getBody().get("successful"));
        verify(audit, never()).get(anyLong());
    }

    // ------------------------------------------------------------------ resource: getDmIni / getDatabaseSqls

    @Test
    void getDmIniPaginatesSnapshotRowsAndExposesColNames() {
        List<Map<String, Object>> rows = new ArrayList<>();
        rows.add(new LinkedHashMap<>(Map.of("PARA_NAME", "CTL_PATH", "PARA_VALUE", "/dm/ctl")));
        rows.add(new LinkedHashMap<>(Map.of("PARA_NAME", "MAX_SESSIONS", "PARA_VALUE", "100")));
        Map<String, Object> snap = new LinkedHashMap<>();
        snap.put("hasData", true);
        snap.put("collectedAt", "2026-12-20T10:00:00+08:00");
        snap.put("rows", rows);
        when(deepSnapshots.latest(5L, "INI")).thenReturn(snap);

        ResponseEntity<Map<String, Object>> r = ok("resource", "getDmIni",
            Map.of("dbId", "5", "pageNum", "1", "pageSize", "1"));
        assertEquals(200, r.getStatusCode().value());
        assertEquals("GA", r.getHeaders().getFirst("X-Api-Stage"));
        @SuppressWarnings("unchecked")
        Map<String, Object> d = (Map<String, Object>) r.getBody().get("data");
        assertTrue(((List<?>) d.get("elements")).size() == 1);
        assertTrue(((List<?>) d.get("colNames")).containsAll(List.of("PARA_NAME", "PARA_VALUE")));
        @SuppressWarnings("unchecked")
        Map<String, Object> page = (Map<String, Object>) d.get("page");
        assertEquals(2L, ((Number) page.get("totalCount")).longValue());
        assertEquals(2L, ((Number) page.get("totalPage")).longValue());

        // pageSize=0 官方语义：不分页，全部返回。
        @SuppressWarnings("unchecked")
        Map<String, Object> all = (Map<String, Object>) ok("resource", "getDmIni",
            Map.of("dbId", "5", "pageSize", "0")).getBody().get("data");
        assertEquals(2, ((List<?>) all.get("elements")).size());
        // 超过官方上限 pageSize=2000 → 400，不能静默截断。
        assertEquals(400, ok("resource", "getDmIni", Map.of("dbId", "5", "pageSize", "2001"))
            .getStatusCode().value());
        assertEquals(400, ok("resource", "getDmIni", Map.of()).getStatusCode().value());
    }

    @Test
    void getDatabaseSqlsMapsSqlDetailRowsAndValidatesRange() {
        List<Map<String, Object>> rows = new ArrayList<>();
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("SQL_TEXT", "select * from T where id = 1");
        row.put("SESS_ID", 88);
        row.put("EXEC_TIME", 1500);
        row.put("FINISH_TIME", "2026-12-20 10:00:00");
        rows.add(row);
        Map<String, Object> snap = new LinkedHashMap<>();
        snap.put("hasData", true);
        snap.put("collectedAt", "2026-12-20T10:00:00+08:00");
        snap.put("rowCount", 1);
        snap.put("rows", rows);
        when(deepSnapshots.latest(5L, "SQL_DETAIL")).thenReturn(snap);

        Map<String, String> q = new LinkedHashMap<>();
        q.put("dbId", "5");
        q.put("startTime", "2026-12-20 09:00:00");
        q.put("endTime", "2026-12-20 11:00:00");
        ResponseEntity<Map<String, Object>> r = ok("resource", "getDatabaseSqls", q);
        assertEquals(200, r.getStatusCode().value());
        @SuppressWarnings("unchecked")
        Map<String, Object> d = (Map<String, Object>) r.getBody().get("data");
        assertEquals(5L, ((Number) d.get("dbId")).longValue());
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> els = (List<Map<String, Object>>) d.get("elements");
        assertEquals(1, els.size());
        assertEquals("select * from T where id = 1", els.get(0).get("sqlText"));
        assertEquals(88L, ((Number) els.get(0).get("sessId")).longValue());
        assertEquals(1500L, ((Number) els.get(0).get("timeUsed")).longValue());
        assertTrue(els.get(0).get("endTime") instanceof Long);
        assertNull(els.get(0).get("userName"));

        Map<String, String> bad = new LinkedHashMap<>(q);
        bad.remove("startTime");
        assertEquals(400, ok("resource", "getDatabaseSqls", bad).getStatusCode().value());
        Map<String, String> badFmt = new LinkedHashMap<>(q);
        badFmt.put("startTime", "not-a-time");
        assertEquals(400, ok("resource", "getDatabaseSqls", badFmt).getStatusCode().value());
        Map<String, String> rev = new LinkedHashMap<>(q);
        rev.put("startTime", "2026-12-20 12:00:00");
        assertEquals(400, ok("resource", "getDatabaseSqls", rev).getStatusCode().value());
        Map<String, String> errType = new LinkedHashMap<>(q);
        errType.put("analysisType", "3");
        assertEquals(400, ok("resource", "getDatabaseSqls", errType).getStatusCode().value());
        Map<String, String> notAllowed = new LinkedHashMap<>(q);
        notAllowed.put("analysisType", "2");
        assertEquals(400, ok("resource", "getDatabaseSqls", notAllowed).getStatusCode().value());
    }

    // ------------------------------------------------------------------ alert additions

    private Map<String, Object> configMap(boolean enabled) {
        Map<String, Object> c = new LinkedHashMap<>();
        c.put("id", 3L);
        c.put("name", "db-cpu");
        c.put("description", "desc");
        c.put("templateId", 11L);
        c.put("templateName", "tpl");
        c.put("targetType", "DB");
        c.put("targetId", 5L);
        c.put("targetName", "db5");
        c.put("enabled", enabled);
        c.put("channelIds", List.of(1L));
        c.put("createdBy", 9L);
        c.put("createdAt", "2026-12-20T10:00:00+08:00");
        return c;
    }

    private Map<String, Object> templateMap(long id, String name, String desc, List<TemplateRuleRequest> rules) {
        Map<String, Object> t = new LinkedHashMap<>();
        t.put("id", id);
        t.put("name", name);
        t.put("description", desc);
        t.put("createdAt", "2026-12-20T10:00:00+08:00");
        List<Map<String, Object>> rs = new ArrayList<>();
        long rid = 500;
        for (TemplateRuleRequest r : rules) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", r.id() == null ? rid : r.id());
            m.put("metric", r.metric());
            m.put("compareOp", r.compareOp());
            m.put("thresholdValue", r.thresholdValue());
            m.put("windowSec", r.windowSec());
            m.put("aggFunc", r.aggFunc());
            m.put("consecutiveTimes", r.consecutiveTimes());
            m.put("durationSec", r.durationSec());
            m.put("severity", r.severity());
            m.put("enabled", r.enabled() == null || r.enabled());
            m.put("description", r.description());
            rs.add(m);
            rid++;
        }
        t.put("rules", rs);
        return t;
    }

    private void stubAlertChannels() {
        when(notifications.listChannels()).thenReturn(List.of(
            new LinkedHashMap<>(Map.of("id", 1L, "type", "SMTP")),
            new LinkedHashMap<>(Map.of("id", 2L, "type", "WEBHOOK"))));
    }

    @Test
    void getAlertConfigsAndConfigExposeOfficialShape() {
        stubAlertChannels();
        when(alertPlatform.listConfigs()).thenReturn(List.of(configMap(true)));
        when(alertPlatform.getTemplate(11L)).thenReturn(templateMap(11L, "tpl", "d",
            List.of(new TemplateRuleRequest(1L, "host.cpu.usage_percent", ">", 80.0, 0, "last", 1, 0,
                "WARN", true, null))));
        when(alertPlatform.getConfig(3L)).thenReturn(configMap(true));

        ResponseEntity<Map<String, Object>> r = ok("alert", "getAlertConfigs", Map.of("name", "cpu"));
        assertEquals(200, r.getStatusCode().value());
        @SuppressWarnings("unchecked")
        Map<String, Object> d = (Map<String, Object>) r.getBody().get("data");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> els = (List<Map<String, Object>>) d.get("elements");
        assertEquals(1, els.size());
        Map<String, Object> c = els.get(0);
        assertEquals(true, c.get("mailNotification"));
        assertEquals(false, c.get("customNotification"));
        assertEquals(true, c.get("enable"));
        assertEquals(0L, ((Number) c.get("gid")).longValue());
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> groups = (List<Map<String, Object>>) c.get("ruleGroups");
        assertEquals(1, groups.size());
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> rules = (List<Map<String, Object>>) groups.get(0).get("rules");
        assertEquals("host.cpu.usage_percent", rules.get(0).get("itemId"));
        assertEquals(">", rules.get(0).get("operation"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> resources = (List<Map<String, Object>>) c.get("resources");
        assertEquals("DB", resources.get(0).get("type"));
        assertEquals(5L, ((Number) resources.get(0).get("id")).longValue());
        // name 过滤：不匹配 → 空列表
        @SuppressWarnings("unchecked")
        Map<String, Object> none = (Map<String, Object>) ok("alert", "getAlertConfigs",
            Map.of("name", "no-such")).getBody().get("data");
        assertEquals(0, ((List<?>) none.get("elements")).size());

        ResponseEntity<Map<String, Object>> one = ok("alert", "getAlertConfig", Map.of("id", "3"));
        assertEquals(200, one.getStatusCode().value());
        @SuppressWarnings("unchecked")
        Map<String, Object> single = (Map<String, Object>) one.getBody().get("data");
        assertEquals(3L, ((Number) single.get("id")).longValue());
        assertEquals(400, ok("alert", "getAlertConfig", null).getStatusCode().value());
    }

    @Test
    void setAlertEnableTogglesExistingConfigWithoutLosingFields() {
        stubAlertChannels();
        when(alertPlatform.getConfig(3L)).thenReturn(configMap(true), configMap(false));
        when(alertPlatform.getTemplate(11L)).thenReturn(templateMap(11L, "tpl", "d", List.of()));
        when(alertPlatform.updateConfig(eq(3L), any(AlertConfigRequest.class))).thenReturn(configMap(false));

        ResponseEntity<Map<String, Object>> r = ok("alert", "setAlertEnable",
            Map.of("id", "3", "enable", "false"));
        assertEquals(200, r.getStatusCode().value());
        @SuppressWarnings("unchecked")
        Map<String, Object> d = (Map<String, Object>) r.getBody().get("data");
        assertEquals(false, d.get("enable"));
        ArgumentCaptor<AlertConfigRequest> cap = ArgumentCaptor.forClass(AlertConfigRequest.class);
        verify(alertPlatform).updateConfig(eq(3L), cap.capture());
        AlertConfigRequest req = cap.getValue();
        assertEquals("db-cpu", req.name());
        assertEquals(11L, req.templateId());
        assertEquals("DB", req.targetType());
        assertEquals(5L, req.targetId());
        assertEquals(false, req.enabled());
        assertEquals(List.of(1L), req.channelIds());
        // 缺 enable → 400，不默认成 true/false。
        assertEquals(400, ok("alert", "setAlertEnable", Map.of("id", "3")).getStatusCode().value());
    }

    @Test
    void markAlertHistoriesClosesOnlyOpenEventsAndRejectsTooManyIds() {
        when(alerts.getEvent(1L)).thenReturn(new LinkedHashMap<>(Map.of("id", 1L, "status", "ACTIVE")));
        when(alerts.getEvent(2L)).thenReturn(new LinkedHashMap<>(Map.of("id", 2L, "status", "CLOSED")));
        ResponseEntity<Map<String, Object>> r = ok("alert", "markAlertHistories", Map.of("ids", "1,2"));
        assertEquals(200, r.getStatusCode().value());
        @SuppressWarnings("unchecked")
        Map<String, Object> d = (Map<String, Object>) r.getBody().get("data");
        assertEquals(2, ((Number) d.get("requested")).intValue());
        assertEquals(1, ((Number) d.get("marked")).intValue());
        verify(alertPlatform).close(eq(1L), any(EventActionRequest.class));
        verify(alertPlatform, never()).close(eq(2L), any(EventActionRequest.class));

        StringBuilder many = new StringBuilder();
        for (int i = 1; i <= 101; i++) {
            many.append(i == 1 ? "" : ",").append(i);
        }
        assertEquals(400, ok("alert", "markAlertHistories", Map.of("ids", many.toString()))
            .getStatusCode().value());
        assertEquals(400, ok("alert", "markAlertHistories", null).getStatusCode().value());
        assertEquals(400, ok("alert", "markAlertHistories", Map.of("ids", "1,x"))
            .getStatusCode().value());
    }

    @Test
    void getAlertNotificationsMapsChannelRecordsToOfficialShape() {
        stubAlertChannels();
        Map<String, Object> rec = new LinkedHashMap<>();
        rec.put("eventId", 7L);
        rec.put("channelId", 1L);
        rec.put("status", "SENT");
        when(notifications.listRecords(isNull(), isNull(), eq(7L), eq(500))).thenReturn(List.of(rec));
        when(alerts.getEvent(7L)).thenReturn(new LinkedHashMap<>(Map.of("id", 7L, "status", "ACTIVE")));
        ResponseEntity<Map<String, Object>> r = ok("alert", "getAlertNotifications",
            Map.of("alertHistoryId", "7"));
        assertEquals(200, r.getStatusCode().value());
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> d = (List<Map<String, Object>>) r.getBody().get("data");
        assertEquals(1, d.size());
        assertEquals(7L, ((Number) d.get(0).get("alertHistoryId")).longValue());
        assertEquals("SUCCESS", d.get(0).get("mailNotificationStatus"));
        assertEquals("NO", d.get(0).get("customNotificationStatus"));
        assertEquals(false, d.get(0).get("solved"));
        assertTrue(d.get(0).containsKey("userId"));
        assertTrue(d.get(0).containsKey("userName"));
    }

    @Test
    void createAndModifyAlertRuleGroupTranslateOfficiallyNamedRules() throws Exception {
        when(alertPlatform.createTemplate(any(TemplateRequest.class))).thenAnswer(inv -> {
            TemplateRequest req = inv.getArgument(0);
            return templateMap(100L, req.name(), req.description(), req.rules());
        });
        JsonNode body = json("{\"name\":\"g1\",\"desc\":\"d\",\"gid\":0,\"rules\":[{\"itemId\":\"host.cpu.usage_percent\",\"operation\":\">\",\"value1\":\"80\",\"level\":\"critical\",\"customMessage\":\"hi\"}]}");
        ResponseEntity<Map<String, Object>> r = call("alert", "createAlertRuleGroup", null, "tok", body);
        assertEquals(200, r.getStatusCode().value());
        @SuppressWarnings("unchecked")
        Map<String, Object> d = (Map<String, Object>) r.getBody().get("data");
        assertEquals(100L, ((Number) d.get("id")).longValue());
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> rules = (List<Map<String, Object>>) d.get("rules");
        assertEquals("host.cpu.usage_percent", rules.get(0).get("itemId"));
        assertEquals(">", rules.get(0).get("operation"));
        assertEquals("80.0", rules.get(0).get("value1"));
        assertEquals("critical", rules.get(0).get("level"));
        ArgumentCaptor<TemplateRequest> cap = ArgumentCaptor.forClass(TemplateRequest.class);
        verify(alertPlatform).createTemplate(cap.capture());
        TemplateRuleRequest tr = cap.getValue().rules().get(0);
        assertEquals("host.cpu.usage_percent", tr.metric());
        assertEquals(80.0, tr.thresholdValue());
        assertEquals("CRITICAL", tr.severity());
        assertEquals(0, tr.windowSec());
        assertEquals("last", tr.aggFunc());

        // 官方双目阈值 / 字符串过滤 / 自定义监控项 / 分组在本平台无对应能力 → 明确 400。
        for (String bad : List.of(
            "{\"name\":\"x\",\"rules\":[{\"itemId\":\"host.cpu.usage_percent\",\"operation\":\">\",\"value1\":\"1\",\"value2\":\"2\",\"level\":\"info\"}]}",
            "{\"name\":\"x\",\"rules\":[{\"itemId\":\"host.cpu.usage_percent\",\"operation\":\">\",\"value1\":\"1\",\"level\":\"info\",\"strFilters\":[{\"content\":\"x\"}]}]}",
            "{\"name\":\"x\",\"gid\":5,\"rules\":[{\"itemId\":\"host.cpu.usage_percent\",\"operation\":\">\",\"value1\":\"1\",\"level\":\"info\"}]}",
            "{\"name\":\"x\",\"rules\":[{\"itemId\":2001,\"operation\":\">\",\"value1\":\"1\",\"level\":\"info\"}]}",
            "{\"name\":\"x\",\"rules\":[{\"itemId\":\"host.cpu.usage_percent\",\"operation\":\">\",\"value1\":\"1\",\"level\":\"bogus\"}]}",
            "{\"name\":\"x\",\"rules\":[]}")) {
            ResponseEntity<Map<String, Object>> br = call("alert", "createAlertRuleGroup", null, "tok", json(bad));
            assertEquals(400, br.getStatusCode().value(), bad);
            assertEquals(false, br.getBody().get("successful"));
        }

        Map<String, Object> existing = templateMap(100L, "g1", "d",
            List.of(new TemplateRuleRequest(501L, "host.cpu.usage_percent", ">", 80.0, 0, "last", 1, 0,
                "WARN", false, null)));
        when(alertPlatform.getTemplate(100L)).thenReturn(existing);
        when(alertPlatform.updateTemplate(eq(100L), any(TemplateRequest.class))).thenAnswer(inv -> {
            TemplateRequest req = inv.getArgument(1);
            return templateMap(100L, req.name(), req.description(), req.rules());
        });
        JsonNode mod = json("{\"name\":\"g1\",\"desc\":\"d\",\"id\":100,\"rules\":[{\"id\":501,\"itemId\":\"host.cpu.usage_percent\",\"operation\":\">\",\"value1\":\"90\",\"level\":\"info\"}]}");
        ResponseEntity<Map<String, Object>> mr = call("alert", "modifyAlertRuleGroup",
            new LinkedHashMap<>(Map.of("id", "100")), "tok", mod);
        assertEquals(200, mr.getStatusCode().value());
        ArgumentCaptor<TemplateRequest> mcap = ArgumentCaptor.forClass(TemplateRequest.class);
        verify(alertPlatform).updateTemplate(eq(100L), mcap.capture());
        TemplateRuleRequest kept = mcap.getValue().rules().get(0);
        assertEquals(501L, kept.id());
        // 官方 Rule 没有 enabled 字段：既有规则保留原启用态；阈值被新请求更新。
        assertEquals(false, kept.enabled());
        assertEquals(90.0, kept.thresholdValue());
        assertEquals("INFO", kept.severity());
    }

    @Test
    void addRemoveAndDeleteAlertGroupsUseExistingTemplateService() throws Exception {
        Map<String, Object> tpl = templateMap(20L, "t", "d",
            List.of(new TemplateRuleRequest(71L, "host.cpu.usage_percent", ">", 80.0, 0, "last", 1, 0,
                "WARN", true, null)));
        when(alertPlatform.getTemplate(20L)).thenReturn(tpl);
        when(alertPlatform.updateTemplate(eq(20L), any(TemplateRequest.class))).thenAnswer(inv -> {
            TemplateRequest req = inv.getArgument(1);
            return templateMap(20L, req.name(), req.description(), req.rules());
        });
        JsonNode add = json("{\"id\":20,\"rules\":[{\"itemId\":\"host.mem.usage_percent\",\"operation\":\">=\",\"value1\":\"70\",\"level\":\"info\"}]}");
        ResponseEntity<Map<String, Object>> ar = call("alert", "addAlertRulesForGroup", null, "tok", add);
        assertEquals(200, ar.getStatusCode().value());
        ArgumentCaptor<TemplateRequest> cap = ArgumentCaptor.forClass(TemplateRequest.class);
        verify(alertPlatform).updateTemplate(eq(20L), cap.capture());
        assertEquals(2, cap.getValue().rules().size());
        assertEquals(71L, cap.getValue().rules().get(0).id());

        // add 之后模板有两条规则（71 + 新增 ruleId=72），再验证 remove 只删指定 id。
        Map<String, Object> tpl2 = templateMap(20L, "t", "d", List.of(
            new TemplateRuleRequest(71L, "host.cpu.usage_percent", ">", 80.0, 0, "last", 1, 0, "WARN", true, null),
            new TemplateRuleRequest(72L, "host.mem.usage_percent", ">=", 70.0, 0, "last", 1, 0, "INFO", true, null)));
        when(alertPlatform.getTemplate(20L)).thenReturn(tpl2);

        ResponseEntity<Map<String, Object>> rr = ok("alert", "removeAlertRulesFromGroup",
            Map.of("id", "20", "ruleIds", "71"));
        assertEquals(200, rr.getStatusCode().value());
        ArgumentCaptor<TemplateRequest> cap2 = ArgumentCaptor.forClass(TemplateRequest.class);
        verify(alertPlatform, times(2)).updateTemplate(eq(20L), cap2.capture());
        assertEquals(1, cap2.getValue().rules().size());
        assertEquals(400, ok("alert", "removeAlertRulesFromGroup",
            Map.of("id", "20", "ruleIds", "999")).getStatusCode().value());

        when(alertPlatform.deleteTemplate(20L)).thenReturn(Map.of("deleted", true));
        assertEquals(200, ok("alert", "deleteAlertRuleGroups", Map.of("ids", "20")).getStatusCode().value());
        verify(alertPlatform).deleteTemplate(20L);
        assertEquals(400, ok("alert", "deleteAlertRuleGroups", null).getStatusCode().value());
    }

    // ------------------------------------------------------------------ ud deletes

    @Test
    void deleteUdActionsUseCustomMonitorServiceAndCheckType() {
        when(customMonitors.get(3L)).thenReturn(new LinkedHashMap<>(Map.of("id", 3L, "monitorType", "SQL")));
        when(customMonitors.get(4L)).thenReturn(new LinkedHashMap<>(Map.of("id", 4L, "monitorType", "SCRIPT")));
        ResponseEntity<Map<String, Object>> r = ok("ud_sql", "deleteUdSqls", Map.of("ids", "3"));
        assertEquals(200, r.getStatusCode().value());
        @SuppressWarnings("unchecked")
        Map<String, Object> d = (Map<String, Object>) r.getBody().get("data");
        assertEquals(1, ((Number) d.get("deleted")).intValue());
        verify(customMonitors).delete(3L);
        // 类型不符：SQL 域删除 SCRIPT 记录 → 404，不删
        assertEquals(404, ok("ud_sql", "deleteUdSqls", Map.of("ids", "4")).getStatusCode().value());
        verify(customMonitors, never()).delete(4L);
        assertEquals(400, ok("ud_sql", "deleteUdSqls", null).getStatusCode().value());
        // SCRIPT 域删 SCRIPT 正常
        assertEquals(200, ok("ud_script", "deleteUdScripts", Map.of("ids", "4")).getStatusCode().value());
        verify(customMonitors).delete(4L);
    }

    // ------------------------------------------------------------------ user writes

    private UserView userView(long id, String username, String displayName, String status, List<Long> roleIds) {
        return new UserView(id, username, displayName, status, true, 0, null, null,
            "2026-12-20T10:00:00+08:00", "2026-12-20T10:00:00+08:00", roleIds,
            List.of(new RoleRef(roleIds.isEmpty() ? 0 : roleIds.get(0), "OP", "Operator")));
    }

    @Test
    void createUserMapsOfficialFieldsToIdentityService() throws Exception {
        when(identity.createUser(any(UserCreateRequest.class))).thenReturn(userView(9L, "alice", "Alice", "ACTIVE", List.of(2L)));
        JsonNode body = json("{\"loginName\":\"alice\",\"realName\":\"Alice\",\"pwd\":\"Some#Passw0rd1\",\"roleId\":2,\"enable\":true}");
        ResponseEntity<Map<String, Object>> r = call("user", "createUser", null, "tok", body);
        assertEquals(200, r.getStatusCode().value());
        @SuppressWarnings("unchecked")
        Map<String, Object> d = (Map<String, Object>) r.getBody().get("data");
        assertEquals("alice", d.get("loginName"));
        assertEquals("Alice", d.get("realName"));
        assertEquals(true, d.get("enable"));
        assertEquals(2L, ((Number) d.get("roleId")).longValue());
        assertEquals(2, d.get("type"));
        ArgumentCaptor<UserCreateRequest> cap = ArgumentCaptor.forClass(UserCreateRequest.class);
        verify(identity).createUser(cap.capture());
        assertEquals("alice", cap.getValue().username());
        assertEquals("Alice", cap.getValue().displayName());
        assertEquals("Some#Passw0rd1", cap.getValue().password());
        assertEquals(List.of(2L), cap.getValue().roleIds());
        verify(identity, never()).updateUser(anyLong(), any(UserUpdateRequest.class));

        // 不存在的必填字段 → 400，不调 service
        assertEquals(400, call("user", "createUser", null, "tok",
            json("{\"loginName\":\"bob\",\"realName\":\"Bob\",\"roleId\":2}")).getStatusCode().value());
        // email/phone/description 在 DEMX 无列 → 明确 400 UNSUPPORTED_PARAMETER，不静默丢弃
        ResponseEntity<Map<String, Object>> unsup = call("user", "createUser", null, "tok",
            json("{\"loginName\":\"bob\",\"realName\":\"Bob\",\"pwd\":\"Some#Passw0rd1\",\"roleId\":2,\"email\":\"b@x.com\"}"));
        assertEquals(400, unsup.getStatusCode().value());
        assertEquals("UNSUPPORTED_PARAMETER", unsup.getBody().get("code"));
        verify(identity, times(1)).createUser(any(UserCreateRequest.class));
        // enable=false：先建后禁用（两步都有审计）
        when(identity.createUser(any(UserCreateRequest.class))).thenReturn(userView(10L, "bob", "Bob", "ACTIVE", List.of(2L)));
        when(identity.updateUser(eq(10L), any(UserUpdateRequest.class))).thenReturn(userView(10L, "bob", "Bob", "DISABLED", List.of(2L)));
        ResponseEntity<Map<String, Object>> dr = call("user", "createUser", null, "tok",
            json("{\"loginName\":\"bob\",\"realName\":\"Bob\",\"pwd\":\"Some#Passw0rd1\",\"roleId\":2,\"enable\":false}"));
        assertEquals(200, dr.getStatusCode().value());
        @SuppressWarnings("unchecked")
        Map<String, Object> dd = (Map<String, Object>) dr.getBody().get("data");
        assertEquals(false, dd.get("enable"));
        verify(identity).updateUser(eq(10L), any(UserUpdateRequest.class));
    }

    @Test
    void modifyUserUpdatesProfileRolesOrPasswordWithoutSilentSuccess() throws Exception {
        when(identity.updateUser(eq(9L), any(UserUpdateRequest.class)))
            .thenReturn(userView(9L, "alice", "Alice2", "DISABLED", List.of(3L)));
        JsonNode body = json("{\"id\":9,\"realName\":\"Alice2\",\"enable\":false,\"roleId\":3}");
        ResponseEntity<Map<String, Object>> r = call("user", "modifyUser", null, "tok", body);
        assertEquals(200, r.getStatusCode().value());
        ArgumentCaptor<UserUpdateRequest> cap = ArgumentCaptor.forClass(UserUpdateRequest.class);
        verify(identity).updateUser(eq(9L), cap.capture());
        assertEquals("Alice2", cap.getValue().displayName());
        assertEquals(List.of(3L), cap.getValue().roleIds());
        assertEquals("DISABLED", cap.getValue().status());
        verify(identity, never()).resetPassword(anyLong(), any());
        @SuppressWarnings("unchecked")
        Map<String, Object> d = (Map<String, Object>) r.getBody().get("data");
        assertEquals(false, d.get("enable"));
        assertEquals("Alice2", d.get("realName"));

        ResponseEntity<Map<String, Object>> unsup2 = call("user", "modifyUser", null, "tok",
            json("{\"id\":9,\"phone\":\"13900000000\"}"));
        assertEquals(400, unsup2.getStatusCode().value());
        assertEquals("UNSUPPORTED_PARAMETER", unsup2.getBody().get("code"));
        assertEquals(400, call("user", "modifyUser", null, "tok", json("{\"id\":9}"))
            .getStatusCode().value());
        assertEquals(400, call("user", "modifyUser", null, "tok", json("{\"realName\":\"x\"}"))
            .getStatusCode().value());
    }

    // ------------------------------------------------------------------ resource DB/host writes

    private Map<String, Object> hostMap(long id, String ip) {
        Map<String, Object> h = new LinkedHashMap<>();
        h.put("id", id);
        h.put("name", "h" + id);
        h.put("innerIp", ip);
        h.put("outerIp", ip);
        h.put("ipList", List.of(ip));
        return h;
    }

    private Map<String, Object> dbMap(long id, long hostId, int port) {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("id", id);
        d.put("hostId", hostId);
        d.put("name", "db" + id);
        d.put("instanceName", "db" + id);
        d.put("host", "10.0.0.7");
        d.put("port", port);
        d.put("status", "UNKNOWN");
        d.put("serviceName", null);
        d.put("connectParams", null);
        d.put("description", "x");
        d.put("createdAt", "2026-12-20T10:00:00+08:00");
        d.put("lastReportAt", null);
        d.put("version", null);
        return d;
    }

    @Test
    void createDatabaseMapsOfficialFieldsAndRejectsUnsupportedConfig() throws Exception {
        when(platform.listHosts()).thenReturn(List.of(hostMap(7L, "10.0.0.7")));
        when(platform.createDbInstance(any(DbInstanceRequest.class))).thenReturn(dbMap(55L, 7L, 5236));
        when(platform.getDbInstance(55L)).thenReturn(dbMap(55L, 7L, 5236));
        JsonNode body = json("{\"mfId\":7,\"port\":5236,\"userName\":\"SYSDBA\",\"password\":\"Passw0rd!\",\"name\":\"db1\",\"desc\":\"x\"}");
        ResponseEntity<Map<String, Object>> r = call("resource", "createDatabase", null, "tok", body);
        assertEquals(200, r.getStatusCode().value());
        ArgumentCaptor<DbInstanceRequest> cap = ArgumentCaptor.forClass(DbInstanceRequest.class);
        verify(platform).createDbInstance(cap.capture());
        DbInstanceRequest req = cap.getValue();
        assertEquals(7L, req.hostId());
        assertEquals("db1", req.name());
        assertEquals(5236, req.port());
        assertEquals("SYSDBA", req.username());
        assertEquals("Passw0rd!", req.password());
        assertEquals("10.0.0.7", req.host());
        assertEquals("DB", req.siteType());
        assertEquals("DM8", req.dbType());
        @SuppressWarnings("unchecked")
        Map<String, Object> d = (Map<String, Object>) r.getBody().get("data");
        assertEquals(55L, ((Number) d.get("id")).longValue());
        assertEquals(5236, ((Number) d.get("port")).intValue());
        assertEquals("DB", d.get("type"));

        ResponseEntity<Map<String, Object>> bad = call("resource", "createDatabase", null, "tok",
            json("{\"mfId\":7,\"port\":5236,\"userName\":\"SYSDBA\",\"password\":\"Passw0rd!\",\"config\":\"gather_db_info_freq=[60]\"}"));
        assertEquals(400, bad.getStatusCode().value());
        assertEquals("UNSUPPORTED_PARAMETER", bad.getBody().get("code"));
        ResponseEntity<Map<String, Object>> cluster = call("resource", "createDatabase", null, "tok",
            json("{\"mfId\":7,\"port\":5236,\"userName\":\"SYSDBA\",\"password\":\"x\",\"type\":\"SP\"}"));
        assertEquals(400, cluster.getStatusCode().value());
        assertEquals(400, call("resource", "createDatabase", null, "tok",
            json("{\"mfId\":7,\"port\":5236,\"userName\":\"SYSDBA\"}")).getStatusCode().value());
    }

    @Test
    void modifyAndDeleteDatabaseAndDeleteMainframeDelegateToPlatformService() throws Exception {
        when(platform.getDbInstance(55L)).thenReturn(dbMap(55L, 7L, 5237));
        when(platform.updateDbInstance(eq(55L), any(DbInstanceRequest.class))).thenReturn(dbMap(55L, 7L, 5237));
        JsonNode body = json("{\"id\":55,\"port\":5237,\"desc\":\"x\"}");
        ResponseEntity<Map<String, Object>> r = call("resource", "modifyDatabase", null, "tok", body);
        assertEquals(200, r.getStatusCode().value());
        ArgumentCaptor<DbInstanceRequest> cap = ArgumentCaptor.forClass(DbInstanceRequest.class);
        verify(platform).updateDbInstance(eq(55L), cap.capture());
        assertEquals(5237, cap.getValue().port());
        assertNull(cap.getValue().password());
        @SuppressWarnings("unchecked")
        Map<String, Object> d = (Map<String, Object>) r.getBody().get("data");
        assertEquals(5237, ((Number) d.get("port")).intValue());

        assertEquals(200, ok("resource", "deleteDatabase", Map.of("id", "55")).getStatusCode().value());
        verify(platform).deleteDbInstance(55L);
        assertEquals(200, ok("resource", "deleteMainframe", Map.of("id", "7")).getStatusCode().value());
        verify(platform).deleteHost(7L);
        assertEquals(400, ok("resource", "deleteDatabase", null).getStatusCode().value());
        assertEquals(400, ok("resource", "deleteMainframe", null).getStatusCode().value());
    }

    @Test
    void deleteResourcePkgsAcceptsOfficialCommaSeparatedIds() {
        ResponseEntity<Map<String, Object>> r = ok("resource_pkg", "deleteResourcePkgs", Map.of("ids", "11,12"));
        assertEquals(200, r.getStatusCode().value());
        verify(packages).delete(11L);
        verify(packages).delete(12L);
        @SuppressWarnings("unchecked")
        Map<String, Object> d = (Map<String, Object>) r.getBody().get("data");
        assertEquals(2, ((Number) d.get("deleted")).intValue());
        // 旧单 id 兼容
        assertEquals(200, ok("resource_pkg", "deleteResourcePkgs", Map.of("id", "13")).getStatusCode().value());
        verify(packages).delete(13L);
    }
}
