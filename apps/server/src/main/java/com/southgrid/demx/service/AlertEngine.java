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
import com.southgrid.demx.store.ProcessStore;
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
    public static final Set<String> TARGET_TYPES = Set.of("HOST", "DB", "PROCESS");
    public static final Set<String> COMPARE_OPS = Set.of(">", ">=", "<", "<=", "==", "!=");
    public static final Set<String> SEVERITIES = Set.of("CRITICAL", "WARN", "INFO");
    public static final Set<String> OPEN_STATUSES = Set.of("ACTIVE", "ACKNOWLEDGED", "IGNORED");

    private final AlertStore alerts;
    private final AgentStore agents;
    private final ConfigStore configs;
    private final TimeService times;
    private final TransactionTemplate tx;
    /** W1 权限/审计（旧单测构造器为 null：不限制、不写审计）。 */
    private final PermissionService permissions;
    private final AuditService audit;
    /** W2 可选依赖；旧单测构造器为 null（不处理 PROCESS/通知）。 */
    private ProcessStore processStore;
    private NotificationService notificationService;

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

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setProcessStore(ProcessStore processStore) {
        this.processStore = processStore;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setNotificationService(NotificationService notificationService) {
        this.notificationService = notificationService;
    }

    /** 当前用户是否有告警查看权限点（用于仪表盘在无 alert.view 时不请求告警事件）。 */
    public boolean canViewAlerts() {
        return permissions == null || permissions.has("alert.view");
    }

    private void notifyTransition(AlertEvent e, String transition, Long configId) {
        if (notificationService != null) {
            try {
                notificationService.enqueueForEvent(e, transition, configId);
            } catch (RuntimeException ex) {
                // 通知入队与评估同事务：异常必须向上抛出触发回滚（不能静默漏发）。
                throw ex;
            }
        }
    }

    /** W2：事件是否在当前用户可见范围内（对象授权 + alert.view）。通知记录/重试复用此判断。 */
    public boolean canViewEvent(AlertEvent e) {
        if (permissions == null) {
            return true;
        }
        if (!permissions.has("alert.view")) {
            return false;
        }
        // R1.4 / P1-19：告警可见性还受对应资源域查看权限约束——无 db.view 不展示 DB 维度告警数/名称，
        // 无 host.view 不展示 HOST/PROCESS 维度告警。否则 overview.databases.total=0 而 dbActive>0 自相矛盾。
        if ("HOST".equals(e.resourceType()) || "PROCESS".equals(e.resourceType())) {
            if (!permissions.has("host.view")) {
                return false;
            }
        } else if ("DB".equals(e.resourceType())) {
            if (!permissions.has("db.view")) {
                return false;
            }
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
        if ("PROCESS".equals(e.resourceType())) {
            Set<Long> vis = permissions.visibleProcessIds();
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
            // W2 审批整改 P0-3：配置生成规则绑定某个资源；只有能看该资源的用户才可见该规则。
            if (permissions != null && r.targetResourceId() != null
                && !permissions.canAccess("alert.view", r.targetType(), r.targetResourceId())) {
                continue;
            }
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
        if (permissions != null && rule.targetResourceId() != null) {
            permissions.require("alert.view", rule.targetType(), rule.targetResourceId());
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
        m.put("configId", r.configId());
        m.put("targetResourceId", r.targetResourceId());
        m.put("templateRuleId", r.templateRuleId());
        m.put("source", r.configId() == null ? "RULE" : "CONFIG");
        m.put("createdAt", times.iso(r.createdAt()));
        m.put("updatedAt", times.iso(r.updatedAt()));
        return m;
    }

    public Map<String, Object> createRule(AlertRuleRequest req) {
        return createRuleInternal(req, null, null, null);
    }

    /** W2.1：由告警配置生成/同步规则；对调用方仍按 alert.manage 校验。 */
    public Map<String, Object> createConfiguredRule(AlertRuleRequest req, long configId, long targetResourceId,
                                                     long templateRuleId) {
        return createRuleInternal(req, configId, targetResourceId, templateRuleId);
    }

    private Map<String, Object> createRuleInternal(AlertRuleRequest req, Long configId, Long targetResourceId,
                                                    Long templateRuleId) {
        if (permissions != null) {
            if (configId == null) {
                // R1.1：独立规则是全域生效配置，只持 alert.manage 的非超管角色不得新建。
                permissions.requireSuperAdmin("alert.manage");
            } else {
                // 告警配置生成的规则仍按既有 alert.manage 语义同步。
                permissions.require("alert.manage");
            }
        }
        LocalDateTime now = times.now();
        AlertRule rule = validate(req, null, now);
        long id = tx.execute(status -> {
            long newId = alerts.nextId();
            AlertRule saved = new AlertRule(newId, rule.name(), rule.targetType(), rule.metric(), rule.compareOp(),
                rule.thresholdValue(), rule.consecutiveTimes(), rule.durationSec(), rule.severity(), rule.enabled(),
                rule.description(), now, now, null, 1, configId, targetResourceId, templateRuleId);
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
        return updateRuleInternal(id, req, false);
    }

    /** W2：同步告警配置生成的规则（只允许配置同步内部调用；同样校验 alert.manage）。 */
    public Map<String, Object> updateConfiguredRule(long id, AlertRuleRequest req) {
        return updateRuleInternal(id, req, true);
    }

    private Map<String, Object> updateRuleInternal(long id, AlertRuleRequest req, boolean allowConfigured) {
        return updateRuleInternal(id, req, allowConfigured, true);
    }

    /**
     * W2 审批整改 P1-2：资源删除的级联清理（handleResourceDeleted → syncConfigRules）需要停用配置生成规则，
     * 但调用方只有 host.manage/db.manage，没有 alert.manage。只有服务内部级联路径使用，不暴露为 HTTP。
     */
    public Map<String, Object> updateConfiguredRuleInternal(long id, AlertRuleRequest req) {
        return updateRuleInternal(id, req, true, false);
    }

    private Map<String, Object> updateRuleInternal(long id, AlertRuleRequest req, boolean allowConfigured,
                                                    boolean checkPermission) {
        if (checkPermission && permissions != null) {
            permissions.require("alert.manage");
        }
        LocalDateTime now = times.now();
        tx.executeWithoutResult(status -> {
            AlertRule existing = alerts.lockRule(id);
            if (existing == null) {
                throw ApiException.notFound("告警规则不存在: " + id);
            }
            if (existing.configId() != null && !allowConfigured) {
                throw ApiException.conflict("CONFIG_RULE_READONLY",
                    "该规则由告警配置 #" + existing.configId() + " 管理，请通过告警配置修改或停用");
            }
            if (checkPermission && permissions != null && existing.configId() == null) {
                // R1.1：独立规则修改仅超级管理员可做；配置生成规则仍走现有配置同步路径。
                permissions.requireSuperAdmin("alert.manage");
            }
            AlertRule rule = validate(req, existing, now);
            AlertRule saved = new AlertRule(id, rule.name(), rule.targetType(), rule.metric(), rule.compareOp(),
                rule.thresholdValue(), rule.consecutiveTimes(), rule.durationSec(), rule.severity(), rule.enabled(),
                rule.description(), existing.createdAt(), now, null, existing.version() + 1, existing.configId(),
                existing.targetResourceId(), existing.templateRuleId());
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
        if (!checkPermission) {
            // 内部级联路径：调用方（资源删除）没有 alert.view，不能用 getRule 的可见性校验。
            AlertRule after = alerts.findRule(id);
            return after == null ? Map.of() : ruleMap(after);
        }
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
            if (existing.configId() != null) {
                throw ApiException.conflict("CONFIG_RULE_READONLY",
                    "该规则由告警配置 #" + existing.configId() + " 管理，请通过告警配置停用或删除");
            }
            if (permissions != null) {
                // R1.1：仅独立规则可经此路径删除，且必须超级管理员；配置规则仍为 409。
                permissions.requireSuperAdmin("alert.manage");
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
        m.put("configId", r.configId());
        m.put("targetResourceId", r.targetResourceId());
        m.put("templateRuleId", r.templateRuleId());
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
            throw ApiException.badRequest("targetType 必须为 HOST、DB 或 PROCESS");
        }
        String metric = trimToNull(req.metric());
        if (metric == null) {
            metric = existing == null ? null : existing.metric();
        }
        String family = metric == null ? null : MetricCatalog.familyOf(metric);
        if (family == null) {
            throw ApiException.badRequest("未知指标: " + metric + "（允许的指标见 /api/metric-catalog）");
        }
        if (!metricMatchesTarget(targetType, family)) {
            throw ApiException.badRequest("指标 " + metric + " 与 targetType " + targetType + " 不匹配");
        }
        // R2.1：纯文本指标（db.instance.mode/version、db.archive.mode）不能做阈值比较；db.instance.open 等布尔指标放行。
        if (!MetricCatalog.isNumeric(metric)) {
            throw ApiException.badRequest("指标不是数值指标（纯文本指标不能做阈值比较）: " + metric);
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
            null, existing == null ? 0 : existing.version(), existing == null ? null : existing.configId(),
            existing == null ? null : existing.targetResourceId(),
            existing == null ? null : existing.templateRuleId());
    }

    /** W2：指标族与 targetType 的固定映射。 */
    public static boolean metricMatchesTarget(String targetType, String family) {
        if (targetType == null || family == null) {
            return false;
        }
        switch (targetType) {
            case "HOST":
                return family.startsWith("host.");
            case "DB":
                return family.startsWith("db.");
            case "PROCESS":
                return family.startsWith("process.");
            default:
                return false;
        }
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
                    // W2.1：告警配置生成的规则只评估其绑定的资源；旧独立规则 targetResourceId=null 评估全部。
                    if (rule.targetResourceId() != null
                        && rule.targetResourceId().longValue() != s.resourceId().longValue()) {
                        continue;
                    }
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
        // R2.1：评估前复查目标资源是否仍存在（无权限判断）。资源已删除则不再写 ALERT_STATE / 建 ACTIVE 孤立事件。
        if (!resourceExists(resourceType, resourceId)) {
            log.debug("Skipping evaluation for deleted resource: ruleId={} resource={}", rule.id(),
                resourceType + ":" + resourceId);
            return;
        }
        AlertState state = alerts.findState(rule.id(), resourceType, resourceId);
        // W2 审批整改 P0-2：先锁规则（调用方已 FOR UPDATE）再锁事件行；处置路径同样先规则后事件。
        // CLOSED 不属于未结事件：其“持续命中不重复报警”的语义由 ALERT_CLOSE_SUPPRESSION 表达。
        AlertEvent active = alerts.lockActiveEvent(rule.id(), resourceType, resourceId);
        // W2 审批整改 P1 + R2.1：乱序/迟到样本不得推进连续计数，也不得把已有活动事件误恢复。
        // 同时看 state.lastEvaluatedAt 与 active.lastEvaluatedAt / startedAt：改规则清 state 后，
        // 仍在活动中的事件仍能挡住 300s 内的乱序正常样本（否则会用更早的 evalAt 解决事件甚至出现负时长）。
        LocalDateTime guardAt = state == null ? null : state.lastEvaluatedAt();
        if (active != null) {
            if (active.lastEvaluatedAt() != null && (guardAt == null || active.lastEvaluatedAt().isAfter(guardAt))) {
                guardAt = active.lastEvaluatedAt();
            }
            if (active.startedAt() != null && (guardAt == null || active.startedAt().isAfter(guardAt))) {
                guardAt = active.startedAt();
            }
        }
        if (guardAt != null && evalAt.isBefore(guardAt)) {
            log.debug("Out-of-order sample ignored: ruleId={} resource={} evalAt={} lastEval={}", rule.id(),
                resourceType + ":" + resourceId, evalAt, guardAt);
            return;
        }
        boolean closedSuppressed = alerts.findCloseSuppression(rule.id(), resourceType, resourceId) != null;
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
            if (closedSuppressed) {
                // 人工关闭后、条件尚未恢复：继续累计状态（供恢复判定与 duration 追踪），但不新建/不更新事件。
                log.debug("Closed alarm suppressed until recovery: ruleId={} resource={} value={} count={}",
                    rule.id(), resourceType + ":" + resourceId, value, count);
                return;
            }
            if (active == null) {
                if (count >= rule.consecutiveTimes() && durationOk) {
                    String msg = buildTriggerMessage(rule, resourceType, resourceId, value, count, elapsed);
                    AlertEvent created = new AlertEvent(alerts.nextId(), rule.id(), resourceType, resourceId, "ACTIVE",
                        evalAt, null, value, value, count, evalAt, msg, now, now).withSnapshots(rule);
                    alerts.insertEvent(created);
                    notifyTransition(created, "TRIGGER", rule.configId());
                    String subject = resourceLabel(resourceType, resourceId, true);
                    log.info("Alert triggered: ruleId={} rule={} resource={} value={} consecutive={}", rule.id(),
                        rule.name(), subject, value, count);
                }
            } else {
                // W2：同一未恢复事件（ACTIVE/ACKNOWLEDGED/IGNORED/CLOSED）继续命中只更新运行值，
                // 不新建 ACTIVE，也不回退人工处置状态；CLOSED 后在条件恢复前不会重新报警。
                String status = active.status();
                AlertEvent updated = new AlertEvent(active.id(), active.ruleId(), active.resourceType(),
                    active.resourceId(), status, active.startedAt(), active.resolvedAt(), active.triggerValue(), value,
                    count, evalAt, active.message(), active.createdAt(), now, active.ruleName(), active.targetType(),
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
            if (closedSuppressed) {
                // 条件恢复：清除抑制并清零连续计数；之后新一轮连续命中可正常产生新的 ACTIVE 事件。
                alerts.deleteCloseSuppression(rule.id(), resourceType, resourceId);
            }
            if (active != null) {
                String msg = active.message();
                String note = "已恢复正常：当前值 " + fmt(value) + " 不满足 " + rule.compareOp() + " " + fmt(rule.thresholdValue());
                msg = msg == null ? note : (msg.length() + note.length() + 1 > 1000 ? msg : msg + "；" + note);
                // R2.1：resolvedAt 取 max(evalAt, startedAt)，防乱序/时钟差异产生负时长。
                LocalDateTime resolvedAt = active.startedAt() != null && evalAt.isBefore(active.startedAt())
                    ? active.startedAt() : evalAt;
                AlertEvent resolved = new AlertEvent(active.id(), active.ruleId(), active.resourceType(),
                    active.resourceId(), "RESOLVED", active.startedAt(), resolvedAt, active.triggerValue(), value, 0,
                    evalAt, msg, active.createdAt(), now, active.ruleName(), active.targetType(), active.metric(),
                    active.compareOp(), active.thresholdValue(), active.severity(), active.durationSec(),
                    active.consecutiveTimes());
                alerts.updateEvent(resolved);
                notifyTransition(resolved, "RESOLVED", rule.configId());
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
        List<AlertEvent> loaded = alerts.listEvents(status, ruleId, resourceType, resourceId, n);
        Set<Long> deletedRules = alerts.deletedRuleIds(loaded.stream().map(AlertEvent::ruleId)
            .collect(java.util.stream.Collectors.toSet()));
        for (AlertEvent e : loaded) {
            if (!canViewEvent(e)) {
                continue;
            }
            out.add(eventMap(e, deletedRules));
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
        return eventMap(e, alerts.deletedRuleIds(Set.of(e.ruleId())));
    }

    private boolean resourceExists(String resourceType, long resourceId) {
        if ("HOST".equals(resourceType)) {
            return agents.findHostById(resourceId) != null;
        }
        if ("DB".equals(resourceType)) {
            return configs.findDb(resourceId) != null;
        }
        if ("PROCESS".equals(resourceType)) {
            return processStore != null && processStore.find(resourceId) != null;
        }
        return false;
    }

    /**
     * 事件视图：优先使用事件自身固化的规则快照；仅当旧内存测试替身没有快照时回退当前规则。
     * 逻辑删除后的规则仍能读到快照（与规则表无关），因此删除规则后 ruleName/metric/severity 不会变 null。
     */
    public Map<String, Object> eventMap(AlertEvent e) {
        return eventMap(e, alerts.deletedRuleIds(Set.of(e.ruleId())));
    }

    private Map<String, Object> eventMap(AlertEvent e, Set<Long> deletedRuleIds) {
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
        // R2.1：按 ALERT_RULE.DELETED_AT 的真状态判断，不再靠事件名称前缀；批量查询避免列表 N+1。
        m.put("ruleDeleted", deletedRuleIds != null && deletedRuleIds.contains(e.ruleId()));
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
        m.put("open", OPEN_STATUSES.contains(e.status()));
        m.put("acknowledgedAt", times.iso(e.acknowledgedAt()));
        m.put("acknowledgedBy", e.acknowledgedBy());
        m.put("ignoredAt", times.iso(e.ignoredAt()));
        m.put("ignoredBy", e.ignoredBy());
        m.put("closedAt", times.iso(e.closedAt()));
        m.put("closedBy", e.closedBy());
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
        int process = 0;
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
            } else if ("PROCESS".equals(ev.resourceType())) {
                process++;
            }
        }
        summary.put("activeTotal", total);
        summary.put("bySeverity", bySeverity);
        summary.put("hostActive", host);
        summary.put("dbActive", db);
        summary.put("processActive", process);
        return summary;
    }

    /**
     * R3.2 / P1-6：一次遍历活动事件按资源计数（与 {@link #countActive} 同样的可见性过滤），
     * 供 OverviewService 轻量批量聚合使用，避免对每台主机/库/进程各扫一遍全表。
     */
    public Map<String, Map<Long, Integer>> activeCountsByResource() {
        Map<String, Map<Long, Integer>> out = new LinkedHashMap<>();
        for (AlertEvent e : alerts.listActiveEvents()) {
            if (!canViewEvent(e)) {
                continue;
            }
            if (permissions != null && !permissions.has("alert.view")) {
                continue;
            }
            out.computeIfAbsent(e.resourceType(), k -> new LinkedHashMap<>())
                .merge(e.resourceId(), 1, Integer::sum);
        }
        return out;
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
        if ("PROCESS".equals(resourceType)) {
            com.southgrid.demx.model.W2Models.ProcessDef p = processStore == null ? null : processStore.find(resourceId);
            if (p == null) {
                return "进程#" + resourceId;
            }
            return forLog ? "PROCESS[" + p.id() + "] " + p.name() : p.name();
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