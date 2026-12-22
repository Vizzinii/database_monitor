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

    /**
     * R2.3：只取“现在需要扫描处理”的非终态行（已过期 / RUNNING 超时 / 租约到期且 attempts 用尽），
     * 按 ID 升序，最多 limit 条；避免 >200 条长期活跃命令把清理饿死。
     */
    List<AgentCommandRow> findActive(LocalDateTime now, int limit);

    /** 原子 claim PENDING：仅当仍为 PENDING 且未过期时成功（返回 1）。 */
    int claimPending(long id, LocalDateTime now, LocalDateTime leaseUntil);

    /** 租约到期重领：仅当 CLAIMED/RUNNING、租约已过期、attempts < maxAttempts 时成功。 */
    int reclaimExpired(long id, LocalDateTime now, LocalDateTime leaseUntil, int maxAttempts);

    /** CLAIMED → RUNNING（记录 startedAt）；仅当仍为该 attempt 的 CLAIMED 时成功。 */
    int markRunning(long id, LocalDateTime startedAt, int attempt);

    /** CLAIMED/RUNNING → 终态（SUCCEEDED/FAILED/TIMEOUT）；仅当仍为该 attempt 且未终态时成功。 */
    int complete(long id, String status, LocalDateTime finishedAt, String resultCode, String resultMessage,
                 String resultJson, int attempt);

    /**
     * W4 复审 P1-4：PENDING 命令在领取前被平台策略拒绝（例如管理员关闭 agent_script_enabled /
     * agent_process_enabled 或移出服务白名单）→ 直接终态 FAILED。仅 PENDING 且未终态时成功。
     */
    int failPending(long id, LocalDateTime now, String resultCode, String resultMessage);

    /** 非终态 → CANCELLED。 */
    int cancel(long id, LocalDateTime now);

    /** 非终态且 expiresAt <= now → EXPIRED。 */
    int markExpired(long id, LocalDateTime now);

    /** RUNNING 且 startedAt <= cutoff → TIMEOUT（服务端判定执行超时）。 */
    int markRunningTimedOut(long id, LocalDateTime cutoff, LocalDateTime now, String resultCode,
                            String resultMessage);

    /** CLAIMED/RUNNING 且租约已过期且 attempts >= maxAttempts → TIMEOUT（重试耗尽）。 */
    int markLeaseExhausted(long id, LocalDateTime now, int maxAttempts, String resultCode, String resultMessage);

    /**
     * W4.2 租约续期：仅当前 attempt 且非终态（CLAIMED/RUNNING）、未过期时成功；
     * 条件 UPDATE 同时递增续期计数（leaseRenewals>0 表示该 attempt 已被续期，sweep 不再按 startedAt 判超时）。
     */
    int renewLease(long id, int attempt, LocalDateTime leaseUntil, LocalDateTime now);

    /** W4.2 取消下发：本 Agent 已领取过（attempts>0）、尚未被 Agent 确认的 CANCELLED 命令（新→旧，最多 limit 条）。 */
    List<AgentCommandRow> findCancelledUnacked(String agentId, int limit);

    /** W4.2 取消确认：Agent 用当前 attempt 回执（终态 duplicate）后标记已送达，避免重复下发。 */
    int markCancelAck(long id, LocalDateTime now);

    /** R2.3：只有与当前 ATTEMPTS 一致的旧 attempt 回执才可确认取消送达。 */
    int markCancelAck(long id, LocalDateTime now, int attempt);
}
