package com.southgrid.demx.agent;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.Statement;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * W2.7 数据库深度结构化采集（DM8 实测视图，见 docs/metrics/w2-deep-metric-spec.md）。 
 * 每类一个独立 SQL/快照；失败只让该 KIND 记为 ERROR，不拖累其他类或指标采集。
 * 只读查询；每类行数有上限并设 queryTimeout。
 */
public final class AgentDeepCollector {
    public static final List<String> KINDS = List.of("SQL_STAT", "SQL_DETAIL", "INI", "INSTANCE_LOG",
        "BACKUP", "JOB");

    private static final Map<String, String> SQL = new LinkedHashMap<>();
    static {
        SQL.put("SQL_STAT", "SELECT * FROM (SELECT SQL_ID, SQL_TXT, EXEC_TIME, PARSE_CNT, EXEC_CPU, "
            + "LOGIC_READ_CNT, PHY_READ_CNT, START_TIME, END_TIME FROM V$SQL_STAT ORDER BY EXEC_TIME DESC) "
            + "WHERE ROWNUM <= 50");
        SQL.put("SQL_DETAIL", "SELECT * FROM (SELECT SESS_ID, SQL_ID, SQL_TEXT, EXEC_TIME, N_RUNS, FINISH_TIME "
            + "FROM V$LONG_EXEC_SQLS ORDER BY EXEC_TIME DESC) WHERE ROWNUM <= 50");
        SQL.put("INI", "SELECT PARA_NAME, PARA_VALUE, DEFAULT_VALUE, DESCRIPTION FROM V$DM_INI WHERE ROWNUM <= 1000");
        SQL.put("INSTANCE_LOG", "SELECT * FROM (SELECT SEQNO, LOG_TIME, LEVEL$, THREAD_NAME, TXT "
            + "FROM V$INSTANCE_LOG_HISTORY ORDER BY SEQNO DESC) WHERE ROWNUM <= 200");
        SQL.put("BACKUP", "SELECT * FROM (SELECT BACKUP_NAME, PATH, START_TIME, END_TIME, TYPE, STATUS, ERROR "
            + "FROM V$BACKUP_HISTORY ORDER BY START_TIME DESC) WHERE ROWNUM <= 100");
        SQL.put("JOB", "SELECT * FROM (SELECT JOBID, SID, FAILURES, LAST_DATE, THIS_DATE, INSTANCE "
            + "FROM V$JOBS_RUNNING) WHERE ROWNUM <= 100");
    }

    private final int queryTimeoutSec;

    public AgentDeepCollector() {
        this(10);
    }

    public AgentDeepCollector(int queryTimeoutSec) {
        this.queryTimeoutSec = queryTimeoutSec;
    }

    /** 对某个 DB 采集全部 KIND；每类独立 try/catch，返回可直接上报的 snapshots 列表。 */
    public List<Map<String, Object>> collect(DbCollector.DbTarget t) {
        List<Map<String, Object>> out = new ArrayList<>();
        Connection c;
        try {
            Class.forName("dm.jdbc.driver.DmDriver");
            // R2.3：移除全局 DriverManager.setLoginTimeout（会互扰其它连接）；超时走 jdbcUrl 的 connectTimeout/socketTimeout。
            // P1-6：统一走 DbTarget.jdbcUrl() —— 其中再次执行 validHost/端口校验与 connectParams 白名单 +
            // connectTimeout/socketTimeout 默认注入，不绕过 W0-B 复审加入的防护。
            c = DriverManager.getConnection(t.jdbcUrl(), t.username(), t.password());
        } catch (Exception e) {
            String msg = DbCollector.describe(e);
            for (String kind : KINDS) {
                out.add(errorSnapshot(t.dbInstanceId(), kind, msg));
            }
            return out;
        }
        try {
            for (String kind : KINDS) {
                List<Map<String, Object>> rows = new ArrayList<>();
                try (Statement st = c.createStatement()) {
                    st.setQueryTimeout(queryTimeoutSec);
                    try (ResultSet rs = st.executeQuery(SQL.get(kind))) {
                        rows = readRows(rs, kind);
                    }
                } catch (Exception e) {
                    out.add(errorSnapshot(t.dbInstanceId(), kind, DbCollector.describe(e)));
                    continue;
                }
                Map<String, Object> s = new LinkedHashMap<>();
                s.put("dbInstanceId", t.dbInstanceId());
                s.put("kind", kind);
                s.put("collectedAt", OffsetDateTime.now().format(DateTimeFormatter.ISO_OFFSET_DATE_TIME));
                s.put("status", "OK");
                s.put("rows", rows);
                out.add(s);
            }
        } finally {
            try {
                c.close();
            } catch (Exception ignored) {
            }
        }
        return out;
    }

    private static Map<String, Object> errorSnapshot(long dbId, String kind, String error) {
        Map<String, Object> s = new LinkedHashMap<>();
        s.put("dbInstanceId", dbId);
        s.put("kind", kind);
        s.put("collectedAt", OffsetDateTime.now().format(DateTimeFormatter.ISO_OFFSET_DATE_TIME));
        s.put("status", "ERROR");
        s.put("error", error == null ? "采集失败" : (error.length() > 1900 ? error.substring(0, 1900) : error));
        s.put("rows", List.of());
        return s;
    }

    private static List<Map<String, Object>> readRows(ResultSet rs, String kind) throws Exception {
        List<Map<String, Object>> rows = new ArrayList<>();
        ResultSetMetaData md = rs.getMetaData();
        int n = md.getColumnCount();
        while (rs.next()) {
            Map<String, Object> row = new LinkedHashMap<>();
            for (int i = 1; i <= n; i++) {
                String label = md.getColumnLabel(i).toUpperCase(java.util.Locale.ROOT);
                Object v = rs.getObject(i);
                if (v == null) {
                    row.put(label, null);
                } else if (v instanceof Number || v instanceof Boolean) {
                    row.put(label, v);
                } else {
                    String str = String.valueOf(v);
                    int max = "INI".equals(kind) ? 1000 : 2000;
                    row.put(label, str.length() > max ? str.substring(0, max) + "…" : str);
                }
            }
            rows.add(row);
            int limit = switch (kind) {
                case "SQL_STAT", "SQL_DETAIL" -> 50;
                case "INI" -> 1000;
                case "INSTANCE_LOG" -> 200;
                case "BACKUP", "JOB" -> 100;
                default -> 200;
            };
            if (rows.size() >= limit) {
                break;
            }
        }
        return rows;
    }
}
