package com.southgrid.demx.web;

import com.southgrid.demx.model.Models.AgentNode;
import com.southgrid.demx.model.W3Models.CustomResultBatch;
import com.southgrid.demx.service.AgentService;
import com.southgrid.demx.service.CustomMonitorService;
import java.util.Map;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** W3.3 Agent 专用自定义监控结果回传端点：POST /agent/custom-results（X-Agent-Id/X-Agent-Key 鉴权）。 */
@RestController
@RequestMapping("/agent")
public class AgentCustomController {
    private final AgentService agentService;
    private final CustomMonitorService customMonitors;

    public AgentCustomController(AgentService agentService, CustomMonitorService customMonitors) {
        this.agentService = agentService;
        this.customMonitors = customMonitors;
    }

    @PostMapping("/custom-results")
    public Map<String, Object> customResults(
        @RequestHeader(value = "X-Agent-Id", required = false) String agentId,
        @RequestHeader(value = "X-Agent-Key", required = false) String agentKey,
        @RequestBody(required = false) CustomResultBatch batch) {
        AgentNode agent = agentService.authenticate(agentId, agentKey);
        return customMonitors.acceptResults(agent, batch);
    }
}
