package com.southgrid.demx.web;

import com.southgrid.demx.service.IngestStatsService;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * W4.1 只读隔离统计：GET /api/ingest/stats（认证由 AuthFilter 统一负责，权限/对象范围由 IngestStatsService 校验）。
 * 可选 agentId 过滤；无权限 403、未登录 401；不返回任何样本内容或敏感 payload。
 */
@RestController
@RequestMapping("/api")
public class IngestStatsController {
    private final IngestStatsService stats;

    public IngestStatsController(IngestStatsService stats) {
        this.stats = stats;
    }

    @GetMapping("/ingest/stats")
    public Map<String, Object> ingestStats(@RequestParam(value = "agentId", required = false) String agentId) {
        return stats.stats(agentId);
    }
}
