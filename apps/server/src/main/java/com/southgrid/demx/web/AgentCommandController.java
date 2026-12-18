package com.southgrid.demx.web;

import com.southgrid.demx.model.AgentCommandModels.CommandCreateRequest;
import com.southgrid.demx.service.AgentCommandService;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * W1.6 管理端远程命令 API（独立控制器，不改 ApiController/Stage2Controller）：
 * POST /api/hosts/{hostId}/commands（201）、GET /api/commands、GET /api/commands/{id}、
 * POST /api/commands/{id}/cancel。权限/对象范围/审计在 {@link AgentCommandService} 内完成
 * （command.view / command.execute + PermissionService.require(permission,"HOST",hostId)）。
 */
@RestController
@RequestMapping("/api")
public class AgentCommandController {
    private final AgentCommandService commands;

    public AgentCommandController(AgentCommandService commands) {
        this.commands = commands;
    }

    @PostMapping("/hosts/{hostId}/commands")
    public ResponseEntity<Map<String, Object>> create(@PathVariable long hostId,
                                                      @RequestBody(required = false) CommandCreateRequest request) {
        return ResponseEntity.status(HttpStatus.CREATED).body(commands.create(hostId, request));
    }

    @GetMapping("/commands")
    public Map<String, Object> list(@RequestParam(value = "hostId", required = false) Long hostId,
                                    @RequestParam(value = "status", required = false) String status,
                                    @RequestParam(value = "type", required = false) String type,
                                    @RequestParam(value = "page", required = false) Integer page,
                                    @RequestParam(value = "size", required = false) Integer size) {
        return commands.list(hostId, status, type, page, size);
    }

    @GetMapping("/commands/{id}")
    public Map<String, Object> get(@PathVariable String id) {
        return commands.get(id);
    }

    @PostMapping("/commands/{id}/cancel")
    public Map<String, Object> cancel(@PathVariable String id) {
        return commands.cancel(id);
    }
}
