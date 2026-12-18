package com.southgrid.demx.common;

import jakarta.servlet.http.HttpServletRequest;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;

/**
 * W1 审批整改 P0-4：客户端地址 / 协议解析。
 *
 * <p>默认只信任 {@code request.getRemoteAddr()}；只有 remoteAddr 精确出现在显式配置的
 * {@code demx.auth.trusted-proxies}（逗号分隔的 IP 字面量）中时，才解析
 * {@code X-Forwarded-For/Proto/Host/Port}。这样未登录攻击者无法靠换 XFF 头绕过 IP 节流、
 * 伪造他人 IP 实施定向封锁；运维在可信反代后部署时再显式配置其回环/内网地址。</p>
 */
public final class TrustedProxy {
    private TrustedProxy() {
    }

    public static Set<String> parse(String csv) {
        Set<String> out = new LinkedHashSet<>();
        if (csv == null || csv.isBlank()) {
            return out;
        }
        for (String part : csv.split(",")) {
            String p = part.trim();
            if (!p.isEmpty()) {
                out.add(p);
            }
        }
        return out;
    }

    public static boolean isTrusted(HttpServletRequest request, String trustedCsv) {
        if (request == null) {
            return false;
        }
        Set<String> trusted = parse(trustedCsv);
        if (trusted.isEmpty()) {
            return false;
        }
        String remote = request.getRemoteAddr();
        return remote != null && trusted.contains(remote.trim());
    }

    private static String firstValue(String header) {
        if (header == null) {
            return null;
        }
        int comma = header.indexOf(',');
        String v = (comma > 0 ? header.substring(0, comma) : header).trim();
        return v.isEmpty() ? null : v;
    }

    public static String clientIp(HttpServletRequest request, String trustedCsv) {
        if (isTrusted(request, trustedCsv)) {
            String v = firstValue(request.getHeader("X-Forwarded-For"));
            if (v != null && v.length() <= 64 && v.matches("[0-9A-Fa-f:.]+")) {
                return v;
            }
        }
        String remote = request.getRemoteAddr();
        return remote == null || remote.isBlank() ? "unknown" : remote;
    }

    public static String scheme(HttpServletRequest request, String trustedCsv) {
        if (isTrusted(request, trustedCsv)) {
            String v = request.getHeader("X-Forwarded-Proto");
            if (v != null) {
                String p = firstValue(v);
                if (p != null && ("http".equalsIgnoreCase(p) || "https".equalsIgnoreCase(p))) {
                    return p.toLowerCase(Locale.ROOT);
                }
            }
        }
        return request.getScheme();
    }

    public static boolean isSecure(HttpServletRequest request, String trustedCsv) {
        return request.isSecure() || "https".equalsIgnoreCase(scheme(request, trustedCsv));
    }

    public static String hostName(HttpServletRequest request, String trustedCsv) {
        if (isTrusted(request, trustedCsv)) {
            String v = firstValue(request.getHeader("X-Forwarded-Host"));
            if (v != null && v.length() <= 255) {
                if (v.startsWith("[")) {
                    int end = v.indexOf(']');
                    if (end > 1) {
                        return v.substring(1, end);
                    }
                }
                int colon = v.lastIndexOf(':');
                return colon > 0 && v.indexOf(':') == colon ? v.substring(0, colon) : v;
            }
        }
        return request.getServerName();
    }

    public static int port(HttpServletRequest request, String trustedCsv) {
        if (isTrusted(request, trustedCsv)) {
            String v = firstValue(request.getHeader("X-Forwarded-Port"));
            if (v != null && v.length() <= 5 && v.matches("[0-9]{1,5}")) {
                try {
                    int p = Integer.parseInt(v);
                    if (p >= 1 && p <= 65535) {
                        return p;
                    }
                } catch (NumberFormatException ignored) {
                    // fall through
                }
            }
        }
        return request.getServerPort();
    }
}
