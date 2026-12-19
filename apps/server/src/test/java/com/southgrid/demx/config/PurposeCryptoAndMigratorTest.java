package com.southgrid.demx.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import com.southgrid.demx.bootstrap.CryptoDomainMigrator;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

/** 复审二轮：三类密文用途 AAD 域隔离与启动迁移。 */
class PurposeCryptoAndMigratorTest {
    /** 纯内存假 JdbcTemplate：只实现迁移器用到的 queryForList(String) 与 update(String, Object...)。 */
    static final class FakeJdbc extends JdbcTemplate {
        final Map<String, List<Map<String, Object>>> rows = new HashMap<>();
        final List<String> updateSqls = new ArrayList<>();
        final List<Object[]> updateArgs = new ArrayList<>();

        @Override
        public List<Map<String, Object>> queryForList(String sql) {
            return rows.getOrDefault(sql, List.of());
        }

        @Override
        public int update(String sql, Object... args) {
            updateSqls.add(sql);
            updateArgs.add(args);
            return 1;
        }
    }

    private CryptoService service() {
        DemxProperties p = new DemxProperties();
        p.setMasterKey(Base64.getEncoder().encodeToString(new byte[32]));
        return new CryptoService(p);
    }

    @Test
    void purposeCiphertextsCannotBeUsedAcrossPurposes() {
        CryptoService c = service();
        String cred = c.encryptPurpose(CryptoService.PURPOSE_DB_CREDENTIAL, "pw-1");
        String agent = c.encryptPurpose(CryptoService.PURPOSE_AGENT_KEY, "pw-1");
        String probe = c.encryptPurpose(CryptoService.PURPOSE_PROBE_TASK, "pw-1");
        assertTrue(cred.startsWith(CryptoService.PURPOSE_PREFIX));
        assertEquals("pw-1", c.decryptPurpose(CryptoService.PURPOSE_DB_CREDENTIAL, cred));
        assertEquals("pw-1", c.decryptPurpose(CryptoService.PURPOSE_AGENT_KEY, agent));
        assertEquals("pw-1", c.decryptPurpose(CryptoService.PURPOSE_PROBE_TASK, probe));
        assertThrows(IllegalStateException.class, () -> c.decryptPurpose(CryptoService.PURPOSE_AGENT_KEY, cred));
        assertThrows(IllegalStateException.class, () -> c.decryptPurpose(CryptoService.PURPOSE_PROBE_TASK, cred));
        assertThrows(IllegalStateException.class, () -> c.decryptPurpose(CryptoService.PURPOSE_DB_CREDENTIAL, probe));
        // 旧无前缀密文不能当新格式读；无 AAD 的 decryptMaster 也打不开带用途 AAD 的密文
        String legacy = c.encryptMaster("pw-1");
        assertThrows(IllegalStateException.class, () -> c.decryptPurpose(CryptoService.PURPOSE_DB_CREDENTIAL, legacy));
        assertThrows(IllegalStateException.class,
            () -> c.decryptMaster(cred.substring(CryptoService.PURPOSE_PREFIX.length())));
        assertThrows(IllegalArgumentException.class, () -> c.encryptPurpose("unknown", "x"));
    }

    @Test
    void migratorReencryptsLegacyRowsAndSelfChecksNewOnes() {
        CryptoService c = service();
        FakeJdbc jdbc = new FakeJdbc();
        Map<String, Object> legacyRow = new LinkedHashMap<>();
        legacyRow.put("RID", 1L);
        legacyRow.put("VAL", c.encryptMaster("db-pass"));
        Map<String, Object> newRow = new LinkedHashMap<>();
        newRow.put("RID", 2L);
        newRow.put("VAL", c.encryptPurpose(CryptoService.PURPOSE_DB_CREDENTIAL, "db-pass-2"));
        jdbc.rows.put("SELECT ID AS RID, PASSWORD_ENC AS VAL FROM DB_CREDENTIAL", List.of(legacyRow, newRow));

        new CryptoDomainMigrator(jdbc, c).run(null);

        // 只改写了旧格式的第 1 行；已是新格式的第 2 行仅自检不重写
        assertEquals(1, jdbc.updateSqls.size());
        assertEquals("UPDATE DB_CREDENTIAL SET PASSWORD_ENC=? WHERE ID=?", jdbc.updateSqls.get(0));
        Object[] args = jdbc.updateArgs.get(0);
        String sealed = (String) args[0];
        assertEquals(1L, args[1]);
        assertTrue(sealed.startsWith(CryptoService.PURPOSE_PREFIX));
        assertEquals("db-pass", c.decryptPurpose(CryptoService.PURPOSE_DB_CREDENTIAL, sealed));
    }

    @Test
    void migratorFailsFastOnUnknownCiphertext() {
        CryptoService c = service();
        FakeJdbc jdbc = new FakeJdbc();
        Map<String, Object> bad = new LinkedHashMap<>();
        bad.put("RID", 9L);
        bad.put("VAL", "not-a-cipher");
        jdbc.rows.put("SELECT ID AS RID, AGENT_KEY_ENC AS VAL FROM AGENT_NODE", List.of(bad));
        assertThrows(IllegalStateException.class, () -> new CryptoDomainMigrator(jdbc, c).run(null));
        assertTrue(jdbc.updateSqls.isEmpty());
    }

    /** W2 审批整改 P1-7：notify-channel 用途隔离 + 旧密文迁移测试。 */
    @Test
    void notifyChannelPurposeIsIsolatedAndLegacyCiphertextIsMigrated() {
        CryptoService c = service();
        String config = "{\"secret\":\"s\",\"url\":\"https://example.com/h\"}";
        String channel = c.encryptPurpose(CryptoService.PURPOSE_NOTIFY_CHANNEL, config);
        assertTrue(channel.startsWith(CryptoService.PURPOSE_PREFIX));
        assertEquals(config, c.decryptPurpose(CryptoService.PURPOSE_NOTIFY_CHANNEL, channel));
        // 用途隔离：任何其它用途都打不开 notify-channel 密文，notify-channel 也打不开其它用途密文
        for (String other : List.of(CryptoService.PURPOSE_DB_CREDENTIAL, CryptoService.PURPOSE_AGENT_KEY,
            CryptoService.PURPOSE_PROBE_TASK)) {
            assertThrows(IllegalStateException.class, () -> c.decryptPurpose(other, channel), other);
            String otherCipher = c.encryptPurpose(other, config);
            assertThrows(IllegalStateException.class,
                () -> c.decryptPurpose(CryptoService.PURPOSE_NOTIFY_CHANNEL, otherCipher), other);
        }
        // 无 AAD 的旧主密钥密文不能当 notify-channel 密文读
        assertThrows(IllegalStateException.class,
            () -> c.decryptPurpose(CryptoService.PURPOSE_NOTIFY_CHANNEL, c.encryptMaster(config)));

        // 旧格式（无用途 AAD）NOTIFY_CHANNEL 行在启动迁移时被重封为 notify-channel 用途的 enc:p1:
        FakeJdbc jdbc = new FakeJdbc();
        Map<String, Object> legacy = new LinkedHashMap<>();
        legacy.put("RID", 5L);
        legacy.put("VAL", c.encryptMaster(config));
        jdbc.rows.put("SELECT ID AS RID, CONFIG_ENC AS VAL FROM NOTIFY_CHANNEL", List.of(legacy));
        new CryptoDomainMigrator(jdbc, c).run(null);
        assertEquals(1, jdbc.updateSqls.size());
        assertEquals("UPDATE NOTIFY_CHANNEL SET CONFIG_ENC=? WHERE ID=?", jdbc.updateSqls.get(0));
        String sealed = (String) jdbc.updateArgs.get(0)[0];
        assertEquals(config, c.decryptPurpose(CryptoService.PURPOSE_NOTIFY_CHANNEL, sealed));

        // 已是新格式但用途不对（例如被整体替换成 db-credential 密文）→ 迁移自检失败，拒绝启动
        FakeJdbc bad = new FakeJdbc();
        Map<String, Object> wrong = new LinkedHashMap<>();
        wrong.put("RID", 6L);
        wrong.put("VAL", c.encryptPurpose(CryptoService.PURPOSE_DB_CREDENTIAL, config));
        bad.rows.put("SELECT ID AS RID, CONFIG_ENC AS VAL FROM NOTIFY_CHANNEL", List.of(wrong));
        assertThrows(IllegalStateException.class, () -> new CryptoDomainMigrator(bad, c).run(null));
        assertTrue(bad.updateSqls.isEmpty());
    }
}
