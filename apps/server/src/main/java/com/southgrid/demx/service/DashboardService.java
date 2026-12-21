package com.southgrid.demx.service;

import com.southgrid.demx.common.ApiException;
import com.southgrid.demx.common.TimeService;
import com.southgrid.demx.model.Models.AgentNode;
import com.southgrid.demx.store.AgentStore;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;

/** 首页卡片 + 主机/数据库详情只读视图（全部来自真实表数据，不补假 0）。 */
@Service
public class DashboardService {
    private final PlatformService platform;
    private final AlertEngine alerts;
    private final TimeService times;
    private final AgentStore agentStore;
    private final PermissionService permissions;

    public DashboardService(PlatformService platform, AlertEngine alerts, TimeService times, AgentStore agentStore,
                            PermissionService permissions) {
        this.platform = platform;
        this.alerts = alerts;
        this.times = times;
        this.agentStore = agentStore;
        this.permissions = permissions;
    }

    public Map<String, Object> dashboard() {
        // R1.4 / P0-4：按域权限分别取数。缺少任一域的权限时不得调用对应列表服务（会直接 403），
        // 无权域返回空并置 canView* 标志，由前端只渲染有权限的卡片，不显示假 0。
        boolean canHost = permissions == null || permissions.has("host.view");
        boolean canDb = permissions == null || permissions.has("db.view");
        boolean canAlert = alerts.canViewAlerts();
        List<Map<String, Object>> hosts = canHost ? platform.listHosts() : new ArrayList<>();
        List<Map<String, Object>> dbs = canDb ? platform.listDbInstances(null) : new ArrayList<>();
        int hNormal = 0;
        int hWarning = 0;
        int hOffline = 0;
        int hUnknown = 0;
        for (Map<String, Object> h : hosts) {
            String st = String.valueOf(h.get("status"));
            int active = ((Number) h.get("activeAlerts")).intValue();
            if ("ONLINE".equals(st)) {
                if (active > 0) {
                    hWarning++;
                } else {
                    hNormal++;
                }
            } else if ("OFFLINE".equals(st)) {
                // 与 OverviewService.overview()/DashboardPage 同口径：离线单列，不再计入 unknown。
                hOffline++;
            } else {
                hUnknown++;
            }
        }
        int dNormal = 0;
        int dWarning = 0;
        int dStopped = 0;
        int dDisabled = 0;
        int dUnknown = 0;
        for (Map<String, Object> d : dbs) {
            String st = String.valueOf(d.get("status"));
            int active = ((Number) d.get("activeAlerts")).intValue();
            if (Boolean.FALSE.equals(d.get("enabled"))) {
                dDisabled++;
                continue;
            }
            switch (st) {
                case "ONLINE":
                    if (active > 0) {
                        dWarning++;
                    } else {
                        dNormal++;
                    }
                    break;
                case "ERROR":
                    dStopped++;
                    break;
                default:
                    dUnknown++;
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

        Map<String, Object> alertSummary = canAlert ? alerts.activeSummary() : emptyAlertSummary();
        List<Map<String, Object>> recent = canAlert
            ? alerts.listEvents("ACTIVE", null, null, null, 5) : new ArrayList<>();

        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("generatedAt", times.isoNow());
        resp.put("hosts", hostCard);
        resp.put("databases", dbCard);
        resp.put("alerts", alertSummary);
        resp.put("recentAlerts", recent);
        resp.put("canViewHosts", canHost);
        resp.put("canViewDatabases", canDb);
        resp.put("canViewAlerts", canAlert);
        // KI-03：旧 recentAlertTotal 取的是最近 5 条的大小，与活动告警总数无关；W1 删除该误导字段，
        // 活动告警总数统一使用 alerts.activeTotal（真实全部 ACTIVE 事件口径）。
        resp.put("activeAlertTotal", alertSummary.get("activeTotal"));
        return resp;
    }

    private static Map<String, Object> emptyAlertSummary() {
        Map<String, Object> s = new LinkedHashMap<>();
        s.put("activeTotal", 0);
        s.put("hostActive", 0);
        s.put("dbActive", 0);
        s.put("processActive", 0);
        Map<String, Object> bySeverity = new LinkedHashMap<>();
        bySeverity.put("CRITICAL", 0);
        bySeverity.put("WARN", 0);
        bySeverity.put("INFO", 0);
        s.put("bySeverity", bySeverity);
        return s;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> rowsOf(Map<String, Object> envelope) {
        Object items = envelope.get("items");
        return items instanceof List ? (List<Map<String, Object>>) items : new ArrayList<>();
    }

    public Map<String, Object> hostOverview(long id) {
        Map<String, Object> host = platform.getHost(id);
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("host", host);
        resp.put("health", rowsOf(platform.listHealth("HOST", id)));
        Map<String, Object> history = new LinkedHashMap<>();
        for (String metric : List.of("host.cpu.usage_percent", "host.memory.usage_percent", "host.swap.usage_percent",
            "host.disk.usage_percent", "host.net.rx_kbps", "host.net.tx_kbps", "host.load.1m")) {
            history.put(metric, platform.history("HOST", id, metric, 60));
        }
        resp.put("history", history);
        Object agentIdObj = host.get("agentId");
        AgentNode node = agentIdObj == null ? null : agentStore.findAgentByAgentId(String.valueOf(agentIdObj));
        resp.put("agent", node == null ? null : platform.agentMap(node));
        resp.put("alerts", alerts.canViewAlerts() ? alerts.listEvents(null, null, "HOST", id, 50) : new ArrayList<>());
        return resp;
    }

    public Map<String, Object> dbOverview(long id) {
        Map<String, Object> db = platform.getDbInstance(id);
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("database", db);
        resp.put("health", rowsOf(platform.listHealth("DB", id)));
        Map<String, Object> history = new LinkedHashMap<>();
        for (String metric : List.of("db.tps", "db.qps", "db.sessions.total", "db.sessions.active",
            "db.tablespace.usage_percent", "db.uptime_seconds")) {
            history.put(metric, platform.history("DB", id, metric, 60));
        }
        resp.put("history", history);
        resp.put("alerts", alerts.canViewAlerts() ? alerts.listEvents(null, null, "DB", id, 50) : new ArrayList<>());
        try {
            Object hostId = db.get("hostId");
            resp.put("host", hostId instanceof Number ? platform.getHost(((Number) hostId).longValue()) : null);
        } catch (RuntimeException e) {
            resp.put("host", null);
        }
        return resp;
    }
}
