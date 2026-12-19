package com.southgrid.demx.model;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

/** W2 DTO：告警模板/配置/处置、通知渠道、PROCESS 资源与 DB 深度快照。 */
public final class W2Models {
    private W2Models() {
    }

    public record ProcessDef(long id, long hostId, String name, String matchType, String matchValue,
                             String argsFilter, String description, boolean enabled, int collectFreq,
                             Long createdBy, LocalDateTime createdAt, LocalDateTime updatedAt) {
    }

    public record ProcessRequest(Long hostId, String name, String matchType, String matchValue, String argsFilter,
                                 String description, Boolean enabled, Integer collectFreq) {
    }

    public record TemplateRuleRequest(Long id, String metric, String compareOp, Double thresholdValue,
                                      Integer windowSec, String aggFunc, Integer consecutiveTimes,
                                      Integer durationSec, String severity, Boolean enabled, String description) {
    }

    public record TemplateRequest(String name, String description, Boolean enabled,
                                  List<TemplateRuleRequest> rules) {
    }

    public record AlertConfigRequest(String name, String description, Long templateId, String targetType,
                                     Long targetId, Boolean enabled, List<Long> channelIds) {
    }

    public record SilenceRequest(String name, String scopeType, Long scopeId, String resourceType, String startAt,
                                 String endAt, String reason) {
    }

    public record EventActionRequest(String note) {
    }

    public record NotifyChannelRequest(String name, String type, Map<String, Object> config, Boolean enabled) {
    }

    public record DeepSnapshotRequest(Long dbInstanceId, String kind, String collectedAt, String status,
                                      String error, List<Map<String, Object>> rows) {
    }

    public record DeepSnapshotBatch(List<DeepSnapshotRequest> snapshots) {
    }
}
