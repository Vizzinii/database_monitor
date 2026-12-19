package com.southgrid.demx.store;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * W1.1 资源组存储：RESOURCE_GROUP / RESOURCE_GROUP_MEMBER（V005）。
 * 资源组成员只由业务层校验为 HOST/DB；本类只做 SQL。
 */
@Repository
public class ResourceGroupStore {
    public record GroupRow(long id, String name, String description, LocalDateTime createdAt,
                           LocalDateTime updatedAt) {
    }

    public record MemberRow(long id, long groupId, String resourceType, long resourceId,
                            LocalDateTime createdAt) {
    }

    private final JdbcTemplate jdbc;

    public ResourceGroupStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 取 SEQ_DEMX 下一个 ID（资源组、成员行共用）。 */
    public long nextId() {
        Long id = jdbc.queryForObject("SELECT SEQ_DEMX.NEXTVAL FROM DUAL", Long.class);
        return Objects.requireNonNull(id, "SEQ_DEMX.NEXTVAL returned null");
    }

    private static GroupRow mapGroup(ResultSet rs, int rowNum) throws SQLException {
        return new GroupRow(rs.getLong("ID"), rs.getString("NAME"), rs.getString("DESCRIPTION"),
            Rows.ldt(rs, "CREATED_AT"), Rows.ldt(rs, "UPDATED_AT"));
    }

    private static MemberRow mapMember(ResultSet rs, int rowNum) throws SQLException {
        return new MemberRow(rs.getLong("ID"), rs.getLong("GROUP_ID"), rs.getString("RESOURCE_TYPE"),
            rs.getLong("RESOURCE_ID"), Rows.ldt(rs, "CREATED_AT"));
    }

    public List<GroupRow> listGroups() {
        return jdbc.query("SELECT ID, NAME, DESCRIPTION, CREATED_AT, UPDATED_AT FROM RESOURCE_GROUP ORDER BY ID",
            ResourceGroupStore::mapGroup);
    }

    public GroupRow findGroup(long id) {
        List<GroupRow> list = jdbc.query(
            "SELECT ID, NAME, DESCRIPTION, CREATED_AT, UPDATED_AT FROM RESOURCE_GROUP WHERE ID = ?",
            ResourceGroupStore::mapGroup, id);
        return list.isEmpty() ? null : list.get(0);
    }

    public GroupRow findGroupByName(String name) {
        if (name == null) {
            return null;
        }
        List<GroupRow> list = jdbc.query(
            "SELECT ID, NAME, DESCRIPTION, CREATED_AT, UPDATED_AT FROM RESOURCE_GROUP WHERE NAME = ?",
            ResourceGroupStore::mapGroup, name);
        return list.isEmpty() ? null : list.get(0);
    }

    public void insertGroup(long id, String name, String description, LocalDateTime now) {
        jdbc.update("INSERT INTO RESOURCE_GROUP (ID, NAME, DESCRIPTION, CREATED_AT, UPDATED_AT) VALUES (?, ?, ?, ?, ?)",
            id, name, description, Rows.ts(now), Rows.ts(now));
    }

    public int updateGroup(long id, String name, String description, LocalDateTime now) {
        return jdbc.update("UPDATE RESOURCE_GROUP SET NAME = ?, DESCRIPTION = ?, UPDATED_AT = ? WHERE ID = ?",
            name, description, Rows.ts(now), id);
    }

    public int deleteGroup(long id) {
        return jdbc.update("DELETE FROM RESOURCE_GROUP WHERE ID = ?", id);
    }

    public List<MemberRow> members(long groupId) {
        return jdbc.query("SELECT ID, GROUP_ID, RESOURCE_TYPE, RESOURCE_ID, CREATED_AT FROM RESOURCE_GROUP_MEMBER "
            + "WHERE GROUP_ID = ? ORDER BY RESOURCE_TYPE, RESOURCE_ID", ResourceGroupStore::mapMember, groupId);
    }

    public boolean memberExists(long groupId, String resourceType, long resourceId) {
        Long n = jdbc.queryForObject("SELECT COUNT(*) FROM RESOURCE_GROUP_MEMBER WHERE GROUP_ID = ? "
            + "AND RESOURCE_TYPE = ? AND RESOURCE_ID = ?", Long.class, groupId, resourceType, resourceId);
        return n != null && n > 0;
    }

    /**
     * 添加成员；已存在（或并发插入撞唯一索引）返回 false，不抛异常。
     */
    public boolean addMember(long groupId, String resourceType, long resourceId, LocalDateTime now) {
        if (memberExists(groupId, resourceType, resourceId)) {
            return false;
        }
        try {
            jdbc.update("INSERT INTO RESOURCE_GROUP_MEMBER (ID, GROUP_ID, RESOURCE_TYPE, RESOURCE_ID, CREATED_AT) "
                + "VALUES (?, ?, ?, ?, ?)", nextId(), groupId, resourceType, resourceId, Rows.ts(now));
            return true;
        } catch (DataAccessException e) {
            // 并发重复添加：唯一索引冲突视为已存在
            if (memberExists(groupId, resourceType, resourceId)) {
                return false;
            }
            throw e;
        }
    }

    public int removeMember(long groupId, String resourceType, long resourceId) {
        return jdbc.update("DELETE FROM RESOURCE_GROUP_MEMBER WHERE GROUP_ID = ? AND RESOURCE_TYPE = ? "
            + "AND RESOURCE_ID = ?", groupId, resourceType, resourceId);
    }

    public int deleteMembers(long groupId) {
        return jdbc.update("DELETE FROM RESOURCE_GROUP_MEMBER WHERE GROUP_ID = ?", groupId);
    }

    /** 删除角色资源授权中对某资源组的引用（资源组被删除时清理，避免悬挂授权）。 */
    public int deleteRoleGrantsForGroup(long groupId) {
        return jdbc.update("DELETE FROM ROLE_RESOURCE_GRANT WHERE RESOURCE_TYPE = 'RESOURCE_GROUP' "
            + "AND RESOURCE_ID = ?", groupId);
    }

    /** 某主机作为 HOST 成员所在的所有资源组 ID。 */
    public Set<Long> hostGroupIds(long hostId) {
        return new LinkedHashSet<>(jdbc.queryForList("SELECT GROUP_ID FROM RESOURCE_GROUP_MEMBER "
            + "WHERE RESOURCE_TYPE = 'HOST' AND RESOURCE_ID = ? ORDER BY GROUP_ID", Long.class, hostId));
    }

    /** 某主机所属资源组 [{id,name}]（按组 ID 排序）。 */
    public List<GroupRow> groupsOfHost(long hostId) {
        return jdbc.query("SELECT G.ID, G.NAME, G.DESCRIPTION, G.CREATED_AT, G.UPDATED_AT FROM RESOURCE_GROUP G "
            + "JOIN RESOURCE_GROUP_MEMBER M ON M.GROUP_ID = G.ID "
            + "WHERE M.RESOURCE_TYPE = 'HOST' AND M.RESOURCE_ID = ? ORDER BY G.ID",
            ResourceGroupStore::mapGroup, hostId);
    }

    /**
     * 仅替换某主机的 HOST 成员关系：删除该主机的旧 HOST 成员行，按 groupIds 重新插入。
     * 不触碰任何 DB 成员或其他主机的成员。调用方保证 groupIds 已校验且位于事务中。
     */
    public void replaceHostMemberships(long hostId, Collection<Long> groupIds, LocalDateTime now) {
        jdbc.update("DELETE FROM RESOURCE_GROUP_MEMBER WHERE RESOURCE_TYPE = 'HOST' AND RESOURCE_ID = ?", hostId);
        Set<Long> unique = new LinkedHashSet<>(groupIds == null ? List.of() : groupIds);
        for (Long gid : unique) {
            jdbc.update("INSERT INTO RESOURCE_GROUP_MEMBER (ID, GROUP_ID, RESOURCE_TYPE, RESOURCE_ID, CREATED_AT) "
                + "VALUES (?, ?, 'HOST', ?, ?)", nextId(), gid, hostId, Rows.ts(now));
        }
    }

    /** 事务内协助校验用：返回存在的组 ID 集合。 */
    public Set<Long> existingGroupIds(Collection<Long> ids) {
        if (ids == null || ids.isEmpty()) {
            return Set.of();
        }
        List<Long> values = new ArrayList<>(new LinkedHashSet<>(ids));
        String placeholders = String.join(",", java.util.Collections.nCopies(values.size(), "?"));
        return new LinkedHashSet<>(jdbc.queryForList(
            "SELECT ID FROM RESOURCE_GROUP WHERE ID IN (" + placeholders + ")", Long.class, values.toArray()));
    }

    /** W1.7 删除主机时清理其全部资源组成员关系（不触碰其它主机/DB 的成员关系）。 */
    public int deleteMembersByResource(String resourceType, long resourceId) {
        return jdbc.update("DELETE FROM RESOURCE_GROUP_MEMBER WHERE RESOURCE_TYPE=? AND RESOURCE_ID=?",
            resourceType, resourceId);
    }

    /**
     * 复审整改（2026-12-19）：资源（HOST/DB）删除时清理角色资源直授中对该资源的引用，
     * 避免悬挂的 ROLE_RESOURCE_GRANT 让受限用户继续命中已删资源的可见范围（如历史告警事件列表）。
     */
    public int deleteRoleGrantsForResource(String resourceType, long resourceId) {
        return jdbc.update("DELETE FROM ROLE_RESOURCE_GRANT WHERE RESOURCE_TYPE=? AND RESOURCE_ID=?",
            resourceType, resourceId);
    }
}
