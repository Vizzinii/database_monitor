package com.southgrid.demx.service;

import com.southgrid.demx.common.ApiException;
import com.southgrid.demx.common.TimeService;
import com.southgrid.demx.config.CryptoService;
import com.southgrid.demx.config.DemxProperties;
import com.southgrid.demx.store.ApiTokenStore;
import com.southgrid.demx.store.IdentityStore;
import com.southgrid.demx.store.IdentityStore.RoleRow;
import com.southgrid.demx.store.IdentityStore.SessionRow;
import com.southgrid.demx.store.IdentityStore.SessionWithUser;
import com.southgrid.demx.store.IdentityStore.UserRow;
import java.security.SecureRandom;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * W1.1/W1.2 认证与持久会话服务（替换 W0-B 环境变量单管理员内存会话）。
 *
 * <ul>
 *   <li>登录只查 USER_ACCOUNT（用户名大小写不敏感）；环境变量仅由 {@link IdentityBootstrap}
 *       在空库时一次性创建引导管理员。</li>
 *   <li>密码 BCrypt 校验；连续失败 {@code login-max-failures} 次锁定 {@code login-lock-minutes} 分钟；
 *       按 IP 失败节流（{@link LoginRateLimiter}）。失败响应统一 401 BAD_CREDENTIALS，锁定 429
 *       ACCOUNT_LOCKED，IP 节流 429 TOO_MANY_ATTEMPTS。</li>
 *   <li>会话 DB 持久化：只存令牌 SHA-256、CSRF 令牌 SHA-256；validate 原子滑动续期 8h（可配置）；
 *       logout 条件撤销；DISABLED 账号/已撤销/已过期会话立即无效。</li>
 *   <li>登录失败/锁定/登录成功/退出/改密都写审计，detail 不含口令或令牌原文。</li>
 * </ul>
 */
@Service
public class AuthService {
    public static final String COOKIE = "DEMX_SESSION";
    public static final String CSRF_COOKIE = "DEMX_CSRF";
    public static final String CSRF_HEADER = "X-CSRF-Token";

    private static final int TOKEN_BYTES = 32;
    private static final int MAX_IP_LEN = 64;
    /** 与 USER_ACCOUNT.USER_AGENT / CLIENT_IP 列宽一致。 */
    private static final int MAX_UA_LEN = 256;

    /** 登录成功结果：token/csrfToken 只在响应与 Cookie 中出现一次，库内仅存哈希。 */
    public record LoginResult(String token, String csrfToken, PermissionService.CurrentUser user) {
    }

    /** 有效会话的认证信息（AuthFilter 写入 AuthContext）。 */
    public record Authenticated(long sessionId, String tokenHash, String csrfHash,
                                PermissionService.CurrentUser user) {
    }

    private final DemxProperties props;
    private final IdentityStore store;
    private final PasswordHasher hasher;
    private final AuditService audit;
    private final TimeService times;
    private final LoginRateLimiter rateLimiter;
    private final SecureRandom random = new SecureRandom();
    private ApiTokenStore apiTokenStore;

    /** W3 审计整改 P0-2：可选注入，用于改密后吊销该用户已有的 DEM API v2 token。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setApiTokenStore(ApiTokenStore apiTokenStore) {
        this.apiTokenStore = apiTokenStore;
    }

    public AuthService(DemxProperties props, IdentityStore store, PasswordHasher hasher, AuditService audit,
                       TimeService times, LoginRateLimiter rateLimiter) {
        this.props = props;
        this.store = store;
        this.hasher = hasher;
        this.audit = audit;
        this.times = times;
        this.rateLimiter = rateLimiter;
    }

    public boolean enabled() {
        return props.getAuth().isEnabled();
    }

    private LocalDateTime now() {
        return times.now().truncatedTo(ChronoUnit.MILLIS);
    }

    private long ttlMinutes() {
        return Math.max(1, props.getAuth().getSessionTtlMinutes());
    }

    /** 需要显式关闭密码策略时仅用于测试；生产行为来自配置。 */
    public long sessionTtlMinutes() {
        return ttlMinutes();
    }

    // ------------------------------------------------------------------ 登录

    /**
     * 校验用户名/口令并创建持久会话。仅认证开启时调用（AuthController 处理关闭态）。
     *
     * @throws ApiException 401 BAD_CREDENTIALS / 429 ACCOUNT_LOCKED / 429 TOO_MANY_ATTEMPTS
     */
    public LoginResult login(String username, String password, String clientIp, String userAgent) {
        if (!enabled()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "AUTH_DISABLED", "认证已显式关闭，无需登录");
        }
        String ip = normalizeIp(clientIp);
        UserRow user = verifyPasswordCredentials(username, password, ip, "auth.login");
        LocalDateTime now = now();
        String token = randomToken();
        String csrfToken = randomToken();
        String tokenHash = CryptoService.sha256Hex(token);
        String csrfHash = CryptoService.sha256Hex(csrfToken);
        long sessionId = store.nextId();
        store.insertSession(sessionId, user.id(), tokenHash, csrfHash, now, now.plusMinutes(ttlMinutes()),
            ip, sanitizeUserAgent(userAgent));
        UserRow fresh = store.findUserById(user.id());
        PermissionService.CurrentUser current = buildCurrentUser(fresh == null ? user : fresh);
        audit.record(current.username(), current.id(), "auth.login", "SUCCESS", "USER", current.id(),
            detail("clientIp", ip, "sessionId", sessionId, "mustChangePassword", current.mustChangePassword()));
        return new LoginResult(token, csrfToken, current);
    }

    /**
     * W3 审计整改 P0-2：可复用的口令校验（IP 节流、失败计数/锁定、防枚举、成功后重置）。
     * login() 与 DEM API v2 getToken 共用，避免 getToken 绕过登录节流/锁定。
     * 成功时重置 IP 失败历史并 updateLoginSuccess（清失败计数、更新 lastLoginAt），返回最新用户行。
     * 失败审计 action 使用调用方给的 auditAction（如 auth.login / api.token.issue）。
     */
    public UserRow verifyPasswordCredentials(String username, String password, String clientIp, String auditAction) {
        String ip = normalizeIp(clientIp);
        String action = auditAction == null || auditAction.isBlank() ? "auth.login" : auditAction;
        if (rateLimiter.isThrottled(ip)) {
            rateLimiter.recordFailure(ip);
            audit.record(actorOrNull(username), action, "FAILURE", "USER", null,
                detail("reason", "IP_THROTTLED", "clientIp", ip));
            throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "TOO_MANY_ATTEMPTS", "登录尝试过于频繁，请稍后再试");
        }
        if (username == null || username.isBlank() || password == null || password.isEmpty()) {
            rateLimiter.recordFailure(ip);
            audit.record(actorOrNull(username), action, "FAILURE", "USER", null,
                detail("reason", "INVALID_INPUT", "clientIp", ip));
            throw badCredentials();
        }
        String lower = username.trim().toLowerCase(Locale.ROOT);
        UserRow user = store.findUserByUsernameLower(lower);
        if (user == null) {
            hasher.burnTimeForUnknownUser(password);
            rateLimiter.recordFailure(ip);
            audit.record(actorOrNull(username), action, "FAILURE", "USER", null,
                detail("reason", "USER_NOT_FOUND", "clientIp", ip));
            throw badCredentials();
        }
        if ("DISABLED".equals(user.status())) {
            hasher.burnTimeForUnknownUser(password);
            rateLimiter.recordFailure(ip);
            audit.record(user.username(), user.id(), action, "FAILURE", "USER", user.id(),
                detail("reason", "ACCOUNT_DISABLED", "clientIp", ip));
            throw badCredentials();
        }
        LocalDateTime now = now();
        if ("LOCKED".equals(user.status())) {
            if (user.lockedUntil() != null && user.lockedUntil().isAfter(now)) {
                rateLimiter.recordFailure(ip);
                audit.record(user.username(), user.id(), action, "FAILURE", "USER", user.id(),
                    detail("reason", "ACCOUNT_LOCKED", "clientIp", ip, "lockedUntil", String.valueOf(user.lockedUntil())));
                throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "ACCOUNT_LOCKED",
                    "账号连续登录失败已锁定，请稍后再试");
            }
            store.resetExpiredLock(user.id(), now);
            UserRow reloaded = store.findUserById(user.id());
            if (reloaded != null) {
                user = reloaded;
            }
            if (!"ACTIVE".equals(user.status())) {
                rateLimiter.recordFailure(ip);
                audit.record(user.username(), user.id(), action, "FAILURE", "USER", user.id(),
                    detail("reason", "ACCOUNT_LOCKED", "clientIp", ip));
                throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "ACCOUNT_LOCKED",
                    "账号连续登录失败已锁定，请稍后再试");
            }
        }
        if (!hasher.matches(password, user.passwordHash())) {
            rateLimiter.recordFailure(ip);
            int maxFailures = Math.max(1, props.getAuth().getLoginMaxFailures());
            LocalDateTime lockUntil = now.plusMinutes(Math.max(1, props.getAuth().getLoginLockMinutes()));
            int failedCount = store.registerLoginFailure(user.id(), now, maxFailures, lockUntil);
            boolean lockedNow = failedCount >= maxFailures;
            audit.record(user.username(), user.id(), action, "FAILURE", "USER", user.id(),
                detail("reason", "BAD_PASSWORD", "clientIp", ip, "failedLoginCount", failedCount,
                    "locked", lockedNow));
            if (lockedNow) {
                audit.record(user.username(), user.id(), "auth.account.locked", "FAILURE", "USER", user.id(),
                    detail("reason", "TOO_MANY_FAILED_LOGINS", "failedLoginCount", failedCount,
                        "lockedUntil", String.valueOf(lockUntil)));
            }
            throw badCredentials();
        }
        // 口令正确：清除该 IP 失败历史，重置账号失败计数/锁定，更新 LAST_LOGIN_AT
        rateLimiter.reset(ip);
        if (store.updateLoginSuccess(user.id(), now) == 0) {
            audit.record(user.username(), user.id(), action, "FAILURE", "USER", user.id(),
                detail("reason", "ACCOUNT_DISABLED", "clientIp", ip));
            throw badCredentials();
        }
        UserRow fresh = store.findUserById(user.id());
        return fresh == null ? user : fresh;
    }

    // ------------------------------------------------------------------ 会话校验/退出/CSRF

    /**
     * 校验令牌并滑动续期。无效/过期/已撤销/账号禁用均返回 null。
     * 每条请求都会从数据库重建权限与角色，因此角色/授权变更下一请求立即生效。
     */
    public Authenticated validate(String token) {
        if (!enabled() || token == null || token.isBlank()) {
            return null;
        }
        LocalDateTime now = now();
        String tokenHash = CryptoService.sha256Hex(token);
        SessionWithUser swu = store.validateSession(tokenHash, now, now.plusMinutes(ttlMinutes()));
        if (swu == null) {
            return null;
        }
        PermissionService.CurrentUser user = buildCurrentUser(swu.user());
        return new Authenticated(swu.session().id(), tokenHash, swu.session().csrfHash(), user);
    }

    /**
     * W2 审批整改 P0-5：按会话 ID 只读复验（SSE 长连接 tick 用）。不滑动续期；
     * 会话撤销/过期、账号禁用都返回 null，并重建当前权限（角色/授权变更即时生效）。
     */
    public Authenticated validateSessionById(long sessionId) {
        if (!enabled()) {
            return null;
        }
        SessionWithUser swu = store.findValidSessionById(sessionId, now());
        if (swu == null) {
            return null;
        }
        PermissionService.CurrentUser user = buildCurrentUser(swu.user());
        return new Authenticated(swu.session().id(), swu.session().tokenHash(), swu.session().csrfHash(), user);
    }

    /** 撤销当前令牌对应会话（条件更新；已撤销/不存在无副作用），并写退出审计。 */
    public void logout(String token) {
        if (!enabled() || token == null || token.isBlank()) {
            return;
        }
        String tokenHash = CryptoService.sha256Hex(token);
        SessionRow session = store.findSessionByTokenHash(tokenHash);
        if (session == null) {
            return;
        }
        if (store.revokeSession(tokenHash, now()) == 0) {
            return; // 已撤销或并发撤销：不重复写审计
        }
        AuthContext.Session ctx = AuthContext.get();
        String actorName;
        Long actorId = session.userId();
        if (ctx != null && ctx.user() != null) {
            actorName = ctx.user().username();
            actorId = ctx.user().id();
        } else {
            UserRow u = store.findUserById(session.userId());
            actorName = u == null ? "unknown" : u.username();
        }
        audit.record(actorName, actorId, "auth.logout", "SUCCESS", "USER", actorId,
            detail("sessionId", session.id()));
    }

    /**
     * 确保 /api/auth/me 能返回与 Cookie 一致的 CSRF 令牌：
     * 若浏览器提交的 DEMX_CSRF 的 SHA-256 等于会话绑定值则原样返回；否则轮换新值
     * （仅未撤销/未过期会话可轮换，否则返回 null 表示会话已失效）。
     */
    public String ensureCsrf(long sessionId, String sessionCsrfHash, String presentedCsrf) {
        if (presentedCsrf != null && !presentedCsrf.isEmpty() && sessionCsrfHash != null
            && CryptoService.constantTimeEquals(CryptoService.sha256Hex(presentedCsrf), sessionCsrfHash)) {
            return presentedCsrf;
        }
        String raw = randomToken();
        boolean ok = store.updateSessionCsrf(sessionId, CryptoService.sha256Hex(raw), now());
        return ok ? raw : null;
    }

    // ------------------------------------------------------------------ 修改自己的密码

    /**
     * 修改自己的密码（校验当前密码 + 策略），成功后撤销该用户全部会话。
     * 失败（当前密码错/策略不符）写 FAILURE 审计；detail 不含密码。
     */
    @Transactional
    public void changePassword(long userId, String currentPassword, String newPassword) {
        UserRow user = store.findUserById(userId);
        if (user == null || "DISABLED".equals(user.status())) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED", "未登录或会话已过期，请重新登录");
        }
        if (!hasher.matches(currentPassword, user.passwordHash())) {
            audit.failure("auth.password.change", "USER", userId, detail("reason", "INVALID_CURRENT_PASSWORD"));
            throw ApiException.badRequest("INVALID_CURRENT_PASSWORD", "当前密码不正确");
        }
        try {
            PasswordHasher.validatePolicy(newPassword, user.username());
        } catch (IllegalArgumentException e) {
            audit.failure("auth.password.change", "USER", userId, detail("reason", "PASSWORD_POLICY_VIOLATION"));
            throw ApiException.badRequest("PASSWORD_POLICY_VIOLATION", e.getMessage());
        }
        if (hasher.matches(newPassword, user.passwordHash())) {
            audit.failure("auth.password.change", "USER", userId, detail("reason", "SAME_AS_CURRENT"));
            throw ApiException.badRequest("PASSWORD_POLICY_VIOLATION", "新密码不能与当前密码相同");
        }
        LocalDateTime now = now();
        String newHash = hasher.hash(newPassword);
        store.updateUserPassword(userId, newHash, false, "DISABLED".equals(user.status()) ? "DISABLED" : "ACTIVE", now);
        int revoked = store.revokeAllSessions(userId, now);
        int apiRevoked = apiTokenStore == null ? 0 : apiTokenStore.revokeAllForUser(userId, now);
        audit.success("auth.password.change", "USER", userId, detail("sessionsRevoked", revoked,
            "apiTokensRevoked", apiRevoked));
    }

    // ------------------------------------------------------------------ 辅助

    /**
     * 由 USER_ACCOUNT + 角色/权限表构建 CurrentUser：
     * ADMIN 角色隐式拥有全部权限；其他用户权限 = 其所有角色的 ROLE_PERMISSION 并集（仅目录内）。
     */
    public PermissionService.CurrentUser buildCurrentUser(UserRow user) {
        List<RoleRow> roleRows = store.findRolesByUserId(user.id());
        List<String> roleCodes = roleRows.stream().map(RoleRow::code).toList();
        boolean admin = roleCodes.contains(PermissionCatalog.ROLE_ADMIN);
        Set<String> permissions = new LinkedHashSet<>();
        if (admin) {
            permissions.addAll(PermissionCatalog.allCodes());
        } else {
            Set<String> raw = store.permissionCodesOfUser(user.id());
            for (String code : PermissionCatalog.allCodes()) {
                if (raw.contains(code)) {
                    permissions.add(code);
                }
            }
        }
        return new PermissionService.CurrentUser(user.id(), user.username(), user.displayName(), user.status(),
            admin, user.mustChangePassword(), Collections.unmodifiableSet(permissions), List.copyOf(roleCodes), true);
    }

    /** W1.7 /api/auth/me 展示用：当前用户的角色引用（id/code/name），不含权限点以外的敏感信息。 */
    public List<com.southgrid.demx.model.IdentityDtos.RoleRef> roleRefs(PermissionService.CurrentUser u) {
        if (u == null) {
            return List.of();
        }
        List<com.southgrid.demx.model.IdentityDtos.RoleRef> out = new ArrayList<>();
        for (RoleRow r : store.findRolesByUserId(u.id())) {
            out.add(new com.southgrid.demx.model.IdentityDtos.RoleRef(r.id(), r.code(), r.name()));
        }
        return out;
    }

    private String randomToken() {
        byte[] raw = new byte[TOKEN_BYTES];
        random.nextBytes(raw);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
    }

    private static ApiException badCredentials() {
        return new ApiException(HttpStatus.UNAUTHORIZED, "BAD_CREDENTIALS", "账号或密码错误");
    }

    private static String actorOrNull(String username) {
        if (username == null || username.isBlank()) {
            return null;
        }
        String t = username.trim();
        return t.length() > 128 ? t.substring(0, 128) : t;
    }

    private static String normalizeIp(String ip) {
        if (ip == null || ip.isBlank()) {
            return "unknown";
        }
        String t = ip.trim();
        return t.length() > MAX_IP_LEN ? t.substring(0, MAX_IP_LEN) : t;
    }

    /** 去掉控制字符并限长，避免异常 User-Agent 污染库/日志。 */
    static String sanitizeUserAgent(String ua) {
        if (ua == null || ua.isBlank()) {
            return null;
        }
        StringBuilder sb = new StringBuilder(Math.min(ua.length(), MAX_UA_LEN));
        for (int i = 0; i < ua.length() && sb.length() < MAX_UA_LEN; i++) {
            char c = ua.charAt(i);
            sb.append(c < 0x20 || c == 0x7f ? ' ' : c);
        }
        return sb.toString();
    }

    private static Map<String, Object> detail(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) {
            m.put(String.valueOf(kv[i]), kv[i + 1]);
        }
        return m;
    }
}
