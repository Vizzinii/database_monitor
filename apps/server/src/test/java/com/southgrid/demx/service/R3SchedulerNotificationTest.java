package com.southgrid.demx.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.southgrid.demx.common.ApiException;
import com.southgrid.demx.common.TimeService;
import com.southgrid.demx.config.CryptoService;
import com.southgrid.demx.config.DemxProperties;
import com.southgrid.demx.store.AlertStore;
import com.southgrid.demx.store.ConfigStore;
import com.southgrid.demx.store.InspectStore;
import com.southgrid.demx.store.NotifyStore;
import com.southgrid.demx.store.OpsStore;
import java.lang.reflect.Field;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.invocation.Invocation;
import org.springframework.jdbc.core.JdbcTemplate;

/** R3.1：调度专用池/防重入、巡检 limit/槽位忙、通知状态机与续租。 */
class R3SchedulerNotificationTest {
    private final TimeService times = new TimeService(new DemxProperties());

    private static void await(java.util.function.BooleanSupplier cond, long timeoutMs) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (!cond.getAsBoolean() && System.currentTimeMillis() < deadline) {
            Thread.sleep(20);
        }
        assertTrue(cond.getAsBoolean(), "condition not met in " + timeoutMs + "ms");
    }

    private NotificationService service(NotifyStore store, ConfigStore configs, NotificationSender sender,
                                        CryptoService crypto) {
        return new NotificationService(store, crypto, new ObjectMapper(), sender, times,
            mock(PermissionService.class), mock(AuditService.class), mock(AlertEngine.class),
            mock(AlertStore.class), configs);
    }

    @Test
    void expiredSendingAtMaxAttemptsIsFailedWithoutReclaim() {
        NotifyStore store = mock(NotifyStore.class);
        ConfigStore configs = mock(ConfigStore.class);
        LocalDateTime now = times.now();
        NotifyStore.RecordRow r = new NotifyStore.RecordRow(7L, 77L, 1L, "TRIGGER", "SENDING", 5,
            now.minusSeconds(100), "prev", now.minusMinutes(10), null, null, "d", "{}");
        when(store.dueRecordIds(any(), eq(50))).thenReturn(List.of(7L));
        when(store.findRecord(7L)).thenReturn(r);
        when(store.failExpiredSending(eq(7L), any(LocalDateTime.class), eq(5), anyString())).thenReturn(1);
        when(configs.systemConfigInt(eq("notify_max_attempts"), anyInt())).thenReturn(5);
        when(configs.systemConfigInt(eq("notify_retry_base_sec"), anyInt())).thenReturn(30);
        NotificationService svc = service(store, configs, mock(NotificationSender.class), mock(CryptoService.class));

        NotificationService.DispatchResult res = svc.dispatchDue(50);

        verify(store).failExpiredSending(eq(7L), any(LocalDateTime.class), eq(5), anyString());
        verify(store, never()).claimRecord(anyLong(), any(), any());
        verify(store, never()).markRetry(anyLong(), anyString(), any(), any());
        assertEquals(0, res.claimed(), "超期已到 maxAttempts 的 SENDING 不能再 claim 重发");
        assertEquals(1, res.failed());
    }

    @Test
    void dispatchRenewsLeaseAfterEachRecordAndStopsWhenRenewFails() {
        for (boolean keep : new boolean[] {true, false}) {
            NotifyStore store = mock(NotifyStore.class);
            ConfigStore configs = mock(ConfigStore.class);
            LocalDateTime now = times.now();
            NotifyStore.RecordRow r = new NotifyStore.RecordRow(11L, 77L, 1L, "TRIGGER", "PENDING", 1, now,
                null, now, null, null, "d", "{}");
            when(store.dueRecordIds(any(), eq(50))).thenReturn(List.of(11L, 12L));
            when(store.claimRecord(anyLong(), any(), any())).thenReturn(1);
            when(store.findRecord(anyLong())).thenReturn(r);
            when(store.findChannel(1L)).thenReturn(new NotifyStore.ChannelRow(1L, "ch", "WEBHOOK", "enc", true,
                null, "admin", now, now));
            when(configs.systemConfigInt(eq("notify_max_attempts"), anyInt())).thenReturn(5);
            when(configs.systemConfigInt(eq("notify_retry_base_sec"), anyInt())).thenReturn(30);
            CryptoService crypto = mock(CryptoService.class);
            when(crypto.decryptPurpose(anyString(), anyString()))
                .thenReturn("{\"url\":\"http://127.0.0.1/h\",\"method\":\"POST\"}");
            NotificationSender sender = mock(NotificationSender.class);
            when(sender.send(anyString(), any(), anyString()))
                .thenReturn(new NotificationSender.SendResult(true, null, 3));
            NotificationService svc = service(store, configs, sender, crypto);
            AtomicInteger renewals = new AtomicInteger();

            NotificationService.DispatchResult res = svc.dispatchDue(50, () -> {
                renewals.incrementAndGet();
                return keep;
            });

            if (keep) {
                assertEquals(2, renewals.get(), "每处理完一条都要续租 notify_dispatch");
                assertEquals(2, res.sent());
                verify(store, times(2)).markSent(anyLong(), any(), anyLong());
            } else {
                assertEquals(1, renewals.get(), "续租失败后应停止本轮");
                assertEquals(1, res.sent());
                verify(store, times(1)).claimRecord(anyLong(), any(), any());
            }
        }
    }

    @Test
    void manualRetryOfSendingRecordIsRejected() {
        NotifyStore store = mock(NotifyStore.class);
        LocalDateTime now = times.now();
        when(store.findRecord(9L)).thenReturn(new NotifyStore.RecordRow(9L, null, 1L, "TEST", "SENDING", 1, now,
            null, now, null, null, "d", "{}"));
        NotificationService svc = service(store, mock(ConfigStore.class), mock(NotificationSender.class),
            mock(CryptoService.class));
        ApiException ex = assertThrows(ApiException.class, () -> svc.retryRecord(9L));
        assertEquals("NOTIFY_RETRY_CONFLICT", ex.code());
        verify(store, never()).resetForRetry(anyLong(), any());
    }

    @Test
    void notifyStoreWriteGuardsOnlyTouchSendingAndResetOnlyFailed() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        NotifyStore store = new NotifyStore(jdbc);
        LocalDateTime now = times.now();
        store.markSent(1L, now, 5L);
        store.markRetry(1L, "PENDING", now, "e");
        store.resetForRetry(1L, now);
        store.failExpiredSending(1L, now, 5, "e");
        List<String> sqls = org.mockito.Mockito.mockingDetails(jdbc).getInvocations().stream()
            .filter(i -> i.getMethod().getName().equals("update"))
            .map((Invocation i) -> (String) i.getArgument(0)).toList();
        assertEquals(4, sqls.size());
        assertTrue(sqls.get(0).contains("STATUS='SENDING'"), "markSent 必须限定 SENDING");
        assertTrue(sqls.get(1).contains("STATUS='SENDING'"), "markRetry 必须限定 SENDING");
        assertTrue(sqls.get(2).contains("STATUS='FAILED'"), "resetForRetry 只允许 FAILED");
        assertTrue(sqls.get(3).contains("ATTEMPTS >= ?"), "收割超期 SENDING 需满足 attempts 条件");
    }

    @Test
    void inspectStoreFindDuePlanIdsAppliesRownumLimit() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        InspectStore store = new InspectStore(jdbc);
        when(jdbc.queryForList(anyString(), eq(Long.class), any(), any())).thenReturn(List.of());
        LocalDateTime now = LocalDateTime.of(2026, 12, 22, 13, 0);
        store.findDuePlanIds(now, 20);
        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<Object[]> args = ArgumentCaptor.forClass(Object[].class);
        verify(jdbc).queryForList(sql.capture(), eq(Long.class), args.capture());
        assertTrue(sql.getValue().contains("ROWNUM"), sql.getValue());
        assertTrue(sql.getValue().contains("ORDER BY NEXT_RUN_AT, ID"), "先排序再截断");
        assertEquals(2, args.getValue().length);
        assertEquals(20, args.getValue()[1]);
    }

    @Test
    void w2SchedulerUsesBoundedDedicatedExecutorAndPreventsOverlap() throws Exception {
        NotificationService notif = mock(NotificationService.class);
        DeepSnapshotService deep = mock(DeepSnapshotService.class);
        JobLeaseService leases = mock(JobLeaseService.class);
        SystemConfigProxy sys = mock(SystemConfigProxy.class);
        when(leases.tryAcquire(eq("notify_dispatch"), anyString(), anyLong())).thenReturn(true);
        when(leases.renew(eq("notify_dispatch"), anyString(), anyLong())).thenReturn(true);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch gate = new CountDownLatch(1);
        AtomicInteger calls = new AtomicInteger();
        AtomicReference<String> threadName = new AtomicReference<>();
        when(notif.dispatchDue(anyInt(), any())).thenAnswer(inv -> {
            calls.incrementAndGet();
            threadName.set(Thread.currentThread().getName());
            entered.countDown();
            gate.await(5, TimeUnit.SECONDS);
            return new NotificationService.DispatchResult(0, 0, 0, 0);
        });
        W2Scheduler sched = new W2Scheduler(notif, deep, leases, sys, times);
        try {
            assertTrue(sched.notifyExecutor().getQueue() instanceof ArrayBlockingQueue);
            assertEquals(1, sched.notifyExecutor().getCorePoolSize());
            assertEquals(0, sched.notifyExecutor().getQueue().remainingCapacity() - W2Scheduler.EXECUTOR_QUEUE_CAPACITY);
            sched.dispatchNotifications();
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            sched.dispatchNotifications();
            Thread.sleep(100);
            assertEquals(1, calls.get(), "在途通知任务未结束前不得重复触发");
            assertTrue(threadName.get().startsWith("notify-worker"), threadName.get());
            gate.countDown();
            await(() -> !sched.isNotifyInFlight(), 3000);
            sched.dispatchNotifications();
            await(() -> calls.get() == 2, 3000);
        } finally {
            gate.countDown();
            sched.shutdown();
        }
    }

    @Test
    void w3SchedulerRunsInspectTriggerOnDedicatedThread() throws Exception {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        JobLeaseService leases = mock(JobLeaseService.class);
        when(leases.tryAcquire(eq("inspection_schedule"), anyString(), anyLong())).thenReturn(true);
        when(leases.renew(eq("inspection_schedule"), anyString(), anyLong())).thenReturn(true);
        AtomicReference<String> threadName = new AtomicReference<>();
        when(jdbc.queryForList(anyString(), eq(Long.class), any(), any())).thenAnswer(inv -> {
            threadName.set(Thread.currentThread().getName());
            return List.of();
        });
        W3Scheduler sched = new W3Scheduler(mock(InspectionService.class), mock(OpsStore.class),
            mock(W3RetentionService.class), mock(SystemConfigProxy.class), leases, times, jdbc);
        try {
            assertTrue(sched.inspectExecutor().getQueue() instanceof ArrayBlockingQueue);
            sched.runDueInspections();
            await(() -> threadName.get() != null, 3000);
            assertTrue(threadName.get().startsWith("inspect-worker"), threadName.get());
            await(() -> !sched.isInspectInFlight(), 3000);
        } finally {
            sched.shutdown();
        }
    }

    @Test
    void scheduledInspectionSlotBusySkipsInsteadOfThrowing() throws Exception {
        InspectStore store = mock(InspectStore.class);
        Map<String, Object> plan = new HashMap<>();
        plan.put("id", 1L);
        plan.put("templateId", 2L);
        plan.put("targetId", 3L);
        plan.put("enabled", true);
        plan.put("cron", "0 0 * * * *");
        when(store.findPlan(1L)).thenReturn(plan);
        InspectionService svc = new InspectionService(store, mock(DirectQueryExecutor.class),
            mock(PermissionService.class), mock(AuditService.class), times, new DemxProperties());
        Field f = InspectionService.class.getDeclaredField("runSlots");
        f.setAccessible(true);
        Semaphore slots = (Semaphore) f.get(svc);
        assertTrue(slots.tryAcquire(2), "测试需要先占满两个全局槽位");
        try {
            assertNull(svc.runScheduledPlan(1L), "槽位忙时调度应跳过并返回 null，不抛 429/FAILURE");
            verify(store, never()).claimPlan(anyLong(), anyLong(), any());
        } finally {
            slots.release(2);
        }
    }
}