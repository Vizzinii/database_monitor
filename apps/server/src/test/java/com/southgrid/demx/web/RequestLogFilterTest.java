package com.southgrid.demx.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class RequestLogFilterTest {
    @Test
    void controlCharactersAndUnicodeSeparatorsAreSanitized() {
        String raw = "a\r\nb\tc\u0000d\u2028e\u2029f\u0085g";
        String s = RequestLogFilter.sanitizeForLog(raw, 200);
        assertFalse(s.contains("\n"));
        assertFalse(s.contains("\r"));
        assertFalse(s.contains("\t"));
        assertTrue(s.indexOf('?') >= 0);
        assertEquals("GET /api/hosts", RequestLogFilter.sanitizeForLog("GET /api/hosts", 200));
        assertEquals("...", RequestLogFilter.sanitizeForLog("abcdefghij", 3).substring(0, 3));
        assertTrue(RequestLogFilter.sanitizeForLog("x".repeat(5000), 128).length() <= 128);
        assertEquals("-", RequestLogFilter.sanitizeForLog(null, 10));
    }
}
