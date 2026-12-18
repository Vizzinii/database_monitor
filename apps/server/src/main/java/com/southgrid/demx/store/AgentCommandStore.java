package com.southgrid.demx.store;

import com.southgrid.demx.model.AgentCommandModels.AgentCommandRow;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Set;

/**
 * AGENT_COMMAND 存储抽象（W1.6）。所有状态迁移都是带前置状态/时间的条件 UPDATE，
 * 调用方根据返回的 affected rows（0/1）判断是否赢得竞争；不使用 RETURNING/CTE。
 */
public interface AgentCommandStore {
    long nextId();

    void insert(AgentCommandRow row);

    AgentCommandRow findById(long id);

    AgentCommandRow findByCommandId(String commandId);

    AgentCommandRow findByIdempotencyKey(String agentId, String idempotencyKey);

    /**
     * 管理端列表（新→旧）。agentId/hostId/status/type 可为 null；visibleHostIds 为 null 表示不限，
     * 空集合表示无可见主机（返回空）。limit/offset 为分页。
     */
    List<AgentCommandRow> list(String agentId, Long hostId, String status, String type, Set<Long> visibleHostIds,
                               int limit, int offset);

    long count(String agentId, Long hostId, String status, String type, Set<Long> visibleHostIds);

    /** 可领取候选：PENDING 且未过期；或 CLAIMED/RUNNING 且租约到期、attempts 未达上限。按创建时间先后。 */
    List<AgentCommandRow> findClaimCandidates(String agentId, LocalDateTime now, int maxAttempts, int limit);

    /** 非终态行（供后台过期/超时扫描），按 ID 升序。 */
    List<AgentCommandRow> findActive(int limit);

    /** 原子 claim PENDING：仅当仍为 PENDING 且未过期时成功（返回 1）。 */
    int claimPending(long id, LocalDateTime now, LocalDateTime leaseUntil);

    /** 租约到期重领：仅当 CLAIMED/RUNNING、租约已过期、attempts < maxAttempts 时成功。 */
    int reclaimExpired(long id, LocalDateTime now, LocalDateTime leaseUntil, int maxAttempts);

    /** CLAIMED → RUNNING（记录 startedAt）；仅当仍为该 attempt 的 CLAIMED 时成功。 */
    int markRunning(long id, LocalDateTime startedAt, int attempt);

    /** CLAIMED/RUNNING → 终态（SUCCEEDED/FAILED/TIMEOUT）；仅当仍为该 attempt 且未终态时成功。 */
    int complete(long id, String status, LocalDateTime finishedAt, String resultCode, String resultMessage,
                 String resultJson, int attempt);

    /** 非终态 → CANCELLED。 */
    int cancel(long id, LocalDateTime now);

    /** 非终态且 expiresAt <= now → EXPIRED。 */
    int markExpired(long id, LocalDateTime now);

    /** RUNNING 且 startedAt <= cutoff → TIMEOUT（服务端判定执行超时）。 */
    int markRunningTimedOut(long id, LocalDateTime cutoff, LocalDateTime now, String resultCode,
                            String resultMessage);

    /** CLAIMED/RUNNING 且租约已过期且 attempts >= maxAttempts → TIMEOUT（重试耗尽）。 */
    int markLeaseExhausted(long id, LocalDateTime now, int maxAttempts, String resultCode, String resultMessage);
}
