-- W0-B 阶段一 M1 SQL 证据（在 DEMXDB 5237 / DEMX 用户下执行）
-- 1. 元数据表（新模型 14 张 + 旧原型备份 OLD_DEMX_* 6 张）
select table_name from user_tables order by table_name;

-- 2. 迁移版本
select version, description, applied_at from schema_version order by version;

-- 3. 资源：1 个 Agent / 1 个主机 / 1 个数据库对象
select agent_id, hostname, os, version, status, agent_key_masked, last_heartbeat_at from agent_node;
select id, agent_id, name, inner_ip, outer_ip, ip_list, status, last_report_at from host;
select id, host_id, name, db_type, host, port, instance_name, enabled, status, version, last_success_at, last_error from db_instance;

-- 4. 采集配置与配置版本
select config_key, config_value, scope_type, scope_id, config_version from collect_config order by scope_type, scope_id, config_key;
select * from config_state;

-- 5. 凭据加密落库（只查长度，不查明文）
select db_instance_id, username, key_id, length(password_enc) as enc_len,
       case when length(password_enc)=52 then 'ciphertext-base64-52' else 'other' end as check_result
from db_credential;

-- 6. 指标样本总量与按族/状态分布
select resource_type, metric_family, count(*) cnt,
       sum(case when status='OK' then 1 else 0 end) ok_cnt,
       sum(case when status='ERROR' then 1 else 0 end) err_cnt,
       sum(case when status='NO_DATA' then 1 else 0 end) nodata_cnt,
       min(collected_at) first_seen, max(collected_at) last_seen
from metric_sample group by resource_type, metric_family order by resource_type, metric_family;

-- 7. 主机 12 个核心指标最新 OK 样本
select metric, value, value_text, unit, status, collected_at, received_at
from metric_sample m
where resource_type='HOST' and status='OK'
  and id = (select max(id) from metric_sample x where x.resource_type='HOST' and x.metric=m.metric and x.status='OK')
order by metric;

-- 8. 数据库 20 个指标最新 OK 样本
select metric, value, value_text, unit, status, collected_at, received_at
from metric_sample m
where resource_type='DB' and status='OK'
  and id = (select max(id) from metric_sample x where x.resource_type='DB' and x.metric=m.metric and x.status='OK')
order by metric;

-- 9. 批次幂等与时间窗拒绝的隔离统计
select batch_id, status, config_version, sample_count, error_count, no_data_count, duplicate_count, error_text
from ingest_batch where status in ('REJECTED_TIME','REJECTED_INVALID') or duplicate_count > 0 order by id;

-- 10. 采集健康度
select resource_type, resource_id, metric_family, consecutive_failures, last_success_at, last_error
from collect_health order by resource_type, metric_family;

-- 11. 探针任务（成功/失败/超时/离线）
select status, count(*) cnt from probe_task group by status order by status;
select probe_id, status, success_flag, left(message, 90) msg from (
  select probe_id, status, result_ok as success_flag, result_message as message, created_at
  from probe_task order by created_at desc
) where rownum <= 12;

-- 12. 错误样本（value 必须为空）：如存在应全部 value is null
select metric, status, value, value_text, error_text from metric_sample where status='ERROR' and rownum <= 20;
select count(*) as error_samples_with_nonnull_value from metric_sample where status='ERROR' and value is not null;
