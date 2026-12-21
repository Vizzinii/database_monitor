package com.southgrid.demx.common;

import java.util.ArrayList;
import java.util.List;

/**
 * 极简 SQL 脚本切分：忽略 -- 行注释与 / * * / 块注释，按引号外的分号切分。
 * R1.2：注释替换成一个空格（不能直接删除，否则 {@code FOR/*x*}{@code /UPDATE} 会粘成一个词绕过门禁）；
 * 单引号字符串与双引号标识符中的分号、{@code ''}/{@code ""} 转义保持原样。
 */
public final class SqlScript {
    private SqlScript() {
    }

    public static List<String> split(String sql) {
        List<String> statements = new ArrayList<>();
        if (sql == null) {
            return statements;
        }
        StringBuilder current = new StringBuilder();
        boolean inSingle = false;
        boolean inDouble = false;
        boolean inLineComment = false;
        boolean inBlockComment = false;
        int n = sql.length();
        for (int i = 0; i < n; i++) {
            char c = sql.charAt(i);
            char next = i + 1 < n ? sql.charAt(i + 1) : '\0';
            if (inLineComment) {
                if (c == '\n') {
                    inLineComment = false;
                    current.append('\n');
                }
                continue;
            }
            if (inBlockComment) {
                if (c == '*' && next == '/') {
                    inBlockComment = false;
                    i++;
                }
                continue;
            }
            if (!inSingle && !inDouble) {
                if (c == '-' && next == '-') {
                    inLineComment = true;
                    current.append(' ');
                    i++;
                    continue;
                }
                if (c == '/' && next == '*') {
                    inBlockComment = true;
                    current.append(' ');
                    i++;
                    continue;
                }
            }
            if (c == '\'' && !inDouble) {
                if (inSingle && next == '\'') {
                    current.append(c).append(next);
                    i++;
                    continue;
                }
                inSingle = !inSingle;
                current.append(c);
                continue;
            }
            if (c == '"' && !inSingle) {
                if (inDouble && next == '"') {
                    current.append(c).append(next);
                    i++;
                    continue;
                }
                inDouble = !inDouble;
                current.append(c);
                continue;
            }
            if (c == ';' && !inSingle && !inDouble) {
                String stmt = current.toString().trim();
                if (!stmt.isEmpty()) {
                    statements.add(stmt);
                }
                current.setLength(0);
                continue;
            }
            current.append(c);
        }
        String last = current.toString().trim();
        if (!last.isEmpty()) {
            statements.add(last);
        }
        return statements;
    }

    /** 用于错误信息里提示是第几条语句，不泄露完整 SQL。 */
    public static String firstLine(String statement) {
        String s = statement.strip();
        int idx = s.indexOf('\n');
        return idx < 0 ? s : s.substring(0, idx);
    }
}
