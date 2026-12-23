package com.southgrid.demx.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.southgrid.demx.common.ApiException;
import com.southgrid.demx.common.TimeService;
import com.southgrid.demx.config.DemxProperties;
import com.southgrid.demx.model.Models.AgentNode;
import com.southgrid.demx.store.AgentStore;
import com.southgrid.demx.store.OpsStore;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

/**
 * R4.1 服务端引用保护：资源包被未归档 AGENT_UPGRADE 引用时删除 → 409 PACKAGE_IN_USE；
 * AgentUpgradeService.create 在同一事务内先 SELECT ... FOR UPDATE 锁 AGENT_NODE 再查活跃 + INSERT。
 */
class R4UpgradePackageGuardTest {

    // ------------------------------------------------------------ package delete refs

    private ResourcePackageService packageService(long activeRefs, List<String> deleted) {
        OpsStore ops = mock(OpsStore.class);
        @SuppressWarnings("unchecked")
        Map<String, Object> pkg = new LinkedHashMap<>();
        pkg.put("id", 7L);
        pkg.put("name", "pkg");
        pkg.put("version", "1.0.1");
        pkg.put("storagePath", "packages/7.bin");
        when(ops.findPackage(7L)).thenReturn(pkg);
        when(ops.deletePackage(7L)).thenAnswer(inv -> {
            deleted.add("deleted");
            return 1;
        });
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.queryForObject(anyString(), org.mockito.ArgumentMatchers.eq(Long.class), any()))
            .thenReturn(activeRefs);
        DemxProperties props = new DemxProperties();
        PermissionService permissions = mock(PermissionService.class);
        AuditService audit = mock(AuditService.class);
        return new ResourcePackageService(ops, permissions, audit, new TimeService(props), props, jdbc);
    }

    @Test
    void deleteIsRejectedWith409PackageInUseWhenActiveUpgradeReferences() {
        List<String> deleted = new ArrayList<>();
        ResourcePackageService svc = packageService(2L, deleted);
        ApiException e = assertThrows(ApiException.class, () -> svc.delete(7L));
        assertEquals("PACKAGE_IN_USE", e.code());
        assertEquals(409, e.status().value());
        assertTrue(deleted.isEmpty(), "未归档引用的资源包不得删除（表和物理文件都不动）");
    }

    @Test
    void deleteAllowedWhenNoActiveUpgradeReferences() {
        List<String> deleted = new ArrayList<>();
        ResourcePackageService svc = packageService(0L, deleted);
        Map<String, Object> out = svc.delete(7L);
        assertEquals(Boolean.TRUE, out.get("deleted"));
        assertEquals(1, deleted.size());
    }

    // ------------------------------------------------------------ upgrade create tx/lock

    /** 记录 SQL 顺序的 JdbcTemplate 替身：可返回 AGENT_UPGRADE 行给 find(id)，INSERT 参数被记下用于构造行。 */
    static class RecordingJdbc extends JdbcTemplate {
        final List<String> sqls = new ArrayList<>();
        final List<Object[]> argsList = new ArrayList<>();
        boolean activeExists;
        Map<String, Object> inserted;

        @Override
        public <T> List<T> query(String sql, RowMapper<T> rowMapper, Object... args) {
            sqls.add(sql);
            argsList.add(args);
            @SuppressWarnings("unchecked")
            List<T> out = (List<T>) new ArrayList<Map<String, Object>>();
            if (sql.contains("FOR UPDATE")) {
                return out;
            }
            if (sql.contains("STATUS IN ('PENDING','CLAIMED')")) {
                if (activeExists) {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("upgradeId", "already-active");
                    out.add((T) m);
                }
                return out;
            }
            if (sql.startsWith("SELECT " + "ID, UPGRADE_ID") || sql.contains("FROM AGENT_UPGRADE WHERE ID=?")) {
                if (inserted != null) {
                    out.add((T) inserted);
                }
            }
            return out;
        }

        @Override
        public void query(String sql, RowCallbackHandler rch, Object... args) {
            sqls.add(sql);
            argsList.add(args);
            if (activeExists) {
                // no rows
            }
        }

        @Override
        public int update(String sql, Object... args) {
            sqls.add(sql);
            argsList.add(args);
            if (sql.contains("INSERT INTO AGENT_UPGRADE")) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("id", args[0]);
                m.put("upgradeId", args[1]);
                m.put("agentId", args[2]);
                m.put("hostId", args[3]);
                m.put("packageId", args[4]);
                m.put("targetVersion", args[5]);
                m.put("fromVersion", args[6]);
                m.put("status", args[7]);
                m.put("createdBy", args[8]);
                m.put("createdAt", args[9]);
                m.put("startedAt", null);
                m.put("finishedAt", null);
                m.put("expiresAt", args[10]);
                m.put("resultMessage", null);
                m.put("resultJson", null);
                m.put("packageSha256", args[11]);
                inserted = m;
            }
            return 1;
        }
    }

    private AgentUpgradeService upgradeService(RecordingJdbc jdbc, AgentStore agents, OpsStore ops,
                                               PlatformTransactionManager txm, AuditService audit) {
        PermissionService permissions = mock(PermissionService.class);
        when(permissions.currentUserId()).thenReturn(1L);
        when(agents.findAgentByHostId(anyLong())).thenReturn(new AgentNode(1L, "agent-up", "hash", "enc", "mask",
            "host-a", "Linux", "10", "x86_64", "127.0.0.1", 4, 2048L, 4096L, "1.0.0",
            "upgrade.v1,os.linux", "ONLINE", LocalDateTime.now(), LocalDateTime.now(), LocalDateTime.now(),
            LocalDateTime.now()));
        when(txm.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        return new AgentUpgradeService(jdbc, agents, ops, permissions, audit, new TimeService(new DemxProperties()),
            new DemxProperties(), txm);
    }

    private OpsStore opsWithPackage() {
        OpsStore ops = mock(OpsStore.class);
        when(ops.nextId()).thenReturn(100L);
        Map<String, Object> pkg = new LinkedHashMap<>();
        pkg.put("id", 7L);
        pkg.put("version", "1.0.1");
        pkg.put("platform", "LINUX");
        pkg.put("filename", "demx-agent-1.0.1.tar.gz");
        pkg.put("sha256", "a".repeat(64));
        when(ops.findPackage(7L)).thenReturn(pkg);
        return ops;
    }

    @Test
    void createRunsInsideTransactionWithForUpdateBeforeActiveCheckAndInsert() {
        RecordingJdbc jdbc = new RecordingJdbc();
        AgentStore agents = mock(AgentStore.class);
        OpsStore ops = opsWithPackage();
        PlatformTransactionManager txm = mock(PlatformTransactionManager.class);
        AuditService audit = mock(AuditService.class);
        AgentUpgradeService svc = upgradeService(jdbc, agents, ops, txm, audit);

        Map<String, Object> out = svc.create(1L, Map.of("packageId", 7L));
        assertEquals("PENDING", out.get("status"));
        assertEquals("1.0.1", out.get("targetVersion"));

        verify(txm).getTransaction(any());
        verify(txm).commit(any());
        int lockIdx = -1;
        int activeIdx = -1;
        int insertIdx = -1;
        for (int i = 0; i < jdbc.sqls.size(); i++) {
            String s = jdbc.sqls.get(i);
            if (s.contains("AGENT_NODE") && s.contains("FOR UPDATE")) {
                lockIdx = i;
            } else if (s.contains("STATUS IN ('PENDING','CLAIMED')")) {
                activeIdx = i;
            } else if (s.contains("INSERT INTO AGENT_UPGRADE")) {
                insertIdx = i;
            }
        }
        assertTrue(lockIdx >= 0, "create must SELECT ... FOR UPDATE on AGENT_NODE: " + jdbc.sqls);
        assertTrue(activeIdx > lockIdx, "active-task query must happen AFTER taking the row lock: " + jdbc.sqls);
        assertTrue(insertIdx > activeIdx, "INSERT must be after the active check: " + jdbc.sqls);
    }

    @Test
    void createWithExistingActiveUpgradeThrowsConflictAndDoesNotInsert() {
        RecordingJdbc jdbc = new RecordingJdbc();
        jdbc.activeExists = true;
        AgentStore agents = mock(AgentStore.class);
        OpsStore ops = opsWithPackage();
        PlatformTransactionManager txm = mock(PlatformTransactionManager.class);
        AuditService audit = mock(AuditService.class);
        AgentUpgradeService svc = upgradeService(jdbc, agents, ops, txm, audit);
        ApiException e = assertThrows(ApiException.class, () -> svc.create(1L, Map.of("packageId", 7L)));
        assertEquals("UPGRADE_IN_PROGRESS", e.code());
        assertTrue(jdbc.sqls.stream().noneMatch(s -> s.contains("INSERT INTO AGENT_UPGRADE")),
            "conflict must not insert a duplicate PENDING");
        verify(txm).rollback(any());
        verify(audit, never()).success(anyString(), anyString(), any(), any());
    }
}
