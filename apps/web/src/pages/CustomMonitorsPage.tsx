import React, { useState } from 'react';
import { api, errorMessage } from '../api';
import { useAsync, ErrorBanner, EmptyState, Modal, Spinner, useToast, StatusBadge } from '../ui';
import { useRefreshOnTick, useShell } from '../Shell';
import OpsTabs from './OpsTabs';

interface CustomMonitor { id: number; name: string; monitorType: string; targetType: string; targetId: number; targetName?: string; definition: string; intervalSec: number; timeoutMs: number; enabled: boolean; version: number; lastRunAt?: string | null }

export default function CustomMonitorsPage() {
  const toast = useToast();
  const { can, markUpdated } = useShell();
  const canManage = can('custom.manage');
  const [editing, setEditing] = useState<CustomMonitor | null | undefined>(undefined);
  const [runsFor, setRunsFor] = useState<CustomMonitor | null>(null);
  const [runs, setRuns] = useState<any[]>([]);
  const { data, loading, error, reload } = useAsync<{ items: CustomMonitor[]; scriptEnabled?: boolean }>(async () => {
    const r = await api<{ items: CustomMonitor[]; scriptEnabled?: boolean }>('/api/custom-monitors');
    markUpdated();
    return r;
  }, []);
  useRefreshOnTick(reload);
  const items = data?.items || [];
  async function remove(m: CustomMonitor) {
    if (!window.confirm('确认删除自定义监控「' + m.name + '」？')) return;
    try { await api('/api/custom-monitors/' + m.id, { method: 'DELETE' }); toast('已删除', 'ok'); await reload(true); }
    catch (e) { toast(errorMessage(e), 'error'); }
  }
  async function openRuns(m: CustomMonitor) {
    setRunsFor(m);
    try { const r = await api<{ items: any[] }>('/api/custom-monitors/' + m.id + '/runs?limit=50'); setRuns(r.items || []); }
    catch (e) { toast(errorMessage(e), 'error'); setRuns([]); }
  }
  return (
    <>
      <OpsTabs />
      <div className="content-inner">
        <div className="toolbar">
          <div className="toolbar-title">自定义监控（Agent 路径）</div>
          <div className="toolbar-spacer" />
          <span className="small muted">脚本执行开关：{data?.scriptEnabled ? '已开启' : '关闭（默认）'}</span>
          {canManage && <button type="button" className="btn btn-primary" data-testid="custom-add-btn" onClick={() => setEditing(null)}>新建监控</button>}
        </div>
        <div className="form-hint" style={{ marginBottom: 10 }}>
          SQL 与脚本都由目标主机上的 Agent 执行（平台通过 configVersion 下发定义，结果走 /agent/custom-results）；
          平台不直接连接目标库。SQL 使用平台下发的数据库凭据，仅允许只读 SELECT/WITH；脚本类需管理员在系统配置开启 agent_script_enabled。
        </div>
        {error && <ErrorBanner message={error} onRetry={() => void reload(false)} />}
        {loading && !data && <div className="card loading-card"><Spinner /> 加载中…</div>}
        {data && <div className="card table-card"><div className="table-scroll"><table className="table" data-testid="custom-monitors-table">
          <thead><tr><th>名称</th><th>类型</th><th>目标</th><th>周期(s)</th><th>超时(ms)</th><th>版本</th><th>启用</th><th>最近运行</th><th>操作</th></tr></thead>
          <tbody>
            {items.length === 0 && <tr><td colSpan={9}><EmptyState>暂无自定义监控</EmptyState></td></tr>}
            {items.map((m) => <tr key={m.id}>
              <td><strong>{m.name}</strong><div className="small muted">{m.monitorType} · {m.definition.slice(0, 80)}</div></td>
              <td>{m.monitorType}</td><td>{m.targetType} {m.targetName || ('#' + m.targetId)}</td>
              <td>{m.intervalSec}</td><td>{m.timeoutMs}</td><td>v{m.version}</td><td>{m.enabled ? '启用' : '停用'}</td>
              <td className="small">{m.lastRunAt || '—'}</td>
              <td className="ops-cell">
                <button type="button" className="link-btn" onClick={() => void openRuns(m)}>结果历史</button>
                {canManage && <button type="button" className="link-btn" onClick={() => setEditing(m)}>编辑</button>}
                {canManage && <button type="button" className="link-btn" onClick={() => void remove(m)}>删除</button>}
              </td>
            </tr>)}
          </tbody>
        </table></div></div>}
      </div>
      {editing !== undefined && <MonitorEditor value={editing} onClose={() => setEditing(undefined)} onSaved={() => { setEditing(undefined); void reload(true); }} />}
      {runsFor && <Modal title={'执行历史 · ' + runsFor.name} onClose={() => setRunsFor(null)} width={1000} footer={<button type="button" className="btn" onClick={() => setRunsFor(null)}>关闭</button>}>
        <div className="table-scroll"><table className="table">
          <thead><tr><th>执行ID</th><th>状态</th><th>值</th><th>结果</th><th>错误</th><th>耗时(ms)</th><th>开始/完成</th></tr></thead>
          <tbody>{runs.length === 0 ? <tr><td colSpan={7}><EmptyState>暂无结果（等待 Agent 按周期执行并回传）</EmptyState></td></tr> : runs.map((r: any) => <tr key={r.id}>
            <td className="mono small">{r.executionId}</td><td><StatusBadge tone={(r.status === 'SUCCESS' ? 'ok' : r.status === 'TIMEOUT' ? 'warn' : 'bad') as any} text={r.status} /></td>
            <td>{r.value ?? '—'}</td><td className="small" style={{ maxWidth: 300, whiteSpace: 'pre-wrap' }}>{r.resultText || '—'}</td>
            <td className="small">{r.errorText || '—'}</td><td>{r.elapsedMs ?? '—'}</td><td className="small">{r.startedAt || '—'} / {r.finishedAt || '—'}</td>
          </tr>)}</tbody>
        </table></div>
      </Modal>}
    </>
  );
}

function MonitorEditor({ value, onClose, onSaved }: { value: CustomMonitor | null; onClose: () => void; onSaved: () => void }) {
  const toast = useToast();
  const [name, setName] = useState(value?.name || '');
  const [type, setType] = useState(value?.monitorType || 'SQL');
  const [targetType, setTargetType] = useState(value?.targetType || 'DB');
  const [targetId, setTargetId] = useState(value ? String(value.targetId) : '');
  const [definition, setDefinition] = useState(value?.definition || 'SELECT COUNT(*) FROM V$SESSIONS');
  const [intervalSec, setIntervalSec] = useState(value?.intervalSec || 60);
  const [timeoutMs, setTimeoutMs] = useState(value?.timeoutMs || 10000);
  const [enabled, setEnabled] = useState(value?.enabled ?? true);
  const [targets, setTargets] = useState<{ id: number; name: string }[]>([]);
  const [busy, setBusy] = useState(false);
  React.useEffect(() => {
    const path = targetType === 'HOST' ? '/api/hosts' : '/api/db-instances';
    api<{ items: any[] }>(path).then((r) => setTargets(r.items || [])).catch(() => setTargets([]));
  }, [targetType]);
  async function save() {
    setBusy(true);
    try {
      const body = { name, monitorType: type, targetType, targetId: Number(targetId), definition, intervalSec, timeoutMs, enabled };
      if (value) await api('/api/custom-monitors/' + value.id, { method: 'PUT', body });
      else await api('/api/custom-monitors', { method: 'POST', body });
      toast('已保存', 'ok'); onSaved();
    } catch (e) { toast(errorMessage(e), 'error'); } finally { setBusy(false); }
  }
  return <Modal title={value ? '编辑自定义监控' : '新建自定义监控'} onClose={onClose} width={720}
    footer={<><button type="button" className="btn" onClick={onClose}>取消</button><button type="button" className="btn btn-primary" disabled={busy} onClick={() => void save()}>保存</button></>}>
    <div className="form-row"><label>名称</label><input className="input" value={name} onChange={(e) => setName(e.target.value)} /></div>
    <div className="form-row"><label>类型</label><select className="input" value={type} onChange={(e) => { setType(e.target.value); if (e.target.value === 'SQL') setTargetType('DB'); }}><option value="SQL">SQL</option><option value="SCRIPT">SCRIPT</option></select></div>
    <div className="form-row"><label>目标类型</label><select className="input" value={targetType} onChange={(e) => { setTargetType(e.target.value); setTargetId(''); }} disabled={type === 'SQL'}><option value="DB">DB</option><option value="HOST">HOST</option></select></div>
    <div className="form-row"><label>目标</label><select className="input" value={targetId} onChange={(e) => setTargetId(e.target.value)}><option value="">请选择</option>{targets.map((t) => <option key={t.id} value={t.id}>{t.name}</option>)}</select></div>
    <div className="form-row"><label>定义（SQL 或脚本）</label><textarea className="input mono" rows={6} value={definition} onChange={(e) => setDefinition(e.target.value)} /></div>
    <div className="form-row"><label>执行周期(s)</label><input className="input" type="number" value={intervalSec} onChange={(e) => setIntervalSec(Number(e.target.value))} /></div>
    <div className="form-row"><label>超时(ms)</label><input className="input" type="number" value={timeoutMs} onChange={(e) => setTimeoutMs(Number(e.target.value))} /></div>
    <div className="form-row"><label>启用</label><input type="checkbox" checked={enabled} onChange={(e) => setEnabled(e.target.checked)} /></div>
  </Modal>;
}