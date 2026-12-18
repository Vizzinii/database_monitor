import React, { useMemo, useState } from 'react';
import { useNavigate } from 'react-router-dom';
import { api, errorMessage } from '../api';
import type { AlertEvent, Host } from '../types';
import { useAsync, ErrorBanner, EmptyState, Modal, Spinner, StatusBadge, ProgressBar, useToast } from '../ui';
import { useRefreshOnTick, useShell, PageTabs } from '../Shell';
import { fmtUptime, hostStatus, metricNumber, metricText, trimNum } from '../format';
import { IconDatabase, IconHost, IconMonitor, IconRefresh, IconSearch } from '../Icons';

interface HostsData {
  hosts: Host[];
  active: AlertEvent[];
}

export default function HostsPage() {
  const navigate = useNavigate();
  const toast = useToast();
  const { markUpdated } = useShell();
  const [query, setQuery] = useState('');
  const [netHost, setNetHost] = useState<Host | null>(null);

  const { data, loading, error, reload } = useAsync<HostsData>(async () => {
    const [h, a] = await Promise.all([
      api<{ items: Host[] }>('/api/hosts'),
      api<{ items: AlertEvent[] }>('/api/alert-events?status=ACTIVE&limit=500'),
    ]);
    markUpdated();
    return { hosts: h.items || [], active: a.items || [] };
  });
  useRefreshOnTick(reload);

  const hosts = data?.hosts || [];
  const active = data?.active || [];
  const filtered = useMemo(
    () => hosts.filter((h) => !query.trim() || h.name.toLowerCase().includes(query.trim().toLowerCase())),
    [hosts, query],
  );
  const normal = hosts.filter((h) => h.status === 'ONLINE').length;
  const linux = hosts.filter((h) => (h.os || '').toLowerCase().includes('linux') || (h.osVersion || '').toLowerCase().includes('linux')).length;

  function alertCount(h: Host) {
    return active.filter((e) => e.resourceType === 'HOST' && e.resourceId === h.id).length;
  }

  return (
    <>
      <PageTabs items={[
        { label: '主机', to: '/hosts', icon: <IconMonitor size={16} /> },
        { label: '数据库', to: '/databases', icon: <IconDatabase size={16} /> },
      ]} />
      <div className="content-inner">
        <div className="toolbar" data-testid="hosts-toolbar">
          <div className="toolbar-title">主机列表（{hosts.length}）</div>
          <div className="tb-badge tb-blue">正常 <b>{normal}</b></div>
          <div className="tb-badge tb-cyan">Linux <b>{linux}</b></div>
          <div className="toolbar-spacer" />
          <div className="search-box">
            <IconSearch size={14} />
            <input placeholder="名称/组名" value={query} onChange={(e) => setQuery(e.target.value)} aria-label="搜索主机" />
          </div>
          <button type="button" className="btn btn-ghost-blue" onClick={() => void reload(false)}><IconRefresh size={14} /> 刷新</button>
          <button type="button" className="btn" onClick={() => { if (hosts.length) setNetHost(hosts[0]); else toast('暂无主机可配置网络', 'info'); }} data-testid="config-network-btn">
            配置网络
          </button>
        </div>

        {error && <ErrorBanner message={error} onRetry={() => void reload(false)} />}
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
                    <th style={{ minWidth: 88 }}>网络读</th>
                    <th style={{ minWidth: 88 }}>网络写</th>
                    <th style={{ minWidth: 46 }}>告警</th>
                    <th style={{ minWidth: 52 }}>健康度</th>
                    <th style={{ minWidth: 122 }}>操作</th>
                  </tr>
                </thead>
                <tbody>
                  <tr className="group-row"><td colSpan={14}><span className="group-caret">⌄</span> 未分组（{filtered.length}）</td></tr>
                  {filtered.length === 0 && (
                    <tr><td colSpan={14}><EmptyState>{hosts.length === 0 ? '暂无主机，等待 Agent 注册后自动出现' : '没有匹配的主机'}</EmptyState></td></tr>
                  )}
                  {filtered.map((h) => {
                    const live = h.status === 'ONLINE';
                    const st = hostStatus(h.status);
                    const cpu = metricNumber('host.cpu.usage_percent', h.latest['host.cpu.usage_percent'], live);
                    const mem = metricNumber('host.memory.usage_percent', h.latest['host.memory.usage_percent'], live);
                    const sw = metricNumber('host.swap.usage_percent', h.latest['host.swap.usage_percent'], live);
                    const disk = metricNumber('host.disk.usage_percent', h.latest['host.disk.usage_percent'], live);
                    const ac = alertCount(h);
                    return (
                      <tr key={h.id} data-host-id={h.id} data-host-status={h.status}>
                        <td><span className="res-name">[Linux] <a href={`/hosts/${h.id}`} onClick={(e) => { e.preventDefault(); navigate(`/hosts/${h.id}`); }}>{h.name}</a></span></td>
                        <td><StatusBadge tone={st.tone} text={st.text} /></td>
                        <td>{live ? fmtUptime(h.latest['host.uptime_seconds']?.status === 'OK' ? h.latest['host.uptime_seconds'].value : null) : '—'}</td>
                        <MetricCell text={metricText('host.cpu.usage_percent', h.latest['host.cpu.usage_percent'], live)} bar={cpu} sub={live && h.cpuCores ? `${h.cpuCores}核` : undefined} tone="blue" />
                        <MetricCell text={metricText('host.memory.usage_percent', h.latest['host.memory.usage_percent'], live)} bar={mem} sub={live && h.memTotalMb ? `${trimNum(h.memTotalMb / 1024)}GB` : undefined} tone="orange" />
                        <MetricCell text={metricText('host.swap.usage_percent', h.latest['host.swap.usage_percent'], live)} bar={sw} tone="orange" />
                        <MetricCell text={metricText('host.disk.usage_percent', h.latest['host.disk.usage_percent'], live)} bar={disk} sub={live && h.diskTotalMb ? `${trimNum(h.diskTotalMb / 1024)}GB` : undefined} tone="blue" />
                        <td>{metricText('host.disk.read_kbps', h.latest['host.disk.read_kbps'], live)}</td>
                        <td>{metricText('host.disk.write_kbps', h.latest['host.disk.write_kbps'], live)}</td>
                        <td>{metricText('host.net.rx_kbps', h.latest['host.net.rx_kbps'], live)}</td>
                        <td>{metricText('host.net.tx_kbps', h.latest['host.net.tx_kbps'], live)}</td>
                        <td>{live && ac > 0 ? <span className="alert-pill alert-pill-orange">{ac}</span> : <span className="muted">--</span>}</td>
                        <td className="muted">--</td>
                        <td className="ops-cell">
                          <a href={`/hosts/${h.id}`} onClick={(e) => { e.preventDefault(); navigate(`/hosts/${h.id}`); }}>打开</a>
                          <button type="button" className="link-btn" onClick={() => setNetHost(h)}>配置网络</button>
                        </td>
                      </tr>
                    );
                  })}
                </tbody>
              </table>
            </div>
            <div className="table-foot-note">
              失联阈值 <code>mf_invalid_time</code>（默认 180s）：超过阈值未收到心跳，连接状态显示“未知”，数值显示“—”（不显示过期缓存）。
              “健康度”W0-B 未采集，显示 <code>--</code>；主机级健康度口径见验收记录（W1 补齐）。
            </div>
          </div>
        )}
      </div>
      {netHost && (
        <NetworkDialog host={netHost} onClose={() => setNetHost(null)} onSaved={async () => { setNetHost(null); await reload(true); }} />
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

// 避免未使用告警
void IconHost;
