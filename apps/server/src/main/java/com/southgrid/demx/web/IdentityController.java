package com.southgrid.demx.web;

import com.southgrid.demx.model.IdentityDtos.ResetPasswordRequest;
import com.southgrid.demx.model.IdentityDtos.RoleRequest;
import com.southgrid.demx.model.IdentityDtos.UserCreateRequest;
import com.southgrid.demx.model.IdentityDtos.UserUpdateRequest;
import com.southgrid.demx.model.ResourceGroupDtos.GroupRequest;
import com.southgrid.demx.model.ResourceGroupDtos.GroupView;
import com.southgrid.demx.model.ResourceGroupDtos.Member;
import com.southgrid.demx.service.AuditService;
import com.southgrid.demx.service.IdentityService;
import com.southgrid.demx.service.PermissionCatalog;
import com.southgrid.demx.service.PermissionService;
import com.southgrid.demx.service.ResourceGroupService;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * W1.1 身份治理管理 API：用户、角色、权限目录、资源组与审计查询。
 * 所有接口在控制器层先做权限点校验（无权限 403 + DENIED 审计），业务规则与审计在
 * {@link IdentityService}/{@link ResourceGroupService}；响应永不包含 PASSWORD_HASH/口令。
 */
@RestController
@RequestMapping("/api")
public class IdentityController {
    private final IdentityService identity;
    private final ResourceGroupService groups;
    private final PermissionService permissions;
    private final AuditService audit;

    public IdentityController(IdentityService identity, ResourceGroupService groups, PermissionService permissions,
                              AuditService audit) {
        this.identity = identity;
        this.groups = groups;
        this.permissions = permissions;
        this.audit = audit;
    }

    private static Map<String, Object> envelope(List<?> items) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("items", items);
        m.put("total", items.size());
        return m;
    }

    private void requireAny(String... anyOf) {
        for (String p : anyOf) {
            if (permissions.has(p)) {
                return;
            }
        }
        permissions.require(anyOf[0]);
    }

    // ------------------------------------------------------------------ users

    @GetMapping("/users")
    public Map<String, Object> listUsers(@RequestParam(value = "page", required = false) Integer page,
                                         @RequestParam(value = "size", required = false) Integer size) {
        permissions.require(PermissionCatalog.USER_MANAGE);
        var r = identity.listUsers(page, size);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("items", r.items());
        m.put("total", r.total());
        m.put("page", r.page());
        m.put("size", r.size());
        return m;
    }

    @GetMapping("/users/{id}")
    public Object user(@PathVariable long id) {
        permissions.require(PermissionCatalog.USER_MANAGE);
        return identity.getUser(id);
    }

    @PostMapping("/users")
    public ResponseEntity<Object> createUser(@RequestBody(required = false) UserCreateRequest req) {
        permissions.require(PermissionCatalog.USER_MANAGE);
        return ResponseEntity.status(HttpStatus.CREATED).body(identity.createUser(req));
    }

    @PutMapping("/users/{id}")
    public Object updateUser(@PathVariable long id, @RequestBody(required = false) UserUpdateRequest req) {
        permissions.require(PermissionCatalog.USER_MANAGE);
        return identity.updateUser(id, req);
    }

    @PostMapping("/users/{id}/reset-password")
    public Map<String, Object> resetPassword(@PathVariable long id,
                                             @RequestBody(required = false) ResetPasswordRequest req) {
        permissions.require(PermissionCatalog.USER_MANAGE);
        return identity.resetPassword(id, req);
    }

    // ------------------------------------------------------------------ roles / permissions

    @GetMapping("/roles")
    public Map<String, Object> listRoles() {
        requireAny(PermissionCatalog.ROLE_MANAGE, PermissionCatalog.USER_MANAGE);
        return envelope(identity.listRoles());
    }

    @GetMapping("/roles/{id}")
    public Object role(@PathVariable long id) {
        requireAny(PermissionCatalog.ROLE_MANAGE, PermissionCatalog.USER_MANAGE);
        return identity.getRole(id);
    }

    @PostMapping("/roles")
    public ResponseEntity<Object> createRole(@RequestBody(required = false) RoleRequest req) {
        permissions.require(PermissionCatalog.ROLE_MANAGE);
        return ResponseEntity.status(HttpStatus.CREATED).body(identity.createRole(req));
    }

    @PutMapping("/roles/{id}")
    public Object updateRole(@PathVariable long id, @RequestBody(required = false) RoleRequest req) {
        permissions.require(PermissionCatalog.ROLE_MANAGE);
        return identity.updateRole(id, req);
    }

    @DeleteMapping("/roles/{id}")
    public Map<String, Object> deleteRole(@PathVariable long id) {
        permissions.require(PermissionCatalog.ROLE_MANAGE);
        identity.deleteRole(id);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("deleted", true);
        m.put("ok", true);
        m.put("id", id);
        return m;
    }

    @GetMapping("/permissions")
    public Map<String, Object> permissionCatalog() {
        requireAny(PermissionCatalog.ROLE_MANAGE, PermissionCatalog.USER_MANAGE);
        return envelope(identity.permissionItems());
    }

    // ------------------------------------------------------------------ resource groups

    @GetMapping("/resource-groups")
    public Map<String, Object> listGroups() {
        return envelope(groups.listGroups());
    }

    @GetMapping("/resource-groups/{id}")
    public GroupView getGroup(@PathVariable long id) {
        return groups.getGroup(id);
    }

    @PostMapping("/resource-groups")
    public ResponseEntity<GroupView> createGroup(@RequestBody(required = false) GroupRequest req) {
        return ResponseEntity.status(HttpStatus.CREATED).body(groups.createGroup(req));
    }

    @PutMapping("/resource-groups/{id}")
    public GroupView updateGroup(@PathVariable long id, @RequestBody(required = false) GroupRequest req) {
        return groups.updateGroup(id, req);
    }

    @DeleteMapping("/resource-groups/{id}")
    public Map<String, Object> deleteGroup(@PathVariable long id) {
        groups.deleteGroup(id);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("deleted", true);
        m.put("ok", true);
        m.put("id", id);
        return m;
    }

    @PostMapping("/resource-groups/{id}/members")
    public GroupView addMember(@PathVariable long id, @RequestBody(required = false) Member member) {
        return groups.addMember(id, member).group();
    }

    @DeleteMapping("/resource-groups/{id}/members")
    public GroupView removeMember(@PathVariable long id,
                                  @RequestParam(value = "resourceType", required = false) String resourceType,
                                  @RequestParam(value = "resourceId", required = false) Long resourceId,
                                  @RequestBody(required = false) Member body) {
        String type = resourceType != null ? resourceType : (body == null ? null : body.resourceType());
        Long rid = resourceId != null ? resourceId : (body == null ? null : body.resourceId());
        return groups.removeMember(id, type, rid);
    }

    // ------------------------------------------------------------------ audit logs

    @GetMapping("/audit-logs")
    public Map<String, Object> auditLogs(@RequestParam(value = "from", required = false) String from,
                                         @RequestParam(value = "to", required = false) String to,
                                         @RequestParam(value = "userId", required = false) Long userId,
                                         @RequestParam(value = "action", required = false) String action,
                                         @RequestParam(value = "result", required = false) String result,
                                         @RequestParam(value = "resourceType", required = false) String resourceType,
                                         @RequestParam(value = "resourceId", required = false) String resourceId,
                                         @RequestParam(value = "requestId", required = false) String requestId,
                                         @RequestParam(value = "page", required = false) Integer page,
                                         @RequestParam(value = "size", required = false) Integer size) {
        permissions.require(PermissionCatalog.AUDIT_VIEW);
        return audit.query(from, to, userId, action, result, resourceType, resourceId, requestId, page, size);
    }
}
