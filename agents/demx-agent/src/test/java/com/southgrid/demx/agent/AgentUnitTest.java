package com.southgrid.demx.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class AgentUnitTest {
    @Test
    void decryptsPlatformCipherPerProtocolFormula() throws Exception {
        String agentId = "agent-1";
        String agentKey = "0123456789abcdef0123456789abcdef";
        String password = "Example#Passw0rd!";
        byte[] key = MessageDigest.getInstance("SHA-256")
            .digest(("demx-db-cred-v1|" + agentId + "|" + agentKey).getBytes(StandardCharsets.UTF_8));
        byte[] nonce = new byte[12];
        new SecureRandom().nextBytes(nonce);
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, nonce));
        byte[] body = cipher.doFinal(password.getBytes(StandardCharsets.UTF_8));
        byte[] all = new byte[12 + body.length];
        System.arraycopy(nonce, 0, all, 0, 12);
        System.arraycopy(body, 0, all, 12, body.length);
        String encoded = Base64.getEncoder().encodeToString(all);
        assertEquals(password, Crypto.decryptFromPlatform(agentId, agentKey, encoded));
        assertThrows(IllegalStateException.class,
            () -> Crypto.decryptFromPlatform(agentId, "ffffffffffffffffffffffffffffffff", encoded));
    }

    @Test
    void stateRoundTrip(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("data/state.properties");
        AgentState s = new AgentState();
        s.agentId = "abc-123";
        s.hostId = 7L;
        s.installTime = "2026-12-17T20:00:00+08:00";
        s.save(file);
        AgentState loaded = AgentState.load(file);
        assertEquals("abc-123", loaded.agentId);
        assertEquals(7L, loaded.hostId);
        assertEquals(s.installTime, loaded.installTime);
    }

    @Test
    void metricsCatalogIsConsistent() {
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (String fam : Metrics.DB_FAMILIES) {
            assertTrue(Metrics.metricsOf(fam).size() > 0, fam);
            for (String m : Metrics.metricsOf(fam)) {
                assertTrue(m.startsWith("db."), m);
                assertNotNull(Metrics.unitOf(m));
                counts.merge(m, 1, Integer::sum);
            }
        }
        assertEquals(Metrics.HOST_METRICS.size(), Metrics.HOST_METRICS.stream().distinct().count());
        assertTrue(Metrics.metricsOf("db.stat").contains("db.tps"));
        assertTrue(Metrics.metricsOf("db.stat").contains("db.qps"));
        assertEquals("gather_db_stat_freq", Metrics.freqKeyOf("db.stat"));
        assertEquals(60, Metrics.defaultDbFreq("gather_db_stat_freq"));
        assertEquals(600, Metrics.defaultDbFreq("gather_db_tablespace_freq"));
    }

    @Test
    void jdbcUrlBuildsWithConnectParams() {
        DbCollector.DbTarget a = new DbCollector.DbTarget(1, "192.168.17.129", 5238, "SYSDBA", "x", "EXAMSVR", "",
            Map.of());
        // 2026-12-18 复审二轮：未显式给 socketTimeout 时注入默认 30s
        assertEquals("jdbc:dm://192.168.17.129:5238?connectTimeout=5000&socketTimeout=30000", a.jdbcUrl());
        DbCollector.DbTarget b = new DbCollector.DbTarget(1, "127.0.0.1", 5238, "SYSDBA", "x", "EXAMSVR",
            "loginEncrypt=false&foo=bar", Map.of());
        // 非白名单 foo=bar 被 Agent 侧拒绝，不拼进 URL
        assertThrows(IllegalArgumentException.class, b::jdbcUrl);
        DbCollector.DbTarget c = new DbCollector.DbTarget(1, "127.0.0.1", 5238, "SYSDBA", "x", "EXAMSVR",
            "loginEncrypt=false&loginMode=1", Map.of());
        assertEquals("jdbc:dm://127.0.0.1:5238?loginEncrypt=false&loginMode=1&connectTimeout=5000&socketTimeout=30000", c.jdbcUrl());
        DbCollector.DbTarget d = new DbCollector.DbTarget(1, "127.0.0.1", 5238, "SYSDBA", "x", "EXAMSVR",
            "socketTimeout=5000", Map.of());
        assertEquals("jdbc:dm://127.0.0.1:5238?socketTimeout=5000&connectTimeout=5000", d.jdbcUrl());
    }

    @Test
    void agentSideConnectParamsWhitelistAndValidation() {
        String[] bad = {
            "logDir=/tmp/x", "cipherPath=/etc/x", "logindencrypt=1", "connectTimeout=0", "connectTimeout=99999999",
            "loginEncrypt=2", "compatibleMode=9", "schema=SYSDBA;DROP", "loginMode=1&&schema=X", "loginMode",
            "schema=a%2Fb", "loginMode=1&loginMode=0"
        };
        for (String raw : bad) {
            assertThrows(IllegalArgumentException.class, () -> DbCollector.normalizeParams(raw), raw);
        }
        assertEquals("loginEncrypt=1&connectTimeout=3000&socketTimeout=3000",
            DbCollector.normalizeParams(" ?loginEncrypt=1&connectTimeout=3000&socketTimeout=3000 "));
        // openTestConnection 对所有非法 host/connectParams 统一抛 SQLException（不进入 JDBC URL 拼接）
        assertThrows(java.sql.SQLException.class, () -> DbCollector.openTestConnection("127.0.0.1?logDir=/tmp/x", 5238, "u", "p", ""));
        assertThrows(java.sql.SQLException.class, () -> DbCollector.openTestConnection("127.0.0.1", 5238, "u", "p", "logDir=/tmp/x"));
    }

    @Test
    void agentSideHostValidationRejectsUrlMetacharactersAndInvalidIpv4() {
        String[] badHosts = {"127.0.0.1?logDir=/tmp/x", "127.0.0.1&a=1", "host:5238", "host/path", "host;x=1",
            "[::1]", "::1", "host name", "user@host", "999.999.999.999", "0177.0.0.1", "2130706433", "host\\x", ""};
        for (String h : badHosts) {
            assertTrue(!DbCollector.validHost(h), h);
        }
        assertTrue(DbCollector.validHost("192.168.17.129"));
        assertTrue(DbCollector.validHost("kylin10"));
        assertTrue(DbCollector.validHost("db-01.example.com"));
    }

    @Test
    void describeKeepsUsefulErrorChain() {
        Exception ex = new RuntimeException("outer", new IllegalStateException("inner reason"));
        String d = DbCollector.describe(ex);
        assertTrue(d.contains("outer"));
        assertTrue(d.contains("inner reason"));
    }
}
