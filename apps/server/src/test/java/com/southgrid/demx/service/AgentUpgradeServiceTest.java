package com.southgrid.demx.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.southgrid.demx.common.TimeService;
import com.southgrid.demx.config.DemxProperties;
import com.southgrid.demx.store.AgentStore;
import com.southgrid.demx.store.OpsStore;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

/**
 * W4 复审 P0-1 回归：AgentUpgradeService.list 的 where 动态占位符（hostId/status/受限用户 visibleHostIds）
 * 必须连同外层分页两个占位符一起绑定；此前漏传 where 参数导致筛选或非超管查询必然 JDBC 参数不匹配 500。
 */
class AgentUpgradeServiceTest {

    @SuppressWarnings("unchecked")
    static class CaptureJdbc extends JdbcTemplate {
        String querySql;
        Object[] queryArgs;
        String countSql;
        Object[] countArgs;
        int queryCalls;

        @Override
        public <T> List<T> query(String sql, RowMapper<T> rowMapper, Object... args) {
            queryCalls++;
            querySql = sql;
            queryArgs = args;
            return new ArrayList<>();
        }

        @Override
        public <T> T queryForObject(String sql, Class<T> requiredType, Object... args) {
            countSql = sql;
            countArgs = args;
            return (T) Long.valueOf(0L);
        }
    }

    private CaptureJdbc jdbc = new CaptureJdbc();
    private PermissionService permissions = mock(PermissionService.class);
    private AgentUpgradeService service() {
        return new AgentUpgradeService(jdbc, mock(AgentStore.class), mock(OpsStore.class), permissions,
            mock(AuditService.class), new TimeService(new DemxProperties()), new DemxProperties(),
            mock(org.springframework.transaction.PlatformTransactionManager.class));
    }

    @Test
    void listWithHostIdStatusAndRestrictedVisibleHostsBindsAllWhereArgsPlusPaging() {
        when(permissions.visibleHostIds()).thenReturn(new LinkedHashSet<>(List.of(10L, 20L)));
        Map<String, Object> out = service().list(10L, "pending", 2, 5);
        assertNotNull(jdbc.queryArgs, "query must be called");
        Object[] a = jdbc.queryArgs;
        // hostId + status + visibleHostIds(2) + limit(=size+offset) + offset
        assertEquals(6, a.length, "all where placeholders plus the two paging placeholders must be bound");
        assertEquals(10L, a[0]);
        assertEquals("PENDING", a[1]);
        assertEquals(10L, a[2]);
        assertEquals(20L, a[3]);
        assertEquals(10L, a[4]);
        assertEquals(5L, a[5]);
        assertEquals(a.length, countPlaceholders(jdbc.querySql), "placeholder count must equal bound argument count");
        assertEquals(jdbc.countArgs.length, countPlaceholders(jdbc.countSql));
        assertTrue(jdbc.querySql.contains("HOST_ID=?") && jdbc.querySql.contains("STATUS=?")
            && jdbc.querySql.contains("HOST_ID IN (?,?)"), jdbc.querySql);
        assertEquals(0L, ((Number) out.get("total")).longValue());
        assertEquals(2, out.get("page"));
        assertEquals(5, out.get("size"));
    }

    @Test
    void listSuperAdminNoFiltersBindsOnlyTwoPagingArgs() {
        when(permissions.visibleHostIds()).thenReturn(null);
        service().list(null, null, 1, 20);
        assertEquals(2, jdbc.queryArgs.length);
        assertEquals(20L, jdbc.queryArgs[0]);
        assertEquals(0L, jdbc.queryArgs[1]);
        assertEquals(2, countPlaceholders(jdbc.querySql));
        assertEquals(0, jdbc.countArgs.length);
    }

    @Test
    void listRestrictedUserWithoutFiltersBindsVisibleHostsAndPaging() {
        when(permissions.visibleHostIds()).thenReturn(Set.of(7L));
        service().list(null, null, 3, 10);
        assertEquals(3, jdbc.queryArgs.length);
        assertEquals(7L, jdbc.queryArgs[0]);
        assertEquals(30L, jdbc.queryArgs[1]);
        assertEquals(20L, jdbc.queryArgs[2]);
    }

    @Test
    void listWithEmptyVisibleHostsReturnsEmptyWithoutQuerying() {
        when(permissions.visibleHostIds()).thenReturn(Set.of());
        Map<String, Object> out = service().list(null, null, 1, 20);
        assertEquals(0, jdbc.queryCalls);
        assertEquals(0, ((Number) out.get("total")).longValue());
    }

    @Test
    void oversizedUpgradeResultIsReplacedByValidBoundedJsonSummary() throws Exception {
        StringBuilder sb = new StringBuilder("{\"output\":\"");
        for (int i = 0; i < 5000; i++) {
            sb.append('x');
        }
        sb.append("\"}");
        String original = sb.toString();
        String out = AgentUpgradeService.truncateResult(original);
        assertTrue(out.length() <= 3900);
        @SuppressWarnings("unchecked")
        Map<String, Object> parsed = new ObjectMapper().readValue(out, Map.class);
        assertEquals(Boolean.TRUE, parsed.get("truncated"));
        assertEquals(original.length(), ((Number) parsed.get("originalLength")).intValue());
    }

    private static int countPlaceholders(String sql) {
        int n = 0;
        for (int i = 0; i < sql.length(); i++) {
            if (sql.charAt(i) == '?') {
                n++;
            }
        }
        return n;
    }
}
