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
import com.southgrid.demx.model.Models.NetworkRequest;
import com.southgrid.demx.model.Models.CollectConfigRequest;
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

    public PlatformService(AgentStore agents, ConfigStore configs, IngestStore ingest, ProbeStore probes,
                           CryptoService crypto, TimeService times, AlertEngine alerts,
                           org.springframework.transaction.PlatformTransactionManager txManager) {
        this.agents = agents;
        this.configs = configs;
        this.ingest = ingest;
        this.probes = probes;
        this.crypto = crypto;
        this.times = times;
        this.alerts = alerts;
        this.tx = new TransactionTemplate(txManager);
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

    /** 某资源各指标最近一条样本（按 ID 倒序扫描，后到的同指标忽略）。返回 metric -> 样本摘要。 */
    public Map<String, Object> latestMetrics(String resourceType, long resourceId, int scanLimit) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (var s : ingest.listSamples(resourceType, resourceId, null, null, null, null, null, scanLimit)) {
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
        List<Map<String, Object>> items = new ArrayList<>();
        for (AgentNode a : agents.listAgents()) {
            items.add(agentMap(a));
        }
        return items;
    }

    public List<Map<String, Object>> listHosts() {
        List<Map<String, Object>> items = new ArrayList<>();
        for (Host h : agents.listHosts()) {
            items.add(hostMap(h));
        }
        return items;
    }

    public Map<String, Object> getHost(long id) {
        Host h = agents.findHostById(id);
        if (h == null) {
            throw ApiException.notFound("主机不存在: " + id);
        }
        return hostMap(h);
    }

    public Map<String, Object> updateHostNetwork(long id, NetworkRequest req) {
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
        return hostMap(agents.findHostById(id));
    }

    // ------------------------------------------------------------------ db instances

    public List<Map<String, Object>> listDbInstances(Long hostId) {
        List<DbInstance> list = hostId == null ? configs.listAllDbs() : configs.listDbsByHost(hostId);
        List<Map<String, Object>> items = new ArrayList<>();
        for (DbInstance d : list) {
            items.add(dbMap(d));
        }
        return items;
    }

    public Map<String, Object> getDbInstance(long id) {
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
        return getDbInstance(id);
    }

    public Map<String, Object> updateDbInstance(long id, DbInstanceRequest req) {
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
        return getDbInstance(id);
    }

    public Map<String, Object> deleteDbInstance(long id) {
        DbInstance db = configs.findDb(id);
        if (db == null) {
            throw ApiException.notFound("数据库监控对象不存在: " + id);
        }
        LocalDateTime now = times.now();
        tx.executeWithoutResult(status -> {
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
        return resp;
    }

    // ------------------------------------------------------------------ samples / health / batches / probes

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
        List<Map<String, Object>> items = new ArrayList<>();
        for (var s : ingest.listSamples(resourceType, resourceId, metric, family, status, batchId, since, limit)) {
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
            items.add(m);
        }
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("items", items);
        resp.put("total", items.size());
        return resp;
    }

    public Map<String, Object> listHealth(String resourceType, Long resourceId) {
        List<Map<String, Object>> items = new ArrayList<>();
        for (var h : ingest.listHealth(resourceType, resourceId)) {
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
        int n = limit == null ? 50 : Math.max(1, Math.min(limit, 500));
        List<Map<String, Object>> items = new ArrayList<>();
        for (var b : ingest.listBatches(n)) {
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
