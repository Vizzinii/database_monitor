package com.southgrid.demx.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.southgrid.demx.common.ApiException;
import com.southgrid.demx.common.TimeService;
import com.southgrid.demx.config.DemxProperties;
import com.southgrid.demx.model.Models.AlertEvent;
import com.southgrid.demx.model.Models.AlertRule;
import com.southgrid.demx.model.Models.AlertRuleRequest;
import com.southgrid.demx.model.Models.DbInstance;
import com.southgrid.demx.model.Models.Host;
import com.southgrid.demx.model.Models.SampleInput;
import com.southgrid.demx.model.W2Models.TemplateRequest;
import com.southgrid.demx.model.W2Models.TemplateRuleRequest;
import com.southgrid.demx.store.AgentStore;
import com.southgrid.demx.store.AlertPlatformStore;
import com.southgrid.demx.store.AlertStore;
import com.southgrid.demx.store.ConfigStore;
import com.southgrid.demx.store.NotifyStore;
import com.southgrid.demx.store.ProcessStore;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mockito;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

/** R2.1：告警锁序/状态语义（db.instance.open 可配、文本指标拒绝、孤立事件、乱序守卫、ruleDeleted）。 */
class R2AlertConcurrencyTest {
    private static final LocalDateTime T0 = LocalDateTime.of(2026, 12, 17, 23, 0, 0);
    private static final long HOST_ID = 1020L;

    private AlertEngineTest.InMemoryAlertStore store;
    private AgentStore agents;
    private ConfigStore configs;
    private AlertEngine engine;

    @BeforeEach
    void setUp() {
        store = new AlertEngineTest.InMemoryAlertStore();
        agents = mock(AgentStore.class);
        configs = mock(ConfigStore.class);
        Host host = new Host(HOST_ID, "agent-1", "host-a", "Linux", "10", "x86_64", 4, 1024L, 2048L,
            "ONLINE", "10.0.0.1", null, null, T0, T0, T0, T0, T0);
        when(agents.findHostById(anyLong())).thenReturn(host);
        DbInstance db = new DbInstance(1036L, HOST_ID, "db-a", "DM8", "10.0.0.1", 5236, "DAMENG", null, "DB",
            "agent", true, "ONLINE", "DM8", null, null, T0, null, T0, T0, T0);
        when(configs.findDb(anyLong())).thenReturn(db);
        PlatformTransactionManager txm = mock(PlatformTransactionManager.class);
        when(txm.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        engine = new AlertEngine(store, agents, configs, new TimeService(new DemxProperties()), txm, null, null);
    }

    private List<SampleInput> cpu(double value) {
        return List.of(new SampleInput("host.stat", "HOST", HOST_ID, "host.cpu.usage_percent", value, null, "%",
            "OK", null));
    }

    private long createCpuRule() {
        return ((Number) engine.createRule(new AlertRuleRequest("CPU 高", "HOST", "host.cpu.usage_percent", ">",
            80.0, 3, 0, "CRITICAL", true, null)).get("id")).longValue();
    }

    @Test
    void numericMetricValidationAcceptsDbInstanceOpenAndRejectsTextMetrics() {
        // R2.1：db.instance.open 为布尔/数值指标应放行；mode/version/archive.mode 等纯文本拒绝
        engine.createRule(new AlertRuleRequest("实例未 OPEN", "DB", "db.instance.open", "<=", 0.0, 1, 0,
            "CRITICAL", true, null));
        assertEquals(1, store.listRules().size(), "db.instance.open 应可建规则");
        for (String text : List.of("db.instance.mode", "db.instance.version", "db.archive.mode")) {
            ApiException e = assertThrows(ApiException.class, () -> engine.createRule(new AlertRuleRequest("x",
                "DB", text, "==", 0.0, 1, 0, "WARN", true, null)), text);
            assertEquals("INVALID_REQUEST", e.code(), text);
        }
        assertEquals(1, store.listRules().size(), "文本指标规则不得入库");

        // 模板规则同样共用 MetricCatalog.isNumeric：open 通过、mode 拒绝
        AlertPlatformService svc = new AlertPlatformService(mock(AlertPlatformStore.class), mock(AlertStore.class),
            mock(AlertEngine.class), mock(NotifyStore.class), mock(NotificationService.class),
            mock(PermissionService.class), null, new TimeService(new DemxProperties()), mock(AgentStore.class),
            mock(ConfigStore.class), mock(ProcessStore.class), mock(PlatformTransactionManager.class));
        svc.validateTemplateForImport(new TemplateRequest("t", null, true, List.of(
            new TemplateRuleRequest(null, "db.instance.open", ">", 0.5, 0, "last", 1, 0, "WARN", true, null))));
        ApiException bad = assertThrows(ApiException.class, () -> svc.validateTemplateForImport(
            new TemplateRequest("t", null, true, List.of(new TemplateRuleRequest(null, "db.instance.mode", "==",
                0.0, 0, "last", 1, 0, "WARN", true, null)))));
        assertEquals("INVALID_REQUEST", bad.code());
    }

    @Test
    void deletedResourceIsNotEvaluatedAndDoesNotCreateOrphanActiveEvent() {
        createCpuRule();
        when(agents.findHostById(anyLong())).thenReturn(null); // 资源已被删除
        engine.evaluate(cpu(95.0), T0);
        assertEquals(0, store.events.size(), "已删资源不得产生孤立 ACTIVE 事件");
        assertTrue(store.states.isEmpty(), "已删资源不得写 ALERT_STATE");
    }

    @Test
    void outOfOrderSampleAfterRuleEditDoesNotResolveActiveEvent() {
        long rid = createCpuRule();
        engine.evaluate(cpu(90.0), T0);
        engine.evaluate(cpu(91.0), T0.plusMinutes(1));
        engine.evaluate(cpu(92.0), T0.plusMinutes(2));
        assertEquals(1, store.countActive());
        AlertEvent active = store.listActiveEvents().get(0);
        assertEquals(T0.plusMinutes(2), active.lastEvaluatedAt());
        // 改规则（阈值）会清空 ALERT_STATE（连续计数）；活动事件仍在
        engine.updateRule(rid, new AlertRuleRequest("CPU 高", "HOST", "host.cpu.usage_percent", ">", 85.0, 3, 0,
            "CRITICAL", true, null));
        assertEquals(1, store.countActive(), "仅改阈值不清活动事件");
        assertNull(store.findState(rid, "HOST", HOST_ID), "改规则后 state 已清");
        // 乱序：evalAt 早于 active.lastEvaluatedAt（T0+2m）。旧实现只看已被清的 state → 误判恢复（并产生负时长）。
        engine.evaluate(cpu(10.0), T0.plusMinutes(1));
        assertEquals(1, store.countActive(), "乱序正常样本不得误消警");
        AlertEvent still = store.findEvent(active.id());
        assertEquals("ACTIVE", still.status());
        assertNull(still.resolvedAt(), "不得写 resolvedAt");
        // 正常时间顺序的恢复样本仍可消警，且 resolvedAt 不早于 startedAt
        engine.evaluate(cpu(10.0), T0.plusMinutes(3));
        AlertEvent resolved = store.findEvent(active.id());
        assertEquals("RESOLVED", resolved.status());
        assertFalse(resolved.resolvedAt().isBefore(resolved.startedAt()), "resolvedAt 不得早于 startedAt（负时长）");
    }

    @Test
    void logicallyDeletedRuleSetsRuleDeletedFromDeletedAtNotLegacyNamePrefix() {
        long rid = createCpuRule();
        engine.evaluate(cpu(90.0), T0);
        engine.evaluate(cpu(91.0), T0.plusMinutes(1));
        engine.evaluate(cpu(92.0), T0.plusMinutes(2));
        AlertEvent active = store.listActiveEvents().get(0);
        assertFalse((Boolean) engine.eventMap(active).get("ruleDeleted"));
        engine.deleteRule(rid); // 逻辑删除（DELETED_AT）并关闭活动事件
        Map<String, Object> after = engine.getEvent(active.id());
        assertEquals("RESOLVED", after.get("status"));
        assertTrue((Boolean) after.get("ruleDeleted"), "按 ALERT_RULE.DELETED_AT 判定 ruleDeleted=true，不靠名称前缀");
        assertEquals("CPU 高", after.get("ruleName"), "历史事件仍保留规则名称快照");
        // 列表路径也带同一判定（批量 deletedRuleIds）
        List<Map<String, Object>> list = engine.listEvents(null, null, null, null, 10);
        assertEquals(1, list.size());
        assertTrue((Boolean) list.get(0).get("ruleDeleted"));
    }

    @Test
    void templateUpdatePrelocksAllConfigRulesInGlobalAscendingIdOrder() {
        AlertPlatformStore pstore = mock(AlertPlatformStore.class);
        AlertStore alertStore = mock(AlertStore.class);
        AlertEngine alerts = mock(AlertEngine.class);
        LocalDateTime now = T0;
        AlertPlatformStore.TemplateRow tpl = new AlertPlatformStore.TemplateRow(1L, "模板A", "d", true, false,
            null, now, now);
        AlertPlatformStore.TemplateRuleRow tr = new AlertPlatformStore.TemplateRuleRow(1L, 1L, 0,
            "host.cpu.usage_percent", ">", 80.0, 0, "last", 1, 0, "WARN", true, null);
        AlertPlatformStore.ConfigRow c1 = new AlertPlatformStore.ConfigRow(11L, "c1", "d", 1L, "HOST", 100L,
            true, null, now, now);
        AlertPlatformStore.ConfigRow c2 = new AlertPlatformStore.ConfigRow(22L, "c2", "d", 1L, "HOST", 200L,
            true, null, now, now);
        when(pstore.findTemplate(1L)).thenReturn(tpl);
        when(pstore.findTemplateByName("模板A")).thenReturn(tpl);
        when(pstore.listTemplateRules(1L)).thenReturn(List.of(tr));
        when(pstore.listConfigsByTemplate(1L)).thenReturn(List.of(c1, c2));
        when(alertStore.listRulesByConfig(11L)).thenReturn(List.of(rule(90L), rule(50L)));
        when(alertStore.listRulesByConfig(22L)).thenReturn(List.of(rule(70L), rule(30L)));
        PlatformTransactionManager txm = mock(PlatformTransactionManager.class);
        when(txm.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        AlertPlatformService svc = new AlertPlatformService(pstore, alertStore, alerts, mock(NotifyStore.class),
            mock(NotificationService.class), mock(PermissionService.class), null, new TimeService(new DemxProperties()),
            mock(AgentStore.class), mock(ConfigStore.class), mock(ProcessStore.class), txm);

        svc.updateTemplate(1L, new TemplateRequest("模板A", null, null, null));

        ArgumentCaptor<Long> locks = ArgumentCaptor.forClass(Long.class);
        verify(alertStore, atLeast(4)).lockRule(locks.capture());
        List<Long> ids = locks.getAllValues();
        assertEquals(List.of(30L, 50L, 70L, 90L), ids.subList(0, 4),
            "同一事务内跨配置的规则必须按全局 ID 升序一次预锁（防 AB-BA）");
    }

    private static AlertRule rule(long id) {
        return new AlertRule(id, "r" + id, "HOST", "host.cpu.usage_percent", ">", 80.0, 1, 0, "WARN", true,
            null, T0, T0, null, 0, 11L, 100L, 1L);
    }
}
