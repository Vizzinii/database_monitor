package com.southgrid.demx.web;

import com.southgrid.demx.model.Models.AgentNode;
import com.southgrid.demx.service.AgentService;
import com.southgrid.demx.service.AgentUpgradeService;
import com.southgrid.demx.service.ResourcePackageService;
import java.net.MalformedURLException;
import java.util.Map;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** W4.3 Agent 升级 API：管理端（/api/hosts/{id}/upgrade、/api/upgrades）+ Agent 端（/agent/upgrades/**，Agent 主动出站）。 */
@RestController
public class AgentUpgradeController {
    private final AgentUpgradeService upgrades;
    private final AgentService agents;

    public AgentUpgradeController(AgentUpgradeService upgrades, AgentService agents) {
        this.upgrades = upgrades;
        this.agents = agents;
    }

    @PostMapping("/api/hosts/{hostId}/upgrade")
    public ResponseEntity<Map<String, Object>> create(@PathVariable long hostId,
                                                      @RequestBody(required = false) Map<String, Object> body) {
        return ResponseEntity.status(HttpStatus.CREATED).body(upgrades.create(hostId, body));
    }

    @GetMapping("/api/upgrades")
    public Map<String, Object> list(@RequestParam(value = "hostId", required = false) Long hostId,
                                    @RequestParam(value = "status", required = false) String status,
                                    @RequestParam(value = "page", required = false) Integer page,
                                    @RequestParam(value = "size", required = false) Integer size) {
        return upgrades.list(hostId, status, page, size);
    }

    @GetMapping("/api/upgrades/{id}")
    public Map<String, Object> get(@PathVariable String id) {
        return upgrades.get(id);
    }

    @GetMapping("/agent/upgrades/pending")
    public Map<String, Object> pending(@RequestHeader(value = "X-Agent-Id", required = false) String agentId,
                                       @RequestHeader(value = "X-Agent-Key", required = false) String agentKey) {
        AgentNode agent = agents.authenticate(agentId, agentKey);
        return upgrades.pendingForAgent(agent);
    }

    @PostMapping("/agent/upgrades/{upgradeId}/claim")
    public Map<String, Object> claim(@RequestHeader(value = "X-Agent-Id", required = false) String agentId,
                                     @RequestHeader(value = "X-Agent-Key", required = false) String agentKey,
                                     @PathVariable String upgradeId) {
        AgentNode agent = agents.authenticate(agentId, agentKey);
        return upgrades.claimForAgent(agent, upgradeId);
    }

    @GetMapping("/agent/upgrades/{upgradeId}/download")
    public ResponseEntity<Resource> download(@RequestHeader(value = "X-Agent-Id", required = false) String agentId,
                                             @RequestHeader(value = "X-Agent-Key", required = false) String agentKey,
                                             @PathVariable String upgradeId) throws MalformedURLException {
        AgentNode agent = agents.authenticate(agentId, agentKey);
        Map<String, Object> meta = upgrades.downloadMetaForAgent(agent, upgradeId);
        java.nio.file.Path file = upgrades.packageFileForAgent(agent, upgradeId);
        long len = file.toFile().length();
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_OCTET_STREAM);
        h.set(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + meta.get("filename") + "\"");
        h.setContentLength(len);
        h.set("X-Demx-Sha256", String.valueOf(meta.get("sha256")));
        return new ResponseEntity<>(new FileSystemResource(file), h, HttpStatus.OK);
    }

    @PostMapping("/agent/upgrades/{upgradeId}/result")
    public Map<String, Object> result(@RequestHeader(value = "X-Agent-Id", required = false) String agentId,
                                      @RequestHeader(value = "X-Agent-Key", required = false) String agentKey,
                                      @PathVariable String upgradeId,
                                      @RequestBody(required = false) Map<String, Object> body) {
        AgentNode agent = agents.authenticate(agentId, agentKey);
        return upgrades.resultForAgent(agent, upgradeId, body);
    }
}
