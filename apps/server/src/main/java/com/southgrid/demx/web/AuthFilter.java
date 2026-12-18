package com.southgrid.demx.web;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.southgrid.demx.common.TimeService;
import com.southgrid.demx.service.AuthService;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * 最小登录拦截：仅在 demx.auth.enabled=true 时生效。
 *
 * <p>W0-B 返工（2026-12-18）：只按原始 requestURI 前缀判断会被 URL 编码绕过
 * （例如 /%61pi/hosts 被 Spring MVC 解码后命中 /api/hosts，而过滤器看到的前缀不是 /api/）。
 * 现在先拒绝任何含编码/矩阵参数/重复斜线/点段的可疑原始路径（400），再对所有 /api/**
 * 默认要求登录；仅 4 个明确白名单端点放行。静态前端与 /agent/**（Agent 自带密钥鉴权）
 * 不属于 /api 命名空间，仍交由后续处理。
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 20)
public class AuthFilter extends OncePerRequestFilter {
    private static final Set<String> WHITELIST = Set.of("/api/health", "/api/auth/login", "/api/auth/logout",
        "/api/auth/me");

    private final AuthService auth;
    private final ObjectMapper json;
    private final TimeService times;

    public AuthFilter(AuthService auth, ObjectMapper json, TimeService times) {
        this.auth = auth;
        this.json = json;
        this.times = times;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !auth.enabled();
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
        throws ServletException, IOException {
        String path = request.getRequestURI();
        if (isSuspiciousRawPath(path)) {
            writeError(response, 400, "INVALID_PATH", "请求路径不合法");
            return;
        }
        if (!path.equals("/api") && !path.startsWith("/api/")) {
            // 非 /api：SPA 静态页面（无业务数据）或 /agent/**（Agent 密钥在控制器内校验）。
            chain.doFilter(request, response);
            return;
        }
        // 默认拒绝：/api/** 下除明确白名单外，一律要求有效会话。
        if (WHITELIST.contains(path)) {
            chain.doFilter(request, response);
            return;
        }
        String token = AuthController.tokenFrom(request);
        if (auth.validate(token) != null) {
            chain.doFilter(request, response);
            return;
        }
        writeError(response, 401, "UNAUTHENTICATED", "未登录或会话已过期，请重新登录");
    }

    /**
     * 原始路径是否含可能被容器/框架二次解码或归一化的构造。合法入口（API 路径参数、SPA 路由、
     * 静态资源）都是纯 ASCII 规范路径；出现这些构造时直接拒绝，不尝试"更聪明地"猜测路由。
     */
    static boolean isSuspiciousRawPath(String uri) {
        if (uri == null || uri.isEmpty() || uri.charAt(0) != '/') {
            return true;
        }
        if (uri.indexOf('%') >= 0 || uri.indexOf('\\') >= 0 || uri.indexOf(';') >= 0 || uri.indexOf("//") >= 0) {
            return true;
        }
        for (String segment : uri.split("/", -1)) {
            if (segment.equals(".") || segment.equals("..")) {
                return true;
            }
        }
        for (int i = 0; i < uri.length(); i++) {
            char c = uri.charAt(i);
            if (c < 0x20 || c == 0x7f) {
                return true;
            }
        }
        return false;
    }

    private void writeError(HttpServletResponse response, int status, String code, String message) throws IOException {
        response.setStatus(status);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setContentType("application/json;charset=UTF-8");
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", code);
        body.put("message", message);
        body.put("timestamp", times.isoNow());
        response.getWriter().write(json.writeValueAsString(body));
    }
}
