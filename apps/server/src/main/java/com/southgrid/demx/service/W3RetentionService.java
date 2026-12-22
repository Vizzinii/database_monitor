package com.southgrid.demx.service;

import com.southgrid.demx.common.TimeService;
import com.southgrid.demx.config.DemxProperties;
import com.southgrid.demx.store.InspectStore;
import com.southgrid.demx.store.OpsStore;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * W4.6（W3-KI-06）保留期清理：custom_run / inspect_run+INSPECT_RESULT+REPORT_FILE(+物理报告文件) / batch_run。
 * <p>原则：只删已过期且已结束的记录；小批量、幂等、可由定时任务重复调用；RUNNING 永不删；
 * 物理文件只删 dataDir/reports 下与 REPORT_FILE 元数据完全吻合的 inspection-<id>.html，
 * 路径穿越/符号链接/其它文件一律跳过并计数，不误删非平台文件。审计记录操作人 system。</p>
 */
@Service
public class W3RetentionService {
    private static final Logger log = LoggerFactory.getLogger(W3RetentionService.class);
    public static final int CUSTOM_RUN_BATCH = 500;
    public static final int INSPECT_BATCH = 100;
    public static final int BATCH_RUN_BATCH = 200;
    /** 每个 tick 每种记录最多清理的批次数（有界工作量，避免长事务/长 tick）。 */
    public static final int MAX_BATCHES = 5;
    private static final String INSPECT_OWNER = "INSPECT_RUN";

    private final InspectStore inspectStore;
    private final OpsStore ops;
    private final SystemConfigProxy systemConfig;
    private final AuditService audit;
    private final TimeService times;
    private final DemxProperties props;

    public W3RetentionService(InspectStore inspectStore, OpsStore ops, SystemConfigProxy systemConfig,
                             AuditService audit, TimeService times, DemxProperties props) {
        this.inspectStore = inspectStore;
        this.ops = ops;
        this.systemConfig = systemConfig;
        this.audit = audit;
        this.times = times;
        this.props = props;
    }

    /** 执行一轮自定义监控结果 / 巡检 / 批量运行 / 报告清理，返回可重算的计数。 */
    public Map<String, Object> purge(LocalDateTime now) {
        int customDays = Math.max(1, systemConfig.getInt("custom_run_retention_days", 90));
        int inspectDays = Math.max(1, systemConfig.getInt("inspect_retention_days", 90));
        int batchDays = Math.max(1, systemConfig.getInt("batch_run_retention_days", 90));

        int customRuns = 0;
        for (int i = 0; i < MAX_BATCHES; i++) {
            int n = ops.deleteCustomRunsBefore(now.minusDays(customDays), CUSTOM_RUN_BATCH);
            customRuns += n;
            if (n < CUSTOM_RUN_BATCH) {
                break;
            }
        }

        InspectStats ins = purgeInspect(now.minusDays(inspectDays));

        int batchRuns = 0;
        for (int i = 0; i < MAX_BATCHES; i++) {
            int n = ops.deleteExpiredBatchRuns(now.minusDays(batchDays), BATCH_RUN_BATCH);
            batchRuns += n;
            if (n < BATCH_RUN_BATCH) {
                break;
            }
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("customRunsDeleted", customRuns);
        out.put("inspectRunsDeleted", ins.runs);
        out.put("inspectResultsDeleted", ins.results);
        out.put("reportFilesDeleted", ins.reportRows);
        out.put("reportPhysicalFilesDeleted", ins.filesDeleted);
        out.put("reportPhysicalFilesFailed", ins.filesFailed);
        out.put("reportPhysicalFilesSkipped", ins.filesSkipped);
        out.put("batchRunsDeleted", batchRuns);
        out.put("retentionDays", Map.of("custom", customDays, "inspect", inspectDays, "batch", batchDays));
        out.put("purgedAt", times.iso(now));
        boolean any = customRuns > 0 || ins.runs > 0 || ins.results > 0 || ins.reportRows > 0 || batchRuns > 0
            || ins.filesDeleted > 0 || ins.filesFailed > 0;
        if (any) {
            log.info("W3 retention purge: customRuns={} inspectRuns={} inspectResults={} reportRows={} "
                + "files={} filesFailed={} filesSkipped={} batchRuns={} days={}/{}/{}", customRuns,
                ins.runs, ins.results, ins.reportRows, ins.filesDeleted, ins.filesFailed, ins.filesSkipped,
                batchRuns, customDays, inspectDays, batchDays);
            audit.record("system", null, "w3.retention.purge", "SUCCESS", "SYSTEM", null, out);
        }
        return out;
    }

    private static final class InspectStats {
        int runs;
        int results;
        int reportRows;
        int filesDeleted;
        int filesFailed;
        int filesSkipped;
    }

    private InspectStats purgeInspect(LocalDateTime cutoff) {
        InspectStats st = new InspectStats();
        for (int round = 0; round < MAX_BATCHES; round++) {
            List<Map<String, Object>> expired = inspectStore.findExpiredRuns(cutoff, INSPECT_BATCH);
            if (expired == null || expired.isEmpty()) {
                break;
            }
            for (Map<String, Object> ref : expired) {
                if (!(ref.get("id") instanceof Number n)) {
                    continue;
                }
                long runId = n.longValue();
                // 再确认一次：RUNNING 永不清理（查询本身也排除了 RUNNING）。
                Map<String, Object> run = inspectStore.findRun(runId);
                if (run == null || "RUNNING".equals(String.valueOf(run.get("status")))) {
                    continue;
                }
                List<Map<String, Object>> reports = inspectStore.reportFilesForOwner(INSPECT_OWNER, runId);
                List<Map<String, Object>> toDelete = new ArrayList<>();
                if (reports != null) {
                    toDelete.addAll(reports);
                }
                // R2.2：先删物理文件再删 DB 元数据 —— 避免元数据先消失后物理文件变成无主的孤儿文件。
                deleteReportFiles(toDelete, st);
                int rr = inspectStore.deleteReportFilesForOwner(INSPECT_OWNER, runId);
                int rd = inspectStore.deleteResultsForRun(runId);
                int runs = inspectStore.deleteExpiredRun(runId);
                st.reportRows += rr;
                st.results += rd;
                st.runs += runs;
            }
            if (expired.size() < INSPECT_BATCH) {
                break;
            }
        }
        return st;
    }

    /** 只删 <dataDir>/reports/inspection-<runId>.html 且与 REPORT_FILE 元数据一致的普通文件（非链接）。 */
    private void deleteReportFiles(List<Map<String, Object>> reports, InspectStats st) {
        if (reports == null || reports.isEmpty()) {
            return;
        }
        Path root = Paths.get(props.getDataDir()).toAbsolutePath().normalize();
        Path reportsDir = root.resolve("reports").normalize();
        for (Map<String, Object> rep : reports) {
            String filename = str(rep.get("filename"));
            String storagePath = str(rep.get("storagePath"));
            String reportType = str(rep.get("reportType"));
            if (filename == null || storagePath == null || reportType == null
                || !reportType.startsWith("INSPECT_") || !filename.matches("inspection-[0-9]+\\.html")
                || !("reports/" + filename).equals(storagePath.replace('\\', '/'))) {
                st.filesSkipped++;
                log.warn("W4.6 retention: skip non-platform report path reportId={}", rep.get("id"));
                continue;
            }
            try {
                Path file = root.resolve(storagePath).normalize();
                if (!file.startsWith(reportsDir) || file.equals(reportsDir)
                    || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(file)) {
                    st.filesSkipped++;
                    continue;
                }
                if (Files.deleteIfExists(file)) {
                    st.filesDeleted++;
                }
            } catch (InvalidPathException e) {
                st.filesSkipped++;
                log.warn("W4.6 retention: invalid report path skipped reportId={}", rep.get("id"));
            } catch (IOException e) {
                st.filesFailed++;
                log.warn("W4.6 retention: report file delete failed reportId={}: {}", rep.get("id"), e.getMessage());
            }
        }
    }

    private static String str(Object o) {
        return o == null ? null : String.valueOf(o);
    }
}
