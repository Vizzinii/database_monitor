package com.southgrid.demx.web;

import com.southgrid.demx.model.Models.AgentNode;
import com.southgrid.demx.model.Models.HeartbeatRequest;
import com.southgrid.demx.model.Models.ProbeResultRequest;
import com.southgrid.demx.model.Models.RegisterRequest;
import com.southgrid.demx.model.Models.ReportRequest;
import com.southgrid.demx.service.AgentService;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Agent 主动出站协议端点（v1.0，见 docs/protocols/agent-protocol.md）。 */
@RestController
@RequestMapping("/agent")
public class AgentController {
    private final AgentService agentService;

    public AgentController(AgentService agentService) {
        this.agentService = agentService;
    }

    @PostMapping("/register")
    public Map<String, Object> register(
        @RequestHeader(value = "X-Agent-Key", required = false) String agentKey,
        @RequestHeader(value = "X-Agent-Enroll-Key", required = false) String enrollKey,
        @RequestHeader(value = "X-Agent-Id", required = false) String agentId,
        @RequestBody(required = false) RegisterRequest request) {
        return agentService.register(agentKey, enrollKey, agentId, request);
    }

    @PostMapping("/heartbeat")
    public Map<String, Object> heartbeat(
        @RequestHeader(value = "X-Agent-Id", required = false) String agentId,
        @RequestHeader(value = "X-Agent-Key", required = false) String agentKey,
        @RequestBody(required = false) HeartbeatRequest request) {
        AgentNode agent = agentService.authenticate(agentId, agentKey);
        return agentService.heartbeat(agent,
            request == null ? null : request.status(), request == null ? null : request.version());
    }

    @PostMapping("/report")
    public Map<String, Object> report(
        @RequestHeader(value = "X-Agent-Id", required = false) String agentId,
        @RequestHeader(value = "X-Agent-Key", required = false) String agentKey,
        @RequestBody(required = false) ReportRequest request) {
        AgentNode agent = agentService.authenticate(agentId, agentKey);
        return agentService.report(agent, request);
    }

    @GetMapping("/config")
    public Map<String, Object> config(
        @RequestHeader(value = "X-Agent-Id", required = false) String agentId,
        @RequestHeader(value = "X-Agent-Key", required = false) String agentKey,
        @RequestParam(value = "version", required = false) Long version) {
        AgentNode agent = agentService.authenticate(agentId, agentKey);
        return agentService.config(agent, version);
    }

    @GetMapping("/probes")
    public Map<String, Object> probes(
        @RequestHeader(value = "X-Agent-Id", required = false) String agentId,
        @RequestHeader(value = "X-Agent-Key", required = false) String agentKey) {
        AgentNode agent = agentService.authenticate(agentId, agentKey);
        return agentService.claimProbes(agent);
    }

    @PostMapping("/probes/result")
    public Map<String, Object> probeResult(
        @RequestHeader(value = "X-Agent-Id", required = false) String agentId,
        @RequestHeader(value = "X-Agent-Key", required = false) String agentKey,
        @RequestBody(required = false) ProbeResultRequest request) {
        AgentNode agent = agentService.authenticate(agentId, agentKey);
        return agentService.probeResult(agent, request);
    }
}
