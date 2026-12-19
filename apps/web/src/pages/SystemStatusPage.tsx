import React from 'react';
import { api, errorMessage } from '../api';
import { useAsync, ErrorBanner, EmptyState, Spinner } from '../ui';
import { useRefreshOnTick, useShell } from '../Shell';
import { fmtTime } from '../format';
import { SystemTabs } from './SystemTabs';

export default function SystemStatusPage() {
  const { markUpdated } = useShell();
  const { data, loading, error, reload } = useAsync<any>(async () => {
    const r = await api<any>('/api/system/status');
    markUpdated(); return r;
  }, []);
  useRefreshOnTick(reload);
  if (loading && !data) return <div className="card loading-card"><Spinner /> 加载中…</div>;
  if (error && !data) return <ErrorBanner message={error} onRetry={() => void reload(false)} />;
  const s = data || {};
  const db = s.database || {};
  const agents = s.agents || {};
  const jobs = s.jobs || [];
  const last = s.lastTimes || {};
  const storage = s.storage || {};
  const gb = (n?: number) => n == null ? '—' : (n / 1024 / 1024 / 1024).toFixed(2) + ' GB';
  return (
    <div>
      <SystemTabs />
      <div className="content-inner">
        <div className="toolbar"><div className="toolbar-title">系统状态（仅管理员）</div><div className="toolbar-spacer" />
          <span className="small muted">运行时长 {s.uptimeSec ?? '—'} 秒 · 平台版本 {s.platformVersion || '—'}</span></div>
        <div className="grid-cards" data-testid="system-status">
          <div className="card"><h4>元数据库</h4>
            <div>连通：<strong>{db.connected ? 'UP' : (db.connected === false ? 'DOWN' : '—')}</strong></div>
            <div>schema 版本：{db.schemaVersion || '—'}（共 {db.migrationCount ?? '—'} 个版本，{db.tableCount ?? '—'} 张表）</div>
            {db.error ? <div className="small muted">{db.error}</div> : null}
          </div>
          <div className="card"><h4>Agent 在线</h4>
            <div>总数 {agents.total ?? '—'} · 在线 {agents.online ?? '—'} · 失联 {agents.offline ?? '—'}</div>
            <div className="small muted">版本分布：{(agents.versionDistribution || []).map((v: any) => (v.VERSION || v.version || '?') + ' × ' + (v.CNT ?? v.cnt)).join('，') || '—'}</div>
          </div>
          <div className="card"><h4>存储</h4>
            <div>数据目录：{storage.dataDirConfigured ? '可读' : '不可读'} · 文件 {storage.dataFiles ?? '—'} 个 / {gb(storage.dataBytes)}</div>
            <div>磁盘可用 {gb(storage.usableBytes)} / 总 {gb(storage.totalBytes)}</div>
          </div>
          <div className="card"><h4>最近活动</h4>
            <div>最近汇总：{last.lastRollupAt || '—'}</div>
            <div>最近通知发送：{last.lastNotificationSentAt || '—'}</div>
            <div>最近深度快照：{last.lastDeepSnapshotAt || '—'}</div>
            <div>最近巡检：{last.lastInspectionAt || '—'}</div>
          </div>
        </div>
        <div className="card table-card" style={{ marginTop: 12 }}>
          <div className="toolbar"><div className="toolbar-title">后台任务租约与最近执行</div></div>
          <div className="table-scroll"><table className="table">
            <thead><tr><th>任务</th><th>最近状态</th><th>最近运行</th><th>最近成功</th><th>最近失败</th><th>失败信息</th><th>租约到期</th></tr></thead>
            <tbody>{jobs.length === 0 ? <tr><td colSpan={7}><EmptyState>暂无后台任务记录</EmptyState></td></tr> : jobs.map((j: any, i: number) => <tr key={i}>
              <td className="mono">{j.jobName}</td><td>{j.lastStatus || '—'}</td><td className="small">{j.lastRunAt || '—'}</td>
              <td className="small">{j.lastSuccessAt || '—'}</td><td className="small">{j.lastFailureAt || '—'}</td>
              <td className="small">{j.lastFailureMessage || '—'}</td><td className="small">{j.leaseUntil || '—'}</td>
            </tr>)}</tbody>
          </table></div>
        </div>
        <div className="form-hint" style={{ marginTop: 10 }}>所有字段来自真实查询；未接入的指标不显示（不以 0 或“绿色”冒充成功）。后台任务执行历史来自 JOB_RUN_LOG/租约表。</div>
      </div>
    </div>
  );
}