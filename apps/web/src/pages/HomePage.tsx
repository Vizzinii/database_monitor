import React, { useMemo } from 'react';
import { useNavigate } from 'react-router-dom';
import { api, errorMessage } from '../api';
import type { AlertEvent, DashboardData, OverviewDataW2 } from '../types';
import { useAsync, EmptyState, ErrorBanner, SeverityBadge, Spinner } from '../ui';
import { useRefreshOnTick, useShell, PageTabs } from '../Shell';
import { fmtTime, isOpenEvent } from '../format';
import { IconArrowRight, IconDatabase, IconHome, IconHost } from '../Icons';

interface HomeData {
  dash: DashboardData | null;
  dashError: string | null;
  active: AlertEvent[];
  ov: OverviewDataW2 | null;
}

export default function HomePage() {
  const navigate = useNavigate();
  const { markUpdated, dashboardInterval, pageInterval, can } = useShell();
  const canAlertView = can('alert.view');
  const { data, loading, error, reload } = useAsync<HomeData>(async () => {
    // 无 alert.view 权限的账号不请求告警事件（避免整页 403）；dashboard 失败时单独记错并保留 ErrorBanner，
    // 不能吞成白屏，也不能因为一个接口异常拖垮其它有权限的卡片（R1.4 / P0-4）。
    const [dashRes, active, ov] = await Promise.all([
      api<DashboardData>('/api/dashboard')
        .then((d) => ({ dash: d, dashError: null as string | null }))
        .catch((e) => ({ dash: null as DashboardData | null, dashError: errorMessage(e) })),
      canAlertView
        ? api<{ items: AlertEvent[] }>('/api/alert-events?status=ACTIVE&limit=500').catch(() => ({ items: [] as AlertEvent[] }))
        : Promise.resolve({ items: [] as AlertEvent[] }),
      api<OverviewDataW2>('/api/dashboard/overview').catch(() => null),
    ]);
    markUpdated();
    return { dash: dashRes.dash, dashError: dashRes.dashError, active: active.items || [], ov };
  }, [canAlertView]);
  useRefreshOnTick(reload);

  const dash = data?.dash;
  const dashError = data?.dashError;
  const active = data?.active || [];
  const ov = data?.ov ?? null;
  // 后端按域权限返回 canView*；缺失时退回前端权限点判断（兼容旧响应）。无权限类别不渲染，不显示假 0。
  const canViewHosts = dash?.canViewHosts ?? can('host.view');
  const canViewDatabases = dash?.canViewDatabases ?? can('db.view');
  const canViewAlerts = dash?.canViewAlerts ?? canAlertView;

  const perType = useMemo(() => {
    const empty = () => ({ total: 0, CRITICAL: 0, WARN: 0, INFO: 0 });
    const host = empty();
    const db = empty();
    const process = empty();
    for (const e of active) {
      if (!isOpenEvent(e.status)) continue;
      const target = e.resourceType === 'HOST' ? host : e.resourceType === 'DB' ? db
        : e.resourceType === 'PROCESS' ? process : null;
      if (!target) continue;
      target.total++;
      if (e.severity === 'CRITICAL') target.CRITICAL++;
      else if (e.severity === 'WARN') target.WARN++;
      else target.INFO++;
    }
    return { host, db, process };
  }, [active]);

  const recent = dash?.recentAlerts || [];
  const dbCard = dash?.databases;
  const hostCard = dash?.hosts;
  const dbEmpty = !dbCard || dbCard.total === 0;
  const hostEmpty = !hostCard || hostCard.total === 0;
  const procCard = ov?.processes;
  const inspection7d = ov?.inspection7d;

  return (
    <>
      <PageTabs items={[{ label: '首页', to: '/', icon: <IconHome size={16} /> },
        { label: '基础大盘', to: '/dashboard', icon: <IconHome size={16} /> }]} />
      <div className="content-inner">
        {(error || dashError) && <ErrorBanner message={error || dashError || ''} onRetry={() => void reload(false)} />}
        {loading && !dash && <div className="card loading-card"><Spinner /> 加载中…</div>}

        {dash && (
          <>
            {canViewAlerts && <section className="card alert-overview-card" data-testid="home-alerts">
              <div className="card-title">告警总览</div>
              <div className="alert-overview-body">
                <div className="alert-total">
                  <div className="alert-total-num">{dash.alerts.activeTotal}</div>
                  <div className="alert-total-label">告警数</div>
                </div>
                {canViewDatabases && <div className="alert-type-card" data-testid="home-db-alert-card">
                  <div className="alert-type-title">数据库告警</div>
                  <div className="alert-type-count" data-testid="home-db-alert-count">{perType.db.total}</div>
                  <div className="alert-sev-lines">
                    <SevLine color="dot-red" label="严重" n={perType.db.CRITICAL} />
                    <SevLine color="dot-orange" label="一般" n={perType.db.WARN} />
                    <SevLine color="dot-yellow" label="轻微" n={perType.db.INFO} />
                  </div>
                </div>}
                {canViewHosts && <div className="alert-type-card" data-testid="home-host-alert-card">
                  <div className="alert-type-title">主机告警</div>
                  <div className="alert-type-count" data-testid="home-host-alert-count">{perType.host.total}</div>
                  <div className="alert-sev-lines">
                    <SevLine color="dot-red" label="严重" n={perType.host.CRITICAL} />
                    <SevLine color="dot-orange" label="一般" n={perType.host.WARN} />
                    <SevLine color="dot-yellow" label="轻微" n={perType.host.INFO} />
                  </div>
                </div>}
                {canViewHosts && <div className="alert-type-card" data-testid="home-process-alert-card">
                  <div className="alert-type-title">进程告警</div>
                  <div className="alert-type-count" data-testid="home-process-alert-count">{perType.process.total}</div>
                  <div className="alert-sev-lines">
                    <SevLine color="dot-red" label="严重" n={perType.process.CRITICAL} />
                    <SevLine color="dot-orange" label="一般" n={perType.process.WARN} />
                    <SevLine color="dot-yellow" label="轻微" n={perType.process.INFO} />
                  </div>
                </div>}
                <div className="alert-overview-note">
                  <div>仅统计<strong>活动</strong>告警事件（ACTIVE），已恢复事件不计入。</div>
                  <div>活动告警含已认领/已忽略未恢复事件；进程告警按目标类型 PROCESS 统计。</div>
                  {canAlertView && <button type="button" className="link-btn" onClick={() => navigate('/alerts')}>查看全部告警 <IconArrowRight size={13} /></button>}
                </div>
              </div>
            </section>}

            {canViewDatabases && <section className="card overview-block" data-testid="home-db-overview">
              <div className="overview-head">
                <div className="card-title">数据库总览</div>
                <div className="overview-total">数据库总数：{dbEmpty ? '--' : dbCard!.total}</div>
              </div>
              <div className="stat-box-row">
                <StatBox label="正常运行" value={dbEmpty ? '--' : dbCard!.normal} tone="normal" testId="home-db-normal" onClick={() => navigate('/databases')} />
                <StatBox label="已停止" value={dbEmpty ? '--' : dbCard!.stopped} tone="normal" testId="home-db-stopped" onClick={() => navigate('/databases')} />
                <StatBox label="告警中" value={dbEmpty ? '--' : dbCard!.warning} tone="danger" testId="home-db-warning" onClick={() => navigate('/databases')} />
                <StatBox label="禁用" value={dbEmpty ? '--' : dbCard!.disabled} tone="normal" testId="home-db-disabled" onClick={() => navigate('/databases')} />
                <StatBox label="未知" value={dbEmpty ? '--' : dbCard!.unknown} tone="normal" testId="home-db-unknown" onClick={() => navigate('/databases')} />
              </div>
              {dbEmpty && <EmptyState>当前没有管理任何数据库，请前往“监控 → 数据库”添加实例。</EmptyState>}
            </section>}

            {canViewHosts && <section className="card overview-block" data-testid="home-host-overview">
              <div className="overview-head">
                <div className="card-title">主机总览</div>
                <div className="overview-total">主机总数：{hostEmpty ? '--' : hostCard!.total}</div>
              </div>
              <div className="stat-box-row">
                <StatBox label="正常运行" value={hostEmpty ? '--' : hostCard!.normal} tone="normal" testId="home-host-normal" onClick={() => navigate('/hosts')} />
                <StatBox label="告警中" value={hostEmpty ? '--' : hostCard!.warning} tone="danger" testId="home-host-warning" onClick={() => navigate('/hosts')} />
                <StatBox label="离线" value={hostEmpty ? '--' : (hostCard!.offline ?? 0)} tone="normal" testId="home-host-offline" onClick={() => navigate('/hosts')} />
                <StatBox label="未知" value={hostEmpty ? '--' : hostCard!.unknown} tone="normal" testId="home-host-unknown" onClick={() => navigate('/hosts')} />
              </div>
              {hostEmpty && <EmptyState>当前没有管理任何主机。</EmptyState>}
            </section>}

            {canViewHosts && <section className="card overview-block" data-testid="home-process-overview">
              <div className="overview-head">
                <div className="card-title">进程总览</div>
                <div className="overview-total">受管进程总数：{procCard ? procCard.total : '--'}</div>
                <button type="button" className="link-btn" onClick={() => navigate('/processes')}>查看进程 <IconArrowRight size={13} /></button>
              </div>
              <div className="stat-box-row">
                <StatBox label="运行中" value={procCard ? procCard.running : '--'} tone="normal" testId="home-process-running" onClick={() => navigate('/processes')} />
                <StatBox label="未运行" value={procCard ? procCard.stopped : '--'} tone="normal" testId="home-process-stopped" onClick={() => navigate('/processes')} />
                <StatBox label="未知" value={procCard ? procCard.unknown : '--'} tone="normal" testId="home-process-unknown" onClick={() => navigate('/processes')} />
              </div>
              {procCard && procCard.total === 0 && <EmptyState>尚未登记受管进程。前往“监控 → 进程”登记；仅监控，不提供启停。</EmptyState>}
            </section>}

            {inspection7d && (
              <section className="card overview-block" data-testid="home-inspection-overview">
                <div className="overview-head">
                  <div className="card-title">近 7 天联机巡检</div>
                  <div className="overview-total">运行次数：{inspection7d.total}</div>
                  <button type="button" className="link-btn" onClick={() => navigate('/ops/inspect')}>查看巡检 <IconArrowRight size={13} /></button>
                </div>
                <div className="stat-box-row">
                  <StatBox label="正常/通过" value={inspection7d.total - inspection7d.abnormal} tone="normal" testId="home-inspect-ok" onClick={() => navigate('/ops/inspect')} />
                  <StatBox label="警告/失败/错误" value={inspection7d.abnormal} tone="danger" testId="home-inspect-abnormal" onClick={() => navigate('/ops/inspect')} />
                </div>
              </section>
            )}

            {canViewAlerts && <section className="card latest-alerts-card" data-testid="home-latest-alerts">
              <div className="overview-head">
                <div className="card-title">最新告警实例</div>
                {canAlertView && <button type="button" className="link-btn" onClick={() => navigate('/alerts')}>查看更多 <IconArrowRight size={13} /></button>}
              </div>
              {recent.length === 0 ? (
                <EmptyState>暂无告警</EmptyState>
              ) : (
                <table className="table home-alert-table">
                  <thead>
                    <tr><th style={{ width: '26%' }}>告警对象</th><th>告警详情</th><th style={{ width: '24%' }}>最新一次告警时间</th></tr>
                  </thead>
                  <tbody>
                    {recent.map((e) => (
                        <tr key={e.id} className="clickable" onClick={() => { if (canAlertView) navigate('/alerts'); }}>
                        <td>
                          <span className={`res-tag ${e.resourceType === 'DB' ? 'res-db' : 'res-host'}`}>
                            {e.resourceType === 'DB' ? <IconDatabase size={14} /> : <IconHost size={14} />}
                          </span>
                          <strong>{e.resourceName}</strong>
                        </td>
                        <td>
                          <SeverityBadge severity={e.severity} solid />
                          <span className="alert-line">{e.ruleName}（{e.metric} {e.compareOp} {e.thresholdValue}，当前 {e.lastValue}）</span>
                        </td>
                        <td>{fmtTime(e.lastEvaluatedAt || e.startedAt)}</td>
                      </tr>
                    ))}
                  </tbody>
                </table>
              )}
            </section>}
            {!canViewHosts && !canViewDatabases && !canViewAlerts && (
              <section className="card overview-block" data-testid="home-no-domain-access">
                <EmptyState>当前账号没有首页主机、数据库或告警查看权限，请联系管理员分配资源授权。</EmptyState>
              </section>
            )}
            <div className="home-foot-note">
              首页卡片与各列表使用同一数据源（HOST / DB_INSTANCE / ALERT_EVENT），数量一致；页面自动刷新周期取自系统配置
              （当前首页 {dashboardInterval}s、其他页面 {pageInterval}）。
            </div>
          </>
        )}
      </div>
    </>
  );
}

function SevLine({ color, label, n }: { color: string; label: string; n: number }) {
  return (
    <div className="sev-line">
      <span className={`dot ${color}`} />
      <span className="sev-line-label">{label}</span>
      <span className="sev-line-n">{n}</span>
    </div>
  );
}

function StatBox({ label, value, tone, onClick, testId }: { label: string; value: number | string; tone: 'normal' | 'danger'; onClick: () => void; testId?: string }) {
  return (
    <button type="button" className={`stat-box tone-${tone}`} onClick={onClick} data-testid={testId}>
      <div className="stat-box-label">{label}</div>
      <div className="stat-box-value">{value}</div>
    </button>
  );
}
