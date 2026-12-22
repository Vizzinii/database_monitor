package com.southgrid.demx.store;

import com.southgrid.demx.model.AgentCommandModels.AgentCommandRow;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * AGENT_COMMAND 的 DM8 JDBC 实现（W1.6）。
 *
 * <p>保守语法：单表/LEFT JOIN 查询、ROWNUM 分页（沿用 AlertStore/RollupStore 已验证写法）、
 * 条件 UPDATE + affected rows 判断原子 claim/取消/终态迁移；不依赖 RETURNING、CTE、窗口函数。
 * 所有时间由调用方（TimeService）以平台本地时间 LocalDateTime 传入。
 */
@Repository
public class JdbcAgentCommandStore implements AgentCommandStore {
    private static final String COLS =
        "c.ID, c.COMMAND_ID, c.AGENT_ID, h.ID AS HOST_ID, c.TYPE, c.PARAMS_JSON, c.STATUS, c.IDEMPOTENCY_KEY, "
            + "c.CREATED_BY, c.CREATED_AT, c.EXPIRES_AT, c.CLAIMED_AT, c.LEASE_UNTIL, c.STARTED_AT, "
            + "c.FINISHED_AT, c.TIMEOUT_SEC, c.ATTEMPTS, c.RESULT_CODE, c.RESULT_MESSAGE, c.RESULT_JSON, "
            + "c.LEASE_RENEWALS, c.CANCEL_ACK_AT";
    private static final String FROM = " FROM AGENT_COMMAND c LEFT JOIN HOST h ON h.AGENT_ID = c.AGENT_ID ";

    /** 与 AgentCommandService.MAX_ATTEMPTS 一致：租约到期且 attempts 达此值才由 sweep 判 TIMEOUT。 */
    private static final int LEASE_MAX_ATTEMPTS = 3;

    private final JdbcTemplate jdbc;

    public JdbcAgentCommandStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public long nextId() {
        Long id = jdbc.queryForObject("SELECT SEQ_DEMX.NEXTVAL FROM DUAL", Long.class);
        return Objects.requireNonNull(id);
    }

    private AgentCommandRow map(ResultSet rs, int rowNum) throws SQLException {
        return new AgentCommandRow(
            rs.getLong("ID"),
            rs.getString("COMMAND_ID"),
            rs.getString("AGENT_ID"),
            Rows.longObj(rs, "HOST_ID"),
            rs.getString("TYPE"),
            rs.getString("PARAMS_JSON"),
            rs.getString("STATUS"),
            rs.getString("IDEMPOTENCY_KEY"),
            Rows.longObj(rs, "CREATED_BY"),
            Rows.ldt(rs, "CREATED_AT"),
            Rows.ldt(rs, "EXPIRES_AT"),
            Rows.ldt(rs, "CLAIMED_AT"),
            Rows.ldt(rs, "LEASE_UNTIL"),
            Rows.ldt(rs, "STARTED_AT"),
            Rows.ldt(rs, "FINISHED_AT"),
            Rows.intObj(rs, "TIMEOUT_SEC"),
            rs.getInt("ATTEMPTS"),
            rs.getString("RESULT_CODE"),
            rs.getString("RESULT_MESSAGE"),
            rs.getString("RESULT_JSON"),
            rs.getInt("LEASE_RENEWALS"),
            Rows.ldt(rs, "CANCEL_ACK_AT"));
    }

    private AgentCommandRow firstOrNull(List<AgentCommandRow> list) {
        return list.isEmpty() ? null : list.get(0);
    }

    @Override
    public void insert(AgentCommandRow row) {
        jdbc.update("INSERT INTO AGENT_COMMAND (ID, COMMAND_ID, AGENT_ID, TYPE, PARAMS_JSON, STATUS, "
                + "IDEMPOTENCY_KEY, CREATED_BY, CREATED_AT, EXPIRES_AT, CLAIMED_AT, LEASE_UNTIL, STARTED_AT, "
                + "FINISHED_AT, TIMEOUT_SEC, ATTEMPTS, RESULT_CODE, RESULT_MESSAGE, RESULT_JSON, LEASE_RENEWALS, "
                + "CANCEL_ACK_AT) "
                + "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
            row.id(), row.commandId(), row.agentId(), row.type(), row.paramsJson(), row.status(),
            row.idempotencyKey(), row.createdBy(), Rows.ts(row.createdAt()), Rows.ts(row.expiresAt()),
            Rows.ts(row.claimedAt()), Rows.ts(row.leaseUntil()), Rows.ts(row.startedAt()), Rows.ts(row.finishedAt()),
            row.timeoutSec(), row.attempts(), row.resultCode(), row.resultMessage(), row.resultJson(),
            row.leaseRenewals(), Rows.ts(row.cancelAckAt()));
    }

    @Override
    public AgentCommandRow findById(long id) {
        return firstOrNull(jdbc.query("SELECT " + COLS + FROM + " WHERE c.ID = ?", this::map, id));
    }

    @Override
    public AgentCommandRow findByCommandId(String commandId) {
        return firstOrNull(jdbc.query("SELECT " + COLS + FROM + " WHERE c.COMMAND_ID = ?", this::map, commandId));
    }

    @Override
    public AgentCommandRow findByIdempotencyKey(String agentId, String idempotencyKey) {
        if (idempotencyKey == null || idempotencyKey.isEmpty()) {
            return null;
        }
        return firstOrNull(jdbc.query("SELECT " + COLS + FROM + " WHERE c.AGENT_ID = ? AND c.IDEMPOTENCY_KEY = ?",
            this::map, agentId, idempotencyKey));
    }

    private static String where(String agentId, Long hostId, String status, String type, Set<Long> visibleHostIds,
                                List<Object> args) {
        java.util.List<String> conds = new java.util.ArrayList<>();
        if (agentId != null) {
            conds.add("c.AGENT_ID = ?");
            args.add(agentId);
        }
        if (hostId != null) {
            conds.add("h.ID = ?");
            args.add(hostId);
        }
        if (status != null) {
            conds.add("c.STATUS = ?");
            args.add(status);
        }
        if (type != null) {
            conds.add("c.TYPE = ?");
            args.add(type);
        }
        if (visibleHostIds != null) {
            StringBuilder in = new StringBuilder("h.ID IN (");
            boolean first = true;
            for (Long id : visibleHostIds) {
                if (!first) {
                    in.append(',');
                }
                in.append('?');
                args.add(id);
                first = false;
            }
            in.append(')');
            conds.add(in.toString());
        }
        // 无任何条件时返回空串；不使用 1=1 等方言差异写法。
        return conds.isEmpty() ? "" : " WHERE " + String.join(" AND ", conds);
    }

    @Override
    public List<AgentCommandRow> list(String agentId, Long hostId, String status, String type,
                                      Set<Long> visibleHostIds, int limit, int offset) {
        if (visibleHostIds != null && visibleHostIds.isEmpty()) {
            return List.of();
        }
        int safeLimit = Math.max(0, Math.min(limit, 1000));
        int safeOffset = Math.max(0, offset);
        if (safeLimit == 0) {
            return List.of();
        }
        List<Object> args = new ArrayList<>();
        String where = where(agentId, hostId, status, type, visibleHostIds, args);
        String inner = "SELECT " + COLS + FROM + where + " ORDER BY c.CREATED_AT DESC, c.ID DESC";
        // DM8/Oracle 兼容分页：内层取前 offset+limit 行，外层按 RN 过滤；整数均已做范围收敛，不含外部输入拼接。
        String sql = "SELECT * FROM (SELECT T.*, ROWNUM RN FROM (" + inner + ") T WHERE ROWNUM <= "
            + (safeOffset + safeLimit) + ") WHERE RN > " + safeOffset;
        return jdbc.query(sql, this::map, args.toArray());
    }

    @Override
    public long count(String agentId, Long hostId, String status, String type, Set<Long> visibleHostIds) {
        if (visibleHostIds != null && visibleHostIds.isEmpty()) {
            return 0L;
        }
        List<Object> args = new ArrayList<>();
        String where = where(agentId, hostId, status, type, visibleHostIds, args);
        Long n = jdbc.queryForObject("SELECT COUNT(*) FROM AGENT_COMMAND c LEFT JOIN HOST h ON h.AGENT_ID = c.AGENT_ID"
            + where, Long.class, args.toArray());
        return n == null ? 0L : n;
    }

    @Override
    public List<AgentCommandRow> findClaimCandidates(String agentId, LocalDateTime now, int maxAttempts, int limit) {
        int n = Math.max(1, Math.min(limit, 100));
        String inner = "SELECT " + COLS + FROM
            + " WHERE c.AGENT_ID = ? AND c.FINISHED_AT IS NULL AND ("
            + "(c.STATUS = 'PENDING' AND c.EXPIRES_AT > ?) "
            + "OR (c.STATUS IN ('CLAIMED','RUNNING') AND c.LEASE_UNTIL IS NOT NULL AND c.LEASE_UNTIL < ? "
            + "AND c.ATTEMPTS < ? AND c.EXPIRES_AT > ?)) ORDER BY c.CREATED_AT ASC, c.ID ASC";
        String sql = "SELECT * FROM (" + inner + ") T WHERE ROWNUM <= " + n;
        return jdbc.query(sql, this::map, agentId, Rows.ts(now), Rows.ts(now), maxAttempts, Rows.ts(now));
    }

    @Override
    public List<AgentCommandRow> findActive(LocalDateTime now, int limit) {
        int n = Math.max(1, Math.min(limit, 1000));
        // R2.3：只按“当前确实需要到期/超时扫描”的条件取数，避免长期活跃命令超过 limit 时饿死清理。
        String inner = "SELECT " + COLS + FROM
            + " WHERE c.FINISHED_AT IS NULL AND c.STATUS IN ('PENDING','CLAIMED','RUNNING') AND ("
            + "c.EXPIRES_AT <= ? "
            + "OR (c.STATUS='RUNNING' AND c.STARTED_AT IS NOT NULL AND c.LEASE_RENEWALS = 0 "
            + "AND DATEDIFF(SS, c.STARTED_AT, ?) >= CASE WHEN c.TIMEOUT_SEC IS NULL OR c.TIMEOUT_SEC < 1 THEN 30 "
            + "WHEN c.TIMEOUT_SEC > 300 THEN 300 ELSE c.TIMEOUT_SEC END) "
            + "OR (c.STATUS IN ('CLAIMED','RUNNING') AND c.LEASE_UNTIL IS NOT NULL AND c.LEASE_UNTIL < ? AND c.ATTEMPTS >= ?)"
            + ") ORDER BY c.ID ASC";
        String sql = "SELECT * FROM (" + inner + ") T WHERE ROWNUM <= " + n;
        return jdbc.query(sql, this::map, Rows.ts(now), Rows.ts(now), Rows.ts(now), LEASE_MAX_ATTEMPTS);
    }

    @Override
    public int claimPending(long id, LocalDateTime now, LocalDateTime leaseUntil) {
        return jdbc.update("UPDATE AGENT_COMMAND SET STATUS='CLAIMED', CLAIMED_AT=?, LEASE_UNTIL=?, "
                + "ATTEMPTS=ATTEMPTS+1 WHERE ID=? AND STATUS='PENDING' AND FINISHED_AT IS NULL AND EXPIRES_AT > ?",
            Rows.ts(now), Rows.ts(leaseUntil), id, Rows.ts(now));
    }

    @Override
    public int reclaimExpired(long id, LocalDateTime now, LocalDateTime leaseUntil, int maxAttempts) {
        return jdbc.update("UPDATE AGENT_COMMAND SET STATUS='CLAIMED', CLAIMED_AT=?, LEASE_UNTIL=?, "
                + "ATTEMPTS=ATTEMPTS+1, STARTED_AT=NULL, LEASE_RENEWALS=0, CANCEL_ACK_AT=NULL "
                + "WHERE ID=? AND STATUS IN ('CLAIMED','RUNNING') "
                + "AND FINISHED_AT IS NULL AND LEASE_UNTIL IS NOT NULL AND LEASE_UNTIL < ? AND ATTEMPTS < ? "
                + "AND EXPIRES_AT > ?",
            Rows.ts(now), Rows.ts(leaseUntil), id, Rows.ts(now), maxAttempts, Rows.ts(now));
    }

    @Override
    public int markRunning(long id, LocalDateTime startedAt, int attempt) {
        return jdbc.update("UPDATE AGENT_COMMAND SET STATUS='RUNNING', STARTED_AT=? "
            + "WHERE ID=? AND STATUS='CLAIMED' AND ATTEMPTS=? AND FINISHED_AT IS NULL",
            Rows.ts(startedAt), id, attempt);
    }

    @Override
    public int complete(long id, String status, LocalDateTime finishedAt, String resultCode, String resultMessage,
                        String resultJson, int attempt) {
        return jdbc.update("UPDATE AGENT_COMMAND SET STATUS=?, FINISHED_AT=?, RESULT_CODE=?, RESULT_MESSAGE=?, "
                + "RESULT_JSON=? WHERE ID=? AND STATUS IN ('CLAIMED','RUNNING') AND ATTEMPTS=? AND FINISHED_AT IS NULL",
            status, Rows.ts(finishedAt), resultCode, resultMessage, resultJson, id, attempt);
    }

    @Override
    public int failPending(long id, LocalDateTime now, String resultCode, String resultMessage) {
        return jdbc.update("UPDATE AGENT_COMMAND SET STATUS='FAILED', FINISHED_AT=?, RESULT_CODE=?, RESULT_MESSAGE=? "
                + "WHERE ID=? AND STATUS='PENDING' AND FINISHED_AT IS NULL",
            Rows.ts(now), resultCode, resultMessage, id);
    }

    @Override
    public int cancel(long id, LocalDateTime now) {
        return jdbc.update("UPDATE AGENT_COMMAND SET STATUS='CANCELLED', FINISHED_AT=?, RESULT_CODE='CANCELLED', "
                + "RESULT_MESSAGE=? WHERE ID=? AND FINISHED_AT IS NULL AND STATUS IN ('PENDING','CLAIMED','RUNNING')",
            Rows.ts(now), "命令已被管理员取消", id);
    }

    @Override
    public int markExpired(long id, LocalDateTime now) {
        return jdbc.update("UPDATE AGENT_COMMAND SET STATUS='EXPIRED', FINISHED_AT=?, RESULT_CODE='EXPIRED', "
                + "RESULT_MESSAGE=? WHERE ID=? AND FINISHED_AT IS NULL AND STATUS IN ('PENDING','CLAIMED','RUNNING') "
                + "AND EXPIRES_AT <= ?",
            Rows.ts(now), "命令已过期（未被领取完成）", id, Rows.ts(now));
    }

    @Override
    public int markRunningTimedOut(long id, LocalDateTime cutoff, LocalDateTime now, String resultCode,
                                   String resultMessage) {
        // R2.3：刚续租（LEASE_RENEWALS>0）的命令不能按 startedAt 误判 TIMEOUT。
        return jdbc.update("UPDATE AGENT_COMMAND SET STATUS='TIMEOUT', FINISHED_AT=?, RESULT_CODE=?, RESULT_MESSAGE=? "
                + "WHERE ID=? AND STATUS='RUNNING' AND FINISHED_AT IS NULL AND STARTED_AT IS NOT NULL "
                + "AND STARTED_AT <= ? AND LEASE_RENEWALS = 0",
            Rows.ts(now), resultCode, resultMessage, id, Rows.ts(cutoff));
    }

    @Override
    public int markLeaseExhausted(long id, LocalDateTime now, int maxAttempts, String resultCode,
                                  String resultMessage) {
        return jdbc.update("UPDATE AGENT_COMMAND SET STATUS='TIMEOUT', FINISHED_AT=?, RESULT_CODE=?, RESULT_MESSAGE=? "
                + "WHERE ID=? AND STATUS IN ('CLAIMED','RUNNING') AND FINISHED_AT IS NULL AND LEASE_UNTIL IS NOT NULL "
                + "AND LEASE_UNTIL < ? AND ATTEMPTS >= ?",
            Rows.ts(now), resultCode, resultMessage, id, Rows.ts(now), maxAttempts);
    }

    @Override
    public int renewLease(long id, int attempt, LocalDateTime leaseUntil, LocalDateTime now) {
        return jdbc.update("UPDATE AGENT_COMMAND SET LEASE_UNTIL=?, LEASE_RENEWALS=LEASE_RENEWALS+1 "
                + "WHERE ID=? AND STATUS IN ('CLAIMED','RUNNING') AND ATTEMPTS=? AND FINISHED_AT IS NULL "
                + "AND EXPIRES_AT > ?",
            Rows.ts(leaseUntil), id, attempt, Rows.ts(now));
    }

    @Override
    public List<AgentCommandRow> findCancelledUnacked(String agentId, int limit) {
        int n = Math.max(1, Math.min(limit, 100));
        String inner = "SELECT " + COLS + FROM
            + " WHERE c.AGENT_ID = ? AND c.STATUS = 'CANCELLED' AND c.ATTEMPTS > 0 AND c.CANCEL_ACK_AT IS NULL"
            + " ORDER BY c.FINISHED_AT DESC, c.ID DESC";
        String sql = "SELECT * FROM (" + inner + ") T WHERE ROWNUM <= " + n;
        return jdbc.query(sql, this::map, agentId);
    }

    @Override
    public int markCancelAck(long id, LocalDateTime now) {
        return jdbc.update("UPDATE AGENT_COMMAND SET CANCEL_ACK_AT=? WHERE ID=? AND STATUS='CANCELLED' "
            + "AND CANCEL_ACK_AT IS NULL", Rows.ts(now), id);
    }

    @Override
    public int markCancelAck(long id, LocalDateTime now, int attempt) {
        return jdbc.update("UPDATE AGENT_COMMAND SET CANCEL_ACK_AT=? WHERE ID=? AND STATUS='CANCELLED' "
            + "AND CANCEL_ACK_AT IS NULL AND ATTEMPTS=?", Rows.ts(now), id, attempt);
    }
}
