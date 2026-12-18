-- =====================================================================
-- W1.3 时序汇总、查询与统一调度（V006）
-- 依据：docs/design/W1-实现契约_20261218 §4/§7；W1-W4_代码编写计划 §1.5；
--       ADR-004-metrics-rollup-job-lease.md
-- DM8 语法保守：不分区、不使用 CTE / IF NOT EXISTS / MERGE；普通 INSERT 写入保留期配置。
-- =====================================================================

-- ---------------------------------------------------------------------
-- 命名租约：后台任务按 JOB_NAME 条件更新抢锁，避免多实例/重入并发。
--   LEASE_UNTIL 使用平台本地时间（TimeService），到期即可被其它 OWNER 抢占。
-- ---------------------------------------------------------------------
CREATE TABLE JOB_LEASE (
    JOB_NAME VARCHAR(96) PRIMARY KEY,
    OWNER VARCHAR(160) NOT NULL,
    LEASE_UNTIL TIMESTAMP NOT NULL,
    UPDATED_AT TIMESTAMP NOT NULL
);
CREATE INDEX IDX_JOB_LEASE_UNTIL ON JOB_LEASE (LEASE_UNTIL);

-- ---------------------------------------------------------------------
-- 汇总表：主键 (RESOURCE_TYPE, RESOURCE_ID, METRIC, GRANULARITY, BUCKET_START)
--   GRANULARITY 仅 '5m' / '1h' / '12h'；raw 不落汇总表（查询时由 METRIC_SAMPLE 聚合）。
--   BUCKET_START 为平台时区本地时间轴 floor 后的桶起点（TIMESTAMP）。
--   AVG/MIN/MAX/LAST 仅由 STATUS='OK' 且 VALUE 非空的样本参与；OK_COUNT 为参与数值的 OK 数；
--   SAMPLE_COUNT 为该桶样本总数（含文本 OK、ERROR、NO_DATA）。
--   桶内无任何样本时不写行（空档不造点）。
-- ---------------------------------------------------------------------
CREATE TABLE METRIC_ROLLUP (
    RESOURCE_TYPE VARCHAR(16) NOT NULL,
    RESOURCE_ID BIGINT NOT NULL,
    METRIC VARCHAR(96) NOT NULL,
    GRANULARITY VARCHAR(8) NOT NULL,
    BUCKET_START TIMESTAMP NOT NULL,
    AVG_VALUE DOUBLE,
    MIN_VALUE DOUBLE,
    MAX_VALUE DOUBLE,
    LAST_VALUE DOUBLE,
    LAST_TEXT VARCHAR(500),
    OK_COUNT INT DEFAULT 0 NOT NULL,
    ERROR_COUNT INT DEFAULT 0 NOT NULL,
    NO_DATA_COUNT INT DEFAULT 0 NOT NULL,
    SAMPLE_COUNT INT DEFAULT 0 NOT NULL,
    UPDATED_AT TIMESTAMP NOT NULL,
    PRIMARY KEY (RESOURCE_TYPE, RESOURCE_ID, METRIC, GRANULARITY, BUCKET_START)
);
CREATE INDEX IDX_METRIC_ROLLUP_TIME ON METRIC_ROLLUP (GRANULARITY, BUCKET_START);

-- ---------------------------------------------------------------------
-- 汇总断点水位与迟到脏区间（每个粒度一行）：
--   WATERMARK  ：已完整物化的桶起点上界（不含），重启后从此续跑追平；
--   DIRTY_FROM / DIRTY_TO：迟到样本标记的待重算桶起点区间（两端都含；NULL 表示无）；
--   LAST_RUN_AT：该粒度最近一次成功执行时间。
--   一个任务失败不会推进 WATERMARK；脏区间只有在其覆盖范围被完整重算后才清空。
-- ---------------------------------------------------------------------
CREATE TABLE METRIC_ROLLUP_WATERMARK (
    GRANULARITY VARCHAR(8) PRIMARY KEY,
    WATERMARK TIMESTAMP,
    DIRTY_FROM TIMESTAMP,
    DIRTY_TO TIMESTAMP,
    LAST_RUN_AT TIMESTAMP,
    UPDATED_AT TIMESTAMP NOT NULL
);

-- ---------------------------------------------------------------------
-- 保留期配置（W1 建议默认值 7/30/365/1095 天，可经 SYSTEM_CONFIG 修改；非官方默认）
--   由 RollupRetentionService 每次执行时读取；只按时间小批量删除。
-- ---------------------------------------------------------------------
INSERT INTO SYSTEM_CONFIG (CONFIG_KEY, CONFIG_VALUE, MASKED, DESCRIPTION, UPDATED_AT) VALUES ('metric_raw_retention_days', '7', 0, '原始样本 METRIC_SAMPLE 保留天数（W1 建议默认值，非官方默认，可配置）', CURRENT_TIMESTAMP);
INSERT INTO SYSTEM_CONFIG (CONFIG_KEY, CONFIG_VALUE, MASKED, DESCRIPTION, UPDATED_AT) VALUES ('metric_5m_retention_days', '30', 0, '5m 汇总保留天数（W1 建议默认值，非官方默认，可配置）', CURRENT_TIMESTAMP);
INSERT INTO SYSTEM_CONFIG (CONFIG_KEY, CONFIG_VALUE, MASKED, DESCRIPTION, UPDATED_AT) VALUES ('metric_1h_retention_days', '365', 0, '1h 汇总保留天数（W1 建议默认值，非官方默认，可配置）', CURRENT_TIMESTAMP);
INSERT INTO SYSTEM_CONFIG (CONFIG_KEY, CONFIG_VALUE, MASKED, DESCRIPTION, UPDATED_AT) VALUES ('metric_12h_retention_days', '1095', 0, '12h 汇总保留天数（W1 建议默认值，非官方默认，可配置）', CURRENT_TIMESTAMP);
