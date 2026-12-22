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
 * W3.2 联机巡检 / 报告文件存储（INSPECT_* / REPORT_FILE）。只做 SQL 与行映射，业务规则/权限/审计在 service。
 */
@Repository
public class InspectStore {
    private final JdbcTemplate jdbc;

    public InspectStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public long nextId() {
        Long id = jdbc.queryForObject("SELECT SEQ_DEMX.NEXTVAL FROM DUAL", Long.class);
        return id == null ? 0L : id;
    }

    // ------------------------------------------------------------------ templates

    private static Map<String, Object> template(ResultSet rs, int i) throws SQLException {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", rs.getLong("ID"));
        m.put("name", rs.getString("NAME"));
        m.put("description", rs.getString("DESCRIPTION"));
        m.put("enabled", rs.getInt("ENABLED") != 0);
        m.put("builtin", rs.getInt("BUILTIN") != 0);
        m.put("createdBy", rs.getString("CREATED_BY"));
        m.put("createdAt", Rows.ldt(rs, "CREATED_AT"));
        m.put("updatedAt", Rows.ldt(rs, "UPDATED_AT"));
        try {
            m.put("itemCount", rs.getInt("ITEM_COUNT"));
        } catch (SQLException ignored) {
            m.put("itemCount", 0);
        }
        return m;
    }

    public List<Map<String, Object>> listTemplates() {
        String sql = "SELECT t.*, (SELECT COUNT(*) FROM INSPECT_TEMPLATE_ITEM i WHERE i.TEMPLATE_ID = t.ID) AS ITEM_COUNT "
            + "FROM INSPECT_TEMPLATE t ORDER BY t.BUILTIN DESC, t.ID ASC";
        return jdbc.query(sql, InspectStore::template);
    }

    public Map<String, Object> findTemplate(long id) {
        List<Map<String, Object>> rows = jdbc.query(
            "SELECT t.*, (SELECT COUNT(*) FROM INSPECT_TEMPLATE_ITEM i WHERE i.TEMPLATE_ID = t.ID) AS ITEM_COUNT "
                + "FROM INSPECT_TEMPLATE t WHERE t.ID = ?", InspectStore::template, id);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public boolean templateNameTaken(String name, Long excludeId) {
        Long n = excludeId == null
            ? jdbc.queryForObject("SELECT COUNT(*) FROM INSPECT_TEMPLATE WHERE NAME = ?", Long.class, name)
            : jdbc.queryForObject("SELECT COUNT(*) FROM INSPECT_TEMPLATE WHERE NAME = ? AND ID <> ?", Long.class,
                name, excludeId);
        return n != null && n > 0;
    }

    public void insertTemplate(long id, String name, String description, boolean enabled, boolean builtin,
                               String createdBy, LocalDateTime now) {
        jdbc.update("INSERT INTO INSPECT_TEMPLATE (ID, NAME, DESCRIPTION, ENABLED, BUILTIN, CREATED_BY, CREATED_AT, UPDATED_AT) "
                + "VALUES (?, ?, ?, ?, ?, ?, ?, ?)", id, name, description, enabled ? 1 : 0, builtin ? 1 : 0,
            createdBy, Rows.ts(now), Rows.ts(now));
    }

    public void updateTemplate(long id, String name, String description, boolean enabled, LocalDateTime now) {
        jdbc.update("UPDATE INSPECT_TEMPLATE SET NAME=?, DESCRIPTION=?, ENABLED=?, UPDATED_AT=? WHERE ID=?",
            name, description, enabled ? 1 : 0, Rows.ts(now), id);
    }

    public void deleteTemplateItems(long templateId) {
        jdbc.update("DELETE FROM INSPECT_TEMPLATE_ITEM WHERE TEMPLATE_ID = ?", templateId);
    }

    public void deleteTemplate(long id) {
        deleteTemplateItems(id);
        jdbc.update("DELETE FROM INSPECT_TEMPLATE WHERE ID = ?", id);
    }

    private static Map<String, Object> item(ResultSet rs, int i) throws SQLException {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", rs.getLong("ID"));
        m.put("templateId", rs.getLong("TEMPLATE_ID"));
        m.put("seq", rs.getInt("SEQ"));
        m.put("name", rs.getString("NAME"));
        m.put("itemType", rs.getString("ITEM_TYPE"));
        m.put("sql", rs.getString("SQL_TEXT"));
        m.put("expectType", rs.getString("EXPECT_TYPE"));
        m.put("expectValue", rs.getString("EXPECT_VALUE"));
        m.put("severity", rs.getString("SEVERITY"));
        m.put("timeoutMs", rs.getInt("TIMEOUT_MS"));
        m.put("enabled", rs.getInt("ENABLED") != 0);
        return m;
    }


    /** W3 整改：按 ID 读取模板条目（运行结果补 SQL 展示用）。 */
    public Map<String, Object> findTemplateItem(long itemId) {
        List<Map<String, Object>> rows = jdbc.query("SELECT * FROM INSPECT_TEMPLATE_ITEM WHERE ID = ?",
            InspectStore::item, itemId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public List<Map<String, Object>> listTemplateItems(long templateId) {
        return jdbc.query("SELECT * FROM INSPECT_TEMPLATE_ITEM WHERE TEMPLATE_ID = ? ORDER BY SEQ, ID",
            InspectStore::item, templateId);
    }

    public void insertTemplateItem(long id, long templateId, int seq, String name, String itemType, String sql,
                                   String expectType, String expectValue, String severity, int timeoutMs,
                                   boolean enabled, LocalDateTime now) {
        jdbc.update("INSERT INTO INSPECT_TEMPLATE_ITEM (ID, TEMPLATE_ID, SEQ, NAME, ITEM_TYPE, SQL_TEXT, EXPECT_TYPE, "
                + "EXPECT_VALUE, SEVERITY, TIMEOUT_MS, ENABLED, CREATED_AT, UPDATED_AT) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
            id, templateId, seq, name, itemType, sql, expectType, expectValue, severity, timeoutMs,
            enabled ? 1 : 0, Rows.ts(now), Rows.ts(now));
    }

    public long countPlansByTemplate(long templateId) {
        Long n = jdbc.queryForObject("SELECT COUNT(*) FROM INSPECT_PLAN WHERE TEMPLATE_ID = ?", Long.class, templateId);
        return n == null ? 0L : n;
    }

    // ------------------------------------------------------------------ plans

    private static Map<String, Object> plan(ResultSet rs, int i) throws SQLException {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", rs.getLong("ID"));
        m.put("name", rs.getString("NAME"));
        m.put("templateId", rs.getLong("TEMPLATE_ID"));
        m.put("templateName", rs.getString("TEMPLATE_NAME"));
        m.put("targetType", rs.getString("TARGET_TYPE"));
        m.put("targetId", rs.getLong("TARGET_ID"));
        m.put("targetName", rs.getString("TARGET_NAME"));
        m.put("cron", rs.getString("CRON"));
        m.put("enabled", rs.getInt("ENABLED") != 0);
        m.put("nextRunAt", Rows.ldt(rs, "NEXT_RUN_AT"));
        m.put("lastRunAt", Rows.ldt(rs, "LAST_RUN_AT"));
        m.put("runningRunId", Rows.longObj(rs, "RUNNING_RUN_ID"));
        m.put("createdBy", rs.getString("CREATED_BY"));
        m.put("createdAt", Rows.ldt(rs, "CREATED_AT"));
        m.put("updatedAt", Rows.ldt(rs, "UPDATED_AT"));
        return m;
    }

    private static final String PLAN_SELECT = "SELECT p.*, t.NAME AS TEMPLATE_NAME, d.NAME AS TARGET_NAME FROM INSPECT_PLAN p "
        + "LEFT JOIN INSPECT_TEMPLATE t ON t.ID = p.TEMPLATE_ID LEFT JOIN DB_INSTANCE d ON d.ID = p.TARGET_ID ";

    public List<Map<String, Object>> listPlans() {
        return jdbc.query(PLAN_SELECT + "ORDER BY p.ID DESC", InspectStore::plan);
    }

    public Map<String, Object> findPlan(long id) {
        List<Map<String, Object>> rows = jdbc.query(PLAN_SELECT + "WHERE p.ID = ?", InspectStore::plan, id);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public void insertPlan(long id, String name, long templateId, String targetType, long targetId, String cron,
                           boolean enabled, LocalDateTime nextRunAt, String createdBy, LocalDateTime now) {
        jdbc.update("INSERT INTO INSPECT_PLAN (ID, NAME, TEMPLATE_ID, TARGET_TYPE, TARGET_ID, CRON, ENABLED, NEXT_RUN_AT, "
                + "CREATED_BY, CREATED_AT, UPDATED_AT) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
            id, name, templateId, targetType, targetId, cron, enabled ? 1 : 0, Rows.ts(nextRunAt), createdBy,
            Rows.ts(now), Rows.ts(now));
    }

    public void updatePlan(long id, String name, long templateId, String targetType, long targetId, String cron,
                           boolean enabled, LocalDateTime nextRunAt, LocalDateTime now) {
        jdbc.update("UPDATE INSPECT_PLAN SET NAME=?, TEMPLATE_ID=?, TARGET_TYPE=?, TARGET_ID=?, CRON=?, ENABLED=?, "
                + "NEXT_RUN_AT=?, UPDATED_AT=? WHERE ID=?",
            name, templateId, targetType, targetId, cron, enabled ? 1 : 0, Rows.ts(nextRunAt), Rows.ts(now), id);
    }

    /** W3 整改 P2：删除 DB 资源时清理指向它的巡检计划（历史 INSPECT_RUN 保留为历史）。 */
    public int deletePlansByTarget(String targetType, long targetId) {
        return jdbc.update("DELETE FROM INSPECT_PLAN WHERE TARGET_TYPE = ? AND TARGET_ID = ?",
            targetType == null ? null : targetType.toUpperCase(), targetId);
    }

    public void deletePlan(long id) {
        jdbc.update("DELETE FROM INSPECT_PLAN WHERE ID = ?", id);
    }

    public List<Long> findDuePlanIds(LocalDateTime now, int limit) {
        // R3.1：之前完全忽略 limit（每次把全部到期计划读进内存）。ROWNUM 放在内层排序之后。
        int n = Math.max(1, Math.min(limit, 500));
        return jdbc.queryForList("SELECT ID FROM (SELECT ID FROM INSPECT_PLAN WHERE ENABLED = 1 "
            + "AND NEXT_RUN_AT IS NOT NULL AND NEXT_RUN_AT <= ? ORDER BY NEXT_RUN_AT, ID) T WHERE ROWNUM <= ?",
            Long.class, Rows.ts(now), n);
    }

    /** 条件抢占：只有 RUNNING_RUN_ID 为空时成功（同计划不并发重入）。 */
    public int claimPlan(long planId, long runId, LocalDateTime lastRunAt) {
        return jdbc.update("UPDATE INSPECT_PLAN SET RUNNING_RUN_ID=?, LAST_RUN_AT=?, UPDATED_AT=? "
            + "WHERE ID=? AND RUNNING_RUN_ID IS NULL", runId, Rows.ts(lastRunAt), Rows.ts(lastRunAt), planId);
    }

    public int releasePlan(long planId, long runId) {
        return jdbc.update("UPDATE INSPECT_PLAN SET RUNNING_RUN_ID = NULL WHERE ID = ? AND RUNNING_RUN_ID = ?",
            planId, runId);
    }

    public int schedulePlan(long planId, LocalDateTime nextRunAt) {
        return jdbc.update("UPDATE INSPECT_PLAN SET NEXT_RUN_AT = ? WHERE ID = ?", Rows.ts(nextRunAt), planId);
    }

    /** 启动恢复：把上次进程遗留的 RUNNING 运行标记为 ERROR，并清空计划上的抢占标记。 */
    public int recoverInterruptedRuns(LocalDateTime now) {
        int n = jdbc.update("UPDATE INSPECT_RUN SET STATUS='ERROR', FINISHED_AT=?, SUMMARY=COALESCE(SUMMARY, '') || ' [平台重启，执行中断]' "
            + "WHERE STATUS = 'RUNNING'", Rows.ts(now));
        jdbc.update("UPDATE INSPECT_PLAN SET RUNNING_RUN_ID = NULL WHERE RUNNING_RUN_ID IS NOT NULL");
        return n;
    }

    public boolean runIsActive(long runId) {
        Long n = jdbc.queryForObject("SELECT COUNT(*) FROM INSPECT_RUN WHERE ID = ? AND STATUS = 'RUNNING'",
            Long.class, runId);
        return n != null && n > 0;
    }

    // ------------------------------------------------------------------ runs / results

    private static Map<String, Object> run(ResultSet rs, int i) throws SQLException {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", rs.getLong("ID"));
        m.put("planId", Rows.longObj(rs, "PLAN_ID"));
        m.put("planName", rs.getString("PLAN_NAME"));
        m.put("templateId", rs.getLong("TEMPLATE_ID"));
        m.put("templateName", rs.getString("TEMPLATE_NAME"));
        m.put("triggerType", rs.getString("TRIGGER_TYPE"));
        m.put("targetType", rs.getString("TARGET_TYPE"));
        m.put("targetId", Rows.longObj(rs, "TARGET_ID"));
        m.put("targetName", rs.getString("TARGET_NAME"));
        m.put("status", rs.getString("STATUS"));
        m.put("startedAt", Rows.ldt(rs, "STARTED_AT"));
        m.put("finishedAt", Rows.ldt(rs, "FINISHED_AT"));
        m.put("summary", rs.getString("SUMMARY"));
        m.put("totalItems", rs.getInt("TOTAL_ITEMS"));
        m.put("passCount", rs.getInt("PASS_COUNT"));
        m.put("warnCount", rs.getInt("WARN_COUNT"));
        m.put("failCount", rs.getInt("FAIL_COUNT"));
        m.put("errorCount", rs.getInt("ERROR_COUNT"));
        m.put("reportFileId", Rows.longObj(rs, "REPORT_FILE_ID"));
        m.put("createdBy", rs.getString("CREATED_BY"));
        m.put("createdAt", Rows.ldt(rs, "CREATED_AT"));
        return m;
    }

    private static final String RUN_SELECT = "SELECT r.*, p.NAME AS PLAN_NAME, d.NAME AS TARGET_NAME FROM INSPECT_RUN r "
        + "LEFT JOIN INSPECT_PLAN p ON p.ID = r.PLAN_ID LEFT JOIN DB_INSTANCE d ON d.ID = r.TARGET_ID ";

    public List<Map<String, Object>> listRuns(Long planId, String status, int limit) {
        return listRuns(planId, status, limit, null);
    }

    /**
     * W3 审计整改 P1：对象范围下推到 SQL（而不是 SQL 先 limit 再内存过滤，避免受限用户漏掉可见记录）。
     * visibleTargets == null 表示不限（superAdmin/后台）；空集合表示无可见对象。
     */
    public List<Map<String, Object>> listRuns(Long planId, String status, int limit, java.util.Set<Long> visibleTargets) {
        StringBuilder sql = new StringBuilder(RUN_SELECT).append("WHERE 1=1");
        List<Object> args = new ArrayList<>();
        if (planId != null) {
            sql.append(" AND r.PLAN_ID = ?");
            args.add(planId);
        }
        if (status != null && !status.isBlank()) {
            sql.append(" AND r.STATUS = ?");
            args.add(status.trim().toUpperCase());
        }
        if (visibleTargets != null) {
            if (visibleTargets.isEmpty()) {
                return java.util.List.of();
            }
            sql.append(" AND r.TARGET_ID IN (");
            int n = 0;
            for (Long id : visibleTargets) {
                sql.append(n++ == 0 ? "?" : ",?");
                args.add(id);
            }
            sql.append(")");
        }
        sql.append(" ORDER BY r.ID DESC");
        int lim = Math.max(1, Math.min(limit, 200));
        java.util.List<Object> all = new ArrayList<>(args);
        all.add(lim);
        String wrapped = "SELECT * FROM (SELECT ROWNUM RN, T.* FROM (" + sql + ") T WHERE ROWNUM <= ?) WHERE RN > 0";
        return jdbc.query(wrapped, InspectStore::run, all.toArray());
    }

    public Map<String, Object> findRun(long id) {
        List<Map<String, Object>> rows = jdbc.query(RUN_SELECT + "WHERE r.ID = ?", InspectStore::run, id);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public long insertRun(long id, Long planId, long templateId, String templateName, String triggerType,
                          String targetType, Long targetId, String status, LocalDateTime startedAt,
                          String createdBy, LocalDateTime now) {
        jdbc.update("INSERT INTO INSPECT_RUN (ID, PLAN_ID, TEMPLATE_ID, TEMPLATE_NAME, TRIGGER_TYPE, TARGET_TYPE, TARGET_ID, "
                + "STATUS, STARTED_AT, TOTAL_ITEMS, PASS_COUNT, WARN_COUNT, FAIL_COUNT, ERROR_COUNT, CREATED_BY, CREATED_AT) "
                + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 0, 0, 0, 0, 0, ?, ?)",
            id, planId, templateId, templateName, triggerType, targetType, targetId, status, Rows.ts(startedAt),
            createdBy, Rows.ts(now));
        return id;
    }

    public void finishRun(long id, String status, LocalDateTime finishedAt, String summary, int total, int pass,
                          int warn, int fail, int error, Long reportFileId) {
        jdbc.update("UPDATE INSPECT_RUN SET STATUS=?, FINISHED_AT=?, SUMMARY=?, TOTAL_ITEMS=?, PASS_COUNT=?, WARN_COUNT=?, "
                + "FAIL_COUNT=?, ERROR_COUNT=?, REPORT_FILE_ID=? WHERE ID=?",
            status, Rows.ts(finishedAt), summary, total, pass, warn, fail, error, reportFileId, id);
    }

    private static Map<String, Object> result(ResultSet rs, int i) throws SQLException {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", rs.getLong("ID"));
        m.put("runId", rs.getLong("RUN_ID"));
        m.put("itemId", Rows.longObj(rs, "ITEM_ID"));
        m.put("itemName", rs.getString("ITEM_NAME"));
        m.put("seq", rs.getInt("SEQ"));
        m.put("status", rs.getString("STATUS"));
        m.put("observed", rs.getString("OBSERVED"));
        m.put("expected", rs.getString("EXPECTED"));
        m.put("message", rs.getString("MESSAGE"));
        m.put("elapsedMs", Rows.longObj(rs, "ELAPSED_MS"));
        m.put("errorText", rs.getString("ERROR_TEXT"));
        m.put("createdAt", Rows.ldt(rs, "CREATED_AT"));
        return m;
    }

    public void insertResult(long id, long runId, Long itemId, String itemName, int seq, String status,
                             String observed, String expected, String message, Long elapsedMs, String errorText,
                             LocalDateTime now) {
        jdbc.update("INSERT INTO INSPECT_RESULT (ID, RUN_ID, ITEM_ID, ITEM_NAME, SEQ, STATUS, OBSERVED, EXPECTED, MESSAGE, "
                + "ELAPSED_MS, ERROR_TEXT, CREATED_AT) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
            id, runId, itemId, itemName, seq, status, cut(observed, 2000), cut(expected, 500), cut(message, 1000),
            elapsedMs, cut(errorText, 2000), Rows.ts(now));
    }

    public List<Map<String, Object>> listResults(long runId) {
        return jdbc.query("SELECT * FROM INSPECT_RESULT WHERE RUN_ID = ? ORDER BY SEQ, ID", InspectStore::result, runId);
    }

    public long countRunsSince(LocalDateTime since, java.util.Collection<Long> dbIds) {
        if (dbIds != null && dbIds.isEmpty()) {
            return 0L;
        }
        if (dbIds == null) {
            Long n = jdbc.queryForObject("SELECT COUNT(*) FROM INSPECT_RUN WHERE STARTED_AT >= ?", Long.class,
                Rows.ts(since));
            return n == null ? 0L : n;
        }
        StringBuilder sb = new StringBuilder("SELECT COUNT(*) FROM INSPECT_RUN WHERE STARTED_AT >= ? AND TARGET_TYPE='DB' AND TARGET_ID IN (");
        List<Object> args = new ArrayList<>();
        args.add(Rows.ts(since));
        for (Long id : dbIds) {
            sb.append(sb.charAt(sb.length() - 1) == '(' ? "?" : ",?");
            args.add(id);
        }
        sb.append(")");
        Long n = jdbc.queryForObject(sb.toString(), Long.class, args.toArray());
        return n == null ? 0L : n;
    }

    public long countBadRunsSince(LocalDateTime since, java.util.Collection<Long> dbIds) {
        if (dbIds != null && dbIds.isEmpty()) {
            return 0L;
        }
        String base = "SELECT COUNT(*) FROM INSPECT_RUN WHERE STARTED_AT >= ? AND STATUS IN ('FAIL','ERROR','WARN')";
        List<Object> args = new ArrayList<>();
        args.add(Rows.ts(since));
        StringBuilder sb = new StringBuilder(base);
        if (dbIds != null) {
            sb.append(" AND TARGET_TYPE='DB' AND TARGET_ID IN (");
            for (Long id : dbIds) {
                sb.append(sb.charAt(sb.length() - 1) == '(' ? "?" : ",?");
                args.add(id);
            }
            sb.append(")");
        }
        Long n = jdbc.queryForObject(sb.toString(), Long.class, args.toArray());
        return n == null ? 0L : n;
    }

    public Map<String, Object> latestRunSummary() {
        List<Map<String, Object>> rows = jdbc.query("SELECT * FROM (" + RUN_SELECT + "WHERE r.STATUS <> 'RUNNING' ORDER BY r.ID DESC) WHERE ROWNUM <= 1",
            InspectStore::run);
        if (rows.isEmpty()) {
            return null;
        }
        Map<String, Object> r = rows.get(0);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", r.get("id"));
        m.put("status", r.get("status"));
        m.put("startedAt", r.get("startedAt"));
        m.put("targetName", r.get("targetName"));
        return m;
    }

    // ------------------------------------------------------------------ report files

    private static Map<String, Object> report(ResultSet rs, int i) throws SQLException {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", rs.getLong("ID"));
        m.put("reportType", rs.getString("REPORT_TYPE"));
        m.put("ownerType", rs.getString("OWNER_TYPE"));
        m.put("ownerId", rs.getLong("OWNER_ID"));
        m.put("filename", rs.getString("FILENAME"));
        m.put("storagePath", rs.getString("STORAGE_PATH"));
        m.put("sha256", rs.getString("SHA256"));
        m.put("sizeBytes", rs.getLong("SIZE_BYTES"));
        m.put("createdBy", rs.getString("CREATED_BY"));
        m.put("createdAt", Rows.ldt(rs, "CREATED_AT"));
        return m;
    }

    public long insertReportFile(long id, String reportType, String ownerType, long ownerId, String filename,
                                 String storagePath, String sha256, long size, String createdBy, LocalDateTime now) {
        jdbc.update("INSERT INTO REPORT_FILE (ID, REPORT_TYPE, OWNER_TYPE, OWNER_ID, FILENAME, STORAGE_PATH, SHA256, "
                + "SIZE_BYTES, CREATED_BY, CREATED_AT) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
            id, reportType, ownerType, ownerId, filename, storagePath, sha256, size, createdBy, Rows.ts(now));
        return id;
    }

    public Map<String, Object> findReportFile(long id) {
        List<Map<String, Object>> rows = jdbc.query("SELECT * FROM REPORT_FILE WHERE ID = ?", InspectStore::report, id);
        return rows.isEmpty() ? null : rows.get(0);
    }

    // ------------------------------------------------------------------ W4.6 retention

    /** 过期巡检运行引用（只选已结束且 STARTED_AT 早于 cutoff 的；RUNNING 永不清理）。 */
    public List<Map<String, Object>> findExpiredRuns(LocalDateTime cutoff, int batch) {
        int lim = Math.max(1, Math.min(batch, 500));
        return jdbc.query("SELECT * FROM (SELECT ID, REPORT_FILE_ID FROM INSPECT_RUN WHERE STATUS <> 'RUNNING' "
                + "AND STARTED_AT < ? ORDER BY ID) WHERE ROWNUM <= ?",
            (rs, i) -> {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("id", rs.getLong("ID"));
                m.put("reportFileId", Rows.longObj(rs, "REPORT_FILE_ID"));
                return m;
            }, Rows.ts(cutoff), lim);
    }

    public List<Map<String, Object>> reportFilesForOwner(String ownerType, long ownerId) {
        return jdbc.query("SELECT * FROM REPORT_FILE WHERE OWNER_TYPE = ? AND OWNER_ID = ? ORDER BY ID",
            InspectStore::report, ownerType, ownerId);
    }

    public int deleteResultsForRun(long runId) {
        return jdbc.update("DELETE FROM INSPECT_RESULT WHERE RUN_ID = ?", runId);
    }

    public int deleteReportFilesForOwner(String ownerType, long ownerId) {
        return jdbc.update("DELETE FROM REPORT_FILE WHERE OWNER_TYPE = ? AND OWNER_ID = ?", ownerType, ownerId);
    }

    /** 只删除已结束的运行行（WHERE STATUS<>'RUNNING' 再保证一次不误删并发运行）。 */
    public int deleteExpiredRun(long runId) {
        return jdbc.update("DELETE FROM INSPECT_RUN WHERE ID = ? AND STATUS <> 'RUNNING'", runId);
    }

        /** DM8 VARCHAR 按 UTF-8 字节计长：按字节安全截断，避免中文内容截断后仍超列宽。 */
    private static String cut(String s, int max) {
        if (s == null) {
            return null;
        }
        if (s.getBytes(java.nio.charset.StandardCharsets.UTF_8).length <= max) {
            return s;
        }
        StringBuilder sb = new StringBuilder();
        int bytes = 0;
        for (int i = 0; i < s.length(); ) {
            int cp = s.codePointAt(i);
            int n = Character.charCount(cp);
            int cb = new String(Character.toChars(cp)).getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
            if (bytes + cb > max) {
                break;
            }
            sb.appendCodePoint(cp);
            bytes += cb;
            i += n;
        }
        return sb.toString();
    }
}
