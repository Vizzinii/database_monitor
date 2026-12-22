package com.southgrid.demx.store;

import com.southgrid.demx.model.Models.ProbeTask;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Objects;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class ProbeStore {
    private static final String COLS =
        "PROBE_ID, AGENT_ID, DB_INSTANCE_ID, HOST, PORT, USERNAME, PASSWORD_ENC, INSTANCE_NAME, CONNECT_PARAMS, "
            + "TIMEOUT_MS, STATUS, CREATED_AT, EXPIRES_AT, CLAIMED_AT, FINISHED_AT, RESULT_OK, RESULT_MESSAGE, "
            + "RESULT_LATENCY_MS";

    private final JdbcTemplate jdbc;

    public ProbeStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public static ProbeTask map(ResultSet rs, int rowNum) throws SQLException {
        int ok = rs.getInt("RESULT_OK");
        Boolean resultOk = rs.wasNull() ? null : ok != 0;
        return new ProbeTask(
            rs.getString("PROBE_ID"), rs.getString("AGENT_ID"), Rows.longObj(rs, "DB_INSTANCE_ID"),
            rs.getString("HOST"), rs.getInt("PORT"), rs.getString("USERNAME"), rs.getString("PASSWORD_ENC"),
            rs.getString("INSTANCE_NAME"), rs.getString("CONNECT_PARAMS"), rs.getInt("TIMEOUT_MS"),
            rs.getString("STATUS"), Rows.ldt(rs, "CREATED_AT"), Rows.ldt(rs, "EXPIRES_AT"),
            Rows.ldt(rs, "CLAIMED_AT"), Rows.ldt(rs, "FINISHED_AT"), resultOk, rs.getString("RESULT_MESSAGE"),
            Rows.longObj(rs, "RESULT_LATENCY_MS"));
    }

    public void insert(ProbeTask p) {
        jdbc.update("INSERT INTO PROBE_TASK (PROBE_ID, AGENT_ID, DB_INSTANCE_ID, HOST, PORT, USERNAME, PASSWORD_ENC, "
                + "INSTANCE_NAME, CONNECT_PARAMS, TIMEOUT_MS, STATUS, CREATED_AT, EXPIRES_AT, CLAIMED_AT, FINISHED_AT, "
                + "RESULT_OK, RESULT_MESSAGE, RESULT_LATENCY_MS) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
            p.probeId(), p.agentId(), p.dbInstanceId(), p.host(), p.port(), p.username(), p.passwordEnc(),
            p.instanceName(), p.connectParams(), p.timeoutMs(), p.status(), Rows.ts(p.createdAt()),
            Rows.ts(p.expiresAt()), Rows.ts(p.claimedAt()), Rows.ts(p.finishedAt()),
            p.resultOk() == null ? null : (p.resultOk() ? 1 : 0), p.resultMessage(), p.resultLatencyMs());
    }

    public ProbeTask find(String probeId) {
        List<ProbeTask> list = jdbc.query("SELECT " + COLS + " FROM PROBE_TASK WHERE PROBE_ID=?", ProbeStore::map, probeId);
        return list.isEmpty() ? null : list.get(0);
    }

    public List<ProbeTask> findPendingForAgent(String agentId, LocalDateTime now) {
        return jdbc.query("SELECT " + COLS + " FROM PROBE_TASK WHERE AGENT_ID=? AND STATUS='PENDING' AND EXPIRES_AT > ? "
            + "ORDER BY CREATED_AT", ProbeStore::map, agentId, Rows.ts(now));
    }

    public boolean claim(String probeId, LocalDateTime now) {
        return jdbc.update("UPDATE PROBE_TASK SET STATUS='CLAIMED', CLAIMED_AT=? WHERE PROBE_ID=? AND STATUS='PENDING'",
            Rows.ts(now), probeId) == 1;
    }

    /**
     * 终态写入（R2.3）：只允许未终结（FINISHED_AT IS NULL）且非 TIMEOUT 的记录被完成，
     * 迟到的 Agent 结果不会覆写已判定的 TIMEOUT / 已终结结果。
     */
    public void complete(String probeId, String status, boolean success, String message, Long latencyMs,
                         LocalDateTime finishedAt) {
        jdbc.update("UPDATE PROBE_TASK SET STATUS=?, RESULT_OK=?, RESULT_MESSAGE=?, RESULT_LATENCY_MS=?, FINISHED_AT=? "
            + "WHERE PROBE_ID=? AND FINISHED_AT IS NULL AND STATUS <> 'TIMEOUT'",
            status, success ? 1 : 0, message, latencyMs, Rows.ts(finishedAt), probeId);
    }

    /** R2.3：服务端等待超时 → 置 TIMEOUT 并同时补 FINISHED_AT 与 RESULT_MESSAGE。 */
    public int markTimedOut(String probeId, LocalDateTime now, String message) {
        return jdbc.update("UPDATE PROBE_TASK SET STATUS='TIMEOUT', FINISHED_AT=?, RESULT_OK=0, RESULT_MESSAGE=? "
            + "WHERE PROBE_ID=? AND FINISHED_AT IS NULL AND STATUS IN ('PENDING','CLAIMED')",
            Rows.ts(now), message, probeId);
    }

    /** 清理早于 cutoff 已终结的历史探针任务（批量小、只按时间；未终结的永不删）。 */
    public int deleteFinishedBefore(LocalDateTime cutoff, int limit) {
        int n = Math.max(1, Math.min(limit, 1000));
        return jdbc.update("DELETE FROM PROBE_TASK WHERE PROBE_ID IN (SELECT PROBE_ID FROM "
            + "(SELECT PROBE_ID FROM PROBE_TASK WHERE FINISHED_AT IS NOT NULL AND FINISHED_AT < ? "
            + "ORDER BY FINISHED_AT) T WHERE ROWNUM <= " + n + ")", Rows.ts(cutoff));
    }

    public void markStatus(String probeId, String status) {
        jdbc.update("UPDATE PROBE_TASK SET STATUS=? WHERE PROBE_ID=? AND FINISHED_AT IS NULL", status, probeId);
    }
}
