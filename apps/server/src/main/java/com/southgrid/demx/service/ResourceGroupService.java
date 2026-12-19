package com.southgrid.demx.service;

import com.southgrid.demx.common.ApiException;
import com.southgrid.demx.common.TimeService;
import com.southgrid.demx.model.ResourceGroupDtos.GroupRequest;
import com.southgrid.demx.model.ResourceGroupDtos.GroupView;
import com.southgrid.demx.model.ResourceGroupDtos.Member;
import com.southgrid.demx.store.IdentityStore;
import com.southgrid.demx.store.ResourceGroupStore;
import com.southgrid.demx.store.ResourceGroupStore.GroupRow;
import com.southgrid.demx.store.ResourceGroupStore.MemberRow;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * W1.1 资源组服务：资源组 CRUD、成员增删、以及供 PlatformService 调用的主机分组接口。
 *
 * <p>权限：资源组管理 API 使用 {@code group.manage}；主机分组变更（{@link #replaceHostGroups}）
 * 属于“分组主机”，使用 {@code host.manage + HOST 对象范围}。授权判定不在此处：组作为
 * ROLE_RESOURCE_GRANT 的 RESOURCE_GROUP 对象被授权后，其当前成员由 PermissionService 动态解析。</p>
 *
 * <p>所有变更写审计：group.create / group.update / group.delete / group.member.add /
 * group.member.remove / group.membership.replace。成员只允许 HOST 或 DB 资源，且必须存在。</p>
 */
@Service
public class ResourceGroupService {
    public static final String ACTION_CREATE = "group.create";
    public static final String ACTION_UPDATE = "group.update";
    public static final String ACTION_DELETE = "group.delete";
    public static final String ACTION_MEMBER_ADD = "group.member.add";
    public static final String ACTION_MEMBER_REMOVE = "group.member.remove";
    public static final String ACTION_MEMBERSHIP_REPLACE = "group.membership.replace";

    /** 添加成员的结果：视图 + 是否真的新增（controller 据此返回 201/200）。 */
    public record AddResult(GroupView group, boolean added) {
    }

    private record Res(String type, long id) {
    }

    private final ResourceGroupStore store;
    private final IdentityStore identityStore;
    private final PermissionService permissions;
    private final AuditService audit;
    private final TimeService times;

    public ResourceGroupService(ResourceGroupStore store, IdentityStore identityStore,
                                PermissionService permissions, AuditService audit, TimeService times) {
        this.store = store;
        this.identityStore = identityStore;
        this.permissions = permissions;
        this.audit = audit;
        this.times = times;
    }

    private LocalDateTime now() {
        return times.now().truncatedTo(ChronoUnit.MILLIS);
    }

    // ================================================================== 供 lead/PlatformService 调用的主机分组接口

    /** 某主机所属资源组引用 [{id,name}]（按组 ID 升序）；不做权限校验，调用方负责。 */
    public List<Map<String, Object>> groupRefsOfHost(long hostId) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (GroupRow g : store.groupsOfHost(hostId)) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", g.id());
            m.put("name", g.name());
            out.add(m);
        }
        return out;
    }

    /** 某主机所属资源组 ID 集合（按组 ID 升序）；不做权限校验，调用方负责。 */
    public Set<Long> hostGroupIds(long hostId) {
        return store.hostGroupIds(hostId);
    }

    /**
     * W1.7 删除主机时清理其 HOST 成员关系（由 PlatformService 在同一事务内调用；不做权限校验，
     * 调用方已校验 host.manage + HOST 范围）。返回清理的行数。
     */
    public int removeHostMembershipsOnDelete(long hostId) {
        return store.deleteMembersByResource("HOST", hostId);
    }

    /**
     * 复审整改（2026-12-19）：删除 HOST/DB 资源时清理其全部资源组成员关系与角色资源直授（调用方在事务内）。
     * 返回清理的行数（成员 + 授权）。
     */
    public int removeResourceReferencesOnDelete(String resourceType, long resourceId) {
        return store.deleteMembersByResource(resourceType, resourceId)
            + store.deleteRoleGrantsForResource(resourceType, resourceId);
    }

    /**
     * 仅替换某主机的 HOST 成员关系（不触碰该主机的 DB 成员或其他主机）：先校验所有目标组存在，
     * 再删除旧 HOST 行并插入新行；组集合未变化时不写库也不写审计。
     *
     * <p>权限：{@code host.manage} + HOST 对象范围（PlatformService 已经校验过时可重复调用，幂等）。
     * 审计：group.membership.replace，操作人使用 actorName（为空时取当前用户/ system）。</p>
     *
     * @throws ApiException 404 HOST 不存在；403 无权限；400 目标资源组不存在
     */
    @Transactional
    public void replaceHostGroups(long hostId, Collection<Long> groupIds, String actorName) {
        permissions.requireSuperAdmin(PermissionCatalog.GROUP_MANAGE);
        permissions.require(PermissionCatalog.HOST_MANAGE, "HOST", hostId);
        Set<Long> wanted = new LinkedHashSet<>();
        if (groupIds != null) {
            for (Long gid : groupIds) {
                if (gid == null) {
                    throw ApiException.badRequest("INVALID_GROUP", "groupIds 不能包含 null");
                }
                wanted.add(gid);
            }
        }
        Set<Long> existing = store.existingGroupIds(wanted);
        for (Long gid : wanted) {
            if (!existing.contains(gid)) {
                throw ApiException.badRequest("GROUP_NOT_FOUND", "资源组不存在：" + gid);
            }
        }
        Set<Long> before = store.hostGroupIds(hostId);
        if (before.equals(wanted)) {
            return;
        }
        LocalDateTime now = now();
        store.replaceHostMemberships(hostId, wanted, now);
        String actor = actorName;
        if (actor == null || actor.isBlank()) {
            PermissionService.CurrentUser u = permissions.current();
            actor = u == null ? "system" : u.username();
        } else {
            actor = actor.trim();
        }
        audit.record(actor, ACTION_MEMBERSHIP_REPLACE, "SUCCESS", "HOST", hostId,
            detail("beforeGroupIds", new ArrayList<>(before), "afterGroupIds", new ArrayList<>(wanted)));
    }

    // ================================================================== 资源组 API

    public List<GroupView> listGroups() {
        permissions.requireSuperAdmin(PermissionCatalog.GROUP_MANAGE);
        List<GroupView> out = new ArrayList<>();
        for (GroupRow g : store.listGroups()) {
            out.add(groupView(g));
        }
        return out;
    }

    public GroupView getGroup(long id) {
        permissions.requireSuperAdmin(PermissionCatalog.GROUP_MANAGE);
        return groupView(requireGroup(id));
    }

    @Transactional
    public GroupView createGroup(GroupRequest req) {
        permissions.requireSuperAdmin(PermissionCatalog.GROUP_MANAGE);
        if (req == null) {
            throw ApiException.badRequest("请求体不能为空");
        }
        String name = normalizeName(req.name(), true);
        if (store.findGroupByName(name) != null) {
            throw ApiException.conflict("GROUP_NAME_EXISTS", "资源组名称已存在：" + name);
        }
        String description = normalizeDescription(req.description());
        List<Res> members = validateMembers(req.members());
        LocalDateTime now = now();
        long id = store.nextId();
        store.insertGroup(id, name, description, now);
        for (Res r : members) {
            store.addMember(id, r.type(), r.id(), now);
        }
        audit.success(ACTION_CREATE, "RESOURCE_GROUP", id,
            detail("name", name, "members", memberMaps(members), "memberCount", members.size()));
        return groupView(store.findGroup(id));
    }

    /**
     * PUT /api/resource-groups/{id}：name/description 省略=保持；members 为 null=保持，显式空数组=清空成员。
     */
    @Transactional
    public GroupView updateGroup(long id, GroupRequest req) {
        permissions.requireSuperAdmin(PermissionCatalog.GROUP_MANAGE);
        if (req == null) {
            req = new GroupRequest(null, null, null);
        }
        GroupRow existing = requireGroup(id);
        String newName = req.name() == null ? existing.name() : normalizeName(req.name(), true);
        if (!newName.equals(existing.name())) {
            GroupRow other = store.findGroupByName(newName);
            if (other != null && other.id() != id) {
                throw ApiException.conflict("GROUP_NAME_EXISTS", "资源组名称已存在：" + newName);
            }
        }
        String newDescription = req.description() == null ? existing.description()
            : normalizeDescription(req.description());
        List<Res> newMembers = req.members() == null ? null : validateMembers(req.members());
        LocalDateTime now = now();
        store.updateGroup(id, newName, newDescription, now);
        if (newMembers != null) {
            store.deleteMembers(id);
            for (Res r : newMembers) {
                store.addMember(id, r.type(), r.id(), now);
            }
        }
        Map<String, Object> detail = detail("beforeName", existing.name(), "name", newName,
            "membersReplaced", newMembers != null);
        if (newMembers != null) {
            detail.put("members", memberMaps(newMembers));
            detail.put("memberCount", newMembers.size());
        }
        audit.success(ACTION_UPDATE, "RESOURCE_GROUP", id, detail);
        return groupView(store.findGroup(id));
    }

    /** DELETE /api/resource-groups/{id}：删除组、成员，并清理角色授权中对该组的引用。 */
    @Transactional
    public void deleteGroup(long id) {
        permissions.requireSuperAdmin(PermissionCatalog.GROUP_MANAGE);
        GroupRow existing = requireGroup(id);
        int membersRemoved = store.deleteMembers(id);
        int grantsRemoved = store.deleteRoleGrantsForGroup(id);
        store.deleteGroup(id);
        audit.success(ACTION_DELETE, "RESOURCE_GROUP", id,
            detail("name", existing.name(), "membersRemoved", membersRemoved, "roleGrantsRemoved", grantsRemoved));
    }

    /**
     * POST /api/resource-groups/{id}/members：添加 HOST/DB 成员。
     * 已在组内则幂等成功（added=false，不重复写审计）。
     */
    @Transactional
    public AddResult addMember(long groupId, Member member) {
        permissions.requireSuperAdmin(PermissionCatalog.GROUP_MANAGE);
        requireGroup(groupId);
        Res res = validateMember(member);
        LocalDateTime now = now();
        boolean added = store.addMember(groupId, res.type(), res.id(), now);
        if (added) {
            audit.success(ACTION_MEMBER_ADD, "RESOURCE_GROUP", groupId,
                detail("resourceType", res.type(), "resourceId", res.id()));
        }
        return new AddResult(groupView(store.findGroup(groupId)), added);
    }

    /**
     * DELETE /api/resource-groups/{id}/members：移除 HOST/DB 成员。
     * 成员本就不在组内时幂等成功（不写审计）；资源对象是否仍存在不阻断移除。
     */
    @Transactional
    public GroupView removeMember(long groupId, String resourceType, Long resourceId) {
        permissions.requireSuperAdmin(PermissionCatalog.GROUP_MANAGE);
        requireGroup(groupId);
        String type = normalizeMemberType(resourceType);
        if (resourceId == null || resourceId <= 0) {
            throw ApiException.badRequest("INVALID_MEMBER", "resourceId 必须为正整数");
        }
        int removed = store.removeMember(groupId, type, resourceId);
        if (removed > 0) {
            audit.success(ACTION_MEMBER_REMOVE, "RESOURCE_GROUP", groupId,
                detail("resourceType", type, "resourceId", resourceId));
        }
        return groupView(store.findGroup(groupId));
    }

    // ================================================================== 校验/映射

    private GroupRow requireGroup(long id) {
        GroupRow row = store.findGroup(id);
        if (row == null) {
            throw new ApiException(org.springframework.http.HttpStatus.NOT_FOUND, "NOT_FOUND", "资源组不存在：" + id);
        }
        return row;
    }

    private static String normalizeName(String raw, boolean required) {
        if (raw == null || raw.isBlank()) {
            if (required) {
                throw ApiException.badRequest("INVALID_GROUP_NAME", "资源组名称不能为空");
            }
            return null;
        }
        String name = raw.trim();
        if (name.length() > 128) {
            throw ApiException.badRequest("INVALID_GROUP_NAME", "资源组名称不能超过 128 字符");
        }
        for (int i = 0; i < name.length(); i++) {
            if (name.charAt(i) < 0x20 || name.charAt(i) == 0x7f) {
                throw ApiException.badRequest("INVALID_GROUP_NAME", "资源组名称不能包含控制字符");
            }
        }
        return name;
    }

    private static String normalizeDescription(String raw) {
        if (raw == null) {
            return null;
        }
        String d = raw.trim();
        if (d.length() > 500) {
            throw ApiException.badRequest("INVALID_DESCRIPTION", "描述不能超过 500 字符");
        }
        return d.isEmpty() ? null : d;
    }

    private static String normalizeMemberType(String raw) {
        if (raw == null || raw.isBlank()) {
            throw ApiException.badRequest("INVALID_MEMBER", "resourceType 不能为空（HOST 或 DB）");
        }
        String type = raw.trim().toUpperCase(Locale.ROOT);
        if (!"HOST".equals(type) && !"DB".equals(type) && !"PROCESS".equals(type)) {
            throw ApiException.badRequest("INVALID_MEMBER", "资源组成员只允许 HOST、DB 或 PROCESS");
        }
        return type;
    }

    /** 校验单个成员：允许 HOST/DB，必须存在。 */
    private Res validateMember(Member member) {
        if (member == null) {
            throw ApiException.badRequest("INVALID_MEMBER", "成员不能为空");
        }
        String type = normalizeMemberType(member.resourceType());
        Long rid = member.resourceId();
        if (rid == null || rid <= 0) {
            throw ApiException.badRequest("INVALID_MEMBER", "resourceId 必须为正整数");
        }
        boolean exists = "HOST".equals(type) ? identityStore.hostExists(rid)
            : ("DB".equals(type) ? identityStore.dbExists(rid) : identityStore.processExists(rid));
        if (!exists) {
            throw ApiException.badRequest("INVALID_MEMBER", "成员对象不存在：" + type + "/" + rid);
        }
        return new Res(type, rid);
    }

    private List<Res> validateMembers(List<Member> members) {
        if (members == null || members.isEmpty()) {
            return List.of();
        }
        if (members.size() > 2000) {
            throw ApiException.badRequest("INVALID_MEMBER", "资源组成员过多");
        }
        LinkedHashSet<Res> unique = new LinkedHashSet<>();
        for (Member m : members) {
            unique.add(validateMember(m));
        }
        List<Res> out = new ArrayList<>(unique);
        out.sort((a, b) -> a.type().compareTo(b.type()) != 0 ? a.type().compareTo(b.type())
            : Long.compare(a.id(), b.id()));
        return out;
    }

    private GroupView groupView(GroupRow g) {
        List<Member> members = new ArrayList<>();
        List<Long> hostIds = new ArrayList<>();
        List<Long> dbIds = new ArrayList<>();
        for (MemberRow m : store.members(g.id())) {
            String type = m.resourceType();
            members.add(new Member(type, m.resourceId()));
            if ("HOST".equals(type)) {
                hostIds.add(m.resourceId());
            } else if ("DB".equals(type)) {
                dbIds.add(m.resourceId());
            }
        }
        return new GroupView(g.id(), g.name(), g.description(), members, hostIds, dbIds,
            times.iso(g.createdAt()), times.iso(g.updatedAt()));
    }

    private static List<Map<String, Object>> memberMaps(Collection<Res> members) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Res r : members) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("resourceType", r.type());
            m.put("resourceId", r.id());
            out.add(m);
        }
        return out;
    }

    private static Map<String, Object> detail(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) {
            m.put(String.valueOf(kv[i]), kv[i + 1]);
        }
        return m;
    }
}
