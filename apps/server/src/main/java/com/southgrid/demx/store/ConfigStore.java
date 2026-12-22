package com.southgrid.demx.store;

import com.southgrid.demx.model.Models.CollectConfigRow;
import com.southgrid.demx.model.Models.Credential;
import com.southgrid.demx.model.Models.DbInstance;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class ConfigStore {
    private static final String DB_COLS =
        "ID, HOST_ID, NAME, DB_TYPE, HOST, PORT, INSTANCE_NAME, SERVICE_NAME, SITE_TYPE, MONITOR_MODE, ENABLED, "
            + "STATUS, VERSION, CONNECT_PARAMS, DESCRIPTION, LAST_SUCCESS_AT, LAST_ERROR, LAST_REPORT_AT, CREATED_AT, UPDATED_AT";
    private static final String CONFIG_COLS =
        "ID, AGENT_ID, SCOPE_TYPE, SCOPE_ID, CONFIG_KEY, CONFIG_VALUE, ENABLED, CONFIG_VERSION, UPDATED_AT";
    private static final String CRED_COLS =
        "ID, DB_INSTANCE_ID, USERNAME, PASSWORD_ENC, KEY_ID, CREATED_AT, UPDATED_AT";

    private final JdbcTemplate jdbc;

    public ConfigStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    // ------------------------------------------------------------ config version / system config

    public long configVersion() {
        Long v = jdbc.queryForObject("SELECT CONFIG_VERSION FROM CONFIG_STATE WHERE ID = 1", Long.class);
        return v == null ? 1L : v;
    }

    public long bumpConfigVersion(LocalDateTime now) {
        jdbc.update("UPDATE CONFIG_STATE SET CONFIG_VERSION = CONFIG_VERSION + 1, UPDATED_AT = ? WHERE ID = 1",
            Rows.ts(now));
        return configVersion();
    }

    public String systemConfig(String key) {
        List<String> list = jdbc.query("SELECT CONFIG_VALUE FROM SYSTEM_CONFIG WHERE CONFIG_KEY = ?",
            (rs, i) -> rs.getString(1), key);
        return list.isEmpty() ? null : list.get(0);
    }

    public int systemConfigInt(String key, int fallback) {
        String v = systemConfig(key);
        try {
            return v == null ? fallback : Integer.parseInt(v.trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    public List<java.util.Map<String, Object>> listSystemConfig() {
        return jdbc.query("SELECT CONFIG_KEY, CONFIG_VALUE, MASKED, DESCRIPTION, UPDATED_AT FROM SYSTEM_CONFIG "
            + "ORDER BY CONFIG_KEY", (rs, i) -> {
                java.util.Map<String, Object> m = new java.util.LinkedHashMap<>();
                m.put("configKey", rs.getString("CONFIG_KEY"));
                m.put("configValue", rs.getString("CONFIG_VALUE"));
                m.put("masked", Rows.bool(rs, "MASKED"));
                m.put("description", rs.getString("DESCRIPTION"));
                m.put("updatedAt", Rows.ldt(rs, "UPDATED_AT"));
                return m;
            });
    }

    public void updateSystemConfig(String key, String value, LocalDateTime now) {
        jdbc.update("UPDATE SYSTEM_CONFIG SET CONFIG_VALUE=?, UPDATED_AT=? WHERE CONFIG_KEY=?", value, Rows.ts(now), key);
    }

    public void insertSystemConfig(String key, String value, boolean masked, String description, LocalDateTime now) {
        jdbc.update("INSERT INTO SYSTEM_CONFIG (CONFIG_KEY, CONFIG_VALUE, MASKED, DESCRIPTION, UPDATED_AT) "
            + "VALUES (?,?,?,?,?)", key, value, masked ? 1 : 0, description, Rows.ts(now));
    }

    // ------------------------------------------------------------ collect config

    public static CollectConfigRow mapConfig(ResultSet rs, int rowNum) throws SQLException {
        return new CollectConfigRow(
            rs.getLong("ID"), rs.getString("AGENT_ID"), rs.getString("SCOPE_TYPE"), rs.getLong("SCOPE_ID"),
            rs.getString("CONFIG_KEY"), rs.getInt("CONFIG_VALUE"), Rows.bool(rs, "ENABLED"),
            rs.getLong("CONFIG_VERSION"), Rows.ldt(rs, "UPDATED_AT"));
    }

    public List<CollectConfigRow> listConfig(String scopeType, long scopeId) {
        return jdbc.query("SELECT " + CONFIG_COLS + " FROM COLLECT_CONFIG WHERE SCOPE_TYPE=? AND SCOPE_ID=? "
            + "ORDER BY CONFIG_KEY", ConfigStore::mapConfig, scopeType, scopeId);
    }

    public List<CollectConfigRow> listConfigByAgent(String agentId) {
        return jdbc.query("SELECT " + CONFIG_COLS + " FROM COLLECT_CONFIG WHERE AGENT_ID=? ORDER BY SCOPE_TYPE, SCOPE_ID, CONFIG_KEY",
            ConfigStore::mapConfig, agentId);
    }

    public CollectConfigRow findConfig(String scopeType, long scopeId, String key) {
        List<CollectConfigRow> list = jdbc.query(
            "SELECT " + CONFIG_COLS + " FROM COLLECT_CONFIG WHERE SCOPE_TYPE=? AND SCOPE_ID=? AND CONFIG_KEY=?",
            ConfigStore::mapConfig, scopeType, scopeId, key);
        return list.isEmpty() ? null : list.get(0);
    }

    public void insertConfig(String agentId, String scopeType, long scopeId, String key, int value,
                             long configVersion, LocalDateTime now) {
        Long id = jdbc.queryForObject("SELECT SEQ_DEMX.NEXTVAL FROM DUAL", Long.class);
        jdbc.update("INSERT INTO COLLECT_CONFIG (ID, AGENT_ID, SCOPE_TYPE, SCOPE_ID, CONFIG_KEY, CONFIG_VALUE, "
                + "ENABLED, CONFIG_VERSION, UPDATED_AT) VALUES (?,?,?,?,?,?,1,?,?)",
            id, agentId, scopeType, scopeId, key, value, configVersion, Rows.ts(now));
    }

    public void updateConfigValue(long id, int value, long configVersion, LocalDateTime now) {
        jdbc.update("UPDATE COLLECT_CONFIG SET CONFIG_VALUE=?, CONFIG_VERSION=?, UPDATED_AT=? WHERE ID=?",
            value, configVersion, Rows.ts(now), id);
    }

    public void deleteConfigByScope(String scopeType, long scopeId) {
        jdbc.update("DELETE FROM COLLECT_CONFIG WHERE SCOPE_TYPE=? AND SCOPE_ID=?", scopeType, scopeId);
    }

    /** R2.3：DB 实例改归属主机时，把它的 COLLECT_CONFIG.AGENT_ID 同步到新主机的 Agent。 */
    public int updateConfigAgentByScope(String scopeType, long scopeId, String newAgentId) {
        return jdbc.update("UPDATE COLLECT_CONFIG SET AGENT_ID=? WHERE SCOPE_TYPE=? AND SCOPE_ID=?",
            newAgentId, scopeType, scopeId);
    }

    // ------------------------------------------------------------ db instances

    public static DbInstance mapDb(ResultSet rs, int rowNum) throws SQLException {
        return new DbInstance(
            rs.getLong("ID"), rs.getLong("HOST_ID"), rs.getString("NAME"), rs.getString("DB_TYPE"),
            rs.getString("HOST"), rs.getInt("PORT"), rs.getString("INSTANCE_NAME"), rs.getString("SERVICE_NAME"),
            rs.getString("SITE_TYPE"), rs.getString("MONITOR_MODE"), Rows.bool(rs, "ENABLED"),
            rs.getString("STATUS"), rs.getString("VERSION"), rs.getString("CONNECT_PARAMS"),
            rs.getString("DESCRIPTION"), Rows.ldt(rs, "LAST_SUCCESS_AT"), rs.getString("LAST_ERROR"),
            Rows.ldt(rs, "LAST_REPORT_AT"), Rows.ldt(rs, "CREATED_AT"), Rows.ldt(rs, "UPDATED_AT"));
    }

    public DbInstance findDb(long id) {
        List<DbInstance> list = jdbc.query("SELECT " + DB_COLS + " FROM DB_INSTANCE WHERE ID=?", ConfigStore::mapDb, id);
        return list.isEmpty() ? null : list.get(0);
    }

    public List<DbInstance> listDbsByHost(long hostId) {
        return jdbc.query("SELECT " + DB_COLS + " FROM DB_INSTANCE WHERE HOST_ID=? ORDER BY ID", ConfigStore::mapDb, hostId);
    }

    public List<DbInstance> listAllDbs() {
        return jdbc.query("SELECT " + DB_COLS + " FROM DB_INSTANCE ORDER BY ID", ConfigStore::mapDb);
    }

    public void insertDb(DbInstance d) {
        jdbc.update("INSERT INTO DB_INSTANCE (ID, HOST_ID, NAME, DB_TYPE, HOST, PORT, INSTANCE_NAME, SERVICE_NAME, "
                + "SITE_TYPE, MONITOR_MODE, ENABLED, STATUS, VERSION, CONNECT_PARAMS, DESCRIPTION, LAST_SUCCESS_AT, "
                + "LAST_ERROR, LAST_REPORT_AT, CREATED_AT, UPDATED_AT) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
            d.id(), d.hostId(), d.name(), d.dbType(), d.host(), d.port(), d.instanceName(), d.serviceName(),
            d.siteType(), d.monitorMode(), d.enabled() ? 1 : 0, d.status(), d.version(), d.connectParams(),
            d.description(), Rows.ts(d.lastSuccessAt()), d.lastError(), Rows.ts(d.lastReportAt()),
            Rows.ts(d.createdAt()), Rows.ts(d.updatedAt()));
    }

    public void updateDb(DbInstance d) {
        jdbc.update("UPDATE DB_INSTANCE SET HOST_ID=?, NAME=?, DB_TYPE=?, HOST=?, PORT=?, INSTANCE_NAME=?, "
                + "SERVICE_NAME=?, SITE_TYPE=?, MONITOR_MODE=?, ENABLED=?, CONNECT_PARAMS=?, DESCRIPTION=?, "
                + "UPDATED_AT=? WHERE ID=?",
            d.hostId(), d.name(), d.dbType(), d.host(), d.port(), d.instanceName(), d.serviceName(), d.siteType(),
            d.monitorMode(), d.enabled() ? 1 : 0, d.connectParams(), d.description(), Rows.ts(d.updatedAt()), d.id());
    }

    public void deleteDb(long id) {
        jdbc.update("DELETE FROM DB_INSTANCE WHERE ID=?", id);
    }

    public void updateDbCollectionState(long id, String status, LocalDateTime lastSuccessAt, String lastError,
                                        String version, LocalDateTime now) {
        // now == 本批样本的 receivedAt：LAST_REPORT_AT 是“最后上报”的唯一依据，失联翻转不改它。
        if (version != null) {
            jdbc.update("UPDATE DB_INSTANCE SET STATUS=?, LAST_SUCCESS_AT=?, LAST_ERROR=?, VERSION=?, LAST_REPORT_AT=?, UPDATED_AT=? WHERE ID=?",
                status, Rows.ts(lastSuccessAt), lastError, version, Rows.ts(now), Rows.ts(now), id);
        } else {
            jdbc.update("UPDATE DB_INSTANCE SET STATUS=?, LAST_SUCCESS_AT=?, LAST_ERROR=?, LAST_REPORT_AT=?, UPDATED_AT=? WHERE ID=?",
                status, Rows.ts(lastSuccessAt), lastError, Rows.ts(now), Rows.ts(now), id);
        }
    }

    /** 失联判定：启用中的 ONLINE/ERROR 数据库实例，距上次上报（LAST_REPORT_AT，独立于 UPDATED_AT）超过 db_invalid_time → UNKNOWN。 */
    public int markStaleDbs(LocalDateTime cutoff, LocalDateTime now) {
        return jdbc.update("UPDATE DB_INSTANCE SET STATUS='UNKNOWN', UPDATED_AT=? WHERE ENABLED=1 "
            + "AND STATUS IN ('ONLINE','ERROR') AND (LAST_REPORT_AT IS NULL OR LAST_REPORT_AT < ?)", Rows.ts(now), Rows.ts(cutoff));
    }

    // ------------------------------------------------------------ credentials

    public static Credential mapCredential(ResultSet rs, int rowNum) throws SQLException {
        return new Credential(
            rs.getLong("ID"), rs.getLong("DB_INSTANCE_ID"), rs.getString("USERNAME"), rs.getString("PASSWORD_ENC"),
            rs.getString("KEY_ID"), Rows.ldt(rs, "CREATED_AT"), Rows.ldt(rs, "UPDATED_AT"));
    }

    public Credential findCredential(long dbInstanceId) {
        List<Credential> list = jdbc.query(
            "SELECT " + CRED_COLS + " FROM DB_CREDENTIAL WHERE DB_INSTANCE_ID=?", ConfigStore::mapCredential, dbInstanceId);
        return list.isEmpty() ? null : list.get(0);
    }

    public void insertCredential(Credential c) {
        jdbc.update("INSERT INTO DB_CREDENTIAL (ID, DB_INSTANCE_ID, USERNAME, PASSWORD_ENC, KEY_ID, CREATED_AT, UPDATED_AT) "
                + "VALUES (?,?,?,?,?,?,?)",
            c.id(), c.dbInstanceId(), c.username(), c.passwordEnc(), c.keyId(), Rows.ts(c.createdAt()), Rows.ts(c.updatedAt()));
    }

    public void updateCredential(long id, String username, String passwordEnc, LocalDateTime now) {
        jdbc.update("UPDATE DB_CREDENTIAL SET USERNAME=?, PASSWORD_ENC=?, UPDATED_AT=? WHERE ID=?",
            username, passwordEnc, Rows.ts(now), id);
    }

    public void deleteCredential(long dbInstanceId) {
        jdbc.update("DELETE FROM DB_CREDENTIAL WHERE DB_INSTANCE_ID=?", dbInstanceId);
    }
}
