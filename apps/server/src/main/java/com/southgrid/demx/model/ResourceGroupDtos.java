package com.southgrid.demx.model;

import java.util.List;
import java.util.Map;

/**
 * W1.1 资源组 API 的请求/响应 DTO。
 *
 * <p>资源组成员只允许 HOST / DB；组授权（ROLE_RESOURCE_GRANT 的 RESOURCE_GROUP 类型）按当前成员动态生效。
 * 响应中的 hostIds/dbIds 是组内 HOST/DB 成员的便捷数组（与 members 中对应类型一致，不展开主机下的 DB）。</p>
 */
public final class ResourceGroupDtos {
    private ResourceGroupDtos() {
    }

    public record GroupRequest(String name, String description, List<Member> members) {
    }

    public record Member(String resourceType, Long resourceId) {
    }

    /** 资源组视图：members 原始成员；hostIds/dbIds 是 HOST/DB 成员的 ID 数组（去重、排序）。 */
    public record GroupView(long id, String name, String description, List<Member> members, List<Long> hostIds,
                            List<Long> dbIds, String createdAt, String updatedAt) {
    }

    /** 主机所属资源组引用（groupRefsOfHost 返回 [{id,name}]）。 */
    public record GroupRef(long id, String name) {
        public Map<String, Object> toMap() {
            return Map.of("id", id, "name", name);
        }
    }
}
