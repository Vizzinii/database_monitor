import React, { useMemo, useState } from 'react';
import { api, errorMessage, processApi } from '../api';
import type { Host, ProcessDef } from '../types';
import { useAsync, ErrorBanner, EmptyState, Modal, ConfirmDialog, Spinner, useToast, StatusBadge } from '../ui';
import { useRefreshOnTick, useShell, PageTabs } from '../Shell';
import { fmtTime, fmtUptime, fmtUnitValue, metricText, metricLabel, isOpenEvent } from '../format';
import { IconDatabase, IconMonitor } from '../Icons';

export function MonitorTabs({ can }: { can: (p: string) => boolean }) {
  return <PageTabs items={[
    ...(can('host.view') ? [{ label: '主机', to: '/hosts', icon: <IconMonitor size={16} /> }] : []),
    ...(can('db.view') ? [{ label: '数据库', to: '/databases', icon: <IconDatabase size={16} /> }] : []),
    ...(can('host.view') ? [{ label: '进程', to: '/processes', icon: <IconMonitor size={16} /> }] : []),
  ]} />;
}

export default function ProcessesPage() {
  const toast = useToast();
  const { markUpdated, can, refreshTick } = useShell();
  const canManage = can('host.manage');
  const [hostFilter, setHostFilter] = useState('');
  const [editing, setEditing] = useState<ProcessDef | null | undefined>(undefined);
  const [deleting, setDeleting] = useState<ProcessDef | null>(null);
  const [detail, setDetail] = useState<ProcessDef | null>(null);
  const [busy, setBusy] = useState(false);
  const { data, loading, error, reload } = useAsync<{ items: ProcessDef[]; hosts: Host[] }>(async () => {
    const [items, h] = await Promise.all([processApi.list(hostFilter ? Number(hostFilter) : undefined),
      api<{ items: Host[] }>('/api/hosts').catch(() => ({ items: [] as Host[] }))]);
    markUpdated();
    return { items, hosts: h.items || [] };
  }, [hostFilter]);
  useRefreshOnTick(reload);
  const items = data?.items || [];
  const hosts = data?.hosts || [];

  async function doDelete() {
    if (!deleting) return;
    setBusy(true);
    try { await processApi.remove(deleting.id); toast('已删除受管进程', 'ok'); setDeleting(null); await reload(true); }
    catch (e) { toast(errorMessage(e), 'error'); } finally { setBusy(false); }
  }
  const stTone = (s: string) => s === 'RUNNING' ? 'ok' : s === 'NOT_RUNNING' ? 'warn' : 'unknown';
  const stText = (s: string) => s === 'RUNNING' ? '运行中' : s === 'NOT_RUNNING' ? '未运行' : '未知';
  return (
    <>
      <MonitorTabs can={can} />
      <div className="content-inner">
        <div className="toolbar">
          <div className="toolbar-title">受管进程（{items.length}）</div>
          <select className="input" style={{ width: 220 }} value={hostFilter} onChange={(e) => setHostFilter(e.target.value)} data-testid="process-host-filter">
            <option value="">全部主机</option>
            {hosts.map((h) => <option key={h.id} value={h.id}>{h.name}</option>)}
          </select>
          <div className="toolbar-spacer" />
          {canManage && <button type="button" className="btn btn-primary" onClick={() => setEditing(null)} data-testid="process-add-btn">登记进程</button>}
        </div>
        <div className="form-hint" style={{ marginBottom: 10 }}>
          Linux Agent 经 /proc 只读采集：匹配主机下受管进程的存在性、CPU、内存占用率、线程数、运行时长。
          多个匹配时选择<strong>启动最早</strong>的进程（同 starttime 取最小 PID）；进程不存在为 exists=0（未运行），主机失联为未知（不误报）。
          仅监控，不提供启停/重启。进程告警目标类型 PROCESS，复用主机对象授权（主机授权自动覆盖其进程）。
        </div>
        {error && <ErrorBanner message={error} onRetry={() => void reload(false)} />}
        {loading && !data && <div className="card loading-card"><Spinner /> 加载中…</div>}
        {data && (
          <div className="card table-card">
            <div className="table-scroll">
              <table className="table" data-testid="processes-table">
                <thead><tr><th>名称</th><th>主机</th><th>匹配方式</th><th>状态</th><th>CPU%</th><th>内存%</th><th>线程</th><th>运行时长</th><th>活动告警</th><th>采集频率</th><th>操作</th></tr></thead>
                <tbody>
                  {items.length === 0 && <tr><td colSpan={11}><EmptyState>暂无受管进程。点击“登记进程”选择主机并设置 NAME / COMMAND / PID 匹配条件。</EmptyState></td></tr>}
                  {items.map((p) => {
                    const L = p.latest || {};
                    const live = p.hostStatus === 'ONLINE';
                    return (
                      <tr key={p.id} data-process-id={p.id} data-process-status={p.status}>
                        <td><button type="button" className="link-btn" onClick={() => setDetail(p)}><strong>{p.name}</strong></button><div className="small muted">{p.description || ''}</div></td>
                        <td>{p.hostName || '#' + p.hostId}</td>
                        <td className="small"><span className="w2-chip">{p.matchType}</span> <span className="mono">{p.matchValue}</span>{p.argsFilter ? <div className="muted">args ~ {p.argsFilter}</div> : null}</td>
                        <td><StatusBadge tone={stTone(p.status) as any} text={stText(p.status)} />{!live && <div className="small muted">主机 {p.hostStatus || 'UNKNOWN'}</div>}</td>
                        <td>{metricText('process.cpu.usage_percent', L['process.cpu.usage_percent'], live)}</td>
                        <td>{metricText('process.memory.usage_percent', L['process.memory.usage_percent'], live)}</td>
                        <td>{metricText('process.threads', L['process.threads'], live)}</td>
                        <td>{live && L['process.uptime_seconds']?.status === 'OK' ? fmtUptime(L['process.uptime_seconds']?.value) : '—'}</td>
                        <td>{p.activeAlerts > 0 ? <span className="w2-chip w2-chip-err">{p.activeAlerts}</span> : '—'}</td>
                        <td>{p.collectFreq}s</td>
                        <td className="ops-cell">
                          <button type="button" className="link-btn" onClick={() => setDetail(p)}>详情</button>
                          {canManage && <button type="button" className="link-btn" onClick={() => setEditing(p)}>编辑</button>}
                          {canManage && <button type="button" className="link-btn link-danger" onClick={() => setDeleting(p)}>删除</button>}
                        </td>
                      </tr>
                    );
                  })}
                </tbody>
              </table>
            </div>
          </div>
        )}
      </div>
      {editing !== undefined && <ProcessDialog process={editing} hosts={hosts} defaultHostId={hostFilter ? Number(hostFilter) : undefined}
        onClose={() => setEditing(undefined)} onSaved={async () => { setEditing(undefined); await reload(true); }} />}
      {deleting && <ConfirmDialog title="删除受管进程" message={<>确定删除 <strong>{deleting.name}</strong>？其活动事件将关闭，历史事件保留。</>}
        confirmText="删除" danger busy={busy} onConfirm={() => void doDelete()} onCancel={() => setDeleting(null)} />}
      {detail && <ProcessDetail p={detail} onClose={() => setDetail(null)} />}
    </>
  );
}

function ProcessDialog({ process, hosts, defaultHostId, onClose, onSaved }: {
  process: ProcessDef | null; hosts: Host[]; defaultHostId?: number; onClose: () => void; onSaved: () => Promise<void>;
}) {
  const toast = useToast();
  const editing = process !== null;
  const [hostId, setHostId] = useState<string>(process ? String(process.hostId) : (defaultHostId ? String(defaultHostId) : (hosts[0] ? String(hosts[0].id) : '')));
  const [name, setName] = useState(process?.name || '');
  const [matchType, setMatchType] = useState(process?.matchType || 'NAME');
  const [matchValue, setMatchValue] = useState(process?.matchValue || '');
  const [argsFilter, setArgsFilter] = useState(process?.argsFilter || '');
  const [description, setDescription] = useState(process?.description || '');
  const [enabled, setEnabled] = useState(process ? process.enabled : true);
  const [collectFreq, setCollectFreq] = useState(process ? String(process.collectFreq) : '30');
  const [busy, setBusy] = useState(false);
  const [err, setErr] = useState<string | null>(null);
  async function save() {
    setErr(null);
    if (!editing && !hostId) { setErr('请选择主机'); return; }
    if (!name.trim()) { setErr('名称必填'); return; }
    if (!matchValue.trim()) { setErr('匹配值必填'); return; }
    if (!/^\d+$/.test(collectFreq) || Number(collectFreq) < 5 || Number(collectFreq) > 3600) { setErr('采集频率必须为 5-3600 的整数秒'); return; }
    setBusy(true);
    try {
      const body: any = { name: name.trim(), matchType, matchValue: matchValue.trim(), argsFilter: argsFilter.trim(),
        description: description.trim(), enabled, collectFreq: Number(collectFreq) };
      if (!editing) body.hostId = Number(hostId);
      if (editing) await processApi.update(process!.id, body); else await processApi.create(body);
      toast(editing ? '受管进程已更新' : '受管进程已登记', 'ok'); await onSaved();
    } catch (e) { setErr(errorMessage(e)); } finally { setBusy(false); }
  }
  return (
    <Modal title={editing ? '编辑受管进程 - ' + process!.name : '登记受管进程'} onClose={busy ? () => undefined : onClose} width={620} testId="process-dialog"
      footer={<><button type="button" className="btn" onClick={onClose} disabled={busy}>取消</button>
        <button type="button" className="btn btn-primary" onClick={() => void save()} disabled={busy} data-testid="process-save">{busy ? '保存中…' : '保存'}</button></>}>
      <div className="form-grid">
        <label className="form-label">所属主机<span className="req">*</span></label>
        <select className="input" value={hostId} disabled={editing} onChange={(e) => setHostId(e.target.value)} data-testid="process-host">
          <option value="">请选择主机</option>
          {hosts.map((h) => <option key={h.id} value={h.id}>{h.name}（{h.status}）</option>)}
        </select>
        <label className="form-label">名称<span className="req">*</span></label>
        <input className="input" value={name} onChange={(e) => setName(e.target.value)} placeholder="如 examdb-server" data-testid="process-name" />
        <label className="form-label">匹配方式<span className="req">*</span></label>
        <select className="input" value={matchType} onChange={(e) => setMatchType(e.target.value)} data-testid="process-match-type">
          <option value="NAME">NAME · /proc/pid/comm 精确匹配</option>
          <option value="COMMAND">COMMAND · cmdline 包含子串</option>
          <option value="PID">PID · 进程号精确匹配</option>
        </select>
        <label className="form-label">匹配值<span className="req">*</span></label>
        <input className="input" value={matchValue} onChange={(e) => setMatchValue(e.target.value)} placeholder="如 dmserver 或 /opt/dmdbms/bin/dmserver" data-testid="process-match-value" />
        <label className="form-label">argsFilter（可选）</label>
        <input className="input" value={argsFilter} onChange={(e) => setArgsFilter(e.target.value)} placeholder="还要求 cmdline 包含此子串" />
        <label className="form-label">采集频率（秒）</label>
        <input className="input" value={collectFreq} onChange={(e) => setCollectFreq(e.target.value)} inputMode="numeric" />
        <label className="form-label">启用 / 说明</label>
        <div><label className="check-label"><input type="checkbox" checked={enabled} onChange={(e) => setEnabled(e.target.checked)} /><span>启用</span></label>
          <input className="input" style={{ marginTop: 6 }} value={description} onChange={(e) => setDescription(e.target.value)} placeholder="说明（可选）" /></div>
      </div>
      <div className="form-hint">多个匹配时按“启动最早（starttime 最小）→ PID 最小”选择主进程。进程不存在为 exists=0(OK)，其他指标 NO_DATA；/proc 读取失败则整族 ERROR。</div>
      {err && <div className="form-error" role="alert">{err}</div>}
    </Modal>
  );
}

function ProcessDetail({ p, onClose }: { p: ProcessDef; onClose: () => void }) {
  const L = p.latest || {};
  const live = p.hostStatus === 'ONLINE';
  const metrics = ['process.exists', 'process.cpu.usage_percent', 'process.memory.usage_percent', 'process.threads', 'process.uptime_seconds'];
  return (
    <Modal title={'进程详情 - ' + p.name} onClose={onClose} width={700} testId="process-detail">
      <dl className="kv-grid">
        <div><dt>主机</dt><dd>{p.hostName || '#' + p.hostId}</dd></div>
        <div><dt>匹配</dt><dd>{p.matchType} = <span className="mono">{p.matchValue}</span> {p.argsFilter ? '· args ~ ' + p.argsFilter : ''}</dd></div>
        <div><dt>状态</dt><dd>{p.status}（主机 {p.hostStatus}）</dd></div>
        <div><dt>采集频率</dt><dd>{p.collectFreq}s</dd></div>
      </dl>
      <table className="table" style={{ marginTop: 10 }}>
        <thead><tr><th>指标</th><th>最新值</th><th>状态</th><th>采集时间</th><th>说明</th></tr></thead>
        <tbody>{metrics.map((m) => {
          const s = L[m];
          return (<tr key={m}><td>{metricLabel(m)}<div className="mono small muted">{m}</div></td>
            <td><strong>{metricText(m, s, live)}</strong></td><td>{s?.status || '—'}</td><td>{fmtTime(s?.collectedAt)}</td>
            <td className="small err-text">{s?.error || ''}</td></tr>);
        })}</tbody>
      </table>
      <div className="form-hint">历史趋势：GET /api/metrics/query?resourceType=PROCESS&amp;resourceId={p.id}&amp;metric=process.cpu.usage_percent</div>
    </Modal>
  );
}
