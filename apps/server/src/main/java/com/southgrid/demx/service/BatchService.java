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
        permissions.require(PermissionCatalog.BATCH_MANAGE);
        ValidTask v = validateTask(req, null);
        long id = ops.nextId();
        ops.insertTask(id, v.name, v.type, v.content, v.selector, v.parallelism, v.timeoutMs, v.enabled,
            v.description, actor(), now());
        audit.success("batch.task.create", "BATCH_TASK", id, Map.of("name", v.name, "taskType", v.type));
        return getTask(id);
    }

    public Map<String, Object> updateTask(long id, BatchTaskRequest req) {
        permissions.require(PermissionCatalog.BATCH_MANAGE);
        requireTask(id);
        ValidTask v = validateTask(req, id);
        ops.updateTask(id, v.name, v.type, v.content, v.selector, v.parallelism, v.timeoutMs, v.enabled,
            v.description, now());
        audit.success("batch.task.update", "BATCH_TASK", id, Map.of("name", v.name, "taskType", v.type));
        return getTask(id);
    }

    public Map<String, Object> deleteTask(long id) {
        permissions.require(PermissionCatalog.BATCH_MANAGE);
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

    // ------------------------------------------------------------------ runs

    public Map<String, Object> listRuns(Long taskId, Integer limit) {
        permissions.require(PermissionCatalog.BATCH_VIEW);
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> r : ops.listBatchRuns(taskId, limit)) {
            Map<String, Object> v = view(r, "startedAt", "finishedAt", "createdAt");
            v.remove("taskContent");
            items.add(v);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("items", items);
        out.put("total", items.size());
        return out;
    }

    public Map<String, Object> getRun(long runId) {
        permissions.require(PermissionCatalog.BATCH_VIEW);
        Map<String, Object> r = ops.findBatchRun(runId);
        if (r == null) {
            throw ApiException.notFound("批量运行不存在: " + runId);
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
        List<Long> targets = resolveTargets(type, task, req == null ? null : req.targetIds());
        List<Object> ids = new ArrayList<>();
        for (Long tid : targets) {
            permissions.require(PermissionCatalog.BATCH_MANAGE, "SQL".equals(type) ? "DB" : "HOST", tid);
        }
        long runId = ops.nextId();
        LocalDateTime now = now();
        long realRunId = ops.insertBatchRun(runId, taskId, String.valueOf(task.get("name")), type,
            String.valueOf(task.get("content")), "RUNNING", now, actor(), targets.size(), now);
        for (Long tid : targets) {
            ops.insertBatchItem(ops.nextId(), realRunId, "SQL".equals(type) ? "DB" : "HOST", tid,
                resourceName(type, tid));
        }
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("taskId", taskId);
        detail.put("taskType", type);
        detail.put("targets", targets.size());
        audit.success("batch.run.create", "BATCH_RUN", realRunId, detail);
        if (!runSlots.tryAcquire()) {
            ops.finishBatchRun(realRunId, "FAILED", now(), "全局并发批量运行已达上限（" + MAX_GLOBAL_RUNS + "），未执行");
            throw new ApiException(org.springframework.http.HttpStatus.TOO_MANY_REQUESTS, "TOO_MANY_RUNS",
                "同时运行的批量任务已达上限，请稍后再试");
        }
        final long useRunId = realRunId;
        coordinator.submit(() -> {
            try {
                executeRun(useRunId, task, targets);
            } catch (RuntimeException e) {
                log.error("batch run {} failed: {}", useRunId, e.getMessage(), e);
                ops.finishBatchRun(useRunId, "FAILED", now(), "批量运行异常：" + e.getMessage());
            } finally {
                runSlots.release();
            }
        });
        return getRun(useRunId);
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
                if (visible == null) {
                    for (var h : agents.listHosts()) {
                        out.add(h.id());
                    }
                    if ("SQL".equals(type)) {
                        throw ApiException.badRequest("ALL 作为数据库目标选择器需要显式 targetIds（避免误覆盖全部实例）");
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

    private void executeRun(long runId, Map<String, Object> task, List<Long> targets) {
        String type = String.valueOf(task.get("taskType"));
        String content = String.valueOf(task.get("content"));
        int parallelism = Math.max(1, Math.min(8, ((Number) task.get("parallelism")).intValue()));
        int timeoutMs = ((Number) task.get("timeoutMs")).intValue();
        List<Map<String, Object>> items = ops.listBatchItems(runId);
        ExecutorService pool = Executors.newFixedThreadPool(Math.min(parallelism, Math.max(1, items.size())));
        try {
            List<Future<Map<String, Object>>> futures = new ArrayList<>();
            for (Map<String, Object> item : items) {
                futures.add(pool.submit(() -> executeItem(runId, task, item, type, content, timeoutMs)));
            }
            for (Future<Map<String, Object>> f : futures) {
                try {
                    f.get(timeoutMs + 30000L, TimeUnit.MILLISECONDS);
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
        ops.finishBatchRun(runId, status, now(), null);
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
        return s.length() > 4000 ? s.substring(0, 4000) : s;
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
            ops.finishBatchRun(runId, "CANCELLED", now(), "用户取消");
        }
        return getRun(runId);
    }
}
