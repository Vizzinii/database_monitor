package com.southgrid.demx.web;

import com.southgrid.demx.model.Models.AgentNode;
import com.southgrid.demx.model.W2Models.AlertConfigRequest;
import com.southgrid.demx.model.W2Models.DeepSnapshotBatch;
import com.southgrid.demx.model.W2Models.EventActionRequest;
import com.southgrid.demx.model.W2Models.NotifyChannelRequest;
import com.southgrid.demx.model.W2Models.ProcessRequest;
import com.southgrid.demx.model.W2Models.SilenceRequest;
import com.southgrid.demx.model.W2Models.TemplateRequest;
import com.southgrid.demx.service.AgentService;
import com.southgrid.demx.service.AlertPlatformService;
import com.southgrid.demx.service.DeepSnapshotService;
import com.southgrid.demx.service.EventStreamService;
import com.southgrid.demx.service.NotificationService;
import com.southgrid.demx.service.OverviewService;
import com.southgrid.demx.service.ProcessService;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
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
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/** W2 管理 API：告警模板/配置/静默/处置、通知渠道与记录、进程、深度快照、总览/云点图/SSE。 */
@RestController
@RequestMapping("/api")
public class W2Controller {
    private final AlertPlatformService alertPlatform;
    private final NotificationService notifications;
    private final ProcessService processes;
    private final DeepSnapshotService deepSnapshots;
    private final OverviewService overview;
    private final EventStreamService eventStream;

    public W2Controller(AlertPlatformService alertPlatform, NotificationService notifications,
                        ProcessService processes, DeepSnapshotService deepSnapshots, OverviewService overview,
                        EventStreamService eventStream) {
        this.alertPlatform = alertPlatform;
        this.notifications = notifications;
        this.processes = processes;
        this.deepSnapshots = deepSnapshots;
        this.overview = overview;
        this.eventStream = eventStream;
    }

    private static Map<String, Object> envelope(List<Map<String, Object>> items) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("items", items);
        m.put("total", items.size());
        return m;
    }

    // ------------------------------------------------------------------ templates

    @GetMapping("/alert-templates")
    public Map<String, Object> listTemplates() {
        return envelope(alertPlatform.listTemplates());
    }

    @PostMapping("/alert-templates")
    public ResponseEntity<Map<String, Object>> createTemplate(@RequestBody(required = false) TemplateRequest req) {
        return ResponseEntity.status(HttpStatus.CREATED).body(alertPlatform.createTemplate(req));
    }

    @GetMapping("/alert-templates/{id}")
    public Map<String, Object> getTemplate(@PathVariable long id) {
        return alertPlatform.getTemplate(id);
    }

    @PutMapping("/alert-templates/{id}")
    public Map<String, Object> updateTemplate(@PathVariable long id,
                                              @RequestBody(required = false) TemplateRequest req) {
        return alertPlatform.updateTemplate(id, req);
    }

    @PostMapping("/alert-templates/{id}/copy")
    public ResponseEntity<Map<String, Object>> copyTemplate(@PathVariable long id) {
        return ResponseEntity.status(HttpStatus.CREATED).body(alertPlatform.copyTemplate(id));
    }

    @DeleteMapping("/alert-templates/{id}")
    public Map<String, Object> deleteTemplate(@PathVariable long id) {
        return alertPlatform.deleteTemplate(id);
    }

    // ------------------------------------------------------------------ configs

    @GetMapping("/alert-configs")
    public Map<String, Object> listConfigs() {
        return envelope(alertPlatform.listConfigs());
    }

    @PostMapping("/alert-configs")
    public ResponseEntity<Map<String, Object>> createConfig(@RequestBody(required = false) AlertConfigRequest req) {
        return ResponseEntity.status(HttpStatus.CREATED).body(alertPlatform.createConfig(req));
    }

    @GetMapping("/alert-configs/{id}")
    public Map<String, Object> getConfig(@PathVariable long id) {
        return alertPlatform.getConfig(id);
    }

    @PutMapping("/alert-configs/{id}")
    public Map<String, Object> updateConfig(@PathVariable long id,
                                            @RequestBody(required = false) AlertConfigRequest req) {
        return alertPlatform.updateConfig(id, req);
    }

    @DeleteMapping("/alert-configs/{id}")
    public Map<String, Object> deleteConfig(@PathVariable long id) {
        return alertPlatform.deleteConfig(id);
    }

    // ------------------------------------------------------------------ silences

    @GetMapping("/alert-silences")
    public Map<String, Object> listSilences() {
        return envelope(alertPlatform.listSilences());
    }

    @PostMapping("/alert-silences")
    public ResponseEntity<Map<String, Object>> createSilence(@RequestBody(required = false) SilenceRequest req) {
        return ResponseEntity.status(HttpStatus.CREATED).body(alertPlatform.createSilence(req));
    }

    @PostMapping("/alert-silences/{id}/cancel")
    public Map<String, Object> cancelSilence(@PathVariable long id) {
        return alertPlatform.cancelSilence(id);
    }

    // ------------------------------------------------------------------ event dispositions

    @GetMapping("/alert-events/{id}/actions")
    public Map<String, Object> eventActions(@PathVariable long id) {
        return envelope(alertPlatform.eventActions(id));
    }

    @PostMapping("/alert-events/{id}/acknowledge")
    public Map<String, Object> acknowledge(@PathVariable long id,
                                           @RequestBody(required = false) EventActionRequest req) {
        return alertPlatform.acknowledge(id, req);
    }

    @PostMapping("/alert-events/{id}/ignore")
    public Map<String, Object> ignore(@PathVariable long id,
                                      @RequestBody(required = false) EventActionRequest req) {
        return alertPlatform.ignore(id, req);
    }

    @PostMapping("/alert-events/{id}/close")
    public Map<String, Object> close(@PathVariable long id,
                                     @RequestBody(required = false) EventActionRequest req) {
        return alertPlatform.close(id, req);
    }

    // ------------------------------------------------------------------ notifications

    @GetMapping("/notify-channels")
    public Map<String, Object> listChannels() {
        return envelope(notifications.listChannels());
    }

    @PostMapping("/notify-channels")
    public ResponseEntity<Map<String, Object>> createChannel(
        @RequestBody(required = false) NotifyChannelRequest req) {
        return ResponseEntity.status(HttpStatus.CREATED).body(notifications.createChannel(req));
    }

    @GetMapping("/notify-channels/{id}")
    public Map<String, Object> getChannel(@PathVariable long id) {
        return notifications.getChannel(id);
    }

    @PutMapping("/notify-channels/{id}")
    public Map<String, Object> updateChannel(@PathVariable long id,
                                             @RequestBody(required = false) NotifyChannelRequest req) {
        return notifications.updateChannel(id, req);
    }

    @DeleteMapping("/notify-channels/{id}")
    public Map<String, Object> deleteChannel(@PathVariable long id) {
        return notifications.deleteChannel(id);
    }

    @PostMapping("/notify-channels/{id}/test")
    public Map<String, Object> testChannel(@PathVariable long id) {
        return notifications.testChannel(id);
    }

    @GetMapping("/notify-records")
    public Map<String, Object> listRecords(@RequestParam(value = "status", required = false) String status,
                                           @RequestParam(value = "channelId", required = false) Long channelId,
                                           @RequestParam(value = "eventId", required = false) Long eventId,
                                           @RequestParam(value = "limit", required = false) Integer limit) {
        return envelope(notifications.listRecords(status, channelId, eventId, limit));
    }

    @PostMapping("/notify-records/{id}/retry")
    public Map<String, Object> retryRecord(@PathVariable long id) {
        return notifications.retryRecord(id);
    }

    // ------------------------------------------------------------------ processes

    @GetMapping("/processes")
    public Map<String, Object> listProcesses(@RequestParam(value = "hostId", required = false) Long hostId) {
        return envelope(processes.list(hostId));
    }

    @PostMapping("/processes")
    public ResponseEntity<Map<String, Object>> createProcess(@RequestBody(required = false) ProcessRequest req) {
        return ResponseEntity.status(HttpStatus.CREATED).body(processes.create(req));
    }

    @GetMapping("/processes/{id}")
    public Map<String, Object> getProcess(@PathVariable long id) {
        return processes.get(id);
    }

    @PutMapping("/processes/{id}")
    public Map<String, Object> updateProcess(@PathVariable long id,
                                             @RequestBody(required = false) ProcessRequest req) {
        return processes.update(id, req);
    }

    @DeleteMapping("/processes/{id}")
    public Map<String, Object> deleteProcess(@PathVariable long id) {
        return processes.delete(id);
    }

    // ------------------------------------------------------------------ deep snapshots

    @GetMapping("/db-instances/{id}/deep-snapshots")
    public Map<String, Object> deepSummary(@PathVariable long id) {
        return envelope(deepSnapshots.summarize(id));
    }

    @GetMapping("/db-instances/{id}/deep-snapshots/{kind}")
    public Map<String, Object> deepLatest(@PathVariable long id, @PathVariable String kind) {
        return deepSnapshots.latest(id, kind);
    }

    @GetMapping("/db-instances/{id}/deep-history")
    public Map<String, Object> deepHistory(@PathVariable long id,
                                           @RequestParam(value = "kind", required = false) String kind,
                                           @RequestParam(value = "limit", required = false) Integer limit) {
        return envelope(deepSnapshots.history(id, kind, limit == null ? 20 : limit));
    }

    @GetMapping("/db-instances/{id}/sql-stats")
    public Map<String, Object> sqlStats(@PathVariable long id) {
        return deepSnapshots.latest(id, "SQL_STAT");
    }

    @GetMapping("/db-instances/{id}/sql-details")
    public Map<String, Object> sqlDetails(@PathVariable long id) {
        return deepSnapshots.latest(id, "SQL_DETAIL");
    }

    @GetMapping("/db-instances/{id}/ini")
    public Map<String, Object> ini(@PathVariable long id) {
        return deepSnapshots.latest(id, "INI");
    }

    @GetMapping("/db-instances/{id}/logs")
    public Map<String, Object> logs(@PathVariable long id) {
        return deepSnapshots.latest(id, "INSTANCE_LOG");
    }

    @GetMapping("/db-instances/{id}/backups")
    public Map<String, Object> backups(@PathVariable long id) {
        return deepSnapshots.latest(id, "BACKUP");
    }

    @GetMapping("/db-instances/{id}/jobs")
    public Map<String, Object> jobs(@PathVariable long id) {
        return deepSnapshots.latest(id, "JOB");
    }

    // ------------------------------------------------------------------ overview / resource map / SSE

    @GetMapping("/dashboard/overview")
    public Map<String, Object> dashboardOverview() {
        return overview.overview();
    }

    @GetMapping("/dashboard/top-alerts")
    public Map<String, Object> topAlerts(@RequestParam(value = "limit", required = false) Integer limit) {
        return envelope(overview.topAlerts(limit == null ? 10 : limit));
    }

    @GetMapping("/dashboard/resource-map")
    public Map<String, Object> resourceMap() {
        return overview.resourceMap();
    }

    @GetMapping(value = "/events/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter eventStream() {
        return eventStream.subscribe();
    }
}
