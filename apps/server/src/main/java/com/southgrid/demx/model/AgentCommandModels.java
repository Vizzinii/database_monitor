package com.southgrid.demx.model;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

/**
 * W1.6 Agent 命令通道的独立 DTO（不修改 Models.java）：
 * 管理端创建请求、Agent 端 claim/result 请求，以及数据库行投影。
 */
public final class AgentCommandModels {
    private AgentCommandModels() {
    }

    /** 创建命令：POST /api/hosts/{hostId}/commands。params 可为空或 JSON 对象。 */
    public record CommandCreateRequest(String type, Map<String, Object> params, Integer timeoutSec,
                                       Integer expiresInSec, String idempotencyKey) {
    }

    /** Agent claim 请求体（可空）；capabilities 仅作兼容保留，服务端以已注册 AGENT_NODE.CAPABILITIES 为准。 */
    public record CommandClaimRequest(List<String> capabilities) {
    }

    /** Agent 回执：POST /agent/commands/{commandId}/result。status 仅 SUCCEEDED/FAILED/TIMEOUT。 */
    public record CommandResultRequest(String status, String resultCode, String message, Object result,
                                       String startedAt, String finishedAt, Long durationMs, Integer attempt) {
    }

    /** W4.2：Agent 租约续期请求 POST /agent/commands/{commandId}/lease（attempt 必须为当前尝试）。 */
    public record CommandLeaseRequest(Integer attempt) {
    }

    /**
     * AGENT_COMMAND 行投影（含 LEFT JOIN HOST 得到的 hostId，AGENT_COMMAND 表本身按契约不含 HOST_ID）。
     * 状态：PENDING/CLAIMED/RUNNING/SUCCEEDED/FAILED/TIMEOUT/CANCELLED/EXPIRED。
     */
    public record AgentCommandRow(long id, String commandId, String agentId, Long hostId, String type,
                                  String paramsJson, String status, String idempotencyKey, Long createdBy,
                                  LocalDateTime createdAt, LocalDateTime expiresAt, LocalDateTime claimedAt,
                                  LocalDateTime leaseUntil, LocalDateTime startedAt, LocalDateTime finishedAt,
                                  Integer timeoutSec, int attempts, String resultCode, String resultMessage,
                                  String resultJson, int leaseRenewals, LocalDateTime cancelAckAt) {
    }
}
