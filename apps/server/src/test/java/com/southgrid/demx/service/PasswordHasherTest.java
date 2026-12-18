package com.southgrid.demx.service;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/** W1.1 密码哈希与策略单测（纯单元，不依赖 DM8）。 */
class PasswordHasherTest {
    private final PasswordHasher hasher = new PasswordHasher();

    @Test
    void hashIsBcryptAndNeverReversibleOrReusedSalt() {
        String raw = "Str0ng!Passw0rd";
        String h1 = hasher.hash(raw);
        String h2 = hasher.hash(raw);
        assertNotNull(h1);
        assertTrue(h1.startsWith("$2a$10$"), h1);
        assertFalse(h1.contains(raw), "哈希不得包含明文");
        assertEqualsLength(60, h1);
        assertNotEquals(h1, h2, "同一口令每次哈希应使用随机盐");
        assertTrue(hasher.matches(raw, h1));
        assertTrue(hasher.matches(raw, h2));
        assertFalse(hasher.matches("Str0ng!Passw0rd!", h1));
        assertFalse(hasher.matches(raw, "not-a-bcrypt-hash"));
        assertFalse(hasher.matches(raw, null));
        assertFalse(hasher.matches(null, h1));
    }

    private static void assertEqualsLength(int expected, String value) {
        org.junit.jupiter.api.Assertions.assertEquals(expected, value.length());
    }

    @Test
    void longAndUnicodePasswordsAreFullyVerifiedBeyondBcrypt72Bytes() {
        String base = "Aa1!" + "中文口令".repeat(14); // >72 UTF-8 bytes
        assertTrue(base.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 72);
        String h = hasher.hash(base);
        assertTrue(hasher.matches(base, h));
        // 差异在 72 字节之后也必须影响校验结果（先摘要再 BCrypt 的目的）
        String changedTail = base.substring(0, base.length() - 1) + (base.endsWith("令") ? "灵" : "令");
        assertFalse(hasher.matches(changedTail, h), "超过 72 字节的尾部差异也必须校验失败");
    }

    @Test
    void policyRejectsWeakPasswordsAndAcceptsThreeClasses() {
        String[] weak = {"short1!A", "alllowercase1", "ALLUPPERCASE1", "123456789012", "longpassword123",
            "contains space1A", "abcDEF12345 "};
        for (String p : weak) {
            assertThrows(IllegalArgumentException.class, () -> PasswordHasher.validatePolicy(p, "alice"), p);
        }
        String[] ok = {"Str0ng!Passw0rd", "lower+UPPER+123", "lower+UPPER!", "1234567890Aa", "NoSpecial1234"};
        for (String p : ok) {
            PasswordHasher.validatePolicy(p, "alice");
        }
        assertThrows(IllegalArgumentException.class, () -> PasswordHasher.validatePolicy(null, "alice"));
        assertThrows(IllegalArgumentException.class, () -> PasswordHasher.validatePolicy("Aa1!" + "x".repeat(126), "alice"));
    }

    @Test
    void bootstrapPasswordRuleIsLenientButNotEmpty() {
        PasswordHasher.validateBootstrapPassword("admin123");
        assertThrows(IllegalArgumentException.class, () -> PasswordHasher.validateBootstrapPassword(""));
        assertThrows(IllegalArgumentException.class, () -> PasswordHasher.validateBootstrapPassword(null));
    }
}
