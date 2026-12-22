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
        // R1.2：与服务端同一套词法门禁（注释替换为空格、字面量/标识符遮蔽、未闭合拒绝、单条只读）。
        SqlReadOnlyGate.Result gate = SqlReadOnlyGate.inspect(s);
        if (!gate.ok()) {
            return new Execution("FAILED", null, null, gate.error(), System.currentTimeMillis() - t0);
        }
        // 实际执行去掉注释后的安全单语句（保留原始字面量），不是只拿 setReadOnly 兜底。
        s = gate.statement();
        try {
            Class.forName("dm.jdbc.driver.DmDriver");
            // R2.3：移除全局 DriverManager.setLoginTimeout；超时走 jdbcUrl 参数。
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

    /** 返回校验错误文本；null 表示通过（与服务端 DirectQueryExecutor 使用同一词法规则）。 */
    static String readOnlyGate(String sql) {
        SqlReadOnlyGate.Result r = SqlReadOnlyGate.inspect(sql);
        return r.ok() ? null : r.error();
    }

    /** 引号/注释感知的语句计数（与 inspect 同一词法规则）。 */
    static boolean hasMultipleStatements(String s) {
        return SqlReadOnlyGate.hasMultipleStatements(s);
    }

    /** 脚本执行（自定义监控 SCRIPT）：委托 ScriptExecutor（argv 无 shell 拼接）；超时杀进程树；stdout 上限 3000 字符。 */
    static Execution executeScript(String script, int timeoutMs, long startedAt) {
        long t0 = System.currentTimeMillis();
        // W4.4：Windows 上不执行 /bin/sh（明确不支持，避免 ProcessBuilder 抛异常）；Linux 行为不变。
        if (HostFacts.isWindows()) {
            return new Execution("FAILED", null, null,
                "SCRIPT_UNSUPPORTED_ON_WINDOWS: Windows Agent 不支持 /bin/sh 脚本执行（SCRIPT 自定义监控不可用）",
                System.currentTimeMillis() - t0);
        }
        ScriptExecutor.Result r = ScriptExecutor.runScript(script, java.util.List.of(), null, java.util.Map.of(),
            timeoutMs, MAX_OUTPUT_CHARS);
        long elapsed = System.currentTimeMillis() - t0;
        if ("SUCCESS".equals(r.status())) {
            String so = r.stdout() == null ? "" : r.stdout();
            String firstLine = so.isEmpty() ? null : so.split("\n", 2)[0].trim();
            return new Execution("SUCCESS", parseNumber(firstLine), so, null, elapsed);
        }
        if ("TIMEOUT".equals(r.status())) {
            return new Execution("TIMEOUT", null, r.stdout() == null ? "" : r.stdout(),
                "脚本执行超时（" + timeoutMs + "ms）", elapsed);
        }
        String se = r.stderr() == null ? "" : r.stderr();
        return new Execution("FAILED", null, r.stdout() == null ? "" : r.stdout(),
            "exit=" + r.exitCode() + (se.isEmpty() ? "" : " " + se), elapsed);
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
