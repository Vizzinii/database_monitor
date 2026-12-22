package com.southgrid.demx.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.southgrid.demx.common.TimeService;
import com.southgrid.demx.config.DemxProperties;
import com.southgrid.demx.store.AlertStore;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.mockito.stubbing.Answer;
import org.springframework.jdbc.core.JdbcTemplate;

/** R3.2：OverviewService 轻量批量聚合——字段结构不变、SQL 次数为常数（不随资源数放大）。 */
class R3OverviewBatchTest {
    private final TimeService times = new TimeService(new DemxProperties());

    private static Map<String, Object> row(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            m.put(String.valueOf(kv[i]), kv[i + 1]);
        }
        return m;
    }

    private static Map<String, Object> summary(int total) {
        Map<String, Object> s = new LinkedHashMap<>();
        s.put("activeTotal", total);
        s.put("bySeverity", new LinkedHashMap<>());
        s.put("hostActive", 0);
        s.put("dbActive", 0);
        s.put("processActive", 0);
        return s;
    }

    private JdbcTemplate jdbcWith(List<Map<String, Object>> hosts, List<Map<String, Object>> dbs,
                                  List<Map<String, Object>> procs, List<Map<String, Object>> lastAt,
                                  List<Map<String, Object>> exists) {
        Answer<Object> answer = inv -> {
            String method = inv.getMethod().getName();
            Object[] args = inv.getArguments();
            if (method.equals("queryForObject")) {
                String sql = String.valueOf(args[0]);
                if (sql.contains("process_invalid_time")) return "300";
                return null;
            }
            if (method.equals("queryForList")) {
                String sql = String.valueOf(args[0]).toUpperCase();
                if (sql.startsWith("SELECT ID, STATUS FROM HOST")) return hosts;
                if (sql.contains("FROM DB_INSTANCE")) return dbs;
                if (sql.startsWith("SELECT ID, HOST_ID FROM PROCESS")) return procs;
                if (sql.contains("MAX(COLLECTED_AT)")) return lastAt;
                if (sql.contains("PROCESS.EXISTS")) return exists;
                return List.of();
            }
            return org.mockito.Mockito.RETURNS_DEFAULTS.answer(inv);
        };
        return mock(JdbcTemplate.class, answer);
    }

    private OverviewService service(JdbcTemplate jdbc, PermissionService permissions, AlertEngine alerts,
                                    Map<String, Map<Long, Integer>> counts) {
        PlatformService platform = mock(PlatformService.class);
        ProcessService processes = mock(ProcessService.class);
        AlertStore alertStore = mock(AlertStore.class);
        when(alerts.canViewAlerts()).thenReturn(true);
        when(alerts.activeSummary()).thenReturn(summary(4));
        when(alerts.activeCountsByResource()).thenReturn(counts);
        when(permissions.has("host.view")).thenReturn(true);
        when(permissions.has("db.view")).thenReturn(true);
        when(permissions.has("alert.view")).thenReturn(true);
        // Mockito 对集合返回默认空集；这里模拟不受限（superAdmin）的 null 语义
        when(permissions.visibleHostIds()).thenReturn(null);
        when(permissions.visibleDbIds()).thenReturn(null);
        when(permissions.visibleProcessIds()).thenReturn(null);
        OverviewService svc = new OverviewService(platform, processes, alerts, alertStore, permissions, times);
        svc.setJdbcTemplate(jdbc);
        return svc;
    }

    private static long queryCalls(JdbcTemplate jdbc) {
        return org.mockito.Mockito.mockingDetails(jdbc).getInvocations().stream()
            .filter(i -> i.getMethod().getName().startsWith("query")).count();
    }

    @Test
    void overviewLightUsesConstantSqlCountAndKeepsSameResponseShape() {
        PermissionService permissions = mock(PermissionService.class);
        AlertEngine alerts = mock(AlertEngine.class);
        List<Map<String, Object>> hosts = new ArrayList<>();
        hosts.add(row("ID", 1L, "STATUS", "ONLINE"));
        hosts.add(row("ID", 2L, "STATUS", "ONLINE"));
        hosts.add(row("ID", 3L, "STATUS", "OFFLINE"));
        hosts.add(row("ID", 4L, "STATUS", "UNKNOWN"));
        List<Map<String, Object>> dbs = List.of(
            row("ID", 10L, "ENABLED", 1, "STATUS", "ONLINE"),
            row("ID", 11L, "ENABLED", 0, "STATUS", "ONLINE"),
            row("ID", 12L, "ENABLED", 1, "STATUS", "ERROR"));
        Map<String, Map<Long, Integer>> counts = new LinkedHashMap<>();
        counts.put("HOST", Map.of(1L, 2));
        counts.put("DB", Map.of(10L, 1));
        JdbcTemplate jdbc = jdbcWith(hosts, dbs, List.of(), List.of(), List.of());
        OverviewService svc = service(jdbc, permissions, alerts, counts);

        Map<String, Object> out = svc.overview();

        @SuppressWarnings("unchecked")
        Map<String, Object> hc = (Map<String, Object>) out.get("hosts");
        assertEquals(4, hc.get("total"));
        assertEquals(1, hc.get("normal"));
        assertEquals(1, hc.get("warning"));
        assertEquals(1, hc.get("offline"));
        assertEquals(1, hc.get("unknown"));
        @SuppressWarnings("unchecked")
        Map<String, Object> dc = (Map<String, Object>) out.get("databases");
        assertEquals(3, dc.get("total"));
        assertEquals(1, dc.get("warning"));
        assertEquals(1, dc.get("disabled"));
        assertEquals(1, dc.get("stopped"));
        assertEquals(4, out.get("activeAlertTotal"));
        assertEquals(true, out.get("canViewHosts"));
        assertEquals(true, out.get("canViewDatabases"));
        assertEquals(true, out.get("canViewAlerts"));
        assertTrue(out.containsKey("processes"));
        assertTrue(out.containsKey("alerts"));
        assertEquals(4, queryCalls(jdbc), "无进程时只应有 HOST/DB/PROCESS 三次 queryForList + 1 次配置查询");
        verify(alerts, times(1)).activeCountsByResource();
        verify(alerts, times(1)).activeSummary();

        // 资源数量翻 10 倍，SQL 次数仍是同一个常数
        List<Map<String, Object>> manyHosts = new ArrayList<>();
        for (int i = 0; i < 40; i++) manyHosts.add(row("ID", 100L + i, "STATUS", "ONLINE"));
        List<Map<String, Object>> manyDbs = new ArrayList<>();
        for (int i = 0; i < 30; i++) manyDbs.add(row("ID", 200L + i, "ENABLED", 1, "STATUS", "ONLINE"));
        JdbcTemplate jdbc2 = jdbcWith(manyHosts, manyDbs, List.of(), List.of(), List.of());
        PermissionService p2 = mock(PermissionService.class);
        AlertEngine a2 = mock(AlertEngine.class);
        when(a2.canViewAlerts()).thenReturn(true);
        when(a2.activeSummary()).thenReturn(summary(0));
        when(a2.activeCountsByResource()).thenReturn(Map.of());
        when(p2.has(any())).thenReturn(true);
        OverviewService svc2 = new OverviewService(mock(PlatformService.class), mock(ProcessService.class),
            a2, mock(AlertStore.class), p2, times);
        svc2.setJdbcTemplate(jdbc2);
        svc2.overview();
        assertEquals(4, queryCalls(jdbc2), "SQL 次数不随主机/库数量放大");
    }

    @Test
    void overviewLightComputesProcessStatusesFromBatchSamples() {
        PermissionService permissions = mock(PermissionService.class);
        AlertEngine alerts = mock(AlertEngine.class);
        List<Map<String, Object>> hosts = List.of(row("ID", 1L, "STATUS", "ONLINE"));
        List<Map<String, Object>> procs = List.of(
            row("ID", 20L, "HOST_ID", 1L), row("ID", 21L, "HOST_ID", 1L),
            row("ID", 22L, "HOST_ID", 1L));
        List<Map<String, Object>> lastAt = List.of(row("RESOURCE_ID", 20L), row("RESOURCE_ID", 21L));
        List<Map<String, Object>> exists = List.of(
            row("RESOURCE_ID", 20L, "VALUE", 1.0, "STATUS", "OK"),
            row("RESOURCE_ID", 21L, "VALUE", 0.0, "STATUS", "OK"));
        JdbcTemplate jdbc = jdbcWith(hosts, List.of(), procs, lastAt, exists);
        OverviewService svc = service(jdbc, permissions, alerts, Map.of());

        Map<String, Object> out = svc.overview();
        @SuppressWarnings("unchecked")
        Map<String, Object> pc = (Map<String, Object>) out.get("processes");
        assertEquals(3, pc.get("total"));
        assertEquals(1, pc.get("running"));
        assertEquals(1, pc.get("stopped"));
        assertEquals(1, pc.get("unknown"), "无新鲜样本的进程计为 UNKNOWN");
    }

    @Test
    void overviewLightRespectsVisibleResourceScopes() {
        PermissionService permissions = mock(PermissionService.class);
        AlertEngine alerts = mock(AlertEngine.class);
        when(permissions.has(any())).thenReturn(true);
        when(permissions.visibleHostIds()).thenReturn(Set.of(1L));
        when(permissions.visibleDbIds()).thenReturn(Set.of(10L));
        when(permissions.visibleProcessIds()).thenReturn(Set.of());
        when(alerts.canViewAlerts()).thenReturn(true);
        when(alerts.activeSummary()).thenReturn(summary(0));
        when(alerts.activeCountsByResource()).thenReturn(Map.of());
        List<Map<String, Object>> hosts = List.of(row("ID", 1L, "STATUS", "ONLINE"),
            row("ID", 2L, "STATUS", "ONLINE"));
        List<Map<String, Object>> dbs = List.of(row("ID", 10L, "ENABLED", 1, "STATUS", "ONLINE"),
            row("ID", 11L, "ENABLED", 1, "STATUS", "ONLINE"));
        OverviewService svc = new OverviewService(mock(PlatformService.class), mock(ProcessService.class),
            alerts, mock(AlertStore.class), permissions, times);
        svc.setJdbcTemplate(jdbcWith(hosts, dbs, List.of(), List.of(), List.of()));
        Map<String, Object> out = svc.overview();
        @SuppressWarnings("unchecked")
        Map<String, Object> hc = (Map<String, Object>) out.get("hosts");
        @SuppressWarnings("unchecked")
        Map<String, Object> dc = (Map<String, Object>) out.get("databases");
        assertEquals(1, hc.get("total"));
        assertEquals(1, dc.get("total"));
    }
}