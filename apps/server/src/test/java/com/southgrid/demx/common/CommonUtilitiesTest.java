package com.southgrid.demx.common;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import org.junit.jupiter.api.Test;

class CommonUtilitiesTest {
    @Test
    void splitsSqlIgnoringCommentsAndSemicolonsInStrings() {
        String sql = "-- header comment\n"
            + "CREATE TABLE A (ID BIGINT);\n"
            + "/* block ; comment */ INSERT INTO A VALUES ('a;b');\n"
            + "SELECT 'it''s;fine' FROM DUAL;\n";
        List<String> stmts = SqlScript.split(sql);
        assertEquals(3, stmts.size());
        assertTrue(stmts.get(0).startsWith("CREATE TABLE A"));
        assertTrue(stmts.get(1).contains("'a;b'"));
        assertTrue(stmts.get(2).contains("'it''s;fine'"));
    }

    @Test
    void timeWindowIs180Seconds() {
        Instant now = Instant.parse("2026-12-17T12:00:00Z");
        OffsetDateTime ok = OffsetDateTime.parse("2026-12-17T19:57:00+08:00"); // 180s earlier
        OffsetDateTime late = OffsetDateTime.parse("2026-12-17T19:56:59+08:00"); // 181s earlier
        OffsetDateTime future = OffsetDateTime.parse("2026-12-17T20:03:00+08:00");
        assertTrue(TimeWindow.within(ok, now, 180));
        assertFalse(TimeWindow.within(late, now, 180));
        assertTrue(TimeWindow.within(future, now, 180));
        assertFalse(TimeWindow.within(OffsetDateTime.parse("2026-12-17T20:03:01+08:00"), now, 180));
        assertEquals(181, TimeWindow.skew(late, now).toSeconds());
    }

    @Test
    void validatesIpAddresses() {
        assertTrue(IpValidator.isValid("127.0.0.1"));
        assertTrue(IpValidator.isValid("192.168.17.129"));
        assertTrue(IpValidator.isValid("::1"));
        assertFalse(IpValidator.isValid("999.1.1.1"));
        assertFalse(IpValidator.isValid("not an ip"));
        assertFalse(IpValidator.isValid(""));
        assertFalse(IpValidator.isValid(null));
    }
}
