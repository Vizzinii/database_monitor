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
 * 最小登录拦截：仅在 demx.auth.enabled=true 时生效；只保护 /api/**（除白名单），
 * /agent/**（Agent 自带密钥鉴权）与静态前端资源不受影响。未登录返回 401 JSON，前端跳转登录页。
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
        String path = request.getRequestURI();
        if (!auth.enabled()) {
            return true;
        }
        if (!path.startsWith("/api/")) {
            return true;
        }
        return WHITELIST.contains(path);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
        throws ServletException, IOException {
        String token = AuthController.tokenFrom(request);
        if (auth.validate(token) != null) {
            chain.doFilter(request, response);
            return;
        }
        response.setStatus(401);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setContentType("application/json;charset=UTF-8");
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", "UNAUTHENTICATED");
        body.put("message", "未登录或会话已过期，请重新登录");
        body.put("timestamp", times.isoNow());
        response.getWriter().write(json.writeValueAsString(body));
    }
}
