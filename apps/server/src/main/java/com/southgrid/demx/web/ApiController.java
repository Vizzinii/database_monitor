package com.southgrid.demx.web;

import com.southgrid.demx.common.TimeService;
import com.southgrid.demx.model.Models.CollectConfigRequest;
import com.southgrid.demx.model.Models.DbInstanceRequest;
import com.southgrid.demx.model.Models.HostGroupsRequest;
import com.southgrid.demx.model.Models.HostUpdateRequest;
import com.southgrid.demx.model.Models.NetworkRequest;
import com.southgrid.demx.model.Models.ProbeRequest;
import com.southgrid.demx.service.PlatformService;
import com.southgrid.demx.service.ProbeService;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 阶段一内部管理接口（无页面；阶段二页面复用）。 */
@RestController
@RequestMapping("/api")
public class ApiController {
    private final PlatformService platform;
    private final ProbeService probeService;
    private final JdbcTemplate jdbc;
    private final TimeService times;

    public ApiController(PlatformService platform, ProbeService probeService, JdbcTemplate jdbc, TimeService times) {
        this.platform = platform;
        this.probeService = probeService;
        this.jdbc = jdbc;
        this.times = times;
    }

    @GetMapping("/health")
    public ResponseEntity<Map<String, Object>> health() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("status", "UP");
        m.put("version", "1.0.0");
        m.put("time", times.isoNow());
        try {
            Integer one = jdbc.queryForObject("SELECT 1 FROM DUAL", Integer.class);
            m.put("database", one != null && one == 1 ? "UP" : "DOWN");
            return ResponseEntity.ok(m);
        } catch (RuntimeException e) {
            m.put("status", "DOWN");
            m.put("database", "DOWN");
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(m);
        }
    }

    private static Map<String, Object> envelope(List<Map<String, Object>> items) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("items", items);
        m.put("total", items.size());
        return m;
    }

    // ------------------------------------------------------------------ agents / hosts

    @GetMapping("/agents")
    public Map<String, Object> agents() {
        return envelope(platform.listAgents());
    }

    @GetMapping("/hosts")
    public Map<String, Object> hosts() {
        return envelope(platform.listHosts());
    }

    @GetMapping("/hosts/{id}")
    public Map<String, Object> host(@PathVariable long id) {
        return platform.getHost(id);
    }

    @PutMapping("/hosts/{id}/network")
    public Map<String, Object> updateNetwork(@PathVariable long id, @RequestBody(required = false) NetworkRequest req) {
        return platform.updateHostNetwork(id, req);
    }

    @PutMapping("/hosts/{id}")
    public Map<String, Object> updateHost(@PathVariable long id,
                                          @RequestBody(required = false) HostUpdateRequest req) {
        return platform.updateHost(id, req);
    }

    @DeleteMapping("/hosts/{id}")
    public Map<String, Object> deleteHost(@PathVariable long id) {
        return platform.deleteHost(id);
    }

    @GetMapping("/hosts/{id}/groups")
    public Map<String, Object> hostGroups(@PathVariable long id) {
        return platform.hostGroups(id);
    }

    @PutMapping("/hosts/{id}/groups")
    public Map<String, Object> replaceHostGroups(@PathVariable long id,
                                                 @RequestBody(required = false) HostGroupsRequest req) {
        return platform.replaceHostGroups(id, req);
    }

    // ------------------------------------------------------------------ db instances

    @GetMapping("/db-instances")
    public Map<String, Object> dbInstances(@RequestParam(value = "hostId", required = false) Long hostId) {
        return envelope(platform.listDbInstances(hostId));
    }

    @PostMapping("/db-instances")
    public ResponseEntity<Map<String, Object>> createDbInstance(@RequestBody(required = false) DbInstanceRequest req) {
        return ResponseEntity.status(HttpStatus.CREATED).body(platform.createDbInstance(req));
    }

    @GetMapping("/db-instances/{id}")
    public Map<String, Object> dbInstance(@PathVariable long id) {
        return platform.getDbInstance(id);
    }

    @PutMapping("/db-instances/{id}")
    public Map<String, Object> updateDbInstance(@PathVariable long id,
                                                @RequestBody(required = false) DbInstanceRequest req) {
        return platform.updateDbInstance(id, req);
    }

    @DeleteMapping("/db-instances/{id}")
    public Map<String, Object> deleteDbInstance(@PathVariable long id) {
        return platform.deleteDbInstance(id);
    }

    // ------------------------------------------------------------------ collect config

    @GetMapping("/collect-config")
    public Map<String, Object> collectConfig(@RequestParam(value = "scopeType", required = false) String scopeType,
                                             @RequestParam(value = "scopeId", required = false) Long scopeId) {
        return platform.listCollectConfig(scopeType, scopeId);
    }

    @PutMapping("/collect-config")
    public Map<String, Object> updateCollectConfig(@RequestBody(required = false) CollectConfigRequest req) {
        return platform.updateCollectConfig(req);
    }

    // ------------------------------------------------------------------ samples / health / batches

    @GetMapping("/samples")
    public Map<String, Object> samples(
        @RequestParam(value = "resourceType", required = false) String resourceType,
        @RequestParam(value = "resourceId", required = false) Long resourceId,
        @RequestParam(value = "metric", required = false) String metric,
        @RequestParam(value = "family", required = false) String family,
        @RequestParam(value = "status", required = false) String status,
        @RequestParam(value = "batchId", required = false) String batchId,
        @RequestParam(value = "since", required = false) String since,
        @RequestParam(value = "limit", required = false) Integer limit) {
        return platform.listSamples(resourceType, resourceId, metric, family, status, batchId, since, limit);
    }

    @GetMapping("/collect-health")
    public Map<String, Object> collectHealth(
        @RequestParam(value = "resourceType", required = false) String resourceType,
        @RequestParam(value = "resourceId", required = false) Long resourceId) {
        return platform.listHealth(resourceType, resourceId);
    }

    @GetMapping("/ingest-batches")
    public Map<String, Object> ingestBatches(@RequestParam(value = "limit", required = false) Integer limit) {
        return platform.listBatches(limit);
    }

    // ------------------------------------------------------------------ probes

    @PostMapping("/probes")
    public Map<String, Object> startProbe(@RequestBody(required = false) ProbeRequest req) {
        return probeService.startProbe(req);
    }

    @GetMapping("/probes/{probeId}")
    public Map<String, Object> probe(@PathVariable String probeId) {
        return platform.getProbe(probeId);
    }
}
