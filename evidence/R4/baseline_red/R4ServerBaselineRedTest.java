package com.southgrid.demx.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.southgrid.demx.common.ApiException;
import com.southgrid.demx.common.TimeService;
import com.southgrid.demx.config.DemxProperties;
import com.southgrid.demx.model.Models.AgentNode;
import com.southgrid.demx.store.AgentStore;
import com.southgrid.demx.store.OpsStore;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * R4.1 服务端基线红测（只对基线 4acd200 编译：使用旧构造器签名）。修复后同语义断言由
 * R4UpgradePackageGuardTest 覆盖。基线预期全部失败。
 */
class R4ServerBaselineRedTest {

    @Test
    void packageDeleteMustRejectWhileReferencedByActiveUpgrade() {
        OpsStore ops = mock(OpsStore.class);
        Map<String, Object> pkg = new LinkedHashMap<>();
        pkg.put("id", 7L);
        pkg.put("name", "pkg");
        pkg.put("version", "1.0.1");
        pkg.put("storagePath", "packages/7.bin");
        when(ops.findPackage(7L)).thenReturn(pkg);
        DemxProperties props = new DemxProperties();
        ResourcePackageService svc = new ResourcePackageService(ops, mock(PermissionService.class),
            mock(AuditService.class), new TimeService(props), props);
        ApiException e = assertThrows(ApiException.class, () -> svc.delete(7L));
        assertEquals("PACKAGE_IN_USE", e.code());
    }

    static class RowJdbc extends JdbcTemplate {
        @Override
        public <T> List<T> query(String sql, RowMapper<T> rm, Object... args) {
            @SuppressWarnings("unchecked")
            List<T> out = new ArrayList<>();
            if (sql.contains("WHERE ID=?")) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("id", 100L);
                m.put("upgradeId", "uid-100");
                m.put("agentId", "agent-up");
                m.put("status", "PENDING");
                m.put("targetVersion", "1.0.1");
                m.put("fromVersion", "1.0.0");
                m.put("createdBy", 1L);
                m.put("createdAt", LocalDateTime.now());
                m.put("expiresAt", LocalDateTime.now().plusMinutes(5));
                out.add((T) m);
            }
            return out;
        }

        @Override
        public int update(String sql, Object... args) {
            return 1;
        }
    }

    @Test
    void createUpgradeMustRunInTransaction() {
        RowJdbc jdbc = new RowJdbc();
        AgentStore agents = mock(AgentStore.class);
        when(agents.findAgentByHostId(anyLong())).thenReturn(new AgentNode(1L, "agent-up", "h", "e", "m",
            "host", "Linux", "10", "x86_64", "127.0.0.1", 4, 2048L, 4096L, "1.0.0", "upgrade.v1,os.linux",
            "ONLINE", LocalDateTime.now(), LocalDateTime.now(), LocalDateTime.now(), LocalDateTime.now()));
        OpsStore ops = mock(OpsStore.class);
        when(ops.nextId()).thenReturn(100L);
        Map<String, Object> pkg = new LinkedHashMap<>();
        pkg.put("id", 7L);
        pkg.put("version", "1.0.1");
        pkg.put("platform", "LINUX");
        pkg.put("filename", "demx-agent-1.0.1.tar.gz");
        pkg.put("sha256", "a".repeat(64));
        when(ops.findPackage(7L)).thenReturn(pkg);
        PermissionService permissions = mock(PermissionService.class);
        when(permissions.currentUserId()).thenReturn(1L);
        PlatformTransactionManager txm = mock(PlatformTransactionManager.class);
        DemxProperties props = new DemxProperties();
        AgentUpgradeService svc = new AgentUpgradeService(jdbc, agents, ops, permissions, mock(AuditService.class),
            new TimeService(props), props);
        svc.create(1L, Map.of("packageId", 7L));
        verify(txm, atLeastOnce()).getTransaction(any());
    }
}
