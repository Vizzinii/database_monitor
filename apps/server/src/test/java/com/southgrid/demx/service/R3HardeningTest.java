package com.southgrid.demx.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.southgrid.demx.common.ApiException;
import com.southgrid.demx.common.TimeService;
import com.southgrid.demx.config.CryptoService;
import com.southgrid.demx.config.DemxProperties;
import com.southgrid.demx.model.Models.AlertEvent;
import com.southgrid.demx.model.Models.AgentNode;
import com.southgrid.demx.model.Models.DbInstance;
import com.southgrid.demx.model.Models.Host;
import com.southgrid.demx.model.W2Models.DeepSnapshotBatch;
import com.southgrid.demx.model.W2Models.DeepSnapshotRequest;
import com.southgrid.demx.model.W2Models.NotifyChannelRequest;
import com.southgrid.demx.store.AgentStore;
import com.southgrid.demx.store.AlertStore;
import com.southgrid.demx.store.ConfigStore;
import com.southgrid.demx.store.DeepSnapshotStore;
import com.southgrid.demx.store.NotifyStore;
import com.southgrid.demx.store.NotifyStore.ChannelRow;
import com.southgrid.demx.store.NotifyStore.RecordRow;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

/** R3.4：深度快照元数据查询/批量限长、Webhook 响应限长、SSRF 网段、通知脱敏与配置校验。 */
class R3HardeningTest {
    private final TimeService times = new TimeService(new DemxProperties());
    private final ObjectMapper json = new ObjectMapper();

    private NotificationService service(NotifyStore store, CryptoService crypto, PermissionService perm,
                                        NotificationSender sender, AlertEngine alerts) {
        return new NotificationService(store, crypto, json, sender, times, perm, mock(AuditService.class),
            alerts, mock(AlertStore.class), mock(ConfigStore.class));
    }

    private static AlertEvent event(String message) {
        LocalDateTime now = LocalDateTime.of(2026, 12, 22, 12, 0);
        return new AlertEvent(1L, 5L, "HOST", 10L, "ACTIVE", now, null, 91.0, 91.0, 1, now, message,
            now, now, "rule", "HOST", "host.cpu.usage_percent", ">", 80.0, "WARN", 0, 1);
    }

    @Test
    void payloadJsonIsValidAndBoundedForHugeChineseMessage() throws Exception {
        NotifyStore store = mock(NotifyStore.class);
        ChannelRow ch = new ChannelRow(1L, "ch", "WEBHOOK", "enc", true, null, "admin",
            LocalDateTime.now(), LocalDateTime.now());
        when(store.enabledChannelsForConfig(42L)).thenReturn(List.of(ch));
        when(store.isSilenced(anyString(), anyLong(), any(), any())).thenReturn(false);
        when(store.existsDedup(anyString())).thenReturn(false);
        when(store.nextId()).thenReturn(1L);
        AlertEngine alerts = mock(AlertEngine.class);
        when(alerts.resourceLabel(anyString(), anyLong(), anyBoolean())).thenReturn("主机");
        NotificationService svc = service(store, mock(CryptoService.class), mock(PermissionService.class),
            mock(NotificationSender.class), alerts);

        svc.enqueueForEvent(event("长".repeat(20000)), "TRIGGER", 42L);

        ArgumentCaptor<String> payload = ArgumentCaptor.forClass(String.class);
        verify(store).insertRecord(anyLong(), any(), anyLong(), anyString(), anyString(), anyInt(), any(), any(),
            any(), any(), any(), anyString(), payload.capture());
        String p = payload.getValue();
        JsonNode node = json.readTree(p);
        assertEquals("demx.alert", node.get("type").asText());
        assertEquals("TRIGGER", node.get("transition").asText());
        assertTrue(p.getBytes(StandardCharsets.UTF_8).length <= 7800,
            "payload UTF-8 字节必须 <= 7800，实际 " + p.getBytes(StandardCharsets.UTF_8).length);
        assertTrue(node.get("message").asText().length() < 20000);
    }

    @Test
    void maskUrlOnlyKeepsFirstPathSegmentAndNoToken() {
        String masked = NotificationService.maskUrl("https://hooks.example.com/hook/secret-token-123?token=abc");
        assertEquals("https://hooks.example.com/hook/***", masked);
        assertFalse(masked.contains("secret-token-123"));
        assertFalse(masked.contains("abc"));
        assertEquals("http://example.com:8443/robot/***",
            NotificationService.maskUrl("http://example.com:8443/robot/send?access_token=zzz"));
    }

    @Test
    void sanitizeErrorMasksUrlQueryAndPathTokenBeforePersisting() {
        String raw = "HttpConnectTimeoutException: HTTP connect timed out: "
            + "https://hooks.example.com/services/T000/B000/SECRET-TOKEN?access_token=abc123";
        String cleaned = NotificationService.sanitizeError(raw);
        assertFalse(cleaned.contains("SECRET-TOKEN"), cleaned);
        assertFalse(cleaned.contains("abc123"), cleaned);
        assertTrue(cleaned.contains("https://hooks.example.com/services/***"), cleaned);
        assertTrue(cleaned.contains("HttpConnectTimeoutException"), "非 URL 前缀保留");
    }

    @Test
    void testRecordsAreVisibleOnlyToSuperAdmin() {
        NotifyStore store = mock(NotifyStore.class);
        PermissionService perm = mock(PermissionService.class);
        LocalDateTime now = LocalDateTime.now();
        RecordRow rec = new RecordRow(1L, null, 1L, "TEST", "FAILED", 1, now, "err", now, null, 5L,
            "test:1", "{}");
        when(store.listRecords(any(), any(), any(), anyInt())).thenReturn(List.of(rec));
        when(perm.isSuperAdmin()).thenReturn(false);
        NotificationService svc = service(store, mock(CryptoService.class), perm,
            mock(NotificationSender.class), mock(AlertEngine.class));
        assertTrue(svc.listRecords(null, null, null, 100).isEmpty(), "非超管不得看到 TEST 通知记录");
        when(perm.isSuperAdmin()).thenReturn(true);
        assertEquals(1, svc.listRecords(null, null, null, 100).size());
    }

    @Test
    void createChannelRejectsEncryptedConfigLongerThan3900() {
        NotifyStore store = mock(NotifyStore.class);
        CryptoService crypto = mock(CryptoService.class);
        when(crypto.encryptPurpose(anyString(), anyString())).thenReturn("x".repeat(3901));
        NotificationService svc = service(store, crypto, mock(PermissionService.class),
            mock(NotificationSender.class), mock(AlertEngine.class));
        NotifyChannelRequest req = new NotifyChannelRequest("n", "WEBHOOK",
            Map.of("url", "http://127.0.0.1/hook", "method", "POST", "allowPrivate", true), true);
        ApiException ex = assertThrows(ApiException.class, () -> svc.createChannel(req));
        assertEquals("NOTIFY_CONFIG_TOO_LARGE", ex.code());
        verify(store, never()).insertChannel(anyLong(), anyString(), anyString(), anyString(), anyBoolean(),
            any(), anyString(), any());
    }

    @Test
    void clearHeadersFlagClearsOldHeadersWhileOmittedHeadersKeepsThem() throws Exception {
        NotifyStore store = mock(NotifyStore.class);
        CryptoService crypto = mock(CryptoService.class);
        LocalDateTime now = LocalDateTime.now();
        String oldJson = json.writeValueAsString(Map.of("url", "http://127.0.0.1/hook", "method", "POST",
            "headers", Map.of("X-Audit", "keep-me"), "secret", "", "timeoutSec", 10, "allowPrivate", true));
        ChannelRow old = new ChannelRow(1L, "hook", "WEBHOOK", "enc", true, null, "admin", now, now);
        when(store.findChannel(1L)).thenReturn(old);
        when(store.findChannelByName("hook")).thenReturn(old);
        when(crypto.decryptPurpose(anyString(), anyString())).thenReturn(oldJson);
        when(crypto.encryptPurpose(anyString(), anyString())).thenReturn("newenc");
        NotificationService svc = service(store, crypto, mock(PermissionService.class),
            mock(NotificationSender.class), mock(AlertEngine.class));

        svc.updateChannel(1L, new NotifyChannelRequest(null, null,
            new java.util.HashMap<>(Map.of("clearHeaders", true)), null));
        ArgumentCaptor<String> plain = ArgumentCaptor.forClass(String.class);
        verify(crypto).encryptPurpose(eq(NotificationService.PURPOSE), plain.capture());
        assertTrue(plain.getValue().contains("\"headers\":{}"), plain.getValue());
        assertFalse(plain.getValue().contains("X-Audit"));

        org.mockito.Mockito.clearInvocations(crypto);
        svc.updateChannel(1L, new NotifyChannelRequest(null, null, new java.util.HashMap<>(), null));
        ArgumentCaptor<String> plain2 = ArgumentCaptor.forClass(String.class);
        verify(crypto).encryptPurpose(eq(NotificationService.PURPOSE), plain2.capture());
        assertTrue(plain2.getValue().contains("X-Audit"), "未提供 headers 时保留旧值");
    }

    @Test
    void ssrfGuardBlocksNewReservedRangesButAllowsPublicAddresses() throws Exception {
        for (String h : List.of("0.1.2.3", "198.18.0.1", "240.0.0.1", "::127.0.0.1",
            "::ffff:0:127.0.0.1", "64:ff9b::127.0.0.1")) {
            assertTrue(NotificationSender.isReservedForSsrf(InetAddress.getByName(h)), h);
            assertThrows(IllegalArgumentException.class, () -> NotificationSender.assertHostAllowed(h, false), h);
        }
        assertFalse(NotificationSender.isReservedForSsrf(InetAddress.getByName("8.8.8.8")));
        NotificationSender.assertHostAllowed("8.8.8.8", false);
    }

    @Test
    void webhookResponseBodyIsBoundedForBothSuccessAndError() throws Exception {
        HttpServer srv = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        byte[] chunk = new byte[8192];
        Arrays.fill(chunk, (byte) 'A');
        srv.createContext("/big-error", ex -> {
            try {
                ex.sendResponseHeaders(500, 0);
                try (OutputStream os = ex.getResponseBody()) {
                    for (int i = 0; i < 64; i++) os.write(chunk);
                }
            } catch (IOException ignored) {
            }
        });
        srv.createContext("/big-ok", ex -> {
            try {
                ex.sendResponseHeaders(200, 0);
                try (OutputStream os = ex.getResponseBody()) {
                    for (int i = 0; i < 64; i++) os.write(chunk);
                }
            } catch (IOException ignored) {
            }
        });
        srv.start();
        try {
            NotificationSender sender = new NotificationSender();
            int port = srv.getAddress().getPort();
            Map<String, Object> cfgerr = Map.of("url", "http://127.0.0.1:" + port + "/big-error", "method", "POST",
                "timeoutSec", 5, "allowPrivate", true);
            long t0 = System.currentTimeMillis();
            NotificationSender.SendResult res = sender.send("WEBHOOK", cfgerr, "{}");
            assertFalse(res.ok());
            assertTrue(res.error().contains("HTTP 500"), res.error());
            assertTrue(res.error().length() < 600, "非 2xx 响应只截 200 字: " + res.error().length());
            assertTrue(System.currentTimeMillis() - t0 < 5000, "不得读完 512KB 响应体");
            Map<String, Object> cfok = Map.of("url", "http://127.0.0.1:" + port + "/big-ok", "method", "POST",
                "timeoutSec", 5, "allowPrivate", true);
            NotificationSender.SendResult ok = sender.send("WEBHOOK", cfok, "{}");
            assertTrue(ok.ok(), ok.error());
        } finally {
            srv.stop(0);
        }
    }

    @Test
    void deepSnapshotMetaQueriesDoNotSelectDataJson() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.query(anyString(), any(RowMapper.class), any(), any())).thenReturn(List.of());
        DeepSnapshotStore store = new DeepSnapshotStore(jdbc);
        store.latestMeta(1L, "INI");
        store.historyMeta(1L, "INI", 5);
        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(jdbc, times(2)).query(sql.capture(), any(RowMapper.class), any(), any());
        for (String s : sql.getAllValues()) {
            assertFalse(s.toUpperCase().contains("DATA_JSON"), "元数据查询不得 SELECT DATA_JSON: " + s);
            assertTrue(s.contains("ROW_COUNT"));
        }
    }

    @Test
    void deepSnapshotBatchOver16MbIsRejected() {
        DeepSnapshotStore store = mock(DeepSnapshotStore.class);
        ConfigStore configs = mock(ConfigStore.class);
        AgentStore agents = mock(AgentStore.class);
        AgentNode agent = mock(AgentNode.class);
        Host host = mock(Host.class);
        DbInstance db = mock(DbInstance.class);
        when(agent.agentId()).thenReturn("a1");
        when(host.id()).thenReturn(10L);
        when(db.id()).thenReturn(20L);
        when(agents.findHostByAgentId("a1")).thenReturn(host);
        when(configs.listDbsByHost(10L)).thenReturn(List.of(db));
        PlatformTransactionManager txm = mock(PlatformTransactionManager.class);
        when(txm.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        DeepSnapshotService svc = new DeepSnapshotService(store, configs, agents,
            mock(PermissionService.class), json, times, new DemxProperties(), txm);
        String now = OffsetDateTime.now().toString();
        List<DeepSnapshotRequest> snaps = new java.util.ArrayList<>();
        for (int i = 0; i < 5; i++) {
            snaps.add(new DeepSnapshotRequest(20L, "INI", now, "OK", null,
                List.of(Map.of("k", "x".repeat(3_900_000)))));
        }
        ApiException ex = assertThrows(ApiException.class,
            () -> svc.acceptFromAgent(agent, new DeepSnapshotBatch(snaps)));
        assertEquals("SNAPSHOT_BATCH_TOO_LARGE", ex.code());
        assertEquals(0, org.mockito.Mockito.mockingDetails(store).getInvocations().size(),
            "超限批次应在写库前整体拒绝，不调用 store.insert");
    }

}