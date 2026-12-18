package com.southgrid.demx.model;

import java.util.List;

/**
 * W1.1/W1.2 身份治理 API 的请求/响应 DTO（独立文件，不修改 Models.java）。
 *
 * <p>字段名固定为 camelCase；时间字段为带平台时区偏移的 ISO-8601 字符串（null 表示无）。
 * 用户对象永不包含 PASSWORD_HASH / PASSWORD / 令牌。</p>
 */
public final class IdentityDtos {
    private IdentityDtos() {
    }

    public record LoginRequest(String username, String password) {
    }

    public record ChangePasswordRequest(String currentPassword, String newPassword) {
    }

    /**
     * 新建用户。roleIds 可为空数组；新用户 MUST_CHANGE_PASSWORD=1、初始状态 ACTIVE。
     * password 必须满足密码策略（10–128，四类中至少三类）。
     */
    public record UserCreateRequest(String username, String displayName, String password, List<Long> roleIds) {
    }

    /**
     * 更新用户。三个字段均可省略（省略=保持当前值）；status 允许 ACTIVE / DISABLED
     * （当前已是 LOCKED 时回传 LOCKED 表示保持锁定）。
     */
    public record UserUpdateRequest(String displayName, List<Long> roleIds, String status) {
    }

    public record ResetPasswordRequest(String newPassword) {
    }

    /** 用户对象里角色引用（GET /api/users 的 roles 为对象数组，含 id/code/name）。 */
    public record RoleRef(long id, String code, String name) {
    }

    /** 权限点目录项（GET /api/permissions 的 items 元素）。 */
    public record PermissionItem(String code, String label, String group) {
    }

    /** 资源授权/资源组成员：{resourceType, resourceId}。 */
    public record GrantDto(String resourceType, Long resourceId) {
    }

    /**
     * 角色新建/更新请求。PUT 时 code/name/description/permissions/grants 均可省略（省略=保持）；
     * POST 时 code、name 必填，permissions/grants 省略视为空；PUT 显式空数组表示清空。
     */
    public record RoleRequest(String code, String name, String description, List<String> permissions,
                              List<GrantDto> grants) {
    }

    /**
     * 用户视图：roleIds 供表单编辑；roles 为角色对象数组（id/code/name）；不含任何口令材料。
     * lockedUntil/lastLoginAt/createdAt/updatedAt 为带偏移 ISO-8601 或 null。
     */
    public record UserView(long id, String username, String displayName, String status, boolean mustChangePassword,
                           int failedLoginCount, String lockedUntil, String lastLoginAt, String createdAt,
                           String updatedAt, List<Long> roleIds, List<RoleRef> roles) {
    }

    /** 角色视图：permissions 为权限点 code 列表；grants 为 [{resourceType,resourceId}]。 */
    public record RoleView(long id, String code, String name, String description, boolean builtin,
                           List<String> permissions, List<GrantDto> grants, long userCount,
                           String createdAt, String updatedAt) {
    }

    /** 统一分页响应（page 1-based）。 */
    public record PageResult<T>(List<T> items, long total, int page, int size) {
    }
}
