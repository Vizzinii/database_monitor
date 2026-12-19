package com.southgrid.demx.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import java.util.List;

/** W3 日常运维/管理 API 的请求 DTO（记录类；与 Jackson 直接绑定）。 */
public final class W3Models {
    private W3Models() {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record InspectItemRequest(Long id, String name, String sql, String expectType, String expectValue,
                                     String severity, Integer timeoutMs, Boolean enabled, Integer seq) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record InspectTemplateRequest(String name, String description, Boolean enabled,
                                         List<InspectItemRequest> items) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record InspectPlanRequest(String name, Long templateId, String targetType, Long targetId,
                                     String cron, Boolean enabled) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record CustomMonitorRequest(String name, String monitorType, String targetType, Long targetId,
                                       String definition, Integer intervalSec, Integer timeoutMs, Boolean enabled) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record CustomResultRequest(String monitorId, Integer version, String executionId, String status,
                                      Long startedAt, Long finishedAt, Double value, String resultText,
                                      String errorText, Long elapsedMs) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record CustomResultBatch(List<CustomResultRequest> results) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record BatchTaskRequest(String name, String taskType, String content, String targetSelector,
                                   Integer parallelism, Integer timeoutMs, Boolean enabled, String description) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record BatchRunRequest(Long taskId, List<Long> targetIds) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record HostSshRequest(Integer port, String username, String password) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ProfileUpdateRequest(String displayName) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record PreferenceRequest(String theme, Integer pageRefreshSec) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ApiTokenRequest(String username, String password, Long validTimeSec) {
    }
}
