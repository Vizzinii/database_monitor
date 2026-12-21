package com.southgrid.demx.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.southgrid.demx.common.ApiException;
import com.southgrid.demx.common.TimeService;
import com.southgrid.demx.config.DemxProperties;
import com.southgrid.demx.service.AlertEngine;
import com.southgrid.demx.service.AlertPlatformService;
import com.southgrid.demx.service.ApiTokenService;
import com.southgrid.demx.service.AuditService;
import com.southgrid.demx.service.AuthContext;
import com.southgrid.demx.service.CustomMonitorService;
import com.southgrid.demx.service.DeepSnapshotService;
import com.southgrid.demx.service.IdentityService;
import com.southgrid.demx.service.MetricQueryService;
import com.southgrid.demx.service.NotificationService;
import com.southgrid.demx.service.PermissionService;
import com.southgrid.demx.service.PlatformService;
import com.southgrid.demx.service.ResourcePackageService;
import com.southgrid.demx.service.SystemConfigService;
import com.southgrid.demx.store.IdentityStore;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;

/**
 * R1.1：DEM API v2 告警写动作的权限顺序（先 alert.manage → 403+DENIED，而非 200 {marked:0} / 404）。
 * 使用真实 PermissionService（auth.enabled=true + 会话上下文），仅服务依赖用替身。
 */
class DemV2ControllerTest {
    private static final String VIEWER_TOKEN = "viewer-token";
    private static final String ADMIN_TOKEN = "admin-token";

    private ApiTokenService tokens;
    private AlertPlatformService alertPlatform;
    private AlertEngine alerts;
    private AuditService audit;
    private PermissionService permissions;
    private DemV2Controller controller;

    @BeforeEach
    void setUp() {
        tokens = mock(ApiTokenService.class);
        PlatformService platform = mock(PlatformService.class);
        MetricQueryService metricQuery = mock(MetricQueryService.class);
        DeepSnapshotService deepSnapshots = mock(DeepSnapshotService.class);
        alertPlatform = mock(AlertPlatformService.class);
        alerts = mock(AlertEngine.class);
        audit = mock(AuditService.class);
        IdentityService identity = mock(IdentityService.class);
        SystemConfigService systemConfig = mock(SystemConfigService.class);
        ResourcePackageService packages = mock(ResourcePackageService.class);
        CustomMonitorService customMonitors = mock(CustomMonitorService.class);
        NotificationService notifications = mock(NotificationService.class);

        DemxProperties props = new DemxProperties();
        props.getAuth().setEnabled(true);
        permissions = new PermissionService(props, mock(IdentityStore.class), audit);
        TimeService times = new TimeService(props);

        PermissionService.CurrentUser viewer = new PermissionService.CurrentUser(9L, "viewer", "只读用户", "ACTIVE",
            false, false, Set.of("alert.view"), List.of("VIEWER"), true);
        PermissionService.CurrentUser admin = new PermissionService.CurrentUser(1L, "admin", "管理员", "ACTIVE",
            true, false, Set.of("alert.view", "alert.manage"), List.of("ADMIN"), true);
        when(tokens.validate(VIEWER_TOKEN)).thenReturn(new ApiTokenService.ValidatedToken(7L, viewer));
        when(tokens.validate(ADMIN_TOKEN)).thenReturn(new ApiTokenService.ValidatedToken(8L, admin));
        when(alertPlatform.getConfig(anyLong())).thenThrow(ApiException.notFound("告警配置不存在"));

        controller = new DemV2Controller(tokens, platform, metricQuery, deepSnapshots, alertPlatform, alerts, audit,
            identity, systemConfig, packages, customMonitors, notifications, permissions, times, new ObjectMapper());
    }

    @AfterEach
    void tearDown() {
        AuthContext.clear();
    }

    private ResponseEntity<Map<String, Object>> postAlert(String token, String... kv) {
        Map<String, String> params = new LinkedHashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) {
            params.put(kv[i], kv[i + 1]);
        }
        return controller.call("alert", params, token, null);
    }

    @Test
    void viewerMarkAlertHistoriesWithClosedEventIdIsForbiddenWithDeniedAudit() {
        when(alerts.getEvent(77L)).thenReturn(new LinkedHashMap<>(Map.of("id", 77L, "status", "CLOSED")));
        ResponseEntity<Map<String, Object>> r = postAlert(VIEWER_TOKEN,
            "action", "markAlertHistories", "ids", "77");
        assertEquals(403, r.getStatusCode().value());
        assertEquals("FORBIDDEN", r.getBody().get("code"));
        assertFalse((Boolean) r.getBody().get("successful"));
        verify(alerts, never()).getEvent(77L);
        verify(alertPlatform, never()).close(anyLong(), any());
        verify(audit).denied(eq("alert.manage"), eq("PERMISSION"), eq("alert.manage"), anyMap());
    }

    @Test
    void viewerSetAlertEnableIsForbiddenBeforeConfigLookupAndNot404() {
        ResponseEntity<Map<String, Object>> r = postAlert(VIEWER_TOKEN,
            "action", "setAlertEnable", "id", "999", "enable", "true");
        assertEquals(403, r.getStatusCode().value());
        assertEquals("FORBIDDEN", r.getBody().get("code"));
        assertFalse((Boolean) r.getBody().get("successful"));
        verify(alertPlatform, never()).getConfig(anyLong());
        verify(alertPlatform, never()).updateConfig(anyLong(), any());
        verify(audit).denied(eq("alert.manage"), eq("PERMISSION"), eq("alert.manage"), anyMap());
    }

    @Test
    void adminWithAlertManageStillMarksClosedEventAsNoop() {
        when(alerts.getEvent(77L)).thenReturn(new LinkedHashMap<>(Map.of("id", 77L, "status", "CLOSED")));
        ResponseEntity<Map<String, Object>> r = postAlert(ADMIN_TOKEN,
            "action", "markAlertHistories", "ids", "77");
        assertEquals(200, r.getStatusCode().value());
        @SuppressWarnings("unchecked")
        Map<String, Object> data = (Map<String, Object>) r.getBody().get("data");
        assertEquals(1, data.get("requested"));
        assertEquals(0, data.get("marked"));
        verify(alertPlatform, never()).close(anyLong(), any());
    }
}
