package com.southgrid.demx.service;

import com.southgrid.demx.common.ApiException;
import com.southgrid.demx.common.HostValidator;
import com.southgrid.demx.common.IpValidator;
import com.southgrid.demx.common.JdbcParams;
import com.southgrid.demx.common.TimeService;
import com.southgrid.demx.config.CryptoService;
import com.southgrid.demx.model.Models.AgentNode;
import com.southgrid.demx.model.Models.CollectConfigRow;
import com.southgrid.demx.model.Models.Credential;
import com.southgrid.demx.model.Models.DbInstance;
import com.southgrid.demx.model.Models.DbInstanceRequest;
import com.southgrid.demx.model.Models.Host;
import com.southgrid.demx.model.Models.HostGroupsRequest;
import com.southgrid.demx.model.Models.HostUpdateRequest;
import com.southgrid.demx.model.Models.NetworkRequest;
import com.southgrid.demx.model.Models.CollectConfigRequest;
import com.southgrid.demx.store.AgentSpoolStatusStore;
import com.southgrid.demx.store.AgentStore;
import com.southgrid.demx.store.ConfigStore;
import com.southgrid.demx.store.IngestStore;
import com.southgrid.demx.store.ProbeStore;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/** 阶段一内部管理接口（无页面）：主机/数据库监控对象/采集频率/样本/查询。 */
@Service
public class PlatformService {
    public static final Map<String, Integer> DB_DEFAULT_FREQ = new LinkedHashMap<>();
    public static final Set<String> DB_FREQ_KEYS = new LinkedHashSet<>();
    public static final Set<String> HOST_FREQ_KEYS = new LinkedHashSet<>(List.of("gather_mf_stat_freq"));

    static {
        DB_DEFAULT_FREQ.put("gather_db_info_freq", 60);
        DB_DEFAULT_FREQ.put("gather_db_stat_freq", 60);
        DB_DEFAULT_FREQ.put("gather_db_tablespace_freq", 600);
        DB_DEFAULT_FREQ.put("gather_db_arch_freq", 60);
        DB_DEFAULT_FREQ.put("gather_db_memory_freq", 60);
        DB_DEFAULT_FREQ.put("gather_db_redo_freq", 60);
        DB_DEFAULT_FREQ.put("gather_db_trx_freq", 60);
        DB_FREQ_KEYS.addAll(DB_DEFAULT_FREQ.keySet());
    }

    private final AgentStore agents;
    private final ConfigStore configs;
    private final IngestStore ingest;
    private final ProbeStore probes;
    private final CryptoService crypto;
    private final TimeService times;
    private final AlertEngine alerts;
    private final TransactionTemplate tx;
    /** W1 权限/审计/资源组（测试中经 W0-B 旧构造器创建时为 null，保持既有单测可独立运行）。 */
    private final PermissionService permissions;
    private final AuditService audit;
    private final ResourceGroupService resourceGroups;
    private ProcessService processService;
    private DeepSnapshotService deepSnapshotService;
    private AlertPlatformService alertPlatformService;
    private com.southgrid.demx.store.OpsStore opsStore;
    private com.southgrid.demx.store.InspectStore inspectStore;
    /** W4.1：Agent 心跳上送的本地 spool 诊断（表 AGENT_SPOOL_STATUS）。 */
    private AgentSpoolStatusStore spoolStatusStore;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setSpoolStatusStore(AgentSpoolStatusStore spoolStatusStore) {
        this.spoolStatusStore = spoolStatusStore;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setOpsStore(com.southgrid.demx.store.OpsStore opsStore) {
        this.opsStore = opsStore;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setInspectStore(com.southgrid.demx.store.InspectStore inspectStore) {
        this.inspectStore = inspectStore;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setProcessService(ProcessService processService) {
        this.processService = processService;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setDeepSnapshotService(DeepSnapshotService deepSnapshotService) {
        this.deepSnapshotService = deepSnapshotService;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setAlertPlatformService(AlertPlatformService alertPlatformService) {
        this.alertPlatformService = alertPlatformService;
    }

    public PlatformService(AgentStore agents, ConfigStore configs, IngestStore ingest, ProbeStore probes,
                           CryptoService crypto, TimeService times, AlertEngine alerts,
                           org.springframework.transaction.PlatformTransactionManager txManager) {
        this(agents, configs, ingest, probes, crypto, times, alerts, txManager, null, null, null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public PlatformService(AgentStore agents, ConfigStore configs, IngestStore ingest, ProbeStore probes,
                           CryptoService crypto, TimeService times, AlertEngine alerts,
                           org.springframework.transaction.PlatformTransactionManager txManager,
                           PermissionService permissions, AuditService audit, ResourceGroupService resourceGroups) {
        this.agents = agents;
        this.configs = configs;
        this.ingest = ingest;
        this.probes = probes;
        this.crypto = crypto;
        this.times = times;
        this.alerts = alerts;
        this.tx = new TransactionTemplate(txManager);
        this.permissions = permissions;
        this.audit = audit;
        this.resourceGroups = resourceGroups;
    }

    // ------------------------------------------------------------------ W1 权限辅助

    private void require(String permission) {
        if (permissions != null) {
            permissions.require(permission);
        }
    }

    private void require(String permission, String resourceType, Long resourceId) {
        if (permissions != null) {
            permissions.require(permission, resourceType, resourceId);
        }
    }

    /** 查看类接口：具备 view 或 manage 均可（manage 隐含查看自己管理对象的返回值需要）。 */
    private void requireViewOrManage(String view, String manage, String resourceType, Long resourceId) {
        if (permissions == null) {
            return;
        }
        if (permissions.has(view) || permissions.has(manage)) {
            // 仍需对象范围校验：用实际拥有的那个权限点走 require（无范围会抛 403 并写审计）
            permissions.require(permissions.has(view) ? view : manage, resourceType, resourceId);
        } else {
            permissions.require(view);
        }
    }

    private void auditSuccess(String action, String type, Object id, Map<String, Object> detail) {
        if (audit != null) {
            audit.success(action, type, id, detail);
        }
    }

    private static Map<String, Object> detail(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) {
            m.put(String.valueOf(kv[i]), kv[i + 1]);
        }
        return m;
    }

    // ------------------------------------------------------------------ maps

    public Map<String, Object> agentMap(AgentNode a) {
        Host h = agents.findHostByAgentId(a.agentId());
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", a.id());
        m.put("agentId", a.agentId());
        m.put("hostId", h == null ? null : h.id());
        m.put("hostname", a.hostname());
        m.put("os", a.os());
        m.put("osVersion", a.osVersion());
        m.put("arch", a.arch());
        m.put("ipList", splitCsv(a.ipList()));
        m.put("cpuCores", a.cpuCores());
        m.put("memTotalMb", a.memTotalMb());
        m.put("diskTotalMb", a.diskTotalMb());
        m.put("version", a.version());
        m.put("capabilities", splitCsv(a.capabilities()));
        m.put("status", a.status());
        m.put("lastHeartbeatAt", times.iso(a.lastHeartbeatAt()));
        m.put("heartbeatAgeSec", ageSec(a.lastHeartbeatAt()));
        m.put("registeredAt", times.iso(a.registeredAt()));
        m.put("agentKeyMasked", a.agentKeyMasked());
        // W4.1：本地 spool 诊断（心跳上送，仅计数/最近错误文本）；未上报过省略该字段。
        AgentSpoolStatusStore statusStore = spoolStatusStore;
        if (statusStore != null) {
            AgentSpoolStatusStore.AgentSpoolStatus sp = statusStore.find(a.agentId());
            if (sp != null) {
                Map<String, Object> sm = new LinkedHashMap<>();
                sm.put("spooled", sp.spooled());
                sm.put("dropped", sp.dropped());
                sm.put("quarantined", sp.quarantined());
                sm.put("corrupt", sp.corrupt());
                sm.put("spoolBytes", sp.spoolBytes());
                sm.put("lastError", sp.lastError());
                sm.put("updatedAt", times.iso(sp.updatedAt()));
                m.put("spool", sm);
            }
        }
        return m;
    }

    public Map<String, Object> hostMap(Host h) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", h.id());
        m.put("agentId", h.agentId());
        m.put("name", h.name());
        m.put("os", h.os());
        m.put("osVersion", h.osVersion());
        m.put("arch", h.arch());
        m.put("cpuCores", h.cpuCores());
        m.put("memTotalMb", h.memTotalMb());
        m.put("diskTotalMb", h.diskTotalMb());
        m.put("status", h.status());
        m.put("innerIp", h.innerIp());
        m.put("outerIp", h.outerIp());
        m.put("ipList", splitCsv(h.ipList()));
        m.put("lastHeartbeatAt", times.iso(h.lastHeartbeatAt()));
        m.put("heartbeatAgeSec", ageSec(h.lastHeartbeatAt()));
        m.put("lastReportAt", times.iso(h.lastReportAt()));
        m.put("registeredAt", times.iso(h.registeredAt()));
        List<Map<String, Object>> groups = resourceGroups == null ? List.of() : resourceGroups.groupRefsOfHost(h.id());
        m.put("groups", groups);
        List<Long> groupIds = new ArrayList<>();
        List<String> groupNames = new ArrayList<>();
        for (Map<String, Object> g : groups) {
            if (g.get("id") instanceof Number n) {
                groupIds.add(n.longValue());
            }
            if (g.get("name") != null) {
                groupNames.add(String.valueOf(g.get("name")));
            }
        }
        m.put("groupIds", groupIds);
        m.put("groupNames", groupNames);
        Map<String, Object> latest = latestMetrics("HOST", h.id(), 1000);
        m.put("latest", latest);
        m.put("activeAlerts", alerts.countActive("HOST", h.id()));
        Object uptime = latest.containsKey("host.uptime_seconds")
            ? ((Map<?, ?>) latest.get("host.uptime_seconds")).get("value") : null;
        m.put("uptimeSeconds", uptime);
        return m;
    }

    public Map<String, Object> dbMap(DbInstance d) {
        Credential cred = configs.findCredential(d.id());
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", d.id());
        m.put("hostId", d.hostId());
        m.put("name", d.name());
        m.put("dbType", d.dbType());
        m.put("host", d.host());
        m.put("port", d.port());
        m.put("instanceName", d.instanceName());
        m.put("serviceName", d.serviceName());
        m.put("siteType", d.siteType());
        m.put("monitorMode", d.monitorMode());
        m.put("enabled", d.enabled());
        m.put("status", d.status());
        m.put("version", d.version());
        m.put("connectParams", d.connectParams());
        m.put("description", d.description());
        m.put("lastSuccessAt", times.iso(d.lastSuccessAt()));
        m.put("lastError", d.lastError());
        m.put("lastReportAt", times.iso(d.lastReportAt()));
        m.put("reportAgeSec", ageSec(d.lastReportAt()));
        m.put("username", cred == null ? null : cred.username());
        m.put("hasPassword", cred != null);
        m.put("createdAt", times.iso(d.createdAt()));
        m.put("updatedAt", times.iso(d.updatedAt()));
        Map<String, Integer> freq = new LinkedHashMap<>();
        for (CollectConfigRow row : configs.listConfig("DB", d.id())) {
            freq.put(row.configKey(), row.configValue());
        }
        m.put("frequencies", freq);
        Map<String, Object> latest = latestMetrics("DB", d.id(), 1000);
        m.put("latest", latest);
        m.put("activeAlerts", alerts.countActive("DB", d.id()));
        return m;
    }

    /**
     * 某资源各指标最近一条样本。R2.2：按 COLLECTED_AT DESC, ID DESC 取（离线补传旧样本不会成为“最新”）。
     * 返回 metric -> 样本摘要。
     */
    public Map<String, Object> latestMetrics(String resourceType, long resourceId, int scanLimit) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (var s : ingest.listLatestSamples(resourceType, resourceId, scanLimit)) {
            if (out.containsKey(s.metric())) {
                continue;
            }
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("value", s.value());
            m.put("valueText", s.valueText());
            m.put("unit", s.unit());
            m.put("status", s.status());
            m.put("error", s.errorText());
            m.put("collectedAt", times.iso(s.collectedAt()));
            m.put("receivedAt", times.iso(s.receivedAt()));
            m.put("sampleId", s.id());
            out.put(s.metric(), m);
        }
        return out;
    }

    /** 指标历史序列（按时间升序，供详情页趋势），最多 limit 个点。 */
    public List<Map<String, Object>> history(String resourceType, long resourceId, String metric, int limit) {
        int n = Math.max(1, Math.min(limit, 500));
        List<com.southgrid.demx.model.Models.MetricSample> rows = ingest.listSamples(resourceType, resourceId, metric,
            null, null, null, null, n);
        List<Map<String, Object>> out = new ArrayList<>();
        for (int i = rows.size() - 1; i >= 0; i--) {
            com.southgrid.demx.model.Models.MetricSample s = rows.get(i);
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("value", s.value());
            m.put("status", s.status());
            m.put("collectedAt", times.iso(s.collectedAt()));
            out.add(m);
        }
        return out;
    }

    private Long ageSec(LocalDateTime at) {
        if (at == null) {
            return null;
        }
        return Math.max(0L, Duration.between(at, times.now()).toSeconds());
    }

    private static List<String> splitCsv(String csv) {
        if (csv == null || csv.isBlank()) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        for (String p : csv.split(",")) {
            if (!p.isBlank()) {
                out.add(p.trim());
            }
        }
        return out;
    }

    // ------------------------------------------------------------------ agents / hosts

    public List<Map<String, Object>> listAgents() {
        if (permissions != null) {
            if (!permissions.has("host.view") && !permissions.has("command.view")) {
                permissions.require("host.view");
            }
        }
        Set<String> visibleAgents = permissions == null ? null : permissions.visibleAgentIds();
        List<Map<String, Object>> items = new ArrayList<>();
        for (AgentNode a : agents.listAgents()) {
            if (visibleAgents != null && !visibleAgents.contains(a.agentId())) {
                continue;
            }
            items.add(agentMap(a));
        }
        return items;
    }

    public List<Map<String, Object>> listHosts() {
        require("host.view");
        Set<Long> visible = permissions == null ? null : permissions.visibleHostIds();
        List<Map<String, Object>> items = new ArrayList<>();
        for (Host h : agents.listHosts()) {
            if (visible != null && !visible.contains(h.id())) {
                continue;
            }
            items.add(hostMap(h));
        }
        return items;
    }

    public Map<String, Object> getHost(long id) {
        requireViewOrManage("host.view", "host.manage", "HOST", id);
        Host h = agents.findHostById(id);
        if (h == null) {
            throw ApiException.notFound("主机不存在: " + id);
        }
        return hostMap(h);
    }

    public Map<String, Object> updateHostNetwork(long id, NetworkRequest req) {
        require("host.manage", "HOST", id);
        Host host = agents.findHostById(id);
        if (host == null) {
            throw ApiException.notFound("主机不存在: " + id);
        }
        if (req == null || req.innerIp() == null || req.innerIp().isBlank()) {
            throw ApiException.badRequest("innerIp 必填");
        }
        String inner = req.innerIp().trim();
        String outer = req.outerIp() == null || req.outerIp().isBlank() ? inner : req.outerIp().trim();
        if (!IpValidator.isValid(inner) || !IpValidator.isValid(outer)) {
            throw ApiException.badRequest("innerIp/outerIp 不是合法 IP 地址");
        }
        List<String> ipList = req.ipList();
        if (ipList == null || ipList.isEmpty()) {
            ipList = new ArrayList<>(new LinkedHashSet<>(List.of(inner, outer)));
        }
        for (String ip : ipList) {
            if (!IpValidator.isValid(ip)) {
                throw ApiException.badRequest("ipList 含非法 IP: " + ip);
            }
        }
        String ipListCsv = String.join(",", ipList.stream().map(String::trim).toList());
        boolean changed = !Objects.equals(host.innerIp(), inner) || !Objects.equals(host.outerIp(), outer)
            || !Objects.equals(host.ipList(), ipListCsv);
        if (changed) {
            // W0-B 返工（2026-12-18 复审）：不能再“顺手”把该主机下所有 DB_INSTANCE.HOST 改写为新 inner IP ——
            // 那会在不重新输入数据库口令的情况下，把已存凭据发往另一个地址。
            // 2026-12-18 复审二轮：只拦截“启用中、且连接地址正是旧 inner IP”的实例（它们会受此次变更影响）；
            // 指向第三台远程地址的实例、已禁用实例不受此次主机内网 IP 变更影响，不应被连带拦截。
            if (!Objects.equals(host.innerIp(), inner)) {
                List<String> bound = new ArrayList<>();
                for (DbInstance d : configs.listDbsByHost(id)) {
                    if (d.enabled() && host.innerIp() != null && Objects.equals(d.host(), host.innerIp())) {
                        bound.add(d.name());
                    }
                }
                if (!bound.isEmpty()) {
                    throw ApiException.conflict("HOST_IN_USE_BY_DB",
                        "主机下仍有启用的数据库监控实例使用原内网 IP " + host.innerIp() + "（" + String.join(", ", bound)
                            + "）；请先在“监控 → 数据库”逐个修改这些实例的地址并重新输入口令，或先停用它们，再修改主机内网 IP");
                }
            }
            LocalDateTime now = times.now();
            tx.executeWithoutResult(status -> {
                agents.updateHostNetwork(id, inner, outer, ipListCsv, now);
                configs.bumpConfigVersion(now);
            });
        }
        if (changed) {
            auditSuccess("host.network.update", "HOST", id,
                detail("innerIp", inner, "outerIp", outer, "ipCount", ipList.size()));
        }
        return hostMap(agents.findHostById(id));
    }

    /**
     * W1.7 主机编辑（不包含 IP；IP 走 {@link #updateHostNetwork} 的跨实例绑定校验）。
     * 不修改 Agent 注册身份与最后心跳；仅名称/系统信息/硬件信息可改（用于人工修正）。
     */
    public Map<String, Object> updateHost(long id, HostUpdateRequest req) {
        require("host.manage", "HOST", id);
        Host host = agents.findHostById(id);
        if (host == null) {
            throw ApiException.notFound("主机不存在: " + id);
        }
        if (req == null) {
            throw ApiException.badRequest("请求体不能为空");
        }
        String name = req.name() == null ? host.name() : req.name().trim();
        if (name.isEmpty() || name.length() > 128) {
            throw ApiException.badRequest("name 必须为 1-128 字符");
        }
        String os = req.os() == null ? host.os() : trimOrNull(req.os());
        String osVersion = req.osVersion() == null ? host.osVersion() : trimOrNull(req.osVersion());
        String arch = req.arch() == null ? host.arch() : trimOrNull(req.arch());
        if ((os != null && os.length() > 64) || (osVersion != null && osVersion.length() > 128)
            || (arch != null && arch.length() > 32)) {
            throw ApiException.badRequest("os/osVersion/arch 超长");
        }
        Integer cpuCores = req.cpuCores() == null ? host.cpuCores() : req.cpuCores();
        Long memTotalMb = req.memTotalMb() == null ? host.memTotalMb() : req.memTotalMb();
        Long diskTotalMb = req.diskTotalMb() == null ? host.diskTotalMb() : req.diskTotalMb();
        if (cpuCores != null && (cpuCores < 1 || cpuCores > 4096)) {
            throw ApiException.badRequest("cpuCores 必须在 1-4096 之间");
        }
        if ((memTotalMb != null && (memTotalMb < 0 || memTotalMb > 1_000_000_000L))
            || (diskTotalMb != null && (diskTotalMb < 0 || diskTotalMb > 1_000_000_000L))) {
            throw ApiException.badRequest("memTotalMb/diskTotalMb 超出范围");
        }
        LocalDateTime now = times.now();
        tx.executeWithoutResult(status -> agents.updateHostProfile(id, name, os, osVersion, arch, cpuCores,
            memTotalMb, diskTotalMb, now));
        auditSuccess("host.update", "HOST", id, detail("name", name, "os", os, "osVersion", osVersion,
            "arch", arch, "cpuCores", cpuCores, "memTotalMb", memTotalMb, "diskTotalMb", diskTotalMb));
        return hostMap(agents.findHostById(id));
    }

    /**
     * W1.7 主机删除约束：有 DB 实例 → 409 HOST_HAS_DB（不级联删实例/凭据/指标，不静默丢数据）。
     * 无 DB 实例时删除该主机及其 Agent 注册记录（该 Agent 密钥随之失效，需 enroll key 才能重新注册），
     * 同时清理该主机的采集频率配置与资源组成员关系；历史样本/告警事件保留为历史数据。
     */
    public Map<String, Object> deleteHost(long id) {
        require("host.manage", "HOST", id);
        Host host = agents.findHostById(id);
        if (host == null) {
            throw ApiException.notFound("主机不存在: " + id);
        }
        List<DbInstance> dbs = configs.listDbsByHost(id);
        if (dbs != null && !dbs.isEmpty()) {
            if (audit != null) {
                audit.failure("host.delete", "HOST", id,
                    detail("reason", "HOST_HAS_DB", "dbCount", dbs.size(), "name", host.name()));
            }
            throw ApiException.conflict("HOST_HAS_DB", "主机下仍有 " + dbs.size() + " 个数据库监控实例，不能删除；请先删除数据库实例");
        }
        AgentNode agent = agents.findAgentByHostId(id);
        String agentId = agent == null ? host.agentId() : agent.agentId();
        LocalDateTime now = times.now();
        tx.executeWithoutResult(status -> {
            // R2.3：事务内先锁 HOST 行，再在锁内复查是否已有 DB（防并发建 DB 造成孤儿）。
            Host lockedHost = agents.lockHost(id);
            if (lockedHost == null) {
                throw ApiException.notFound("主机不存在: " + id);
            }
            List<DbInstance> dbsInLock = configs.listDbsByHost(id);
            if (dbsInLock != null && !dbsInLock.isEmpty()) {
                throw ApiException.conflict("HOST_HAS_DB", "主机下仍有 " + dbsInLock.size()
                    + " 个数据库监控实例，不能删除；请先删除数据库实例");
            }
            // R2.1 锁序：先锁 ALERT_RULE（停用配置生成规则），再锁 ALERT_EVENT（关闭活动事件）。
            if (alertPlatformService != null) {
                alertPlatformService.handleResourceDeleted("HOST", id);
            }
            if (processService != null) {
                processService.deleteByHost(id);
            }
            alerts.resolveActiveEventsForDeletedResource("HOST", id, "主机已删除，活动事件关闭");
            if (resourceGroups != null) {
                resourceGroups.removeResourceReferencesOnDelete("HOST", id);
            }
            // W3 整改 P2：清理该主机的 SSH 凭据与自定义监控目标（避免残留加密凭据/孤立监控）。
            if (opsStore != null) {
                opsStore.deleteHostSsh(id);
                opsStore.deleteMonitorsByTarget("HOST", id);
            }
            configs.deleteConfigByScope("HOST", id);
            if (agentId != null && !agentId.isBlank()) {
                agents.deleteAgent(agentId);
            }
            agents.deleteHost(id);
            configs.bumpConfigVersion(now);
        });
        auditSuccess("host.delete", "HOST", id, detail("name", host.name(), "agentId", agentId));
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("deleted", true);
        resp.put("ok", true);
        resp.put("id", id);
        return resp;
    }

    /** 主机所属资源组（W1.7）。 */
    public Map<String, Object> hostGroups(long id) {
        requireViewOrManage("host.view", "host.manage", "HOST", id);
        Host host = agents.findHostById(id);
        if (host == null) {
            throw ApiException.notFound("主机不存在: " + id);
        }
        List<Map<String, Object>> refs = resourceGroups == null ? List.of() : resourceGroups.groupRefsOfHost(id);
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("hostId", id);
        resp.put("items", refs);
        resp.put("groups", refs);
        resp.put("groupIds", refs.stream().filter(r -> r.get("id") instanceof Number).map(r -> ((Number) r.get("id")).longValue()).toList());
        return resp;
    }

    /** 保存主机所属资源组（W1.7）：仅替换该主机的 RESOURCE_GROUP_MEMBER 行；组授权按当前成员动态生效。 */
    public Map<String, Object> replaceHostGroups(long id, HostGroupsRequest req) {
        require("host.manage", "HOST", id);
        Host host = agents.findHostById(id);
        if (host == null) {
            throw ApiException.notFound("主机不存在: " + id);
        }
        if (req == null || req.groupIds() == null) {
            throw ApiException.badRequest("groupIds 必填（可为空数组）");
        }
        if (resourceGroups == null) {
            throw ApiException.badRequest("资源组服务不可用");
        }
        PermissionService.CurrentUser u = permissions == null ? null : permissions.current();
        String actor = u == null ? "system" : u.username();
        resourceGroups.replaceHostGroups(id, req.groupIds(), actor);
        return hostGroups(id);
    }

    // ------------------------------------------------------------------ db instances

    public List<Map<String, Object>> listDbInstances(Long hostId) {
        require("db.view");
        Set<Long> visible = permissions == null ? null : permissions.visibleDbIds();
        List<DbInstance> list = hostId == null ? configs.listAllDbs() : configs.listDbsByHost(hostId);
        List<Map<String, Object>> items = new ArrayList<>();
        for (DbInstance d : list) {
            if (visible != null && !visible.contains(d.id())) {
                continue;
            }
            items.add(dbMap(d));
        }
        return items;
    }

    public Map<String, Object> getDbInstance(long id) {
        requireViewOrManage("db.view", "db.manage", "DB", id);
        DbInstance db = configs.findDb(id);
        if (db == null) {
            throw ApiException.notFound("数据库监控对象不存在: " + id);
        }
        return dbMap(db);
    }

    public Map<String, Object> createDbInstance(DbInstanceRequest req) {
        if (req == null) {
            throw ApiException.badRequest("请求体不能为空");
        }
        if (req.hostId() == null) {
            throw ApiException.badRequest("hostId 必填");
        }
        Host host = agents.findHostById(req.hostId());
        if (host == null) {
            throw ApiException.notFound("主机不存在: " + req.hostId());
        }
        require("db.manage", "HOST", host.id());
        if (host.innerIp() == null || host.innerIp().isBlank()) {
            throw ApiException.badRequest("HOST_NETWORK_NOT_CONFIGURED", "主机未配置网络（inner_ip 为空），不能添加数据库监控");
        }
        String name = req.name() == null ? null : req.name().trim();
        if (name == null || name.isEmpty()) {
            throw ApiException.badRequest("name 必填");
        }
        if (name.length() > 128) {
            throw ApiException.badRequest("name 长度不能超过 128");
        }
        for (DbInstance existing : configs.listDbsByHost(host.id())) {
            if (existing.name().equalsIgnoreCase(name)) {
                throw ApiException.conflict("DUPLICATE_NAME", "同一主机下已存在同名数据库监控对象: " + name);
            }
        }
        int port = requirePort(req.port());
        String username = req.username() == null ? null : req.username().trim();
        if (username == null || username.isEmpty()) {
            throw ApiException.badRequest("username 必填");
        }
        if (req.password() == null || req.password().isEmpty()) {
            throw ApiException.badRequest("password 必填（只写不读）");
        }
        String hostAddr = HostValidator.require(
            req.host() == null || req.host().isBlank() ? host.innerIp() : req.host(), "host");
        String connectParams = JdbcParams.normalize(req.connectParams());
        Map<String, Integer> frequencies = mergeFrequencies(req.frequencies());
        LocalDateTime now = times.now();
        long id = tx.execute(status -> {
            // R2.3：事务内锁 HOST 并再查重（防止 deleteHost 并发时插入孤儿 DB）。
            Host lockedHost = agents.lockHost(host.id());
            if (lockedHost == null) {
                throw ApiException.notFound("主机不存在: " + host.id());
            }
            for (DbInstance existing : configs.listDbsByHost(host.id())) {
                if (existing.name().equalsIgnoreCase(name)) {
                    throw ApiException.conflict("DUPLICATE_NAME", "同一主机下已存在同名数据库监控对象: " + name);
                }
            }
            long dbId = agents.nextId();
            DbInstance db = new DbInstance(dbId, host.id(), name,
                blankToDefault(req.dbType(), "DM8"), hostAddr, port,
                blankToDefault(req.instanceName(), name),
                trimOrNull(req.serviceName()), blankToDefault(req.siteType(), "DB"),
                blankToDefault(req.monitorMode(), "agent"), req.enabled() == null || req.enabled(),
                "UNKNOWN", null, trimOrNull(connectParams), trimOrNull(req.description()), null, null, null,
                now, now);
            configs.insertDb(db);
            configs.insertCredential(new Credential(agents.nextId(), dbId, username,
                crypto.encryptPurpose(CryptoService.PURPOSE_DB_CREDENTIAL, req.password()), "master-v1", now, now));
            long version = configs.bumpConfigVersion(now);
            for (Map.Entry<String, Integer> e : frequencies.entrySet()) {
                configs.insertConfig(host.agentId(), "DB", dbId, e.getKey(), e.getValue(), version, now);
            }
            return dbId;
        });
        DbInstance created = configs.findDb(id);
        auditSuccess("db.create", "DB", id, detail("name", name, "hostId", host.id(), "host", hostAddr,
            "port", port, "enabled", created == null ? req.enabled() : created.enabled()));
        return created == null ? getDbInstance(id) : dbMap(created);
    }

    public Map<String, Object> updateDbInstance(long id, DbInstanceRequest req) {
        require("db.manage", "DB", id);
        DbInstance db = configs.findDb(id);
        if (db == null) {
            throw ApiException.notFound("数据库监控对象不存在: " + id);
        }
        if (req == null) {
            throw ApiException.badRequest("请求体不能为空");
        }
        long hostId = req.hostId() == null ? db.hostId() : req.hostId();
        Host host = agents.findHostById(hostId);
        if (host == null) {
            throw ApiException.notFound("主机不存在: " + hostId);
        }
        if (hostId != db.hostId()) {
            require("db.manage", "HOST", hostId);
        }
        if (host.innerIp() == null || host.innerIp().isBlank()) {
            throw ApiException.badRequest("HOST_NETWORK_NOT_CONFIGURED", "主机未配置网络（inner_ip 为空），不能添加数据库监控");
        }
        String name = req.name() == null ? db.name() : req.name().trim();
        if (name.isEmpty() || name.length() > 128) {
            throw ApiException.badRequest("name 不合法");
        }
        for (DbInstance other : configs.listDbsByHost(hostId)) {
            if (other.id() != id && other.name().equalsIgnoreCase(name)) {
                throw ApiException.conflict("DUPLICATE_NAME", "同一主机下已存在同名数据库监控对象: " + name);
            }
        }
        int port = req.port() == null ? db.port() : requirePort(req.port());
        String username = req.username() == null ? null : req.username().trim();
        Credential cred = configs.findCredential(id);
        String hostAddr = req.host() == null ? (hostId == db.hostId() ? db.host() : host.innerIp()) : req.host();
        hostAddr = HostValidator.require(hostAddr, "host");
        String nextConnectParams = req.connectParams() == null ? db.connectParams()
            : JdbcParams.normalize(req.connectParams());
        boolean passwordProvided = req.password() != null && !req.password().isEmpty();
        boolean targetChanged = hostId != db.hostId() || !Objects.equals(hostAddr, db.host()) || port != db.port()
            || (username != null && !username.isEmpty() && (cred == null || !username.equals(cred.username())))
            || (cred != null && !JdbcParams.equivalent(nextConnectParams, db.connectParams()));
        if (cred != null && !passwordProvided && targetChanged) {
            // 2026-12-18 复审：PUT 修改 host/port/username/connectParams/hostId 等同于换连接目标；
            // 不重新输入口令就保留旧密文，会让下一直连测试/Agent 采集把旧口令发往新目标。
            throw ApiException.badRequest("STORED_CREDENTIAL_BOUND",
                "修改数据库连接目标（主机/端口/用户名/连接参数）时必须同时重新输入 password；不允许在沿用已保存凭据的情况下改目标");
        }
        boolean credChanged = false;
        String newUsername = cred == null ? username : cred.username();
        String newPasswordEnc = cred == null ? null : cred.passwordEnc();
        if (username != null && !username.isEmpty() && (cred == null || !username.equals(cred.username()))) {
            newUsername = username;
            credChanged = true;
        }
        if (passwordProvided) {
            newPasswordEnc = crypto.encryptPurpose(CryptoService.PURPOSE_DB_CREDENTIAL, req.password());
            credChanged = true;
        }
        if (cred == null && (newUsername == null || newPasswordEnc == null)) {
            throw ApiException.badRequest("username/password 必填");
        }
        Map<String, Integer> frequencies = req.frequencies() == null ? null : mergeFrequencies(req.frequencies());
        DbInstance updated = new DbInstance(id, hostId, name, blankToDefault(req.dbType(), db.dbType()), hostAddr, port,
            req.instanceName() == null ? db.instanceName() : blankToDefault(req.instanceName(), name),
            req.serviceName() == null ? db.serviceName() : trimOrNull(req.serviceName()),
            blankToDefault(req.siteType(), db.siteType()), blankToDefault(req.monitorMode(), db.monitorMode()),
            req.enabled() == null ? db.enabled() : req.enabled(), db.status(), db.version(),
            trimOrNull(nextConnectParams),
            req.description() == null ? db.description() : trimOrNull(req.description()),
            db.lastSuccessAt(), db.lastError(), db.lastReportAt(), db.createdAt(), times.now());
        boolean dbChanged = !Objects.equals(db.hostId(), updated.hostId()) || !Objects.equals(db.name(), updated.name())
            || !Objects.equals(db.dbType(), updated.dbType()) || !Objects.equals(db.host(), updated.host())
            || db.port() != updated.port() || !Objects.equals(db.instanceName(), updated.instanceName())
            || !Objects.equals(db.serviceName(), updated.serviceName()) || !Objects.equals(db.siteType(), updated.siteType())
            || !Objects.equals(db.monitorMode(), updated.monitorMode()) || db.enabled() != updated.enabled()
            || !Objects.equals(db.connectParams(), updated.connectParams())
            || !Objects.equals(db.description(), updated.description());
        boolean freqChanged = false;
        if (frequencies != null) {
            for (Map.Entry<String, Integer> e : frequencies.entrySet()) {
                CollectConfigRow row = configs.findConfig("DB", id, e.getKey());
                if (row == null || row.configValue() != e.getValue()) {
                    freqChanged = true;
                    break;
                }
            }
        }
        final boolean fDbChanged = dbChanged;
        final boolean fCredChanged = credChanged;
        final boolean fFreqChanged = freqChanged;
        final String fNewUsername = newUsername;
        final String fNewPasswordEnc = newPasswordEnc;
        tx.executeWithoutResult(status -> {
            if (fDbChanged) {
                configs.updateDb(updated);
                if (hostId != db.hostId()) {
                    // R2.3：DB 改归属主机时同步其 COLLECT_CONFIG.AGENT_ID 到新主机的 Agent；
                    // CONFIG_STATE.configVersion 为全局版本，一次 bump 两台 Agent 都会看到并重新拉取配置。
                    configs.updateConfigAgentByScope("DB", id, host.agentId());
                    configs.bumpConfigVersion(updated.updatedAt());
                }
            }
            if (fCredChanged) {
                if (cred == null) {
                    configs.insertCredential(new Credential(agents.nextId(), id, fNewUsername, fNewPasswordEnc,
                        "master-v1", updated.updatedAt(), updated.updatedAt()));
                } else {
                    configs.updateCredential(cred.id(), fNewUsername, fNewPasswordEnc, updated.updatedAt());
                }
            }
            if (fFreqChanged) {
                long version = configs.bumpConfigVersion(updated.updatedAt());
                for (Map.Entry<String, Integer> e : frequencies.entrySet()) {
                    CollectConfigRow row = configs.findConfig("DB", id, e.getKey());
                    if (row == null) {
                        configs.insertConfig(host.agentId(), "DB", id, e.getKey(), e.getValue(), version, updated.updatedAt());
                    } else if (row.configValue() != e.getValue()) {
                        configs.updateConfigValue(row.id(), e.getValue(), version, updated.updatedAt());
                    }
                }
            } else if (fDbChanged || fCredChanged) {
                configs.bumpConfigVersion(updated.updatedAt());
            }
        });
        Map<String, Object> result = getDbInstance(id);
        auditSuccess("db.update", "DB", id, detail("name", result.get("name"), "hostId", hostId,
            "host", result.get("host"), "port", result.get("port"), "enabled", result.get("enabled"),
            "passwordChanged", passwordProvided, "frequenciesChanged", fFreqChanged));
        return result;
    }

    public Map<String, Object> deleteDbInstance(long id) {
        require("db.manage", "DB", id);
        DbInstance db = configs.findDb(id);
        if (db == null) {
            throw ApiException.notFound("数据库监控对象不存在: " + id);
        }
        LocalDateTime now = times.now();
        tx.executeWithoutResult(status -> {
            // R2.1 锁序：先锁 ALERT_RULE（停用配置生成规则），再锁 ALERT_EVENT（关闭活动事件）。
            if (alertPlatformService != null) {
                alertPlatformService.handleResourceDeleted("DB", id);
            }
            alerts.resolveActiveEventsForDeletedResource("DB", id, "数据库监控对象已删除，活动事件关闭");
            if (deepSnapshotService != null) {
                deepSnapshotService.deleteForDb(id);
            }
            if (resourceGroups != null) {
                resourceGroups.removeResourceReferencesOnDelete("DB", id);
            }
            // W3 整改 P2：删除 DB 时清理指向它的巡检计划与自定义监控定义（历史运行记录保留）。
            if (opsStore != null) {
                opsStore.deleteMonitorsByTarget("DB", id);
            }
            if (inspectStore != null) {
                inspectStore.deletePlansByTarget("DB", id);
            }
            configs.deleteCredential(id);
            configs.deleteConfigByScope("DB", id);
            configs.deleteDb(id);
            configs.bumpConfigVersion(now);
        });
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("deleted", true);
        resp.put("id", id);
        resp.put("configVersion", configs.configVersion());
        resp.put("serverTime", times.iso(now));
        auditSuccess("db.delete", "DB", id, detail("name", db.name(), "hostId", db.hostId()));
        return resp;
    }

    private int requirePort(Integer port) {
        if (port == null || port < 1 || port > 65535) {
            throw ApiException.badRequest("port 必须在 1-65535 之间");
        }
        return port;
    }

    private Map<String, Integer> mergeFrequencies(Map<String, Integer> provided) {
        Map<String, Integer> merged = new LinkedHashMap<>(DB_DEFAULT_FREQ);
        if (provided != null) {
            for (Map.Entry<String, Integer> e : provided.entrySet()) {
                if (!DB_FREQ_KEYS.contains(e.getKey())) {
                    throw ApiException.badRequest("不支持的采集频率键: " + e.getKey()
                        + "（允许：" + DB_FREQ_KEYS + "）");
                }
                if (e.getValue() == null || e.getValue() < 0 || e.getValue() > 86400) {
                    throw ApiException.badRequest("频率值必须为 0-86400 的整数: " + e.getKey());
                }
                merged.put(e.getKey(), e.getValue());
            }
        }
        return merged;
    }

    // ------------------------------------------------------------------ collect config

    public Map<String, Object> listCollectConfig(String scopeType, Long scopeId) {
        String type = scopeType == null ? null : scopeType.trim().toUpperCase();
        if (!"HOST".equals(type) && !"DB".equals(type)) {
            throw ApiException.badRequest("scopeType 必须为 HOST 或 DB");
        }
        if (scopeId == null) {
            throw ApiException.badRequest("scopeId 必填");
        }
        if ("HOST".equals(type)) {
            requireViewOrManage("host.view", "host.manage", "HOST", scopeId);
        } else {
            requireViewOrManage("db.view", "db.manage", "DB", scopeId);
        }
        List<Map<String, Object>> items = new ArrayList<>();
        for (CollectConfigRow r : configs.listConfig(type, scopeId)) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", r.id());
            m.put("agentId", r.agentId());
            m.put("scopeType", r.scopeType());
            m.put("scopeId", r.scopeId());
            m.put("configKey", r.configKey());
            m.put("configValue", r.configValue());
            m.put("enabled", r.enabled());
            m.put("configVersion", r.configVersion());
            m.put("updatedAt", times.iso(r.updatedAt()));
            items.add(m);
        }
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("items", items);
        resp.put("total", items.size());
        resp.put("configVersion", configs.configVersion());
        return resp;
    }

    public Map<String, Object> updateCollectConfig(CollectConfigRequest req) {
        if (req == null || req.scopeType() == null || req.scopeId() == null || req.configKey() == null
            || req.configValue() == null) {
            throw ApiException.badRequest("scopeType/scopeId/configKey/configValue 必填");
        }
        String type = req.scopeType().trim().toUpperCase();
        String key = req.configKey().trim();
        if (!"HOST".equals(type) && !"DB".equals(type)) {
            throw ApiException.badRequest("scopeType 必须为 HOST 或 DB");
        }
        if ("HOST".equals(type) && !HOST_FREQ_KEYS.contains(key)) {
            throw ApiException.badRequest("不支持的 HOST 采集频率键: " + key + "（允许：" + HOST_FREQ_KEYS + "）");
        }
        if ("DB".equals(type) && !DB_FREQ_KEYS.contains(key)) {
            throw ApiException.badRequest("不支持的 DB 采集频率键: " + key + "（允许：" + DB_FREQ_KEYS + "）");
        }
        if (req.configValue() < 0 || req.configValue() > 86400) {
            throw ApiException.badRequest("configValue 必须为 0-86400 的整数");
        }
        if ("HOST".equals(type)) {
            require("host.manage", "HOST", req.scopeId());
        } else {
            require("db.manage", "DB", req.scopeId());
        }
        String agentId;
        if ("HOST".equals(type)) {
            Host host = agents.findHostById(req.scopeId());
            if (host == null) {
                throw ApiException.notFound("主机不存在: " + req.scopeId());
            }
            agentId = host.agentId();
        } else {
            DbInstance db = configs.findDb(req.scopeId());
            if (db == null) {
                throw ApiException.notFound("数据库监控对象不存在: " + req.scopeId());
            }
            Host host = agents.findHostById(db.hostId());
            agentId = host.agentId();
        }
        LocalDateTime now = times.now();
        long[] holder = new long[1];
        tx.executeWithoutResult(status -> {
            long version = configs.bumpConfigVersion(now);
            CollectConfigRow row = configs.findConfig(type, req.scopeId(), key);
            if (row == null) {
                configs.insertConfig(agentId, type, req.scopeId(), key, req.configValue(), version, now);
            } else if (row.configValue() != req.configValue()) {
                configs.updateConfigValue(row.id(), req.configValue(), version, now);
            }
            holder[0] = version;
        });
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("configVersion", holder[0]);
        resp.put("scopeType", type);
        resp.put("scopeId", req.scopeId());
        resp.put("configKey", key);
        resp.put("configValue", req.configValue());
        resp.put("serverTime", times.iso(now));
        auditSuccess("collect.config.update", type, req.scopeId(), detail("configKey", key,
            "configValue", req.configValue(), "configVersion", holder[0]));
        return resp;
    }

    // ------------------------------------------------------------------ samples / health / batches / probes

    /** 当前用户是否可读给定资源的监控数据（host.view/db.view 或对应 manage + 对象范围）。 */
    private boolean canReadResource(String resourceType, long resourceId) {
        if (permissions == null) {
            return true;
        }
        if ("HOST".equals(resourceType)) {
            return permissions.canAccess("host.view", "HOST", resourceId)
                || permissions.canAccess("host.manage", "HOST", resourceId);
        }
        if ("DB".equals(resourceType)) {
            return permissions.canAccess("db.view", "DB", resourceId)
                || permissions.canAccess("db.manage", "DB", resourceId);
        }
        // W4.4 fix: PROCESS 样本/采集健康同样受对象范围约束（此前恒 false，导致进程趋势永不可见）。
        if ("PROCESS".equals(resourceType)) {
            return permissions.canAccess("host.view", "PROCESS", resourceId)
                || permissions.canAccess("host.manage", "PROCESS", resourceId);
        }
        return false;
    }

    public Map<String, Object> listSamples(String resourceType, Long resourceId, String metric, String family,
                                            String status, String batchId, String sinceIso, Integer limit) {
        LocalDateTime since = null;
        if (sinceIso != null && !sinceIso.isBlank()) {
            try {
                since = times.toLocal(times.parseOffset(sinceIso.trim()));
            } catch (RuntimeException e) {
                throw ApiException.badRequest("since 必须是带偏移的 ISO-8601 时间");
            }
        }
        if (permissions != null) {
            if (resourceType != null && resourceId != null) {
                String rt = resourceType.trim().toUpperCase();
                if ("HOST".equals(rt)) {
                    requireViewOrManage("host.view", "host.manage", "HOST", resourceId);
                } else if ("DB".equals(rt)) {
                    requireViewOrManage("db.view", "db.manage", "DB", resourceId);
                } else {
                    require("host.view");
                }
            } else if (!permissions.has("host.view") && !permissions.has("db.view")
                && !permissions.has("host.manage") && !permissions.has("db.manage")) {
                permissions.require("host.view");
            }
        }
        List<Map<String, Object>> items = new ArrayList<>();
        for (var s : ingest.listSamples(resourceType, resourceId, metric, family, status, batchId, since, limit)) {
            if (!canReadResource(s.resourceType(), s.resourceId())) {
                continue;
            }
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", s.id());
            m.put("agentId", s.agentId());
            m.put("batchId", s.batchId());
            m.put("resourceType", s.resourceType());
            m.put("resourceId", s.resourceId());
            m.put("family", s.metricFamily());
            m.put("metric", s.metric());
            m.put("value", s.value());
            m.put("valueText", s.valueText());
            m.put("unit", s.unit());
            m.put("status", s.status());
            m.put("error", s.errorText());
            m.put("collectedAt", times.iso(s.collectedAt()));
            m.put("receivedAt", times.iso(s.receivedAt()));
            m.put("late", s.lateFlag() == 1);
            m.put("lateFlag", s.lateFlag());
            items.add(m);
        }
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("items", items);
        resp.put("total", items.size());
        return resp;
    }

    public Map<String, Object> listHealth(String resourceType, Long resourceId) {
        if (permissions != null) {
            if (resourceType != null && resourceId != null) {
                String rt = resourceType.trim().toUpperCase();
                if ("HOST".equals(rt)) {
                    requireViewOrManage("host.view", "host.manage", "HOST", resourceId);
                } else if ("DB".equals(rt)) {
                    requireViewOrManage("db.view", "db.manage", "DB", resourceId);
                } else {
                    require("host.view");
                }
            } else if (!permissions.has("host.view") && !permissions.has("db.view")
                && !permissions.has("host.manage") && !permissions.has("db.manage")) {
                permissions.require("host.view");
            }
        }
        List<Map<String, Object>> items = new ArrayList<>();
        for (var h : ingest.listHealth(resourceType, resourceId)) {
            if (!canReadResource(h.resourceType(), h.resourceId())) {
                continue;
            }
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", h.id());
            m.put("agentId", h.agentId());
            m.put("resourceType", h.resourceType());
            m.put("resourceId", h.resourceId());
            m.put("family", h.metricFamily());
            m.put("lastSuccessAt", times.iso(h.lastSuccessAt()));
            m.put("lastAttemptAt", times.iso(h.lastAttemptAt()));
            m.put("lastError", h.lastError());
            m.put("consecutiveFailures", h.consecutiveFailures());
            m.put("delayMs", h.delayMs());
            m.put("updatedAt", times.iso(h.updatedAt()));
            items.add(m);
        }
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("items", items);
        resp.put("total", items.size());
        return resp;
    }

    public Map<String, Object> listBatches(Integer limit) {
        if (permissions != null) {
            if (!permissions.has("host.view") && !permissions.has("db.view") && !permissions.has("host.manage")
                && !permissions.has("db.manage") && !permissions.has("audit.view")) {
                permissions.require("host.view");
            }
        }
        Set<String> visibleAgents = permissions == null ? null : permissions.visibleAgentIds();
        int n = limit == null ? 50 : Math.max(1, Math.min(limit, 500));
        List<Map<String, Object>> items = new ArrayList<>();
        for (var b : ingest.listBatches(n)) {
            if (visibleAgents != null && !visibleAgents.contains(b.agentId())) {
                continue;
            }
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", b.id());
            m.put("agentId", b.agentId());
            m.put("batchId", b.batchId());
            m.put("collectedAt", times.iso(b.collectedAt()));
            m.put("receivedAt", times.iso(b.receivedAt()));
            m.put("status", b.status());
            m.put("configVersion", b.configVersion());
            m.put("sampleCount", b.sampleCount());
            m.put("errorCount", b.errorCount());
            m.put("noDataCount", b.noDataCount());
            m.put("duplicateCount", b.duplicateCount());
            m.put("lastDuplicateAt", times.iso(b.lastDuplicateAt()));
            m.put("errorText", b.errorText());
            m.put("processMs", b.processMs());
            m.put("late", b.lateFlag() == 1);
            m.put("lateFlag", b.lateFlag());
            m.put("ingestDelayMs", b.ingestDelayMs());
            m.put("ingestMode", b.ingestMode());
            m.put("alertSkipped", b.alertSkipped() == 1);
            items.add(m);
        }
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("items", items);
        resp.put("total", items.size());
        return resp;
    }

    public Map<String, Object> getProbe(String probeId) {
        var p = probes.find(probeId);
        if (p == null) {
            throw ApiException.notFound("探针不存在: " + probeId);
        }
        if (permissions != null) {
            if (p.dbInstanceId() != null) {
                requireViewOrManage("db.view", "db.manage", "DB", p.dbInstanceId());
            } else {
                // W1 审批整改（P1）：ad-hoc 探针不属于任何 DB 实例，必须按目标 Agent 所属主机做对象范围校验，
                // 不能再仅凭“有 host.manage/db.manage 权限点”就允许读取任意 ad-hoc 探针（IDOR）。
                permissions.require("db.manage");
                AgentNode probeAgent = agents.findAgentByAgentId(p.agentId());
                Host probeHost = probeAgent == null ? null : agents.findHostByAgentId(probeAgent.agentId());
                if (probeHost != null) {
                    permissions.require("db.manage", "HOST", probeHost.id());
                } else if (!permissions.isSuperAdmin()) {
                    throw ApiException.forbidden("FORBIDDEN", "无法确认 ad-hoc 探针所属主机范围");
                }
            }
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("probeId", p.probeId());
        m.put("agentId", p.agentId());
        m.put("dbInstanceId", p.dbInstanceId());
        m.put("host", p.host());
        m.put("port", p.port());
        m.put("username", p.username());
        m.put("instanceName", p.instanceName());
        m.put("status", p.status());
        m.put("success", Boolean.TRUE.equals(p.resultOk()));
        m.put("agentReportedSuccess", p.resultOk());
        m.put("message", p.resultMessage());
        m.put("latencyMs", p.resultLatencyMs());
        m.put("createdAt", times.iso(p.createdAt()));
        m.put("expiresAt", times.iso(p.expiresAt()));
        m.put("claimedAt", times.iso(p.claimedAt()));
        m.put("finishedAt", times.iso(p.finishedAt()));
        return m;
    }

    private static String blankToDefault(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value.trim();
    }

    private static String trimOrNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }
}
