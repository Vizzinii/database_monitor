package com.southgrid.demx.common;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/** 复审回归：host 不得含 JDBC URL 元字符（防止 ?logDir=... 这类 query 注入绕过 JdbcParams 白名单）。 */
class HostValidatorTest {
    @Test
    void acceptsOnlyIpv4OrRfc1123Hostnames() {
        for (String ok : new String[] {"192.168.17.129", "127.0.0.1", "10.255.255.1", "localhost", "kylin10",
            "db-01.example.com", "examdb-host"}) {
            assertTrue(HostValidator.isValid(ok), ok);
        }
        String[] bad = {
            "127.0.0.1?logDir=/tmp/x", "127.0.0.1&loginMode=1", "host:5238", "host/path", "host;x=1",
            "[::1]", "::1", "host name", "user@host", "host?", "host#frag", "-bad.example", "bad-.example",
            "a..b", ".example.com", "example.com.", "host\\x", "",
            "999.999.999.999", "0177.0.0.1", "2130706433", "01.02.03.04", "127.0.0.1.1", "host.123"
        };
        for (String b : bad) {
            assertFalse(HostValidator.isValid(b), b);
        }
        assertEquals("127.0.0.1", HostValidator.require(" 127.0.0.1 ", "host"));
        ApiException e = assertThrows(ApiException.class, () -> HostValidator.require("127.0.0.1?logDir=/tmp/x", "host"));
        assertEquals("INVALID_HOST", e.code());
    }
}
