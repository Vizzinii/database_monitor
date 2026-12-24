package com.southgrid.demx.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.southgrid.demx.common.ApiException;
import com.southgrid.demx.common.TimeService;
import com.southgrid.demx.config.CryptoService;
import com.southgrid.demx.model.Models.AlertEvent;
import com.southgrid.demx.model.W2Models.NotifyChannelRequest;
import com.southgrid.demx.store.AlertStore;
import com.southgrid.demx.store.ConfigStore;
import com.southgrid.demx.store.NotifyStore;
import com.southgrid.demx.store.NotifyStore.ChannelRow;
import com.southgrid.demx.store.NotifyStore.RecordRow;
import java.net.InetAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.context.annotation.Lazy;

/**
 * W2.3 通知渠道、去重 outbox 与失败重试。
 *
 * <p>事件状态转换（TRIGGER/RESOLVED/ACKNOWLEDGED/IGNORED/CLOSED）在告警评估/处置的同一事务中，
 * 按 (eventId, channelId, transition) 唯一键写 NOTIFY_RECORD(PENDING)；发送由 W2Scheduler 的独立线程
 * 抢 JobLease 后领取到期记录，失败按 attempts 指数退避，达到上限改 FAILED 并支持手工重试。
 * 静默只阻止通知入队（事件仍正常生成/更新）。渠道配置使用 CryptoService 的 notify-channel 用途加密。</p>
 */
@Service
public class NotificationService {
    private static final Logger log = LoggerFactory.getLogger(NotificationService.class);
    public static final String PURPOSE = CryptoService.PURPOSE_NOTIFY_CHANNEL;
    private static final String SECRET_MASK = "******";
    public static final Set<String> TYPES = Set.of("SMTP", "WEBHOOK");
    /** R3.4：通知 payload 的 UTF-8 字节上限（V021 后为 CLOB，仍限制单条消息大小）。 */
    static final int MAX_PAYLOAD_BYTES = 7800;
    /** R3.4：渠道配置密文长度上限（超限返回 400 而非 500）。 */
    static final int MAX_CONFIG_ENC_CHARS = 3900;
    private static final Pattern RAW_URL = Pattern.compile("(?i)https?://[^\\s'\"<>]+");
    public record DispatchResult(int claimed, int sent, int failed, int retried) {
    }

    private final NotifyStore store;
    private final CryptoService crypto;
    private final ObjectMapper json;
    private final NotificationSender sender;
    private final TimeService times;
    private final PermissionService permissions;
    private final AuditService audit;
    private final AlertEngine alerts;
    private final AlertStore alertStore;
    private final ConfigStore configs;

    public NotificationService(NotifyStore store, CryptoService crypto, ObjectMapper json,
                               NotificationSender sender, TimeService times, PermissionService permissions,
                               AuditService audit, @Lazy AlertEngine alerts, AlertStore alertStore,
                               ConfigStore configs) {
        this.store = store;
        this.crypto = crypto;
        this.json = json;
        this.sender = sender;
        this.times = times;
        this.permissions = permissions;
        this.audit = audit;
        this.alerts = alerts;
        this.alertStore = alertStore;
        this.configs = configs;
    }

    // ------------------------------------------------------------------ outbox (called inside alert transaction)

    /** 在告警状态转换事务内调用：为绑定渠道写 PENDING 通知记录；DEDUP 唯一防重复。 */
    public void enqueueForEvent(AlertEvent e, String transition, Long configId) {
        if (e == null || configId == null) {
            return;
        }
        LocalDateTime now = times.now();
        List<ChannelRow> channels = store.enabledChannelsForConfig(configId);
        if (channels.isEmpty()) {
            return;
        }
        if (store.isSilenced(e.resourceType(), e.resourceId(), configId, now)) {
            return;
        }
        for (ChannelRow ch : channels) {
            String dedup = "e:" + e.id() + ":c:" + ch.id() + ":" + transition;
            if (store.existsDedup(dedup)) {
                continue;
            }
            String payload = payloadJson(e, transition);
            store.insertRecord(store.nextId(), e.id(), ch.id(), transition, "PENDING", 0, now, null, now,
                null, null, dedup, payload);
        }
    }

    private String payloadJson(AlertEvent e, String transition) {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("type", "demx.alert");
        p.put("transition", transition);
        p.put("eventId", e.id());
        p.put("ruleId", e.ruleId());
        p.put("ruleName", e.ruleName());
        p.put("severity", e.severity());
        p.put("metric", e.metric());
        p.put("compareOp", e.compareOp());
        p.put("thresholdValue", e.thresholdValue());
        p.put("currentValue", e.lastValue());
        p.put("triggerValue", e.triggerValue());
        p.put("resourceType", e.resourceType());
        p.put("resourceId", e.resourceId());
        try {
            p.put("resourceName", alerts.resourceLabel(e.resourceType(), e.resourceId(), false));
        } catch (RuntimeException ex) {
            p.put("resourceName", e.resourceType() + "#" + e.resourceId());
        }
        p.put("status", e.status());
        p.put("message", e.message());
        p.put("startedAt", times.iso(e.startedAt()));
        p.put("resolvedAt", times.iso(e.resolvedAt()));
        p.put("occurredAt", times.isoNow());
        try {
            String s = json.writeValueAsString(p);
            if (utf8Length(s) <= MAX_PAYLOAD_BYTES) {
                return s;
            }
            // R3.4：结构化截断（先截 message），而不是把 JSON 字符串按字符硬切导致非法 JSON。
            String fitted = fitPayloadWithMessage(p, e.message() == null ? "" : e.message());
            if (fitted != null) {
                return fitted;
            }
            Map<String, Object> minimal = new LinkedHashMap<>();
            minimal.put("type", "demx.alert");
            minimal.put("transition", transition);
            minimal.put("eventId", e.id());
            minimal.put("ruleId", e.ruleId());
            minimal.put("severity", e.severity());
            minimal.put("resourceType", e.resourceType());
            minimal.put("resourceId", e.resourceId());
            minimal.put("status", e.status());
            minimal.put("occurredAt", p.get("occurredAt"));
            return json.writeValueAsString(minimal);
        } catch (Exception ex) {
            return "{\"type\":\"demx.alert\",\"eventId\":" + e.id() + ",\"transition\":\"" + transition + "\"}";
        }
    }

    private static int utf8Length(String s) {
        return s == null ? 0 : s.getBytes(StandardCharsets.UTF_8).length;
    }

    /** 在 message 上做二分（按 code point，避免截断代理对），使整体序列化后 UTF-8 字节 <= MAX_PAYLOAD_BYTES。 */
    private String fitPayloadWithMessage(Map<String, Object> p, String message) throws Exception {
        p.put("message", null);
        if (utf8Length(json.writeValueAsString(p)) > MAX_PAYLOAD_BYTES) {
            return null;
        }
        int total = message.codePointCount(0, message.length());
        int lo = 0;
        int hi = total;
        String best = null;
        while (lo <= hi) {
            int mid = (lo + hi) >>> 1;
            String cut = message.substring(0, message.offsetByCodePoints(0, mid));
            p.put("message", cut);
            String s = json.writeValueAsString(p);
            if (utf8Length(s) <= MAX_PAYLOAD_BYTES) {
                best = s;
                lo = mid + 1;
            } else {
                hi = mid - 1;
            }
        }
        if (best == null) {
            p.put("message", null);
            String s = json.writeValueAsString(p);
            return utf8Length(s) <= MAX_PAYLOAD_BYTES ? s : null;
        }
        return best;
    }

    // ------------------------------------------------------------------ channel CRUD

    public List<Map<String, Object>> listChannels() {
        permissions.require("alert.view");
        List<Map<String, Object>> out = new ArrayList<>();
        for (ChannelRow c : store.listChannels()) {
            out.add(channelView(c));
        }
        return out;
    }

    public Map<String, Object> getChannel(long id) {
        permissions.require("alert.view");
        ChannelRow c = store.findChannel(id);
        if (c == null) {
            throw ApiException.notFound("通知渠道不存在: " + id);
        }
        return channelView(c);
    }

    public Map<String, Object> createChannel(NotifyChannelRequest req) {
        // W2 审批整改 P0-3：通知渠道（含可开启 allowPrivate 的内网目标）是全局治理对象，仅超级管理员可写。
        permissions.requireSuperAdmin("alert.manage");
        if (req == null) {
            throw ApiException.badRequest("请求体不能为空");
        }
        String name = trim(req.name());
        if (name == null || name.length() > 200) {
            throw ApiException.badRequest("name 必填且不超过 200 字符");
        }
        if (store.findChannelByName(name) != null) {
            throw ApiException.conflict("CHANNEL_NAME_CONFLICT", "通知渠道名称已存在: " + name);
        }
        String type = normalizeType(req.type());
        Map<String, Object> cfg = normalizeConfig(type, req.config(), null);
        String enc = sealForStore(cfg);
        long id = store.nextId();
        NotificationService.CurrentInfo me = currentInfo();
        store.insertChannel(id, name, type, enc, req.enabled() == null || req.enabled(), me.userId,
            me.username, times.now());
        auditSuccess("notify.channel.create", id, Map.of("name", name, "type", type));
        return getChannel(id);
    }

    public Map<String, Object> updateChannel(long id, NotifyChannelRequest req) {
        permissions.requireSuperAdmin("alert.manage");
        ChannelRow existing = store.findChannel(id);
        if (existing == null) {
            throw ApiException.notFound("通知渠道不存在: " + id);
        }
        if (req == null) {
            throw ApiException.badRequest("请求体不能为空");
        }
        String name = req.name() == null ? existing.name() : trim(req.name());
        if (name == null || name.length() > 200) {
            throw ApiException.badRequest("name 必填且不超过 200 字符");
        }
        ChannelRow sameName = store.findChannelByName(name);
        if (sameName != null && sameName.id() != id) {
            throw ApiException.conflict("CHANNEL_NAME_CONFLICT", "通知渠道名称已存在: " + name);
        }
        String type = req.type() == null || req.type().isBlank() ? existing.type() : normalizeType(req.type());
        if (!type.equals(existing.type()) && req.config() == null) {
            throw ApiException.badRequest("修改渠道类型必须同时提供新配置");
        }
        Map<String, Object> old = null;
        if (req.config() == null) {
            old = open(existing.configEnc());
        }
        Map<String, Object> cfg = normalizeConfig(type, req.config(), old == null ? (type.equals(existing.type())
            ? open(existing.configEnc()) : null) : old);
        boolean enabled = req.enabled() == null ? existing.enabled() : req.enabled();
        store.updateChannel(id, name, type, sealForStore(cfg), enabled, times.now());
        auditSuccess("notify.channel.update", id, Map.of("name", name, "type", type, "enabled", enabled));
        return getChannel(id);
    }

    public Map<String, Object> deleteChannel(long id) {
        permissions.requireSuperAdmin("alert.manage");
        ChannelRow existing = store.findChannel(id);
        if (existing == null) {
            throw ApiException.notFound("通知渠道不存在: " + id);
        }
        store.deleteChannel(id, times.now());
        auditSuccess("notify.channel.delete", id, Map.of("name", existing.name()));
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("deleted", true);
        m.put("id", id);
        return m;
    }

    /** 同步测试发送（管理操作，不走后台队列）；结果同时写一条 NOTIFY_RECORD 便于查询。 */
    public Map<String, Object> testChannel(long id) {
        permissions.requireSuperAdmin("alert.manage");
        ChannelRow ch = store.findChannel(id);
        if (ch == null) {
            throw ApiException.notFound("通知渠道不存在: " + id);
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("type", "demx.test");
        payload.put("message", "南网数据库监控平台软件 通知渠道测试");
        payload.put("channel", ch.name());
        payload.put("occurredAt", times.isoNow());
        String body;
        try {
            body = json.writeValueAsString(payload);
        } catch (Exception e) {
            body = "{\"type\":\"demx.test\"}";
        }
        long start = System.currentTimeMillis();
        Map<String, Object> cfg;
        try {
            cfg = open(ch.configEnc());
        } catch (RuntimeException e) {
            Map<String, Object> fail = new LinkedHashMap<>();
            fail.put("ok", false);
            fail.put("message", "渠道配置无法解密");
            fail.put("durationMs", 0);
            return fail;
        }
        NotificationSender.SendResult res = sender.send(ch.type(), cfg, body);
        LocalDateTime now = times.now();
        boolean ok = res.ok();
        long rid = store.nextId();
        store.insertRecord(rid, null, ch.id(), "TEST", ok ? "SENT" : "FAILED", 1, now,
            sanitizeError(res.error()),
            now, ok ? now : null, res.durationMs(), "test:" + rid, body);
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("channelId", ch.id());
        detail.put("type", ch.type());
        detail.put("ok", ok);
        if (audit != null) {
            if (ok) {
                audit.success("notify.channel.test", "NOTIFY_CHANNEL", ch.id(), detail);
            } else {
                audit.failure("notify.channel.test", "NOTIFY_CHANNEL", ch.id(), detail);
            }
        }
        Map<String, Object> out = new LinkedHashMap<>(detail);
        out.put("message", ok ? "测试通知发送成功" : sanitizeError(res.error()));
        out.put("durationMs", res.durationMs());
        out.put("recordId", rid);
        return out;
    }

    // ------------------------------------------------------------------ records / dispatch

    public List<Map<String, Object>> listRecords(String status, Long channelId, Long eventId, Integer limit) {
        permissions.require("alert.view");
        int n = limit == null ? 100 : Math.max(1, Math.min(limit, 500));
        List<Map<String, Object>> out = new ArrayList<>();
        for (RecordRow r : store.listRecords(status, channelId, eventId, n)) {
            if (!recordVisible(r)) {
                continue;
            }
            out.add(recordView(r));
        }
        return out;
    }

    /**
     * W2 审批整改 P0-3：通知记录按关联告警事件的对象范围过滤；无事件（TEST）记录对 alert.view 用户可见。
     * 事件/资源已删除时只有超级管理员可见（与 AlertEngine 历史事件口径一致）。
     */
    private boolean recordVisible(RecordRow r) {
        if (r.eventId() == null) {
            // R3.4 / P1-11：TEST 记录（eventId=null，来自超级管理员 testChannel）含错误信息，仅超管可见。
            return permissions.isSuperAdmin();
        }
        AlertEvent ev = alertStore.findEvent(r.eventId());
        if (ev == null) {
            return permissions.isSuperAdmin();
        }
        return alerts.canViewEvent(ev);
    }

    public Map<String, Object> retryRecord(long id) {
        permissions.require("alert.manage");
        RecordRow r = store.findRecord(id);
        if (r == null) {
            throw ApiException.notFound("通知记录不存在: " + id);
        }
        if (r.eventId() == null) {
            // W2 二审尾项：TEST 记录来自渠道测试发送（testChannel 仅超级管理员可调用），
            // 其重试权限必须一致 —— 仅超级管理员可重试 TEST 记录。
            permissions.requireSuperAdmin("alert.manage");
        } else {
            AlertEvent ev = alertStore.findEvent(r.eventId());
            if (ev == null) {
                if (!permissions.isSuperAdmin()) {
                    throw ApiException.forbidden("FORBIDDEN", "事件已不存在，只有管理员可重试其通知");
                }
            } else if (!alerts.canViewEvent(ev)) {
                permissions.require("alert.manage", ev.resourceType(), ev.resourceId());
            } else {
                permissions.require("alert.manage");
            }
        }
        if ("SENT".equals(r.status())) {
            throw ApiException.conflict("NOTIFY_ALREADY_SENT", "通知已发送成功，无需重试");
        }
        if (!"FAILED".equals(r.status())) {
            // R3.1：outbox 手工重试只允许 FAILED；SENDING 在途/ PENDING 待发都不能重置，避免并发重复发送。
            throw ApiException.conflict("NOTIFY_RETRY_CONFLICT", "仅 FAILED 状态的通知可手动重试，当前状态: " + r.status());
        }
        int n = store.resetForRetry(id, times.now());
        if (n != 1) {
            throw ApiException.conflict("NOTIFY_RETRY_CONFLICT", "通知记录状态已变化，请刷新后重试");
        }
        if (audit != null) {
            Map<String, Object> d = new LinkedHashMap<>();
            d.put("channelId", r.channelId());
            d.put("transition", r.transition());
            audit.success("notify.record.retry", "NOTIFY_RECORD", id, d);
        }
        return recordView(store.findRecord(id));
    }

    /**
     * 领取到期记录并发送。调用方（W2Scheduler）已通过 JobLeaseService 获取 notify_dispatch 租约。
     * 领取使用条件 UPDATE（PENDING 或已到期租约的 SENDING -> SENDING，attempts+1），发送失败按指数退避。
     */
    public DispatchResult dispatchDue(int maxRecords) {
        return dispatchDue(maxRecords, null);
    }

    /**
     * R3.1：领取到期记录并发送。每处理完一条记录后调用 keepGoing（调度器用来续租 notify_dispatch）；
     * 返回 false 表示租约已丢失，立即停止本轮。
     */
    public DispatchResult dispatchDue(int maxRecords, BooleanSupplier keepGoing) {
        LocalDateTime now = times.now();
        int maxAttempts = Math.max(1, configs.systemConfigInt("notify_max_attempts", 5));
        int baseSec = Math.max(1, configs.systemConfigInt("notify_retry_base_sec", 30));
        int claimed = 0;
        int sent = 0;
        int failed = 0;
        int retried = 0;
        boolean keep = true;
        for (Long id : store.dueRecordIds(now, maxRecords)) {
            if (!keep) {
                break;
            }
            try {
                RecordRow due = store.findRecord(id);
                if (due == null) {
                    continue;
                }
                if ("SENDING".equals(due.status()) && due.attempts() >= maxAttempts) {
                    // R3.1：租约到期且最后一次尝试已用尽 → 直接收割 FAILED，不再 claim（不再 attempts+1 重发）。
                    int n = store.failExpiredSending(id, times.now(), maxAttempts,
                        "发送租约到期且已达最大尝试次数 " + maxAttempts + "，判定失败");
                    if (n == 1) {
                        failed++;
                    }
                    continue;
                }
                LocalDateTime claimNow = times.now();
                if (store.claimRecord(id, claimNow, claimNow.plusSeconds(90)) != 1) {
                    continue;
                }
                claimed++;
                RecordRow r = store.findRecord(id);
                if (r == null) {
                    continue;
                }
                ChannelRow ch = store.findChannel(r.channelId());
                if (ch == null) {
                    store.markRetry(id, "FAILED", claimNow, "通知渠道已删除");
                    failed++;
                    continue;
                }
                if (!ch.enabled()) {
                    store.markRetry(id, "FAILED", claimNow, "通知渠道已停用");
                    failed++;
                    continue;
                }
                NotificationSender.SendResult res;
                try {
                    Map<String, Object> cfg = open(ch.configEnc());
                    res = sender.send(ch.type(), cfg, r.payloadJson());
                } catch (RuntimeException e) {
                    res = new NotificationSender.SendResult(false,
                        e.getClass().getSimpleName() + ": " + (e.getMessage() == null ? "配置读取失败" : e.getMessage()), 0);
                }
                LocalDateTime done = times.now();
                if (res.ok()) {
                    store.markSent(id, done, res.durationMs());
                    sent++;
                } else if (r.attempts() >= maxAttempts) {
                    store.markRetry(id, "FAILED", done, sanitizeError(res.error()));
                    failed++;
                } else {
                    int backoff = Math.min(3600, baseSec * (1 << Math.min(10, Math.max(0, r.attempts() - 1))));
                    store.markRetry(id, "PENDING", done.plusSeconds(backoff), sanitizeError(res.error()));
                    retried++;
                }
            } finally {
                // 每处理完一条（含提前 continue 的分支）续租；返回 false 则下一轮循环开头停止。
                if (keepGoing != null && !keepGoing.getAsBoolean()) {
                    keep = false;
                }
            }
        }
        if (claimed > 0) {
            log.info("notify dispatch: claimed={} sent={} failed={} retried={}", claimed, sent, failed, retried);
        }
        return new DispatchResult(claimed, sent, failed, retried);
    }

    // ------------------------------------------------------------------ config normalize/seal/open

    private Map<String, Object> open(String enc) {
        String text = crypto.decryptPurpose(PURPOSE, enc);
        try {
            return json.readValue(text, new TypeReference<Map<String, Object>>() { });
        } catch (Exception e) {
            throw new IllegalStateException("通知渠道配置 JSON 损坏");
        }
    }

    private String seal(Map<String, Object> cfg) {
        try {
            return crypto.encryptPurpose(PURPOSE, json.writeValueAsString(cfg));
        } catch (Exception e) {
            throw new IllegalStateException("通知渠道配置加密失败");
        }
    }

    /** R3.4：保存前校验加密后 configEnc 长度 <= 3900，超限返回 400 而不是等着数据库报 500。 */
    private String sealForStore(Map<String, Object> cfg) {
        String enc = seal(cfg);
        if (enc == null || enc.length() > MAX_CONFIG_ENC_CHARS) {
            throw ApiException.badRequest("NOTIFY_CONFIG_TOO_LARGE",
                "通知渠道配置过大：加密后长度超过上限 " + MAX_CONFIG_ENC_CHARS);
        }
        return enc;
    }

    /** R3.4：落库错误信息前，把其中出现的 http(s) URL 统一掩码（去掉 query/path token）。 */
    static String sanitizeError(String error) {
        if (error == null || error.isEmpty()) {
            return error;
        }
        Matcher m = RAW_URL.matcher(error);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            m.appendReplacement(sb, Matcher.quoteReplacement(maskUrl(m.group())));
        }
        m.appendTail(sb);
        String out = sb.toString();
        return out.length() > 2000 ? out.substring(0, 2000) : out;
    }

    private Map<String, Object> normalizeConfig(String type, Map<String, Object> input,
                                                 Map<String, Object> old) {
        Map<String, Object> src = new LinkedHashMap<>();
        if (old != null) {
            src.putAll(old);
        }
        if (input != null) {
            for (Map.Entry<String, Object> e : input.entrySet()) {
                Object v = e.getValue();
                if (v == null) {
                    continue;
                }
                // R3.4：显式控制标志 clearHeaders=true 表示清空原有 headers（与“未提供 headers 保留旧值”区分）。
                if ("clearHeaders".equals(e.getKey())) {
                    continue;
                }
                if ((e.getKey().equals("password") || e.getKey().equals("secret")) && SECRET_MASK.equals(v)) {
                    continue;
                }
                // W2 审批整改 P0-7：编辑 Webhook 时前端不回显完整 URL；提交空 url/空 headers 表示保持不变。
                if (old != null && ("url".equals(e.getKey())) && v instanceof String sv && sv.isBlank()) {
                    continue;
                }
                if (old != null && "headers".equals(e.getKey()) && v instanceof Map<?, ?> hm0 && hm0.isEmpty()
                    && old.get("headers") instanceof Map<?, ?> oldHm && !oldHm.isEmpty()) {
                    continue;
                }
                src.put(e.getKey(), v);
            }
            if (Boolean.TRUE.equals(input.get("clearHeaders"))) {
                src.put("headers", new LinkedHashMap<String, Object>());
            }
        }
        boolean allowPrivate = bool(src.get("allowPrivate"));
        if ("SMTP".equals(type)) {
            String host = trimObj(src.get("host"));
            int port = intVal(src.get("port"), 25);
            String tls = src.get("tls") == null ? "NONE" : String.valueOf(src.get("tls")).trim().toUpperCase(Locale.ROOT);
            String from = trimObj(src.get("from"));
            String username = trimObj(src.get("username"));
            String password = src.get("password") == null ? "" : String.valueOf(src.get("password"));
            List<String> recipients = stringList(src.get("recipients"));
            int timeout = intVal(src.get("timeoutSec"), 10);
            if (host == null || port < 1 || port > 65535) {
                throw ApiException.badRequest("SMTP host/port 配置无效");
            }
            if (!host.matches("[A-Za-z0-9.:\\-\\[\\]]{1,255}")) {
                throw ApiException.badRequest("SMTP host 格式非法");
            }
            if (!Set.of("NONE", "STARTTLS", "SSL").contains(tls)) {
                throw ApiException.badRequest("SMTP tls 必须为 NONE/STARTTLS/SSL");
            }
            if (from == null || from.isBlank() || recipients.isEmpty()) {
                throw ApiException.badRequest("SMTP from 必填且 recipients 至少一个");
            }
            if (!NotificationSender.validMailbox(from)) {
                throw ApiException.badRequest("SMTP from 邮箱格式非法（禁止尖括号/换行/空白）");
            }
            if (recipsInvalid(recipients)) {
                throw ApiException.badRequest("SMTP 收件人格式非法");
            }
            checkHostAllowed(host, allowPrivate);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("host", host);
            out.put("port", port);
            out.put("tls", tls);
            out.put("from", from);
            out.put("username", username == null ? "" : username);
            out.put("password", password);
            out.put("recipients", recipients);
            out.put("timeoutSec", clamp(timeout, 1, 60));
            out.put("allowPrivate", allowPrivate);
            return out;
        }
        if ("WEBHOOK".equals(type)) {
            String url = trimObj(src.get("url"));
            if (url == null) {
                throw ApiException.badRequest("Webhook url 必填");
            }
            URI uri;
            try {
                uri = URI.create(url);
            } catch (RuntimeException e) {
                throw ApiException.badRequest("Webhook url 非法");
            }
            if (uri.getScheme() == null || !(uri.getScheme().equalsIgnoreCase("http")
                || uri.getScheme().equalsIgnoreCase("https")) || uri.getHost() == null) {
                throw ApiException.badRequest("Webhook url 必须为 http/https 且包含主机");
            }
            if (uri.getUserInfo() != null) {
                throw ApiException.badRequest("Webhook url 不允许包含用户信息（凭据请用 secret/headers）");
            }
            String method = src.get("method") == null ? "POST"
                : String.valueOf(src.get("method")).trim().toUpperCase(Locale.ROOT);
            if (!Set.of("POST", "PUT", "PATCH").contains(method)) {
                throw ApiException.badRequest("Webhook method 必须为 POST/PUT/PATCH");
            }
            Map<String, String> headers = new LinkedHashMap<>();
            if (src.get("headers") instanceof Map<?, ?> hm) {
                if (hm.size() > 20) {
                    throw ApiException.badRequest("Webhook headers 最多 20 个");
                }
                for (Map.Entry<?, ?> e : hm.entrySet()) {
                    String k = String.valueOf(e.getKey());
                    String v = String.valueOf(e.getValue());
                    if (!k.matches("[A-Za-z0-9-]{1,64}") || v.contains("\r") || v.contains("\n") || v.length() > 1000) {
                        throw ApiException.badRequest("Webhook header 名称/值非法");
                    }
                    headers.put(k, v);
                }
            } else if (src.get("headers") != null) {
                throw ApiException.badRequest("Webhook headers 必须为对象");
            }
            checkHostAllowed(uri.getHost(), allowPrivate);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("url", url);
            out.put("method", method);
            out.put("headers", headers);
            out.put("secret", src.get("secret") == null ? "" : String.valueOf(src.get("secret")));
            out.put("timeoutSec", clamp(intVal(src.get("timeoutSec"), 10), 1, 60));
            out.put("allowPrivate", allowPrivate);
            return out;
        }
        throw ApiException.badRequest("type 必须为 SMTP 或 WEBHOOK");
    }

    private static boolean recipsInvalid(List<String> list) {
        for (String s : list) {
            if (!NotificationSender.validMailbox(s)) {
                return true;
            }
        }
        return false;
    }

    private void checkHostAllowed(String host, boolean allowPrivate) {
        try {
            NotificationSender.assertHostAllowed(host, allowPrivate);
        } catch (IllegalArgumentException e) {
            if (e.getMessage() != null && e.getMessage().startsWith("SSRF_GUARD")) {
                throw ApiException.badRequest("SSRF_GUARD", e.getMessage());
            }
            throw ApiException.badRequest("无法解析通知目标主机: " + host);
        }
    }

    private static boolean isUniqueLocal(InetAddress a) {
        byte[] b = a.getAddress();
        return b.length == 16 && (b[0] & 0xfe) == 0xfc;
    }

    private static boolean isCgnat(InetAddress a) {
        byte[] b = a.getAddress();
        return b.length == 4 && (b[0] & 0xff) == 100 && (b[1] & 0xc0) == 64;
    }

    private Map<String, Object> channelView(ChannelRow c) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", c.id());
        m.put("name", c.name());
        m.put("type", c.type());
        m.put("enabled", c.enabled());
        m.put("createdAt", times.iso(c.createdAt()));
        m.put("updatedAt", times.iso(c.updatedAt()));
        Map<String, Object> safe = new LinkedHashMap<>();
        try {
            Map<String, Object> cfg = open(c.configEnc());
            if ("SMTP".equals(c.type())) {
                safe.put("host", cfg.get("host"));
                safe.put("port", cfg.get("port"));
                safe.put("tls", cfg.get("tls"));
                safe.put("from", cfg.get("from"));
                safe.put("username", cfg.get("username"));
                safe.put("recipients", cfg.get("recipients"));
                safe.put("timeoutSec", cfg.get("timeoutSec"));
                safe.put("allowPrivate", cfg.get("allowPrivate"));
                boolean set = cfg.get("password") != null && !String.valueOf(cfg.get("password")).isBlank();
                safe.put("passwordSet", set);
                safe.put("password", set ? SECRET_MASK : "");
            } else {
                String url = String.valueOf(cfg.get("url"));
                safe.put("urlMasked", maskUrl(url));
                safe.put("method", cfg.get("method"));
                safe.put("timeoutSec", cfg.get("timeoutSec"));
                safe.put("allowPrivate", cfg.get("allowPrivate"));
                Object h = cfg.get("headers");
                List<String> names = new ArrayList<>();
                if (h instanceof Map<?, ?> hm) {
                    for (Object k : hm.keySet()) {
                        names.add(String.valueOf(k));
                    }
                }
                safe.put("headerNames", names);
                boolean set = cfg.get("secret") != null && !String.valueOf(cfg.get("secret")).isBlank();
                safe.put("secretSet", set);
                safe.put("secret", set ? SECRET_MASK : "");
            }
        } catch (RuntimeException e) {
            safe.put("error", "配置无法读取");
        }
        m.put("config", safe);
        return m;
    }

    /**
     * R3.4 / P1-11：只保留 scheme://host[:port]/第一段路径/***，不再暴露 80 字符 path token 或 query。
     * 第一段本身若很长（超过 24 字符）也截断，避免把“单段 token”整体泄露。
     */
    static String maskUrl(String url) {
        try {
            URI u = URI.create(url);
            String scheme = u.getScheme();
            String host = u.getHost();
            if (scheme == null || host == null) {
                return "***";
            }
            String path = u.getRawPath() == null ? "" : u.getRawPath();
            String first = "";
            if (path.startsWith("/") && path.length() > 1) {
                int slash = path.indexOf('/', 1);
                first = slash > 0 ? path.substring(0, slash) : path;
                if (first.length() > 24) {
                    first = first.substring(0, 24) + "…";
                }
            }
            return scheme + "://" + host + (u.getPort() > 0 ? ":" + u.getPort() : "") + first + "/***";
        } catch (RuntimeException e) {
            return "***";
        }
    }

    private Map<String, Object> recordView(RecordRow r) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", r.id());
        m.put("eventId", r.eventId());
        m.put("channelId", r.channelId());
        m.put("transition", r.transition());
        m.put("status", r.status());
        m.put("attempts", r.attempts());
        m.put("nextAttemptAt", times.iso(r.nextAttemptAt()));
        m.put("lastError", r.lastError());
        m.put("createdAt", times.iso(r.createdAt()));
        m.put("sentAt", times.iso(r.sentAt()));
        m.put("durationMs", r.durationMs());
        m.put("dedupKey", r.dedupKey());
        try {
            m.put("payload", json.readValue(r.payloadJson(), new TypeReference<Map<String, Object>>() { }));
        } catch (Exception e) {
            m.put("payload", null);
        }
        return m;
    }

    // ------------------------------------------------------------------ utils

    private static final class CurrentInfo {
        Long userId;
        String username;
    }

    private CurrentInfo currentInfo() {
        CurrentInfo i = new CurrentInfo();
        PermissionService.CurrentUser u = permissions == null ? null : permissions.current();
        i.userId = u == null ? null : u.id();
        i.username = u == null ? "system" : u.username();
        return i;
    }

    private void auditSuccess(String action, long id, Map<String, Object> detail) {
        if (audit != null) {
            audit.success(action, action.contains("notify") ? "NOTIFY_CHANNEL" : "NOTIFY_RECORD", id, detail);
        }
    }

    private static String normalizeType(String t) {
        String v = t == null ? "" : t.trim().toUpperCase(Locale.ROOT);
        if (!TYPES.contains(v)) {
            throw ApiException.badRequest("type 必须为 SMTP 或 WEBHOOK");
        }
        return v;
    }

    private static String trim(String s) {
        return s == null ? null : s.trim();
    }

    private static String trimObj(Object v) {
        if (v == null) {
            return null;
        }
        String s = String.valueOf(v).trim();
        return s.isEmpty() ? null : s;
    }

    private static int intVal(Object v, int fallback) {
        if (v instanceof Number n) {
            return n.intValue();
        }
        try {
            return Integer.parseInt(String.valueOf(v).trim());
        } catch (Exception e) {
            return fallback;
        }
    }

    private static boolean bool(Object v) {
        return v instanceof Boolean b ? b : (v != null && "true".equalsIgnoreCase(String.valueOf(v)));
    }

    private static int clamp(int v, int lo, int hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    private static List<String> stringList(Object v) {
        Set<String> out = new LinkedHashSet<>();
        if (v instanceof Iterable<?> it) {
            for (Object x : it) {
                if (x != null && !String.valueOf(x).isBlank()) {
                    out.add(String.valueOf(x).trim());
                }
            }
        } else if (v != null) {
            for (String s : String.valueOf(v).split("[,;\\n]")) {
                if (!s.isBlank()) {
                    out.add(s.trim());
                }
            }
        }
        return new ArrayList<>(out);
    }
}