package com.southgrid.demx.store;

import com.southgrid.demx.model.Models.AlertEvent;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** W2.1 告警模板/配置/静默/事件处置动作存储（V010）。 */
@Repository
public class AlertPlatformStore {
    public record TemplateRow(long id, String name, String description, boolean enabled, boolean builtin,
                              Long createdBy, LocalDateTime createdAt, LocalDateTime updatedAt) {
    }

    public record TemplateRuleRow(long id, long templateId, int seq, String metric, String compareOp,
                                  double thresholdValue, int windowSec, String aggFunc, int consecutiveTimes,
                                  int durationSec, String severity, boolean enabled, String description) {
    }

    public record ConfigRow(long id, String name, String description, long templateId, String targetType,
                            long targetId, boolean enabled, Long createdBy, LocalDateTime createdAt,
                            LocalDateTime updatedAt) {
    }

    public record SilenceRow(long id, String name, String scopeType, Long scopeId, String resourceType,
                             LocalDateTime startAt, LocalDateTime endAt, String reason, Long createdBy,
                             String createdByName, LocalDateTime createdAt, LocalDateTime cancelledAt) {
    }

    public record ActionRow(long id, long eventId, String action, String fromStatus, String toStatus,
                            Long actorUserId, String actorName, String note, LocalDateTime createdAt) {
    }

    private final JdbcTemplate jdbc;

    public AlertPlatformStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public long nextId() {
        Long id = jdbc.queryForObject("SELECT SEQ_DEMX.NEXTVAL FROM DUAL", Long.class);
        return id == null ? 0L : id;
    }

    // ------------------------------------------------------------------ templates

    private static TemplateRow mapTemplate(ResultSet rs, int i) throws SQLException {
        return new TemplateRow(rs.getLong("ID"), rs.getString("NAME"), rs.getString("DESCRIPTION"),
            Rows.bool(rs, "ENABLED"), Rows.bool(rs, "BUILTIN"), Rows.longObj(rs, "CREATED_BY"),
            Rows.ldt(rs, "CREATED_AT"), Rows.ldt(rs, "UPDATED_AT"));
    }

    private static final String TEMPLATE_COLS = "ID, NAME, DESCRIPTION, ENABLED, BUILTIN, CREATED_BY, CREATED_AT, "
        + "UPDATED_AT";

    public List<TemplateRow> listTemplates() {
        return jdbc.query("SELECT " + TEMPLATE_COLS + " FROM ALERT_TEMPLATE WHERE DELETED_AT IS NULL ORDER BY ID",
            AlertPlatformStore::mapTemplate);
    }

    public TemplateRow findTemplate(long id) {
        List<TemplateRow> l = jdbc.query("SELECT " + TEMPLATE_COLS + " FROM ALERT_TEMPLATE "
            + "WHERE ID=? AND DELETED_AT IS NULL", AlertPlatformStore::mapTemplate, id);
        return l.isEmpty() ? null : l.get(0);
    }

    public TemplateRow findTemplateByName(String name) {
        List<TemplateRow> l = jdbc.query("SELECT " + TEMPLATE_COLS + " FROM ALERT_TEMPLATE "
            + "WHERE NAME=? AND DELETED_AT IS NULL", AlertPlatformStore::mapTemplate, name);
        return l.isEmpty() ? null : l.get(0);
    }

    public void insertTemplate(long id, String name, String description, boolean enabled, boolean builtin,
                               Long createdBy, LocalDateTime now) {
        jdbc.update("INSERT INTO ALERT_TEMPLATE (ID, NAME, DESCRIPTION, ENABLED, BUILTIN, CREATED_BY, CREATED_AT, "
                + "UPDATED_AT) VALUES (?,?,?,?,?,?,?,?)",
            id, name, description, enabled ? 1 : 0, builtin ? 1 : 0, createdBy, Rows.ts(now), Rows.ts(now));
    }

    public int updateTemplate(long id, String name, String description, boolean enabled, LocalDateTime now) {
        return jdbc.update("UPDATE ALERT_TEMPLATE SET NAME=?, DESCRIPTION=?, ENABLED=?, UPDATED_AT=? "
            + "WHERE ID=? AND DELETED_AT IS NULL", name, description, enabled ? 1 : 0, Rows.ts(now), id);
    }

    public int softDeleteTemplate(long id, LocalDateTime now) {
        return jdbc.update("UPDATE ALERT_TEMPLATE SET DELETED_AT=?, ENABLED=0, UPDATED_AT=? "
            + "WHERE ID=? AND DELETED_AT IS NULL", Rows.ts(now), Rows.ts(now), id);
    }

    public int countActiveConfigsByTemplate(long templateId) {
        Long n = jdbc.queryForObject("SELECT COUNT(*) FROM ALERT_CONFIG WHERE TEMPLATE_ID=? AND DELETED_AT IS NULL",
            Long.class, templateId);
        return n == null ? 0 : n.intValue();
    }

    private static TemplateRuleRow mapRule(ResultSet rs, int i) throws SQLException {
        return new TemplateRuleRow(rs.getLong("ID"), rs.getLong("TEMPLATE_ID"), rs.getInt("SEQ"),
            rs.getString("METRIC"), rs.getString("COMPARE_OP"), rs.getDouble("THRESHOLD_VALUE"),
            rs.getInt("WINDOW_SEC"), rs.getString("AGG_FUNC"), rs.getInt("CONSECUTIVE_TIMES"),
            rs.getInt("DURATION_SEC"), rs.getString("SEVERITY"), Rows.bool(rs, "ENABLED"),
            rs.getString("DESCRIPTION"));
    }

    private static final String RULE_COLS = "ID, TEMPLATE_ID, SEQ, METRIC, COMPARE_OP, THRESHOLD_VALUE, WINDOW_SEC, "
        + "AGG_FUNC, CONSECUTIVE_TIMES, DURATION_SEC, SEVERITY, ENABLED, DESCRIPTION";

    public List<TemplateRuleRow> listTemplateRules(long templateId) {
        return jdbc.query("SELECT " + RULE_COLS + " FROM ALERT_TEMPLATE_RULE WHERE TEMPLATE_ID=? ORDER BY SEQ, ID",
            AlertPlatformStore::mapRule, templateId);
    }

    public TemplateRuleRow findTemplateRule(long id) {
        List<TemplateRuleRow> l = jdbc.query("SELECT " + RULE_COLS + " FROM ALERT_TEMPLATE_RULE WHERE ID=?",
            AlertPlatformStore::mapRule, id);
        return l.isEmpty() ? null : l.get(0);
    }

    public void insertTemplateRule(long id, long templateId, int seq, String metric, String compareOp,
                                   double threshold, int windowSec, String aggFunc, int consecutive,
                                   int durationSec, String severity, boolean enabled, String description) {
        jdbc.update("INSERT INTO ALERT_TEMPLATE_RULE (" + RULE_COLS + ") VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)",
            id, templateId, seq, metric, compareOp, threshold, windowSec, aggFunc, consecutive, durationSec,
            severity, enabled ? 1 : 0, description);
    }

    public int deleteTemplateRules(long templateId) {
        return jdbc.update("DELETE FROM ALERT_TEMPLATE_RULE WHERE TEMPLATE_ID=?", templateId);
    }

    /** W2 审批整改 P0-6：就地更新保留的模板规则（ID 不变，配置生成规则可继续按 TEMPLATE_RULE_ID 匹配）。 */
    public int updateTemplateRule(long id, int seq, String metric, String compareOp, double threshold, int windowSec,
                                  String aggFunc, int consecutive, int durationSec, String severity, boolean enabled,
                                  String description) {
        return jdbc.update("UPDATE ALERT_TEMPLATE_RULE SET SEQ=?, METRIC=?, COMPARE_OP=?, THRESHOLD_VALUE=?, "
                + "WINDOW_SEC=?, AGG_FUNC=?, CONSECUTIVE_TIMES=?, DURATION_SEC=?, SEVERITY=?, ENABLED=?, "
                + "DESCRIPTION=? WHERE ID=?",
            seq, metric, compareOp, threshold, windowSec, aggFunc, consecutive, durationSec, severity,
            enabled ? 1 : 0, description, id);
    }

    public void deleteTemplateRule(long id) {
        jdbc.update("DELETE FROM ALERT_TEMPLATE_RULE WHERE ID=?", id);
    }

    // ------------------------------------------------------------------ configs

    private static final String CONFIG_COLS = "ID, NAME, DESCRIPTION, TEMPLATE_ID, TARGET_TYPE, TARGET_ID, ENABLED, "
        + "CREATED_BY, CREATED_AT, UPDATED_AT";

    private static ConfigRow mapConfig(ResultSet rs, int i) throws SQLException {
        return new ConfigRow(rs.getLong("ID"), rs.getString("NAME"), rs.getString("DESCRIPTION"),
            rs.getLong("TEMPLATE_ID"), rs.getString("TARGET_TYPE"), rs.getLong("TARGET_ID"), Rows.bool(rs, "ENABLED"),
            Rows.longObj(rs, "CREATED_BY"), Rows.ldt(rs, "CREATED_AT"), Rows.ldt(rs, "UPDATED_AT"));
    }

    public List<ConfigRow> listConfigs() {
        return jdbc.query("SELECT " + CONFIG_COLS + " FROM ALERT_CONFIG WHERE DELETED_AT IS NULL ORDER BY ID",
            AlertPlatformStore::mapConfig);
    }

    public List<ConfigRow> listConfigsByTemplate(long templateId) {
        return jdbc.query("SELECT " + CONFIG_COLS + " FROM ALERT_CONFIG WHERE TEMPLATE_ID=? AND DELETED_AT IS NULL "
            + "ORDER BY ID", AlertPlatformStore::mapConfig, templateId);
    }

    public List<ConfigRow> listConfigsByTarget(String targetType, long targetId) {
        return jdbc.query("SELECT " + CONFIG_COLS + " FROM ALERT_CONFIG WHERE TARGET_TYPE=? AND TARGET_ID=? "
            + "AND DELETED_AT IS NULL ORDER BY ID", AlertPlatformStore::mapConfig, targetType, targetId);
    }

    public ConfigRow findConfig(long id) {
        List<ConfigRow> l = jdbc.query("SELECT " + CONFIG_COLS + " FROM ALERT_CONFIG WHERE ID=? AND DELETED_AT IS NULL",
            AlertPlatformStore::mapConfig, id);
        return l.isEmpty() ? null : l.get(0);
    }

    public ConfigRow findConfigByName(String name) {
        List<ConfigRow> l = jdbc.query("SELECT " + CONFIG_COLS + " FROM ALERT_CONFIG WHERE NAME=? "
            + "AND DELETED_AT IS NULL", AlertPlatformStore::mapConfig, name);
        return l.isEmpty() ? null : l.get(0);
    }

    public void insertConfig(long id, String name, String description, long templateId, String targetType,
                             long targetId, boolean enabled, Long createdBy, LocalDateTime now) {
        jdbc.update("INSERT INTO ALERT_CONFIG (ID, NAME, DESCRIPTION, TEMPLATE_ID, TARGET_TYPE, TARGET_ID, ENABLED, "
                + "CREATED_BY, CREATED_AT, UPDATED_AT) VALUES (?,?,?,?,?,?,?,?,?,?)",
            id, name, description, templateId, targetType, targetId, enabled ? 1 : 0, createdBy,
            Rows.ts(now), Rows.ts(now));
    }

    public int updateConfig(long id, String name, String description, long templateId, String targetType,
                            long targetId, boolean enabled, LocalDateTime now) {
        return jdbc.update("UPDATE ALERT_CONFIG SET NAME=?, DESCRIPTION=?, TEMPLATE_ID=?, TARGET_TYPE=?, TARGET_ID=?, "
                + "ENABLED=?, UPDATED_AT=? WHERE ID=? AND DELETED_AT IS NULL",
            name, description, templateId, targetType, targetId, enabled ? 1 : 0, Rows.ts(now), id);
    }

    public int softDeleteConfig(long id, LocalDateTime now) {
        return jdbc.update("UPDATE ALERT_CONFIG SET DELETED_AT=?, ENABLED=0, UPDATED_AT=? "
            + "WHERE ID=? AND DELETED_AT IS NULL", Rows.ts(now), Rows.ts(now), id);
    }

    // ------------------------------------------------------------------ silences

    private static final String SILENCE_COLS = "ID, NAME, SCOPE_TYPE, SCOPE_ID, RESOURCE_TYPE, START_AT, END_AT, "
        + "REASON, CREATED_BY, CREATED_BY_NAME, CREATED_AT, CANCELLED_AT";

    private static SilenceRow mapSilence(ResultSet rs, int i) throws SQLException {
        return new SilenceRow(rs.getLong("ID"), rs.getString("NAME"), rs.getString("SCOPE_TYPE"),
            Rows.longObj(rs, "SCOPE_ID"), rs.getString("RESOURCE_TYPE"), Rows.ldt(rs, "START_AT"),
            Rows.ldt(rs, "END_AT"), rs.getString("REASON"), Rows.longObj(rs, "CREATED_BY"),
            rs.getString("CREATED_BY_NAME"), Rows.ldt(rs, "CREATED_AT"), Rows.ldt(rs, "CANCELLED_AT"));
    }

    public List<SilenceRow> listSilences(boolean includeCancelled) {
        return jdbc.query("SELECT " + SILENCE_COLS + " FROM ALERT_SILENCE "
            + (includeCancelled ? "" : "WHERE CANCELLED_AT IS NULL ") + "ORDER BY ID DESC", AlertPlatformStore::mapSilence);
    }

    public SilenceRow findSilence(long id) {
        List<SilenceRow> l = jdbc.query("SELECT " + SILENCE_COLS + " FROM ALERT_SILENCE WHERE ID=?",
            AlertPlatformStore::mapSilence, id);
        return l.isEmpty() ? null : l.get(0);
    }

    public void insertSilence(long id, String name, String scopeType, Long scopeId, String resourceType,
                              LocalDateTime startAt, LocalDateTime endAt, String reason, Long createdBy,
                              String createdByName, LocalDateTime now) {
        jdbc.update("INSERT INTO ALERT_SILENCE (ID, NAME, SCOPE_TYPE, SCOPE_ID, RESOURCE_TYPE, START_AT, END_AT, "
                + "REASON, CREATED_BY, CREATED_BY_NAME, CREATED_AT) VALUES (?,?,?,?,?,?,?,?,?,?,?)",
            id, name, scopeType, scopeId, resourceType, Rows.ts(startAt), Rows.ts(endAt), reason, createdBy,
            createdByName, Rows.ts(now));
    }

    public int cancelSilence(long id, LocalDateTime now) {
        return jdbc.update("UPDATE ALERT_SILENCE SET CANCELLED_AT=? WHERE ID=? AND CANCELLED_AT IS NULL",
            Rows.ts(now), id);
    }

    public int deleteExpiredSilences(LocalDateTime before) {
        return jdbc.update("DELETE FROM ALERT_SILENCE WHERE END_AT < ?", Rows.ts(before));
    }

    // ------------------------------------------------------------------ event actions / status transitions

    public AlertEvent lockEvent(long id) {
        List<AlertEvent> l = jdbc.query("SELECT * FROM ALERT_EVENT WHERE ID=? FOR UPDATE", AlertStore::mapEvent, id);
        return l.isEmpty() ? null : l.get(0);
    }

    public int markAcknowledged(long id, LocalDateTime now, String actor) {
        return jdbc.update("UPDATE ALERT_EVENT SET STATUS='ACKNOWLEDGED', ACKNOWLEDGED_AT=?, ACKNOWLEDGED_BY=?, "
            + "UPDATED_AT=? WHERE ID=?", Rows.ts(now), actor, Rows.ts(now), id);
    }

    public int markIgnored(long id, LocalDateTime now, String actor) {
        return jdbc.update("UPDATE ALERT_EVENT SET STATUS='IGNORED', IGNORED_AT=?, IGNORED_BY=?, UPDATED_AT=? "
            + "WHERE ID=?", Rows.ts(now), actor, Rows.ts(now), id);
    }

    public int markClosed(long id, LocalDateTime now, String actor) {
        return jdbc.update("UPDATE ALERT_EVENT SET STATUS='CLOSED', CLOSED_AT=?, CLOSED_BY=?, RESOLVED_AT=?, "
            + "UPDATED_AT=? WHERE ID=?", Rows.ts(now), actor, Rows.ts(now), Rows.ts(now), id);
    }

    public void insertAction(long id, long eventId, String action, String fromStatus, String toStatus,
                             Long actorUserId, String actorName, String note, LocalDateTime now) {
        jdbc.update("INSERT INTO ALERT_EVENT_ACTION (ID, EVENT_ID, ACTION, FROM_STATUS, TO_STATUS, ACTOR_USER_ID, "
                + "ACTOR_NAME, NOTE, CREATED_AT) VALUES (?,?,?,?,?,?,?,?,?)",
            id, eventId, action, fromStatus, toStatus, actorUserId, actorName, note, Rows.ts(now));
    }

    public List<ActionRow> listActions(long eventId) {
        return jdbc.query("SELECT ID, EVENT_ID, ACTION, FROM_STATUS, TO_STATUS, ACTOR_USER_ID, ACTOR_NAME, NOTE, "
                + "CREATED_AT FROM ALERT_EVENT_ACTION WHERE EVENT_ID=? ORDER BY CREATED_AT, ID",
            (rs, i) -> new ActionRow(rs.getLong("ID"), rs.getLong("EVENT_ID"), rs.getString("ACTION"),
                rs.getString("FROM_STATUS"), rs.getString("TO_STATUS"), Rows.longObj(rs, "ACTOR_USER_ID"),
                rs.getString("ACTOR_NAME"), rs.getString("NOTE"), Rows.ldt(rs, "CREATED_AT")), eventId);
    }

    public List<ActionRow> listRecentActions(int limit) {
        int n = Math.max(1, Math.min(limit, 500));
        return jdbc.query("SELECT * FROM (SELECT ID, EVENT_ID, ACTION, FROM_STATUS, TO_STATUS, ACTOR_USER_ID, "
                + "ACTOR_NAME, NOTE, CREATED_AT FROM ALERT_EVENT_ACTION ORDER BY CREATED_AT DESC, ID DESC) T "
                + "WHERE ROWNUM <= " + n,
            (rs, i) -> new ActionRow(rs.getLong("ID"), rs.getLong("EVENT_ID"), rs.getString("ACTION"),
                rs.getString("FROM_STATUS"), rs.getString("TO_STATUS"), Rows.longObj(rs, "ACTOR_USER_ID"),
                rs.getString("ACTOR_NAME"), rs.getString("NOTE"), Rows.ldt(rs, "CREATED_AT")));
    }
}
