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
        when(crypto.decryptPurpose(CryptoService.PURPOSE_DB_CREDENTIAL, "ciphertext"))
            .thenThrow(new IllegalStateException("TEST_STOP_BEFORE_CONNECT"));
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

    @Test
    void hostMetacharactersAreRejectedBeforeAnyConnection() {
        // 即使客户端显式带口令（不使用已存凭据），host 中的 ?logDir=... 也不得进入 JDBC URL
        DirectTestRequest injected = new DirectTestRequest(null, "127.0.0.1?logDir=/tmp/x", 5238, "u", "p", null, null);
        ApiException e = assertThrows(ApiException.class, () -> tester.test(injected));
        assertEquals("INVALID_HOST", e.code());
        DirectTestRequest colon = new DirectTestRequest(null, "127.0.0.1:5199/logDir=/tmp/x", 5238, "u", "p", null, null);
        assertEquals("INVALID_HOST", assertThrows(ApiException.class, () -> tester.test(colon)).code());
    }

    @Test
    void invalidConnectParamsRejectedBeforeDecryptOfStoredCredential() {
        // 已存凭据 + 非白名单 connectParams：必须在解密口令之前拒绝（verify crypto 从不被调用）
        DirectTestRequest req = new DirectTestRequest(1L, null, null, null, null, "logDir=/tmp/x", null);
        ApiException e = assertThrows(ApiException.class, () -> tester.test(req));
        assertEquals("STORED_CREDENTIAL_BOUND", e.code());
        verify(crypto, never()).decryptMaster(anyString());
        verify(crypto, never()).decryptPurpose(anyString(), anyString());
        // 显式口令 + 非白名单参数：INVALID_CONNECT_PARAMS，且不尝试连接
        DirectTestRequest req2 = new DirectTestRequest(null, "127.0.0.1", 5238, "u", "p", "logDir=/tmp/x", null);
        assertEquals("INVALID_CONNECT_PARAMS", assertThrows(ApiException.class, () -> tester.test(req2)).code());
    }

    @Test
    void jdbcUrlInjectsDefaultSocketTimeoutWhenAbsent() {
        // R2.3：超时改由 URL 的 connectTimeout/socketTimeout 传入（去掉全局 setLoginTimeout）。
        assertEquals("jdbc:dm://127.0.0.1:5238?connectTimeout=10000&socketTimeout=30000",
            DirectDbTester.jdbcUrl("127.0.0.1", 5238, null));
        assertEquals("jdbc:dm://127.0.0.1:5238?socketTimeout=5000&connectTimeout=10000",
            DirectDbTester.jdbcUrl("127.0.0.1", 5238, "socketTimeout=5000"));
        assertEquals("jdbc:dm://127.0.0.1:5238?loginMode=1&connectTimeout=10000&socketTimeout=30000",
            DirectDbTester.jdbcUrl("127.0.0.1", 5238, "loginMode=1"));
    }

    @Test
    void jdbcUrlCapsOversizedConnectAndSocketTimeouts() {
        assertEquals("jdbc:dm://127.0.0.1:5238?connectTimeout=10000&socketTimeout=30000",
            DirectDbTester.jdbcUrl("127.0.0.1", 5238, "connectTimeout=999999&socketTimeout=3600000"));
        assertEquals("jdbc:dm://127.0.0.1:5238?connectTimeout=5000&socketTimeout=20000",
            DirectDbTester.jdbcUrl("127.0.0.1", 5238, "connectTimeout=5000&socketTimeout=20000"));
        assertEquals("jdbc:dm://127.0.0.1:5238?socketTimeout=1000&connectTimeout=10000",
            DirectDbTester.jdbcUrl("127.0.0.1", 5238, "socketTimeout=1000"));
    }

}
