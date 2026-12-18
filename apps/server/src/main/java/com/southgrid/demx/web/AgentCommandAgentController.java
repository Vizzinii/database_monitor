package com.southgrid.demx.web;

import com.southgrid.demx.model.AgentCommandModels.CommandClaimRequest;
import com.southgrid.demx.model.AgentCommandModels.CommandResultRequest;
import com.southgrid.demx.model.Models.AgentNode;
import com.southgrid.demx.service.AgentCommandService;
import com.southgrid.demx.service.AgentService;
import java.util.Map;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * W1.6 Agent 端命令 API（协议 v1.2，独立控制器，不改 AgentController）：
 * POST /agent/commands/claim、POST /agent/commands/{commandId}/result。
 * 鉴权与现有 /agent/** 相同（X-Agent-Id + X-Agent-Key → AgentService.authenticate）；
 * 旧 v1.1 Agent 仍可注册/心跳/上报，claim 返回 {command:null}，不进入命令路径。
 */
@RestController
@RequestMapping("/agent/commands")
public class AgentCommandAgentController {
    private final AgentService agentService;
    private final AgentCommandService commands;

    public AgentCommandAgentController(AgentService agentService, AgentCommandService commands) {
        this.agentService = agentService;
        this.commands = commands;
    }

    @PostMapping("/claim")
    public Map<String, Object> claim(
        @RequestHeader(value = "X-Agent-Id", required = false) String agentId,
        @RequestHeader(value = "X-Agent-Key", required = false) String agentKey,
        @RequestBody(required = false) CommandClaimRequest request) {
        AgentNode agent = agentService.authenticate(agentId, agentKey);
        return commands.claim(agent, request);
    }

    @PostMapping("/{commandId}/result")
    public Map<String, Object> result(
        @RequestHeader(value = "X-Agent-Id", required = false) String agentId,
        @RequestHeader(value = "X-Agent-Key", required = false) String agentKey,
        @PathVariable String commandId,
        @RequestBody(required = false) CommandResultRequest request) {
        AgentNode agent = agentService.authenticate(agentId, agentKey);
        return commands.postResult(agent, commandId, request);
    }
}
