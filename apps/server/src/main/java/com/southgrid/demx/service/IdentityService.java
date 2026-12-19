package com.southgrid.demx.service;

import com.southgrid.demx.common.ApiException;
import com.southgrid.demx.common.TimeService;
import com.southgrid.demx.model.IdentityDtos.GrantDto;
import com.southgrid.demx.model.IdentityDtos.PageResult;
import com.southgrid.demx.model.IdentityDtos.PermissionItem;
import com.southgrid.demx.model.IdentityDtos.ResetPasswordRequest;
import com.southgrid.demx.model.IdentityDtos.RoleRef;
import com.southgrid.demx.model.IdentityDtos.RoleRequest;
import com.southgrid.demx.model.IdentityDtos.RoleView;
import com.southgrid.demx.model.IdentityDtos.UserCreateRequest;
import com.southgrid.demx.model.IdentityDtos.UserUpdateRequest;
import com.southgrid.demx.model.IdentityDtos.UserView;
import com.southgrid.demx.store.ApiTokenStore;
import com.southgrid.demx.store.IdentityStore;
import com.southgrid.demx.store.IdentityStore.GrantRow;
import com.southgrid.demx.store.IdentityStore.RoleRow;
import com.southgrid.demx.store.IdentityStore.UserRow;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * W1.1 用户/角色/权限目录管理服务（服务端校验 + 审计）。
 *
 * <p>调用方（{@code IdentityController}）负责 {@code PermissionService} 权限点校验；本类只做
 * 业务规则：用户名/角色代码唯一、密码策略、角色/授权对象存在性、内置角色保护、
 * 最后一个启用 ADMIN 防锁死、引用中角色不可删、禁用/重置密码撤销全部会话等。
 * 所有写方法在事务中完成并写 {@code user.*}/{@code role.*} 审计，审计详情不含口令。</p>
 */
@Service
public class IdentityService {
    public static final int DEFAULT_PAGE_SIZE = 20;
    public static final int MAX_PAGE_SIZE = 200;
    private static final Pattern USERNAME = Pattern.compile("[A-Za-z0-9_.@-]{3,64}");
    private static final Pattern ROLE_CODE = Pattern.compile("[A-Z][A-Z0-9_]{1,63}");
    private static final Set<String> USER_STATUSES = Set.of("ACTIVE", "DISABLED", "LOCKED");
    private static final Set<String> GRANT_TYPES = Set.of("HOST", "DB", "PROCESS", "RESOURCE_GROUP");

    private final IdentityStore store;
    private final PasswordHasher hasher;
    private final AuditService audit;
    private final TimeService times;
    private final PermissionService permissions;
    private ApiTokenStore apiTokenStore;

    public IdentityService(IdentityStore store, PasswordHasher hasher, AuditService audit, TimeService times,
                           PermissionService permissions) {
        this.store = store;
        this.hasher = hasher;
        this.audit = audit;
        this.times = times;
        this.permissions = permissions;
    }

    /** W3 审计整改 P0-2：可选注入，用于禁用/重置口令时吊销该用户的 DEM API v2 token。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setApiTokenStore(ApiTokenStore apiTokenStore) {
        this.apiTokenStore = apiTokenStore;
    }

    private LocalDateTime now() {
        return times.now().truncatedTo(ChronoUnit.MILLIS);
    }

    // ================================================================== 用户

    /** GET /api/users?page=&size=（page 1-based）→ {items,total,page,size}。 */
    public PageResult<UserView> listUsers(Integer page, Integer size) {
        int p = page == null ? 1 : page;
        int s = size == null ? DEFAULT_PAGE_SIZE : size;
        if (p < 1) {
            throw ApiException.badRequest("page 必须 >= 1（1-based）");
        }
        if (s < 1 || s > MAX_PAGE_SIZE) {
            throw ApiException.badRequest("size 范围 1-" + MAX_PAGE_SIZE);
        }
        long total = store.countUsers();
        long offset = (p - 1L) * s;
        List<UserView> items = new ArrayList<>();
        if (total > 0 && offset < total && offset <= Integer.MAX_VALUE) {
            for (UserRow row : store.listUsers((int) offset, s)) {
                items.add(userView(row));
            }
        }
        return new PageResult<>(items, total, p, s);
    }

    public UserView getUser(long id) {
        UserRow row = store.findUserById(id);
        if (row == null) {
            throw new ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", "用户不存在：" + id);
        }
        return userView(row);
    }

    /**
     * POST /api/users：新用户 ACTIVE、MUST_CHANGE_PASSWORD=1；口令按密码策略校验后只存 BCrypt。
     */
    @Transactional
    public UserView createUser(UserCreateRequest req) {
        permissions.requireSuperAdmin(PermissionCatalog.USER_MANAGE);
        if (req == null) {
            throw ApiException.badRequest("请求体不能为空");
        }
        String username = normalizeUsername(req.username());
        String lower = username.toLowerCase(Locale.ROOT);
        if (store.findUserByUsernameLower(lower) != null) {
            throw ApiException.conflict("USERNAME_EXISTS", "用户名已存在（不区分大小写）");
        }
        String displayName = normalizeDisplayName(req.displayName());
        String password = req.password();
        try {
            PasswordHasher.validatePolicy(password, username);
        } catch (IllegalArgumentException e) {
            throw ApiException.badRequest("PASSWORD_POLICY_VIOLATION", e.getMessage());
        }
        List<Long> roleIds = validateRoleIds(req.roleIds());
        LocalDateTime now = now();
        long id = store.nextId();
        String hash = hasher.hash(password);
        store.insertUser(id, username, lower, displayName, hash, "ACTIVE", true, now);
        store.replaceUserRoles(id, roleIds, now);
        Map<String, Object> detail = detail("username", username, "displayName", displayName,
            "roleIds", roleIds, "mustChangePassword", true, "status", "ACTIVE");
        audit.success("user.create", "USER", id, detail);
        return userView(store.findUserById(id));
    }

    /**
     * PUT /api/users/{id}：更新显示名/角色/状态。规则：
     * <ul>
     *   <li>省略字段保持当前值；status 只接受 ACTIVE/DISABLED（当前 LOCKED 时可原样回传 LOCKED 表示不改锁定）。</li>
     *   <li>自己不可禁用（409 CANNOT_DISABLE_SELF）。</li>
     *   <li>最后一个启用 ADMIN 不可禁用/降级（409 LAST_ADMIN_PROTECTED）；用 ADMIN 角色行 FOR UPDATE 串行化。</li>
     *   <li>禁用撤销该用户全部会话；设为 ACTIVE 会清除失败计数/锁定。</li>
     * </ul>
     */
    @Transactional
    public UserView updateUser(long id, UserUpdateRequest req) {
        permissions.requireSuperAdmin(PermissionCatalog.USER_MANAGE);
        if (req == null) {
            req = new UserUpdateRequest(null, null, null);
        }
        // 串行化管理员数量判定：同一时刻只有一个请求能修改“是否为启用 ADMIN”
        store.lockRoleByCode(PermissionCatalog.ROLE_ADMIN);
        UserRow target = store.findUserById(id);
        if (target == null) {
            throw new ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", "用户不存在：" + id);
        }
        List<Long> currentRoleIds = store.userRoleIds(id);
        List<String> currentRoleCodes = store.findRolesByIds(currentRoleIds).stream().map(RoleRow::code).toList();

        String newDisplay = req.displayName() == null ? target.displayName()
            : normalizeDisplayName(req.displayName());
        List<Long> newRoleIds = req.roleIds() == null ? currentRoleIds : validateRoleIds(req.roleIds());
        List<String> newRoleCodes = store.findRolesByIds(newRoleIds).stream().map(RoleRow::code).toList();
        String newStatus;
        if (req.status() == null) {
            newStatus = target.status();
        } else {
            newStatus = req.status().trim().toUpperCase(Locale.ROOT);
            if (!USER_STATUSES.contains(newStatus)) {
                throw ApiException.badRequest("INVALID_STATUS", "status 只能是 ACTIVE 或 DISABLED");
            }
            if ("LOCKED".equals(newStatus) && !"LOCKED".equals(target.status())) {
                throw ApiException.badRequest("INVALID_STATUS", "LOCKED 仅由登录失败自动产生；此处只能设为 ACTIVE 或 DISABLED");
            }
        }
        long actorId = permissions.currentUserId();
        if (actorId == id && "DISABLED".equals(newStatus)) {
            throw ApiException.conflict("CANNOT_DISABLE_SELF", "不能禁用当前登录的自己");
        }
        boolean wasEnabledAdmin = !"DISABLED".equals(target.status())
            && currentRoleCodes.contains(PermissionCatalog.ROLE_ADMIN);
        boolean willEnabledAdmin = !"DISABLED".equals(newStatus)
            && newRoleCodes.contains(PermissionCatalog.ROLE_ADMIN);
        boolean removingAdmin = wasEnabledAdmin && !willEnabledAdmin;
        if (removingAdmin && store.countEnabledAdmins() <= 1) {
            throw ApiException.conflict("LAST_ADMIN_PROTECTED", "不能禁用或降级最后一个启用的管理员");
        }
        LocalDateTime now = now();
        store.updateUserProfile(id, newDisplay, newStatus, target.mustChangePassword(), now);
        if (!"LOCKED".equals(newStatus)) {
            store.clearUserLock(id, now);
        }
        if (req.roleIds() != null) {
            store.replaceUserRoles(id, newRoleIds, now);
        }
        int revoked = 0;
        int apiRevoked = 0;
        if ("DISABLED".equals(newStatus)) {
            revoked = store.revokeAllSessions(id, now);
            apiRevoked = apiTokenStore == null ? 0 : apiTokenStore.revokeAllForUser(id, now);
        }
        if (removingAdmin && store.countEnabledAdmins() < 1) {
            // 双保险：任何导致零管理员的路径都回滚事务
            throw ApiException.conflict("LAST_ADMIN_PROTECTED", "不能禁用或降级最后一个启用的管理员");
        }
        Map<String, Object> detail = detail("username", target.username(),
            "beforeStatus", target.status(), "status", newStatus,
            "beforeRoleIds", currentRoleIds, "roleIds", newRoleIds,
            "displayName", newDisplay, "sessionsRevoked", revoked, "apiTokensRevoked", apiRevoked);
        audit.success("user.update", "USER", id, detail);
        return userView(store.findUserById(id));
    }

    /**
     * POST /api/users/{id}/reset-password：管理员重置口令 → 必须改密 + 撤销该用户全部会话。
     * 账号为 DISABLED 时保持禁用；其他状态（含 LOCKED）恢复 ACTIVE 并清空失败计数。
     */
    @Transactional
    public Map<String, Object> resetPassword(long id, ResetPasswordRequest req) {
        permissions.requireSuperAdmin(PermissionCatalog.USER_MANAGE);
        UserRow user = store.findUserById(id);
        if (user == null) {
            throw new ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", "用户不存在：" + id);
        }
        String newPassword = req == null ? null : req.newPassword();
        try {
            PasswordHasher.validatePolicy(newPassword, user.username());
        } catch (IllegalArgumentException e) {
            throw ApiException.badRequest("PASSWORD_POLICY_VIOLATION", e.getMessage());
        }
        LocalDateTime now = now();
        String hash = hasher.hash(newPassword);
        String statusAfter = "DISABLED".equals(user.status()) ? "DISABLED" : "ACTIVE";
        store.updateUserPassword(id, hash, true, statusAfter, now);
        int revoked = store.revokeAllSessions(id, now);
        int apiRevoked = apiTokenStore == null ? 0 : apiTokenStore.revokeAllForUser(id, now);
        audit.success("user.password.reset", "USER", id,
            detail("username", user.username(), "sessionsRevoked", revoked, "apiTokensRevoked", apiRevoked,
                "mustChangePassword", true));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("userId", id);
        out.put("mustChangePassword", true);
        out.put("reloginRequired", true);
        out.put("sessionsRevoked", revoked);
        out.put("apiTokensRevoked", apiRevoked);
        return out;
    }

    private UserView userView(UserRow row) {
        List<RoleRow> roles = store.findRolesByUserId(row.id());
        List<Long> roleIds = roles.stream().map(RoleRow::id).toList();
        List<RoleRef> refs = roles.stream().map(r -> new RoleRef(r.id(), r.code(), r.name())).toList();
        return new UserView(row.id(), row.username(), row.displayName(), row.status(), row.mustChangePassword(),
            row.failedLoginCount(), times.iso(row.lockedUntil()), times.iso(row.lastLoginAt()),
            times.iso(row.createdAt()), times.iso(row.updatedAt()), roleIds, refs);
    }

    private String normalizeUsername(String raw) {
        if (raw == null || raw.isBlank()) {
            throw ApiException.badRequest("INVALID_USERNAME", "用户名不能为空");
        }
        String u = raw.trim();
        if (!USERNAME.matcher(u).matches()) {
            throw ApiException.badRequest("INVALID_USERNAME", "用户名需为 3–64 位字母、数字或 _ . @ -");
        }
        return u;
    }

    private String normalizeDisplayName(String raw) {
        if (raw == null || raw.isBlank()) {
            throw ApiException.badRequest("INVALID_DISPLAY_NAME", "displayName 不能为空");
        }
        String d = raw.trim();
        if (d.length() > 128) {
            throw ApiException.badRequest("INVALID_DISPLAY_NAME", "displayName 不能超过 128 字符");
        }
        for (int i = 0; i < d.length(); i++) {
            if (d.charAt(i) < 0x20 || d.charAt(i) == 0x7f) {
                throw ApiException.badRequest("INVALID_DISPLAY_NAME", "displayName 不能包含控制字符");
            }
        }
        return d;
    }

    /** 去重并校验角色 ID 均存在；null 视为空列表。 */
    private List<Long> validateRoleIds(List<Long> roleIds) {
        if (roleIds == null || roleIds.isEmpty()) {
            return List.of();
        }
        LinkedHashSet<Long> unique = new LinkedHashSet<>();
        for (Long rid : roleIds) {
            if (rid == null) {
                throw ApiException.badRequest("INVALID_ROLE", "roleIds 不能包含 null");
            }
            unique.add(rid);
        }
        List<RoleRow> found = store.findRolesByIds(unique);
        if (found.size() != unique.size()) {
            Set<Long> existing = new HashSet<>();
            for (RoleRow r : found) {
                existing.add(r.id());
            }
            for (Long rid : unique) {
                if (!existing.contains(rid)) {
                    throw ApiException.badRequest("INVALID_ROLE", "角色不存在：" + rid);
                }
            }
        }
        List<Long> sorted = new ArrayList<>(unique);
        sorted.sort(Long::compareTo);
        return sorted;
    }

    // ================================================================== 角色

    public List<RoleView> listRoles() {
        List<RoleView> out = new ArrayList<>();
        for (RoleRow role : store.listRoles()) {
            out.add(roleView(role));
        }
        return out;
    }

    public RoleView getRole(long id) {
        RoleRow role = store.findRoleById(id);
        if (role == null) {
            throw new ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", "角色不存在：" + id);
        }
        return roleView(role);
    }

    /** POST /api/roles：code 唯一（大写规范）；权限点必须属于 PermissionCatalog；授权对象必须存在。 */
    @Transactional
    public RoleView createRole(RoleRequest req) {
        permissions.requireSuperAdmin(PermissionCatalog.ROLE_MANAGE);
        if (req == null) {
            throw ApiException.badRequest("请求体不能为空");
        }
        String code = validateRoleCode(req.code(), true);
        if (store.findRoleByCode(code) != null) {
            throw ApiException.conflict("ROLE_CODE_EXISTS", "角色代码已存在：" + code);
        }
        String name = normalizeRoleName(req.name(), true);
        String description = normalizeDescription(req.description());
        List<String> perms = validatePermissions(req.permissions());
        if (perms == null) {
            perms = List.of();
        }
        List<GrantRow> grants = validateGrants(req.grants());
        if (grants == null) {
            grants = List.of();
        }
        LocalDateTime now = now();
        long id = store.nextId();
        store.insertRole(id, code, name, description, now);
        store.replaceRolePermissions(id, perms, now);
        store.replaceRoleGrants(id, grants, now);
        audit.success("role.create", "ROLE", id,
            detail("code", code, "name", name, "permissions", perms, "grants", grantsForAudit(grants)));
        return roleView(store.findRoleById(id));
    }

    /**
     * PUT /api/roles/{id}：提供哪些字段就更新哪些（permissions/grants 显式空数组表示清空）；
     * 内置角色不可改 code；内置 ADMIN 的 permissions 恒为全部权限点（隐式全权）。
     */
    @Transactional
    public RoleView updateRole(long id, RoleRequest req) {
        permissions.requireSuperAdmin(PermissionCatalog.ROLE_MANAGE);
        RoleRow role = store.findRoleById(id);
        if (role == null) {
            throw new ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", "角色不存在：" + id);
        }
        if (req == null) {
            req = new RoleRequest(null, null, null, null, null);
        }
        String code = role.code();
        if (req.code() != null && !req.code().isBlank()) {
            String requested = validateRoleCode(req.code(), true);
            if (role.builtin() && !requested.equals(role.code())) {
                throw ApiException.badRequest("BUILTIN_ROLE_PROTECTED", "内置角色不可修改 code");
            }
            if (!requested.equals(role.code())) {
                if (store.findRoleByCode(requested) != null) {
                    throw ApiException.conflict("ROLE_CODE_EXISTS", "角色代码已存在：" + requested);
                }
                code = requested;
            }
        }
        String name = req.name() == null ? role.name() : normalizeRoleName(req.name(), true);
        String description = req.description() == null ? role.description()
            : normalizeDescription(req.description());
        List<String> perms = validatePermissions(req.permissions());
        List<GrantRow> grants = validateGrants(req.grants());
        LocalDateTime now = now();
        store.updateRole(id, code, name, description, now);
        if (perms != null) {
            if (PermissionCatalog.ROLE_ADMIN.equals(code)) {
                perms = new ArrayList<>(PermissionCatalog.allCodes());
            }
            store.replaceRolePermissions(id, perms, now);
        }
        if (grants != null) {
            store.replaceRoleGrants(id, grants, now);
        }
        List<String> effectivePerms = PermissionCatalog.ROLE_ADMIN.equals(code)
            ? new ArrayList<>(PermissionCatalog.allCodes()) : perms;
        List<GrantRow> effectiveGrants = grants != null ? grants : store.roleGrants(id);
        audit.success("role.update", "ROLE", id, detail("code", code, "name", name,
            "permissions", effectivePerms, "grants", grantsForAudit(effectiveGrants)));
        return roleView(store.findRoleById(id));
    }

    /** DELETE /api/roles/{id}：内置角色不可删；被任何用户引用不可删；否则连同权限/授权一起删除。 */
    @Transactional
    public void deleteRole(long id) {
        permissions.requireSuperAdmin(PermissionCatalog.ROLE_MANAGE);
        RoleRow role = store.findRoleById(id);
        if (role == null) {
            throw new ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", "角色不存在：" + id);
        }
        if (role.builtin()) {
            throw ApiException.conflict("BUILTIN_ROLE_PROTECTED", "内置角色不可删除");
        }
        if (store.countUsersWithRole(id) > 0) {
            throw ApiException.conflict("ROLE_IN_USE", "角色仍被用户引用，不能删除");
        }
        LocalDateTime now = now();
        store.replaceRolePermissions(id, List.of(), now);
        store.replaceRoleGrants(id, List.of(), now);
        int n = store.deleteRole(id);
        if (n == 0) {
            throw ApiException.conflict("BUILTIN_ROLE_PROTECTED", "内置角色不可删除");
        }
        audit.success("role.delete", "ROLE", id, detail("code", role.code(), "name", role.name()));
    }

    /** GET /api/permissions 的 items。 */
    public List<PermissionItem> permissionItems() {
        List<PermissionItem> out = new ArrayList<>();
        for (PermissionCatalog.Item item : PermissionCatalog.items()) {
            out.add(new PermissionItem(item.code(), item.label(), item.group()));
        }
        return out;
    }

    private RoleView roleView(RoleRow role) {
        List<String> perms;
        if (PermissionCatalog.ROLE_ADMIN.equals(role.code())) {
            perms = new ArrayList<>(PermissionCatalog.allCodes()); // 隐式全权
        } else {
            perms = PermissionCatalog.sorted(new ArrayList<>(store.rolePermissions(role.id())));
        }
        List<GrantDto> grants = new ArrayList<>();
        for (GrantRow g : store.roleGrants(role.id())) {
            grants.add(new GrantDto(g.resourceType(), g.resourceId()));
        }
        return new RoleView(role.id(), role.code(), role.name(), role.description(), role.builtin(), perms,
            grants, store.countUsersWithRole(role.id()), times.iso(role.createdAt()), times.iso(role.updatedAt()));
    }

    private static String validateRoleCode(String raw, boolean required) {
        if (raw == null || raw.isBlank()) {
            if (required) {
                throw ApiException.badRequest("INVALID_ROLE_CODE", "角色 code 不能为空");
            }
            return null;
        }
        String code = raw.trim().toUpperCase(Locale.ROOT);
        if (!ROLE_CODE.matcher(code).matches()) {
            throw ApiException.badRequest("INVALID_ROLE_CODE", "角色 code 需为 2–64 位大写字母/数字/下划线，且以字母开头");
        }
        return code;
    }

    private static String normalizeRoleName(String raw, boolean required) {
        if (raw == null || raw.isBlank()) {
            if (required) {
                throw ApiException.badRequest("INVALID_ROLE_NAME", "角色名称不能为空");
            }
            return null;
        }
        String name = raw.trim();
        if (name.length() > 128) {
            throw ApiException.badRequest("INVALID_ROLE_NAME", "角色名称不能超过 128 字符");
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

    /**
     * 校验权限点列表；null 原样返回 null（PUT 表示“保持”），非 null 返回去重且按目录顺序排列的列表。
     * 任何不在 PermissionCatalog 的权限点都拒绝（400 INVALID_PERMISSION）。
     */
    private static List<String> validatePermissions(List<String> raw) {
        if (raw == null) {
            return null;
        }
        if (raw.size() > PermissionCatalog.allCodes().size() * 2) {
            throw ApiException.badRequest("INVALID_PERMISSION", "permissions 数量异常");
        }
        LinkedHashSet<String> set = new LinkedHashSet<>();
        for (String p : raw) {
            if (p == null) {
                throw ApiException.badRequest("INVALID_PERMISSION", "permissions 不能包含 null");
            }
            String code = p.trim();
            if (!PermissionCatalog.exists(code)) {
                throw ApiException.badRequest("INVALID_PERMISSION", "未知权限点：" + code);
            }
            set.add(code);
        }
        return PermissionCatalog.sorted(new ArrayList<>(set));
    }

    /**
     * 校验资源授权列表；null 原样返回 null（PUT 表示“保持”）；对象必须真实存在。
     * 只接受 HOST/DB/RESOURCE_GROUP（W1 模型）。返回去重后的 GrantRow 列表。
     */
    private List<GrantRow> validateGrants(List<GrantDto> raw) {
        if (raw == null) {
            return null;
        }
        if (raw.size() > 500) {
            throw ApiException.badRequest("INVALID_GRANT", "grants 数量过多");
        }
        LinkedHashSet<GrantRow> set = new LinkedHashSet<>();
        for (GrantDto g : raw) {
            if (g == null || g.resourceType() == null || g.resourceType().isBlank() || g.resourceId() == null) {
                throw ApiException.badRequest("INVALID_GRANT", "授权项需包含 resourceType 和 resourceId");
            }
            String type = g.resourceType().trim().toUpperCase(Locale.ROOT);
            long rid = g.resourceId();
            if (!GRANT_TYPES.contains(type)) {
                throw ApiException.badRequest("INVALID_GRANT", "不支持的授权资源类型：" + type + "（W1 支持 HOST/DB/RESOURCE_GROUP）");
            }
            if (rid <= 0) {
                throw ApiException.badRequest("INVALID_GRANT", "resourceId 必须为正整数");
            }
            boolean exists;
            if ("HOST".equals(type)) {
                exists = store.hostExists(rid);
            } else if ("DB".equals(type)) {
                exists = store.dbExists(rid);
            } else if ("PROCESS".equals(type)) {
                exists = store.processExists(rid);
            } else {
                exists = store.resourceGroupExists(rid);
            }
            if (!exists) {
                throw ApiException.badRequest("INVALID_GRANT", "授权对象不存在：" + type + "/" + rid);
            }
            set.add(new GrantRow(type, rid));
        }
        List<GrantRow> out = new ArrayList<>(set);
        out.sort((a, b) -> a.resourceType().compareTo(b.resourceType()) != 0
            ? a.resourceType().compareTo(b.resourceType()) : Long.compare(a.resourceId(), b.resourceId()));
        return out;
    }

    private static List<Map<String, Object>> grantsForAudit(Collection<GrantRow> grants) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (GrantRow g : grants) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("resourceType", g.resourceType());
            m.put("resourceId", g.resourceId());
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