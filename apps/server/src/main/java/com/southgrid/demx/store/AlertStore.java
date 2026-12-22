package com.southgrid.demx.store;

import com.southgrid.demx.model.Models.AlertEvent;
import com.southgrid.demx.model.Models.AlertRule;
import com.southgrid.demx.model.Models.AlertState;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 告警规则 / 事件 / 连续命中状态（V001 + V002 + V007）。
 *
 * <p>W1.5：规则逻辑删除（DELETED_AT）并带 RULE_VERSION；规则写与评估使用数据库行锁
 * （lockEnabledRules / lockRule 的 SELECT ... FOR UPDATE）串行化；事件固化规则快照。
 */
@Repository
public class AlertStore {
    private static final String RULE_COLS =
        "ID, NAME, TARGET_TYPE, METRIC, COMPARE_OP, THRESHOLD_VALUE, CONSECUTIVE_TIMES, DURATION_SEC, SEVERITY, "
            + "ENABLED, DESCRIPTION, CREATED_AT, UPDATED_AT, DELETED_AT, RULE_VERSION, CONFIG_ID, "
            + "TARGET_RESOURCE_ID, TEMPLATE_RULE_ID";
    private static final String EVENT_COLS =
        "ID, RULE_ID, RESOURCE_TYPE, RESOURCE_ID, STATUS, STARTED_AT, RESOLVED_AT, TRIGGER_VALUE, LAST_VALUE, "
            + "CONSECUTIVE_COUNT, LAST_EVALUATED_AT, MESSAGE, CREATED_AT, UPDATED_AT, RULE_NAME, TARGET_TYPE, "
            + "METRIC, COMPARE_OP, THRESHOLD_VALUE, SEVERITY, DURATION_SEC, CONSECUTIVE_TIMES, ACKNOWLEDGED_AT, "
            + "ACKNOWLEDGED_BY, IGNORED_AT, IGNORED_BY, CLOSED_AT, CLOSED_BY";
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
            rs.getString("DESCRIPTION"), Rows.ldt(rs, "CREATED_AT"), Rows.ldt(rs, "UPDATED_AT"),
            Rows.ldt(rs, "DELETED_AT"), rs.getInt("RULE_VERSION"), Rows.longObj(rs, "CONFIG_ID"),
            Rows.longObj(rs, "TARGET_RESOURCE_ID"), Rows.longObj(rs, "TEMPLATE_RULE_ID"));
    }

    public static AlertEvent mapEvent(ResultSet rs, int rowNum) throws SQLException {
        return new AlertEvent(
            rs.getLong("ID"), rs.getLong("RULE_ID"), rs.getString("RESOURCE_TYPE"), rs.getLong("RESOURCE_ID"),
            rs.getString("STATUS"), Rows.ldt(rs, "STARTED_AT"), Rows.ldt(rs, "RESOLVED_AT"),
            Rows.doubleObj(rs, "TRIGGER_VALUE"), Rows.doubleObj(rs, "LAST_VALUE"), rs.getInt("CONSECUTIVE_COUNT"),
            Rows.ldt(rs, "LAST_EVALUATED_AT"), rs.getString("MESSAGE"), Rows.ldt(rs, "CREATED_AT"),
            Rows.ldt(rs, "UPDATED_AT"), rs.getString("RULE_NAME"), rs.getString("TARGET_TYPE"),
            rs.getString("METRIC"), rs.getString("COMPARE_OP"), Rows.doubleObj(rs, "THRESHOLD_VALUE"),
            rs.getString("SEVERITY"), Rows.intObj(rs, "DURATION_SEC"), Rows.intObj(rs, "CONSECUTIVE_TIMES"),
            Rows.ldt(rs, "ACKNOWLEDGED_AT"), rs.getString("ACKNOWLEDGED_BY"), Rows.ldt(rs, "IGNORED_AT"),
            rs.getString("IGNORED_BY"), Rows.ldt(rs, "CLOSED_AT"), rs.getString("CLOSED_BY"));
    }

    public static AlertState mapState(ResultSet rs, int rowNum) throws SQLException {
        return new AlertState(
            rs.getLong("ID"), rs.getLong("RULE_ID"), rs.getString("RESOURCE_TYPE"), rs.getLong("RESOURCE_ID"),
            rs.getInt("CONSECUTIVE_COUNT"), Rows.ldt(rs, "FIRST_HIT_AT"), Rows.ldt(rs, "LAST_EVALUATED_AT"),
            Rows.doubleObj(rs, "LAST_VALUE"), Rows.ldt(rs, "UPDATED_AT"));
    }

    // ------------------------------------------------------------------ rules

    public List<AlertRule> listRules() {
        return jdbc.query("SELECT " + RULE_COLS + " FROM ALERT_RULE WHERE DELETED_AT IS NULL ORDER BY ID",
            AlertStore::mapRule);
    }

    public AlertRule findRule(long id) {
        List<AlertRule> list = jdbc.query("SELECT " + RULE_COLS
            + " FROM ALERT_RULE WHERE ID=? AND DELETED_AT IS NULL", AlertStore::mapRule, id);
        return list.isEmpty() ? null : list.get(0);
    }

    /**
     * R2.1：给定规则 ID 中哪些已逻辑删除（DELETED_AT 非空）。列表页一次性批量查询，避免 eventMap N+1；
     * 旧 findRule/lockRule 只返回未删除规则，不能用它们判断删除状态。
     */
    public Set<Long> deletedRuleIds(Collection<Long> ruleIds) {
        if (ruleIds == null || ruleIds.isEmpty()) {
            return Set.of();
        }
        List<Long> ids = new ArrayList<>(new LinkedHashSet<>(ruleIds));
        Set<Long> out = new HashSet<>();
        for (int i = 0; i < ids.size(); i += 500) {
            List<Long> chunk = ids.subList(i, Math.min(ids.size(), i + 500));
            String placeholders = String.join(",", java.util.Collections.nCopies(chunk.size(), "?"));
            out.addAll(jdbc.queryForList("SELECT ID FROM ALERT_RULE WHERE DELETED_AT IS NOT NULL AND ID IN ("
                + placeholders + ")", Long.class, chunk.toArray()));
        }
        return out;
    }

    public List<AlertRule> findEnabledRules(String targetType, String metric) {
        return jdbc.query("SELECT " + RULE_COLS + " FROM ALERT_RULE WHERE ENABLED=1 AND DELETED_AT IS NULL "
            + "AND TARGET_TYPE=? AND METRIC=? ORDER BY ID", AlertStore::mapRule, targetType, metric);
    }

    /** W2：某告警配置生成的未删除规则（含停用的），用于配置同步/停用/删除。 */
    public List<AlertRule> listRulesByConfig(long configId) {
        return jdbc.query("SELECT " + RULE_COLS + " FROM ALERT_RULE WHERE CONFIG_ID=? AND DELETED_AT IS NULL "
            + "ORDER BY ID", AlertStore::mapRule, configId);
    }

    public List<AlertRule> findConfiguredRule(long configId, long templateRuleId, String targetType, long targetId) {
        return jdbc.query("SELECT " + RULE_COLS + " FROM ALERT_RULE WHERE CONFIG_ID=? AND TEMPLATE_RULE_ID=? "
            + "AND TARGET_TYPE=? AND TARGET_RESOURCE_ID=? AND DELETED_AT IS NULL ORDER BY ID",
            AlertStore::mapRule, configId, templateRuleId, targetType, targetId);
    }

    /**
     * W1 审批整改 P0-5：评估前先以全局确定顺序（ID 升序）取候选启用规则，再逐行 FOR UPDATE 加锁，
     * 避免按样本输入顺序交叉加锁导致数据库 AB-BA 死锁（本方法本身不加锁）。
     */
    public List<AlertRule> listEnabledRules() {
        return jdbc.query("SELECT " + RULE_COLS + " FROM ALERT_RULE WHERE ENABLED=1 AND DELETED_AT IS NULL ORDER BY ID",
            AlertStore::mapRule);
    }

    /**
     * W1.5：在当前事务内对匹配的启用规则行加数据库行锁并读取最新已提交版本。
     * 与 lockRule/updateRule/softDeleteRule 的同一行锁互斥：规则写与评估无法交错读取半套规则。
     */
    public List<AlertRule> lockEnabledRules(String targetType, String metric) {
        return jdbc.query("SELECT " + RULE_COLS + " FROM ALERT_RULE WHERE ENABLED=1 AND DELETED_AT IS NULL "
            + "AND TARGET_TYPE=? AND METRIC=? ORDER BY ID FOR UPDATE", AlertStore::mapRule, targetType, metric);
    }

    /** 在当前事务内对未删除规则加行锁；不存在/已删除返回 null。 */
    public AlertRule lockRule(long id) {
        List<AlertRule> list = jdbc.query("SELECT " + RULE_COLS
            + " FROM ALERT_RULE WHERE ID=? AND DELETED_AT IS NULL FOR UPDATE", AlertStore::mapRule, id);
        return list.isEmpty() ? null : list.get(0);
    }

    public void insertRule(AlertRule r) {
        jdbc.update("INSERT INTO ALERT_RULE (ID, NAME, TARGET_TYPE, METRIC, COMPARE_OP, THRESHOLD_VALUE, "
                + "CONSECUTIVE_TIMES, DURATION_SEC, SEVERITY, ENABLED, DESCRIPTION, CREATED_AT, UPDATED_AT, "
                + "RULE_VERSION, CONFIG_ID, TARGET_RESOURCE_ID, TEMPLATE_RULE_ID) "
                + "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
            r.id(), r.name(), r.targetType(), r.metric(), r.compareOp(), r.thresholdValue(), r.consecutiveTimes(),
            r.durationSec(), r.severity(), r.enabled() ? 1 : 0, r.description(), Rows.ts(r.createdAt()),
            Rows.ts(r.updatedAt()), r.version(), r.configId(), r.targetResourceId(), r.templateRuleId());
    }

    /** 更新未删除规则并原子递增版本；返回值 0 表示规则已被删除/不存在。 */
    public int updateRule(AlertRule r) {
        return jdbc.update("UPDATE ALERT_RULE SET NAME=?, TARGET_TYPE=?, METRIC=?, COMPARE_OP=?, THRESHOLD_VALUE=?, "
                + "CONSECUTIVE_TIMES=?, DURATION_SEC=?, SEVERITY=?, ENABLED=?, DESCRIPTION=?, UPDATED_AT=?, "
                + "RULE_VERSION=COALESCE(RULE_VERSION,0)+1, CONFIG_ID=?, TARGET_RESOURCE_ID=?, TEMPLATE_RULE_ID=? "
                + "WHERE ID=? AND DELETED_AT IS NULL",
            r.name(), r.targetType(), r.metric(), r.compareOp(), r.thresholdValue(), r.consecutiveTimes(),
            r.durationSec(), r.severity(), r.enabled() ? 1 : 0, r.description(), Rows.ts(r.updatedAt()),
            r.configId(), r.targetResourceId(), r.templateRuleId(), r.id());
    }

    /** 兼容旧调用：物理删除（W1 引擎已改用 archiveRule + softDeleteRule；保留用于测试替身）。 */
    public void deleteRule(long id) {
        jdbc.update("DELETE FROM ALERT_RULE WHERE ID=?", id);
    }

    /** W1.5：把规则完整定义归档，供历史审计/追溯。 */
    public void archiveRule(AlertRule r, LocalDateTime now) {
        jdbc.update("INSERT INTO ALERT_RULE_ARCHIVE (ID, NAME, TARGET_TYPE, METRIC, COMPARE_OP, THRESHOLD_VALUE, "
                + "CONSECUTIVE_TIMES, DURATION_SEC, SEVERITY, ENABLED, DESCRIPTION, CREATED_AT, UPDATED_AT, "
                + "RULE_VERSION, DELETED_AT, ARCHIVED_AT, CONFIG_ID, TARGET_RESOURCE_ID, TEMPLATE_RULE_ID) "
                + "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
            r.id(), r.name(), r.targetType(), r.metric(), r.compareOp(), r.thresholdValue(), r.consecutiveTimes(),
            r.durationSec(), r.severity(), r.enabled() ? 1 : 0, r.description(), Rows.ts(r.createdAt()),
            Rows.ts(r.updatedAt()), r.version(), Rows.ts(now), Rows.ts(now), r.configId(), r.targetResourceId(),
            r.templateRuleId());
    }

    /** W1.5：逻辑删除未删除规则并递增版本；历史事件保留快照。 */
    public int softDeleteRule(long id, LocalDateTime now) {
        return jdbc.update("UPDATE ALERT_RULE SET DELETED_AT=?, ENABLED=0, UPDATED_AT=?, "
            + "RULE_VERSION=COALESCE(RULE_VERSION,0)+1 WHERE ID=? AND DELETED_AT IS NULL", Rows.ts(now), Rows.ts(now), id);
    }

    public void deleteStatesForRule(long ruleId) {
        jdbc.update("DELETE FROM ALERT_STATE WHERE RULE_ID=?", ruleId);
        jdbc.update("DELETE FROM ALERT_CLOSE_SUPPRESSION WHERE RULE_ID=?", ruleId);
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
            + "AND RESOURCE_TYPE=? AND RESOURCE_ID=? AND STATUS IN ('ACTIVE','ACKNOWLEDGED','IGNORED') "
            + "ORDER BY ID", AlertStore::mapEvent,
            ruleId, resourceType, resourceId);
        return list.isEmpty() ? null : list.get(0);
    }

    /**
     * W2 审批整改 P0-2：评估事务内对“未结事件”行加数据库锁（规则行锁之后的第二把锁，与 dispose 的
     * 规则→事件锁顺序一致）；CLOSED 是终态，不在此查询内（其抑制由 ALERT_CLOSE_SUPPRESSION 负责）。
     */
    public AlertEvent lockActiveEvent(long ruleId, String resourceType, long resourceId) {
        List<AlertEvent> list = jdbc.query("SELECT " + EVENT_COLS + " FROM ALERT_EVENT WHERE RULE_ID=? "
            + "AND RESOURCE_TYPE=? AND RESOURCE_ID=? AND STATUS IN ('ACTIVE','ACKNOWLEDGED','IGNORED') "
            + "ORDER BY ID FOR UPDATE", AlertStore::mapEvent, ruleId, resourceType, resourceId);
        return list.isEmpty() ? null : list.get(0);
    }

    // ------------------------------------------------------------ W2 审批整改：CLOSED 抑制

    public Long findCloseSuppression(long ruleId, String resourceType, long resourceId) {
        List<Long> list = jdbc.queryForList("SELECT EVENT_ID FROM ALERT_CLOSE_SUPPRESSION WHERE RULE_ID=? "
            + "AND RESOURCE_TYPE=? AND RESOURCE_ID=?", Long.class, ruleId, resourceType, resourceId);
        return list.isEmpty() ? null : list.get(0);
    }

    /** 人工关闭时登记抑制（同一 rule×resource 只保留一条）；由 dispose 在同一事务内调用。 */
    public void insertCloseSuppression(long id, long ruleId, String resourceType, long resourceId, long eventId,
                                       LocalDateTime now) {
        jdbc.update("DELETE FROM ALERT_CLOSE_SUPPRESSION WHERE RULE_ID=? AND RESOURCE_TYPE=? AND RESOURCE_ID=?",
            ruleId, resourceType, resourceId);
        jdbc.update("INSERT INTO ALERT_CLOSE_SUPPRESSION (ID, RULE_ID, RESOURCE_TYPE, RESOURCE_ID, EVENT_ID, "
            + "CREATED_AT) VALUES (?,?,?,?,?,?)", id, ruleId, resourceType, resourceId, eventId, Rows.ts(now));
    }

    public void deleteCloseSuppression(long ruleId, String resourceType, long resourceId) {
        jdbc.update("DELETE FROM ALERT_CLOSE_SUPPRESSION WHERE RULE_ID=? AND RESOURCE_TYPE=? AND RESOURCE_ID=?",
            ruleId, resourceType, resourceId);
    }

    public List<AlertEvent> listEvents(String status, Long ruleId, String resourceType, Long resourceId, int limit) {
        int n = Math.max(1, Math.min(limit, 500));
        StringBuilder sql = new StringBuilder("SELECT * FROM (SELECT " + EVENT_COLS + " FROM ALERT_EVENT WHERE 1=1");
        List<Object> args = new ArrayList<>();
        if (status != null && !status.isBlank()) {
            String st = status.trim().toUpperCase(java.util.Locale.ROOT);
            if ("ACTIVE".equals(st) || "OPEN".equals(st)) {
                // W2：活动告警 = 尚未恢复/关闭的事件（ACTIVE / ACKNOWLEDGED / IGNORED）。
                // 与 AlertEngine.activeSummary 的 total 口径保持一致（W1 之前只有 ACTIVE，语义兼容）。
                sql.append(" AND STATUS IN ('ACTIVE','ACKNOWLEDGED','IGNORED')");
            } else {
                sql.append(" AND STATUS=?");
                args.add(st);
            }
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
                + "CREATED_AT, UPDATED_AT, RULE_NAME, TARGET_TYPE, METRIC, COMPARE_OP, THRESHOLD_VALUE, SEVERITY, "
                + "DURATION_SEC, CONSECUTIVE_TIMES) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
            e.id(), e.ruleId(), e.resourceType(), e.resourceId(), e.status(), Rows.ts(e.startedAt()),
            Rows.ts(e.resolvedAt()), e.triggerValue(), e.lastValue(), e.consecutiveCount(),
            Rows.ts(e.lastEvaluatedAt()), e.message(), Rows.ts(e.createdAt()), Rows.ts(e.updatedAt()),
            e.ruleName(), e.targetType(), e.metric(), e.compareOp(), e.thresholdValue(), e.severity(),
            e.durationSec(), e.consecutiveTimes());
    }

    /** 只更新事件运行态；规则快照列创建后不再修改。 */
    public void updateEvent(AlertEvent e) {
        jdbc.update("UPDATE ALERT_EVENT SET STATUS=?, RESOLVED_AT=?, TRIGGER_VALUE=?, LAST_VALUE=?, "
                + "CONSECUTIVE_COUNT=?, LAST_EVALUATED_AT=?, MESSAGE=?, UPDATED_AT=? WHERE ID=?",
            e.status(), Rows.ts(e.resolvedAt()), e.triggerValue(), e.lastValue(), e.consecutiveCount(),
            Rows.ts(e.lastEvaluatedAt()), e.message(), Rows.ts(e.updatedAt()), e.id());
    }

    public void resolveActiveEventsForRule(long ruleId, LocalDateTime now, String note) {
        List<AlertEvent> active = jdbc.query("SELECT " + EVENT_COLS + " FROM ALERT_EVENT WHERE RULE_ID=? "
            + "AND STATUS IN ('ACTIVE','ACKNOWLEDGED','IGNORED')", AlertStore::mapEvent, ruleId);
        for (AlertEvent e : active) {
            String msg = e.message() == null ? note : e.message() + "；" + note;
            if (msg.length() > 1000) {
                msg = msg.substring(0, 1000);
            }
            jdbc.update("UPDATE ALERT_EVENT SET STATUS='RESOLVED', RESOLVED_AT=?, UPDATED_AT=?, MESSAGE=? WHERE ID=?",
                Rows.ts(now), Rows.ts(now), msg, e.id());
        }
    }

    /** W1 审批整改 P0-5：资源（主机/数据库）删除或规则适用范围变更时关闭其仍为 ACTIVE 的事件。 */
    public void resolveActiveEventsForResource(String resourceType, long resourceId, LocalDateTime now, String note) {
        List<AlertEvent> active = jdbc.query("SELECT " + EVENT_COLS + " FROM ALERT_EVENT WHERE RESOURCE_TYPE=? "
            + "AND RESOURCE_ID=? AND STATUS IN ('ACTIVE','ACKNOWLEDGED','IGNORED')", AlertStore::mapEvent,
            resourceType, resourceId);
        for (AlertEvent e : active) {
            String msg = e.message() == null ? note : e.message() + "；" + note;
            if (msg.length() > 1000) {
                msg = msg.substring(0, 1000);
            }
            jdbc.update("UPDATE ALERT_EVENT SET STATUS='RESOLVED', RESOLVED_AT=?, UPDATED_AT=?, MESSAGE=? WHERE ID=?",
                Rows.ts(now), Rows.ts(now), msg, e.id());
        }
    }

    /** 清理某资源在全部规则下的连续命中状态（资源删除 / 规则目标或指标变化时避免孤立状态）。 */
    public void deleteStatesForResource(String resourceType, long resourceId) {
        jdbc.update("DELETE FROM ALERT_STATE WHERE RESOURCE_TYPE=? AND RESOURCE_ID=?", resourceType, resourceId);
        jdbc.update("DELETE FROM ALERT_CLOSE_SUPPRESSION WHERE RESOURCE_TYPE=? AND RESOURCE_ID=?",
            resourceType, resourceId);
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
        return jdbc.query("SELECT " + EVENT_COLS + " FROM ALERT_EVENT "
                + "WHERE STATUS IN ('ACTIVE','ACKNOWLEDGED','IGNORED') ORDER BY ID",
                AlertStore::mapEvent);
    }
}
