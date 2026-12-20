package com.southgrid.demx.store;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * W1.2 审计日志存储（只追加；本类不提供 update/delete）。
 *
 * <p>AUDIT_LOG 明细在 {@code AuditService} 已完成脱敏与限长；本类只做 SQL 与行映射。</p>
 */
@Repository
public class AuditStore {
    /** 待写入的一条审计（detailJson 已是脱敏后的 JSON 文本）。 */
    public record NewAudit(LocalDateTime eventTime, Long actorUserId, String actorName, String action,
                           String result, String resourceType, String resourceId, String detailJson,
                           String requestId, String clientIp) {
    }

    /** 查询返回的一行。 */
    public record AuditRow(long id, LocalDateTime eventTime, Long actorUserId, String actorName, String action,
                           String result, String resourceType, String resourceId, String detailJson,
                           String requestId, String clientIp) {
    }

    /** 审计查询条件（全部可空，时间已转平台本地时间且为闭区间）。 */
    public record Query(LocalDateTime from, LocalDateTime to, Long userId, String action, String result,
                        String resourceType, String resourceId, String requestId) {
    }

    private static final String COLS = "ID, EVENT_TIME, ACTOR_USER_ID, ACTOR_NAME, ACTION, RESULT, RESOURCE_TYPE, "
        + "RESOURCE_ID, DETAIL_JSON, REQUEST_ID, CLIENT_IP";

    private final JdbcTemplate jdbc;

    public AuditStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    private long nextId() {
        Long id = jdbc.queryForObject("SELECT SEQ_DEMX.NEXTVAL FROM DUAL", Long.class);
        return Objects.requireNonNull(id, "SEQ_DEMX.NEXTVAL returned null");
    }

    /**
     * W1 审批整改 P0-3：审计一律在独立事务（REQUIRES_NEW）中提交，避免业务 @Transactional 回滚
     * 把同一事务里已写入的 FAILURE/DENIED 审计日志静默抹掉（例如改密失败、资源组越权拒绝）。
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public long insert(NewAudit a) {
        long id = nextId();
        jdbc.update("INSERT INTO AUDIT_LOG (ID, EVENT_TIME, ACTOR_USER_ID, ACTOR_NAME, ACTION, RESULT, "
                + "RESOURCE_TYPE, RESOURCE_ID, DETAIL_JSON, REQUEST_ID, CLIENT_IP) "
                + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
            id, Rows.ts(a.eventTime()), a.actorUserId(), a.actorName(), a.action(), a.result(),
            a.resourceType(), a.resourceId(), a.detailJson(), a.requestId(), a.clientIp());
        return id;
    }

    private static String where(Query q, List<Object> args) {
        StringBuilder sql = new StringBuilder(" WHERE 1=1");
        if (q.from() != null) {
            sql.append(" AND EVENT_TIME >= ?");
            args.add(Rows.ts(q.from()));
        }
        if (q.to() != null) {
            sql.append(" AND EVENT_TIME <= ?");
            args.add(Rows.ts(q.to()));
        }
        if (q.userId() != null) {
            sql.append(" AND ACTOR_USER_ID = ?");
            args.add(q.userId());
        }
        if (q.action() != null && !q.action().isBlank()) {
            sql.append(" AND ACTION = ?");
            args.add(q.action());
        }
        if (q.result() != null && !q.result().isBlank()) {
            sql.append(" AND RESULT = ?");
            args.add(q.result());
        }
        if (q.resourceType() != null && !q.resourceType().isBlank()) {
            sql.append(" AND RESOURCE_TYPE = ?");
            args.add(q.resourceType());
        }
        if (q.resourceId() != null && !q.resourceId().isBlank()) {
            sql.append(" AND RESOURCE_ID = ?");
            args.add(q.resourceId());
        }
        if (q.requestId() != null && !q.requestId().isBlank()) {
            sql.append(" AND REQUEST_ID = ?");
            args.add(q.requestId());
        }
        return sql.toString();
    }

    public long count(Query q) {
        List<Object> args = new ArrayList<>();
        String sql = "SELECT COUNT(*) FROM AUDIT_LOG" + where(q, args);
        Long n = jdbc.queryForObject(sql, Long.class, args.toArray());
        return n == null ? 0L : n;
    }

    /** 按 EVENT_TIME DESC, ID DESC 分页；offset 从 0 起。DM8 使用嵌套 ROWNUM。 */
    public List<AuditRow> list(Query q, int limit, int offset) {
        int lim = Math.max(1, limit);
        int off = Math.max(0, offset);
        List<Object> args = new ArrayList<>();
        where(q, args);
        List<Object> all = new ArrayList<>(args);
        all.add(off + lim);
        all.add(off);
        String sql = "SELECT * FROM (SELECT ROWNUM RN, T.* FROM (SELECT " + COLS + " FROM AUDIT_LOG"
            + where(q, args) + " ORDER BY EVENT_TIME DESC, ID DESC) T WHERE ROWNUM <= ?) WHERE RN > ? "
            + "ORDER BY EVENT_TIME DESC, ID DESC";
        return jdbc.query(sql, (rs, i) -> new AuditRow(
            rs.getLong("ID"), Rows.ldt(rs, "EVENT_TIME"), Rows.longObj(rs, "ACTOR_USER_ID"),
            rs.getString("ACTOR_NAME"), rs.getString("ACTION"), rs.getString("RESULT"),
            rs.getString("RESOURCE_TYPE"), rs.getString("RESOURCE_ID"), rs.getString("DETAIL_JSON"),
            rs.getString("REQUEST_ID"), rs.getString("CLIENT_IP")), all.toArray());
    }

    /** W4.5 getAuditRecord：按主键精确查询单条审计（只读；无匹配返回 null）。 */
    public AuditRow findById(long id) {
        List<AuditRow> rows = jdbc.query("SELECT " + COLS + " FROM AUDIT_LOG WHERE ID = ?", (rs, i) -> new AuditRow(
            rs.getLong("ID"), Rows.ldt(rs, "EVENT_TIME"), Rows.longObj(rs, "ACTOR_USER_ID"),
            rs.getString("ACTOR_NAME"), rs.getString("ACTION"), rs.getString("RESULT"),
            rs.getString("RESOURCE_TYPE"), rs.getString("RESOURCE_ID"), rs.getString("DETAIL_JSON"),
            rs.getString("REQUEST_ID"), rs.getString("CLIENT_IP")), id);
        return rows.isEmpty() ? null : rows.get(0);
    }
}
