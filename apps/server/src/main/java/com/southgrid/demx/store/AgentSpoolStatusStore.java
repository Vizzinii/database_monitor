package com.southgrid.demx.store;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.List;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * W4.1：Agent 本地 spool 诊断（心跳上送；仅计数/截断后的最近错误文本，不含任何 payload）。
 * 表 AGENT_SPOOL_STATUS（V017）每 AGENT_ID 一行，心跳 upsert。
 */
@Repository
public class AgentSpoolStatusStore {
    public record AgentSpoolStatus(String agentId, int spooled, long dropped, long quarantined, long corrupt,
                                   long spoolBytes, String lastError, LocalDateTime updatedAt) {
    }

    private static final String COLS =
        "AGENT_ID, SPOOLED, DROPPED, QUARANTINED, CORRUPT, SPOOL_BYTES, LAST_ERROR, UPDATED_AT";
    private final JdbcTemplate jdbc;

    public AgentSpoolStatusStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public static AgentSpoolStatus map(ResultSet rs, int rowNum) throws SQLException {
        return new AgentSpoolStatus(rs.getString("AGENT_ID"), rs.getInt("SPOOLED"), rs.getLong("DROPPED"),
            rs.getLong("QUARANTINED"), rs.getLong("CORRUPT"), rs.getLong("SPOOL_BYTES"),
            rs.getString("LAST_ERROR"), Rows.ldt(rs, "UPDATED_AT"));
    }

    public AgentSpoolStatus find(String agentId) {
        List<AgentSpoolStatus> list = jdbc.query("SELECT " + COLS + " FROM AGENT_SPOOL_STATUS WHERE AGENT_ID=?",
            AgentSpoolStatusStore::map, agentId);
        return list.isEmpty() ? null : list.get(0);
    }

    public List<AgentSpoolStatus> listAll() {
        return jdbc.query("SELECT " + COLS + " FROM AGENT_SPOOL_STATUS ORDER BY AGENT_ID",
            AgentSpoolStatusStore::map);
    }

    /** 先 UPDATE 0 行再 INSERT；并发插入主键冲突则重试 UPDATE（不使用 MERGE）。 */
    public void upsert(AgentSpoolStatus s) {
        if (update(s) == 0) {
            try {
                jdbc.update("INSERT INTO AGENT_SPOOL_STATUS (" + COLS + ") VALUES (?,?,?,?,?,?,?,?)",
                    s.agentId(), s.spooled(), s.dropped(), s.quarantined(), s.corrupt(), s.spoolBytes(),
                    s.lastError(), Rows.ts(s.updatedAt()));
            } catch (DataIntegrityViolationException e) {
                update(s);
            }
        }
    }

    private int update(AgentSpoolStatus s) {
        return jdbc.update("UPDATE AGENT_SPOOL_STATUS SET SPOOLED=?, DROPPED=?, QUARANTINED=?, CORRUPT=?, "
                + "SPOOL_BYTES=?, LAST_ERROR=?, UPDATED_AT=? WHERE AGENT_ID=?",
            s.spooled(), s.dropped(), s.quarantined(), s.corrupt(), s.spoolBytes(), s.lastError(),
            Rows.ts(s.updatedAt()), s.agentId());
    }
}
