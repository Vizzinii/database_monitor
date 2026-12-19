package com.southgrid.demx.store;

import com.southgrid.demx.model.W2Models.ProcessDef;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** W2.4 受管进程资源（PROCESS，V012）；资源 ID 即本表 ID，归属 HOST。 */
@Repository
public class ProcessStore {
    private static final String COLS = "ID, HOST_ID, NAME, MATCH_TYPE, MATCH_VALUE, ARGS_FILTER, DESCRIPTION, "
        + "ENABLED, COLLECT_FREQ, CREATED_BY, CREATED_AT, UPDATED_AT";
    private final JdbcTemplate jdbc;

    public ProcessStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public long nextId() {
        Long id = jdbc.queryForObject("SELECT SEQ_DEMX.NEXTVAL FROM DUAL", Long.class);
        return id == null ? 0L : id;
    }

    private static ProcessDef map(ResultSet rs, int rowNum) throws SQLException {
        return new ProcessDef(rs.getLong("ID"), rs.getLong("HOST_ID"), rs.getString("NAME"),
            rs.getString("MATCH_TYPE"), rs.getString("MATCH_VALUE"), rs.getString("ARGS_FILTER"),
            rs.getString("DESCRIPTION"), Rows.bool(rs, "ENABLED"), rs.getInt("COLLECT_FREQ"),
            Rows.longObj(rs, "CREATED_BY"), Rows.ldt(rs, "CREATED_AT"), Rows.ldt(rs, "UPDATED_AT"));
    }

    public ProcessDef find(long id) {
        List<ProcessDef> list = jdbc.query("SELECT " + COLS + " FROM PROCESS WHERE ID=?", ProcessStore::map, id);
        return list.isEmpty() ? null : list.get(0);
    }

    public ProcessDef findByHostAndName(long hostId, String name) {
        List<ProcessDef> list = jdbc.query("SELECT " + COLS + " FROM PROCESS WHERE HOST_ID=? AND NAME=?",
            ProcessStore::map, hostId, name);
        return list.isEmpty() ? null : list.get(0);
    }

    public List<ProcessDef> list(Long hostId) {
        if (hostId == null) {
            return jdbc.query("SELECT " + COLS + " FROM PROCESS ORDER BY HOST_ID, ID", ProcessStore::map);
        }
        return jdbc.query("SELECT " + COLS + " FROM PROCESS WHERE HOST_ID=? ORDER BY ID", ProcessStore::map, hostId);
    }

    public List<ProcessDef> listEnabledByHost(long hostId) {
        return new ArrayList<>(jdbc.query("SELECT " + COLS + " FROM PROCESS WHERE HOST_ID=? AND ENABLED=1 "
            + "ORDER BY ID", ProcessStore::map, hostId));
    }

    public void insert(ProcessDef p) {
        jdbc.update("INSERT INTO PROCESS (" + COLS + ") VALUES (?,?,?,?,?,?,?,?,?,?,?,?)",
            p.id(), p.hostId(), p.name(), p.matchType(), p.matchValue(), p.argsFilter(), p.description(),
            p.enabled() ? 1 : 0, p.collectFreq(), p.createdBy(), Rows.ts(p.createdAt()), Rows.ts(p.updatedAt()));
    }

    public int update(ProcessDef p) {
        return jdbc.update("UPDATE PROCESS SET NAME=?, MATCH_TYPE=?, MATCH_VALUE=?, ARGS_FILTER=?, DESCRIPTION=?, "
                + "ENABLED=?, COLLECT_FREQ=?, UPDATED_AT=? WHERE ID=?",
            p.name(), p.matchType(), p.matchValue(), p.argsFilter(), p.description(), p.enabled() ? 1 : 0,
            p.collectFreq(), Rows.ts(p.updatedAt()), p.id());
    }

    public int delete(long id) {
        return jdbc.update("DELETE FROM PROCESS WHERE ID=?", id);
    }

    public int deleteByHost(long hostId) {
        return jdbc.update("DELETE FROM PROCESS WHERE HOST_ID=?", hostId);
    }

    public List<Long> idsByHost(long hostId) {
        return jdbc.queryForList("SELECT ID FROM PROCESS WHERE HOST_ID=?", Long.class, hostId);
    }
}
