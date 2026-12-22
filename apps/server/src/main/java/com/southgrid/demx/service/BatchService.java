package com.southgrid.demx.service;

import com.southgrid.demx.common.ApiException;
import com.southgrid.demx.common.TimeService;
import com.southgrid.demx.model.AgentCommandModels.CommandCreateRequest;
import com.southgrid.demx.model.Models.AgentNode;
import com.southgrid.demx.model.Models.Host;
import com.southgrid.demx.model.W3Models.BatchRunRequest;
import com.southgrid.demx.model.W3Models.BatchTaskRequest;
import com.southgrid.demx.store.AgentStore;
import com.southgrid.demx.store.ConfigStore;
import com.southgrid.demx.store.OpsStore;
import jakarta.annotation.PreDestroy;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

/**
 * W3.4 批量执行：SQL（中心直连 DB）/ SCRIPT（Agent 受控 script.run）/ SSH（中心直连主机）。
 * 三路径共用 BATCH_TASK / BATCH_RUN / BATCH_RUN_ITEM 与权限、审计；异步执行，按 Run 并发上限与全局上限控制，
 * 单项失败隔离、逐项超时、可取消（未开始项直接取消，运行中项尽力终止——结果以实际为准）。
 */
@Service
public class BatchService {
    private static final Logger log = LoggerFactory.getLogger(BatchService.class);
    public static final Set<String> TASK_TYPES = Set.of("SQL", "SCRIPT", "SSH");
    public static final Set<String> TERMINAL_ITEM = Set.of("SUCCESS", "FAILED", "CANCELLED", "TIMEOUT");
    public static final int MAX_TARGETS = 200;
    private static final int MAX_GLOBAL_RUNS = 2;
    /** W4.6（W3 终审建议）：受限用户按页扫描 BATCH_RUN 的硬上限；100 行/页 × 50 页 = 5000 行。 */
    static final int MAX_SCOPED_RUN_SCAN_PAGES = 50;
    static final int SCOPED_RUN_SCAN_PAGE_SIZE = 100;
    private static final int MAX_CONTENT_CHARS = 4000;

    private final OpsStore ops;
    private final AgentStore agents;
    private final ConfigStore configs;
    private final DirectQueryExecutor executor;
    private final AgentCommandService commands;
    private final SshExecutor ssh;
    private final PermissionService permissions;
    private final AuditService audit;
    private final SystemConfigProxy systemConfig;
    private final AgentStore agentStore;
    private final TimeService times;

    private final ExecutorService coordinator = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "w3-batch-coordinator");
        t.setDaemon(true);
        return t;
    });
    private final Semaphore runSlots = new Semaphore(MAX_GLOBAL_RUNS);
    private final AtomicLong activeRunId = new AtomicLong(0);

    public BatchService(OpsStore ops, AgentStore agents, ConfigStore configs, DirectQueryExecutor executor,
                        AgentCommandService commands, SshExecutor ssh, PermissionService permissions,
                        AuditService audit, SystemConfigProxy systemConfig, TimeService times) {
        this.ops = ops;
        this.agents = agents;
        this.agentStore = agents;
        this.configs = configs;
        this.executor = executor;
        this.commands = commands;
        this.ssh = ssh;
        this.permissions = permissions;
        this.audit = audit;
        this.systemConfig = systemConfig;
        this.times = times;
    }

    @PreDestroy
    public void shutdown() {
        coordinator.shutdownNow();
    }

    private LocalDateTime now() {
        return times.now().truncatedTo(ChronoUnit.SECONDS);
    }

    private String actor() {
        PermissionService.CurrentUser u = permissions.current();
        return u == null ? "system" : u.username();
    }

    private Map<String, Object> view(Map<String, Object> src, String... timeKeys) {
        Map<String, Object> m = new LinkedHashMap<>(src);
        for (String k : timeKeys) {
            if (m.get(k) instanceof LocalDateTime ldt) {
                m.put(k, times.iso(ldt));
            }
        }
        return m;
    }

    // ------------------------------------------------------------------ tasks

    public Map<String, Object> listTasks() {
        permissions.require(PermissionCatalog.BATCH_VIEW);
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> t : ops.listTasks()) {
            items.add(view(t, "createdAt", "updatedAt"));
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("items", items);
        out.put("total", items.size());
        out.put("scriptEnabled", systemConfig.getInt("agent_script_enabled", 0) == 1);
        return out;
    }

    public Map<String, Object> getTask(long id) {
        permissions.require(PermissionCatalog.BATCH_VIEW);
        return view(requireTask(id), "createdAt", "updatedAt");
    }

    private Map<String, Object> requireTask(long id) {
        Map<String, Object> t = ops.findTask(id);
        if (t == null) {
            throw ApiException.notFound("批量任务不存在: " + id);
        }
        return t;
    }

    private static final class ValidTask {
        String name;
        String type;
        String content;
        String selector;
        int parallelism;
        int timeoutMs;
        boolean enabled;
        String description;
    }

    private ValidTask validateTask(BatchTaskRequest req, Long excludeId) {
        if (req == null) {
            throw ApiException.badRequest("请求体不能为空");
        }
        String name = req.name() == null ? null : req.name().trim();
        if (name == null || name.isEmpty() || name.length() > 200) {
            throw ApiException.badRequest("名称必填且 <= 200 字符");
        }
        if (ops.taskNameTaken(name, excludeId)) {
            throw ApiException.conflict("TASK_NAME_EXISTS", "批量任务名称已存在: " + name);
        }
        String type = req.taskType() == null ? null : req.taskType().trim().toUpperCase(Locale.ROOT);
        if (type == null || !TASK_TYPES.contains(type)) {
            throw ApiException.badRequest("taskType 只能是 SQL/SCRIPT/SSH");
        }
        String content = req.content() == null ? null : req.content().trim();
        if (content == null || content.isEmpty()) {
            throw ApiException.badRequest("content 必填");
        }
        if (content.length() > MAX_CONTENT_CHARS) {
            throw ApiException.badRequest("content 过长（<= " + MAX_CONTENT_CHARS + " 字符）");
        }
        if ("SQL".equals(type)) {
            DirectQueryExecutor.requireReadOnlySql(content, "content");
        } else if ("SCRIPT".equals(type)) {
            if (systemConfig.getInt("agent_script_enabled", 0) != 1) {
                throw ApiException.badRequest("SCRIPT_DISABLED", "脚本批量未开启（需管理员先置 agent_script_enabled=1）");
            }
        }
        String selector = req.targetSelector() == null ? null : req.targetSelector().trim();
        if (selector != null && selector.length() > 1000) {
            throw ApiException.badRequest("targetSelector 过长");
        }
        int parallelism = req.parallelism() == null ? 2 : req.parallelism();
        if (parallelism < 1 || parallelism > 8) {
            throw ApiException.badRequest("parallelism 范围 1-8");
        }
        int timeout = req.timeoutMs() == null ? 30000 : req.timeoutMs();
        if (timeout < 1000 || timeout > 120000) {
            throw ApiException.badRequest("timeoutMs 范围 1000-120000");
        }
        if ("SCRIPT".equals(type) && timeout > 120000) {
            throw ApiException.badRequest("SCRIPT timeoutMs 上限 120000");
        }
        ValidTask v = new ValidTask();
        v.name = name;
        v.type = type;
        v.content = content;
        v.selector = selector;
        v.parallelism = parallelism;
        v.timeoutMs = timeout;
        v.enabled = req.enabled() == null || req.enabled();
        v.description = req.description() == null ? null : req.description().trim();
        if (v.description != null && v.description.length() > 500) {
            throw ApiException.badRequest("description 过长");
        }
        return v;
    }

    public Map<String, Object> createTask(BatchTaskRequest req) {
        permissions.requireSuperAdmin(PermissionCatalog.BATCH_MANAGE);
        ValidTask v = validateTask(req, null);
        long id = ops.nextId();
        ops.insertTask(id, v.name, v.type, v.content, v.selector, v.parallelism, v.timeoutMs, v.enabled,
            v.description, actor(), now());
        audit.success("batch.task.create", "BATCH_TASK", id, Map.of("name", v.name, "taskType", v.type));
        return getTask(id);
    }

    public Map<String, Object> updateTask(long id, BatchTaskRequest req) {
        permissions.requireSuperAdmin(PermissionCatalog.BATCH_MANAGE);
        requireTask(id);
        ValidTask v = validateTask(req, id);
        ops.updateTask(id, v.name, v.type, v.content, v.selector, v.parallelism, v.timeoutMs, v.enabled,
            v.description, now());
        audit.success("batch.task.update", "BATCH_TASK", id, Map.of("name", v.name, "taskType", v.type));
        return getTask(id);
    }

    public Map<String, Object> deleteTask(long id) {
        permissions.requireSuperAdmin(PermissionCatalog.BATCH_MANAGE);
        Map<String, Object> t = requireTask(id);
        for (Map<String, Object> r : ops.listBatchRuns(id, 5)) {
            if ("PENDING".equals(r.get("status")) || "RUNNING".equals(r.get("status"))) {
                throw ApiException.conflict("TASK_RUNNING", "任务仍有运行中的批量运行，暂不能删除");
            }
        }
        ops.deleteTask(id);
        audit.success("batch.task.delete", "BATCH_TASK", id, Map.of("name", String.valueOf(t.get("name"))));
        return Map.of("deleted", true, "id", id);
    }

    /**
     * W3 审计整改 P0-1：批量运行是否全部目标都在当前用户可见对象范围。
     * 仅授权主机 A 的用户不能看到运行在主机 B 上的运行（1 个运行可能覆盖多目标 → 必须全部可见）。
     * superAdmin/后台任务 visible 返回 null → 可见。
     */
    private boolean canViewRun(Map<String, Object> run) {
        String type = String.valueOf(run.get("taskType"));
        Set<Long> visible = "SQL".equals(type) ? permissions.visibleDbIds() : permissions.visibleHostIds();
        if (visible == null) {
            return true;
        }
        List<Map<String, Object>> items = ops.listBatchItems(((Number) run.get("id")).longValue());
        if (items.isEmpty()) {
            return false;
        }
        for (Map<String, Object> it : items) {
            long rid = ((Number) it.get("resourceId")).longValue();
            if (!visible.contains(rid)) {
                return false;
            }
        }
        return true;
    }

    private void denyRun(String permission, long runId) {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("permission", permission);
        d.put("resourceType", "BATCH_RUN");
        d.put("resourceId", runId);
        d.put("reason", "OUT_OF_SCOPE");
        audit.denied(permission, "BATCH_RUN", runId, d);
        throw ApiException.forbidden("FORBIDDEN", "权限不足：批量运行的对象不在授权范围");
    }

    // ------------------------------------------------------------------ runs

    public Map<String, Object> listRuns(Long taskId, Integer limit) {
        permissions.require(PermissionCatalog.BATCH_VIEW);
        int lim = limit == null ? 30 : Math.max(1, Math.min(limit, 200));
        List<Map<String, Object>> items = new ArrayList<>();
        boolean truncated = false;
        boolean scoped = permissions.visibleDbIds() != null || permissions.visibleHostIds() != null;
        if (!scoped) {
            for (Map<String, Object> r : ops.listBatchRuns(taskId, lim)) {
                Map<String, Object> v = view(r, "startedAt", "finishedAt", "createdAt");
                v.remove("taskContent");
                items.add(v);
            }
        } else {
            // W3 审计整改二轮：受限用户按分页扫描，直到凑满 limit 或全量扫完（避免全局前 N 条全不可见时漏记录）。
            // W4.6：扫描页数硬上限（50 页 × 100 行），防止 BATCH_RUN 极大时无界全表扫；达到上限时 scanTruncated=true。
            int offset = 0;
            int pages = 0;
            final int page = SCOPED_RUN_SCAN_PAGE_SIZE;
            while (items.size() < lim) {
                if (pages >= MAX_SCOPED_RUN_SCAN_PAGES) {
                    truncated = true;
                    log.warn("batch run scoped scan capped at {} pages (taskId={}); result may be incomplete",
                        MAX_SCOPED_RUN_SCAN_PAGES, taskId);
                    break;
                }
                List<Map<String, Object>> batch = ops.listBatchRuns(taskId, page, offset);
                pages++;
                if (batch.isEmpty()) {
                    break;
                }
                for (Map<String, Object> r : batch) {
                    // W3 审计整改 P0-1：批量运行列表必须逐项按对象范围过滤（不能只验 batch.view 权限点）。
                    if (!canViewRun(r)) {
                        continue;
                    }
                    Map<String, Object> v = view(r, "startedAt", "finishedAt", "createdAt");
                    v.remove("taskContent");
                    items.add(v);
                    if (items.size() >= lim) {
                        break;
                    }
                }
                if (batch.size() < page) {
                    break;
                }
                offset += page;
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("items", items);
        out.put("total", items.size());
        out.put("scanTruncated", truncated);
        return out;
    }

    public Map<String, Object> getRun(long runId) {
        permissions.require(PermissionCatalog.BATCH_VIEW);
        Map<String, Object> r = ops.findBatchRun(runId);
        if (r == null) {
            throw ApiException.notFound("批量运行不存在: " + runId);
        }
        if (!canViewRun(r)) {
            denyRun("batch.view", runId);
        }
        Map<String, Object> out = view(r, "startedAt", "finishedAt", "createdAt");
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> it : ops.listBatchItems(runId)) {
            items.add(view(it, "startedAt", "finishedAt"));
        }
        out.put("items", items);
        return out;
    }

    /** 发起批量运行：解析目标、写运行+明细快照，异步执行。 */
    public Map<String, Object> startRun(long taskId, BatchRunRequest req) {
        permissions.require(PermissionCatalog.BATCH_MANAGE);
        Map<String, Object> task = requireTask(taskId);
        if (!Boolean.TRUE.equals(task.get("enabled"))) {
            throw ApiException.conflict("TASK_DISABLED", "批量任务已停用");
        }
        String type = String.valueOf(task.get("taskType"));
        // R2.3：SCRIPT 运行启动前复查平台脚本开关（创建任务后管理员可能已关闭）。
        if ("SCRIPT".equals(type) && systemConfig.getInt("agent_script_enabled", 0) != 1) {
            throw ApiException.badRequest("SCRIPT_DISABLED", "脚本批量未开启（需管理员先置 agent_script_enabled=1）");
        }
        List<Long> targets = resolveTargets(type, task, req == null ? null : req.targetIds());
        List<Object> ids = new ArrayList<>();
        for (Long tid : targets) {
            permissions.require(PermissionCatalog.BATCH_MANAGE, "SQL".equals(type) ? "DB" : "HOST", tid);
        }
        // W3 审计整改 P1：先占全局并发槽位再写运行/明细，避免 429 时留下永远 PENDING 的孤儿项。
        if (!runSlots.tryAcquire()) {
            throw new ApiException(org.springframework.http.HttpStatus.TOO_MANY_REQUESTS, "TOO_MANY_RUNS",
                "同时运行的批量任务已达上限，请稍后再试");
        }
        final PermissionService.CurrentUser actorUser = permissions.current();
        long useRunId;
        try {
            LocalDateTime now = now();
            useRunId = ops.insertBatchRun(ops.nextId(), taskId, String.valueOf(task.get("name")), type,
                String.valueOf(task.get("content")), "RUNNING", now, actor(), targets.size(), now);
            for (Long tid : targets) {
                ops.insertBatchItem(ops.nextId(), useRunId, "SQL".equals(type) ? "DB" : "HOST", tid,
                    resourceName(type, tid));
            }
            Map<String, Object> detail = new LinkedHashMap<>();
            detail.put("taskId", taskId);
            detail.put("taskType", type);
            detail.put("targets", targets.size());
            audit.success("batch.run.create", "BATCH_RUN", useRunId, detail);
        } catch (RuntimeException e) {
            runSlots.release();
            throw e;
        }
        final long finalRunId = useRunId;
        try {
            coordinator.submit(() -> {
                // W3 审计整改 P1：后台执行线程恢复发起人的 AuthContext，保证子项/命令审计记录到真实操作人。
                try {
                    if (actorUser != null) {
                        AuthContext.set(new AuthContext.Session(actorUser, -1L, null));
                    }
                    executeRun(finalRunId, task, targets, actorUser);
                } catch (RuntimeException e) {
                    log.error("batch run {} failed: {}", finalRunId, e.getMessage(), e);
                    ops.finishBatchRunIfActive(finalRunId, "FAILED", now(), "批量运行异常：" + e.getMessage());
                    failUnterminatedItems(finalRunId, "批量运行异常，子项未完成");
                } finally {
                    AuthContext.clear();
                    runSlots.release();
                }
            });
        } catch (RuntimeException e) {
            // R2.3：提交线程池失败（如已关闭）不能泄漏 runSlots，也不留永远 RUNNING 的运行。
            log.error("batch run {} submit failed: {}", finalRunId, e.getMessage(), e);
            ops.finishBatchRunIfActive(finalRunId, "FAILED", now(), "批量运行提交失败：" + e.getMessage());
            failUnterminatedItems(finalRunId, "批量运行提交失败，子项未完成");
            runSlots.release();
            throw e;
        }
        return getRun(finalRunId);
    }

    private String resourceName(String type, long id) {
        try {
            if ("SQL".equals(type)) {
                var db = configs.findDb(id);
                return db == null ? String.valueOf(id) : db.name();
            }
            Host h = agentStore.findHostById(id);
            return h == null ? String.valueOf(id) : h.name();
        } catch (RuntimeException e) {
            return String.valueOf(id);
        }
    }

    private List<Long> resolveTargets(String type, Map<String, Object> task, List<Long> explicit) {
        Set<Long> visible = "SQL".equals(type) ? permissions.visibleDbIds() : permissions.visibleHostIds();
        List<Long> out = new ArrayList<>();
        if (explicit != null && !explicit.isEmpty()) {
            for (Long id : explicit) {
                if (id == null) {
                    throw ApiException.badRequest("targetIds 含空值");
                }
                if (visible != null && !visible.contains(id)) {
                    permissions.require(PermissionCatalog.BATCH_MANAGE, "SQL".equals(type) ? "DB" : "HOST", id);
                }
                out.add(id);
            }
        } else {
            String selector = task.get("targetSelector") == null ? null : String.valueOf(task.get("targetSelector")).trim();
            if (selector == null || selector.isEmpty()) {
                throw ApiException.badRequest("未指定 targetIds 且任务没有 targetSelector");
            }
            if ("ALL".equalsIgnoreCase(selector)) {
                // W3 审计整改 P1：SQL 的 ALL 选择器对所有角色一律拒绝（避免超管/非超管行为不一致）；
                // HOST 的 ALL：超级管理员取全部主机，受限用户取其可见主机。
                if ("SQL".equals(type)) {
                    throw ApiException.badRequest("SQL 批量不支持 ALL 选择器，请显式给出 targetIds");
                }
                if (visible == null) {
                    for (var h : agents.listHosts()) {
                        out.add(h.id());
                    }
                } else {
                    out.addAll(visible);
                }
            } else {
                for (String part : selector.split(",")) {
                    try {
                        out.add(Long.parseLong(part.trim()));
                    } catch (NumberFormatException e) {
                        throw ApiException.badRequest("targetSelector 只能是 ALL 或逗号分隔的资源 ID");
                    }
                }
            }
        }
        // dedupe preserving order
        LinkedHashSet<Long> uniq = new LinkedHashSet<>(out);
        if (uniq.isEmpty()) {
            throw ApiException.badRequest("目标列表为空");
        }
        if (uniq.size() > MAX_TARGETS) {
            throw ApiException.badRequest("单次最多 " + MAX_TARGETS + " 个目标");
        }
        return new ArrayList<>(uniq);
    }

    private void executeRun(long runId, Map<String, Object> task, List<Long> targets,
                            PermissionService.CurrentUser actorUser) {
        String type = String.valueOf(task.get("taskType"));
        String content = String.valueOf(task.get("content"));
        int parallelism = Math.max(1, Math.min(8, ((Number) task.get("parallelism")).intValue()));
        int timeoutMs = ((Number) task.get("timeoutMs")).intValue();
        List<Map<String, Object>> items = ops.listBatchItems(runId);
        ExecutorService pool = Executors.newFixedThreadPool(Math.min(parallelism, Math.max(1, items.size())));
        try {
            List<Future<Map<String, Object>>> futures = new ArrayList<>();
            List<Long> futureItemIds = new ArrayList<>();
            for (Map<String, Object> item : items) {
                // W3 审计整改二轮：AuthContext 是普通 ThreadLocal，coordinator 线程的设置不会传给子线程池；
                // 每个执行项线程同样恢复发起人上下文（命令 CREATED_BY / batch.run.item 审计的真实操作人）。
                futures.add(pool.submit(() -> {
                    if (actorUser != null) {
                        AuthContext.set(new AuthContext.Session(actorUser, -1L, null));
                    }
                    try {
                        return executeItem(runId, task, item, type, content, timeoutMs);
                    } finally {
                        AuthContext.clear();
                    }
                }));
                futureItemIds.add(((Number) item.get("id")).longValue());
            }
            for (int i = 0; i < futures.size(); i++) {
                try {
                    futures.get(i).get(timeoutMs + 30000L, TimeUnit.MILLISECONDS);
                } catch (TimeoutException te) {
                    // W3 审计整改 P1：等待超时的子项不能永远停在 RUNNING/PENDING —— 服务端明确标 TIMEOUT。
                    futures.get(i).cancel(true);
                    long stuckId = futureItemIds.get(i);
                    Map<String, Object> it = ops.findBatchItem(stuckId);
                    if (it != null && ("RUNNING".equals(it.get("status")) || "PENDING".equals(it.get("status")))) {
                        ops.finishBatchItem(stuckId, "TIMEOUT", null, null, "服务端等待结果超时", null, now(), null);
                    }
                    log.warn("batch item wait timeout runId={} itemId={}", runId, stuckId);
                } catch (InterruptedException ie) {
                    // R2.3：中断分支恢复中断标记，并把所有尚未终结的子项明确置 FAILED（不得停留在 RUNNING）。
                    Thread.currentThread().interrupt();
                    failUnterminatedItems(runId, "批量运行被中断，子项未完成");
                    log.warn("batch item wait interrupted runId={}: {}", runId, ie.getMessage());
                    break;
                } catch (java.util.concurrent.ExecutionException ee) {
                    Throwable cause = ee.getCause() == null ? ee : ee.getCause();
                    log.warn("batch item wait failed runId={}: {}", runId, cause.getMessage());
                    failUnterminatedItem(futureItemIds.get(i), "批量运行异常，子项未完成：" + cause.getMessage());
                } catch (Exception e) {
                    log.warn("batch item wait failed runId={}: {}", runId, e.getMessage());
                }
            }
        } catch (RuntimeException e) {
            log.error("batch execute error runId={}: {}", runId, e.getMessage(), e);
        } finally {
            pool.shutdownNow();
        }
        Map<String, Object> run = ops.findBatchRun(runId);
        boolean cancel = Boolean.TRUE.equals(run.get("cancelRequested"));
        ops.refreshBatchRunCounts(runId);
        Map<String, Object> after = ops.findBatchRun(runId);
        int total = ((Number) after.get("totalItems")).intValue();
        int ok = ((Number) after.get("okCount")).intValue();
        int fail = ((Number) after.get("failCount")).intValue();
        String status = cancel ? "CANCELLED" : (fail == 0 && ok == total ? "SUCCESS" : "FAILED");
        ops.finishBatchRunIfActive(runId, status, now(), null);
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("status", status);
        detail.put("totalItems", total);
        detail.put("okCount", ok);
        detail.put("failCount", fail);
        audit.success("batch.run.finish", "BATCH_RUN", runId, detail);
    }

    private Map<String, Object> executeItem(long runId, Map<String, Object> task, Map<String, Object> item,
                                            String type, String content, int timeoutMs) {
        long itemId = ((Number) item.get("id")).longValue();
        long resourceId = ((Number) item.get("resourceId")).longValue();
        long t0 = System.currentTimeMillis();
        if (cancelRequested(runId) || Boolean.TRUE.equals(task.get("cancelRequested"))) {
            ops.finishBatchItem(itemId, "CANCELLED", null, null, "用户取消：项尚未开始", 0L, now(), null);
            return Map.of("itemId", itemId, "status", "CANCELLED");
        }
        if (ops.markBatchItemRunning(itemId, now()) == 0) {
            return Map.of("itemId", itemId, "status", "SKIPPED");
        }
        String status;
        Integer exit = null;
        String resultText = null;
        String errorText = null;
        String commandId = null;
        try {
            if ("SQL".equals(type)) {
                DirectQueryExecutor.QueryResult qr = executor.query(resourceId, content, timeoutMs, 200);
                if (qr.ok()) {
                    status = "SUCCESS";
                    exit = 0;
                    resultText = DirectQueryExecutor.renderText(qr, 4000);
                } else {
                    status = "FAILED";
                    exit = 1;
                    errorText = qr.errorText();
                }
            } else if ("SSH".equals(type)) {
                SshExecutor.SshResult sr = ssh.execute(resourceId, content, timeoutMs);
                exit = sr.exitCode();
                resultText = mergeOutput(sr.stdout(), sr.stderr());
                if (sr.ok()) {
                    status = "SUCCESS";
                } else if (sr.timedOut()) {
                    status = "TIMEOUT";
                } else {
                    status = "FAILED";
                }
                if (!sr.ok()) {
                    errorText = sr.error() + ((sr.stderr() == null || sr.stderr().isBlank()) ? "" : " | " + sr.stderr());
                }
            } else {
                // SCRIPT via Agent controlled command (script.run)
                Host host = agentStore.findHostById(resourceId);
                if (host == null) {
                    throw new ApiException(org.springframework.http.HttpStatus.NOT_FOUND, "NOT_FOUND", "主机不存在");
                }
                AgentNode agent = agentStore.findAgentByHostId(resourceId);
                if (agent == null) {
                    throw new ApiException(org.springframework.http.HttpStatus.CONFLICT, "AGENT_NOT_FOUND", "主机没有关联 Agent");
                }
                Map<String, Object> params = new LinkedHashMap<>();
                params.put("script", content);
                params.put("sha256", InspectionService.sha256Hex(content.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
                params.put("interpreter", "sh");
                String label = String.valueOf(task.get("name"));
                params.put("label", label.length() > 80 ? label.substring(0, 80) : label);
                int timeoutSec = Math.max(1, Math.min(120, (timeoutMs + 999) / 1000));
                CommandCreateRequest cr = new CommandCreateRequest("script.run", params, timeoutSec, timeoutSec + 60,
                    "batch:" + runId + ":" + itemId);
                Map<String, Object> cmd = commands.create(resourceId, cr);
                commandId = String.valueOf(cmd.get("commandId"));
                ops.setBatchItemCommand(itemId, commandId);
                // poll command state until terminal or deadline
                long deadline = System.currentTimeMillis() + timeoutMs + 15000L;
                String cstatus = String.valueOf(cmd.get("status"));
                Map<String, Object> cview = cmd;
                while (!"SUCCEEDED".equals(cstatus) && !"FAILED".equals(cstatus) && !"TIMEOUT".equals(cstatus)
                    && !"CANCELLED".equals(cstatus) && !"EXPIRED".equals(cstatus) && System.currentTimeMillis() < deadline) {
                    try {
                        Thread.sleep(1000L);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                    if (cancelRequested(runId)) {
                        try {
                            commands.cancel(commandId);
                        } catch (RuntimeException ignored) {
                        }
                    }
                    cview = commands.get(commandId);
                    cstatus = String.valueOf(cview.get("status"));
                }
                resultText = stringify(cview.get("resultJson"));
                if ("SUCCEEDED".equals(cstatus)) {
                    status = "SUCCESS";
                    exit = 0;
                } else if ("TIMEOUT".equals(cstatus)) {
                    status = "TIMEOUT";
                    errorText = stringify(cview.get("resultMessage"));
                } else if ("CANCELLED".equals(cstatus)) {
                    status = "CANCELLED";
                    errorText = "命令已取消";
                } else if ("FAILED".equals(cstatus) || "EXPIRED".equals(cstatus)) {
                    status = "FAILED";
                    errorText = stringify(cview.get("resultMessage"));
                } else {
                    status = "TIMEOUT";
                    errorText = "等待 Agent 回执超时（commandId=" + commandId + "）";
                }
            }
        } catch (ApiException e) {
            status = "FAILED";
            errorText = e.code() + ": " + e.getMessage();
        } catch (RuntimeException e) {
            status = "FAILED";
            errorText = "执行异常: " + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
        }
        long elapsed = System.currentTimeMillis() - t0;
        ops.finishBatchItem(itemId, status, exit, resultText, errorText, elapsed, now(), commandId);
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("itemId", itemId);
        d.put("status", status);
        d.put("resourceType", item.get("resourceType"));
        d.put("resourceId", resourceId);
        audit.success("batch.run.item", "BATCH_RUN_ITEM", itemId, d);
        return d;
    }

    /** R2.3：把单个仍未终结（PENDING/RUNNING）的批量子项明确置 FAILED。 */
    private void failUnterminatedItem(long itemId, String reason) {
        try {
            Map<String, Object> it = ops.findBatchItem(itemId);
            if (it != null && ("RUNNING".equals(it.get("status")) || "PENDING".equals(it.get("status")))) {
                ops.finishBatchItem(itemId, "FAILED", null, null, reason, null, now(), null);
            }
        } catch (RuntimeException e) {
            log.warn("batch item {} failed-state write failed: {}", itemId, e.getMessage());
        }
    }

    /** R2.3：把整个运行中仍未终结的子项全部置 FAILED，避免运行结束后残留 RUNNING 明细。 */
    private void failUnterminatedItems(long runId, String reason) {
        try {
            for (Map<String, Object> it : ops.listBatchItems(runId)) {
                Object st = it.get("status");
                if ("RUNNING".equals(st) || "PENDING".equals(st)) {
                    if (it.get("id") instanceof Number n) {
                        ops.finishBatchItem(n.longValue(), "FAILED", null, null, reason, null, now(), null);
                    }
                }
            }
        } catch (RuntimeException e) {
            log.warn("batch run {} unterminated-items cleanup failed: {}", runId, e.getMessage());
        }
    }

    private static String stringify(Object o) {
        if (o == null) {
            return null;
        }
        String s = String.valueOf(o);
        return s.length() > 3900 ? s.substring(0, 3900) : s;
    }

    private static String mergeOutput(String stdout, String stderr) {
        String s = (stdout == null ? "" : stdout);
        if (stderr != null && !stderr.isBlank()) {
            s = s + (s.isEmpty() ? "" : "\n") + "[stderr]\n" + stderr;
        }
        return SshExecutor.cutUtf8WithMarker(s, 4000);
    }

    private boolean cancelRequested(long runId) {
        try {
            Map<String, Object> r = ops.findBatchRun(runId);
            return r != null && Boolean.TRUE.equals(r.get("cancelRequested"));
        } catch (RuntimeException e) {
            return false;
        }
    }

    public Map<String, Object> cancelRun(long runId) {
        permissions.require(PermissionCatalog.BATCH_MANAGE);
        Map<String, Object> r = ops.findBatchRun(runId);
        if (r == null) {
            throw ApiException.notFound("批量运行不存在: " + runId);
        }
        if (!canViewRun(r)) {
            denyRun("batch.manage", runId);
        }
        String status = String.valueOf(r.get("status"));
        if (Set.of("SUCCESS", "FAILED", "CANCELLED").contains(status)) {
            throw ApiException.conflict("RUN_TERMINAL", "批量运行已结束，不能取消");
        }
        ops.requestCancelBatchRun(runId);
        int cancelled = ops.cancelPendingBatchItems(runId, now());
        // running SCRIPT items: best-effort cancel underlying command
        for (Map<String, Object> it : ops.listBatchItems(runId)) {
            if ("RUNNING".equals(it.get("status")) && it.get("commandId") != null) {
                try {
                    commands.cancel(String.valueOf(it.get("commandId")));
                } catch (RuntimeException ignored) {
                }
            }
        }
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("cancelledPending", cancelled);
        audit.success("batch.run.cancel", "BATCH_RUN", runId, d);
        // if no running items remain, finalize now (otherwise coordinator will do so)
        boolean anyRunning = ops.listBatchItems(runId).stream().anyMatch(i -> "RUNNING".equals(i.get("status")));
        if (!anyRunning) {
            ops.finishBatchRunIfActive(runId, "CANCELLED", now(), "用户取消");
        }
        return getRun(runId);
    }
}