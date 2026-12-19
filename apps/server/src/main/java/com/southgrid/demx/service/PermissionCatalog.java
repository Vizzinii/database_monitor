package com.southgrid.demx.service;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * W1.1 权限点目录（代码内冻结）。
 *
 * <p>权限点字符串是前后端、角色配置与审计的公共契约；{@code PermissionService.has/require}
 * 只认本目录中的值。新增权限点必须同步更新本类、测试与 W1 实现契约。</p>
 */
public final class PermissionCatalog {
    /** 一个权限点的可读描述（GET /api/permissions 的 items 元素）。 */
    public record Item(String code, String label, String group) {
    }

    // 主机
    public static final String HOST_VIEW = "host.view";
    public static final String HOST_MANAGE = "host.manage";
    // 数据库实例
    public static final String DB_VIEW = "db.view";
    public static final String DB_MANAGE = "db.manage";
    // 告警
    public static final String ALERT_VIEW = "alert.view";
    public static final String ALERT_MANAGE = "alert.manage";
    // 远程命令
    public static final String COMMAND_VIEW = "command.view";
    public static final String COMMAND_EXECUTE = "command.execute";
    // 审计/系统
    public static final String AUDIT_VIEW = "audit.view";
    public static final String SYSTEM_CONFIG = "system.config";
    // 身份治理
    public static final String USER_MANAGE = "user.manage";
    public static final String ROLE_MANAGE = "role.manage";
    public static final String GROUP_MANAGE = "group.manage";
    // 导出（W1 仅登记/授权，W3 使用）
    public static final String EXPORT = "export";
    // W3 日常运维（巡检 / 自定义监控 / 批量执行 / 资源包）
    public static final String INSPECT_VIEW = "inspect.view";
    public static final String INSPECT_MANAGE = "inspect.manage";
    public static final String CUSTOM_VIEW = "custom.view";
    public static final String CUSTOM_MANAGE = "custom.manage";
    public static final String BATCH_VIEW = "batch.view";
    public static final String BATCH_MANAGE = "batch.manage";
    public static final String PACKAGE_VIEW = "package.view";
    public static final String PACKAGE_MANAGE = "package.manage";

    public static final String ROLE_ADMIN = "ADMIN";
    public static final String ROLE_OPERATOR = "OPERATOR";
    public static final String ROLE_VIEWER = "VIEWER";

    /** 内置角色代码（按展示顺序）。ADMIN 为超级管理员。 */
    public static final List<String> BUILTIN_ROLES = List.of(ROLE_ADMIN, ROLE_OPERATOR, ROLE_VIEWER);

    private static final List<Item> ITEMS = List.of(
        new Item(HOST_VIEW, "查看主机", "主机"),
        new Item(HOST_MANAGE, "管理主机（修改、删除、分组）", "主机"),
        new Item(DB_VIEW, "查看数据库实例", "数据库"),
        new Item(DB_MANAGE, "管理数据库实例（新增、修改、删除、直连测试、采集频率）", "数据库"),
        new Item(ALERT_VIEW, "查看告警规则与事件", "告警"),
        new Item(ALERT_MANAGE, "管理告警规则与事件", "告警"),
        new Item(COMMAND_VIEW, "查看远程命令", "命令"),
        new Item(COMMAND_EXECUTE, "创建、取消远程命令", "命令"),
        new Item(AUDIT_VIEW, "查询审计日志", "审计"),
        new Item(SYSTEM_CONFIG, "查看与修改系统配置", "系统"),
        new Item(USER_MANAGE, "用户管理", "身份与权限"),
        new Item(ROLE_MANAGE, "角色与授权管理", "身份与权限"),
        new Item(GROUP_MANAGE, "资源组管理（W1 仅超级管理员可执行管理操作）", "身份与权限"),
        new Item(EXPORT, "导出", "数据"),
        new Item(INSPECT_VIEW, "查看联机巡检模板/计划/运行/报告", "日常运维"),
        new Item(INSPECT_MANAGE, "管理巡检模板、计划并执行巡检", "日常运维"),
        new Item(CUSTOM_VIEW, "查看自定义监控定义与结果", "日常运维"),
        new Item(CUSTOM_MANAGE, "管理自定义监控定义、启停与删除", "日常运维"),
        new Item(BATCH_VIEW, "查看批量任务、运行与明细", "日常运维"),
        new Item(BATCH_MANAGE, "管理批量任务、发起运行与取消", "日常运维"),
        new Item(PACKAGE_VIEW, "查看与下载资源包", "日常运维"),
        new Item(PACKAGE_MANAGE, "上传与删除资源包", "日常运维")
    );

    private static final Set<String> ALL_CODES;

    static {
        LinkedHashSet<String> codes = new LinkedHashSet<>();
        for (Item item : ITEMS) {
            codes.add(item.code());
        }
        ALL_CODES = Collections.unmodifiableSet(codes);
    }

    private PermissionCatalog() {
    }

    /** 权限目录（不可变，按展示顺序）。 */
    public static List<Item> items() {
        return ITEMS;
    }

    /** 全部合法权限点（不可变，保持目录顺序）。 */
    public static Set<String> allCodes() {
        return ALL_CODES;
    }

    public static boolean exists(String code) {
        return code != null && ALL_CODES.contains(code);
    }

    /** 内置角色的默认权限点；ADMIN 返回全部（隐式拥有）。自定义角色不在本方法范围。 */
    public static Set<String> builtinPermissions(String roleCode) {
        if (ROLE_ADMIN.equals(roleCode)) {
            return allCodes();
        }
        if (ROLE_OPERATOR.equals(roleCode)) {
            return new LinkedHashSet<>(List.of(
                HOST_VIEW, HOST_MANAGE, DB_VIEW, DB_MANAGE, ALERT_VIEW, ALERT_MANAGE,
                COMMAND_VIEW, COMMAND_EXECUTE, EXPORT, INSPECT_VIEW, INSPECT_MANAGE,
                CUSTOM_VIEW, CUSTOM_MANAGE, BATCH_VIEW, BATCH_MANAGE, PACKAGE_VIEW, PACKAGE_MANAGE));
        }
        if (ROLE_VIEWER.equals(roleCode)) {
            return new LinkedHashSet<>(List.of(HOST_VIEW, DB_VIEW, ALERT_VIEW, COMMAND_VIEW, EXPORT,
                INSPECT_VIEW, CUSTOM_VIEW, BATCH_VIEW, PACKAGE_VIEW));
        }
        return new LinkedHashSet<>();
    }

    /** 复制为可序列化的可变列表（保持目录顺序）。 */
    public static List<String> sorted(List<String> codes) {
        if (codes == null || codes.isEmpty()) {
            return new ArrayList<>();
        }
        List<String> out = new ArrayList<>();
        for (Item item : ITEMS) {
            if (codes.contains(item.code())) {
                out.add(item.code());
            }
        }
        return out;
    }
}
