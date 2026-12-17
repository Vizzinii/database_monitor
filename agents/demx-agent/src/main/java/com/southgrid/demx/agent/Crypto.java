package com.southgrid.demx.agent;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * 平台下发给 Agent 的库口令解密（与平台 CryptoService 口径一致）：
 * derive = SHA-256("demx-db-cred-v1|" + agentId + "|" + agentKey)，cipher = Base64(nonce[12] || GCM密文)。
 */
public final class Crypto {
    private static final String VERSION_PREFIX = "demx-db-cred-v1|";

    private Crypto() {
    }

    public static String decryptFromPlatform(String agentId, String agentKey, String cipherText) {
        try {
            byte[] all = Base64.getDecoder().decode(cipherText);
            if (all.length <= 12) {
                throw new IllegalArgumentException("密文长度不足");
            }
            byte[] key = MessageDigest.getInstance("SHA-256")
                .digest((VERSION_PREFIX + agentId + "|" + agentKey).getBytes(StandardCharsets.UTF_8));
            byte[] nonce = new byte[12];
            System.arraycopy(all, 0, nonce, 0, 12);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, nonce));
            byte[] plain = cipher.doFinal(all, 12, all.length - 12);
            return new String(plain, StandardCharsets.UTF_8);
        } catch (Exception e) {
            throw new IllegalStateException("无法解密平台下发的库口令（密钥不匹配或密文损坏）");
        }
    }
}
