package com.southgrid.demx.web;

import com.southgrid.demx.common.ApiException;
import com.southgrid.demx.common.TimeService;
import com.southgrid.demx.common.WebRequestContext;
import com.southgrid.demx.config.DemxProperties;
import com.southgrid.demx.model.Models.AgentNode;
import com.southgrid.demx.model.W3Models.BatchRunRequest;
import com.southgrid.demx.model.W3Models.BatchTaskRequest;
import com.southgrid.demx.model.W3Models.CustomMonitorRequest;
import com.southgrid.demx.model.W3Models.CustomResultBatch;
import com.southgrid.demx.model.W3Models.HostSshRequest;
import com.southgrid.demx.model.W3Models.InspectPlanRequest;
import com.southgrid.demx.model.W3Models.InspectTemplateRequest;
import com.southgrid.demx.model.W3Models.PreferenceRequest;
import com.southgrid.demx.model.W3Models.ProfileUpdateRequest;
import com.southgrid.demx.service.AgentService;
import com.southgrid.demx.service.ApiTokenService;
import com.southgrid.demx.service.AuditService;
import com.southgrid.demx.service.BatchService;
import com.southgrid.demx.service.CustomMonitorService;
import com.southgrid.demx.service.ExportService;
import com.southgrid.demx.service.InspectionService;
import com.southgrid.demx.service.PermissionCatalog;
import com.southgrid.demx.service.PermissionService;
import com.southgrid.demx.service.ResourcePackageService;
import com.southgrid.demx.service.SshExecutor;
import com.southgrid.demx.service.SystemStatusService;
import com.southgrid.demx.store.OpsStore;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

/**
 * W3 日常运维/系统管理管理 API：巡检、自定义监控、批量执行、资源包、SSH 凭据、CSV/配置导入导出、
 * 系统状态、个人偏好。所有写操作走服务层权限/对象范围校验与审计；/agent/custom-results 为 Agent 出站回传。
 */
@RestController
@RequestMapping("/api")
public class W3Controller {
    private final InspectionService inspections;
    private final CustomMonitorService customMonitors;
    private final BatchService batches;
    private final ResourcePackageService packages;
    private final SshExecutor ssh;
    private final ExportService exports;
    private final SystemStatusService systemStatus;
    private final OpsStore ops;
    private final PermissionService permissions;
    private final AuditService audit;
    private final AgentService agentService;
    private final ApiTokenService apiTokens;
    private final TimeService times;
    private final ObjectMapper json;

    public W3Controller(InspectionService inspections, CustomMonitorService customMonitors, BatchService batches,
                        ResourcePackageService packages, SshExecutor ssh, ExportService exports,
                        SystemStatusService systemStatus, OpsStore ops, PermissionService permissions,
                        AuditService audit, AgentService agentService, ApiTokenService apiTokens, TimeService times,
                        ObjectMapper json) {
        this.inspections = inspections;
        this.customMonitors = customMonitors;
        this.batches = batches;
        this.packages = packages;
        this.ssh = ssh;
        this.exports = exports;
        this.systemStatus = systemStatus;
        this.ops = ops;
        this.permissions = permissions;
        this.audit = audit;
        this.agentService = agentService;
        this.apiTokens = apiTokens;
        this.times = times;
        this.json = json;
    }

    // ------------------------------------------------------------------ inspections

    @GetMapping("/inspect-templates")
    public Map<String, Object> listInspectTemplates() {
        return inspections.listTemplates();
    }

    @PostMapping("/inspect-templates")
    public ResponseEntity<Map<String, Object>> createInspectTemplate(
        @RequestBody(required = false) InspectTemplateRequest req) {
        return ResponseEntity.status(HttpStatus.CREATED).body(inspections.createTemplate(req));
    }

    @GetMapping("/inspect-templates/{id}")
    public Map<String, Object> getInspectTemplate(@PathVariable long id) {
        return inspections.getTemplate(id);
    }

    @PutMapping("/inspect-templates/{id}")
    public Map<String, Object> updateInspectTemplate(@PathVariable long id,
                                                     @RequestBody(required = false) InspectTemplateRequest req) {
        return inspections.updateTemplate(id, req);
    }

    @PostMapping("/inspect-templates/{id}/copy")
    public ResponseEntity<Map<String, Object>> copyInspectTemplate(@PathVariable long id) {
        return ResponseEntity.status(HttpStatus.CREATED).body(inspections.copyTemplate(id));
    }

    @DeleteMapping("/inspect-templates/{id}")
    public Map<String, Object> deleteInspectTemplate(@PathVariable long id) {
        return inspections.deleteTemplate(id);
    }

    @GetMapping("/inspect-plans")
    public Map<String, Object> listInspectPlans() {
        return inspections.listPlans();
    }

    @PostMapping("/inspect-plans")
    public ResponseEntity<Map<String, Object>> createInspectPlan(@RequestBody(required = false) InspectPlanRequest req) {
        return ResponseEntity.status(HttpStatus.CREATED).body(inspections.createPlan(req));
    }

    @GetMapping("/inspect-plans/{id}")
    public Map<String, Object> getInspectPlan(@PathVariable long id) {
        return inspections.getPlan(id);
    }

    @PutMapping("/inspect-plans/{id}")
    public Map<String, Object> updateInspectPlan(@PathVariable long id,
                                                  @RequestBody(required = false) InspectPlanRequest req) {
        return inspections.updatePlan(id, req);
    }

    @DeleteMapping("/inspect-plans/{id}")
    public Map<String, Object> deleteInspectPlan(@PathVariable long id) {
        return inspections.deletePlan(id);
    }

    @PostMapping("/inspect-plans/{id}/run")
    public Map<String, Object> runInspectPlan(@PathVariable long id) {
        return inspections.runPlanNow(id);
    }

    @GetMapping("/inspect-runs")
    public Map<String, Object> listInspectRuns(@RequestParam(value = "planId", required = false) Long planId,
                                               @RequestParam(value = "status", required = false) String status,
                                               @RequestParam(value = "limit", required = false) Integer limit) {
        return inspections.listRuns(planId, status, limit);
    }

    @GetMapping("/inspect-runs/{id}")
    public Map<String, Object> getInspectRun(@PathVariable long id) {
        return inspections.getRun(id);
    }

    private static final MediaType TEXT_HTML_UTF8 = new MediaType("text", "html", StandardCharsets.UTF_8);
    private static final String REPORT_CSP = "default-src 'none'; style-src 'unsafe-inline'; base-uri 'none'; form-action 'none'; frame-ancestors 'none'";

    @GetMapping("/inspect-runs/{id}/report")
    public ResponseEntity<byte[]> viewInspectReport(@PathVariable long id) {
        InspectionService.ReportContent c = inspections.readReport(id);
        // W3 审计整改 P2：显式 UTF-8 charset + nosniff + 严格 CSP（报告正文已 HTML 转义）。
        return ResponseEntity.ok().contentType(TEXT_HTML_UTF8)
            .header("X-Content-Type-Options", "nosniff").header("Content-Security-Policy", REPORT_CSP)
            .body(c.bytes());
    }

    @GetMapping("/inspect-runs/{id}/report/download")
    public ResponseEntity<byte[]> downloadInspectReport(@PathVariable long id) {
        InspectionService.ReportContent c = inspections.readReport(id);
        return ResponseEntity.ok().header(HttpHeaders.CONTENT_DISPOSITION,
            "attachment; filename=\"" + safeHeader(c.filename()) + "\"").contentType(TEXT_HTML_UTF8)
            .header("X-Content-Type-Options", "nosniff").header("Content-Security-Policy", REPORT_CSP)
            .body(c.bytes());
    }

    // ------------------------------------------------------------------ custom monitors

    @GetMapping("/custom-monitors")
    public Map<String, Object> listCustomMonitors() {
        return customMonitors.list();
    }

    @PostMapping("/custom-monitors")
    public ResponseEntity<Map<String, Object>> createCustomMonitor(
        @RequestBody(required = false) CustomMonitorRequest req) {
        return ResponseEntity.status(HttpStatus.CREATED).body(customMonitors.create(req));
    }

    @GetMapping("/custom-monitors/{id}")
    public Map<String, Object> getCustomMonitor(@PathVariable long id) {
        return customMonitors.get(id);
    }

    @PutMapping("/custom-monitors/{id}")
    public Map<String, Object> updateCustomMonitor(@PathVariable long id,
                                                   @RequestBody(required = false) CustomMonitorRequest req) {
        return customMonitors.update(id, req);
    }

    @DeleteMapping("/custom-monitors/{id}")
    public Map<String, Object> deleteCustomMonitor(@PathVariable long id) {
        return customMonitors.delete(id);
    }

    @GetMapping("/custom-monitors/{id}/runs")
    public Map<String, Object> customMonitorRuns(@PathVariable long id,
                                                 @RequestParam(value = "limit", required = false) Integer limit) {
        return customMonitors.listRuns(id, limit);
    }

    @GetMapping("/custom-monitor-runs")
    public Map<String, Object> allCustomMonitorRuns(@RequestParam(value = "monitorId", required = false) Long monitorId,
                                                    @RequestParam(value = "limit", required = false) Integer limit) {
        return customMonitors.listRuns(monitorId, limit);
    }

    // ------------------------------------------------------------------ batches

    @GetMapping("/batch-tasks")
    public Map<String, Object> listBatchTasks() {
        return batches.listTasks();
    }

    @PostMapping("/batch-tasks")
    public ResponseEntity<Map<String, Object>> createBatchTask(@RequestBody(required = false) BatchTaskRequest req) {
        return ResponseEntity.status(HttpStatus.CREATED).body(batches.createTask(req));
    }

    @GetMapping("/batch-tasks/{id}")
    public Map<String, Object> getBatchTask(@PathVariable long id) {
        return batches.getTask(id);
    }

    @PutMapping("/batch-tasks/{id}")
    public Map<String, Object> updateBatchTask(@PathVariable long id,
                                               @RequestBody(required = false) BatchTaskRequest req) {
        return batches.updateTask(id, req);
    }

    @DeleteMapping("/batch-tasks/{id}")
    public Map<String, Object> deleteBatchTask(@PathVariable long id) {
        return batches.deleteTask(id);
    }

    @PostMapping("/batch-tasks/{id}/run")
    public Map<String, Object> runBatchTask(@PathVariable long id, @RequestBody(required = false) BatchRunRequest req) {
        return batches.startRun(id, req);
    }

    @GetMapping("/batch-runs")
    public Map<String, Object> listBatchRuns(@RequestParam(value = "taskId", required = false) Long taskId,
                                             @RequestParam(value = "limit", required = false) Integer limit) {
        return batches.listRuns(taskId, limit);
    }

    @GetMapping("/batch-runs/{id}")
    public Map<String, Object> getBatchRun(@PathVariable long id) {
        return batches.getRun(id);
    }

    @PostMapping("/batch-runs/{id}/cancel")
    public Map<String, Object> cancelBatchRun(@PathVariable long id) {
        return batches.cancelRun(id);
    }

    // ------------------------------------------------------------------ resource packages

    @GetMapping("/resource-packages")
    public Map<String, Object> listPackages() {
        permissions.require(PermissionCatalog.PACKAGE_VIEW);
        List<Map<String, Object>> items = packages.list();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("items", items);
        m.put("total", items.size());
        return m;
    }

    @PostMapping(value = "/resource-packages", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<Map<String, Object>> uploadPackage(
        @RequestParam("file") MultipartFile file, @RequestParam("name") String name,
        @RequestParam("version") String version,
        @RequestParam(value = "platform", required = false) String platform,
        @RequestParam(value = "arch", required = false) String arch,
        @RequestParam(value = "description", required = false) String description) {
        return ResponseEntity.status(HttpStatus.CREATED)
            .body(packages.upload(file, name, version, platform, arch, description));
    }

    @GetMapping("/resource-packages/{id}/download")
    public ResponseEntity<org.springframework.core.io.Resource> downloadPackage(@PathVariable long id) {
        // W3 审计整改 P0-4：以 FileSystemResource 流式写出，不再整文件读入 JVM 堆。
        ResourcePackageService.PackageFile c = packages.read(id);
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_OCTET_STREAM)
            .contentLength(c.size())
            .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + safeHeader(c.filename()) + "\"")
            .body(new org.springframework.core.io.FileSystemResource(c.path()));
    }

    @DeleteMapping("/resource-packages/{id}")
    public Map<String, Object> deletePackage(@PathVariable long id) {
        return packages.delete(id);
    }

    // ------------------------------------------------------------------ host ssh credentials

    @PutMapping("/hosts/{id}/ssh-credential")
    public Map<String, Object> saveSshCredential(@PathVariable long id,
                                                 @RequestBody(required = false) HostSshRequest req) {
        permissions.require(PermissionCatalog.BATCH_MANAGE, "HOST", id);
        if (req == null) {
            throw ApiException.badRequest("请求体不能为空");
        }
        Map<String, Object> out = ssh.saveCredential(id, req.port(), req.username(), req.password());
        audit.success("host.ssh.credential.save", "HOST", id, Map.of("port", out.get("port"), "username", out.get("username")));
        return out;
    }

    @GetMapping("/hosts/{id}/ssh-credential")
    public Map<String, Object> getSshCredential(@PathVariable long id) {
        permissions.require(PermissionCatalog.BATCH_VIEW, "HOST", id);
        return ssh.credentialView(id);
    }

    @DeleteMapping("/hosts/{id}/ssh-credential")
    public Map<String, Object> deleteSshCredential(@PathVariable long id) {
        permissions.require(PermissionCatalog.BATCH_MANAGE, "HOST", id);
        ssh.deleteCredential(id);
        audit.success("host.ssh.credential.delete", "HOST", id, null);
        return Map.of("deleted", true, "hostId", id);
    }

    // ------------------------------------------------------------------ exports / imports

    @GetMapping("/export/{kind}.csv")
    public ResponseEntity<byte[]> exportCsv(@PathVariable String kind,
                                            @RequestParam(value = "from", required = false) String from,
                                            @RequestParam(value = "to", required = false) String to,
                                            @RequestParam(value = "userId", required = false) Long userId,
                                            @RequestParam(value = "action", required = false) String action,
                                            @RequestParam(value = "result", required = false) String result,
                                            @RequestParam(value = "resourceType", required = false) String resourceType,
                                            @RequestParam(value = "resourceId", required = false) String resourceId) {
        ExportService.CsvFile f;
        if ("audit-logs".equals(kind)) {
            f = exports.auditLogsCsv(from, to, userId, action, result, resourceType, resourceId);
        } else {
            f = exports.exportCsv(kind);
        }
        return ResponseEntity.ok().contentType(new MediaType("text", "csv", StandardCharsets.UTF_8))
            .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + safeHeader(f.filename()) + "\"")
            .body(f.bytes());
    }

    @GetMapping("/config/export")
    public JsonNode exportConfig() {
        return exports.exportConfig();
    }

    @PostMapping("/config/import")
    public Map<String, Object> importConfig(@RequestParam(value = "dryRun", required = false, defaultValue = "true") boolean dryRun,
                                            @RequestBody(required = false) JsonNode bundle) {
        return exports.importConfig(bundle, dryRun);
    }

    // ------------------------------------------------------------------ system status / preferences

    @GetMapping("/system/status")
    public Map<String, Object> systemStatus() {
        return systemStatus.status();
    }

    @GetMapping("/me/preferences")
    public Map<String, Object> getPreferences() {
        PermissionService.CurrentUser u = permissions.current();
        if (u == null) {
            throw ApiException.unauthorized("未登录");
        }
        Map<String, Object> pref = ops.findPreference(u.id());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("theme", pref == null || pref.get("theme") == null ? "light" : pref.get("theme"));
        out.put("pageRefreshSec", pref == null ? null : pref.get("pageRefreshSec"));
        if (pref != null && pref.get("updatedAt") instanceof LocalDateTime ldt) {
            out.put("updatedAt", times.iso(ldt));
        }
        return out;
    }

    @PutMapping("/me/preferences")
    public Map<String, Object> putPreferences(@RequestBody(required = false) PreferenceRequest req) {
        PermissionService.CurrentUser u = permissions.current();
        if (u == null) {
            throw ApiException.unauthorized("未登录");
        }
        if (req == null) {
            throw ApiException.badRequest("请求体不能为空");
        }
        String theme = req.theme() == null ? null : req.theme().trim().toLowerCase();
        if (theme != null && !theme.equals("light") && !theme.equals("dark")) {
            throw ApiException.badRequest("theme 只能是 light 或 dark");
        }
        Integer refresh = req.pageRefreshSec();
        if (refresh != null && (refresh < 5 || refresh > 3600)) {
            throw ApiException.badRequest("pageRefreshSec 范围 5-3600");
        }
        Map<String, Object> cur = getPreferences();
        String finalTheme = theme != null ? theme : String.valueOf(cur.get("theme"));
        Integer finalRefresh = refresh != null ? refresh : (Integer) cur.get("pageRefreshSec");
        ops.savePreference(u.id(), finalTheme, finalRefresh, times.now().withNano(0));
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("theme", finalTheme);
        if (finalRefresh != null) {
            d.put("pageRefreshSec", finalRefresh);
        }
        audit.success("user.preference.update", "USER", u.id(), d);
        return getPreferences();
    }

    @PutMapping("/me/profile")
    public Map<String, Object> putProfile(@RequestBody(required = false) ProfileUpdateRequest req) {
        PermissionService.CurrentUser u = permissions.current();
        if (u == null) {
            throw ApiException.unauthorized("未登录");
        }
        if (req == null || req.displayName() == null || req.displayName().isBlank()
            || req.displayName().trim().length() > 128) {
            throw ApiException.badRequest("displayName 必填且 <= 128 字符");
        }
        String name = req.displayName().trim();
        ops.updateDisplayName(u.id(), name, times.now().withNano(0));
        audit.success("user.profile.update", "USER", u.id(), Map.of("displayName", name));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", u.id());
        out.put("username", u.username());
        out.put("displayName", name);
        return out;
    }

    // ------------------------------------------------------------------ API_TOKEN 管理（W3 整改 P0-2）

    /** 当前用户的 DEM API v2 token 列表（不返回明文/哈希）。 */
    @GetMapping("/api-tokens")
    public Map<String, Object> listMyApiTokens() {
        List<Map<String, Object>> items = apiTokens.listMyTokens();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("items", items);
        out.put("total", items.size());
        return out;
    }

    /** 管理员查看全部 token（不含明文/哈希）。 */
    @GetMapping("/api-tokens/all")
    public Map<String, Object> listAllApiTokens() {
        permissions.requireSuperAdmin(PermissionCatalog.SYSTEM_CONFIG);
        List<Map<String, Object>> items = apiTokens.listTokens();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("items", items);
        out.put("total", items.size());
        return out;
    }

    /** 吊销 token（本人或超级管理员）。 */
    @DeleteMapping("/api-tokens/{id}")
    public Map<String, Object> revokeApiToken(@PathVariable long id) {
        return apiTokens.revokeToken(id);
    }

    private static String safeHeader(String s) {
        if (s == null) {
            return "download";
        }
        return s.replaceAll("[^A-Za-z0-9._-]", "_");
    }
}