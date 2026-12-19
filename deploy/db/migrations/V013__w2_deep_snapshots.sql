-- =====================================================================
-- W2.7 数据库深度结构化快照（SQL/INI/日志/备份/作业）。
-- 一条快照 = 某 DB_INSTANCE、某一 KIND、某次采集的一组结构化行（DATA_JSON 数组）。
-- 与 METRIC_SAMPLE 分离，避免长列表塞入 valueText；Agent 通过 /agent/deep-snapshots 上报。
-- STATUS: OK（查询成功，可为空行）/ ERROR（查询失败，ERROR_TEXT 说明）。
-- =====================================================================
CREATE TABLE DB_DEEP_SNAPSHOT (
    ID BIGINT PRIMARY KEY,
    DB_INSTANCE_ID BIGINT NOT NULL,
    KIND VARCHAR(24) NOT NULL,
    COLLECTED_AT TIMESTAMP NOT NULL,
    STATUS VARCHAR(16) DEFAULT 'OK' NOT NULL,
    ROW_COUNT INT DEFAULT 0 NOT NULL,
    DATA_JSON CLOB NOT NULL,
    ERROR_TEXT VARCHAR(2000),
    CREATED_AT TIMESTAMP NOT NULL
);
CREATE INDEX IDX_W2_DEEP_SNAPSHOT_QUERY ON DB_DEEP_SNAPSHOT (DB_INSTANCE_ID, KIND, COLLECTED_AT);
CREATE INDEX IDX_W2_DEEP_SNAPSHOT_TIME ON DB_DEEP_SNAPSHOT (COLLECTED_AT);
