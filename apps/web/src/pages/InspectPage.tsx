import React, { useState } from 'react';
import { api, errorMessage } from '../api';
import { useAsync, ErrorBanner, EmptyState, Modal, Spinner, useToast, StatusBadge } from '../ui';
import { useRefreshOnTick, useShell } from '../Shell';
import OpsTabs from './OpsTabs';

interface InspectItem { id?: number; seq?: number; name: string; sql: string; expectType: string; expectValue?: string | null; severity: string; timeoutMs: number; enabled?: boolean }
interface InspectTemplate { id: number; name: string; description?: string; enabled: boolean; builtin: boolean; itemCount: number; items?: InspectItem[] }
interface InspectPlan { id: number; name: string; templateId: number; templateName?: string; targetType: string; targetId: number; targetName?: string; cron: string; enabled: boolean; nextRunAt?: string | null; lastRunAt?: string | null; runningRunId?: number | null }
interface InspectRun { id: number; planId?: number | null; templateName?: string; triggerType: string; targetType: string; targetId?: number; targetName?: string; status: string; startedAt?: string; finishedAt?: string; summary?: string; totalItems: number; passCount: number; warnCount: number; failCount: number; errorCount: number; reportFileId?: number | null; results?: any[] }

const stTone = (s: string) => s === 'SUCCESS' || s === 'PASS' ? 'ok' : (s === 'FAIL' || s === 'ERROR' ? 'bad' : 'warn');
const stText: Record<string, string> = { SUCCESS: '通过', PASS: '通过', WARN: '警告', FAIL: '失败', ERROR: '错误', RUNNING: '运行中' };

export default function InspectPage() {
  const toast = useToast();
  const { can, me, refreshTick, markUpdated } = useShell();
  const canManage = can('inspect.manage');
  // 全局巡检模板为超管写资产（后端 requireSuperAdmin）；计划仍按对象范围授权给 inspect.manage。
  const canManageTemplates = canManage && !!me.superAdmin;
  const [tab, setTab] = useState<'templates' | 'plans' | 'runs'>('templates');
  const [editing, setEditing] = useState<InspectTemplate | null | undefined>(undefined);
  const [planEditing, setPlanEditing] = useState<InspectPlan | null | undefined>(undefined);
  const [detail, setDetail] = useState<InspectRun | null>(null);
  const [busy, setBusy] = useState(false);
  const { data, loading, error, reload } = useAsync<{ templates: InspectTemplate[]; plans: InspectPlan[]; runs: InspectRun[] }>(async () => {
    const [t, p, r] = await Promise.all([
      api<{ items: InspectTemplate[] }>('/api/inspect-templates'),
      api<{ items: InspectPlan[] }>('/api/inspect-plans'),
      api<{ items: InspectRun[] }>('/api/inspect-runs?limit=50'),
    ]);
    markUpdated();
    return { templates: t.items || [], plans: p.items || [], runs: r.items || [] };
  }, []);
  useRefreshOnTick(reload);
  const templates = data?.templates || [];
  const plans = data?.plans || [];
  const runs = data?.runs || [];

  async function runPlan(id: number) {
    setBusy(true);
    try { await api('/api/inspect-plans/' + id + '/run', { method: 'POST', body: {} }); toast('巡检已执行', 'ok'); await reload(true); }
    catch (e) { toast(errorMessage(e), 'error'); } finally { setBusy(false); }
  }
  async function openRun(id: number) {
    try { setDetail(await api<InspectRun>('/api/inspect-runs/' + id)); } catch (e) { toast(errorMessage(e), 'error'); }
  }
  async function removeTemplate(id: number) {
    if (!window.confirm('确认删除该巡检模板？')) return;
    try { await api('/api/inspect-templates/' + id, { method: 'DELETE' }); toast('已删除', 'ok'); await reload(true); }
    catch (e) { toast(errorMessage(e), 'error'); }
  }
  async function removePlan(id: number) {
    if (!window.confirm('确认删除该巡检计划？')) return;
    try { await api('/api/inspect-plans/' + id, { method: 'DELETE' }); toast('已删除', 'ok'); await reload(true); }
    catch (e) { toast(errorMessage(e), 'error'); }
  }
  return (
    <>
      <OpsTabs />
      <div className="content-inner">
        <div className="toolbar">
          <div className="toolbar-title">联机巡检（中心直连数据库）</div>
          <div className="toolbar-spacer" />
          <button type="button" className="btn btn-sm" data-testid="inspect-tab-templates" onClick={() => setTab('templates')}>模板</button>
          <button type="button" className="btn btn-sm" data-testid="inspect-tab-plans" onClick={() => setTab('plans')}>计划</button>
          <button type="button" className="btn btn-sm" data-testid="inspect-tab-runs" onClick={() => setTab('runs')}>运行记录</button>
          {canManageTemplates && tab === 'templates' && <button type="button" className="btn btn-primary" onClick={() => setEditing(null)}>新建模板</button>}
          {canManage && tab === 'plans' && <button type="button" className="btn btn-primary" onClick={() => setPlanEditing(null)}>新建计划</button>}
        </div>
        <div className="form-hint" style={{ marginBottom: 10 }}>
          联机巡检由平台中心直连数据库执行只读 SQL（单条 SQL 失败不影响其他条目）；结果与 HTML 报告可查看/下载。数据库口令仅内存使用，不写入结果/报告。
        </div>
        {error && <ErrorBanner message={error} onRetry={() => void reload(false)} />}
        {loading && !data && <div className="card loading-card"><Spinner /> 加载中…</div>}
        {data && tab === 'templates' && (
          <div className="card table-card"><div className="table-scroll"><table className="table" data-testid="inspect-templates-table">
            <thead><tr><th>名称</th><th>条目</th><th>内置</th><th>启用</th><th>操作</th></tr></thead>
            <tbody>
              {templates.length === 0 && <tr><td colSpan={5}><EmptyState>暂无巡检模板</EmptyState></td></tr>}
              {templates.map((t) => <tr key={t.id}>
                <td><strong>{t.name}</strong><div className="small muted">{t.description || ''}</div></td>
                <td>{t.itemCount}</td>
                <td>{t.builtin ? '是' : '否'}</td>
                <td>{t.enabled ? '启用' : '停用'}</td>
                <td className="ops-cell">
                  {canManageTemplates && <button type="button" className="link-btn" onClick={() => setEditing(t)}>编辑</button>}
                  {canManageTemplates && <button type="button" className="link-btn" onClick={async () => {
                    try { await api('/api/inspect-templates/' + t.id + '/copy', { method: 'POST', body: {} }); toast('已复制', 'ok'); await reload(true); }
                    catch (e) { toast(errorMessage(e), 'error'); }
                  }}>复制</button>}
                  {canManageTemplates && !t.builtin && <button type="button" className="link-btn" onClick={() => void removeTemplate(t.id)}>删除</button>}
                </td>
              </tr>)}
            </tbody>
          </table></div></div>
        )}
        {data && tab === 'plans' && (
          <div className="card table-card"><div className="table-scroll"><table className="table" data-testid="inspect-plans-table">
            <thead><tr><th>名称</th><th>模板</th><th>目标 DB</th><th>cron</th><th>下次</th><th>上次</th><th>启用</th><th>操作</th></tr></thead>
            <tbody>
              {plans.length === 0 && <tr><td colSpan={8}><EmptyState>暂无巡检计划。新建计划选择模板、目标数据库和 cron 表达式。</EmptyState></td></tr>}
              {plans.map((p) => <tr key={p.id}>
                <td>{p.name}</td><td>{p.templateName || p.templateId}</td><td>{p.targetName || ('#' + p.targetId)}</td>
                <td className="mono">{p.cron}</td><td className="small">{p.nextRunAt || '—'}</td><td className="small">{p.lastRunAt || '—'}</td>
                <td>{p.enabled ? '启用' : '停用'}</td>
                <td className="ops-cell">
                  {canManage && <button type="button" className="link-btn" disabled={busy} onClick={() => void runPlan(p.id)}>立即执行</button>}
                  {canManage && <button type="button" className="link-btn" onClick={() => setPlanEditing(p)}>编辑</button>}
                  {canManage && <button type="button" className="link-btn" onClick={() => void removePlan(p.id)}>删除</button>}
                </td>
              </tr>)}
            </tbody>
          </table></div></div>
        )}
        {data && tab === 'runs' && (
          <div className="card table-card"><div className="table-scroll"><table className="table" data-testid="inspect-runs-table">
            <thead><tr><th>ID</th><th>模板</th><th>目标</th><th>触发</th><th>状态</th><th>通过/警告/失败/错误</th><th>开始</th><th>摘要</th><th>报告</th></tr></thead>
            <tbody>
              {runs.length === 0 && <tr><td colSpan={9}><EmptyState>暂无巡检运行记录</EmptyState></td></tr>}
              {runs.map((r) => <tr key={r.id}>
                <td><button type="button" className="link-btn" onClick={() => void openRun(r.id)}>#{r.id}</button></td>
                <td>{r.templateName}</td><td>{r.targetName || '#' + r.targetId}</td><td>{r.triggerType}</td>
                <td><StatusBadge tone={stTone(r.status) as any} text={stText[r.status] || r.status} /></td>
                <td>{r.passCount}/{r.warnCount}/{r.failCount}/{r.errorCount}</td>
                <td className="small">{r.startedAt || '—'}</td><td className="small">{r.summary || '—'}</td>
                <td>{r.reportFileId ? <><a className="link-btn" href={'/api/inspect-runs/' + r.id + '/report'} target="_blank" rel="noreferrer">查看</a>{' '}<a className="link-btn" href={'/api/inspect-runs/' + r.id + '/report/download'}>下载</a></> : '—'}</td>
              </tr>)}
            </tbody>
          </table></div></div>
        )}
      </div>
      {editing !== undefined && <TemplateEditor value={editing} onClose={() => setEditing(undefined)} onSaved={() => { setEditing(undefined); void reload(true); }} />}
      {planEditing !== undefined && <PlanEditor value={planEditing} templates={templates} onClose={() => setPlanEditing(undefined)} onSaved={() => { setPlanEditing(undefined); void reload(true); }} />}
      {detail && <RunDetail run={detail} onClose={() => setDetail(null)} />}
    </>
  );
}

function TemplateEditor({ value, onClose, onSaved }: { value: InspectTemplate | null; onClose: () => void; onSaved: () => void }) {
  const toast = useToast();
  const [name, setName] = useState(value?.name || '');
  const [description, setDescription] = useState(value?.description || '');
  const [enabled, setEnabled] = useState(value?.enabled ?? true);
  const [loadingExisting, setLoadingExisting] = useState(!!(value && !value.items));
  const [items, setItems] = useState<InspectItem[]>(value?.items || [{ name: '巡检项1', sql: 'SELECT 1 FROM DUAL', expectType: 'NONE', expectValue: '', severity: 'FAIL', timeoutMs: 10000, enabled: true }]);
  const [busy, setBusy] = useState(false);
  async function loadExisting() {
    if (!value) return;
    try {
      const full = await api<InspectTemplate>('/api/inspect-templates/' + value.id);
      setItems(full.items || []);
      setName(full.name || '');
      setDescription(full.description || '');
      setEnabled(full.enabled ?? true);
    } catch (e) { toast(errorMessage(e), 'error'); }
    finally { setLoadingExisting(false); }
  }
  React.useEffect(() => { if (value && !value.items) void loadExisting(); }, []);
  function update(i: number, patch: Partial<InspectItem>) { setItems((list) => list.map((it, idx) => idx === i ? { ...it, ...patch } : it)); }
  async function save() {
    setBusy(true);
    try {
      const body = { name, description, enabled, items: items.map((it) => ({ ...it, expectValue: it.expectValue || null })) };
      if (value) await api('/api/inspect-templates/' + value.id, { method: 'PUT', body });
      else await api('/api/inspect-templates', { method: 'POST', body });
      toast('已保存', 'ok'); onSaved();
    } catch (e) { toast(errorMessage(e), 'error'); } finally { setBusy(false); }
  }
  return <Modal title={value ? '编辑巡检模板' : '新建巡检模板'} onClose={onClose} width={900}
    footer={<><button type="button" className="btn" onClick={onClose}>取消</button><button type="button" className="btn btn-primary" disabled={busy || loadingExisting} onClick={() => void save()}>保存</button></>}>
    <div className="form-row"><label>模板名称</label><input className="input" value={name} onChange={(e) => setName(e.target.value)} /></div>
    <div className="form-row"><label>描述</label><input className="input" value={description} onChange={(e) => setDescription(e.target.value)} /></div>
    <div className="form-row"><label>启用</label><input type="checkbox" checked={enabled} onChange={(e) => setEnabled(e.target.checked)} /></div>
    {loadingExisting && <div className="form-hint">正在加载现有条目…</div>}
    {items.map((it, i) => <div key={i} className="card" style={{ padding: 10, marginBottom: 8 }}>
      <div className="form-row"><label>名称</label><input className="input" value={it.name} onChange={(e) => update(i, { name: e.target.value })} /></div>
      <div className="form-row"><label>SQL（只读单条 SELECT/WITH）</label><textarea className="input" rows={3} value={it.sql} onChange={(e) => update(i, { sql: e.target.value })} /></div>
      <div className="form-row"><label>期望类型</label>
        <select className="input" value={it.expectType} onChange={(e) => update(i, { expectType: e.target.value })}>
          {['NONE', 'NOT_EMPTY', 'EQ', 'GT', 'GE', 'LT', 'LE', 'CONTAINS', 'ROWS_GE', 'ROWS_LE'].map((x) => <option key={x} value={x}>{x}</option>)}
        </select>
      </div>
      <div className="form-row"><label>期望值</label><input className="input" value={it.expectValue || ''} onChange={(e) => update(i, { expectValue: e.target.value })} /></div>
      <div className="form-row"><label>严重级别</label><select className="input" value={it.severity} onChange={(e) => update(i, { severity: e.target.value })}><option value="FAIL">FAIL</option><option value="WARN">WARN</option></select></div>
      <div className="form-row"><label>超时(ms)</label><input className="input" type="number" value={it.timeoutMs} onChange={(e) => update(i, { timeoutMs: Number(e.target.value) })} /></div>
      <button type="button" className="btn btn-sm" onClick={() => setItems((l) => l.filter((_, idx) => idx !== i))}>删除条目</button>
    </div>)}
    <button type="button" className="btn btn-sm" onClick={() => setItems((l) => [...l, { name: '巡检项' + (l.length + 1), sql: 'SELECT 1 FROM DUAL', expectType: 'NONE', expectValue: '', severity: 'FAIL', timeoutMs: 10000, enabled: true }])}>添加条目</button>
  </Modal>;
}

function PlanEditor({ value, templates, onClose, onSaved }: { value: InspectPlan | null; templates: InspectTemplate[]; onClose: () => void; onSaved: () => void }) {
  const toast = useToast();
  const [name, setName] = useState(value?.name || '');
  const [templateId, setTemplateId] = useState<number>(value?.templateId || templates[0]?.id || 0);
  const [targetId, setTargetId] = useState<string>(value ? String(value.targetId) : '');
  const [cron, setCron] = useState(value?.cron || '0 0 2 * * ?');
  const [enabled, setEnabled] = useState(value?.enabled ?? true);
  const [dbs, setDbs] = useState<{ id: number; name: string }[]>([]);
  const [busy, setBusy] = useState(false);
  React.useEffect(() => { api<{ items: any[] }>('/api/db-instances').then((r) => setDbs(r.items || [])).catch(() => {}); }, []);
  async function save() {
    setBusy(true);
    try {
      const body = { name, templateId, targetType: 'DB', targetId: Number(targetId), cron, enabled };
      if (value) await api('/api/inspect-plans/' + value.id, { method: 'PUT', body });
      else await api('/api/inspect-plans', { method: 'POST', body });
      toast('已保存', 'ok'); onSaved();
    } catch (e) { toast(errorMessage(e), 'error'); } finally { setBusy(false); }
  }
  return <Modal title={value ? '编辑巡检计划' : '新建巡检计划'} onClose={onClose} width={620}
    footer={<><button type="button" className="btn" onClick={onClose}>取消</button><button type="button" className="btn btn-primary" disabled={busy} onClick={() => void save()}>保存</button></>}>
    <div className="form-row"><label>计划名称</label><input className="input" value={name} onChange={(e) => setName(e.target.value)} /></div>
    <div className="form-row"><label>巡检模板</label><select className="input" value={templateId} onChange={(e) => setTemplateId(Number(e.target.value))}>{templates.map((t) => <option key={t.id} value={t.id}>{t.name}</option>)}</select></div>
    <div className="form-row"><label>目标数据库</label><select className="input" value={targetId} onChange={(e) => setTargetId(e.target.value)}><option value="">请选择</option>{dbs.map((d) => <option key={d.id} value={d.id}>{d.name}</option>)}</select></div>
    <div className="form-row"><label>cron（6 段）</label><input className="input mono" value={cron} onChange={(e) => setCron(e.target.value)} /></div>
    <div className="form-row"><label>启用</label><input type="checkbox" checked={enabled} onChange={(e) => setEnabled(e.target.checked)} /></div>
  </Modal>;
}

function RunDetail({ run, onClose }: { run: InspectRun; onClose: () => void }) {
  return <Modal title={'巡检运行 #' + run.id} onClose={onClose} width={1000} footer={<button type="button" className="btn" onClick={onClose}>关闭</button>}>
    <div style={{ marginBottom: 8 }}><StatusBadge tone={stTone(run.status) as any} text={stText[run.status] || run.status} /> {run.summary}</div>
    <div className="table-scroll"><table className="table">
      <thead><tr><th>#</th><th>巡检项</th><th>状态</th><th>观测值</th><th>期望</th><th>说明</th><th>耗时(ms)</th><th>SQL</th></tr></thead>
      <tbody>{(run.results || []).map((r: any) => <tr key={r.id}>
        <td>{r.seq}</td><td>{r.itemName}</td><td><StatusBadge tone={stTone(r.status) as any} text={stText[r.status] || r.status} /></td>
        <td className="small"><pre style={{ whiteSpace: 'pre-wrap' }}>{r.observed || '—'}</pre></td><td className="small">{r.expected}</td>
        <td className="small">{r.message}{r.errorText ? <div className="muted">{r.errorText}</div> : null}</td><td>{r.elapsedMs}</td>
        <td className="small"><pre style={{ whiteSpace: 'pre-wrap' }}>{r.sql}</pre></td>
      </tr>)}</tbody>
    </table></div>
  </Modal>;
}