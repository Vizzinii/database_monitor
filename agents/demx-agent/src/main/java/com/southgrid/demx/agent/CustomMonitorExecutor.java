package com.southgrid.demx.agent;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * W3.3 自定义监控本地执行器：SQL 用平台下发的数据库凭据在同机 JDBC 执行（只读单条 SELECT/WITH），
 * SCRIPT 用 /bin/sh 在本机执行业务脚本（平台侧须先开启 agent_script_enabled）。两者都有超时与输出上限，
 * 执行结果由 AgentMain 通过 /agent/custom-results 专用端点回传（非命令表）。
 */
final class CustomMonitorExecutor {
    static final int MAX_OUTPUT_CHARS = 3000;
    private static final int MAX_RAW = 64 * 1024;

    private CustomMonitorExecutor() {
    }

    record Execution(String status, Double value, String resultText, String errorText, long elapsedMs) {
    }

    static Execution executeSql(DbCollector.DbTarget target, String sql, int timeoutMs, long startedAt) {
        long t0 = System.currentTimeMillis();
        String s = sql == null ? "" : sql.trim();
        // W3 审计整改 P0-3：与平台 DirectQueryExecutor 对齐——去掉前导注释后再判断，单条 SELECT/WITH，
        // 并拒绝 FOR UPDATE / SELECT ... INTO（此前 startsWith("--") 直接放行可被注释绕过）。
        String gateError = readOnlyGate(s);
        if (gateError != null) {
            return new Execution("FAILED", null, null, gateError, System.currentTimeMillis() - t0);
        }
        s = stripLeadingComments(s);
        try {
            Class.forName("dm.jdbc.driver.DmDriver");
            DriverManager.setLoginTimeout(5);
            try (Connection conn = DriverManager.getConnection(target.jdbcUrl(), target.username(), target.password());
                 Statement st = conn.createStatement()) {
                st.setQueryTimeout(Math.max(1, (timeoutMs + 999) / 1000));
                try {
                    st.setMaxRows(100);
                } catch (RuntimeException ignored) {
                }
                try (ResultSet rs = st.executeQuery(s)) {
                    int cols = rs.getMetaData().getColumnCount();
                    StringBuilder sb = new StringBuilder();
                    Double numeric = null;
                    boolean first = true;
                    int rows = 0;
                    while (rs.next() && rows < 100) {
                        Object v = cols >= 1 ? rs.getObject(1) : null;
                        if (first) {
                            String firstVal = v == null ? null : String.valueOf(v);
                            numeric = parseNumber(firstVal);
                            first = false;
                        }
                        if (sb.length() < MAX_OUTPUT_CHARS) {
                            for (int i = 1; i <= cols; i++) {
                                if (i > 1) {
                                    sb.append(" | ");
                                }
                                Object cell = rs.getObject(i);
                                sb.append(cell == null ? "NULL" : String.valueOf(cell));
                            }
                            sb.append('\n');
                        }
                        rows++;
                    }
                    String text = sb.length() > MAX_OUTPUT_CHARS ? sb.substring(0, MAX_OUTPUT_CHARS) : sb.toString();
                    return new Execution("SUCCESS", numeric, text, null, System.currentTimeMillis() - t0);
                }
            }
        } catch (Exception e) {
            String msg = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            if (msg.length() > 500) {
                msg = msg.substring(0, 500);
            }
            return new Execution("FAILED", null, null, msg, System.currentTimeMillis() - t0);
        }
    }

    /** 去掉前导 SQL 注释（-- 行注释、块注释）。 */
    static String stripLeadingComments(String sql) {
        String s = sql == null ? "" : sql.trim();
        for (int i = 0; i < 20; i++) {
            if (s.startsWith("--")) {
                int nl = s.indexOf('\n');
                if (nl < 0) {
                    return "";
                }
                s = s.substring(nl + 1).trim();
            } else if (s.startsWith("/*")) {
                int e = s.indexOf("*/");
                if (e < 0) {
                    return "";
                }
                s = s.substring(e + 2).trim();
            } else {
                break;
            }
        }
        return s;
    }

    /** 返回校验错误文本；null 表示通过（仅单条只读 SELECT/WITH，不含 FOR UPDATE / INTO）。 */
    static String readOnlyGate(String sql) {
        if (sql == null || sql.isBlank()) {
            return "SQL 不能为空";
        }
        String s = stripLeadingComments(sql);
        if (s.isEmpty()) {
            return "SQL 不能为空";
        }
        String lower = s.toLowerCase(java.util.Locale.ROOT);
        if (!(lower.startsWith("select") || lower.startsWith("with"))) {
            return "仅允许只读 SELECT/WITH 查询";
        }
        if (lower.matches("(?s).*\\bfor\\s+update\\b.*")) {
            return "只读查询不允许 FOR UPDATE";
        }
        if (lower.matches("(?s).*\\binto\\b.*")) {
            return "只读查询不允许 SELECT ... INTO";
        }
        if (hasMultipleStatements(s)) {
            return "只允许单条 SQL 语句";
        }
        return null;
    }

    /** 引号感知的简单语句计数：忽略 '-' '-' 行注释与 '/*' 块注释中的分号；多于 1 条非空语句为违规。 */
    static boolean hasMultipleStatements(String s) {
        int count = 0;
        boolean has = false;
        boolean single = false;
        boolean dquote = false;
        boolean lineComment = false;
        boolean blockComment = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            char n = i + 1 < s.length() ? s.charAt(i + 1) : 0;
            if (lineComment) {
                if (c == '\n') {
                    lineComment = false;
                }
                continue;
            }
            if (blockComment) {
                if (c == '*' && n == '/') {
                    blockComment = false;
                    i++;
                }
                continue;
            }
            if (!single && !dquote) {
                if (c == '-' && n == '-') {
                    lineComment = true;
                    i++;
                    continue;
                }
                if (c == '/' && n == '*') {
                    blockComment = true;
                    i++;
                    continue;
                }
            }
            if (c == '\'' && !dquote) {
                if (single && n == '\'') { // SQL 转义 ''
                    i++;
                    continue;
                }
                single = !single;
                has = true;
                continue;
            }
            if (c == '"' && !single) {
                dquote = !dquote;
                has = true;
                continue;
            }
            if (c == ';' && !single && !dquote) {
                if (has) {
                    count++;
                }
                has = false;
                continue;
            }
            if (!Character.isWhitespace(c)) {
                has = true;
            }
        }
        if (has) {
            count++;
        }
        return count > 1;
    }

    /** 脚本执行：/bin/sh -c <script>；最小环境变量；超时杀进程树；stdout/stderr 上限 3000 字符。 */
    static Execution executeScript(String script, int timeoutMs, long startedAt) {
        long t0 = System.currentTimeMillis();
        // W4.4：Windows 上不执行 /bin/sh（明确不支持，避免 ProcessBuilder 抛异常）；Linux 行为不变。
        if (HostFacts.isWindows()) {
            return new Execution("FAILED", null, null,
                "SCRIPT_UNSUPPORTED_ON_WINDOWS: Windows Agent 不支持 /bin/sh 脚本执行（SCRIPT 自定义监控不可用）",
                System.currentTimeMillis() - t0);
        }
        Process proc = null;
        try {
            ProcessBuilder pb = new ProcessBuilder("/bin/sh", "-c", script);
            pb.redirectErrorStream(false);
            // W3 审计整改 P1：最小化环境变量，避免把 Agent 环境中的密钥/凭据透传给业务脚本。
            pb.environment().clear();
            pb.environment().put("PATH", "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin");
            pb.environment().put("LANG", "C.UTF-8");
            String home = System.getProperty("user.home");
            if (home != null) {
                pb.environment().put("HOME", home);
            }
            proc = pb.start();
            proc.getOutputStream().close();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            ByteArrayOutputStream err = new ByteArrayOutputStream();
            Thread to = pump(proc.getInputStream(), out);
            Thread te = pump(proc.getErrorStream(), err);
            boolean finished = proc.waitFor(Math.max(100, timeoutMs), TimeUnit.MILLISECONDS);
            if (!finished) {
                // W3 审计整改 P1：杀整棵进程树（只 destroy /bin/sh 会留下被它启动的子进程）。
                killTree(proc);
                proc.waitFor(2, TimeUnit.SECONDS);
                to.join(300);
                te.join(300);
                String partial;
                synchronized (out) {
                    partial = out.toString(StandardCharsets.UTF_8);
                }
                return new Execution("TIMEOUT", null, truncate(partial),
                    "脚本执行超时（" + timeoutMs + "ms）", System.currentTimeMillis() - t0);
            }
            to.join(500);
            te.join(500);
            int exit = proc.exitValue();
            String so;
            String se;
            synchronized (out) {
                so = truncate(out.toString(StandardCharsets.UTF_8));
            }
            synchronized (err) {
                se = truncate(err.toString(StandardCharsets.UTF_8));
            }
            if (exit == 0) {
                String firstLine = so.isEmpty() ? null : so.split("\n", 2)[0].trim();
                return new Execution("SUCCESS", parseNumber(firstLine), so, null, System.currentTimeMillis() - t0);
            }
            return new Execution("FAILED", null, so, "exit=" + exit + (se.isEmpty() ? "" : " " + se),
                System.currentTimeMillis() - t0);
        } catch (Exception e) {
            if (proc != null) {
                killTree(proc);
            }
            String msg = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            return new Execution("FAILED", null, null, msg.length() > 500 ? msg.substring(0, 500) : msg,
                System.currentTimeMillis() - t0);
        }
    }

    private static void killTree(Process proc) {
        try {
            proc.toHandle().descendants().forEach(ProcessHandle::destroyForcibly);
        } catch (RuntimeException ignored) {
        }
        try {
            proc.destroyForcibly();
        } catch (RuntimeException ignored) {
        }
    }

    private static Thread pump(InputStream in, ByteArrayOutputStream out) {
        Thread t = new Thread(() -> {
            byte[] buf = new byte[4096];
            try (InputStream is = in) {
                int n;
                while ((n = is.read(buf)) > 0) {
                    synchronized (out) {
                        int room = MAX_RAW - out.size();
                        if (room > 0) {
                            out.write(buf, 0, Math.min(n, room));
                        }
                    }
                }
            } catch (Exception ignored) {
            }
        });
        t.setDaemon(true);
        t.start();
        return t;
    }

    private static String truncate(String s) {
        if (s == null) {
            return null;
        }
        return s.length() <= MAX_OUTPUT_CHARS ? s : s.substring(0, MAX_OUTPUT_CHARS);
    }

    static Double parseNumber(String s) {
        if (s == null) {
            return null;
        }
        try {
            return Double.parseDouble(s.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }
}