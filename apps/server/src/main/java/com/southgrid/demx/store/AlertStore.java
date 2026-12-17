package com.southgrid.demx.store;

import com.southgrid.demx.model.Models.AlertEvent;
import com.southgrid.demx.model.Models.AlertRule;
import com.southgrid.demx.model.Models.AlertState;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** 告警规则 / 事件 / 连续命中状态（V001 + V002）。 */
@Repository
public class AlertStore {
    private static final String RULE_COLS =
        "ID, NAME, TARGET_TYPE, METRIC, COMPARE_OP, THRESHOLD_VALUE, CONSECUTIVE_TIMES, DURATION_SEC, SEVERITY, "
            + "ENABLED, DESCRIPTION, CREATED_AT, UPDATED_AT";
    private static final String EVENT_COLS =
        "ID, RULE_ID, RESOURCE_TYPE, RESOURCE_ID, STATUS, STARTED_AT, RESOLVED_AT, TRIGGER_VALUE, LAST_VALUE, "
            + "CONSECUTIVE_COUNT, LAST_EVALUATED_AT, MESSAGE, CREATED_AT, UPDATED_AT";
    private static final String STATE_COLS =
        "ID, RULE_ID, RESOURCE_TYPE, RESOURCE_ID, CONSECUTIVE_COUNT, FIRST_HIT_AT, LAST_EVALUATED_AT, LAST_VALUE, "
            + "UPDATED_AT";

    private final JdbcTemplate jdbc;

    /** 供单元测试内存实现继承使用（不走 JDBC）。 */
    protected AlertStore() {
        this.jdbc = null;
    }

    @org.springframework.beans.factory.annotation.Autowired
    public AlertStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public long nextId() {
        Long id = jdbc.queryForObject("SELECT SEQ_DEMX.NEXTVAL FROM DUAL", Long.class);
        return id == null ? 0L : id;
    }

    public static AlertRule mapRule(ResultSet rs, int rowNum) throws SQLException {
        return new AlertRule(
            rs.getLong("ID"), rs.getString("NAME"), rs.getString("TARGET_TYPE"), rs.getString("METRIC"),
            rs.getString("COMPARE_OP"), rs.getDouble("THRESHOLD_VALUE"), rs.getInt("CONSECUTIVE_TIMES"),
            rs.getInt("DURATION_SEC"), rs.getString("SEVERITY"), Rows.bool(rs, "ENABLED"),
            rs.getString("DESCRIPTION"), Rows.ldt(rs, "CREATED_AT"), Rows.ldt(rs, "UPDATED_AT"));
    }

    public static AlertEvent mapEvent(ResultSet rs, int rowNum) throws SQLException {
        return new AlertEvent(
            rs.getLong("ID"), rs.getLong("RULE_ID"), rs.getString("RESOURCE_TYPE"), rs.getLong("RESOURCE_ID"),
            rs.getString("STATUS"), Rows.ldt(rs, "STARTED_AT"), Rows.ldt(rs, "RESOLVED_AT"),
            Rows.doubleObj(rs, "TRIGGER_VALUE"), Rows.doubleObj(rs, "LAST_VALUE"), rs.getInt("CONSECUTIVE_COUNT"),
            Rows.ldt(rs, "LAST_EVALUATED_AT"), rs.getString("MESSAGE"), Rows.ldt(rs, "CREATED_AT"),
            Rows.ldt(rs, "UPDATED_AT"));
    }

    public static AlertState mapState(ResultSet rs, int rowNum) throws SQLException {
        return new AlertState(
            rs.getLong("ID"), rs.getLong("RULE_ID"), rs.getString("RESOURCE_TYPE"), rs.getLong("RESOURCE_ID"),
            rs.getInt("CONSECUTIVE_COUNT"), Rows.ldt(rs, "FIRST_HIT_AT"), Rows.ldt(rs, "LAST_EVALUATED_AT"),
            Rows.doubleObj(rs, "LAST_VALUE"), Rows.ldt(rs, "UPDATED_AT"));
    }

    // ------------------------------------------------------------------ rules

    public List<AlertRule> listRules() {
        return jdbc.query("SELECT " + RULE_COLS + " FROM ALERT_RULE ORDER BY ID", AlertStore::mapRule);
    }

    public AlertRule findRule(long id) {
        List<AlertRule> list = jdbc.query("SELECT " + RULE_COLS + " FROM ALERT_RULE WHERE ID=?", AlertStore::mapRule, id);
        return list.isEmpty() ? null : list.get(0);
    }

    public List<AlertRule> findEnabledRules(String targetType, String metric) {
        return jdbc.query("SELECT " + RULE_COLS + " FROM ALERT_RULE WHERE ENABLED=1 AND TARGET_TYPE=? AND METRIC=? "
            + "ORDER BY ID", AlertStore::mapRule, targetType, metric);
    }

    public void insertRule(AlertRule r) {
        jdbc.update("INSERT INTO ALERT_RULE (ID, NAME, TARGET_TYPE, METRIC, COMPARE_OP, THRESHOLD_VALUE, "
                + "CONSECUTIVE_TIMES, DURATION_SEC, SEVERITY, ENABLED, DESCRIPTION, CREATED_AT, UPDATED_AT) "
                + "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)",
            r.id(), r.name(), r.targetType(), r.metric(), r.compareOp(), r.thresholdValue(), r.consecutiveTimes(),
            r.durationSec(), r.severity(), r.enabled() ? 1 : 0, r.description(), Rows.ts(r.createdAt()),
            Rows.ts(r.updatedAt()));
    }

    public void updateRule(AlertRule r) {
        jdbc.update("UPDATE ALERT_RULE SET NAME=?, TARGET_TYPE=?, METRIC=?, COMPARE_OP=?, THRESHOLD_VALUE=?, "
                + "CONSECUTIVE_TIMES=?, DURATION_SEC=?, SEVERITY=?, ENABLED=?, DESCRIPTION=?, UPDATED_AT=? WHERE ID=?",
            r.name(), r.targetType(), r.metric(), r.compareOp(), r.thresholdValue(), r.consecutiveTimes(),
            r.durationSec(), r.severity(), r.enabled() ? 1 : 0, r.description(), Rows.ts(r.updatedAt()), r.id());
    }

    public void deleteRule(long id) {
        jdbc.update("DELETE FROM ALERT_RULE WHERE ID=?", id);
    }

    public void deleteStatesForRule(long ruleId) {
        jdbc.update("DELETE FROM ALERT_STATE WHERE RULE_ID=?", ruleId);
    }

    public void deletePolicyForRule(long ruleId) {
        jdbc.update("DELETE FROM ALERT_RULE WHERE ID=?", ruleId);
    }

    // ------------------------------------------------------------------ events

    public AlertEvent findEvent(long id) {
        List<AlertEvent> list = jdbc.query("SELECT " + EVENT_COLS + " FROM ALERT_EVENT WHERE ID=?", AlertStore::mapEvent, id);
        return list.isEmpty() ? null : list.get(0);
    }

    public AlertEvent findActiveEvent(long ruleId, String resourceType, long resourceId) {
        List<AlertEvent> list = jdbc.query("SELECT " + EVENT_COLS + " FROM ALERT_EVENT WHERE RULE_ID=? "
            + "AND RESOURCE_TYPE=? AND RESOURCE_ID=? AND STATUS='ACTIVE' ORDER BY ID", AlertStore::mapEvent,
            ruleId, resourceType, resourceId);
        return list.isEmpty() ? null : list.get(0);
    }

    public List<AlertEvent> listEvents(String status, Long ruleId, String resourceType, Long resourceId, int limit) {
        int n = Math.max(1, Math.min(limit, 500));
        StringBuilder sql = new StringBuilder("SELECT * FROM (SELECT " + EVENT_COLS + " FROM ALERT_EVENT WHERE 1=1");
        List<Object> args = new ArrayList<>();
        if (status != null && !status.isBlank()) {
            sql.append(" AND STATUS=?");
            args.add(status.trim());
        }
        if (ruleId != null) {
            sql.append(" AND RULE_ID=?");
            args.add(ruleId);
        }
        if (resourceType != null && !resourceType.isBlank()) {
            sql.append(" AND RESOURCE_TYPE=?");
            args.add(resourceType.trim());
        }
        if (resourceId != null) {
            sql.append(" AND RESOURCE_ID=?");
            args.add(resourceId);
        }
        sql.append(" ORDER BY COALESCE(LAST_EVALUATED_AT, STARTED_AT) DESC, ID DESC) T WHERE ROWNUM <= ").append(n);
        return jdbc.query(sql.toString(), AlertStore::mapEvent, args.toArray());
    }

    public void insertEvent(AlertEvent e) {
        jdbc.update("INSERT INTO ALERT_EVENT (ID, RULE_ID, RESOURCE_TYPE, RESOURCE_ID, STATUS, STARTED_AT, "
                + "RESOLVED_AT, TRIGGER_VALUE, LAST_VALUE, CONSECUTIVE_COUNT, LAST_EVALUATED_AT, MESSAGE, "
                + "CREATED_AT, UPDATED_AT) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
            e.id(), e.ruleId(), e.resourceType(), e.resourceId(), e.status(), Rows.ts(e.startedAt()),
            Rows.ts(e.resolvedAt()), e.triggerValue(), e.lastValue(), e.consecutiveCount(),
            Rows.ts(e.lastEvaluatedAt()), e.message(), Rows.ts(e.createdAt()), Rows.ts(e.updatedAt()));
    }

    public void updateEvent(AlertEvent e) {
        jdbc.update("UPDATE ALERT_EVENT SET STATUS=?, RESOLVED_AT=?, TRIGGER_VALUE=?, LAST_VALUE=?, "
                + "CONSECUTIVE_COUNT=?, LAST_EVALUATED_AT=?, MESSAGE=?, UPDATED_AT=? WHERE ID=?",
            e.status(), Rows.ts(e.resolvedAt()), e.triggerValue(), e.lastValue(), e.consecutiveCount(),
            Rows.ts(e.lastEvaluatedAt()), e.message(), Rows.ts(e.updatedAt()), e.id());
    }

    public void resolveActiveEventsForRule(long ruleId, LocalDateTime now, String note) {
        List<AlertEvent> active = jdbc.query("SELECT " + EVENT_COLS + " FROM ALERT_EVENT WHERE RULE_ID=? "
            + "AND STATUS='ACTIVE'", AlertStore::mapEvent, ruleId);
        for (AlertEvent e : active) {
            String msg = e.message() == null ? note : e.message() + "；" + note;
            if (msg.length() > 1000) {
                msg = msg.substring(0, 1000);
            }
            jdbc.update("UPDATE ALERT_EVENT SET STATUS='RESOLVED', RESOLVED_AT=?, UPDATED_AT=?, MESSAGE=? WHERE ID=?",
                Rows.ts(now), Rows.ts(now), msg, e.id());
        }
    }

    // ------------------------------------------------------------------ states

    public AlertState findState(long ruleId, String resourceType, long resourceId) {
        List<AlertState> list = jdbc.query("SELECT " + STATE_COLS + " FROM ALERT_STATE WHERE RULE_ID=? "
            + "AND RESOURCE_TYPE=? AND RESOURCE_ID=?", AlertStore::mapState, ruleId, resourceType, resourceId);
        return list.isEmpty() ? null : list.get(0);
    }

    public void insertState(AlertState s) {
        jdbc.update("INSERT INTO ALERT_STATE (ID, RULE_ID, RESOURCE_TYPE, RESOURCE_ID, CONSECUTIVE_COUNT, "
                + "FIRST_HIT_AT, LAST_EVALUATED_AT, LAST_VALUE, UPDATED_AT) VALUES (?,?,?,?,?,?,?,?,?)",
            s.id(), s.ruleId(), s.resourceType(), s.resourceId(), s.consecutiveCount(), Rows.ts(s.firstHitAt()),
            Rows.ts(s.lastEvaluatedAt()), s.lastValue(), Rows.ts(s.updatedAt()));
    }

    public void updateState(AlertState s) {
        jdbc.update("UPDATE ALERT_STATE SET CONSECUTIVE_COUNT=?, FIRST_HIT_AT=?, LAST_EVALUATED_AT=?, LAST_VALUE=?, "
                + "UPDATED_AT=? WHERE ID=?",
            s.consecutiveCount(), Rows.ts(s.firstHitAt()), Rows.ts(s.lastEvaluatedAt()), s.lastValue(),
            Rows.ts(s.updatedAt()), s.id());
    }

    public List<AlertEvent> listActiveEvents() {
        return jdbc.query("SELECT " + EVENT_COLS + " FROM ALERT_EVENT WHERE STATUS='ACTIVE' ORDER BY ID",
            AlertStore::mapEvent);
    }
}
