package com.southgrid.demx.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.southgrid.demx.common.TimeService;
import com.southgrid.demx.config.DemxProperties;
import com.southgrid.demx.store.AuditStore;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** W1.2 审计脱敏/限长单测：detail_json 不得保存口令、令牌、密钥等敏感值。 */
class AuditServiceTest {
    private final AuditService audit = new AuditService(mock(AuditStore.class), new ObjectMapper(),
        new TimeService(new DemxProperties()), new DemxProperties());

    @Test
    void sensitiveKeysAreRedactedAtAnyNesting() {
        String password = "Sup3rSecret!Pass";
        String token = "eyJhbGciOiRawTokenValue0123456789";
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("username", "alice");
        detail.put("password", password);
        detail.put("newPassword", password + "x");
        detail.put("csrfToken", token);
        detail.put("service_key", token);
        detail.put("nested", Map.of("access_token", token, "passwordCipher", "AES-ciphertext-blob",
            "Authorization", "Bearer " + token, "secret", "s3cr3t"));
        detail.put("list", List.of(Map.of("token", token, "ok", 1)));
        detail.put("note", "newPassword=" + password + " token=" + token);
        String json = audit.detailJson(detail);
        assertFalse(json.contains(password), "密码明文不能出现在审计 detail_json");
        assertFalse(json.contains(token), "令牌明文不能出现在审计 detail_json");
        assertFalse(json.contains("AES-ciphertext-blob"));
        assertFalse(json.contains("s3cr3t"));
        assertTrue(json.contains("alice"), "非敏感业务字段保留");
        assertTrue(json.contains("***"));
    }

    @Test
    void detailJsonIsBoundedAndHandlesNull() {
        String huge = "x".repeat(20000);
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("blob", huge);
        String json = audit.detailJson(detail);
        assertTrue(json.length() <= AuditService.MAX_DETAIL_CHARS, "detail_json 必须有上限: " + json.length());
        assertTrue(json.contains("..."), "超长字符串被截断");
        org.junit.jupiter.api.Assertions.assertTrue(json.length() < 2000);
        org.junit.jupiter.api.Assertions.assertNull(audit.detailJson(null));
        org.junit.jupiter.api.Assertions.assertNull(audit.detailJson(Map.of()));
        assertFalse(audit.detailJson(Map.of("description", "normal description")).contains("***"));
    }

    @Test
    void sensitiveKeyDetectionCoversCredentialVocabulary() {
        for (String k : List.of("password", "PasswordHash", "passwd", "pwd", "token", "csrfToken", "secret",
            "service_key", "agentKey", "apiKey", "authorization", "cookie", "privateKey", "credential")) {
            assertTrue(AuditService.isSensitiveKey(k), k);
        }
        for (String k : List.of("username", "displayName", "roleIds", "resourceType", "action", "page")) {
            assertFalse(AuditService.isSensitiveKey(k), k);
        }
    }

    @Test
    void nonSecretConfigKeyFieldIsNotMasked() {
        // 审批整改：配置项键名 configKey 不是秘密，必须可读；此前包含 "key" 被一律脱敏成 ***
        assertFalse(AuditService.isSensitiveKey("configKey"));
        assertFalse(AuditService.isSensitiveKey("config_key"));
        assertTrue(AuditService.isSensitiveKey("key"));
        assertTrue(AuditService.isSensitiveKey("agentKey"));
        assertTrue(AuditService.isSensitiveKey("service_key"));
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("configKey", "mf_invalid_time");
        detail.put("configValue", 180);
        String json = audit.detailJson(detail);
        assertTrue(json.contains("mf_invalid_time"), json);
        assertFalse(json.contains("***"), json);
    }

    // ------------------------------------------------------------------ R3.3 async audit queue

    private AuditService asyncAudit(AuditStore store, int capacity) {
        return new AuditService(store, new ObjectMapper(), new TimeService(new DemxProperties()),
            new DemxProperties(), capacity);
    }

    private static void await(java.util.function.BooleanSupplier cond, long timeoutMs) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (!cond.getAsBoolean() && System.currentTimeMillis() < deadline) {
            Thread.sleep(20);
        }
        assertTrue(cond.getAsBoolean(), "condition not met in " + timeoutMs + "ms");
    }

    @Test
    void successAuditIsQueuedOnlyAfterCommitAndRollbackDropsIt() {
        AuditStore store = mock(AuditStore.class);
        AuditService svc = asyncAudit(store, 16);
        TransactionSynchronizationManager.initSynchronization();
        TransactionSynchronizationManager.setActualTransactionActive(true);
        try {
            svc.success("r3.commit", "HOST", 1L, Map.of("k", "v"));
            verify(store, never()).insert(any());
            assertEquals(0L, svc.statistics().get("enqueued"));
            var syncs = TransactionSynchronizationManager.getSynchronizations();
            assertEquals(1, syncs.size());
            syncs.forEach(s -> s.afterCompletion(TransactionSynchronization.STATUS_COMMITTED));
            assertEquals(1L, svc.statistics().get("enqueued"));
            verify(store, never()).insert(any());
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
            TransactionSynchronizationManager.setActualTransactionActive(false);
        }

        long before = (Long) svc.statistics().get("enqueued");
        TransactionSynchronizationManager.initSynchronization();
        TransactionSynchronizationManager.setActualTransactionActive(true);
        try {
            svc.success("r3.rollback", "HOST", 2L, Map.of("k", "v"));
            TransactionSynchronizationManager.getSynchronizations()
                .forEach(s -> s.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK));
            assertEquals(before, svc.statistics().get("enqueued"), "回滚的 SUCCESS 审计不得入队");
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
            TransactionSynchronizationManager.setActualTransactionActive(false);
        }
    }

    @Test
    void failureAndDeniedAuditsSurviveRollback() {
        AuditStore store = mock(AuditStore.class);
        AuditService svc = asyncAudit(store, 16);
        for (String kind : List.of("failure", "denied")) {
            TransactionSynchronizationManager.initSynchronization();
            TransactionSynchronizationManager.setActualTransactionActive(true);
            try {
                if (kind.equals("failure")) {
                    svc.failure("r3.fail", "HOST", 3L, Map.of("k", "v"));
                } else {
                    svc.denied("r3.denied", "HOST", 3L, Map.of("k", "v"));
                }
                TransactionSynchronizationManager.getSynchronizations()
                    .forEach(s -> s.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK));
            } finally {
                TransactionSynchronizationManager.clearSynchronization();
                TransactionSynchronizationManager.setActualTransactionActive(false);
            }
        }
        assertEquals(2L, svc.statistics().get("enqueued"), "FAILURE/DENIED 回滚后仍须保留");
    }

    @Test
    void queueFullIncrementsDroppedCounterWithoutBlocking() {
        AuditStore store = mock(AuditStore.class);
        AuditService svc = asyncAudit(store, 2);
        svc.success("r3.full.1", "HOST", 1L, null);
        svc.success("r3.full.2", "HOST", 1L, null);
        svc.success("r3.full.3", "HOST", 1L, null);
        assertEquals(2L, svc.statistics().get("enqueued"));
        assertEquals(1L, svc.statistics().get("dropped"));
        assertEquals(2L, ((Number) svc.statistics().get("queueDepth")).longValue());
        assertEquals(2L, ((Number) svc.statistics().get("capacity")).longValue());
    }

    @Test
    void writerDrainsOnShutdownAndUsesAuditWriterThread() throws Exception {
        AuditStore store = mock(AuditStore.class);
        AtomicReference<String> thread = new AtomicReference<>();
        AtomicInteger inserts = new AtomicInteger();
        when(store.insert(any())).thenAnswer(inv -> {
            thread.set(Thread.currentThread().getName());
            inserts.incrementAndGet();
            return 1L;
        });
        AuditService svc = asyncAudit(store, 16);
        svc.startWriter();
        try {
            svc.success("r3.drain.1", "HOST", 1L, null);
            svc.failure("r3.drain.2", "HOST", 1L, null);
            svc.denied("r3.drain.3", "HOST", 1L, null);
            await(() -> Long.valueOf(3L).equals(svc.statistics().get("written")), 3000);
            assertEquals("audit-writer", thread.get());
            assertNotEquals(Thread.currentThread().getName(), thread.get());
            svc.shutdown();
            assertEquals(3, inserts.get());
            assertEquals(0L, ((Number) svc.statistics().get("queueDepth")).longValue());
            assertEquals(3L, svc.statistics().get("written"));
        } finally {
            svc.shutdown();
        }
    }

    @Test
    void concurrentTransactionalWritesNeverWriteAuditOnBusinessThreads() throws Exception {
        AuditStore store = mock(AuditStore.class);
        Set<String> insertThreads = ConcurrentHashMap.newKeySet();
        when(store.insert(any())).thenAnswer(inv -> {
            insertThreads.add(Thread.currentThread().getName());
            return 1L;
        });
        AuditService svc = asyncAudit(store, 64);
        svc.startWriter();
        int n = 8;
        ExecutorService pool = Executors.newFixedThreadPool(n);
        CountDownLatch done = new CountDownLatch(n);
        try {
            for (int i = 0; i < n; i++) {
                final long id = i;
                pool.submit(() -> {
                    TransactionSynchronizationManager.initSynchronization();
                    TransactionSynchronizationManager.setActualTransactionActive(true);
                    try {
                        svc.success("r3.concurrent", "HOST", id, Map.of("i", id));
                        TransactionSynchronizationManager.getSynchronizations()
                            .forEach(s -> s.afterCompletion(TransactionSynchronization.STATUS_COMMITTED));
                    } finally {
                        TransactionSynchronizationManager.clearSynchronization();
                        TransactionSynchronizationManager.setActualTransactionActive(false);
                        done.countDown();
                    }
                });
            }
            assertTrue(done.await(10, TimeUnit.SECONDS));
            await(() -> Long.valueOf(n).equals(svc.statistics().get("written")), 5000);
            assertEquals(Set.of("audit-writer"), insertThreads, "业务事务线程不得同步写审计");
            assertEquals(0L, svc.statistics().get("dropped"));
            assertEquals((long) n, svc.statistics().get("written"));
        } finally {
            pool.shutdownNow();
            svc.shutdown();
        }
    }
}