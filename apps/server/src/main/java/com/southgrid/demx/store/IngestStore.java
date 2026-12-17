package com.southgrid.demx.store;

import com.southgrid.demx.model.Models.CollectHealth;
import com.southgrid.demx.model.Models.IngestBatch;
import com.southgrid.demx.model.Models.MetricSample;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class IngestStore {
    private static final String BATCH_COLS =
        "ID, AGENT_ID, BATCH_ID, COLLECTED_AT, RECEIVED_AT, STATUS, CONFIG_VERSION, SAMPLE_COUNT, ERROR_COUNT, "
            + "NO_DATA_COUNT, DUPLICATE_COUNT, LAST_DUPLICATE_AT, ERROR_TEXT, PROCESS_MS";
    private static final String SAMPLE_COLS =
        "ID, AGENT_ID, BATCH_ID, BATCH_ROW_ID, RESOURCE_TYPE, RESOURCE_ID, METRIC_FAMILY, METRIC, VALUE, VALUE_TEXT, "
            + "UNIT, STATUS, ERROR_TEXT, COLLECTED_AT, RECEIVED_AT";
    private static final String HEALTH_COLS =
        "ID, AGENT_ID, RESOURCE_TYPE, RESOURCE_ID, METRIC_FAMILY, LAST_SUCCESS_AT, LAST_ATTEMPT_AT, LAST_ERROR, "
            + "CONSECUTIVE_FAILURES, DELAY_MS, UPDATED_AT";

    private final JdbcTemplate jdbc;

    public IngestStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public static IngestBatch mapBatch(ResultSet rs, int rowNum) throws SQLException {
        return new IngestBatch(
            rs.getLong("ID"), rs.getString("AGENT_ID"), rs.getString("BATCH_ID"), Rows.ldt(rs, "COLLECTED_AT"),
            Rows.ldt(rs, "RECEIVED_AT"), rs.getString("STATUS"), Rows.longObj(rs, "CONFIG_VERSION"),
            rs.getInt("SAMPLE_COUNT"), rs.getInt("ERROR_COUNT"), rs.getInt("NO_DATA_COUNT"),
            rs.getInt("DUPLICATE_COUNT"), Rows.ldt(rs, "LAST_DUPLICATE_AT"), rs.getString("ERROR_TEXT"),
            Rows.longObj(rs, "PROCESS_MS"));
    }

    public static MetricSample mapSample(ResultSet rs, int rowNum) throws SQLException {
        return new MetricSample(
            rs.getLong("ID"), rs.getString("AGENT_ID"), rs.getString("BATCH_ID"), rs.getLong("BATCH_ROW_ID"),
            rs.getString("RESOURCE_TYPE"), rs.getLong("RESOURCE_ID"), rs.getString("METRIC_FAMILY"),
            rs.getString("METRIC"), Rows.doubleObj(rs, "VALUE"), rs.getString("VALUE_TEXT"), rs.getString("UNIT"),
            rs.getString("STATUS"), rs.getString("ERROR_TEXT"), Rows.ldt(rs, "COLLECTED_AT"),
            Rows.ldt(rs, "RECEIVED_AT"));
    }

    public static CollectHealth mapHealth(ResultSet rs, int rowNum) throws SQLException {
        return new CollectHealth(
            rs.getLong("ID"), rs.getString("AGENT_ID"), rs.getString("RESOURCE_TYPE"), rs.getLong("RESOURCE_ID"),
            rs.getString("METRIC_FAMILY"), Rows.ldt(rs, "LAST_SUCCESS_AT"), Rows.ldt(rs, "LAST_ATTEMPT_AT"),
            rs.getString("LAST_ERROR"), rs.getInt("CONSECUTIVE_FAILURES"), Rows.longObj(rs, "DELAY_MS"),
            Rows.ldt(rs, "UPDATED_AT"));
    }

    public IngestBatch findBatch(String agentId, String batchId) {
        List<IngestBatch> list = jdbc.query(
            "SELECT " + BATCH_COLS + " FROM INGEST_BATCH WHERE AGENT_ID=? AND BATCH_ID=?",
            IngestStore::mapBatch, agentId, batchId);
        return list.isEmpty() ? null : list.get(0);
    }

    public IngestBatch findBatchById(long id) {
        List<IngestBatch> list = jdbc.query(
            "SELECT " + BATCH_COLS + " FROM INGEST_BATCH WHERE ID=?", IngestStore::mapBatch, id);
        return list.isEmpty() ? null : list.get(0);
    }

    public List<IngestBatch> listBatches(int limit) {
        int n = Math.max(1, Math.min(limit, 500));
        return jdbc.query("SELECT * FROM (SELECT " + BATCH_COLS + " FROM INGEST_BATCH ORDER BY ID DESC) T WHERE ROWNUM <= "
            + n, IngestStore::mapBatch);
    }

    public void insertBatch(IngestBatch b) {
        jdbc.update("INSERT INTO INGEST_BATCH (ID, AGENT_ID, BATCH_ID, COLLECTED_AT, RECEIVED_AT, STATUS, "
                + "CONFIG_VERSION, SAMPLE_COUNT, ERROR_COUNT, NO_DATA_COUNT, DUPLICATE_COUNT, LAST_DUPLICATE_AT, "
                + "ERROR_TEXT, PROCESS_MS) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
            b.id(), b.agentId(), b.batchId(), Rows.ts(b.collectedAt()), Rows.ts(b.receivedAt()), b.status(),
            b.configVersion(), b.sampleCount(), b.errorCount(), b.noDataCount(), b.duplicateCount(),
            Rows.ts(b.lastDuplicateAt()), b.errorText(), b.processMs());
    }

    public void updateBatchProcessMs(long id, long processMs, String status) {
        jdbc.update("UPDATE INGEST_BATCH SET PROCESS_MS=?, STATUS=? WHERE ID=?", processMs, status, id);
    }

    public void incrementDuplicate(String agentId, String batchId, LocalDateTime now) {
        jdbc.update("UPDATE INGEST_BATCH SET DUPLICATE_COUNT = DUPLICATE_COUNT + 1, LAST_DUPLICATE_AT=? "
            + "WHERE AGENT_ID=? AND BATCH_ID=?", Rows.ts(now), agentId, batchId);
    }

    public void insertSample(MetricSample s) {
        jdbc.update("INSERT INTO METRIC_SAMPLE (ID, AGENT_ID, BATCH_ID, BATCH_ROW_ID, RESOURCE_TYPE, RESOURCE_ID, "
                + "METRIC_FAMILY, METRIC, VALUE, VALUE_TEXT, UNIT, STATUS, ERROR_TEXT, COLLECTED_AT, RECEIVED_AT) "
                + "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
            s.id(), s.agentId(), s.batchId(), s.batchRowId(), s.resourceType(), s.resourceId(), s.metricFamily(),
            s.metric(), s.value(), s.valueText(), s.unit(), s.status(), s.errorText(), Rows.ts(s.collectedAt()),
            Rows.ts(s.receivedAt()));
    }

    public List<MetricSample> listSamples(String resourceType, Long resourceId, String metric, String family,
                                          String status, String batchId, LocalDateTime since, Integer limit) {
        int n = limit == null ? 100 : Math.max(1, Math.min(limit, 1000));
        StringBuilder sql = new StringBuilder("SELECT * FROM (SELECT " + SAMPLE_COLS + " FROM METRIC_SAMPLE WHERE 1=1");
        List<Object> args = new ArrayList<>();
        if (batchId != null && !batchId.isBlank()) {
            sql.append(" AND BATCH_ID=?");
            args.add(batchId.trim());
        }
        if (resourceType != null && !resourceType.isBlank()) {
            sql.append(" AND RESOURCE_TYPE=?");
            args.add(resourceType.trim());
        }
        if (resourceId != null) {
            sql.append(" AND RESOURCE_ID=?");
            args.add(resourceId);
        }
        if (metric != null && !metric.isBlank()) {
            sql.append(" AND METRIC=?");
            args.add(metric.trim());
        }
        if (family != null && !family.isBlank()) {
            sql.append(" AND METRIC_FAMILY=?");
            args.add(family.trim());
        }
        if (status != null && !status.isBlank()) {
            sql.append(" AND STATUS=?");
            args.add(status.trim());
        }
        if (since != null) {
            sql.append(" AND RECEIVED_AT >= ?");
            args.add(Rows.ts(since));
        }
        sql.append(" ORDER BY ID DESC) T WHERE ROWNUM <= ").append(n);
        return jdbc.query(sql.toString(), IngestStore::mapSample, args.toArray());
    }

    public CollectHealth findHealth(String agentId, String resourceType, long resourceId, String family) {
        List<CollectHealth> list = jdbc.query(
            "SELECT " + HEALTH_COLS + " FROM COLLECT_HEALTH WHERE AGENT_ID=? AND RESOURCE_TYPE=? "
                + "AND RESOURCE_ID=? AND METRIC_FAMILY=?", IngestStore::mapHealth, agentId, resourceType, resourceId, family);
        return list.isEmpty() ? null : list.get(0);
    }

    public List<CollectHealth> listHealth(String resourceType, Long resourceId) {
        StringBuilder sql = new StringBuilder("SELECT " + HEALTH_COLS + " FROM COLLECT_HEALTH WHERE 1=1");
        List<Object> args = new ArrayList<>();
        if (resourceType != null && !resourceType.isBlank()) {
            sql.append(" AND RESOURCE_TYPE=?");
            args.add(resourceType.trim());
        }
        if (resourceId != null) {
            sql.append(" AND RESOURCE_ID=?");
            args.add(resourceId);
        }
        sql.append(" ORDER BY RESOURCE_TYPE, RESOURCE_ID, METRIC_FAMILY");
        return jdbc.query(sql.toString(), IngestStore::mapHealth, args.toArray());
    }

    public void insertHealth(CollectHealth h) {
        jdbc.update("INSERT INTO COLLECT_HEALTH (ID, AGENT_ID, RESOURCE_TYPE, RESOURCE_ID, METRIC_FAMILY, "
                + "LAST_SUCCESS_AT, LAST_ATTEMPT_AT, LAST_ERROR, CONSECUTIVE_FAILURES, DELAY_MS, UPDATED_AT) "
                + "VALUES (?,?,?,?,?,?,?,?,?,?,?)",
            h.id(), h.agentId(), h.resourceType(), h.resourceId(), h.metricFamily(), Rows.ts(h.lastSuccessAt()),
            Rows.ts(h.lastAttemptAt()), h.lastError(), h.consecutiveFailures(), h.delayMs(), Rows.ts(h.updatedAt()));
    }

    public void updateHealth(CollectHealth h) {
        jdbc.update("UPDATE COLLECT_HEALTH SET LAST_SUCCESS_AT=?, LAST_ATTEMPT_AT=?, LAST_ERROR=?, "
                + "CONSECUTIVE_FAILURES=?, DELAY_MS=?, UPDATED_AT=? WHERE ID=?",
            Rows.ts(h.lastSuccessAt()), Rows.ts(h.lastAttemptAt()), h.lastError(), h.consecutiveFailures(),
            h.delayMs(), Rows.ts(h.updatedAt()), h.id());
    }
}
