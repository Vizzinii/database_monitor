package com.southgrid.demx.service;

import com.southgrid.demx.common.ApiException;
import com.southgrid.demx.common.WebRequestContext;
import com.southgrid.demx.config.DemxProperties;
import com.southgrid.demx.store.IdentityStore;
import com.southgrid.demx.store.IdentityStore.GrantRow;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.LinkedHashMap;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

/**
 * W1.1 权限与对象范围服务（跨模块固定 API，见 docs/design/W1-实现契约_20261218.md §2）。
 *
 * <p>核心语义：</p>
 * <ul>
 *   <li>认证显式关闭（demx.auth.enabled=false）：{@link #current()} 返回合成超级管理员 id=0；
 *       {@link #visibleHostIds()}/{@link #visibleDbIds()} 返回 null（不限）。</li>
 *   <li>后台任务/无 Web 上下文（认证开启时）：{@link #current()} 返回 null；范围不限（null），
 *       权限校验放行（契约：“后台任务内部调用不受当前用户限制”）。</li>
 *   <li>未认证的 Web 请求（理论上已被 AuthFilter 拒绝）：has=false、范围为空、
 *       require 抛 401 UNAUTHENTICATED；这是纵深防御，不替代 AuthFilter。</li>
 *   <li>ADMIN 角色隐式拥有全部权限点与全部资源范围；其他角色按 ROLE_PERMISSION 并集取权限，
 *       按 ROLE_RESOURCE_GRANT 并集 + 资源组当前成员解析对象范围：
 *       <ul>
 *         <li>{@code HOST} 授权/组成员：该主机 + 其下全部 DB 实例；</li>
 *         <li>{@code DB} 授权/组成员：仅该 DB（所属主机不因此出现在主机列表/详情）；</li>
 *         <li>{@code RESOURCE_GROUP} 授权：该组<b>当前</b>全部成员（组变更后动态生效）。</li>
 *       </ul></li>
 *   <li>{@link #require(String, String, Long)} 对不存在的 HOST/DB/RESOURCE_GROUP 抛 404 NOT_FOUND；
 *       存在但不在范围/无权限抛 403 FORBIDDEN 并写 DENIED 审计（action=权限点，resourceType/resourceId 为被拒对象）。</li>
 * </ul>
 */
@Service
public class PermissionService {

    /** 当前用户（契约固定字段；roles 为角色 code 列表，permissions 为权限点 code 集合）。 */
    public record CurrentUser(long id, String username, String displayName, String status,
                              boolean superAdmin, boolean mustChangePassword,
                              Set<String> permissions, List<String> roles, boolean authEnabled) {
    }

    private final DemxProperties props;
    private final IdentityStore store;
    private final AuditService audit;

    public PermissionService(DemxProperties props, IdentityStore store, AuditService audit) {
        this.props = props;
        this.store = store;
        this.audit = audit;
    }

    // ------------------------------------------------------------------ 当前用户

    /** 认证关闭时的合成超级管理员（id=0）。 */
    public static CurrentUser syntheticAdmin() {
        return new CurrentUser(0L, "admin", "管理员", "ACTIVE", true, false,
            PermissionCatalog.allCodes(), List.of(PermissionCatalog.ROLE_ADMIN), false);
    }

    /** 当前用户；无 Web 上下文/后台任务返回 null；认证显式关闭时返回合成超级管理员 id=0。 */
    public CurrentUser current() {
        if (!props.getAuth().isEnabled()) {
            return syntheticAdmin();
        }
        AuthContext.Session session = AuthContext.get();
        return session == null ? null : session.user();
    }

    /** 当前用户 ID；无当前用户返回 -1（认证关闭时为合成管理员 0）。 */
    public long currentUserId() {
        CurrentUser u = current();
        return u == null ? -1L : u.id();
    }

    /** 是否超级管理员（认证关闭/后台任务视为不限，返回 true）。 */
    public boolean isSuperAdmin() {
        if (!props.getAuth().isEnabled()) {
            return true;
        }
        CurrentUser u = current();
        if (u == null) {
            return !isUnauthenticatedWeb();
        }
        return u.superAdmin();
    }

    /** 认证开启且当前线程在一个没有有效会话的 Web 请求里（纵深防御）。 */
    private boolean isUnauthenticatedWeb() {
        return props.getAuth().isEnabled() && AuthContext.get() == null && WebRequestContext.get() != null;
    }

    // ------------------------------------------------------------------ 权限点

    /** 是否拥有权限点（不校验对象范围）。ADMIN/后台/认证关闭放行；未认证 Web 请求返回 false。 */
    public boolean has(String permission) {
        if (permission == null || !PermissionCatalog.exists(permission)) {
            return false;
        }
        if (!props.getAuth().isEnabled()) {
            return true;
        }
        CurrentUser u = current();
        if (u == null) {
            return !isUnauthenticatedWeb();
        }
        if (u.superAdmin()) {
            return true;
        }
        return u.permissions() != null && u.permissions().contains(permission);
    }

    /** 无权限抛 403 FORBIDDEN 并写拒绝审计。 */
    public void require(String permission) {
        if (has(permission)) {
            return;
        }
        deny(permission, "PERMISSION", permission == null ? "unknown" : permission);
    }

    /**
     * 审批 P0-2 收口：资源组管理、用户/角色管理等“治理类”权限点一旦授予受限自定义角色，会成为
     * 横向/纵向提权入口。W1 将这些写操作限制为仅超级管理员（ADMIN）可执行：先要求权限点，
     * 再要求 superAdmin，否则 403 + DENIED 审计。后台任务/认证显式关闭不受此限制（isSuperAdmin=true）。
     */
    public void requireSuperAdmin(String permission) {
        require(permission);
        if (!isSuperAdmin()) {
            deny(permission, "PERMISSION", permission + ":admin-only");
        }
    }

    /** 权限 + 对象范围；无权限/越权 403 FORBIDDEN 并写拒绝审计，对象不存在 404 NOT_FOUND。 */
    public void require(String permission, String resourceType, Long resourceId) {
        if (!has(permission)) {
            deny(permission, resourceType, resourceId);
        }
        if (resourceType == null) {
            if (resourceId == null) {
                return; // 等价于 require(permission)
            }
            deny(permission, null, resourceId);
        }
        String type = normalizeType(resourceType);
        if (resourceId == null) {
            deny(permission, type, null);
        }
        // 存在性检查（越权与不存在区分：不存在 404，存在但越权 403）。
        if ("HOST".equals(type)) {
            if (!store.hostExists(resourceId)) {
                throw notFound(type, resourceId);
            }
        } else if ("DB".equals(type)) {
            if (!store.dbExists(resourceId)) {
                throw notFound(type, resourceId);
            }
        } else if ("RESOURCE_GROUP".equals(type)) {
            if (!store.resourceGroupExists(resourceId)) {
                throw notFound(type, resourceId);
            }
        } else if ("PROCESS".equals(type)) {
            if (!store.processExists(resourceId)) {
                throw notFound(type, resourceId);
            }
        }
        if (isSuperAdmin()) {
            return;
        }
        CurrentUser u = current();
        if (u == null) {
            // 后台任务：不限（isSuperAdmin 已处理）；未认证 Web 不应走到这里
            if (!isUnauthenticatedWeb()) {
                return;
            }
            deny(permission, type, resourceId);
        }
        if (!inScope(u, type, resourceId)) {
            deny(permission, type, resourceId);
        }
    }

    /**
     * 是否同时拥有权限点且对象在可见范围内（纯查询，不抛异常、不写审计）。
     * resourceType 为 null 且 resourceId 为 null 时等价于 {@link #has(String)}。
     */
    public boolean canAccess(String permission, String resourceType, Long resourceId) {
        if (!has(permission)) {
            return false;
        }
        if (resourceType == null) {
            return resourceId == null;
        }
        if (resourceId == null) {
            return false;
        }
        if (isSuperAdmin()) {
            return true;
        }
        CurrentUser u = current();
        if (u == null) {
            return !isUnauthenticatedWeb();
        }
        return inScope(u, normalizeType(resourceType), resourceId);
    }

    private static String normalizeType(String resourceType) {
        return resourceType == null ? null : resourceType.trim().toUpperCase(Locale.ROOT);
    }

    private ApiException notFound(String type, long id) {
        return new ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", "资源不存在：" + type + "/" + id);
    }

    /** 统一拒绝路径：写 DENIED 审计（action=权限点）后抛 403/401。 */
    private void deny(String permission, String resourceType, Object resourceId) {
        if (isUnauthenticatedWeb()) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED", "未登录或会话已过期，请重新登录");
        }
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("permission", permission);
        detail.put("resourceType", resourceType == null ? null : normalizeType(resourceType));
        detail.put("resourceId", resourceId);
        CurrentUser u = current();
        if (u != null) {
            detail.put("username", u.username());
            detail.put("roles", u.roles());
        }
        String action = permission == null || permission.isBlank() ? "permission.denied" : permission;
        String type = resourceType == null ? "PERMISSION" : normalizeType(resourceType);
        Object resId = resourceId == null ? (permission == null ? "unknown" : permission) : resourceId;
        audit.denied(action, type, resId, detail);
        throw ApiException.forbidden("FORBIDDEN",
            "权限不足" + (permission == null ? "" : "：需要 " + permission) + "（或对象不在授权范围）");
    }

    // ------------------------------------------------------------------ 资源范围

    /** 可见主机 ID；null 表示不限（超级管理员/后台/认证关闭），空集合表示无可见。 */
    public Set<Long> visibleHostIds() {
        if (!props.getAuth().isEnabled()) {
            return null;
        }
        CurrentUser u = current();
        if (u == null) {
            return isUnauthenticatedWeb() ? Set.of() : null;
        }
        if (u.superAdmin()) {
            return null;
        }
        return new LinkedHashSet<>(visibleHosts(u));
    }

    /** 可见数据库实例 ID；null 表示不限，空集合表示无可见。 */
    public Set<Long> visibleDbIds() {
        if (!props.getAuth().isEnabled()) {
            return null;
        }
        CurrentUser u = current();
        if (u == null) {
            return isUnauthenticatedWeb() ? Set.of() : null;
        }
        if (u.superAdmin()) {
            return null;
        }
        return new LinkedHashSet<>(visibleDbs(u));
    }

    /** W2：可见受管进程 ID；主机授权/主机所属资源组授权带出其全部进程，亦支持直接 PROCESS 授权。 */
    public Set<Long> visibleProcessIds() {
        if (!props.getAuth().isEnabled()) {
            return null;
        }
        CurrentUser u = current();
        if (u == null) {
            return isUnauthenticatedWeb() ? Set.of() : null;
        }
        if (u.superAdmin()) {
            return null;
        }
        return new LinkedHashSet<>(visibleProcesses(u));
    }

    private Set<Long> visibleProcesses(CurrentUser u) {
        Set<Long> hosts = visibleHosts(u);
        Set<Long> out = new LinkedHashSet<>(store.processIdsOfHosts(hosts));
        Set<Long> groups = new HashSet<>();
        for (GrantRow g : store.grantsOfUser(u.id())) {
            String type = normalizeType(g.resourceType());
            if ("PROCESS".equals(type)) {
                out.add(g.resourceId());
            } else if ("RESOURCE_GROUP".equals(type)) {
                groups.add(g.resourceId());
            }
        }
        if (!groups.isEmpty()) {
            out.addAll(store.processIdsInGroups(groups));
        }
        return out;
    }

    /**
     * 可见主机对应的 Agent 业务 ID 集合（HOST.AGENT_ID 为 VARCHAR，故为 String）。
     * null 表示不限；空集合表示无可见 Agent。供 Agent 命令/审计展示等按主机范围过滤使用。
     */
    public Set<String> visibleAgentIds() {
        Set<Long> hosts = visibleHostIds();
        if (hosts == null) {
            return null;
        }
        if (hosts.isEmpty()) {
            return Set.of();
        }
        return new LinkedHashSet<>(store.agentIdsOfHosts(hosts));
    }

    /** 用户直接 HOST 授权 + 所获资源组授权当前 HOST 成员的并集（不含仅由 DB 授权带出的主机）。 */
    private Set<Long> visibleHosts(CurrentUser u) {
        List<GrantRow> grants = store.grantsOfUser(u.id());
        Set<Long> hosts = new HashSet<>();
        Set<Long> groups = new HashSet<>();
        for (GrantRow g : grants) {
            String type = normalizeType(g.resourceType());
            if ("HOST".equals(type)) {
                hosts.add(g.resourceId());
            } else if ("RESOURCE_GROUP".equals(type)) {
                groups.add(g.resourceId());
            }
        }
        if (!groups.isEmpty()) {
            hosts.addAll(store.hostIdsInGroups(groups));
        }
        return hosts;
    }

    /**
     * 可见 DB：显式 DB 授权 + 资源组 DB 成员 + 所有可见 HOST（显式 HOST 授权、组内 HOST 成员）
     * 下的全部 DB 实例。
     */
    private Set<Long> visibleDbs(CurrentUser u) {
        List<GrantRow> grants = store.grantsOfUser(u.id());
        Set<Long> hosts = new HashSet<>();
        Set<Long> groups = new HashSet<>();
        Set<Long> dbs = new HashSet<>();
        for (GrantRow g : grants) {
            String type = normalizeType(g.resourceType());
            if ("HOST".equals(type)) {
                hosts.add(g.resourceId());
            } else if ("DB".equals(type)) {
                dbs.add(g.resourceId());
            } else if ("RESOURCE_GROUP".equals(type)) {
                groups.add(g.resourceId());
            }
        }
        if (!groups.isEmpty()) {
            hosts.addAll(store.hostIdsInGroups(groups));
            dbs.addAll(store.dbIdsInGroups(groups));
        }
        if (!hosts.isEmpty()) {
            dbs.addAll(store.dbIdsOfHosts(hosts));
        }
        return dbs;
    }

    /** 非 HOST/DB/RESOURCE_GROUP 类型：仅显式 (type,id) 授权可访问。 */
    private Set<GrantRow> explicitGrants(CurrentUser u) {
        return new HashSet<>(store.grantsOfUser(u.id()));
    }

    private boolean inScope(CurrentUser u, String type, long id) {
        if (type == null) {
            return false;
        }
        switch (type) {
            case "HOST":
                return visibleHosts(u).contains(id);
            case "DB":
                return visibleDbs(u).contains(id);
            case "PROCESS":
                return visibleProcesses(u).contains(id);
            case "RESOURCE_GROUP": {
                for (GrantRow g : store.grantsOfUser(u.id())) {
                    if ("RESOURCE_GROUP".equals(normalizeType(g.resourceType())) && g.resourceId() == id) {
                        return true;
                    }
                }
                Set<Long> hostsInGroup = new HashSet<>(store.hostIdsInGroups(List.of(id)));
                if (!hostsInGroup.isEmpty()) {
                    hostsInGroup.retainAll(visibleHosts(u));
                    if (!hostsInGroup.isEmpty()) {
                        return true;
                    }
                }
                Set<Long> dbsInGroup = new HashSet<>(store.dbIdsInGroups(List.of(id)));
                dbsInGroup.retainAll(visibleDbs(u));
                return !dbsInGroup.isEmpty();
            }
            default:
                for (GrantRow g : explicitGrants(u)) {
                    if (type.equals(normalizeType(g.resourceType())) && g.resourceId() == id) {
                        return true;
                    }
                }
                return false;
        }
    }
}
