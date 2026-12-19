package com.southgrid.demx.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.southgrid.demx.common.ApiException;
import com.southgrid.demx.common.TimeService;
import com.southgrid.demx.config.CryptoService;
import com.southgrid.demx.config.DemxProperties;
import com.southgrid.demx.model.W3Models.CustomMonitorRequest;
import com.southgrid.demx.store.AgentStore;
import com.southgrid.demx.store.ApiTokenStore;
import com.southgrid.demx.store.ConfigStore;
import com.southgrid.demx.store.IdentityStore;
import com.southgrid.demx.store.IdentityStore.UserRow;
import com.southgrid.demx.store.InspectStore;
import com.southgrid.demx.store.OpsStore;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * W3 审计整改回归单测（P0-1/P0-2/P0-3/P1）：对象范围、superAdmin 写收口、getToken 门禁、
 * 脚本开关下发过滤、SQL 门禁。不依赖 DM8。
 */
class W3RemediationTest {
    private final TimeService times = new TimeService(new DemxProperties());

    // ------------------------------------------------------------------ P0-1 批量运行对象范围

    private Map<String, Object> runMap(long id, String type) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id);
        m.put("taskType", type);
        m.put("taskName", "t");
        m.put("status", "SUCCESS");
        return m;
    }

    private Map<String, Object> itemMap(long id, long resourceId) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id);
        m.put("resourceId", resourceId);
        m.put("resourceType", "HOST");
        return m;
    }

    @Test
    void batchListRunsFiltersOutRunsOnUnAuthorizedResources() {
        OpsStore ops = mock(OpsStore.class);
        PermissionService permissions = mock(PermissionService.class);
        AuditService audit = mock(AuditService.class);
        BatchService svc = new BatchService(ops, mock(AgentStore.class), mock(ConfigStore.class),
            mock(DirectQueryExecutor.class), mock(AgentCommandService.class), mock(SshExecutor.class),
            permissions, audit, mock(SystemConfigProxy.class), times);
        when(ops.listBatchRuns(null, 100, 0)).thenReturn(List.of(runMap(1, "SQL"), runMap(2, "SQL")));
        when(ops.listBatchItems(1)).thenReturn(List.of(itemMap(1, 10)));
        when(ops.listBatchItems(2)).thenReturn(List.of(itemMap(2, 20)));
        // 受限用户仅可见 DB 10，不可见 DB 20
        when(permissions.visibleDbIds()).thenReturn(Set.of(10L));

        Map<String, Object> out = svc.listRuns(null, 30);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> items = (List<Map<String, Object>>) out.get("items");
        assertEquals(1, items.size(), "仅应列出对象范围内的运行");
        assertEquals(1L, items.get(0).get("id"));
    }

    @Test
    void batchListRunsPagesThroughInvisibleRunsUntilLimitReached() {
        // W3 二轮：全局前 100 条均不可见时，受限用户仍应扫描后续页并看到落到 limit 的可见记录。
        OpsStore ops = mock(OpsStore.class);
        PermissionService permissions = mock(PermissionService.class);
        BatchService svc = new BatchService(ops, mock(AgentStore.class), mock(ConfigStore.class),
            mock(DirectQueryExecutor.class), mock(AgentCommandService.class), mock(SshExecutor.class),
            permissions, mock(AuditService.class), mock(SystemConfigProxy.class), times);
        when(permissions.visibleDbIds()).thenReturn(Set.of(10L));
        List<Map<String, Object>> page0 = new ArrayList<>();
        for (long i = 1; i <= 100; i++) {
            page0.add(runMap(i, "SQL"));
        }
        when(ops.listBatchRuns(null, 100, 0)).thenReturn(page0);
        when(ops.listBatchRuns(null, 100, 100)).thenReturn(List.of(runMap(101, "SQL")));
        when(ops.listBatchItems(anyLong())).thenAnswer(inv -> {
            long id = ((Number) inv.getArgument(0)).longValue();
            return List.of(itemMap(id, id == 101L ? 10L : 20L));
        });
        Map<String, Object> out = svc.listRuns(null, 5);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> items = (List<Map<String, Object>>) out.get("items");
        assertEquals(1, items.size(), "应继续扫描第 2 页找到可见运行");
        assertEquals(101L, items.get(0).get("id"));
    }

    @Test
    void batchGetRunAndCancelDenyOutOfScopeRun() {
        OpsStore ops = mock(OpsStore.class);
        PermissionService permissions = mock(PermissionService.class);
        AuditService audit = mock(AuditService.class);
        BatchService svc = new BatchService(ops, mock(AgentStore.class), mock(ConfigStore.class),
            mock(DirectQueryExecutor.class), mock(AgentCommandService.class), mock(SshExecutor.class),
            permissions, audit, mock(SystemConfigProxy.class), times);
        when(ops.findBatchRun(2)).thenReturn(runMap(2, "SQL"));
        when(ops.listBatchItems(2)).thenReturn(List.of(itemMap(2, 20)));
        when(permissions.visibleDbIds()).thenReturn(Set.of(10L));

        ApiException e1 = assertThrows(ApiException.class, () -> svc.getRun(2));
        assertEquals(403, e1.status().value());
        ApiException e2 = assertThrows(ApiException.class, () -> svc.cancelRun(2));
        assertEquals(403, e2.status().value());
        verify(audit, times(1)).denied(eq("batch.view"), eq("BATCH_RUN"), eq(2L), any());
        verify(audit, times(1)).denied(eq("batch.manage"), eq("BATCH_RUN"), eq(2L), any());
    }

    @Test
    void batchTaskWritesRequireSuperAdmin() {
        OpsStore ops = mock(OpsStore.class);
        PermissionService permissions = mock(PermissionService.class);
        BatchService svc = new BatchService(ops, mock(AgentStore.class), mock(ConfigStore.class),
            mock(DirectQueryExecutor.class), mock(AgentCommandService.class), mock(SshExecutor.class),
            permissions, mock(AuditService.class), mock(SystemConfigProxy.class), times);
        when(permissions.isSuperAdmin()).thenReturn(false);
        MockitoHelper.throwOnRequireSuperAdmin(permissions);
        assertThrows(ApiException.class, () -> svc.createTask(null));
        assertThrows(ApiException.class, () -> svc.updateTask(1, null));
        assertThrows(ApiException.class, () -> svc.deleteTask(1));
    }

    // ------------------------------------------------------------------ P0-1 巡检计划原目标范围

    @Test
    void inspectionUpdatePlanChecksExistingTargetScopeBeforeValidatingNew() {
        InspectStore store = mock(InspectStore.class);
        PermissionService permissions = mock(PermissionService.class);
        AuditService audit = mock(AuditService.class);
        InspectionService svc = new InspectionService(store, mock(DirectQueryExecutor.class), permissions, audit,
            times, new DemxProperties());
        Map<String, Object> existing = new LinkedHashMap<>();
        existing.put("id", 5L);
        existing.put("targetId", 20L);
        when(store.findPlan(5L)).thenReturn(existing);
        when(permissions.isSuperAdmin()).thenReturn(false);
        // 用户在验证新目标前就因原目标越权被拒（mock require 抛 403）
        org.mockito.Mockito.doThrow(new ApiException(org.springframework.http.HttpStatus.FORBIDDEN, "FORBIDDEN",
            "out of scope")).doNothing().when(permissions).require(eq("inspect.manage"), eq("DB"), eq(20L));
        com.southgrid.demx.model.W3Models.InspectPlanRequest req =
            new com.southgrid.demx.model.W3Models.InspectPlanRequest("p", 1L, "DB", 10L, "0 0 1 * * ?", true);
        assertThrows(ApiException.class, () -> svc.updatePlan(5, req));
    }

    @Test
    void inspectionDeletePlanChecksTargetScope() {
        InspectStore store = mock(InspectStore.class);
        PermissionService permissions = mock(PermissionService.class);
        InspectionService svc = new InspectionService(store, mock(DirectQueryExecutor.class), permissions,
            mock(AuditService.class), times, new DemxProperties());
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("id", 7L);
        p.put("targetId", 20L);
        p.put("runningRunId", null);
        when(store.findPlan(7L)).thenReturn(p);
        org.mockito.Mockito.doThrow(new ApiException(org.springframework.http.HttpStatus.FORBIDDEN, "FORBIDDEN",
            "out of scope")).when(permissions).require(eq("inspect.manage"), eq("DB"), eq(20L));
        assertThrows(ApiException.class, () -> svc.deletePlan(7));
        org.mockito.Mockito.verify(store, org.mockito.Mockito.never()).deletePlan(7L);
    }

    @Test
    void inspectTemplateWritesRequireSuperAdmin() {
        InspectStore store = mock(InspectStore.class);
        PermissionService permissions = mock(PermissionService.class);
        InspectionService svc = new InspectionService(store, mock(DirectQueryExecutor.class), permissions,
            mock(AuditService.class), times, new DemxProperties());
        when(permissions.isSuperAdmin()).thenReturn(false);
        MockitoHelper.throwOnRequireSuperAdmin(permissions);
        assertThrows(ApiException.class, () -> svc.createTemplate(null));
        assertThrows(ApiException.class, () -> svc.deleteTemplate(1));
    }

    // ------------------------------------------------------------------ P0-2 getToken 门禁

    private DemxProperties props() {
        DemxProperties p = new DemxProperties();
        p.setMasterKey(java.util.Base64.getEncoder().encodeToString(new byte[32]));
        return p;
    }

    @Test
    void getTokenRejectsMustChangePasswordAccount() {
        DemxProperties props = props();
        CryptoService crypto = new CryptoService(props);
        AuthService auth = mock(AuthService.class);
        ApiTokenService svc = new ApiTokenService(mock(ApiTokenStore.class), mock(IdentityStore.class),
            mock(PasswordHasher.class), auth, mock(PermissionService.class), mock(AuditService.class),
            mock(SystemConfigProxy.class), times, crypto);
        String enc = svc.encryptForApi("pw");
        UserRow user = new UserRow(7L, "u1", "U1", "hash", "ACTIVE", 0, null, null, true,
            java.time.LocalDateTime.now(), java.time.LocalDateTime.now());
        when(auth.verifyPasswordCredentials(eq("u1"), eq("pw"), eq("10.0.0.1"), eq("api.token.issue")))
            .thenReturn(user);
        ApiException e = assertThrows(ApiException.class, () -> svc.issue("u1", enc, 300L, "10.0.0.1"));
        assertEquals(403, e.status().value());
        assertEquals("PASSWORD_CHANGE_REQUIRED", e.code());
        verify(auth).verifyPasswordCredentials(eq("u1"), eq("pw"), eq("10.0.0.1"), eq("api.token.issue"));
    }

    @Test
    void getTokenGoesThroughAuthServiceVerifierNotDirectHashCheck() {
        DemxProperties props = props();
        CryptoService crypto = new CryptoService(props);
        AuthService auth = mock(AuthService.class);
        ApiTokenStore tokenStore = mock(ApiTokenStore.class);
        ApiTokenService svc = new ApiTokenService(tokenStore, mock(IdentityStore.class),
            mock(PasswordHasher.class), auth, mock(PermissionService.class), mock(AuditService.class),
            mock(SystemConfigProxy.class), times, crypto);
        when(auth.verifyPasswordCredentials(anyString(), anyString(), anyString(), anyString()))
            .thenThrow(new ApiException(org.springframework.http.HttpStatus.TOO_MANY_REQUESTS, "ACCOUNT_LOCKED",
                "locked"));
        String enc = svc.encryptForApi("pw");
        ApiException e = assertThrows(ApiException.class, () -> svc.issue("admin", enc, 300L, "10.0.0.1"));
        assertEquals(429, e.status().value());
        org.mockito.Mockito.verify(tokenStore, org.mockito.Mockito.never()).insert(any(), anyLong(), any(), any(),
            any(), any());
    }

    // ------------------------------------------------------------------ P0-3 脚本开关下发过滤

    @Test
    void listForAgentSkipsScriptMonitorsWhenScriptsDisabled() {
        OpsStore ops = mock(OpsStore.class);
        ConfigStore configs = mock(ConfigStore.class);
        AgentStore agents = mock(AgentStore.class);
        PermissionService permissions = mock(PermissionService.class);
        SystemConfigProxy cfg = mock(SystemConfigProxy.class);
        CustomMonitorService svc = new CustomMonitorService(ops, configs, agents, permissions, mock(AuditService.class),
            cfg, times, new DemxProperties());
        com.southgrid.demx.model.Models.Host host = new com.southgrid.demx.model.Models.Host(1L, "a", "h", "Linux",
            "K", "x86", 2, 1024L, 1024L, "ONLINE", "127.0.0.1", null, null, null, null, null, null, null);
        when(agents.findHostByAgentId("agent-1")).thenReturn(host);
        when(configs.listDbsByHost(1L)).thenReturn(List.of());
        Map<String, Object> sql = new LinkedHashMap<>();
        sql.put("id", 1L);
        sql.put("name", "sql");
        sql.put("monitorType", "SQL");
        sql.put("targetType", "HOST");
        sql.put("targetId", 1L);
        sql.put("definition", "SELECT 1 FROM DUAL");
        sql.put("intervalSec", 60);
        sql.put("timeoutMs", 5000);
        sql.put("version", 1);
        Map<String, Object> script = new LinkedHashMap<>(sql);
        script.put("id", 2L);
        script.put("name", "script");
        script.put("monitorType", "SCRIPT");
        script.put("definition", "echo hi");
        when(ops.listEnabledMonitors()).thenReturn(List.of(sql, script));
        when(cfg.getInt("agent_script_enabled", 0)).thenReturn(0);
        List<Map<String, Object>> out = svc.listForAgent("agent-1");
        assertEquals(1, out.size(), "脚本开关关闭时不应下发 SCRIPT 定义");
        assertEquals("SQL", out.get(0).get("type"));
        when(cfg.getInt("agent_script_enabled", 0)).thenReturn(1);
        assertEquals(2, svc.listForAgent("agent-1").size(), "开启后应下发两类");
    }

    // ------------------------------------------------------------------ P0-3/P1 SQL 门禁

    @Test
    void sqlGateRejectsForUpdateAndInto() {
        assertThrows(ApiException.class, () -> DirectQueryExecutor.requireReadOnlySql(
            "SELECT * FROM HOST FOR UPDATE", "sql"));
        assertThrows(ApiException.class, () -> DirectQueryExecutor.requireReadOnlySql(
            "SELECT NAME INTO X FROM HOST", "sql"));
        assertNotNull(DirectQueryExecutor.requireReadOnlySql("SELECT 1 FROM DUAL", "sql"));
    }

    // ------------------------------------------------------------------ P1 资源包文件名

    @Test
    void packageFilenameSanitizeRejectsUnsafeAndNullOrBlankExtDoesNotNpe() {
        assertNull(ResourcePackageService.sanitizeFilename("中文包.tar.gz"));
        assertNull(ResourcePackageService.sanitizeFilename("a..b.tar.gz"));
        assertEquals("x.tar.gz", ResourcePackageService.sanitizeFilename("a/b/x.tar.gz"));
        assertNull(ResourcePackageService.sanitizeFilename(".."));
        assertEquals("demx-agent-0.1.0.tar.gz", ResourcePackageService.sanitizeFilename("C:\\tmp\\demx-agent-0.1.0.tar.gz"));
    }

    // ------------------------------------------------------------------ P1 配置导入 dry-run 与安全键

    @Test
    void validateValueRejectsOutOfRangeWithoutWriting() {
        ConfigStore configs = mock(ConfigStore.class);
        SystemConfigService svc = new SystemConfigService(configs, times, new DemxProperties(),
            mock(CryptoService.class));
        assertThrows(ApiException.class, () -> svc.validateValue("agent_script_enabled", "9"));
        assertThrows(ApiException.class, () -> svc.validateValue("dem_page_refresh_freq", "abc"));
        assertThrows(ApiException.class, () -> svc.validateValue("no_such_key", "1"));
        assertTrue(svc.isMaskedKey("service_key"));
        assertFalse(svc.isMaskedKey("agent_script_enabled"));
        org.mockito.Mockito.verify(configs, org.mockito.Mockito.never()).updateSystemConfig(any(), any(), any());
    }

    // ------------------------------------------------------------------ P1 自定义监控导入校验不写库

    @Test
    void customMonitorValidateForImportRejectsWriteSql() {
        OpsStore ops = mock(OpsStore.class);
        CustomMonitorService svc = new CustomMonitorService(ops, mock(ConfigStore.class), mock(AgentStore.class),
            mock(PermissionService.class), mock(AuditService.class), mock(SystemConfigProxy.class), times,
            new DemxProperties());
        CustomMonitorRequest req = new CustomMonitorRequest("n", "SQL", "DB", 1L, "DELETE FROM HOST", 60, 5000, true);
        assertThrows(ApiException.class, () -> svc.validateForImport(req));
    }

    /** 局部辅助：让 Mockito 的 permissions.requireSuperAdmin 抛出 403（模拟非 superAdmin）。 */
    private static final class MockitoHelper {
        static void throwOnRequireSuperAdmin(PermissionService permissions) {
            org.mockito.Mockito.doThrow(new ApiException(org.springframework.http.HttpStatus.FORBIDDEN,
                "FORBIDDEN", "需要超级管理员")).when(permissions).requireSuperAdmin(anyString());
        }
    }
}