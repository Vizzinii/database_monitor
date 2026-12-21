package com.southgrid.demx.service;

import com.southgrid.demx.common.ApiException;
import com.southgrid.demx.common.HostValidator;
import com.southgrid.demx.common.JdbcParams;
import com.southgrid.demx.common.SqlReadOnlyGate;
import com.southgrid.demx.common.TimeService;
import com.southgrid.demx.config.CryptoService;
import com.southgrid.demx.model.Models.Credential;
import com.southgrid.demx.model.Models.DbInstance;
import com.southgrid.demx.store.ConfigStore;
import java.io.Reader;
import java.sql.Clob;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * W3.2/W3.4 中心直连数据库的受控只读查询执行器。
 *
 * <p>复用 W0-B {@link DirectDbTester} 的口令解密、HostValidator/JdbcParams 白名单与超时口径：
 * 口令仅在内存中建立连接，不写日志/结果；只允许单条 SELECT/WITH 只读语句；限制超时、行数与单元格长度。
 * 每次调用都新建连接并立即关闭，不在线程间共享连接。</p>
 */
@Service
public class DirectQueryExecutor {
    private static final Logger log = LoggerFactory.getLogger(DirectQueryExecutor.class);
    public static final int MAX_ROWS_HARD = 2000;
    public static final int MAX_CELL_CHARS = 2000;

    public record QueryResult(boolean ok, List<String> columns, List<List<String>> rows, boolean truncated,
                              long elapsedMs, String errorText) {
    }

    private final ConfigStore configs;
    private final CryptoService crypto;
    private final TimeService times;

    public DirectQueryExecutor(ConfigStore configs, CryptoService crypto, TimeService times) {
        this.configs = configs;
        this.crypto = crypto;
        this.times = times;
    }

    /**
     * R1.2：统一词法门禁（与 Agent SqlReadOnlyGate 同一规则）——注释替换成空格、字符串/标识符内容遮蔽、
     * 未闭合拒绝、单条 SELECT/WITH、拒绝 FOR UPDATE 与 SELECT … INTO；返回值是去掉注释后的安全单语句。
     */
    public static String requireReadOnlySql(String sql, String fieldName) {
        SqlReadOnlyGate.Result r = SqlReadOnlyGate.inspect(sql);
        if (!r.ok()) {
            String name = fieldName == null ? "sql" : fieldName;
            String msg = r.error();
            if ("SQL 不能为空".equals(msg)) {
                throw ApiException.badRequest(name + " 不能为空");
            }
            throw ApiException.badRequest(msg);
        }
        return r.statement();
    }

    public QueryResult query(long dbInstanceId, String sql, int timeoutMs, int maxRows) {
        DbInstance db = configs.findDb(dbInstanceId);
        if (db == null) {
            throw ApiException.notFound("数据库监控对象不存在: " + dbInstanceId);
        }
        Credential cred = configs.findCredential(dbInstanceId);
        if (cred == null) {
            throw ApiException.badRequest("数据库实例没有保存凭据，无法直连查询: " + dbInstanceId);
        }
        String statement = requireReadOnlySql(sql, "sql");
        String host = HostValidator.require(db.host(), "host");
        String connectParams = JdbcParams.normalize(db.connectParams());
        String url = DirectDbTester.jdbcUrl(host, db.port(), connectParams);
        long start = System.nanoTime();
        try {
            Class.forName("dm.jdbc.driver.DmDriver");
            try (Connection conn = DriverManager.getConnection(url, cred.username(),
                crypto.decryptPurpose(CryptoService.PURPOSE_DB_CREDENTIAL, cred.passwordEnc()))) {
                try {
                    conn.setReadOnly(true);
                } catch (SQLException | RuntimeException ignored) {
                    // 某些 DM 驱动版本不支持 setReadOnly；已通过 SQL 白名单保证只读。
                }
                try (Statement st = conn.createStatement()) {
                    st.setQueryTimeout(Math.max(1, (timeoutMs + 999) / 1000));
                    // W3 审计整改 P1：maxRows 必须钳位到硬上限，不能信任调用方传入较大值。
                    int effectiveMax = Math.max(1, Math.min(maxRows <= 0 ? MAX_ROWS_HARD : maxRows, MAX_ROWS_HARD));
                    try {
                        st.setMaxRows(effectiveMax + 1);
                    } catch (SQLException ignored) {
                    }
                    try (ResultSet rs = st.executeQuery(statement)) {
                        ResultSetMetaData md = rs.getMetaData();
                        int cols = md.getColumnCount();
                        List<String> columns = new ArrayList<>();
                        for (int i = 1; i <= cols; i++) {
                            columns.add(md.getColumnLabel(i));
                        }
                        List<List<String>> rows = new ArrayList<>();
                        boolean truncated = false;
                        while (rs.next()) {
                            if (rows.size() >= effectiveMax) {
                                truncated = true;
                                break;
                            }
                            List<String> row = new ArrayList<>(cols);
                            for (int i = 1; i <= cols; i++) {
                                row.add(cell(rs, i));
                            }
                            rows.add(row);
                        }
                        long ms = (System.nanoTime() - start) / 1_000_000L;
                        return new QueryResult(true, columns, rows, truncated, ms, null);
                    }
                }
            }
        } catch (SQLException | ClassNotFoundException | RuntimeException e) {
            long ms = (System.nanoTime() - start) / 1_000_000L;
            String msg = safeError(e);
            log.info("Direct query failed dbInstanceId={} elapsedMs={} error={}", dbInstanceId, ms, msg);
            return new QueryResult(false, List.of(), List.of(), false, ms, msg);
        }
    }

    private static String cell(ResultSet rs, int i) throws SQLException {
        Object v = rs.getObject(i);
        if (v == null) {
            return null;
        }
        String s;
        if (v instanceof Clob clob) {
            try (Reader reader = clob.getCharacterStream()) {
                char[] buf = new char[Math.min(MAX_CELL_CHARS, 4000)];
                int n = reader.read(buf);
                s = n <= 0 ? "" : new String(buf, 0, n);
            } catch (Exception e) {
                s = String.valueOf(v);
            }
        } else {
            s = String.valueOf(v);
        }
        return s.length() > MAX_CELL_CHARS ? s.substring(0, MAX_CELL_CHARS) + "…" : s;
    }

    private static String safeError(Throwable e) {
        String s = redact(e.getMessage() == null || e.getMessage().isBlank()
            ? e.getClass().getSimpleName() : e.getMessage());
        Throwable c = e.getCause();
        if (c != null && c.getMessage() != null && !s.contains(c.getMessage())) {
            // W3 审计整改 P1：cause 消息也必须先脱敏再拼接（此前在脱敏之后拼接未脱敏的 cause）。
            s = c.getClass().getSimpleName() + ": " + redact(c.getMessage()) + " | " + s;
        }
        return s.length() > 1500 ? s.substring(0, 1500) : s;
    }

    private static String redact(String raw) {
        String s = raw == null ? "" : raw;
        s = s.replaceAll("(?i)(password|pwd|口令)\\s*[=:]\\s*\\S+", "$1=***");
        s = s.replaceAll("[\\r\\n]+", " ");
        return s;
    }

    /** 把查询结果转为可读文本摘要（给批量执行/自定义监控结果用；限制长度）。 */
    public static String renderText(QueryResult r, int maxChars) {
        if (!r.ok()) {
            return null;
        }
        StringBuilder sb = new StringBuilder();
        sb.append(String.join(" | ", r.columns())).append("\n");
        for (List<String> row : r.rows()) {
            List<String> safe = new ArrayList<>(row.size());
            for (String c : row) {
                safe.add(c == null ? "NULL" : c.replace("\n", " ").replace("|", "/"));
            }
            sb.append(String.join(" | ", safe)).append("\n");
            if (sb.length() > maxChars) {
                break;
            }
        }
        if (r.truncated()) {
            sb.append("(结果已截断)");
        }
        String out = sb.toString();
        return out.length() > maxChars ? out.substring(0, maxChars) : out;
    }

    /** 首行首列（数值型可 parse 时返回）。 */
    public static Double firstNumber(QueryResult r) {
        if (r == null || !r.ok() || r.rows().isEmpty() || r.rows().get(0).isEmpty()) {
            return null;
        }
        String v = r.rows().get(0).get(0);
        if (v == null) {
            return null;
        }
        try {
            return Double.parseDouble(v.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    public static String normalizeType(String t) {
        return t == null ? "" : t.trim().toUpperCase(Locale.ROOT);
    }
}
