package com.southgrid.demx.common;

import java.util.regex.Pattern;

public final class IpValidator {
    private static final Pattern IPV4 = Pattern.compile(
        "^((25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)\\.){3}(25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)$");

    private IpValidator() {
    }

    public static boolean isValid(String value) {
        if (value == null) {
            return false;
        }
        String v = value.trim();
        if (v.isEmpty() || v.length() > 64 || v.chars().anyMatch(Character::isWhitespace)) {
            return false;
        }
        if (IPV4.matcher(v).matches()) {
            return true;
        }
        // 简化 IPv6 校验：含冒号且仅十六进制/冒号/点
        return v.contains(":") && v.chars().allMatch(c -> Character.digit(c, 16) >= 0 || c == ':' || c == '.');
    }
}
