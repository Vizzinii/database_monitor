package com.southgrid.demx.web;

import com.southgrid.demx.model.MetricCatalog;
import com.southgrid.demx.model.Models.AlertRuleRequest;
import com.southgrid.demx.model.Models.DirectTestRequest;
import com.southgrid.demx.model.Models.SystemConfigUpdateRequest;
import com.southgrid.demx.service.AlertEngine;
import com.southgrid.demx.service.DashboardService;
import com.southgrid.demx.service.DirectDbTester;
import com.southgrid.demx.service.SystemConfigService;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 阶段二管理 API：首页/详情视图、告警规则与事件、系统配置、直连测试、指标目录。 */
@RestController
@RequestMapping("/api")
public class Stage2Controller {
    private final DashboardService dashboard;
    private final AlertEngine alerts;
    private final SystemConfigService systemConfig;
    private final DirectDbTester directTester;

    public Stage2Controller(DashboardService dashboard, AlertEngine alerts, SystemConfigService systemConfig,
                            DirectDbTester directTester) {
        this.dashboard = dashboard;
        this.alerts = alerts;
        this.systemConfig = systemConfig;
        this.directTester = directTester;
    }

    private static Map<String, Object> envelope(List<Map<String, Object>> items) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("items", items);
        m.put("total", items.size());
        return m;
    }

    // ------------------------------------------------------------------ views

    @GetMapping("/dashboard")
    public Map<String, Object> dashboard() {
        return dashboard.dashboard();
    }

    @GetMapping("/hosts/{id}/overview")
    public Map<String, Object> hostOverview(@PathVariable long id) {
        return dashboard.hostOverview(id);
    }

    @GetMapping("/db-instances/{id}/overview")
    public Map<String, Object> dbOverview(@PathVariable long id) {
        return dashboard.dbOverview(id);
    }

    @GetMapping("/metric-catalog")
    public Map<String, Object> metricCatalog() {
        return envelope(MetricCatalog.describeAll());
    }

    // ------------------------------------------------------------------ alert rules / events

    @GetMapping("/alert-rules")
    public Map<String, Object> alertRules() {
        return envelope(alerts.listRules());
    }

    @PostMapping("/alert-rules")
    public ResponseEntity<Map<String, Object>> createAlertRule(@RequestBody(required = false) AlertRuleRequest req) {
        return ResponseEntity.status(HttpStatus.CREATED).body(alerts.createRule(req));
    }

    @GetMapping("/alert-rules/{id}")
    public Map<String, Object> alertRule(@PathVariable long id) {
        return alerts.getRule(id);
    }

    @PutMapping("/alert-rules/{id}")
    public Map<String, Object> updateAlertRule(@PathVariable long id,
                                              @RequestBody(required = false) AlertRuleRequest req) {
        return alerts.updateRule(id, req);
    }

    @DeleteMapping("/alert-rules/{id}")
    public Map<String, Object> deleteAlertRule(@PathVariable long id) {
        return alerts.deleteRule(id);
    }

    @GetMapping("/alert-events")
    public Map<String, Object> alertEvents(
        @RequestParam(value = "status", required = false) String status,
        @RequestParam(value = "ruleId", required = false) Long ruleId,
        @RequestParam(value = "resourceType", required = false) String resourceType,
        @RequestParam(value = "resourceId", required = false) Long resourceId,
        @RequestParam(value = "limit", required = false) Integer limit) {
        return envelope(alerts.listEvents(status, ruleId, resourceType, resourceId, limit));
    }

    @GetMapping("/alert-events/{id}")
    public Map<String, Object> alertEvent(@PathVariable long id) {
        return alerts.getEvent(id);
    }

    // ------------------------------------------------------------------ system config

    @GetMapping("/system-config")
    public Map<String, Object> systemConfig() {
        return envelope(systemConfig.list());
    }

    @PutMapping("/system-config/{key}")
    public Map<String, Object> updateSystemConfig(@PathVariable String key,
                                                 @RequestBody(required = false) SystemConfigUpdateRequest req) {
        return systemConfig.update(key, req);
    }

    // ------------------------------------------------------------------ direct connection test

    @PostMapping("/db-instances/test-connection")
    public Map<String, Object> testConnection(@RequestBody(required = false) DirectTestRequest req) {
        return directTester.test(req);
    }
}
