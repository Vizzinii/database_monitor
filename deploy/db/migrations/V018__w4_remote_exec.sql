-- =====================================================================
-- W4.2 完整远程执行引擎（协议 v1.4）：租约续期计数 / 取消下发确认 / 进程控制开关 / 参数列扩展
-- 只增不改既有迁移；V001-V016 语义保持不变。
-- =====================================================================
ALTER TABLE AGENT_COMMAND ADD LEASE_RENEWALS INT DEFAULT 0 NOT NULL;
ALTER TABLE AGENT_COMMAND ADD CANCEL_ACK_AT TIMESTAMP;
-- W3 存量缺陷：平台允许 script.run params 序列化 <= 7000 字符，但列仅 VARCHAR(2000)。扩列以容纳增强参数
-- （args/env/cwd/outputLimit）与 JSON 转义；不改变任何既有列的语义。
ALTER TABLE AGENT_COMMAND MODIFY PARAMS_JSON VARCHAR(16000);

INSERT INTO SYSTEM_CONFIG (CONFIG_KEY, CONFIG_VALUE, MASKED, DESCRIPTION, UPDATED_AT) VALUES ('agent_process_enabled', '0', 0, '是否允许 Agent 执行受管服务启停（1 允许 / 0 禁止；默认关闭，需管理员显式开启）', CURRENT_TIMESTAMP);
INSERT INTO SYSTEM_CONFIG (CONFIG_KEY, CONFIG_VALUE, MASKED, DESCRIPTION, UPDATED_AT) VALUES ('agent_process_services', '', 0, 'process.start/stop/restart 的 systemd 服务名白名单（逗号分隔；空=不允许任何服务）', CURRENT_TIMESTAMP);
