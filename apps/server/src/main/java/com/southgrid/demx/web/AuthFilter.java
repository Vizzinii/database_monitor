package com.southgrid.demx.web;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.southgrid.demx.common.TimeService;
import com.southgrid.demx.common.TrustedProxy;
import com.southgrid.demx.common.WebRequestContext;
import com.southgrid.demx.config.CryptoService;
import com.southgrid.demx.config.DemxProperties;
import com.southgrid.demx.service.AuditService;
import com.southgrid.demx.service.AuthContext;
import com.southgrid.demx.service.AuthService;
import com.southgrid.demx.service.PermissionService;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * W1 会话认证 + CSRF 过滤器（仅在 demx.auth.enabled=true 时生效；默认开启）。
 *
 * <ul>
 *   <li>保留 W0-B 返工的安全语义：先拒绝任何含编码/矩阵参数/重复斜线/点段的可疑原始路径（400），
 *       再对所有 /api/** 默认拒绝；仅 /api/health、/api/auth/login|logout|me 精确白名单。</li>
 *   <li>会话校验使用 {@link AuthService#validate(String)}（DB 持久会话，只存令牌哈希，滑动续期），
 *       成功后把当前用户/会话/CSRF 哈希写入 {@link AuthContext}，请求结束清理。</li>
 *   <li>MUST_CHANGE_PASSWORD 会话只允许 /api/auth/me、/api/auth/change-password、/api/auth/logout，
 *       其余 /api/** 返回 403 PASSWORD_CHANGE_REQUIRED。</li>
 *   <li>CSRF 双重提交：已认证会话的 /api/** 非安全方法（POST/PUT/PATCH/DELETE，登录除外）必须
 *       X-CSRF-Token 头 == DEMX_CSRF Cookie，且 SHA-256(X-CSRF-Token) == 会话绑定 CSRF 哈希；
 *       同时 Origin（或 Referer）必须与请求同源。失败 403 CSRF_INVALID 并写 DENIED 审计。</li>
 *   <li>/agent/** 与 /api/v2/** 不使用浏览器 Cookie 认证/CSRF（各自鉴权），此过滤器不拦截。
 *       静态前端与 SPA 路由放行。</li>
 * </ul>
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 20)
public class AuthFilter extends OncePerRequestFilter {
    private static final Set<String> WHITELIST = Set.of("/api/health", "/api/auth/login", "/api/auth/logout",
        "/api/auth/me");
    private static final Set<String> SAFE_METHODS = Set.of("GET", "HEAD", "OPTIONS");

    private final AuthService auth;
    private final ObjectMapper json;
    private final TimeService times;
    private final AuditService audit;
    private final DemxProperties props;

    public AuthFilter(AuthService auth, ObjectMapper json, TimeService times, AuditService audit) {
        this(auth, json, times, audit, null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public AuthFilter(AuthService auth, ObjectMapper json, TimeService times, AuditService audit,
                      DemxProperties props) {
        this.auth = auth;
        this.json = json;
        this.times = times;
        this.audit = audit;
        this.props = props;
    }

    private String trustedCsv() {
        return props == null ? "" : props.getAuth().getTrustedProxies();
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
        if (path.equals("/api/v2") || path.startsWith("/api/v2/")) {
            // W3.7 DEM API v2 兼容层：使用自己的 token 请求头（ApiTokenService），不混用浏览器 Cookie/CSRF。
            chain.doFilter(request, response);
            return;
        }
        if (!path.equals("/api") && !path.startsWith("/api/")) {
            // 非 /api：SPA 静态页面或 /agent/**（Agent 密钥在控制器内校验）。
            chain.doFilter(request, response);
            return;
        }
        if ("/api/auth/login".equals(path)) {
            chain.doFilter(request, response);
            return;
        }
        String token = AuthController.tokenFrom(request);
        AuthService.Authenticated authed = auth.validate(token);
        boolean whitelisted = WHITELIST.contains(path);
        if (authed == null) {
            if (whitelisted) {
                // /api/auth/me 无会话返回 {authenticated:false}（AuthController 处理）；
                // /api/auth/logout 无会话也幂等清除 Cookie；/api/health 健康检查不需登录。
                chain.doFilter(request, response);
                return;
            }
            writeError(response, 401, "UNAUTHENTICATED", "未登录或会话已过期，请重新登录");
            return;
        }
        PermissionService.CurrentUser user = authed.user();
        // 认证上下文 + 审计/请求日志元数据
        AuthContext.set(new AuthContext.Session(user, authed.sessionId(), authed.csrfHash()));
        WebRequestContext.Meta previous = WebRequestContext.get();
        if (previous == null) {
            String requestId = request.getHeader("X-Request-Id");
            if (requestId == null || requestId.isBlank() || requestId.length() > 64
                || !requestId.matches("[A-Za-z0-9._-]+")) {
                requestId = UUID.randomUUID().toString();
            }
            WebRequestContext.set(requestId, request.getRemoteAddr());
        }
        try {
            if (!"GET".equals(request.getMethod()) && !"HEAD".equals(request.getMethod())
                && !"OPTIONS".equals(request.getMethod())) {
                if (user.mustChangePassword()) {
                    if (!Set.of("/api/auth/me", "/api/auth/change-password", "/api/auth/logout").contains(path)) {
                        writeError(response, 403, "PASSWORD_CHANGE_REQUIRED", "首次登录或口令被重置后必须先修改密码");
                        return;
                    }
                }
                if (!"POST".equals(request.getMethod()) || !"/api/auth/login".equals(path)) {
                    String csrf = request.getHeader(AuthService.CSRF_HEADER);
                    String cookie = cookieValue(request, AuthService.CSRF_COOKIE);
                    boolean headerOk = csrf != null && !csrf.isEmpty() && cookie != null && !cookie.isEmpty()
                        && CryptoService.constantTimeEquals(csrf, cookie);
                    boolean boundOk = csrf != null && !csrf.isEmpty() && authed.csrfHash() != null
                        && CryptoService.constantTimeEquals(CryptoService.sha256Hex(csrf), authed.csrfHash());
                    boolean originOk = sameOrigin(request, trustedCsv());
                    if (!headerOk || !boundOk || !originOk) {
                        Map<String, Object> detail = new LinkedHashMap<>();
                        detail.put("reason", !headerOk ? "CSRF_HEADER_COOKIE_MISMATCH"
                            : (!boundOk ? "CSRF_NOT_BOUND_TO_SESSION" : "ORIGIN_NOT_SAME"));
                        detail.put("path", path);
                        detail.put("method", request.getMethod());
                        detail.put("sessionId", authed.sessionId());
                        audit.denied("csrf.rejected", "SESSION", authed.sessionId(), detail);
                        writeError(response, 403, "CSRF_INVALID", "CSRF 校验失败（缺少/错误令牌或非同一来源）");
                        return;
                    }
                }
            }
            if (user.mustChangePassword() && !Set.of("/api/auth/me", "/api/auth/change-password", "/api/auth/logout",
                "/api/health").contains(path)) {
                writeError(response, 403, "PASSWORD_CHANGE_REQUIRED", "首次登录或口令被重置后必须先修改密码");
                return;
            }
            chain.doFilter(request, response);
        } finally {
            AuthContext.clear();
            if (previous == null) {
                WebRequestContext.clear();
            } else {
                WebRequestContext.set(previous.requestId(), previous.clientIp());
            }
        }
    }

    /** 同源校验：Origin 优先，其次 Referer；两者都缺 → 拒绝（写请求必须有同源证据）。 */
    static boolean sameOrigin(HttpServletRequest request, String trustedCsv) {
        String origin = request.getHeader("Origin");
        String referer = request.getHeader("Referer");
        String candidate = origin != null && !origin.isBlank() ? origin : referer;
        if (candidate == null || candidate.isBlank() || "null".equalsIgnoreCase(candidate.trim())) {
            return false;
        }
        try {
            URI uri = URI.create(candidate.trim());
            String scheme = uri.getScheme();
            String host = uri.getHost();
            if (scheme == null || host == null) {
                return false;
            }
            // W1 审批整改 P0-4：仅当 remoteAddr 属于显式 trusted-proxies 时才采用 X-Forwarded-* 口径。
            String expectedScheme = TrustedProxy.scheme(request, trustedCsv);
            String expectedHost = TrustedProxy.hostName(request, trustedCsv);
            int expectedPort = TrustedProxy.port(request, trustedCsv);
            // R1.3：URI.getHost() 对 IPv6 字面量可能带方括号，而 Forwarded/Host 名称已去括号；比较前统一剥离。
            if (!scheme.equalsIgnoreCase(expectedScheme)
                || !stripBrackets(host).equalsIgnoreCase(stripBrackets(expectedHost))) {
                return false;
            }
            int port = uri.getPort();
            int actualPort = port != -1 ? port : ("https".equalsIgnoreCase(scheme) ? 443 : 80);
            int reqPort = expectedPort;
            if (reqPort == -1) {
                reqPort = "https".equalsIgnoreCase(expectedScheme) ? 443 : 80;
            }
            return actualPort == reqPort;
        } catch (RuntimeException e) {
            return false;
        }
    }

    static String stripBrackets(String host) {
        if (host == null) {
            return null;
        }
        String h = host.trim();
        if (h.length() >= 2 && h.startsWith("[") && h.endsWith("]")) {
            return h.substring(1, h.length() - 1);
        }
        return h;
    }

    static String cookieValue(HttpServletRequest request, String name) {
        Cookie[] cookies = request.getCookies();
        if (cookies != null) {
            for (Cookie c : cookies) {
                if (name.equals(c.getName())) {
                    return c.getValue();
                }
            }
        }
        return null;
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
