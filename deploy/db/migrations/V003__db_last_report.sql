-- =====================================================================
-- W0-B 返工（2026-12-18）：把“数据库最近一次上报时间”从 UPDATED_AT 中分离。
-- 背景：旧实现把 DB_INSTANCE.UPDATED_AT 同时用作配置更新时间与最后上报时间，
-- LivenessService 翻 UNKNOWN 时又会覆写 UPDATED_AT=now，导致“距最后上报时长”
-- 无法在失联后复算（验收脚本据此量出 0~5s）。现新增独立 LAST_REPORT_AT：
--   * 每次收到该 DB 的样本批次（OK/ERROR/NO_DATA 任一）刷新 LAST_REPORT_AT；
--   * 配置修改只刷新 UPDATED_AT，不改 LAST_REPORT_AT；
--   * 失联翻转只改 STATUS/UPDATED_AT，不改 LAST_REPORT_AT；
--   * 失联判定只依据 LAST_REPORT_AT。
-- 存量数据：用旧 UPDATED_AT 回填一次作为迁移时的近似基线（之后按新口径刷新）。
-- =====================================================================

ALTER TABLE DB_INSTANCE ADD LAST_REPORT_AT TIMESTAMP;
UPDATE DB_INSTANCE SET LAST_REPORT_AT = UPDATED_AT WHERE LAST_REPORT_AT IS NULL;
CREATE INDEX IDX_DB_INSTANCE_LAST_REPORT ON DB_INSTANCE (LAST_REPORT_AT);
