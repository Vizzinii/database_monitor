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
                "method", "POST", "secret", "w2-secret", "headers", Map.of("X-Test", "1"), "timeoutSec", 3);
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
}
