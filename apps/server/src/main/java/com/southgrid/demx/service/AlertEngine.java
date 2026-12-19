package com.southgrid.demx.service;

import com.southgrid.demx.common.ApiException;
import com.southgrid.demx.common.TimeService;
import com.southgrid.demx.model.Models.AlertEvent;
import com.southgrid.demx.model.Models.AlertRule;
import com.southgrid.demx.model.Models.AlertRuleRequest;
import com.southgrid.demx.model.Models.AlertState;
import com.southgrid.demx.model.Models.DbInstance;
import com.southgrid.demx.model.Models.Host;
import com.southgrid.demx.model.Models.SampleInput;
import com.southgrid.demx.model.MetricCatalog;
import com.southgrid.demx.store.AgentStore;
import com.southgrid.demx.store.AlertStore;
import com.southgrid.demx.store.ConfigStore;
import java.util.Set;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 告警引擎（W1.5 加固版）。
 *
 * <ul>
 *   <li>规则 = 对象类型 + 指标 + 比较符 + 阈值 + 持续次数(+持续时间) + 级别；</li>
 *   <li>状态机（每个 rule × resource）：OK 样本命中连续计数；首次/未达 N 不产生事件；
 *     达到 N（且持续时长满足）创建一条 ACTIVE；活动期间重复命中只更新同一条事件（去重）；
 *     一次未命中 → 自动 RESOLVED 并清零连续计数；</li>
 *   <li>ERROR / NO_DATA 样本不参与评估：不新增事件、不推进连续计数、不解决已有事件；</li>
 *   <li>连续计数持久化在 ALERT_STATE，事件持久化在 ALERT_EVENT，平台重启后保留；</li>
 *   <li><b>W1.5 快照</b>：事件创建时固化规则名称/目标类型/指标/算子/阈值/级别/持续次数；之后规则修改
 *     或逻辑删除都不回写历史事件。规则删除为逻辑删除（DELETED_AT），并归档到 ALERT_RULE_ARCHIVE；</li>
 *   <li><b>W1.5 并发</b>：evaluate 由 {@link AgentService#report} 在样本入库事务提交后调用（独立新事务），
 *     本类不再使用 JVM {@code synchronized}。规则更新/删除与 evaluate 通过数据库行锁
 *     （ALERT_RULE 行的 {@code SELECT ... FOR UPDATE}）串行化；同一规则的评估更新也在该事务内完成，
 *     行锁持有到事务提交，保证单实例下不会出现双 ACTIVE 或读到半套规则。多节点分布式锁见 ADR，非 W1 阻断。</li>
 * </ul>
 */
@Service
public class AlertEngine {
    private static final Logger log = LoggerFactory.getLogger(AlertEngine.class);
    public static final Set<String> TARGET_TYPES = Set.of("HOST", "DB");
    public static final Set<String> COMPARE_OPS = Set.of(">", ">=", "<", "<=", "==", "!=");
    public static final Set<String> SEVERITIES = Set.of("CRITICAL", "WARN", "INFO");

    private final AlertStore alerts;
    private final AgentStore agents;
    private final ConfigStore configs;
    private final TimeService times;
    private final TransactionTemplate tx;
    /** W1 权限/审计（旧单测构造器为 null：不限制、不写审计）。 */
    private final PermissionService permissions;
    private final AuditService audit;

    public AlertEngine(AlertStore alerts, AgentStore agents, ConfigStore configs, TimeService times,
                       org.springframework.transaction.PlatformTransactionManager txManager) {
        this(alerts, agents, configs, times, txManager, null, null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public AlertEngine(AlertStore alerts, AgentStore agents, ConfigStore configs, TimeService times,
                       org.springframework.transaction.PlatformTransactionManager txManager,
                       PermissionService permissions, AuditService audit) {
        this.alerts = alerts;
        this.agents = agents;
        this.configs = configs;
        this.times = times;
        this.tx = new TransactionTemplate(txManager);
        this.permissions = permissions;
        this.audit = audit;
    }

    /** 当前用户是否有告警查看权限点（用于仪表盘在无 alert.view 时不请求告警事件）。 */
    public boolean canViewAlerts() {
        return permissions == null || permissions.has("alert.view");
    }

    private boolean canViewEvent(AlertEvent e) {
        if (permissions == null) {
            return true;
        }
        if (!permissions.has("alert.view")) {
            return false;
        }
        // 复审整改：已删除资源的历史事件仅超级管理员可读（即使受限用户仍持有旧的直授 ID，
        // 也不能通过无筛选列表/活动汇总看到已删资源的告警快照）。
        if (!permissions.isSuperAdmin() && !resourceExists(e.resourceType(), e.resourceId())) {
            return false;
        }
        if ("HOST".equals(e.resourceType())) {
            Set<Long> vis = permissions.visibleHostIds();
            return vis == null || vis.contains(e.resourceId());
        }
        if ("DB".equals(e.resourceType())) {
            Set<Long> vis = permissions.visibleDbIds();
            return vis == null || vis.contains(e.resourceId());
        }
        return false;
    }

    private void auditSuccess(String action, String resourceType, Object resourceId, Map<String, Object> detail) {
        if (audit != null) {
            audit.success(action, resourceType, resourceId, detail);
        }
    }

    // ------------------------------------------------------------------ rules CRUD

    public List<Map<String, Object>> listRules() {
        if (permissions != null) {
            permissions.require("alert.view");
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (AlertRule r : alerts.listRules()) {
            out.add(ruleMap(r));
        }
        return out;
    }

    public Map<String, Object> getRule(long id) {
        if (permissions != null) {
            permissions.require("alert.view");
        }
        AlertRule rule = alerts.findRule(id);
        if (rule == null) {
            throw ApiException.notFound("告警规则不存在: " + id);
        }
        return ruleMap(rule);
    }

    public Map<String, Object> ruleMap(AlertRule r) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", r.id());
        m.put("name", r.name());
        m.put("targetType", r.targetType());
        m.put("metric", r.metric());
        m.put("compareOp", r.compareOp());
        m.put("thresholdValue", r.thresholdValue());
        m.put("consecutiveTimes", r.consecutiveTimes());
        m.put("durationSec", r.durationSec());
        m.put("severity", r.severity());
        m.put("enabled", r.enabled());
        m.put("description", r.description());
        m.put("version", r.version());
        m.put("createdAt", times.iso(r.createdAt()));
        m.put("updatedAt", times.iso(r.updatedAt()));
        return m;
    }

    public Map<String, Object> createRule(AlertRuleRequest req) {
        if (permissions != null) {
            permissions.require("alert.manage");
        }
        LocalDateTime now = times.now();
        AlertRule rule = validate(req, null, now);
        long id = tx.execute(status -> {
            long newId = alerts.nextId();
            AlertRule saved = new AlertRule(newId, rule.name(), rule.targetType(), rule.metric(), rule.compareOp(),
                rule.thresholdValue(), rule.consecutiveTimes(), rule.durationSec(), rule.severity(), rule.enabled(),
                rule.description(), now, now, null, 1);
            alerts.insertRule(saved);
            return newId;
        });
        auditSuccess("alert.rule.create", "ALERT_RULE", id, ruleDetail(alerts.findRule(id)));
        return getRule(id);
    }

    /**
     * 规则更新：先对规则行加数据库行锁再校验/写入/清计数/关闭（若停用）。
     * 与 evaluate 的 lockEnabledRules 互斥，不会丢失并发写入的计数或读到半套规则。
     */
    public Map<String, Object> updateRule(long id, AlertRuleRequest req) {
        if (permissions != null) {
            permissions.require("alert.manage");
        }
        LocalDateTime now = times.now();
        tx.executeWithoutResult(status -> {
            AlertRule existing = alerts.lockRule(id);
            if (existing == null) {
                throw ApiException.notFound("告警规则不存在: " + id);
            }
            AlertRule rule = validate(req, existing, now);
            AlertRule saved = new AlertRule(id, rule.name(), rule.targetType(), rule.metric(), rule.compareOp(),
                rule.thresholdValue(), rule.consecutiveTimes(), rule.durationSec(), rule.severity(), rule.enabled(),
                rule.description(), existing.createdAt(), now, null, existing.version() + 1);
            alerts.updateRule(saved);
            // 规则定义已变：清空连续命中状态（旧计数对应旧阈值/持续次数）；已有活动事件继续保留，
            // 由下一次 OK 样本按新阈值决定继续命中（更新同一事件）或恢复（RESOLVED）。
            alerts.deleteStatesForRule(id);
            // W1 审批整改 P0-5：启用中的规则若更换适用范围/指标（targetType 或 metric），旧活动事件
            // 将永远无法被新规则评估到（也不会被下一次样本更新/恢复），必须立即消警，避免孤立 ACTIVE。
            boolean scopeChanged = !existing.targetType().equals(saved.targetType())
                || !existing.metric().equals(saved.metric());
            if (existing.enabled() && !saved.enabled()) {
                alerts.resolveActiveEventsForRule(id, now, "规则已停用，活动事件关闭");
            } else if (existing.enabled() && saved.enabled() && scopeChanged) {
                alerts.resolveActiveEventsForRule(id, now, "规则适用范围或指标已变更，活动事件关闭");
            }
        });
        auditSuccess("alert.rule.update", "ALERT_RULE", id, ruleDetail(alerts.findRule(id)));
        return getRule(id);
    }

    /** 逻辑删除规则：加行锁 → 归档 → 关闭活动事件 → 清计数 → 置 DELETED_AT；历史事件凭快照仍可读。 */
    public Map<String, Object> deleteRule(long id) {
        if (permissions != null) {
            permissions.require("alert.manage");
        }
        LocalDateTime now = times.now();
        tx.executeWithoutResult(status -> {
            AlertRule existing = alerts.lockRule(id);
            if (existing == null) {
                throw ApiException.notFound("告警规则不存在: " + id);
            }
            alerts.resolveActiveEventsForRule(id, now, "规则已删除，活动事件关闭");
            alerts.deleteStatesForRule(id);
            alerts.archiveRule(existing, now);
            alerts.softDeleteRule(id, now);
        });
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("deleted", true);
        resp.put("id", id);
        auditSuccess("alert.rule.delete", "ALERT_RULE", id, Map.of("softDeleted", true));
        return resp;
    }

    private static Map<String, Object> ruleDetail(AlertRule r) {
        Map<String, Object> m = new LinkedHashMap<>();
        if (r == null) {
            return m;
        }
        m.put("name", r.name());
        m.put("targetType", r.targetType());
        m.put("metric", r.metric());
        m.put("compareOp", r.compareOp());
        m.put("thresholdValue", r.thresholdValue());
        m.put("consecutiveTimes", r.consecutiveTimes());
        m.put("durationSec", r.durationSec());
        m.put("severity", r.severity());
        m.put("enabled", r.enabled());
        return m;
    }

    private AlertRule validate(AlertRuleRequest req, AlertRule existing, LocalDateTime now) {
        if (req == null) {
            throw ApiException.badRequest("请求体不能为空");
        }
        String name = trimToNull(req.name());
        if (name == null) {
            name = existing == null ? null : existing.name();
        }
        if (name == null) {
            throw ApiException.badRequest("规则名称 name 必填");
        }
        if (name.length() > 200) {
            throw ApiException.badRequest("规则名称不能超过 200 字符");
        }
        String targetType = upper(trimToNull(req.targetType()));
        if (targetType == null) {
            targetType = existing == null ? null : existing.targetType();
        }
        if (targetType == null || !TARGET_TYPES.contains(targetType)) {
            throw ApiException.badRequest("targetType 必须为 HOST 或 DB");
        }
        String metric = trimToNull(req.metric());
        if (metric == null) {
            metric = existing == null ? null : existing.metric();
        }
        String family = metric == null ? null : MetricCatalog.familyOf(metric);
        if (family == null) {
            throw ApiException.badRequest("未知指标: " + metric + "（允许的指标见 /api/metric-catalog）");
        }
        if ("HOST".equals(targetType) != family.startsWith("host.")) {
            throw ApiException.badRequest("指标 " + metric + " 与 targetType " + targetType + " 不匹配");
        }
        String op = trimToNull(req.compareOp());
        if (op == null) {
            op = existing == null ? null : existing.compareOp();
        }
        if (op == null || !COMPARE_OPS.contains(op)) {
            throw ApiException.badRequest("compareOp 必须为 >、>=、<、<=、==、!= 之一");
        }
        Double threshold = req.thresholdValue();
        if (threshold == null) {
            threshold = existing == null ? null : existing.thresholdValue();
        }
        if (threshold == null || !Double.isFinite(threshold)) {
            throw ApiException.badRequest("thresholdValue 必填且为有限数值");
        }
        int consecutive = req.consecutiveTimes() == null
            ? (existing == null ? 1 : existing.consecutiveTimes()) : req.consecutiveTimes();
        if (consecutive < 1 || consecutive > 1000) {
            throw ApiException.badRequest("consecutiveTimes 必须在 1-1000 之间");
        }
        int duration = req.durationSec() == null
            ? (existing == null ? 0 : existing.durationSec()) : req.durationSec();
        if (duration < 0 || duration > 86400) {
            throw ApiException.badRequest("durationSec 必须在 0-86400 之间");
        }
        String severity = upper(trimToNull(req.severity()));
        if (severity == null) {
            severity = existing == null ? "WARN" : existing.severity();
        }
        if (!SEVERITIES.contains(severity)) {
            throw ApiException.badRequest("severity 必须为 CRITICAL / WARN / INFO");
        }
        boolean enabled = req.enabled() == null ? (existing == null || existing.enabled()) : req.enabled();
        String description = req.description() == null
            ? (existing == null ? null : existing.description()) : trimToNull(req.description());
        if (description != null && description.length() > 500) {
            throw ApiException.badRequest("description 不能超过 500 字符");
        }
        return new AlertRule(existing == null ? 0 : existing.id(), name, targetType, metric, op, threshold,
            consecutive, duration, severity, enabled, description, existing == null ? now : existing.createdAt(), now,
            null, existing == null ? 0 : existing.version());
    }

    // ------------------------------------------------------------------ evaluation

    /**
     * 针对一次已入库批次中的样本评估所有启用规则。仅 OK 样本参与；ERROR/NO_DATA 完全忽略（状态机不动）。
     * 整个评估在一个独立事务中执行；对每条样本命中的规则行加 {@code FOR UPDATE} 行锁，
     * 锁持有到事务提交，从而与规则更新/删除的同一行锁串行化（取代旧的 JVM synchronized）。
     *
     * @return 参与评估的 OK 样本数（规则×样本）
     */
    public int evaluate(List<SampleInput> samples, LocalDateTime collectedAt) {
        if (samples == null || samples.isEmpty()) {
            return 0;
        }
        LocalDateTime evalAt = collectedAt == null ? times.now() : collectedAt;
        int[] evaluated = {0};
        tx.executeWithoutResult(status -> {
            // W1 审批整改 P0-5：不再按样本输入顺序逐条加锁（不同批次指标顺序交叉会产生 AB-BA 死锁）。
            // 先按 (resourceType, metric) 取候选启用规则，再严格按规则 ID 升序逐行 FOR UPDATE，
            // 所有评估事务按同一全局顺序取锁；锁定后以数据库最新版本为准（可能已被并发修改/删除）。
            java.util.TreeMap<Long, AlertRule> candidates = new java.util.TreeMap<>();
            java.util.Set<String> keys = new java.util.HashSet<>();
            for (SampleInput s : samples) {
                if (!"OK".equals(s.status()) || s.value() == null || s.resourceType() == null
                    || s.metric() == null) {
                    continue;
                }
                String key = s.resourceType() + "\u0000" + s.metric();
                if (!keys.add(key)) {
                    continue;
                }
                for (AlertRule candidate : alerts.findEnabledRules(s.resourceType(), s.metric())) {
                    candidates.putIfAbsent(candidate.id(), candidate);
                }
            }
            java.util.Map<String, List<AlertRule>> lockedByKey = new java.util.LinkedHashMap<>();
            for (Long ruleId : candidates.keySet()) {
                AlertRule locked = alerts.lockRule(ruleId);
                if (locked == null || !locked.enabled()) {
                    continue;
                }
                String key = locked.targetType() + "\u0000" + locked.metric();
                if (keys.contains(key)) {
                    lockedByKey.computeIfAbsent(key, k -> new ArrayList<>()).add(locked);
                }
            }
            for (SampleInput s : samples) {
                if (!"OK".equals(s.status()) || s.value() == null || s.resourceType() == null
                    || s.metric() == null) {
                    continue;
                }
                List<AlertRule> rules = lockedByKey.get(s.resourceType() + "\u0000" + s.metric());
                if (rules == null) {
                    continue;
                }
                for (AlertRule rule : rules) {
                    evaluateOne(rule, s.resourceType(), s.resourceId(), s.value(), evalAt);
                    evaluated[0]++;
                }
            }
        });
        return evaluated[0];
    }

    /**
     * W1 审批整改 P0-5：资源（主机/数据库实例）被删除前，在其删除事务内关闭该资源仍为 ACTIVE 的
     * 告警事件并清理该资源的全部 ALERT_STATE 行（不参与当前用户权限判定，由调用方已做删除权限校验）。
     */
    public void resolveActiveEventsForDeletedResource(String resourceType, long resourceId, String note) {
        LocalDateTime now = times.now();
        alerts.resolveActiveEventsForResource(resourceType, resourceId, now, note);
        alerts.deleteStatesForResource(resourceType, resourceId);
    }

    private void evaluateOne(AlertRule rule, String resourceType, long resourceId, double value,
                             LocalDateTime evalAt) {
        AlertState state = alerts.findState(rule.id(), resourceType, resourceId);
        AlertEvent active = alerts.findActiveEvent(rule.id(), resourceType, resourceId);
        LocalDateTime now = times.now();
        int oldCount = state == null ? 0 : state.consecutiveCount();
        LocalDateTime oldFirst = state == null ? null : state.firstHitAt();
        LocalDateTime oldLastEval = state == null ? null : state.lastEvaluatedAt();
        Double oldLastValue = state == null ? null : state.lastValue();
        long stateId = state == null ? alerts.nextId() : state.id();
        boolean hit = compare(value, rule.compareOp(), rule.thresholdValue());
        if (hit) {
            int count = oldCount + 1;
            LocalDateTime first = oldCount == 0 || oldFirst == null ? evalAt : oldFirst;
            long elapsed = first == null ? 0 : Math.max(0L, Duration.between(first, evalAt).getSeconds());
            boolean durationOk = rule.durationSec() <= 0 || elapsed >= rule.durationSec();
            AlertState newState = new AlertState(stateId, rule.id(), resourceType, resourceId, count, first, evalAt,
                value, now);
            if (state == null) {
                alerts.insertState(newState);
            } else {
                alerts.updateState(newState);
            }
            if (active == null) {
                if (count >= rule.consecutiveTimes() && durationOk) {
                    String msg = buildTriggerMessage(rule, resourceType, resourceId, value, count, elapsed);
                    AlertEvent created = new AlertEvent(alerts.nextId(), rule.id(), resourceType, resourceId, "ACTIVE",
                        evalAt, null, value, value, count, evalAt, msg, now, now).withSnapshots(rule);
                    alerts.insertEvent(created);
                    String subject = resourceLabel(resourceType, resourceId, true);
                    log.info("Alert triggered: ruleId={} rule={} resource={} value={} consecutive={}", rule.id(),
                        rule.name(), subject, value, count);
                }
            } else {
                // 重复命中合并到同一条 ACTIVE：不新建事件，只更新最后值/次数/最后评估时间；快照保持不变
                AlertEvent updated = new AlertEvent(active.id(), active.ruleId(), active.resourceType(),
                    active.resourceId(), "ACTIVE", active.startedAt(), null, active.triggerValue(), value, count,
                    evalAt, active.message(), active.createdAt(), now, active.ruleName(), active.targetType(),
                    active.metric(), active.compareOp(), active.thresholdValue(), active.severity(),
                    active.durationSec(), active.consecutiveTimes());
                alerts.updateEvent(updated);
            }
        } else {
            AlertState newState = new AlertState(stateId, rule.id(), resourceType, resourceId, 0, null, evalAt,
                value, now);
            if (state == null) {
                alerts.insertState(newState);
            } else {
                alerts.updateState(newState);
            }
            if (active != null) {
                String msg = active.message();
                String note = "已恢复正常：当前值 " + fmt(value) + " 不满足 " + rule.compareOp() + " " + fmt(rule.thresholdValue());
                msg = msg == null ? note : (msg.length() + note.length() + 1 > 1000 ? msg : msg + "；" + note);
                AlertEvent resolved = new AlertEvent(active.id(), active.ruleId(), active.resourceType(),
                    active.resourceId(), "RESOLVED", active.startedAt(), evalAt, active.triggerValue(), value, 0,
                    evalAt, msg, active.createdAt(), now, active.ruleName(), active.targetType(), active.metric(),
                    active.compareOp(), active.thresholdValue(), active.severity(), active.durationSec(),
                    active.consecutiveTimes());
                alerts.updateEvent(resolved);
                log.info("Alert resolved: ruleId={} resource={} value={} after={}s", rule.id(),
                    resourceType + ":" + resourceId, value, active.startedAt() == null ? 0
                        : Duration.between(active.startedAt(), evalAt).getSeconds());
            } else if (state != null && oldCount > 0) {
                log.debug("Alert streak reset: ruleId={} resource={} oldCount={} lastEval={} lastValue={}", rule.id(),
                    resourceType + ":" + resourceId, oldCount, oldLastEval, oldLastValue);
            }
        }
    }

    public static boolean compare(double value, String op, double threshold) {
        switch (op) {
            case ">":
                return value > threshold;
            case ">=":
                return value >= threshold;
            case "<":
                return value < threshold;
            case "<=":
                return value <= threshold;
            case "==":
                return Double.compare(value, threshold) == 0;
            case "!=":
                return Double.compare(value, threshold) != 0;
            default:
                return false;
        }
    }

    // ------------------------------------------------------------------ events

    public List<Map<String, Object>> listEvents(String status, Long ruleId, String resourceType, Long resourceId,
                                                Integer limit) {
        if (permissions != null) {
            if (resourceType != null && resourceId != null) {
                String rt = resourceType.trim().toUpperCase(Locale.ROOT);
                if (resourceExists(rt, resourceId)) {
                    permissions.require("alert.view", rt, resourceId);
                } else {
                    // 已删除资源的历史事件：仅超级管理员可按资源 ID 查询历史（资源存在性不再可用）。
                    permissions.require("alert.view");
                    if (!permissions.isSuperAdmin()) {
                        throw ApiException.forbidden("FORBIDDEN", "资源已不存在，只有管理员可查看其历史告警事件");
                    }
                }
            } else {
                permissions.require("alert.view");
            }
        }
        List<Map<String, Object>> out = new ArrayList<>();
        int n = limit == null ? 200 : limit;
        for (AlertEvent e : alerts.listEvents(status, ruleId, resourceType, resourceId, n)) {
            if (!canViewEvent(e)) {
                continue;
            }
            out.add(eventMap(e));
        }
        return out;
    }

    public Map<String, Object> getEvent(long id) {
        AlertEvent e = alerts.findEvent(id);
        if (e == null) {
            throw ApiException.notFound("告警事件不存在: " + id);
        }
        if (permissions != null) {
            // W1 审批整改 P0-5：资源（主机/DB）删除后其历史事件仍可被管理员读取（不因 hostExists/dbExists
            // 返回 404）；资源仍存在时保持原有的对象范围校验。
            if (resourceExists(e.resourceType(), e.resourceId())) {
                permissions.require("alert.view", e.resourceType(), e.resourceId());
            } else {
                permissions.require("alert.view");
                if (!permissions.isSuperAdmin()) {
                    throw ApiException.forbidden("FORBIDDEN", "资源已不存在，只有管理员可查看其历史告警事件");
                }
            }
        }
        return eventMap(e);
    }

    private boolean resourceExists(String resourceType, long resourceId) {
        if ("HOST".equals(resourceType)) {
            return agents.findHostById(resourceId) != null;
        }
        if ("DB".equals(resourceType)) {
            return configs.findDb(resourceId) != null;
        }
        return false;
    }

    /**
     * 事件视图：优先使用事件自身固化的规则快照；仅当旧内存测试替身没有快照时回退当前规则。
     * 逻辑删除后的规则仍能读到快照（与规则表无关），因此删除规则后 ruleName/metric/severity 不会变 null。
     */
    public Map<String, Object> eventMap(AlertEvent e) {
        boolean hasSnapshot = e.ruleName() != null || e.severity() != null || e.metric() != null;
        AlertRule rule = hasSnapshot ? null : alerts.findRule(e.ruleId());
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", e.id());
        m.put("ruleId", e.ruleId());
        m.put("ruleName", e.ruleName() != null ? e.ruleName() : (rule == null ? null : rule.name()));
        m.put("severity", e.severity() != null ? e.severity() : (rule == null ? null : rule.severity()));
        m.put("metric", e.metric() != null ? e.metric() : (rule == null ? null : rule.metric()));
        m.put("compareOp", e.compareOp() != null ? e.compareOp() : (rule == null ? null : rule.compareOp()));
        m.put("thresholdValue", e.thresholdValue() != null ? e.thresholdValue()
            : (rule == null ? null : rule.thresholdValue()));
        m.put("targetType", e.targetType() != null ? e.targetType() : (rule == null ? null : rule.targetType()));
        m.put("durationSec", e.durationSec() != null ? e.durationSec() : (rule == null ? null : rule.durationSec()));
        m.put("consecutiveTimes", e.consecutiveTimes() != null ? e.consecutiveTimes()
            : (rule == null ? null : rule.consecutiveTimes()));
        m.put("snapshot", hasSnapshot);
        m.put("ruleDeleted", e.ruleName() != null && e.ruleName().startsWith("规则已删除"));
        m.put("resourceType", e.resourceType());
        m.put("resourceId", e.resourceId());
        m.put("resourceName", resourceLabel(e.resourceType(), e.resourceId(), false));
        m.put("status", e.status());
        m.put("startedAt", times.iso(e.startedAt()));
        m.put("resolvedAt", times.iso(e.resolvedAt()));
        m.put("triggerValue", e.triggerValue());
        m.put("lastValue", e.lastValue());
        m.put("consecutiveCount", e.consecutiveCount());
        m.put("lastEvaluatedAt", times.iso(e.lastEvaluatedAt()));
        m.put("message", e.message());
        return m;
    }

    public int countActive(String resourceType, long resourceId) {
        int n = 0;
        for (AlertEvent e : alerts.listActiveEvents()) {
            if (e.resourceType().equals(resourceType) && e.resourceId() == resourceId && canViewEvent(e)) {
                n++;
            }
        }
        return n;
    }

    /** 活动事件按级别计数（严格按每条 ACTIVE 事件的规则级别快照）。 */
    public Map<String, Object> activeSummary() {
        Map<String, Object> summary = new LinkedHashMap<>();
        Map<String, Integer> bySeverity = new LinkedHashMap<>();
        bySeverity.put("CRITICAL", 0);
        bySeverity.put("WARN", 0);
        bySeverity.put("INFO", 0);
        int host = 0;
        int db = 0;
        int total = 0;
        for (AlertEvent ev : alerts.listActiveEvents()) {
            if (!canViewEvent(ev)) {
                continue;
            }
            if (permissions != null && !permissions.has("alert.view")) {
                continue;
            }
            total++;
            String sev = ev.severity();
            if (sev != null && bySeverity.containsKey(sev)) {
                bySeverity.put(sev, bySeverity.get(sev) + 1);
            }
            if ("HOST".equals(ev.resourceType())) {
                host++;
            } else if ("DB".equals(ev.resourceType())) {
                db++;
            }
        }
        summary.put("activeTotal", total);
        summary.put("bySeverity", bySeverity);
        summary.put("hostActive", host);
        summary.put("dbActive", db);
        return summary;
    }

    public String resourceLabel(String resourceType, long resourceId, boolean forLog) {
        if ("HOST".equals(resourceType)) {
            Host h = agents.findHostById(resourceId);
            if (h == null) {
                return "主机#" + resourceId;
            }
            return forLog ? "HOST[" + h.id() + "] " + h.name() : h.name();
        }
        if ("DB".equals(resourceType)) {
            DbInstance d = configs.findDb(resourceId);
            if (d == null) {
                return "数据库#" + resourceId;
            }
            return forLog ? "DB[" + d.id() + "] " + d.name() : d.name();
        }
        return resourceType + "#" + resourceId;
    }

    private String buildTriggerMessage(AlertRule rule, String resourceType, long resourceId, double value, int count,
                                       long elapsedSec) {
        String name = resourceLabel(resourceType, resourceId, false);
        StringBuilder sb = new StringBuilder();
        sb.append("对象 ").append(name).append(" 指标 ").append(rule.metric()).append(" 连续 ").append(count)
            .append(" 次满足 ").append(rule.compareOp()).append(" ").append(fmt(rule.thresholdValue()))
            .append("（首次触发值 ").append(fmt(value)).append("）");
        if (rule.durationSec() > 0) {
            sb.append("，已持续 ").append(elapsedSec).append("s（要求≥").append(rule.durationSec()).append("s）");
        }
        String m = sb.toString();
        return m.length() > 1000 ? m.substring(0, 1000) : m;
    }

    private static String fmt(double v) {
        if (v == Math.rint(v) && !Double.isInfinite(v) && Math.abs(v) < 1e15) {
            return Long.toString((long) v);
        }
        return Double.toString(v);
    }

    private static String trimToNull(String s) {
        return s == null || s.trim().isEmpty() ? null : s.trim();
    }

    private static String upper(String s) {
        return s == null ? null : s.toUpperCase(Locale.ROOT);
    }
}
