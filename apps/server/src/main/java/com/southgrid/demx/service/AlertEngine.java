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
 * W0-B 告警引擎（最小版）：
 *   - 规则 = 对象类型 + 指标 + 比较符 + 阈值 + 持续次数(+持续时间) + 级别；
 *   - 状态机（每个 rule × resource）：OK 样本命中连续计数；首次/未达 N 不产生事件；
 *     达到 N（且持续时长满足）创建一条 ACTIVE；活动期间重复命中只更新同一条事件（去重）；
 *     一次未命中 → 自动 RESOLVED 并清零连续计数；
 *   - ERROR / NO_DATA 样本不参与评估：不新增事件、不推进连续计数、不解决已有事件（采集失败不消警，无数据不误报）；
 *   - 连续计数持久化在 ALERT_STATE，事件持久化在 ALERT_EVENT，平台重启后保留；
 *   - evaluate 由上报入库同步调用（同一事务），且方法串行化，保证同一 rule×resource 只有一条 ACTIVE。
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

    public AlertEngine(AlertStore alerts, AgentStore agents, ConfigStore configs, TimeService times,
                       org.springframework.transaction.PlatformTransactionManager txManager) {
        this.alerts = alerts;
        this.agents = agents;
        this.configs = configs;
        this.times = times;
        this.tx = new TransactionTemplate(txManager);
    }

    // ------------------------------------------------------------------ rules CRUD

    public List<Map<String, Object>> listRules() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (AlertRule r : alerts.listRules()) {
            out.add(ruleMap(r));
        }
        return out;
    }

    public Map<String, Object> getRule(long id) {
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
        m.put("createdAt", times.iso(r.createdAt()));
        m.put("updatedAt", times.iso(r.updatedAt()));
        return m;
    }

    public Map<String, Object> createRule(AlertRuleRequest req) {
        LocalDateTime now = times.now();
        AlertRule rule = validate(req, null, now);
        long id = tx.execute(status -> {
            long newId = alerts.nextId();
            AlertRule saved = new AlertRule(newId, rule.name(), rule.targetType(), rule.metric(), rule.compareOp(),
                rule.thresholdValue(), rule.consecutiveTimes(), rule.durationSec(), rule.severity(), rule.enabled(),
                rule.description(), now, now);
            alerts.insertRule(saved);
            return newId;
        });
        return getRule(id);
    }

    public Map<String, Object> updateRule(long id, AlertRuleRequest req) {
        AlertRule existing = alerts.findRule(id);
        if (existing == null) {
            throw ApiException.notFound("告警规则不存在: " + id);
        }
        LocalDateTime now = times.now();
        AlertRule rule = validate(req, existing, now);
        tx.executeWithoutResult(status -> {
            AlertRule saved = new AlertRule(id, rule.name(), rule.targetType(), rule.metric(), rule.compareOp(),
                rule.thresholdValue(), rule.consecutiveTimes(), rule.durationSec(), rule.severity(), rule.enabled(),
                rule.description(), existing.createdAt(), now);
            alerts.updateRule(saved);
            // 规则定义已变：清空连续命中状态（旧计数对应旧阈值/持续次数）；已有活动事件继续保留，
            // 由下一次 OK 样本按新阈值决定继续命中（更新同一事件）或恢复（RESOLVED）。
            alerts.deleteStatesForRule(id);
            if (!saved.enabled() && existing.enabled()) {
                alerts.resolveActiveEventsForRule(id, now, "规则已停用，活动事件关闭");
            }
        });
        return getRule(id);
    }

    public Map<String, Object> deleteRule(long id) {
        AlertRule existing = alerts.findRule(id);
        if (existing == null) {
            throw ApiException.notFound("告警规则不存在: " + id);
        }
        LocalDateTime now = times.now();
        tx.executeWithoutResult(status -> {
            alerts.resolveActiveEventsForRule(id, now, "规则已删除，活动事件关闭");
            alerts.deleteStatesForRule(id);
            alerts.deleteRule(id);
        });
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("deleted", true);
        resp.put("id", id);
        return resp;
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
        if ("HOST".equals(targetType) != "host.stat".equals(family)) {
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
            consecutive, duration, severity, enabled, description, existing == null ? now : existing.createdAt(), now);
    }

    // ------------------------------------------------------------------ evaluation

    /**
     * 针对一次已入库批次中的样本评估所有启用规则。仅 OK 样本参与；ERROR/NO_DATA 完全忽略（状态机不动）。
     *
     * @return 参与评估的 OK 样本数
     */
    public synchronized int evaluate(List<SampleInput> samples, LocalDateTime collectedAt) {
        if (samples == null || samples.isEmpty()) {
            return 0;
        }
        LocalDateTime evalAt = collectedAt == null ? times.now() : collectedAt;
        int[] evaluated = {0};
        tx.executeWithoutResult(status -> {
            for (SampleInput s : samples) {
                if (!"OK".equals(s.status())) {
                    continue;
                }
                List<AlertRule> rules = alerts.findEnabledRules(s.resourceType(), s.metric());
                for (AlertRule rule : rules) {
                    if (s.value() == null) {
                        // 纯文本型 OK 指标（如 db.instance.mode）没有数值，无法与数值阈值比较，跳过
                        continue;
                    }
                    evaluateOne(rule, s.resourceType(), s.resourceId(), s.value(), evalAt);
                    evaluated[0]++;
                }
            }
        });
        return evaluated[0];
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
                        evalAt, null, value, value, count, evalAt, msg, now, now);
                    alerts.insertEvent(created);
                    String subject = resourceLabel(resourceType, resourceId, true);
                    log.info("Alert triggered: ruleId={} rule={} resource={} value={} consecutive={}", rule.id(),
                        rule.name(), subject, value, count);
                }
            } else {
                // 重复命中合并到同一条 ACTIVE：不新建事件，只更新最后值/次数/最后评估时间
                AlertEvent updated = new AlertEvent(active.id(), active.ruleId(), active.resourceType(),
                    active.resourceId(), "ACTIVE", active.startedAt(), null, active.triggerValue(), value, count,
                    evalAt, active.message(), active.createdAt(), now);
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
                    evalAt, msg, active.createdAt(), now);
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
        List<Map<String, Object>> out = new ArrayList<>();
        int n = limit == null ? 200 : limit;
        for (AlertEvent e : alerts.listEvents(status, ruleId, resourceType, resourceId, n)) {
            out.add(eventMap(e));
        }
        return out;
    }

    public Map<String, Object> getEvent(long id) {
        AlertEvent e = alerts.findEvent(id);
        if (e == null) {
            throw ApiException.notFound("告警事件不存在: " + id);
        }
        return eventMap(e);
    }

    public Map<String, Object> eventMap(AlertEvent e) {
        AlertRule rule = alerts.findRule(e.ruleId());
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", e.id());
        m.put("ruleId", e.ruleId());
        m.put("ruleName", rule == null ? null : rule.name());
        m.put("severity", rule == null ? null : rule.severity());
        m.put("metric", rule == null ? null : rule.metric());
        m.put("compareOp", rule == null ? null : rule.compareOp());
        m.put("thresholdValue", rule == null ? null : rule.thresholdValue());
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
            if (e.resourceType().equals(resourceType) && e.resourceId() == resourceId) {
                n++;
            }
        }
        return n;
    }

    /** 活动事件按级别计数（严格按每条 ACTIVE 事件的规则级别）。 */
    public Map<String, Object> activeSummary() {
        Map<String, Object> summary = new LinkedHashMap<>();
        Map<String, Integer> bySeverity = new LinkedHashMap<>();
        bySeverity.put("CRITICAL", 0);
        bySeverity.put("WARN", 0);
        bySeverity.put("INFO", 0);
        int host = 0;
        int db = 0;
        int total = 0;
        for (Map<String, Object> e : listEvents("ACTIVE", null, null, null, 500)) {
            total++;
            String sev = (String) e.get("severity");
            if (sev != null && bySeverity.containsKey(sev)) {
                bySeverity.put(sev, bySeverity.get(sev) + 1);
            }
            if ("HOST".equals(e.get("resourceType"))) {
                host++;
            } else if ("DB".equals(e.get("resourceType"))) {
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
