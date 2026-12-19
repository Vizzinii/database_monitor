import React, { useEffect, useMemo, useRef, useState } from 'react';
import { NavLink, useNavigate, useParams } from 'react-router-dom';
import { commandsApi, errorMessage, settle, api } from '../api';
import type { AgentCommand, AgentNode, CommandStatus, Host } from '../types';
import { useAsync, ErrorBanner, EmptyState, Modal, Spinner, StatusBadge, useToast } from '../ui';
import { useRefreshOnTick, useShell, PageTabs } from '../Shell';
import { fmtTime, hostStatus } from '../format';
import {
  COMMAND_TYPES, commandActionable, commandParamsText, commandResultText, commandStatusLabel,
  commandStatusTone, commandTypeLabel,
} from '../auth';
import { IconDatabase, IconMonitor, IconPlay, IconRefresh, IconStop, IconTerminal } from '../Icons';

const STATUS_FILTERS: { value: string; label: string }[] = [
  { value: '', label: '全部状态' },
  { value: 'PENDING', label: '待领取' },
  { value: 'CLAIMED', label: '已领取' },
  { value: 'RUNNING', label: '执行中' },
  { value: 'SUCCEEDED', label: '成功' },
  { value: 'FAILED', label: '失败' },
  { value: 'TIMEOUT', label: '超时' },
  { value: 'CANCELLED', label: '已取消' },
  { value: 'EXPIRED', label: '已过期' },
];

interface AgentsResp { items?: AgentNode[]; agents?: AgentNode[] }

/** 归一化 Agent 能力：后端可能是 string[]，也可能是逗号分隔字符串。 */
function agentCapabilities(a?: AgentNode | null): string[] {
  if (!a) return [];
  const c: any = (a as any).capabilities;
  if (Array.isArray(c)) return c.map(String);
  if (typeof c === 'string') return c.split(',').map((s) => s.trim()).filter(Boolean);
  return [];
}

function agentProtocol(a?: AgentNode | null): string {
  if (!a) return '';
  return String((a as any).protocolVersion || (a as any).protocol || '');
}

/** 旧 Agent（无 commands.v1 能力）→ 待升级。 */
export function agentCommandSupported(a?: AgentNode | null): boolean {
  if (!a) return false;
  const caps = agentCapabilities(a);
  if (caps.includes('commands.v1')) return true;
  // 协议 v1.2 且能力未解析到具体字符串时，以 capabilities 为准（契约：按能力判断）
  return false;
}

export default function HostCommandsPage() {
  const { id } = useParams();
  const navigate = useNavigate();
  const toast = useToast();
  const { markUpdated, can } = useShell();
  const [status, setStatus] = useState('');
  const [type, setType] = useState('');
  const [page, setPage] = useState(1);
  const [size] = useState(20);
  const [creating, setCreating] = useState(false);
  const [cancelling, setCancelling] = useState<number | null>(null);
  const [actionError, setActionError] = useState<string | null>(null);
  const [detail, setDetail] = useState<AgentCommand | null>(null);

  const canExecute = can('command.execute');
  const canHostView = can('host.view');

  interface Data { host: Host | null; agent: AgentNode | null; commands: AgentCommand[]; total: number; page: number; size: number }
  const { data, loading, error, reload, setData } = useAsync<Data>(async () => {
    const [hostR, agentsR, cmdsR] = await Promise.all([
      settle(api<Host>(`/api/hosts/${id}`)),
      settle(api<AgentsResp | AgentNode[]>('/api/agents')),
      commandsApi.list({ hostId: id, status, type, page, size }),
    ]);
    markUpdated();
    const agents = Array.isArray(agentsR.data) ? agentsR.data : ((agentsR.data as AgentsResp)?.items || (agentsR.data as AgentsResp)?.agents || []);
    const agent = agents.find((a) => String((a as any).hostId) === String(id)) || null;
    return {
      host: hostR.data || null,
      agent,
      commands: cmdsR.items,
      total: cmdsR.total,
      page: cmdsR.page,
      size: cmdsR.size,
    };
  }, [id, status, type, page]);
  useRefreshOnTick(reload);

  // 有未终态命令时高频轮询（不依赖全局 60s 刷新）；终态后停止。
  const hasActive = useMemo(() => (data?.commands || []).some((c) => commandActionable(c.status)), [data]);
  const reloadRef = useRef(reload);
  reloadRef.current = reload;
  useEffect(() => {
    if (!hasActive) return;
    const t = window.setInterval(() => { void reloadRef.current(true); }, 4000);
    return () => window.clearInterval(t);
  }, [hasActive]);

  const host = data?.host;
  const agent = data?.agent;
  // 旧 Agent 判定看 capabilities（commands.v1）。查不到 Agent 信息时不做“待升级”误判：允许尝试创建，由服务端 409 AGENT_UPGRADE_REQUIRED 校验。
  const capabilityKnown = !!agent;
  const upgradeRequired = capabilityKnown && !agentCommandSupported(agent);
  const supported = !upgradeRequired;
  const st = hostStatus(host?.status || 'UNKNOWN');
  const commands = data?.commands || [];
  const total = data?.total || 0;
  const totalPages = Math.max(1, Math.ceil(total / (data?.size || size)));
  const currentPage = data?.page || page;

  const monitorTabs = [
    ...(can('host.view') ? [{ label: '主机', to: '/hosts', icon: <IconMonitor size={16} /> }] : []),
    ...(can('db.view') ? [{ label: '数据库', to: '/databases', icon: <IconDatabase size={16} /> }] : []),
    ...(can('host.view') ? [{ label: '进程', to: '/processes', icon: <IconMonitor size={16} /> }] : []),
  ];

  async function cancel(cmd: AgentCommand) {
    setActionError(null);
    setCancelling(cmd.id);
    try {
      await commandsApi.cancel(cmd.id);
      toast('命令已取消', 'ok');
      await reload(true);
    } catch (e) {
      // 409 COMMAND_ALREADY_FINISHED：显示服务端 message 并刷新状态
      setActionError(errorMessage(e));
      toast(errorMessage(e), 'error');
      await reload(true);
    } finally {
      setCancelling(null);
    }
  }

  return (
    <>
      <PageTabs items={monitorTabs} />
      <div className="content-inner" data-testid="host-commands">
        <div className="detail-head">
          <div className="detail-title">
            <button type="button" className="link-btn" onClick={() => navigate('/hosts')}>主机</button>
            <span className="crumb-sep">/</span>
            {canHostView && host
              ? <button type="button" className="link-btn detail-title-link" onClick={() => navigate(`/hosts/${id}`)}>{host.name}</button>
              : <h2>主机 #{id}</h2>}
            <span className="crumb-sep">/</span>
            <h2>远程命令</h2>
            {host && <StatusBadge tone={st.tone} text={st.text} />}
          </div>
          <div className="detail-tabs">
            {canHostView && <NavLink end to={`/hosts/${id}`} className={({ isActive }) => `detail-subtab ${isActive ? 'active' : ''}`}>概览</NavLink>}
            <NavLink to={`/hosts/${id}/commands`} className={({ isActive }) => `detail-subtab ${isActive ? 'active' : ''}`}>
              <IconTerminal size={14} /> 远程命令
            </NavLink>
          </div>
        </div>

        {error && !data && <ErrorBanner message={error} onRetry={() => void reload(false)} />}

        <section className="card detail-card" data-testid="commands-agent-info">
          <div className="card-title">Agent 命令能力</div>
          {!agent ? (
            <div className="form-warn" data-testid="commands-agent-missing">
              未查询到该主机的 Agent 信息，无法在页面判断命令能力；仍可尝试创建命令，由服务端校验 Agent 能力（旧版返回 409 <code>AGENT_UPGRADE_REQUIRED</code>）。
            </div>
          ) : (
            <div className="cmd-agent-row">
              <div>
                <span className="muted">Agent 版本：</span><strong>{agent.version || '—'}</strong>
                {agentProtocol(agent) && <span className="muted">（协议 {agentProtocol(agent)}）</span>}
              </div>
              <div>
                <span className="muted">能力：</span><span className="mono small">{agentCapabilities(agent).join(', ') || '—'}</span>
              </div>
              {upgradeRequired ? (
                <div className="cmd-cap-upgrade" data-testid="commands-agent-upgrade-required">
                  <strong>Agent 待升级</strong>：当前 Agent 协议版本不支持远程命令（缺少 <code>commands.v1</code> 能力），无法创建/执行命令。
                  请将 Agent 升级至 v1.2 后重试；旧版 Agent 仍可正常注册/心跳/上报。
                </div>
              ) : (
                <div className="cmd-cap-ok" data-testid="commands-agent-supported">支持远程命令（commands.v1）</div>
              )}
            </div>
          )}
        </section>

        <div className="toolbar" data-testid="commands-toolbar">
          <div className="toolbar-title">远程命令（{total}）</div>
          <label className="inline-filter">
            <span>状态</span>
            <select className="input input-sm" value={status} onChange={(e) => { setStatus(e.target.value); setPage(1); }} data-testid="commands-status-filter" aria-label="按状态筛选命令">
              {STATUS_FILTERS.map((s) => <option key={s.value} value={s.value}>{s.label}</option>)}
            </select>
          </label>
          <label className="inline-filter">
            <span>类型</span>
            <select className="input input-sm" value={type} onChange={(e) => { setType(e.target.value); setPage(1); }} data-testid="commands-type-filter" aria-label="按类型筛选命令">
              <option value="">全部类型</option>
              {COMMAND_TYPES.map((t) => <option key={t.value} value={t.value}>{t.value}</option>)}
            </select>
          </label>
          <div className="toolbar-spacer" />
          <button type="button" className="btn" onClick={() => void reload(false)}><IconRefresh size={14} /> 刷新</button>
          <button type="button" className="btn btn-primary" onClick={() => setCreating(true)} disabled={!canExecute || !supported}
            title={!canExecute ? '当前账号没有 command.execute 权限' : upgradeRequired ? '旧版 Agent 待升级' : '创建白名单命令'}
            data-testid="command-create-btn"><IconPlay size={13} /> 新建命令</button>
        </div>
        {!canExecute && <div className="form-warn" data-testid="commands-no-execute-perm">当前账号只有查看权限（缺少 <code>command.execute</code>），不能创建或取消命令。</div>}
        {actionError && (
          <div className="error-banner" role="alert" data-testid="commands-action-error">
            <span>{actionError}</span>
            <button type="button" className="link-btn" onClick={() => setActionError(null)}>关闭</button>
          </div>
        )}
        {error && data && <ErrorBanner message={error} onRetry={() => void reload(false)} />}
        {loading && !data && <div className="card loading-card"><Spinner /> 加载中…</div>}

        {data && (
          <div className="card table-card">
            <div className="table-scroll">
              <table className="table commands-table" data-testid="commands-table">
                <thead>
                  <tr>
                    <th style={{ minWidth: 160 }}>命令 ID</th>
                    <th style={{ minWidth: 130 }}>类型</th>
                    <th style={{ minWidth: 84 }}>状态</th>
                    <th style={{ minWidth: 130 }}>创建时间</th>
                    <th style={{ minWidth: 60 }}>创建人</th>
                    <th style={{ minWidth: 130 }}>完成时间</th>
                    <th style={{ minWidth: 60 }}>尝试</th>
                    <th style={{ minWidth: 200 }}>结果</th>
                    <th style={{ minWidth: 120 }}>操作</th>
                  </tr>
                </thead>
                <tbody>
                  {commands.length === 0 && (
                    <tr><td colSpan={9}><EmptyState>暂无远程命令。{supported && canExecute ? '点击右上角“新建命令”创建 agent.ping / agent.sync_config / collect.now。' : ''}</EmptyState></td></tr>
                  )}
                  {commands.map((c) => {
                    const tone = commandStatusTone(c.status);
                    const resultSummary = c.resultMessage || c.error || c.resultCode || '';
                    return (
                      <tr key={c.id} data-command-id={c.id} data-command-status={c.status}>
                        <td>
                          <button type="button" className="link-btn mono small" onClick={() => setDetail(c)} title="查看命令详情">
                            {c.commandId || `#${c.id}`}
                          </button>
                          <div className="sub-small muted">#{c.id}</div>
                        </td>
                        <td><div>{commandTypeLabel(c.type)}</div><div className="mono small muted">{c.type}</div></td>
                        <td><CommandBadge status={c.status} /></td>
                        <td>{fmtTime(c.createdAt)}</td>
                        <td className="small">{c.createdBy ?? '—'}</td>
                        <td>{fmtTime(c.finishedAt)}</td>
                        <td>{c.attempts ?? 0}</td>
                        <td className="small cmd-result-cell" title={resultSummary || undefined}>
                          {resultSummary ? <span className={tone === 'err' ? 'err-text' : ''}>{resultSummary}</span> : <span className="muted">—</span>}
                        </td>
                        <td className="ops-cell">
                          <button type="button" className="link-btn" onClick={() => setDetail(c)}>详情</button>
                          {canExecute && commandActionable(c.status) && (
                            <button type="button" className="link-btn link-danger" disabled={cancelling === c.id}
                              onClick={() => void cancel(c)} data-testid={`command-cancel-${c.id}`}>
                              <IconStop size={12} /> {cancelling === c.id ? '取消中…' : '取消'}
                            </button>
                          )}
                        </td>
                      </tr>
                    );
                  })}
                </tbody>
              </table>
            </div>
            <div className="pager" data-testid="commands-pager">
              <span className="muted">共 {total} 条 · 第 {currentPage} / {totalPages} 页 · 每页 {data.size || size} 条</span>
              <div className="toolbar-spacer" />
              <button type="button" className="btn btn-sm" disabled={currentPage <= 1} onClick={() => setPage(Math.max(1, currentPage - 1))} data-testid="commands-prev">上一页</button>
              <button type="button" className="btn btn-sm" disabled={currentPage >= totalPages} onClick={() => setPage(currentPage + 1)} data-testid="commands-next">下一页</button>
            </div>
            <div className="table-foot-note">
              W1 命令白名单：<code>agent.ping</code>（连通性探测）、<code>agent.sync_config</code>（立即同步配置）、<code>collect.now</code>（立即采集）。
              不开放任意 shell/脚本/文件写。仅 PENDING/CLAIMED/RUNNING 可取消；已终态取消返回 409 <code>COMMAND_ALREADY_FINISHED</code>。
              命令按当前账号的主机授权范围过滤；旧版 Agent（v1.1）不进入命令路径，页面显示“待升级”。
            </div>
          </div>
        )}
      </div>

      {creating && (
        <CreateCommandDialog
          hostId={id || ''}
          hostName={host?.name || `主机 #${id}`}
          supported={supported}
          onClose={() => setCreating(false)}
          onCreated={async (cmd) => {
            setCreating(false);
            toast(`已创建命令 ${cmd.commandId || `#${cmd.id}`}（${commandTypeLabel(cmd.type)}）`, 'ok');
            setPage(1);
            await reload(true);
          }}
        />
      )}

      {detail && (
        <CommandDetailDialog
          cmd={detail}
          onClose={() => setDetail(null)}
          onRefresh={async () => {
            try {
              const fresh = await commandsApi.get(detail.id);
              setDetail(fresh);
              await reload(true);
            } catch (e) {
              setActionError(errorMessage(e));
              await reload(true);
            }
          }}
          onCancel={async () => {
            await cancel(detail);
            try {
              const fresh = await commandsApi.get(detail.id);
              setDetail(fresh);
            } catch { /* 保留旧详情，列表刷新可见新状态 */ }
          }}
          canExecute={canExecute}
          cancelling={cancelling === detail.id}
        />
      )}
    </>
  );
}

export function CommandBadge({ status }: { status?: CommandStatus | null }) {
  const tone = commandStatusTone(status);
  const cls = tone === 'ok' ? 'cmd-badge cmd-badge-ok' : tone === 'err' ? 'cmd-badge cmd-badge-err' : tone === 'run' ? 'cmd-badge cmd-badge-run' : 'cmd-badge cmd-badge-muted';
  return <span className={cls} data-command-status={status || ''}>{commandStatusLabel(status)}</span>;
}

function CreateCommandDialog({ hostId, hostName, supported, onClose, onCreated }: {
  hostId: string;
  hostName: string;
  supported: boolean;
  onClose: () => void;
  onCreated: (cmd: AgentCommand) => Promise<void>;
}) {
  const [type, setType] = useState('agent.ping');
  const [target, setTarget] = useState('ALL');
  const [timeoutSec, setTimeoutSec] = useState('30');
  const [expiresInSec, setExpiresInSec] = useState('300');
  const [idempotencyKey, setIdempotencyKey] = useState(() => {
    try {
      if (typeof crypto !== 'undefined' && typeof (crypto as any).randomUUID === 'function') return (crypto as any).randomUUID();
    } catch { /* ignore */ }
    return `ui-${Date.now()}-${Math.random().toString(36).slice(2, 10)}`;
  });
  const [busy, setBusy] = useState(false);
  const [err, setErr] = useState<string | null>(null);
  const hint = COMMAND_TYPES.find((t) => t.value === type)?.hint || '';

  async function submit() {
    setErr(null);
    if (!supported) { setErr('当前 Agent 版本不支持远程命令（待升级至 v1.2）'); return; }
    const timeout = Number(timeoutSec);
    if (!Number.isInteger(timeout) || timeout < 1 || timeout > 3600) { setErr('超时时间须为 1–3600 的整数（秒）'); return; }
    const expires = Number(expiresInSec);
    if (!Number.isInteger(expires) || expires < 1 || expires > 86400) { setErr('有效期须为 1–86400 的整数（秒）'); return; }
    const params: Record<string, unknown> = type === 'collect.now' ? { target } : {};
    setBusy(true);
    try {
      const cmd = await commandsApi.create(hostId, {
        type,
        params,
        timeoutSec: timeout,
        expiresInSec: expires,
        idempotencyKey: idempotencyKey.trim() || undefined,
      });
      await onCreated(cmd || { id: 0, type, status: 'PENDING' } as AgentCommand);
    } catch (e) {
      setErr(errorMessage(e));
    } finally {
      setBusy(false);
    }
  }

  return (
    <Modal title={`新建远程命令 - ${hostName}`} onClose={busy ? () => undefined : onClose} width={600} testId="command-create-dialog"
      footer={<>
        <button type="button" className="btn" onClick={onClose} disabled={busy}>取消</button>
        <button type="button" className="btn btn-primary" onClick={() => void submit()} disabled={busy || !supported} data-testid="command-create-submit">{busy ? '创建中…' : '创建命令'}</button>
      </>}>
      <div className="form-grid">
        <label className="form-label">命令类型<span className="req">*</span></label>
        <select className="input" value={type} onChange={(e) => setType(e.target.value)} disabled={busy} data-testid="command-type-select">
          {COMMAND_TYPES.map((t) => <option key={t.value} value={t.value}>{t.label}</option>)}
        </select>
        <label className="form-label">参数</label>
        <div>
          {type === 'collect.now' ? (
            <label className="inline-filter">
              <span>采集目标</span>
              <select className="input input-sm" value={target} onChange={(e) => setTarget(e.target.value)} disabled={busy} data-testid="command-target-select">
                <option value="ALL">ALL（主机 + 已启用数据库）</option>
                <option value="HOST">HOST（仅主机）</option>
              </select>
            </label>
          ) : <span className="muted small">无参数（{'{}'}）</span>}
        </div>
        <label className="form-label">超时（秒）<span className="req">*</span></label>
        <input className="input" value={timeoutSec} onChange={(e) => setTimeoutSec(e.target.value)} inputMode="numeric" disabled={busy} data-testid="command-timeout" />
        <label className="form-label">有效期（秒）<span className="req">*</span></label>
        <input className="input" value={expiresInSec} onChange={(e) => setExpiresInSec(e.target.value)} inputMode="numeric" disabled={busy} data-testid="command-expires" />
        <label className="form-label">幂等键</label>
        <input className="input mono small" value={idempotencyKey} onChange={(e) => setIdempotencyKey(e.target.value)} disabled={busy} data-testid="command-idempotency-key" />
      </div>
      <div className="form-hint">{hint} 命令由 Agent 主动出站领取（平台不发起入站连接）；超时/过期由服务端后台任务标记。</div>
      {!supported && <div className="form-warn">当前 Agent 版本不支持远程命令（待升级至 v1.2）。</div>}
      {err && <div className="form-error" role="alert" data-testid="command-create-error">{err}</div>}
    </Modal>
  );
}

function CommandDetailDialog({ cmd, onClose, onRefresh, onCancel, canExecute, cancelling }: {
  cmd: AgentCommand;
  onClose: () => void;
  onRefresh: () => Promise<void>;
  onCancel: () => Promise<void>;
  canExecute: boolean;
  cancelling: boolean;
}) {
  const [busy, setBusy] = useState(false);
  const [err, setErr] = useState<string | null>(null);
  async function refresh() {
    setBusy(true); setErr(null);
    try { await onRefresh(); } catch (e) { setErr(errorMessage(e)); } finally { setBusy(false); }
  }
  async function cancel() {
    setBusy(true); setErr(null);
    try { await onCancel(); } catch (e) { setErr(errorMessage(e)); } finally { setBusy(false); }
  }
  return (
    <Modal title={`命令详情 ${cmd.commandId || `#${cmd.id}`}`} onClose={busy ? () => undefined : onClose} width={720} testId="command-detail-dialog"
      footer={<>
        <button type="button" className="btn" onClick={() => void refresh()} disabled={busy} data-testid="command-detail-refresh">{busy ? '处理中…' : '刷新'}</button>
        {canExecute && commandActionable(cmd.status) && (
          <button type="button" className="btn btn-danger" onClick={() => void cancel()} disabled={busy || cancelling} data-testid="command-detail-cancel">
            {cancelling ? '取消中…' : '取消命令'}
          </button>
        )}
        <button type="button" className="btn" onClick={onClose} disabled={busy}>关闭</button>
      </>}>
      <dl className="kv-grid cmd-kv">
        <div><dt>状态</dt><dd><CommandBadge status={cmd.status} /></dd></div>
        <div><dt>类型</dt><dd>{commandTypeLabel(cmd.type)} <span className="mono small muted">{cmd.type}</span></dd></div>
        <div><dt>命令 ID</dt><dd className="mono small">{cmd.commandId || '—'}</dd></div>
        <div><dt>数据库 ID</dt><dd>#{cmd.id}</dd></div>
        <div><dt>主机 / Agent</dt><dd className="mono small">{cmd.hostId ?? '—'} / {cmd.agentId || '—'}</dd></div>
        <div><dt>创建人</dt><dd>{cmd.createdBy ?? '—'}</dd></div>
        <div><dt>创建时间</dt><dd>{fmtTime(cmd.createdAt)}</dd></div>
        <div><dt>有效期至</dt><dd>{fmtTime(cmd.expiresAt)}</dd></div>
        <div><dt>领取时间</dt><dd>{fmtTime(cmd.claimedAt)}</dd></div>
        <div><dt>租约到期</dt><dd>{fmtTime(cmd.leaseUntil)}</dd></div>
        <div><dt>开始时间</dt><dd>{fmtTime(cmd.startedAt)}</dd></div>
        <div><dt>完成时间</dt><dd>{fmtTime(cmd.finishedAt)}</dd></div>
        <div><dt>超时设置</dt><dd>{cmd.timeoutSec ?? '—'} 秒</dd></div>
        <div><dt>尝试次数</dt><dd>{cmd.attempts ?? 0}</dd></div>
        <div><dt>耗时</dt><dd>{cmd.durationMs != null ? `${cmd.durationMs} ms` : '—'}</dd></div>
        <div><dt>幂等键</dt><dd className="mono small">{cmd.idempotencyKey || '—'}</dd></div>
      </dl>
      <div className="card-subtitle">参数（params）</div>
      <pre className="json-block" data-testid="command-params">{commandParamsText(cmd)}</pre>
      <div className="card-subtitle">结果（result）</div>
      <pre className="json-block" data-testid="command-result">{commandResultText(cmd)}</pre>
      {(cmd.resultCode || cmd.resultMessage || cmd.error) && (
        <div className="form-hint">
          {cmd.resultCode && <div>结果码：<code>{cmd.resultCode}</code></div>}
          {cmd.resultMessage && <div>结果消息：{cmd.resultMessage}</div>}
          {cmd.error && <div className="err-text">错误：{cmd.error}</div>}
        </div>
      )}
      {!commandActionable(cmd.status) && <div className="form-hint">该命令已处于终态（{commandStatusLabel(cmd.status)}），不能再取消或修改结果；重复回执不会覆盖终态。</div>}
      {err && <div className="form-error" role="alert">{err}</div>}
    </Modal>
  );
}
