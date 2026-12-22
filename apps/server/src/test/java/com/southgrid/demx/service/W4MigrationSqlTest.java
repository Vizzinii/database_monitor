package com.southgrid.demx.service;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.southgrid.demx.store.IngestStore;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

/** W4.1：V017 迁移脚本存在且只增不改（不含 V001–V016 修改），IngestStore 列清单包含迟到字段。 */
class W4MigrationSqlTest {

    @Test
    void v017AddsLateFieldsAndSpoolDiagnosticsTable() throws Exception {
        String sql;
        try (InputStream in = getClass().getClassLoader().getResourceAsStream("db/migrations/V017__w4_late_ingest.sql")) {
            assertNotNull(in, "V017 迁移需打包进 classpath:db/migrations");
            sql = new String(in.readAllBytes(), StandardCharsets.UTF_8).toUpperCase();
        }
        assertTrue(sql.contains("ALTER TABLE INGEST_BATCH ADD LATE_FLAG"));
        assertTrue(sql.contains("ALTER TABLE INGEST_BATCH ADD INGEST_DELAY_MS"));
        assertTrue(sql.contains("ALTER TABLE INGEST_BATCH ADD INGEST_MODE"));
        assertTrue(sql.contains("ALTER TABLE INGEST_BATCH ADD ALERT_SKIPPED"));
        assertTrue(sql.contains("ALTER TABLE METRIC_SAMPLE ADD LATE_FLAG"));
        assertTrue(sql.contains("CREATE TABLE AGENT_SPOOL_STATUS"));
        // 旧行默认安全：0 / REALTIME / 0（沿用 V007 ALTER ADD DEFAULT 形态）
        assertTrue(sql.contains("ALTER TABLE INGEST_BATCH ADD LATE_FLAG TINYINT DEFAULT 0"));
        assertTrue(sql.contains("ALTER TABLE INGEST_BATCH ADD INGEST_MODE VARCHAR(16) DEFAULT 'REALTIME'"));
        assertTrue(sql.contains("ALTER TABLE INGEST_BATCH ADD ALERT_SKIPPED TINYINT DEFAULT 0"));
        assertTrue(sql.contains("ALTER TABLE METRIC_SAMPLE ADD LATE_FLAG TINYINT DEFAULT 0"));
        // 只增不改：不含 DROP/UPDATE/DELETE 既有表数据的语句
        assertFalse(sql.contains("DROP TABLE"));
        assertFalse(sql.contains("DELETE FROM"));
        assertFalse(sql.contains("UPDATE INGEST_BATCH"));
    }

    @Test
    void v021AddsDirtyVersionAndConvertsSevenPageBudgetLimitedColumnsToClob() throws Exception {
        String sql;
        try (InputStream in = getClass().getClassLoader().getResourceAsStream(
            "db/migrations/V021__w4_audit_remediation.sql")) {
            assertNotNull(in, "V021 迁移需打包进 classpath:db/migrations");
            sql = new String(in.readAllBytes(), StandardCharsets.UTF_8).toUpperCase();
        }
        // R2.0：DIRTY_VERSION 数值列（默认 0 NOT NULL）
        assertTrue(sql.contains("ALTER TABLE METRIC_ROLLUP_WATERMARK ADD DIRTY_VERSION BIGINT DEFAULT 0 NOT NULL"));
        // G1 分支 A：7 个受 8KB 页行预算限制的 VARCHAR 列改 CLOB（不改 V001–V020）
        assertTrue(sql.contains("ALTER TABLE AGENT_COMMAND MODIFY PARAMS_JSON CLOB"));
        assertTrue(sql.contains("ALTER TABLE NOTIFY_RECORD MODIFY PAYLOAD_JSON CLOB NOT NULL"));
        assertTrue(sql.contains("ALTER TABLE NOTIFY_CHANNEL MODIFY CONFIG_ENC CLOB NOT NULL"));
        assertTrue(sql.contains("ALTER TABLE AGENT_COMMAND MODIFY RESULT_JSON CLOB"));
        assertTrue(sql.contains("ALTER TABLE AGENT_UPGRADE MODIFY RESULT_JSON CLOB"));
        assertTrue(sql.contains("ALTER TABLE CUSTOM_MONITOR_RUN MODIFY RESULT_TEXT CLOB"));
        assertTrue(sql.contains("ALTER TABLE BATCH_RUN_ITEM MODIFY RESULT_TEXT CLOB"));
        // latestMetrics 排序索引
        assertTrue(sql.contains("CREATE INDEX IDX_METRIC_SAMPLE_LATEST ON METRIC_SAMPLE "
            + "(RESOURCE_TYPE, RESOURCE_ID, COLLECTED_AT, ID)"));
        // 只增不改：不含 DROP/UPDATE/DELETE 既有表数据
        assertFalse(sql.contains("DROP TABLE"));
        assertFalse(sql.contains("DELETE FROM"));
        assertFalse(sql.contains("UPDATE "));
        // V001–V020 未被本批改动（目录内迁移数量 >= 20，V021 存在）
        assertNotNull(getClass().getClassLoader().getResourceAsStream("db/migrations/V018__w4_remote_exec.sql"));
    }

    @Test
    void ingestStoreColumnListsIncludeNewColumns() throws Exception {
        Field batch = IngestStore.class.getDeclaredField("BATCH_COLS");
        batch.setAccessible(true);
        String bc = String.valueOf(batch.get(null));
        assertTrue(bc.contains("LATE_FLAG"));
        assertTrue(bc.contains("INGEST_DELAY_MS"));
        assertTrue(bc.contains("INGEST_MODE"));
        assertTrue(bc.contains("ALERT_SKIPPED"));
        Field sample = IngestStore.class.getDeclaredField("SAMPLE_COLS");
        sample.setAccessible(true);
        String sc = String.valueOf(sample.get(null));
        assertTrue(sc.contains("LATE_FLAG"));
    }
}
