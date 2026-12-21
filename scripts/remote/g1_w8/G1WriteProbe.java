import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * G1（8KB 页 DM8 迁移实测）边界写入探针。
 *
 * 用途：在 HEAD 1e39447 的 V001–V020 已成功建立的 DEMX_W8 模式上，向真实的业务表/列写入
 * 指定字节长度的 JSON / 文本，记录成功/失败、DM8 错误码与原文，并定位每个列在当前行形状下的
 * 最大可写字节数。不修改任何表结构，不执行 DDL。
 *
 * 每个探针：INSERT -> COMMIT -> SELECT LENGTHB(col) 回读 -> DELETE -> COMMIT（成功时）；
 * 失败时 ROLLBACK。因此结束后不残留探针行。
 *
 * 用法：java -cp DmJdbcDriver.jar:. G1WriteProbe jdbc:dm://127.0.0.1:5248 DEMX_W8 /path/demx_w8.pass out_csv summary_txt
 */
public class G1WriteProbe {
    static final String ALPHA = "abcdefghijklmnopqrstuvwxyz0123456789-_";
    static final int SHIFT = 0x4e2d; // '中' (3 bytes in UTF-8)
    static final Timestamp NOW = new Timestamp(System.currentTimeMillis());
    static final Timestamp LATER = new Timestamp(NOW.getTime() + 3600_000L);

    static Connection conn;
    static PrintWriter csv;
    static PrintWriter console;
    static final List<String> summary = new ArrayList<>();
    static final Map<String, long[]> tableCountsBefore = new LinkedHashMap<>();
    static final Map<String, long[]> tableCountsAfter = new LinkedHashMap<>();
    static long seq = 0;
    static long nextId = 930000000001L;
    static int okCount = 0, failCount = 0, otherCount = 0;
    static int lineNo = 0;

    interface Binder {
        void bind(PreparedStatement ps, long id, String tag, String payload) throws SQLException;
    }

    static final class Scenario {
        String id, table, col, kind, how, sql, note;
        int declaredMax, minBytes;
        Binder binder;

        Scenario(String id, String table, String col, String kind, String how, int declaredMax, int minBytes,
                 String sql, String note, Binder binder) {
            this.id = id;
            this.table = table;
            this.col = col;
            this.kind = kind;
            this.how = how;
            this.declaredMax = declaredMax;
            this.minBytes = minBytes;
            this.sql = sql;
            this.note = note;
            this.binder = binder;
        }
    }

    static final class Attempt {
        long seq;
        String phase, scenario, table, column, kind;
        int requestedBytes, requestedChars;
        String outcome, stored, elapsed, errorClass = "", sqlState = "", vendorCode = "", errorMessage = "";
        String note = "";

        boolean ok() {
            return "OK".equals(outcome);
        }
    }

    static String asciiText(int bytes) {
        StringBuilder sb = new StringBuilder(bytes);
        for (int i = 0; i < bytes; i++) sb.append(ALPHA.charAt(i % ALPHA.length()));
        return sb.toString();
    }

    static String text(int bytes) {
        return asciiText(bytes);
    }

    static String json(int bytes) {
        if (bytes < 8) throw new IllegalArgumentException("JSON payload minimum is 8 bytes");
        return "{\"d\":\"" + asciiText(bytes - 8) + "\"}";
    }

    static String zhText(int bytes) {
        if (bytes % 3 != 0) throw new IllegalArgumentException("Chinese UTF-8 payload bytes must be a multiple of 3");
        StringBuilder sb = new StringBuilder(bytes / 3);
        for (int i = 0; i < bytes / 3; i++) sb.append((char) SHIFT);
        return sb.toString();
    }

    static String payload(String kind, int bytes) {
        switch (kind) {
            case "json": return json(bytes);
            case "text": return text(bytes);
            case "zh_text": return zhText(bytes);
            default: throw new IllegalArgumentException("unknown kind " + kind);
        }
    }

    static void ts(PreparedStatement ps, int idx, Timestamp value) throws SQLException {
        ps.setTimestamp(idx, value);
    }

    static void log(String s) {
        console.println(s);
    }

    static String oneLine(String s) {
        if (s == null) return "";
        return s.replace('\r', ' ').replace('\n', ' ').replace('\t', ' ').trim();
    }

    static String csvCell(String s) {
        if (s == null) s = "";
        if (s.indexOf(',') >= 0 || s.indexOf('"') >= 0 || s.indexOf('\n') >= 0 || s.indexOf('\r') >= 0) {
            return "\"" + s.replace("\"", "\"\"") + "\"";
        }
        return s;
    }

    static void writeCsv(Attempt a) {
        csv.println(++lineNo + "," + String.join(",",
            csvCell(a.phase), csvCell(a.scenario), csvCell(a.table), csvCell(a.column), csvCell(a.kind),
            "" + a.requestedBytes, "" + a.requestedChars, csvCell(a.outcome), csvCell(a.stored), csvCell(a.elapsed),
            csvCell(a.errorClass), csvCell(a.sqlState), csvCell(a.vendorCode), csvCell(a.errorMessage), csvCell(a.note)));
        csv.flush();
    }

    static Attempt attempt(Scenario s, String phase, int targetBytes, String note) {
        Attempt a = new Attempt();
        a.seq = ++seq;
        a.phase = phase;
        a.scenario = s.id;
        a.table = s.table;
        a.column = s.col;
        a.kind = s.kind;
        a.requestedBytes = targetBytes;
        a.note = note == null ? "" : note;
        String p = payload(s.kind, targetBytes);
        a.requestedChars = p.length();
        long id = nextId++;
        String tag = "G1" + id;
        long t0 = System.nanoTime();
        try {
            try { conn.rollback(); } catch (SQLException ignored) { }
            try (PreparedStatement ps = conn.prepareStatement(s.sql)) {
                s.binder.bind(ps, id, tag, p);
                int inserted = ps.executeUpdate();
                if (inserted != 1) throw new SQLException("unexpected update count " + inserted);
            }
            conn.commit();
            long stored = -1;
            try (PreparedStatement q = conn.prepareStatement("SELECT LENGTHB(" + s.col + ") FROM " + s.table + " WHERE ID=?")) {
                q.setLong(1, id);
                try (ResultSet rs = q.executeQuery()) {
                    if (!rs.next()) throw new SQLException("readback found no row for ID=" + id);
                    stored = rs.getLong(1);
                }
            }
            if (stored != targetBytes) {
                // A silent truncation would be a failure mode of its own; make it loud.
                throw new SQLException("TRUNCATION? stored LENGTHB=" + stored + " requested=" + targetBytes);
            }
            try (PreparedStatement d = conn.prepareStatement("DELETE FROM " + s.table + " WHERE ID=?")) {
                d.setLong(1, id);
                d.executeUpdate();
            }
            conn.commit();
            a.outcome = "OK";
            a.stored = "" + stored;
            a.elapsed = String.format(Locale.ROOT, "%.1f", (System.nanoTime() - t0) / 1_000_000.0);
            okCount++;
        } catch (SQLException e) {
            a.elapsed = String.format(Locale.ROOT, "%.1f", (System.nanoTime() - t0) / 1_000_000.0);
            a.errorClass = e.getClass().getName();
            a.sqlState = e.getSQLState() == null ? "" : e.getSQLState();
            a.vendorCode = "" + e.getErrorCode();
            a.errorMessage = oneLine(e.getMessage());
            if (e.getMessage() != null && e.getMessage().startsWith("TRUNCATION?")) {
                a.outcome = "TRUNCATED";
                otherCount++;
            } else {
                a.outcome = "FAIL";
                failCount++;
            }
            try { conn.rollback(); } catch (SQLException re) { log("ROLLBACK_ERROR seq=" + a.seq + " " + oneLine(re.getMessage())); }
            // defensive cleanup in case the row was committed before a later step failed
            try {
                try (PreparedStatement d = conn.prepareStatement("DELETE FROM " + s.table + " WHERE ID=?")) {
                    d.setLong(1, id);
                    d.executeUpdate();
                }
                conn.commit();
            } catch (SQLException ce) {
                try { conn.rollback(); } catch (SQLException ignored) { }
                log("CLEANUP_NOTE seq=" + a.seq + " " + oneLine(ce.getMessage()));
            }
        } catch (RuntimeException e) {
            a.outcome = "RUNTIME_ERROR";
            a.elapsed = String.format(Locale.ROOT, "%.1f", (System.nanoTime() - t0) / 1_000_000.0);
            a.errorClass = e.getClass().getName();
            a.errorMessage = oneLine(String.valueOf(e.getMessage()));
            otherCount++;
            try { conn.rollback(); } catch (SQLException ignored) { }
        }
        writeCsv(a);
        log(String.format(Locale.ROOT, "#%03d %-18s %-38s req=%6d chars=%6d %-4s stored=%-6s vendor=%-6s %s",
            a.seq, a.phase, a.scenario, a.requestedBytes, a.requestedChars, a.outcome, a.stored,
            a.vendorCode, a.errorMessage));
        return a;
    }

    static Attempt[] binarySearch(Scenario s, String phase) {
        int lo = s.minBytes, hi = s.declaredMax;
        int best = -1;
        int firstFail = -1;
        String failDesc = "";
        while (lo <= hi) {
            int mid = lo + (hi - lo) / 2;
            Attempt a = attempt(s, phase, mid, "binary-search declaredMax=" + s.declaredMax + " " + s.note);
            if (a.ok()) {
                best = mid;
                lo = mid + 1;
            } else if ("FAIL".equals(a.outcome) || "TRUNCATED".equals(a.outcome)) {
                firstFail = mid;
                failDesc = "vendor=" + a.vendorCode + " outcome=" + a.outcome + " msg=" + a.errorMessage;
                hi = mid - 1;
            } else {
                log("ABORT_SEARCH scenario=" + s.id + " outcome=" + a.outcome + " " + a.errorMessage);
                throw new IllegalStateException("non-SQL-size failure during search of " + s.id + ": " + a.outcome);
            }
        }
        // confirm both sides of the boundary so that the reported limit is directly observed
        if (best >= 0) {
            Attempt a = attempt(s, phase + "-confirm", best, "confirm max accepted");
            if (!a.ok()) throw new IllegalStateException("boundary max did not reproduce for " + s.id);
        }
        if (firstFail >= 0) {
            Attempt a = attempt(s, phase + "-confirm", firstFail, "confirm min rejected");
            if (a.ok()) throw new IllegalStateException("boundary failure did not reproduce for " + s.id);
        }
        String line = String.format(Locale.ROOT,
            "%-6s %-38s %-18s %-26s declaredMax=%6d kind=%-7s maxAccepted=%6s firstRejected=%6s %s",
            "BOUNDARY", s.id, s.table, s.col, s.declaredMax, s.kind,
            best < 0 ? "none" : "" + best, firstFail < 0 ? "none" : "" + firstFail, failDesc);
        summary.add(line);
        log(line);
        return new Attempt[]{};
    }

    /**
     * 在独立的临时表（G1_ROW_CAP_TEST）上测“整行物理上限”，用于解释业务表上每列临界值为何低于声明长度；
     * 该表仅为本探针创建，结束时 DROP，不属于产品结构。
     */
    static void scratchRowCap() throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("SELECT COUNT(*) FROM USER_TABLES WHERE TABLE_NAME='G1_ROW_CAP_TEST'"); ResultSet rs = ps.executeQuery()) {
            rs.next();
            if (rs.getInt(1) > 0) {
                try (Statement st = conn.createStatement()) { st.executeUpdate("DROP TABLE G1_ROW_CAP_TEST"); }
                conn.commit();
            }
        }
        try (Statement st = conn.createStatement()) {
            st.executeUpdate("CREATE TABLE G1_ROW_CAP_TEST (ID BIGINT PRIMARY KEY, V VARCHAR(16000), W VARCHAR(4000), X VARCHAR(1000))");
        }
        conn.commit();
        Scenario s1 = new Scenario("rowcap_single_V_only", "G1_ROW_CAP_TEST", "V", "text", "ROW-CAP-SCRATCH", 16000, 1,
            "INSERT INTO G1_ROW_CAP_TEST (ID, V) VALUES (?, ?)", "scratch table G1_ROW_CAP_TEST: only V filled", (ps, sid, tag, p) -> {
                ps.setLong(1, sid);
                ps.setString(2, p);
            });
        Scenario s2 = new Scenario("rowcap_V_plus_W1500", "G1_ROW_CAP_TEST", "V", "text", "ROW-CAP-SCRATCH", 16000, 1,
            "INSERT INTO G1_ROW_CAP_TEST (ID, V, W) VALUES (?, ?, ?)", "scratch table G1_ROW_CAP_TEST: V variable + W=1500B fixed", (ps, sid, tag, p) -> {
                ps.setLong(1, sid);
                ps.setString(2, p);
                ps.setString(3, text(1500));
            });
        Scenario s3 = new Scenario("rowcap_V_plus_W1500_X500", "G1_ROW_CAP_TEST", "V", "text", "ROW-CAP-SCRATCH", 16000, 1,
            "INSERT INTO G1_ROW_CAP_TEST (ID, V, W, X) VALUES (?, ?, ?, ?)", "scratch table G1_ROW_CAP_TEST: V variable + W=1500B + X=500B fixed", (ps, sid, tag, p) -> {
                ps.setLong(1, sid);
                ps.setString(2, p);
                ps.setString(3, text(1500));
                ps.setString(4, text(500));
            });
        binarySearch(s1, "ROW-CAP-SCRATCH");
        binarySearch(s2, "ROW-CAP-SCRATCH");
        binarySearch(s3, "ROW-CAP-SCRATCH");
        try (Statement st = conn.createStatement()) { st.executeUpdate("DROP TABLE G1_ROW_CAP_TEST"); }
        conn.commit();
        try (PreparedStatement ps = conn.prepareStatement("SELECT COUNT(*) FROM USER_TABLES WHERE TABLE_NAME='G1_ROW_CAP_TEST'"); ResultSet rs = ps.executeQuery()) {
            rs.next();
            if (rs.getInt(1) != 0) throw new SQLException("scratch table G1_ROW_CAP_TEST still exists after DROP");
        }
        log("SCRATCH_TABLE_DROPPED G1_ROW_CAP_TEST user_tables_now=" + countUserTables());
    }

    static long countUserTables() {
        try (PreparedStatement ps = conn.prepareStatement("SELECT COUNT(*) FROM USER_TABLES"); ResultSet rs = ps.executeQuery()) {
            rs.next();
            return rs.getLong(1);
        } catch (SQLException e) {
            throw new RuntimeException("count USER_TABLES failed: " + e.getMessage(), e);
        }
    }

    static void grid(Scenario s, String phase, int... sizes) {
        for (int n : sizes) attempt(s, phase, n, s.note);
    }

    // Scenario builders below insert into the real HEAD-1e39447 tables with only the listed fixed companions.
    static Scenario cmdParamsCombined() {
        String sql = "INSERT INTO AGENT_COMMAND (ID, COMMAND_ID, AGENT_ID, TYPE, PARAMS_JSON, STATUS, CREATED_AT, EXPIRES_AT, RESULT_CODE, RESULT_MESSAGE, RESULT_JSON) VALUES (?,?,?,?,?,?,?,?,?,?,?)";
        return new Scenario("comb_cmd_params_json", "AGENT_COMMAND", "PARAMS_JSON", "json", "COMBINED", 16000, 8, sql,
            "PARAMS_JSON variable; fixed RESULT_MESSAGE=1000B, RESULT_JSON=1500B, STATUS=SUCCESS, RESULT_CODE=0", (ps, sid, tag, p) -> {
                ps.setLong(1, sid);
                ps.setString(2, tag);
                ps.setString(3, "g1-agent");
                ps.setString(4, "script.run");
                ps.setString(5, p);
                ps.setString(6, "SUCCESS");
                ts(ps, 7, NOW);
                ts(ps, 8, LATER);
                ps.setString(9, "0");
                ps.setString(10, text(1000));
                ps.setString(11, json(1500));
            });
    }

    static Scenario cmdResultJsonCombined() {
        String sql = "INSERT INTO AGENT_COMMAND (ID, COMMAND_ID, AGENT_ID, TYPE, PARAMS_JSON, STATUS, CREATED_AT, EXPIRES_AT, RESULT_CODE, RESULT_MESSAGE, RESULT_JSON) VALUES (?,?,?,?,?,?,?,?,?,?,?)";
        return new Scenario("comb_cmd_result_json", "AGENT_COMMAND", "RESULT_JSON", "json", "COMBINED", 4000, 8, sql,
            "RESULT_JSON variable; fixed PARAMS_JSON=1500B, RESULT_MESSAGE=1000B, STATUS=SUCCESS, RESULT_CODE=0", (ps, sid, tag, p) -> {
                ps.setLong(1, sid);
                ps.setString(2, tag);
                ps.setString(3, "g1-agent");
                ps.setString(4, "script.run");
                ps.setString(5, json(1500));
                ps.setString(6, "SUCCESS");
                ts(ps, 7, NOW);
                ts(ps, 8, LATER);
                ps.setString(9, "0");
                ps.setString(10, text(1000));
                ps.setString(11, p);
            });
    }

    static Scenario record(String id, String kind, String how, int max, int companionErrBytes) {
        String sql = "INSERT INTO NOTIFY_RECORD (ID, CHANNEL_ID, TRANSITION, STATUS, NEXT_ATTEMPT_AT, CREATED_AT, DEDUP_KEY, LAST_ERROR, PAYLOAD_JSON) VALUES (?,?,?,?,?,?,?,?,?)";
        return new Scenario(id, "NOTIFY_RECORD", "PAYLOAD_JSON", kind, how, max, 8, sql,
            "row with only PAYLOAD_JSON large (plus NOT NULL columns); optional fixed LAST_ERROR=" + companionErrBytes + "B", (ps, sid, tag, p) -> {
                ps.setLong(1, sid);
                ps.setLong(2, 1L);
                ps.setString(3, "TRIGGERED");
                ps.setString(4, "PENDING");
                ts(ps, 5, NOW);
                ts(ps, 6, NOW);
                ps.setString(7, tag);
                if (companionErrBytes > 0) ps.setString(8, text(companionErrBytes)); else ps.setNull(8, java.sql.Types.VARCHAR);
                ps.setString(9, p);
            });
    }

    static Scenario channel(String id, String kind, String how, int max, int nameBytes, int createdByNameBytes) {
        String sql = "INSERT INTO NOTIFY_CHANNEL (ID, NAME, TYPE, CONFIG_ENC, ENABLED, CREATED_BY_NAME, CREATED_AT, UPDATED_AT) VALUES (?,?,?,?,?,?,?,?)";
        return new Scenario(id, "NOTIFY_CHANNEL", "CONFIG_ENC", kind, how, max, 1, sql,
            "row with only CONFIG_ENC large; optional fixed NAME=" + nameBytes + "B, CREATED_BY_NAME=" + createdByNameBytes + "B", (ps, sid, tag, p) -> {
                ps.setLong(1, sid);
                ps.setString(2, nameBytes > 0 ? text(nameBytes) : tag);
                ps.setString(3, "WEBHOOK");
                ps.setString(4, p);
                ps.setInt(5, 1);
                ps.setString(6, createdByNameBytes > 0 ? text(createdByNameBytes) : "g1");
                ts(ps, 7, NOW);
                ts(ps, 8, NOW);
            });
    }

    static Scenario upgrade(String id, String kind, String how, int max, int resultMessageBytes) {
        String sql = "INSERT INTO AGENT_UPGRADE (ID, UPGRADE_ID, AGENT_ID, PACKAGE_ID, TARGET_VERSION, STATUS, CREATED_AT, EXPIRES_AT, PACKAGE_SHA256, RESULT_MESSAGE, RESULT_JSON) VALUES (?,?,?,?,?,?,?,?,?,?,?)";
        return new Scenario(id, "AGENT_UPGRADE", "RESULT_JSON", kind, how, max, 8, sql,
            "row with only RESULT_JSON large; optional fixed RESULT_MESSAGE=" + resultMessageBytes + "B", (ps, sid, tag, p) -> {
                ps.setLong(1, sid);
                ps.setString(2, tag);
                ps.setString(3, "g1-agent");
                ps.setLong(4, 1L);
                ps.setString(5, "0.2.4");
                ps.setString(6, "SUCCESS");
                ts(ps, 7, NOW);
                ts(ps, 8, LATER);
                ps.setString(9, "a".repeat(64));
                ps.setString(10, resultMessageBytes > 0 ? text(resultMessageBytes) : "ok");
                ps.setString(11, p);
            });
    }

    static Scenario customRun(String id, String kind, String how, int max, int errorBytes) {
        String sql = "INSERT INTO CUSTOM_MONITOR_RUN (ID, MONITOR_ID, EXECUTION_ID, STATUS, RECEIVED_AT, ERROR_TEXT, RESULT_TEXT) VALUES (?,?,?,?,?,?,?)";
        return new Scenario(id, "CUSTOM_MONITOR_RUN", "RESULT_TEXT", kind, how, max, kind.equals("zh_text") ? 3 : 1, sql,
            "row with only RESULT_TEXT large; optional fixed ERROR_TEXT=" + errorBytes + "B", (ps, sid, tag, p) -> {
                ps.setLong(1, sid);
                ps.setLong(2, 1L);
                ps.setString(3, tag);
                ps.setString(4, "SUCCESS");
                ts(ps, 5, NOW);
                ps.setString(6, errorBytes > 0 ? text(errorBytes) : null);
                ps.setString(7, p);
            });
    }

    static Scenario batchItem(String id, String kind, String how, int max, int resourceNameBytes, int errorBytes) {
        String sql = "INSERT INTO BATCH_RUN_ITEM (ID, RUN_ID, RESOURCE_TYPE, RESOURCE_ID, RESOURCE_NAME, STATUS, ERROR_TEXT, RESULT_TEXT) VALUES (?,?,?,?,?,?,?,?)";
        return new Scenario(id, "BATCH_RUN_ITEM", "RESULT_TEXT", kind, how, max, kind.equals("zh_text") ? 3 : 1, sql,
            "row with only RESULT_TEXT large; optional fixed RESOURCE_NAME=" + resourceNameBytes + "B, ERROR_TEXT=" + errorBytes + "B", (ps, sid, tag, p) -> {
                ps.setLong(1, sid);
                ps.setLong(2, 1L);
                ps.setString(3, "HOST");
                ps.setLong(4, 1L);
                ps.setString(5, resourceNameBytes > 0 ? text(resourceNameBytes) : "host-1");
                ps.setString(6, "SUCCESS");
                ps.setString(7, errorBytes > 0 ? text(errorBytes) : null);
                ps.setString(8, p);
            });
    }

    static Scenario fixedCmd(int paramsBytes, int resultJsonBytes, int resultMessageBytes) {
        String id = "fixed_cmd_params" + paramsBytes + "_result" + resultJsonBytes + "_msg" + resultMessageBytes;
        String sql = "INSERT INTO AGENT_COMMAND (ID, COMMAND_ID, AGENT_ID, TYPE, PARAMS_JSON, STATUS, CREATED_AT, EXPIRES_AT, RESULT_CODE, RESULT_MESSAGE, RESULT_JSON) VALUES (?,?,?,?,?,?,?,?,?,?,?)";
        return new Scenario(id, "AGENT_COMMAND", "PARAMS_JSON", "json", "FIXED-COMBINED", 16000, 8, sql,
            "FIXED PARAMS_JSON=" + paramsBytes + "B + RESULT_JSON=" + resultJsonBytes + "B + RESULT_MESSAGE=" + resultMessageBytes + "B", (ps, sid, tag, p) -> {
                ps.setLong(1, sid);
                ps.setString(2, tag);
                ps.setString(3, "g1-agent");
                ps.setString(4, "script.run");
                ps.setString(5, json(paramsBytes));
                ps.setString(6, "SUCCESS");
                ts(ps, 7, NOW);
                ts(ps, 8, LATER);
                ps.setString(9, "0");
                ps.setString(10, resultMessageBytes > 0 ? text(resultMessageBytes) : null);
                ps.setString(11, resultJsonBytes > 0 ? json(resultJsonBytes) : null);
            });
    }

    static Scenario fixedRecord(int payloadBytes, int errBytes) {
        String id = "fixed_record_payload" + payloadBytes + "_err" + errBytes;
        return record(id, "json", "FIXED-COMBINED", 8000, errBytes);
    }

    static Scenario fixedCustom(int resultBytes, int errorBytes) {
        String id = "fixed_custom_result" + resultBytes + "_err" + errorBytes;
        return customRun(id, "text", "FIXED-COMBINED", 4000, errorBytes);
    }

    static Scenario fixedBatch(int resultBytes, int errorBytes) {
        String id = "fixed_batch_result" + resultBytes + "_err" + errorBytes;
        return batchItem(id, "text", "FIXED-COMBINED", 4000, 0, errorBytes);
    }

    static long count(String table) {
        try (PreparedStatement ps = conn.prepareStatement("SELECT COUNT(*) FROM " + table);
             ResultSet rs = ps.executeQuery()) {
            rs.next();
            return rs.getLong(1);
        } catch (SQLException e) {
            throw new RuntimeException("count " + table + " failed: " + e.getMessage(), e);
        }
    }

    static void snapshotCounts(Map<String, long[]> out) {
        for (String t : tableCountsBefore.keySet()) out.put(t, new long[]{count(t)});
    }

    public static void main(String[] args) throws Exception {
        String url = args[0];
        String user = args[1];
        String pwFile = args[2];
        String csvPath = args[3];
        String summaryPath = args[4];
        String pw = Files.readString(Path.of(pwFile), StandardCharsets.UTF_8).trim();
        console = new PrintWriter(System.out, true, StandardCharsets.UTF_8);
        Class.forName("dm.jdbc.driver.DmDriver");
        try {
            conn = DriverManager.getConnection(url, user, pw);
            conn.setAutoCommit(false);
            try (PreparedStatement ps = conn.prepareStatement("SELECT USER FROM DUAL"); ResultSet rs = ps.executeQuery()) {
                rs.next();
                log("connected_user=" + rs.getString(1));
            } catch (SQLException ignore) {
                // informational only
                try { conn.rollback(); } catch (SQLException ignored) { }
            }
            String[] tables = {"AGENT_COMMAND", "NOTIFY_RECORD", "NOTIFY_CHANNEL", "AGENT_UPGRADE", "CUSTOM_MONITOR_RUN", "BATCH_RUN_ITEM"};
            for (String t : tables) tableCountsBefore.put(t, new long[]{count(t)});
            log("counts_before=" + java.util.Arrays.toString(tables) + " " + describeCounts(tableCountsBefore) + " USER_TABLES=" + countUserTables());

            csv = new PrintWriter(Files.newBufferedWriter(Path.of(csvPath), StandardCharsets.UTF_8));
            csv.println("row_no,phase,scenario,table_name,column_name,payload_kind,requested_utf8_bytes,requested_chars,outcome,stored_lengthb,elapsed_ms,error_class,sql_state,vendor_code,error_message,note");

            // 1) 两份大 JSON 列：固定点网格（只写目标列，其余 NOT NULL 列取最小合法值）
            Scenario params = new Scenario("big_command_params_json", "AGENT_COMMAND", "PARAMS_JSON", "json", "BIG-SINGLE", 16000, 8,
                "INSERT INTO AGENT_COMMAND (ID, COMMAND_ID, AGENT_ID, TYPE, PARAMS_JSON, STATUS, CREATED_AT, EXPIRES_AT) VALUES (?,?,?,?,?,?,?,?)",
                "row with only PARAMS_JSON large (plus NOT NULL columns/status)", (ps, sid, tag, p) -> {
                    ps.setLong(1, sid);
                    ps.setString(2, tag);
                    ps.setString(3, "g1-agent");
                    ps.setString(4, "script.run");
                    ps.setString(5, p);
                    ps.setString(6, "PENDING");
                    ts(ps, 7, NOW);
                    ts(ps, 8, LATER);
                });
            Scenario payload = record("big_notify_payload_json", "json", "BIG-SINGLE", 8000, 0);
            Scenario[] singles = {
                params, payload,
                channel("v011_notify_channel_config_enc", "text", "VARCHAR4000-SINGLE", 4000, 0, 0),
                new Scenario("v008_agent_command_result_json", "AGENT_COMMAND", "RESULT_JSON", "json", "VARCHAR4000-SINGLE", 4000, 8,
                    "INSERT INTO AGENT_COMMAND (ID, COMMAND_ID, AGENT_ID, TYPE, STATUS, CREATED_AT, EXPIRES_AT, RESULT_JSON) VALUES (?,?,?,?,?,?,?,?)",
                    "row with only RESULT_JSON large (plus NOT NULL columns/status)", (ps, sid, tag, p) -> {
                        ps.setLong(1, sid);
                        ps.setString(2, tag);
                        ps.setString(3, "g1-agent");
                        ps.setString(4, "script.run");
                        ps.setString(5, "SUCCESS");
                        ts(ps, 6, NOW);
                        ts(ps, 7, LATER);
                        ps.setString(8, p);
                    }),
                upgrade("v020_agent_upgrade_result_json", "json", "VARCHAR4000-SINGLE", 4000, 0),
                customRun("v015_custom_monitor_run_result_text", "text", "VARCHAR4000-SINGLE", 4000, 0),
                batchItem("v015_batch_run_item_result_text", "text", "VARCHAR4000-SINGLE", 4000, 0, 0)
            };
            int[] bigGrid = {2048, 3500, 3584, 3900, 3994, 4000, 4096, 8000, 8192, 16000, 16384};
            log("=== PHASE 0: scratch-table row-cap measurement (G1_ROW_CAP_TEST, created and dropped by this probe) ===");
            scratchRowCap();
            log("=== PHASE 1: big JSON grid ===");
            grid(params, "BIG-GRID", bigGrid);
            grid(payload, "BIG-GRID", bigGrid);
            log("=== PHASE 2: VARCHAR(4000) single-column grid ===");
            int[] v4000Grid = {1000, 2000, 3000, 3500, 3800, 3900, 3950, 3994, 4000};
            for (int i = 2; i < singles.length; i++) grid(singles[i], "VARCHAR4000-GRID", v4000Grid);
            log("=== PHASE 3: Chinese UTF-8 text boundary (LENGTH_IN_CHAR=0) ===");
            Scenario zhCustom = customRun("zh_custom_monitor_run_result_text", "zh_text", "ZH-SINGLE", 4000, 0);
            Scenario zhBatch = batchItem("zh_batch_run_item_result_text", "zh_text", "ZH-SINGLE", 4000, 0, 0);
            grid(zhCustom, "ZH-GRID", 1200, 2400, 3600, 3897, 3900, 3999);
            grid(zhBatch, "ZH-GRID", 1200, 2400, 3600, 3897, 3900, 3999);

            log("=== PHASE 4: binary search per column (single) ===");
            for (Scenario s : singles) binarySearch(s, "SEARCH-SINGLE");

            log("=== PHASE 5: combined rows (multi-column shared page budget) ===");
            Scenario combParams = cmdParamsCombined();
            Scenario combCmdResult = cmdResultJsonCombined();
            Scenario combRecord = record("comb_notify_record_payload_json", "json", "COMBINED", 8000, 1000);
            Scenario combChannel = channel("comb_notify_channel_config_enc", "text", "COMBINED", 4000, 200, 100);
            Scenario combUpgrade = upgrade("comb_agent_upgrade_result_json", "json", "COMBINED", 4000, 2000);
            Scenario combCustom = customRun("comb_custom_monitor_run_result_text", "text", "COMBINED", 4000, 2000);
            Scenario combBatch = batchItem("comb_batch_run_item_result_text", "text", "COMBINED", 4000, 200, 1000);
            Scenario[] combos = {combParams, combCmdResult, combRecord, combChannel, combUpgrade, combCustom, combBatch};
            for (Scenario s : combos) binarySearch(s, "SEARCH-COMBINED");

            log("=== PHASE 6: fixed combined demonstrations ===");
            attempt(fixedCmd(2048, 2048, 0), "FIXED-COMBINED", 2048, "each JSON column individually fits; combined row may not");
            attempt(fixedCmd(2048, 1024, 500), "FIXED-COMBINED", 2048, "PARAMS 2048 + RESULT_JSON 1024 + RESULT_MESSAGE 500");
            attempt(fixedRecord(2048, 1000), "FIXED-COMBINED", 2048, "PAYLOAD_JSON 2048 + LAST_ERROR 1000");
            attempt(fixedRecord(3000, 1000), "FIXED-COMBINED", 3000, "PAYLOAD_JSON 3000 + LAST_ERROR 1000");
            attempt(fixedCustom(3500, 500), "FIXED-COMBINED", 3500, "RESULT_TEXT 3500 + ERROR_TEXT 500");
            attempt(fixedBatch(3500, 500), "FIXED-COMBINED", 3500, "RESULT_TEXT 3500 + ERROR_TEXT 500");

            // supplementary points tied to application-side length constants observed in the code/comments
            log("=== PHASE 7: supplementary app-sized payloads ===");
            attempt(params, "APP-SIZED", 7000, "V018 comment: platform allows script.run params serialized up to 7000 chars");
            attempt(payload, "APP-SIZED", 7800, "R3.4 target: structured payload JSON <= 7800 UTF-8 bytes");
            attempt(channel("supp_params_zh_json", "text", "APP-SIZED", 4000, 0, 0), "APP-SIZED", 3900, "CONFIG_ENC at app-side encrypted-length guard 3900");
            attempt(fixedCmd(7000, 2048, 1000), "APP-SIZED", 7000, "realistic full command row at 7000-byte params");

            csv.close();
            conn.rollback();
            snapshotCounts(tableCountsAfter);
            log("counts_after=" + describeCounts(tableCountsAfter) + " USER_TABLES=" + countUserTables());

            try (PrintWriter sum = new PrintWriter(Files.newBufferedWriter(Path.of(summaryPath), StandardCharsets.UTF_8))) {
                sum.println("G1 write probe summary (utf8) generated " + new Timestamp(System.currentTimeMillis()));
                sum.println("counts_before=" + describeCounts(tableCountsBefore));
                sum.println("counts_after=" + describeCounts(tableCountsAfter));
                for (String line : summary) sum.println(line);
                sum.println("attempts: OK=" + okCount + " FAIL=" + failCount + " OTHER=" + otherCount + " total=" + seq);
            }
            log("DONE attempts=" + seq + " OK=" + okCount + " FAIL=" + failCount + " OTHER=" + otherCount);
        } finally {
            if (csv != null) csv.close();
            if (conn != null) try { conn.close(); } catch (SQLException ignored) { }
        }
    }

    static String describeCounts(Map<String, long[]> m) {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, long[]> e : m.entrySet()) sb.append(e.getKey()).append('=').append(e.getValue()[0]).append(' ');
        return sb.toString().trim();
    }
}
