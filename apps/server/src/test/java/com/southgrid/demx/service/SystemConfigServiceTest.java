package com.southgrid.demx.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.southgrid.demx.common.ApiException;
import com.southgrid.demx.common.TimeService;
import com.southgrid.demx.config.CryptoService;
import com.southgrid.demx.config.DemxProperties;
import com.southgrid.demx.model.Models.SystemConfigUpdateRequest;
import com.southgrid.demx.store.ConfigStore;
import com.southgrid.demx.store.IdentityStore;
import java.time.LocalDateTime;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpStatus;

class SystemConfigServiceTest {
    private ConfigStore configs;
    private CryptoService crypto;
    private SystemConfigService service;
    private AuditService lastAudit;

    @BeforeEach
    void setUp() {
        configs = mock(ConfigStore.class);
        DemxProperties p = new DemxProperties();
        p.setMasterKey(Base64.getEncoder().encodeToString(new byte[32]));
        crypto = new CryptoService(p);
        service = new SystemConfigService(configs, new TimeService(p), p, crypto);
    }

    @Test
    void rotationIsEncryptedAtRestAndNeverReturned() {
        String plain = "new-service-key-1234567890";
        Map<String, Object> resp = service.update("service_key", new SystemConfigUpdateRequest(plain));
        ArgumentCaptor<String> stored = ArgumentCaptor.forClass(String.class);
        verify(configs).updateSystemConfig(eq("service_key"), stored.capture(), any(LocalDateTime.class));
        assertTrue(stored.getValue().startsWith(SystemConfigService.ENC_PREFIX));
        assertFalse(stored.getValue().contains(plain));
        assertEquals(plain, crypto.decryptSystemConfig(stored.getValue().substring(SystemConfigService.ENC_PREFIX.length())));
        assertFalse(String.valueOf(resp).contains(plain));
        assertTrue(resp.toString().contains("masked=true"));
    }

    @Test
    void legacyPlaintextMigratesToCiphertextWithoutValueInLog() {
        String legacy = "legacy-plain-key-1234567890";
        when(configs.systemConfig("service_key")).thenReturn(legacy);
        service.run(null);
        ArgumentCaptor<String> stored = ArgumentCaptor.forClass(String.class);
        verify(configs).updateSystemConfig(eq("service_key"), stored.capture(), any(LocalDateTime.class));
        assertTrue(SystemConfigService.isSealed(stored.getValue()));
        assertEquals(legacy, crypto.decryptSystemConfig(stored.getValue().substring(SystemConfigService.ENC_PREFIX.length())));
    }

    @Test
    void v1CiphertextIsUpgradedToAadBoundV2() {
        String plain = "old-v1-key-1234567890";
        when(configs.systemConfig("service_key")).thenReturn("enc:v1:" + crypto.encryptMaster(plain));
        service.run(null);
        ArgumentCaptor<String> stored = ArgumentCaptor.forClass(String.class);
        verify(configs).updateSystemConfig(eq("service_key"), stored.capture(), any(LocalDateTime.class));
        assertTrue(stored.getValue().startsWith("enc:v2:"));
        assertEquals(plain, crypto.decryptSystemConfig(stored.getValue().substring(SystemConfigService.ENC_PREFIX.length())));
    }

    @Test
    void currentV2IsAcceptedWithoutRewrite() {
        when(configs.systemConfig("service_key")).thenReturn("enc:v2:" + crypto.encryptSystemConfig("current-key-12345"));
        service.run(null);
        verify(configs, never()).updateSystemConfig(anyString(), anyString(), any());
        verify(configs, never()).insertSystemConfig(anyString(), anyString(), eq(true), anyString(), any());
    }

    @Test
    void migrationFailureIsNotSwallowed() {
        when(configs.systemConfig("service_key")).thenReturn("legacy-plain-key-12345");
        doThrow(new RuntimeException("db down")).when(configs).updateSystemConfig(anyString(), anyString(), any());
        assertThrows(IllegalStateException.class, () -> service.run(null));
    }

    @Test
    void missingDefaultKeysAreSeededOnStartupAndUpdateUpserts() {
        when(configs.systemConfig("service_key")).thenReturn("enc:v2:" + crypto.encryptSystemConfig("current-key-12345"));
        service.run(null);
        // W3 二轮：DEFAULTS 中缺失的键（job_run_log_retention_days）启动时幂等落库
        verify(configs, org.mockito.Mockito.atLeastOnce()).insertSystemConfig(eq("job_run_log_retention_days"),
            eq("7"), eq(false), anyString(), any(LocalDateTime.class));

        ConfigStore missing = mock(ConfigStore.class);
        SystemConfigService svc2 = new SystemConfigService(missing, new TimeService(new DemxProperties()),
            new DemxProperties(), crypto);
        svc2.update("job_run_log_retention_days", new SystemConfigUpdateRequest("9"));
        // 键缺失时用 insert（不能纯 UPDATE 命中 0 行却返回 200）
        verify(missing).insertSystemConfig(eq("job_run_log_retention_days"), eq("9"), eq(false), anyString(),
            any(LocalDateTime.class));
        verify(missing, never()).updateSystemConfig(eq("job_run_log_retention_days"), anyString(),
            any(LocalDateTime.class));
    }

    // ------------------------------------------------------------------ R1.1 系统配置仅超级管理员可改

    private SystemConfigService serviceWithUser(boolean superAdmin, List<String> roles, Set<String> perms) {
        DemxProperties p = new DemxProperties();
        p.setMasterKey(Base64.getEncoder().encodeToString(new byte[32]));
        p.getAuth().setEnabled(true);
        lastAudit = mock(AuditService.class);
        PermissionService permissions = new PermissionService(p, mock(IdentityStore.class), lastAudit);
        PermissionService.CurrentUser user = new PermissionService.CurrentUser(42L, "operator", "运维员", "ACTIVE",
            superAdmin, false, perms, roles, true);
        AuthContext.set(new AuthContext.Session(user, 1L, "csrf"));
        return new SystemConfigService(configs, new TimeService(p), p, crypto, permissions, lastAudit);
    }

    @Test
    void nonSuperAdminWithSystemConfigPermissionIsDeniedUpdate() {
        SystemConfigService limited = serviceWithUser(false, List.of("OPERATOR"), Set.of("system.config"));
        try {
            ApiException e = assertThrows(ApiException.class,
                () -> limited.update("agent_script_enabled", new SystemConfigUpdateRequest("1")));
            assertEquals(HttpStatus.FORBIDDEN, e.status());
            verify(lastAudit).denied(eq("system.config"), eq("PERMISSION"), eq("system.config:admin-only"),
                anyMap());
            verify(configs, never()).updateSystemConfig(anyString(), anyString(), any());
            verify(configs, never()).insertSystemConfig(anyString(), anyString(), anyBoolean(), anyString(), any());
        } finally {
            AuthContext.clear();
        }
    }

    @Test
    void superAdminWithSystemConfigPermissionCanStillUpdate() {
        SystemConfigService allowed = serviceWithUser(true, List.of("ADMIN"), Set.of("system.config"));
        when(configs.systemConfig("mf_invalid_time")).thenReturn("180");
        try {
            Map<String, Object> resp = allowed.update("mf_invalid_time", new SystemConfigUpdateRequest("600"));
            assertEquals(true, resp.get("saved"));
            verify(configs).updateSystemConfig(eq("mf_invalid_time"), eq("600"), any(LocalDateTime.class));
        } finally {
            AuthContext.clear();
        }
    }
}
