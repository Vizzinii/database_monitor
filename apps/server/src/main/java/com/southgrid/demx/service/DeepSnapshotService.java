package com.southgrid.demx.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.southgrid.demx.common.ApiException;
import com.southgrid.demx.common.TimeService;
import com.southgrid.demx.common.TimeWindow;
import com.southgrid.demx.config.DemxProperties;
import com.southgrid.demx.model.Models.AgentNode;
import com.southgrid.demx.model.Models.DbInstance;
import com.southgrid.demx.model.Models.Host;
import com.southgrid.demx.model.W2Models.DeepSnapshotBatch;
import com.southgrid.demx.model.W2Models.DeepSnapshotRequest;
import com.southgrid.demx.store.AgentStore;
import com.southgrid.demx.store.ConfigStore;
import com.southgrid.demx.store.DeepSnapshotStore;
import com.southgrid.demx.store.DeepSnapshotStore.SnapshotRow;
import java.time.LocalDateTime;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * W2.7 数据库深度监控：接受 Agent 上报的结构化快照（SQL_STAT/SQL_DETAIL/INI/INSTANCE_LOG/BACKUP/JOB），
 * 提供按实例/类型的查询与页面对照。空结果不写 0 假数据：STATUS=OK + 空数组表示查询成功但当前无记录。
 */
@Service
public class DeepSnapshotService {
    private static final Logger log = LoggerFactory.getLogger(DeepSnapshotService.class);
    public static final Set<String> KINDS = Set.of("SQL_STAT", "SQL_DETAIL", "INI", "INSTANCE_LOG", "BACKUP", "JOB");
    public static final Map<String, Integer> MAX_ROWS = Map.of("SQL_STAT", 100, "SQL_DETAIL", 100, "INI", 1200,
        "INSTANCE_LOG", 300, "BACKUP", 200, "JOB", 100);
    /** R3.4：单批深度快照总估算字节上限 16MB。 */
    static final long MAX_BATCH_BYTES = 16L * 1024 * 1024;

    private final DeepSnapshotStore store;
    private final ConfigStore configs;
    private final AgentStore agents;
    private final PermissionService permissions;
    private final ObjectMapper json;
    private final TimeService times;
    private final DemxProperties props;
    private final TransactionTemplate tx;

    public DeepSnapshotService(DeepSnapshotStore store, ConfigStore configs, AgentStore agents,
                               PermissionService permissions, ObjectMapper json, TimeService times,
                               DemxProperties props,
                               org.springframework.transaction.PlatformTransactionManager txManager) {
        this.store = store;
        this.configs = configs;
        this.agents = agents;
        this.permissions = permissions;
        this.json = json;
        this.times = times;
        this.props = props;
        this.tx = new TransactionTemplate(txManager);
    }

    /** Agent 上报入口（X-Agent-Id/Key 鉴权后调用）：只允许本 Agent 所属主机的数据库实例。 */
    public Map<String, Object> acceptFromAgent(AgentNode agent, DeepSnapshotBatch batch) {
        Host host = agents.findHostByAgentId(agent.agentId());
        if (host == null) {
            throw ApiException.badRequest("INVALID_RESOURCE", "Agent 没有对应主机记录");
        }
        if (batch == null || batch.snapshots() == null || batch.snapshots().isEmpty()) {
            return Map.of("accepted", 0);
        }
        if (batch.snapshots().size() > 60) {
            throw ApiException.badRequest("快照数量超过单批上限 60");
        }
        // R3.4：写库前先做单批总估算字节上限校验（与事务内统计保持一致；超限整批拒绝，不留半批写入）。
        long estimatedBytes = 0L;
        for (DeepSnapshotRequest s : batch.snapshots()) {
            if (s == null) {
                continue;
            }
            List<Map<String, Object>> rows = s.rows() == null ? List.of() : s.rows();
            if ("ERROR".equalsIgnoreCase(s.status() == null ? "OK" : s.status().trim())) {
                rows = List.of();
            }
            try {
                estimatedBytes += json.writeValueAsString(rows)
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
            } catch (Exception ignored) {
                // 序列化错误留给事务内主路径给出明确 400
            }
            if (estimatedBytes > MAX_BATCH_BYTES) {
                throw ApiException.badRequest("SNAPSHOT_BATCH_TOO_LARGE", "单批深度快照总大小超过上限 16MB");
            }
        }
        Set<Long> dbIds = new java.util.HashSet<>();
        for (DbInstance d : configs.listDbsByHost(host.id())) {
            dbIds.add(d.id());
        }
        LocalDateTime now = times.now();
        int[] acceptedBox = {0};
        long[] totalBytes = {0L};
        // P1-6：整批在一个事务里校验+入库；任一条非法 → 整批回滚（不会半批落库后返回 400）。
        tx.executeWithoutResult(txStatus -> {
        for (DeepSnapshotRequest s : batch.snapshots()) {
            if (s == null || s.dbInstanceId() == null) {
                throw ApiException.badRequest("dbInstanceId 必填");
            }
            if (!dbIds.contains(s.dbInstanceId())) {
                throw ApiException.badRequest("INVALID_RESOURCE", "DB 资源不属于本 Agent: " + s.dbInstanceId());
            }
            String kind = s.kind() == null ? "" : s.kind().trim().toUpperCase(Locale.ROOT);
            if (!KINDS.contains(kind)) {
                throw ApiException.badRequest("未知快照类型: " + kind);
            }
            String status = s.status() == null ? "OK" : s.status().trim().toUpperCase(Locale.ROOT);
            if (!"OK".equals(status) && !"ERROR".equals(status)) {
                throw ApiException.badRequest("status 必须为 OK 或 ERROR");
            }
            List<Map<String, Object>> rows = s.rows() == null ? List.of() : s.rows();
            if ("ERROR".equals(status)) {
                rows = List.of();
                if (s.error() == null || s.error().isBlank()) {
                    throw ApiException.badRequest("ERROR 快照必须带 error 文本");
                }
            }
            if (rows.size() > MAX_ROWS.get(kind)) {
                rows = new ArrayList<>(rows.subList(0, MAX_ROWS.get(kind)));
            }
            LocalDateTime collectedAt;
            OffsetDateTime collectedOffset;
            try {
                collectedOffset = times.parseOffset(s.collectedAt() == null ? "" : s.collectedAt().trim());
                collectedAt = times.toLocal(collectedOffset);
            } catch (RuntimeException e) {
                throw ApiException.badRequest("collectedAt 缺失或不是合法 ISO-8601 带偏移时间");
            }
            // P1-6：时钟偏差校验，未来时间戳/过期时间戳不能入库（否则 latest() 永久被钉死）。
            if (!TimeWindow.within(collectedOffset, Instant.now(), props.getAgent().getMaxClockSkewSec())) {
                throw ApiException.badRequest("TIME_OUT_OF_WINDOW",
                    "快照 collectedAt 与平台时间偏差超过允许窗口 " + props.getAgent().getMaxClockSkewSec() + "s");
            }
            String data;
            try {
                data = json.writeValueAsString(rows);
            } catch (Exception e) {
                throw ApiException.badRequest("rows 无法序列化");
            }
            if (data.length() > 4_000_000) {
                throw ApiException.badRequest("单条快照数据过大（>4MB）");
            }
            totalBytes[0] += data.getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
            if (totalBytes[0] > MAX_BATCH_BYTES) {
                throw ApiException.badRequest("SNAPSHOT_BATCH_TOO_LARGE", "单批深度快照总大小超过上限 16MB");
            }
            String errorText = s.error() == null ? null : (s.error().length() > 1900 ? s.error().substring(0, 1900)
                : s.error());
            store.insert(store.nextId(), s.dbInstanceId(), kind, collectedAt, status, rows.size(), data, errorText,
                now);
            acceptedBox[0]++;
        }
        });
        int accepted = acceptedBox[0];
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("accepted", accepted);
        out.put("serverTime", times.iso(now));
        return out;
    }

    private void requireDb(String permission, long dbId) {
        if (configs.findDb(dbId) == null) {
            throw ApiException.notFound("数据库监控对象不存在: " + dbId);
        }
        permissions.require(permission, "DB", dbId);
    }

    public Map<String, Object> latest(long dbId, String kind) {
        String k = kind == null ? "" : kind.trim().toUpperCase(Locale.ROOT);
        if (!KINDS.contains(k)) {
            throw ApiException.badRequest("kind 必须为 " + KINDS);
        }
        requireDb("db.view", dbId);
        SnapshotRow s = store.latest(dbId, k);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("dbInstanceId", dbId);
        out.put("kind", k);
        if (s == null) {
            out.put("hasData", false);
            out.put("status", null);
            out.put("rows", List.of());
            out.put("rowCount", 0);
            out.put("collectedAt", null);
            out.put("error", null);
            out.put("message", "尚未收到该类型的快照（无数据，不显示 0）");
            return out;
        }
        out.put("hasData", true);
        out.put("id", s.id());
        out.put("status", s.status());
        out.put("rowCount", s.rowCount());
        out.put("collectedAt", times.iso(s.collectedAt()));
        out.put("error", s.errorText());
        out.put("rows", parseRows(s.dataJson()));
        return out;
    }

    public List<Map<String, Object>> summarize(long dbId) {
        requireDb("db.view", dbId);
        List<Map<String, Object>> out = new ArrayList<>();
        for (String kind : List.of("SQL_STAT", "SQL_DETAIL", "INI", "INSTANCE_LOG", "BACKUP", "JOB")) {
            // R3.4：summarize 只用元信息，不再 SELECT DATA_JSON CLOB。
            SnapshotRow s = store.latestMeta(dbId, kind);
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("kind", kind);
            m.put("hasData", s != null);
            if (s != null) {
                m.put("status", s.status());
                m.put("rowCount", s.rowCount());
                m.put("collectedAt", times.iso(s.collectedAt()));
                m.put("error", s.errorText());
            }
            out.add(m);
        }
        return out;
    }

    public List<Map<String, Object>> history(long dbId, String kind, int limit) {
        requireDb("db.view", dbId);
        String k = kind == null || kind.isBlank() ? null : kind.trim().toUpperCase(Locale.ROOT);
        if (k != null && !KINDS.contains(k)) {
            throw ApiException.badRequest("kind 必须为 " + KINDS);
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (SnapshotRow s : store.historyMeta(dbId, k, limit)) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", s.id());
            m.put("kind", s.kind());
            m.put("status", s.status());
            m.put("rowCount", s.rowCount());
            m.put("collectedAt", times.iso(s.collectedAt()));
            m.put("error", s.errorText());
            out.add(m);
        }
        return out;
    }

    private List<Map<String, Object>> parseRows(String dataJson) {
        try {
            return json.readValue(dataJson, new TypeReference<List<Map<String, Object>>>() { });
        } catch (Exception e) {
            return List.of();
        }
    }

    /** 保留期清理（由 W2Scheduler 以租约调用）。 */
    public int purge(int retentionDays, int batch) {
        int total = 0;
        LocalDateTime cutoff = times.now().minusDays(Math.max(1, retentionDays));
        for (int i = 0; i < 20; i++) {
            int n = store.deleteOlderThan(cutoff, Math.max(1, batch));
            total += n;
            if (n < batch) {
                break;
            }
        }
        return total;
    }

    /** 数据库实例删除时清理其深度快照（调用方在删除事务内，已校验 db.manage）。 */
    public int deleteForDb(long dbInstanceId) {
        return store.deleteByDbInstance(dbInstanceId);
    }
}