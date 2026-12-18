package com.southgrid.demx.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.southgrid.demx.common.ApiException;
import com.southgrid.demx.common.TimeService;
import com.southgrid.demx.config.CryptoService;
import com.southgrid.demx.config.DemxProperties;
import com.southgrid.demx.model.Models.Credential;
import com.southgrid.demx.model.Models.DbInstance;
import com.southgrid.demx.model.Models.DirectTestRequest;
import com.southgrid.demx.store.ConfigStore;
import java.time.LocalDateTime;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

/**
 * W1 审批整改 P0-1 回归：直连测试必须先校验 db.manage + DB 对象范围（已存凭据）或 db.manage（ad-hoc），
 * 越权时不得读库/解密/连网；成功与失败都要写审计。
 */
class DirectDbTesterSecurityTest {
    private ConfigStore configs;
    private CryptoService crypto;
    private PermissionService permissions;
    private AuditService audit;
    private DirectDbTester tester;
    private final LocalDateTime now = LocalDateTime.now();

    @BeforeEach
    void setUp() {
        configs = mock(ConfigStore.class);
        crypto = mock(CryptoService.class);
        permissions = mock(PermissionService.class);
        audit = mock(AuditService.class);
        DemxProperties p = new DemxProperties();
        tester = new DirectDbTester(configs, crypto, new TimeService(p), permissions, audit);
        DbInstance db = new DbInstance(1L, 10L, "EXAMDB", "DM8", "127.0.0.1", 1, "EXAMSVR", null,
            "DB", "agent", true, "ONLINE", "DM8", null, "desc", now, null, now, now, now);
        Credential cred = new Credential(2L, 1L, "SYSDBA", "ciphertext", "master-v1", now, now);
        when(configs.findDb(1L)).thenReturn(db);
        when(configs.findCredential(1L)).thenReturn(cred);
        when(crypto.decryptPurpose(anyString(), anyString())).thenReturn("secret-pw");
    }

    @Test
    void storedCredentialRequiresDbManageAndObjectScopeBeforeReadingOrDecrypting() {
        org.mockito.Mockito.doThrow(ApiException.forbidden("FORBIDDEN", "权限不足"))
            .when(permissions).require("db.manage", "DB", 1L);
        DirectTestRequest req = new DirectTestRequest(1L, null, null, null, null, null, null);
        ApiException e = assertThrows(ApiException.class, () -> tester.test(req));
        assertEquals(HttpStatus.FORBIDDEN, e.status());
        verify(permissions).require("db.manage", "DB", 1L);
        verify(configs, never()).findDb(anyLong());
        verify(configs, never()).findCredential(anyLong());
        verify(crypto, never()).decryptPurpose(anyString(), anyString());
        verify(audit, never()).success(anyString(), anyString(), any(), anyMap());
        verify(audit, never()).failure(anyString(), anyString(), any(), anyMap());
    }

    @Test
    void adHocDirectTestAlsoRequiresDbManagePermission() {
        org.mockito.Mockito.doThrow(ApiException.forbidden("FORBIDDEN", "权限不足"))
            .when(permissions).require("db.manage");
        // 即使请求体给出看似合法的 ad-hoc 目标，也必须在发起任何连接前被权限拦截
        DirectTestRequest req = new DirectTestRequest(null, "127.0.0.1", 1, "SYSDBA", "p@ss", null, null);
        ApiException e = assertThrows(ApiException.class, () -> tester.test(req));
        assertEquals(HttpStatus.FORBIDDEN, e.status());
        verify(permissions).require("db.manage");
        verify(configs, never()).findDb(anyLong());
        verify(audit, never()).success(anyString(), anyString(), any(), anyMap());
    }

    @Test
    void authorizedStoredCredentialFailureIsAuditedWithDbResource() {
        // 权限校验通过，但目标端口不可达 → 失败结果 + FAILURE 审计（resourceType=DB, resourceId=1）
        DirectTestRequest req = new DirectTestRequest(1L, null, null, null, null, null, null);
        Map<String, Object> resp = tester.test(req);
        assertEquals(Boolean.FALSE, resp.get("success"));
        verify(permissions).require("db.manage", "DB", 1L);
        verify(crypto).decryptPurpose(anyString(), eq("ciphertext"));
        verify(audit).failure(eq("db.test.direct"), eq("DB"), eq(1L), anyMap());
        verify(audit, never()).success(eq("db.test.direct"), anyString(), any(), anyMap());
        assertTrue(String.valueOf(resp.get("message")).contains("连接失败"));
        assertTrue(!String.valueOf(resp).contains("secret-pw"), "响应不得回显口令");
    }

    @Test
    void authorizedAdHocFailureIsAuditedAsHostResource() {
        DirectTestRequest req = new DirectTestRequest(null, "127.0.0.1", 1, "u", "adhoc-pw", null, null);
        Map<String, Object> resp = tester.test(req);
        assertEquals(Boolean.FALSE, resp.get("success"));
        verify(audit).failure(eq("db.test.direct"), eq("HOST"), eq("127.0.0.1:1"), anyMap());
        assertTrue(!String.valueOf(resp).contains("adhoc-pw"));
    }

    @Test
    void authorizedStoredMissingInstanceReturns404AfterPermissionCheck() {
        when(configs.findDb(1L)).thenReturn(null);
        DirectTestRequest req = new DirectTestRequest(1L, null, null, null, null, null, null);
        ApiException e = assertThrows(ApiException.class, () -> tester.test(req));
        assertEquals(HttpStatus.NOT_FOUND, e.status());
        verify(permissions).require("db.manage", "DB", 1L);
    }
}
