import React from 'react';
import { useNavigate, useParams } from 'react-router-dom';
import { api } from '../api';
import type { AgentNode, AlertEvent, OverviewData } from '../types';
import { useAsync, ErrorBanner, EmptyState, Spinner, StatusBadge, Sparkline, MetricTile } from '../ui';
import { useRefreshOnTick, useShell, PageTabs } from '../Shell';
import { fmtTime, fmtUptime, hostStatus, metricLabel, metricNumber, metricText, trimNum } from '../format';
import { IconDatabase, IconMonitor } from '../Icons';

interface HostOverview extends OverviewData {
  alerts: AlertEvent[];
  agent?: AgentNode | null;
}

export default function HostDetailPage() {
  const { id } = useParams();
  const navigate = useNavigate();
  const { markUpdated } = useShell();
  const { data, loading, error, reload } = useAsync<HostOverview>(async () => {
    const ov = await api<HostOverview>(`/api/hosts/${id}/overview`);
    markUpdated();
    return { ...ov, alerts: ov.alerts || [], agent: ov.agent || null };
  }, [id]);
  useRefreshOnTick(reload);

  const host = data?.host;
  const live = host?.status === 'ONLINE';
  const st = hostStatus(host?.status || 'UNKNOWN');
  const history = data?.history || {};

  if (loading && !data) return <div className="card loading-card"><Spinner /> 加载中…</div>;
  if (error && !data) return <ErrorBanner message={error} onRetry={() => void reload(false)} />;
  if (!host) return <EmptyState>主机不存在</EmptyState>;

  const L = host.latest || {};
  const trend = (m: string) => (history[m] || []).map((p) => (p.status === 'OK' && p.value !== null ? Number(p.value) : null));
  const activeAlerts = data?.alerts.filter((a) => a.status === 'ACTIVE') || [];
  const agent = data?.agent;

  return (
    <>
      <PageTabs items={[
        { label: '主机', to: '/hosts', icon: <IconMonitor size={16} /> },
        { label: '数据库', to: '/databases', icon: <IconDatabase size={16} /> },
      ]} />
      <div className="content-inner" data-testid="host-detail">
        <div className="detail-head">
          <div className="detail-title">
            <button type="button" className="link-btn" onClick={() => navigate('/hosts')}>主机</button>
            <span className="crumb-sep">/</span>
            <h2>{host.name}</h2>
            <StatusBadge tone={st.tone} text={st.text} />
            {!live && <span className="detail-unknown-hint">已失联或状态未知：数值不显示过期缓存</span>}
          </div>
          <div className="detail-tabs">
            <span className="detail-subtab active">概览</span>
          </div>
        </div>

        {error && <ErrorBanner message={error} onRetry={() => void reload(false)} />}

        <div className="detail-grid">
          <section className="card detail-card" data-testid="host-basic-info">
            <div className="card-title">主机基础信息</div>
            <dl className="kv-grid">
              <div><dt>内网 IP</dt><dd>{host.innerIp || '未配置'}</dd></div>
              <div><dt>外网 IP</dt><dd>{host.outerIp || '—'}</dd></div>
              <div><dt>操作系统</dt><dd>{host.osVersion || host.os || '—'}</dd></div>
              <div><dt>架构</dt><dd>{host.arch || '—'}</dd></div>
              <div><dt>CPU</dt><dd>{host.cpuCores ? `${host.cpuCores}核` : '—'}</dd></div>
              <div><dt>内存</dt><dd>{host.memTotalMb ? `${trimNum(host.memTotalMb)} MB（约 ${trimNum(host.memTotalMb / 1024)} GB）` : '—'}</dd></div>
              <div><dt>磁盘</dt><dd>{host.diskTotalMb ? `${trimNum(host.diskTotalMb / 1024)} GB` : '—'}</dd></div>
              <div><dt>运行时长</dt><dd>{live ? fmtUptime(L['host.uptime_seconds']?.status === 'OK' ? L['host.uptime_seconds'].value : null) : '—'}</dd></div>
              <div><dt>注册时间</dt><dd>{fmtTime(host.registeredAt)}</dd></div>
              <div><dt>最近心跳</dt><dd>{fmtTime(host.lastHeartbeatAt)}</dd></div>
              <div><dt>最近上报</dt><dd>{fmtTime(host.lastReportAt)}</dd></div>
              <div><dt>IP 列表</dt><dd>{(host.ipList || []).join(', ') || '—'}</dd></div>
            </dl>
          </section>

          <section className="card detail-card" data-testid="host-agent-info">
            <div className="card-title">代理信息</div>
            <dl className="kv-grid">
              <div><dt>Agent 状态</dt><dd><StatusBadge tone={st.tone} text={st.text} /></dd></div>
              <div><dt>Agent 版本</dt><dd>{agent?.version || '—'}</dd></div>
              <div><dt>能力</dt><dd>{(agent?.capabilities || []).join(', ') || '—'}</dd></div>
              <div><dt>Agent 密钥</dt><dd className="mono small">{agent?.agentKeyMasked || '—'}</dd></div>
              <div><dt>最近心跳距今</dt><dd>{live && host.heartbeatAgeSec !== null && host.heartbeatAgeSec !== undefined ? `${host.heartbeatAgeSec}s` : '—'}</dd></div>
              <div><dt>主机 ID / Agent ID</dt><dd className="mono small">{host.id} / {host.agentId}</dd></div>
              <div><dt>告警</dt><dd>{live ? (activeAlerts.length ? `${activeAlerts.length} 条活动告警` : '无活动告警') : '—'}</dd></div>
              <div><dt>健康度</dt><dd title="W0-B 未实现主机健康度口径，不展示假数值">--（W0-B 不提供）</dd></div>
            </dl>
            <div className="form-hint">Agent 仅主动出站（无入站端口）。主机失联阈值 <code>mf_invalid_time</code>（默认 180s）。</div>
          </section>
        </div>

        <section className="card detail-card" data-testid="host-metrics">
          <div className="card-title">资源使用情况（已采指标 · 最新样本）</div>
          <div className="metric-tile-row">
            <MetricTile label="CPU使用率" value={metricText('host.cpu.usage_percent', L['host.cpu.usage_percent'], live)} bar={metricNumber('host.cpu.usage_percent', L['host.cpu.usage_percent'], live)} tone="blue"
              sub={recordedAt(L['host.cpu.usage_percent'])} hint="host.cpu.usage_percent" />
            <MetricTile label="内存使用率" value={metricText('host.memory.usage_percent', L['host.memory.usage_percent'], live)} bar={metricNumber('host.memory.usage_percent', L['host.memory.usage_percent'], live)} tone="orange"
              sub={recordedAt(L['host.memory.usage_percent'])} hint="host.memory.usage_percent" />
            <MetricTile label="交换区使用率" value={metricText('host.swap.usage_percent', L['host.swap.usage_percent'], live)} bar={metricNumber('host.swap.usage_percent', L['host.swap.usage_percent'], live)} tone="orange"
              sub={recordedAt(L['host.swap.usage_percent'])} hint="host.swap.usage_percent" />
            <MetricTile label="文件系统使用率" value={metricText('host.disk.usage_percent', L['host.disk.usage_percent'], live)} bar={metricNumber('host.disk.usage_percent', L['host.disk.usage_percent'], live)} tone="blue"
              sub={recordedAt(L['host.disk.usage_percent'])} hint="host.disk.usage_percent" />
          </div>

          <div className="trend-row">
            <TrendCard title="CPU使用率趋势" unit="%" data={trend('host.cpu.usage_percent')} color="#2f6bff" />
            <TrendCard title="内存使用率趋势" unit="%" data={trend('host.memory.usage_percent')} color="#f08a24" />
            <TrendCard title="交换区使用率趋势" unit="%" data={trend('host.swap.usage_percent')} color="#e2a100" />
            <TrendCard title="1分钟平均负载趋势" unit="" data={trend('host.load.1m')} color="#18a07c" />
          </div>

          <div className="card-subtitle">全部已采指标（12 项）</div>
          <div className="table-scroll">
            <table className="table detail-metric-table" data-testid="host-metric-table">
              <thead><tr><th>指标</th><th>指标名</th><th>最新值</th><th>单位</th><th>状态</th><th>采集时间</th><th>说明</th></tr></thead>
              <tbody>
                {HOST_METRICS.map((m) => {
                  const s = live ? L[m] : undefined;
                  return (
                    <tr key={m}>
                      <td>{metricLabel(m)}</td>
                      <td className="mono small">{m}</td>
                      <td><strong>{metricText(m, live ? L[m] : undefined, live)}</strong></td>
                      <td>{s?.unit || '—'}</td>
                      <td>{live ? <SampleStatus sample={s} /> : <span className="muted">—</span>}</td>
                      <td>{live ? fmtTime(s?.collectedAt) : '—'}</td>
                      <td className="muted small">{live && s?.status === 'ERROR' ? (s.error || '采集失败') : ''}</td>
                    </tr>
                  );
                })}
              </tbody>
            </table>
          </div>
          <div className="form-hint">
            未采项（磁盘读等待、磁盘写等待等）不展示假数据；数据库级 CPU/内存/IO 指标不在 W0-B 范围（W1）。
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
                  {data!.alerts.map((a) => (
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

export const HOST_METRICS = [
  'host.cpu.usage_percent', 'host.memory.usage_percent', 'host.swap.usage_percent', 'host.disk.usage_percent',
  'host.load.1m', 'host.load.5m', 'host.load.15m', 'host.net.rx_kbps', 'host.net.tx_kbps',
  'host.disk.read_kbps', 'host.disk.write_kbps', 'host.uptime_seconds',
];

export function recordedAt(s?: { collectedAt?: string | null; receivedAt?: string | null }): string {
  if (!s) return '暂无样本';
  return s.collectedAt ? `采集于 ${fmtTime(s.collectedAt)}` : '暂无样本';
}

export function SampleStatus({ sample }: { sample?: { status: string; error?: string | null } }) {
  if (!sample) return <span className="muted">无样本（—）</span>;
  if (sample.status === 'OK') return <span className="sample-ok">OK</span>;
  if (sample.status === 'ERROR') return <span className="sample-error" title={sample.error || ''}>ERROR</span>;
  if (sample.status === 'NO_DATA') return <span className="sample-nodata">NO_DATA</span>;
  return <span className="muted">{sample.status}</span>;
}

export function TrendCard({ title, unit, data, color }: { title: string; unit: string; data: (number | null)[]; color: string }) {
  const pts = data.filter((v): v is number => v !== null && Number.isFinite(v));
  const latest = pts.length ? pts[pts.length - 1] : null;
  const min = pts.length ? Math.min(...pts) : null;
  const max = pts.length ? Math.max(...pts) : null;
  return (
    <div className="trend-card">
      <div className="trend-head">
        <span className="trend-title">{title}</span>
        <span className="trend-latest">{latest === null ? '暂无趋势' : `${trimNum(latest)}${unit}`}</span>
      </div>
      <Sparkline data={data} width={210} height={48} color={color} />
      <div className="trend-range">
        <span>最小 {min === null ? '—' : trimNum(min)}</span><span>最大 {max === null ? '—' : trimNum(max)}</span><span>{data.length} 点</span>
      </div>
    </div>
  );
}
