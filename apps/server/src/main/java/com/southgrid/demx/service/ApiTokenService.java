package com.southgrid.demx.service;

import com.southgrid.demx.common.ApiException;
import com.southgrid.demx.common.TimeService;
import com.southgrid.demx.config.CryptoService;
import com.southgrid.demx.store.ApiTokenStore;
import com.southgrid.demx.store.IdentityStore;
import com.southgrid.demx.store.IdentityStore.UserRow;
import java.security.SecureRandom;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

/**
 * W3.7 DEM API v2 令牌与传输口令：token 仅返回一次（库中只存 SHA-256），继承用户权限与对象范围，
 * 不混用浏览器 Cookie 会话。getToken 的 demPwd 需先用 encrypt 动作加密（自研兼容编码，官方算法未验证）。
 */
@Service
public class ApiTokenService {
    private final ApiTokenStore tokens;
    private final IdentityStore identity;
    private final PasswordHasher hasher;
    private final AuthService authService;
    private final PermissionService permissions;
    private final AuditService audit;
    private final SystemConfigProxy systemConfig;
    private final TimeService times;
    private final CryptoService crypto;
    private final SecureRandom random = new SecureRandom();

    public ApiTokenService(ApiTokenStore tokens, IdentityStore identity, PasswordHasher hasher,
                           AuthService authService, PermissionService permissions, AuditService audit,
                           SystemConfigProxy systemConfig, TimeService times, CryptoService crypto) {
        this.tokens = tokens;
        this.identity = identity;
        this.hasher = hasher;
        this.authService = authService;
        this.permissions = permissions;
        this.audit = audit;
        this.systemConfig = systemConfig;
        this.times = times;
        this.crypto = crypto;
    }

    /** encrypt 动作：返回大写十六进制字符串（enc:p1:... 整体 hex），供 demPwd 使用。 */
    public String encryptForApi(String content) {
        if (content == null || content.isEmpty()) {
            throw ApiException.badRequest("content 必填");
        }
        if (content.length() > 1000) {
            throw ApiException.badRequest("content 过长");
        }
        String sealed = crypto.encryptPurpose(CryptoService.PURPOSE_DEM_API_SECRET, content);
        return HexFormat.of().withUpperCase().formatHex(sealed.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    public String decryptApi(String hex) {
        if (hex == null || hex.isBlank()) {
            throw ApiException.badRequest("demPwd 必填");
        }
        try {
            byte[] bytes = HexFormat.of().parseHex(hex.trim());
            String sealed = new String(bytes, java.nio.charset.StandardCharsets.UTF_8);
            return crypto.decryptPurpose(CryptoService.PURPOSE_DEM_API_SECRET, sealed);
        } catch (RuntimeException e) {
            throw ApiException.badRequest("demPwd 不是本平台 encrypt 生成的密文");
        }
    }

    public record IssuedToken(String token, long expiresAtEpochMs) {
    }

    public IssuedToken issue(String username, String encryptedPwd, Long validTimeSec) {
        W3RequestContext ctx = current();
        return issue(username, encryptedPwd, validTimeSec, ctx == null ? null : ctx.clientIp());
    }

    public IssuedToken issue(String username, String encryptedPwd, Long validTimeSec, String clientIp) {
        if (username == null || username.isBlank()) {
            throw ApiException.badRequest("demUser 必填");
        }
        String password = decryptApi(encryptedPwd);
        String ip = normalizeIp(clientIp);
        // W3 审计整改 P0-2：复用 AuthService.verifyPasswordCredentials —— 不绕过 IP 节流/账号失败计数/锁定/防枚举。
        UserRow user = authService.verifyPasswordCredentials(username.trim(), password, ip, "api.token.issue");
        if (user.mustChangePassword()) {
            audit.record(user.username(), user.id(), "api.token.issue", "FAILURE", "USER", user.id(),
                Map.of("reason", "PASSWORD_CHANGE_REQUIRED"));
            throw new ApiException(HttpStatus.FORBIDDEN, "PASSWORD_CHANGE_REQUIRED",
                "首次登录或口令被重置后必须先修改密码，不能签发 API token");
        }
        if (!"ACTIVE".equals(user.status())) {
            audit.record(user.username(), user.id(), "api.token.issue", "FAILURE", "USER", user.id(),
                Map.of("reason", "ACCOUNT_" + user.status()));
            throw new ApiException(HttpStatus.UNAUTHORIZED, "ACCOUNT_UNAVAILABLE", "账号不可用");
        }
        int max = systemConfig.getInt("api_token_max_ttl_sec", 86400);
        int def = systemConfig.getInt("api_token_default_ttl_sec", 3600);
        long ttl = validTimeSec == null || validTimeSec <= 0 ? def : validTimeSec;
        if (ttl > max) {
            throw ApiException.badRequest("validTime 超过最大有效期 " + max + " 秒");
        }
        if (ttl < 1) {
            throw ApiException.badRequest("validTime 必须大于 0");
        }
        String token = newToken();
        LocalDateTime now = times.now().truncatedTo(ChronoUnit.SECONDS);
        LocalDateTime expires = now.plusSeconds(ttl);
        W3RequestContext ctx = current();
        long id = tokens.insert(CryptoService.sha256Hex(token), user.id(), now, expires,
            ip == null ? (ctx == null ? null : ctx.clientIp()) : ip,
            ctx == null ? null : ctx.userAgent());
        audit.record(user.username(), user.id(), "api.token.issue", "SUCCESS", "API_TOKEN", id,
            Map.of("expiresAt", times.iso(expires), "ttlSec", ttl));
        return new IssuedToken(token, expires.atZone(times.zone()).toInstant().toEpochMilli());
    }

    private static String normalizeIp(String raw) {
        if (raw == null) {
            return null;
        }
        String s = raw.trim();
        return s.isEmpty() ? null : (s.length() > 64 ? s.substring(0, 64) : s);
    }

    /** 吊销 token（本人或超级管理员）；已吊销/不存在给明确结果/404。 */
    public Map<String, Object> revokeToken(long tokenId) {
        Map<String, Object> row = tokens.findById(tokenId);
        if (row == null) {
            throw ApiException.notFound("API token 不存在: " + tokenId);
        }
        long uid = ((Number) row.get("userId")).longValue();
        if (!permissions.isSuperAdmin() && permissions.currentUserId() != uid) {
            // W3 审计整改二轮 P2：越权吊销写 DENIED 审计。
            long actor = permissions.currentUserId();
            Map<String, Object> d = new LinkedHashMap<>();
            d.put("permission", "api.token.revoke");
            d.put("tokenId", tokenId);
            d.put("ownerUserId", uid);
            d.put("actorUserId", actor);
            audit.denied("api.token.revoke", "API_TOKEN", tokenId, d);
            throw ApiException.forbidden("FORBIDDEN", "不能吊销他人的 API token");
        }
        int n = tokens.revoke(tokenId, times.now());
        audit.success("api.token.revoke", "API_TOKEN", tokenId, Map.of("userId", uid));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("revoked", n > 0 || row.get("revokedAt") != null);
        out.put("id", tokenId);
        return out;
    }

    public record ValidatedToken(long tokenId, PermissionService.CurrentUser user) {
    }

    public record W3RequestContext(String clientIp, String userAgent) {
    }

    private W3RequestContext current() {
        AuthContext.Session s = AuthContext.get();
        com.southgrid.demx.common.WebRequestContext.Meta meta = com.southgrid.demx.common.WebRequestContext.get();
        if (meta == null) {
            return null;
        }
        return new W3RequestContext(meta.clientIp(), null);
    }

    /** 校验 token 头；无效/过期/吊销/用户禁用返回 null。读取时刷新 LAST_USED_AT。 */
    public ValidatedToken validate(String rawToken) {
        if (rawToken == null || rawToken.isBlank()) {
            return null;
        }
        String hash = CryptoService.sha256Hex(rawToken.trim());
        Map<String, Object> row = tokens.findByHash(hash);
        if (row == null) {
            return null;
        }
        if (row.get("revokedAt") != null) {
            return null;
        }
        LocalDateTime now = times.now();
        LocalDateTime expires = (LocalDateTime) row.get("expiresAt");
        if (expires == null || !expires.isAfter(now)) {
            return null;
        }
        long userId = ((Number) row.get("userId")).longValue();
        UserRow user = identity.findUserById(userId);
        if (user == null || !"ACTIVE".equals(user.status())) {
            return null;
        }
        PermissionService.CurrentUser cu = authService.buildCurrentUser(user);
        long tokenId = ((Number) row.get("id")).longValue();
        try {
            tokens.touchLastUsed(tokenId, now);
        } catch (RuntimeException ignored) {
        }
        return new ValidatedToken(tokenId, cu);
    }

    public void revoke(long tokenId) {
        tokens.revoke(tokenId, times.now());
    }

    public List<Map<String, Object>> listTokens() {
        return tokens.listAll();
    }

    public List<Map<String, Object>> listMyTokens() {
        return tokens.listByUser(permissions.currentUserId());
    }

    private String newToken() {
        byte[] raw = new byte[32];
        random.nextBytes(raw);
        return HexFormat.of().formatHex(raw);
    }
}