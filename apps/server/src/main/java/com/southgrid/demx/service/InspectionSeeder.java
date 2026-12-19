package com.southgrid.demx.service;

import com.southgrid.demx.store.InspectStore;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import com.southgrid.demx.common.TimeService;
import org.springframework.stereotype.Component;

/**
 * W3.2 内置巡检模板种子（仅当不存在 BUILTIN=1 模板时插入）。
 * SQL 取自 W1 指标字典已在 EXAMDB 实机验证过的 DM8 视图；内置模板可复制后修改。
 */
@Component
public class InspectionSeeder implements ApplicationRunner {
    private static final Logger log = LoggerFactory.getLogger(InspectionSeeder.class);
    private final InspectStore store;
    private final TimeService times;

    public InspectionSeeder(InspectStore store, TimeService times) {
        this.store = store;
        this.times = times;
    }

    @Override
    public void run(ApplicationArguments args) {
        try {
            boolean hasBuiltin = store.listTemplates().stream().anyMatch(t -> Boolean.TRUE.equals(t.get("builtin")));
            if (hasBuiltin) {
                return;
            }
            LocalDateTime now = times.now().truncatedTo(ChronoUnit.SECONDS);
            long tid = store.nextId();
            store.insertTemplate(tid, "内置-DM8基础巡检", "自研内置模板：实例状态、表空间、会话数、归档模式（DM8 实机已验证视图）",
                true, true, "system", now);
            insert(tid, 1, "实例状态与版本", "NONE", null,
                "SELECT INSTANCE_NAME, STATUS$, MODE$, SVR_VERSION FROM V$INSTANCE", 10000, now);
            insert(tid, 2, "表空间数量", "GT", "0",
                "SELECT COUNT(*) AS TS_COUNT FROM V$TABLESPACE", 10000, now);
            insert(tid, 3, "当前会话数", "NONE", null,
                "SELECT COUNT(*) AS SESSION_COUNT FROM V$SESSIONS", 10000, now);
            // W3 审计整改 P1：归档模式只是信息项（Y/N 都可能正常）；此前期望 CONTAINS "N" 会把已开启归档判失败。
            insert(tid, 4, "归档模式（信息项）", "NONE", null,
                "SELECT ARCH_MODE FROM V$DATABASE", 10000, now);
            log.info("Seeded builtin inspection template id={}", tid);
        } catch (RuntimeException e) {
            log.warn("inspection template seed skipped/failed: {}", e.getMessage());
        }
    }

    private void insert(long tid, int seq, String name, String expectType, String expectValue, String sql,
                        int timeoutMs, LocalDateTime now) {
        store.insertTemplateItem(store.nextId(), tid, seq, name, "SQL", sql, expectType, expectValue, "FAIL",
            timeoutMs, true, now);
    }
}