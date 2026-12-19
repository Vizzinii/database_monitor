import React, { useMemo, useState } from 'react';
import { useNavigate } from 'react-router-dom';
import { overviewApi } from '../api';
import type { OverviewDataW2, ResourceMapData, ResourceMapNode, TopAlertItem } from '../types';
import { useAsync, ErrorBanner, EmptyState, Spinner, SeverityBadge } from '../ui';
import { useRefreshOnTick, useShell, PageTabs } from '../Shell';
import { IconHome, IconMonitor } from '../Icons';
import { TrendSection } from '../MetricViews';

export default function DashboardPage() {
  const navigate = useNavigate();
  const { markUpdated, can } = useShell();
  const [typeFilter, setTypeFilter] = useState('');
  const [selected, setSelected] = useState<ResourceMapNode | null>(null);
  const { data, loading, error, reload } = useAsync<{ ov: OverviewDataW2; top: TopAlertItem[]; map: ResourceMapData }>(async () => {
    const [ov, top, map] = await Promise.all([overviewApi.overview(), overviewApi.topAlerts(10).catch(() => [] as TopAlertItem[]), overviewApi.resourceMap()]);
    markUpdated();
    return { ov, top, map };
  });
  useRefreshOnTick(reload);
  const ov = data?.ov; const map = data?.map;
  const nodes = (map?.nodes || []).filter((n) => !typeFilter || n.resourceType === typeFilter);

  const nodeTone = (n: ResourceMapNode) => {
    if (n.activeAlerts > 0) return 'err';
    if (n.status === 'ONLINE' || n.status === 'RUNNING') return 'ok';
    if (n.status === 'ERROR' || n.status === 'NOT_RUNNING' || n.status === 'OFFLINE') return 'warn';
    return 'unknown';
  };
  const nodeColor = (n: ResourceMapNode) => n.activeAlerts > 0 ? 'var(--red)'
    : (n.status === 'ONLINE' || n.status === 'RUNNING') ? 'var(--ok)'
    : (n.status === 'ERROR' || n.status === 'NOT_RUNNING' || n.status === 'OFFLINE') ? 'var(--orange)' : 'var(--muted)';

  function openNode(n: ResourceMapNode) {
    setSelected(n);
  }

  function openNodeDetail(n: ResourceMapNode) {
    if (n.resourceType === 'HOST') navigate('/hosts/' + n.resourceId);
    else if (n.resourceType === 'DB') navigate('/databases/' + n.resourceId);
    else navigate('/processes');
  }

  return (
    <>
      <PageTabs items={[{ label: '首页', to: '/', icon: <IconHome size={16} /> }, { label: '基础大盘', to: '/dashboard', icon: <IconMonitor size={16} /> }]} />
      <div className="content-inner" data-testid="dashboard-page">
        {error && <ErrorBanner message={error} onRetry={() => void reload(false)} />}
        {loading && !data && <div className="card loading-card"><Spinner /> 加载中…</div>}
        {ov && (
          <>
            <section className="card w2-card" data-testid="dashboard-overview">
              <div className="card-title">基础大盘 · 资源总览</div>
              <div className="w2-stat-row" style={{ marginTop: 10 }}>
                <div className="w2-stat" onClick={() => navigate('/hosts')}>
                  <div className="w2-stat-label">主机</div><div className="w2-stat-num">{ov.hosts.total}</div>
                  <div className="small muted">正常 {ov.hosts.normal} · 告警 {ov.hosts.warning} · 未知 {ov.hosts.unknown}</div>
                </div>
                <div className="w2-stat" onClick={() => navigate('/databases')}>
                  <div className="w2-stat-label">数据库</div><div className="w2-stat-num">{ov.databases.total}</div>
                  <div className="small muted">正常 {ov.databases.normal} · 告警 {ov.databases.warning} · 停止 {ov.databases.stopped}</div>
                </div>
                <div className="w2-stat" onClick={() => navigate('/processes')}>
                  <div className="w2-stat-label">受管进程</div><div className="w2-stat-num">{ov.processes.total}</div>
                  <div className="small muted">运行 {ov.processes.running} · 未运行 {ov.processes.stopped} · 未知 {ov.processes.unknown}</div>
                </div>
                <div className="w2-stat" onClick={() => navigate('/alerts')}>
                  <div className="w2-stat-label">未恢复告警</div><div className="w2-stat-num">{ov.alerts.activeTotal}</div>
                  <div className="small muted">主机 {ov.alerts.hostActive} · 数据库 {ov.alerts.dbActive} · 进程 {ov.alerts.processActive ?? 0}</div>
                </div>
              </div>
            </section>

            <div className="w2-grid" style={{ marginTop: 12 }}>
              <section className="card w2-card" data-testid="dashboard-top-alerts">
                <div className="card-title">告警 TOP 对象（未恢复）</div>
                {(data?.top || []).length === 0 ? <EmptyState>暂无未恢复告警</EmptyState> : (
                  <table className="table">
                    <thead><tr><th>对象</th><th>类型</th><th>告警数</th><th>最高级别</th></tr></thead>
                    <tbody>{(data?.top || []).map((t) => (
                      <tr key={t.resourceType + t.resourceId}>
                        <td>{t.resourceName} <span className="muted small">#{t.resourceId}</span></td>
                        <td><span className="w2-chip">{t.resourceType}</span></td>
                        <td><strong>{t.count}</strong></td>
                        <td><SeverityBadge severity={t.maxSeverity} /></td>
                      </tr>))}</tbody>
                  </table>
                )}
              </section>

              <section className="card w2-card" data-testid="dashboard-resource-map">
                <div className="card-title">资源云点图</div>
                <div className="w2-toolbar" style={{ marginTop: 8 }}>
                  {[{ v: '', l: '全部' }, { v: 'HOST', l: '主机' }, { v: 'DB', l: '数据库' }, { v: 'PROCESS', l: '进程' }].map((o) => (
                    <button key={o.v} type="button" className={'chip' + (typeFilter === o.v ? ' chip-active' : '')} onClick={() => setTypeFilter(o.v)}>{o.l}</button>
                  ))}
                  <span className="muted small">共 {nodes.length} 个资源</span>
                </div>
                {nodes.length === 0 ? <EmptyState>暂无可见资源（或当前账号没有对象授权）。</EmptyState> : (
                  <div className="w2-map-grid">
                    {nodes.map((n) => (
                      <button key={n.resourceType + ':' + n.resourceId} type="button"
                        className={'w2-map-node' + (selected && selected.resourceType === n.resourceType && selected.resourceId === n.resourceId ? ' active' : '')}
                        style={{ borderLeft: '4px solid ' + nodeColor(n) }} data-testid={'rm-node-' + n.resourceType + '-' + n.resourceId}
                        onClick={() => openNode(n)}>
                        <span className="nm">{n.name}</span>
                        <span className="meta">{n.resourceType} · {n.status}{n.activeAlerts > 0 ? ' · 告警 ' + n.activeAlerts : ''}</span>
                      </button>
                    ))}
                  </div>
                )}
                <div className="w2-map-legend">
                  <span><span className="w2-dot w2-dot-ok" />正常</span>
                  <span><span className="w2-dot w2-dot-warn" />异常/未运行/离线</span>
                  <span><span className="w2-dot w2-dot-err" />有未恢复告警</span>
                  <span><span className="w2-dot w2-dot-unknown" />未知</span>
                </div>
                <div className="form-hint">点击节点在下方查看该资源趋势（P2 修复：不再立刻跳离大盘）；“查看详情”进入资源详情。颜色仅由真实状态/告警数映射，不表示虚构的评分；空态不渲染假点。</div>
              </section>
            </div>

            {selected && (
              <section style={{ marginTop: 12 }}>
                <div className="form-hint">已选：{selected.resourceType} / {selected.name}（{selected.resourceId}）
                  {' '}<button type="button" className="link-btn" onClick={() => openNodeDetail(selected)} data-testid="dashboard-node-detail">查看详情</button>
                </div>
                <TrendSection resourceType={selected.resourceType} resourceId={selected.resourceId} testId="dashboard-trend"
                  specs={selected.resourceType === 'HOST' ? [
                    { metric: 'host.cpu.usage_percent', title: 'CPU 使用率', unit: '%', color: '#2f6bff' },
                    { metric: 'host.memory.usage_percent', title: '内存使用率', unit: '%', color: '#18a07c' },
                  ] : selected.resourceType === 'PROCESS' ? [
                    { metric: 'process.cpu.usage_percent', title: '进程 CPU 使用率', unit: '%', color: '#2f6bff' },
                    { metric: 'process.memory.usage_percent', title: '进程内存占用率', unit: '%', color: '#18a07c' },
                  ] : [
                    { metric: 'db.sessions.total', title: '会话总数', unit: '', color: '#2f6bff' },
                    { metric: 'db.qps', title: 'QPS', unit: '/s', color: '#18a07c' },
                  ]} />
              </section>
            )}
          </>
        )}
      </div>
    </>
  );
}
