package com.southgrid.demx.store;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** W3.7 DEM API v2 token 存储（只保存 SHA-256，不存明文；不混用浏览器会话 Cookie）。 */
@Repository
public class ApiTokenStore {
    private final JdbcTemplate jdbc;

    public ApiTokenStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    private static Map<String, Object> row(ResultSet rs, int i) throws SQLException {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", rs.getLong("ID"));
        m.put("tokenHash", rs.getString("TOKEN_HASH"));
        m.put("userId", rs.getLong("USER_ID"));
        m.put("createdAt", Rows.ldt(rs, "CREATED_AT"));
        m.put("expiresAt", Rows.ldt(rs, "EXPIRES_AT"));
        m.put("revokedAt", Rows.ldt(rs, "REVOKED_AT"));
        m.put("lastUsedAt", Rows.ldt(rs, "LAST_USED_AT"));
        m.put("clientIp", rs.getString("CLIENT_IP"));
        m.put("userAgent", rs.getString("USER_AGENT"));
        return m;
    }

    public long insert(String tokenHash, long userId, LocalDateTime createdAt, LocalDateTime expiresAt,
                       String clientIp, String userAgent) {
        Long id = jdbc.queryForObject("SELECT SEQ_DEMX.NEXTVAL FROM DUAL", Long.class);
        long tokenId = id == null ? 0L : id;
        jdbc.update("INSERT INTO API_TOKEN (ID, TOKEN_HASH, USER_ID, CREATED_AT, EXPIRES_AT, CLIENT_IP, USER_AGENT) "
            + "VALUES (?, ?, ?, ?, ?, ?, ?)", tokenId, tokenHash, userId, Rows.ts(createdAt), Rows.ts(expiresAt),
            clientIp, userAgent);
        return tokenId;
    }

    public Map<String, Object> findByHash(String tokenHash) {
        List<Map<String, Object>> rows = jdbc.query("SELECT * FROM API_TOKEN WHERE TOKEN_HASH = ?", ApiTokenStore::row, tokenHash);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public void touchLastUsed(long id, LocalDateTime now) {
        jdbc.update("UPDATE API_TOKEN SET LAST_USED_AT=? WHERE ID=?", Rows.ts(now), id);
    }

    public int revoke(long id, LocalDateTime now) {
        return jdbc.update("UPDATE API_TOKEN SET REVOKED_AT=? WHERE ID=? AND REVOKED_AT IS NULL", Rows.ts(now), id);
    }

    /** W3 审计整改 P0-2：改密/重置密码/禁用账号时吊销该用户全部仍有有效的 API token。 */
    public int revokeAllForUser(long userId, LocalDateTime now) {
        return jdbc.update("UPDATE API_TOKEN SET REVOKED_AT=? WHERE USER_ID=? AND REVOKED_AT IS NULL",
            Rows.ts(now), userId);
    }

    public Map<String, Object> findById(long id) {
        List<Map<String, Object>> rows = jdbc.query("SELECT * FROM API_TOKEN WHERE ID = ?", ApiTokenStore::row, id);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public List<Map<String, Object>> listAll() {
        List<Map<String, Object>> rows = jdbc.query("SELECT * FROM API_TOKEN ORDER BY ID DESC", ApiTokenStore::row);
        for (Map<String, Object> row : rows) {
            row.remove("tokenHash");
        }
        return rows;
    }

    public List<Map<String, Object>> listByUser(long userId) {
        List<Map<String, Object>> rows = jdbc.query("SELECT * FROM API_TOKEN WHERE USER_ID = ? ORDER BY ID DESC",
            ApiTokenStore::row, userId);
        for (Map<String, Object> row : rows) {
            row.remove("tokenHash");
        }
        return rows;
    }
}