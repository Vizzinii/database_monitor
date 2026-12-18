import React, { useMemo, useState } from 'react';
import { auditApi, errorMessage, usersApi, settle } from '../api';
import type { AuditLogItem, UserAccount } from '../types';
import { useAsync, ErrorBanner, EmptyState, Spinner, StatusBadge, useToast } from '../ui';
import { useRefreshOnTick, useShell } from '../Shell';
import { fmtTime } from '../format';
import { auditResultLabel, auditResultTone, prettyJson, resourceTypeLabel, userStatusLabel } from '../auth';
import { IconRefresh, IconSearch } from '../Icons';
import { SystemTabs } from './SystemTabs';

interface AuditFilters {
  fromLocal: string;
  toLocal: string;
  userId: string;
  action: string;
  result: string;
  resourceType: string;
  resourceId: string;
}

const EMPTY_FILTERS: AuditFilters = { fromLocal: '', toLocal: '', userId: '', action: '', result: '', resourceType: '', resourceId: '' };

const RESULT_OPTIONS = [
  { value: '', label: '全部结果' },
  { value: 'SUCCESS', label: '成功（SUCCESS）' },
  { value: 'FAILURE', label: '失败（FAILURE）' },
  { value: 'DENIED', label: '拒绝（DENIED）' },
];

const RESOURCE_TYPES = ['HOST', 'DB', 'USER', 'ROLE', 'RESOURCE_GROUP', 'COMMAND', 'AGENT_COMMAND', 'ALERT_RULE', 'ALERT_EVENT', 'SYSTEM_CONFIG', 'AUTH'];

function toIso(local: string): string | undefined {
  if (!local) return undefined;
  const d = new Date(local);
  if (Number.isNaN(d.getTime())) return undefined;
  return d.toISOString();
}

function auditTime(it: AuditLogItem): string {
  return fmtTime(it.eventTime || it.timestamp || it.createdAt || null);
}

function auditDetail(it: AuditLogItem): unknown {
  if (it.detail !== undefined && it.detail !== null) return it.detail;
  if (it.detailJson !== undefined && it.detailJson !== null && it.detailJson !== '') {
    try { return JSON.parse(it.detailJson); } catch { return it.detailJson; }
  }
  return null;
}

export default function SystemAuditPage() {
  const toast = useToast();
  const { markUpdated } = useShell();
  const [form, setForm] = useState<AuditFilters>(EMPTY_FILTERS);
  const [applied, setApplied] = useState<AuditFilters & { page: number; size: number }>({ ...EMPTY_FILTERS, page: 1, size: 20 });
  const [expanded, setExpanded] = useState<Set<number>>(new Set());
  const [users, setUsers] = useState<UserAccount[]>([]);
  const [usersError, setUsersError] = useState<string | null>(null);

  const queryKey = JSON.stringify(applied);
  const { data, loading, error, reload } = useAsync<{ items: AuditLogItem[]; total: number; page: number; size: number }>(async () => {
    const userId = applied.userId.trim();
    if (userId && !/^\d+$/.test(userId)) throw new Error('操作人 userId 必须为数字');
    // 资源 ID 可为数字，也可为命令/探针的 UUID 等字符串（COMMAND/PROBE 审计按 commandId/probeId 记录）
    if (applied.resourceId.trim() && !/^[A-Za-z0-9_.:-]{1,128}$/.test(applied.resourceId.trim())) throw new Error('资源 ID 只能包含字母、数字、_ . : -（最长 128）');
    const from = toIso(applied.fromLocal);
    const to = toIso(applied.toLocal);
    if (applied.fromLocal && !from) throw new Error('起始时间格式无效');
    if (applied.toLocal && !to) throw new Error('结束时间格式无效');
    if (from && to && from > to) throw new Error('起始时间不能晚于结束时间');
    const r = await auditApi.list({
      from, to,
      userId: userId || undefined,
      action: applied.action.trim() || undefined,
      result: applied.result || undefined,
      resourceType: applied.resourceType || undefined,
      resourceId: applied.resourceId.trim() || undefined,
      page: applied.page,
      size: applied.size,
    });
    markUpdated();
    return r;
  }, [queryKey]);
  useRefreshOnTick(reload);

  React.useEffect(() => {
    let alive = true;
    void (async () => {
      const r = await settle(usersApi.list());
      if (!alive) return;
      if (r.error) { setUsersError(r.error); return; }
      setUsers(r.data || []);
      setUsersError(null);
    })();
    return () => { alive = false; };
  }, []);

  const items = data?.items || [];
  const total = data?.total || 0;
  const currentPage = data?.page || applied.page;
  const size = data?.size || applied.size;
  const totalPages = Math.max(1, Math.ceil(total / Math.max(1, size)));

  function set<K extends keyof AuditFilters>(key: K, value: AuditFilters[K]) {
    setForm((f) => ({ ...f, [key]: value }));
  }
  function apply(e?: React.FormEvent) {
    e?.preventDefault();
    setApplied({ ...form, page: 1, size: applied.size });
  }
  function reset() {
    setForm(EMPTY_FILTERS);
    setApplied({ ...EMPTY_FILTERS, page: 1, size: applied.size });
  }
  function goto(page: number) {
    setApplied((a) => ({ ...a, page: Math.max(1, Math.min(totalPages, page)) }));
  }
  function toggle(id: number) {
    setExpanded((cur) => {
      const next = new Set(cur);
      if (next.has(id)) next.delete(id); else next.add(id);
      return next;
    });
  }

  const activeFilterCount = useMemo(() => {
    const a = applied;
    return [a.fromLocal, a.toLocal, a.userId, a.action, a.result, a.resourceType, a.resourceId].filter((v) => String(v || '').trim()).length;
  }, [applied]);

  return (
    <>
      <SystemTabs />
      <div className="content-inner" data-testid="system-audit-page">
        <form className="card audit-filter-card" onSubmit={apply} data-testid="audit-filters">
          <div className="audit-filter-grid">
            <label className="audit-field">
              <span>起始时间</span>
              <input className="input" type="datetime-local" value={form.fromLocal} onChange={(e) => set('fromLocal', e.target.value)} data-testid="audit-from" />
            </label>
            <label className="audit-field">
              <span>结束时间</span>
              <input className="input" type="datetime-local" value={form.toLocal} onChange={(e) => set('toLocal', e.target.value)} data-testid="audit-to" />
            </label>
            <label className="audit-field">
              <span>操作人</span>
              {users.length > 0 ? (
                <select className="input" value={form.userId} onChange={(e) => set('userId', e.target.value)} data-testid="audit-user">
                  <option value="">全部操作人</option>
                  {users.map((u) => (
                    <option key={u.id} value={u.id}>
                      {u.displayName ? `${u.displayName}（${u.username}）` : u.username} #{u.id}{u.status !== 'ACTIVE' ? ` · ${userStatusLabel(u.status)}` : ''}
                    </option>
                  ))}
                </select>
              ) : (
                <input className="input" inputMode="numeric" placeholder={usersError ? '操作人 userId（用户列表不可用）' : '操作人 userId'} value={form.userId}
                  onChange={(e) => set('userId', e.target.value)} data-testid="audit-user" />
              )}
            </label>
            <label className="audit-field">
              <span>动作</span>
              <input className="input" placeholder="如 LOGIN / USER_CREATE" value={form.action} onChange={(e) => set('action', e.target.value)} data-testid="audit-action" />
            </label>
            <label className="audit-field">
              <span>结果</span>
              <select className="input" value={form.result} onChange={(e) => set('result', e.target.value)} data-testid="audit-result">
                {RESULT_OPTIONS.map((o) => <option key={o.value} value={o.value}>{o.label}</option>)}
              </select>
            </label>
            <label className="audit-field">
              <span>资源类型</span>
              <select className="input" value={form.resourceType} onChange={(e) => set('resourceType', e.target.value)} data-testid="audit-resource-type">
                <option value="">全部资源类型</option>
                {RESOURCE_TYPES.map((t) => <option key={t} value={t}>{resourceTypeLabel(t)}（{t}）</option>)}
              </select>
            </label>
            <label className="audit-field">
              <span>资源 ID</span>
            <input className="input" placeholder="对象 ID 或命令 UUID" value={form.resourceId} onChange={(e) => set('resourceId', e.target.value)} data-testid="audit-resource-id" />
            </label>
            <div className="audit-actions">
              <button type="submit" className="btn btn-primary" data-testid="audit-query-btn"><IconSearch size={13} /> 查询</button>
              <button type="button" className="btn" onClick={reset} data-testid="audit-reset-btn">重置</button>
              <button type="button" className="btn btn-ghost-blue" onClick={() => void reload(false)}><IconRefresh size={14} /> 刷新</button>
            </div>
          </div>
          <div className="form-hint" style={{ marginTop: 8 }}>
            审计只追加、无删除接口；查询支持时间范围、操作人、动作、结果、资源类型/ID 与分页。时间按浏览器本地时区选择，提交为 ISO-8601（UTC）传给服务端。
            详情中的敏感字段（password/token/secret/key/authorization 等）由服务端写入前脱敏；本页只展示接口返回内容，不请求明文。
          </div>
        </form>

        <div className="toolbar">
          <div className="toolbar-title">审计日志（{total}）</div>
          {activeFilterCount > 0 && <div className="tb-badge tb-blue">已应用筛选 <b>{activeFilterCount}</b></div>}
          <div className="toolbar-spacer" />
          <label className="inline-filter">
            <span>每页</span>
            <select className="input input-sm" value={applied.size} onChange={(e) => setApplied((a) => ({ ...a, size: Number(e.target.value), page: 1 }))} data-testid="audit-size">
              {[20, 50, 100].map((n) => <option key={n} value={n}>{n} 条</option>)}
            </select>
          </label>
        </div>

        {error && <ErrorBanner message={error} onRetry={() => void reload(false)} />}
        {loading && !data && <div className="card loading-card"><Spinner /> 加载中…</div>}
        {data && (
          <div className="card table-card">
            <div className="table-scroll">
              <table className="table audit-table" data-testid="audit-table">
                <thead>
                  <tr>
                    <th style={{ minWidth: 150 }}>时间</th>
                    <th style={{ minWidth: 130 }}>操作人</th>
                    <th style={{ minWidth: 190 }}>动作</th>
                    <th style={{ minWidth: 78 }}>结果</th>
                    <th style={{ minWidth: 150 }}>资源</th>
                    <th style={{ minWidth: 110 }}>客户端 IP</th>
                    <th style={{ minWidth: 160 }}>请求 ID</th>
                    <th style={{ minWidth: 100 }}>详情</th>
                  </tr>
                </thead>
                <tbody>
                  {items.length === 0 && (
                    <tr><td colSpan={8}><EmptyState>{activeFilterCount > 0 ? '没有符合条件的审计日志' : '暂无审计日志'}</EmptyState></td></tr>
                  )}
                  {items.map((it) => {
                    const open = expanded.has(it.id);
                    const detail = auditDetail(it);
                    const hasDetail = detail !== null && detail !== undefined && detail !== '';
                    return (
                      <React.Fragment key={it.id}>
                        <tr data-audit-id={it.id} data-audit-result={it.result || ''} data-audit-action={it.action || ''}>
                          <td>{auditTime(it)}</td>
                          <td>
                            {it.actorName || (it.actorUserId != null ? `#${it.actorUserId}` : '—')}
                            {it.actorUserId != null && it.actorName && <span className="muted small"> #{it.actorUserId}</span>}
                          </td>
                          <td className="mono small">{it.action || '—'}</td>
                          <td><StatusBadge tone={auditResultTone(it.result)} text={auditResultLabel(it.result)} /></td>
                          <td>
                            {it.resourceType ? resourceTypeLabel(it.resourceType) : '—'}
                            {it.resourceId !== null && it.resourceId !== undefined && <span className="muted small"> #{it.resourceId}</span>}
                            {it.resourceType && <div className="mono small muted">{it.resourceType}</div>}
                          </td>
                          <td className="mono small">{it.clientIp || '—'}</td>
                          <td className="mono small audit-reqid" title={it.requestId || ''}>{it.requestId || '—'}</td>
                          <td>
                            <button type="button" className="link-btn" onClick={() => toggle(it.id)} aria-expanded={open} data-testid={`audit-detail-toggle-${it.id}`} disabled={!hasDetail}>
                              {hasDetail ? (open ? '收起详情' : '展开详情') : '无详情'}
                            </button>
                          </td>
                        </tr>
                        {open && (
                          <tr className="audit-detail-row" data-testid="audit-detail-row">
                            <td colSpan={8}>
                              <div className="audit-detail-meta">
                                <span>审计 ID #{it.id}</span>
                                <span>时间：{auditTime(it)}</span>
                                <span>操作人：{it.actorName || '—'}{it.actorUserId != null ? ` (#${it.actorUserId})` : ''}</span>
                                <span>结果：{it.result || '—'}</span>
                                <span>资源：{it.resourceType || '—'} #{it.resourceId ?? '—'}</span>
                                <span>客户端 IP：{it.clientIp || '—'}</span>
                                <span>请求 ID：{it.requestId || '—'}</span>
                              </div>
                              <pre className="json-block audit-detail-json" data-testid="audit-detail-json">{hasDetail ? prettyJson(detail) : '（无详情）'}</pre>
                            </td>
                          </tr>
                        )}
                      </React.Fragment>
                    );
                  })}
                </tbody>
              </table>
            </div>
            <div className="pager" data-testid="audit-pager">
              <span className="muted">共 {total} 条 · 第 {currentPage} / {totalPages} 页 · 每页 {size} 条</span>
              <div className="toolbar-spacer" />
              <button type="button" className="btn btn-sm" disabled={currentPage <= 1 || loading} onClick={() => goto(currentPage - 1)} data-testid="audit-prev">上一页</button>
              <button type="button" className="btn btn-sm" disabled={currentPage >= totalPages || loading} onClick={() => goto(currentPage + 1)} data-testid="audit-next">下一页</button>
            </div>
            <div className="table-foot-note">
              审计日志来自 <code>GET /api/audit-logs</code>；详情为服务端返回的 DETAIL_JSON（敏感值已脱敏、限长）。若操作人下拉不可用（无 user.manage 权限），可直接输入 userId 查询。
              {usersError && <span> 用户列表加载失败：{usersError}</span>}
            </div>
          </div>
        )}
      </div>
    </>
  );
}
