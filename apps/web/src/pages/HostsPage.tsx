import React, { useMemo, useState } from 'react';
import { useNavigate } from 'react-router-dom';
import { api, errorMessage, groupsApi, hostsApi, settle } from '../api';
import type { AlertEvent, Host, ResourceGroup } from '../types';
import { useAsync, ErrorBanner, EmptyState, Modal, Spinner, StatusBadge, ProgressBar, useToast } from '../ui';
import { useRefreshOnTick, useShell, PageTabs } from '../Shell';
import { fmtUptime, hostStatus, metricNumber, metricText, trimNum } from '../format';
import { groupMembers, hostGroupNames, hostGroups } from '../hostGroups';
import { IconDatabase, IconHost, IconMonitor, IconPlus, IconRefresh, IconSearch, IconTrash } from '../Icons';

interface HostsData {
  hosts: Host[];
  active: AlertEvent[];
  groups: ResourceGroup[];
  groupsError: string | null;
}

const UNGROUPED = '__UNGROUPED__';

export default function HostsPage() {
  const navigate = useNavigate();
  const toast = useToast();
  const { markUpdated, can, me } = useShell();
  const [query, setQuery] = useState('');
  const [groupFilter, setGroupFilter] = useState<string>('');
  const [netHost, setNetHost] = useState<Host | null>(null);
  const [editHost, setEditHost] = useState<Host | null>(null);
  const [groupHost, setGroupHost] = useState<Host | null>(null);
  const [deleteHost, setDeleteHost] = useState<Host | null>(null);
  const [deleteBusy, setDeleteBusy] = useState(false);
  const [deleteError, setDeleteError] = useState<string | null>(null);

  const canManage = can('host.manage');
  // 资源组管理（组内成员变更/主机分组）在 W1 审批整改后仅超级管理员可执行；非管理员不显示分组编辑入口
  const canManageGroups = can('group.manage') && !!me?.superAdmin;

  const { data, loading, error, reload } = useAsync<HostsData>(async () => {
    const [h, a, g] = await Promise.all([
      api<{ items: Host[] }>('/api/hosts'),
      api<{ items: AlertEvent[] }>('/api/alert-events?status=ACTIVE&limit=500').catch(() => ({ items: [] as AlertEvent[] })),
      settle(groupsApi.list()),
    ]);
    markUpdated();
    return { hosts: h.items || [], active: a.items || [], groups: g.data || [], groupsError: g.error };
  });
  useRefreshOnTick(reload);

  const allHosts = data?.hosts || [];
  const active = data?.active || [];
  const groups = data?.groups || [];

  // 分组名称归一化（主机项自带 groups/groupIds/groupNames；否则用资源组成员反查）
  const hostGroupList = useMemo(() => {
    const map = new Map<number, string[]>();
    for (const g of groups) {
      for (const m of groupMembers(g)) {
        if (m.resourceType !== 'HOST') continue;
        const arr = map.get(Number(m.resourceId)) || [];
        if (!arr.includes(g.name)) arr.push(g.name);
        map.set(Number(m.resourceId), arr);
      }
    }
    return map;
  }, [groups]);

  function groupsOf(h: Host): string[] {
    const own = hostGroupNames(h);
    const byGroup = hostGroupList.get(h.id) || [];
    const out = [...own];
    for (const n of byGroup) if (!out.includes(n)) out.push(n);
    return out;
  }

  const distinctGroupNames = useMemo(() => {
    const names: string[] = [];
    for (const h of allHosts) for (const n of groupsOf(h)) if (!names.includes(n)) names.push(n);
    for (const g of groups) if (!names.includes(g.name)) names.push(g.name);
    return names;
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [allHosts, groups, hostGroupList]);

  // 当前筛选的分组被删除/重命名后回到“全部分组”，避免停在不存在的筛选值上。
  React.useEffect(() => {
    if (groupFilter && groupFilter !== UNGROUPED && !distinctGroupNames.includes(groupFilter)) setGroupFilter('');
  }, [distinctGroupNames, groupFilter]);

  const filtered = useMemo(() => {
    const q = query.trim().toLowerCase();
    return allHosts.filter((h) => {
      if (q) {
        const hay = `${h.name} ${h.agentId} ${h.innerIp || ''} ${h.outerIp || ''} ${groupsOf(h).join(' ')}`.toLowerCase();
        if (!hay.includes(q)) return false;
      }
      if (groupFilter) {
        const gs = groupsOf(h);
        if (groupFilter === UNGROUPED) { if (gs.length) return false; }
        else if (!gs.includes(groupFilter)) return false;
      }
      return true;
    });
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [allHosts, query, groupFilter, hostGroupList]);

  // 展示分组：每台主机只出现在一个分组区块（首个分组，否则“未分组”），避免同主机重复行破坏自动化定位。
  const sections = useMemo(() => {
    const map = new Map<string, Host[]>();
    for (const h of filtered) {
      const gs = groupsOf(h);
      const key = groupFilter && groupFilter !== UNGROUPED ? groupFilter : (gs[0] || UNGROUPED);
      const arr = map.get(key) || [];
      arr.push(h);
      map.set(key, arr);
    }
    if (groupFilter) {
      const name = groupFilter === UNGROUPED ? '未分组' : groupFilter;
      return [{ name, hosts: map.get(groupFilter) || [] }];
    }
    const order = [...distinctGroupNames, UNGROUPED];
    return order.filter((n) => map.has(n)).map((n) => ({ name: n === UNGROUPED ? '未分组' : n, hosts: map.get(n) || [] }));
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [filtered, groupFilter, hostGroupList, distinctGroupNames]);

  const normal = allHosts.filter((h) => h.status === 'ONLINE').length;
  const linux = allHosts.filter((h) => (h.os || '').toLowerCase().includes('linux') || (h.osVersion || '').toLowerCase().includes('linux')).length;

  function alertCount(h: Host) {
    return active.filter((e) => e.resourceType === 'HOST' && e.resourceId === h.id).length;
  }

  async function doDelete() {
    if (!deleteHost) return;
    setDeleteBusy(true);
    setDeleteError(null);
    try {
      await hostsApi.remove(deleteHost.id);
      toast(`已删除主机“${deleteHost.name}”`, 'ok');
      setDeleteHost(null);
      await reload(true);
    } catch (e) {
      // 409 HOST_HAS_DB / HOST_HAS_AGENT 等：保留弹窗并显示服务端 message（不静默丢弃数据）
      setDeleteError(errorMessage(e));
    } finally {
      setDeleteBusy(false);
    }
  }

  return (
    <>
      <PageTabs items={[
        ...(can('host.view') ? [{ label: '主机', to: '/hosts', icon: <IconMonitor size={16} /> }] : []),
    ...(can('db.view') ? [{ label: '数据库', to: '/databases', icon: <IconDatabase size={16} /> }] : []),
    ...(can('host.view') ? [{ label: '进程', to: '/processes', icon: <IconMonitor size={16} /> }] : []),
      ]} />
      <div className="content-inner">
        <div className="toolbar" data-testid="hosts-toolbar">
          <div className="toolbar-title">主机列表（{allHosts.length}）</div>
          <div className="tb-badge tb-blue">正常 <b>{normal}</b></div>
          <div className="tb-badge tb-cyan">Linux <b>{linux}</b></div>
          <div className="toolbar-spacer" />
          <label className="inline-filter">
            <span>分组</span>
            <select className="input input-sm" value={groupFilter} onChange={(e) => setGroupFilter(e.target.value)} data-testid="host-group-filter" aria-label="按资源组筛选主机">
              <option value="">全部分组</option>
              {distinctGroupNames.map((n) => <option key={n} value={n}>{n}</option>)}
              <option value={UNGROUPED}>未分组</option>
            </select>
          </label>
          <div className="search-box">
            <IconSearch size={14} />
            <input placeholder="名称/组名" value={query} onChange={(e) => setQuery(e.target.value)} aria-label="搜索主机" />
          </div>
          <button type="button" className="btn btn-ghost-blue" onClick={() => void reload(false)}><IconRefresh size={14} /> 刷新</button>
          {canManage && (
            <button type="button" className="btn" onClick={() => { if (allHosts.length) setNetHost(allHosts[0]); else toast('暂无主机可配置网络', 'info'); }} data-testid="config-network-btn">
              配置网络
            </button>
          )}
        </div>

        {error && <ErrorBanner message={error} onRetry={() => void reload(false)} />}
          {data?.groupsError && canManageGroups && (
          <div className="form-warn" data-testid="host-groups-load-warn">
            资源组列表加载失败（{data.groupsError}）：仍可查看主机与所属分组名称，分组筛选/分组管理可能不可用。
          </div>
        )}
        {loading && !data && <div className="card loading-card"><Spinner /> 加载中…</div>}

        {data && (
          <div className="card table-card">
            <div className="table-scroll">
              <table className="table host-table" data-testid="hosts-table">
                <thead>
                  <tr>
                    <th style={{ minWidth: 132 }}>名称</th>
                    <th style={{ minWidth: 88 }}>连接状态</th>
                    <th style={{ minWidth: 86 }}>运行时长</th>
                    <th style={{ minWidth: 112 }}>CPU使用率</th>
                    <th style={{ minWidth: 114 }}>内存使用率</th>
                    <th style={{ minWidth: 110 }}>交换区使用率</th>
                    <th style={{ minWidth: 116 }}>文件系统使用率</th>
                    <th style={{ minWidth: 92 }}>磁盘读</th>
                    <th style={{ minWidth: 92 }}>磁盘写</th>
                    <th style={{ minWidth: 100 }}>磁盘读等待</th>
                    <th style={{ minWidth: 100 }}>磁盘写等待</th>
                    <th style={{ minWidth: 88 }}>网络读</th>
                    <th style={{ minWidth: 88 }}>网络写</th>
                    <th style={{ minWidth: 46 }}>告警</th>
                    <th style={{ minWidth: 52 }}>健康度</th>
                    <th style={{ minWidth: 122 }}>操作</th>
                  </tr>
                </thead>
                <tbody>
                  {filtered.length === 0 && (
                    <tr><td colSpan={16}><EmptyState>{allHosts.length === 0 ? '暂无主机，等待 Agent 注册后自动出现' : '没有匹配的主机'}</EmptyState></td></tr>
                  )}
                  {sections.map((sec) => (
                    <React.Fragment key={sec.name}>
                      <tr className="group-row"><td colSpan={16}><span className="group-caret">⌄</span> {sec.name}（{sec.hosts.length}）</td></tr>
                      {sec.hosts.map((h) => {
                        const live = h.status === 'ONLINE';
                        const st = hostStatus(h.status);
                        const cpu = metricNumber('host.cpu.usage_percent', h.latest['host.cpu.usage_percent'], live);
                        const mem = metricNumber('host.memory.usage_percent', h.latest['host.memory.usage_percent'], live);
                        const sw = metricNumber('host.swap.usage_percent', h.latest['host.swap.usage_percent'], live);
                        const disk = metricNumber('host.disk.usage_percent', h.latest['host.disk.usage_percent'], live);
                        const ac = alertCount(h);
                        const gs = groupsOf(h);
                        return (
                          <tr key={h.id} data-host-id={h.id} data-host-status={h.status} data-host-groups={gs.join(',')}>
                            <td>
                              <span className="res-name">[Linux] <a href={`/hosts/${h.id}`} onClick={(e) => { e.preventDefault(); navigate(`/hosts/${h.id}`); }}>{h.name}</a></span>
                              <div className="sub-small muted host-groups-line" data-testid={`host-groups-${h.id}`}>分组：{gs.length ? gs.join('、') : '未分组'}</div>
                            </td>
                            <td><StatusBadge tone={st.tone} text={st.text} /></td>
                            <td>{live ? fmtUptime(h.latest['host.uptime_seconds']?.status === 'OK' ? h.latest['host.uptime_seconds'].value : null) : '—'}</td>
                            <MetricCell text={metricText('host.cpu.usage_percent', h.latest['host.cpu.usage_percent'], live)} bar={cpu} sub={live && h.cpuCores ? `${h.cpuCores}核` : undefined} tone="blue" />
                            <MetricCell text={metricText('host.memory.usage_percent', h.latest['host.memory.usage_percent'], live)} bar={mem} sub={live && h.memTotalMb ? `${trimNum(h.memTotalMb / 1024)}GB` : undefined} tone="orange" />
                            <MetricCell text={metricText('host.swap.usage_percent', h.latest['host.swap.usage_percent'], live)} bar={sw} tone="orange" />
                            <MetricCell text={metricText('host.disk.usage_percent', h.latest['host.disk.usage_percent'], live)} bar={disk} sub={live && h.diskTotalMb ? `${trimNum(h.diskTotalMb / 1024)}GB` : undefined} tone="blue" />
                            <td>{metricText('host.disk.read_kbps', h.latest['host.disk.read_kbps'], live)}</td>
                            <td>{metricText('host.disk.write_kbps', h.latest['host.disk.write_kbps'], live)}</td>
                            {/* W1.4 新指标（真实样本；旧样本/未采显示 —，不渲染假 0） */}
                            <td data-metric="host.disk.read_wait_ms_per_op">{metricText('host.disk.read_wait_ms_per_op', h.latest['host.disk.read_wait_ms_per_op'], live)}</td>
                            <td data-metric="host.disk.write_wait_ms_per_op">{metricText('host.disk.write_wait_ms_per_op', h.latest['host.disk.write_wait_ms_per_op'], live)}</td>
                            <td>{metricText('host.net.rx_kbps', h.latest['host.net.rx_kbps'], live)}</td>
                            <td>{metricText('host.net.tx_kbps', h.latest['host.net.tx_kbps'], live)}</td>
                            <td>{live && ac > 0 ? <span className="alert-pill alert-pill-orange">{ac}</span> : <span className="muted">--</span>}</td>
                            <td className="muted">--</td>
                            <td className="ops-cell host-ops">
                              <a href={`/hosts/${h.id}`} onClick={(e) => { e.preventDefault(); navigate(`/hosts/${h.id}`); }}>打开</a>
                              {canManage && (
                                <>
                                  <button type="button" className="link-btn" onClick={() => setEditHost(h)} data-testid={`host-edit-${h.id}`}>编辑</button>
                    {canManageGroups && <button type="button" className="link-btn" onClick={() => setGroupHost(h)} data-testid={`host-groups-edit-${h.id}`}>分组</button>}
                                  <button type="button" className="link-btn" onClick={() => setNetHost(h)}>配置网络</button>
                                  <button type="button" className="link-btn link-danger" onClick={() => { setDeleteError(null); setDeleteHost(h); }} data-testid={`host-delete-${h.id}`}><IconTrash size={12} /> 删除</button>
                                </>
                              )}
                            </td>
                          </tr>
                        );
                      })}
                    </React.Fragment>
                  ))}
                </tbody>
              </table>
            </div>
            <div className="table-foot-note">
              失联阈值 <code>mf_invalid_time</code>（默认 180s）：超过阈值未收到心跳，连接状态显示“未知”，数值显示“—”（不显示过期缓存）。
              “健康度”W0-B 未采集，显示 <code>--</code>；主机级健康度口径见验收记录（W1 补齐）。
          主机列表与资源组均按当前账号授权范围由服务端过滤；主机下仍有数据库实例时删除会被拒绝（409 HOST_HAS_DB，不级联删除数据库）；无数据库实例时会删除主机并一并注销其 Agent 注册与资源组成员关系（历史样本保留）。
            </div>
          </div>
        )}
      </div>
      {netHost && (
        <NetworkDialog host={netHost} onClose={() => setNetHost(null)} onSaved={async () => { setNetHost(null); await reload(true); }} />
      )}
      {editHost && (
        <HostEditDialog host={editHost} onClose={() => setEditHost(null)} onSaved={async () => { setEditHost(null); await reload(true); }} />
      )}
      {groupHost && (
        <HostGroupsDialog host={groupHost} groups={groups} onClose={() => setGroupHost(null)} onSaved={async () => { setGroupHost(null); await reload(true); }} />
      )}
      {deleteHost && (
        <Modal title="删除主机" onClose={deleteBusy ? () => undefined : () => setDeleteHost(null)} width={460} testId="host-delete-dialog"
          footer={<>
            <button type="button" className="btn" onClick={() => setDeleteHost(null)} disabled={deleteBusy}>取消</button>
            <button type="button" className="btn btn-danger" onClick={() => void doDelete()} disabled={deleteBusy} data-testid="host-delete-confirm">{deleteBusy ? '删除中…' : '确认删除'}</button>
          </>}>
          <div className="confirm-msg">
            确定删除主机 <strong>{deleteHost.name}</strong> 吗？<br />
          若该主机下仍有数据库监控实例，服务端会拒绝删除（409 HOST_HAS_DB），不会静默级联删除数据库；无数据库实例时将删除主机、注销其 Agent 注册（该 Agent 密钥失效）并清理资源组成员关系。
          </div>
          {deleteError && <div className="form-error" role="alert" data-testid="host-delete-error">{deleteError}</div>}
        </Modal>
      )}
    </>
  );
}

function MetricCell({ text, bar, sub, tone }: { text: string; bar: number | null; sub?: string; tone: 'blue' | 'orange' | 'green' | 'red' }) {
  return (
    <td>
      <div className="metric-cell-text">{text}</div>
      {bar !== null && (
        <div className="metric-cell-bar">
          <ProgressBar value={bar} tone={tone} />
          {sub && <span className="metric-sub">{sub}</span>}
        </div>
      )}
    </td>
  );
}

/** 主机网络配置弹窗（GET 当前值 → PUT /api/hosts/{id}/network；configVersion+1）。内网 IP 变更若影响已有数据库实例的连接目标会被后端 409 拒绝，需先逐个编辑实例并重输口令。 */
function NetworkDialog({ host, onClose, onSaved }: { host: Host; onClose: () => void; onSaved: () => Promise<void> }) {
  const toast = useToast();
  const [innerIp, setInnerIp] = useState(host.innerIp || '');
  const [outerIp, setOuterIp] = useState(host.outerIp || '');
  const [ipList, setIpList] = useState((host.ipList || []).join(','));
  const [busy, setBusy] = useState(false);
  const [err, setErr] = useState<string | null>(null);

  async function save() {
    setErr(null);
    if (!innerIp.trim()) { setErr('内网 IP（innerIp）必填'); return; }
    setBusy(true);
    try {
      const ips = ipList.split(',').map((s) => s.trim()).filter(Boolean);
      await api(`/api/hosts/${host.id}/network`, { method: 'PUT', body: { innerIp: innerIp.trim(), outerIp: outerIp.trim() || undefined, ipList: ips.length ? ips : undefined } });
      toast('网络配置已保存', 'ok');
      await onSaved();
    } catch (e) {
      setErr(errorMessage(e));
    } finally {
      setBusy(false);
    }
  }

  return (
    <Modal title={`配置网络 - ${host.name}`} onClose={busy ? () => undefined : onClose} width={520} testId="network-dialog"
      footer={<>
        <button type="button" className="btn" onClick={onClose} disabled={busy}>取消</button>
        <button type="button" className="btn btn-primary" onClick={() => void save()} disabled={busy} data-testid="network-save">{busy ? '保存中…' : '保存'}</button>
      </>}>
      <div className="form-grid">
        <label className="form-label">内网 IP<span className="req">*</span></label>
        <input className="input" name="innerIp" value={innerIp} onChange={(e) => setInnerIp(e.target.value)} placeholder="如 192.168.1.10" data-testid="network-inner-ip" />
        <label className="form-label">外网 IP</label>
        <input className="input" name="outerIp" value={outerIp} onChange={(e) => setOuterIp(e.target.value)} placeholder="缺省与内网 IP 相同" data-testid="network-outer-ip" />
        <label className="form-label">IP 列表</label>
        <input className="input" name="ipList" value={ipList} onChange={(e) => setIpList(e.target.value)} placeholder="多个 IP 用英文逗号分隔，缺省为内/外网 IP" data-testid="network-ip-list" />
      </div>
      <div className="form-hint">
        保存后：主机网络信息与配置版本 +1。修改内网 IP 时，系统<b>不会</b>自动改写数据库实例的连接地址；
        若仍有启用中的实例正在使用原内网 IP，保存会被拒绝（409），需先在“监控 → 数据库”逐个编辑这些实例并重新输入口令，或先停用它们。
        内网 IP 为空的主机不能用于添加数据库监控。指向其他地址的实例与已禁用实例不受此次变更影响。
      </div>
      {err && <div className="form-error" role="alert">{err}</div>}
    </Modal>
  );
}

/** W1：主机基础信息编辑（PUT /api/hosts/{id}，只发送有变化的字段；契约预期 API，集中在 api.ts）。 */
function HostEditDialog({ host, onClose, onSaved }: { host: Host; onClose: () => void; onSaved: () => Promise<void> }) {
  const toast = useToast();
  const [name, setName] = useState(host.name || '');
  const [os, setOs] = useState(host.os || '');
  const [osVersion, setOsVersion] = useState(host.osVersion || '');
  const [arch, setArch] = useState(host.arch || '');
  const [cpuCores, setCpuCores] = useState(host.cpuCores != null ? String(host.cpuCores) : '');
  const [memTotalMb, setMemTotalMb] = useState(host.memTotalMb != null ? String(host.memTotalMb) : '');
  const [diskTotalMb, setDiskTotalMb] = useState(host.diskTotalMb != null ? String(host.diskTotalMb) : '');
  const [busy, setBusy] = useState(false);
  const [err, setErr] = useState<string | null>(null);

  async function save() {
    setErr(null);
    if (!name.trim()) { setErr('主机名称必填'); return; }
    const body: Record<string, unknown> = {};
    if (name.trim() !== (host.name || '')) body.name = name.trim();
    if (os.trim() !== (host.os || '')) body.os = os.trim();
    if (osVersion.trim() !== (host.osVersion || '')) body.osVersion = osVersion.trim();
    if (arch.trim() !== (host.arch || '')) body.arch = arch.trim();
    if (cpuCores.trim() !== (host.cpuCores != null ? String(host.cpuCores) : '')) {
      if (cpuCores.trim() === '') body.cpuCores = null;
      else if (!/^\d+$/.test(cpuCores.trim()) || Number(cpuCores) < 1 || Number(cpuCores) > 4096) { setErr('CPU 核数须为 1–4096 的整数'); return; }
      else body.cpuCores = Number(cpuCores);
    }
    for (const [key, val, label] of [
      ['memTotalMb', memTotalMb, '内存（MB）'], ['diskTotalMb', diskTotalMb, '磁盘（MB）'],
    ] as const) {
      const oldVal = host[key] != null ? String(host[key]) : '';
      if (val.trim() !== oldVal) {
        if (val.trim() === '') body[key] = null;
        else if (!/^\d+$/.test(val.trim()) || Number(val) > 10_000_000) { setErr(`${label}须为不超过 10000000 的整数`); return; }
        else body[key] = Number(val);
      }
    }
    if (Object.keys(body).length === 0) { setErr('没有要修改的字段'); return; }
    setBusy(true);
    try {
      await hostsApi.update(host.id, body);
      toast('主机信息已保存', 'ok');
      await onSaved();
    } catch (e) {
      setErr(errorMessage(e));
    } finally {
      setBusy(false);
    }
  }

  return (
    <Modal title={`编辑主机 - ${host.name}`} onClose={busy ? () => undefined : onClose} width={620} testId="host-edit-dialog"
      footer={<>
        <button type="button" className="btn" onClick={onClose} disabled={busy}>取消</button>
        <button type="button" className="btn btn-primary" onClick={() => void save()} disabled={busy} data-testid="host-edit-save">{busy ? '保存中…' : '保存'}</button>
      </>}>
      <div className="form-grid">
        <label className="form-label">名称<span className="req">*</span></label>
        <input className="input" name="name" value={name} onChange={(e) => setName(e.target.value)} data-testid="host-edit-name" />
        <label className="form-label">操作系统</label>
        <input className="input" name="os" value={os} onChange={(e) => setOs(e.target.value)} placeholder="如 Linux" data-testid="host-edit-os" />
        <label className="form-label">系统版本</label>
        <input className="input" name="osVersion" value={osVersion} onChange={(e) => setOsVersion(e.target.value)} placeholder="如 Kylin Linux 10" data-testid="host-edit-os-version" />
        <label className="form-label">架构</label>
        <input className="input" name="arch" value={arch} onChange={(e) => setArch(e.target.value)} placeholder="如 x86_64 / aarch64" data-testid="host-edit-arch" />
        <label className="form-label">CPU 核数</label>
        <input className="input" name="cpuCores" value={cpuCores} onChange={(e) => setCpuCores(e.target.value)} inputMode="numeric" data-testid="host-edit-cpu" />
        <label className="form-label">内存（MB）</label>
        <input className="input" name="memTotalMb" value={memTotalMb} onChange={(e) => setMemTotalMb(e.target.value)} inputMode="numeric" data-testid="host-edit-mem" />
        <label className="form-label">磁盘（MB）</label>
        <input className="input" name="diskTotalMb" value={diskTotalMb} onChange={(e) => setDiskTotalMb(e.target.value)} inputMode="numeric" data-testid="host-edit-disk" />
      </div>
      <div className="form-hint">
        仅提交有变化的字段（PUT <code>/api/hosts/&#123;id&#125;</code>）。网络地址（内网/外网 IP）仍通过“配置网络”入口修改，以免绕过在用数据库实例的 409 保护；
        名称/规格是平台登记信息，不改变 Agent 已上报的采集内容。
      </div>
      {err && <div className="form-error" role="alert" data-testid="host-edit-error">{err}</div>}
    </Modal>
  );
}

/** W1：主机分组维护（GET/PUT /api/hosts/{id}/groups；候选资源组来自 /api/resource-groups）。 */
function HostGroupsDialog({ host, groups, onClose, onSaved }: { host: Host; groups: ResourceGroup[]; onClose: () => void; onSaved: () => Promise<void> }) {
  const toast = useToast();
  const [selected, setSelected] = useState<number[]>(() => {
    const ids = new Set<number>();
    for (const g of hostGroups(host)) if (typeof g.id === 'number') ids.add(g.id);
    if (Array.isArray(host.groupIds)) for (const id of host.groupIds) ids.add(Number(id));
    if (!ids.size) {
      // 主机项没带 groupId 时，用组成员反查
      for (const g of groups) {
        for (const m of groupMembers(g)) {
          if (m.resourceType === 'HOST' && Number(m.resourceId) === host.id) ids.add(g.id);
        }
      }
    }
    return Array.from(ids);
  });
  const [loading, setLoading] = useState(true);
  const [loadErr, setLoadErr] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  const [err, setErr] = useState<string | null>(null);
  const [choices, setChoices] = useState<ResourceGroup[]>(groups);

  React.useEffect(() => {
    let alive = true;
    (async () => {
      try {
        const r = await hostsApi.getGroups(host.id);
        const fromServer = Array.isArray(r.groupIds) ? r.groupIds.map(Number)
          : (r.items || r.groups || []).map((g) => Number(g.id)).filter((n) => Number.isFinite(n));
        if (alive) setSelected(Array.from(new Set(fromServer)));
        if (!choices.length) {
          const g = await settle(groupsApi.list());
          if (alive && g.data) setChoices(g.data);
        }
      } catch (e) {
        // 主机分组读取接口不可用时不覆盖本地推断值，允许继续提交或取消
        if (alive) setLoadErr(errorMessage(e));
      } finally {
        if (alive) setLoading(false);
      }
    })();
    return () => { alive = false; };
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [host.id]);

  function toggle(id: number) {
    setSelected((cur) => (cur.includes(id) ? cur.filter((x) => x !== id) : [...cur, id]));
  }

  async function save() {
    setErr(null);
    setBusy(true);
    try {
      await hostsApi.setGroups(host.id, selected);
      toast('主机分组已保存', 'ok');
      await onSaved();
    } catch (e) {
      setErr(errorMessage(e));
    } finally {
      setBusy(false);
    }
  }

  return (
    <Modal title={`主机分组 - ${host.name}`} onClose={busy ? () => undefined : onClose} width={520} testId="host-groups-dialog"
      footer={<>
        <button type="button" className="btn" onClick={onClose} disabled={busy}>取消</button>
        <button type="button" className="btn btn-primary" onClick={() => void save()} disabled={busy || loading} data-testid="host-groups-save">{busy ? '保存中…' : '保存'}</button>
      </>}>
      {loading && <div className="trend-loading"><Spinner /> 读取当前分组…</div>}
      {loadErr && <div className="form-warn">读取当前分组失败（{loadErr}）；下方勾选为本地推断值，保存前请确认。</div>}
      {choices.length === 0 ? (
        <EmptyState>暂无可选资源组。请先在“系统 → 资源组”中创建资源组（需要 group.manage 权限）。</EmptyState>
      ) : (
        <div className="group-check-list" data-testid="host-groups-choices">
          {choices.map((g) => (
            <label key={g.id} className="check-label group-check-row">
              <input type="checkbox" checked={selected.includes(g.id)} onChange={() => toggle(g.id)} data-testid={`host-group-choice-${g.id}`} />
              <span><strong>{g.name}</strong>{g.description ? <span className="muted small"> · {g.description}</span> : null}</span>
            </label>
          ))}
        </div>
      )}
      <div className="form-hint">
        主机可同时属于多个资源组（组授权按当前成员动态生效）。保存调用 <code>PUT /api/hosts/&#123;id&#125;/groups</code>，请求体 <code>&#123;"groupIds":[...]&#125;</code>。
        取消全部勾选即“未分组”。资源组本身在“系统 → 资源组”维护（组内可加入 HOST/DB 成员）。
      </div>
      {err && <div className="form-error" role="alert" data-testid="host-groups-error">{err}</div>}
    </Modal>
  );
}

// 避免未使用告警
void IconHost;
void IconPlus;
void hostGroups;
