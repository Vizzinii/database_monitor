import React, { useMemo, useState } from 'react';
import { api, alertPlatformApi, errorMessage } from '../api';
import type { AlertSilence, AlertConfig, Host, DbInstance, ProcessDef } from '../types';
import { useAsync, ErrorBanner, EmptyState, Modal, ConfirmDialog, Spinner, useToast } from '../ui';
import { useRefreshOnTick, useShell } from '../Shell';
import { fmtTime } from '../format';
import { AlertTabs } from './AlertTabs';

function toLocalInput(d: Date): string {
  const p = (n: number) => String(n).padStart(2, '0');
  return d.getFullYear() + '-' + p(d.getMonth() + 1) + '-' + p(d.getDate()) + 'T' + p(d.getHours()) + ':' + p(d.getMinutes());
}

export default function AlertSilencesPage() {
  const toast = useToast();
  const { markUpdated, can, me } = useShell();
  const canManage = can('alert.manage');
  // W2 二审尾项：GLOBAL 静默与取消后端仅超级管理员可做；非超管不显示该选项/按钮，避免点击后 403。
  const isSuperAdmin = !!me.superAdmin;
  const [creating, setCreating] = useState(false);
  const [cancelling, setCancelling] = useState<AlertSilence | null>(null);
  const [busy, setBusy] = useState(false);
  const { data, loading, error, reload } = useAsync<{ silences: AlertSilence[]; configs: AlertConfig[]; hosts: Host[]; dbs: DbInstance[]; processes: ProcessDef[] }>(async () => {
    const [s, c, h, d, p] = await Promise.all([
      alertPlatformApi.silences(), alertPlatformApi.configs(),
      api<{ items: Host[] }>('/api/hosts').catch(() => ({ items: [] as Host[] })),
      api<{ items: DbInstance[] }>('/api/db-instances').catch(() => ({ items: [] as DbInstance[] })),
      api<{ items: ProcessDef[] }>('/api/processes').catch(() => ({ items: [] as ProcessDef[] })),
    ]);
    markUpdated();
    return { silences: s, configs: c, hosts: h.items || [], dbs: d.items || [], processes: p.items || [] };
  });
  useRefreshOnTick(reload);
  async function doCancel() {
    if (!cancelling) return;
    setBusy(true);
    try { await alertPlatformApi.cancelSilence(cancelling.id); toast('静默已取消', 'ok'); setCancelling(null); await reload(true); }
    catch (e) { toast(errorMessage(e), 'error'); } finally { setBusy(false); }
  }
  return (
    <>
      <AlertTabs active="silences" />
      <div className="content-inner">
        <div className="toolbar">
          <div className="toolbar-title">告警静默（{(data?.silences || []).length}）</div>
          <div className="toolbar-spacer" />
          {canManage && <button type="button" className="btn btn-primary" onClick={() => setCreating(true)} data-testid="silence-add-btn">新建静默</button>}
        </div>
        <div className="form-hint" style={{ marginBottom: 10 }}>
          静默期语义（W2 契约）：<strong>只抑制通知入队</strong>，事件仍按状态机生成/更新并可在告警事件中查看。
          作用域：GLOBAL（全部）/ CONFIG（某告警配置）/ RESOURCE（某 HOST/DB/PROCESS 资源）。静默到期自动失效。
        </div>
        {error && <ErrorBanner message={error} onRetry={() => void reload(false)} />}
        {loading && !data && <div className="card loading-card"><Spinner /> 加载中…</div>}
        {data && (
          <div className="card table-card">
            <div className="table-scroll">
              <table className="table" data-testid="alert-silences-table">
                <thead><tr><th>名称</th><th>作用域</th><th>对象</th><th>开始</th><th>结束</th><th>状态</th><th>原因</th><th>创建人</th><th>操作</th></tr></thead>
                <tbody>
                  {data.silences.length === 0 && <tr><td colSpan={9}><EmptyState>暂无静默规则。</EmptyState></td></tr>}
                  {data.silences.map((s) => (
                    <tr key={s.id} data-silence-id={s.id}>
                      <td><strong>{s.name}</strong></td>
                      <td><span className="w2-chip">{s.scopeType}</span></td>
                      <td>{s.scopeName || '—'}</td>
                      <td>{fmtTime(s.startAt)}</td><td>{fmtTime(s.endAt)}</td>
                      <td>{s.active ? <span className="w2-chip w2-chip-ok">生效中</span> : <span className="w2-chip w2-chip-muted">未生效/已过期</span>}</td>
                      <td className="small">{s.reason || '—'}</td>
                      <td className="small">{s.createdByName || '—'}</td>
                      <td>{canManage && !s.cancelledAt && (s.scopeType !== 'GLOBAL' || isSuperAdmin) && <button type="button" className="link-btn link-danger" onClick={() => setCancelling(s)}>取消</button>}</td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
          </div>
        )}
      </div>
      {creating && data && <SilenceDialog canGlobal={isSuperAdmin} configs={data.configs} hosts={data.hosts} dbs={data.dbs} processes={data.processes}
        onClose={() => setCreating(false)} onSaved={async () => { setCreating(false); await reload(true); }} />}
      {cancelling && <ConfirmDialog title="取消静默" message={<>确定取消静默 <strong>{cancelling.name}</strong>？取消后通知恢复。</>}
        confirmText="取消静默" danger busy={busy} onConfirm={() => void doCancel()} onCancel={() => setCancelling(null)} />}
    </>
  );
}

function SilenceDialog({ canGlobal, configs, hosts, dbs, processes, onClose, onSaved }: {
  canGlobal: boolean; configs: AlertConfig[]; hosts: Host[]; dbs: DbInstance[]; processes: ProcessDef[];
  onClose: () => void; onSaved: () => Promise<void>;
}) {
  const toast = useToast();
  const [name, setName] = useState('');
  const [scopeType, setScopeType] = useState(canGlobal ? 'GLOBAL' : 'RESOURCE');
  const [configId, setConfigId] = useState<string>(configs[0] ? String(configs[0].id) : '');
  const [resourceType, setResourceType] = useState('HOST');
  const [resourceId, setResourceId] = useState<string>(hosts[0] ? String(hosts[0].id) : '');
  const [startAt, setStartAt] = useState(toLocalInput(new Date()));
  const [endAt, setEndAt] = useState(toLocalInput(new Date(Date.now() + 3600 * 1000)));
  const [reason, setReason] = useState('');
  const [busy, setBusy] = useState(false);
  const [err, setErr] = useState<string | null>(null);
  const resources = useMemo(() => resourceType === 'HOST' ? hosts.map((h) => ({ id: h.id, name: h.name }))
    : resourceType === 'DB' ? dbs.map((d) => ({ id: d.id, name: d.name }))
    : processes.map((p) => ({ id: p.id, name: p.name })), [resourceType, hosts, dbs, processes]);
  const pickResourceType = (v: string) => {
    setResourceType(v);
    const list = v === 'HOST' ? hosts : v === 'DB' ? dbs : processes;
    setResourceId(list[0] ? String(list[0].id) : '');
  };
  async function save() {
    setErr(null);
    if (!startAt || !endAt) { setErr('开始与结束时间必填'); return; }
    if (new Date(endAt).getTime() <= new Date(startAt).getTime()) { setErr('结束时间必须晚于开始时间'); return; }
    setBusy(true);
    try {
      const body: any = { name: name.trim(), scopeType, reason: reason.trim(), startAt: new Date(startAt).toISOString(), endAt: new Date(endAt).toISOString() };
      if (scopeType === 'CONFIG') { if (!configId) throw new Error('请选择告警配置'); body.scopeId = Number(configId); }
      if (scopeType === 'RESOURCE') { if (!resourceId) throw new Error('请选择资源'); body.resourceType = resourceType; body.scopeId = Number(resourceId); }
      await alertPlatformApi.createSilence(body);
      toast('静默已创建', 'ok'); await onSaved();
    } catch (e) { setErr(errorMessage(e)); } finally { setBusy(false); }
  }
  return (
    <Modal title="新建告警静默" onClose={busy ? () => undefined : onClose} width={640} testId="silence-dialog"
      footer={<><button type="button" className="btn" onClick={onClose} disabled={busy}>取消</button>
        <button type="button" className="btn btn-primary" onClick={() => void save()} disabled={busy} data-testid="silence-save">{busy ? '保存中…' : '保存'}</button></>}>
      <div className="form-grid">
        <label className="form-label">名称</label><input className="input" value={name} onChange={(e) => setName(e.target.value)} placeholder="留空自动生成" />
        <label className="form-label">作用域<span className="req">*</span></label>
        <select className="input" value={scopeType} onChange={(e) => setScopeType(e.target.value)} data-testid="silence-scope-type">
          {canGlobal && <option value="GLOBAL">GLOBAL · 全部</option>}<option value="CONFIG">CONFIG · 告警配置</option><option value="RESOURCE">RESOURCE · 单个资源</option>
        </select>
        {scopeType === 'CONFIG' && (<><label className="form-label">告警配置<span className="req">*</span></label>
          <select className="input" value={configId} onChange={(e) => setConfigId(e.target.value)} data-testid="silence-config">
            {configs.map((c) => <option key={c.id} value={c.id}>{c.name}（{c.targetType} {c.targetName}）</option>)}</select></>) }
        {scopeType === 'RESOURCE' && (<><label className="form-label">资源类型<span className="req">*</span></label>
          <select className="input" value={resourceType} onChange={(e) => pickResourceType(e.target.value)} data-testid="silence-resource-type">
            <option value="HOST">HOST</option><option value="DB">DB</option><option value="PROCESS">PROCESS</option></select>
          <label className="form-label">资源<span className="req">*</span></label>
          <select className="input" value={resourceId} onChange={(e) => setResourceId(e.target.value)} data-testid="silence-resource">
            {resources.map((r) => <option key={r.id} value={r.id}>{r.name}</option>)}</select></>) }
        <label className="form-label">开始时间<span className="req">*</span></label>
        <input className="input" type="datetime-local" value={startAt} onChange={(e) => setStartAt(e.target.value)} data-testid="silence-start" />
        <label className="form-label">结束时间<span className="req">*</span></label>
        <input className="input" type="datetime-local" value={endAt} onChange={(e) => setEndAt(e.target.value)} data-testid="silence-end" />
        <label className="form-label">原因</label><textarea className="input textarea" rows={2} value={reason} onChange={(e) => setReason(e.target.value)} />
      </div>
      {err && <div className="form-error" role="alert">{err}</div>}
    </Modal>
  );
}
