import React, { useMemo, useState } from 'react';
import { metricsApi } from './api';
import type { LatestMap, MetricInfo, MetricPoint, MetricQueryResult, MetricStep } from './types';
import { fmtTime, fmtUnitValue, metricLabel, metricText, trimNum } from './format';
import { EmptyState, ErrorBanner, Spinner, Sparkline, useAsync } from './ui';
import { useRefreshOnTick } from './Shell';

// ============================================================================ 指标清单（W0-B 既有 + W1.4 新指标兜底）

/** W0-B 既有主机指标（详情页基础表固定 12 行，保持自动化脚本兼容）。 */
export const HOST_LEGACY_METRICS = [
  'host.cpu.usage_percent', 'host.memory.usage_percent', 'host.swap.usage_percent', 'host.disk.usage_percent',
  'host.load.1m', 'host.load.5m', 'host.load.15m', 'host.net.rx_kbps', 'host.net.tx_kbps',
  'host.disk.read_kbps', 'host.disk.write_kbps', 'host.uptime_seconds',
];

/** W0-B 既有数据库指标（详情页基础表固定 20 行）。 */
export const DB_LEGACY_METRICS = [
  'db.instance.open', 'db.instance.mode', 'db.instance.version', 'db.uptime_seconds', 'db.license.days_remaining',
  'db.sessions.total', 'db.sessions.active', 'db.tps', 'db.qps', 'db.locks.total', 'db.trx.wait_count',
  'db.tablespace.usage_percent', 'db.tablespace.max_usage_percent', 'db.tablespace.total_mb', 'db.tablespace.used_mb',
  'db.tablespace.free_mb', 'db.tablespace.count', 'db.archive.mode', 'db.archive.enabled', 'db.archived_log.count',
];

export interface MetricDef { metric: string; label: string; unit: string }

/** W1.4 最终指标名（lead 2026-12-18 约定）——仅作本地标签/单位兜底；以 /api/metric-catalog 为准。 */
export const HOST_NEW_METRICS: MetricDef[] = [
  { metric: 'host.disk.read_wait_ms_per_op', label: '磁盘平均读等待', unit: 'ms/op' },
  { metric: 'host.disk.write_wait_ms_per_op', label: '磁盘平均写等待', unit: 'ms/op' },
];

export const DB_NEW_METRICS: MetricDef[] = [
  { metric: 'db.memory.buffer_pool_mb', label: '缓冲池总大小', unit: 'MB' },
  { metric: 'db.memory.buffer_pool_free_mb', label: '缓冲池空闲页容量', unit: 'MB' },
  { metric: 'db.memory.buffer_pool_hit_percent', label: '缓冲池命中率', unit: '%' },
  { metric: 'db.memory.pool_used_mb', label: '内存池已用数据区', unit: 'MB' },
  { metric: 'db.memory.pool_total_mb', label: '内存池总大小', unit: 'MB' },
  { metric: 'db.memory.pool_used_percent', label: '内存池数据区占用率', unit: '%' },
  { metric: 'db.redo.total_mb', label: '重做日志总空间', unit: 'MB' },
  { metric: 'db.redo.used_mb', label: '重做日志已用空间', unit: 'MB' },
  { metric: 'db.redo.free_mb', label: '重做日志可用空间', unit: 'MB' },
  { metric: 'db.redo.usage_percent', label: '重做日志使用率', unit: '%' },
  { metric: 'db.trx.active_count', label: '活跃事务数', unit: '' },
  { metric: 'db.trx.deadlock_count', label: '死锁累计次数', unit: '' },
];

// 指标目录模块级缓存：一次页面会话只请求一次，失败则使用本地标签兜底（不展示假数据）。
let catalogCache: Promise<MetricInfo[]> | null = null;
function loadCatalog(): Promise<MetricInfo[]> {
  if (!catalogCache) catalogCache = metricsApi.catalog().catch(() => []);
  return catalogCache;
}

// ============================================================================ 样本状态

export function SampleStatus({ sample }: { sample?: { status: string; error?: string | null } }) {
  if (!sample) return <span className="muted">无样本（—）</span>;
  if (sample.status === 'OK') return <span className="sample-ok">OK</span>;
  if (sample.status === 'ERROR') return <span className="sample-error" title={sample.error || ''}>ERROR</span>;
  if (sample.status === 'NO_DATA') return <span className="sample-nodata">NO_DATA</span>;
  return <span className="muted">{sample.status}</span>;
}

// ============================================================================ W1 新指标表（未采显示 —，不渲染假值）

export function NewMetricsTable({ target, latest, live, testId }: { target: 'HOST' | 'DB'; latest?: LatestMap; live: boolean; testId?: string }) {
  const { data: catalog } = useAsync<MetricInfo[]>(() => loadCatalog(), [target]);
  const legacy = target === 'HOST' ? HOST_LEGACY_METRICS : DB_LEGACY_METRICS;
  const fallback = target === 'HOST' ? HOST_NEW_METRICS : DB_NEW_METRICS;
  const L = latest || {};

  const rows = useMemo(() => {
    const map = new Map<string, MetricDef>();
    for (const m of fallback) map.set(m.metric, m);
    // 后端 /api/metric-catalog 为准：并入该对象类型的新指标（排除 W0-B 既有指标）
    for (const c of catalog || []) {
      if (c.targetType !== target) continue;
      if (legacy.includes(c.metric)) continue;
      if (!map.has(c.metric)) map.set(c.metric, { metric: c.metric, label: c.label || metricLabel(c.metric), unit: c.unit || '' });
    }
    // latest 里出现但目录未登记的 key：仍按真实样本展示（标签走本地兜底/原 key）
    for (const k of Object.keys(L)) {
      if (legacy.includes(k) || map.has(k)) continue;
      map.set(k, { metric: k, label: metricLabel(k), unit: L[k]?.unit || '' });
    }
    return Array.from(map.values());
  }, [catalog, target, legacy, fallback, L]);

  return (
    <>
      <div className="card-subtitle">W1 新指标（真实采集；未采显示 —）</div>
      <div className="table-scroll">
        <table className="table detail-metric-table" data-testid={testId || `${target.toLowerCase()}-w1-metric-table`}>
          <thead><tr><th>指标</th><th>指标名</th><th>最新值</th><th>单位</th><th>状态</th><th>采集时间</th><th>说明</th></tr></thead>
          <tbody>
            {rows.map((m) => {
              const s = live ? L[m.metric] : undefined;
              return (
                <tr key={m.metric} data-metric={m.metric}>
                  <td>{m.label}</td>
                  <td className="mono small">{m.metric}</td>
                  <td><strong>{metricText(m.metric, s, live)}</strong></td>
                  <td>{s?.unit || m.unit || '—'}</td>
                  <td>{live ? <SampleStatus sample={s} /> : <span className="muted">—</span>}</td>
                  <td>{live && s ? fmtTime(s.collectedAt) : '—'}</td>
                  <td className="small err-text">{live && s?.status === 'ERROR' ? (s.error || '采集失败') : (live && s?.status === 'NO_DATA' ? (s.error || '无数据') : '')}</td>
                </tr>
              );
            })}
          </tbody>
        </table>
      </div>
      <div className="form-hint">
        新指标标签优先取自后端 <code>/api/metric-catalog</code>，接口不可用时使用本地契约兜底。
        没有样本的指标显示 <code>—</code>（不显示假 0）；主机/数据库失联或禁用时同样不显示过期缓存。
      </div>
    </>
  );
}

// ============================================================================ 趋势（GET /api/metrics/query，avg/min/max/count）

const RANGE_OPTIONS = [
  { hours: 1, label: '1 小时' },
  { hours: 6, label: '6 小时' },
  { hours: 24, label: '24 小时' },
  { hours: 168, label: '7 天' },
  { hours: 720, label: '30 天' },
];

const STEP_OPTIONS: { value: MetricStep; label: string }[] = [
  { value: 'auto', label: 'auto（自动）' },
  { value: 'raw', label: 'raw（原始）' },
  { value: '5m', label: '5m' },
  { value: '1h', label: '1h' },
  { value: '12h', label: '12h' },
];

export interface MetricTrendSpec {
  metric: string;
  title: string;
  unit?: string;
  color: string;
}

export function TrendSection(props: {
  resourceType: 'HOST' | 'DB' | string;
  resourceId: string | number | undefined;
  specs: MetricTrendSpec[];
  defaultHours?: number;
  testId?: string;
  disabled?: boolean;
}) {
  const { resourceType, resourceId, specs, defaultHours = 24, testId, disabled } = props;
  const [hours, setHours] = useState<number>(defaultHours);
  const [step, setStep] = useState<MetricStep>('auto');

  return (
    <div className="trend-section" data-testid={testId || 'trend-section'}>
      <div className="trend-toolbar">
        <span className="trend-toolbar-title">历史趋势</span>
        <label className="trend-control">
          <span>时间范围</span>
          <select className="input trend-select" value={hours} onChange={(e) => setHours(Number(e.target.value))}
            disabled={disabled} data-testid="trend-range-select" aria-label="趋势时间范围">
            {RANGE_OPTIONS.map((o) => <option key={o.hours} value={o.hours}>{o.label}</option>)}
          </select>
        </label>
        <label className="trend-control">
          <span>粒度</span>
          <select className="input trend-select" value={step} onChange={(e) => setStep(e.target.value as MetricStep)}
            disabled={disabled} data-testid="trend-step-select" aria-label="趋势粒度">
            {STEP_OPTIONS.map((o) => <option key={o.value} value={o.value}>{o.label}</option>)}
          </select>
        </label>
        <span className="trend-source">数据源 <code>GET /api/metrics/query</code> · avg/min/max/样本计数</span>
      </div>
      <div className="trend-row">
        {specs.map((s) => (
          <MetricTrend key={s.metric} spec={s} resourceType={resourceType} resourceId={resourceId} hours={hours} step={step} />
        ))}
      </div>
    </div>
  );
}

function MetricTrend({ spec, resourceType, resourceId, hours, step }: {
  spec: MetricTrendSpec;
  resourceType: string;
  resourceId: string | number | undefined;
  hours: number;
  step: MetricStep;
}) {
  const rid = resourceId;
  const { data, loading, error, reload } = useAsync<MetricQueryResult>(() => {
    const to = new Date();
    const from = new Date(to.getTime() - hours * 3600 * 1000);
    return metricsApi.query({
      resourceType, resourceId: rid as any, metric: spec.metric,
      from: from.toISOString(), to: to.toISOString(), step,
    });
  }, [resourceType, rid, spec.metric, hours, step]);
  useRefreshOnTick(reload);

  if (error) {
    return (
      <div className="trend-card" data-testid="trend-card" data-metric={spec.metric}>
        <div className="trend-head">
          <span className="trend-title">{spec.title}</span>
          <span className="trend-latest">—</span>
        </div>
        <div className="trend-error" role="alert">趋势查询失败：{error}</div>
        <div className="trend-actions"><button type="button" className="link-btn" onClick={() => void reload(false)}>重试</button></div>
      </div>
    );
  }
  if (loading && !data) {
    return (
      <div className="trend-card" data-testid="trend-card" data-metric={spec.metric}>
        <div className="trend-head">
          <span className="trend-title">{spec.title}</span>
          <span className="trend-latest">—</span>
        </div>
        <div className="trend-loading"><Spinner /> 趋势加载中…</div>
      </div>
    );
  }
  return (
    <TrendCard
      title={spec.title}
      unit={spec.unit}
      color={spec.color}
      points={data?.points || []}
      actualStep={data?.step}
      requestedStep={data?.requestedStep}
      metric={spec.metric}
    />
  );
}

function num(v: unknown): number | null {
  if (v === null || v === undefined || v === '') return null;
  const n = Number(v);
  return Number.isFinite(n) ? n : null;
}

function pointValue(p: MetricPoint): number | null {
  return num(p.avg) ?? num(p.last);
}

function countOf(v: unknown, fallback: number): number {
  const n = Number(v);
  return Number.isFinite(n) ? n : fallback;
}

/**
 * 自研 SVG 趋势卡（不引入图表库）：折线用汇总 avg（缺失回退 last），
 * 并展示 last 最新值、min/max 极值、桶/样本数、OK/ERROR/NO_DATA 计数与后端实际粒度。
 * 无数据时显示“暂无趋势”和 —，不绘制假点。
 */
export function TrendCard(props: {
  title: string;
  unit?: string;
  color: string;
  points: MetricPoint[];
  actualStep?: string | null;
  requestedStep?: string | null;
  metric?: string;
  width?: number;
  height?: number;
}) {
  const { title, unit = '', color, points, actualStep, requestedStep, metric, width = 210, height = 48 } = props;

  const vals = points.map(pointValue);
  const withValue = points.filter((p) => pointValue(p) !== null);
  const latestP = withValue.length ? withValue[withValue.length - 1] : null;
  // 头部“最新值”优先取桶内最新样本 last（无则回退 avg）；折线用 avg（无则回退 last）。
  const latest = latestP ? (num(latestP.last) ?? pointValue(latestP)) : null;
  const latestText = latestP?.lastText || '';

  const mins = points.map((p) => num(p.min) ?? pointValue(p)).filter((v): v is number => v !== null);
  const maxs = points.map((p) => num(p.max) ?? pointValue(p)).filter((v): v is number => v !== null);
  const min = mins.length ? Math.min(...mins) : null;
  const max = maxs.length ? Math.max(...maxs) : null;

  let sampleCount = 0;
  let okCount = 0;
  let errorCount = 0;
  let noDataCount = 0;
  let errorBuckets = 0;
  for (const p of points) {
    const hasNumeric = pointValue(p) !== null || !!p.lastText;
    const c = countOf(p.count, hasNumeric ? 1 : 0);
    sampleCount += c;
    okCount += countOf(p.okCount, hasNumeric ? Math.max(1, c) : 0);
    const ec = countOf(p.errorCount, 0);
    const nc = countOf(p.noDataCount, 0);
    errorCount += ec;
    noDataCount += nc;
    if (p.hasError || ec > 0) errorBuckets++;
  }

  const latestDisplay = latest !== null ? fmtUnitValue(latest, unit) : (latestText || '暂无趋势');
  const stepText = actualStep && actualStep !== 'auto' ? actualStep : '';

  return (
    <div className="trend-card" data-testid="trend-card" data-metric={metric || title}>
      <div className="trend-head">
        <span className="trend-title">
          {title}
          {stepText && <span className="trend-step-tag" title={`请求粒度 ${requestedStep || 'auto'}，实际返回 ${actualStep}`}>{stepText}</span>}
        </span>
        <span className="trend-latest" title={latestText || undefined}>{latestDisplay}</span>
      </div>
      <Sparkline data={vals} width={width} height={height} color={color} />
      <div className="trend-range">
        <span>最小 {min === null ? '—' : trimNum(min)}</span>
        <span>最大 {max === null ? '—' : trimNum(max)}</span>
        <span>{points.length} 点</span>
      </div>
      <div className="trend-status" data-testid="trend-status">
        <span>正常 {okCount}</span>
        <span className={errorCount > 0 ? 'trend-status-err' : ''}>异常 {errorCount}</span>
        <span>无数据 {noDataCount}</span>
        <span>样本 {sampleCount}</span>
      </div>
      {errorBuckets > 0 && <div className="trend-warn">含采集异常的桶 {errorBuckets} 个（ERROR/NO_DATA 不计入数值统计）</div>}
      {points.length === 0 && <div className="trend-empty-note">所选范围内没有汇总点（空档不造点，显示 —）</div>}
    </div>
  );
}

// 避免未使用导入（EmptyState/ErrorBanner 供其他页面复用该模块时按需导出）
void EmptyState;
void ErrorBanner;
