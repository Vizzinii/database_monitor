package com.southgrid.demx.store;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * W3.3/W3.4/W3.5 数据访问：自定义监控（CUSTOM_MONITOR*）、批量执行（BATCH_*）、资源包
 * （RESOURCE_PACKAGE）、主机 SSH 凭据（HOST_SSH_CREDENTIAL）、个人偏好（USER_PREFERENCE）。
 */
@Repository
public class OpsStore {
    private final JdbcTemplate jdbc;

    public OpsStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public long nextId() {
        Long id = jdbc.queryForObject("SELECT SEQ_DEMX.NEXTVAL FROM DUAL", Long.class);
        return id == null ? 0L : id;
    }

    // ------------------------------------------------------------------ custom monitors

    private static Map<String, Object> monitor(ResultSet rs, int i) throws SQLException {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", rs.getLong("ID"));
        m.put("name", rs.getString("NAME"));
        m.put("monitorType", rs.getString("MONITOR_TYPE"));
        m.put("targetType", rs.getString("TARGET_TYPE"));
        m.put("targetId", rs.getLong("TARGET_ID"));
        m.put("targetName", rs.getString("TARGET_NAME"));
        m.put("definition", rs.getString("DEFINITION"));
        m.put("intervalSec", rs.getInt("INTERVAL_SEC"));
        m.put("timeoutMs", rs.getInt("TIMEOUT_MS"));
        m.put("enabled", rs.getInt("ENABLED") != 0);
        m.put("version", rs.getInt("VERSION"));
        m.put("createdBy", rs.getString("CREATED_BY"));
        m.put("createdAt", Rows.ldt(rs, "CREATED_AT"));
        m.put("updatedAt", Rows.ldt(rs, "UPDATED_AT"));
        m.put("lastRunAt", Rows.ldt(rs, "LAST_RUN_AT"));
        return m;
    }

    private static final String MONITOR_SELECT =
        "SELECT m.*, CASE WHEN m.TARGET_TYPE='HOST' THEN (SELECT h.NAME FROM HOST h WHERE h.ID=m.TARGET_ID) "
            + "ELSE (SELECT d.NAME FROM DB_INSTANCE d WHERE d.ID=m.TARGET_ID) END AS TARGET_NAME FROM CUSTOM_MONITOR m ";

    public List<Map<String, Object>> listMonitors() {
        return jdbc.query(MONITOR_SELECT + "ORDER BY m.ID DESC", OpsStore::monitor);
    }

    public Map<String, Object> findMonitor(long id) {
        List<Map<String, Object>> rows = jdbc.query(MONITOR_SELECT + "WHERE m.ID = ?", OpsStore::monitor, id);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public boolean monitorNameTaken(String name, Long excludeId) {
        Long n = excludeId == null
            ? jdbc.queryForObject("SELECT COUNT(*) FROM CUSTOM_MONITOR WHERE NAME = ?", Long.class, name)
            : jdbc.queryForObject("SELECT COUNT(*) FROM CUSTOM_MONITOR WHERE NAME = ? AND ID <> ?", Long.class,
                name, excludeId);
        return n != null && n > 0;
    }

    public void insertMonitor(long id, String name, String monitorType, String targetType, long targetId,
                              String definition, int intervalSec, int timeoutMs, boolean enabled, String createdBy,
                              LocalDateTime now) {
        jdbc.update("INSERT INTO CUSTOM_MONITOR (ID, NAME, MONITOR_TYPE, TARGET_TYPE, TARGET_ID, DEFINITION, INTERVAL_SEC, "
                + "TIMEOUT_MS, ENABLED, VERSION, CREATED_BY, CREATED_AT, UPDATED_AT) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 1, ?, ?, ?)",
            id, name, monitorType, targetType, targetId, definition, intervalSec, timeoutMs, enabled ? 1 : 0,
            createdBy, Rows.ts(now), Rows.ts(now));
    }

    /** 更新定义并 version+1（Agent 依据 version 判断是否需要刷新本地计划）。 */
    public int updateMonitor(long id, String name, String monitorType, String targetType, long targetId,
                             String definition, int intervalSec, int timeoutMs, boolean enabled, LocalDateTime now) {
        return jdbc.update("UPDATE CUSTOM_MONITOR SET NAME=?, MONITOR_TYPE=?, TARGET_TYPE=?, TARGET_ID=?, DEFINITION=?, "
                + "INTERVAL_SEC=?, TIMEOUT_MS=?, ENABLED=?, VERSION=VERSION+1, UPDATED_AT=? WHERE ID=?",
            name, monitorType, targetType, targetId, definition, intervalSec, timeoutMs, enabled ? 1 : 0,
            Rows.ts(now), id);
    }

    public void touchMonitorRun(long id, LocalDateTime now) {
        jdbc.update("UPDATE CUSTOM_MONITOR SET LAST_RUN_AT=? WHERE ID=?", Rows.ts(now), id);
    }

    /** W3 整改 P2：删除 HOST/DB 资源时清理其自定义监控定义（避免孤立监控继续被下发/报错）。 */
    public int deleteMonitorsByTarget(String targetType, long targetId) {
        return jdbc.update("DELETE FROM CUSTOM_MONITOR WHERE TARGET_TYPE = ? AND TARGET_ID = ?",
            targetType == null ? null : targetType.toUpperCase(), targetId);
    }

    public void deleteMonitor(long id) {
        jdbc.update("DELETE FROM CUSTOM_MONITOR WHERE ID = ?", id);
    }

    public List<Map<String, Object>> listEnabledMonitors() {
        return jdbc.query(MONITOR_SELECT + "WHERE m.ENABLED = 1 ORDER BY m.ID", OpsStore::monitor);
    }

    private static Map<String, Object> customRun(ResultSet rs, int i) throws SQLException {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", rs.getLong("ID"));
        m.put("monitorId", rs.getLong("MONITOR_ID"));
        m.put("monitorName", rs.getString("MONITOR_NAME"));
        m.put("executionId", rs.getString("EXECUTION_ID"));
        m.put("monitorVersion", Rows.intObj(rs, "MONITOR_VERSION"));
        m.put("startedAt", Rows.ldt(rs, "STARTED_AT"));
        m.put("finishedAt", Rows.ldt(rs, "FINISHED_AT"));
        m.put("status", rs.getString("STATUS"));
        m.put("value", Rows.doubleObj(rs, "VALUE"));
        m.put("resultText", rs.getString("RESULT_TEXT"));
        m.put("errorText", rs.getString("ERROR_TEXT"));
        m.put("elapsedMs", Rows.longObj(rs, "ELAPSED_MS"));
        m.put("receivedAt", Rows.ldt(rs, "RECEIVED_AT"));
        return m;
    }

    private static final String CUSTOM_RUN_SELECT = "SELECT c.*, m.NAME AS MONITOR_NAME FROM CUSTOM_MONITOR_RUN c "
        + "LEFT JOIN CUSTOM_MONITOR m ON m.ID = c.MONITOR_ID ";

    public Map<String, Object> findCustomRunByExecution(long monitorId, String executionId) {
        List<Map<String, Object>> rows = jdbc.query(CUSTOM_RUN_SELECT + "WHERE c.MONITOR_ID = ? AND c.EXECUTION_ID = ?",
            OpsStore::customRun, monitorId, executionId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public long insertCustomRun(long monitorId, String executionId, Integer version, LocalDateTime startedAt,
                                LocalDateTime finishedAt, String status, Double value, String resultText,
                                String errorText, Long elapsedMs, LocalDateTime receivedAt) {
        long id = nextId();
        jdbc.update("INSERT INTO CUSTOM_MONITOR_RUN (ID, MONITOR_ID, EXECUTION_ID, MONITOR_VERSION, STARTED_AT, FINISHED_AT, "
                + "STATUS, VALUE, RESULT_TEXT, ERROR_TEXT, ELAPSED_MS, RECEIVED_AT) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
            id, monitorId, executionId, version, Rows.ts(startedAt), Rows.ts(finishedAt), status, value, cutUtf8(resultText, 4000),
            cutUtf8(errorText, 2000), elapsedMs, Rows.ts(receivedAt));
        return id;
    }

    public List<Map<String, Object>> listCustomRuns(Long monitorId, Integer limit) {
        return listCustomRuns(monitorId, null, limit);
    }

    /**
     * W3 审计整改 P1：对象范围下推到 SQL（避免先 limit 再内存过滤导致受限用户漏掉可见记录）。
     * visibleMonitorIds == null 表示不限；空集合返回空列表。
     */
    public List<Map<String, Object>> listCustomRuns(Long monitorId, java.util.Collection<Long> visibleMonitorIds,
                                                    Integer limit) {
        int lim = limit == null ? 50 : Math.max(1, Math.min(limit, 500));
        StringBuilder where = new StringBuilder("WHERE 1=1 ");
        List<Object> args = new ArrayList<>();
        if (monitorId != null) {
            where.append("AND c.MONITOR_ID = ? ");
            args.add(monitorId);
        }
        if (visibleMonitorIds != null) {
            if (visibleMonitorIds.isEmpty()) {
                return List.of();
            }
            where.append("AND c.MONITOR_ID IN (");
            int n = 0;
            for (Long mid : visibleMonitorIds) {
                where.append(n++ == 0 ? "?" : ",?");
                args.add(mid);
            }
            where.append(") ");
        }
        args.add(lim);
        String sql = "SELECT * FROM (SELECT ROWNUM RN, T.* FROM (" + CUSTOM_RUN_SELECT + where
            + "ORDER BY c.ID DESC) T WHERE ROWNUM <= ?) WHERE RN > 0";
        return jdbc.query(sql, OpsStore::customRun, args.toArray());
    }

    public int deleteCustomRunsBefore(LocalDateTime cutoff, int batch) {
        String sql = "DELETE FROM CUSTOM_MONITOR_RUN WHERE ID IN (SELECT ID FROM CUSTOM_MONITOR_RUN WHERE RECEIVED_AT < ? "
            + "AND ROWNUM <= ?)";
        return jdbc.update("DELETE FROM CUSTOM_MONITOR_RUN WHERE ID IN (SELECT ID FROM (SELECT ID FROM CUSTOM_MONITOR_RUN "
            + "WHERE RECEIVED_AT < ? AND ROWNUM <= ?))", Rows.ts(cutoff), batch);
    }

    // ------------------------------------------------------------------ batch

    private static Map<String, Object> task(ResultSet rs, int i) throws SQLException {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", rs.getLong("ID"));
        m.put("name", rs.getString("NAME"));
        m.put("taskType", rs.getString("TASK_TYPE"));
        m.put("content", rs.getString("CONTENT"));
        m.put("targetSelector", rs.getString("TARGET_SELECTOR"));
        m.put("parallelism", rs.getInt("PARALLELISM"));
        m.put("timeoutMs", rs.getInt("TIMEOUT_MS"));
        m.put("enabled", rs.getInt("ENABLED") != 0);
        m.put("description", rs.getString("DESCRIPTION"));
        m.put("createdBy", rs.getString("CREATED_BY"));
        m.put("createdAt", Rows.ldt(rs, "CREATED_AT"));
        m.put("updatedAt", Rows.ldt(rs, "UPDATED_AT"));
        return m;
    }

    public List<Map<String, Object>> listTasks() {
        return jdbc.query("SELECT * FROM BATCH_TASK ORDER BY ID DESC", OpsStore::task);
    }

    public Map<String, Object> findTask(long id) {
        List<Map<String, Object>> rows = jdbc.query("SELECT * FROM BATCH_TASK WHERE ID = ?", OpsStore::task, id);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public boolean taskNameTaken(String name, Long excludeId) {
        Long n = excludeId == null
            ? jdbc.queryForObject("SELECT COUNT(*) FROM BATCH_TASK WHERE NAME = ?", Long.class, name)
            : jdbc.queryForObject("SELECT COUNT(*) FROM BATCH_TASK WHERE NAME = ? AND ID <> ?", Long.class, name, excludeId);
        return n != null && n > 0;
    }

    public void insertTask(long id, String name, String taskType, String content, String targetSelector,
                           int parallelism, int timeoutMs, boolean enabled, String description, String createdBy,
                           LocalDateTime now) {
        jdbc.update("INSERT INTO BATCH_TASK (ID, NAME, TASK_TYPE, CONTENT, TARGET_SELECTOR, PARALLELISM, TIMEOUT_MS, "
                + "ENABLED, DESCRIPTION, CREATED_BY, CREATED_AT, UPDATED_AT) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
            id, name, taskType, content, targetSelector, parallelism, timeoutMs, enabled ? 1 : 0, description,
            createdBy, Rows.ts(now), Rows.ts(now));
    }

    public void updateTask(long id, String name, String taskType, String content, String targetSelector,
                           int parallelism, int timeoutMs, boolean enabled, String description, LocalDateTime now) {
        jdbc.update("UPDATE BATCH_TASK SET NAME=?, TASK_TYPE=?, CONTENT=?, TARGET_SELECTOR=?, PARALLELISM=?, TIMEOUT_MS=?, "
                + "ENABLED=?, DESCRIPTION=?, UPDATED_AT=? WHERE ID=?",
            name, taskType, content, targetSelector, parallelism, timeoutMs, enabled ? 1 : 0, description,
            Rows.ts(now), id);
    }

    public void deleteTask(long id) {
        jdbc.update("DELETE FROM BATCH_TASK WHERE ID = ?", id);
    }

    public long countTaskRuns(long taskId) {
        Long n = jdbc.queryForObject("SELECT COUNT(*) FROM BATCH_RUN WHERE TASK_ID = ?", Long.class, taskId);
        return n == null ? 0L : n;
    }

    private static Map<String, Object> batchRun(ResultSet rs, int i) throws SQLException {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", rs.getLong("ID"));
        m.put("taskId", rs.getLong("TASK_ID"));
        m.put("taskName", rs.getString("TASK_NAME"));
        m.put("taskType", rs.getString("TASK_TYPE"));
        m.put("taskContent", rs.getString("CONTENT_SNAPSHOT"));
        m.put("status", rs.getString("STATUS"));
        m.put("startedAt", Rows.ldt(rs, "STARTED_AT"));
        m.put("finishedAt", Rows.ldt(rs, "FINISHED_AT"));
        m.put("createdBy", rs.getString("CREATED_BY"));
        m.put("totalItems", rs.getInt("TOTAL_ITEMS"));
        m.put("okCount", rs.getInt("OK_COUNT"));
        m.put("failCount", rs.getInt("FAIL_COUNT"));
        m.put("cancelRequested", rs.getInt("CANCEL_REQUESTED") != 0);
        m.put("errorText", rs.getString("ERROR_TEXT"));
        m.put("createdAt", Rows.ldt(rs, "CREATED_AT"));
        return m;
    }

    public long insertBatchRun(long id, long taskId, String taskName, String taskType, String contentSnapshot, String status,
                               LocalDateTime startedAt, String createdBy, int totalItems, LocalDateTime now) {
        jdbc.update("INSERT INTO BATCH_RUN (ID, TASK_ID, TASK_NAME, TASK_TYPE, CONTENT_SNAPSHOT, STATUS, STARTED_AT, "
                + "CREATED_BY, TOTAL_ITEMS, OK_COUNT, FAIL_COUNT, CANCEL_REQUESTED, CREATED_AT) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 0, 0, 0, ?)",
            id, taskId, taskName, taskType, contentSnapshot, status, Rows.ts(startedAt), createdBy, totalItems,
            Rows.ts(now));
        return id;
    }

    public void insertBatchItem(long id, long runId, String resourceType, long resourceId, String resourceName) {
        jdbc.update("INSERT INTO BATCH_RUN_ITEM (ID, RUN_ID, RESOURCE_TYPE, RESOURCE_ID, RESOURCE_NAME, STATUS) "
            + "VALUES (?, ?, ?, ?, ?, 'PENDING')", id, runId, resourceType, resourceId, resourceName);
    }

    private static Map<String, Object> batchItem(ResultSet rs, int i) throws SQLException {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", rs.getLong("ID"));
        m.put("runId", rs.getLong("RUN_ID"));
        m.put("resourceType", rs.getString("RESOURCE_TYPE"));
        m.put("resourceId", rs.getLong("RESOURCE_ID"));
        m.put("resourceName", rs.getString("RESOURCE_NAME"));
        m.put("status", rs.getString("STATUS"));
        m.put("startedAt", Rows.ldt(rs, "STARTED_AT"));
        m.put("finishedAt", Rows.ldt(rs, "FINISHED_AT"));
        m.put("exitCode", Rows.intObj(rs, "EXIT_CODE"));
        m.put("resultText", rs.getString("RESULT_TEXT"));
        m.put("errorText", rs.getString("ERROR_TEXT"));
        m.put("elapsedMs", Rows.longObj(rs, "ELAPSED_MS"));
        m.put("commandId", rs.getString("COMMAND_ID"));
        return m;
    }

    public List<Map<String, Object>> listBatchItems(long runId) {
        return jdbc.query("SELECT * FROM BATCH_RUN_ITEM WHERE RUN_ID = ? ORDER BY ID", OpsStore::batchItem, runId);
    }

    public Map<String, Object> findBatchItem(long itemId) {
        List<Map<String, Object>> rows = jdbc.query("SELECT * FROM BATCH_RUN_ITEM WHERE ID = ?", OpsStore::batchItem, itemId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public Map<String, Object> findBatchRun(long id) {
        List<Map<String, Object>> rows = jdbc.query("SELECT * FROM BATCH_RUN WHERE ID = ?", OpsStore::batchRun, id);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public List<Map<String, Object>> listBatchRuns(Long taskId, Integer limit) {
        return listBatchRuns(taskId, limit, 0);
    }

    /** W3 审计整改二轮：支持 offset 分页（让受限用户可在全量运行中继续扫描到可见记录）。 */
    public List<Map<String, Object>> listBatchRuns(Long taskId, Integer limit, int offset) {
        int lim = limit == null ? 30 : Math.max(1, Math.min(limit, 200));
        int off = Math.max(0, offset);
        List<Object> args = new ArrayList<>();
        String where = "";
        if (taskId != null) {
            where = "WHERE TASK_ID = ? ";
            args.add(taskId);
        }
        args.add(off + lim);
        args.add(off);
        String sql = "SELECT * FROM (SELECT ROWNUM RN, T.* FROM (SELECT * FROM BATCH_RUN " + where
            + "ORDER BY ID DESC) T WHERE ROWNUM <= ?) WHERE RN > ?";
        return jdbc.query(sql, OpsStore::batchRun, args.toArray());
    }

    public int markBatchItemRunning(long itemId, LocalDateTime now) {
        return jdbc.update("UPDATE BATCH_RUN_ITEM SET STATUS='RUNNING', STARTED_AT=? WHERE ID=? AND STATUS='PENDING'",
            Rows.ts(now), itemId);
    }

    public int finishBatchItem(long itemId, String status, Integer exitCode, String resultText, String errorText,
                               Long elapsedMs, LocalDateTime now, String commandId) {
        // R2.3：只允许未终结项（PENDING/RUNNING）被终态化，防止并发超时/恢复覆写已终结明细。
        return jdbc.update("UPDATE BATCH_RUN_ITEM SET STATUS=?, FINISHED_AT=?, EXIT_CODE=?, RESULT_TEXT=?, ERROR_TEXT=?, "
                + "ELAPSED_MS=?, COMMAND_ID=COALESCE(?, COMMAND_ID) WHERE ID=? AND STATUS IN ('PENDING','RUNNING')",
            status, Rows.ts(now), exitCode, cutUtf8(resultText, 4000), cutUtf8(errorText, 2000), elapsedMs, commandId, itemId);
    }

    public void setBatchItemCommand(long itemId, String commandId) {
        jdbc.update("UPDATE BATCH_RUN_ITEM SET COMMAND_ID=? WHERE ID=?", commandId, itemId);
    }

    public int cancelPendingBatchItems(long runId, LocalDateTime now) {
        return jdbc.update("UPDATE BATCH_RUN_ITEM SET STATUS='CANCELLED', FINISHED_AT=?, ERROR_TEXT='用户取消：项尚未开始' "
            + "WHERE RUN_ID=? AND STATUS='PENDING'", Rows.ts(now), runId);
    }

    public int requestCancelBatchRun(long runId) {
        return jdbc.update("UPDATE BATCH_RUN SET CANCEL_REQUESTED=1 WHERE ID=? AND STATUS IN ('PENDING','RUNNING')", runId);
    }

    public void refreshBatchRunCounts(long runId) {
        List<Map<String, Object>> c = jdbc.queryForList(
            "SELECT COUNT(*) AS TOTAL_ITEMS, "
                + "SUM(CASE WHEN STATUS='SUCCESS' THEN 1 ELSE 0 END) AS OK_COUNT, "
                + "SUM(CASE WHEN STATUS IN ('FAILED','TIMEOUT') THEN 1 ELSE 0 END) AS FAIL_COUNT "
                + "FROM BATCH_RUN_ITEM WHERE RUN_ID = ?", runId);
        if (c.isEmpty()) {
            return;
        }
        Map<String, Object> row = c.get(0);
        int total = ((Number) row.getOrDefault("TOTAL_ITEMS", 0)).intValue();
        int ok = row.get("OK_COUNT") == null ? 0 : ((Number) row.get("OK_COUNT")).intValue();
        int fail = row.get("FAIL_COUNT") == null ? 0 : ((Number) row.get("FAIL_COUNT")).intValue();
        jdbc.update("UPDATE BATCH_RUN SET TOTAL_ITEMS=?, OK_COUNT=?, FAIL_COUNT=? WHERE ID=?", total, ok, fail, runId);
    }

    public void finishBatchRun(long runId, String status, LocalDateTime now, String errorText) {
        // R2.3：ERROR_TEXT 按 UTF-8 字节截断（中文长文本避免 DM8 列宽超出）。
        jdbc.update("UPDATE BATCH_RUN SET STATUS=?, FINISHED_AT=?, ERROR_TEXT=? WHERE ID=?",
            status, Rows.ts(now), cutUtf8(errorText, 1000), runId);
        refreshBatchRunCounts(runId);
    }

    /**
     * W3 审计整改 P1：条件终态更新，避免 cancelRun 与 executeRun 竞态互相覆盖（只有 PENDING/RUNNING 可终态化）。
     * 返回受影响行数（0 表示已被另一线程终态化）。
     */
    public int finishBatchRunIfActive(long runId, String status, LocalDateTime now, String errorText) {
        int n = jdbc.update("UPDATE BATCH_RUN SET STATUS=?, FINISHED_AT=?, ERROR_TEXT=? "
                + "WHERE ID=? AND STATUS IN ('PENDING','RUNNING')",
            status, Rows.ts(now), cutUtf8(errorText, 1000), runId);
        refreshBatchRunCounts(runId);
        return n;
    }

    public int recoverInterruptedBatchRuns(LocalDateTime now) {
        List<Long> interrupted = jdbc.queryForList(
            "SELECT ID FROM BATCH_RUN WHERE STATUS IN ('PENDING','RUNNING')", Long.class);
        int n = jdbc.update("UPDATE BATCH_RUN SET STATUS='FAILED', FINISHED_AT=?, ERROR_TEXT='平台重启，执行中断（结果以明细为准）' "
            + "WHERE STATUS IN ('PENDING','RUNNING')", Rows.ts(now));
        jdbc.update("UPDATE BATCH_RUN_ITEM SET STATUS='FAILED', FINISHED_AT=?, ERROR_TEXT='平台重启，执行中断' "
            + "WHERE STATUS='RUNNING'", Rows.ts(now));
        jdbc.update("UPDATE BATCH_RUN_ITEM SET STATUS='CANCELLED', FINISHED_AT=?, ERROR_TEXT='平台重启，未开始项取消' "
            + "WHERE STATUS='PENDING'", Rows.ts(now));
        // R2.3：恢复中断运行后重算计数，避免 OK_COUNT/FAIL_COUNT 还停在崩溃前。
        for (Long runId : interrupted) {
            refreshBatchRunCounts(runId);
        }
        return n;
    }

    /**
     * W4.6：删除过期且已结束的批量运行（明细+运行行）。只选 STATUS<>'RUNNING' 且 FINISHED_AT/ CREATED_AT 早于 cutoff
     * 的运行；单次最多 batch 条（上限 500）。调用方循环小批量调用，幂等（删过即查不到）。
     */
    public int deleteExpiredBatchRuns(LocalDateTime cutoff, int batch) {
        int lim = Math.max(1, Math.min(batch, 500));
        List<Long> ids = new ArrayList<>();
        jdbc.query("SELECT ID FROM (SELECT ID FROM BATCH_RUN WHERE STATUS <> 'RUNNING' "
                + "AND COALESCE(FINISHED_AT, CREATED_AT) < ? ORDER BY ID) WHERE ROWNUM <= ?",
            rs -> { ids.add(rs.getLong(1)); }, Rows.ts(cutoff), lim);
        if (ids.isEmpty()) {
            return 0;
        }
        StringBuilder in = new StringBuilder();
        for (int i = 0; i < ids.size(); i++) {
            in.append(i == 0 ? "?" : ",?");
        }
        Object[] args = ids.toArray();
        jdbc.update("DELETE FROM BATCH_RUN_ITEM WHERE RUN_ID IN (" + in + ")", args);
        return jdbc.update("DELETE FROM BATCH_RUN WHERE ID IN (" + in + ") AND STATUS <> 'RUNNING'", args);
    }

    /** 保留期旧入口（W3 遗留）：保持签名，委托到会同时删除 BATCH_RUN 行与明细的新实现。 */
    public int deleteBatchRunsBefore(LocalDateTime cutoff, int batch) {
        return deleteExpiredBatchRuns(cutoff, batch);
    }

    // ------------------------------------------------------------------ resource packages

    private static Map<String, Object> pkg(ResultSet rs, int i) throws SQLException {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", rs.getLong("ID"));
        m.put("name", rs.getString("NAME"));
        m.put("version", rs.getString("VERSION"));
        m.put("platform", rs.getString("PLATFORM"));
        m.put("arch", rs.getString("ARCH"));
        m.put("filename", rs.getString("FILENAME"));
        m.put("storagePath", rs.getString("STORAGE_PATH"));
        m.put("sha256", rs.getString("SHA256"));
        m.put("sizeBytes", rs.getLong("SIZE_BYTES"));
        m.put("description", rs.getString("DESCRIPTION"));
        m.put("uploadedBy", rs.getString("UPLOADED_BY"));
        m.put("createdAt", Rows.ldt(rs, "CREATED_AT"));
        m.put("downloads", rs.getInt("DOWNLOADS"));
        return m;
    }

    public List<Map<String, Object>> listPackages() {
        return jdbc.query("SELECT * FROM RESOURCE_PACKAGE ORDER BY ID DESC", OpsStore::pkg);
    }

    public Map<String, Object> findPackage(long id) {
        List<Map<String, Object>> rows = jdbc.query("SELECT * FROM RESOURCE_PACKAGE WHERE ID = ?", OpsStore::pkg, id);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public boolean packageVersionExists(String name, String version, String platform, String arch) {
        Long n = jdbc.queryForObject("SELECT COUNT(*) FROM RESOURCE_PACKAGE WHERE NAME=? AND VERSION=? AND PLATFORM=? AND ARCH=?",
            Long.class, name, version, platform, arch);
        return n != null && n > 0;
    }

    public long insertPackage(long id, String name, String version, String platform, String arch, String filename,
                              String storagePath, String sha256, long size, String description, String uploadedBy,
                              LocalDateTime now) {
        jdbc.update("INSERT INTO RESOURCE_PACKAGE (ID, NAME, VERSION, PLATFORM, ARCH, FILENAME, STORAGE_PATH, SHA256, "
                + "SIZE_BYTES, DESCRIPTION, UPLOADED_BY, CREATED_AT, DOWNLOADS) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 0)",
            id, name, version, platform, arch, filename, storagePath, sha256, size, description, uploadedBy,
            Rows.ts(now));
        return id;
    }

    public int deletePackage(long id) {
        return jdbc.update("DELETE FROM RESOURCE_PACKAGE WHERE ID = ?", id);
    }

    public void incrementPackageDownloads(long id) {
        jdbc.update("UPDATE RESOURCE_PACKAGE SET DOWNLOADS = DOWNLOADS + 1 WHERE ID = ?", id);
    }

    // ------------------------------------------------------------------ host ssh credential

    private static Map<String, Object> ssh(ResultSet rs, int i) throws SQLException {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", rs.getLong("ID"));
        m.put("hostId", rs.getLong("HOST_ID"));
        m.put("port", rs.getInt("SSH_PORT"));
        m.put("username", rs.getString("USERNAME"));
        m.put("passwordEnc", rs.getString("PASSWORD_ENC"));
        m.put("hostKeyFingerprint", rs.getString("HOST_KEY_FINGERPRINT"));
        m.put("createdAt", Rows.ldt(rs, "CREATED_AT"));
        m.put("updatedAt", Rows.ldt(rs, "UPDATED_AT"));
        return m;
    }

    public Map<String, Object> findHostSsh(long hostId) {
        List<Map<String, Object>> rows = jdbc.query("SELECT * FROM HOST_SSH_CREDENTIAL WHERE HOST_ID = ?",
            OpsStore::ssh, hostId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public void saveHostSsh(long hostId, int port, String username, String passwordEnc, LocalDateTime now) {
        Map<String, Object> existing = findHostSsh(hostId);
        if (existing == null) {
            jdbc.update("INSERT INTO HOST_SSH_CREDENTIAL (ID, HOST_ID, SSH_PORT, USERNAME, PASSWORD_ENC, CREATED_AT, UPDATED_AT) "
                    + "VALUES (?, ?, ?, ?, ?, ?, ?)", nextId(), hostId, port, username, passwordEnc, Rows.ts(now), Rows.ts(now));
        } else {
            jdbc.update("UPDATE HOST_SSH_CREDENTIAL SET SSH_PORT=?, USERNAME=?, PASSWORD_ENC=?, HOST_KEY_FINGERPRINT=NULL, "
                + "UPDATED_AT=? WHERE HOST_ID=?", port, username, passwordEnc, Rows.ts(now), hostId);
        }
    }

    public void setHostKeyFingerprint(long hostId, String fingerprint) {
        jdbc.update("UPDATE HOST_SSH_CREDENTIAL SET HOST_KEY_FINGERPRINT=? WHERE HOST_ID=?", fingerprint, hostId);
    }

    public void deleteHostSsh(long hostId) {
        jdbc.update("DELETE FROM HOST_SSH_CREDENTIAL WHERE HOST_ID = ?", hostId);
    }

    // ------------------------------------------------------------------ preferences

    public Map<String, Object> findPreference(long userId) {
        List<Map<String, Object>> rows = jdbc.query("SELECT USER_ID, THEME, PAGE_REFRESH_SEC, UPDATED_AT FROM USER_PREFERENCE WHERE USER_ID = ?",
            (rs, i) -> {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("theme", rs.getString("THEME"));
                m.put("pageRefreshSec", Rows.intObj(rs, "PAGE_REFRESH_SEC"));
                m.put("updatedAt", Rows.ldt(rs, "UPDATED_AT"));
                return m;
            }, userId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public void savePreference(long userId, String theme, Integer refreshSec, LocalDateTime now) {
        if (findPreference(userId) == null) {
            jdbc.update("INSERT INTO USER_PREFERENCE (USER_ID, THEME, PAGE_REFRESH_SEC, UPDATED_AT) VALUES (?, ?, ?, ?)",
                userId, theme, refreshSec, Rows.ts(now));
        } else {
            jdbc.update("UPDATE USER_PREFERENCE SET THEME=?, PAGE_REFRESH_SEC=?, UPDATED_AT=? WHERE USER_ID=?",
                theme, refreshSec, Rows.ts(now), userId);
        }
    }

    public void updateDisplayName(long userId, String displayName, LocalDateTime now) {
        jdbc.update("UPDATE USER_ACCOUNT SET DISPLAY_NAME=?, UPDATED_AT=? WHERE ID=?",
            displayName, Rows.ts(now), userId);
    }

    private static String cut(String s, int max) {
        if (s == null) {
            return null;
        }
        return s.length() <= max ? s : s.substring(0, max);
    }

    /**
     * W3 整改：DM8 VARCHAR 按 UTF-8 字节计长；中文/省略号占 3 字节，按字符截断仍会超出列宽
     * （曾出现 RESULT_TEXT 长度超出定义导致写库失败、批量项永远 RUNNING）。按字节安全截断。
     */
    public static String cutUtf8(String s, int maxBytes) {
        if (s == null) {
            return null;
        }
        if (s.getBytes(java.nio.charset.StandardCharsets.UTF_8).length <= maxBytes) {
            return s;
        }
        StringBuilder sb = new StringBuilder();
        int bytes = 0;
        for (int i = 0; i < s.length(); ) {
            int cp = s.codePointAt(i);
            int n = Character.charCount(cp);
            int cb = new String(Character.toChars(cp)).getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
            if (bytes + cb > maxBytes) {
                break;
            }
            sb.appendCodePoint(cp);
            bytes += cb;
            i += n;
        }
        return sb.toString();
    }
}