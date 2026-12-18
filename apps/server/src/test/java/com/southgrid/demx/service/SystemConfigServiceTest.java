package com.southgrid.demx.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.southgrid.demx.common.TimeService;
import com.southgrid.demx.config.CryptoService;
import com.southgrid.demx.config.DemxProperties;
import com.southgrid.demx.model.Models.SystemConfigUpdateRequest;
import com.southgrid.demx.store.ConfigStore;
import java.time.LocalDateTime;
import java.util.Base64;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class SystemConfigServiceTest {
    private ConfigStore configs;
    private CryptoService crypto;
    private SystemConfigService service;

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
}
