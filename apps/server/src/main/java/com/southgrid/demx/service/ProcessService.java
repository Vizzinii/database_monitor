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
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Service;
import org.springframework.context.annotation.Lazy;
import org.springframework.transaction.support.TransactionTemplate;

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
    /** W2 二审尾项：删除 PROCESS 时清理资源组成员关系与角色资源直授（同 PlatformService 的 HOST/DB 口径）。 */
    private ResourceGroupService resourceGroups;
    private final TransactionTemplate tx;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setAlertPlatform(AlertPlatformService alertPlatform) {
        this.alertPlatform = alertPlatform;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setResourceGroups(ResourceGroupService resourceGroups) {
        this.resourceGroups = resourceGroups;
    }

    public ProcessService(ProcessStore store, AgentStore agents, @Lazy PlatformService platform, AlertEngine alerts,
                          PermissionService permissions, AuditService audit, TimeService times, ConfigStore configs,
                          org.springframework.transaction.PlatformTransactionManager txManager) {
        this.store = store;
        this.agents = agents;
        this.platform = platform;
        this.alerts = alerts;
        this.permissions = permissions;
        this.audit = audit;
        this.times = times;
        this.configs = configs;
        this.tx = new TransactionTemplate(txManager);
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
        // W2 审批整改 P1-3：与 list()/visibleProcessIds() 同一口径 —— 直接 PROCESS 授权或主机授权都可见。
        permissions.require("host.view", "PROCESS", id);
        return map(p, true);
    }

    public Map<String, Object> create(ProcessRequest req) {
        if (req == null) {
            throw ApiException.badRequest("请求体不能为空");
        }
        if (req.hostId() == null) {
            throw ApiException.badRequest("hostId 必填");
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
        // W2 审批整改 P1-2：删除 + 告警配置/事件级联清理放在同一事务；中途异常整体回滚，不留半删除状态。
        tx.executeWithoutResult(status -> {
            store.delete(id);
            configs.bumpConfigVersion(times.now());
            if (alertPlatform != null) {
                alertPlatform.handleResourceDeleted("PROCESS", id);
            }
            if (resourceGroups != null) {
                resourceGroups.removeResourceReferencesOnDelete("PROCESS", id);
            }
            alerts.resolveActiveEventsForDeletedResource("PROCESS", id, "受管进程已删除，活动告警关闭");
        });
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("deleted", true);
        m.put("id", id);
        audit("process.delete", id, existing.hostId(), existing);
        return m;
    }

    /**
     * 内部：主机删除前清理该主机下的受管进程及其活动事件；调用方已校验 host.manage。
     * R2.1：必须两阶段 —— 第一轮对全部 pid 先锁规则+停用配置规则+清成员，第二轮才锁事件+删进程；
     * 单轮内“规则→事件→下一个 pid 规则”的交叉顺序会与并发 evaluate 形成 AB-BA。
     */
    public int deleteByHost(long hostId) {
        List<Long> pids = store.idsByHost(hostId);
        for (Long pid : pids) {
            if (alertPlatform != null) {
                alertPlatform.handleResourceDeleted("PROCESS", pid);
            }
            if (resourceGroups != null) {
                resourceGroups.removeResourceReferencesOnDelete("PROCESS", pid);
            }
        }
        int n = 0;
        for (Long pid : pids) {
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
        // W2 审批整改 P1-5：进程状态必须基于新鲜样本（process_invalid_time，默认 300s）。
        // 停用进程/主机在线但样本过期 → UNKNOWN，不能永远显示旧的 RUNNING。
        int invalidSec = Math.max(10, configs.systemConfigInt("process_invalid_time", 300));
        Long ageSec = latestAgeSec(latest);
        boolean stale = hostOnline && (ageSec == null || ageSec > invalidSec);
        if (stale) {
            latest = Map.of();
        }
        m.put("latest", latest);
        m.put("stale", stale);
        m.put("dataAgeSec", ageSec);
        m.put("invalidTimeSec", invalidSec);
        String status = "UNKNOWN";
        if (hostOnline && !stale) {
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

    private Long latestAgeSec(Map<String, Object> latest) {
        LocalDateTime newest = null;
        for (Object v : latest.values()) {
            if (v instanceof Map<?, ?> sm && sm.get("collectedAt") instanceof String iso) {
                try {
                    LocalDateTime at = times.toLocal(times.parseOffset(iso));
                    if (newest == null || at.isAfter(newest)) {
                        newest = at;
                    }
                } catch (RuntimeException ignored) {
                    // 无法解析的时间忽略
                }
            }
        }
        return newest == null ? null : Math.max(0, Duration.between(newest, times.now()).getSeconds());
    }
}
