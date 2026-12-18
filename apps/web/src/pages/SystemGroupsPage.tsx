import React, { useMemo, useState } from 'react';
import { api, errorMessage, groupsApi, settle } from '../api';
import type { DbInstance, Host, ResourceGrant, ResourceGroup } from '../types';
import { useAsync, ErrorBanner, EmptyState, Modal, Spinner, useToast } from '../ui';
import { useRefreshOnTick, useShell } from '../Shell';
import { fmtTime } from '../format';
import { groupMembers } from '../hostGroups';
import { resourceTypeLabel } from '../auth';
import { IconPlus, IconRefresh, IconSearch, IconTrash } from '../Icons';
import { SystemTabs } from './SystemTabs';

interface GroupsData {
  groups: ResourceGroup[];
  hosts: Host[];
  dbs: DbInstance[];
  warnings: string[];
}

/** 资源组管理：把 HOST/DB 成员分组，用作主机分组展示/筛选与角色资源授权（RESOURCE_GROUP）的对象。 */
export default function SystemGroupsPage() {
  const toast = useToast();
  const { markUpdated } = useShell();
  const [q, setQ] = useState('');
  const [editing, setEditing] = useState<ResourceGroup | null | undefined>(undefined);
  const [deleting, setDeleting] = useState<ResourceGroup | null>(null);
  const [delBusy, setDelBusy] = useState(false);
  const [delErr, setDelErr] = useState<string | null>(null);

  const { data, loading, error, reload } = useAsync<GroupsData>(async () => {
    const [g, h, d] = await Promise.all([
      groupsApi.list(),
      settle(api<{ items: Host[] }>('/api/hosts').then((x) => x.items || [])),
      settle(api<{ items: DbInstance[] }>('/api/db-instances').then((x) => x.items || [])),
    ]);
    markUpdated();
    const warnings: string[] = [];
    if (h.error) warnings.push(`主机列表加载失败（${h.error}）`);
    if (d.error) warnings.push(`数据库列表加载失败（${d.error}）`);
    return { groups: g, hosts: h.data || [], dbs: d.data || [], warnings };
  });
  useRefreshOnTick(reload);

  const groups = data?.groups || [];
  const hosts = data?.hosts || [];
  const dbs = data?.dbs || [];
  const filtered = useMemo(() => groups.filter((g) => {
    if (!q.trim()) return true;
    const n = q.trim().toLowerCase();
    return (g.name || '').toLowerCase().includes(n) || (g.description || '').toLowerCase().includes(n);
  }), [groups, q]);

  const hostName = (id: number) => hosts.find((h) => h.id === id)?.name || `#${id}`;
  const dbName = (id: number) => dbs.find((d) => d.id === id)?.name || `#${id}`;

  async function doDelete() {
    if (!deleting) return;
    setDelBusy(true);
    setDelErr(null);
    try {
      await groupsApi.remove(deleting.id);
      toast(`已删除资源组“${deleting.name}”`, 'ok');
      setDeleting(null);
      await reload(true);
    } catch (e) {
      setDelErr(errorMessage(e));
    } finally {
      setDelBusy(false);
    }
  }

  return (
    <>
      <SystemTabs />
      <div className="content-inner" data-testid="system-groups-page">
        <div className="toolbar">
          <div className="toolbar-title">资源组（{groups.length}）</div>
          <div className="toolbar-spacer" />
          <div className="search-box">
            <IconSearch size={14} />
            <input placeholder="组名 / 描述" value={q} onChange={(e) => setQ(e.target.value)} aria-label="搜索资源组" />
          </div>
          <button type="button" className="btn btn-ghost-blue" onClick={() => void reload(false)}><IconRefresh size={14} /> 刷新</button>
          <button type="button" className="btn btn-primary" onClick={() => setEditing(null)} data-testid="group-add-btn"><IconPlus size={14} /> 新建资源组</button>
        </div>
        <div className="form-hint" style={{ marginBottom: 10 }}>
          资源组用于把 HOST / DB 归组：主机列表按组显示、筛选；角色可对资源组授权（RESOURCE_GROUP），组授权按组当前成员动态生效（组变更后立即影响授权范围）。
          主机加入哪些组也可在“监控 → 主机 → 分组”中维护；本页维护组本身及组内成员。
        </div>
        {error && <ErrorBanner message={error} onRetry={() => void reload(false)} />}
        {data && data.warnings.length > 0 && (
          <div className="form-warn" data-testid="groups-load-warnings">{data.warnings.join('；')}。成员名称可能显示为 #ID，已有成员仍会保留。</div>
        )}
        {loading && !data && <div className="card loading-card"><Spinner /> 加载中…</div>}
        {data && (
          <div className="card table-card">
            <div className="table-scroll">
              <table className="table" data-testid="groups-table">
                <thead>
                  <tr>
                    <th style={{ minWidth: 160 }}>组名</th>
                    <th style={{ minWidth: 220 }}>描述</th>
                    <th style={{ minWidth: 300 }}>成员（HOST / DB）</th>
                    <th style={{ minWidth: 70 }}>成员数</th>
                    <th style={{ minWidth: 150 }}>更新时间</th>
                    <th style={{ minWidth: 140 }}>操作</th>
                  </tr>
                </thead>
                <tbody>
                  {filtered.length === 0 && (
                    <tr><td colSpan={6}><EmptyState>{groups.length === 0 ? '暂无资源组。可新建资源组并添加主机/数据库成员，用于主机分组与角色授权。' : '没有匹配的资源组'}</EmptyState></td></tr>
                  )}
                  {filtered.map((g) => {
                    const members = groupMembers(g);
                    return (
                      <tr key={g.id} data-group-id={g.id}>
                        <td><strong>{g.name}</strong><div className="sub-small muted">#{g.id}</div></td>
                        <td className="small">{g.description || '—'}</td>
                        <td>
                          {members.length === 0 ? <span className="muted">—</span> : (
                            <span className="grant-tags">
                              {members.slice(0, 8).map((m) => (
                                <span key={`${m.resourceType}:${m.resourceId}`} className="grant-tag" title={`${m.resourceType} #${m.resourceId}`}>
                                  {resourceTypeLabel(m.resourceType)} {m.resourceType === 'HOST' ? hostName(Number(m.resourceId)) : m.resourceType === 'DB' ? dbName(Number(m.resourceId)) : `#${m.resourceId}`}
                                </span>
                              ))}
                              {members.length > 8 && <span className="muted small">等 {members.length} 个</span>}
                            </span>
                          )}
                        </td>
                        <td>{members.length}</td>
                        <td>{fmtTime(g.updatedAt || g.createdAt)}</td>
                        <td className="ops-cell">
                          <button type="button" className="link-btn" onClick={() => setEditing(g)} data-testid={`group-edit-${g.id}`}>编辑 / 成员</button>
                          <button type="button" className="link-btn link-danger" onClick={() => { setDelErr(null); setDeleting(g); }} data-testid={`group-delete-${g.id}`}><IconTrash size={13} /> 删除</button>
                        </td>
                      </tr>
                    );
                  })}
                </tbody>
              </table>
            </div>
            <div className="table-foot-note">
              删除资源组会同时移除其成员关系；已被角色授权引用或主机/DB 仍在组内的删除由服务端校验并返回原因。组内成员变动会立即影响按组授权的可见范围。
            </div>
          </div>
        )}
      </div>
      {editing !== undefined && data && (
        <GroupDialog
          group={editing}
          hosts={hosts}
          dbs={dbs}
          onClose={() => setEditing(undefined)}
          onSaved={async () => { setEditing(undefined); await reload(true); }}
        />
      )}
      {deleting && (
        <Modal title="删除资源组" onClose={delBusy ? () => undefined : () => setDeleting(null)} width={460} testId="group-delete-dialog"
          footer={<>
            <button type="button" className="btn" onClick={() => setDeleting(null)} disabled={delBusy}>取消</button>
            <button type="button" className="btn btn-danger" onClick={() => void doDelete()} disabled={delBusy} data-testid="group-delete-confirm">{delBusy ? '删除中…' : '确认删除'}</button>
          </>}>
          <div className="confirm-msg">
            确定删除资源组 <strong>{deleting.name}</strong> 吗？其成员关系一并移除；
            授权给该组的角色将失去这些对象的访问范围（HOST/DB 直接授权不受影响）。
          </div>
          {delErr && <div className="form-error" role="alert" data-testid="group-delete-error">{delErr}</div>}
        </Modal>
      )}
    </>
  );
}

function GroupDialog({ group, hosts, dbs, onClose, onSaved }: { group: ResourceGroup | null; hosts: Host[]; dbs: DbInstance[]; onClose: () => void; onSaved: () => Promise<void> }) {
  const toast = useToast();
  const editing = group !== null;
  const initialMembers = useMemo(() => group ? groupMembers(group) : [], [group]);
  const [name, setName] = useState(group?.name || '');
  const [description, setDescription] = useState(group?.description || '');
  const [members, setMembers] = useState<ResourceGrant[]>(initialMembers);
  const [busy, setBusy] = useState(false);
  const [err, setErr] = useState<string | null>(null);

  const has = (type: string, id: number) => members.some((m) => m.resourceType === type && Number(m.resourceId) === id);
  function toggle(type: string, id: number) {
    setMembers((cur) => (has(type, id) ? cur.filter((m) => !(m.resourceType === type && Number(m.resourceId) === id)) : [...cur, { resourceType: type, resourceId: id }]));
  }

  // 已有但不在可见列表中的成员（对象不可见/已删除/列表加载失败）：保留并允许手动移除
  const extra = members.filter((m) => {
    if (m.resourceType === 'HOST') return !hosts.some((h) => h.id === Number(m.resourceId));
    if (m.resourceType === 'DB') return !dbs.some((d) => d.id === Number(m.resourceId));
    return true;
  });

  async function save() {
    setErr(null);
    if (!name.trim()) { setErr('资源组名称必填'); return; }
    setBusy(true);
    try {
      const body = { name: name.trim(), description: description.trim(), members };
      if (editing) {
        await groupsApi.update(group!.id, body);
        toast('资源组已更新（成员变动即时生效）', 'ok');
      } else {
        await groupsApi.create(body);
        toast('资源组已创建', 'ok');
      }
      await onSaved();
    } catch (e) {
      setErr(errorMessage(e));
    } finally {
      setBusy(false);
    }
  }

  return (
    <Modal title={editing ? `编辑资源组 - ${group!.name}` : '新建资源组'} onClose={busy ? () => undefined : onClose} width={820} testId="group-dialog"
      footer={<>
        <button type="button" className="btn" onClick={onClose} disabled={busy}>取消</button>
        <button type="button" className="btn btn-primary" onClick={() => void save()} disabled={busy} data-testid="group-save">{busy ? '保存中…' : '保存'}</button>
      </>}>
      <div className="form-grid">
        <label className="form-label">组名<span className="req">*</span></label>
        <input className="input" name="name" value={name} onChange={(e) => setName(e.target.value)} placeholder="如 核心业务主机组" data-testid="group-name" />
        <label className="form-label">描述</label>
        <textarea className="input textarea" name="description" rows={2} value={description} onChange={(e) => setDescription(e.target.value)} placeholder="可选说明" data-testid="group-description" />
      </div>
      <div className="card-subtitle">成员（{members.length}）</div>
      <div className="grant-grid" data-testid="group-members">
        <div className="grant-col">
          <div className="grant-col-title">主机（HOST）</div>
          {hosts.length === 0 && <div className="muted small">暂无可选主机（或加载失败）</div>}
          {hosts.map((h) => (
            <label key={h.id} className="check-label grant-row">
              <input type="checkbox" checked={has('HOST', h.id)} onChange={() => toggle('HOST', h.id)} disabled={busy} data-testid={`group-member-HOST-${h.id}`} />
              <span>{h.name} <span className="muted small">#{h.id}{h.innerIp ? ` · ${h.innerIp}` : ''}</span></span>
            </label>
          ))}
        </div>
        <div className="grant-col">
          <div className="grant-col-title">数据库（DB）</div>
          {dbs.length === 0 && <div className="muted small">暂无可选数据库（或加载失败）</div>}
          {dbs.map((d) => (
            <label key={d.id} className="check-label grant-row">
              <input type="checkbox" checked={has('DB', d.id)} onChange={() => toggle('DB', d.id)} disabled={busy} data-testid={`group-member-DB-${d.id}`} />
              <span>{d.name} <span className="muted small">#{d.id} · {d.host}:{d.port}</span></span>
            </label>
          ))}
        </div>
      </div>
      {extra.length > 0 && (
        <div className="form-warn" data-testid="group-extra-members">
          以下原有成员不在当前可选列表中（对象不可见/已删除/列表加载失败），保留原样；可点击移除：
          <div className="grant-tags" style={{ marginTop: 6 }}>
            {extra.map((m) => (
              <span key={`${m.resourceType}:${m.resourceId}`} className="grant-tag">
                {resourceTypeLabel(m.resourceType)} #{m.resourceId}
                <button type="button" className="link-btn link-danger" style={{ marginLeft: 6 }} onClick={() => toggle(m.resourceType, Number(m.resourceId))} disabled={busy}>移除</button>
              </span>
            ))}
          </div>
        </div>
      )}
      <div className="form-hint">
        HOST 成员会自动覆盖其下全部数据库实例的可见范围（用于组授权）；DB 成员仅覆盖该实例本身。组保存后，角色对 <code>RESOURCE_GROUP</code> 的授权立即按新成员生效。
      </div>
      {err && <div className="form-error" role="alert" data-testid="group-form-error">{err}</div>}
    </Modal>
  );
}
