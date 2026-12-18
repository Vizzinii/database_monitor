package com.southgrid.demx.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.southgrid.demx.common.ApiException;
import com.southgrid.demx.common.TimeService;
import com.southgrid.demx.config.DemxProperties;
import com.southgrid.demx.model.AgentCommandModels.AgentCommandRow;
import com.southgrid.demx.model.AgentCommandModels.CommandCreateRequest;
import com.southgrid.demx.model.AgentCommandModels.CommandResultRequest;
import com.southgrid.demx.model.Models.AgentNode;
import com.southgrid.demx.model.Models.Host;
import com.southgrid.demx.store.AgentCommandStore;
import com.southgrid.demx.store.AgentStore;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * W1.6 命令状态机/权限/审计纯单测：用内存版 {@link AgentCommandStore}（与 DM8 实现相同的条件更新语义，
 * synchronized 模拟数据库行级原子性）驱动 {@link AgentCommandService}；PermissionService/AuditService 用 Mockito。
 */
class AgentCommandServiceTest {
    private static final long HOST_ID = 11L;
    private static final String AGENT_ID = "agent-v12";
    private static final String KEY = "0123456789abcdef0123456789abcdef";

    /** 与 JdbcAgentCommandStore 等价的内存实现：所有状态迁移都带前置状态/时间条件，返回值=affected rows。 */
    static final class MemoryCommandStore implements AgentCommandStore {
        final Map<Long, AgentCommandRow> rows = new LinkedHashMap<>();
        final AtomicInteger idSeq = new AtomicInteger(1000);

        @Override
        public synchronized long nextId() {
            return idSeq.incrementAndGet();
        }

        @Override
        public synchronized void insert(AgentCommandRow row) {
            if (rows.values().stream().anyMatch(r -> r.commandId().equals(row.commandId()))) {
                throw new org.springframework.dao.DuplicateKeyException("duplicate commandId");
            }
            if (row.idempotencyKey() != null
                && rows.values().stream().anyMatch(r -> r.agentId().equals(row.agentId())
                && row.idempotencyKey().equals(r.idempotencyKey()))) {
                throw new org.springframework.dao.DuplicateKeyException("duplicate idempotency key");
            }
            rows.put(row.id(), row);
        }

        @Override
        public synchronized AgentCommandRow findById(long id) {
            return rows.get(id);
        }

        @Override
        public synchronized AgentCommandRow findByCommandId(String commandId) {
            return rows.values().stream().filter(r -> r.commandId().equals(commandId)).findFirst().orElse(null);
        }

        @Override
        public synchronized AgentCommandRow findByIdempotencyKey(String agentId, String idempotencyKey) {
            return rows.values().stream().filter(r -> r.agentId().equals(agentId)
                && idempotencyKey.equals(r.idempotencyKey())).findFirst().orElse(null);
        }

        private List<AgentCommandRow> filtered(String agentId, Long hostId, String status, String type,
                                               Set<Long> visibleHostIds) {
            List<AgentCommandRow> out = new ArrayList<>();
            for (AgentCommandRow r : rows.values()) {
                if (agentId != null && !agentId.equals(r.agentId())) {
                    continue;
                }
                if (hostId != null && !hostId.equals(r.hostId())) {
                    continue;
                }
                if (status != null && !status.equals(r.status())) {
                    continue;
                }
                if (type != null && !type.equals(r.type())) {
                    continue;
                }
                if (visibleHostIds != null && (r.hostId() == null || !visibleHostIds.contains(r.hostId()))) {
                    continue;
                }
                out.add(r);
            }
            out.sort(Comparator.comparing(AgentCommandRow::createdAt).reversed().thenComparing(Comparator.comparingLong(AgentCommandRow::id).reversed()));
            return out;
        }

        @Override
        public synchronized List<AgentCommandRow> list(String agentId, Long hostId, String status, String type,
                                                       Set<Long> visibleHostIds, int limit, int offset) {
            if (visibleHostIds != null && visibleHostIds.isEmpty()) {
                return List.of();
            }
            List<AgentCommandRow> all = filtered(agentId, hostId, status, type, visibleHostIds);
            if (offset >= all.size()) {
                return List.of();
            }
            return new ArrayList<>(all.subList(offset, Math.min(all.size(), offset + Math.max(0, limit))));
        }

        @Override
        public synchronized long count(String agentId, Long hostId, String status, String type, Set<Long> visibleHostIds) {
            if (visibleHostIds != null && visibleHostIds.isEmpty()) {
                return 0L;
            }
            return filtered(agentId, hostId, status, type, visibleHostIds).size();
        }

        @Override
        public synchronized List<AgentCommandRow> findClaimCandidates(String agentId, LocalDateTime now, int maxAttempts,
                                                                      int limit) {
            List<AgentCommandRow> out = new ArrayList<>();
            for (AgentCommandRow r : rows.values()) {
                if (!r.agentId().equals(agentId) || r.finishedAt() != null) {
                    continue;
                }
                boolean pending = "PENDING".equals(r.status()) && r.expiresAt().isAfter(now);
                boolean expiredLease = ("CLAIMED".equals(r.status()) || "RUNNING".equals(r.status()))
                    && r.leaseUntil() != null && r.leaseUntil().isBefore(now) && r.attempts() < maxAttempts;
                if (pending || expiredLease) {
                    out.add(r);
                }
            }
            out.sort(Comparator.comparing(AgentCommandRow::createdAt).thenComparingLong(AgentCommandRow::id));
            return out.size() > limit ? new ArrayList<>(out.subList(0, limit)) : out;
        }

        @Override
        public synchronized List<AgentCommandRow> findActive(int limit) {
            List<AgentCommandRow> out = new ArrayList<>();
            for (AgentCommandRow r : rows.values()) {
                if (r.finishedAt() == null && ("PENDING".equals(r.status()) || "CLAIMED".equals(r.status())
                    || "RUNNING".equals(r.status()))) {
                    out.add(r);
                }
            }
            out.sort(Comparator.comparingLong(AgentCommandRow::id));
            return out.size() > limit ? new ArrayList<>(out.subList(0, limit)) : out;
        }

        private void replace(AgentCommandRow r) {
            rows.put(r.id(), r);
        }

        @Override
        public synchronized int claimPending(long id, LocalDateTime now, LocalDateTime leaseUntil) {
            AgentCommandRow r = rows.get(id);
            if (r == null || !"PENDING".equals(r.status()) || r.finishedAt() != null || !r.expiresAt().isAfter(now)) {
                return 0;
            }
            replace(copy(r, "CLAIMED", now, leaseUntil, r.startedAt(), r.finishedAt(), r.attempts() + 1,
                r.resultCode(), r.resultMessage(), r.resultJson()));
            return 1;
        }

        @Override
        public synchronized int reclaimExpired(long id, LocalDateTime now, LocalDateTime leaseUntil, int maxAttempts) {
            AgentCommandRow r = rows.get(id);
            if (r == null || !("CLAIMED".equals(r.status()) || "RUNNING".equals(r.status())) || r.finishedAt() != null
                || r.leaseUntil() == null || !r.leaseUntil().isBefore(now) || r.attempts() >= maxAttempts) {
                return 0;
            }
            replace(copy(r, "CLAIMED", now, leaseUntil, null, null, r.attempts() + 1, r.resultCode(),
                r.resultMessage(), r.resultJson()));
            return 1;
        }

        @Override
        public synchronized int markRunning(long id, LocalDateTime startedAt, int attempt) {
            AgentCommandRow r = rows.get(id);
            if (r == null || !"CLAIMED".equals(r.status()) || r.attempts() != attempt || r.finishedAt() != null) {
                return 0;
            }
            replace(copy(r, "RUNNING", r.claimedAt(), r.leaseUntil(), startedAt, null, r.attempts(), r.resultCode(),
                r.resultMessage(), r.resultJson()));
            return 1;
        }

        @Override
        public synchronized int complete(long id, String status, LocalDateTime finishedAt, String resultCode,
                                         String resultMessage, String resultJson, int attempt) {
            AgentCommandRow r = rows.get(id);
            if (r == null || !("CLAIMED".equals(r.status()) || "RUNNING".equals(r.status()))
                || r.attempts() != attempt || r.finishedAt() != null) {
                return 0;
            }
            replace(copy(r, status, r.claimedAt(), r.leaseUntil(), r.startedAt(), finishedAt, r.attempts(), resultCode,
                resultMessage, resultJson));
            return 1;
        }

        @Override
        public synchronized int cancel(long id, LocalDateTime now) {
            AgentCommandRow r = rows.get(id);
            if (r == null || r.finishedAt() != null || !("PENDING".equals(r.status()) || "CLAIMED".equals(r.status())
                || "RUNNING".equals(r.status()))) {
                return 0;
            }
            replace(copy(r, "CANCELLED", r.claimedAt(), r.leaseUntil(), r.startedAt(), now, r.attempts(), "CANCELLED",
                "命令已被管理员取消", r.resultJson()));
            return 1;
        }

        @Override
        public synchronized int markExpired(long id, LocalDateTime now) {
            AgentCommandRow r = rows.get(id);
            if (r == null || r.finishedAt() != null || !("PENDING".equals(r.status()) || "CLAIMED".equals(r.status())
                || "RUNNING".equals(r.status())) || r.expiresAt().isAfter(now)) {
                return 0;
            }
            replace(copy(r, "EXPIRED", r.claimedAt(), r.leaseUntil(), r.startedAt(), now, r.attempts(), "EXPIRED",
                "命令已过期（未被领取完成）", r.resultJson()));
            return 1;
        }

        @Override
        public synchronized int markRunningTimedOut(long id, LocalDateTime cutoff, LocalDateTime now, String resultCode,
                                                    String resultMessage) {
            AgentCommandRow r = rows.get(id);
            if (r == null || !"RUNNING".equals(r.status()) || r.finishedAt() != null || r.startedAt() == null
                || r.startedAt().isAfter(cutoff)) {
                return 0;
            }
            replace(copy(r, "TIMEOUT", r.claimedAt(), r.leaseUntil(), r.startedAt(), now, r.attempts(), resultCode,
                resultMessage, r.resultJson()));
            return 1;
        }

        @Override
        public synchronized int markLeaseExhausted(long id, LocalDateTime now, int maxAttempts, String resultCode,
                                                   String resultMessage) {
            AgentCommandRow r = rows.get(id);
            if (r == null || r.finishedAt() != null || !("CLAIMED".equals(r.status()) || "RUNNING".equals(r.status()))
                || r.leaseUntil() == null || !r.leaseUntil().isBefore(now) || r.attempts() < maxAttempts) {
                return 0;
            }
            replace(copy(r, "TIMEOUT", r.claimedAt(), r.leaseUntil(), r.startedAt(), now, r.attempts(), resultCode,
                resultMessage, r.resultJson()));
            return 1;
        }

        private AgentCommandRow copy(AgentCommandRow r, String status, LocalDateTime claimedAt,
                                     LocalDateTime leaseUntil, LocalDateTime startedAt, LocalDateTime finishedAt,
                                     int attempts, String resultCode, String resultMessage, String resultJson) {
            return new AgentCommandRow(r.id(), r.commandId(), r.agentId(), r.hostId(), r.type(), r.paramsJson(),
                status, r.idempotencyKey(), r.createdBy(), r.createdAt(), r.expiresAt(), claimedAt, leaseUntil,
                startedAt, finishedAt, r.timeoutSec(), attempts, resultCode, resultMessage, resultJson);
        }
    }

    private MemoryCommandStore store;
    private AgentStore agents;
    private PermissionService permissions;
    private AuditService audit;
    private AgentCommandService service;
    private TimeService times;
    private AgentNode capableAgent;
    private AgentNode legacyAgent;
    private LocalDateTime now;

    @BeforeEach
    void setUp() {
        store = new MemoryCommandStore();
        agents = mock(AgentStore.class);
        permissions = mock(PermissionService.class);
        audit = mock(AuditService.class);
        times = new TimeService(new DemxProperties());
        now = LocalDateTime.of(2026, 12, 18, 22, 0, 0);
        service = new AgentCommandService(store, agents, times, permissions, audit, new ObjectMapper());
        capableAgent = agent("agent-v12", "0.2.0", "host,db,probe,commands.v1,agent.ping,agent.sync_config,collect.now");
        legacyAgent = agent("agent-v11", "0.1.0", "host,db,probe");
        when(agents.findHostById(HOST_ID)).thenReturn(host(HOST_ID, capableAgent.agentId()));
        when(agents.findAgentByHostId(HOST_ID)).thenReturn(capableAgent);
        when(permissions.currentUserId()).thenReturn(7L);
    }

    private static AgentNode agent(String agentId, String version, String caps) {
        return new AgentNode(1, agentId, "hash", "enc", "mask", "kylin10", "Linux", "Kylin", "amd64", "10.0.0.1",
            2, 2048L, 10000L, version, caps, "ONLINE", LocalDateTime.of(2026, 12, 18, 21, 59), null, null, null);
    }

    private static Host host(long id, String agentId) {
        return new Host(id, agentId, "kylin10", "Linux", "Kylin", "amd64", 2, 2048L, 10000L, "ONLINE", "10.0.0.1",
            "10.0.0.1", "10.0.0.1", null, null, null, null, null);
    }

    private Map<String, Object> createPing() {
        return service.create(HOST_ID, new CommandCreateRequest("agent.ping", null, 30, 300, null), now);
    }

    private static String field(Map<String, Object> m, String k) {
        Object v = m.get(k);
        return v == null ? null : String.valueOf(v);
    }

    // ------------------------------------------------------------------ create / validation / old agent

    @Test
    void createReturnsPendingCommandWithAuditAndPermissionCheck() {
        Map<String, Object> cmd = service.create(HOST_ID,
            new CommandCreateRequest("collect.now", Map.of("target", "HOST"), 20, 120, "idem-1"), now);
        assertEquals("PENDING", field(cmd, "status"));
        assertEquals("collect.now", field(cmd, "type"));
        assertEquals(Long.valueOf(HOST_ID), cmd.get("hostId"));
        assertEquals(AGENT_ID, field(cmd, "agentId"));
        assertEquals(0, cmd.get("attempts"));
        assertEquals(7L, ((Number) cmd.get("createdBy")).longValue());
        assertEquals("HOST", ((Map<?, ?>) cmd.get("params")).get("target"));
        assertNotNull(cmd.get("commandId"));
        assertEquals(20, cmd.get("timeoutSec"));
        // 权限点 + 主机对象范围
        verify(permissions).require("command.execute", "HOST", HOST_ID);
        verify(audit).success(eq("command.create"), eq("HOST"), eq(HOST_ID), anyMap());
        // 幂等键：重复创建返回同一条命令，不再插入/审计
        Map<String, Object> again = service.create(HOST_ID,
            new CommandCreateRequest("collect.now", Map.of("target", "HOST"), 20, 120, "idem-1"), now.plusSeconds(5));
        assertEquals(field(cmd, "commandId"), field(again, "commandId"));
        assertEquals(1, store.rows.size());
        verify(audit, times(1)).success(eq("command.create"), eq("HOST"), eq(HOST_ID), anyMap());
        // 同键不同类型 → 409
        ApiException conflict = assertThrows(ApiException.class, () -> service.create(HOST_ID,
            new CommandCreateRequest("agent.ping", null, 20, 120, "idem-1"), now));
        assertEquals("IDEMPOTENCY_KEY_REUSED", conflict.code());
        assertEquals(409, conflict.status().value());
    }

    @Test
    void createRejectsNonWhitelistedTypesAndBadParamsBeforeInsert() {
        String[][] bad = {{"shell.run", null}, {"script.run", null}, {"process.start", null}, {"file.write", null}};
        for (String[] b : bad) {
            ApiException e = assertThrows(ApiException.class, () -> service.create(HOST_ID,
                new CommandCreateRequest(b[0], null, 30, 300, null), now));
            assertEquals(400, e.status().value(), b[0]);
        }
        // agent.ping 不接受参数
        assertThrows(ApiException.class, () -> service.create(HOST_ID,
            new CommandCreateRequest("agent.ping", Map.of("host", "x"), 30, 300, null), now));
        // collect.now 参数白名单/取值
        assertThrows(ApiException.class, () -> service.create(HOST_ID,
            new CommandCreateRequest("collect.now", Map.of("target", "DB"), 30, 300, null), now));
        assertThrows(ApiException.class, () -> service.create(HOST_ID,
            new CommandCreateRequest("collect.now", Map.of("cmd", "ls"), 30, 300, null), now));
        assertThrows(ApiException.class, () -> service.create(HOST_ID,
            new CommandCreateRequest("collect.now", Map.of("target", "ALL", "extra", "x"), 30, 300, null), now));
        // 范围
        assertThrows(ApiException.class, () -> service.create(HOST_ID,
            new CommandCreateRequest("agent.ping", null, 0, 300, null), now));
        assertThrows(ApiException.class, () -> service.create(HOST_ID,
            new CommandCreateRequest("agent.ping", null, 301, 300, null), now));
        assertThrows(ApiException.class, () -> service.create(HOST_ID,
            new CommandCreateRequest("agent.ping", null, 30, 5, null), now));
        assertThrows(ApiException.class, () -> service.create(HOST_ID,
            new CommandCreateRequest("agent.ping", null, 30, 100000, null), now));
        assertThrows(ApiException.class, () -> service.create(HOST_ID,
            new CommandCreateRequest("agent.ping", null, 30, 300, "bad key!"), now));
        assertThrows(ApiException.class, () -> service.create(HOST_ID, null, now));
        assertThrows(ApiException.class, () -> service.create(HOST_ID,
            new CommandCreateRequest(null, null, 30, 300, null), now));
        assertTrue(store.rows.isEmpty(), "no command row may be inserted for invalid requests");
        // 校验失败写 failure 审计（非 denied）
        verify(audit, times(15)).failure(eq("command.create"), eq("HOST"), eq(HOST_ID), anyMap());
        verify(audit, never()).success(anyString(), anyString(), any(), anyMap());
    }

    @Test
    void legacyV11AgentIsRejectedWithUpgradeRequiredAndNeverEntersCommandPath() {
        when(agents.findAgentByHostId(HOST_ID)).thenReturn(legacyAgent);
        ApiException e = assertThrows(ApiException.class,
            () -> service.create(HOST_ID, new CommandCreateRequest("agent.ping", null, 30, 300, null), now));
        assertEquals("AGENT_UPGRADE_REQUIRED", e.code());
        assertEquals(409, e.status().value());
        assertTrue(store.rows.isEmpty());
        verify(audit).failure(eq("command.create"), eq("HOST"), eq(HOST_ID), anyMap());
        // 旧 Agent 的 claim 直接 {command:null}，不查候选、不审计领取
        Map<String, Object> claim = service.claim(legacyAgent, null, now);
        assertNull(claim.get("command"));
        verify(audit, never()).success(eq("command.claim"), anyString(), any(), anyMap());
        verify(audit, never()).success(eq("command.create"), anyString(), any(), anyMap());
    }

    // ------------------------------------------------------------------ claim / lease / result

    @Test
    void claimIsExclusiveUnderConcurrencyAndSetsLease() throws Exception {
        Map<String, Object> created = createPing();
        String commandId = field(created, "commandId");
        int threads = 16;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<Map<String, Object>>> futures = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            futures.add(pool.submit((Callable<Map<String, Object>>) () -> {
                ready.countDown();
                go.await(5, TimeUnit.SECONDS);
                return service.claim(capableAgent, null, now.plusSeconds(1));
            }));
        }
        assertTrue(ready.await(5, TimeUnit.SECONDS));
        go.countDown();
        int winners = 0;
        for (Future<Map<String, Object>> f : futures) {
            Map<String, Object> r = f.get(5, TimeUnit.SECONDS);
            if (r.get("command") != null) {
                winners++;
                @SuppressWarnings("unchecked")
                Map<String, Object> c = (Map<String, Object>) r.get("command");
                assertEquals(commandId, c.get("commandId"));
                assertEquals("agent.ping", c.get("type"));
                assertEquals(1, c.get("attempt"));
                assertNotNull(c.get("leaseUntil"));
                assertNotNull(c.get("params"));
                assertEquals(30, c.get("timeoutSec"));
            }
        }
        pool.shutdownNow();
        assertEquals(1, winners, "exactly one concurrent claim may win");
        AgentCommandRow row = store.findByCommandId(commandId);
        assertEquals("CLAIMED", row.status());
        assertEquals(1, row.attempts());
        assertNotNull(row.claimedAt());
        assertTrue(row.leaseUntil().isAfter(row.claimedAt()));
        verify(audit, times(1)).success(eq("command.claim"), eq("COMMAND"), eq(commandId), anyMap());
    }

    @Test
    void resultMovesClaimedToSucceededAndDuplicateResultNeverOverwritesTerminal() {
        Map<String, Object> created = createPing();
        String commandId = field(created, "commandId");
        @SuppressWarnings("unchecked")
        Map<String, Object> leased = (Map<String, Object>) service.claim(capableAgent, null, now).get("command");
        int attempt = (Integer) leased.get("attempt");
        CommandResultRequest ok = new CommandResultRequest("SUCCEEDED", "PONG", "pong ok",
            Map.of("pong", true, "version", "0.2.0"), "2026-12-18T22:00:02+08:00",
            "2026-12-18T22:00:02.500+08:00", 500L, attempt);
        Map<String, Object> r = service.postResult(capableAgent, commandId, ok, now.plusSeconds(3));
        assertEquals("SUCCEEDED", field(r, "status"));
        assertEquals(false, r.get("duplicate"));
        AgentCommandRow row = store.findByCommandId(commandId);
        assertEquals("SUCCEEDED", row.status());
        assertNotNull(row.startedAt());
        assertNotNull(row.finishedAt());
        assertEquals("PONG", row.resultCode());
        assertTrue(row.resultJson().contains("\"pong\":true"));
        verify(audit).success(eq("command.result"), eq("COMMAND"), eq(commandId), anyMap());
        // 重复回执（不同状态/结果）：200，duplicate=true，终态/结果文本不被覆盖，不重复审计
        CommandResultRequest late = new CommandResultRequest("FAILED", "LATE", "late failure", "ignored", null, null,
            null, attempt);
        Map<String, Object> dup = service.postResult(capableAgent, commandId, late, now.plusSeconds(10));
        assertEquals("SUCCEEDED", field(dup, "status"));
        assertEquals(true, dup.get("duplicate"));
        AgentCommandRow unchanged = store.findByCommandId(commandId);
        assertEquals("SUCCEEDED", unchanged.status());
        assertEquals("PONG", unchanged.resultCode());
        assertEquals("pong ok", unchanged.resultMessage());
        assertEquals(row.finishedAt(), unchanged.finishedAt());
        verify(audit, times(1)).success(eq("command.result"), eq("COMMAND"), eq(commandId), anyMap());
    }

    @Test
    void staleAttemptResultIsRejectedButTerminalResultStillIdempotent() {
        Map<String, Object> created = createPing();
        String commandId = field(created, "commandId");
        service.claim(capableAgent, null, now); // attempt 1, lease = now+45s (30+15)
        // 租约到期：重领 → attempt 2
        LocalDateTime later = now.plusSeconds(60);
        @SuppressWarnings("unchecked")
        Map<String, Object> leased2 = (Map<String, Object>) service.claim(capableAgent, null, later).get("command");
        assertNotNull(leased2);
        assertEquals(2, leased2.get("attempt"));
        // 旧 attempt 的回执：409，不改变状态
        ApiException stale = assertThrows(ApiException.class, () -> service.postResult(capableAgent, commandId,
            new CommandResultRequest("SUCCEEDED", "PONG", "old", null, null, null, null, 1), later.plusSeconds(1)));
        assertEquals("STALE_COMMAND_ATTEMPT", stale.code());
        assertEquals("CLAIMED", store.findByCommandId(commandId).status());
        // 新 attempt 回执成功 → 终态；随后旧 attempt 的重试仍幂等 200（终态不覆盖）
        Map<String, Object> ok = service.postResult(capableAgent, commandId,
            new CommandResultRequest("FAILED", "X", "new", null, null, null, null, 2), later.plusSeconds(2));
        assertEquals("FAILED", field(ok, "status"));
        Map<String, Object> oldRetry = service.postResult(capableAgent, commandId,
            new CommandResultRequest("SUCCEEDED", "PONG", "old", null, null, null, null, 1), later.plusSeconds(3));
        assertEquals("FAILED", field(oldRetry, "status"));
        assertEquals(true, oldRetry.get("duplicate"));
    }

    @Test
    void leaseReclaimStopsAtMaxAttemptsThenSweepMarksTimeout() {
        Map<String, Object> created = createPing();
        String commandId = field(created, "commandId");
        LocalDateTime t = now;
        assertEquals(1, claimAttempt(t));
        t = t.plusSeconds(60);
        assertEquals(2, claimAttempt(t));
        t = t.plusSeconds(60);
        assertEquals(3, claimAttempt(t));
        t = t.plusSeconds(60);
        // attempts 已达上限 3：不能再重领
        assertNull(service.claim(capableAgent, null, t).get("command"));
        // sweep 将租约到期且 attempts 用尽的命令置 TIMEOUT 并写 failure 审计
        int changed = service.sweep(t);
        assertEquals(1, changed);
        AgentCommandRow row = store.findByCommandId(commandId);
        assertEquals("TIMEOUT", row.status());
        assertEquals("LEASE_EXHAUSTED", row.resultCode());
        assertNotNull(row.finishedAt());
        verify(audit).failure(eq("command.timeout"), eq("COMMAND"), eq(commandId), anyMap());
        // 已 TIMEOUT 的重复回执 200 且不覆盖
        Map<String, Object> dup = service.postResult(capableAgent, commandId,
            new CommandResultRequest("SUCCEEDED", "PONG", "late", null, null, null, null, 3), t.plusSeconds(1));
        assertEquals("TIMEOUT", field(dup, "status"));
        assertEquals(true, dup.get("duplicate"));
        assertEquals("TIMEOUT", store.findByCommandId(commandId).status());
    }

    private int claimAttempt(LocalDateTime at) {
        Map<String, Object> c = service.claim(capableAgent, null, at);
        assertNotNull(c.get("command"), "expected a claimable command at " + at);
        @SuppressWarnings("unchecked")
        Map<String, Object> cmd = (Map<String, Object>) c.get("command");
        return (Integer) cmd.get("attempt");
    }

    @Test
    void runningBeyondTimeoutIsMarkedTimeoutBySweepButResultBeforeTimeoutAccepted() {
        Map<String, Object> c1 = createPing();
        Map<String, Object> c2 = createPing();
        String id1 = field(c1, "commandId");
        String id2 = field(c2, "commandId");
        service.claim(capableAgent, null, now);
        @SuppressWarnings("unchecked")
        Map<String, Object> second = (Map<String, Object>) service.claim(capableAgent, null, now).get("command");
        assertNotNull(second, "two PENDING commands should both be claimable in sequence");
        assertEquals(id2, second.get("commandId"));
        // 回执 1：startedAt 很早（超过 timeoutSec=30）→ sweep 判定 TIMEOUT；id2 未开始仍 CLAIMED
        LocalDateTime started = now;
        Map<String, Object> r = service.postResult(capableAgent, id1,
            new CommandResultRequest("FAILED", "X", "ran long", null, times.iso(started), times.iso(started.plusSeconds(20)),
                20000L, 1), started.plusSeconds(20));
        assertEquals("FAILED", field(r, "status"));
        // 在 timeout 内回执被接受（不是超时）
        assertEquals("FAILED", store.findByCommandId(id1).status());
        // 取消第二个已领取命令，避免它在后续 claim 里因租约到期被重领
        assertEquals("CANCELLED", field(service.cancel(id2, now.plusSeconds(21)), "status"));

        // 另建一个只 markRunning 不回执的，startedAt 超过 30s → sweep TIMEOUT
        Map<String, Object> c3 = service.create(HOST_ID, new CommandCreateRequest("agent.ping", null, 10, 300, null),
            now.plusSeconds(100));
        String id3 = field(c3, "commandId");
        LocalDateTime t = now.plusSeconds(200);
        @SuppressWarnings("unchecked")
        Map<String, Object> leased3 = (Map<String, Object>) service.claim(capableAgent, null, t).get("command");
        assertNotNull(leased3);
        assertTrue(store.markRunning(store.findByCommandId(id3).id(), t, 1) == 1);
        assertEquals(1, service.sweep(t.plusSeconds(10)), "exactly the RUNNING overdue command times out");
        AgentCommandRow row3 = store.findByCommandId(id3);
        assertEquals("TIMEOUT", row3.status());
        assertEquals("EXECUTION_TIMEOUT", row3.resultCode());
        verify(audit).failure(eq("command.timeout"), eq("COMMAND"), eq(id3), anyMap());
        assertEquals("CANCELLED", store.findByCommandId(id2).status());
    }

    @Test
    void cancelNonTerminalSucceedsAndTerminalCancelIs409() {
        Map<String, Object> c = createPing();
        String id = field(c, "commandId");
        Map<String, Object> cancelled = service.cancel(id, now.plusSeconds(5));
        assertEquals("CANCELLED", field(cancelled, "status"));
        AgentCommandRow row = store.findByCommandId(id);
        assertEquals("CANCELLED", row.status());
        assertEquals("CANCELLED", row.resultCode());
        // create 与 cancel 各做一次 command.execute + HOST 对象范围校验
        verify(permissions, times(2)).require("command.execute", "HOST", HOST_ID);
        verify(audit).success(eq("command.cancel"), eq("COMMAND"), eq(id), anyMap());
        // 终态再取消 → 409
        ApiException e = assertThrows(ApiException.class, () -> service.cancel(id, now.plusSeconds(10)));
        assertEquals("COMMAND_ALREADY_FINISHED", e.code());
        assertEquals(409, e.status().value());
        // 取消后 Agent 迟来回执 → 200 duplicate、不覆盖 CANCELLED
        Map<String, Object> late = service.postResult(capableAgent, id,
            new CommandResultRequest("SUCCEEDED", "PONG", "late", null, null, null, null, 0), now.plusSeconds(11));
        assertEquals("CANCELLED", field(late, "status"));
        assertEquals("CANCELLED", store.findByCommandId(id).status());
    }

    @Test
    void claimAfterCancelOrExpiryReturnsNothing() {
        Map<String, Object> c1 = createPing();
        String id1 = field(c1, "commandId");
        service.cancel(id1, now);
        assertNull(service.claim(capableAgent, null, now.plusSeconds(1)).get("command"),
            "cancelled command must not be claimable");
        // 到期未领取 → 不能 claim；sweep 置 EXPIRED
        Map<String, Object> c2 = service.create(HOST_ID,
            new CommandCreateRequest("agent.ping", null, 10, 30, null), now);
        String id2 = field(c2, "commandId");
        // c2 领取后再过期 → sweep EXPIRED
        @SuppressWarnings("unchecked")
        Map<String, Object> leased = (Map<String, Object>) service.claim(capableAgent, null, now.plusSeconds(2)).get("command");
        assertNotNull(leased);
        assertEquals(id2, leased.get("commandId"));
        assertEquals(1, service.sweep(now.plusSeconds(31)));
        AgentCommandRow row2 = store.findByCommandId(id2);
        assertEquals("EXPIRED", row2.status());
        assertEquals("expired", String.valueOf(row2.resultCode()).toLowerCase());
        verify(audit).failure(eq("command.expire"), eq("COMMAND"), eq(id2), anyMap());
        assertEquals("CANCELLED", store.findByCommandId(id1).status());
    }

    @Test
    void pendingExpiresAtTriggersExpiredSweepAndCannotBeClaimedAtBoundary() {
        Map<String, Object> c = service.create(HOST_ID, new CommandCreateRequest("agent.ping", null, 10, 30, null), now);
        String id = field(c, "commandId");
        // expiresAt == now → 不可领取
        Map<String, Object> claim = service.claim(capableAgent, null, now.plusSeconds(30));
        assertNull(claim.get("command"));
        assertEquals(1, service.sweep(now.plusSeconds(30)));
        assertEquals("EXPIRED", store.findByCommandId(id).status());
    }

    // ------------------------------------------------------------------ list / get / permissions

    @Test
    void listUsesViewPermissionAndHostScopeAndPagination() {
        service.create(HOST_ID, new CommandCreateRequest("agent.ping", null, 30, 300, null), now);
        service.create(HOST_ID, new CommandCreateRequest("agent.sync_config", null, 30, 300, null), now.plusSeconds(1));
        service.create(HOST_ID, new CommandCreateRequest("collect.now", null, 30, 300, null), now.plusSeconds(2));
        // 管理员（visibleHostIds=null）
        when(permissions.visibleHostIds()).thenReturn(null);
        Map<String, Object> all = service.list(null, null, null, null, null);
        assertEquals(3L, ((Number) all.get("total")).longValue());
        assertEquals(3, ((List<?>) all.get("items")).size());
        assertEquals(1, all.get("page"));
        assertEquals(20, all.get("size"));
        verify(permissions).require("command.view");
        // 带 hostId 过滤：command.view + HOST 对象范围
        Map<String, Object> byHost = service.list(HOST_ID, null, null, null, null);
        assertEquals(3L, ((Number) byHost.get("total")).longValue());
        verify(permissions).require("command.view", "HOST", HOST_ID);
        // 状态/类型过滤
        assertEquals(1L, ((Number) service.list(HOST_ID, "PENDING", "agent.ping", null, null).get("total")).longValue());
        assertThrows(ApiException.class, () -> service.list(null, "NOPE", null, null, null));
        assertThrows(ApiException.class, () -> service.list(null, null, "shell.run", null, null));
        // 分页 1-based + size 上限
        Map<String, Object> page2 = service.list(null, null, null, 2, 2);
        assertEquals(3L, ((Number) page2.get("total")).longValue());
        assertEquals(1, ((List<?>) page2.get("items")).size());
        assertEquals("agent.ping", ((Map<?, ?>) ((List<?>) page2.get("items")).get(0)).get("type"));
        assertThrows(ApiException.class, () -> service.list(null, null, null, 0, 10));
        assertThrows(ApiException.class, () -> service.list(null, null, null, 1, 0));
        assertThrows(ApiException.class, () -> service.list(null, null, null, 1, 101));
        // 非管理员：只看到可见主机
        when(permissions.visibleHostIds()).thenReturn(Set.of(99L));
        Map<String, Object> hidden = service.list(null, null, null, null, null);
        assertEquals(0L, ((Number) hidden.get("total")).longValue());
        assertTrue(((List<?>) hidden.get("items")).isEmpty());
        when(permissions.visibleHostIds()).thenReturn(Set.of(HOST_ID));
        assertEquals(3L, ((Number) service.list(null, null, null, null, null).get("total")).longValue());
    }

    @Test
    void getAcceptsNumericIdOrCommandIdAndRequiresHostScope() {
        Map<String, Object> c = createPing();
        String commandId = field(c, "commandId");
        Object id = c.get("id");
        Map<String, Object> byUuid = service.get(commandId);
        Map<String, Object> byId = service.get(String.valueOf(id));
        assertEquals(commandId, field(byUuid, "commandId"));
        assertEquals(commandId, field(byId, "commandId"));
        verify(permissions, times(2)).require("command.view", "HOST", HOST_ID);
        assertThrows(ApiException.class, () -> service.get("not-exist"));
        // 越权：PermissionService.require 抛 403 → 服务不返回数据
        doThrow(new ApiException(org.springframework.http.HttpStatus.FORBIDDEN, "FORBIDDEN", "no"))
            .when(permissions).require(eq("command.view"), eq("HOST"), anyLong());
        ApiException denied = assertThrows(ApiException.class, () -> service.get(commandId));
        assertEquals(403, denied.status().value());
    }

    @Test
    void permissionDeniedOnCreateAndCancelPreventsStateChange() {
        doThrow(new ApiException(org.springframework.http.HttpStatus.FORBIDDEN, "FORBIDDEN", "no"))
            .when(permissions).require(eq("command.execute"), eq("HOST"), anyLong());
        assertThrows(ApiException.class, () -> service.create(HOST_ID,
            new CommandCreateRequest("agent.ping", null, 30, 300, null), now));
        assertTrue(store.rows.isEmpty());
        verify(audit, never()).success(anyString(), anyString(), any(), anyMap());
        // 预先种一条 PENDING，取消时被拒 → 状态不变
        Map<String, Object> seeded = new LinkedHashMap<>();
        AgentCommandRow row = new AgentCommandRow(1, "cmd-seed", AGENT_ID, HOST_ID, "agent.ping", "{}", "PENDING",
            null, 7L, now, now.plusSeconds(60), null, null, null, null, 30, 0, null, null, null);
        store.insert(row);
        assertThrows(ApiException.class, () -> service.cancel("cmd-seed", now));
        assertEquals("PENDING", store.findByCommandId("cmd-seed").status());
    }

    @Test
    void claimAndResultRequireMatchingAgentOwnership() {
        Map<String, Object> c = createPing();
        String id = field(c, "commandId");
        AgentNode other = agent("agent-other", "0.2.0", "commands.v1");
        assertNull(service.claim(other, null, now).get("command"));
        @SuppressWarnings("unchecked")
        Map<String, Object> leased = (Map<String, Object>) service.claim(capableAgent, null, now).get("command");
        assertNotNull(leased);
        ApiException e = assertThrows(ApiException.class, () -> service.postResult(other, id,
            new CommandResultRequest("SUCCEEDED", "PONG", "x", null, null, null, null, 1), now));
        assertEquals(404, e.status().value());
        assertThrows(ApiException.class, () -> service.postResult(capableAgent, "missing",
            new CommandResultRequest("SUCCEEDED", "PONG", "x", null, null, null, null, 1), now));
    }

    @Test
    void resultValidationRejectsBadPayloadWithoutChangingState() {
        Map<String, Object> c = createPing();
        String id = field(c, "commandId");
        service.claim(capableAgent, null, now);
        assertThrows(ApiException.class, () -> service.postResult(capableAgent, id, null, now));
        assertThrows(ApiException.class, () -> service.postResult(capableAgent, id,
            new CommandResultRequest("CANCELLED", "X", "x", null, null, null, null, 1), now));
        assertThrows(ApiException.class, () -> service.postResult(capableAgent, id,
            new CommandResultRequest("SUCCEEDED", "bad code!", "x", null, null, null, null, 1), now));
        assertThrows(ApiException.class, () -> service.postResult(capableAgent, id,
            new CommandResultRequest("SUCCEEDED", "OK", "x", null, "not-a-date", null, null, 1), now));
        assertThrows(ApiException.class, () -> service.postResult(capableAgent, id,
            new CommandResultRequest("SUCCEEDED", "OK", "x", null, "2026-12-18T22:00:10+08:00",
                "2026-12-18T22:00:00+08:00", null, 1), now));
        assertEquals("CLAIMED", store.findByCommandId(id).status());
        assertEquals(1, store.findByCommandId(id).attempts());
    }

    @Test
    void oldAgentResultIsForbidden() {
        ApiException e = assertThrows(ApiException.class, () -> service.postResult(legacyAgent, "any",
            new CommandResultRequest("SUCCEEDED", "OK", "x", null, null, null, null, 1), now));
        assertEquals(403, e.status().value());
    }

    @Test
    void capabilityDetectionIsExactAndCommaTolerant() {
        assertTrue(AgentCommandService.supportsCommands(capableAgent));
        assertFalse(AgentCommandService.supportsCommands(legacyAgent));
        assertTrue(AgentCommandService.supportsCommands(" host , db , commands.v1 "));
        assertFalse(AgentCommandService.supportsCommands("host,db,commands.v10"));
        assertFalse(AgentCommandService.supportsCommands(""));
        assertFalse(AgentCommandService.supportsCommands((String) null));
        assertFalse(AgentCommandService.supportsCommands((AgentNode) null));
    }

    @Test
    void sweepIgnoresNothingToDoAndCountsOnlyChangedRows() {
        assertEquals(0, service.sweep(now));
        Map<String, Object> c = createPing();
        assertEquals(0, service.sweep(now.plusSeconds(1)), "fresh PENDING neither expired nor timed out");
        assertEquals("PENDING", store.findByCommandId(field(c, "commandId")).status());
    }
}
