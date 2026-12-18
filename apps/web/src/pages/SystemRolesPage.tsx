import React, { useMemo, useState } from 'react';
import { api, errorMessage, groupsApi, permissionsApi, rolesApi, settle } from '../api';
import type { DbInstance, Host, PermissionInfo, ResourceGrant, ResourceGroup, Role } from '../types';
import { useAsync, ErrorBanner, EmptyState, Modal, Spinner, useToast, ConfirmDialog } from '../ui';
import { useRefreshOnTick, useShell } from '../Shell';
import { groupMembers } from '../hostGroups';
import { PERMISSION_FALLBACK, resourceTypeLabel } from '../auth';
import { IconEdit, IconPlus, IconRefresh, IconSearch, IconTrash } from '../Icons';
import { SystemTabs } from './SystemTabs';

interface RolesData {
  roles: Role[];
  permissions: PermissionInfo[];
  permissionsFallback: boolean;
  groups: ResourceGroup[];
  hosts: Host[];
  dbs: DbInstance[];
  warnings: string[];
}

export default function SystemRolesPage() {
  const toast = useToast();
  const { markUpdated } = useShell();
  const [q, setQ] = useState('');
  const [editing, setEditing] = useState<Role | null | undefined>(undefined);
  const [deleting, setDeleting] = useState<Role | null>(null);
  const [delBusy, setDelBusy] = useState(false);

  const { data, loading, error, reload } = useAsync<RolesData>(async () => {
    const [r, p, g, h, d] = await Promise.all([
      rolesApi.list(),
      settle(permissionsApi.list()),
      settle(groupsApi.list()),
      settle(api<{ items: Host[] }>('/api/hosts').then((x) => x.items || [])),
      settle(api<{ items: DbInstance[] }>('/api/db-instances').then((x) => x.items || [])),
    ]);
    markUpdated();
    const warnings: string[] = [];
    if (p.error) warnings.push(`权限目录加载失败（${p.error}），已使用本地兜底权限点`);
    if (g.error) warnings.push(`资源组加载失败（${g.error}）`);
    if (h.error) warnings.push(`主机列表加载失败（${h.error}）`);
    if (d.error) warnings.push(`数据库列表加载失败（${d.error}）`);
    return {
      roles: r,
      permissions: p.data && p.data.length ? p.data : PERMISSION_FALLBACK,
      permissionsFallback: !p.data || p.data.length === 0,
      groups: g.data || [],
      hosts: h.data || [],
      dbs: d.data || [],
      warnings,
    };
  });
  useRefreshOnTick(reload);

  const roles = data?.roles || [];
  const filtered = useMemo(() => roles.filter((r) => {
    if (!q.trim()) return true;
    const n = q.trim().toLowerCase();
    return (r.code || '').toLowerCase().includes(n) || (r.name || '').toLowerCase().includes(n) || (r.description || '').toLowerCase().includes(n);
  }), [roles, q]);

  async function doDelete() {
    if (!deleting) return;
    setDelBusy(true);
    try {
      await rolesApi.remove(deleting.id);
      toast(`已删除角色“${deleting.name}”`, 'ok');
      setDeleting(null);
      await reload(true);
    } catch (e) {
      toast(errorMessage(e), 'error');
    } finally {
      setDelBusy(false);
    }
  }

  return (
    <>
      <SystemTabs />
      <div className="content-inner" data-testid="system-roles-page">
        <div className="toolbar">
          <div className="toolbar-title">角色列表（{roles.length}）</div>
          <div className="toolbar-spacer" />
          <div className="search-box">
            <IconSearch size={14} />
            <input placeholder="角色编码 / 名称" value={q} onChange={(e) => setQ(e.target.value)} aria-label="搜索角色" />
          </div>
          <button type="button" className="btn btn-ghost-blue" onClick={() => void reload(false)}><IconRefresh size={14} /> 刷新</button>
          <button type="button" className="btn btn-primary" onClick={() => setEditing(null)} data-testid="role-add-btn"><IconPlus size={14} /> 新建角色</button>
        </div>
        <div className="form-hint" style={{ marginBottom: 10 }}>
          权限点决定“能做什么”（功能权限）；资源授权决定“能看/操作哪些对象”（HOST / DB / RESOURCE_GROUP）。
          非 ADMIN 用户的可见范围 = 其所有角色的资源授权并集：HOST 授权包含其下全部 DB 实例；DB 授权仅该实例；资源组授权按组当前成员动态生效。
          内置角色 ADMIN/OPERATOR/VIEWER 不可删除、不可改编码；被用户引用的角色不可删除。
        </div>
        {error && <ErrorBanner message={error} onRetry={() => void reload(false)} />}
        {data && data.warnings.length > 0 && (
          <div className="form-warn" data-testid="roles-load-warnings">{data.warnings.join('；')}。授权勾选可能不完整，已有授权仍会显示。</div>
        )}
        {loading && !data && <div className="card loading-card"><Spinner /> 加载中…</div>}
        {data && (
          <div className="card table-card">
            <div className="table-scroll">
              <table className="table" data-testid="roles-table">
                <thead>
                  <tr>
                    <th style={{ minWidth: 160 }}>角色</th>
                    <th style={{ minWidth: 110 }}>编码</th>
                    <th style={{ minWidth: 240 }}>权限点</th>
                    <th style={{ minWidth: 220 }}>资源授权</th>
                    <th style={{ minWidth: 200 }}>描述</th>
                    <th style={{ minWidth: 210 }}>操作</th>
                  </tr>
                </thead>
                <tbody>
                  {filtered.length === 0 && (
                    <tr><td colSpan={6}><EmptyState>{roles.length === 0 ? '暂无角色' : '没有匹配的角色'}</EmptyState></td></tr>
                  )}
                  {filtered.map((r) => {
                    const perms = r.permissions || [];
                    const grants = r.grants || [];
                    return (
                      <tr key={r.id} data-role-id={r.id} data-role-code={r.code}>
                        <td>
                          <strong>{r.name}</strong>
                          {r.builtin && <span className="type-tag type-db" style={{ marginLeft: 6 }}>内置</span>}
                        </td>
                        <td className="mono small">{r.code}</td>
                        <td>
                          {r.code === 'ADMIN'
                            ? <span className="muted small">隐式拥有全部权限</span>
                            : perms.length === 0
                              ? <span className="muted">—</span>
                              : <span className="grant-tags">{perms.slice(0, 6).map((p) => <span key={p} className="grant-tag mono">{p}</span>)}{perms.length > 6 && <span className="muted small"> 等 {perms.length} 项</span>}</span>}
                        </td>
                        <td>
                          {r.code === 'ADMIN'
                            ? <span className="muted small">隐式拥有全部资源</span>
                            : grants.length === 0
                              ? <span className="muted">—</span>
                              : <span className="grant-tags">{grants.slice(0, 6).map((g) => <span key={`${g.resourceType}:${g.resourceId}`} className="grant-tag">{resourceTypeLabel(g.resourceType)} #{g.resourceId}</span>)}{grants.length > 6 && <span className="muted small"> 等 {grants.length} 项</span>}</span>}
                        </td>
                        <td className="small">{r.description || '—'}</td>
                        <td className="ops-cell">
                          <button type="button" className="link-btn" onClick={() => setEditing(r)} data-testid={`role-edit-${r.id}`}><IconEdit size={13} /> 编辑</button>
                          {!r.builtin && (
                            <button type="button" className="link-btn link-danger" onClick={() => setDeleting(r)} data-testid={`role-delete-${r.id}`}><IconTrash size={13} /> 删除</button>
                          )}
                        </td>
                      </tr>
                    );
                  })}
                </tbody>
              </table>
            </div>
            <div className="table-foot-note">
              角色增删改、权限分配、资源授权、用户角色分配全部由服务端 <code>PermissionService</code> 校验并写审计。
              前端权限点勾选只影响提交内容，不能绕过服务端校验。
            </div>
          </div>
        )}
      </div>
      {editing !== undefined && data && (
        <RoleDialog
          role={editing}
          data={data}
          onClose={() => setEditing(undefined)}
          onSaved={async () => { setEditing(undefined); await reload(true); }}
        />
      )}
      {deleting && (
        <ConfirmDialog title="删除角色" message={<>确定删除角色 <strong>{deleting.name}</strong>（{deleting.code}）吗？<br />被用户引用或内置角色不可删除，服务端会拒绝并返回原因。</>}
          confirmText="删除" danger busy={delBusy} onConfirm={() => void doDelete()} onCancel={() => setDeleting(null)} />
      )}
    </>
  );
}

function RoleDialog({ role, data, onClose, onSaved }: { role: Role | null; data: RolesData; onClose: () => void; onSaved: () => Promise<void> }) {
  const toast = useToast();
  const editing = role !== null;
  const isAdmin = role?.code === 'ADMIN';
  const [code, setCode] = useState(role?.code || '');
  const [name, setName] = useState(role?.name || '');
  const [description, setDescription] = useState(role?.description || '');
  const [permissions, setPermissions] = useState<string[]>(() => role?.permissions || []);
  const [grants, setGrants] = useState<ResourceGrant[]>(() => role?.grants || []);
  const [busy, setBusy] = useState(false);
  const [err, setErr] = useState<string | null>(null);

  const permGroups = useMemo(() => {
    const map = new Map<string, PermissionInfo[]>();
    for (const p of data.permissions) {
      const g = p.group || '其他';
      const arr = map.get(g) || [];
      arr.push(p);
      map.set(g, arr);
    }
    return Array.from(map.entries());
  }, [data.permissions]);

  const permLabel = (code: string) => data.permissions.find((p) => p.code === code)?.label || code;

  function togglePerm(code2: string) {
    setPermissions((cur) => (cur.includes(code2) ? cur.filter((x) => x !== code2) : [...cur, code2]));
  }
  function hasGrant(type: string, id: number) {
    return grants.some((g) => g.resourceType === type && Number(g.resourceId) === id);
  }
  function toggleGrant(type: string, id: number) {
    setGrants((cur) => (hasGrant(type, id) ? cur.filter((g) => !(g.resourceType === type && Number(g.resourceId) === id)) : [...cur, { resourceType: type, resourceId: id }]));
  }

  // 已有授权（可能包含当前列表不可见的对象）：单独列出来允许移除，避免编辑时静默丢失
  const extraGrants = grants.filter((g) => {
    if (g.resourceType === 'HOST') return !data.hosts.some((h) => h.id === Number(g.resourceId));
    if (g.resourceType === 'DB') return !data.dbs.some((d) => d.id === Number(g.resourceId));
    if (g.resourceType === 'RESOURCE_GROUP') return !data.groups.some((x) => x.id === Number(g.resourceId));
    return true;
  });

  const hostName = (id: number) => data.hosts.find((h) => h.id === id)?.name || `#${id}`;
  const dbName = (id: number) => data.dbs.find((d) => d.id === id)?.name || `#${id}`;
  const groupName = (id: number) => data.groups.find((g) => g.id === id)?.name || `#${id}`;

  async function save() {
    setErr(null);
    if (!isAdmin && !editing && !/^[A-Z][A-Z0-9_]{1,31}$/.test(code.trim())) {
      setErr('角色编码须为 2–32 位大写字母/数字/下划线，且以字母开头（例如 DUTY_OPERATOR）'); return;
    }
    if (!name.trim()) { setErr('角色名称必填'); return; }
    setBusy(true);
    try {
      const body = {
        ...(isAdmin ? {} : { code: code.trim() }),
        name: name.trim(),
        description: description.trim(),
        permissions: isAdmin ? [] : permissions,
        grants: isAdmin ? [] : grants,
      };
      if (editing) {
        await rolesApi.update(role!.id, body);
        toast('角色已更新', 'ok');
      } else {
        await rolesApi.create({ ...body, code: code.trim() });
        toast('角色已创建', 'ok');
      }
      await onSaved();
    } catch (e) {
      setErr(errorMessage(e));
    } finally {
      setBusy(false);
    }
  }

  return (
    <Modal title={editing ? `编辑角色 - ${role!.name}` : '新建角色'} onClose={busy ? () => undefined : onClose} width={860} testId="role-dialog"
      footer={<>
        <button type="button" className="btn" onClick={onClose} disabled={busy}>取消</button>
        <button type="button" className="btn btn-primary" onClick={() => void save()} disabled={busy} data-testid="role-save">{busy ? '保存中…' : '保存'}</button>
      </>}>
      <div className="form-grid">
        <label className="form-label">角色编码<span className="req">*</span></label>
        <input className="input mono" name="code" value={code} onChange={(e) => setCode(e.target.value.toUpperCase())}
          disabled={busy || editing || isAdmin} placeholder="如 DUTY_OPERATOR（创建后不可修改）" data-testid="role-code" />
        <label className="form-label">角色名称<span className="req">*</span></label>
        <input className="input" name="name" value={name} onChange={(e) => setName(e.target.value)} placeholder="如 值班操作员" data-testid="role-name" />
        <label className="form-label">描述</label>
        <textarea className="input textarea" name="description" rows={2} value={description} onChange={(e) => setDescription(e.target.value)} placeholder="可选说明" data-testid="role-description" />
      </div>

      {isAdmin ? (
        <div className="form-warn" data-testid="role-admin-note">
          ADMIN 为内置超级管理员：隐式拥有全部权限和全部资源（不受资源范围限制），不可删除、不可改编码，也不能被禁用或降级为普通角色。
          其权限/资源授权无需配置。
        </div>
      ) : (
        <>
          <div className="card-subtitle">权限点（能做什么）</div>
          <div className="perm-grid" data-testid="role-permissions">
            {permGroups.map(([group, items]) => (
              <div key={group} className="perm-group">
                <div className="perm-group-title">{group}</div>
                {items.map((p) => (
                  <label key={p.code} className="check-label perm-row" title={p.code}>
                    <input type="checkbox" checked={permissions.includes(p.code)} onChange={() => togglePerm(p.code)} disabled={busy} data-testid={`role-perm-${p.code.replace(/\./g, '-')}`} />
                    <span>{p.label || permLabel(p.code)} <span className="mono small muted">{p.code}</span></span>
                  </label>
                ))}
              </div>
            ))}
          </div>
          {data.permissionsFallback && <div className="form-warn">权限目录接口不可用，当前显示本地契约兜底权限点；若服务端有新增权限点，保存时不会自动包含。</div>}

          <div className="card-subtitle">资源授权（能看/操作哪些对象）</div>
          <div className="form-hint" style={{ marginTop: 0, marginBottom: 8 }}>
            不勾选任何资源时：有查看权限的用户看不到任何主机/数据库/告警（ADMIN 除外）。HOST 授权包含该主机下全部 DB 实例；DB 授权只授权该实例（不因此可看主机）；资源组授权按组当前成员动态生效。
          </div>
          <div className="grant-grid" data-testid="role-grants">
            <div className="grant-col">
              <div className="grant-col-title">资源组（RESOURCE_GROUP）</div>
              {data.groups.length === 0 && <div className="muted small">暂无可选资源组（或加载失败）</div>}
              {data.groups.map((g) => (
                <label key={g.id} className="check-label grant-row">
                  <input type="checkbox" checked={hasGrant('RESOURCE_GROUP', g.id)} onChange={() => toggleGrant('RESOURCE_GROUP', g.id)} disabled={busy} data-testid={`role-grant-GROUP-${g.id}`} />
                  <span>{g.name} <span className="muted small">#{g.id} · {groupMembers(g).length} 个成员</span></span>
                </label>
              ))}
            </div>
            <div className="grant-col">
              <div className="grant-col-title">主机（HOST）</div>
              {data.hosts.length === 0 && <div className="muted small">暂无可选主机（或加载失败）</div>}
              {data.hosts.map((h) => (
                <label key={h.id} className="check-label grant-row">
                  <input type="checkbox" checked={hasGrant('HOST', h.id)} onChange={() => toggleGrant('HOST', h.id)} disabled={busy} data-testid={`role-grant-HOST-${h.id}`} />
                  <span>{h.name} <span className="muted small">#{h.id}{h.innerIp ? ` · ${h.innerIp}` : ''}</span></span>
                </label>
              ))}
            </div>
            <div className="grant-col">
              <div className="grant-col-title">数据库（DB）</div>
              {data.dbs.length === 0 && <div className="muted small">暂无可选数据库（或加载失败）</div>}
              {data.dbs.map((d) => (
                <label key={d.id} className="check-label grant-row">
                  <input type="checkbox" checked={hasGrant('DB', d.id)} onChange={() => toggleGrant('DB', d.id)} disabled={busy} data-testid={`role-grant-DB-${d.id}`} />
                  <span>{d.name} <span className="muted small">#{d.id}</span></span>
                </label>
              ))}
            </div>
          </div>
          {extraGrants.length > 0 && (
            <div className="form-warn" data-testid="role-extra-grants">
              以下已有授权不在当前可选列表中（对象不可见/已删除/列表加载失败），保留原样；可点击移除：
              <div className="grant-tags" style={{ marginTop: 6 }}>
                {extraGrants.map((g) => (
                  <span key={`${g.resourceType}:${g.resourceId}`} className="grant-tag">
                    {resourceTypeLabel(g.resourceType)} #{g.resourceId}
                    {g.resourceType === 'HOST' ? ` ${hostName(Number(g.resourceId))}` : g.resourceType === 'DB' ? ` ${dbName(Number(g.resourceId))}` : g.resourceType === 'RESOURCE_GROUP' ? ` ${groupName(Number(g.resourceId))}` : ''}
                    <button type="button" className="link-btn link-danger" style={{ marginLeft: 6 }} onClick={() => toggleGrant(g.resourceType, Number(g.resourceId))} disabled={busy}>移除</button>
                  </span>
                ))}
              </div>
            </div>
          )}
        </>
      )}
      <div className="form-hint">{editing ? `角色：${role!.name}（${role!.code}）` : '新角色创建后可在“用户管理”中分配给用户。保存后立即生效。'}</div>
      {err && <div className="form-error" role="alert" data-testid="role-form-error">{err}</div>}
    </Modal>
  );
}
