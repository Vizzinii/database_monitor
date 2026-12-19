package com.southgrid.demx.store;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * W1.1/W1.2 身份治理数据访问：USER_ACCOUNT / ROLE / USER_ROLE / ROLE_PERMISSION /
 * ROLE_RESOURCE_GRANT / USER_SESSION，以及权限范围解析所需的只读资源查询。
 *
 * <p>只做 SQL 与行映射；业务规则（密码策略、锁定、最后一个管理员保护、审计）在
 * {@code AuthService}/{@code IdentityService}/{@code PermissionService} 中。所有时间为
 * 平台时区本地时间（{@code TimeService.now()}，毫秒精度），与 DM8 TIMESTAMP 列对应。</p>
 *
 * <p>测试使用内存替身时继承本类并覆盖方法（本类非 final、方法均非 final）。</p>
 */
@Repository
public class IdentityStore {
    public record UserRow(long id, String username, String displayName, String passwordHash, String status,
                          int failedLoginCount, LocalDateTime lockedUntil, LocalDateTime lastLoginAt,
                          boolean mustChangePassword, LocalDateTime createdAt, LocalDateTime updatedAt) {
    }

    public record RoleRow(long id, String code, String name, boolean builtin, String description,
                          LocalDateTime createdAt, LocalDateTime updatedAt) {
    }

    public record GrantRow(String resourceType, long resourceId) {
    }

    public record SessionRow(long id, long userId, String tokenHash, String csrfHash, LocalDateTime createdAt,
                             LocalDateTime lastSeenAt, LocalDateTime expiresAt, LocalDateTime revokedAt,
                             String clientIp, String userAgent) {
    }

    public record SessionWithUser(SessionRow session, UserRow user) {
    }

    private static final String USER_COLS = "ID, USERNAME, USERNAME_LOWER, DISPLAY_NAME, PASSWORD_HASH, STATUS, "
        + "FAILED_LOGIN_COUNT, LOCKED_UNTIL, LAST_LOGIN_AT, MUST_CHANGE_PASSWORD, CREATED_AT, UPDATED_AT";
    private static final String ROLE_COLS = "ID, CODE, NAME, BUILTIN, DESCRIPTION, CREATED_AT, UPDATED_AT";
    private static final String SESSION_COLS = "ID, USER_ID, TOKEN_HASH, CSRF_HASH, CREATED_AT, LAST_SEEN_AT, "
        + "EXPIRES_AT, REVOKED_AT, CLIENT_IP, USER_AGENT";

    private final JdbcTemplate jdbc;

    public IdentityStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public long nextId() {
        Long id = jdbc.queryForObject("SELECT SEQ_DEMX.NEXTVAL FROM DUAL", Long.class);
        return Objects.requireNonNull(id, "SEQ_DEMX.NEXTVAL returned null");
    }

    // ------------------------------------------------------------------ users

    private static UserRow mapUser(ResultSet rs, int rowNum) throws SQLException {
        return new UserRow(
            rs.getLong("ID"), rs.getString("USERNAME"), rs.getString("DISPLAY_NAME"),
            rs.getString("PASSWORD_HASH"), rs.getString("STATUS"), rs.getInt("FAILED_LOGIN_COUNT"),
            Rows.ldt(rs, "LOCKED_UNTIL"), Rows.ldt(rs, "LAST_LOGIN_AT"), Rows.bool(rs, "MUST_CHANGE_PASSWORD"),
            Rows.ldt(rs, "CREATED_AT"), Rows.ldt(rs, "UPDATED_AT"));
    }

    public UserRow findUserByUsernameLower(String lower) {
        if (lower == null) {
            return null;
        }
        List<UserRow> list = jdbc.query(
            "SELECT " + USER_COLS + " FROM USER_ACCOUNT WHERE USERNAME_LOWER = ?", IdentityStore::mapUser, lower);
        return list.isEmpty() ? null : list.get(0);
    }

    public UserRow findUserById(long id) {
        List<UserRow> list = jdbc.query(
            "SELECT " + USER_COLS + " FROM USER_ACCOUNT WHERE ID = ?", IdentityStore::mapUser, id);
        return list.isEmpty() ? null : list.get(0);
    }

    /** 分页（offset 从 0 起）；按 ID 升序。DM8 使用嵌套 ROWNUM。 */
    public List<UserRow> listUsers(int offset, int limit) {
        int off = Math.max(0, offset);
        int lim = Math.max(1, limit);
        return jdbc.query(
            "SELECT * FROM (SELECT ROWNUM RN, T.* FROM (SELECT " + USER_COLS + " FROM USER_ACCOUNT ORDER BY ID) T "
                + "WHERE ROWNUM <= ?) WHERE RN > ? ORDER BY ID",
            IdentityStore::mapUser, off + lim, off);
    }

    public long countUsers() {
        Long n = jdbc.queryForObject("SELECT COUNT(*) FROM USER_ACCOUNT", Long.class);
        return n == null ? 0L : n;
    }

    public void insertUser(long id, String username, String usernameLower, String displayName, String passwordHash,
                           String status, boolean mustChangePassword, LocalDateTime now) {
        jdbc.update("INSERT INTO USER_ACCOUNT (ID, USERNAME, USERNAME_LOWER, DISPLAY_NAME, PASSWORD_HASH, STATUS, "
                + "FAILED_LOGIN_COUNT, LOCKED_UNTIL, LAST_LOGIN_AT, MUST_CHANGE_PASSWORD, CREATED_AT, UPDATED_AT) "
                + "VALUES (?, ?, ?, ?, ?, ?, 0, NULL, NULL, ?, ?, ?)",
            id, username, usernameLower, displayName, passwordHash, status, mustChangePassword ? 1 : 0,
            Rows.ts(now), Rows.ts(now));
    }

    /**
     * 记录一次密码错误（仅对非 DISABLED 账号生效）。FAILED_LOGIN_COUNT 原子 +1；若达到阈值
     * 则置 STATUS='LOCKED'、LOCKED_UNTIL=lockUntil（条件更新，只锁一次）。返回递增后的失败次数。
     */
    public int registerLoginFailure(long id, LocalDateTime now, int maxFailures, LocalDateTime lockUntil) {
        int updated = jdbc.update(
            "UPDATE USER_ACCOUNT SET FAILED_LOGIN_COUNT = FAILED_LOGIN_COUNT + 1, UPDATED_AT = ? "
                + "WHERE ID = ? AND STATUS <> 'DISABLED'", Rows.ts(now), id);
        if (updated == 0) {
            return 0;
        }
        Integer count = jdbc.queryForObject(
            "SELECT FAILED_LOGIN_COUNT FROM USER_ACCOUNT WHERE ID = ?", Integer.class, id);
        int n = count == null ? 0 : count;
        if (n >= maxFailures) {
            jdbc.update("UPDATE USER_ACCOUNT SET STATUS = 'LOCKED', LOCKED_UNTIL = ?, UPDATED_AT = ? "
                + "WHERE ID = ? AND STATUS = 'ACTIVE'", Rows.ts(lockUntil), Rows.ts(now), id);
        }
        return n;
    }

    /** 登录成功：清零失败计数/锁定，恢复 ACTIVE，更新 LAST_LOGIN_AT。 */
    public int updateLoginSuccess(long id, LocalDateTime now) {
        return jdbc.update("UPDATE USER_ACCOUNT SET FAILED_LOGIN_COUNT = 0, LOCKED_UNTIL = NULL, STATUS = 'ACTIVE', "
            + "LAST_LOGIN_AT = ?, UPDATED_AT = ? WHERE ID = ? AND STATUS <> 'DISABLED'",
            Rows.ts(now), Rows.ts(now), id);
    }

    /** 更新密码哈希 / MUST_CHANGE_PASSWORD / 失败计数清零 / 解锁；statusAfter 不清空 DISABLED。 */
    public int updateUserPassword(long id, String passwordHash, boolean mustChangePassword, String statusAfter,
                                  LocalDateTime now) {
        return jdbc.update("UPDATE USER_ACCOUNT SET PASSWORD_HASH = ?, MUST_CHANGE_PASSWORD = ?, "
                + "FAILED_LOGIN_COUNT = 0, LOCKED_UNTIL = NULL, STATUS = ?, UPDATED_AT = ? WHERE ID = ?",
            passwordHash, mustChangePassword ? 1 : 0, statusAfter, Rows.ts(now), id);
    }

    public int updateUserProfile(long id, String displayName, String status, boolean mustChangePassword,
                                 LocalDateTime now) {
        return jdbc.update("UPDATE USER_ACCOUNT SET DISPLAY_NAME = ?, STATUS = ?, MUST_CHANGE_PASSWORD = ?, "
            + "UPDATED_AT = ? WHERE ID = ?", displayName, status, mustChangePassword ? 1 : 0, Rows.ts(now), id);
    }

    /** 管理员将账号重新启用时清空锁定/失败计数。 */
    public int clearUserLock(long id, LocalDateTime now) {
        return jdbc.update("UPDATE USER_ACCOUNT SET FAILED_LOGIN_COUNT = 0, LOCKED_UNTIL = NULL, UPDATED_AT = ? "
            + "WHERE ID = ?", Rows.ts(now), id);
    }

    /**
     * 锁定已到期（或 LOCKED 但无锁定时间）的账号恢复为 ACTIVE 并清零失败计数。
     * 只在下次登录尝试时惰性执行；条件更新，避免影响并发重置密码等操作。
     */
    public int resetExpiredLock(long id, LocalDateTime now) {
        return jdbc.update("UPDATE USER_ACCOUNT SET STATUS = 'ACTIVE', FAILED_LOGIN_COUNT = 0, LOCKED_UNTIL = NULL, "
            + "UPDATED_AT = ? WHERE ID = ? AND STATUS = 'LOCKED' AND (LOCKED_UNTIL IS NULL OR LOCKED_UNTIL <= ?)",
            Rows.ts(now), id, Rows.ts(now));
    }

    // ------------------------------------------------------------------ roles

    private static RoleRow mapRole(ResultSet rs, int rowNum) throws SQLException {
        return new RoleRow(
            rs.getLong("ID"), rs.getString("CODE"), rs.getString("NAME"), Rows.bool(rs, "BUILTIN"),
            rs.getString("DESCRIPTION"), Rows.ldt(rs, "CREATED_AT"), Rows.ldt(rs, "UPDATED_AT"));
    }

    public List<RoleRow> listRoles() {
        return jdbc.query("SELECT " + ROLE_COLS + " FROM ROLE ORDER BY ID", IdentityStore::mapRole);
    }

    public RoleRow findRoleById(long id) {
        List<RoleRow> list = jdbc.query(
            "SELECT " + ROLE_COLS + " FROM ROLE WHERE ID = ?", IdentityStore::mapRole, id);
        return list.isEmpty() ? null : list.get(0);
    }

    public RoleRow findRoleByCode(String code) {
        if (code == null) {
            return null;
        }
        List<RoleRow> list = jdbc.query(
            "SELECT " + ROLE_COLS + " FROM ROLE WHERE CODE = ?", IdentityStore::mapRole, code);
        return list.isEmpty() ? null : list.get(0);
    }

    /**
     * 对内置角色行加排他锁（SELECT ... FOR UPDATE），用于串行化“最后一个启用 ADMIN”的
     * 禁用/降级判定，避免两个并发请求同时看到 2 个管理员而各降级 1 个。
     * 调用方必须处于同一事务中。
     */
    public RoleRow lockRoleByCode(String code) {
        List<RoleRow> list = jdbc.query(
            "SELECT " + ROLE_COLS + " FROM ROLE WHERE CODE = ? FOR UPDATE", IdentityStore::mapRole, code);
        return list.isEmpty() ? null : list.get(0);
    }

    public List<RoleRow> findRolesByUserId(long userId) {
        return jdbc.query("SELECT R.ID, R.CODE, R.NAME, R.BUILTIN, R.DESCRIPTION, R.CREATED_AT, R.UPDATED_AT "
            + "FROM ROLE R JOIN USER_ROLE UR ON UR.ROLE_ID = R.ID WHERE UR.USER_ID = ? ORDER BY R.ID",
            IdentityStore::mapRole, userId);
    }

    public List<RoleRow> findRolesByIds(Collection<Long> ids) {
        if (ids == null || ids.isEmpty()) {
            return List.of();
        }
        List<Long> values = new ArrayList<>(new LinkedHashSet<>(ids));
        String placeholders = String.join(",", Collections.nCopies(values.size(), "?"));
        return jdbc.query("SELECT " + ROLE_COLS + " FROM ROLE WHERE ID IN (" + placeholders + ") ORDER BY ID",
            IdentityStore::mapRole, values.toArray());
    }

    public void insertRole(long id, String code, String name, String description, LocalDateTime now) {
        jdbc.update("INSERT INTO ROLE (ID, CODE, NAME, BUILTIN, DESCRIPTION, CREATED_AT, UPDATED_AT) "
            + "VALUES (?, ?, ?, 0, ?, ?, ?)", id, code, name, description, Rows.ts(now), Rows.ts(now));
    }

    public int updateRole(long id, String code, String name, String description, LocalDateTime now) {
        return jdbc.update("UPDATE ROLE SET CODE = ?, NAME = ?, DESCRIPTION = ?, UPDATED_AT = ? WHERE ID = ?",
            code, name, description, Rows.ts(now), id);
    }

    public int deleteRole(long id) {
        return jdbc.update("DELETE FROM ROLE WHERE ID = ? AND BUILTIN = 0", id);
    }

    public Set<String> rolePermissions(long roleId) {
        return new LinkedHashSet<>(jdbc.queryForList(
            "SELECT PERMISSION_CODE FROM ROLE_PERMISSION WHERE ROLE_ID = ? ORDER BY PERMISSION_CODE",
            String.class, roleId));
    }

    public void replaceRolePermissions(long roleId, Collection<String> codes, LocalDateTime now) {
        jdbc.update("DELETE FROM ROLE_PERMISSION WHERE ROLE_ID = ?", roleId);
        for (String code : new LinkedHashSet<>(codes)) {
            jdbc.update("INSERT INTO ROLE_PERMISSION (ID, ROLE_ID, PERMISSION_CODE, CREATED_AT) VALUES (?, ?, ?, ?)",
                nextId(), roleId, code, Rows.ts(now));
        }
    }

    public List<GrantRow> roleGrants(long roleId) {
        return jdbc.query("SELECT RESOURCE_TYPE, RESOURCE_ID FROM ROLE_RESOURCE_GRANT WHERE ROLE_ID = ? "
                + "ORDER BY RESOURCE_TYPE, RESOURCE_ID",
            (rs, i) -> new GrantRow(rs.getString("RESOURCE_TYPE"), rs.getLong("RESOURCE_ID")), roleId);
    }

    public void replaceRoleGrants(long roleId, Collection<GrantRow> grants, LocalDateTime now) {
        jdbc.update("DELETE FROM ROLE_RESOURCE_GRANT WHERE ROLE_ID = ?", roleId);
        Set<GrantRow> unique = new LinkedHashSet<>(grants);
        for (GrantRow g : unique) {
            jdbc.update("INSERT INTO ROLE_RESOURCE_GRANT (ID, ROLE_ID, RESOURCE_TYPE, RESOURCE_ID, CREATED_AT) "
                + "VALUES (?, ?, ?, ?, ?)", nextId(), roleId, g.resourceType(), g.resourceId(), Rows.ts(now));
        }
    }

    public long countUsersWithRole(long roleId) {
        Long n = jdbc.queryForObject("SELECT COUNT(*) FROM USER_ROLE WHERE ROLE_ID = ?", Long.class, roleId);
        return n == null ? 0L : n;
    }

    public void replaceUserRoles(long userId, Collection<Long> roleIds, LocalDateTime now) {
        jdbc.update("DELETE FROM USER_ROLE WHERE USER_ID = ?", userId);
        for (Long roleId : new LinkedHashSet<>(roleIds)) {
            jdbc.update("INSERT INTO USER_ROLE (ID, USER_ID, ROLE_ID, CREATED_AT) VALUES (?, ?, ?, ?)",
                nextId(), userId, roleId, Rows.ts(now));
        }
    }

    public List<Long> userRoleIds(long userId) {
        return jdbc.queryForList("SELECT ROLE_ID FROM USER_ROLE WHERE USER_ID = ? ORDER BY ROLE_ID", Long.class, userId);
    }

    /** 用户经由角色拥有的权限点并集（不含 ADMIN 隐式全集；调用方补充）。 */
    public Set<String> permissionCodesOfUser(long userId) {
        return new LinkedHashSet<>(jdbc.queryForList(
            "SELECT DISTINCT RP.PERMISSION_CODE FROM ROLE_PERMISSION RP JOIN USER_ROLE UR ON UR.ROLE_ID = RP.ROLE_ID "
                + "WHERE UR.USER_ID = ?", String.class, userId));
    }

    /** 仍处于启用状态（STATUS <> 'DISABLED'）的 ADMIN 用户数（防锁死判定）。 */
    public long countEnabledAdmins() {
        Long n = jdbc.queryForObject("SELECT COUNT(DISTINCT U.ID) FROM USER_ACCOUNT U "
            + "JOIN USER_ROLE UR ON UR.USER_ID = U.ID JOIN ROLE R ON R.ID = UR.ROLE_ID "
            + "WHERE R.CODE = 'ADMIN' AND U.STATUS <> 'DISABLED'", Long.class);
        return n == null ? 0L : n;
    }

    // ------------------------------------------------------------------ 资源范围解析（PermissionService 使用）

    /** 用户经由角色获得的全部资源授权（来自 ROLE_RESOURCE_GRANT）。 */
    public List<GrantRow> grantsOfUser(long userId) {
        return jdbc.query("SELECT DISTINCT G.RESOURCE_TYPE, G.RESOURCE_ID FROM ROLE_RESOURCE_GRANT G "
                + "JOIN USER_ROLE UR ON UR.ROLE_ID = G.ROLE_ID WHERE UR.USER_ID = ?",
            (rs, i) -> new GrantRow(rs.getString("RESOURCE_TYPE"), rs.getLong("RESOURCE_ID")), userId);
    }

    /** 指定资源组内的 HOST 成员 ID。 */
    public List<Long> hostIdsInGroups(Collection<Long> groupIds) {
        if (groupIds == null || groupIds.isEmpty()) {
            return List.of();
        }
        List<Long> values = new ArrayList<>(new LinkedHashSet<>(groupIds));
        String placeholders = String.join(",", Collections.nCopies(values.size(), "?"));
        return jdbc.queryForList("SELECT DISTINCT RESOURCE_ID FROM RESOURCE_GROUP_MEMBER "
            + "WHERE RESOURCE_TYPE = 'HOST' AND GROUP_ID IN (" + placeholders + ")", Long.class, values.toArray());
    }

    /** 指定资源组内的 DB 成员 ID（仅直接 DB 成员，不含 HOST 成员下的 DB）。 */
    public List<Long> dbIdsInGroups(Collection<Long> groupIds) {
        if (groupIds == null || groupIds.isEmpty()) {
            return List.of();
        }
        List<Long> values = new ArrayList<>(new LinkedHashSet<>(groupIds));
        String placeholders = String.join(",", Collections.nCopies(values.size(), "?"));
        return jdbc.queryForList("SELECT DISTINCT RESOURCE_ID FROM RESOURCE_GROUP_MEMBER "
            + "WHERE RESOURCE_TYPE = 'DB' AND GROUP_ID IN (" + placeholders + ")", Long.class, values.toArray());
    }

    /** 指定主机下的全部 DB 实例 ID（HOST 授权/组成员自然包含其下 DB）。 */
    public List<Long> dbIdsOfHosts(Collection<Long> hostIds) {
        if (hostIds == null || hostIds.isEmpty()) {
            return List.of();
        }
        List<Long> values = new ArrayList<>(new LinkedHashSet<>(hostIds));
        String placeholders = String.join(",", Collections.nCopies(values.size(), "?"));
        return jdbc.queryForList("SELECT ID FROM DB_INSTANCE WHERE HOST_ID IN (" + placeholders + ")",
            Long.class, values.toArray());
    }

    /** W2：指定主机下的全部 PROCESS 资源 ID（主机授权/组授权自动覆盖其进程）。 */
    public List<Long> processIdsOfHosts(Collection<Long> hostIds) {
        if (hostIds == null || hostIds.isEmpty()) {
            return List.of();
        }
        List<Long> values = new ArrayList<>(new LinkedHashSet<>(hostIds));
        String placeholders = String.join(",", Collections.nCopies(values.size(), "?"));
        return jdbc.queryForList("SELECT ID FROM PROCESS WHERE HOST_ID IN (" + placeholders + ")",
            Long.class, values.toArray());
    }

    /** W2：明确以 PROCESS 类型加入资源组的成员。 */
    public List<Long> processIdsInGroups(Collection<Long> groupIds) {
        if (groupIds == null || groupIds.isEmpty()) {
            return List.of();
        }
        List<Long> values = new ArrayList<>(new LinkedHashSet<>(groupIds));
        String placeholders = String.join(",", Collections.nCopies(values.size(), "?"));
        return jdbc.queryForList("SELECT DISTINCT RESOURCE_ID FROM RESOURCE_GROUP_MEMBER "
            + "WHERE RESOURCE_TYPE = 'PROCESS' AND GROUP_ID IN (" + placeholders + ")", Long.class,
            values.toArray());
    }

    /** 指定主机对应的 Agent 业务 ID（HOST.AGENT_ID，字符串）。 */
    public List<String> agentIdsOfHosts(Collection<Long> hostIds) {
        if (hostIds == null || hostIds.isEmpty()) {
            return List.of();
        }
        List<Long> values = new ArrayList<>(new LinkedHashSet<>(hostIds));
        String placeholders = String.join(",", Collections.nCopies(values.size(), "?"));
        return jdbc.queryForList("SELECT DISTINCT AGENT_ID FROM HOST WHERE ID IN (" + placeholders + ")",
            String.class, values.toArray());
    }

    public boolean hostExists(long id) {
        Long n = jdbc.queryForObject("SELECT COUNT(*) FROM HOST WHERE ID = ?", Long.class, id);
        return n != null && n > 0;
    }

    public boolean dbExists(long id) {
        Long n = jdbc.queryForObject("SELECT COUNT(*) FROM DB_INSTANCE WHERE ID = ?", Long.class, id);
        return n != null && n > 0;
    }

    public boolean processExists(long id) {
        Long n = jdbc.queryForObject("SELECT COUNT(*) FROM PROCESS WHERE ID = ?", Long.class, id);
        return n != null && n > 0;
    }

    public boolean resourceGroupExists(long id) {
        Long n = jdbc.queryForObject("SELECT COUNT(*) FROM RESOURCE_GROUP WHERE ID = ?", Long.class, id);
        return n != null && n > 0;
    }

    // ------------------------------------------------------------------ sessions

    private static SessionRow mapSession(ResultSet rs) throws SQLException {
        return new SessionRow(
            rs.getLong("ID"), rs.getLong("USER_ID"), rs.getString("TOKEN_HASH"), rs.getString("CSRF_HASH"),
            Rows.ldt(rs, "CREATED_AT"), Rows.ldt(rs, "LAST_SEEN_AT"), Rows.ldt(rs, "EXPIRES_AT"),
            Rows.ldt(rs, "REVOKED_AT"), rs.getString("CLIENT_IP"), rs.getString("USER_AGENT"));
    }

    public void insertSession(long id, long userId, String tokenHash, String csrfHash, LocalDateTime now,
                              LocalDateTime expiresAt, String clientIp, String userAgent) {
        jdbc.update("INSERT INTO USER_SESSION (ID, USER_ID, TOKEN_HASH, CSRF_HASH, CREATED_AT, LAST_SEEN_AT, "
                + "EXPIRES_AT, REVOKED_AT, CLIENT_IP, USER_AGENT) VALUES (?, ?, ?, ?, ?, ?, ?, NULL, ?, ?)",
            id, userId, tokenHash, csrfHash, Rows.ts(now), Rows.ts(now), Rows.ts(expiresAt), clientIp, userAgent);
    }

    /**
     * 校验并滑动续期。第一步是一条带条件的原子 UPDATE：
     * 只有 REVOKED_AT IS NULL 且未过期的会话才会被更新（续期绝不会清除 REVOKED_AT）。
     * 第二步重新按“未撤销且未过期”读取并 JOIN 账号（DISABLED 账号视为无效）。
     * 因此 validate 与 logout 并发时，撤销一旦提交，本次校验返回 null，之后也不可能“复活”。
     *
     * @return 有效会话与用户；无效/已撤销/已过期/账号禁用/并发中被撤销时返回 null
     */
    public SessionWithUser validateSession(String tokenHash, LocalDateTime now, LocalDateTime newExpiresAt) {
        if (tokenHash == null || tokenHash.isEmpty()) {
            return null;
        }
        int updated = jdbc.update("UPDATE USER_SESSION SET LAST_SEEN_AT = ?, EXPIRES_AT = ? "
                + "WHERE TOKEN_HASH = ? AND REVOKED_AT IS NULL AND EXPIRES_AT > ?",
            Rows.ts(now), Rows.ts(newExpiresAt), tokenHash, Rows.ts(now));
        if (updated == 0) {
            return null;
        }
        List<SessionWithUser> rows = jdbc.query(
            "SELECT S.ID S_ID, S.USER_ID S_USER_ID, S.TOKEN_HASH S_TOKEN_HASH, S.CSRF_HASH S_CSRF_HASH, "
                + "S.CREATED_AT S_CREATED_AT, S.LAST_SEEN_AT S_LAST_SEEN_AT, S.EXPIRES_AT S_EXPIRES_AT, "
                + "S.REVOKED_AT S_REVOKED_AT, S.CLIENT_IP S_CLIENT_IP, S.USER_AGENT S_USER_AGENT, "
                + "U.ID, U.USERNAME, U.USERNAME_LOWER, U.DISPLAY_NAME, U.PASSWORD_HASH, U.STATUS, "
                + "U.FAILED_LOGIN_COUNT, U.LOCKED_UNTIL, U.LAST_LOGIN_AT, U.MUST_CHANGE_PASSWORD, "
                + "U.CREATED_AT, U.UPDATED_AT "
                + "FROM USER_SESSION S JOIN USER_ACCOUNT U ON U.ID = S.USER_ID "
                + "WHERE S.TOKEN_HASH = ? AND S.REVOKED_AT IS NULL AND S.EXPIRES_AT > ? AND U.STATUS <> 'DISABLED'",
            (rs, i) -> {
                SessionRow s = new SessionRow(
                    rs.getLong("S_ID"), rs.getLong("S_USER_ID"), rs.getString("S_TOKEN_HASH"),
                    rs.getString("S_CSRF_HASH"), Rows.ldt(rs, "S_CREATED_AT"), Rows.ldt(rs, "S_LAST_SEEN_AT"),
                    Rows.ldt(rs, "S_EXPIRES_AT"), Rows.ldt(rs, "S_REVOKED_AT"), rs.getString("S_CLIENT_IP"),
                    rs.getString("S_USER_AGENT"));
                UserRow u = new UserRow(
                    rs.getLong("ID"), rs.getString("USERNAME"), rs.getString("DISPLAY_NAME"),
                    rs.getString("PASSWORD_HASH"), rs.getString("STATUS"), rs.getInt("FAILED_LOGIN_COUNT"),
                    Rows.ldt(rs, "LOCKED_UNTIL"), Rows.ldt(rs, "LAST_LOGIN_AT"), Rows.bool(rs, "MUST_CHANGE_PASSWORD"),
                    Rows.ldt(rs, "CREATED_AT"), Rows.ldt(rs, "UPDATED_AT"));
                return new SessionWithUser(s, u);
            }, tokenHash, Rows.ts(now));
        return rows.isEmpty() ? null : rows.get(0);
    }

    /**
     * W2 审批整改 P0-5：按会话 ID 只读复验（不滑动续期）——供 SSE 长连接在每次 tick 时确认
     * 会话未撤销/未过期且账号未禁用。已撤销/已过期/账号禁用返回 null。
     */
    public SessionWithUser findValidSessionById(long sessionId, LocalDateTime now) {
        List<SessionWithUser> rows = jdbc.query(
            "SELECT S.ID S_ID, S.USER_ID S_USER_ID, S.TOKEN_HASH S_TOKEN_HASH, S.CSRF_HASH S_CSRF_HASH, "
                + "S.CREATED_AT S_CREATED_AT, S.LAST_SEEN_AT S_LAST_SEEN_AT, S.EXPIRES_AT S_EXPIRES_AT, "
                + "S.REVOKED_AT S_REVOKED_AT, S.CLIENT_IP S_CLIENT_IP, S.USER_AGENT S_USER_AGENT, "
                + "U.ID, U.USERNAME, U.USERNAME_LOWER, U.DISPLAY_NAME, U.PASSWORD_HASH, U.STATUS, "
                + "U.FAILED_LOGIN_COUNT, U.LOCKED_UNTIL, U.LAST_LOGIN_AT, U.MUST_CHANGE_PASSWORD, "
                + "U.CREATED_AT, U.UPDATED_AT "
                + "FROM USER_SESSION S JOIN USER_ACCOUNT U ON U.ID = S.USER_ID "
                + "WHERE S.ID = ? AND S.REVOKED_AT IS NULL AND S.EXPIRES_AT > ? AND U.STATUS <> 'DISABLED'",
            (rs, i) -> {
                SessionRow s = new SessionRow(
                    rs.getLong("S_ID"), rs.getLong("S_USER_ID"), rs.getString("S_TOKEN_HASH"),
                    rs.getString("S_CSRF_HASH"), Rows.ldt(rs, "S_CREATED_AT"), Rows.ldt(rs, "S_LAST_SEEN_AT"),
                    Rows.ldt(rs, "S_EXPIRES_AT"), Rows.ldt(rs, "S_REVOKED_AT"), rs.getString("S_CLIENT_IP"),
                    rs.getString("S_USER_AGENT"));
                UserRow u = new UserRow(
                    rs.getLong("ID"), rs.getString("USERNAME"), rs.getString("DISPLAY_NAME"),
                    rs.getString("PASSWORD_HASH"), rs.getString("STATUS"), rs.getInt("FAILED_LOGIN_COUNT"),
                    Rows.ldt(rs, "LOCKED_UNTIL"), Rows.ldt(rs, "LAST_LOGIN_AT"), Rows.bool(rs, "MUST_CHANGE_PASSWORD"),
                    Rows.ldt(rs, "CREATED_AT"), Rows.ldt(rs, "UPDATED_AT"));
                return new SessionWithUser(s, u);
            }, sessionId, Rows.ts(now));
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** 条件撤销当前会话：只撤销未撤销的会话；不触碰 LAST_SEEN_AT/EXPIRES_AT。 */
    public int revokeSession(String tokenHash, LocalDateTime now) {
        if (tokenHash == null || tokenHash.isEmpty()) {
            return 0;
        }
        return jdbc.update("UPDATE USER_SESSION SET REVOKED_AT = ? WHERE TOKEN_HASH = ? AND REVOKED_AT IS NULL",
            Rows.ts(now), tokenHash);
    }

    /** 撤销某用户全部未撤销会话（禁用/重置密码/自行改密）。 */
    public int revokeAllSessions(long userId, LocalDateTime now) {
        return jdbc.update("UPDATE USER_SESSION SET REVOKED_AT = ? WHERE USER_ID = ? AND REVOKED_AT IS NULL",
            Rows.ts(now), userId);
    }

    /** 按令牌哈希读取会话（不校验、不续期；logout 审计与诊断用）。 */
    public SessionRow findSessionByTokenHash(String tokenHash) {
        if (tokenHash == null || tokenHash.isEmpty()) {
            return null;
        }
        List<SessionRow> rows = jdbc.query("SELECT " + SESSION_COLS + " FROM USER_SESSION WHERE TOKEN_HASH = ?",
            (rs, i) -> mapSession(rs), tokenHash);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /**
     * 轮换当前会话绑定的 CSRF 哈希（仅未撤销且未过期会话）。/api/auth/me 在 CSRF Cookie
     * 缺失/不匹配（例如浏览器清除了 Cookie）时签发新值；已撤销/过期会话返回 false，绝不复活。
     */
    public boolean updateSessionCsrf(long sessionId, String newCsrfHash, LocalDateTime now) {
        return jdbc.update("UPDATE USER_SESSION SET CSRF_HASH = ? WHERE ID = ? AND REVOKED_AT IS NULL AND EXPIRES_AT > ?",
            newCsrfHash, sessionId, Rows.ts(now)) > 0;
    }

    /** 清理已过期会话（成功/撤销历史只保留到过期；审计日志不受影响）。 */
    public int deleteExpiredSessions(LocalDateTime now) {
        return jdbc.update("DELETE FROM USER_SESSION WHERE EXPIRES_AT <= ?", Rows.ts(now));
    }
}
