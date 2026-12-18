package com.southgrid.demx.model;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

/** 实体行与请求 DTO（W0-B 阶段一）。 */
public final class Models {
    private Models() {
    }

    // ------------------------------------------------------------------ entities

    public record AgentNode(long id, String agentId, String agentKeyHash, String agentKeyEnc, String agentKeyMasked,
                            String hostname, String os, String osVersion, String arch, String ipList,
                            Integer cpuCores, Long memTotalMb, Long diskTotalMb, String version, String capabilities,
                            String status, LocalDateTime lastHeartbeatAt, LocalDateTime registeredAt,
                            LocalDateTime createdAt, LocalDateTime updatedAt) {
    }

    public record Host(long id, String agentId, String name, String os, String osVersion, String arch,
                       Integer cpuCores, Long memTotalMb, Long diskTotalMb, String status,
                       String innerIp, String outerIp, String ipList, LocalDateTime lastHeartbeatAt,
                       LocalDateTime lastReportAt, LocalDateTime registeredAt,
                       LocalDateTime createdAt, LocalDateTime updatedAt) {
    }

    public record DbInstance(long id, long hostId, String name, String dbType, String host, int port,
                             String instanceName, String serviceName, String siteType, String monitorMode,
                             boolean enabled, String status, String version, String connectParams,
                             String description, LocalDateTime lastSuccessAt, String lastError, LocalDateTime lastReportAt,
                             LocalDateTime createdAt, LocalDateTime updatedAt) {
    }

    public record Credential(long id, long dbInstanceId, String username, String passwordEnc, String keyId,
                             LocalDateTime createdAt, LocalDateTime updatedAt) {
    }

    public record CollectConfigRow(long id, String agentId, String scopeType, long scopeId, String configKey,
                                   int configValue, boolean enabled, long configVersion, LocalDateTime updatedAt) {
    }

    public record IngestBatch(long id, String agentId, String batchId, LocalDateTime collectedAt,
                              LocalDateTime receivedAt, String status, Long configVersion, int sampleCount,
                              int errorCount, int noDataCount, int duplicateCount, LocalDateTime lastDuplicateAt,
                              String errorText, Long processMs) {
    }

    public record MetricSample(long id, String agentId, String batchId, long batchRowId, String resourceType,
                               long resourceId, String metricFamily, String metric, Double value, String valueText,
                               String unit, String status, String errorText, LocalDateTime collectedAt,
                               LocalDateTime receivedAt) {
    }

    public record CollectHealth(long id, String agentId, String resourceType, long resourceId,
                                String metricFamily, LocalDateTime lastSuccessAt, LocalDateTime lastAttemptAt,
                                String lastError, int consecutiveFailures, Long delayMs,
                                LocalDateTime updatedAt) {
    }

    public record ProbeTask(String probeId, String agentId, Long dbInstanceId, String host, int port,
                            String username, String passwordEnc, String instanceName, String connectParams,
                            int timeoutMs, String status, LocalDateTime createdAt, LocalDateTime expiresAt,
                            LocalDateTime claimedAt, LocalDateTime finishedAt, Boolean resultOk,
                            String resultMessage, Long resultLatencyMs) {
    }

    public record AlertRule(long id, String name, String targetType, String metric, String compareOp,
                            double thresholdValue, int consecutiveTimes, int durationSec, String severity,
                            boolean enabled, String description, LocalDateTime createdAt, LocalDateTime updatedAt) {
    }

    public record AlertEvent(long id, long ruleId, String resourceType, long resourceId, String status,
                             LocalDateTime startedAt, LocalDateTime resolvedAt, Double triggerValue, Double lastValue,
                             int consecutiveCount, LocalDateTime lastEvaluatedAt, String message,
                             LocalDateTime createdAt, LocalDateTime updatedAt) {
    }

    public record AlertState(long id, long ruleId, String resourceType, long resourceId, int consecutiveCount,
                             LocalDateTime firstHitAt, LocalDateTime lastEvaluatedAt, Double lastValue,
                             LocalDateTime updatedAt) {
    }

    // ------------------------------------------------------------------ agent requests

    public record RegisterRequest(String agentId, String hostname, String os, String osVersion, String arch,
                                  List<String> ipList, Integer cpuCores, Long memTotalMb, Long diskTotalMb,
                                  String version, List<String> capabilities, String installTime) {
    }

    public record HeartbeatRequest(String status, String version) {
    }

    public record SampleInput(String family, String resourceType, Long resourceId, String metric, Double value,
                              String valueText, String unit, String status, String error) {
    }

    public record ReportRequest(String batchId, String collectedAt, Long configVersion, List<SampleInput> samples) {
    }

    public record ProbeResultRequest(String probeId, Boolean success, String message, Long latencyMs,
                                     String finishedAt) {
    }

    // ------------------------------------------------------------------ management API requests

    public record NetworkRequest(String innerIp, String outerIp, List<String> ipList) {
    }

    public record DbInstanceRequest(Long hostId, String name, String dbType, Integer port, String instanceName,
                                    String serviceName, String siteType, String username, String password,
                                    String connectParams, String monitorMode, Boolean enabled, String description,
                                    String host, Map<String, Integer> frequencies) {
    }

    public record CollectConfigRequest(String scopeType, Long scopeId, String configKey, Integer configValue) {
    }

    public record ProbeRequest(Long dbInstanceId, String agentId, String host, Integer port, String username,
                               String password, String instanceName, String connectParams, Integer waitMs,
                               Integer timeoutMs) {
    }

    // ------------------------------------------------------------------ stage 2 requests

    public record AlertRuleRequest(String name, String targetType, String metric, String compareOp,
                                   Double thresholdValue, Integer consecutiveTimes, Integer durationSec,
                                   String severity, Boolean enabled, String description) {
    }

    public record SystemConfigUpdateRequest(String value) {
    }

    public record DirectTestRequest(Long dbInstanceId, String host, Integer port, String username, String password,
                                    String connectParams, String instanceName) {
    }
}
