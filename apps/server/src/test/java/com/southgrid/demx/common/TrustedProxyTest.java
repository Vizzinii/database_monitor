package com.southgrid.demx.common;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

/**
 * W1 审批整改 P0-4 回归：默认不信任 X-Forwarded-*（只用 remoteAddr），仅当 remoteAddr 命中显式
 * trusted-proxies 时才采用转发头。防止未登录攻击者伪造 XFF 绕过 IP 节流或定向封锁他人 IP。
 */
class TrustedProxyTest {
    @Test
    void forwardedHeadersAreIgnoredWhenNoTrustedProxiesConfigured() {
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.setRemoteAddr("203.0.113.9");
        req.addHeader("X-Forwarded-For", "198.51.100.1, 10.0.0.1");
        req.addHeader("X-Forwarded-Proto", "https");
        req.addHeader("X-Forwarded-Host", "evil.example");
        req.addHeader("X-Forwarded-Port", "9999");
        assertEquals("203.0.113.9", TrustedProxy.clientIp(req, ""));
        assertEquals("203.0.113.9", TrustedProxy.clientIp(req, null));
        assertFalse(TrustedProxy.isTrusted(req, ""));
        assertFalse(TrustedProxy.isSecure(req, ""));
        assertEquals("http", TrustedProxy.scheme(req, ""));
        assertEquals("localhost", TrustedProxy.hostName(req, ""));
        assertEquals(80, TrustedProxy.port(req, ""));
    }

    @Test
    void forwardedHeadersAreIgnoredWhenRemoteAddrIsNotTheConfiguredProxy() {
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.setRemoteAddr("203.0.113.9");
        req.addHeader("X-Forwarded-For", "198.51.100.1");
        req.addHeader("X-Forwarded-Proto", "https");
        // 配置了可信代理 127.0.0.1，但实际 remoteAddr 不是它 → 不信任
        assertEquals("203.0.113.9", TrustedProxy.clientIp(req, "127.0.0.1,::1"));
        assertFalse(TrustedProxy.isSecure(req, "127.0.0.1"));
    }

    @Test
    void forwardedHeadersAreHonoredOnlyFromTrustedProxy() {
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.setRemoteAddr("127.0.0.1");
        req.addHeader("X-Forwarded-For", "198.51.100.7, 10.0.0.1");
        req.addHeader("X-Forwarded-Proto", "https");
        req.addHeader("X-Forwarded-Host", "demx.example.com:8443");
        req.addHeader("X-Forwarded-Port", "8443");
        String trusted = "127.0.0.1, ::1";
        assertTrue(TrustedProxy.isTrusted(req, trusted));
        // 复审整改：从右向左取第一个非受信任 IP（10.0.0.1 不在 trusted-proxies 中 → 它是直连反代的客户端）
        assertEquals("10.0.0.1", TrustedProxy.clientIp(req, trusted));
        assertEquals("https", TrustedProxy.scheme(req, trusted));
        assertTrue(TrustedProxy.isSecure(req, trusted));
        assertEquals("demx.example.com", TrustedProxy.hostName(req, trusted));
        assertEquals(8443, TrustedProxy.port(req, trusted));
    }

    @Test
    void spoofedLeftmostXffEntryIsIgnoredAndRightmostUntrustedIsUsed() {
        // 攻击者自带 X-Forwarded-For: 1.2.3.4 → 标准反代追加真实客户端 198.51.100.7 → 头为 "1.2.3.4, 198.51.100.7"
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.setRemoteAddr("127.0.0.1");
        req.addHeader("X-Forwarded-For", "1.2.3.4, 198.51.100.7");
        assertEquals("198.51.100.7", TrustedProxy.clientIp(req, "127.0.0.1"),
            "最左项可伪造，必须取右侧真实追加的地址（防 IP 节流绕过/审计伪造）");
        // 多级受信任反代：客户端 → 198.51.100.7 → 10.0.0.5 → 127.0.0.1；信任 10.0.0.5 时跳过它取 198.51.100.7
        MockHttpServletRequest req2 = new MockHttpServletRequest();
        req2.setRemoteAddr("127.0.0.1");
        req2.addHeader("X-Forwarded-For", "1.2.3.4, 198.51.100.7, 10.0.0.5");
        assertEquals("198.51.100.7", TrustedProxy.clientIp(req2, "127.0.0.1,10.0.0.5"));
        // 全部都是受信任代理 → 取最左合法项
        MockHttpServletRequest req3 = new MockHttpServletRequest();
        req3.setRemoteAddr("127.0.0.1");
        req3.addHeader("X-Forwarded-For", "10.0.0.5, 10.0.0.6");
        assertEquals("10.0.0.5", TrustedProxy.clientIp(req3, "127.0.0.1,10.0.0.5,10.0.0.6"));
        // 链路中夹带非法项 → 回退真实 remoteAddr，不信任该链
        MockHttpServletRequest bad = new MockHttpServletRequest();
        bad.setRemoteAddr("127.0.0.1");
        bad.addHeader("X-Forwarded-For", "198.51.100.7, not-an-ip");
        assertEquals("127.0.0.1", TrustedProxy.clientIp(bad, "127.0.0.1"));
    }

    @Test
    void malformedForwardedValuesFallBackToRemoteAddrAndLocalScheme() {
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.setRemoteAddr("127.0.0.1");
        req.addHeader("X-Forwarded-For", "<script>alert(1)</script>");
        req.addHeader("X-Forwarded-Proto", "ftp");
        req.addHeader("X-Forwarded-Port", "notaport");
        String trusted = "127.0.0.1";
        assertEquals("127.0.0.1", TrustedProxy.clientIp(req, trusted));
        assertEquals("http", TrustedProxy.scheme(req, trusted));
        assertEquals(80, TrustedProxy.port(req, trusted));
    }

    // ------------------------------------------------------------------ R1.3 标准反代端口优先级 / IPv6

    @Test
    void standardNginxForwardedProtoAndHostWithoutPortDerivesDefaultPort() {
        MockHttpServletRequest https = new MockHttpServletRequest();
        https.setRemoteAddr("127.0.0.1");
        https.setServerPort(18080);
        https.addHeader("X-Forwarded-Proto", "https");
        https.addHeader("X-Forwarded-Host", "dem.example.com");
        assertEquals("https", TrustedProxy.scheme(https, "127.0.0.1"));
        assertEquals("dem.example.com", TrustedProxy.hostName(https, "127.0.0.1"));
        assertEquals(443, TrustedProxy.port(https, "127.0.0.1"),
            "标准 Nginx 只传 X-Forwarded-Proto + X-Forwarded-Host 时应按 https 推 443，不能用反代本地端口");

        MockHttpServletRequest http = new MockHttpServletRequest();
        http.setRemoteAddr("127.0.0.1");
        http.setServerPort(18080);
        http.addHeader("X-Forwarded-Proto", "http");
        http.addHeader("X-Forwarded-Host", "dem.example.com");
        assertEquals(80, TrustedProxy.port(http, "127.0.0.1"));
        // 仅 Host 转发头也应推导默认端口（scheme 取 request.getScheme()=http）
        MockHttpServletRequest hostOnly = new MockHttpServletRequest();
        hostOnly.setRemoteAddr("127.0.0.1");
        hostOnly.setServerPort(18080);
        hostOnly.addHeader("X-Forwarded-Host", "dem.example.com");
        assertEquals(80, TrustedProxy.port(hostOnly, "127.0.0.1"));
    }

    @Test
    void explicitPortInForwardedHostIsUsedBeforeSchemeDefault() {
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.setRemoteAddr("127.0.0.1");
        req.setServerPort(18080);
        req.addHeader("X-Forwarded-Proto", "https");
        req.addHeader("X-Forwarded-Host", "dem.example.com:8443");
        assertEquals("dem.example.com", TrustedProxy.hostName(req, "127.0.0.1"));
        assertEquals(8443, TrustedProxy.port(req, "127.0.0.1"),
            "X-Forwarded-Port 缺失时应从 X-Forwarded-Host 提取显式端口");

        MockHttpServletRequest ipv6 = new MockHttpServletRequest();
        ipv6.setRemoteAddr("127.0.0.1");
        ipv6.addHeader("X-Forwarded-Proto", "https");
        ipv6.addHeader("X-Forwarded-Host", "[::1]:8443");
        assertEquals("::1", TrustedProxy.hostName(ipv6, "127.0.0.1"));
        assertEquals(8443, TrustedProxy.port(ipv6, "127.0.0.1"),
            "IPv6 转发主机的方括号端口必须解析");

        MockHttpServletRequest ipv6NoPort = new MockHttpServletRequest();
        ipv6NoPort.setRemoteAddr("127.0.0.1");
        ipv6NoPort.addHeader("X-Forwarded-Proto", "https");
        ipv6NoPort.addHeader("X-Forwarded-Host", "[::1]");
        assertEquals("::1", TrustedProxy.hostName(ipv6NoPort, "127.0.0.1"));
        assertEquals(443, TrustedProxy.port(ipv6NoPort, "127.0.0.1"));
    }

    @Test
    void forwardedPortStillHasHighestPriorityAndInvalidPortFallsThrough() {
        MockHttpServletRequest explicit = new MockHttpServletRequest();
        explicit.setRemoteAddr("127.0.0.1");
        explicit.addHeader("X-Forwarded-Proto", "https");
        explicit.addHeader("X-Forwarded-Host", "dem.example.com:8443");
        explicit.addHeader("X-Forwarded-Port", "9443");
        assertEquals(9443, TrustedProxy.port(explicit, "127.0.0.1"), "合法 X-Forwarded-Port 优先级最高");

        MockHttpServletRequest invalid = new MockHttpServletRequest();
        invalid.setRemoteAddr("127.0.0.1");
        invalid.addHeader("X-Forwarded-Proto", "https");
        invalid.addHeader("X-Forwarded-Host", "dem.example.com:8443");
        invalid.addHeader("X-Forwarded-Port", "notaport");
        assertEquals(8443, TrustedProxy.port(invalid, "127.0.0.1"),
            "非法 X-Forwarded-Port 不应阻断 Host 显式端口解析");

        MockHttpServletRequest invalidAndNoHostPort = new MockHttpServletRequest();
        invalidAndNoHostPort.setRemoteAddr("127.0.0.1");
        invalidAndNoHostPort.setServerPort(18080);
        invalidAndNoHostPort.addHeader("X-Forwarded-Proto", "https");
        invalidAndNoHostPort.addHeader("X-Forwarded-Host", "dem.example.com");
        invalidAndNoHostPort.addHeader("X-Forwarded-Port", "70000");
        assertEquals(443, TrustedProxy.port(invalidAndNoHostPort, "127.0.0.1"));
    }

    @Test
    void portFromForwardedHostIsIgnoredFromUntrustedSource() {
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.setRemoteAddr("203.0.113.9");
        req.setServerPort(18080);
        req.addHeader("X-Forwarded-Proto", "https");
        req.addHeader("X-Forwarded-Host", "evil.example:8443");
        assertEquals(18080, TrustedProxy.port(req, "127.0.0.1"),
            "不可信来源的转发主机/端口不得影响端口推导");
        assertEquals(18080, TrustedProxy.port(req, ""));
    }
}
