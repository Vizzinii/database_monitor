package com.southgrid.demx.web;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import com.southgrid.demx.common.TrustedProxy;
import com.southgrid.demx.common.WebRequestContext;
import com.southgrid.demx.config.DemxProperties;
import java.io.IOException;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * 轻量访问日志（只记录方法、路径、状态、耗时、AgentId；不记录请求体/密钥/口令）。
 * 2026-12-18 复审：显式排在 AuthFilter（HIGHEST_PRECEDENCE + 20）之前，
 * 这样 400 INVALID_PATH / 401 UNAUTHENTICATED 等被认证过滤器直接拒绝的请求也会留下访问日志。
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class RequestLogFilter extends OncePerRequestFilter {
    private static final Logger log = LoggerFactory.getLogger("demx.access");
    private final DemxProperties props;

    public RequestLogFilter(DemxProperties props) {
        this.props = props;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
        throws ServletException, IOException {
        long start = System.nanoTime();
        // W1 审批整改 P0-3：在最早入口建立 requestId/clientIp 审计元数据，使 /api/auth/login 等
        // 尚未进入 AuthFilter 的请求同样带上 REQUEST_ID/CLIENT_IP；请求结束在这里清理。
        String requestId = request.getHeader("X-Request-Id");
        if (requestId == null || requestId.isBlank() || requestId.length() > 64
            || !requestId.matches("[A-Za-z0-9._-]+")) {
            requestId = UUID.randomUUID().toString();
        }
        String clientIp = TrustedProxy.clientIp(request, props.getAuth().getTrustedProxies());
        WebRequestContext.set(requestId, clientIp);
        try {
            chain.doFilter(request, response);
        } finally {
            WebRequestContext.clear();
            long ms = (System.nanoTime() - start) / 1_000_000L;
            String agentId = request.getHeader("X-Agent-Id");
            log.info("http method={} path={} status={} durationMs={} agentId={}",
                sanitizeForLog(request.getMethod(), 16), sanitizeForLog(request.getRequestURI(), 1024),
                response.getStatus(), ms, agentId == null ? "-" : sanitizeForLog(agentId, 128));
        }
    }

    /**
     * 2026-12-18 复审二轮：日志字段清洗——把换行、制表、其他控制字符、Unicode 行分隔符等替换为 '?'，
     * 并限制长度，防止通过 URI 或 X-Agent-Id 请求头伪造日志行。
     */
    static String sanitizeForLog(String value, int maxLen) {
        if (value == null) {
            return "-";
        }
        StringBuilder sb = new StringBuilder(Math.min(value.length(), maxLen));
        for (int i = 0; i < value.length() && sb.length() < maxLen; i++) {
            char c = value.charAt(i);
            if (c < 0x20 || c == 0x7f || c == '\u0085' || c == '\u2028' || c == '\u2029') {
                sb.append('?');
            } else {
                sb.append(c);
            }
        }
        if (value.length() > maxLen) {
            sb.setLength(Math.max(0, maxLen - 3));
            sb.append("...");
        }
        return sb.toString();
    }
}
