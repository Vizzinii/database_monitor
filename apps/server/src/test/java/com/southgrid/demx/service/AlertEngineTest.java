package com.southgrid.demx.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.southgrid.demx.common.ApiException;
import com.southgrid.demx.common.TimeService;
import com.southgrid.demx.config.DemxProperties;
import com.southgrid.demx.model.Models.AlertEvent;
import com.southgrid.demx.model.Models.AlertRule;
import com.southgrid.demx.model.Models.AlertRuleRequest;
import com.southgrid.demx.model.Models.AlertState;
import com.southgrid.demx.model.Models.DbInstance;
import com.southgrid.demx.model.Models.Host;
import com.southgrid.demx.model.Models.SampleInput;
import com.southgrid.demx.store.AgentStore;
import com.southgrid.demx.store.AlertStore;
import com.southgrid.demx.store.ConfigStore;
import com.southgrid.demx.store.IdentityStore;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;

/**
 * 告警引擎状态机自动化测试（执行计划 2.6）：
 * 首次不报警、第 N 次创建、重复命中合并去重、正常恢复、失败不消警、无数据不误报、
 * “重启”后连续计数与事件仍在。
 *
 * 用内存实现替换 AlertStore（表结构/语义与 DEMXDB 的 V001/V002 一致），因此不依赖测试机可连通。
 * 真实 DM8 + HTTP 集成证据见 tests/m2_alert_e2e.py 与验收记录。
 */
class AlertEngineTest {
    private InMemoryAlertStore store;
    private AlertEngine engine;
    private AuditService permissionAudit;
    private final LocalDateTime t0 = LocalDateTime.of(2026, 12, 17, 23, 0, 0);
    private long ruleId;

    /** 内存版 AlertStore：语义模仿表（按 rule×resource 唯一 ACTIVE；状态唯一 rule×resource）。 */
    static class InMemoryAlertStore extends AlertStore {
        long seq = 5000;
        final List<AlertRule> rules = new ArrayList<>();
        final List<AlertEvent> events = new ArrayList<>();
        final List<AlertState> states = new ArrayList<>();
        final List<AlertRule> archived = new ArrayList<>();
        /** W1 审批整改 P0-5：记录 FOR UPDATE 行锁的获取顺序（用于验证全局 ID 升序，避免 AB-BA 死锁）。 */
        final List<Long> lockOrder = new ArrayList<>();
        /** W2 审批整改：CLOSED 抑制（rule×resource → eventId）。 */
        final java.util.Map<String, Long> closeSuppressions = new java.util.LinkedHashMap<>();
        final List<String> eventLockOrder = new ArrayList<>();

        InMemoryAlertStore() {
        }

        @Override
        public long nextId() {
            return seq++;
        }

        @Override
        public List<AlertRule> listRules() {
            return rules.stream().filter(r -> r.deletedAt() == null).toList();
        }

        @Override
        public AlertRule findRule(long id) {
            return rules.stream().filter(r -> r.id() == id && r.deletedAt() == null).findFirst().orElse(null);
        }

        @Override
        public java.util.Set<Long> deletedRuleIds(java.util.Collection<Long> ruleIds) {
            java.util.Set<Long> out = new java.util.HashSet<>();
            if (ruleIds == null) {
                return out;
            }
            for (AlertRule r : rules) {
                if (r.deletedAt() != null && ruleIds.contains(r.id())) {
                    out.add(r.id());
                }
            }
            return out;
        }

        @Override
        public List<AlertRule> findEnabledRules(String targetType, String metric) {
            return rules.stream().filter(r -> r.enabled() && r.targetType().equals(targetType)
                && r.metric().equals(metric) && r.deletedAt() == null).toList();
        }

        @Override
        public List<AlertRule> lockEnabledRules(String targetType, String metric) {
            return findEnabledRules(targetType, metric);
        }

        @Override
        public AlertRule lockRule(long id) {
            lockOrder.add(id);
            return findRule(id);
        }

        @Override
        public void archiveRule(AlertRule r, LocalDateTime now) {
            archived.add(r);
        }

        @Override
        public int softDeleteRule(long id, LocalDateTime now) {
            for (int i = 0; i < rules.size(); i++) {
                AlertRule r = rules.get(i);
                if (r.id() == id && r.deletedAt() == null) {
                    rules.set(i, new AlertRule(r.id(), r.name(), r.targetType(), r.metric(), r.compareOp(),
                        r.thresholdValue(), r.consecutiveTimes(), r.durationSec(), r.severity(), false, r.description(),
                        r.createdAt(), now, now, r.version() + 1));
                    return 1;
                }
            }
            return 0;
        }

        @Override
        public void insertRule(AlertRule r) {
            rules.add(r);
        }

        @Override
        public int updateRule(AlertRule r) {
            for (int i = 0; i < rules.size(); i++) {
                if (rules.get(i).id() == r.id()) {
                    if (rules.get(i).deletedAt() != null) {
                        return 0;
                    }
                    AlertRule old = rules.get(i);
                    rules.set(i, new AlertRule(r.id(), r.name(), r.targetType(), r.metric(), r.compareOp(),
                        r.thresholdValue(), r.consecutiveTimes(), r.durationSec(), r.severity(), r.enabled(),
                        r.description(), r.createdAt(), r.updatedAt(), null, old.version() + 1,
                        old.configId(), old.targetResourceId(), old.templateRuleId()));
                    return 1;
                }
            }
            return 0;
        }

        @Override
        public void deleteRule(long id) {
            rules.removeIf(x -> x.id() == id);
        }

        @Override
        public void deleteStatesForRule(long ruleId) {
            states.removeIf(s -> s.ruleId() == ruleId);
            closeSuppressions.keySet().removeIf(k -> k.startsWith(ruleId + "|"));
        }

        @Override
        public AlertEvent findEvent(long id) {
            return events.stream().filter(e -> e.id() == id).findFirst().orElse(null);
        }

        @Override
        public AlertEvent findActiveEvent(long ruleId, String resourceType, long resourceId) {
            return events.stream().filter(e -> e.ruleId() == ruleId && e.resourceType().equals(resourceType)
                    && e.resourceId() == resourceId && java.util.Set.of("ACTIVE", "ACKNOWLEDGED", "IGNORED")
                    .contains(e.status()))
                .findFirst().orElse(null);
        }

        @Override
        public AlertEvent lockActiveEvent(long ruleId, String resourceType, long resourceId) {
            AlertEvent e = findActiveEvent(ruleId, resourceType, resourceId);
            if (e != null) {
                eventLockOrder.add(ruleId + ":" + e.id());
            }
            return e;
        }

        private static String sk(long ruleId, String rt, long rid) {
            return ruleId + "|" + rt + "|" + rid;
        }

        @Override
        public Long findCloseSuppression(long ruleId, String resourceType, long resourceId) {
            return closeSuppressions.get(sk(ruleId, resourceType, resourceId));
        }

        @Override
        public void insertCloseSuppression(long id, long ruleId, String resourceType, long resourceId, long eventId,
                                           LocalDateTime now) {
            closeSuppressions.put(sk(ruleId, resourceType, resourceId), eventId);
        }

        @Override
        public void deleteCloseSuppression(long ruleId, String resourceType, long resourceId) {
            closeSuppressions.remove(sk(ruleId, resourceType, resourceId));
        }

        @Override
        public List<AlertEvent> listEvents(String status, Long ruleId, String resourceType, Long resourceId, int limit) {
            return events.stream()
                .filter(e -> status == null || status.equals(e.status()))
                .filter(e -> ruleId == null || e.ruleId() == ruleId)
                .filter(e -> resourceType == null || resourceType.equals(e.resourceType()))
                .filter(e -> resourceId == null || e.resourceId() == resourceId)
                .sorted(Comparator.comparing(AlertEvent::id).reversed()).limit(limit).toList();
        }

        @Override
        public void insertEvent(AlertEvent e) {
            events.add(e);
        }

        @Override
        public void updateEvent(AlertEvent e) {
            events.removeIf(x -> x.id() == e.id());
            events.add(e);
        }

        @Override
        public List<AlertEvent> listActiveEvents() {
            return events.stream().filter(e -> "ACTIVE".equals(e.status()) || "ACKNOWLEDGED".equals(e.status())
                || "IGNORED".equals(e.status())).toList();
        }

        @Override
        public void resolveActiveEventsForRule(long ruleId, LocalDateTime now, String note) {
            for (int i = 0; i < events.size(); i++) {
                AlertEvent e = events.get(i);
                if (e.ruleId() == ruleId && "ACTIVE".equals(e.status())) {
                    String msg = e.message() == null ? note : e.message() + "；" + note;
                    events.set(i, new AlertEvent(e.id(), e.ruleId(), e.resourceType(), e.resourceId(), "RESOLVED",
                        e.startedAt(), now, e.triggerValue(), e.lastValue(), e.consecutiveCount(), e.lastEvaluatedAt(),
                        msg, e.createdAt(), now, e.ruleName(), e.targetType(), e.metric(), e.compareOp(),
                        e.thresholdValue(), e.severity(), e.durationSec(), e.consecutiveTimes()));
                }
            }
        }

        @Override
        public AlertState findState(long ruleId, String resourceType, long resourceId) {
            return states.stream().filter(s -> s.ruleId() == ruleId && s.resourceType().equals(resourceType)
                && s.resourceId() == resourceId).findFirst().orElse(null);
        }

        @Override
        public void insertState(AlertState s) {
            states.add(s);
        }

        @Override
        public void updateState(AlertState s) {
            states.removeIf(x -> x.id() == s.id());
            states.add(s);
        }

        int countEvents() {
            return events.size();
        }

        int countActive() {
            return (int) events.stream().filter(e -> "ACTIVE".equals(e.status())).count();
        }
    }

    private static class NoopTxManager extends AbstractPlatformTransactionManager {
        @Override
        protected Object doGetTransaction() {
            return new Object();
        }

        @Override
        protected void doBegin(Object transaction, TransactionDefinition definition) {
        }

        @Override
        protected void doCommit(DefaultTransactionStatus status) {
        }

        @Override
        protected void doRollback(DefaultTransactionStatus status) {
        }
    }

    @BeforeEach
    void setUp() {
        store = new InMemoryAlertStore();
        engine = newEngine();
        ruleId = engine.createRule(new AlertRuleRequest("主机 CPU 过高", "HOST", "host.cpu.usage_percent", ">", 80.0, 3,
            0, "CRITICAL", true, "连续 3 次超 80% 告警")).get("id") instanceof Number n ? n.longValue() : 0L;
    }

    @AfterEach
    void tearDownAuthContext() {
        AuthContext.clear();
    }

    private AlertEngine newEngine() {
        return newEngine(null, null);
    }

    private AlertEngine newEngine(PermissionService permissions, AuditService audit) {
        AgentStore agents = mock(AgentStore.class);
        ConfigStore configs = mock(ConfigStore.class);
        // R2.1：evaluateOne 会先复查目标资源存在性（无权限判断）；测试用固定资源存在。
        Host h = new Host(1020L, "agent-1", "host-a", "Linux", "10", "x86_64", 4, 1024L, 2048L, "ONLINE",
            "10.0.0.1", null, null, t0, t0, t0, t0, t0);
        DbInstance db = new DbInstance(1036L, 1020L, "db-a", "DM8", "10.0.0.1", 5236, "DAMENG", null, "DB", "agent",
            true, "ONLINE", "DM8", null, null, t0, null, t0, t0, t0);
        when(agents.findHostById(anyLong())).thenAnswer(inv -> new Host(((Number) inv.getArgument(0)).longValue(),
            "agent-1", "host-a", "Linux", "10", "x86_64", 4, 1024L, 2048L, "ONLINE", "10.0.0.1", null, null,
            t0, t0, t0, t0, t0));
        when(configs.findDb(anyLong())).thenReturn(db);
        PlatformTransactionManager txm = mock(PlatformTransactionManager.class);
        when(txm.getTransaction(any())).thenReturn(new org.springframework.transaction.support.SimpleTransactionStatus());
        return new AlertEngine(store, agents, configs, new TimeService(new DemxProperties()), txm, permissions, audit);
    }

    private PermissionService login(boolean superAdmin, List<String> roles, String... perms) {
        DemxProperties p = new DemxProperties();
        p.getAuth().setEnabled(true);
        permissionAudit = mock(AuditService.class);
        IdentityStore identityStore = mock(IdentityStore.class);
        when(identityStore.hostExists(anyLong())).thenReturn(true);
        when(identityStore.dbExists(anyLong())).thenReturn(true);
        when(identityStore.grantsOfUser(42L)).thenReturn(List.of(new IdentityStore.GrantRow("HOST", 1020L)));
        PermissionService permissionService = new PermissionService(p, identityStore, permissionAudit);
        PermissionService.CurrentUser user = new PermissionService.CurrentUser(42L, "operator", "运维员", "ACTIVE",
            superAdmin, false, Set.of(perms), roles, true);
        AuthContext.set(new AuthContext.Session(user, 1L, "csrf"));
        return permissionService;
    }

    private List<SampleInput> hostSample(String status, Double value) {
        return List.of(new SampleInput("host.stat", "HOST", 1020L, "host.cpu.usage_percent", value, null, "%",
            status, "ERROR".equals(status) ? "读取 /proc/stat 失败" : null));
    }

    private int eval(List<SampleInput> samples, int minute) {
        return engine.evaluate(samples, t0.plusMinutes(minute));
    }

    @Test
    void ruleValidationRejectsUnknownMetricAndMismatchedTarget() {
        assertThrowsBadRequest(() -> engine.createRule(new AlertRuleRequest("x", "HOST", "no.such.metric", ">", 1.0, 1,
            0, "WARN", true, null)));
        assertThrowsBadRequest(() -> engine.createRule(new AlertRuleRequest("x", "HOST", "db.tps", ">", 1.0, 1,
            0, "WARN", true, null)));
        assertThrowsBadRequest(() -> engine.createRule(new AlertRuleRequest("x", "DB", "db.tps", "~", 1.0, 5,
            0, "WARN", true, null)));
        assertThrowsBadRequest(() -> engine.createRule(new AlertRuleRequest("x", "DB", "db.tps", ">", 1.0, 0,
            0, "WARN", true, null)));
        assertEquals(1, store.listRules().size(), "非法规则不应入库");
    }

    private void assertThrowsBadRequest(Runnable r) {
        RuntimeException e = org.junit.jupiter.api.Assertions.assertThrows(RuntimeException.class, r::run);
        assertEquals("INVALID_REQUEST", ((com.southgrid.demx.common.ApiException) e).code());
    }

    @Test
    void firstAndSecondHitsDoNotAlertThirdCreatesExactlyOneActiveEvent() {
        eval(hostSample("OK", 85.0), 0);
        assertEquals(1, store.findState(ruleId, "HOST", 1020L).consecutiveCount());
        assertEquals(0, store.countEvents(), "首次命中计数不报警");
        eval(hostSample("OK", 86.0), 1);
        assertEquals(2, store.findState(ruleId, "HOST", 1020L).consecutiveCount());
        assertEquals(0, store.countEvents(), "第 N-1 次仍不报警");
        eval(hostSample("OK", 87.0), 2);
        assertEquals(1, store.countEvents(), "第 N 次创建一条 ACTIVE");
        AlertEvent e = store.listActiveEvents().get(0);
        assertEquals("ACTIVE", e.status());
        assertEquals(87.0, e.triggerValue());
        assertEquals(3, e.consecutiveCount());
        assertEquals(t0.plusMinutes(2), e.startedAt());
        assertNull(e.resolvedAt());
        assertTrue(e.message().contains("host.cpu.usage_percent"));
    }

    @Test
    void repeatedHitsMergeIntoTheSameActiveEvent() {
        eval(hostSample("OK", 85.0), 0);
        eval(hostSample("OK", 86.0), 1);
        eval(hostSample("OK", 87.0), 2);
        eval(hostSample("OK", 88.0), 3);
        eval(hostSample("OK", 89.0), 4);
        assertEquals(1, store.countEvents(), "重复命中不新建事件");
        assertEquals(1, store.countActive());
        AlertEvent e = store.listActiveEvents().get(0);
        assertEquals(5, e.consecutiveCount());
        assertEquals(89.0, e.lastValue());
        assertEquals(87.0, e.triggerValue(), "触发值保留第一次触发时的值");
        assertEquals(t0.plusMinutes(4), e.lastEvaluatedAt());
        assertEquals(t0.plusMinutes(2), e.startedAt(), "开始时间不变");
    }

    @Test
    void recoveryResolvesEventAndResetsStreak() {
        eval(hostSample("OK", 85.0), 0);
        eval(hostSample("OK", 86.0), 1);
        eval(hostSample("OK", 87.0), 2);
        eval(hostSample("OK", 10.0), 3);
        assertEquals(1, store.countEvents());
        assertEquals(0, store.countActive(), "恢复正常自动 RESOLVED");
        AlertEvent e = store.listEvents(null, null, null, null, 10).get(0);
        assertEquals("RESOLVED", e.status());
        assertEquals(t0.plusMinutes(3), e.resolvedAt());
        assertEquals(10.0, e.lastValue());
        assertEquals(0, e.consecutiveCount());
        assertEquals(0, store.findState(ruleId, "HOST", 1020L).consecutiveCount());
        // 恢复后再次连续命中可重新触发新事件
        eval(hostSample("OK", 90.0), 4);
        eval(hostSample("OK", 91.0), 5);
        assertEquals(1, store.countEvents(), "恢复后第 1、2 次命中不触发");
        eval(hostSample("OK", 92.0), 6);
        assertEquals(2, store.countEvents(), "再次连续 3 次后创建新事件");
        assertEquals(1, store.countActive());
    }

    @Test
    void errorSampleDoesNotCreateAlertAndDoesNotResolveActiveAlert() {
        // 无活动事件：ERROR 不误报、不推进计数
        eval(hostSample("ERROR", null), 0);
        eval(hostSample("ERROR", null), 1);
        eval(hostSample("ERROR", null), 2);
        assertEquals(0, store.countEvents(), "采集失败不误报");
        AlertState s0 = store.findState(ruleId, "HOST", 1020L);
        assertTrue(s0 == null || s0.consecutiveCount() == 0, "ERROR 不推进连续计数（不产生/不改写状态行）");

        eval(hostSample("OK", 85.0), 3);
        eval(hostSample("OK", 86.0), 4);
        eval(hostSample("OK", 87.0), 5);
        assertEquals(1, store.countActive());
        AlertEvent before = store.listActiveEvents().get(0);
        // 活动期间连续 ERROR（采集失败）：不消警、事件不变、状态计数不变
        for (int i = 6; i < 20; i++) {
            eval(hostSample("ERROR", null), i);
        }
        assertEquals(1, store.countActive(), "采集失败不静默消警");
        AlertEvent after = store.listActiveEvents().get(0);
        assertEquals(before.id(), after.id());
        assertEquals(before.consecutiveCount(), after.consecutiveCount());
        assertEquals(before.lastEvaluatedAt(), after.lastEvaluatedAt());
        assertNull(after.resolvedAt());
        // 失败之后（没有正常样本）也不应因为“没命中”而被判恢复
        assertEquals("ACTIVE", store.findActiveEvent(ruleId, "HOST", 1020L).status());
    }

    @Test
    void noDataSampleNeitherTriggersNorResolves() {
        eval(hostSample("NO_DATA", null), 0);
        eval(hostSample("NO_DATA", null), 1);
        eval(hostSample("NO_DATA", null), 2);
        assertEquals(0, store.countEvents(), "无数据不误报");
        eval(hostSample("OK", 85.0), 3);
        eval(hostSample("OK", 86.0), 4);
        eval(hostSample("OK", 87.0), 5);
        assertEquals(1, store.countActive());
        eval(hostSample("NO_DATA", null), 6);
        eval(hostSample("NO_DATA", null), 7);
        assertEquals(1, store.countActive(), "无数据不消警、不误报");
        assertEquals(3, store.findActiveEvent(ruleId, "HOST", 1020L).consecutiveCount());
        // NO_DATA 打断后，正常非命中样本才恢复
        eval(hostSample("OK", 5.0), 8);
        assertEquals(0, store.countActive(), "正常样本才恢复");
    }

    @Test
    void streakPersistsAcrossRestartAndCountsContinue() {
        eval(hostSample("OK", 85.0), 0);
        eval(hostSample("OK", 86.0), 1);
        assertEquals(2, store.findState(ruleId, "HOST", 1020L).consecutiveCount());
        // 模拟平台重启：新引擎实例读取同一持久存储（ALERT_STATE）
        engine = newEngine();
        eval(hostSample("OK", 87.0), 2);
        assertEquals(1, store.countEvents(), "重启前的 2 次命中计数不丢，重启后第 3 次触发");
        assertEquals("ACTIVE", store.listActiveEvents().get(0).status());
        eval(hostSample("OK", 88.0), 3);
        assertEquals(1, store.countEvents());
        assertEquals(4, store.listActiveEvents().get(0).consecutiveCount());
        // 再重启：活动事件仍在，恢复前不重复建事件
        engine = newEngine();
        assertEquals(1, store.countActive(), "重启后 ACTIVE 事件仍在");
        eval(hostSample("OK", 89.0), 4);
        assertEquals(1, store.countEvents(), "重启后重复命中仍合并到同一事件");
        assertEquals(5, store.listActiveEvents().get(0).consecutiveCount(), "重启后连续计数接着累计");
        eval(hostSample("OK", 1.0), 5);
        assertEquals("RESOLVED", store.listEvents(null, null, null, null, 10).get(0).status());
    }

    @Test
    void consecutiveOneAlertsOnFirstHitAndOtherOperatorsWork() {
        long id = ((Number) engine.createRule(new AlertRuleRequest("会话数 >= 10", "DB", "db.sessions.total", ">=", 10.0, 1,
            0, "WARN", true, null)).get("id")).longValue();
        List<SampleInput> s = List.of(new SampleInput("db.stat", "DB", 1036L, "db.sessions.total", 10.0, null, "count",
            "OK", null));
        engine.evaluate(s, t0);
        AlertEvent e = store.listActiveEvents().stream().filter(x -> x.ruleId() == id).findFirst().orElse(null);
        assertNotNull(e, ">= 阈值边界命中；consecutiveTimes=1 首次命中即告警");
        assertEquals("ACTIVE", e.status());
        // 未命中（9 < 10）→ 恢复
        engine.evaluate(List.of(new SampleInput("db.stat", "DB", 1036L, "db.sessions.total", 9.0, null, "count", "OK",
            null)), t0.plusMinutes(1));
        assertEquals(0, store.countActive());
        assertTrue(AlertEngine.compare(5.0, "<", 10.0));
        assertFalse(AlertEngine.compare(10.0, "<", 10.0));
        assertTrue(AlertEngine.compare(10.0, "==", 10.0));
        assertTrue(AlertEngine.compare(9.0, "!=", 10.0));
        // 无规则匹配的指标不产生任何事件/状态
        engine.evaluate(List.of(new SampleInput("db.stat", "DB", 1036L, "db.qps", 999.0, null, "/s", "OK", null)), t0);
        assertEquals(0, store.countActive());
    }

    @Test
    void durationConditionRequiresElapsedTime() {
        long id = ((Number) engine.createRule(new AlertRuleRequest("CPU 持续 5 分钟", "HOST", "host.cpu.usage_percent", ">",
            80.0, 2, 300, "WARN", true, null)).get("id")).longValue();
        eval(hostSample("OK", 85.0), 0);
        eval(hostSample("OK", 86.0), 1);
        assertEquals(0, store.countEvents(), "次数达到但持续时间不足（已持续 60s < 300s）不触发");
        eval(hostSample("OK", 87.0), 5);
        AlertEvent e = store.listActiveEvents().stream().filter(x -> x.ruleId() == id).findFirst().orElse(null);
        assertNotNull(e, "持续 300s 且连续命中满足后触发");
        assertEquals(3, e.consecutiveCount());
    }

    @Test
    void disablingRuleResolvesActiveEventAndClearsStateButKeepsHistory() {
        eval(hostSample("OK", 85.0), 0);
        eval(hostSample("OK", 86.0), 1);
        eval(hostSample("OK", 87.0), 2);
        assertEquals(1, store.countActive());
        engine.updateRule(ruleId, new AlertRuleRequest(null, null, null, null, null, null, null, null, false, null));
        assertEquals(0, store.countActive(), "停用规则后活动事件关闭");
        assertEquals(1, store.countEvents(), "历史事件保留");
        assertNull(store.findState(ruleId, "HOST", 1020L), "改规则定义清空连续计数");
        // 停用后不再评估
        eval(hostSample("OK", 99.0), 3);
        eval(hostSample("OK", 99.0), 4);
        eval(hostSample("OK", 99.0), 5);
        assertEquals(1, store.countEvents());
    }

    @Test
    void editingThresholdClearsStreakSoOldHitsDoNotCombineWithNewDefinition() {
        eval(hostSample("OK", 85.0), 0);
        eval(hostSample("OK", 86.0), 1);
        engine.updateRule(ruleId, new AlertRuleRequest(null, null, null, null, 70.0, null, null, null, null, null));
        assertNull(store.findState(ruleId, "HOST", 1020L));
        eval(hostSample("OK", 85.0), 2);
        assertEquals(0, store.countEvents(), "旧规则的 2 次命中不应与新阈值的 1 次拼成 3 次");
        eval(hostSample("OK", 86.0), 3);
        eval(hostSample("OK", 87.0), 4);
        assertEquals(1, store.countEvents());
    }

    @Test
    void activeSummaryCountsPerSeverityAndResourceType() {
        Map<String, Object> before = engine.activeSummary();
        assertEquals(0, before.get("activeTotal"));
        eval(hostSample("OK", 85.0), 0);
        eval(hostSample("OK", 86.0), 1);
        eval(hostSample("OK", 87.0), 2);
        Map<String, Object> after = engine.activeSummary();
        assertEquals(1, after.get("activeTotal"));
        assertEquals(1, after.get("hostActive"));
        assertEquals(0, after.get("dbActive"));
        @SuppressWarnings("unchecked")
        Map<String, Integer> sev = (Map<String, Integer>) after.get("bySeverity");
        assertEquals(1, sev.get("CRITICAL"));
        assertEquals(0, sev.get("WARN"));
    }

    @Test
    void deletingRuleKeepsEventSnapshotReadableAndArchivesRule() {
        eval(hostSample("OK", 85.0), 0);
        eval(hostSample("OK", 86.0), 1);
        eval(hostSample("OK", 87.0), 2);
        AlertEvent active = store.listActiveEvents().get(0);
        assertEquals("主机 CPU 过高", active.ruleName());
        assertEquals("host.cpu.usage_percent", active.metric());
        assertEquals("CRITICAL", active.severity());
        assertEquals(80.0, active.thresholdValue());
        assertEquals(3, active.consecutiveTimes());
        Map<String, Object> deleted = engine.deleteRule(ruleId);
        assertEquals(Boolean.TRUE, deleted.get("deleted"));
        assertEquals(0, store.listRules().size(), "逻辑删除后规则列表不可见");
        assertEquals(1, store.archived.size(), "删除的规则定义归档可追溯");
        Map<String, Object> event = engine.getEvent(active.id());
        assertEquals("RESOLVED", event.get("status"), "删除规则仍关闭活动事件");
        assertEquals("主机 CPU 过高", event.get("ruleName"), "历史事件名称取快照而非 null");
        assertEquals("host.cpu.usage_percent", event.get("metric"));
        assertEquals(">", event.get("compareOp"));
        assertEquals(80.0, event.get("thresholdValue"));
        assertEquals("CRITICAL", event.get("severity"));
        assertEquals(3, event.get("consecutiveTimes"));
        assertEquals(Boolean.TRUE, event.get("snapshot"));
        assertNull(store.findRule(ruleId));
    }

    @Test
    void updatingRuleDoesNotRewriteExistingEventSnapshot() {
        eval(hostSample("OK", 85.0), 0);
        eval(hostSample("OK", 86.0), 1);
        eval(hostSample("OK", 87.0), 2);
        AlertEvent before = store.listActiveEvents().get(0);
        engine.updateRule(ruleId, new AlertRuleRequest("改名后的规则", "HOST", "host.cpu.usage_percent", ">=",
            70.0, 1, 0, "WARN", true, "new desc"));
        Map<String, Object> event = engine.getEvent(before.id());
        assertEquals("主机 CPU 过高", event.get("ruleName"), "历史事件保留触发时的规则名");
        assertEquals(">", event.get("compareOp"));
        assertEquals(80.0, event.get("thresholdValue"));
        assertEquals("CRITICAL", event.get("severity"));
        assertEquals("ACTIVE", event.get("status"));
        // 新规则定义下继续命中仍是同一活动事件，快照仍不因规则修改而变
        eval(hostSample("OK", 88.0), 3);
        Map<String, Object> after = engine.getEvent(before.id());
        assertEquals(88.0, after.get("lastValue"));
        assertEquals("主机 CPU 过高", after.get("ruleName"));
        assertEquals(1, store.countEvents());
    }

    @Test
    void changingRuleMetricResolvesActiveEventsSoNoOrphanActiveRemains() {
        eval(hostSample("OK", 85.0), 0);
        eval(hostSample("OK", 86.0), 1);
        eval(hostSample("OK", 87.0), 2);
        assertEquals(1, store.countActive());
        // P0-5：把启用中的规则 metric 从 CPU 改为内存 → 旧活动事件永远不会再被评估到，必须立即消警
        engine.updateRule(ruleId, new AlertRuleRequest("主机 CPU 过高", "HOST", "host.memory.usage_percent", ">", 80.0, 3,
            0, "CRITICAL", true, null));
        assertEquals(0, store.countActive(), "改指标后旧活动事件必须被 RESOLVED");
        AlertEvent resolved = store.listEvents(null, null, null, null, 10).get(0);
        assertEquals("RESOLVED", resolved.status());
        assertNotNull(resolved.resolvedAt());
        assertTrue(resolved.message() != null && resolved.message().contains("范围或指标"), resolved.message());
        // 原 CPU 样本不再命中新规则（新规则只评估 memory）
        eval(hostSample("OK", 99.0), 3);
        assertEquals(0, store.countActive(), "旧 CPU 指标不能触发已改为 memory 的规则");
        // 新的 memory 样本按新规则正常触发（证明规则仍可用）
        List<SampleInput> mem = List.of(new SampleInput("host.stat", "HOST", 1020L, "host.memory.usage_percent", 95.0,
            null, "%", "OK", null));
        eval(mem, 4);
        eval(mem, 5);
        eval(mem, 6);
        assertEquals(1, store.countActive(), "新指标连续 3 次命中后应重新产生一条 ACTIVE");
        assertEquals(2, store.countEvents(), "历史 RESOLVED 事件保留 + 新 ACTIVE 事件");
    }

    @Test
    void evaluateLocksEnabledRulesInAscendingIdOrderRegardlessOfSampleOrder() {
        long memRuleId = ((Number) engine.createRule(new AlertRuleRequest("主机内存过高", "HOST",
            "host.memory.usage_percent", ">", 80.0, 1, 0, "WARN", true, null)).get("id")).longValue();
        assertTrue(memRuleId > ruleId, "第二条规则 ID 更大");
        store.lockOrder.clear();
        // 样本顺序故意把高 ID 规则的指标放在前面：旧实现按样本顺序加锁（高→低），会产生 AB-BA 死锁。
        List<SampleInput> samples = List.of(
            new SampleInput("host.stat", "HOST", 1020L, "host.memory.usage_percent", 90.0, null, "%", "OK", null),
            new SampleInput("host.stat", "HOST", 1020L, "host.cpu.usage_percent", 85.0, null, "%", "OK", null));
        int evaluated = eval(samples, 0);
        assertEquals(2, evaluated);
        assertEquals(List.of(ruleId, memRuleId), store.lockOrder, "FOR UPDATE 必须按规则 ID 升序获取（全局固定顺序）");
        assertEquals(1, store.countActive(), "memory 规则 1 次即触发；cpu 规则需 3 次暂不触发");
    }

    // ============================================================ W2 告警平台语义

    @Test
    void configuredRuleOnlyEvaluatesItsBoundResource() {
        Map<String, Object> created = engine.createConfiguredRule(new AlertRuleRequest("配置规则·内存", "HOST",
            "host.memory.usage_percent", ">", 80.0, 1, 0, "WARN", true, "配置生成的规则"), 900L, 1020L, 7L);
        long configuredId = ((Number) created.get("id")).longValue();
        assertEquals(900L, ((Number) created.get("configId")).longValue());
        assertEquals(1020L, ((Number) created.get("targetResourceId")).longValue());
        assertEquals(7L, ((Number) created.get("templateRuleId")).longValue());
        // 同一指标的其它资源不能被这条配置生成的规则评估（targetResourceId=1020）
        engine.evaluate(List.of(new SampleInput("host.stat", "HOST", 1021L, "host.memory.usage_percent", 99.0,
            null, "%", "OK", null)), t0);
        assertEquals(0, store.countEvents(), "配置生成规则不得命中未绑定的资源");
        eval(memSample(91.0), 0);
        assertEquals(1, store.countEvents(), "绑定资源 1020 的单次命中应触发");
        assertEquals(1, store.countActive());
        assertEquals(1, engine.evaluate(memSample(92.0), t0.plusMinutes(1)), "第二次命中只评估绑定资源");
        assertEquals(1, store.countEvents(), "活动期间重复命中合并到同一事件");
        assertEquals(configuredId, store.listActiveEvents().get(0).ruleId());
    }

    private void forceStatus(long eventId, String status) {
        for (int i = 0; i < store.events.size(); i++) {
            AlertEvent e = store.events.get(i);
            if (e.id() == eventId) {
                if ("CLOSED".equals(status)) {
                    // 模拟 dispose 事务的副作用：人工关闭时登记 CLOSED 抑制。
                    store.insertCloseSuppression(store.nextId(), e.ruleId(), e.resourceType(), e.resourceId(),
                        e.id(), t0);
                }
                store.events.set(i, new AlertEvent(e.id(), e.ruleId(), e.resourceType(), e.resourceId(), status,
                    e.startedAt(), e.resolvedAt(), e.triggerValue(), e.lastValue(), e.consecutiveCount(),
                    e.lastEvaluatedAt(), e.message(), e.createdAt(), e.updatedAt(), e.ruleName(), e.targetType(),
                    e.metric(), e.compareOp(), e.thresholdValue(), e.severity(), e.durationSec(),
                    e.consecutiveTimes()));
                return;
            }
        }
    }

    @Test
    void acknowledgedIgnoredStayOpenAndClosedNeedsRecoveryBeforeNewEvent() {
        long singleHitRule = ((Number) engine.createRule(new AlertRuleRequest("W2 单次规则", "HOST",
            "host.memory.usage_percent", ">", 80.0, 1, 0, "WARN", true, null)).get("id")).longValue();
        eval(memSample(90.0), 0);
        AlertEvent first = store.listActiveEvents().get(0);
        assertEquals("ACTIVE", first.status());
        forceStatus(first.id(), "ACKNOWLEDGED");
        eval(memSample(91.0), 1);
        AlertEvent afterAck = store.findEvent(first.id());
        assertEquals("ACKNOWLEDGED", afterAck.status(), "ACKNOWLEDGED 后继续命中不得回退为 ACTIVE 或新建事件");
        forceStatus(first.id(), "IGNORED");
        eval(memSample(92.0), 2);
        assertEquals("IGNORED", store.findEvent(first.id()).status());
        assertEquals(1, store.countEvents(), "ACK/IGNORE 期间重复命中只更新同一事件");
        forceStatus(first.id(), "CLOSED");
        eval(memSample(93.0), 3);
        assertEquals("CLOSED", store.findEvent(first.id()).status(), "CLOSED 是终态，继续命中不得重新打开");
        assertEquals(1, store.countEvents());
        // 条件恢复：CLOSED 保持终态，但持久化连续计数清零
        eval(memSample(20.0), 4);
        assertEquals("CLOSED", store.findEvent(first.id()).status());
        assertEquals(0, store.findState(singleHitRule, "HOST", 1020L).consecutiveCount());
        // 恢复后的新一轮连续命中应产生新事件（不是永远静音）
        eval(memSample(94.0), 5);
        assertEquals(2, store.countEvents(), "恢复后新一轮命中应产生新的 ACTIVE 事件");
        AlertEvent newest = store.listActiveEvents().stream().filter(e -> e.id() != first.id()).findFirst().orElse(null);
        assertNotNull(newest);
        assertEquals("ACTIVE", newest.status());
        assertEquals(1, store.countActive());
    }

    @Test
    void errorOrNoDataAfterCloseDoesNotResetStreakOrCreateNewEvent() {
        long singleHitRule = ((Number) engine.createRule(new AlertRuleRequest("W2 缺失语义", "HOST",
            "host.memory.usage_percent", ">", 80.0, 1, 0, "WARN", true, null)).get("id")).longValue();
        eval(memSample(90.0), 0);
        AlertEvent first = store.listActiveEvents().get(0);
        forceStatus(first.id(), "CLOSED");
        // ERROR / NO_DATA 完全不计入评估：不清零、不新建、不恢复
        engine.evaluate(memSamples("ERROR", null), t0.plusMinutes(1));
        engine.evaluate(memSamples("NO_DATA", null), t0.plusMinutes(2));
        assertEquals("CLOSED", store.findEvent(first.id()).status());
        assertEquals(1, store.countEvents());
        assertEquals(1, store.findState(singleHitRule, "HOST", 1020L).consecutiveCount(),
            "ERROR/NO_DATA 不得清零连续计数");
        assertEquals(0, engine.evaluate(memSamples("ERROR", null), t0.plusMinutes(3)));
        assertEquals(1, store.countEvents());
    }

    private List<SampleInput> memSample(double value) {
        return memSamples("OK", value);
    }

    private List<SampleInput> memSamples(String status, Double value) {
        return List.of(new SampleInput("host.stat", "HOST", 1020L, "host.memory.usage_percent", value, null, "%",
            status, "ERROR".equals(status) ? "读取 /proc/meminfo 失败" : null));
    }

    // ==================================================== W2 审批整改 P0-1 回归

    @Test
    void closedSuppressionDoesNotBlockNewAlertForConsecutiveTimesThreeRule() {
        long rid = ((Number) engine.createRule(new AlertRuleRequest("W2 连续3次规则", "HOST",
            "host.memory.usage_percent", ">", 80.0, 3, 0, "WARN", true, null)).get("id")).longValue();
        eval(memSample(90.0), 0);
        eval(memSample(91.0), 1);
        eval(memSample(92.0), 2);
        assertEquals(1, store.countEvents(), "连续 3 次后触发首条事件");
        AlertEvent first = store.listActiveEvents().get(0);
        forceStatus(first.id(), "CLOSED");
        // 关闭后条件持续命中：抑制期间不新建
        eval(memSample(93.0), 3);
        eval(memSample(94.0), 4);
        eval(memSample(95.0), 5);
        assertEquals(1, store.countEvents(), "CLOSED 持续命中期间不得新建事件");
        assertEquals("CLOSED", store.findEvent(first.id()).status());
        // 条件恢复：清除抑制并清零计数
        eval(memSample(10.0), 6);
        assertNull(store.findCloseSuppression(rid, "HOST", 1020L));
        assertEquals(0, store.findState(rid, "HOST", 1020L).consecutiveCount());
        // 新一轮：第 1、2 次命中只计数，第 3 次才新建 ACTIVE（P0-1 关键：旧实现第 2 次后永远卡住）
        eval(memSample(96.0), 7);
        assertEquals(1, store.countEvents(), "新一轮第 1 次命中未达阈值");
        eval(memSample(97.0), 8);
        assertEquals(1, store.countEvents(), "新一轮第 2 次命中未达阈值（不得误更新 CLOSED）");
        eval(memSample(98.0), 9);
        assertEquals(2, store.countEvents(), "新一轮第 3 次命中应创建新 ACTIVE 事件");
        AlertEvent newest = store.listActiveEvents().stream().filter(e -> e.id() != first.id()).findFirst().orElse(null);
        assertNotNull(newest);
        assertEquals("ACTIVE", newest.status());
        assertEquals(3, newest.consecutiveCount());
        assertEquals("CLOSED", store.findEvent(first.id()).status(), "历史 CLOSED 事件不被改写");
    }

    @Test
    void closedSuppressionDoesNotBlockNewAlertForDurationRule() {
        long rid = ((Number) engine.createRule(new AlertRuleRequest("W2 持续120s规则", "HOST",
            "host.memory.usage_percent", ">", 80.0, 1, 120, "WARN", true, null)).get("id")).longValue();
        eval(memSample(90.0), 0);
        eval(memSample(91.0), 1);
        assertTrue(store.countActive() == 0 || store.countEvents() == 0, "持续时长未满 120s 不应触发");
        eval(memSample(92.0), 2);
        assertEquals(1, store.countEvents(), "持续 120s 后触发首条 ACTIVE");
        AlertEvent first = store.listActiveEvents().get(0);
        forceStatus(first.id(), "CLOSED");
        eval(memSample(93.0), 3);
        assertEquals(1, store.countEvents(), "CLOSED 抑制期间持续命中不新建");
        eval(memSample(10.0), 4);
        assertNull(store.findCloseSuppression(rid, "HOST", 1020L));
        // 新一轮：第 5 分钟首次命中重置 firstHitAt，第 6 分钟 elapsed=60 不够，第 7 分钟 120s → 新 ACTIVE
        eval(memSample(94.0), 5);
        assertEquals(1, store.countEvents());
        eval(memSample(95.0), 6);
        assertEquals(1, store.countEvents(), "新一轮持续时间未满仍不触发");
        eval(memSample(96.0), 7);
        assertEquals(2, store.countEvents(), "新一轮满足持续时长后应产生新 ACTIVE");
        assertEquals("CLOSED", store.findEvent(first.id()).status());
    }

    @Test
    void outOfOrderSampleDoesNotAdvanceStreakOrResolveActiveEvent() {
        long rid = ((Number) engine.createRule(new AlertRuleRequest("W2 乱序规则", "HOST",
            "host.memory.usage_percent", ">", 80.0, 2, 0, "WARN", true, null)).get("id")).longValue();
        eval(memSample(90.0), 10);
        eval(memSample(91.0), 11);
        assertEquals(1, store.countActive(), "正常时序两次命中触发");
        AlertEvent active = store.listActiveEvents().get(0);
        // 乱序（更早的）命中不得推进/触发重复事件，也不得改变 activity
        eval(memSample(95.0), 5);
        assertEquals(1, store.countEvents(), "乱序命中不得推进计数或产生新事件");
        assertEquals(11, store.findState(rid, "HOST", 1020L).lastEvaluatedAt().getMinute(), "乱序样本不得改写 lastEvaluatedAt");
        // 乱序的“正常”样本不得把活动事件误恢复
        eval(memSample(10.0), 6);
        assertEquals("ACTIVE", store.findEvent(active.id()).status(), "乱序非命中不得误恢复 ACTIVE");
        assertEquals(1, store.countActive());
    }

    // ------------------------------------------------------------------ R1.1 独立规则仅超级管理员可写

    @Test
    void operatorWithAlertManageCannotWriteIndependentRules() {
        PermissionService perms = login(false, List.of("OPERATOR"), "alert.manage", "alert.view");
        AlertEngine limited = newEngine(perms, permissionAudit);
        AlertRuleRequest req = new AlertRuleRequest("操作员独立规则", "HOST", "host.cpu.usage_percent", ">", 80.0, 3,
            0, "WARN", true, null);

        ApiException created = assertThrows(ApiException.class, () -> limited.createRule(req));
        assertEquals(HttpStatus.FORBIDDEN, created.status());
        ApiException updated = assertThrows(ApiException.class, () -> limited.updateRule(ruleId, req));
        assertEquals(HttpStatus.FORBIDDEN, updated.status());
        ApiException deleted = assertThrows(ApiException.class, () -> limited.deleteRule(ruleId));
        assertEquals(HttpStatus.FORBIDDEN, deleted.status());

        verify(permissionAudit, times(3)).denied(eq("alert.manage"), eq("PERMISSION"),
            eq("alert.manage:admin-only"), anyMap());
        assertEquals(1, store.listRules().size(), "被拒的写操作不得新增独立规则");
        assertEquals("主机 CPU 过高", store.findRule(ruleId).name(), "被拒的更新/删除不得改变现有独立规则");
    }

    @Test
    void customRoleWithAlertManageButNotSuperAdminCannotWriteIndependentRules() {
        PermissionService perms = login(false, List.of("ALERT_OPERATOR"), "alert.manage", "alert.view");
        AlertEngine limited = newEngine(perms, permissionAudit);
        AlertRuleRequest req = new AlertRuleRequest("自定义角色独立规则", "HOST", "host.cpu.usage_percent", ">", 80.0, 3,
            0, "WARN", true, null);

        assertThrows(ApiException.class, () -> limited.createRule(req));
        assertThrows(ApiException.class, () -> limited.updateRule(ruleId, req));
        assertThrows(ApiException.class, () -> limited.deleteRule(ruleId));

        verify(permissionAudit, times(3)).denied(eq("alert.manage"), eq("PERMISSION"),
            eq("alert.manage:admin-only"), anyMap());
        assertEquals(1, store.listRules().size());
        assertEquals("主机 CPU 过高", store.findRule(ruleId).name());
    }

    @Test
    void configuredRuleSyncForOperatorWithAlertManageStaysAllowed() {
        PermissionService perms = login(false, List.of("OPERATOR"), "alert.manage", "alert.view");
        AlertEngine limited = newEngine(perms, permissionAudit);
        Map<String, Object> created = limited.createConfiguredRule(new AlertRuleRequest("配置规则", "HOST",
            "host.cpu.usage_percent", ">", 80.0, 3, 0, "WARN", true, null), 77L, 1020L, 88L);
        assertEquals(77L, ((Number) created.get("configId")).longValue(), "配置生成规则仍走普通 alert.manage");
        long configuredId = ((Number) created.get("id")).longValue();
        Map<String, Object> updated = limited.updateConfiguredRule(configuredId, new AlertRuleRequest("配置规则-改",
            "HOST", "host.cpu.usage_percent", ">", 90.0, 3, 0, "WARN", true, null));
        assertEquals("配置规则-改", updated.get("name"));
        assertEquals(77L, ((Number) updated.get("configId")).longValue());
        verify(permissionAudit, never()).denied(anyString(), anyString(), any(), anyMap());
    }

    // ------------------------------------------------------------------ R1.4 告警可见性受资源域查看权限约束

    @Test
    void canViewEventHonorsDomainViewPermissionForHostAndDbEvents() {
        PermissionService perms = mock(PermissionService.class);
        when(perms.has("alert.view")).thenReturn(true);
        when(perms.has("host.view")).thenReturn(true);
        when(perms.has("db.view")).thenReturn(false);
        when(perms.isSuperAdmin()).thenReturn(false);
        when(perms.visibleHostIds()).thenReturn(Set.of(1020L));
        when(perms.visibleDbIds()).thenReturn(Set.of(88L));
        AgentStore agents = mock(AgentStore.class);
        when(agents.findHostById(1020L)).thenReturn(new Host(1020L, "agent-1", "host-a", "Linux", "10", "x86_64",
            4, 1024L, 2048L, "ONLINE", "10.0.0.1", null, null, t0, t0, t0, t0, t0));
        ConfigStore configs = mock(ConfigStore.class);
        PlatformTransactionManager txm = mock(PlatformTransactionManager.class);
        AlertEngine limited = new AlertEngine(store, agents, configs, new TimeService(new DemxProperties()), txm,
            perms, null);

        AlertEvent hostEv = new AlertEvent(1L, 500L, "HOST", 1020L, "ACTIVE", t0, null, 90.0, 90.0, 3, t0, "msg",
            t0, t0, "规则", "HOST", "host.cpu.usage_percent", ">", 80.0, "CRITICAL", 0, 3);
        AlertEvent dbEv = new AlertEvent(2L, 500L, "DB", 88L, "ACTIVE", t0, null, 90.0, 90.0, 3, t0, "msg",
            t0, t0, "规则", "DB", "db.tps", ">", 80.0, "CRITICAL", 0, 3);
        assertTrue(limited.canViewEvent(hostEv), "有 host.view + alert.view 可见 HOST 告警");
        assertFalse(limited.canViewEvent(dbEv), "无 db.view 时即使 DB 在授权范围内也不得展示 DB 告警");

        when(perms.has("host.view")).thenReturn(false);
        assertFalse(limited.canViewEvent(hostEv), "无 host.view 时不得展示 HOST 告警");
    }

    @Test
    void canViewEventWithNullPermissionsDoesNotNpe() {
        AlertEvent ev = new AlertEvent(1L, 500L, "DB", 88L, "ACTIVE", t0, null, 90.0, 90.0, 3, t0, "msg",
            t0, t0, "规则", "DB", "db.tps", ">", 80.0, "CRITICAL", 0, 3);
        assertTrue(engine.canViewEvent(ev));
    }

}
