package com.southgrid.demx.service;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.southgrid.demx.common.TimeService;
import com.southgrid.demx.config.DemxProperties;
import com.southgrid.demx.store.AuditStore;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** W1.2 审计脱敏/限长单测：detail_json 不得保存口令、令牌、密钥等敏感值。 */
class AuditServiceTest {
    private final AuditService audit = new AuditService(mock(AuditStore.class), new ObjectMapper(),
        new TimeService(new DemxProperties()), new DemxProperties());

    @Test
    void sensitiveKeysAreRedactedAtAnyNesting() {
        String password = "Sup3rSecret!Pass";
        String token = "eyJhbGciOiRawTokenValue0123456789";
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("username", "alice");
        detail.put("password", password);
        detail.put("newPassword", password + "x");
        detail.put("csrfToken", token);
        detail.put("service_key", token);
        detail.put("nested", Map.of("access_token", token, "passwordCipher", "AES-ciphertext-blob",
            "Authorization", "Bearer " + token, "secret", "s3cr3t"));
        detail.put("list", List.of(Map.of("token", token, "ok", 1)));
        detail.put("note", "newPassword=" + password + " token=" + token);
        String json = audit.detailJson(detail);
        assertFalse(json.contains(password), "密码明文不能出现在审计 detail_json");
        assertFalse(json.contains(token), "令牌明文不能出现在审计 detail_json");
        assertFalse(json.contains("AES-ciphertext-blob"));
        assertFalse(json.contains("s3cr3t"));
        assertTrue(json.contains("alice"), "非敏感业务字段保留");
        assertTrue(json.contains("***"));
    }

    @Test
    void detailJsonIsBoundedAndHandlesNull() {
        String huge = "x".repeat(20000);
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("blob", huge);
        String json = audit.detailJson(detail);
        assertTrue(json.length() <= AuditService.MAX_DETAIL_CHARS, "detail_json 必须有上限: " + json.length());
        assertTrue(json.contains("..."), "超长字符串被截断");
        org.junit.jupiter.api.Assertions.assertTrue(json.length() < 2000);
        org.junit.jupiter.api.Assertions.assertNull(audit.detailJson(null));
        org.junit.jupiter.api.Assertions.assertNull(audit.detailJson(Map.of()));
        assertFalse(audit.detailJson(Map.of("description", "normal description")).contains("***"));
    }

    @Test
    void sensitiveKeyDetectionCoversCredentialVocabulary() {
        for (String k : List.of("password", "PasswordHash", "passwd", "pwd", "token", "csrfToken", "secret",
            "service_key", "agentKey", "apiKey", "authorization", "cookie", "privateKey", "credential")) {
            assertTrue(AuditService.isSensitiveKey(k), k);
        }
        for (String k : List.of("username", "displayName", "roleIds", "resourceType", "action", "page")) {
            assertFalse(AuditService.isSensitiveKey(k), k);
        }
    }

    @Test
    void nonSecretConfigKeyFieldIsNotMasked() {
        // 审批整改：配置项键名 configKey 不是秘密，必须可读；此前包含 "key" 被一律脱敏成 ***
        assertFalse(AuditService.isSensitiveKey("configKey"));
        assertFalse(AuditService.isSensitiveKey("config_key"));
        assertTrue(AuditService.isSensitiveKey("key"));
        assertTrue(AuditService.isSensitiveKey("agentKey"));
        assertTrue(AuditService.isSensitiveKey("service_key"));
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("configKey", "mf_invalid_time");
        detail.put("configValue", 180);
        String json = audit.detailJson(detail);
        assertTrue(json.contains("mf_invalid_time"), json);
        assertFalse(json.contains("***"), json);
    }
}
