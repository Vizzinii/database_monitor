package com.southgrid.demx.service;

import com.southgrid.demx.common.ApiException;
import java.io.IOException;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * W2.5 SSE 实时事件流：只推“有变化”的摘要（overview 计数 + 活动告警摘要），不推大样本。
 * 每个订阅者在其会话的权限上下文内计算快照，不会泄露无权限资源；断开后 EventSource 自动重连。
 *
 * <p>W2 审批整改 P0-5：每次 tick 通过 {@link AuthService#validateSessionById(long)} 复验会话
 * （已登出/已过期/账号禁用 → 立即 complete 并移除），并用最新权限重建 AuthContext；
 * 限制全局与单会话的 SSE 连接数；subscribe() 只给新订阅者发首帧，不调用全量 tick、不污染请求线程 AuthContext。</p>
 *
 * <p>R3.2 / P1-6：连接上限改为同步计数器原子占位（subs 本身不再用于计数）；subscribe() 先发 hello + 初始快照，
 * 成功后才加入订阅表（避免与 tick 并发重推）；初始发送失败会 complete() 释放异步上下文；
 * tick 捕获 RuntimeException 时立即移除并 complete() 死连接；lastSig 为 volatile。
 * （SseEmitter.send 本身已由 Spring 的 ReentrantLock 串行化，不以此为改造理由。）</p>
 */
@Service
public class EventStreamService {
    private static final Logger log = LoggerFactory.getLogger(EventStreamService.class);
    private static final long MAX_LIFETIME_MS = 5 * 60 * 1000L;
    /** 全局 / 单会话最大并发 SSE 连接数（防 DoS）。 */
    static final int MAX_GLOBAL_CONNECTIONS = 200;
    static final int MAX_PER_SESSION_CONNECTIONS = 16;

    private static final class Sub {
        final SseEmitter emitter;
        volatile AuthContext.Session session;
        final long expiresAt;
        volatile String lastSig = "";
        /** R3.2：是否仍占用一个连接配额（避免重复释放）。 */
        final AtomicBoolean counted = new AtomicBoolean(true);

        Sub(SseEmitter emitter, AuthContext.Session session, long expiresAt) {
            this.emitter = emitter;
            this.session = session;
            this.expiresAt = expiresAt;
        }
    }

    private final CopyOnWriteArrayList<Sub> subs = new CopyOnWriteArrayList<>();
    /** R3.2：连接上限原子计数（由 lock 保护）。 */
    private final Object connectionLock = new Object();
    private final Map<Long, Integer> perSessionConnections = new HashMap<>();
    private int totalConnections = 0;
    private final OverviewService overview;
    private final AuthService auth;

    public EventStreamService(OverviewService overview, AuthService auth) {
        this.overview = overview;
        this.auth = auth;
    }

    /** 工厂方法（测试可覆写返回会抛异常的 SseEmitter）。 */
    protected SseEmitter createEmitter(long timeoutMs) {
        return new SseEmitter(timeoutMs);
    }

    public SseEmitter subscribe() {
        AuthContext.Session session = AuthContext.get();
        if (session == null) {
            if (auth.enabled()) {
                throw new ApiException(HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED", "未登录或会话已过期");
            }
            session = new AuthContext.Session(PermissionService.syntheticAdmin(), 0L, null);
        }
        long sessionId = session.sessionId();
        synchronized (connectionLock) {
            int perSession = perSessionConnections.getOrDefault(sessionId, 0);
            if (totalConnections >= MAX_GLOBAL_CONNECTIONS || perSession >= MAX_PER_SESSION_CONNECTIONS) {
                throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "SSE_LIMIT",
                    "SSE 连接数已达上限（全局 " + MAX_GLOBAL_CONNECTIONS + " / 单会话 " + MAX_PER_SESSION_CONNECTIONS + "）");
            }
            totalConnections++;
            perSessionConnections.put(sessionId, perSession + 1);
        }
        SseEmitter emitter = createEmitter(MAX_LIFETIME_MS);
        Sub sub = new Sub(emitter, session, System.currentTimeMillis() + MAX_LIFETIME_MS);
        // R3.2：回调先注册（即使初始发送失败/客户端已断开也能释放配额）；removeSub 对尚未入表的 sub 是幂等的。
        emitter.onCompletion(() -> removeSub(sub));
        emitter.onTimeout(() -> {
            removeSub(sub);
            try {
                emitter.complete();
            } catch (RuntimeException ignored) {
            }
        });
        emitter.onError(e -> removeSub(sub));
        try {
            // R3.2：先发 hello 与初始快照，成功后才加入订阅表（避免与 tick 并发重推同一订阅者）。
            emitter.send(SseEmitter.event().name("hello").data(Map.of("intervalMs", 3000, "reconnect", true)));
            snapshotAndSend(sub);
        } catch (IOException | RuntimeException e) {
            // 初始发送失败：释放配额，并 complete() 释放 Servlet 异步上下文（不留半开连接）。
            releaseConnection(sub);
            try {
                emitter.complete();
            } catch (RuntimeException ignored) {
            }
            log.debug("SSE initial snapshot failed: {}", e.getMessage());
            return emitter;
        }
        subs.add(sub);
        return emitter;
    }

    private void removeSub(Sub sub) {
        subs.remove(sub);
        releaseConnection(sub);
    }

    private void releaseConnection(Sub sub) {
        if (sub == null || !sub.counted.compareAndSet(true, false)) {
            return;
        }
        synchronized (connectionLock) {
            totalConnections = Math.max(0, totalConnections - 1);
            long sid = sub.session == null ? 0L : sub.session.sessionId();
            Integer n = perSessionConnections.get(sid);
            if (n == null || n <= 1) {
                perSessionConnections.remove(sid);
            } else {
                perSessionConnections.put(sid, n - 1);
            }
        }
    }

    public int subscriberCount() {
        return subs.size();
    }

    @Scheduled(fixedDelayString = "${demx.w2.sse-fixed-delay-ms:3000}")
    public void tick() {
        AuthContext.Session outer = AuthContext.get();
        try {
            for (Sub sub : subs) {
                long now = System.currentTimeMillis();
                if (now > sub.expiresAt) {
                    removeSub(sub);
                    try {
                        sub.emitter.complete();
                    } catch (RuntimeException ignored) {
                    }
                    continue;
                }
                if (auth.enabled()) {
                    AuthService.Authenticated authed = auth.validateSessionById(sub.session.sessionId());
                    if (authed == null) {
                        // 会话已撤销/过期，或用户被禁用：立即断开，不再推送。
                        removeSub(sub);
                        try {
                            sub.emitter.complete();
                        } catch (RuntimeException ignored) {
                        }
                        continue;
                    }
                    // 用最新权限重建（角色/授权被收回后下一次快照即按新范围计算）
                    sub.session = new AuthContext.Session(authed.user(), authed.sessionId(), authed.csrfHash());
                }
                AuthContext.set(sub.session);
                try {
                    // 每 tick 发一条 SSE 注释（keepalive）：一是保活，二是让已关闭/导航走的旧连接
                    // 在下次写入时暴露 IOException，立即从订阅表移除 —— 否则“网络空闲不再推送变化”的
                    // 死连接会一直占名额直到 5 分钟上限（W2 二审尾项实测：快速切页会堆到全局 200，新页 500）。
                    sub.emitter.send(SseEmitter.event().comment("keepalive"));
                    snapshotAndSend(sub);
                } catch (IOException e) {
                    removeSub(sub);
                    try {
                        sub.emitter.complete();
                    } catch (RuntimeException ignored) {
                    }
                } catch (RuntimeException e) {
                    // R3.2：Spring 可能抛 IllegalStateException（emitter 已完成）等 RuntimeException，
                    // 之前只记日志不移除，死连接会滞留到 5 分钟上限并每 tick 继续占名额。
                    removeSub(sub);
                    try {
                        sub.emitter.complete();
                    } catch (RuntimeException ignored) {
                    }
                    log.debug("SSE subscriber removed after snapshot failure: {}", e.getMessage());
                } finally {
                    if (outer == null) {
                        AuthContext.clear();
                    } else {
                        AuthContext.set(outer);
                    }
                }
            }
        } finally {
            if (outer == null) {
                AuthContext.clear();
            } else {
                AuthContext.set(outer);
            }
        }
    }

    private void snapshotAndSend(Sub sub) throws IOException {
        Map<String, Object> snap = snapshot();
        String sig = String.valueOf(snap.get("signature"));
        if (!sig.equals(sub.lastSig)) {
            sub.lastSig = sig;
            sub.emitter.send(SseEmitter.event().name("snapshot").data(snap));
        }
    }

    private Map<String, Object> snapshot() {
        Map<String, Object> snap = new LinkedHashMap<>();
        Map<String, Object> o = overview.overview();
        snap.put("generatedAt", o.get("generatedAt"));
        snap.put("hosts", o.get("hosts"));
        snap.put("databases", o.get("databases"));
        snap.put("processes", o.get("processes"));
        snap.put("alerts", o.get("alerts"));
        snap.put("activeAlertTotal", o.get("activeAlertTotal"));
        snap.put("signature", o.get("hosts") + "|" + o.get("databases") + "|" + o.get("processes") + "|"
            + o.get("alerts"));
        return snap;
    }
}