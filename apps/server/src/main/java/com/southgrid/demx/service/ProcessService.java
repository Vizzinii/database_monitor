package com.southgrid.demx.service;

import com.southgrid.demx.common.ApiException;
import com.southgrid.demx.common.TimeService;
import com.southgrid.demx.model.Models.Host;
import com.southgrid.demx.model.W2Models.ProcessDef;
import com.southgrid.demx.model.W2Models.ProcessRequest;
import com.southgrid.demx.store.AgentStore;
import com.southgrid.demx.store.ConfigStore;
import com.southgrid.demx.store.ProcessStore;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Service;
import org.springframework.context.annotation.Lazy;

/** W2.4 进程监控：受管进程定义 CRUD、列表/详情、状态与最新指标。只读监控，不提供启停。 */
@Service
public class ProcessService {
    private static final Set<String> MATCH_TYPES = Set.of("NAME", "COMMAND", "PID");
    private final ProcessStore store;
    private final AgentStore agents;
    private final PlatformService platform;
    private final AlertEngine alerts;
    private final PermissionService permissions;
    private final AuditService audit;
    private final TimeService times;
    private final ConfigStore configs;
    private AlertPlatformService alertPlatform;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setAlertPlatform(AlertPlatformService alertPlatform) {
        this.alertPlatform = alertPlatform;
    }

    public ProcessService(ProcessStore store, AgentStore agents, @Lazy PlatformService platform, AlertEngine alerts,
                          PermissionService permissions, AuditService audit, TimeService times, ConfigStore configs) {
        this.store = store;
        this.agents = agents;
        this.platform = platform;
        this.alerts = alerts;
        this.permissions = permissions;
        this.audit = audit;
        this.times = times;
        this.configs = configs;
    }

    public List<Map<String, Object>> list(Long hostId) {
        permissions.require("host.view");
        Set<Long> visible = permissions.visibleProcessIds();
        List<Map<String, Object>> out = new ArrayList<>();
        for (ProcessDef p : store.list(hostId)) {
            if (visible != null && !visible.contains(p.id())) {
                continue;
            }
            out.add(map(p, false));
        }
        return out;
    }

    public Map<String, Object> get(long id) {
        ProcessDef p = store.find(id);
        if (p == null) {
            throw ApiException.notFound("受管进程不存在: " + id);
        }
        permissions.require("host.view", "HOST", p.hostId());
        return map(p, true);
    }

    public Map<String, Object> create(ProcessRequest req) {
        if (req == null) {
            throw ApiException.badRequest("请求体不能为空");
        }
        Host host = requireHostForManage(req.hostId());
        Valid v = validate(req, null, host.id());
        LocalDateTime now = times.now();
        long id = store.nextId();
        ProcessDef saved = new ProcessDef(id, host.id(), v.name, v.matchType, v.matchValue, v.argsFilter,
            v.description, v.enabled, v.collectFreq, permissions.currentUserId() > 0 ? permissions.currentUserId() : null,
            now, now);
        store.insert(saved);
        configs.bumpConfigVersion(now);
        audit("process.create", id, host.id(), saved);
        return get(id);
    }

    public Map<String, Object> update(long id, ProcessRequest req) {
        if (req == null) {
            throw ApiException.badRequest("请求体不能为空");
        }
        ProcessDef existing = store.find(id);
        if (existing == null) {
            throw ApiException.notFound("受管进程不存在: " + id);
        }
        permissions.require("host.manage", "HOST", existing.hostId());
        if (req.hostId() != null && req.hostId() != existing.hostId()) {
            throw ApiException.badRequest("不允许修改进程所属主机；请在目标主机下重新创建");
        }
        Valid v = validate(req, existing, existing.hostId());
        ProcessDef saved = new ProcessDef(existing.id(), existing.hostId(), v.name, v.matchType, v.matchValue,
            v.argsFilter, v.description, v.enabled, v.collectFreq, existing.createdBy(), existing.createdAt(),
            times.now());
        store.update(saved);
        configs.bumpConfigVersion(times.now());
        audit("process.update", id, existing.hostId(), saved);
        return get(id);
    }

    public Map<String, Object> delete(long id) {
        ProcessDef existing = store.find(id);
        if (existing == null) {
            throw ApiException.notFound("受管进程不存在: " + id);
        }
        permissions.require("host.manage", "HOST", existing.hostId());
        store.delete(id);
        configs.bumpConfigVersion(times.now());
        if (alertPlatform != null) {
            alertPlatform.handleResourceDeleted("PROCESS", id);
        }
        alerts.resolveActiveEventsForDeletedResource("PROCESS", id, "受管进程已删除，活动告警关闭");
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("deleted", true);
        m.put("id", id);
        audit("process.delete", id, existing.hostId(), existing);
        return m;
    }

    /** 内部：主机删除前清理该主机下的受管进程及其活动事件；调用方已校验 host.manage。 */
    public int deleteByHost(long hostId) {
        int n = 0;
        for (Long pid : store.idsByHost(hostId)) {
            if (alertPlatform != null) {
                alertPlatform.handleResourceDeleted("PROCESS", pid);
            }
            alerts.resolveActiveEventsForDeletedResource("PROCESS", pid, "所属主机已删除，活动告警关闭");
            n += store.delete(pid);
        }
        return n;
    }

    private Host requireHostForManage(long hostId) {
        if (hostId <= 0) {
            throw ApiException.badRequest("hostId 必填");
        }
        Host host = agents.findHostById(hostId);
        if (host == null) {
            throw ApiException.notFound("主机不存在: " + hostId);
        }
        permissions.require("host.manage", "HOST", hostId);
        return host;
    }

    private static final class Valid {
        String name, matchType, matchValue, argsFilter, description;
        boolean enabled;
        int collectFreq;
    }

    private Valid validate(ProcessRequest req, ProcessDef existing, long hostId) {
        Valid v = new Valid();
        String name = req.name() == null ? (existing == null ? null : existing.name()) : req.name().trim();
        if (name == null || name.isBlank()) {
            throw ApiException.badRequest("name 必填");
        }
        if (name.length() > 128) {
            throw ApiException.badRequest("name 不能超过 128 字符");
        }
        String matchType = req.matchType() == null ? (existing == null ? "NAME" : existing.matchType())
            : req.matchType().trim().toUpperCase(Locale.ROOT);
        if (!MATCH_TYPES.contains(matchType)) {
            throw ApiException.badRequest("matchType 必须为 NAME、COMMAND 或 PID");
        }
        String matchValue = req.matchValue() == null ? (existing == null ? null : existing.matchValue())
            : req.matchValue().trim();
        if (matchValue == null || matchValue.isBlank() || matchValue.length() > 500) {
            throw ApiException.badRequest("matchValue 必填且不超过 500 字符");
        }
        if ("PID".equals(matchType)) {
            try {
                if (Long.parseLong(matchValue) <= 0) {
                    throw new NumberFormatException();
                }
            } catch (NumberFormatException e) {
                throw ApiException.badRequest("PID 匹配时 matchValue 必须为正整数");
            }
        }
        String args = req.argsFilter() == null ? (existing == null ? null : existing.argsFilter()) : req.argsFilter().trim();
        if (args != null && args.isEmpty()) {
            args = null;
        }
        if (args != null && args.length() > 500) {
            throw ApiException.badRequest("argsFilter 不能超过 500 字符");
        }
        String desc = req.description() == null ? (existing == null ? null : existing.description())
            : req.description().trim();
        if (desc != null && desc.isEmpty()) {
            desc = null;
        }
        if (desc != null && desc.length() > 500) {
            throw ApiException.badRequest("description 不能超过 500 字符");
        }
        boolean enabled = req.enabled() == null ? (existing == null || existing.enabled()) : req.enabled();
        int freq = req.collectFreq() == null ? (existing == null ? 30 : existing.collectFreq()) : req.collectFreq();
        if (freq < 5 || freq > 3600) {
            throw ApiException.badRequest("collectFreq 必须在 5-3600 秒之间");
        }
        // name 在主机内唯一（DB 唯一索引兜底；提前给出清晰 409）
        ProcessDef sameName = store.findByHostAndName(hostId, name);
        if (sameName != null && (existing == null || sameName.id() != existing.id())) {
            throw ApiException.conflict("PROCESS_NAME_CONFLICT", "该主机下已存在同名受管进程: " + name);
        }
        v.name = name;
        v.matchType = matchType;
        v.matchValue = matchValue;
        v.argsFilter = args;
        v.description = desc;
        v.enabled = enabled;
        v.collectFreq = freq;
        return v;
    }

    private void audit(String action, long id, long hostId, ProcessDef p) {
        if (audit != null) {
            Map<String, Object> d = new LinkedHashMap<>();
            d.put("hostId", hostId);
            d.put("name", p.name());
            d.put("matchType", p.matchType());
            d.put("matchValue", p.matchValue());
            d.put("enabled", p.enabled());
            d.put("collectFreq", p.collectFreq());
            audit.success(action, "PROCESS", id, d);
        }
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> map(ProcessDef p, boolean detail) {
        Host host = agents.findHostById(p.hostId());
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", p.id());
        m.put("hostId", p.hostId());
        m.put("hostName", host == null ? null : host.name());
        m.put("name", p.name());
        m.put("matchType", p.matchType());
        m.put("matchValue", p.matchValue());
        m.put("argsFilter", p.argsFilter());
        m.put("description", p.description());
        m.put("enabled", p.enabled());
        m.put("collectFreq", p.collectFreq());
        m.put("createdAt", times.iso(p.createdAt()));
        m.put("updatedAt", times.iso(p.updatedAt()));
        boolean hostOnline = host != null && "ONLINE".equals(host.status());
        Map<String, Object> latest = hostOnline ? platform.latestMetrics("PROCESS", p.id(), 200) : Map.of();
        m.put("latest", latest);
        String status = "UNKNOWN";
        if (hostOnline) {
            Object ex = latest.get("process.exists");
            if (ex instanceof Map<?, ?> em) {
                Object value = em.get("value");
                Object sampleStatus = em.get("status");
                if ("OK".equals(sampleStatus) && value instanceof Number n) {
                    status = n.doubleValue() == 1.0 ? "RUNNING" : "NOT_RUNNING";
                }
            }
        }
        m.put("status", status);
        m.put("hostStatus", host == null ? "UNKNOWN" : host.status());
        m.put("activeAlerts", alerts.countActive("PROCESS", p.id()));
        return m;
    }
}
