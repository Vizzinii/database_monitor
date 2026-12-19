package com.southgrid.demx.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.southgrid.demx.common.TimeService;
import com.southgrid.demx.config.DemxProperties;
import com.southgrid.demx.model.Models.AlertEvent;
import com.southgrid.demx.store.AlertStore;
import com.southgrid.demx.store.ConfigStore;
import com.southgrid.demx.store.NotifyStore;
import com.southgrid.demx.store.NotifyStore.ChannelRow;
import java.time.LocalDateTime;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** W2.3 通知 outbox 去重与静默语义单元测试（Mockito 模拟存储）。 */
class NotificationServiceTest {
    private final TimeService times = new TimeService(new DemxProperties());

    private AlertEvent hostEvent(long id) {
        LocalDateTime now = LocalDateTime.of(2026, 12, 19, 12, 0);
        return new AlertEvent(id, 5L, "HOST", 10L, "ACTIVE", now, null, 91.0, 91.0, 1, now,
            "主机 CPU 过高", now, now, "规则", "HOST", "host.cpu.usage_percent", ">", 80.0, "WARN", 0, 1);
    }

    private NotificationService service(NotifyStore store, NotificationSender sender, ObjectMapper json) {
        return new NotificationService(store, mock(com.southgrid.demx.config.CryptoService.class), json, sender,
            times, mock(PermissionService.class), mock(AuditService.class), mock(AlertEngine.class),
            mock(AlertStore.class), mock(ConfigStore.class));
    }

    @Test
    void enqueueDeduplicatesByEventChannelTransitionAndWritesPendingRecords() {
        NotifyStore store = mock(NotifyStore.class);
        ChannelRow ch1 = new ChannelRow(1, "hook1", "WEBHOOK", "enc", true, null, "admin",
            LocalDateTime.now(), LocalDateTime.now());
        ChannelRow ch2 = new ChannelRow(2, "mail1", "SMTP", "enc", true, null, "admin",
            LocalDateTime.now(), LocalDateTime.now());
        when(store.enabledChannelsForConfig(42L)).thenReturn(List.of(ch1, ch2));
        when(store.isSilenced(anyString(), anyLong(), any(), any())).thenReturn(false);
        Set<String> dedup = new HashSet<>();
        when(store.existsDedup(anyString())).thenAnswer(inv -> dedup.contains(inv.getArgument(0)));
        when(store.nextId()).thenReturn(100L, 101L, 102L, 103L);
        doAnswer(inv -> {
            dedup.add(inv.getArgument(11));
            return null;
        }).when(store).insertRecord(anyLong(), any(), anyLong(), anyString(), anyString(), anyInt(),
            any(LocalDateTime.class), any(), any(LocalDateTime.class), any(), any(), anyString(), anyString());

        NotificationService svc = service(store, mock(NotificationSender.class), new ObjectMapper());
        svc.enqueueForEvent(hostEvent(11L), "TRIGGER", 42L);
        assertEquals(2, dedup.size(), "两个渠道各写一条 TRIGGER 通知");
        // 同事件同转换再次调用（例如重复评估/通知事务重试）不得再入队
        svc.enqueueForEvent(hostEvent(11L), "TRIGGER", 42L);
        verify(store, times(2)).insertRecord(anyLong(), any(), anyLong(), anyString(), anyString(), anyInt(),
            any(LocalDateTime.class), any(), any(LocalDateTime.class), any(), any(), anyString(), anyString());
        // 不同转换（恢复）应为每个渠道新增一条
        svc.enqueueForEvent(hostEvent(11L), "RESOLVED", 42L);
        verify(store, times(4)).insertRecord(anyLong(), any(), anyLong(), anyString(), anyString(), anyInt(),
            any(LocalDateTime.class), any(), any(LocalDateTime.class), any(), any(), anyString(), anyString());
    }

    @Test
    void silencedOrUnconfiguredEventsDoNotEnqueue() {
        NotifyStore store = mock(NotifyStore.class);
        ChannelRow ch = new ChannelRow(1, "hook1", "WEBHOOK", "enc", true, null, "admin",
            LocalDateTime.now(), LocalDateTime.now());
        when(store.enabledChannelsForConfig(42L)).thenReturn(List.of(ch));
        when(store.isSilenced(anyString(), anyLong(), any(), any())).thenReturn(true);
        NotificationService svc = service(store, mock(NotificationSender.class), new ObjectMapper());
        svc.enqueueForEvent(hostEvent(12L), "TRIGGER", 42L);
        verify(store, never()).insertRecord(anyLong(), any(), anyLong(), anyString(), anyString(), anyInt(),
            any(LocalDateTime.class), any(), any(LocalDateTime.class), any(), any(), anyString(), anyString());
        // 无配置（独立规则）→ 不入队
        NotificationService svc2 = service(store, mock(NotificationSender.class), new ObjectMapper());
        svc2.enqueueForEvent(hostEvent(12L), "TRIGGER", null);
        verify(store, never()).insertRecord(anyLong(), any(), anyLong(), anyString(), anyString(), anyInt(),
            any(LocalDateTime.class), any(), any(LocalDateTime.class), any(), any(), anyString(), anyString());
    }

    @Test
    void webhookSenderSignsBodyAndReportsHttpFailure() throws Exception {
        com.sun.net.httpserver.HttpServer srv = com.sun.net.httpserver.HttpServer.create(
            new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        final String[] seen = new String[3];
        final int[] status = {200};
        srv.createContext("/hook", ex -> {
            seen[0] = ex.getRequestHeaders().getFirst("X-Demx-Signature");
            seen[1] = ex.getRequestHeaders().getFirst("X-Test");
            seen[2] = new String(ex.getRequestBody().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            byte[] out = "ok".getBytes();
            ex.sendResponseHeaders(status[0], out.length);
            ex.getResponseBody().write(out);
            ex.close();
        });
        srv.start();
        try {
            NotificationSender sender = new NotificationSender();
            Map<String, Object> cfg = Map.of(
                "url", "http://127.0.0.1:" + srv.getAddress().getPort() + "/hook",
                "method", "POST", "secret", "w2-secret", "headers", Map.of("X-Test", "1"), "timeoutSec", 3,
                "allowPrivate", true);
            NotificationSender.SendResult ok = sender.send("WEBHOOK", cfg, "{\"type\":\"demx.test\"}");
            assertTrue(ok.ok(), ok.error());
            assertTrue(seen[0] != null && seen[0].startsWith("sha256="));
            assertEquals("1", seen[1]);
            assertEquals("{\"type\":\"demx.test\"}", seen[2]);
            status[0] = 500;
            NotificationSender.SendResult fail = sender.send("WEBHOOK", cfg, "{}");
            assertFalse(fail.ok());
            assertTrue(fail.error() != null && fail.error().contains("500"), fail.error());
        } finally {
            srv.stop(0);
        }
    }

    /** W2 审批整改 P0-4：发送期 SSRF 复验（即使保存时被绕过，发送前再次校验 127.0.0.1）。 */
    @Test
    void senderRechecksSsrfGuardAtSendTime() {
        NotificationSender sender = new NotificationSender();
        Map<String, Object> cfg = Map.of("url", "http://127.0.0.1:1/never", "method", "POST", "timeoutSec", 2);
        NotificationSender.SendResult res = sender.send("WEBHOOK", cfg, "{}");
        assertFalse(res.ok());
        assertTrue(res.error() != null && res.error().contains("SSRF_GUARD"), res.error());
        // allowPrivate=true 才允许内网目标（连接可能失败，但不应是 SSRF_GUARD）
        Map<String, Object> allowed = Map.of("url", "http://127.0.0.1:1/never", "method", "POST", "timeoutSec", 2,
            "allowPrivate", true);
        NotificationSender.SendResult res2 = sender.send("WEBHOOK", allowed, "{}");
        assertTrue(res2.error() == null || !res2.error().contains("SSRF_GUARD"), res2.error());
    }

    @Test
    void mailboxValidationRejectsHeaderAndCommandInjection() {
        assertTrue(NotificationSender.validMailbox("ops@example.com"));
        assertTrue(NotificationSender.validMailbox("dba.team+alert@sub.example.com"));
        for (String bad : List.of("a@b.com\r\nRCPT TO:<x@y.com>", "a<b@c.com", "a>b@c.com", "a@b.com\nBcc:x@y",
            "a b@c.com", "", "@b.com", "a@", "a@b", "a@b..com", "a@b.com ")) {
            assertFalse(NotificationSender.validMailbox(bad), "应拒绝: " + bad.replace("\n", "\\n"));
        }
    }

    @Test
    void hostGuardRejectsLoopbackAndPrivateUnlessExplicitlyAllowed() {
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
            () -> NotificationSender.assertHostAllowed("127.0.0.1", false));
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
            () -> NotificationSender.assertHostAllowed("10.0.0.1", false));
        NotificationSender.assertHostAllowed("127.0.0.1", true);
    }

    /** W2 二审尾项：TEST 通知记录（eventId=null，来自 testChannel）重试必须 requireSuperAdmin。 */
    @Test
    void retryTestRecordRequiresSuperAdmin() {
        NotifyStore store = mock(NotifyStore.class);
        PermissionService perm = mock(PermissionService.class);
        LocalDateTime now = LocalDateTime.now();
        NotifyStore.RecordRow r = new NotifyStore.RecordRow(9, null, 1, "TEST", "FAILED", 1, now, "err", now,
            null, 5L, "test:9", "{\"type\":\"demx.test\"}");
        when(store.findRecord(9L)).thenReturn(r);
        when(store.resetForRetry(anyLong(), any())).thenReturn(1);
        NotificationService svc = new NotificationService(store, mock(com.southgrid.demx.config.CryptoService.class),
            new ObjectMapper(), mock(NotificationSender.class), times, perm, mock(AuditService.class),
            mock(AlertEngine.class), mock(AlertStore.class), mock(ConfigStore.class));
        svc.retryRecord(9L);
        verify(perm).requireSuperAdmin("alert.manage");
        verify(store).resetForRetry(anyLong(), any());
    }

    /** W2 二审尾项：事件记录的重试不走 requireSuperAdmin（走 alert.manage + 对象范围，既有语义不变）。 */
    @Test
    void retryEventRecordDoesNotRequireSuperAdmin() {
        NotifyStore store = mock(NotifyStore.class);
        PermissionService perm = mock(PermissionService.class);
        AlertStore alertStore = mock(AlertStore.class);
        AlertEngine alerts = mock(AlertEngine.class);
        LocalDateTime now = LocalDateTime.now();
        NotifyStore.RecordRow r = new NotifyStore.RecordRow(10, 77L, 1, "TRIGGER", "FAILED", 1, now, "err", now,
            null, 5L, "e:77:c:1:TRIGGER", "{}");
        when(store.findRecord(10L)).thenReturn(r);
        when(store.resetForRetry(anyLong(), any())).thenReturn(1);
        AlertEvent ev = hostEvent(77L);
        when(alertStore.findEvent(77L)).thenReturn(ev);
        when(alerts.canViewEvent(ev)).thenReturn(true);
        NotificationService svc = new NotificationService(store, mock(com.southgrid.demx.config.CryptoService.class),
            new ObjectMapper(), mock(NotificationSender.class), times, perm, mock(AuditService.class), alerts,
            alertStore, mock(ConfigStore.class));
        svc.retryRecord(10L);
        verify(perm, never()).requireSuperAdmin("alert.manage");
        verify(perm, org.mockito.Mockito.atLeastOnce()).require("alert.manage");
        verify(store).resetForRetry(anyLong(), any());
    }
}
