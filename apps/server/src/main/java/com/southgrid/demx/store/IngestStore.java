package com.southgrid.demx.store;

import com.southgrid.demx.model.Models.CollectHealth;
import com.southgrid.demx.model.Models.IngestBatch;
import com.southgrid.demx.model.Models.MetricSample;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class IngestStore {
    private static final String BATCH_COLS =
        "ID, AGENT_ID, BATCH_ID, COLLECTED_AT, RECEIVED_AT, STATUS, CONFIG_VERSION, SAMPLE_COUNT, ERROR_COUNT, "
            + "NO_DATA_COUNT, DUPLICATE_COUNT, LAST_DUPLICATE_AT, ERROR_TEXT, PROCESS_MS, "
            + "LATE_FLAG, INGEST_DELAY_MS, INGEST_MODE, ALERT_SKIPPED";
    private static final String SAMPLE_COLS =
        "ID, AGENT_ID, BATCH_ID, BATCH_ROW_ID, RESOURCE_TYPE, RESOURCE_ID, METRIC_FAMILY, METRIC, VALUE, VALUE_TEXT, "
            + "UNIT, STATUS, ERROR_TEXT, COLLECTED_AT, RECEIVED_AT, LATE_FLAG";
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
            Rows.longObj(rs, "PROCESS_MS"), rs.getInt("LATE_FLAG"), Rows.longObj(rs, "INGEST_DELAY_MS"),
            rs.getString("INGEST_MODE") == null ? "REALTIME" : rs.getString("INGEST_MODE"),
            rs.getInt("ALERT_SKIPPED"));
    }

    public static MetricSample mapSample(ResultSet rs, int rowNum) throws SQLException {
        return new MetricSample(
            rs.getLong("ID"), rs.getString("AGENT_ID"), rs.getString("BATCH_ID"), rs.getLong("BATCH_ROW_ID"),
            rs.getString("RESOURCE_TYPE"), rs.getLong("RESOURCE_ID"), rs.getString("METRIC_FAMILY"),
            rs.getString("METRIC"), Rows.doubleObj(rs, "VALUE"), rs.getString("VALUE_TEXT"), rs.getString("UNIT"),
            rs.getString("STATUS"), rs.getString("ERROR_TEXT"), Rows.ldt(rs, "COLLECTED_AT"),
            Rows.ldt(rs, "RECEIVED_AT"), rs.getInt("LATE_FLAG"));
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
                + "ERROR_TEXT, PROCESS_MS, LATE_FLAG, INGEST_DELAY_MS, INGEST_MODE, ALERT_SKIPPED) "
                + "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
            b.id(), b.agentId(), b.batchId(), Rows.ts(b.collectedAt()), Rows.ts(b.receivedAt()), b.status(),
            b.configVersion(), b.sampleCount(), b.errorCount(), b.noDataCount(), b.duplicateCount(),
            Rows.ts(b.lastDuplicateAt()), b.errorText(), b.processMs(), b.lateFlag(), b.ingestDelayMs(),
            b.ingestMode(), b.alertSkipped());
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
                + "METRIC_FAMILY, METRIC, VALUE, VALUE_TEXT, UNIT, STATUS, ERROR_TEXT, COLLECTED_AT, RECEIVED_AT, "
                + "LATE_FLAG) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
            s.id(), s.agentId(), s.batchId(), s.batchRowId(), s.resourceType(), s.resourceId(), s.metricFamily(),
            s.metric(), s.value(), s.valueText(), s.unit(), s.status(), s.errorText(), Rows.ts(s.collectedAt()),
            Rows.ts(s.receivedAt()), s.lateFlag());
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

    /**
     * R2.2：某资源最近样本，按 COLLECTED_AT DESC, ID DESC（采集时间优先，而非写入/ID 倒序）。
     * 离线补传的旧样本不会成为“最新”；调用方按 metric 去重取首条即最新值。
     */
    public List<MetricSample> listLatestSamples(String resourceType, long resourceId, int limit) {
        int n = Math.max(1, Math.min(limit, 1000));
        String sql = "SELECT * FROM (SELECT " + SAMPLE_COLS + " FROM METRIC_SAMPLE WHERE RESOURCE_TYPE=? "
            + "AND RESOURCE_ID=? ORDER BY COLLECTED_AT DESC, ID DESC) T WHERE ROWNUM <= " + n;
        return jdbc.query(sql, IngestStore::mapSample, resourceType, resourceId);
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

    // ------------------------------------------------------------------ W4.1 ingest stats (read-only)

    private static void agentScope(StringBuilder sql, List<Object> args, Set<String> agentIds, String agentFilter) {
        sql.append(" WHERE 1=1");
        if (agentFilter != null && !agentFilter.isBlank()) {
            sql.append(" AND AGENT_ID=?");
            args.add(agentFilter.trim());
        }
        if (agentIds != null) {
            if (agentIds.isEmpty()) {
                sql.append(" AND 1=0");
            } else {
                sql.append(" AND AGENT_ID IN (");
                int i = 0;
                for (String id : agentIds) {
                    sql.append(i++ == 0 ? "?" : ",?");
                    args.add(id);
                }
                sql.append(")");
            }
        }
    }

    /**
     * W4.1 只读隔离统计（/api/ingest/stats）：按 INGEST_BATCH 的状态/迟到标记计数。
     * agentIds=null 表示不限；空集合 → 全 0。返回的键为 camelCase；SUM 空集按 0 处理。
     */
    public Map<String, Object> statsSummary(Set<String> agentIds, String agentFilter) {
        Map<String, Object> out = new LinkedHashMap<>();
        StringBuilder sql = new StringBuilder("SELECT COUNT(*) AS TOTAL, "
            + "SUM(CASE WHEN STATUS='ACCEPTED' THEN 1 ELSE 0 END) AS ACCEPTED, "
            + "SUM(CASE WHEN STATUS='ACCEPTED' AND LATE_FLAG=1 THEN 1 ELSE 0 END) AS LATE, "
            + "SUM(CASE WHEN STATUS='REJECTED_TIME' THEN 1 ELSE 0 END) AS REJECTED_FUTURE, "
            + "SUM(CASE WHEN STATUS='REJECTED_TOO_OLD' THEN 1 ELSE 0 END) AS REJECTED_TOO_OLD, "
            + "SUM(CASE WHEN STATUS='REJECTED_INVALID' THEN 1 ELSE 0 END) AS REJECTED_INVALID, "
            + "SUM(CASE WHEN STATUS IN ('REJECTED_TIME','REJECTED_TOO_OLD','REJECTED_INVALID') THEN 1 ELSE 0 END) AS QUARANTINED, "
            + "SUM(DUPLICATE_COUNT) AS DUPLICATE_TOTAL, "
            + "SUM(CASE WHEN ALERT_SKIPPED=1 THEN 1 ELSE 0 END) AS ALERT_SKIPPED, "
            + "MAX(INGEST_DELAY_MS) AS MAX_DELAY_MS "
            + "FROM INGEST_BATCH");
        List<Object> args = new ArrayList<>();
        agentScope(sql, args, agentIds, agentFilter);
        List<Map<String, Object>> rows = jdbc.query(sql.toString(), (rs, n) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("total", rs.getLong("TOTAL"));
            m.put("accepted", rs.getLong("ACCEPTED"));
            m.put("late", rs.getLong("LATE"));
            m.put("realtime", Math.max(0L, rs.getLong("ACCEPTED") - rs.getLong("LATE")));
            m.put("rejectedFuture", rs.getLong("REJECTED_FUTURE"));
            m.put("rejectedTooOld", rs.getLong("REJECTED_TOO_OLD"));
            m.put("rejectedInvalid", rs.getLong("REJECTED_INVALID"));
            m.put("quarantined", rs.getLong("QUARANTINED"));
            m.put("duplicate", rs.getLong("DUPLICATE_TOTAL"));
            m.put("alertSkipped", rs.getLong("ALERT_SKIPPED"));
            m.put("maxDelayMs", rs.getLong("MAX_DELAY_MS"));
            return m;
        }, args.toArray());
        if (!rows.isEmpty()) {
            out.putAll(rows.get(0));
        }
        return out;
    }

    /** 最近被按迟到接收的批次（RECEIVED_AT 倒序，最多 limit 条）。 */
    public List<IngestBatch> lateBatches(Set<String> agentIds, String agentFilter, int limit) {
        int n = Math.max(1, Math.min(limit, 100));
        StringBuilder sql = new StringBuilder("SELECT * FROM (SELECT " + BATCH_COLS
            + " FROM INGEST_BATCH WHERE STATUS='ACCEPTED' AND LATE_FLAG=1");
        List<Object> args = new ArrayList<>();
        if (agentFilter != null && !agentFilter.isBlank()) {
            sql.append(" AND AGENT_ID=?");
            args.add(agentFilter.trim());
        }
        if (agentIds != null) {
            if (agentIds.isEmpty()) {
                sql.append(" AND 1=0");
            } else {
                sql.append(" AND AGENT_ID IN (");
                int i = 0;
                for (String id : agentIds) {
                    sql.append(i++ == 0 ? "?" : ",?");
                    args.add(id);
                }
                sql.append(")");
            }
        }
        sql.append(" ORDER BY RECEIVED_AT DESC, ID DESC) T WHERE ROWNUM <= ").append(n);
        return jdbc.query(sql.toString(), IngestStore::mapBatch, args.toArray());
    }

    /** 最近一条已接收批次的入库延迟（毫秒）；无已接收批次返回 null。 */
    public Long latestAcceptedDelayMs(Set<String> agentIds, String agentFilter) {
        StringBuilder sql = new StringBuilder("SELECT * FROM (SELECT INGEST_DELAY_MS FROM INGEST_BATCH "
            + "WHERE STATUS='ACCEPTED'");
        List<Object> args = new ArrayList<>();
        if (agentFilter != null && !agentFilter.isBlank()) {
            sql.append(" AND AGENT_ID=?");
            args.add(agentFilter.trim());
        }
        if (agentIds != null) {
            if (agentIds.isEmpty()) {
                sql.append(" AND 1=0");
            } else {
                sql.append(" AND AGENT_ID IN (");
                int i = 0;
                for (String id : agentIds) {
                    sql.append(i++ == 0 ? "?" : ",?");
                    args.add(id);
                }
                sql.append(")");
            }
        }
        sql.append(" ORDER BY RECEIVED_AT DESC, ID DESC) T WHERE ROWNUM <= 1");
        List<Long> list = jdbc.query(sql.toString(), (rs, n) -> Rows.longObj(rs, "INGEST_DELAY_MS"), args.toArray());
        return list.isEmpty() ? null : list.get(0);
    }
}
