package com.southgrid.demx.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.southgrid.demx.common.ApiException;
import com.southgrid.demx.common.TimeService;
import com.southgrid.demx.common.WebRequestContext;
import com.southgrid.demx.config.DemxProperties;
import com.southgrid.demx.store.AuditStore;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.lang.reflect.Array;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * W1.2 审计服务（跨模块固定签名，见 docs/design/W1-实现契约_20261218.md §2）。
 *
 * <pre>
 * void success(String action, String resourceType, Object resourceId, Map&lt;String,Object&gt; detail);
 * void failure(String action, String resourceType, Object resourceId, Map&lt;String,Object&gt; detail);
 * void denied (String action, String resourceType, Object resourceId, Map&lt;String,Object&gt; detail);
 * void record (String actorName, String action, String result, String resourceType, Object resourceId,
 *              Map&lt;String,Object&gt; detail);
 * </pre>
 *
 * <p>设计要点：</p>
 * <ul>
 *   <li><b>脱敏</b>：detail 在写入前递归处理；键名包含 password/passwd/pwd/token/secret/key/cookie/
 *       authorization/credential 等敏感片段的条目一律替换为 {@code "***"}，不再尝试保留掩码。</li>
 *   <li><b>限长</b>：单个字符串 500 字符、集合/映射 50 项、嵌套深度 4；最终 JSON 不超过
 *       {@value #MAX_DETAIL_CHARS} 字符，超出时只保留截断标记与原始长度。</li>
 *   <li><b>只追加</b>：本服务与 AuditStore 均不提供修改/删除审计的入口。</li>
 *   <li><b>不拖垮业务</b>：审计写入失败只记录错误日志，不向上抛异常；关键认证/变更操作在业务
 *       成功/失败路径上都会调用本服务（登录失败、锁定、越权拒绝、CSRF 拒绝等），若审计持续失败，
 *       错误日志会带 action/result 便于告警。这样审计故障不会把“已成功”的变更变成 500/半成功状态。</li>
 * </ul>
 */
@Service
public class AuditService {
    private static final Logger log = LoggerFactory.getLogger(AuditService.class);

    public static final String RESULT_SUCCESS = "SUCCESS";
    public static final String RESULT_FAILURE = "FAILURE";
    public static final String RESULT_DENIED = "DENIED";
    private static final Set<String> RESULTS = Set.of(RESULT_SUCCESS, RESULT_FAILURE, RESULT_DENIED);

    public static final int MAX_DETAIL_CHARS = 8192;
    private static final int MAX_STRING_CHARS = 500;
    private static final int MAX_COLLECTION_ITEMS = 50;
    private static final int MAX_MAP_ITEMS = 50;
    private static final int MAX_DEPTH = 4;
    private static final int MIN_PAGE_SIZE = 1;
    private static final int MAX_PAGE_SIZE = 200;
    private static final int DEFAULT_PAGE_SIZE = 20;

    private final AuditStore store;
    private final ObjectMapper json;
    private final TimeService times;
    private final DemxProperties props;
    /** R3.3：有界审计队列（满则丢弃 + 计数，不阻塞业务线程）。 */
    public static final int DEFAULT_QUEUE_CAPACITY = 4096;
    private static final long SHUTDOWN_DRAIN_TIMEOUT_MS = 5000;
    private final BlockingQueue<AuditStore.NewAudit> queue;
    private final AtomicLong enqueued = new AtomicLong();
    private final AtomicLong written = new AtomicLong();
    private final AtomicLong dropped = new AtomicLong();
    private final AtomicLong failed = new AtomicLong();
    private final AtomicBoolean closing = new AtomicBoolean(false);
    private volatile Thread writerThread;
    private volatile long shutdownDrainTimeoutMs = SHUTDOWN_DRAIN_TIMEOUT_MS;

    @org.springframework.beans.factory.annotation.Autowired
    public AuditService(AuditStore store, ObjectMapper json, TimeService times, DemxProperties props) {
        this(store, json, times, props, DEFAULT_QUEUE_CAPACITY);
    }

    /** 测试用：可指定队列容量。 */
    AuditService(AuditStore store, ObjectMapper json, TimeService times, DemxProperties props, int queueCapacity) {
        this.store = store;
        this.json = json;
        this.times = times;
        this.props = props;
        this.queue = new ArrayBlockingQueue<>(Math.max(1, queueCapacity));
    }

    /** R3.3：Spring 启动单线程 audit-writer 消费者。手工 new 的单测不会自动起线程。 */
    @PostConstruct
    public void startWriter() {
        if (writerThread != null) {
            return;
        }
        Thread t = new Thread(this::writerLoop, "audit-writer");
        t.setDaemon(true);
        writerThread = t;
        t.start();
    }

    // ------------------------------------------------------------------ 固定 API

    public void success(String action, String resourceType, Object resourceId, Map<String, Object> detail) {
        writeCurrent(action, RESULT_SUCCESS, resourceType, resourceId, detail);
    }

    public void failure(String action, String resourceType, Object resourceId, Map<String, Object> detail) {
        writeCurrent(action, RESULT_FAILURE, resourceType, resourceId, detail);
    }

    public void denied(String action, String resourceType, Object resourceId, Map<String, Object> detail) {
        writeCurrent(action, RESULT_DENIED, resourceType, resourceId, detail);
    }

    /** 显式操作人（登录失败/后台任务/无会话事件）；actorUserId 在能匹配当前会话/显式重载时填充。 */
    public void record(String actorName, String action, String result, String resourceType, Object resourceId,
                       Map<String, Object> detail) {
        Long actorUserId = null;
        AuthContext.Session ctx = AuthContext.get();
        if (ctx != null && ctx.user() != null && actorName != null
            && actorName.equalsIgnoreCase(ctx.user().username())) {
            actorUserId = ctx.user().id();
        } else if (actorName != null && !props.getAuth().isEnabled() && "admin".equalsIgnoreCase(actorName)) {
            actorUserId = 0L;
        }
        write(actorName, actorUserId, action, result, resourceType, resourceId, detail);
    }

    /**
     * 扩展重载：需要明确记录操作人 ID 时使用（如登录成功时用户尚未进入会话上下文）。
     * 不改变契约中 {@code record(actorName, action, result, ...)} 的签名。
     */
    public void record(String actorName, Long actorUserId, String action, String result, String resourceType,
                       Object resourceId, Map<String, Object> detail) {
        write(actorName, actorUserId, action, result, resourceType, resourceId, detail);
    }

    // ------------------------------------------------------------------ 写入

    private void writeCurrent(String action, String result, String resourceType, Object resourceId,
                              Map<String, Object> detail) {
        AuthContext.Session ctx = AuthContext.get();
        if (ctx != null && ctx.user() != null) {
            write(ctx.user().username(), ctx.user().id(), action, result, resourceType, resourceId, detail);
            return;
        }
        if (!props.getAuth().isEnabled() && ctx == null) {
            // 显式关闭认证的开发模式：合成管理员 id=0（与 PermissionService 一致）
            write("admin", 0L, action, result, resourceType, resourceId, detail);
            return;
        }
        // 后台任务或无法识别的调用：不伪造操作人
        write("system", null, action, result, resourceType, resourceId, detail);
    }

    private void write(String actorName, Long actorUserId, String action, String result, String resourceType,
                       Object resourceId, Map<String, Object> detail) {
        try {
            String normalizedResult = result == null ? RESULT_SUCCESS : result.trim().toUpperCase(Locale.ROOT);
            if (!RESULTS.contains(normalizedResult)) {
                normalizedResult = RESULT_FAILURE;
            }
            WebRequestContext.Meta meta = WebRequestContext.get();
            AuditStore.NewAudit row = new AuditStore.NewAudit(
                times.now().withNano(0),
                actorUserId,
                cut(actorName == null ? "system" : actorName, 128),
                cut(action == null || action.isBlank() ? "unknown" : action.trim(), 96),
                normalizedResult,
                cut(resourceType == null ? null : resourceType.trim().toUpperCase(Locale.ROOT), 32),
                cut(resourceId == null ? null : String.valueOf(resourceId), 128),
                detailJson(detail),
                meta == null ? null : cut(meta.requestId(), 64),
                meta == null ? null : cut(meta.clientIp(), 64));
            // R3.3：不再在业务线程里同步 REQUIRES_NEW 写审计；事务活跃时注册 afterCompletion，提交/回滚后入队。
            enqueue(row, normalizedResult);
        } catch (RuntimeException e) {
            // 审计故障不改变业务结果；不打印 detail，避免任何敏感值经日志泄漏。
            log.error("audit write failed action={} result={} resourceType={} cause={}", action, result, resourceType,
                e.getClass().getSimpleName() + ": " + e.getMessage());
        }
    }

    /** R3.3：按事务完成时机入队；SUCCESS 仅提交后入队，FAILURE/DENIED 提交或回滚都保留。 */
    private void enqueue(AuditStore.NewAudit row, String normalizedResult) {
        if (TransactionSynchronizationManager.isActualTransactionActive()
            && TransactionSynchronizationManager.isSynchronizationActive()) {
            try {
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override
                    public void afterCompletion(int status) {
                        try {
                            if (RESULT_SUCCESS.equals(normalizedResult)) {
                                if (status == TransactionSynchronization.STATUS_COMMITTED) {
                                    offer(row);
                                }
                            } else {
                                // FAILURE/DENIED：无论外层提交还是回滚都必须留下审计记录。
                                offer(row);
                            }
                        } catch (RuntimeException e) {
                            log.error("audit enqueue after completion failed action={} result={} cause={}",
                                row.action(), row.result(), e.getClass().getSimpleName());
                        }
                    }
                });
            } catch (RuntimeException e) {
                // 注册同步失败时回退直接入队（不漏审计，也不让异常影响业务）。
                offer(row);
            }
            return;
        }
        offer(row);
    }

    private void offer(AuditStore.NewAudit row) {
        if (!queue.offer(row)) {
            long n = dropped.incrementAndGet();
            log.error("audit queue full (capacity={}): audit record dropped total={} action={} result={}",
                queue.size() + queue.remainingCapacity(), n, row.action(), row.result());
            return;
        }
        enqueued.incrementAndGet();
    }

    private void writerLoop() {
        while (true) {
            try {
                AuditStore.NewAudit row = queue.poll(200, TimeUnit.MILLISECONDS);
                if (row != null) {
                    try {
                        store.insert(row);
                        written.incrementAndGet();
                    } catch (RuntimeException e) {
                        failed.incrementAndGet();
                        log.error("audit write failed action={} result={} resourceType={} cause={}", row.action(),
                            row.result(), row.resourceType(), e.getClass().getSimpleName() + ": " + e.getMessage());
                    }
                    continue;
                }
                if (closing.get()) {
                    return;
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    /** 队列/写入统计（暴露到 /api/system/status）。 */
    public Map<String, Object> statistics() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("capacity", queue.size() + queue.remainingCapacity());
        m.put("queueDepth", queue.size());
        m.put("enqueued", enqueued.get());
        m.put("written", written.get());
        m.put("dropped", dropped.get());
        m.put("failed", failed.get());
        Thread t = writerThread;
        m.put("writerAlive", t != null && t.isAlive());
        return m;
    }

    /** 测试用：调整优雅关闭的排空等待超时（默认 5s）。 */
    void setShutdownDrainTimeoutMs(long ms) {
        this.shutdownDrainTimeoutMs = Math.max(1, ms);
    }

    /**
     * R3.3：@PreDestroy 等待队列排空并优雅结束 audit-writer；最多等 shutdownDrainTimeoutMs，
     * 不无限阻塞关闭过程；超时则中断线程并记录剩余数量。
     */
    @PreDestroy
    public void shutdown() {
        closing.set(true);
        Thread t = writerThread;
        if (t == null) {
            return;
        }
        long deadline = System.currentTimeMillis() + shutdownDrainTimeoutMs;
        while (!queue.isEmpty() && System.currentTimeMillis() < deadline) {
            try {
                Thread.sleep(20);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        if (!queue.isEmpty()) {
            log.warn("audit queue not drained within {}ms; remaining={}", shutdownDrainTimeoutMs, queue.size());
        }
        try {
            t.join(Math.max(1, deadline - System.currentTimeMillis()));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (t.isAlive()) {
            t.interrupt();
            try {
                t.join(1000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private static String cut(String value, int max) {
        if (value == null) {
            return null;
        }
        return value.length() <= max ? value : value.substring(0, max);
    }

    // ------------------------------------------------------------------ 脱敏/限长（公开为包内可测）

    /**
     * 把 detail 处理为可安全落库的 JSON 文本。
     * 空 detail 写 SQL NULL（而不是 "{}"），便于查询侧区分“无明细”。
     */
    String detailJson(Map<String, Object> detail) {
        if (detail == null || detail.isEmpty()) {
            return null;
        }
        try {
            Object sanitized = sanitizeValue(detail, 0);
            String text = json.writeValueAsString(sanitized);
            if (text.length() > MAX_DETAIL_CHARS) {
                Map<String, Object> truncated = new LinkedHashMap<>();
                truncated.put("_truncated", true);
                truncated.put("originalLength", text.length());
                return json.writeValueAsString(truncated);
            }
            return text;
        } catch (Exception e) {
            Map<String, Object> fallback = new LinkedHashMap<>();
            fallback.put("_unserializable", true);
            try {
                return json.writeValueAsString(fallback);
            } catch (Exception ignored) {
                return null;
            }
        }
    }

    private Object sanitizeValue(Object value, int depth) {
        if (value == null) {
            return null;
        }
        if (value instanceof CharSequence cs) {
            return sanitizeString(cs.toString());
        }
        if (value instanceof Number || value instanceof Boolean) {
            return value;
        }
        if (value instanceof Enum<?> e) {
            return sanitizeString(e.name());
        }
        if (depth >= MAX_DEPTH) {
            return "[truncated]";
        }
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> out = new LinkedHashMap<>();
            int n = 0;
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                if (n++ >= MAX_MAP_ITEMS) {
                    break;
                }
                String key = cut(String.valueOf(entry.getKey()), 100);
                if (isSensitiveKey(key)) {
                    out.put(key, "***");
                } else {
                    out.put(key, sanitizeValue(entry.getValue(), depth + 1));
                }
            }
            return out;
        }
        if (value instanceof Iterable<?> it) {
            List<Object> out = new ArrayList<>();
            int n = 0;
            for (Object item : it) {
                if (n++ >= MAX_COLLECTION_ITEMS) {
                    break;
                }
                out.add(sanitizeValue(item, depth + 1));
            }
            return out;
        }
        if (value.getClass().isArray()) {
            List<Object> out = new ArrayList<>();
            int len = Array.getLength(value);
            for (int i = 0; i < len && i < MAX_COLLECTION_ITEMS; i++) {
                out.add(sanitizeValue(Array.get(value, i), depth + 1));
            }
            return out;
        }
        try {
            Object converted = json.convertValue(value, Object.class);
            if (converted == value) {
                return sanitizeString(String.valueOf(value));
            }
            return sanitizeValue(converted, depth + 1);
        } catch (RuntimeException e) {
            return sanitizeString(String.valueOf(value));
        }
    }

    private static String sanitizeString(String s) {
        // 字符串值里的内联凭据（如 error 文本/备注中的 password=...、token=...、Bearer ...）也必须脱敏，
        // 仅在键名上脱敏不足以防止自由文本泄漏。
        if (s == null) {
            return null;
        }
        String cleaned = INLINE_SECRET.matcher(s).replaceAll("$1=***");
        cleaned = BEARER.matcher(cleaned).replaceAll("Bearer ***");
        if (cleaned.length() <= MAX_STRING_CHARS) {
            return cleaned;
        }
        return cleaned.substring(0, MAX_STRING_CHARS) + "...";
    }

    private static final java.util.regex.Pattern INLINE_SECRET = java.util.regex.Pattern.compile(
        "(?i)(password|passwd|pwd|token|secret|service[_-]?key|api[_-]?key|authorization)\\s*[=:]\\s*[^\\s,;&]+");
    private static final java.util.regex.Pattern BEARER = java.util.regex.Pattern.compile(
        "(?i)Bearer\\s+[A-Za-z0-9._~+/-]+=*");

    /**
     * 敏感键名判定：去掉大小写/分隔符后，若包含以下任一敏感片段即整体替换。
     * 这是“宁可多脱敏”的策略：例如 serviceKey/agentKey/sessionKey 都会被隐藏。
     */
    public static boolean isSensitiveKey(String key) {
        if (key == null) {
            return false;
        }
        String k = key.toLowerCase(Locale.ROOT).replace("_", "").replace("-", "").replace(" ", "");
        // 审批整改：不再对包含 "key" 子串的所有键名一律脱敏（configKey 等非秘密字段必须保留可读）。
        // 明确的秘密词仍然整体替换；"key" 仅在键名本身是 key 或以 key 结尾且不是已知非秘密键时视为敏感。
        String[] sensitive = {
            "password", "passwd", "pwd", "token", "secret", "authorization", "cookie",
            "credential", "privatekey", "signature", "hash"
        };
        for (String s : sensitive) {
            if (k.contains(s)) {
                return true;
            }
        }
        if (!(k.equals("key") || k.endsWith("key"))) {
            return false;
        }
        return !NON_SECRET_KEY_NAMES.contains(k);
    }

    /** 含 "key" 但并非凭据的字段名（规范化后：小写且去掉 _ - 空格）。 */
    private static final Set<String> NON_SECRET_KEY_NAMES = Set.of(
        "configkey", "sysconfigkey", "keyid", "keyname", "keytype", "keycount", "keyindex",
        "primarykey", "foreignkey", "tabkey", "hotkey", "publickey", "monkey", "sortkey", "groupkey");

    // ------------------------------------------------------------------ 查询

    /**
     * GET /api/audit-logs 查询实现（调用方须已校验 audit.view；本类不依赖 PermissionService，避免循环依赖）。
     * page 从 1 起（与 /api/commands 一致）；from/to 为带偏移的 ISO-8601，闭区间。
     */
    public Map<String, Object> query(String from, String to, Long userId, String action, String result,
                                      String resourceType, String resourceId, Integer page, Integer size) {
        return query(from, to, userId, action, result, resourceType, resourceId, null, page, size);
    }

    public Map<String, Object> query(String from, String to, Long userId, String action, String result,
                                      String resourceType, String resourceId, String requestId, Integer page, Integer size) {
        int p = page == null ? 1 : page;
        int s = size == null ? DEFAULT_PAGE_SIZE : size;
        if (p < 1) {
            throw ApiException.badRequest("page 必须 >= 1（1-based）");
        }
        if (s < MIN_PAGE_SIZE || s > MAX_PAGE_SIZE) {
            throw ApiException.badRequest("size 范围 " + MIN_PAGE_SIZE + "-" + MAX_PAGE_SIZE);
        }
        LocalDateTime fromLocal = parseTime(from, "from");
        LocalDateTime toLocal = parseTime(to, "to");
        if (fromLocal != null && toLocal != null && fromLocal.isAfter(toLocal)) {
            throw ApiException.badRequest("from 不能晚于 to");
        }
        String resultFilter = blankToNull(result);
        if (resultFilter != null) {
            resultFilter = resultFilter.toUpperCase(Locale.ROOT);
            if (!RESULTS.contains(resultFilter)) {
                throw ApiException.badRequest("result 只能是 SUCCESS/FAILURE/DENIED");
            }
        }
        String actionFilter = blankToNull(action);
        if (actionFilter != null && actionFilter.length() > 96) {
            throw ApiException.badRequest("action 过长");
        }
        String typeFilter = blankToNull(resourceType);
        if (typeFilter != null) {
            typeFilter = typeFilter.toUpperCase(Locale.ROOT);
            if (typeFilter.length() > 32) {
                throw ApiException.badRequest("resourceType 过长");
            }
        }
        String resIdFilter = blankToNull(resourceId);
        if (resIdFilter != null && resIdFilter.length() > 128) {
            throw ApiException.badRequest("resourceId 过长");
        }
        String reqIdFilter = blankToNull(requestId);
        if (reqIdFilter != null && reqIdFilter.length() > 64) {
            throw ApiException.badRequest("requestId 过长");
        }
        AuditStore.Query q = new AuditStore.Query(fromLocal, toLocal, userId, actionFilter, resultFilter,
            typeFilter, resIdFilter, reqIdFilter);
        long total = store.count(q);
        long offset = (p - 1L) * s;
        List<Map<String, Object>> items = new ArrayList<>();
        if (total > 0 && offset < total && offset <= Integer.MAX_VALUE) {
            for (AuditStore.AuditRow row : store.list(q, s, (int) offset)) {
                items.add(auditRowMap(row));
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("items", items);
        out.put("total", total);
        out.put("page", p);
        out.put("size", s);
        return out;
    }

    /** W4.5 getAuditRecord：按 ID 精确查询（调用方须已校验 audit.view；不存在给 404，不猜、不扫第一页）。 */
    public Map<String, Object> get(long id) {
        AuditStore.AuditRow row = store.findById(id);
        if (row == null) {
            throw ApiException.notFound("审计记录不存在: " + id);
        }
        return auditRowMap(row);
    }

    private Map<String, Object> auditRowMap(AuditStore.AuditRow row) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", row.id());
        m.put("eventTime", times.iso(row.eventTime()));
        m.put("actorUserId", row.actorUserId());
        m.put("actorName", row.actorName());
        m.put("action", row.action());
        m.put("result", row.result());
        m.put("resourceType", row.resourceType());
        m.put("resourceId", row.resourceId());
        m.put("detail", parseDetail(row.detailJson()));
        m.put("requestId", row.requestId());
        m.put("clientIp", row.clientIp());
        return m;
    }

    private LocalDateTime parseTime(String text, String name) {
        String v = blankToNull(text);
        if (v == null) {
            return null;
        }
        try {
            OffsetDateTime odt = times.parseOffset(v);
            return times.toLocal(odt);
        } catch (DateTimeParseException e) {
            throw ApiException.badRequest(name + " 必须是带偏移的 ISO-8601 时间（例如 2026-12-18T08:00:00+08:00）");
        }
    }

    private static String blankToNull(String v) {
        if (v == null) {
            return null;
        }
        String t = v.trim();
        return t.isEmpty() ? null : t;
    }

    private Object parseDetail(String detailJson) {
        if (detailJson == null || detailJson.isBlank()) {
            return null;
        }
        try {
            return json.readValue(detailJson, Object.class);
        } catch (Exception e) {
            // 历史/异常数据不阻断列表：按文本返回（写入时已脱敏）
            return detailJson;
        }
    }
}