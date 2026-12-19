package com.southgrid.demx.service;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * W2.5 SSE 实时事件流：只推“有变化”的摘要（overview 计数 + 活动告警摘要），不推大样本。
 * 每个订阅者在其会话的权限上下文内计算快照，不会泄露无权限资源；断开后 EventSource 自动重连。
 */
@Service
public class EventStreamService {
    private static final Logger log = LoggerFactory.getLogger(EventStreamService.class);
    private static final long MAX_LIFETIME_MS = 5 * 60 * 1000L;

    private static final class Sub {
        final SseEmitter emitter;
        final AuthContext.Session session;
        final long expiresAt;
        String lastSig = "";

        Sub(SseEmitter emitter, AuthContext.Session session, long expiresAt) {
            this.emitter = emitter;
            this.session = session;
            this.expiresAt = expiresAt;
        }
    }

    private final CopyOnWriteArrayList<Sub> subs = new CopyOnWriteArrayList<>();
    private final OverviewService overview;

    public EventStreamService(OverviewService overview) {
        this.overview = overview;
    }

    public SseEmitter subscribe() {
        AuthContext.Session session = AuthContext.get();
        SseEmitter emitter = new SseEmitter(MAX_LIFETIME_MS);
        Sub sub = new Sub(emitter, session, System.currentTimeMillis() + MAX_LIFETIME_MS);
        subs.add(sub);
        emitter.onCompletion(() -> subs.remove(sub));
        emitter.onTimeout(() -> {
            subs.remove(sub);
            try {
                emitter.complete();
            } catch (RuntimeException ignored) {
            }
        });
        emitter.onError(e -> subs.remove(sub));
        try {
            emitter.send(SseEmitter.event().name("hello").data(Map.of("intervalMs", 3000, "reconnect", true)));
        } catch (IOException e) {
            subs.remove(sub);
        }
        tick();
        return emitter;
    }

    public int subscriberCount() {
        return subs.size();
    }

    @Scheduled(fixedDelayString = "${demx.w2.sse-fixed-delay-ms:3000}")
    public void tick() {
        long now = System.currentTimeMillis();
        for (Sub sub : subs) {
            if (now > sub.expiresAt) {
                subs.remove(sub);
                try {
                    sub.emitter.complete();
                } catch (RuntimeException ignored) {
                }
                continue;
            }
            AuthContext.set(sub.session);
            try {
                Map<String, Object> snap = snapshot();
                String sig = String.valueOf(snap.get("signature"));
                if (!sig.equals(sub.lastSig)) {
                    sub.lastSig = sig;
                    sub.emitter.send(SseEmitter.event().name("snapshot").data(snap));
                }
            } catch (IOException e) {
                subs.remove(sub);
            } catch (RuntimeException e) {
                log.debug("SSE snapshot skipped: {}", e.getMessage());
            } finally {
                AuthContext.clear();
            }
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
