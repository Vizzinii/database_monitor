package com.southgrid.demx.service;

import com.southgrid.demx.common.ApiException;
import com.southgrid.demx.common.TimeService;
import com.southgrid.demx.config.DemxProperties;
import com.southgrid.demx.model.W3Models.InspectItemRequest;
import com.southgrid.demx.model.W3Models.InspectPlanRequest;
import com.southgrid.demx.model.W3Models.InspectTemplateRequest;
import com.southgrid.demx.store.InspectStore;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.support.CronExpression;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * W3.2 联机巡检：模板/计划 CRUD、手工/到期执行、逐条直连 SQL（失败隔离）、结果与 HTML 报告。
 *
 * <p>路径固定为中心直连数据库（不是 Agent 采集）。单条 SQL 的错误只影响该条目；
 * 查询是只读单语句并设超时/行数上限；数据库口令只在内存中用于连接，不写结果/报告/日志。</p>
 */
@Service
public class InspectionService {
    private static final Logger log = LoggerFactory.getLogger(InspectionService.class);
    public static final int MAX_ITEMS = 50;
    private static final Set<String> EXPECT_TYPES = Set.of("NONE", "NOT_EMPTY", "EQ", "GT", "GE", "LT", "LE",
        "CONTAINS", "ROWS_GE", "ROWS_LE");
    private static final Set<String> SEVERITIES = Set.of("WARN", "FAIL");
    private static final int REPORT_MAX_BYTES = 5 * 1024 * 1024;

    private final InspectStore store;
    private final DirectQueryExecutor executor;
    private final PermissionService permissions;
    private final AuditService audit;
    private final TimeService times;
    private final DemxProperties props;
    /** 全局同时执行的巡检上限（手工与调度共用）。 */
    private final Semaphore runSlots = new Semaphore(2);

    public InspectionService(InspectStore store, DirectQueryExecutor executor, PermissionService permissions,
                             AuditService audit, TimeService times, DemxProperties props) {
        this.store = store;
        this.executor = executor;
        this.permissions = permissions;
        this.audit = audit;
        this.times = times;
        this.props = props;
    }

    // ------------------------------------------------------------------ view helpers

    private static LocalDateTime now(TimeService t) {
        return t.now().truncatedTo(ChronoUnit.SECONDS);
    }

    private Map<String, Object> iso(Map<String, Object> src, String... keys) {
        Map<String, Object> m = new LinkedHashMap<>(src);
        for (String k : keys) {
            Object v = m.get(k);
            if (v instanceof LocalDateTime ldt) {
                m.put(k, times.iso(ldt));
            }
        }
        return m;
    }

    private Map<String, Object> templateView(Map<String, Object> row) {
        return iso(row, "createdAt", "updatedAt");
    }

    private Map<String, Object> planView(Map<String, Object> row) {
        return iso(row, "nextRunAt", "lastRunAt", "createdAt", "updatedAt");
    }

    private Map<String, Object> runView(Map<String, Object> row) {
        return iso(row, "startedAt", "finishedAt", "createdAt");
    }

    private List<Map<String, Object>> resultViews(long runId) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : store.listResults(runId)) {
            Map<String, Object> v = iso(r, "createdAt");
            Object iid = r.get("itemId");
            if (iid instanceof Number n) {
                Map<String, Object> item = store.findTemplateItem(n.longValue());
                if (item != null) {
                    v.put("sql", item.get("sql"));
                }
            }
            out.add(v);
        }
        return out;
    }

    // ------------------------------------------------------------------ templates

    public Map<String, Object> listTemplates() {
        permissions.require(PermissionCatalog.INSPECT_VIEW);
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> r : store.listTemplates()) {
            items.add(templateView(r));
        }
        return envelope(items);
    }

    public Map<String, Object> getTemplate(long id) {
        permissions.require(PermissionCatalog.INSPECT_VIEW);
        Map<String, Object> t = store.findTemplate(id);
        if (t == null) {
            throw ApiException.notFound("巡检模板不存在: " + id);
        }
        Map<String, Object> out = templateView(t);
        out.put("items", store.listTemplateItems(id));
        return out;
    }

    @Transactional
    public Map<String, Object> createTemplate(InspectTemplateRequest req) {
        // W3 审计整改 P0-1：巡检模板是全局共享资产，写操作收紧为仅超级管理员（与 W2 告警模板一致）。
        permissions.requireSuperAdmin(PermissionCatalog.INSPECT_MANAGE);
        ValidatedTemplate v = validateTemplate(req, null);
        long id = store.nextId();
        LocalDateTime now = now(times);
        store.insertTemplate(id, v.name, v.description, v.enabled, false, actorName(), now);
        insertItems(id, v.items, now);
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("name", v.name);
        detail.put("itemCount", v.items.size());
        audit.success("inspect.template.create", "INSPECT_TEMPLATE", id, detail);
        return getTemplate(id);
    }

    @Transactional
    public Map<String, Object> updateTemplate(long id, InspectTemplateRequest req) {
        permissions.requireSuperAdmin(PermissionCatalog.INSPECT_MANAGE);
        Map<String, Object> existing = store.findTemplate(id);
        if (existing == null) {
            throw ApiException.notFound("巡检模板不存在: " + id);
        }
        ValidatedTemplate v = validateTemplate(req, id);
        LocalDateTime now = now(times);
        store.updateTemplate(id, v.name, v.description, v.enabled, now);
        store.deleteTemplateItems(id);
        insertItems(id, v.items, now);
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("name", v.name);
        detail.put("itemCount", v.items.size());
        audit.success("inspect.template.update", "INSPECT_TEMPLATE", id, detail);
        return getTemplate(id);
    }

    public Map<String, Object> copyTemplate(long id) {
        permissions.requireSuperAdmin(PermissionCatalog.INSPECT_MANAGE);
        Map<String, Object> src = store.findTemplate(id);
        if (src == null) {
            throw ApiException.notFound("巡检模板不存在: " + id);
        }
        List<Map<String, Object>> items = store.listTemplateItems(id);
        List<InspectItemRequest> copyItems = new ArrayList<>();
        for (Map<String, Object> it : items) {
            copyItems.add(new InspectItemRequest(null, str(it.get("name")), str(it.get("sql")),
                str(it.get("expectType")), str(it.get("expectValue")), str(it.get("severity")),
                toInt(it.get("timeoutMs")), Boolean.TRUE.equals(it.get("enabled")), toInt(it.get("seq"))));
        }
        String name = str(src.get("name")) + " (副本)";
        int n = 2;
        while (store.templateNameTaken(name, null) && n < 100) {
            name = str(src.get("name")) + " (副本" + n + ")";
            n++;
        }
        InspectTemplateRequest req = new InspectTemplateRequest(name, str(src.get("description")),
            Boolean.TRUE.equals(src.get("enabled")), copyItems);
        return createTemplate(req);
    }

    public Map<String, Object> deleteTemplate(long id) {
        permissions.requireSuperAdmin(PermissionCatalog.INSPECT_MANAGE);
        Map<String, Object> existing = store.findTemplate(id);
        if (existing == null) {
            throw ApiException.notFound("巡检模板不存在: " + id);
        }
        if (Boolean.TRUE.equals(existing.get("builtin"))) {
            throw ApiException.conflict("BUILTIN_TEMPLATE", "内置巡检模板不可删除（可复制后修改）");
        }
        if (store.countPlansByTemplate(id) > 0) {
            throw ApiException.conflict("TEMPLATE_IN_USE", "模板仍被巡检计划引用，不能删除");
        }
        store.deleteTemplate(id);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("deleted", true);
        m.put("id", id);
        audit.success("inspect.template.delete", "INSPECT_TEMPLATE", id, null);
        return m;
    }

    private void insertItems(long templateId, List<ValidatedItem> items, LocalDateTime now) {
        int seq = 1;
        for (ValidatedItem it : items) {
            store.insertTemplateItem(store.nextId(), templateId, seq++, it.name, "SQL", it.sql, it.expectType,
                it.expectValue, it.severity, it.timeoutMs, it.enabled, now);
        }
    }

    private static final class ValidatedTemplate {
        String name;
        String description;
        boolean enabled;
        List<ValidatedItem> items;
    }

    private static final class ValidatedItem {
        String name;
        String sql;
        String expectType;
        String expectValue;
        String severity;
        int timeoutMs;
        boolean enabled;
    }

    private ValidatedTemplate validateTemplate(InspectTemplateRequest req, Long excludeId) {
        if (req == null) {
            throw ApiException.badRequest("请求体不能为空");
        }
        String name = trimToNull(req.name());
        if (name == null || name.length() > 200) {
            throw ApiException.badRequest("模板名称必填且 <= 200 字符");
        }
        if (store.templateNameTaken(name, excludeId)) {
            throw ApiException.conflict("TEMPLATE_NAME_EXISTS", "巡检模板名称已存在: " + name);
        }
        if (req.description() != null && req.description().length() > 1000) {
            throw ApiException.badRequest("description 过长（<= 1000）");
        }
        List<InspectItemRequest> raw = req.items() == null ? List.of() : req.items();
        if (raw.size() > MAX_ITEMS) {
            throw ApiException.badRequest("单个模板最多 " + MAX_ITEMS + " 条巡检项");
        }
        List<ValidatedItem> items = new ArrayList<>();
        int idx = 0;
        for (InspectItemRequest it : raw) {
            idx++;
            if (it == null) {
                throw ApiException.badRequest("items[" + idx + "] 为空");
            }
            ValidatedItem v = new ValidatedItem();
            String n = trimToNull(it.name());
            v.name = n == null ? "巡检项" + idx : n;
            if (v.name.length() > 200) {
                throw ApiException.badRequest("巡检项名称过长: " + v.name);
            }
            v.sql = it.sql() == null ? null : it.sql().trim();
            DirectQueryExecutor.requireReadOnlySql(v.sql, "items[" + idx + "].sql");
            String et = it.expectType() == null ? "NONE" : it.expectType().trim().toUpperCase(Locale.ROOT);
            if (!EXPECT_TYPES.contains(et)) {
                throw ApiException.badRequest("items[" + idx + "].expectType 不支持: " + et);
            }
            v.expectType = et;
            v.expectValue = it.expectValue() == null ? null : it.expectValue().trim();
            if (v.expectValue != null && v.expectValue.length() > 500) {
                throw ApiException.badRequest("items[" + idx + "].expectValue 过长");
            }
            if (!Set.of("NONE", "NOT_EMPTY").contains(et)) {
                if (v.expectValue == null || v.expectValue.isEmpty()) {
                    throw ApiException.badRequest("items[" + idx + "] 期望规则 " + et + " 需要 expectValue");
                }
                if (Set.of("GT", "GE", "LT", "LE").contains(et) && parseDouble(v.expectValue) == null) {
                    throw ApiException.badRequest("items[" + idx + "] " + et + " 的 expectValue 必须是数字");
                }
                if (Set.of("ROWS_GE", "ROWS_LE").contains(et) && parseDouble(v.expectValue) == null) {
                    throw ApiException.badRequest("items[" + idx + "] " + et + " 的 expectValue 必须是数字");
                }
            }
            String sev = it.severity() == null ? "FAIL" : it.severity().trim().toUpperCase(Locale.ROOT);
            if (!SEVERITIES.contains(sev)) {
                throw ApiException.badRequest("items[" + idx + "].severity 只能是 WARN/FAIL");
            }
            v.severity = sev;
            int timeout = it.timeoutMs() == null ? 10000 : it.timeoutMs();
            if (timeout < 500 || timeout > 120000) {
                throw ApiException.badRequest("items[" + idx + "].timeoutMs 范围 500-120000");
            }
            v.timeoutMs = timeout;
            v.enabled = it.enabled() == null || it.enabled();
            items.add(v);
        }
        ValidatedTemplate t = new ValidatedTemplate();
        t.name = name;
        t.description = req.description();
        t.enabled = req.enabled() == null || req.enabled();
        t.items = items;
        return t;
    }

    // ------------------------------------------------------------------ plans

    public Map<String, Object> listPlans() {
        permissions.require(PermissionCatalog.INSPECT_VIEW);
        Set<Long> visible = permissions.visibleDbIds();
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> p : store.listPlans()) {
            Long targetId = ((Number) p.get("targetId")).longValue();
            if (visible == null || visible.contains(targetId)) {
                items.add(planView(p));
            }
        }
        return envelope(items);
    }

    public Map<String, Object> getPlan(long id) {
        permissions.require(PermissionCatalog.INSPECT_VIEW);
        Map<String, Object> p = store.findPlan(id);
        if (p == null) {
            throw ApiException.notFound("巡检计划不存在: " + id);
        }
        permissions.require(PermissionCatalog.INSPECT_VIEW, "DB", ((Number) p.get("targetId")).longValue());
        return planView(p);
    }

    public Map<String, Object> createPlan(InspectPlanRequest req) {
        permissions.require(PermissionCatalog.INSPECT_MANAGE);
        ValidatedPlan v = validatePlan(req, null);
        long id = store.nextId();
        LocalDateTime now = now(times);
        store.insertPlan(id, v.name, v.templateId, "DB", v.targetId, v.cron, v.enabled, v.nextRunAt, actorName(), now);
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("name", v.name);
        d.put("templateId", v.templateId);
        d.put("targetId", v.targetId);
        d.put("cron", v.cron);
        audit.success("inspect.plan.create", "INSPECT_PLAN", id, d);
        return getPlan(id);
    }

    public Map<String, Object> updatePlan(long id, InspectPlanRequest req) {
        permissions.require(PermissionCatalog.INSPECT_MANAGE);
        Map<String, Object> existing = store.findPlan(id);
        if (existing == null) {
            throw ApiException.notFound("巡检计划不存在: " + id);
        }
        // W3 审计整改 P0-1：更新前必须校验原计划目标的对象范围（防止只对"新 targetId"校验而篡改他人计划）。
        permissions.require(PermissionCatalog.INSPECT_MANAGE, "DB", ((Number) existing.get("targetId")).longValue());
        ValidatedPlan v = validatePlan(req, id);
        LocalDateTime now = now(times);
        store.updatePlan(id, v.name, v.templateId, "DB", v.targetId, v.cron, v.enabled, v.nextRunAt, now);
        audit.success("inspect.plan.update", "INSPECT_PLAN", id, Map.of("name", v.name, "cron", v.cron));
        return getPlan(id);
    }

    public Map<String, Object> deletePlan(long id) {
        permissions.require(PermissionCatalog.INSPECT_MANAGE);
        Map<String, Object> p = store.findPlan(id);
        if (p == null) {
            throw ApiException.notFound("巡检计划不存在: " + id);
        }
        permissions.require(PermissionCatalog.INSPECT_MANAGE, "DB", ((Number) p.get("targetId")).longValue());
        if (p.get("runningRunId") != null) {
            throw ApiException.conflict("PLAN_RUNNING", "巡检计划正在执行，暂不能删除");
        }
        store.deletePlan(id);
        audit.success("inspect.plan.delete", "INSPECT_PLAN", id, null);
        return Map.of("deleted", true, "id", id);
    }

    private static final class ValidatedPlan {
        String name;
        long templateId;
        long targetId;
        String cron;
        boolean enabled;
        LocalDateTime nextRunAt;
    }

    private ValidatedPlan validatePlan(InspectPlanRequest req, Long excludeId) {
        if (req == null) {
            throw ApiException.badRequest("请求体不能为空");
        }
        String name = trimToNull(req.name());
        if (name == null || name.length() > 200) {
            throw ApiException.badRequest("计划名称必填且 <= 200 字符");
        }
        if (req.templateId() == null || store.findTemplate(req.templateId()) == null) {
            throw ApiException.badRequest("templateId 对应的巡检模板不存在");
        }
        String tt = req.targetType() == null ? "DB" : req.targetType().trim().toUpperCase(Locale.ROOT);
        if (!"DB".equals(tt)) {
            throw ApiException.badRequest("W3 联机巡检仅支持 TARGET_TYPE=DB（中心直连数据库）");
        }
        if (req.targetId() == null) {
            throw ApiException.badRequest("targetId 必填");
        }
        permissions.require(PermissionCatalog.INSPECT_MANAGE, "DB", req.targetId());
        String cron = req.cron() == null ? null : req.cron().trim();
        if (cron == null || cron.isEmpty()) {
            throw ApiException.badRequest("cron 必填（6 段 Spring cron，如 0 0 2 * * ?）");
        }
        if (cron.length() > 64) {
            throw ApiException.badRequest("cron 过长");
        }
        LocalDateTime next;
        try {
            CronExpression ce = CronExpression.parse(cron);
            next = ce.next(now(times));
        } catch (IllegalArgumentException e) {
            throw ApiException.badRequest("cron 表达式不合法: " + e.getMessage());
        }
        ValidatedPlan v = new ValidatedPlan();
        v.name = name;
        v.templateId = req.templateId();
        v.targetId = req.targetId();
        v.cron = cron;
        v.enabled = req.enabled() == null || req.enabled();
        v.nextRunAt = v.enabled ? next : null;
        return v;
    }

    public LocalDateTime nextRunAfter(String cron, LocalDateTime from) {
        try {
            return CronExpression.parse(cron).next(from);
        } catch (RuntimeException e) {
            return null;
        }
    }

    // ------------------------------------------------------------------ runs

    public Map<String, Object> listRuns(Long planId, String status, Integer limit) {
        permissions.require(PermissionCatalog.INSPECT_VIEW);
        Set<Long> visible = permissions.visibleDbIds();
        List<Map<String, Object>> items = new ArrayList<>();
        int lim = limit == null ? 50 : Math.max(1, Math.min(limit, 200));
        for (Map<String, Object> r : store.listRuns(planId, status, lim, visible)) {
            items.add(runView(r));
        }
        return envelope(items);
    }

    public Map<String, Object> getRun(long runId) {
        permissions.require(PermissionCatalog.INSPECT_VIEW);
        Map<String, Object> r = store.findRun(runId);
        if (r == null) {
            throw ApiException.notFound("巡检运行不存在: " + runId);
        }
        Long targetId = r.get("targetId") == null ? null : ((Number) r.get("targetId")).longValue();
        permissions.require(PermissionCatalog.INSPECT_VIEW, "DB", targetId);
        Map<String, Object> out = runView(r);
        out.put("results", resultViews(runId));
        return out;
    }

    /** 手工立即执行（同步返回完成后明细）。 */
    public Map<String, Object> runPlanNow(long planId) {
        permissions.require(PermissionCatalog.INSPECT_MANAGE);
        Map<String, Object> p = store.findPlan(planId);
        if (p == null) {
            throw ApiException.notFound("巡检计划不存在: " + planId);
        }
        long targetId = ((Number) p.get("targetId")).longValue();
        permissions.require(PermissionCatalog.INSPECT_MANAGE, "DB", targetId);
        return runInternal(p, "MANUAL", targetId);
    }

    /** 调度器调用：planId 到期；抢不到计划/全局槽位时返回 null（下一 tick 再试）。 */
    public Map<String, Object> runScheduledPlan(long planId) {
        Map<String, Object> p = store.findPlan(planId);
        if (p == null || !Boolean.TRUE.equals(p.get("enabled"))) {
            return null;
        }
        long targetId = ((Number) p.get("targetId")).longValue();
        // R3.1：全局槽位忙时直接跳过（不抛 429），调度器本轮不记 FAILURE，下一 tick 再试。
        if (!runSlots.tryAcquire()) {
            log.info("scheduled inspection skipped: slots busy planId={}", planId);
            return null;
        }
        return runAcquired(p, "SCHEDULE", targetId);
    }

    private Map<String, Object> runInternal(Map<String, Object> plan, String trigger, long targetId) {
        if (!runSlots.tryAcquire()) {
            throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "TOO_MANY_RUNS", "同时执行的巡检已达上限，请稍后再试");
        }
        return runAcquired(plan, trigger, targetId);
    }

    /** 调用方已持有 runSlots（tryAcquire 成功）；本方法在任何退出路径 finally 中释放。 */
    private Map<String, Object> runAcquired(Map<String, Object> plan, String trigger, long targetId) {
        long runId = store.nextId();
        LocalDateTime now = now(times);
        boolean claimed = false;
        try {
            if (plan != null) {
                if (store.claimPlan(((Number) plan.get("id")).longValue(), runId, now) == 0) {
                    throw ApiException.conflict("PLAN_RUNNING", "该巡检计划已在执行中，不能并发重入");
                }
                claimed = true;
            }
            Map<String, Object> tpl = store.findTemplate(((Number) plan.get("templateId")).longValue());
            if (tpl == null) {
                throw ApiException.badRequest("巡检模板不存在");
            }
            String templateName = str(tpl.get("name"));
            long templateId = ((Number) tpl.get("id")).longValue();
            store.insertRun(runId, plan == null ? null : ((Number) plan.get("id")).longValue(), templateId,
                templateName, trigger, "DB", targetId, "RUNNING", now, actorName(), now);
            if (plan != null) {
                // 先计算下一次到期再执行（执行超时不影响下一次计划）
                String cron = str(plan.get("cron"));
                LocalDateTime next = nextRunAfter(cron, now);
                if (next != null) {
                    store.schedulePlan(((Number) plan.get("id")).longValue(), next);
                }
            }
            execute(runId, templateId, targetId);
            Map<String, Object> after = store.findRun(runId);
            Map<String, Object> detail = new LinkedHashMap<>();
            detail.put("planId", plan == null ? null : plan.get("id"));
            detail.put("templateId", templateId);
            detail.put("targetId", targetId);
            detail.put("triggerType", trigger);
            detail.put("status", after.get("status"));
            detail.put("passCount", after.get("passCount"));
            detail.put("failCount", after.get("failCount"));
            detail.put("errorCount", after.get("errorCount"));
            audit.success("inspect.run", "INSPECT_RUN", runId, detail);
            return getRun(runId);
        } catch (RuntimeException e) {
            // 运行记录已建但后续致命错误：尽量收尾为 ERROR，避免永久 RUNNING 占据计划
            try {
                Map<String, Object> r = store.findRun(runId);
                if (r != null && "RUNNING".equals(r.get("status"))) {
                    LocalDateTime fin = now(times);
                    store.finishRun(runId, "ERROR", fin, "巡检执行异常: " + abbreviate(e.getMessage(), 500),
                        0, 0, 0, 0, 1, null);
                }
            } catch (RuntimeException ignored) {
            }
            throw e;
        } finally {
            if (claimed && plan != null) {
                store.releasePlan(((Number) plan.get("id")).longValue(), runId);
            }
            runSlots.release();
        }
    }

    private void execute(long runId, long templateId, long targetId) {
        List<Map<String, Object>> items = store.listTemplateItems(templateId);
        int total = 0;
        int pass = 0, warn = 0, fail = 0, error = 0;
        List<Map<String, Object>> reportItems = new ArrayList<>();
        for (Map<String, Object> it : items) {
            if (!Boolean.TRUE.equals(it.get("enabled"))) {
                continue;
            }
            total++;
            long t0 = System.currentTimeMillis();
            String status;
            String observed = null;
            String message;
            String errorText = null;
            String expectType = str(it.get("expectType"));
            String expectValue = it.get("expectValue") == null ? null : str(it.get("expectValue"));
            String expected = describeExpect(expectType, expectValue);
            try {
                DirectQueryExecutor.QueryResult qr = executor.query(targetId, str(it.get("sql")),
                    toInt(it.get("timeoutMs")), 100);
                if (!qr.ok()) {
                    status = "ERROR";
                    errorText = qr.errorText();
                    observed = null;
                    message = "SQL 执行失败（该项失败不影响其余项）";
                } else {
                    observed = observe(qr);
                    String unmet = evaluate(expectType, expectValue, qr);
                    if (unmet == null) {
                        status = "PASS";
                        message = "满足期望";
                    } else if ("WARN".equalsIgnoreCase(str(it.get("severity")))) {
                        status = "WARN";
                        message = unmet;
                    } else {
                        status = "FAIL";
                        message = unmet;
                    }
                }
            } catch (RuntimeException e) {
                status = "ERROR";
                errorText = abbreviate(e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage(), 1000);
                message = "巡检项执行异常";
            }
            long elapsed = System.currentTimeMillis() - t0;
            if ("PASS".equals(status)) {
                pass++;
            } else if ("WARN".equals(status)) {
                warn++;
            } else if ("FAIL".equals(status)) {
                fail++;
            } else {
                error++;
            }
            store.insertResult(store.nextId(), runId, it.get("id") == null ? null : ((Number) it.get("id")).longValue(),
                str(it.get("name")), toInt(it.get("seq")), status, observed, expected, message, elapsed, errorText,
                now(times));
            Map<String, Object> ri = new LinkedHashMap<>();
            ri.put("name", it.get("name"));
            ri.put("seq", it.get("seq"));
            ri.put("status", status);
            ri.put("observed", observed);
            ri.put("expected", expected);
            ri.put("message", message);
            ri.put("errorText", errorText);
            ri.put("elapsedMs", elapsed);
            ri.put("sql", it.get("sql"));
            reportItems.add(ri);
        }
        String summary = "共 " + total + " 项：通过 " + pass + "，警告 " + warn + "，失败 " + fail + "，错误 " + error;
        String status = fail > 0 ? "FAIL" : (error > 0 ? "ERROR" : (warn > 0 ? "WARN" : "SUCCESS"));
        Long reportId = null;
        try {
            reportId = writeReport(runId, templateId, targetId, status, summary, reportItems);
        } catch (RuntimeException | IOException e) {
            log.error("inspection report write failed runId={}: {}", runId, e.getMessage());
        }
        store.finishRun(runId, status, now(times), summary, total, pass, warn, fail, error, reportId);
    }

    private static String describeExpect(String type, String value) {
        if (type == null || "NONE".equals(type)) {
            return "可执行即可";
        }
        if ("NOT_EMPTY".equals(type)) {
            return "至少返回 1 行";
        }
        return type + " " + (value == null ? "" : value);
    }

    private static String observe(DirectQueryExecutor.QueryResult qr) {
        String first = null;
        if (!qr.rows().isEmpty() && !qr.rows().get(0).isEmpty()) {
            first = qr.rows().get(0).get(0);
            if (first != null && first.contains(" | ")) {
                first = first.substring(0, first.indexOf(" | "));
            }
        }
        String s = "rows=" + qr.rows().size() + (first == null ? "" : "; first=" + first);
        if (qr.truncated()) {
            s += "; truncated=true";
        }
        return abbreviate(s, 1000);
    }

    /** 返回 null 表示满足；否则返回不满足说明。 */
    private static String evaluate(String type, String value, DirectQueryExecutor.QueryResult qr) {
        if (type == null || "NONE".equals(type)) {
            return null;
        }
        if ("NOT_EMPTY".equals(type)) {
            return qr.rows().isEmpty() ? "期望至少返回 1 行，实际 0 行" : null;
        }
        if ("ROWS_GE".equals(type) || "ROWS_LE".equals(type)) {
            double exp = parseDouble(value) == null ? 0 : parseDouble(value);
            int actual = qr.rows().size();
            if ("ROWS_GE".equals(type)) {
                return actual >= exp ? null : "期望行数 >= " + value + "，实际 " + actual;
            }
            return actual <= exp ? null : "期望行数 <= " + value + "，实际 " + actual;
        }
        String actualText = (qr.rows().isEmpty() || qr.rows().get(0).isEmpty()) ? null : qr.rows().get(0).get(0);
        if (actualText == null) {
            return "期望 " + type + " " + value + "，但没有返回第一行/第一列";
        }
        if ("CONTAINS".equals(type)) {
            boolean ok = value != null && actualText.contains(value);
            return ok ? null : "期望包含 '" + value + "'，实际 '" + abbreviate(actualText, 200) + "'";
        }
        if ("EQ".equals(type)) {
            Double a = parseDouble(actualText);
            Double e = parseDouble(value);
            boolean ok = (a != null && e != null) ? Double.compare(a, e) == 0 : actualText.equals(value);
            return ok ? null : "期望 EQ " + value + "，实际 " + actualText;
        }
        Double a = parseDouble(actualText);
        Double e = parseDouble(value);
        if (a == null || e == null) {
            return "期望 " + type + " " + value + "，但比较值不是数值: " + actualText;
        }
        boolean ok = switch (type) {
            case "GT" -> a > e;
            case "GE" -> a >= e;
            case "LT" -> a < e;
            case "LE" -> a <= e;
            default -> true;
        };
        return ok ? null : "期望 " + type + " " + value + "，实际 " + actualText;
    }

    // ------------------------------------------------------------------ report

    private Path dataRoot() {
        return Paths.get(props.getDataDir()).toAbsolutePath().normalize();
    }

    private long writeReport(long runId, long templateId, long targetId, String status, String summary,
                             List<Map<String, Object>> reportItems) throws IOException {
        String safeSummary = summary == null ? "" : summary;
        StringBuilder sb = new StringBuilder();
        sb.append("<!DOCTYPE html><html lang=\"zh-CN\"><head><meta charset=\"utf-8\"><title>联机巡检报告 ")
            .append(runId).append("</title><style>body{font-family:Arial,'Microsoft YaHei',sans-serif;margin:24px;color:#1f2937}")
            .append("h1{font-size:20px}table{border-collapse:collapse;width:100%;font-size:13px}")
            .append("th,td{border:1px solid #cbd5e1;padding:6px 8px;vertical-align:top;word-break:break-word}")
            .append("th{background:#eef2f7;text-align:left}.st-PASS{color:#15803d}.st-WARN{color:#b45309}")
            .append(".st-FAIL{color:#b91c1c}.st-ERROR{color:#7f1d1d}pre{white-space:pre-wrap;margin:0;font:inherit}")
            .append("</style></head><body>");
        sb.append("<h1>联机巡检报告</h1>");
        sb.append("<p>运行 ID：").append(runId).append("；目标 DB ID：").append(targetId)
            .append("；模板 ID：").append(templateId).append("；状态：<b>").append(esc(status))
            .append("</b>；完成时间：").append(esc(times.isoNow())).append("</p>");
        sb.append("<p>").append(esc(safeSummary)).append("</p>");
        sb.append("<table><thead><tr><th>#</th><th>巡检项</th><th>状态</th><th>观测值</th><th>期望</th><th>说明</th>")
            .append("<th>耗时(ms)</th><th>SQL</th></tr></thead><tbody>");
        for (Map<String, Object> r : reportItems) {
            String s = str(r.get("status"));
            sb.append("<tr><td>").append(esc(str(r.get("seq")))).append("</td><td>").append(esc(str(r.get("name"))))
                .append("</td><td class=\"st-").append(esc(s)).append("\">").append(esc(s))
                .append("</td><td><pre>").append(esc(str(r.get("observed")))).append("</pre></td><td>")
                .append(esc(str(r.get("expected")))).append("</td><td>").append(esc(str(r.get("message"))));
            if (r.get("errorText") != null) {
                sb.append("<br><pre>").append(esc(str(r.get("errorText")))).append("</pre>");
            }
            sb.append("</td><td>").append(esc(str(r.get("elapsedMs")))).append("</td><td><pre>")
                .append(esc(str(r.get("sql")))).append("</pre></td></tr>");
        }
        sb.append("</tbody></table><p>报告由南网数据库监控平台软件生成；所有 SQL 文本与数据库返回内容均已 HTML 转义。</p></body></html>");
        byte[] bytes = sb.toString().getBytes(StandardCharsets.UTF_8);
        if (bytes.length > REPORT_MAX_BYTES) {
            throw new IOException("报告超过大小上限 " + REPORT_MAX_BYTES);
        }
        Path root = dataRoot();
        Path dir = root.resolve("reports");
        Files.createDirectories(dir);
        String fileName = "inspection-" + runId + ".html";
        Path file = dir.resolve(fileName).normalize();
        if (!file.startsWith(root)) {
            throw new IOException("非法报告路径");
        }
        Files.write(file, bytes);
        String rel = root.relativize(file).toString().replace('\\', '/');
        String sha = sha256Hex(bytes);
        long reportId = store.nextId();
        store.insertReportFile(reportId, "INSPECT_HTML", "INSPECT_RUN", runId, fileName, rel, sha, bytes.length,
            actorName(), now(times));
        return reportId;
    }

    public Map<String, Object> getReportMeta(long runId) {
        permissions.require(PermissionCatalog.INSPECT_VIEW);
        Map<String, Object> r = store.findRun(runId);
        if (r == null) {
            throw ApiException.notFound("巡检运行不存在: " + runId);
        }
        Long targetId = r.get("targetId") == null ? null : ((Number) r.get("targetId")).longValue();
        permissions.require(PermissionCatalog.INSPECT_VIEW, "DB", targetId);
        Object rid = r.get("reportFileId");
        if (rid == null) {
            throw ApiException.notFound("该巡检还没有生成报告");
        }
        Map<String, Object> f = store.findReportFile(((Number) rid).longValue());
        if (f == null) {
            throw ApiException.notFound("报告元数据不存在");
        }
        Map<String, Object> out = iso(f, "createdAt");
        out.remove("storagePath");
        return out;
    }

    /** 返回报告字节。下载/查看都调用本方法，权限与对象范围在服务端校验；只按 runId 定位，不接受路径参数。 */
    public ReportContent readReport(long runId) {
        Map<String, Object> meta = getReportMeta(runId);
        Map<String, Object> f = store.findReportFile(((Number) meta.get("id")).longValue());
        Path root = dataRoot();
        Path file = root.resolve(str(f.get("storagePath"))).normalize();
        if (!file.startsWith(root)) {
            throw ApiException.badRequest("非法报告路径");
        }
        try {
            byte[] bytes = Files.readAllBytes(file);
            Map<String, Object> d = new LinkedHashMap<>();
            d.put("reportId", meta.get("id"));
            d.put("filename", meta.get("filename"));
            audit.success("inspect.report.download", "INSPECT_RUN", runId, d);
            return new ReportContent(str(meta.get("filename")), bytes);
        } catch (IOException e) {
            throw ApiException.notFound("报告文件不存在或不可读");
        }
    }

    public record ReportContent(String filename, byte[] bytes) {
    }

    private String actorName() {
        PermissionService.CurrentUser u = permissions.current();
        return u == null ? "system" : u.username();
    }

    // ------------------------------------------------------------------ helpers

    public static String sha256Hex(byte[] data) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(data));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static String esc(String s) {
        if (s == null) {
            return "";
        }
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")
            .replace("'", "&#39;");
    }

    private static String str(Object o) {
        return o == null ? null : String.valueOf(o);
    }

    private static int toInt(Object o) {
        return o instanceof Number n ? n.intValue() : 0;
    }

    private static String trimToNull(String s) {
        if (s == null) {
            return null;
        }
        String t = s.trim();
        return t.isEmpty() ? null : t;
    }

    private static Double parseDouble(String s) {
        try {
            return s == null ? null : Double.parseDouble(s.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static String abbreviate(String s, int max) {
        if (s == null) {
            return null;
        }
        return s.length() <= max ? s : s.substring(0, max);
    }

    private static Map<String, Object> envelope(List<Map<String, Object>> items) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("items", items);
        m.put("total", items.size());
        return m;
    }
}
