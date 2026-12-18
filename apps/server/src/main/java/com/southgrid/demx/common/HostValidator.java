package com.southgrid.demx.common;

import java.util.regex.Pattern;

/**
 * 数据库连接目标 host 的严格校验（2026-12-18 复审追加）。
 *
 * <p>历史实现只禁止空白字符，攻击者可在 host 中放入 {@code ?logDir=/tmp/x}
 * 之类的字符，直接改写 JDBC URL 的 query，绕过 {@link JdbcParams} 的白名单。
 * 这里只接受 IPv4 地址或 RFC-1123 形式的主机名（字母数字、连字符、点，标签不超过 63，
 * 总长不超过 253）；不接受 IPv6 字面量、端口、用户信息、路径、query、分号等任何 URL 元字符。
 *
 * 2026-12-18 复审二轮：拒绝“全数字/纯数字点分”的非 IPv4 形态
 * （999.999.999.999、0177.0.0.1 八进制写法、单个整数 2130706433），
 * 它们不是合法 IPv4，也不能当作主机名；host 字段（数据库连接地址）不支持 IPv6 字面量
 * （IpValidator 仍用于主机网络配置字段，两处语义不同，文档已写明）。
 */
public final class HostValidator {
    private static final Pattern LABEL = Pattern.compile("[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?");

    private HostValidator() {
    }

    public static boolean isValid(String host) {
        if (host == null) {
            return false;
        }
        String v = host.trim();
        if (v.isEmpty() || v.length() > 253) {
            return false;
        }
        // IPv4（不含冒号的纯 IP 字面量）
        if (v.indexOf(':') < 0 && IpValidator.isValid(v)) {
            return true;
        }
        // 主机名：不允许冒号/方括号/端口/参数/空白/编码字符
        if (v.endsWith(".") || v.startsWith(".")) {
            return false;
        }
        String[] labels = v.split("\\.", -1);
        boolean allNumeric = true;
        for (String label : labels) {
            if (!label.matches("[0-9]+")) {
                allNumeric = false;
                break;
            }
        }
        // 走到这里说明不是合法 IPv4（前面 isValid 已判过）；全数字点分/纯整数不是主机名
        if (allNumeric) {
            return false;
        }
        if (labels[labels.length - 1].matches("[0-9]+")) {
            // 顶级标签不能是全数字（与 RFC-1123 的常见实现一致，也挡住 0177.0.0.1 这类变体）
            return false;
        }
        for (String label : labels) {
            if (!LABEL.matcher(label).matches()) {
                return false;
            }
        }
        return true;
    }

    /** 校验失败抛 400 INVALID_HOST；返回裁剪后的值。 */
    public static String require(String host, String field) {
        if (!isValid(host)) {
            throw ApiException.badRequest("INVALID_HOST",
                field + " 必须是合法的 IPv4 地址或主机名（不能含端口、路径、参数、空白或 URL 特殊字符；不支持 IPv6 字面量）");
        }
        return host.trim();
    }
}
