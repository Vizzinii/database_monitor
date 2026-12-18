package com.southgrid.demx.model;

import java.util.List;

/** GET /api/metrics/query 的响应 DTO（字段名与契约 §4 完全一致；独立文件，不改 Models.java）。 */
public final class MetricQueryDtos {
    private MetricQueryDtos() {
    }

    /**
     * 一个返回点。
     * <ul>
     *   <li>rollup 粒度：t 为桶起点（平台时区 ISO-8601 带偏移）；avg/min/max/last 仅由数值 OK 样本计算。</li>
     *   <li>raw：每个原始样本一点，t 为 collectedAt，count=1。</li>
     *   <li>count = 该桶样本总数；okCount = 参与数值的 OK 数；errorCount/noDataCount 分别计数。</li>
     *   <li>lastText 仅来自 OK 且非空的文本；hasError = errorCount &gt; 0。</li>
     * </ul>
     */
    public record MetricPoint(String t, Double avg, Double min, Double max, Double last, int count, int okCount,
                              int errorCount, int noDataCount, String lastText, boolean hasError) {
    }

    /** 查询响应：requestedStep 为请求值（auto 或显式），step 为实际生效粒度。 */
    public record MetricQueryResponse(String resourceType, long resourceId, String metric, String from, String to,
                                      String requestedStep, String step, List<MetricPoint> points, int pointCount) {
    }
}
