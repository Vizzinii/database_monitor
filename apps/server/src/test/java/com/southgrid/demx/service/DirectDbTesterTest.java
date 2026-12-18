package com.southgrid.demx.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** 回归：使用已保存凭据时禁止把凭据转发到另一个 host/port/username/connectParams。 */
class DirectDbTesterTest {
    private ConfigStore configs;
    private CryptoService crypto;
    private DirectDbTester tester;
    private LocalDateTime now;

    @BeforeEach
    void setUp() {
        configs = mock(ConfigStore.class);
        crypto = mock(CryptoService.class);
        DemxProperties p = new DemxProperties();
        tester = new DirectDbTester(configs, crypto, new TimeService(p));
        now = LocalDateTime.now();
        DbInstance db = new DbInstance(1L, 10L, "EXAMDB", "DM8", "192.168.17.129", 5238, "EXAMSVR", null,
            "DB", "agent", true, "ONLINE", "DM8", null, "desc", now, null, now, now, now);
        Credential cred = new Credential(2L, 1L, "SYSDBA", "ciphertext", "master-v1", now, now);
        when(configs.findDb(1L)).thenReturn(db);
        when(configs.findCredential(1L)).thenReturn(cred);
    }

    @Test
    void storedCredentialCannotBeRedirected() {
        Object[][] cases = {
            {"evil.example", 5238, "SYSDBA", null},
            {"192.168.17.129", 5239, "SYSDBA", null},
            {"192.168.17.129", 5238, "OTHER", null},
            {"192.168.17.129", 5238, "SYSDBA", "loginMode=1"},
        };
        for (Object[] c : cases) {
            DirectTestRequest req = new DirectTestRequest(1L, (String) c[0], (Integer) c[1], (String) c[2],
                null, (String) c[3], null);
            ApiException e = assertThrows(ApiException.class, () -> tester.test(req), String.valueOf(c[0]));
            assertEquals("STORED_CREDENTIAL_BOUND", e.code());
            assertEquals(400, e.status().value());
            verify(crypto, never()).decryptMaster(anyString());
        }
    }

    @Test
    void matchingStoredTargetReachesCredentialDecryptOnly() {
        // connectParams 语义等价（大小写不同）不应被误拒；随后故意让解密抛错以停在连接前，绝不发起网络连接。
        when(crypto.decryptMaster("ciphertext")).thenThrow(new IllegalStateException("TEST_STOP_BEFORE_CONNECT"));
        DirectTestRequest req = new DirectTestRequest(1L, "192.168.17.129", 5238, "SYSDBA",
            null, "", null);
        IllegalStateException e = assertThrows(IllegalStateException.class, () -> tester.test(req));
        assertTrue(e.getMessage().contains("TEST_STOP_BEFORE_CONNECT"));
    }

    @Test
    void jdbcUrlRefusesDangerousParams() {
        ApiException e = assertThrows(ApiException.class,
            () -> DirectDbTester.jdbcUrl("127.0.0.1", 5237, "logDir=/tmp/leak"));
        assertEquals("INVALID_CONNECT_PARAMS", e.code());
    }
}
