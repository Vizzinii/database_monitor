import React, { useState } from 'react';
import { api, errorMessage } from '../api';
import { useAsync, ErrorBanner, EmptyState, Modal, Spinner, useToast, StatusBadge } from '../ui';
import { useRefreshOnTick, useShell } from '../Shell';
import OpsTabs from './OpsTabs';

interface BatchTask { id: number; name: string; taskType: string; content: string; targetSelector?: string; parallelism: number; timeoutMs: number; enabled: boolean; description?: string }
interface BatchRun { id: number; taskId: number; taskName?: string; taskType: string; taskContent?: string; status: string; startedAt?: string; finishedAt?: string; totalItems: number; okCount: number; failCount: number; cancelRequested?: boolean; items?: any[] }

const tone = (s: string) => s === 'SUCCESS' ? 'ok' : (s === 'RUNNING' || s === 'PENDING' ? 'info' : (s === 'CANCELLED' ? 'warn' : 'bad'));

export default function BatchPage() {
  const toast = useToast();
  const { can, me, markUpdated } = useShell();
  const canManage = can('batch.manage');
  // 全局批量任务定义仅超管可写；运行/取消仍归有 batch.manage 且对象范围内的用户。
  const canManageTasks = canManage && !!me.superAdmin;
  const [tab, setTab] = useState<'tasks' | 'runs'>('tasks');
  const [editing, setEditing] = useState<BatchTask | null | undefined>(undefined);
  const [runTask, setRunTask] = useState<BatchTask | null>(null);
  const [detail, setDetail] = useState<BatchRun | null>(null);
  const { data, loading, error, reload } = useAsync<{ tasks: BatchTask[]; runs: BatchRun[]; scriptEnabled?: boolean }>(async () => {
    const [t, r] = await Promise.all([api<{ items: BatchTask[]; scriptEnabled?: boolean }>('/api/batch-tasks'), api<{ items: BatchRun[] }>('/api/batch-runs?limit=30')]);
    markUpdated();
    return { tasks: t.items || [], runs: r.items || [], scriptEnabled: t.scriptEnabled };
  }, []);
  useRefreshOnTick(reload);
  const tasks = data?.tasks || [];
  const runs = data?.runs || [];
  async function remove(t: BatchTask) {
    if (!window.confirm('确认删除批量任务「' + t.name + '」？')) return;
    try { await api('/api/batch-tasks/' + t.id, { method: 'DELETE' }); toast('已删除', 'ok'); await reload(true); }
    catch (e) { toast(errorMessage(e), 'error'); }
  }
  async function openRun(id: number) { try { setDetail(await api<BatchRun>('/api/batch-runs/' + id)); } catch (e) { toast(errorMessage(e), 'error'); } }
  async function cancelRun(id: number) {
    try { await api('/api/batch-runs/' + id + '/cancel', { method: 'POST', body: {} }); toast('已请求取消', 'ok'); await reload(true); }
    catch (e) { toast(errorMessage(e), 'error'); }
  }
  return (
    <>
      <OpsTabs />
      <div className="content-inner">
        <div className="toolbar">
          <div className="toolbar-title">批量执行（SQL 直连 / 脚本 Agent / SSH 直连）</div>
          <div className="toolbar-spacer" />
          <button type="button" className="btn btn-sm" onClick={() => setTab('tasks')}>任务</button>
          <button type="button" className="btn btn-sm" onClick={() => setTab('runs')}>运行记录</button>
          {canManageTasks && tab === 'tasks' && <button type="button" className="btn btn-primary" data-testid="batch-add-btn" onClick={() => setEditing(null)}>新建任务</button>}
        </div>
        <div className="form-hint" style={{ marginBottom: 10 }}>
          三路径共用任务/运行/明细/审计：SQL 走中心直连 DB（只读 SELECT/WITH）；SCRIPT 走 Agent 受控命令 script.run（默认脚本开关关闭，需 sha256）；
          SSH 走中心直连主机（需先为配置主机 SSH 凭据）。异步执行、每 Run 有并发上限、单项失败隔离、可取消。
        </div>
        {error && <ErrorBanner message={error} onRetry={() => void reload(false)} />}
        {loading && !data && <div className="card loading-card"><Spinner /> 加载中…</div>}
        {data && tab === 'tasks' && <div className="card table-card"><div className="table-scroll"><table className="table" data-testid="batch-tasks-table">
          <thead><tr><th>名称</th><th>类型</th><th>内容</th><th>目标选择</th><th>并发</th><th>超时(ms)</th><th>启用</th><th>操作</th></tr></thead>
          <tbody>
            {tasks.length === 0 && <tr><td colSpan={8}><EmptyState>暂无批量任务</EmptyState></td></tr>}
            {tasks.map((t) => <tr key={t.id}>
              <td><strong>{t.name}</strong><div className="small muted">{t.description || ''}</div></td>
              <td>{t.taskType}</td><td className="small mono" style={{ maxWidth: 280, whiteSpace: 'pre-wrap' }}>{t.content.slice(0, 160)}</td>
              <td>{t.targetSelector || '（运行时指定）'}</td><td>{t.parallelism}</td><td>{t.timeoutMs}</td><td>{t.enabled ? '启用' : '停用'}</td>
              <td className="ops-cell">
                {canManage && <button type="button" className="link-btn" onClick={() => setRunTask(t)}>运行</button>}
                {canManageTasks && <button type="button" className="link-btn" onClick={() => setEditing(t)}>编辑</button>}
                {canManageTasks && <button type="button" className="link-btn" onClick={() => void remove(t)}>删除</button>}
              </td>
            </tr>)}
          </tbody>
        </table></div></div>}
        {data && tab === 'runs' && <div className="card table-card"><div className="table-scroll"><table className="table" data-testid="batch-runs-table">
          <thead><tr><th>ID</th><th>任务</th><th>类型</th><th>状态</th><th>成功/失败/总数</th><th>开始</th><th>结束</th><th>操作</th></tr></thead>
          <tbody>
            {runs.length === 0 && <tr><td colSpan={8}><EmptyState>暂无批量运行记录</EmptyState></td></tr>}
            {runs.map((r) => <tr key={r.id}>
              <td><button type="button" className="link-btn" onClick={() => void openRun(r.id)}>#{r.id}</button></td>
              <td>{r.taskName}</td><td>{r.taskType}</td>
              <td><StatusBadge tone={tone(r.status) as any} text={r.status} />{r.cancelRequested ? <span className="small muted"> 取消中</span> : null}</td>
              <td>{r.okCount}/{r.failCount}/{r.totalItems}</td><td className="small">{r.startedAt || '—'}</td><td className="small">{r.finishedAt || '—'}</td>
              <td className="ops-cell"><button type="button" className="link-btn" onClick={() => void openRun(r.id)}>明细</button>
                {canManage && (r.status === 'RUNNING' || r.status === 'PENDING') && <button type="button" className="link-btn" onClick={() => void cancelRun(r.id)}>取消</button>}
              </td>
            </tr>)}
          </tbody>
        </table></div></div>}
      </div>
      {editing !== undefined && <TaskEditor value={editing} onClose={() => setEditing(undefined)} onSaved={() => { setEditing(undefined); void reload(true); }} />}
      {runTask && <RunDialog task={runTask} onClose={() => setRunTask(null)} onStarted={(id) => { setRunTask(null); void reload(true); void openRun(id); }} />}
      {detail && <Modal title={'批量运行 #' + detail.id} onClose={() => setDetail(null)} width={1100} footer={<button type="button" className="btn" onClick={() => setDetail(null)}>关闭</button>}>
        <div style={{ marginBottom: 8 }}><StatusBadge tone={tone(detail.status) as any} text={detail.status} /> 成功 {detail.okCount} / 失败 {detail.failCount} / 总数 {detail.totalItems}</div>
        <div className="table-scroll"><table className="table">
          <thead><tr><th>资源</th><th>状态</th><th>退出码</th><th>结果</th><th>错误</th><th>耗时(ms)</th><th>命令</th></tr></thead>
          <tbody>{(detail.items || []).map((it: any) => <tr key={it.id}>
            <td>{it.resourceType} {it.resourceName || ('#' + it.resourceId)}</td>
            <td><StatusBadge tone={tone(it.status) as any} text={it.status} /></td><td>{it.exitCode ?? '—'}</td>
            <td className="small"><pre style={{ whiteSpace: 'pre-wrap', maxHeight: 160, overflow: 'auto' }}>{it.resultText || '—'}</pre></td>
            <td className="small">{it.errorText || '—'}</td><td>{it.elapsedMs ?? '—'}</td><td className="mono small">{it.commandId || '—'}</td>
          </tr>)}</tbody>
        </table></div>
      </Modal>}
    </>
  );
}

function TaskEditor({ value, onClose, onSaved }: { value: BatchTask | null; onClose: () => void; onSaved: () => void }) {
  const toast = useToast();
  const [name, setName] = useState(value?.name || '');
  const [taskType, setTaskType] = useState(value?.taskType || 'SQL');
  const [content, setContent] = useState(value?.content || 'SELECT COUNT(*) FROM V$SESSIONS');
  const [targetSelector, setTargetSelector] = useState(value?.targetSelector || '');
  const [parallelism, setParallelism] = useState(value?.parallelism || 2);
  const [timeoutMs, setTimeoutMs] = useState(value?.timeoutMs || 30000);
  const [enabled, setEnabled] = useState(value?.enabled ?? true);
  const [description, setDescription] = useState(value?.description || '');
  const [busy, setBusy] = useState(false);
  async function save() {
    setBusy(true);
    try {
      const body = { name, taskType, content, targetSelector: targetSelector || null, parallelism, timeoutMs, enabled, description };
      if (value) await api('/api/batch-tasks/' + value.id, { method: 'PUT', body });
      else await api('/api/batch-tasks', { method: 'POST', body });
      toast('已保存', 'ok'); onSaved();
    } catch (e) { toast(errorMessage(e), 'error'); } finally { setBusy(false); }
  }
  return <Modal title={value ? '编辑批量任务' : '新建批量任务'} onClose={onClose} width={760}
    footer={<><button type="button" className="btn" onClick={onClose}>取消</button><button type="button" className="btn btn-primary" disabled={busy} onClick={() => void save()}>保存</button></>}>
    <div className="form-row"><label>名称</label><input className="input" value={name} onChange={(e) => setName(e.target.value)} /></div>
    <div className="form-row"><label>类型</label><select className="input" value={taskType} onChange={(e) => setTaskType(e.target.value)}><option value="SQL">SQL（中心直连数据库）</option><option value="SCRIPT">SCRIPT（Agent）</option><option value="SSH">SSH（中心直连主机）</option></select></div>
    <div className="form-row"><label>{taskType === 'SQL' ? 'SQL（只读 SELECT/WITH）' : taskType === 'SCRIPT' ? 'Shell 脚本（/bin/sh）' : 'SSH 命令'}</label>
      <textarea className="input mono" rows={6} value={content} onChange={(e) => setContent(e.target.value)} /></div>
    <div className="form-row"><label>目标选择（如 1,2 或 ALL）</label><input className="input" value={targetSelector} onChange={(e) => setTargetSelector(e.target.value)} /></div>
    <div className="form-row"><label>并发（1-8）</label><input className="input" type="number" value={parallelism} onChange={(e) => setParallelism(Number(e.target.value))} /></div>
    <div className="form-row"><label>超时(ms)</label><input className="input" type="number" value={timeoutMs} onChange={(e) => setTimeoutMs(Number(e.target.value))} /></div>
    <div className="form-row"><label>描述</label><input className="input" value={description} onChange={(e) => setDescription(e.target.value)} /></div>
    <div className="form-row"><label>启用</label><input type="checkbox" checked={enabled} onChange={(e) => setEnabled(e.target.checked)} /></div>
  </Modal>;
}

function RunDialog({ task, onClose, onStarted }: { task: BatchTask; onClose: () => void; onStarted: (id: number) => void }) {
  const toast = useToast();
  const [ids, setIds] = useState('');
  const [busy, setBusy] = useState(false);
  async function go() {
    setBusy(true);
    try {
      const targetIds = ids.trim() ? ids.split(',').map((s) => Number(s.trim())).filter((n) => n > 0) : undefined;
      const r = await api<{ id: number }>('/api/batch-tasks/' + task.id + '/run', { method: 'POST', body: { targetIds } });
      toast('批量运行已创建 #' + r.id, 'ok'); onStarted(r.id);
    } catch (e) { toast(errorMessage(e), 'error'); } finally { setBusy(false); }
  }
  return <Modal title={'运行批量任务 · ' + task.name} onClose={onClose} width={520}
    footer={<><button type="button" className="btn" onClick={onClose}>取消</button><button type="button" className="btn btn-primary" disabled={busy} onClick={() => void go()}>确认执行</button></>}>
    <div className="form-hint">目标为 {task.taskType === 'SQL' ? '数据库实例 ID' : '主机 ID'}（逗号分隔；留空则使用任务 targetSelector）。执行将写审计。</div>
    <div className="form-row"><label>目标 ID</label><input className="input" value={ids} onChange={(e) => setIds(e.target.value)} placeholder="如 1,2" /></div>
  </Modal>;
}