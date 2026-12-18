package com.southgrid.demx.web;

import com.southgrid.demx.model.MetricQueryDtos.MetricQueryResponse;
import com.southgrid.demx.service.MetricQueryService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * W1.3 时序查询 API：{@code GET /api/metrics/query?resourceType&resourceId&metric&from&to&step=auto|raw|5m|1h|12h}。
 *
 * <p>响应字段与契约 §4 一致：{@code {resourceType,resourceId,metric,from,to,requestedStep,step,points,pointCount}}；
 * points 每项 {@code {t,avg,min,max,last,count,okCount,errorCount,noDataCount,lastText,hasError}}。
 * 权限与资源范围由 {@link MetricQueryService} 通过 PermissionService 校验；不存在返回 404，越权返回 403。
 * 旧 {@code GET /api/samples} 保持不变。</p>
 */
@RestController
@RequestMapping("/api")
public class MetricQueryController {
    private final MetricQueryService queries;

    public MetricQueryController(MetricQueryService queries) {
        this.queries = queries;
    }

    @GetMapping("/metrics/query")
    public MetricQueryResponse query(
        @RequestParam(value = "resourceType", required = false) String resourceType,
        @RequestParam(value = "resourceId", required = false) Long resourceId,
        @RequestParam(value = "metric", required = false) String metric,
        @RequestParam(value = "from", required = false) String from,
        @RequestParam(value = "to", required = false) String to,
        @RequestParam(value = "step", required = false) String step) {
        return queries.query(resourceType, resourceId, metric, from, to, step);
    }
}
