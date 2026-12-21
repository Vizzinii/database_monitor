package com.southgrid.demx.service;

import com.southgrid.demx.common.TimeService;
import com.southgrid.demx.model.Models.AlertEvent;
import com.southgrid.demx.store.AlertStore;
import com.southgrid.demx.store.InspectStore;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;

/**
 * W2.5 首页总览/告警 TOP/资源云点图统一查询服务。
 * 所有数字由与列表相同的服务（platform.listHosts / listDbInstances / processService.list / AlertEngine）
 * 在同一权限范围内计算，因此首页数字与列表同口径，且受限用户看不到未授权资源。
 */
@Service
public class OverviewService {
    private final PlatformService platform;
    private final ProcessService processes;
    private final AlertEngine alerts;
    private final AlertStore alertStore;
    private final PermissionService permissions;
    private final TimeService times;
    private InspectStore inspectStore;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setInspectStore(InspectStore inspectStore) {
        this.inspectStore = inspectStore;
    }

    public OverviewService(PlatformService platform, ProcessService processes, AlertEngine alerts,
                           AlertStore alertStore, PermissionService permissions, TimeService times) {
        this.platform = platform;
        this.processes = processes;
        this.alerts = alerts;
        this.alertStore = alertStore;
        this.permissions = permissions;
        this.times = times;
    }

    public Map<String, Object> overview() {
        boolean canHost = permissions == null || permissions.has("host.view");
        boolean canDb = permissions == null || permissions.has("db.view");
        boolean canAlert = alerts.canViewAlerts();
        List<Map<String, Object>> hosts = canHost ? platform.listHosts() : List.of();
        List<Map<String, Object>> dbs = canDb ? platform.listDbInstances(null) : List.of();
        List<Map<String, Object>> procs = canHost ? processes.list(null) : List.of();

        int hNormal = 0, hWarning = 0, hUnknown = 0, hOffline = 0;
        for (Map<String, Object> h : hosts) {
            String st = String.valueOf(h.get("status"));
            int active = ((Number) h.getOrDefault("activeAlerts", 0)).intValue();
            if ("ONLINE".equals(st)) {
                if (active > 0) hWarning++; else hNormal++;
            } else if ("OFFLINE".equals(st)) {
                hOffline++;
            } else {
                hUnknown++;
            }
        }
        int dNormal = 0, dWarning = 0, dStopped = 0, dDisabled = 0, dUnknown = 0;
        for (Map<String, Object> d : dbs) {
            String st = String.valueOf(d.get("status"));
            int active = ((Number) d.getOrDefault("activeAlerts", 0)).intValue();
            if (Boolean.FALSE.equals(d.get("enabled"))) {
                dDisabled++;
            } else if ("ONLINE".equals(st)) {
                if (active > 0) dWarning++; else dNormal++;
            } else if ("ERROR".equals(st)) {
                dStopped++;
            } else {
                dUnknown++;
            }
        }
        int pRunning = 0, pStopped = 0, pUnknown = 0;
        for (Map<String, Object> p : procs) {
            switch (String.valueOf(p.get("status"))) {
                case "RUNNING" -> pRunning++;
                case "NOT_RUNNING" -> pStopped++;
                default -> pUnknown++;
            }
        }

        Map<String, Object> hostCard = new LinkedHashMap<>();
        hostCard.put("total", hosts.size());
        hostCard.put("normal", hNormal);
        hostCard.put("warning", hWarning);
        hostCard.put("offline", hOffline);
        hostCard.put("unknown", hUnknown);
        Map<String, Object> dbCard = new LinkedHashMap<>();
        dbCard.put("total", dbs.size());
        dbCard.put("normal", dNormal);
        dbCard.put("warning", dWarning);
        dbCard.put("stopped", dStopped);
        dbCard.put("disabled", dDisabled);
        dbCard.put("unknown", dUnknown);
        Map<String, Object> processCard = new LinkedHashMap<>();
        processCard.put("total", procs.size());
        processCard.put("running", pRunning);
        processCard.put("stopped", pStopped);
        processCard.put("unknown", pUnknown);

        Map<String, Object> alertSummary = alerts.activeSummary();

        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("generatedAt", times.isoNow());
        resp.put("hosts", hostCard);
        resp.put("databases", dbCard);
        resp.put("processes", processCard);
        resp.put("alerts", alertSummary);
        resp.put("activeAlertTotal", alertSummary.get("activeTotal"));
        resp.put("canViewHosts", canHost);
        resp.put("canViewDatabases", canDb);
        resp.put("canViewAlerts", canAlert);
        resp.put("processesSupported", true);
        if (inspectStore != null && (permissions == null || permissions.has("inspect.view"))) {
            LocalDateTime since = times.now().minusDays(7);
            java.util.Set<Long> visible = permissions == null ? null : permissions.visibleDbIds();
            Map<String, Object> ins = new LinkedHashMap<>();
            ins.put("windowDays", 7);
            ins.put("total", inspectStore.countRunsSince(since, visible));
            ins.put("abnormal", inspectStore.countBadRunsSince(since, visible));
            resp.put("inspection7d", ins);
        }
        return resp;
    }

    /** 按资源聚合的未恢复告警 TOP（同一资源多条只计一次，附最高级别）。 */
    public List<Map<String, Object>> topAlerts(int limit) {
        if (!alerts.canViewAlerts()) {
            return List.of();
        }
        int n = Math.max(1, Math.min(limit, 50));
        Map<String, Map<String, Object>> groups = new LinkedHashMap<>();
        for (AlertEvent e : alertStore.listActiveEvents()) {
            // R1.4 / P1-19：统一走 AlertEngine 的可见性判断（含 alert.view、域权限、对象范围、
            // 已删资源仅超管）；permissions == null（后台/测试）时 canViewEvent 内部已放行，不再 NPE。
            if (!alerts.canViewEvent(e)) {
                continue;
            }
            String key = e.resourceType() + ":" + e.resourceId();
            Map<String, Object> g = groups.get(key);
            if (g == null) {
                g = new LinkedHashMap<>();
                g.put("resourceType", e.resourceType());
                g.put("resourceId", e.resourceId());
                g.put("resourceName", alerts.resourceLabel(e.resourceType(), e.resourceId(), false));
                g.put("count", 0);
                g.put("maxSeverity", e.severity());
                groups.put(key, g);
            }
            g.put("count", ((Integer) g.get("count")) + 1);
            String cur = (String) g.get("maxSeverity");
            if (severityRank(e.severity()) > severityRank(cur)) {
                g.put("maxSeverity", e.severity());
            }
        }
        List<Map<String, Object>> out = new ArrayList<>(groups.values());
        out.sort(Comparator.comparingInt((Map<String, Object> m) -> (Integer) m.get("count")).reversed()
            .thenComparing(m -> severityRank((String) m.get("maxSeverity")), Comparator.reverseOrder()));
        return out.size() > n ? new ArrayList<>(out.subList(0, n)) : out;
    }

    private static int severityRank(String s) {
        if ("CRITICAL".equals(s)) return 3;
        if ("WARN".equals(s)) return 2;
        if ("INFO".equals(s)) return 1;
        return 0;
    }

    /** 资源云点图：主机/数据库/受管进程节点 + 当前未恢复告警数；颜色/图例由前端按 status/告警级别映射。 */
    public Map<String, Object> resourceMap() {
        List<Map<String, Object>> nodes = new ArrayList<>();
        if (permissions == null || permissions.has("host.view")) {
            for (Map<String, Object> h : platform.listHosts()) {
                nodes.add(node("HOST", ((Number) h.get("id")).longValue(), String.valueOf(h.get("name")),
                    String.valueOf(h.get("status")), h));
            }
        }
        if (permissions == null || permissions.has("db.view")) {
            for (Map<String, Object> d : platform.listDbInstances(null)) {
                nodes.add(node("DB", ((Number) d.get("id")).longValue(), String.valueOf(d.get("name")),
                    String.valueOf(d.get("status")), d));
            }
        }
        if (permissions == null || permissions.has("host.view")) {
            for (Map<String, Object> p : processes.list(null)) {
                nodes.add(node("PROCESS", ((Number) p.get("id")).longValue(), String.valueOf(p.get("name")),
                    String.valueOf(p.get("status")), p));
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("generatedAt", times.isoNow());
        out.put("nodes", nodes);
        out.put("total", nodes.size());
        return out;
    }

    private static Map<String, Object> node(String type, long id, String name, String status,
                                            Map<String, Object> src) {
        Map<String, Object> n = new LinkedHashMap<>();
        n.put("resourceType", type);
        n.put("resourceId", id);
        n.put("name", name);
        n.put("status", status);
        n.put("activeAlerts", src.getOrDefault("activeAlerts", 0));
        if (src.get("hostId") != null) {
            n.put("hostId", src.get("hostId"));
        }
        if (src.get("hostName") != null) {
            n.put("hostName", src.get("hostName"));
        }
        if (src.get("enabled") != null) {
            n.put("enabled", src.get("enabled"));
        }
        return n;
    }

    /** 轻量版本签名：用于 SSE 判断是否需要推送（不含大样本）。 */
    public String version() {
        Map<String, Object> o = overview();
        return times.isoNow() + "|" + o.get("hosts") + "|" + o.get("databases") + "|" + o.get("processes")
            + "|" + o.get("alerts");
    }
}
