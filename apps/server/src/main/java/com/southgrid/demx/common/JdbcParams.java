package com.southgrid.demx.common;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.StringJoiner;

/**
 * DM8 JDBC 连接参数（URL query）白名单校验。W0-B 返工（2026-12-18）新增。
 *
 * <p>历史实现把用户输入的 connectParams 原样拼进 JDBC URL。现只接受
 * {@code key=value} 对（& 分隔，允许前导 ?），key 必须在下面的白名单内、value 只允许
 * 字母数字与少量安全符号；不符合时抛 400 INVALID_CONNECT_PARAMS。白名单故意不含
 * 文件路径、日志、加解密库等驱动参数，输出也保留用户原始 key 大小写（仅比较时忽略大小写）。
 * 2026-12-18 复审：修正 loginEncrypt 拼写；timeout 必须为 1..3600000 的整数；
 * loginMode/loginEncrypt/autoCommit/columnNameUpperCase 仅接受 0/1/true/false；
 * compatibleMode 仅接受 0..4；schema/appName/timezone 按各自字符集与长度限制。
 */
public final class JdbcParams {
    public static final int MAX_LENGTH = 500;
    private static final int MAX_PAIRS = 16;
    private static final Set<String> ALLOWED_KEYS = Set.of(
        "connecttimeout", "sockettimeout", "loginmode", "loginencrypt", "compatiblemode",
        "schema", "appname", "autocommit", "columnnameuppercase", "timezone", "time_zone");
    private static final java.util.regex.Pattern KEY = java.util.regex.Pattern.compile("[A-Za-z][A-Za-z0-9_]{0,39}");
    private static final java.util.regex.Pattern VALUE = java.util.regex.Pattern.compile("[A-Za-z0-9_.:+\\-/]{1,128}");

    private JdbcParams() {
    }

    /**
     * 校验并规范化 connectParams。null/空白返回 ""（无参数）。失败抛 ApiException(400, INVALID_CONNECT_PARAMS)。
     */
    public static String normalize(String raw) {
        if (raw == null) {
            return "";
        }
        String p = raw.trim();
        if (p.startsWith("?") || p.startsWith("&")) {
            p = p.substring(1).trim();
        }
        if (p.isEmpty()) {
            return "";
        }
        if (p.length() > MAX_LENGTH) {
            throw invalid("连接参数过长（最多 " + MAX_LENGTH + " 字符）");
        }
        String[] pairs = p.split("&", -1);
        if (pairs.length > MAX_PAIRS) {
            throw invalid("连接参数过多（最多 " + MAX_PAIRS + " 个）");
        }
        Map<String, String> seen = new LinkedHashMap<>();
        StringJoiner out = new StringJoiner("&");
        for (String pair : pairs) {
            int eq = pair.indexOf('=');
            if (eq <= 0 || eq != pair.lastIndexOf('=')) {
                throw invalid("连接参数必须是 key=value 形式，多个用 & 分隔");
            }
            String key = pair.substring(0, eq).trim();
            String value = pair.substring(eq + 1).trim();
            if (!KEY.matcher(key).matches() || !ALLOWED_KEYS.contains(key.toLowerCase(Locale.ROOT))) {
                throw invalid("不支持的连接参数: " + key);
            }
            if (!VALUE.matcher(value).matches()) {
                throw invalid("连接参数值不合法: " + key);
            }
            String lower = key.toLowerCase(Locale.ROOT);
            validateValue(lower, key, value);
            if (seen.put(lower, value) != null) {
                throw invalid("连接参数重复: " + key);
            }
            out.add(key + "=" + value);
        }
        return out.toString();
    }

    private static void validateValue(String lowerKey, String key, String value) {
        switch (lowerKey) {
            case "connecttimeout":
            case "sockettimeout": {
                long n;
                try {
                    n = Long.parseLong(value);
                } catch (NumberFormatException e) {
                    throw invalid(key + " 必须是整数毫秒（1-3600000）");
                }
                if (n < 1 || n > 3_600_000L) {
                    throw invalid(key + " 必须在 1-3600000 毫秒之间");
                }
                break;
            }
            case "loginmode":
            case "loginencrypt":
            case "autocommit":
            case "columnnameuppercase":
                if (!value.matches("(?i)0|1|true|false")) {
                    throw invalid(key + " 只允许 0/1/true/false");
                }
                break;
            case "compatiblemode":
                if (!value.matches("[0-4]")) {
                    throw invalid(key + " 只允许 0-4");
                }
                break;
            case "schema":
                if (!value.matches("[A-Za-z_][A-Za-z0-9_$#]{0,127}")) {
                    throw invalid(key + " 不是合法的模式名");
                }
                break;
            case "appname":
                if (!value.matches("[A-Za-z0-9_.-]{1,128}")) {
                    throw invalid(key + " 字符不合法");
                }
                break;
            case "timezone":
            case "time_zone":
                if (!value.matches("[A-Za-z0-9_+/-]{1,64}")) {
                    throw invalid(key + " 字符不合法");
                }
                break;
            default:
                throw invalid("不支持的连接参数: " + key);
        }
    }

    /** 两个 connectParams 是否语义等价（忽略 key 大小写、前后空白/前导 ?，value 大小写敏感）。 */
    public static boolean equivalent(String a, String b) {
        Map<String, String> ma = parseForCompare(a);
        Map<String, String> mb = parseForCompare(b);
        return ma.equals(mb);
    }

    private static Map<String, String> parseForCompare(String raw) {
        Map<String, String> map = new LinkedHashMap<>();
        if (raw == null) {
            return map;
        }
        String p = raw.trim();
        if (p.startsWith("?") || p.startsWith("&")) {
            p = p.substring(1).trim();
        }
        if (p.isEmpty()) {
            return map;
        }
        for (String pair : p.split("&", -1)) {
            int eq = pair.indexOf('=');
            if (eq <= 0) {
                continue;
            }
            map.put(pair.substring(0, eq).trim().toLowerCase(Locale.ROOT), pair.substring(eq + 1).trim());
        }
        return map;
    }

    private static ApiException invalid(String message) {
        return ApiException.badRequest("INVALID_CONNECT_PARAMS", message);
    }
}
