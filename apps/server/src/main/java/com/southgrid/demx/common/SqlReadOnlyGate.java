package com.southgrid.demx.common;

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * R1.2 只读 SQL 词法门禁（服务端与 Agent 使用同一套规则；Agent 侧为
 * {@code com.southgrid.demx.agent.SqlReadOnlyGate}，逻辑逐行镜像，改一处必须同步另一处）。
 *
 * <p>扫描一遍输入：{@code --} 行注释和 {@code /*…*}{@code /} 块注释替换成一个空格，
 * 单引号字符串（含 {@code ''}）与双引号标识符（含 {@code ""}）的内容在“分析文本”中被遮掉；
 * 未闭合的注释/字符串/标识符直接拒绝。分析文本用于只读判定，返回的 statement 是去掉注释但
 * <b>保留原始字面量</b> 的文本，供 JDBC 实际执行。只允许单条 SELECT/WITH，拒绝 FOR UPDATE
 * 与 SELECT … INTO；字面量/别名中出现 into、分号、for update 等不误拒。</p>
 */
public final class SqlReadOnlyGate {
    public static final int MAX_LENGTH = 20000;
    private static final Pattern START_READ_ONLY = Pattern.compile("(?is)^\\s*(select|with)\\b");
    private static final Pattern FOR_UPDATE = Pattern.compile("(?is)\\bfor\\s+update\\b");
    private static final Pattern SELECT_OR_INTO = Pattern.compile("(?is)\\b(select|into)\\b");

    private SqlReadOnlyGate() {
    }

    /** 门禁结果：error 为 null 时 statement 是可执行的安全单语句。 */
    public record Result(String statement, String error) {
        public boolean ok() {
            return error == null;
        }
    }

    private record Scan(String cleaned, String masked) {
    }

    private static Result rejected(String message) {
        return new Result(null, message);
    }

    private static void appendSpace(StringBuilder cleaned, StringBuilder masked) {
        cleaned.append(' ');
        masked.append(' ');
    }

    /** 单遍词法扫描；cleaned 保留引号内原文，masked 把字符串/标识符内容替换为空格。 */
    private static Scan scan(String sql) {
        StringBuilder cleaned = new StringBuilder(sql.length());
        StringBuilder masked = new StringBuilder(sql.length());
        int n = sql.length();
        int i = 0;
        while (i < n) {
            char c = sql.charAt(i);
            char next = i + 1 < n ? sql.charAt(i + 1) : '\0';
            if (c == '-' && next == '-') {
                // 行注释：替换成一个空格（保留行尾换行，不影响后续行号/空白分隔）
                appendSpace(cleaned, masked);
                i += 2;
                while (i < n && sql.charAt(i) != '\n' && sql.charAt(i) != '\r') {
                    i++;
                }
                continue;
            }
            if (c == '/' && next == '*') {
                int end = sql.indexOf("*/", i + 2);
                if (end < 0) {
                    return null;
                }
                // 块注释整体替换成一个空格；不能直接删除，否则 FOR/*x*/UPDATE 会粘成 FORUPDATE 绕过。
                appendSpace(cleaned, masked);
                i = end + 2;
                continue;
            }
            if (c == '\'' || c == '"') {
                char quote = c;
                cleaned.append(quote);
                masked.append(quote);
                i++;
                boolean closed = false;
                while (i < n) {
                    char d = sql.charAt(i);
                    if (d == quote) {
                        if (i + 1 < n && sql.charAt(i + 1) == quote) {
                            // SQL 转义：'' 或 ""，保留原样但分析文本不出现内容
                            cleaned.append(d).append(d);
                            masked.append(' ').append(' ');
                            i += 2;
                            continue;
                        }
                        cleaned.append(d);
                        masked.append(d);
                        i++;
                        closed = true;
                        break;
                    }
                    cleaned.append(d);
                    masked.append(Character.isWhitespace(d) ? d : ' ');
                    i++;
                }
                if (!closed) {
                    return null;
                }
                continue;
            }
            cleaned.append(c);
            masked.append(c);
            i++;
        }
        return new Scan(cleaned.toString(), masked.toString());
    }

    /** 只读门禁：返回 error（null=通过）与去掉注释后的可执行单语句。 */
    public static Result inspect(String sql) {
        if (sql == null || sql.isBlank()) {
            return rejected("SQL 不能为空");
        }
        if (sql.length() > MAX_LENGTH) {
            return rejected("SQL 文本过长（上限 " + MAX_LENGTH + " 字符）");
        }
        Scan scan = scan(sql);
        if (scan == null) {
            return rejected("SQL 含未闭合的注释、字符串或双引号标识符");
        }
        String masked = scan.masked();
        if (masked.isBlank()) {
            return rejected("SQL 不能为空");
        }
        if (!START_READ_ONLY.matcher(masked).find()) {
            return rejected("仅允许只读 SELECT/WITH 查询；DML/DDL/存储过程不在只读门禁范围");
        }
        if (FOR_UPDATE.matcher(masked).find()) {
            return rejected("只读查询不允许 FOR UPDATE");
        }
        boolean seenSelect = false;
        Matcher kw = SELECT_OR_INTO.matcher(masked);
        while (kw.find()) {
            if ("select".equalsIgnoreCase(kw.group(1))) {
                seenSelect = true;
            } else if (seenSelect) {
                return rejected("只读查询不允许 SELECT ... INTO");
            }
        }
        int semi = masked.indexOf(';');
        if (semi >= 0) {
            // 分号只允许是一个结尾；分析文本中引号内已是空格，因此此处分号一定是裸露的。
            for (int j = semi + 1; j < masked.length(); j++) {
                char ch = masked.charAt(j);
                if (!Character.isWhitespace(ch)) {
                    return rejected("只允许单条 SQL 语句");
                }
            }
            String statement = scan.cleaned().substring(0, semi).trim();
            if (statement.isEmpty()) {
                return rejected("SQL 不能为空");
            }
            return new Result(statement, null);
        }
        String statement = scan.cleaned().trim();
        if (statement.isEmpty()) {
            return rejected("SQL 不能为空");
        }
        return new Result(statement, null);
    }

    /** 方便只判断是否多条语句（引号/注释感知，与 inspect 同一词法规则）。 */
    public static boolean hasMultipleStatements(String sql) {
        if (sql == null) {
            return false;
        }
        Scan scan = scan(sql);
        if (scan == null) {
            return false;
        }
        String masked = scan.masked();
        int semi = masked.indexOf(';');
        if (semi < 0) {
            return false;
        }
        for (int j = semi + 1; j < masked.length(); j++) {
            if (!Character.isWhitespace(masked.charAt(j))) {
                return true;
            }
        }
        return false;
    }

    /** 去掉注释后的单条语句（调用前应已通过 inspect；未闭合时原样 trim 返回）。 */
    public static String cleanedStatement(String sql) {
        if (sql == null) {
            return "";
        }
        Scan scan = scan(sql);
        if (scan == null) {
            return sql.trim();
        }
        String masked = scan.masked();
        int semi = masked.indexOf(';');
        String cleaned = scan.cleaned();
        return (semi >= 0 ? cleaned.substring(0, semi) : cleaned).trim();
    }

    public static String lower(String s) {
        return s == null ? "" : s.toLowerCase(Locale.ROOT);
    }
}
