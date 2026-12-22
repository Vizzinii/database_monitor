package com.southgrid.demx.service;

import com.southgrid.demx.common.TimeService;
import com.southgrid.demx.store.InspectStore;
import com.southgrid.demx.store.OpsStore;
import com.southgrid.demx.store.ProbeStore;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * W3 后台调度：联机巡检到期执行（JobLease inspection_schedule）、W3 记录保留清理
 * （JobLease w3_retention）、启动恢复中断的 RUNNING 运行、记录后台任务执行历史。
 */
@Component
public class W3Scheduler implements ApplicationRunner {
    private static final Logger log = LoggerFactory.getLogger(W3Scheduler.class);
    private final InspectionService inspections;
    private final OpsStore ops;
    private final W3RetentionService retention;
    private final SystemConfigProxy systemConfig;
    private final JobLeaseService leases;
    private final TimeService times;
    private final JdbcTemplate jdbc;
    private final String owner = JobLeaseService.instanceOwner("w3-scheduler");
    /** R2.3：可选依赖（旧单测直接 new 时可为 null）；用于清理过期探针任务。 */
    private ProbeStore probes;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setProbeStore(ProbeStore probes) {
        this.probes = probes;
    }

    public W3Scheduler(InspectionService inspections, OpsStore ops, W3RetentionService retention,
                       SystemConfigProxy systemConfig, JobLeaseService leases, TimeService times,
                       JdbcTemplate jdbc) {
        this.inspections = inspections;
        this.ops = ops;
        this.retention = retention;
        this.systemConfig = systemConfig;
        this.leases = leases;
        this.times = times;
        this.jdbc = jdbc;
    }

    /** 启动恢复：上次进程遗留的 RUNNING 运行/批量项不能永远挂起；明确标记中断并写清原因。 */
    @Override
    public void run(ApplicationArguments args) {
        try {
            LocalDateTime now = times.now().truncatedTo(ChronoUnit.SECONDS);
            int n = new InspectStore(jdbc).recoverInterruptedRuns(now);
            int b = ops.recoverInterruptedBatchRuns(now);
            if (n > 0 || b > 0) {
                log.warn("W3 startup recovery: interrupted inspection runs={} batch runs={}", n, b);
            }
        } catch (RuntimeException e) {
            log.error("W3 startup recovery failed: {}", e.getMessage(), e);
        }
    }

    private void logJob(String job, LocalDateTime started, String status, String message) {
        try {
            Long id = jdbc.queryForObject("SELECT SEQ_DEMX.NEXTVAL FROM DUAL", Long.class);
            jdbc.update("INSERT INTO JOB_RUN_LOG (ID, JOB_NAME, STATUS, STARTED_AT, FINISHED_AT, MESSAGE) VALUES (?, ?, ?, ?, ?, ?)",
                id, job, status, java.sql.Timestamp.valueOf(started),
                java.sql.Timestamp.valueOf(times.now().truncatedTo(ChronoUnit.SECONDS)),
                OpsStore.cutUtf8(message, 1000));
        } catch (RuntimeException e) {
            log.warn("job run log write failed job={}: {}", job, e.getMessage());
        }
    }

    /** 每 15 秒检查到期巡检计划；领取到期计划后同步执行（单计划不并发，全局槽位 2）。 */
    @Scheduled(initialDelayString = "${demx.w3.inspection-initial-delay-ms:20000}",
        fixedDelayString = "${demx.w3.inspection-fixed-delay-ms:15000}")
    public void runDueInspections() {
        LocalDateTime started = times.now().truncatedTo(ChronoUnit.SECONDS);
        if (!leases.tryAcquire("inspection_schedule", owner, 60000L)) {
            return;
        }
        int ran = 0;
        String lastError = null;
        try {
            List<Long> due = new InspectStore(jdbc).findDuePlanIds(started, 20);
            for (Long planId : due) {
                try {
                    Map<String, Object> r = inspections.runScheduledPlan(planId);
                    if (r != null) {
                        ran++;
                    }
                } catch (RuntimeException e) {
                    lastError = "planId=" + planId + " " + e.getMessage();
                    log.warn("scheduled inspection failed planId={}: {}", planId, e.getMessage());
                }
            }
            // W3 审计整改 P0-4：空跑（无到期计划且无错误）不写 JOB_RUN_LOG，避免每 15s 一行无限膨胀。
            if (ran > 0 || lastError != null) {
                logJob("inspection_schedule", started, lastError == null ? "SUCCESS" : "FAILURE",
                    "ran=" + ran + (lastError == null ? "" : "; " + lastError));
            }
        } catch (RuntimeException e) {
            lastError = e.getMessage();
            log.error("inspection scheduler tick failed: {}", e.getMessage(), e);
            logJob("inspection_schedule", started, "FAILURE", e.getMessage());
        } finally {
            leases.release("inspection_schedule", owner);
        }
    }

    /** 每 10 分钟：W3 记录保留清理（自定义监控结果按 custom_run_retention_days，小批量）。 */
    @Scheduled(initialDelayString = "${demx.w3.retention-initial-delay-ms:70000}",
        fixedDelayString = "${demx.w3.retention-fixed-delay-ms:600000}")
    public void purgeW3Runs() {
        LocalDateTime started = times.now().truncatedTo(ChronoUnit.SECONDS);
        if (!leases.tryAcquire("w3_retention", owner, 120000L)) {
            return;
        }
        try {
            // W4.6：custom_run + inspect_run/inspect_result/report_file(+物理文件) + batch_run 均由
            // W3RetentionService 统一小批量清理（只删过期、幂等、有界批次、审计）。
            Map<String, Object> purged = retention.purge(started);
            // W3 审计整改 P0-4：回填清理 JOB_RUN_LOG，小批量删除避免长事务。
            int logDays = Math.max(1, systemConfig.getInt("job_run_log_retention_days", 7));
            int logsDeleted = 0;
            try {
                logsDeleted = jdbc.update("DELETE FROM JOB_RUN_LOG WHERE ID IN (SELECT ID FROM (SELECT ID FROM JOB_RUN_LOG "
                    + "WHERE FINISHED_AT < ? AND ROWNUM <= ?))", java.sql.Timestamp.valueOf(started.minusDays(logDays)), 1000);
            } catch (RuntimeException e) {
                log.warn("job run log retention failed: {}", e.getMessage());
            }
            // R2.3：顺手清理 >7 天已终结的历史 PROBE_TASK（小批量，未终结的不删）。
            int probesDeleted = 0;
            if (probes != null) {
                try {
                    LocalDateTime probeCutoff = started.minusDays(7);
                    for (int i = 0; i < 5; i++) {
                        int n = probes.deleteFinishedBefore(probeCutoff, 500);
                        probesDeleted += n;
                        if (n < 500) {
                            break;
                        }
                    }
                } catch (RuntimeException e) {
                    log.warn("probe task retention failed: {}", e.getMessage());
                }
            }
            long removed = longOf(purged.get("customRunsDeleted")) + longOf(purged.get("inspectRunsDeleted"))
                + longOf(purged.get("reportFilesDeleted")) + longOf(purged.get("batchRunsDeleted"));
            if (removed > 0 || logsDeleted > 0 || probesDeleted > 0
                || longOf(purged.get("reportPhysicalFilesFailed")) > 0) {
                logJob("w3_retention", started, "SUCCESS", "customRuns=" + purged.get("customRunsDeleted")
                    + "; inspectRuns=" + purged.get("inspectRunsDeleted") + "; inspectResults="
                    + purged.get("inspectResultsDeleted") + "; reportFiles=" + purged.get("reportFilesDeleted")
                    + "; reportPhysicalFiles=" + purged.get("reportPhysicalFilesDeleted") + "; batchRuns="
                    + purged.get("batchRunsDeleted") + "; jobLogsDeleted=" + logsDeleted
                    + "; probesDeleted=" + probesDeleted);
            }
        } catch (RuntimeException e) {
            log.error("W3 retention tick failed: {}", e.getMessage(), e);
            logJob("w3_retention", started, "FAILURE", e.getMessage());
        } finally {
            leases.release("w3_retention", owner);
        }
    }

    private static long longOf(Object o) {
        return o instanceof Number n ? n.longValue() : 0L;
    }
}
