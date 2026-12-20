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

    /**
     * INGEST_BATCH。W4.1 追加 lateFlag/ingestDelayMs/ingestMode/alertSkipped（V017；旧行默认 0/null/REALTIME/0）。
     * lateFlag=1 表示按迟到接收（已入库，collectedAt 早于平台时间 maxClockSkewSec 以上、仍在补传时限内）。
     */
    public record IngestBatch(long id, String agentId, String batchId, LocalDateTime collectedAt,
                              LocalDateTime receivedAt, String status, Long configVersion, int sampleCount,
                              int errorCount, int noDataCount, int duplicateCount, LocalDateTime lastDuplicateAt,
                              String errorText, Long processMs, int lateFlag, Long ingestDelayMs,
                              String ingestMode, int alertSkipped) {
        /** 兼容 W4.0 及之前构造：迟到字段取安全默认（0/null/REALTIME/0）。 */
        public IngestBatch(long id, String agentId, String batchId, LocalDateTime collectedAt,
                           LocalDateTime receivedAt, String status, Long configVersion, int sampleCount,
                           int errorCount, int noDataCount, int duplicateCount, LocalDateTime lastDuplicateAt,
                           String errorText, Long processMs) {
            this(id, agentId, batchId, collectedAt, receivedAt, status, configVersion, sampleCount, errorCount,
                noDataCount, duplicateCount, lastDuplicateAt, errorText, processMs, 0, null, "REALTIME", 0);
        }

        public boolean late() {
            return lateFlag == 1;
        }
    }

    /** METRIC_SAMPLE。W4.1 追加 lateFlag（V017，默认 0；随迟到批次入库的样本为 1）。 */
    public record MetricSample(long id, String agentId, String batchId, long batchRowId, String resourceType,
                               long resourceId, String metricFamily, String metric, Double value, String valueText,
                               String unit, String status, String errorText, LocalDateTime collectedAt,
                               LocalDateTime receivedAt, int lateFlag) {
        /** 兼容 W4.0 及之前构造。 */
        public MetricSample(long id, String agentId, String batchId, long batchRowId, String resourceType,
                            long resourceId, String metricFamily, String metric, Double value, String valueText,
                            String unit, String status, String errorText, LocalDateTime collectedAt,
                            LocalDateTime receivedAt) {
            this(id, agentId, batchId, batchRowId, resourceType, resourceId, metricFamily, metric, value, valueText,
                unit, status, errorText, collectedAt, receivedAt, 0);
        }

        public boolean late() {
            return lateFlag == 1;
        }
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
                            boolean enabled, String description, LocalDateTime createdAt, LocalDateTime updatedAt,
                            LocalDateTime deletedAt, int version, Long configId, Long targetResourceId,
                            Long templateRuleId) {
        /** W1 兼容构造（独立规则：不属于告警配置/模板）。 */
        public AlertRule(long id, String name, String targetType, String metric, String compareOp,
                         double thresholdValue, int consecutiveTimes, int durationSec, String severity,
                         boolean enabled, String description, LocalDateTime createdAt, LocalDateTime updatedAt,
                         LocalDateTime deletedAt, int version) {
            this(id, name, targetType, metric, compareOp, thresholdValue, consecutiveTimes, durationSec, severity,
                enabled, description, createdAt, updatedAt, deletedAt, version, null, null, null);
        }

        /** W0-B 兼容构造（未删除、版本 0）。 */
        public AlertRule(long id, String name, String targetType, String metric, String compareOp,
                         double thresholdValue, int consecutiveTimes, int durationSec, String severity,
                         boolean enabled, String description, LocalDateTime createdAt, LocalDateTime updatedAt) {
            this(id, name, targetType, metric, compareOp, thresholdValue, consecutiveTimes, durationSec, severity,
                enabled, description, createdAt, updatedAt, null, 0, null, null, null);
        }
    }

    /**
     * W1.5：事件自带规则快照（ruleName/targetType/metric/compareOp/thresholdValue/severity/durationSec/
     * consecutiveTimes）。快照在事件创建时固化，规则后续修改/逻辑删除不回写历史事件。
     */
    public record AlertEvent(long id, long ruleId, String resourceType, long resourceId, String status,
                             LocalDateTime startedAt, LocalDateTime resolvedAt, Double triggerValue, Double lastValue,
                             int consecutiveCount, LocalDateTime lastEvaluatedAt, String message,
                             LocalDateTime createdAt, LocalDateTime updatedAt, String ruleName, String targetType,
                             String metric, String compareOp, Double thresholdValue, String severity,
                             Integer durationSec, Integer consecutiveTimes, LocalDateTime acknowledgedAt,
                             String acknowledgedBy, LocalDateTime ignoredAt, String ignoredBy,
                             LocalDateTime closedAt, String closedBy) {
        /** W1/W2 兼容构造（无处置时间字段）。 */
        public AlertEvent(long id, long ruleId, String resourceType, long resourceId, String status,
                          LocalDateTime startedAt, LocalDateTime resolvedAt, Double triggerValue, Double lastValue,
                          int consecutiveCount, LocalDateTime lastEvaluatedAt, String message,
                          LocalDateTime createdAt, LocalDateTime updatedAt, String ruleName, String targetType,
                          String metric, String compareOp, Double thresholdValue, String severity,
                          Integer durationSec, Integer consecutiveTimes) {
            this(id, ruleId, resourceType, resourceId, status, startedAt, resolvedAt, triggerValue, lastValue,
                consecutiveCount, lastEvaluatedAt, message, createdAt, updatedAt, ruleName, targetType, metric,
                compareOp, thresholdValue, severity, durationSec, consecutiveTimes, null, null, null, null,
                null, null);
        }

        /** W0-B/内存测试兼容构造（无快照）。 */
        public AlertEvent(long id, long ruleId, String resourceType, long resourceId, String status,
                          LocalDateTime startedAt, LocalDateTime resolvedAt, Double triggerValue, Double lastValue,
                          int consecutiveCount, LocalDateTime lastEvaluatedAt, String message,
                          LocalDateTime createdAt, LocalDateTime updatedAt) {
            this(id, ruleId, resourceType, resourceId, status, startedAt, resolvedAt, triggerValue, lastValue,
                consecutiveCount, lastEvaluatedAt, message, createdAt, updatedAt, null, null, null, null, null,
                null, null, null);
        }

        public AlertEvent withSnapshots(AlertRule rule) {
            return new AlertEvent(id, ruleId, resourceType, resourceId, status, startedAt, resolvedAt, triggerValue,
                lastValue, consecutiveCount, lastEvaluatedAt, message, createdAt, updatedAt, rule.name(),
                rule.targetType(), rule.metric(), rule.compareOp(), rule.thresholdValue(), rule.severity(),
                rule.durationSec(), rule.consecutiveTimes());
        }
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

    /**
     * 心跳请求。W4.1 追加 Agent 本地 spool 诊断（可选；旧 Agent 不发时均为 null，不影响心跳语义）。
     * 仅计数与截断后的最近错误文本，不含任何样本 payload。
     */
    public record HeartbeatRequest(String status, String version, Integer spooled, Long dropped,
                                   Long quarantined, Long corrupt, Long spoolBytes, String lastError) {
        /** 兼容旧调用方。 */
        public HeartbeatRequest(String status, String version) {
            this(status, version, null, null, null, null, null, null);
        }
    }

    public record SampleInput(String family, String resourceType, Long resourceId, String metric, Double value,
                              String valueText, String unit, String status, String error) {
    }

    /**
     * 上报请求。W4.1 可选字段 replay=true 表示 spool 重放（同 batchId 重发），originalCollectedAt 为原始采集时间；
     * 服务端忽略未知字段并据延迟判定迟到：LATE_FLAG/INGEST_DELAY_MS/INGEST_MODE（REPLAY 或 LATE）。
     */
    public record ReportRequest(String batchId, String collectedAt, Long configVersion, List<SampleInput> samples,
                                Boolean replay, String originalCollectedAt) {
        /** 兼容旧调用方（非重放）。 */
        public ReportRequest(String batchId, String collectedAt, Long configVersion, List<SampleInput> samples) {
            this(batchId, collectedAt, configVersion, samples, null, null);
        }
    }

    public record ProbeResultRequest(String probeId, Boolean success, String message, Long latencyMs,
                                     String finishedAt) {
    }

    // ------------------------------------------------------------------ management API requests

    public record NetworkRequest(String innerIp, String outerIp, List<String> ipList) {
    }

    /** W1.7 主机编辑（不含 IP，IP 走网络配置端点）。字段省略保持原值。 */
    public record HostUpdateRequest(String name, String os, String osVersion, String arch, Integer cpuCores,
                                    Long memTotalMb, Long diskTotalMb) {
    }

    /** W1.7 主机所属资源组替换请求。 */
    public record HostGroupsRequest(List<Long> groupIds) {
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
