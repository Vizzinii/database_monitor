import React, { useMemo, useState } from 'react';
import { useNavigate, useLocation } from 'react-router-dom';
import { api, alertPlatformApi, errorMessage } from '../api';
import type { AlertEvent, AlertRule, AlertEventAction } from '../types';
import { useAsync, ErrorBanner, EmptyState, Spinner, SeverityBadge, Modal, useToast } from '../ui';
import { useRefreshOnTick, useShell, PageTabs } from '../Shell';
import { fmtTime, eventStatusText, metricLabel, compareText, isOpenEvent } from '../format';
import { IconAlert, IconBell, IconDatabase, IconHost } from '../Icons';
import { AlertTabs } from './AlertTabs';

export default function AlertsPage() {
  const navigate = useNavigate();
  const { markUpdated } = useShell();
  const toast = useToast();
  const [status, setStatus] = useState('');
  const [type, setType] = useState('');
  const [q, setQ] = useState('');
  const [logEvent, setLogEvent] = useState<AlertEvent | null>(null);
  const [logActions, setLogActions] = useState<AlertEventAction[]>([]);
  const [logBusy, setLogBusy] = useState(false);

  const { data, loading, error, reload } = useAsync<{ events: AlertEvent[]; rules: AlertRule[] }>(async () => {
    const [e, r] = await Promise.all([
      api<{ items: AlertEvent[] }>('/api/alert-events?limit=300'),
      api<{ items: AlertRule[] }>('/api/alert-rules'),
    ]);
    markUpdated();
    return { events: e.items || [], rules: r.items || [] };
  });
  useRefreshOnTick(reload);

  const events = data?.events || [];
  const rules = data?.rules || [];
  const canManageAlerts = useShell().can('alert.manage');
  const active = events.filter((e) => isOpenEvent(e.status));
  const filtered = useMemo(() => events.filter((e) => {
    if (status && (status === 'ACTIVE' ? !isOpenEvent(e.status) : e.status !== status)) return false;
    if (type && e.resourceType !== type) return false;
    if (q.trim()) {
      const needle = q.trim().toLowerCase();
      const hay = `${e.ruleName || ''} ${e.resourceName || ''} ${e.metric || ''} ${e.message || ''}`.toLowerCase();
      if (!hay.includes(needle)) return false;
    }
    return true;
  }), [events, status, type, q]);

  const sevCount = (sev: string) => active.filter((e) => e.severity === sev).length;

  async function openLog(e: AlertEvent) {
    setLogEvent(e);
    setLogActions([]);
    try { setLogActions(await alertPlatformApi.actions(e.id)); } catch (er) { toast(errorMessage(er), 'error'); }
  }
  async function dispose(e: AlertEvent, action: 'acknowledge' | 'ignore' | 'close') {
    setLogBusy(true);
    try {
      await alertPlatformApi.dispose(e.id, action, '');
      toast(action === 'acknowledge' ? '已认领告警' : action === 'ignore' ? '已忽略告警' : '已关闭告警（终态）', 'ok');
      await reload(true);
      if (logEvent && logEvent.id === e.id) { try { setLogActions(await alertPlatformApi.actions(e.id)); } catch { /* ignore */ } }
    } catch (er) { toast(errorMessage(er), 'error'); } finally { setLogBusy(false); }
  }

  return (
    <>
      <AlertTabs active="events" />
      <div className="content-inner">
        <div className="card alert-summary-row" data-testid="alerts-summary">
          <div className="alert-sum-item"><div className="alert-sum-num">{active.length}</div><div className="alert-sum-label">活动告警</div></div>
          <div className="alert-sum-sep" />
          <div className="alert-sum-item"><div className="alert-sum-num text-red">{sevCount('CRITICAL')}</div><div className="alert-sum-label">严重</div></div>
          <div className="alert-sum-item"><div className="alert-sum-num text-orange">{sevCount('WARN')}</div><div className="alert-sum-label">一般</div></div>
          <div className="alert-sum-item"><div className="alert-sum-num text-yellow">{sevCount('INFO')}</div><div className="alert-sum-label">轻微</div></div>
          <div className="alert-sum-sep" />
          <div className="alert-sum-item"><div className="alert-sum-num">{active.filter((e) => e.resourceType === 'DB').length}</div><div className="alert-sum-label">数据库告警</div></div>
          <div className="alert-sum-item"><div className="alert-sum-num">{active.filter((e) => e.resourceType === 'HOST').length}</div><div className="alert-sum-label">主机告警</div></div>
          <div className="alert-sum-item"><div className="alert-sum-num">{active.filter((e) => e.resourceType === 'PROCESS').length}</div><div className="alert-sum-label">进程告警</div></div>
          <div className="toolbar-spacer" />
          <div className="alert-sum-note">规则 {rules.length} 条（启用 {rules.filter((r) => r.enabled).length} 条）</div>
          <button type="button" className="btn btn-primary" onClick={() => navigate('/alerts/rules')} data-testid="goto-rules-btn">管理告警规则</button>
        </div>

        <div className="toolbar">
          <div className="toolbar-title">告警事件（{events.length}）</div>
          <div className="filter-group" role="group" aria-label="按状态筛选">
            {[{ v: '', l: '全部' }, { v: 'ACTIVE', l: '未恢复' }, { v: 'ACKNOWLEDGED', l: '已认领' }, { v: 'IGNORED', l: '已忽略' }, { v: 'CLOSED', l: '已关闭' }, { v: 'RESOLVED', l: '已恢复' }].map((o) => (
              <button key={o.v} type="button" className={`chip ${status === o.v ? 'chip-active' : ''}`} onClick={() => setStatus(o.v)} data-testid={`filter-status-${o.v || 'all'}`}>{o.l}</button>
            ))}
          </div>
          <div className="filter-group" role="group" aria-label="按对象类型筛选">
            {[{ v: '', l: '全部对象' }, { v: 'DB', l: '数据库' }, { v: 'HOST', l: '主机' }, { v: 'PROCESS', l: '进程' }].map((o) => (
              <button key={o.v} type="button" className={`chip ${type === o.v ? 'chip-active' : ''}`} onClick={() => setType(o.v)}>{o.l}</button>
            ))}
          </div>
          <div className="toolbar-spacer" />
          <div className="search-box">
            <input placeholder="规则名 / 对象 / 指标" value={q} onChange={(e) => setQ(e.target.value)} aria-label="搜索告警" />
          </div>
        </div>

        {error && <ErrorBanner message={error} onRetry={() => void reload(false)} />}
        {loading && !data && <div className="card loading-card"><Spinner /> 加载中…</div>}

        {data && (
          <div className="card table-card">
            <div className="table-scroll">
              <table className="table event-table" data-testid="alert-events-table">
                <thead>
                  <tr>
                    <th style={{ minWidth: 74 }}>状态</th>
                    <th style={{ minWidth: 62 }}>级别</th>
                    <th style={{ minWidth: 150 }}>规则</th>
                    <th style={{ minWidth: 170 }}>告警对象</th>
                    <th style={{ minWidth: 170 }}>指标 / 条件</th>
                    <th style={{ minWidth: 78 }}>触发值</th>
                    <th style={{ minWidth: 78 }}>最新值</th>
                    <th style={{ minWidth: 62 }}>连续次数</th>
                    <th style={{ minWidth: 150 }}>开始时间</th>
                    <th style={{ minWidth: 150 }}>恢复时间</th>
                    <th style={{ minWidth: 150 }}>最后评估</th>
                    <th style={{ minWidth: 240 }}>消息</th>
                    <th style={{ minWidth: 160 }}>处置</th>
                  </tr>
                </thead>
                <tbody>
                  {filtered.length === 0 && (
                    <tr><td colSpan={13}><EmptyState>{events.length === 0 ? '暂无告警' : '没有匹配的告警事件'}</EmptyState></td></tr>
                  )}
                  {filtered.map((e) => (
                    <tr key={e.id} data-event-id={e.id} data-event-status={e.status} data-event-severity={e.severity || ''}>
                      <td>{isOpenEvent(e.status) ? <span className="event-active">{eventStatusText(e.status)}</span> : <span className="event-resolved">{eventStatusText(e.status)}</span>}</td>
                      <td><SeverityBadge severity={e.severity} solid /></td>
                      <td>{e.ruleName}</td>
                      <td>
                        <span className={`res-tag ${e.resourceType === 'DB' ? 'res-db' : 'res-host'}`}>
                          {e.resourceType === 'DB' ? <IconDatabase size={13} /> : <IconHost size={13} />}
                        </span>
                        <button type="button" className="link-btn" onClick={() => navigate(e.resourceType === 'DB' ? `/databases/${e.resourceId}` : `/hosts/${e.resourceId}`)}>{e.resourceName}</button>
                        <span className="muted small"> #{e.resourceId}</span>
                      </td>
                      <td>
                        <div>{metricLabel(e.metric || '')}</div>
                        <div className="muted small mono">{e.metric} {compareText(e.compareOp, e.thresholdValue)}</div>
                      </td>
                      <td>{e.triggerValue ?? '—'}</td>
                      <td><strong>{e.lastValue ?? '—'}</strong></td>
                      <td>{e.consecutiveCount}</td>
                      <td>{fmtTime(e.startedAt)}</td>
                      <td>{e.resolvedAt ? fmtTime(e.resolvedAt) : '—'}</td>
                      <td>{fmtTime(e.lastEvaluatedAt)}</td>
                      <td className="small msg-cell" title={e.message || ''}>{e.message || '—'}</td>
                      <td className="ops-cell">
                        {canManageAlerts && e.status === 'ACTIVE' && <button type="button" className="link-btn" disabled={logBusy} onClick={() => void dispose(e, 'acknowledge')}>认领</button>}
                        {canManageAlerts && (e.status === 'ACTIVE' || e.status === 'ACKNOWLEDGED') && <button type="button" className="link-btn" disabled={logBusy} onClick={() => void dispose(e, 'ignore')}>忽略</button>}
                        {canManageAlerts && isOpenEvent(e.status) && <button type="button" className="link-btn" disabled={logBusy} onClick={() => void dispose(e, 'close')}>关闭</button>}
                        {canManageAlerts && e.status === 'IGNORED' && <button type="button" className="link-btn" disabled={logBusy} onClick={() => void dispose(e, 'acknowledge')}>认领</button>}
                        <button type="button" className="link-btn" onClick={() => void openLog(e)}>处理记录</button>
                      </td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
            <div className="table-foot-note">
              状态机：命中连续计数（首次不报警）→ 第 N 次（且满足持续时间）创建一条“活动”事件 → 重复命中只更新同一条（不新建）→
              正常非命中样本自动“已恢复”；采集失败（ERROR）与无数据（NO_DATA）不参与评估：不误报、不消警。
              W2 处置：认领（ACTIVE/IGNORED → ACKNOWLEDGED）· 忽略（ACTIVE/ACKNOWLEDGED → IGNORED）· 关闭（未恢复 → CLOSED 终态）。
              非法状态转换返回 409。关闭后条件恢复只清零连续计数，不自动重新打开；已恢复/已关闭事件保留完整历史。
            </div>
          </div>
        )}
      </div>
      {logEvent && (
        <Modal title={'告警处理记录 - #' + logEvent.id} onClose={() => setLogEvent(null)} width={640} testId="alert-action-log">
          <div className="small muted">{logEvent.ruleName} · {logEvent.resourceName} · 当前状态 {eventStatusText(logEvent.status)}</div>
          {logActions.length === 0 ? <EmptyState>暂无处置记录</EmptyState> : (
            <ul className="w2-action-log">
              {logActions.map((a) => (
                <li key={a.id}>{fmtTime(a.createdAt)} · <strong>{a.actorName || 'system'}</strong> · {a.action}（{a.fromStatus} → {a.toStatus}）{a.note ? ' · ' + a.note : ''}</li>
              ))}
            </ul>
          )}
        </Modal>
      )}
    </>
  );
}
