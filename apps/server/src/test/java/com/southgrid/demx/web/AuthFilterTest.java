package com.southgrid.demx.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.southgrid.demx.common.TimeService;
import com.southgrid.demx.config.DemxProperties;
import com.southgrid.demx.service.AuthService;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

/** 回归：编码/非规范路径不得绕过登录过滤器（W0-B 返工 2026-12-18）。 */
class AuthFilterTest {
    private AuthFilter filter;

    private void setUp() {
        DemxProperties p = new DemxProperties();
        p.getAuth().setEnabled(true);
        p.getAuth().setUsername("admin");
        p.getAuth().setPassword("test-only-password");
        AuthService auth = new AuthService(p);
        filter = new AuthFilter(auth, new ObjectMapper(), new TimeService(p));
    }

    private MockHttpServletResponse call(String method, String uri, Cookie cookie) throws Exception {
        setUp();
        MockHttpServletRequest req = new MockHttpServletRequest(method, uri);
        if (cookie != null) {
            req.setCookies(cookie);
        }
        MockHttpServletResponse res = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();
        filter.doFilter(req, res, chain);
        lastChain = chain;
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
            MockHttpServletResponse res = call("GET", uri, null);
            assertTrue(AuthFilter.isSuspiciousRawPath(uri), uri);
            assertEquals(400, res.getStatus(), uri);
            assertNull(lastChain.getRequest(), "不得进入下游路由: " + uri);
        }
        assertFalse(AuthFilter.isSuspiciousRawPath("/api/hosts"));
        assertFalse(AuthFilter.isSuspiciousRawPath("/hosts/1001"));
    }

    @Test
    void protectedApiIsDefaultDenyExceptExactWhitelist() throws Exception {
        for (String uri : new String[] {"/api/hosts", "/api", "/api/", "/api/system-config", "/api/health/extra"}) {
            MockHttpServletResponse res = call("GET", uri, null);
            assertEquals(401, res.getStatus(), uri);
            assertNull(lastChain.getRequest(), uri);
        }
        // 写方法同样没有第二道路由鉴权，未登录必须先被过滤器拒绝
        MockHttpServletResponse post = call("POST", "/api/alert-rules", null);
        assertEquals(401, post.getStatus());
        MockHttpServletResponse put = call("PUT", "/api/system-config/service_key", null);
        assertEquals(401, put.getStatus());
        // 精确白名单放行
        for (String uri : new String[] {"/api/health", "/api/auth/login", "/api/auth/logout", "/api/auth/me"}) {
            MockHttpServletResponse res = call("GET", uri, null);
            assertNotNull(lastChain.getRequest(), uri);
        }
        // 静态页面与 /agent/** 不走管理端会话
        assertNotNull(call("GET", "/hosts", null).getStatus());
        assertNotNull(call("POST", "/agent/heartbeat", null).getStatus());
    }

    @Test
    void validSessionStillPasses() throws Exception {
        setUp();
        DemxProperties p = new DemxProperties();
        p.getAuth().setEnabled(true);
        p.getAuth().setUsername("admin");
        p.getAuth().setPassword("test-only-password");
        AuthService auth = new AuthService(p);
        String token = auth.login("admin", "test-only-password");
        AuthFilter f = new AuthFilter(auth, new ObjectMapper(), new TimeService(p));
        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/api/hosts");
        req.setCookies(new Cookie("DEMX_SESSION", token));
        MockHttpServletResponse res = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();
        f.doFilter(req, res, chain);
        assertNotNull(chain.getRequest());
    }
}
