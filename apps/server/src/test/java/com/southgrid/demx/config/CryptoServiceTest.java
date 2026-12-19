package com.southgrid.demx.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Base64;
import org.junit.jupiter.api.Test;

class CryptoServiceTest {
    private CryptoService service() {
        DemxProperties p = new DemxProperties();
        p.setMasterKey(Base64.getEncoder().encodeToString(new byte[32]));
        return new CryptoService(p);
    }

    @Test
    void masterRoundTrip() {
        CryptoService c = service();
        String enc = c.encryptMaster("Example#Passw0rd!");
        assertNotEquals("Example#Passw0rd!", enc);
        assertEquals("Example#Passw0rd!", c.decryptMaster(enc));
        assertNotEquals(enc, c.encryptMaster("Example#Passw0rd!"), "AES-GCM 每次随机 nonce，密文应不同");
    }

    @Test
    void agentDerivedKeyRoundTripMatchesProtocolFormula() {
        CryptoService c = service();
        String agentId = "agent-1";
        String agentKey = "0123456789abcdef0123456789abcdef";
        String enc = c.encryptForAgent(agentId, agentKey, "pw-中文");
        assertEquals("pw-中文", CryptoService.decryptFromPlatform(agentId, agentKey, enc));
        // 不同 agentKey / agentId 不能解密
        assertThrows(IllegalStateException.class,
            () -> CryptoService.decryptFromPlatform(agentId, "ffffffffffffffffffffffffffffffff", enc));
        assertThrows(IllegalStateException.class,
            () -> CryptoService.decryptFromPlatform("agent-2", agentKey, enc));
    }

    @Test
    void maskNeverRevealsFullKey() {
        String key = "0123456789abcdef0123456789abcdef";
        String masked = CryptoService.mask(key);
        assertEquals("0123****cdef", masked);
        assertFalse(masked.contains(key));
        assertEquals("****", CryptoService.mask("short"));
        assertEquals("****", CryptoService.mask(null));
    }

    @Test
    void sha256KnownVector() {
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            CryptoService.sha256Hex("abc"));
        assertTrue(CryptoService.constantTimeEquals("abc", "abc"));
        assertFalse(CryptoService.constantTimeEquals("abc", "abd"));
    }

    @Test
    void missingMasterKeyFailsFast() {
        DemxProperties p = new DemxProperties();
        assertThrows(IllegalStateException.class, () -> new CryptoService(p));
    }

    @Test
    void systemConfigCiphertextIsDomainSeparatedFromMasterCredentialCiphertext() {
        CryptoService c = service();
        String cfg = c.encryptSystemConfig("service-key-value-123");
        assertEquals("service-key-value-123", c.decryptSystemConfig(cfg));
        // 用 AAD 的密文不能被无 AAD 的通用解密打开（反之亦然）——防止密文在两类用途间被替换
        assertThrows(IllegalStateException.class, () -> c.decryptMaster(cfg));
        String dbCred = c.encryptMaster("service-key-value-123");
        assertThrows(IllegalStateException.class, () -> c.decryptSystemConfig(dbCred));
    }

    @Test
    void w3PurposeDomainIsolation() {
        CryptoService c = service();
        String ssh = c.encryptPurpose(CryptoService.PURPOSE_SSH_CREDENTIAL, "s3cret-ssh");
        String api = c.encryptPurpose(CryptoService.PURPOSE_DEM_API_SECRET, "s3cret-api");
        // 同明文不同用途 → 密文前缀一致但密文不同（AAD 绑定用途）
        assertNotEquals(ssh, api);
        assertEquals("s3cret-ssh", c.decryptPurpose(CryptoService.PURPOSE_SSH_CREDENTIAL, ssh));
        assertEquals("s3cret-api", c.decryptPurpose(CryptoService.PURPOSE_DEM_API_SECRET, api));
        // 跨用途解密必须失败（AAD 隔离）
        assertThrows(IllegalStateException.class,
            () -> c.decryptPurpose(CryptoService.PURPOSE_DEM_API_SECRET, ssh));
        assertThrows(IllegalStateException.class,
            () -> c.decryptPurpose(CryptoService.PURPOSE_SSH_CREDENTIAL, api));
        assertThrows(IllegalArgumentException.class, () -> c.encryptPurpose("unknown-purpose", "x"));
    }
}
