import React, { useState } from 'react';
import { useNavigate, useParams } from 'react-router-dom';
import { api } from '../api';
import type { AlertEvent, DbInstance, OverviewData } from '../types';
import { useAsync, ErrorBanner, EmptyState, Spinner, StatusBadge, MetricTile } from '../ui';
import { useRefreshOnTick, useShell, PageTabs } from '../Shell';
import { fmtTime, dbStatus, metricLabel, metricNumber, metricText } from '../format';
import { IconDatabase, IconMonitor } from '../Icons';
import { DB_LEGACY_METRICS, NewMetricsTable, SampleStatus, TrendCard, TrendSection } from '../MetricViews';
import { DbDeepPanel, DEEP_KINDS, DeepKind } from './DbDeepTabs';

interface DbOverview extends OverviewData {
  alerts?: AlertEvent[];
  host?: any;
}

/** W0-B 既有 20 项数据库指标（基础表保持 20 行；W1 新指标单独在 NewMetricsTable 展示）。 */
export const DB_METRICS = DB_LEGACY_METRICS;

export default function DatabaseDetailPage() {
  const { id } = useParams();
  const navigate = useNavigate();
  const { markUpdated, can } = useShell();
  const { data, loading, error, reload } = useAsync<DbOverview>(async () => {
    const ov = await api<DbOverview>(`/api/db-instances/${id}/overview`);
    markUpdated();
    return { ...ov, alerts: ov.alerts || [], host: ov.host || null };
  }, [id]);
  useRefreshOnTick(reload);
  const [deepTab, setDeepTab] = useState<DeepKind | ''>('');

  const db: DbInstance | undefined = data?.database;
  const live = !!db && db.enabled && db.status === 'ONLINE';
  const st = dbStatus(db?.status || 'UNKNOWN', db?.enabled ?? true);
  const L = db?.latest || {};

  if (loading && !data) return <div className="card loading-card"><Spinner /> 加载中…</div>;
  if (error && !data) return <ErrorBanner message={error} onRetry={() => void reload(false)} />;
  if (!db) return <EmptyState>数据库监控对象不存在</EmptyState>;

  const textOf = (m: string) => (live && L[m]?.status === 'OK' ? (L[m].valueText ?? '—') : '—');
  const activeAlerts = (data?.alerts || []).filter((a) => a.status === 'ACTIVE');
  const tsText = live ? (L['db.tablespace.usage_percent']?.valueText || '—') : '—';
  const monitorTabs = [
    ...(can('host.view') ? [{ label: '主机', to: '/hosts', icon: <IconMonitor size={16} /> }] : []),
    ...(can('db.view') ? [{ label: '数据库', to: '/databases', icon: <IconDatabase size={16} /> }] : []),
    ...(can('host.view') ? [{ label: '进程', to: '/processes', icon: <IconMonitor size={16} /> }] : []),
  ];

  if (deepTab) {
    return (
      <>
        <PageTabs items={monitorTabs} />
        <div className="content-inner" data-testid="db-detail-deep">
          <div className="detail-head">
            <div className="detail-title">
              <button type="button" className="link-btn" onClick={() => navigate('/databases')}>数据库</button>
              <span className="crumb-sep">/</span>
              <h2>{db.name}</h2>
              <StatusBadge tone={st.tone} text={st.text} />
            </div>
            <div className="detail-tabs">
              <button type="button" className="detail-subtab" onClick={() => setDeepTab('')}>概览</button>
              {DEEP_KINDS.map((k) => (
                <button key={k.kind} type="button" className={'detail-subtab' + (deepTab === k.kind ? ' active' : '')}
                  onClick={() => setDeepTab(k.kind)} data-testid={'deep-tab-' + k.kind}>{k.label}</button>
              ))}
            </div>
          </div>
          <DbDeepPanel dbId={db.id} kind={deepTab} />
        </div>
      </>
    );
  }

  return (
    <>
      <PageTabs items={monitorTabs} />
      <div className="content-inner" data-testid="db-detail">
        <div className="detail-head">
          <div className="detail-title">
            <button type="button" className="link-btn" onClick={() => navigate('/databases')}>数据库</button>
            <span className="crumb-sep">/</span>
            <h2>{db.name}</h2>
            <StatusBadge tone={st.tone} text={st.text} />
            {!live && <span className="detail-unknown-hint">未采到正常数据或已失联：不显示过期缓存</span>}
          </div>
          <div className="detail-tabs">
            <span className="detail-subtab active">概览</span>
            {DEEP_KINDS.map((k) => (
              <button key={k.kind} type="button" className="detail-subtab" onClick={() => setDeepTab(k.kind)}
                data-testid={'deep-tab-' + k.kind}>{k.label}</button>
            ))}
          </div>
        </div>

        {error && <ErrorBanner message={error} onRetry={() => void reload(false)} />}
        {db.lastError && !live && (
          <div className="error-banner" role="alert"><strong>最近采集错误：</strong>{db.lastError}</div>
        )}

        {live && (
          <>
            <section className="card detail-card">
              <div className="card-title">资源使用情况（已采指标 · 最新样本）</div>
              <div className="metric-tile-row">
                <MetricTile label="运行时长" value={metricText('db.uptime_seconds', L['db.uptime_seconds'], live)} sub="db.uptime_seconds" />
                <MetricTile label="许可证到期天数" value={metricText('db.license.days_remaining', L['db.license.days_remaining'], live)} sub="db.license.days_remaining" />
                <MetricTile label="实例状态" value={textOf('db.instance.open')} sub={`db.instance.open = ${L['db.instance.open']?.value ?? '—'}`} />
                <MetricTile label="模式" value={textOf('db.instance.mode')} sub="db.instance.mode" />
                <MetricTile label="会话" value={metricText('db.sessions.total', L['db.sessions.total'], live)} sub={`活跃 ${metricText('db.sessions.active', L['db.sessions.active'], live)}`} />
                <MetricTile label="TPS" value={metricText('db.tps', L['db.tps'], live)} sub="db.tps" />
                <MetricTile label="QPS" value={metricText('db.qps', L['db.qps'], live)} sub="db.qps" />
                <MetricTile label="等待任务数" value={metricText('db.trx.wait_count', L['db.trx.wait_count'], live)} sub="db.trx.wait_count" />
              </div>
            </section>

            <section className="card detail-card">
              <div className="card-title">表空间与归档</div>
              <div className="metric-tile-row">
                <MetricTile label="表空间总体使用率" value={metricText('db.tablespace.usage_percent', L['db.tablespace.usage_percent'], live)} bar={metricNumber('db.tablespace.usage_percent', L['db.tablespace.usage_percent'], live)} tone="blue" sub={`最高 ${metricText('db.tablespace.max_usage_percent', L['db.tablespace.max_usage_percent'], live)}`} />
                <MetricTile label="总容量 / 已用 / 空闲" value={`${metricText('db.tablespace.total_mb', L['db.tablespace.total_mb'], live)}`} sub={`已用 ${metricText('db.tablespace.used_mb', L['db.tablespace.used_mb'], live)} · 空闲 ${metricText('db.tablespace.free_mb', L['db.tablespace.free_mb'], live)}`} />
                <MetricTile label="表空间数" value={metricText('db.tablespace.count', L['db.tablespace.count'], live)} sub={tsText} />
                <MetricTile label="归档模式" value={textOf('db.archive.mode')} sub={`是否开启：${metricText('db.archive.enabled', L['db.archive.enabled'], live)}`} />
                <MetricTile label="归档日志记录数" value={metricText('db.archived_log.count', L['db.archived_log.count'], live)} sub="db.archived_log.count" />
              </div>
              <div className="form-hint">各表空间使用率：{tsText}</div>
            </section>

            {/* W1：数据库趋势接入 GET /api/metrics/query（时间范围 + auto/raw/5m/1h/12h） */}
            <TrendSection
              resourceType="DB"
              resourceId={db.id}
              testId="db-trends"
              specs={[
                { metric: 'db.tps', title: 'TPS 趋势', unit: '/s', color: 'var(--blue)' },
                { metric: 'db.qps', title: 'QPS 趋势', unit: '/s', color: 'var(--ok)' },
                { metric: 'db.sessions.total', title: '会话总数趋势', unit: '', color: 'var(--orange)' },
                { metric: 'db.tablespace.usage_percent', title: '表空间总体使用率趋势', unit: '%', color: 'var(--purple)' },
              ]}
            />
          </>
        )}

        <div className="detail-grid">
          <section className="card detail-card" data-testid="db-basic-info">
            <div className="card-title">数据库信息</div>
            <dl className="kv-grid">
              <div><dt>实例名</dt><dd>{db.instanceName || '—'}</dd></div>
              <div><dt>数据库类型</dt><dd>{db.dbType}</dd></div>
              <div><dt>主机 / 端口</dt><dd>{db.host}:{db.port}</dd></div>
              <div><dt>站点类型</dt><dd>{db.siteType || 'DB'}</dd></div>
              <div><dt>监控方式</dt><dd>{db.monitorMode === 'agent' ? 'Agent 代理采集' : db.monitorMode}</dd></div>
              <div><dt>启用</dt><dd>{db.enabled ? '是' : '否（禁用）'}</dd></div>
              <div><dt>数据库版本</dt><dd>{live ? (db.version || textOf('db.instance.version')) : '—'}</dd></div>
              <div><dt>用户名</dt><dd>{db.username || '—'}</dd></div>
              <div><dt>凭据</dt><dd>{db.hasPassword ? '已加密保存（不回显）' : '未保存'}</dd></div>
              <div><dt>连接参数</dt><dd>{db.connectParams || '—'}</dd></div>
              <div><dt>服务名</dt><dd>{db.serviceName || '—'}</dd></div>
              <div><dt>最近成功采集</dt><dd>{live ? fmtTime(db.lastSuccessAt) : '—'}</dd></div>
              <div><dt>最近上报（失联计时）</dt><dd>{db.lastReportAt ? fmtTime(db.lastReportAt) : '—'}</dd></div>
              <div><dt>描述</dt><dd>{db.description || '—'}</dd></div>
            </dl>
            {data?.host && (
              <div className="form-hint">
                所属主机：<button type="button" className="link-btn" onClick={() => navigate(`/hosts/${data.host.id}`)}>{data.host.name}</button>
                （内网 {data.host.innerIp || '未配置'} / 外网 {data.host.outerIp || '—'}，{data.host.osVersion || data.host.os || ''}）
              </div>
            )}
          </section>

          <section className="card detail-card">
            <div className="card-title">监控配置（采集频率）</div>
            <table className="table">
              <thead><tr><th>参数</th><th>值（秒）</th></tr></thead>
              <tbody>
                {Object.entries(db.frequencies || {}).map(([k, v]) => (
                  <tr key={k}><td className="mono small">{k}</td><td>{v === 0 ? '0（关闭）' : v}</td></tr>
                ))}
              </tbody>
            </table>
            <div className="form-hint">采集频率修改入口：数据库列表 → 编辑 → 监控配置。</div>
            <div className="card-title" style={{ marginTop: 18 }}>活动告警</div>
            {activeAlerts.length === 0 ? <EmptyState>暂无活动告警</EmptyState> : (
              <ul className="active-alert-list">
                {activeAlerts.map((a) => (
                  <li key={a.id}><strong>{a.ruleName}</strong>：{a.metric} {a.compareOp} {a.thresholdValue}，当前 {a.lastValue}，连续 {a.consecutiveCount} 次（开始 {fmtTime(a.startedAt)}）</li>
                ))}
              </ul>
            )}
          </section>
        </div>

        <section className="card detail-card" data-testid="db-metrics">
          <div className="card-title">全部已采指标（{DB_METRICS.length} 项）</div>
          <div className="table-scroll">
            <table className="table detail-metric-table" data-testid="db-metric-table">
              <thead><tr><th>指标</th><th>指标名</th><th>最新值</th><th>原始数值</th><th>单位</th><th>状态</th><th>采集时间</th><th>说明</th></tr></thead>
              <tbody>
                {DB_METRICS.map((m) => {
                  const s = live ? L[m] : undefined;
                  return (
                    <tr key={m}>
                      <td>{metricLabel(m)}</td>
                      <td className="mono small">{m}</td>
                      <td><strong>{metricText(m, live ? L[m] : undefined, live)}</strong></td>
                      <td className="mono small">{live && s?.value !== null && s?.value !== undefined ? s.value : '—'}</td>
                      <td>{s?.unit || '—'}</td>
                      <td>{live ? <SampleStatus sample={s} /> : <span className="muted">—</span>}</td>
                      <td>{live ? fmtTime(s?.collectedAt) : '—'}</td>
                      <td className="small err-text">{live && s?.status === 'ERROR' ? (s.error || '采集失败') : (live && s?.status === 'NO_DATA' ? (s.error || '首次采集无基线/无数据') : '')}</td>
                    </tr>
                  );
                })}
              </tbody>
            </table>
          </div>
          {/* W1.4 新指标（内存/重做/事务等）：按真实样本展示，未采显示 — */}
          <NewMetricsTable target="DB" latest={L} live={live} testId="db-w1-metric-table" />
          <div className="form-hint">
            W0-B 既有 20 项指标保持原表结构；W1 新增的数据库内存/缓冲池、重做日志、事务/锁（以及主机磁盘读等待/磁盘写等待）在“W1 新指标”表展示，
            已补指标按真实采集显示，未补/未采显示 <code>—</code>，不展示假 0。数据库级 CPU 使用率 / 磁盘读 / 磁盘写 / 网络读 / 网络写 / QPS(IN PL/SQL) / 健康度仍未实现，差异保留至 W2/W3。
          </div>
        </section>

        <div className="detail-grid">
          <section className="card detail-card">
            <div className="card-title">采集健康度</div>
            {(data?.health || []).length === 0 ? <EmptyState>暂无采集健康度记录</EmptyState> : (
              <table className="table">
                <thead><tr><th>指标族</th><th>最近成功</th><th>最近尝试</th><th>连续失败</th><th>最后错误</th></tr></thead>
                <tbody>
                  {data!.health.map((h) => (
                    <tr key={h.id}>
                      <td className="mono small">{h.family}</td>
                      <td>{fmtTime(h.lastSuccessAt)}</td>
                      <td>{fmtTime(h.lastAttemptAt)}</td>
                      <td>{h.consecutiveFailures}</td>
                      <td className="small err-text">{h.lastError || '—'}</td>
                    </tr>
                  ))}
                </tbody>
              </table>
            )}
          </section>
          <section className="card detail-card">
            <div className="card-title">告警（活动与历史）</div>
            {(data?.alerts || []).length === 0 ? <EmptyState>暂无告警事件</EmptyState> : (
              <table className="table">
                <thead><tr><th>状态</th><th>级别</th><th>规则</th><th>开始</th><th>恢复</th><th>最新值</th></tr></thead>
                <tbody>
                  {(data?.alerts || []).map((a) => (
                    <tr key={a.id}>
                      <td>{a.status === 'ACTIVE' ? <span className="event-active">活动</span> : <span className="event-resolved">已恢复</span>}</td>
                      <td>{a.severity}</td>
                      <td>{a.ruleName}</td>
                      <td>{fmtTime(a.startedAt)}</td>
                      <td>{fmtTime(a.resolvedAt)}</td>
                      <td>{a.lastValue}</td>
                    </tr>
                  ))}
                </tbody>
              </table>
            )}
          </section>
        </div>
      </div>
    </>
  );
}
