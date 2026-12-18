package com.southgrid.demx.config;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.stereotype.Component;

/**
 * 凭据加密口径（与 docs/protocols/agent-protocol.md §1.1 一致）：
 *  - 落库：服务端主密钥 AES-256-GCM（DEMX_MASTER_KEY，Base64 32 字节），主密钥不离开平台；
 *  - 下发给 Agent：用该 Agent 的 agent.key 派生密钥：
 *      derive = SHA-256("demx-db-cred-v1|" + agentId + "|" + agentKey)
 *      cipher = Base64(nonce[12] || AES-256-GCM(derive, UTF-8(password)))
 *  - 任何接口都不返回明文。
 *  - 2026-12-18 复审：系统配置类密文（service_key）使用独立 AAD 绑定用途，避免与数据库口令密文
 *    在“同一主密钥、无 AAD”下可相互替换（域隔离）。
 */
@Component
public class CryptoService {
    public static final String AGENT_PASSWORD_ALG =
        "AES-256-GCM;KDF=SHA-256(demx-db-cred-v1|agentId|agentKey);nonce=12B";
    private static final String VERSION_PREFIX = "demx-db-cred-v1|";
    private static final int NONCE_LEN = 12;
    private static final int TAG_BITS = 128;
    private static final byte[] SYSTEM_CONFIG_AAD =
        "demx-system-config|service_key|v1".getBytes(StandardCharsets.UTF_8);

    private final SecretKeySpec masterKey;
    private final SecureRandom random = new SecureRandom();

    public CryptoService(DemxProperties properties) {
        String encoded = properties.getMasterKey();
        if (encoded == null || encoded.isBlank()) {
            throw new IllegalStateException("DEMX_MASTER_KEY 未配置：需要 Base64 编码的 32 字节主密钥");
        }
        byte[] raw;
        try {
            raw = Base64.getDecoder().decode(encoded.trim());
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException("DEMX_MASTER_KEY 不是合法 Base64", e);
        }
        if (raw.length != 32) {
            throw new IllegalStateException("DEMX_MASTER_KEY 解码后必须为 32 字节，实际 " + raw.length);
        }
        this.masterKey = new SecretKeySpec(raw, "AES");
    }

    public String encryptMaster(String plaintext) {
        return encrypt(masterKey, plaintext);
    }

    public String decryptMaster(String cipherText) {
        return decrypt(masterKey, cipherText);
    }

    /** 系统配置项（service_key）专用：AES-256-GCM + 固定用途 AAD，密文不能当数据库口令密文使用（反之亦然）。 */
    public String encryptSystemConfig(String plaintext) {
        return encrypt(masterKey, plaintext, SYSTEM_CONFIG_AAD);
    }

    public String decryptSystemConfig(String cipherText) {
        return decrypt(masterKey, cipherText, SYSTEM_CONFIG_AAD);
    }

    public String encryptForAgent(String agentId, String agentKey, String plaintext) {
        return encrypt(agentKeySpec(agentId, agentKey), plaintext);
    }

    public static String decryptFromPlatform(String agentId, String agentKey, String cipherText) {
        return decrypt(agentKeySpec(agentId, agentKey), cipherText);
    }

    private static SecretKeySpec agentKeySpec(String agentId, String agentKey) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] key = digest.digest((VERSION_PREFIX + agentId + "|" + agentKey).getBytes(StandardCharsets.UTF_8));
            return new SecretKeySpec(key, "AES");
        } catch (Exception e) {
            throw new IllegalStateException("无法派生 Agent 会话密钥", e);
        }
    }

    private String encrypt(SecretKeySpec key, String plaintext) {
        return encrypt(key, plaintext, null);
    }

    private String encrypt(SecretKeySpec key, String plaintext, byte[] aad) {
        try {
            byte[] nonce = new byte[NONCE_LEN];
            random.nextBytes(nonce);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, nonce));
            if (aad != null) {
                cipher.updateAAD(aad);
            }
            byte[] body = cipher.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));
            byte[] out = new byte[NONCE_LEN + body.length];
            System.arraycopy(nonce, 0, out, 0, NONCE_LEN);
            System.arraycopy(body, 0, out, NONCE_LEN, body.length);
            return Base64.getEncoder().encodeToString(out);
        } catch (Exception e) {
            throw new IllegalStateException("加密失败", e);
        }
    }

    private static String decrypt(SecretKeySpec key, String encoded) {
        return decrypt(key, encoded, null);
    }

    private static String decrypt(SecretKeySpec key, String encoded, byte[] aad) {
        try {
            byte[] all = Base64.getDecoder().decode(encoded);
            if (all.length <= NONCE_LEN) {
                throw new IllegalArgumentException("密文长度不足");
            }
            byte[] nonce = new byte[NONCE_LEN];
            System.arraycopy(all, 0, nonce, 0, NONCE_LEN);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, nonce));
            if (aad != null) {
                cipher.updateAAD(aad);
            }
            byte[] plain = cipher.doFinal(all, NONCE_LEN, all.length - NONCE_LEN);
            return new String(plain, StandardCharsets.UTF_8);
        } catch (Exception e) {
            throw new IllegalStateException("解密失败（密钥不匹配或密文损坏）", e);
        }
    }

    public static String sha256Hex(String value) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(hash.length * 2);
            for (byte b : hash) {
                sb.append(Character.forDigit((b >> 4) & 0xf, 16)).append(Character.forDigit(b & 0xf, 16));
            }
            return sb.toString();
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 不可用", e);
        }
    }

    public static boolean constantTimeEquals(String a, String b) {
        if (a == null || b == null) {
            return false;
        }
        return MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }

    /** 掩码：保留前 4 后 4，中间 ****；短串只显示 ****。 */
    public static String mask(String value) {
        if (value == null || value.isBlank()) {
            return "****";
        }
        String v = value.trim();
        if (v.length() < 10) {
            return "****";
        }
        return v.substring(0, 4) + "****" + v.substring(v.length() - 4);
    }
}
