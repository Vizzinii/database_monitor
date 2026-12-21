package com.southgrid.demx.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.southgrid.demx.common.TimeService;
import com.southgrid.demx.config.CryptoService;
import com.southgrid.demx.config.DemxProperties;
import com.southgrid.demx.service.AuditService;
import com.southgrid.demx.service.AuthContext;
import com.southgrid.demx.service.AuthService;
import com.southgrid.demx.service.PermissionService;
import jakarta.servlet.http.Cookie;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.AnnotationUtils;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

/**
 * W1 回归：原始路径绕过、默认拒绝、会话上下文、CSRF 头/会话绑定/同源校验、首次改密门禁、
 * 过滤器顺序。AuthService 用 Mockito 替身，不依赖 DM8。
 */
class AuthFilterTest {
    private static final String TOKEN = "session-token-for-test";
    private static final String CSRF = "csrf-token-for-test";

    private DemxProperties props;
    private AuthService auth;
    private AuditService audit;
    private AuthFilter filter;
    private final PermissionService.CurrentUser admin = new PermissionService.CurrentUser(1L, "admin", "管理员",
        "ACTIVE", true, false, Set.of("host.view", "host.manage", "user.manage"), List.of("ADMIN"), true);

    @BeforeEach
    void setUp() {
        props = new DemxProperties();
        props.getAuth().setEnabled(true);
        auth = mock(AuthService.class);
        audit = mock(AuditService.class);
        when(auth.enabled()).thenReturn(true);
        when(auth.validate(TOKEN)).thenReturn(new AuthService.Authenticated(11L, "token-hash",
            CryptoService.sha256Hex(CSRF), admin));
        filter = new AuthFilter(auth, new ObjectMapper(), new TimeService(props), audit);
    }

    private MockHttpServletResponse call(String method, String uri, boolean withSession) throws Exception {
        MockHttpServletRequest req = new MockHttpServletRequest(method, uri);
        if (withSession) {
            req.setCookies(new Cookie("DEMX_SESSION", TOKEN), new Cookie("DEMX_CSRF", CSRF));
            req.addHeader("X-CSRF-Token", CSRF);
            req.addHeader("Origin", "http://localhost");
        }
        MockHttpServletResponse res = new MockHttpServletResponse();
        lastChain = new MockFilterChain();
        filter.doFilter(req, res, lastChain);
        return res;
    }

    private MockFilterChain lastChain;

    @Test
    void encodedOrNonCanonicalPathsAreRejectedBeforeRouting() throws Exception {
        String[] bad = {
            "/%61pi/hosts", "/%2561pi/hosts", "/api%2fhosts", "/api//hosts", "/api/./hosts",
            "/api/../api/hosts", "/api/hosts;x=1", "//api/hosts", "/api\\hosts", "/api/hosts%00"
        };
        for (String uri : bad) {
            MockHttpServletResponse res = call("GET", uri, false);
            assertTrue(AuthFilter.isSuspiciousRawPath(uri), uri);
            assertEquals(400, res.getStatus(), uri);
            assertNull(lastChain.getRequest(), "不得进入下游路由: " + uri);
        }
        assertEquals(false, AuthFilter.isSuspiciousRawPath("/api/hosts"));
        assertEquals(false, AuthFilter.isSuspiciousRawPath("/hosts/1001"));
    }

    @Test
    void protectedApiIsDefaultDenyExceptExactWhitelist() throws Exception {
        for (String uri : new String[] {"/api/hosts", "/api", "/api/", "/api/system-config", "/api/health/extra",
            "/api/users", "/api/roles", "/api/audit-logs", "/api/resource-groups", "/api/metrics/query"}) {
            MockHttpServletResponse res = call("GET", uri, false);
            assertEquals(401, res.getStatus(), uri);
            assertNull(lastChain.getRequest(), uri);
        }
        MockHttpServletResponse post = call("POST", "/api/alert-rules", false);
        assertEquals(401, post.getStatus());
        MockHttpServletResponse put = call("PUT", "/api/system-config/service_key", false);
        assertEquals(401, put.getStatus());
        for (String uri : new String[] {"/api/health", "/api/auth/login", "/api/auth/logout", "/api/auth/me"}) {
            MockHttpServletResponse res = call("GET", uri, false);
            assertNotNull(lastChain.getRequest(), uri);
        }
        // 静态页面与 /agent/** 不走管理端会话
        call("GET", "/hosts", false);
        assertNotNull(lastChain.getRequest(), "/hosts 是 SPA 静态路由，应放行到后续处理器");
        call("POST", "/agent/heartbeat", false);
        assertNotNull(lastChain.getRequest(), "/agent/** 由控制器做 Agent 密钥鉴权，认证过滤器不拦截");
        // W3.7 语义更新（已登记 W3 验收记录 §语义更新）：/api/v2/** 不再走浏览器会话 Cookie/CSRF 过滤器，
        // 改由 DemV2Controller 用其自己的 token 请求头鉴权（无 token 时控制器返回 401，不使用 Cookie）。
        MockHttpServletRequest v2 = new MockHttpServletRequest("POST", "/api/v2/getToken");
        MockHttpServletResponse v2res = new MockHttpServletResponse();
        MockFilterChain v2chain = new MockFilterChain();
        filter.doFilter(v2, v2res, v2chain);
        assertNotNull(v2chain.getRequest(), "/api/v2/** 由兼容层自身 token 鉴权，认证过滤器不拦截");
        // 不能混用浏览器会话：带合法会话 Cookie 也不应在 AuthFilter 建立 AuthContext
        MockHttpServletRequest v2cookie = new MockHttpServletRequest("POST", "/api/v2/resource");
        v2cookie.setCookies(new Cookie("DEMX_SESSION", TOKEN), new Cookie("DEMX_CSRF", CSRF));
        MockHttpServletResponse v2cookieRes = new MockHttpServletResponse();
        MockFilterChain v2cookieChain = new MockFilterChain();
        filter.doFilter(v2cookie, v2cookieRes, v2cookieChain);
        assertNotNull(v2cookieChain.getRequest(), "/api/v2/** 不受 Cookie 会话影响");
        assertNull(AuthContext.get(), "浏览器会话 Cookie 不会为 /api/v2/** 建立用户上下文");
        MockHttpServletRequest claim = new MockHttpServletRequest("POST", "/agent/commands/claim");
        MockFilterChain claimChain = new MockFilterChain();
        filter.doFilter(claim, new MockHttpServletResponse(), claimChain);
        assertNotNull(claimChain.getRequest(), "/agent/commands/claim 由 Agent 密钥鉴权，不走浏览器会话");
    }

    @Test
    void requestLogFilterRunsBeforeAuthFilter() {
        Integer logOrder = AnnotationUtils.findAnnotation(RequestLogFilter.class, org.springframework.core.annotation.Order.class) != null
            ? AnnotationUtils.findAnnotation(RequestLogFilter.class, org.springframework.core.annotation.Order.class).value() : null;
        Integer authOrder = AnnotationUtils.findAnnotation(AuthFilter.class, org.springframework.core.annotation.Order.class).value();
        assertNotNull(logOrder, "RequestLogFilter 必须有 @Order 才能排在 AuthFilter 前记录被拒请求");
        assertTrue(logOrder < authOrder, "访问日志应在认证拒绝之前进入，才能记录 400/401 请求");
        assertEquals(Ordered.HIGHEST_PRECEDENCE, logOrder.intValue());
    }

    @Test
    void validSessionPassesAndContextIsSetDuringRequestThenCleared() throws Exception {
        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/api/hosts");
        req.setCookies(new Cookie("DEMX_SESSION", TOKEN), new Cookie("DEMX_CSRF", CSRF));
        MockHttpServletResponse res = new MockHttpServletResponse();
        AuthContext.Session[] seen = new AuthContext.Session[1];
        filter.doFilter(req, res, (rq, rs) -> seen[0] = AuthContext.get());
        assertEquals(200, res.getStatus());
        assertNotNull(seen[0], "下游应看到当前用户上下文");
        assertEquals("admin", seen[0].user().username());
        assertEquals(11L, seen[0].sessionId());
        assertNull(AuthContext.get(), "请求结束必须清理 ThreadLocal，避免线程复用串用户");
    }

    @Test
    void csrfHeaderRequiredAndMustMatchCookieAndSessionAndOrigin() throws Exception {
        // 正常：头 == Cookie、哈希 == 会话绑定、同源 → 放行
        MockHttpServletRequest ok = new MockHttpServletRequest("POST", "/api/hosts/5/commands");
        ok.setCookies(new Cookie("DEMX_SESSION", TOKEN), new Cookie("DEMX_CSRF", CSRF));
        ok.addHeader("X-CSRF-Token", CSRF);
        ok.addHeader("Origin", "http://localhost");
        MockHttpServletResponse okRes = new MockHttpServletResponse();
        MockFilterChain okChain = new MockFilterChain();
        filter.doFilter(ok, okRes, okChain);
        assertNotNull(okChain.getRequest(), "合法 CSRF 请求应通过");

        // 缺头
        MockHttpServletRequest noHeader = new MockHttpServletRequest("POST", "/api/hosts/5/commands");
        noHeader.setCookies(new Cookie("DEMX_SESSION", TOKEN), new Cookie("DEMX_CSRF", CSRF));
        noHeader.addHeader("Origin", "http://localhost");
        MockHttpServletResponse r1 = new MockHttpServletResponse();
        MockFilterChain c1 = new MockFilterChain();
        filter.doFilter(noHeader, r1, c1);
        assertEquals(403, r1.getStatus());
        assertTrue(r1.getContentAsString().contains("CSRF_INVALID"));
        assertNull(c1.getRequest());

        // 错头（与 Cookie 不同）
        MockHttpServletRequest wrong = new MockHttpServletRequest("POST", "/api/alert-rules");
        wrong.setCookies(new Cookie("DEMX_SESSION", TOKEN), new Cookie("DEMX_CSRF", CSRF));
        wrong.addHeader("X-CSRF-Token", "another-token");
        wrong.addHeader("Origin", "http://localhost");
        MockHttpServletResponse r2 = new MockHttpServletResponse();
        MockFilterChain c2 = new MockFilterChain();
        filter.doFilter(wrong, r2, c2);
        assertEquals(403, r2.getStatus());
        assertNull(c2.getRequest());

        // 错源
        MockHttpServletRequest cross = new MockHttpServletRequest("DELETE", "/api/hosts/5");
        cross.setCookies(new Cookie("DEMX_SESSION", TOKEN), new Cookie("DEMX_CSRF", CSRF));
        cross.addHeader("X-CSRF-Token", CSRF);
        cross.addHeader("Origin", "http://evil.example");
        MockHttpServletResponse r3 = new MockHttpServletResponse();
        MockFilterChain c3 = new MockFilterChain();
        filter.doFilter(cross, r3, c3);
        assertEquals(403, r3.getStatus());
        assertNull(c3.getRequest());

        // 既无 Origin 也无 Referer
        MockHttpServletRequest noOrigin = new MockHttpServletRequest("PUT", "/api/alert-rules/1");
        noOrigin.setCookies(new Cookie("DEMX_SESSION", TOKEN), new Cookie("DEMX_CSRF", CSRF));
        noOrigin.addHeader("X-CSRF-Token", CSRF);
        MockHttpServletResponse r4 = new MockHttpServletResponse();
        MockFilterChain c4 = new MockFilterChain();
        filter.doFilter(noOrigin, r4, c4);
        assertEquals(403, r4.getStatus());
        assertNull(c4.getRequest());

        // 同源 Referer 也可接受
        MockHttpServletRequest ref = new MockHttpServletRequest("POST", "/api/auth/logout");
        ref.setCookies(new Cookie("DEMX_SESSION", TOKEN), new Cookie("DEMX_CSRF", CSRF));
        ref.addHeader("X-CSRF-Token", CSRF);
        ref.addHeader("Referer", "http://localhost/hosts");
        MockHttpServletResponse r5 = new MockHttpServletResponse();
        MockFilterChain c5 = new MockFilterChain();
        filter.doFilter(ref, r5, c5);
        assertNotNull(c5.getRequest(), "合法 Referer 同源应放行");
        verify(audit, org.mockito.Mockito.atLeast(4)).denied(anyString(), anyString(), any(), any());
        // GET 读操作不需要 CSRF 头
        MockHttpServletRequest get = new MockHttpServletRequest("GET", "/api/hosts");
        get.setCookies(new Cookie("DEMX_SESSION", TOKEN));
        MockFilterChain gc = new MockFilterChain();
        filter.doFilter(get, new MockHttpServletResponse(), gc);
        assertNotNull(gc.getRequest());
    }

    @Test
    void csrfCookieMustMatchSessionBinding() throws Exception {
        // Cookie 与头一致但会话绑定哈希不同（例如另一个会话的 CSRF 被粘贴）→ 拒绝
        PermissionService.CurrentUser u = admin;
        when(auth.validate(TOKEN)).thenReturn(new AuthService.Authenticated(11L, "token-hash",
            CryptoService.sha256Hex("other-csrf"), u));
        MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/alert-rules");
        req.setCookies(new Cookie("DEMX_SESSION", TOKEN), new Cookie("DEMX_CSRF", CSRF));
        req.addHeader("X-CSRF-Token", CSRF);
        req.addHeader("Origin", "http://localhost");
        MockHttpServletResponse res = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();
        filter.doFilter(req, res, chain);
        assertEquals(403, res.getStatus());
        assertNull(chain.getRequest());
    }

    @Test
    void mustChangePasswordSessionIsRestrictedToAuthEndpoints() throws Exception {
        PermissionService.CurrentUser mustChange = new PermissionService.CurrentUser(2L, "alice", "Alice",
            "ACTIVE", false, true, Set.of("host.view"), List.of("VIEWER"), true);
        AuthService.Authenticated a = new AuthService.Authenticated(22L, "token-hash", CryptoService.sha256Hex(CSRF),
            mustChange);
        when(auth.validate("new-user-token")).thenReturn(a);
        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/api/hosts");
        req.setCookies(new Cookie("DEMX_SESSION", "new-user-token"));
        MockHttpServletResponse res = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();
        filter.doFilter(req, res, chain);
        assertEquals(403, res.getStatus());
        assertTrue(res.getContentAsString().contains("PASSWORD_CHANGE_REQUIRED"));
        assertNull(chain.getRequest());

        MockHttpServletRequest own = new MockHttpServletRequest("POST", "/api/auth/change-password");
        own.setCookies(new Cookie("DEMX_SESSION", "new-user-token"), new Cookie("DEMX_CSRF", CSRF));
        own.addHeader("X-CSRF-Token", CSRF);
        own.addHeader("Origin", "http://localhost");
        MockFilterChain okChain = new MockFilterChain();
        filter.doFilter(own, new MockHttpServletResponse(), okChain);
        assertNotNull(okChain.getRequest(), "首次改密端点本身必须可访问（需 CSRF）");
    }

    @Test
    void authDisabledExplicitlySkipsFilter() throws Exception {
        when(auth.enabled()).thenReturn(false);
        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/api/hosts");
        MockHttpServletResponse res = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();
        filter.doFilter(req, res, chain);
        assertEquals(200, res.getStatus());
        assertNotNull(chain.getRequest());
        verify(auth, never()).validate(anyString());
    }

    // ------------------------------------------------------------------ R1.3 反代端口 / IPv6 同源

    private AuthFilter proxyFilter(String trustedProxies) {
        props.getAuth().setTrustedProxies(trustedProxies);
        return new AuthFilter(auth, new ObjectMapper(), new TimeService(props), audit, props);
    }

    private MockHttpServletRequest writeThroughProxy(String proto, String forwardedHost, String origin,
                                                     String expectedCookie, int serverPort) {
        MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/alert-rules");
        req.setRemoteAddr("127.0.0.1");
        req.setServerPort(serverPort);
        req.addHeader("X-Forwarded-Proto", proto);
        req.addHeader("X-Forwarded-Host", forwardedHost);
        req.addHeader("Origin", origin);
        req.setCookies(new Cookie("DEMX_SESSION", TOKEN), new Cookie("DEMX_CSRF", expectedCookie));
        req.addHeader("X-CSRF-Token", expectedCookie);
        return req;
    }

    @Test
    void trustedProxyWithOnlyForwardedProtoAndHostAcceptsSameOriginWrite() throws Exception {
        AuthFilter proxied = proxyFilter("127.0.0.1");
        // 标准 Nginx：只设置 X-Forwarded-Proto + X-Forwarded-Host，无 X-Forwarded-Port
        MockHttpServletRequest https = writeThroughProxy("https", "dem.example.com",
            "https://dem.example.com", CSRF, 18080);
        MockHttpServletResponse httpsRes = new MockHttpServletResponse();
        MockFilterChain httpsChain = new MockFilterChain();
        proxied.doFilter(https, httpsRes, httpsChain);
        assertNotNull(httpsChain.getRequest(), "https 默认 443 应与 Origin 同源并放行 CSRF 写请求: "
            + httpsRes.getContentAsString());

        MockHttpServletRequest http = writeThroughProxy("http", "dem.example.com",
            "http://dem.example.com", CSRF, 18080);
        MockHttpServletResponse httpRes = new MockHttpServletResponse();
        MockFilterChain httpChain = new MockFilterChain();
        proxied.doFilter(http, httpRes, httpChain);
        assertNotNull(httpChain.getRequest(), "http 默认 80 应同源放行: " + httpRes.getContentAsString());
    }

    @Test
    void forwardedHostExplicitPortIsAcceptedForCsrfOrigin() throws Exception {
        AuthFilter proxied = proxyFilter("127.0.0.1");
        MockHttpServletRequest withPort = writeThroughProxy("https", "dem.example.com:8443",
            "https://dem.example.com:8443", CSRF, 18080);
        MockHttpServletResponse res = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();
        proxied.doFilter(withPort, res, chain);
        assertNotNull(chain.getRequest(), "X-Forwarded-Host 的 :8443 应与 Origin 显式端口同源: "
            + res.getContentAsString());

        MockHttpServletRequest wrongPort = writeThroughProxy("https", "dem.example.com:8443",
            "https://dem.example.com:9443", CSRF, 18080);
        MockHttpServletResponse wrongRes = new MockHttpServletResponse();
        MockFilterChain wrongChain = new MockFilterChain();
        proxied.doFilter(wrongPort, wrongRes, wrongChain);
        assertEquals(403, wrongRes.getStatus(), "端口不同必须拒绝");
        assertNull(wrongChain.getRequest());

        MockHttpServletRequest omittedOriginPort = writeThroughProxy("https", "dem.example.com:8443",
            "https://dem.example.com", CSRF, 18080);
        MockHttpServletResponse omittedRes = new MockHttpServletResponse();
        MockFilterChain omittedChain = new MockFilterChain();
        proxied.doFilter(omittedOriginPort, omittedRes, omittedChain);
        assertEquals(403, omittedRes.getStatus(), "Origin 省略端口=443，与转发 8443 不同源必须拒绝");
        assertNull(omittedChain.getRequest());
    }

    @Test
    void crossOriginAndCrossPortAreStillRejectedThroughTrustedProxy() throws Exception {
        AuthFilter proxied = proxyFilter("127.0.0.1");
        MockHttpServletRequest evil = writeThroughProxy("https", "dem.example.com",
            "https://evil.example", CSRF, 18080);
        MockHttpServletResponse evilRes = new MockHttpServletResponse();
        MockFilterChain evilChain = new MockFilterChain();
        proxied.doFilter(evil, evilRes, evilChain);
        assertEquals(403, evilRes.getStatus(), "跨源必须拒绝");
        assertNull(evilChain.getRequest());

        MockHttpServletRequest otherPort = writeThroughProxy("https", "dem.example.com",
            "https://dem.example.com:8443", CSRF, 18080);
        MockHttpServletResponse otherPortRes = new MockHttpServletResponse();
        MockFilterChain otherPortChain = new MockFilterChain();
        proxied.doFilter(otherPort, otherPortRes, otherPortChain);
        assertEquals(403, otherPortRes.getStatus(), "默认 443 与 Origin 8443 不同源必须拒绝");
        assertNull(otherPortChain.getRequest());
    }

    @Test
    void ipv6HostAndOriginAreComparedWithoutBrackets() throws Exception {
        AuthFilter proxied = proxyFilter("127.0.0.1");
        MockHttpServletRequest same = writeThroughProxy("https", "[::1]:8443",
            "https://[::1]:8443", CSRF, 18080);
        MockHttpServletResponse sameRes = new MockHttpServletResponse();
        MockFilterChain sameChain = new MockFilterChain();
        proxied.doFilter(same, sameRes, sameChain);
        assertNotNull(sameChain.getRequest(), "IPv6 字面量带/不带方括号应视为同一主机: "
            + sameRes.getContentAsString());

        MockHttpServletRequest cross = writeThroughProxy("https", "[::1]:8443",
            "https://[::2]:8443", CSRF, 18080);
        MockHttpServletResponse crossRes = new MockHttpServletResponse();
        MockFilterChain crossChain = new MockFilterChain();
        proxied.doFilter(cross, crossRes, crossChain);
        assertEquals(403, crossRes.getStatus(), "IPv6 跨源必须拒绝");
        assertNull(crossChain.getRequest());
    }
}
