package com.southgrid.demx.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.southgrid.demx.common.ApiException;
import com.southgrid.demx.common.TimeService;
import com.southgrid.demx.config.DemxProperties;
import com.southgrid.demx.store.AgentStore;
import com.southgrid.demx.store.OpsStore;
import com.southgrid.demx.store.ProbeStore;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;

/** R2.3：批次启动复查、探针超时/完成竞态、心跳过期主机不被报告翻回 ONLINE。 */
class R2CommandBatchLifecycleTest {
    private final TimeService times = new TimeService(new DemxProperties());

    @Test
    void scriptBatchRunIsRejectedIfSwitchTurnedOffAfterTaskCreation() {
        OpsStore ops = mock(OpsStore.class);
        SystemConfigProxy sys = mock(SystemConfigProxy.class);
        when(sys.getInt("agent_script_enabled", 0)).thenReturn(0);
        Map<String, Object> task = new LinkedHashMap<>();
        task.put("id", 1L);
        task.put("name", "t");
        task.put("taskType", "SCRIPT");
        task.put("content", "echo hi");
        task.put("enabled", true);
        when(ops.findTask(1L)).thenReturn(task);
        BatchService batch = new BatchService(ops, mock(AgentStore.class), mock(com.southgrid.demx.store.ConfigStore.class),
            mock(DirectQueryExecutor.class), mock(AgentCommandService.class), mock(SshExecutor.class),
            mock(PermissionService.class), mock(AuditService.class), sys, times);
        try {
            ApiException e = assertThrows(ApiException.class, () -> batch.startRun(1L, null));
            assertEquals("SCRIPT_DISABLED", e.code());
        } finally {
            batch.shutdown();
        }
    }

    @Test
    void probeTimeoutSetsFinishedAtAndMessageAndLateResultCannotOverwriteIt() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        ProbeStore store = new ProbeStore(jdbc);
        LocalDateTime now = LocalDateTime.of(2026, 12, 22, 12, 0);
        store.markTimedOut("probe-1", now, "timeout message");
        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(jdbc).update(sql.capture(), eq(java.sql.Timestamp.valueOf(now)), eq("timeout message"),
            eq("probe-1"));
        assertTrue(sql.getValue().contains("FINISHED_AT=?"), "TIMEOUT 必须补 FINISHED_AT");
        assertTrue(sql.getValue().contains("RESULT_MESSAGE=?"), "TIMEOUT 必须补 RESULT_MESSAGE");
        store.complete("probe-1", "SUCCESS", true, "late", 5L, now.plusSeconds(1));
        ArgumentCaptor<String> completeSql = ArgumentCaptor.forClass(String.class);
        verify(jdbc).update(completeSql.capture(), eq("SUCCESS"), eq(1), eq("late"), eq(5L),
            eq(java.sql.Timestamp.valueOf(now.plusSeconds(1))), eq("probe-1"));
        assertTrue(completeSql.getValue().contains("FINISHED_AT IS NULL"), "迟到完成不得覆写已终结探针");
        assertTrue(completeSql.getValue().contains("STATUS <> 'TIMEOUT'"), "迟到完成不得覆写 TIMEOUT");
    }

    @Test
    void updateHostReportOnlyFlipsOnlineWhenHeartbeatIsFresh() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        AgentStore store = new AgentStore(jdbc);
        when(jdbc.queryForObject(anyString(), eq(String.class))).thenReturn("180");
        LocalDateTime now = LocalDateTime.of(2026, 12, 22, 12, 0);
        store.updateHostReport("agent-1", now);
        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(jdbc).update(sql.capture(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
            org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
            org.mockito.ArgumentMatchers.any());
        String s = sql.getValue();
        assertTrue(s.contains("LAST_HEARTBEAT_AT IS NOT NULL"), "必须按心跳是否新鲜决定是否 ONLINE");
        assertTrue(s.contains("DATEDIFF(SS, LAST_HEARTBEAT_AT"), "必须比较心跳与失联阈值");
        assertTrue(s.contains("STATUS=CASE"), "心跳过期时状态保持不变，不得翻回 ONLINE");
    }
}
