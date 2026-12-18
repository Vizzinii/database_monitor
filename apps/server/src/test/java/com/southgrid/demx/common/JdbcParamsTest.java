package com.southgrid.demx.common;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class JdbcParamsTest {
    @Test
    void whitelistedKeysAreNormalized() {
        assertEquals("loginMode=1&connectTimeout=5000&schema=SYSDBA",
            JdbcParams.normalize(" ?loginMode=1&connectTimeout=5000&schema=SYSDBA "));
        assertEquals("", JdbcParams.normalize(null));
        assertEquals("", JdbcParams.normalize("  "));
        assertTrue(JdbcParams.equivalent("loginMode=1&schema=SYSDBA", "loginmode=1&schema=SYSDBA"));
        assertTrue(JdbcParams.equivalent(null, ""));
        assertFalse(JdbcParams.equivalent("schema=SYSDBA", "schema=OTHER"));
    }

    @Test
    void nonWhitelistedOrMalformedParamsRejected() {
        String[] bad = {
            "cipherPath=/tmp/x", "logDir=/tmp/log", "walletLocation=/etc/x", "foo=bar",
            "loginMode=1;DROP", "loginMode=1&&schema=X", "loginMode", "loginMode=1=2",
            "schema=a b", "schema=a%2Fb", "schema=SYSDBA&schema=OTHER"
        };
        for (String raw : bad) {
            ApiException e = assertThrows(ApiException.class, () -> JdbcParams.normalize(raw), raw);
            assertEquals("INVALID_CONNECT_PARAMS", e.code(), raw);
        }
    }

    @Test
    void typoIsFixedAndValuesAreRangeChecked() {
        assertEquals("loginEncrypt=1", JdbcParams.normalize("loginEncrypt=1"));
        assertEquals("connectTimeout=5000", JdbcParams.normalize("connectTimeout=5000"));
        String[] bad = {
            "logindencrypt=1", "loginEncrypt=2", "loginMode=2", "connectTimeout=0", "connectTimeout=99999999",
            "socketTimeout=abc", "compatibleMode=9", "schema=SYSDBA;DROP", "schema=1BAD", "appName=a b",
            "autoCommit=yes"
        };
        for (String raw : bad) {
            ApiException e = assertThrows(ApiException.class, () -> JdbcParams.normalize(raw), raw);
            assertEquals("INVALID_CONNECT_PARAMS", e.code(), raw);
        }
    }
}
