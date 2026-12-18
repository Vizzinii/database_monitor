package com.southgrid.demx.common;

/**
 * 当前 HTTP 请求的非敏感审计元数据（requestId / clientIp）。
 *
 * <p>由认证过滤器为每个请求写入，请求结束清理；{@link com.southgrid.demx.service.AuditService}
 * 用它填充 AUDIT_LOG.REQUEST_ID / CLIENT_IP。后台任务没有该上下文时两者为空。</p>
 */
public final class WebRequestContext {
    public record Meta(String requestId, String clientIp) {
    }

    private static final ThreadLocal<Meta> CURRENT = new ThreadLocal<>();

    private WebRequestContext() {
    }

    public static void set(String requestId, String clientIp) {
        CURRENT.set(new Meta(requestId, clientIp));
    }

    public static Meta get() {
        return CURRENT.get();
    }

    public static void clear() {
        CURRENT.remove();
    }
}
