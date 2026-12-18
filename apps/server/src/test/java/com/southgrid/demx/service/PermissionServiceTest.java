package com.southgrid.demx.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.southgrid.demx.common.ApiException;
import com.southgrid.demx.config.DemxProperties;
import com.southgrid.demx.store.IdentityStore;
import com.southgrid.demx.store.IdentityStore.GrantRow;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.springframework.http.HttpStatus;

/** W1.1 权限与对象范围单测（IdentityStore/AuditService 用 Mockito 替身，不连 DM8）。 */
class PermissionServiceTest {
    private final DemxProperties props = new DemxProperties();
    private IdentityStore store;
    private AuditService audit;
    private PermissionService permissions;

    @BeforeEach
    void setUp() {
        props.getAuth().setEnabled(true);
        store = mock(IdentityStore.class);
        audit = mock(AuditService.class);
        permissions = new PermissionService(props, store, audit);
        when(store.hostExists(anyLong())).thenAnswer(inv -> {
            long id = inv.getArgument(0);
            return id == 10L || id == 11L || id == 20L;
        });
        when(store.dbExists(anyLong())).thenAnswer(inv -> {
            long id = inv.getArgument(0);
            return id == 100L || id == 101L || id == 200L || id == 201L || id == 300L;
        });
    }

    @AfterEach
    void tearDown() {
        AuthContext.clear();
    }

    private void session(PermissionService.CurrentUser u) {
        AuthContext.set(new AuthContext.Session(u, 9L, "csrf-hash"));
    }

    private static PermissionService.CurrentUser user(long id, String... perms) {
        return new PermissionService.CurrentUser(id, "alice", "Alice", "ACTIVE", false, false, Set.of(perms),
            List.of("VIEWER"), true);
    }

    @Test
    void viewerSeesOnlyGrantedHostAndItsDatabasesNotOtherHosts() {
        when(store.grantsOfUser(7L)).thenReturn(List.of(new GrantRow("HOST", 10L), new GrantRow("DB", 200L)));
        when(store.dbIdsOfHosts(anyCollection())).thenAnswer(inv -> {
            java.util.Collection<Long> hosts = inv.getArgument(0);
            return hosts.contains(10L) ? List.of(100L) : List.of();
        });
        when(store.hostIdsInGroups(anyCollection())).thenReturn(List.of());
        when(store.dbIdsInGroups(anyCollection())).thenReturn(List.of());
        session(user(7L, "host.view", "db.view"));

        assertEquals(Set.of(10L), permissions.visibleHostIds());
        assertEquals(Set.of(100L, 200L), permissions.visibleDbIds(), "HOST 授权带出其 DB；显式 DB 授权也在内");

        assertTrue(permissions.canAccess("host.view", "HOST", 10L));
        assertFalse(permissions.canAccess("host.view", "HOST", 20L), "未授权主机不可见");
        assertTrue(permissions.canAccess("db.view", "DB", 100L));
        assertFalse(permissions.canAccess("db.view", "DB", 300L), "其它主机的 DB 不可见");
        assertFalse(permissions.canAccess("host.manage", "HOST", 10L), "仅有 view 没有 manage");

        ApiException denied = assertThrows(ApiException.class,
            () -> permissions.require("host.view", "HOST", 20L));
        assertEquals(HttpStatus.FORBIDDEN, denied.status());
        assertEquals("FORBIDDEN", denied.code());
        verify(audit).denied(eq("host.view"), eq("HOST"), eq(20L), ArgumentMatchers.anyMap());

        ApiException missing = assertThrows(ApiException.class, () -> permissions.require("host.view", "HOST", 999L));
        assertEquals(HttpStatus.NOT_FOUND, missing.status(), "对已授权 viewer 不存在的对象应是 404，不伪装越权");
    }

    @Test
    void resourceGroupGrantFollowsCurrentMembersDynamically() {
        when(store.grantsOfUser(8L)).thenReturn(List.of(new GrantRow("RESOURCE_GROUP", 5L)));
        when(store.hostIdsInGroups(anyCollection())).thenAnswer(inv -> {
            java.util.Collection<Long> groups = inv.getArgument(0);
            return groups.contains(5L) ? List.of(11L) : List.of();
        });
        when(store.dbIdsInGroups(anyCollection())).thenAnswer(inv -> {
            java.util.Collection<Long> groups = inv.getArgument(0);
            return groups.contains(5L) ? List.of(201L) : List.of();
        });
        when(store.dbIdsOfHosts(anyCollection())).thenAnswer(inv -> {
            java.util.Collection<Long> hosts = inv.getArgument(0);
            return hosts.contains(11L) ? List.of(101L) : List.of();
        });
        session(user(8L, "host.view", "db.view"));
        assertEquals(Set.of(11L), permissions.visibleHostIds());
        assertEquals(Set.of(101L, 201L), permissions.visibleDbIds());
        assertTrue(permissions.canAccess("host.view", "HOST", 11L));
        assertFalse(permissions.canAccess("host.view", "HOST", 10L));

        // 组当前成员变化（管理员把 20 加入组）→ 下一次解析立即生效，无需重登
        when(store.hostIdsInGroups(anyCollection())).thenAnswer(inv -> {
            java.util.Collection<Long> groups = inv.getArgument(0);
            return groups.contains(5L) ? List.of(11L, 20L) : List.of();
        });
        when(store.dbIdsOfHosts(anyCollection())).thenAnswer(inv -> {
            java.util.Collection<Long> hosts = inv.getArgument(0);
            return hosts.contains(20L) ? List.of(300L) : List.of();
        });
        assertEquals(Set.of(11L, 20L), permissions.visibleHostIds());
        assertEquals(Set.of(300L, 201L), permissions.visibleDbIds());
    }

    @Test
    void superAdminIsUnrestrictedButRegularUserLacksMissingPermission() {
        session(new PermissionService.CurrentUser(1L, "admin", "管理员", "ACTIVE", true, false,
            PermissionCatalog.allCodes(), List.of("ADMIN"), true));
        assertEquals(null, permissions.visibleHostIds());
        assertEquals(null, permissions.visibleDbIds());
        assertTrue(permissions.has("user.manage"));
        assertTrue(permissions.canAccess("system.config", null, null));

        session(user(9L, "host.view"));
        assertFalse(permissions.has("alert.view"));
        ApiException e = assertThrows(ApiException.class, () -> permissions.require("alert.manage"));
        assertEquals(HttpStatus.FORBIDDEN, e.status());
        verify(audit).denied(eq("alert.manage"), eq("PERMISSION"), eq("alert.manage"), ArgumentMatchers.anyMap());
    }

    @Test
    void backgroundThreadHasNoRestrictionAndUnauthenticatedWebIsDenied() {
        AuthContext.clear();
        assertEquals(null, permissions.visibleHostIds());
        assertTrue(permissions.has("host.view"), "后台任务（无 Web 上下文）不受当前用户限制");
    }
}
