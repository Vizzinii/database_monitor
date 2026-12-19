import React, { useMemo, useState } from 'react';
import { useNavigate } from 'react-router-dom';
import { api, errorMessage, settle } from '../api';
import type { AlertEvent, DbInstance, Host, ProbeResult, DirectTestResult, SystemConfigItem } from '../types';
import { useAsync, ErrorBanner, EmptyState, Modal, ConfirmDialog, Spinner, StatusBadge, useToast } from '../ui';
import { useRefreshOnTick, useShell, PageTabs } from '../Shell';
import {
  fmtTime, fmtUptime, dbStatus, metricNumber, metricText, trimNum, DB_FREQ_FIELDS,
} from '../format';
import { IconDatabase, IconMonitor, IconPlus, IconRefresh, IconSearch, IconChevron } from '../Icons';

interface DbsData {
  dbs: DbInstance[];
  active: AlertEvent[];
  hosts: Host[];
  probes: ProbeResult | null;
}

export default function DatabasesPage() {
  const navigate = useNavigate();
  const toast = useToast();
  const { markUpdated, can } = useShell();
  const canManage = can('db.manage');
  const [query, setQuery] = useState('');
  const [editing, setEditing] = useState<DbInstance | null | undefined>(undefined); // undefined=closed, null=add
  const [deleting, setDeleting] = useState<DbInstance | null>(null);
  const [deleteBusy, setDeleteBusy] = useState(false);

  const { data, loading, error, reload } = useAsync<DbsData>(async () => {
    const [d, a, h] = await Promise.all([
      api<{ items: DbInstance[] }>('/api/db-instances'),
      settle(api<{ items: AlertEvent[] }>('/api/alert-events?status=ACTIVE&limit=500')),
      settle(api<{ items: Host[] }>('/api/hosts')),
    ]);
    markUpdated();
    return { dbs: d.items || [], active: a.data?.items || [], hosts: h.data?.items || [], probes: null };
  });
  useRefreshOnTick(reload);

  const dbs = data?.dbs || [];
  const active = data?.active || [];
  const hosts = data?.hosts || [];
  const filtered = useMemo(
    () => dbs.filter((d) => !query.trim() || d.name.toLowerCase().includes(query.trim().toLowerCase())),
    [dbs, query],
  );
  const normal = dbs.filter((d) => d.enabled && d.status === 'ONLINE').length;
  const warning = dbs.filter((d) => d.enabled && d.activeAlerts > 0).length;
  const dm8 = dbs.filter((d) => d.dbType === 'DM8').length;

  function alertCount(d: DbInstance) {
    return active.filter((e) => e.resourceType === 'DB' && e.resourceId === d.id).length;
  }

  async function doDelete() {
    if (!deleting) return;
    setDeleteBusy(true);
    try {
      await api(`/api/db-instances/${deleting.id}`, { method: 'DELETE' });
      toast(`已删除数据库监控对象“${deleting.name}”`, 'ok');
      setDeleting(null);
      await reload(true);
    } catch (e) {
      toast(errorMessage(e), 'error');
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
        <div className="toolbar" data-testid="db-toolbar">
          <div className="toolbar-title">数据库列表（{dbs.length}）</div>
          <div className="tb-badge tb-blue">正常 <b>{normal}</b></div>
          <div className="tb-badge tb-cyan">DB <b>{dm8}</b></div>
          <div className="tb-badge tb-orange">告警中 <b>{warning}</b></div>
          <div className="toolbar-spacer" />
          <div className="search-box">
            <IconSearch size={14} />
            <input placeholder="名称/集群名称" value={query} onChange={(e) => setQuery(e.target.value)} aria-label="搜索数据库" />
          </div>
          <button type="button" className="btn btn-ghost-blue" onClick={() => void reload(false)}><IconRefresh size={14} /> 刷新</button>
          {canManage && <button type="button" className="btn btn-primary" onClick={() => setEditing(null)} data-testid="db-add-btn"><IconPlus size={14} /> 添加</button>}
        </div>

        {error && <ErrorBanner message={error} onRetry={() => void reload(false)} />}
        {loading && !data && <div className="card loading-card"><Spinner /> 加载中…</div>}

        {data && (
          <div className="card table-card">
            <div className="table-scroll">
              <table className="table db-table" data-testid="db-table">
                <thead>
                  <tr>
                    <th style={{ minWidth: 170 }}>名称</th>
                    <th style={{ minWidth: 96 }}>连接状态</th>
                    <th style={{ minWidth: 86 }}>运行时长</th>
                    <th style={{ minWidth: 120 }}>许可证到期天数</th>
                    <th style={{ minWidth: 80 }}>状态</th>
                    <th style={{ minWidth: 90 }}>模式</th>
                    <th style={{ minWidth: 64 }}>会话</th>
                    <th style={{ minWidth: 72 }}>TPS</th>
                    <th style={{ minWidth: 72 }}>QPS</th>
                    <th style={{ minWidth: 92 }}>等待任务数</th>
                    <th style={{ minWidth: 60 }}>锁数</th>
                    <th style={{ minWidth: 96 }} title="W1.4 新指标 db.memory.buffer_pool_hit_percent（不是数据库级 CPU/内存使用率）">缓冲池命中率</th>
                    <th style={{ minWidth: 96 }} title="W1.4 新指标 db.memory.pool_used_percent">内存池占用率</th>
                    <th style={{ minWidth: 92 }} title="W1.4 新指标 db.redo.usage_percent">重做日志使用率</th>
                    <th style={{ minWidth: 78 }} title="W1.4 新指标 db.trx.active_count">活跃事务</th>
                    <th style={{ minWidth: 60 }}>告警</th>
                    <th style={{ minWidth: 64 }}>健康度</th>
                    <th style={{ minWidth: 190 }}>操作</th>
                  </tr>
                </thead>
                <tbody>
                  <tr className="group-row"><td colSpan={18}><span className="group-caret">⌄</span> 单实例（{filtered.length}）</td></tr>
                  {filtered.length === 0 && (
                    <tr><td colSpan={18}><EmptyState>暂无数据库监控对象，点击右上角“添加”手动添加实例</EmptyState></td></tr>
                  )}
                  {filtered.map((d) => {
                    const live = d.enabled && d.status === 'ONLINE';
                    const st = dbStatus(d.status, d.enabled);
                    const L = d.latest || {};
                    const ac = alertCount(d);
                    const textSample = (m: string) => (live && L[m]?.status === 'OK' ? (L[m].valueText ?? '—') : '—');
                    const intSample = (m: string) => {
                      const v = live && L[m]?.status === 'OK' && L[m].value !== null && L[m].value !== undefined ? Math.round(Number(L[m].value)) : null;
                      return v === null ? '—' : String(v);
                    };
                    return (
                      <tr key={d.id} data-db-id={d.id} data-db-status={d.status}>
                        <td>
                          <span className="res-name">[{d.dbType}] <a href={`/databases/${d.id}`} onClick={(e) => { e.preventDefault(); navigate(`/databases/${d.id}`); }}>{d.name}</a></span>
                          <div className="sub-small muted">{d.host}:{d.port}</div>
                        </td>
                        <td><StatusBadge tone={st.tone} text={st.text} />{d.status === 'ERROR' && d.lastError && <div className="err-mini" title={d.lastError}>查看详情</div>}</td>
                        <td>{live ? metricText('db.uptime_seconds', L['db.uptime_seconds'], true) : '—'}</td>
                        <td>{live ? metricText('db.license.days_remaining', L['db.license.days_remaining'], true) : '—'}</td>
                        <td>{textSample('db.instance.open')}</td>
                        <td>{textSample('db.instance.mode')}</td>
                        <td>{intSample('db.sessions.total')}</td>
                        <td>{live ? metricText('db.tps', L['db.tps'], true) : '—'}</td>
                        <td>{live ? metricText('db.qps', L['db.qps'], true) : '—'}</td>
                        <td>{intSample('db.trx.wait_count')}</td>
                        <td>{intSample('db.locks.total')}</td>
                        {/* W1.4 新指标（真实样本；未采/旧样本显示 —）；数据库级 CPU/内存/磁盘/网络列仍未实现，不在此伪造 */}
                        <td data-metric="db.memory.buffer_pool_hit_percent">{metricText('db.memory.buffer_pool_hit_percent', L['db.memory.buffer_pool_hit_percent'], live)}</td>
                        <td data-metric="db.memory.pool_used_percent">{metricText('db.memory.pool_used_percent', L['db.memory.pool_used_percent'], live)}</td>
                        <td data-metric="db.redo.usage_percent">{metricText('db.redo.usage_percent', L['db.redo.usage_percent'], live)}</td>
                        <td data-metric="db.trx.active_count">{metricText('db.trx.active_count', L['db.trx.active_count'], live)}</td>
                        <td>{live && ac > 0 ? <span className="alert-pill alert-pill-orange">{ac}</span> : <span className="muted">--</span>}</td>
                        <td className="muted" title="W0-B 未采集健康度口径，W1 对齐；不显示假数值">--</td>
                        <td className="ops-cell">
                          <a href={`/databases/${d.id}`} onClick={(e) => { e.preventDefault(); navigate(`/databases/${d.id}`); }}>打开</a>
                          {canManage && <button type="button" className="link-btn" onClick={() => setEditing(d)}>编辑</button>}
                          {canManage && <button type="button" className="link-btn link-danger" onClick={() => setDeleting(d)}>删除</button>}
                        </td>
                      </tr>
                    );
                  })}
                </tbody>
              </table>
            </div>
            <div className="table-foot-note">
              数据来自 Agent 周期上报的最新 OK 样本（未采项以 <code>—</code>/<code>--</code> 标记，不显示假 0）。
              “缓冲池命中率 / 内存池占用率 / 重做日志使用率 / 活跃事务”为 W1.4 新增数据库指标（真实样本，未采显示 <code>—</code>）；
              数据库级 CPU/内存/磁盘/网络/QPS(IN PL/SQL) 列仍未实现（D4 保留）。
              数据库失联阈值 <code>db_invalid_time</code>（默认 300s）：超过阈值未收到上报显示“未知”，数值显示“—”。
              “健康度”仍未实现口径，显示 <code>--</code>（D3）。
            </div>
          </div>
        )}
      </div>

      {editing !== undefined && (
        <DbInstanceDialog
          item={editing}
          hosts={hosts}
          onClose={() => setEditing(undefined)}
          onSaved={async () => { setEditing(undefined); await reload(true); }}
        />
      )}
      {deleting && (
        <ConfirmDialog
          title="删除数据库监控对象"
          message={<>确定删除 <strong>{deleting.name}</strong> 吗？<br />将删除监控对象、加密凭据与采集频率配置（历史样本保留），并使配置版本 +1。</>}
          confirmText="删除"
          danger
          busy={deleteBusy}
          onConfirm={() => void doDelete()}
          onCancel={() => setDeleting(null)}
        />
      )}
    </>
  );
}

// ============================================================================ 添加/编辑实例表单

interface TestState { running: boolean; kind?: string; success?: boolean; message?: string; latencyMs?: number | null; status?: string }

function DbInstanceDialog({ item, hosts, onClose, onSaved }: { item: DbInstance | null; hosts: Host[]; onClose: () => void; onSaved: () => Promise<void> }) {
  const toast = useToast();
  const editing = item !== null;
  const [hostId, setHostId] = useState<string>(item ? String(item.hostId) : '');
  const [siteType, setSiteType] = useState(item?.siteType || 'DB');
  const [port, setPort] = useState(item ? String(item.port) : '');
  const [username, setUsername] = useState(item?.username || '');
  const [password, setPassword] = useState('');
  const [connectParams, setConnectParams] = useState(item?.connectParams || '');
  const [name, setName] = useState(item?.name || '');
  const [enabled, setEnabled] = useState(item ? item.enabled : true);
  const [serviceName, setServiceName] = useState(item?.serviceName || '');
  const [instanceName, setInstanceName] = useState(item?.instanceName || '');
  const [description, setDescription] = useState(item?.description || '');
  const [freq, setFreq] = useState<Record<string, string>>(() => {
    const f: Record<string, string> = {};
    // 新增实例：预填平台默认频率（旧 4 键 60/60/600/60 + W1.4 新 3 键 60，与 PlatformService.DB_DEFAULT_FREQ 一致）；编辑：显示该实例当前值
    const DEFAULTS: Record<string, string> = {
      gather_db_info_freq: '60', gather_db_stat_freq: '60', gather_db_tablespace_freq: '600', gather_db_arch_freq: '60',
      gather_db_memory_freq: '60', gather_db_redo_freq: '60', gather_db_trx_freq: '60',
    };
    for (const key of DB_FREQ_FIELDS) f[key.key] = String(item?.frequencies?.[key.key] ?? DEFAULTS[key.key] ?? '');
    return f;
  });
  const [showMonitorConfig, setShowMonitorConfig] = useState(true);
  const [testMenu, setTestMenu] = useState(false);
  const [test, setTest] = useState<TestState | null>(null);
  const [busy, setBusy] = useState(false);
  const [err, setErr] = useState<string | null>(null);

  const selectableHosts = hosts.filter((h) => h.innerIp && h.innerIp.trim());
  const selectedHost = hosts.find((h) => String(h.id) === hostId) || null;
  const noHostNetwork = selectableHosts.length === 0;

  function validate(basic: boolean): string | null {
    if (!hostId) return '请选择主机（主机未配置网络时下拉为空，请先到“主机监控 → 配置网络”填写内网 IP）';
    if (!selectedHost || !selectedHost.innerIp) return '所选主机未配置网络（inner_ip 为空），不能添加数据库监控';
    if (!/^\d+$/.test(port.trim()) || Number(port) < 1 || Number(port) > 65535) return '端口号必须为 1–65535 的整数';
    if (!username.trim()) return '用户名必填';
    if (!editing && !password) return '密码必填（只写不读，不回显）';
    if (basic) {
      if (!name.trim()) return '名称必填';
      for (const key of DB_FREQ_FIELDS) {
        const v = freq[key.key].trim();
        if (!/^\d+$/.test(v) || Number(v) < 0 || Number(v) > 86400) return `${key.label} 必须为 0–86400 的整数（秒，0=关闭）`;
      }
    }
    return null;
  }

  async function runTest(kind: 'direct' | 'probe') {
    setTestMenu(false);
    const v = validate(false);
    if (v) { setTest({ running: false, kind, success: false, message: v }); return; }
    setTest({ running: true, kind });
    try {
      if (kind === 'direct') {
        const body: any = {
          host: selectedHost!.innerIp, port: Number(port), username: username.trim(), connectParams: connectParams.trim(),
        };
        if (password) body.password = password;
        else if (item) body.dbInstanceId = item.id;
        const r = await api<DirectTestResult>('/api/db-instances/test-connection', { method: 'POST', body });
        setTest({ running: false, kind, success: !!r.success, message: r.message || '', latencyMs: r.latencyMs, status: r.success ? 'SUCCESS' : 'FAILED' });
      } else {
        let body: any;
        if (item && !password) {
          // 使用已保存的凭据与连接信息（不能 ad-hoc 无密码）
          body = { dbInstanceId: item.id, waitMs: 12000, timeoutMs: 5000 };
        } else {
          if (!selectedHost) throw new Error('主机无效');
          body = {
            agentId: selectedHost.agentId, host: selectedHost.innerIp, port: Number(port), username: username.trim(),
            password, instanceName: instanceName.trim() || name.trim() || undefined, connectParams: connectParams.trim(),
            waitMs: 12000, timeoutMs: 5000,
          };
        }
        const r = await api<ProbeResult>('/api/probes', { method: 'POST', body });
        setTest({ running: false, kind, success: !!r.success, message: r.message || r.status || '', latencyMs: r.latencyMs, status: r.status });
      }
    } catch (e) {
      setTest({ running: false, kind, success: false, message: errorMessage(e) });
    }
  }

  async function save(closeAfter: boolean) {
    setErr(null);
    const v = validate(true);
    if (v) { setErr(v); return; }
    setBusy(true);
    try {
      const frequencies: Record<string, number> = {};
      for (const key of DB_FREQ_FIELDS) frequencies[key.key] = Number(freq[key.key]);
      const body: any = {
        hostId: Number(hostId), name: name.trim(), dbType: 'DM8', port: Number(port), siteType,
        instanceName: instanceName.trim() || undefined, serviceName: serviceName.trim(), username: username.trim(),
        connectParams: connectParams.trim(), monitorMode: 'agent', enabled, description: description.trim(), frequencies,
      };
      if (password) body.password = password;
      if (editing) {
        await api(`/api/db-instances/${item!.id}`, { method: 'PUT', body });
        toast('数据库监控对象已更新（配置版本 +1，Agent 下个周期生效）', 'ok');
      } else {
        await api('/api/db-instances', { method: 'POST', body });
        toast('已添加数据库监控对象（配置版本 +1，Agent 下个周期拉取并采集）', 'ok');
      }
      if (closeAfter) await onSaved();
    } catch (e) {
      setErr(errorMessage(e));
    } finally {
      setBusy(false);
    }
  }

  return (
    <Modal
      title={editing ? `编辑实例 - ${item!.name}` : '添加实例'}
      onClose={busy ? () => undefined : onClose}
      width={900}
      testId="db-instance-dialog"
      footer={
        <div className="dialog-foot-row">
          <div className="dialog-test-zone">
            <div className="split-btn-wrap">
              <button type="button" className="btn" onClick={() => setTestMenu((v) => !v)} disabled={test?.running === true || busy} data-testid="db-test-btn">
                测试 <IconChevron size={13} />
              </button>
              {testMenu && (
                <div className="drop-menu" onMouseLeave={() => setTestMenu(false)} data-testid="db-test-menu">
                  <button type="button" onClick={() => void runTest('direct')} data-testid="db-test-direct">直连测试</button>
                  <button type="button" onClick={() => void runTest('probe')} data-testid="db-test-probe">代理测试</button>
                </div>
              )}
            </div>
            <button type="button" className="btn btn-primary" onClick={() => void save(true)} disabled={busy} data-testid="db-save-close">保存并关闭</button>
            <button type="button" className="btn" onClick={() => void save(false)} disabled={busy} data-testid="db-save">保存</button>
            <button type="button" className="btn" onClick={onClose} disabled={busy} data-testid="db-cancel">取消</button>
          </div>
        </div>
      }
    >
      <div className="form-grid db-form" data-testid="db-form">
        <label className="form-label">站点类型<span className="req">*</span></label>
        <select className="input" value={siteType} onChange={(e) => setSiteType(e.target.value)} name="siteType" data-testid="db-site-type">
          <option value="DB">DB</option>
        </select>
        <label className="form-label">主机<span className="req">*</span></label>
        <select className="input" value={hostId} onChange={(e) => setHostId(e.target.value)} name="hostId" data-testid="db-host-select">
          <option value="">{noHostNetwork ? '（主机下拉为空：暂无已配置网络的主机）' : '请选择主机'}</option>
          {selectableHosts.map((h) => <option key={h.id} value={h.id}>{h.name}（{h.innerIp}）</option>)}
        </select>
        <label className="form-label">端口号<span className="req">*</span></label>
        <input className="input" name="port" value={port} onChange={(e) => setPort(e.target.value)} placeholder="如 5238" inputMode="numeric" data-testid="db-port" />
        <label className="form-label">用户名<span className="req">*</span></label>
        <input className="input" name="username" value={username} onChange={(e) => setUsername(e.target.value)} placeholder="如 SYSDBA" autoComplete="off" data-testid="db-username" />
        <label className="form-label">密码<span className="req">*</span></label>
        <input className="input" name="password" type="password" value={password} onChange={(e) => setPassword(e.target.value)} autoComplete="new-password"
          placeholder={editing ? '已保存（不回显）；留空表示不修改' : '只写不读，不回显'} data-testid="db-password" />
        <label className="form-label">连接参数</label>
        <input className="input" name="connectParams" value={connectParams} onChange={(e) => setConnectParams(e.target.value)} placeholder="格式：key1=value1&key2=value2，多个参数间用&分隔" data-testid="db-connect-params" />
        <label className="form-label">名称<span className="req">*</span></label>
        <input className="input" name="name" value={name} onChange={(e) => setName(e.target.value)} placeholder="实例监控名称，如 EXAMDB" data-testid="db-name" />
        <label className="form-label">启用</label>
        <label className="check-label">
          <input type="checkbox" checked={enabled} onChange={(e) => setEnabled(e.target.checked)} name="enabled" data-testid="db-enabled" />
          <span>启用监控（停用后 Agent 不再采集该实例）</span>
        </label>
        <label className="form-label">服务名</label>
        <input className="input" name="serviceName" value={serviceName} onChange={(e) => setServiceName(e.target.value)} placeholder="可选；服务方式启动时填写" data-testid="db-service-name" />
        <label className="form-label">实例名</label>
        <input className="input" name="instanceName" value={instanceName} onChange={(e) => setInstanceName(e.target.value)} placeholder="可选；缺省与名称相同（如 EXAMSVR）" data-testid="db-instance-name" />
        <label className="form-label">描述</label>
        <textarea className="input textarea" name="description" value={description} onChange={(e) => setDescription(e.target.value)} placeholder="附加的描述信息" rows={2} data-testid="db-description" />

        <div className="form-section-label">监控配置</div>
        <div className="form-section-box">
          <button type="button" className="link-btn form-section-toggle" onClick={() => setShowMonitorConfig((v) => !v)}>
            {showMonitorConfig ? '收起' : '展开'} 采集频率（每秒，0=关闭；每行一个参数）
          </button>
          {showMonitorConfig && (
            <div className="freq-grid" data-testid="db-freq-grid">
              {DB_FREQ_FIELDS.map((f) => (
                <label key={f.key} className="freq-row">
                  <span className="freq-key">{f.key}</span>
                  <span className="freq-eq">=</span>
                  <input className="input freq-input" name={f.key} value={freq[f.key]} inputMode="numeric"
                    onChange={(e) => setFreq({ ...freq, [f.key]: e.target.value })} placeholder="60" data-testid={`db-freq-${f.key}`} />
                  <span className="freq-unit">秒</span>
                </label>
              ))}
            </div>
          )}
          <div className="form-hint">采集频率与告警规则分层存储；保存后全局配置版本 +1，Agent 下一周期按新频率采集。</div>
        </div>
      </div>

      {noHostNetwork && (
        <div className="form-warn" data-testid="db-no-host-hint">
          主机下拉为空：还没有主机配置内网 IP。请先到“主机监控 → 配置网络”为 Agent 主机填写内网 IP。
        </div>
      )}
      {editing && test && !password && !test.running && (
        <div className="form-hint">测试使用的是<strong>已保存</strong>的凭据与连接信息（口令不回显）。修改地址/端口/用户名后如需按新值测试，请重新输入密码。</div>
      )}

      {test && (
        <div className={`test-result ${test.running ? 'testing' : test.success ? 'ok' : 'fail'}`} role="status" data-testid="db-test-result" data-test-status={test.running ? 'RUNNING' : (test.status || (test.success ? 'SUCCESS' : 'FAILED'))}>
          {test.running ? (
            <><Spinner /> {test.kind === 'direct' ? '正在直连测试（平台进程 JDBC 直接连接目标库）…' : '正在代理测试（等待 Agent 领取探针并回传，最多 12 秒；Agent 离线或超时直接提示不可达）…'}</>
          ) : (
            <>
              <strong>{test.kind === 'direct' ? '直连测试' : '代理测试'}：{test.success ? '成功' : '失败'}</strong>
              {test.status && <span className="test-status-tag">{test.status}</span>}
              {test.latencyMs !== null && test.latencyMs !== undefined && <span className="test-latency">耗时 {test.latencyMs} ms</span>}
              <div className="test-message">{test.message}</div>
            </>
          )}
        </div>
      )}

      <div className="form-unsupported" data-testid="db-unsupported-fields">
        <strong>W0-B 范围说明：</strong>仅支持 DM8 单实例（站点类型 DB）。官方表单中的 SYSDBA/SYSAUDITOR/SYSSSO/SYSDBO 密码、启动命令、备份扫描路径、自动拉起、扩展配置、集群（DW 等）配置不在 W0-B 范围，未渲染为可编辑字段（不落库、不伪造），转入 W1/W2。
      </div>
      {err && <div className="form-error" role="alert" data-testid="db-form-error">{err}</div>}
    </Modal>
  );
}
