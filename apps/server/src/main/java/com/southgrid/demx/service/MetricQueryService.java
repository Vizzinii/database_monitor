package com.southgrid.demx.service;

import com.southgrid.demx.common.ApiException;
import com.southgrid.demx.common.TimeService;
import com.southgrid.demx.model.MetricQueryDtos.MetricPoint;
import com.southgrid.demx.model.MetricQueryDtos.MetricQueryResponse;
import com.southgrid.demx.model.RollupDtos.RawSampleRow;
import com.southgrid.demx.model.RollupDtos.RollupRow;
import com.southgrid.demx.store.RollupStore;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.springframework.stereotype.Service;

/**
 * 时序查询服务（W1.3）：{@code GET /api/metrics/query} 的业务实现。
 *
 * <p>参数与语义：</p>
 * <ul>
 *   <li>resourceType 仅 HOST / DB；resourceId 必须为正整数；metric 必填（不限制指标目录，W1.4 新指标自动可查）。</li>
 *   <li>from / to：ISO-8601；带偏移则换算到平台时区，不带偏移按平台时区本地时间；半开区间 [from, to)。
 *       to 缺省为当前时间，from 缺省为 to 前 1 小时；要求 from &lt; to。</li>
 *   <li>step：auto（缺省）或显式 raw|5m|1h|12h；auto 由 {@link MetricQueryPolicy} 按跨度集中决策。</li>
 *   <li>raw：每原始样本一点，t=collectedAt；仅 OK 且有值的样本给出 avg/min/max/last，okCount=1，否则数值为 null；
 *       ERROR / NO_DATA 分别计入 errorCount / noDataCount；lastText 仅取 OK 非空文本。</li>
 *   <li>5m/1h/12h：读 METRIC_ROLLUP，桶起点范围 [floor(from, step), to)——包含覆盖 from 的那个桶
 *       （起点 &gt;= floor(from)），不包含起点 &gt;= to 的桶。t 为桶起点。</li>
 *   <li>资源不存在 → 404 NOT_FOUND；存在但无权限 → 调用 PermissionService.require 抛 403（并写拒绝审计）。
 *       权限点：HOST → host.view；DB → db.view。后台任务不经过本服务。</li>
 *   <li>点数超过 policy.maxPoints → 400 RANGE_TOO_LARGE（显式大跨度 raw/5m 需收窄范围）。</li>
 * </ul>
 */
@Service
public class MetricQueryService {
    public static final String STEP_AUTO = "auto";
    public static final String STEP_RAW = "raw";
    public static final String STEP_5M = "5m";
    public static final String STEP_1H = "1h";
    public static final String STEP_12H = "12h";
    private static final Set<String> STEPS = Set.of(STEP_AUTO, STEP_RAW, STEP_5M, STEP_1H, STEP_12H);
    /** 硬保护：即使显式请求也不接受超过 10 年的跨度（主要防 parse/运算异常与滥用）。 */
    private static final Duration MAX_QUERY_SPAN = Duration.ofDays(3660);

    private final RollupStore store;
    private final PermissionService permissions;
    private final TimeService times;
    private final MetricQueryPolicy policy;

    public MetricQueryService(RollupStore store, PermissionService permissions, TimeService times,
                              MetricQueryPolicy policy) {
        this.store = store;
        this.permissions = permissions;
        this.times = times;
        this.policy = policy;
    }

    /** 查询入口（Controller 直接调用；也便于单测）。 */
    public MetricQueryResponse query(String resourceType, Long resourceId, String metric, String fromIso,
                                     String toIso, String step) {
        String type = resourceType == null ? "" : resourceType.trim().toUpperCase(Locale.ROOT);
        if (!"HOST".equals(type) && !"DB".equals(type) && !"PROCESS".equals(type)) {
            throw ApiException.badRequest("resourceType 必须为 HOST、DB 或 PROCESS");
        }
        if (resourceId == null || resourceId <= 0) {
            throw ApiException.badRequest("resourceId 必填且必须为正整数");
        }
        if (metric == null || metric.isBlank()) {
            throw ApiException.badRequest("metric 必填");
        }
        String metricName = metric.trim();
        if (metricName.length() > 96) {
            throw ApiException.badRequest("metric 长度不能超过 96");
        }
        LocalDateTime to = parseTime("to", toIso);
        LocalDateTime from = parseTime("from", fromIso);
        if (to == null) {
            to = times.now();
        }
        if (from == null) {
            from = to.minusHours(1);
        }
        if (!from.isBefore(to)) {
            throw ApiException.badRequest("from 必须早于 to");
        }
        if (Duration.between(from, to).compareTo(MAX_QUERY_SPAN) > 0) {
            throw ApiException.badRequest("查询跨度不能超过 " + MAX_QUERY_SPAN.toDays() + " 天");
        }

        String requested = step == null || step.isBlank() ? STEP_AUTO : step.trim().toLowerCase(Locale.ROOT);
        if (!STEPS.contains(requested)) {
            throw ApiException.badRequest("step 仅支持 auto|raw|5m|1h|12h");
        }
        String actual = STEP_AUTO.equals(requested) ? policy.choose(Duration.between(from, to)) : requested;

        // 资源不存在 → 404；存在但越权 → PermissionService.require 抛 403 并写拒绝审计。
        if (!store.resourceExists(type, resourceId)) {
            throw ApiException.notFound("资源不存在: " + type + "/" + resourceId);
        }
        permissions.require("HOST".equals(type) ? "host.view" : ("DB".equals(type) ? "db.view" : "host.view"),
            type, resourceId);

        int maxPoints = Math.max(1, policy.getMaxPoints());
        List<MetricPoint> points = new ArrayList<>();
        if (STEP_RAW.equals(actual)) {
            List<RawSampleRow> rows = store.queryRaw(type, resourceId, metricName, from, to, maxPoints + 1);
            if (rows.size() > maxPoints) {
                throw tooMany(maxPoints);
            }
            for (RawSampleRow s : rows) {
                points.add(rawPoint(s));
            }
        } else {
            RollupGranularity g = RollupGranularity.fromCode(actual);
            LocalDateTime alignedFrom = g.bucketStart(from);
            List<RollupRow> rows = store.queryRollups(type, resourceId, metricName, actual, alignedFrom, to,
                maxPoints + 1);
            if (rows.size() > maxPoints) {
                throw tooMany(maxPoints);
            }
            for (RollupRow r : rows) {
                points.add(new MetricPoint(times.iso(r.bucketStart()), r.avg(), r.min(), r.max(), r.last(),
                    r.sampleCount(), r.okCount(), r.errorCount(), r.noDataCount(), r.lastText(), r.errorCount() > 0));
            }
        }
        return new MetricQueryResponse(type, resourceId, metricName, times.iso(from), times.iso(to), requested,
            actual, points, points.size());
    }

    private static ApiException tooMany(int maxPoints) {
        return ApiException.badRequest("RANGE_TOO_LARGE",
            "查询点数超过上限 " + maxPoints + "，请收窄时间范围或改用更大粒度");
    }

    private MetricPoint rawPoint(RawSampleRow s) {
        String status = s.status() == null ? "" : s.status().trim().toUpperCase(Locale.ROOT);
        boolean ok = "OK".equals(status);
        boolean numeric = ok && s.value() != null;
        Double v = numeric ? s.value() : null;
        int error = "ERROR".equals(status) ? 1 : 0;
        int noData = "NO_DATA".equals(status) ? 1 : 0;
        String text = ok && s.valueText() != null && !s.valueText().isBlank() ? s.valueText() : null;
        return new MetricPoint(times.iso(s.collectedAt()), v, v, v, v, 1, numeric ? 1 : 0, error, noData, text,
            error > 0);
    }

    /** 接受带偏移的 ISO-8601（如 2026-12-18T10:00:00+08:00 / ...Z），也接受不带偏移的平台本地时间。 */
    private LocalDateTime parseTime(String field, String iso) {
        if (iso == null || iso.isBlank()) {
            return null;
        }
        String text = iso.trim();
        try {
            return times.toLocal(OffsetDateTime.parse(text));
        } catch (DateTimeParseException offsetFailure) {
            try {
                return LocalDateTime.parse(text);
            } catch (DateTimeParseException localFailure) {
                throw ApiException.badRequest(field + " 必须是 ISO-8601 时间（带偏移如 2026-12-18T10:00:00+08:00，或平台本地时间）");
            }
        }
    }
}
