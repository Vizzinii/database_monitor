package com.southgrid.demx.service;

/**
 * 当前 HTTP 请求的认证上下文（ThreadLocal）。
 *
 * <p>由 {@code AuthFilter} 在会话校验成功后写入、请求结束时清理；{@link PermissionService}
 * 与 {@link AuditService} 只读。后台线程/无 Web 上下文时为空，权限判定按契约视为
 * “不受当前用户限制”（见 {@link PermissionService}）。</p>
 */
public final class AuthContext {
    /** 一次已认证请求的必要信息：用户、会话 ID、会话绑定的 CSRF 令牌哈希。 */
    public record Session(PermissionService.CurrentUser user, long sessionId, String csrfHash) {
    }

    private static final ThreadLocal<Session> CURRENT = new ThreadLocal<>();

    private AuthContext() {
    }

    public static void set(Session session) {
        CURRENT.set(session);
    }

    public static Session get() {
        return CURRENT.get();
    }

    public static void clear() {
        CURRENT.remove();
    }
}
