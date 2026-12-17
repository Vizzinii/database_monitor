-- =====================================================================
-- W0-B 阶段二：告警引擎持久状态 + 平台系统配置（service_key 占位）
-- 依据：W0B_执行计划_20261217.md §2（2.6 / 2.7b）、W0B_技术设计方案_20261217.md §4
-- 说明：
--   * ALERT_RULE / ALERT_EVENT 在 V001 已建表，本脚本只新增“连续命中”的持久状态表
--     ALERT_STATE，保证平台重启后连续计数不丢失（未达到阈值的中间计数也持久化）；
--   * ALERT_EVENT 每个 (rule_id, resource_type, resource_id) 同时最多一条 ACTIVE，由
--     AlertEngine 在串行事务内保证；已解决事件保留历史；
--   * SYSTEM_CONFIG 新增 service_key（masked=1）。占位值在平台启动时由
--     BootstrapSecrets 随机生成写入，任何接口都不回显明文。
-- =====================================================================

CREATE TABLE ALERT_STATE (
    ID BIGINT PRIMARY KEY,
    RULE_ID BIGINT NOT NULL,
    RESOURCE_TYPE VARCHAR(16) NOT NULL,
    RESOURCE_ID BIGINT NOT NULL,
    CONSECUTIVE_COUNT INT DEFAULT 0 NOT NULL,
    FIRST_HIT_AT TIMESTAMP,
    LAST_EVALUATED_AT TIMESTAMP,
    LAST_VALUE DOUBLE,
    UPDATED_AT TIMESTAMP NOT NULL
);
CREATE UNIQUE INDEX UX_ALERT_STATE_KEY ON ALERT_STATE (RULE_ID, RESOURCE_TYPE, RESOURCE_ID);
CREATE INDEX IDX_ALERT_EVENT_RESOURCE ON ALERT_EVENT (RESOURCE_TYPE, RESOURCE_ID, STATUS);

INSERT INTO SYSTEM_CONFIG (CONFIG_KEY, CONFIG_VALUE, MASKED, DESCRIPTION, UPDATED_AT)
VALUES ('service_key', '__PENDING_RANDOM__', 1, '远程RPC服务调用时所使用的校验key（W0-B 仅掩码展示/修改不回显；W1 RPC 使用）', CURRENT_TIMESTAMP);
