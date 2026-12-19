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
        String lower = s.toLowerCase();
        if (!(lower.startsWith("select") || lower.startsWith("with") || lower.startsWith("--") || lower.startsWith("/*"))) {
            return new Execution("FAILED", null, null, "仅允许只读 SELECT/WITH 查询", System.currentTimeMillis() - t0);
        }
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

    /** 脚本执行：/bin/sh -c <script>；超时 kill；stdout/stderr 上限 3000 字符。 */
    static Execution executeScript(String script, int timeoutMs, long startedAt) {
        long t0 = System.currentTimeMillis();
        Process proc = null;
        try {
            ProcessBuilder pb = new ProcessBuilder("/bin/sh", "-c", script);
            pb.redirectErrorStream(false);
            proc = pb.start();
            proc.getOutputStream().close();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            ByteArrayOutputStream err = new ByteArrayOutputStream();
            Thread to = pump(proc.getInputStream(), out);
            Thread te = pump(proc.getErrorStream(), err);
            boolean finished = proc.waitFor(Math.max(100, timeoutMs), TimeUnit.MILLISECONDS);
            if (!finished) {
                proc.destroyForcibly();
                proc.waitFor(2, TimeUnit.SECONDS);
                return new Execution("TIMEOUT", null, truncate(out.toString(StandardCharsets.UTF_8)),
                    "脚本执行超时（" + timeoutMs + "ms）", System.currentTimeMillis() - t0);
            }
            to.join(500);
            te.join(500);
            int exit = proc.exitValue();
            String so = truncate(out.toString(StandardCharsets.UTF_8));
            String se = truncate(err.toString(StandardCharsets.UTF_8));
            if (exit == 0) {
                String firstLine = so.isEmpty() ? null : so.split("\n", 2)[0].trim();
                return new Execution("SUCCESS", parseNumber(firstLine), so, null, System.currentTimeMillis() - t0);
            }
            return new Execution("FAILED", null, so, "exit=" + exit + (se.isEmpty() ? "" : " " + se),
                System.currentTimeMillis() - t0);
        } catch (Exception e) {
            if (proc != null) {
                try {
                    proc.destroyForcibly();
                } catch (RuntimeException ignored) {
                }
            }
            String msg = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            return new Execution("FAILED", null, null, msg.length() > 500 ? msg.substring(0, 500) : msg,
                System.currentTimeMillis() - t0);
        }
    }

    private static Thread pump(InputStream in, ByteArrayOutputStream out) {
        Thread t = new Thread(() -> {
            byte[] buf = new byte[4096];
            try (InputStream is = in) {
                int n;
                while ((n = is.read(buf)) > 0) {
                    int room = MAX_RAW - out.size();
                    if (room > 0) {
                        out.write(buf, 0, Math.min(n, room));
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
