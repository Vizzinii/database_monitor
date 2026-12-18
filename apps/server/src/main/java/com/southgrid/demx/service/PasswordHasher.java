package com.southgrid.demx.service;

import com.southgrid.demx.config.CryptoService;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Component;

/**
 * 密码哈希与密码策略（W1.1）。
 *
 * <p>哈希算法为 BCrypt（spring-security-crypto，强度 10），但先对原始口令做 SHA-256
 * 十六进制摘要再交给 BCrypt。原因：BCrypt 只接收前 72 字节，而契约允许口令最长 128 字符
 * （含中文时可远超 72 字节）；预摘要后 BCrypt 的输入恒为 64 个 ASCII 字符，所有长度与
 * 多字节字符都能完整参与校验。数据库只存 BCrypt 结果，不存明文或可逆密文。</p>
 *
 * <p>密码策略：10–128 字符，至少包含大写、小写、数字、特殊字符中的三类，不含空白字符。
 * 引导管理员口令可先弱，但首次登录强制改密（见 {@link IdentityBootstrap}）。</p>
 */
@Component
public class PasswordHasher {
    public static final int MIN_LENGTH = 10;
    public static final int MAX_LENGTH = 128;
    private static final int BCRYPT_STRENGTH = 10;
    /** 用户不存在时也跑一次 BCrypt，降低通过响应耗时枚举用户名的可能。 */
    private static final String DUMMY_HASH = new BCryptPasswordEncoder(BCRYPT_STRENGTH)
        .encode(prehash("demx-dummy-password-for-timing"));

    private final BCryptPasswordEncoder encoder = new BCryptPasswordEncoder(BCRYPT_STRENGTH);

    /** 原始口令 → BCrypt 哈希（60 字符，形如 $2a$10$...）。 */
    public String hash(String rawPassword) {
        if (rawPassword == null) {
            throw new IllegalArgumentException("password must not be null");
        }
        return encoder.encode(prehash(rawPassword));
    }

    /** 校验原始口令与库内 BCrypt 哈希是否匹配；空值/非法哈希一律 false，不抛异常。 */
    public boolean matches(String rawPassword, String storedHash) {
        if (rawPassword == null || storedHash == null || storedHash.isBlank()) {
            return false;
        }
        try {
            return encoder.matches(prehash(rawPassword), storedHash);
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** 对不存在的用户账号执行一次等价耗时的校验，避免登录耗时侧信道。 */
    public void burnTimeForUnknownUser(String rawPassword) {
        try {
            encoder.matches(prehash(rawPassword == null ? "" : rawPassword), DUMMY_HASH);
        } catch (RuntimeException ignored) {
            // 仅用于拖平耗时，失败不影响登录结果
        }
    }

    /** 先 SHA-256(UTF-8) 再十六进制，输出固定 64 字符。 */
    static String prehash(String rawPassword) {
        return CryptoService.sha256Hex(rawPassword);
    }

    /**
     * 校验密码策略；不合规抛 {@code IllegalArgumentException}（由 Service 转成 400）。
     *
     * @param password        候选口令（新建用户、管理员重置、自行改密）
     * @param usernameForHint 保留参数（当前策略不额外限制与用户名的关系），可为 null
     * @return 原口令（便于链式使用）
     */
    public static String validatePolicy(String password, String usernameForHint) {
        if (password == null) {
            throw new IllegalArgumentException("新密码不能为空");
        }
        int len = password.length();
        if (len < MIN_LENGTH || len > MAX_LENGTH) {
            throw new IllegalArgumentException("密码长度必须为 " + MIN_LENGTH + "–" + MAX_LENGTH + " 个字符");
        }
        for (int i = 0; i < len; i++) {
            if (Character.isWhitespace(password.charAt(i))) {
                throw new IllegalArgumentException("密码不能包含空白字符");
            }
        }
        boolean upper = false;
        boolean lower = false;
        boolean digit = false;
        boolean special = false;
        for (int i = 0; i < len; i++) {
            char c = password.charAt(i);
            if (c >= 'A' && c <= 'Z') {
                upper = true;
            } else if (c >= 'a' && c <= 'z') {
                lower = true;
            } else if (c >= '0' && c <= '9') {
                digit = true;
            } else if (!Character.isLetterOrDigit(c)) {
                // 非字母数字且已排除空白，视作特殊字符（含 ASCII 符号）
                special = true;
            }
        }
        int classes = (upper ? 1 : 0) + (lower ? 1 : 0) + (digit ? 1 : 0) + (special ? 1 : 0);
        if (classes < 3) {
            throw new IllegalArgumentException("密码至少需包含大写字母、小写字母、数字、特殊字符中的三类");
        }
        return password;
    }

    /** 引导管理员口令只要求非空且不超过 128 字符；首次登录必须改密。 */
    public static void validateBootstrapPassword(String password) {
        if (password == null || password.isEmpty()) {
            throw new IllegalArgumentException("引导管理员口令不能为空");
        }
        if (password.length() > MAX_LENGTH) {
            throw new IllegalArgumentException("引导管理员口令不能超过 " + MAX_LENGTH + " 个字符");
        }
    }

    /** 内置测试/文档用的密码类别说明（避免魔法字符串散落）。 */
    public static final Set<String> REQUIRED_CLASSES = Set.of("大写字母", "小写字母", "数字", "特殊字符");
}
