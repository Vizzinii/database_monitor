package com.southgrid.demx.store;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** W2.7 数据库深度结构化快照存储（DB_DEEP_SNAPSHOT，V013）。 */
@Repository
public class DeepSnapshotStore {
    public record SnapshotRow(long id, long dbInstanceId, String kind, LocalDateTime collectedAt, String status,
                              int rowCount, String dataJson, String errorText, LocalDateTime createdAt) {
    }
    private static final String COLS = "ID, DB_INSTANCE_ID, KIND, COLLECTED_AT, STATUS, ROW_COUNT, DATA_JSON, "
        + "ERROR_TEXT, CREATED_AT";
    /** R3.4：元信息列，不含 DATA_JSON（CLOB）。 */
    private static final String META_COLS = "ID, DB_INSTANCE_ID, KIND, COLLECTED_AT, STATUS, ROW_COUNT, "
        + "ERROR_TEXT, CREATED_AT";
    private final JdbcTemplate jdbc;

    public DeepSnapshotStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public long nextId() {
        Long id = jdbc.queryForObject("SELECT SEQ_DEMX.NEXTVAL FROM DUAL", Long.class);
        return id == null ? 0L : id;
    }

    private static SnapshotRow map(ResultSet rs, int i) throws SQLException {
        return new SnapshotRow(rs.getLong("ID"), rs.getLong("DB_INSTANCE_ID"), rs.getString("KIND"),
            Rows.ldt(rs, "COLLECTED_AT"), rs.getString("STATUS"), rs.getInt("ROW_COUNT"),
            rs.getString("DATA_JSON"), rs.getString("ERROR_TEXT"), Rows.ldt(rs, "CREATED_AT"));
    }

    public void insert(long id, long dbInstanceId, String kind, LocalDateTime collectedAt, String status,
                       int rowCount, String dataJson, String errorText, LocalDateTime createdAt) {
        jdbc.update("INSERT INTO DB_DEEP_SNAPSHOT (" + COLS + ") VALUES (?,?,?,?,?,?,?,?,?)",
            id, dbInstanceId, kind, Rows.ts(collectedAt), status, rowCount, dataJson, errorText, Rows.ts(createdAt));
    }

    public SnapshotRow latest(long dbInstanceId, String kind) {
        List<SnapshotRow> list = jdbc.query("SELECT * FROM (SELECT " + COLS + " FROM DB_DEEP_SNAPSHOT "
                + "WHERE DB_INSTANCE_ID=? AND KIND=? ORDER BY COLLECTED_AT DESC, ID DESC) T WHERE ROWNUM <= 1",
            DeepSnapshotStore::map, dbInstanceId, kind);
        return list.isEmpty() ? null : list.get(0);
    }

    /** R3.4：只取元信息（不 SELECT DATA_JSON），dataJson 恒为 null。 */
    private static SnapshotRow mapMeta(ResultSet rs, int i) throws SQLException {
        return new SnapshotRow(rs.getLong("ID"), rs.getLong("DB_INSTANCE_ID"), rs.getString("KIND"),
            Rows.ldt(rs, "COLLECTED_AT"), rs.getString("STATUS"), rs.getInt("ROW_COUNT"), null,
            rs.getString("ERROR_TEXT"), Rows.ldt(rs, "CREATED_AT"));
    }

    /** R3.4 / P1-9：不读取 DATA_JSON CLOB 的最新快照元信息。 */
    public SnapshotRow latestMeta(long dbInstanceId, String kind) {
        List<SnapshotRow> list = jdbc.query("SELECT * FROM (SELECT " + META_COLS + " FROM DB_DEEP_SNAPSHOT "
                + "WHERE DB_INSTANCE_ID=? AND KIND=? ORDER BY COLLECTED_AT DESC, ID DESC) T WHERE ROWNUM <= 1",
            DeepSnapshotStore::mapMeta, dbInstanceId, kind);
        return list.isEmpty() ? null : list.get(0);
    }

    /** R3.4 / P1-9：不读取 DATA_JSON CLOB 的快照历史元信息。 */
    public List<SnapshotRow> historyMeta(long dbInstanceId, String kind, int limit) {
        int n = Math.max(1, Math.min(limit, 100));
        return jdbc.query("SELECT * FROM (SELECT " + META_COLS + " FROM DB_DEEP_SNAPSHOT WHERE DB_INSTANCE_ID=? "
                + (kind == null ? "" : "AND KIND=? ")
                + "ORDER BY COLLECTED_AT DESC, ID DESC) T WHERE ROWNUM <= " + n, DeepSnapshotStore::mapMeta,
            kind == null ? new Object[] {dbInstanceId} : new Object[] {dbInstanceId, kind});
    }

    public List<SnapshotRow> history(long dbInstanceId, String kind, int limit) {
        int n = Math.max(1, Math.min(limit, 100));
        return jdbc.query("SELECT * FROM (SELECT " + COLS + " FROM DB_DEEP_SNAPSHOT WHERE DB_INSTANCE_ID=? "
                + (kind == null ? "" : "AND KIND=? ")
                + "ORDER BY COLLECTED_AT DESC, ID DESC) T WHERE ROWNUM <= " + n, DeepSnapshotStore::map,
            kind == null ? new Object[] {dbInstanceId} : new Object[] {dbInstanceId, kind});
    }

    public int deleteOlderThan(LocalDateTime cutoff, int batch) {
        return jdbc.update("DELETE FROM DB_DEEP_SNAPSHOT WHERE ID IN (SELECT ID FROM (SELECT ID FROM DB_DEEP_SNAPSHOT "
            + "WHERE COLLECTED_AT < ? ORDER BY ID) T WHERE ROWNUM <= ?)", Rows.ts(cutoff), Math.max(1, batch));
    }

    public List<Long> deleteByDb(long dbInstanceId) {
        return jdbc.queryForList("SELECT ID FROM DB_DEEP_SNAPSHOT WHERE DB_INSTANCE_ID=?", Long.class, dbInstanceId);
    }

    public int deleteByDbInstance(long dbInstanceId) {
        return jdbc.update("DELETE FROM DB_DEEP_SNAPSHOT WHERE DB_INSTANCE_ID=?", dbInstanceId);
    }
}