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
        String remote = request.getRemoteAddr();
        if (isTrusted(request, trustedCsv)) {
            String header = request.getHeader("X-Forwarded-For");
            if (header != null && !header.isBlank() && header.length() <= 4096) {
                // 复审整改（2026-12-19）：标准追加式反代（Nginx/ALB 等）会把“直连对端的对端地址”追加在 XFF
                // 右侧；最左项是客户端可任意伪造的。因此从右向左跳过受信任代理（含当前 remoteAddr），
                // 取第一个非受信任的合法 IP 作为客户端地址；若整条链都是受信任代理，取最左合法项。
                Set<String> trusted = parse(trustedCsv);
                String[] parts = header.split(",", -1);
                String leftmost = null;
                for (int i = parts.length - 1; i >= 0; i--) {
                    String p = parts[i].trim();
                    if (p.isEmpty() || p.length() > 64 || !p.matches("[0-9A-Fa-f:.]+")) {
                        // 链路中出现非法项：不猜测，回退到真实 remoteAddr（不信任该 XFF 链）
                        leftmost = null;
                        break;
                    }
                    leftmost = p;
                    if (!trusted.contains(p) && !p.equals(remote)) {
                        return p;
                    }
                }
                if (leftmost != null) {
                    return leftmost;
                }
            }
        }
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
            if (v != null && v.matches("[0-9]{1,5}")) {
                try {
                    int p = Integer.parseInt(v);
                    if (p >= 1 && p <= 65535) {
                        return p;
                    }
                } catch (NumberFormatException ignored) {
                    // fall through
                }
            }
            // R1.3 ②：标准反代常只在 X-Forwarded-Host 带显式端口（含 [::1]:8443）
            String forwardedHost = firstValue(request.getHeader("X-Forwarded-Host"));
            if (forwardedHost != null && forwardedHost.length() <= 255) {
                Integer hp = explicitPort(forwardedHost);
                if (hp != null) {
                    return hp;
                }
            }
            // R1.3 ③：可信代理设置了 Forwarded-Proto 或 Forwarded-Host 但未指定端口 → 按协议默认端口
            String proto = firstValue(request.getHeader("X-Forwarded-Proto"));
            boolean hasProto = proto != null && ("http".equalsIgnoreCase(proto) || "https".equalsIgnoreCase(proto));
            if (forwardedHost != null || hasProto) {
                return "https".equalsIgnoreCase(scheme(request, trustedCsv)) ? 443 : 80;
            }
        }
        // R1.3 ④：直连/无转发头才回退容器本地端口
        return request.getServerPort();
    }

    /** 从 Host 值取显式 :port（仅数字 1-65535）；支持 "[::1]:8443" 与 "name:8443"。 */
    static Integer explicitPort(String host) {
        if (host == null || host.isEmpty()) {
            return null;
        }
        String portPart = null;
        if (host.startsWith("[")) {
            int close = host.indexOf(']');
            if (close <= 1) {
                return null;
            }
            if (close + 1 < host.length()) {
                if (host.charAt(close + 1) != ':') {
                    return null;
                }
                portPart = host.substring(close + 2);
            }
        } else {
            int colon = host.lastIndexOf(':');
            if (colon > 0 && host.indexOf(':') == colon) {
                portPart = host.substring(colon + 1);
            }
        }
        if (portPart == null || !portPart.matches("[0-9]{1,5}")) {
            return null;
        }
        try {
            int p = Integer.parseInt(portPart);
            return p >= 1 && p <= 65535 ? p : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
