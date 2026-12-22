package com.southgrid.demx.service;

import com.southgrid.demx.common.ApiException;
import com.southgrid.demx.common.TimeService;
import com.southgrid.demx.model.MetricCatalog;
import com.southgrid.demx.model.Models.AlertEvent;
import com.southgrid.demx.model.Models.AlertRule;
import com.southgrid.demx.model.Models.AlertRuleRequest;
import com.southgrid.demx.model.Models.DbInstance;
import com.southgrid.demx.model.Models.Host;
import com.southgrid.demx.model.W2Models.AlertConfigRequest;
import com.southgrid.demx.model.W2Models.EventActionRequest;
import com.southgrid.demx.model.W2Models.ProcessDef;
import com.southgrid.demx.model.W2Models.SilenceRequest;
import com.southgrid.demx.model.W2Models.TemplateRequest;
import com.southgrid.demx.model.W2Models.TemplateRuleRequest;
import com.southgrid.demx.store.AgentStore;
import com.southgrid.demx.store.AlertPlatformStore;
import com.southgrid.demx.store.AlertPlatformStore.ActionRow;
import com.southgrid.demx.store.AlertPlatformStore.ConfigRow;
import com.southgrid.demx.store.AlertPlatformStore.SilenceRow;
import com.southgrid.demx.store.AlertPlatformStore.TemplateRow;
import com.southgrid.demx.store.AlertPlatformStore.TemplateRuleRow;
import com.southgrid.demx.store.AlertStore;
import com.southgrid.demx.store.ConfigStore;
import com.southgrid.demx.store.NotifyStore;
import com.southgrid.demx.store.ProcessStore;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * W2.1 告警平台服务：模板、告警配置（模板应用到具体资源）、静默、事件认领/忽略/关闭与处理记录。
 *
 * <p>配置绑定后生成 ALERT_RULE（CONFIG_ID/TARGET_RESOURCE_ID/TEMPLATE_RULE_ID），复用 W1.5
 * AlertEngine 的行锁、快照、重启不丢连续计数。模板规则不支持聚合窗口（windowSec 必须 0，
 * aggFunc 必须 last）——按计划 W2.2 P1 增量明确登记未完成，绝不谎称支持。旧独立规则保持不变。</p>
 */
@Service
public class AlertPlatformService {
    private final AlertPlatformStore store;
    private final AlertStore alertStore;
    private final AlertEngine alerts;
    private final NotifyStore notifyStore;
    private final NotificationService notifications;
    private final PermissionService permissions;
    private final AuditService audit;
    private final TimeService times;
    private final AgentStore agents;
    private final ConfigStore configs;
    private final ProcessStore processStore;
    private final TransactionTemplate tx;

    public AlertPlatformService(AlertPlatformStore store, AlertStore alertStore, AlertEngine alerts,
                                NotifyStore notifyStore, NotificationService notifications,
                                PermissionService permissions, AuditService audit, TimeService times,
                                AgentStore agents, ConfigStore configs, ProcessStore processStore,
                                org.springframework.transaction.PlatformTransactionManager txManager) {
        this.store = store;
        this.alertStore = alertStore;
        this.alerts = alerts;
        this.notifyStore = notifyStore;
        this.notifications = notifications;
        this.permissions = permissions;
        this.audit = audit;
        this.times = times;
        this.agents = agents;
        this.configs = configs;
        this.processStore = processStore;
        this.tx = new TransactionTemplate(txManager);
    }

    // ================================================================== templates

    public List<Map<String, Object>> listTemplates() {
        permissions.require("alert.view");
        List<Map<String, Object>> out = new ArrayList<>();
        for (TemplateRow t : store.listTemplates()) {
            out.add(templateView(t, true));
        }
        return out;
    }

    public Map<String, Object> getTemplate(long id) {
        permissions.require("alert.view");
        TemplateRow t = store.findTemplate(id);
        if (t == null) {
            throw ApiException.notFound("告警模板不存在: " + id);
        }
        return templateView(t, true);
    }

    public Map<String, Object> createTemplate(TemplateRequest req) {
        // W2 审批整改 P0-3：模板是全局治理对象，写操作仅超级管理员（与 W1 资源组/角色治理一致）。
        permissions.requireSuperAdmin("alert.manage");
        if (req == null) {
            throw ApiException.badRequest("请求体不能为空");
        }
        String name = trim(req.name());
        if (name == null || name.length() > 200) {
            throw ApiException.badRequest("模板名称必填且不超过 200 字符");
        }
        if (store.findTemplateByName(name) != null) {
            throw ApiException.conflict("TEMPLATE_NAME_CONFLICT", "告警模板名称已存在: " + name);
        }
        boolean enabled = req.enabled() == null || req.enabled();
        List<RuleValue> rules = validateRules(req.rules(), true);
        String desc = truncate(trim(req.description()), 1000);
        long[] idBox = new long[1];
        tx.executeWithoutResult(status -> {
            long id = store.nextId();
            idBox[0] = id;
            store.insertTemplate(id, name, desc, enabled, false, currentUserId(), times.now());
            insertRules(id, rules);
        });
        auditSuccess("alert.template.create", idBox[0], Map.of("name", name, "rules", rules.size()));
        return getTemplate(idBox[0]);
    }

    public Map<String, Object> updateTemplate(long id, TemplateRequest req) {
        permissions.requireSuperAdmin("alert.manage");
        if (req == null) {
            throw ApiException.badRequest("请求体不能为空");
        }
        tx.executeWithoutResult(status -> {
            TemplateRow existing = store.findTemplate(id);
            if (existing == null) {
                throw ApiException.notFound("告警模板不存在: " + id);
            }
            String name = req.name() == null ? existing.name() : trim(req.name());
            if (name == null || name.isBlank() || name.length() > 200) {
                throw ApiException.badRequest("模板名称必填且不超过 200 字符");
            }
            TemplateRow same = store.findTemplateByName(name);
            if (same != null && same.id() != id) {
                throw ApiException.conflict("TEMPLATE_NAME_CONFLICT", "告警模板名称已存在: " + name);
            }
            boolean enabled = req.enabled() == null ? existing.enabled() : req.enabled();
            String desc = req.description() == null ? existing.description() : truncate(trim(req.description()), 1000);
            store.updateTemplate(id, name, desc, enabled, times.now());
            if (req.rules() != null) {
                List<RuleValue> rules = validateRules(req.rules(), true);
                syncTemplateRules(id, rules);
            }
            // R2.1：先把该模板下所有配置生成的 ALERT_RULE 按全局 ID 升序一次预锁，
            // 再同步（消除与 AlertEngine.evaluate 的规则间 AB-BA 锁序）。
            prelockConfigRules(store.listConfigsByTemplate(id));
            // 模板/规则/启用态变化：把所有引用该模板的配置生成规则同步为最新定义。
            resyncConfigsOfTemplate(id);
        });
        auditSuccess("alert.template.update", id, Map.of("id", id));
        return getTemplate(id);
    }

    public Map<String, Object> copyTemplate(long id) {
        permissions.requireSuperAdmin("alert.manage");
        TemplateRow src = store.findTemplate(id);
        if (src == null) {
            throw ApiException.notFound("告警模板不存在: " + id);
        }
        String name = (src.name() + " 副本");
        if (name.length() > 200) {
            name = name.substring(0, 200);
        }
        String base = name;
        int n = 2;
        while (store.findTemplateByName(name) != null) {
            String suffix = " (" + n++ + ")";
            name = (base.length() + suffix.length() > 200 ? base.substring(0, 200 - suffix.length()) : base) + suffix;
        }
        List<TemplateRuleRequest> reqs = new ArrayList<>();
        for (TemplateRuleRow r : store.listTemplateRules(id)) {
            reqs.add(new TemplateRuleRequest(null, r.metric(), r.compareOp(), r.thresholdValue(), r.windowSec(),
                r.aggFunc(), r.consecutiveTimes(), r.durationSec(), r.severity(), r.enabled(), r.description()));
        }
        TemplateRequest req = new TemplateRequest(name, src.description(), src.enabled(), reqs);
        return createTemplate(req);
    }

    public Map<String, Object> deleteTemplate(long id) {
        permissions.requireSuperAdmin("alert.manage");
        TemplateRow existing = store.findTemplate(id);
        if (existing == null) {
            throw ApiException.notFound("告警模板不存在: " + id);
        }
        int used = store.countActiveConfigsByTemplate(id);
        if (used > 0) {
            throw ApiException.conflict("TEMPLATE_IN_USE", "模板仍被 " + used + " 个告警配置使用，请先删除相关配置");
        }
        store.softDeleteTemplate(id, times.now());
        auditSuccess("alert.template.delete", id, Map.of("name", existing.name()));
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("deleted", true);
        m.put("id", id);
        return m;
    }

    private Map<String, Object> templateView(TemplateRow t, boolean withRules) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", t.id());
        m.put("name", t.name());
        m.put("description", t.description());
        m.put("enabled", t.enabled());
        m.put("builtin", t.builtin());
        m.put("createdAt", times.iso(t.createdAt()));
        m.put("updatedAt", times.iso(t.updatedAt()));
        List<Map<String, Object>> rules = new ArrayList<>();
        if (withRules) {
            for (TemplateRuleRow r : store.listTemplateRules(t.id())) {
                rules.add(ruleView(r));
            }
        }
        m.put("rules", rules);
        m.put("ruleCount", rules.size());
        return m;
    }

    private Map<String, Object> ruleView(TemplateRuleRow r) {
        Map<String, Object> m = new LinkedHashMap<>();
        String family = MetricCatalog.familyOf(r.metric());
        m.put("id", r.id());
        m.put("seq", r.seq());
        m.put("metric", r.metric());
        m.put("targetType", family == null ? null : AlertEngine.metricMatchesTarget("HOST", family) ? "HOST"
            : AlertEngine.metricMatchesTarget("DB", family) ? "DB" : "PROCESS");
        m.put("compareOp", r.compareOp());
        m.put("thresholdValue", r.thresholdValue());
        m.put("windowSec", r.windowSec());
        m.put("aggFunc", r.aggFunc());
        m.put("consecutiveTimes", r.consecutiveTimes());
        m.put("durationSec", r.durationSec());
        m.put("severity", r.severity());
        m.put("enabled", r.enabled());
        m.put("description", r.description());
        return m;
    }

    private static final class RuleValue {
        Long id;
        String metric, op, severity, description, agg;
        double threshold;
        int window, consecutive, duration;
        boolean enabled;
    }

    /** W3 整改：导入 dry-run 复用的模板规则校验（不写库）。 */
    public void validateTemplateForImport(TemplateRequest req) {
        if (req == null) {
            throw ApiException.badRequest("请求体不能为空");
        }
        String name = trim(req.name());
        if (name == null || name.length() > 200) {
            throw ApiException.badRequest("模板名称必填且不超过 200 字符");
        }
        validateRules(req.rules(), true);
    }

    private List<RuleValue> validateRules(List<TemplateRuleRequest> reqs, boolean requireNonEmpty) {
        if (reqs == null || reqs.isEmpty()) {
            if (requireNonEmpty) {
                throw ApiException.badRequest("模板至少需要一条规则");
            }
            return List.of();
        }
        if (reqs.size() > 100) {
            throw ApiException.badRequest("模板规则最多 100 条");
        }
        List<RuleValue> out = new ArrayList<>();
        for (int i = 0; i < reqs.size(); i++) {
            TemplateRuleRequest r = reqs.get(i);
            if (r == null) {
                throw ApiException.badRequest("rules[" + i + "] 不能为空");
            }
            String metric = trim(r.metric());
            String family = metric == null ? null : MetricCatalog.familyOf(metric);
            if (family == null) {
                throw ApiException.badRequest("rules[" + i + "].metric 未知: " + metric);
            }
            if (!MetricCatalog.isNumeric(metric)) {
                // R2.1：按 MetricCatalog 明确数值/布尔 vs 纯文本（db.instance.open 等布尔指标放行）
                throw ApiException.badRequest("rules[" + i + "].metric 不是数值指标: " + metric);
            }
            int window = r.windowSec() == null ? 0 : r.windowSec();
            String agg = r.aggFunc() == null || r.aggFunc().isBlank() ? "last"
                : r.aggFunc().trim().toLowerCase(Locale.ROOT);
            if (window != 0 || !"last".equals(agg)) {
                throw ApiException.badRequest("WINDOW_AGG_UNSUPPORTED",
                    "W2 仅评估单样本 last；窗口聚合/复合条件为 P1 增量，当前 windowSec 必须为 0 且 aggFunc=last");
            }
            String op = trim(r.compareOp());
            if (op == null || !AlertEngine.COMPARE_OPS.contains(op)) {
                throw ApiException.badRequest("rules[" + i + "].compareOp 非法");
            }
            if (r.thresholdValue() == null || !Double.isFinite(r.thresholdValue())) {
                throw ApiException.badRequest("rules[" + i + "].thresholdValue 必须为有限数值");
            }
            int consecutive = r.consecutiveTimes() == null ? 1 : r.consecutiveTimes();
            int duration = r.durationSec() == null ? 0 : r.durationSec();
            if (consecutive < 1 || consecutive > 1000) {
                throw ApiException.badRequest("rules[" + i + "].consecutiveTimes 必须在 1-1000");
            }
            if (duration < 0 || duration > 86400) {
                throw ApiException.badRequest("rules[" + i + "].durationSec 必须在 0-86400");
            }
            String sev = r.severity() == null ? "WARN" : r.severity().trim().toUpperCase(Locale.ROOT);
            if (!AlertEngine.SEVERITIES.contains(sev)) {
                throw ApiException.badRequest("rules[" + i + "].severity 必须为 CRITICAL/WARN/INFO");
            }
            String desc = truncate(trim(r.description()), 500);
            RuleValue v = new RuleValue();
            v.id = r.id();
            v.metric = metric;
            v.op = op;
            v.threshold = r.thresholdValue();
            v.window = 0;
            v.agg = "last";
            v.consecutive = consecutive;
            v.duration = duration;
            v.severity = sev;
            v.description = desc;
            v.enabled = r.enabled() == null || r.enabled();
            out.add(v);
        }
        return out;
    }

    private void insertRules(long templateId, List<RuleValue> rules) {
        int i = 0;
        for (RuleValue r : rules) {
            store.insertTemplateRule(store.nextId(), templateId, i++, r.metric, r.op, r.threshold, r.window,
                r.agg, r.consecutive, r.duration, r.severity, r.enabled, r.description);
        }
    }

    /**
     * W2 审批整改 P0-6：编辑模板时按规则 ID 就地同步 —— 保留的规则沿用原 TEMPLATE_RULE_ID
     * （配置生成的 ALERT_RULE 依旧按 TEMPLATE_RULE_ID 匹配，不会全部被停用而误关活动事件），
     * 仅删除请求中移除的规则、仅插入新增规则；seq 按请求顺序重排。
     */
    private void syncTemplateRules(long templateId, List<RuleValue> rules) {
        List<TemplateRuleRow> existing = store.listTemplateRules(templateId);
        Set<Long> existingIds = new HashSet<>();
        for (TemplateRuleRow row : existing) {
            existingIds.add(row.id());
        }
        Set<Long> kept = new HashSet<>();
        int seq = 0;
        for (RuleValue r : rules) {
            if (r.id != null) {
                if (!existingIds.contains(r.id)) {
                    throw ApiException.badRequest("rules[" + seq + "].id 不属于本模板: " + r.id);
                }
                if (!kept.add(r.id)) {
                    throw ApiException.badRequest("rules 中重复的规则 id: " + r.id);
                }
                store.updateTemplateRule(r.id, seq, r.metric, r.op, r.threshold, 0, "last", r.consecutive,
                    r.duration, r.severity, r.enabled, r.description);
            } else {
                long nid = store.nextId();
                store.insertTemplateRule(nid, templateId, seq, r.metric, r.op, r.threshold, 0, "last",
                    r.consecutive, r.duration, r.severity, r.enabled, r.description);
                kept.add(nid);
            }
            seq++;
        }
        for (TemplateRuleRow row : existing) {
            if (!kept.contains(row.id())) {
                store.deleteTemplateRule(row.id());
            }
        }
    }

    // ================================================================== configs

    public List<Map<String, Object>> listConfigs() {
        permissions.require("alert.view");
        List<Map<String, Object>> out = new ArrayList<>();
        for (ConfigRow c : store.listConfigs()) {
            if (!canSeeTarget(c.targetType(), c.targetId())) {
                continue;
            }
            out.add(configView(c));
        }
        return out;
    }

    public Map<String, Object> getConfig(long id) {
        permissions.require("alert.view");
        ConfigRow c = store.findConfig(id);
        if (c == null) {
            throw ApiException.notFound("告警配置不存在: " + id);
        }
        permissions.require("alert.view", c.targetType(), c.targetId());
        return configView(c);
    }

    public Map<String, Object> createConfig(AlertConfigRequest req) {
        permissions.require("alert.manage");
        if (req == null) {
            throw ApiException.badRequest("请求体不能为空");
        }
        String name = trim(req.name());
        if (name == null || name.length() > 200) {
            throw ApiException.badRequest("告警配置名称必填且不超过 200 字符");
        }
        if (store.findConfigByName(name) != null) {
            throw ApiException.conflict("CONFIG_NAME_CONFLICT", "告警配置名称已存在: " + name);
        }
        if (req.templateId() == null) {
            throw ApiException.badRequest("templateId 必填");
        }
        TemplateRow template = store.findTemplate(req.templateId());
        if (template == null) {
            throw ApiException.notFound("告警模板不存在: " + req.templateId());
        }
        String type = upper(req.targetType());
        if (!AlertEngine.TARGET_TYPES.contains(type)) {
            throw ApiException.badRequest("targetType 必须为 HOST、DB 或 PROCESS");
        }
        if (req.targetId() == null) {
            throw ApiException.badRequest("targetId 必填");
        }
        requireTargetExists(type, req.targetId());
        permissions.require("alert.view", type, req.targetId());
        boolean enabled = req.enabled() == null || req.enabled();
        List<Long> channels = normalizeChannelIds(req.channelIds());
        if (enabled) {
            requireMatchingRule(template.id(), type);
        }
        long[] box = new long[1];
        tx.executeWithoutResult(status -> {
            long id = store.nextId();
            box[0] = id;
            store.insertConfig(id, name, truncate(trim(req.description()), 1000), template.id(), type,
                req.targetId(), enabled, currentUserIdOrNull(), times.now());
            notifyStore.replaceConfigChannels(id, channels, times.now());
            ConfigRow saved = store.findConfig(id);
            syncConfigRules(saved);
        });
        auditSuccess("alert.config.create", box[0], Map.of("name", name, "templateId", template.id(),
            "targetType", type, "targetId", req.targetId()));
        return getConfig(box[0]);
    }

    public Map<String, Object> updateConfig(long id, AlertConfigRequest req) {
        permissions.require("alert.manage");
        if (req == null) {
            throw ApiException.badRequest("请求体不能为空");
        }
        tx.executeWithoutResult(status -> {
            ConfigRow existing = store.findConfig(id);
            if (existing == null) {
                throw ApiException.notFound("告警配置不存在: " + id);
            }
            permissions.require("alert.view", existing.targetType(), existing.targetId());
            String name = req.name() == null ? existing.name() : trim(req.name());
            if (name == null || name.isBlank() || name.length() > 200) {
                throw ApiException.badRequest("告警配置名称必填且不超过 200 字符");
            }
            ConfigRow same = store.findConfigByName(name);
            if (same != null && same.id() != id) {
                throw ApiException.conflict("CONFIG_NAME_CONFLICT", "告警配置名称已存在: " + name);
            }
            long templateId = req.templateId() == null ? existing.templateId() : req.templateId();
            TemplateRow template = store.findTemplate(templateId);
            if (template == null) {
                throw ApiException.notFound("告警模板不存在: " + templateId);
            }
            String type = req.targetType() == null ? existing.targetType() : upper(req.targetType());
            long targetId = req.targetId() == null ? existing.targetId() : req.targetId();
            if (!AlertEngine.TARGET_TYPES.contains(type)) {
                throw ApiException.badRequest("targetType 必须为 HOST、DB 或 PROCESS");
            }
            if (type.equals(existing.targetType()) && targetId != existing.targetId()) {
                requireTargetExists(type, targetId);
                permissions.require("alert.view", type, targetId);
            } else if (!type.equals(existing.targetType())) {
                requireTargetExists(type, targetId);
                permissions.require("alert.view", type, targetId);
            } else {
                requireTargetExists(type, targetId);
            }
            boolean enabled = req.enabled() == null ? existing.enabled() : req.enabled();
            if (enabled) {
                requireMatchingRule(templateId, type);
            }
            String desc = req.description() == null ? existing.description() : truncate(trim(req.description()), 1000);
            store.updateConfig(id, name, desc, templateId, type, targetId, enabled, times.now());
            if (req.channelIds() != null) {
                notifyStore.replaceConfigChannels(id, normalizeChannelIds(req.channelIds()), times.now());
            }
            syncConfigRules(store.findConfig(id));
        });
        auditSuccess("alert.config.update", id, Map.of("id", id));
        return getConfig(id);
    }

    public Map<String, Object> deleteConfig(long id) {
        permissions.require("alert.manage");
        ConfigRow existing = store.findConfig(id);
        if (existing == null) {
            throw ApiException.notFound("告警配置不存在: " + id);
        }
        permissions.require("alert.view", existing.targetType(), existing.targetId());
        tx.executeWithoutResult(status -> {
            LocalDateTime now = times.now();
            store.softDeleteConfig(id, now);
            ConfigRow disabled = new ConfigRow(id, existing.name(), existing.description(), existing.templateId(),
                existing.targetType(), existing.targetId(), false, existing.createdBy(), existing.createdAt(), now);
            syncConfigRules(disabled);
            notifyStore.replaceConfigChannels(id, List.of(), now);
        });
        auditSuccess("alert.config.delete", id, Map.of("name", existing.name()));
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("deleted", true);
        m.put("id", id);
        return m;
    }

    private List<Long> normalizeChannelIds(List<Long> ids) {
        if (ids == null) {
            return List.of();
        }
        Set<Long> out = new LinkedHashSet<>();
        for (Long id : ids) {
            if (id == null) {
                continue;
            }
            if (notifyStore.findChannel(id) == null) {
                throw ApiException.badRequest("通知渠道不存在: " + id);
            }
            out.add(id);
        }
        return new ArrayList<>(out);
    }

    private void requireMatchingRule(long templateId, String type) {
        boolean any = false;
        for (TemplateRuleRow r : store.listTemplateRules(templateId)) {
            if (r.enabled() && AlertEngine.metricMatchesTarget(type, MetricCatalog.familyOf(r.metric()))) {
                any = true;
                break;
            }
        }
        if (!any) {
            throw ApiException.badRequest("TEMPLATE_NO_MATCHING_RULE", "模板中没有适用于目标类型 " + type + " 的启用规则");
        }
    }

    private void requireTargetExists(String type, long id) {
        switch (type) {
            case "HOST" -> {
                if (agents.findHostById(id) == null) {
                    throw ApiException.notFound("主机不存在: " + id);
                }
            }
            case "DB" -> {
                if (configs.findDb(id) == null) {
                    throw ApiException.notFound("数据库实例不存在: " + id);
                }
            }
            case "PROCESS" -> {
                if (processStore.find(id) == null) {
                    throw ApiException.notFound("受管进程不存在: " + id);
                }
            }
            default -> throw ApiException.badRequest("targetType 必须为 HOST、DB 或 PROCESS");
        }
    }

    private boolean canSeeTarget(String type, long id) {
        return permissions.canAccess("alert.view", type, id);
    }

    private String targetName(String type, long id) {
        switch (type) {
            case "HOST":
                Host h = agents.findHostById(id);
                return h == null ? "主机#" + id : h.name();
            case "DB":
                DbInstance d = configs.findDb(id);
                return d == null ? "数据库#" + id : d.name();
            case "PROCESS":
                ProcessDef p = processStore.find(id);
                return p == null ? "进程#" + id : p.name();
            default:
                return type + "#" + id;
        }
    }

    private Map<String, Object> configView(ConfigRow c) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", c.id());
        m.put("name", c.name());
        m.put("description", c.description());
        m.put("templateId", c.templateId());
        TemplateRow t = store.findTemplate(c.templateId());
        m.put("templateName", t == null ? null : t.name());
        m.put("targetType", c.targetType());
        m.put("targetId", c.targetId());
        m.put("targetName", targetName(c.targetType(), c.targetId()));
        m.put("enabled", c.enabled());
        m.put("channelIds", notifyStore.channelIdsForConfig(c.id()));
        m.put("createdBy", c.createdBy());
        m.put("createdAt", times.iso(c.createdAt()));
        m.put("updatedAt", times.iso(c.updatedAt()));
        int generated = 0;
        for (AlertRule r : alertStore.listRulesByConfig(c.id())) {
            if (r.enabled()) {
                generated++;
            }
        }
        m.put("generatedRuleCount", generated);
        return m;
    }

    /**
     * 同步配置生成规则：
     *   - 模板/配置/模板规则任一停用 -> 该配置全部生成规则停用（AlertEngine.updateConfiguredRule 把活动事件 RESOLVED）；
     *   - 按 (TEMPLATE_RULE_ID, TARGET_RESOURCE_ID) 匹配：缺的新建，定义变化更新（清连续计数），不再需要的停用；
     *   - 删除模板规则/删配置均走“停用不硬删”，历史事件通过 ALERT_EVENT 快照仍完整可读。
     */
    private void syncConfigRules(ConfigRow cfg) {
        syncConfigRules(cfg, false);
    }

    /**
     * @param internalCascade 资源删除级联路径（调用方只有 host.manage/db.manage，没有 alert.manage）：
     *                        只是停用被删除资源配置所生成的规则，使用 AlertEngine 的内部同步入口。
     */
    private void syncConfigRules(ConfigRow cfg, boolean internalCascade) {
        // R2.1：多规则配置也先按全局 ID 升序预锁（在事务内）；多配置入口已先整体预锁，这里是幂等的再确认。
        prelockConfigRules(List.of(cfg));
        TemplateRow template = store.findTemplate(cfg.templateId());
        List<TemplateRuleRow> trules = template == null ? List.of() : store.listTemplateRules(template.id());
        Map<String, TemplateRuleRow> desired = new LinkedHashMap<>();
        if (cfg.enabled() && template != null && template.enabled()) {
            for (TemplateRuleRow r : trules) {
                if (!r.enabled()) {
                    continue;
                }
                String family = MetricCatalog.familyOf(r.metric());
                if (!AlertEngine.metricMatchesTarget(cfg.targetType(), family)) {
                    continue;
                }
                desired.put(r.id() + "|" + cfg.targetId(), r);
            }
        }
        List<AlertRule> existing = alertStore.listRulesByConfig(cfg.id());
        Set<Long> handled = new LinkedHashSet<>();
        for (AlertRule ex : existing) {
            String key = ex.templateRuleId() + "|" + ex.targetResourceId();
            TemplateRuleRow want = desired.get(key);
            if (want == null) {
                if (ex.enabled()) {
                    if (internalCascade) {
                        alerts.updateConfiguredRuleInternal(ex.id(), requestFromExisting(ex, false));
                    } else {
                        alerts.updateConfiguredRule(ex.id(), requestFromExisting(ex, false));
                    }
                }
                continue;
            }
            handled.add(want.id());
            AlertRuleRequest req = requestFromTemplate(cfg, template, want);
            if (differs(ex, req, cfg.targetId(), want.id())) {
                if (internalCascade) {
                    alerts.updateConfiguredRuleInternal(ex.id(), req);
                } else {
                    alerts.updateConfiguredRule(ex.id(), req);
                }
            }
        }
        for (TemplateRuleRow want : desired.values()) {
            if (handled.contains(want.id())) {
                continue;
            }
            if (existing.stream().anyMatch(e -> want.id() == e.templateRuleId() && cfg.targetId() == e.targetResourceId())) {
                continue;
            }
            alerts.createConfiguredRule(requestFromTemplate(cfg, template, want), cfg.id(), cfg.targetId(), want.id());
        }
    }

    private void resyncConfigsOfTemplate(long templateId) {
        for (ConfigRow c : store.listConfigsByTemplate(templateId)) {
            syncConfigRules(c);
        }
    }

    /**
     * R2.1：同一事务内会触及多个配置生成规则的所有入口统一先按 ALERT_RULE.ID 全局升序 FOR UPDATE 预锁。
     * AlertEngine.evaluate 也按规则 ID 升序加锁，因此不会出现规则间 AB-BA 死锁；已删除规则 lockRule 返回 null 跳过。
     */
    private void prelockConfigRules(List<ConfigRow> cfgs) {
        if (cfgs == null || cfgs.isEmpty()) {
            return;
        }
        Set<Long> ids = new java.util.TreeSet<>();
        for (ConfigRow c : cfgs) {
            for (AlertRule r : alertStore.listRulesByConfig(c.id())) {
                ids.add(r.id());
            }
        }
        for (Long ruleId : ids) {
            alertStore.lockRule(ruleId);
        }
    }

    private boolean differs(AlertRule ex, AlertRuleRequest req, long targetId, long templateRuleId) {
        return ex.enabled() != Boolean.TRUE.equals(req.enabled())
            || !eq(ex.name(), req.name()) || !eq(ex.targetType(), req.targetType())
            || !eq(ex.metric(), req.metric()) || !eq(ex.compareOp(), req.compareOp())
            || ex.thresholdValue() != req.thresholdValue()
            || ex.consecutiveTimes() != (req.consecutiveTimes() == null ? 1 : req.consecutiveTimes())
            || ex.durationSec() != (req.durationSec() == null ? 0 : req.durationSec())
            || !eq(ex.severity(), req.severity()) || !eq(ex.description(), req.description())
            || ex.targetResourceId() == null || ex.targetResourceId() != targetId
            || ex.templateRuleId() == null || ex.templateRuleId() != templateRuleId;
    }

    private static boolean eq(String a, String b) {
        return a == null ? b == null : a.equals(b);
    }

    private AlertRuleRequest requestFromTemplate(ConfigRow cfg, TemplateRow t, TemplateRuleRow r) {
        String name = truncate(cfg.name() + " · " + r.metric(), 200);
        String desc = truncate("模板:" + t.name() + (r.description() == null ? "" : " | " + r.description()), 500);
        return new AlertRuleRequest(name, cfg.targetType(), r.metric(), r.compareOp(), r.thresholdValue(),
            r.consecutiveTimes(), r.durationSec(), r.severity(), true, desc);
    }

    private AlertRuleRequest requestFromExisting(AlertRule ex, boolean enabled) {
        return new AlertRuleRequest(ex.name(), ex.targetType(), ex.metric(), ex.compareOp(), ex.thresholdValue(),
            ex.consecutiveTimes(), ex.durationSec(), ex.severity(), enabled, ex.description());
    }

    // ================================================================== event dispositions

    /** W2：资源被删除时，把绑定它的告警配置逻辑删除并停用其生成规则（历史事件保持完整可读）。 */
    public void handleResourceDeleted(String targetType, long targetId) {
        List<ConfigRow> affected = store.listConfigsByTarget(targetType, targetId);
        // R2.1：先按全局升序锁住全部受影响规则，再逐配置停用/同步（规则锁先于事件锁）。
        prelockConfigRules(affected);
        for (ConfigRow cfg : affected) {
            LocalDateTime now = times.now();
            store.softDeleteConfig(cfg.id(), now);
            ConfigRow disabled = new ConfigRow(cfg.id(), cfg.name(), cfg.description(), cfg.templateId(),
                cfg.targetType(), cfg.targetId(), false, cfg.createdBy(), cfg.createdAt(), now);
            syncConfigRules(disabled, true);
            notifyStore.replaceConfigChannels(cfg.id(), List.of(), now);
        }
    }

    public Map<String, Object> getEvent(long id) {
        Map<String, Object> out = new LinkedHashMap<>(alerts.getEvent(id));
        List<Map<String, Object>> actions = new ArrayList<>();
        for (ActionRow a : store.listActions(id)) {
            actions.add(actionView(a));
        }
        out.put("actions", actions);
        return out;
    }

    public List<Map<String, Object>> eventActions(long eventId) {
        alerts.getEvent(eventId);
        List<Map<String, Object>> out = new ArrayList<>();
        for (ActionRow a : store.listActions(eventId)) {
            out.add(actionView(a));
        }
        return out;
    }

    public Map<String, Object> acknowledge(long id, EventActionRequest req) {
        return dispose(id, "ACKNOWLEDGE", req);
    }

    public Map<String, Object> ignore(long id, EventActionRequest req) {
        return dispose(id, "IGNORE", req);
    }

    public Map<String, Object> close(long id, EventActionRequest req) {
        return dispose(id, "CLOSE", req);
    }

    /** 状态转换表（W2 实现契约）：ACK from ACTIVE/IGNORED；IGNORE from ACTIVE/ACKNOWLEDGED；CLOSE from ACTIVE/ACKNOWLEDGED/IGNORED。 */
    public static Set<String> allowedFrom(String action) {
        return switch (action) {
            case "ACKNOWLEDGE" -> Set.of("ACTIVE", "IGNORED");
            case "IGNORE" -> Set.of("ACTIVE", "ACKNOWLEDGED");
            case "CLOSE" -> Set.of("ACTIVE", "ACKNOWLEDGED", "IGNORED");
            default -> Set.of();
        };
    }

    private Map<String, Object> dispose(long id, String action, EventActionRequest req) {
        permissions.require("alert.manage");
        String note = req == null || req.note() == null ? null : req.note().trim();
        if (note != null && note.isEmpty()) {
            note = null;
        }
        if (note != null && note.length() > 1000) {
            throw ApiException.badRequest("note 不能超过 1000 字符");
        }
        // 查看权限 + 对象范围（对已删除资源的历史事件由 AlertEngine 的规则处理）
        alerts.getEvent(id);
        String finalNote = note;
        String[] fromRef = new String[1];
        tx.executeWithoutResult(status -> {
            // W2 审批整改 P0-2：与 evaluateOne 采用同一数据库行锁顺序 —— 先锁 ALERT_RULE（若规则仍存在），
            // 再锁 ALERT_EVENT。evaluate 持有规则锁后对事件行 FOR UPDATE，因此处置提交后 evaluate 会读到
            // 最新状态，不会把 ACKNOWLEDGED/IGNORED/CLOSED 回写覆盖为 ACTIVE/RESOLVED。
            AlertEvent probe = alertStore.findEvent(id);
            if (probe != null) {
                alertStore.lockRule(probe.ruleId());
            }
            AlertEvent ev = store.lockEvent(id);
            if (ev == null) {
                throw ApiException.notFound("告警事件不存在: " + id);
            }
            String from = ev.status();
            fromRef[0] = from;
            if (!allowedFrom(action).contains(from)) {
                throw ApiException.conflict("ILLEGAL_TRANSITION",
                    "事件当前状态 " + from + " 不允许 " + action + "（支持：" + allowedFrom(action) + "）");
            }
            LocalDateTime now = times.now();
            String to = switch (action) {
                case "ACKNOWLEDGE" -> "ACKNOWLEDGED";
                case "IGNORE" -> "IGNORED";
                case "CLOSE" -> "CLOSED";
                default -> throw ApiException.badRequest("未知事件动作: " + action);
            };
            PermissionService.CurrentUser u = permissions.current();
            String actor = u == null ? "system" : u.username();
            Long actorId = u == null ? null : u.id();
            int n = switch (action) {
                case "ACKNOWLEDGE" -> store.markAcknowledged(id, now, actor);
                case "IGNORE" -> store.markIgnored(id, now, actor);
                default -> store.markClosed(id, now, actor);
            };
            if (n != 1) {
                throw ApiException.conflict("EVENT_TRANSITION_CONFLICT", "事件状态已变化，请刷新页面");
            }
            store.insertAction(store.nextId(), id, action, from, to, actorId, actor, finalNote, now);
            boolean closed = "CLOSE".equals(action);
            if (closed) {
                // P0-1：人工关闭后到条件恢复前，该 rule×resource 的持续命中保持抑制、不新建/不重开事件。
                alertStore.insertCloseSuppression(store.nextId(), ev.ruleId(), ev.resourceType(), ev.resourceId(),
                    id, now);
            }
            AlertRule rule = alertStore.findRule(ev.ruleId());
            Long configId = rule == null ? null : rule.configId();
            if (configId != null) {
                AlertEvent updated = new AlertEvent(ev.id(), ev.ruleId(), ev.resourceType(), ev.resourceId(), to,
                    ev.startedAt(), "CLOSE".equals(action) ? now : ev.resolvedAt(), ev.triggerValue(), ev.lastValue(),
                    ev.consecutiveCount(), ev.lastEvaluatedAt(), ev.message(), ev.createdAt(), now, ev.ruleName(),
                    ev.targetType(), ev.metric(), ev.compareOp(), ev.thresholdValue(), ev.severity(),
                    ev.durationSec(), ev.consecutiveTimes());
                // 通知转换名用目标状态（ACKNOWLEDGED/IGNORED/CLOSED），与 TRIGGER/RESOLVED 同一套词表；
                // 去重键为 event×channel×transition，因此每个状态最多一条通知记录。
                notifications.enqueueForEvent(updated, to, configId);
            }
        });
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("from", fromRef[0]);
        detail.put("note", finalNote);
        if (audit != null) {
            audit.success("alert.event." + action.toLowerCase(Locale.ROOT), "ALERT_EVENT", id, detail);
        }
        return getEvent(id);
    }

    private Map<String, Object> actionView(ActionRow a) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", a.id());
        m.put("eventId", a.eventId());
        m.put("action", a.action());
        m.put("fromStatus", a.fromStatus());
        m.put("toStatus", a.toStatus());
        m.put("actorUserId", a.actorUserId());
        m.put("actorName", a.actorName());
        m.put("note", a.note());
        m.put("createdAt", times.iso(a.createdAt()));
        return m;
    }

    // ================================================================== silences

    public List<Map<String, Object>> listSilences() {
        permissions.require("alert.view");
        List<Map<String, Object>> out = new ArrayList<>();
        for (SilenceRow s : store.listSilences(false)) {
            if (!silenceVisible(s)) {
                continue;
            }
            out.add(silenceView(s));
        }
        return out;
    }

    private boolean silenceVisible(SilenceRow s) {
        if ("GLOBAL".equals(s.scopeType())) {
            return true;
        }
        if ("CONFIG".equals(s.scopeType())) {
            ConfigRow c = s.scopeId() == null ? null : store.findConfig(s.scopeId());
            return c != null && canSeeTarget(c.targetType(), c.targetId());
        }
        if ("RESOURCE".equals(s.scopeType())) {
            return s.resourceType() != null && s.scopeId() != null
                && canSeeTarget(s.resourceType(), s.scopeId());
        }
        return false;
    }

    public Map<String, Object> createSilence(SilenceRequest req) {
        permissions.require("alert.manage");
        if (req == null) {
            throw ApiException.badRequest("请求体不能为空");
        }
        String scope = upper(req.scopeType());
        if (!Set.of("GLOBAL", "CONFIG", "RESOURCE").contains(scope)) {
            throw ApiException.badRequest("scopeType 必须为 GLOBAL、CONFIG 或 RESOURCE");
        }
        Long scopeId = req.scopeId();
        String resourceType = upper(req.resourceType());
        if ("GLOBAL".equals(scope)) {
            // W2 审批整改 P0-3：全局静默影响全平台，非受限对象范围，只有超级管理员可创建。
            permissions.requireSuperAdmin("alert.manage");
            scopeId = null;
            resourceType = null;
        } else if ("CONFIG".equals(scope)) {
            if (scopeId == null) {
                throw ApiException.badRequest("CONFIG 静默需要 scopeId=告警配置 ID");
            }
            ConfigRow c = store.findConfig(scopeId);
            if (c == null) {
                throw ApiException.notFound("告警配置不存在: " + scopeId);
            }
            permissions.require("alert.view", c.targetType(), c.targetId());
            resourceType = null;
        } else {
            if (scopeId == null || resourceType == null || !AlertEngine.TARGET_TYPES.contains(resourceType)) {
                throw ApiException.badRequest("RESOURCE 静默需要 resourceType(HOST/DB/PROCESS) 与 scopeId");
            }
            requireTargetExists(resourceType, scopeId);
            permissions.require("alert.view", resourceType, scopeId);
        }
        LocalDateTime start = parseTime(req.startAt(), "startAt");
        LocalDateTime end = parseTime(req.endAt(), "endAt");
        if (start == null || end == null) {
            throw ApiException.badRequest("startAt/endAt 必填（ISO-8601）");
        }
        if (!end.isAfter(start)) {
            throw ApiException.badRequest("endAt 必须晚于 startAt");
        }
        if (Duration.between(start, end).toMinutes() > 525600) {
            throw ApiException.badRequest("静默区间不能超过 365 天");
        }
        String reason = truncate(trim(req.reason()), 1000);
        String name = trim(req.name());
        if (name == null || name.isBlank()) {
            name = "静默 " + start + " ~ " + end;
        }
        if (name.length() > 200) {
            name = name.substring(0, 200);
        }
        PermissionService.CurrentUser u = permissions.current();
        long id = store.nextId();
        store.insertSilence(id, name, scope, scopeId, resourceType, start, end, reason,
            u == null ? null : u.id(), u == null ? "system" : u.username(), times.now());
        auditSuccess("alert.silence.create", id, Map.of("scopeType", scope, "scopeId", scopeId == null ? "" : scopeId,
            "startAt", times.iso(start), "endAt", times.iso(end)));
        return silenceView(store.findSilence(id));
    }

    public Map<String, Object> cancelSilence(long id) {
        permissions.require("alert.manage");
        SilenceRow s = store.findSilence(id);
        if (s == null) {
            throw ApiException.notFound("静默不存在: " + id);
        }
        // W2 审批整改 P0-3：取消静默与创建同范围校验 —— 只能取消自己可见对象上的静默；
        // GLOBAL / 已删除配置的静默只有超级管理员可取消。
        if ("GLOBAL".equals(s.scopeType())) {
            permissions.requireSuperAdmin("alert.manage");
        } else if ("CONFIG".equals(s.scopeType())) {
            ConfigRow c = s.scopeId() == null ? null : store.findConfig(s.scopeId());
            if (c == null) {
                permissions.requireSuperAdmin("alert.manage");
            } else {
                permissions.require("alert.manage", c.targetType(), c.targetId());
            }
        } else if ("RESOURCE".equals(s.scopeType()) && s.resourceType() != null && s.scopeId() != null) {
            permissions.require("alert.manage", s.resourceType(), s.scopeId());
        } else {
            permissions.requireSuperAdmin("alert.manage");
        }
        if (s.cancelledAt() != null) {
            throw ApiException.conflict("SILENCE_ALREADY_CANCELLED", "静默已取消");
        }
        store.cancelSilence(id, times.now());
        auditSuccess("alert.silence.cancel", id, Map.of("id", id));
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("cancelled", true);
        m.put("id", id);
        return m;
    }

    private Map<String, Object> silenceView(SilenceRow s) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", s.id());
        m.put("name", s.name());
        m.put("scopeType", s.scopeType());
        m.put("scopeId", s.scopeId());
        m.put("resourceType", s.resourceType());
        m.put("startAt", times.iso(s.startAt()));
        m.put("endAt", times.iso(s.endAt()));
        m.put("reason", s.reason());
        m.put("createdBy", s.createdBy());
        m.put("createdByName", s.createdByName());
        m.put("createdAt", times.iso(s.createdAt()));
        m.put("cancelledAt", times.iso(s.cancelledAt()));
        LocalDateTime now = times.now();
        m.put("active", s.cancelledAt() == null && s.startAt() != null && s.endAt() != null
            && !now.isBefore(s.startAt()) && now.isBefore(s.endAt()));
        if ("CONFIG".equals(s.scopeType()) && s.scopeId() != null) {
            ConfigRow c = store.findConfig(s.scopeId());
            m.put("scopeName", c == null ? "配置#" + s.scopeId() : c.name());
        } else if ("RESOURCE".equals(s.scopeType()) && s.resourceType() != null && s.scopeId() != null) {
            m.put("scopeName", targetName(s.resourceType(), s.scopeId()));
        } else {
            m.put("scopeName", "全局");
        }
        return m;
    }

    // ================================================================== helpers

    private LocalDateTime parseTime(String iso, String field) {
        if (iso == null || iso.isBlank()) {
            return null;
        }
        String text = iso.trim();
        try {
            return times.toLocal(OffsetDateTime.parse(text));
        } catch (DateTimeParseException e) {
            try {
                return LocalDateTime.parse(text);
            } catch (DateTimeParseException e2) {
                throw ApiException.badRequest(field + " 不是合法 ISO-8601 时间");
            }
        }
    }

    private Long currentUserId() {
        PermissionService.CurrentUser u = permissions.current();
        return u == null ? null : u.id();
    }

    private Long currentUserIdOrNull() {
        Long v = currentUserId();
        return v != null && v == 0 ? null : v;
    }

    private void auditSuccess(String action, Object id, Map<String, Object> detail) {
        if (audit != null) {
            audit.success(action, action.contains("template") ? "ALERT_TEMPLATE"
                : action.contains("config") ? "ALERT_CONFIG"
                : action.contains("silence") ? "ALERT_SILENCE" : "ALERT_EVENT", id, detail);
        }
    }

    private static String trim(String s) {
        return s == null ? null : s.trim();
    }

    private static String upper(String s) {
        return s == null ? null : s.trim().toUpperCase(Locale.ROOT);
    }

    private static String truncate(String s, int max) {
        if (s == null) {
            return null;
        }
        return s.length() <= max ? s : s.substring(0, max);
    }
}