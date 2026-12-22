package com.southgrid.demx.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.southgrid.demx.common.ApiException;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/** R3.2：SSE 连接计数原子占位、先发首帧后入表、初始失败 complete、tick RuntimeException 移除。 */
class R3EventStreamTest {

    static class RecordingEmitter extends SseEmitter {
        int sends = 0;
        int failAfter = Integer.MAX_VALUE;
        boolean failWithIo = false;
        boolean completed = false;

        RecordingEmitter(long timeout) {
            super(timeout);
        }

        @Override
        public void send(SseEventBuilder builder) throws IOException {
            sends++;
            if (sends > failAfter) {
                if (failWithIo) {
                    throw new IOException("connection closed");
                }
                throw new IllegalStateException("ResponseBodyEmitter has already completed");
            }
        }

        @Override
        public void complete() {
            completed = true;
        }
    }

    static class TestService extends EventStreamService {
        final List<RecordingEmitter> created = new ArrayList<>();
        int failAfter = Integer.MAX_VALUE;
        boolean failWithIo = false;

        TestService(OverviewService overview, AuthService auth) {
            super(overview, auth);
        }

        @Override
        protected SseEmitter createEmitter(long timeoutMs) {
            RecordingEmitter e = new RecordingEmitter(timeoutMs);
            e.failAfter = failAfter;
            e.failWithIo = failWithIo;
            created.add(e);
            return e;
        }
    }

    @AfterEach
    void clearContext() {
        AuthContext.clear();
    }

    private TestService service(AuthService auth) {
        OverviewService overview = mock(OverviewService.class);
        Map<String, Object> snap = new LinkedHashMap<>();
        snap.put("hosts", Map.of("total", 1));
        snap.put("databases", Map.of("total", 0));
        snap.put("processes", Map.of("total", 0));
        snap.put("alerts", Map.of("activeTotal", 0));
        snap.put("activeAlertTotal", 0);
        snap.put("generatedAt", "t");
        when(overview.overview()).thenReturn(snap);
        when(auth.enabled()).thenReturn(false);
        return new TestService(overview, auth);
    }

    @Test
    void subscribeSendsHelloAndInitialSnapshotBeforeRegistering() {
        TestService svc = service(mock(AuthService.class));
        AuthContext.set(new AuthContext.Session(PermissionService.syntheticAdmin(), 5L, "csrf"));
        assertTrue(svc.subscribe() instanceof RecordingEmitter);
        assertEquals(1, svc.subscriberCount());
        assertEquals(2, svc.created.get(0).sends, "hello + 初始快照应先发；成功后才入订阅表");
        // 同一快照签名下 tick 不应重复推送 snapshot（lastSig 已由初始快照记录）
        svc.tick();
        assertEquals(3, svc.created.get(0).sends, "tick 只加一条 keepalive 注释，不重发同签名 snapshot");
    }

    @Test
    void initialSendFailureCompletesEmitterAndReleasesConnectionQuota() {
        TestService svc = service(mock(AuthService.class));
        AuthContext.set(new AuthContext.Session(PermissionService.syntheticAdmin(), 6L, "csrf"));
        for (int i = 0; i < EventStreamService.MAX_PER_SESSION_CONNECTIONS + 3; i++) {
            svc.failAfter = i % 2 == 0 ? 0 : 1;
            svc.subscribe();
            RecordingEmitter e = svc.created.get(svc.created.size() - 1);
            assertTrue(e.completed, "初始发送失败必须 complete() 释放异步上下文");
            assertEquals(0, svc.subscriberCount());
        }
        svc.failAfter = Integer.MAX_VALUE;
        svc.subscribe();
        assertEquals(1, svc.subscriberCount(), "失败订阅不得泄漏连接配额");
    }

    @Test
    void tickRuntimeExceptionRemovesSubscriptionAndCompletesEmitter() {
        TestService svc = service(mock(AuthService.class));
        AuthContext.set(new AuthContext.Session(PermissionService.syntheticAdmin(), 7L, "csrf"));
        svc.failAfter = 2;
        svc.subscribe();
        assertEquals(1, svc.subscriberCount());
        svc.tick(); // keepalive 发送抛 IllegalStateException
        assertEquals(0, svc.subscriberCount(), "RuntimeException 也必须移除死连接");
        assertTrue(svc.created.get(0).completed);
    }

    @Test
    void tickIoExceptionRemovesSubscriptionAndCompletesEmitter() {
        TestService svc = service(mock(AuthService.class));
        AuthContext.set(new AuthContext.Session(PermissionService.syntheticAdmin(), 8L, "csrf"));
        svc.failAfter = 2;
        svc.failWithIo = true;
        svc.subscribe();
        assertEquals(1, svc.subscriberCount());
        svc.tick();
        assertEquals(0, svc.subscriberCount());
        assertTrue(svc.created.get(0).completed);
    }

    @Test
    void perSessionLimitStillEnforcedAfterAtomicReservation() {
        TestService svc = service(mock(AuthService.class));
        AuthContext.set(new AuthContext.Session(PermissionService.syntheticAdmin(), 9L, "csrf"));
        for (int i = 0; i < EventStreamService.MAX_PER_SESSION_CONNECTIONS; i++) {
            svc.subscribe();
        }
        ApiException ex = assertThrows(ApiException.class, svc::subscribe);
        assertEquals("SSE_LIMIT", ex.code());
        assertFalse(svc.created.get(svc.created.size() - 1).completed);
    }
}
