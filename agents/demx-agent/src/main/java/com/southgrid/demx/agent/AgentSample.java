package com.southgrid.demx.agent;

import java.util.LinkedHashMap;
import java.util.Map;

/** 单个指标样本（协议 samples[] 元素）。失败/无数据时 value 必须为 null。 */
public record AgentSample(String family, String resourceType, long resourceId, String metric,
                          Double value, String valueText, String unit, String status, String error) {

    public Map<String, Object> toMap() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("family", family);
        m.put("resourceType", resourceType);
        m.put("resourceId", resourceId);
        m.put("metric", metric);
        m.put("value", value);
        m.put("valueText", valueText);
        m.put("unit", unit);
        m.put("status", status);
        m.put("error", error);
        return m;
    }

    public static AgentSample ok(String family, String resourceType, long resourceId, String metric,
                                 double value, String unit) {
        return new AgentSample(family, resourceType, resourceId, metric, value, null, unit, "OK", null);
    }

    public static AgentSample okText(String family, String resourceType, long resourceId, String metric,
                                     String valueText, String unit) {
        return new AgentSample(family, resourceType, resourceId, metric, null, valueText, unit, "OK", null);
    }

    public static AgentSample okBoth(String family, String resourceType, long resourceId, String metric,
                                     double value, String valueText, String unit) {
        return new AgentSample(family, resourceType, resourceId, metric, value, valueText, unit, "OK", null);
    }

    public static AgentSample noData(String family, String resourceType, long resourceId, String metric,
                                     String unit, String reason) {
        return new AgentSample(family, resourceType, resourceId, metric, null, null, unit, "NO_DATA", reason);
    }

    public static AgentSample error(String family, String resourceType, long resourceId, String metric,
                                    String unit, String message) {
        String msg = message == null ? "采集失败" : message;
        if (msg.length() > 900) {
            msg = msg.substring(0, 900);
        }
        return new AgentSample(family, resourceType, resourceId, metric, null, null, unit, "ERROR", msg);
    }
}
