import React, { useMemo, useState } from 'react';
import { errorMessage, rolesApi, settle, usersApi } from '../api';
import type { Role, UserAccount } from '../types';
import { useAsync, ErrorBanner, EmptyState, Modal, Spinner, useToast, StatusBadge } from '../ui';
import { useRefreshOnTick, useShell } from '../Shell';
import { fmtTime } from '../format';
import { POLICY_TEXT, userRoleIds, userStatusLabel, userStatusTone, validatePassword } from '../auth';
import { IconPlus, IconRefresh, IconSearch } from '../Icons';
import { SystemTabs } from './SystemTabs';

export default function SystemUsersPage() {
  const toast = useToast();
  const { markUpdated, me } = useShell();
  const [q, setQ] = useState('');
  const [editing, setEditing] = useState<UserAccount | null | undefined>(undefined); // undefined=关闭, null=新增
  const [resetting, setResetting] = useState<UserAccount | null>(null);
  const [toggling, setToggling] = useState<UserAccount | null>(null);
  const [togglingError, setTogglingError] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);

  const { data, loading, error, reload } = useAsync<{ users: UserAccount[]; roles: Role[]; rolesError: string | null }>(async () => {
    const [u, r] = await Promise.all([
      usersApi.list(),
      settle(rolesApi.list()),
    ]);
    markUpdated();
    return { users: u, roles: r.data || [], rolesError: r.error };
  });
  useRefreshOnTick(reload);

  const users = data?.users || [];
  const roles = data?.roles || [];
  const filtered = useMemo(() => users.filter((u) => {
    if (!q.trim()) return true;
    const n = q.trim().toLowerCase();
    return (u.username || '').toLowerCase().includes(n) || (u.displayName || '').toLowerCase().includes(n);
  }), [users, q]);

  async function toggleStatus(u: UserAccount) {
    setTogglingError(null);
    setBusy(true);
    try {
      const next = u.status === 'DISABLED' ? 'ACTIVE' : 'DISABLED';
      await usersApi.update(u.id, {
        displayName: u.displayName || '',
        roleIds: userRoleIds(u, roles),
        status: next,
      });
      toast(next === 'DISABLED' ? `已禁用用户“${u.username}”（其全部会话已撤销）` : `已启用用户“${u.username}”`, 'ok');
      setToggling(null);
      await reload(true);
    } catch (e) {
      setTogglingError(errorMessage(e));
    } finally {
      setBusy(false);
    }
  }

  return (
    <>
      <SystemTabs />
      <div className="content-inner" data-testid="system-users-page">
        <div className="toolbar">
          <div className="toolbar-title">用户列表（{users.length}）</div>
          <div className="toolbar-spacer" />
          <div className="search-box">
            <IconSearch size={14} />
            <input placeholder="用户名 / 显示名" value={q} onChange={(e) => setQ(e.target.value)} aria-label="搜索用户" />
          </div>
          <button type="button" className="btn btn-ghost-blue" onClick={() => void reload(false)}><IconRefresh size={14} /> 刷新</button>
          <button type="button" className="btn btn-primary" onClick={() => setEditing(null)} data-testid="user-add-btn"><IconPlus size={14} /> 新增用户</button>
        </div>
        <div className="form-hint" style={{ marginBottom: 10 }}>
          用户由管理员在此维护；新增用户与管理员重置密码后默认标记“下次登录必须改密”（MUST_CHANGE_PASSWORD=1），且重置/禁用会撤销该用户全部会话。
          内置超级管理员 ADMIN 隐式拥有全部权限和全部资源；最后一个启用的管理员不可禁用或降级。
        </div>
        {error && <ErrorBanner message={error} onRetry={() => void reload(false)} />}
        {data?.rolesError && <div className="form-warn">角色列表加载失败（{data.rolesError}）：用户角色列仅显示后端已返回的角色信息，编辑时无法勾选角色。</div>}
        {loading && !data && <div className="card loading-card"><Spinner /> 加载中…</div>}
        {data && (
          <div className="card table-card">
            <div className="table-scroll">
              <table className="table" data-testid="users-table">
                <thead>
                  <tr>
                    <th style={{ minWidth: 150 }}>用户名</th>
                    <th style={{ minWidth: 150 }}>显示名</th>
                    <th style={{ minWidth: 180 }}>角色</th>
                    <th style={{ minWidth: 90 }}>状态</th>
                    <th style={{ minWidth: 90 }}>强制改密</th>
                    <th style={{ minWidth: 150 }}>最近登录</th>
                    <th style={{ minWidth: 150 }}>创建时间</th>
                    <th style={{ minWidth: 210 }}>操作</th>
                  </tr>
                </thead>
                <tbody>
                  {filtered.length === 0 && (
                    <tr><td colSpan={8}><EmptyState>{users.length === 0 ? '暂无用户' : '没有匹配的用户'}</EmptyState></td></tr>
                  )}
                  {filtered.map((u) => {
                    const roleLabels = (u.roles || []).map((r) => (typeof r === 'string' ? r : (r.name || r.code || ''))).filter(Boolean);
                    const rolesText = roleLabels.length ? roleLabels.join('、') : userRoleIds(u, roles).map((id) => roles.find((x) => x.id === id)?.name || `#${id}`).join('、');
                    const isSelf = !!me.username && me.username.toLowerCase() === (u.username || '').toLowerCase();
                    // 状态切换需要连同 roleIds 一起提交（PUT 用户契约）；若角色无法解析则禁用按钮，避免把角色清空。
                    const roleIdsKnown = Array.isArray(u.roleIds) || roles.length > 0
                      || (u.roles || []).some((r) => typeof r === 'object' && r !== null && r.id !== undefined);
                    return (
                      <tr key={u.id} data-user-id={u.id} data-user-status={u.status}>
                        <td><strong>{u.username}</strong>{isSelf && <span className="muted small">（当前用户）</span>}</td>
                        <td>{u.displayName || '—'}</td>
                        <td>{rolesText || '—'}</td>
                        <td><StatusBadge tone={userStatusTone(u.status)} text={userStatusLabel(u.status)} />{u.lockedUntil && <div className="sub-small muted">锁定至 {fmtTime(u.lockedUntil)}</div>}</td>
                        <td>{u.mustChangePassword ? <span className="sample-nodata">是</span> : <span className="muted">否</span>}</td>
                        <td>{fmtTime(u.lastLoginAt)}</td>
                        <td>{fmtTime(u.createdAt)}</td>
                        <td className="ops-cell">
                          <button type="button" className="link-btn" onClick={() => setEditing(u)} data-testid={`user-edit-${u.id}`}>编辑</button>
                          <button type="button" className="link-btn" onClick={() => setResetting(u)} data-testid={`user-reset-${u.id}`}>重置密码</button>
                          <button type="button" className={`link-btn ${u.status === 'DISABLED' ? '' : 'link-danger'}`}
                            onClick={() => { setTogglingError(null); setToggling(u); }} data-testid={`user-toggle-${u.id}`}
                            disabled={(isSelf && u.status !== 'DISABLED') || !roleIdsKnown}
                            title={isSelf ? '不能禁用自己的账号' : !roleIdsKnown ? '角色信息未加载，暂不可切换状态（避免覆盖角色）' : undefined}>
                            {u.status === 'DISABLED' ? '启用' : '禁用'}
                          </button>
                        </td>
                      </tr>
                    );
                  })}
                </tbody>
              </table>
            </div>
            <div className="table-foot-note">
              禁用/启用走 <code>PUT /api/users/&#123;id&#125;</code>（只改 status，保留原显示名与角色）。服务端会拒绝“最后一个启用 ADMIN 被禁用/降级”“禁用自己的账号”等请求并返回 message；
              本页只做按钮隐藏与提示，不替代服务端校验。
            </div>
          </div>
        )}
      </div>

      {editing !== undefined && (
        <UserDialog
          user={editing}
          roles={roles}
          onClose={() => setEditing(undefined)}
          onSaved={async () => { setEditing(undefined); await reload(true); }}
        />
      )}
      {resetting && (
        <ResetPasswordDialog user={resetting} onClose={() => setResetting(null)} onSaved={async () => { setResetting(null); await reload(true); }} />
      )}
      {toggling && (
        <Modal title={toggling.status === 'DISABLED' ? '启用用户' : '禁用用户'} onClose={busy ? () => undefined : () => setToggling(null)} width={460} testId="user-toggle-dialog"
          footer={<>
            <button type="button" className="btn" onClick={() => setToggling(null)} disabled={busy}>取消</button>
            <button type="button" className={`btn ${toggling.status === 'DISABLED' ? 'btn-primary' : 'btn-danger'}`} onClick={() => void toggleStatus(toggling)} disabled={busy} data-testid="user-toggle-confirm">
              {busy ? '处理中…' : (toggling.status === 'DISABLED' ? '确认启用' : '确认禁用')}
            </button>
          </>}>
          <div className="confirm-msg">
            {toggling.status === 'DISABLED'
              ? <>确定重新启用用户 <strong>{toggling.username}</strong> 吗？启用后该用户可按其角色权限重新登录。</>
              : <>确定禁用用户 <strong>{toggling.username}</strong> 吗？禁用后其全部会话立即失效，无法再登录；历史审计记录保留。</>}
            如该用户是最后一个启用的 ADMIN 或属于当前登录账号，服务端会拒绝并返回原因。
          </div>
          {togglingError && <div className="form-error" role="alert" data-testid="user-toggle-error">{togglingError}</div>}
        </Modal>
      )}
    </>
  );
}

function UserDialog({ user, roles, onClose, onSaved }: { user: UserAccount | null; roles: Role[]; onClose: () => void; onSaved: () => Promise<void> }) {
  const toast = useToast();
  const editing = user !== null;
  const [username, setUsername] = useState(user?.username || '');
  const [displayName, setDisplayName] = useState(user?.displayName || '');
  const [password, setPassword] = useState('');
  const [roleIds, setRoleIds] = useState<number[]>(() => (user ? userRoleIds(user, roles) : []));
  const [status, setStatus] = useState(user?.status === 'DISABLED' ? 'DISABLED' : 'ACTIVE');
  const [busy, setBusy] = useState(false);
  const [err, setErr] = useState<string | null>(null);

  function toggleRole(id: number) {
    setRoleIds((cur) => (cur.includes(id) ? cur.filter((x) => x !== id) : [...cur, id]));
  }

  async function save() {
    setErr(null);
    if (!editing) {
      if (!username.trim()) { setErr('用户名必填'); return; }
      if (!/^[A-Za-z0-9._@\-]{2,64}$/.test(username.trim())) { setErr('用户名须为 2–64 位字母/数字/._@- 字符'); return; }
      if (!displayName.trim()) { setErr('显示名必填'); return; }
      const p = validatePassword(password);
      if (p) { setErr(p); return; }
    } else if (!displayName.trim()) {
      setErr('显示名必填'); return;
    }
    setBusy(true);
    try {
      if (editing) {
        await usersApi.update(user!.id, { displayName: displayName.trim(), roleIds, status });
        toast('用户已更新', 'ok');
      } else {
        await usersApi.create({ username: username.trim(), displayName: displayName.trim(), password, roleIds });
        toast('用户已创建（首次登录须修改密码）', 'ok');
      }
      await onSaved();
    } catch (e) {
      setErr(errorMessage(e));
    } finally {
      setBusy(false);
    }
  }

  return (
    <Modal title={editing ? `编辑用户 - ${user!.username}` : '新增用户'} onClose={busy ? () => undefined : onClose} width={620} testId="user-dialog"
      footer={<>
        <button type="button" className="btn" onClick={onClose} disabled={busy}>取消</button>
        <button type="button" className="btn btn-primary" onClick={() => void save()} disabled={busy} data-testid="user-save">{busy ? '保存中…' : '保存'}</button>
      </>}>
      <div className="form-grid">
        <label className="form-label">用户名<span className="req">*</span></label>
        {editing
          ? <div className="mono">{user!.username}</div>
          : <input className="input" name="username" value={username} onChange={(e) => setUsername(e.target.value)} autoComplete="off" placeholder="登录账号，如 operator01" data-testid="user-username" />}
        <label className="form-label">显示名<span className="req">*</span></label>
        <input className="input" name="displayName" value={displayName} onChange={(e) => setDisplayName(e.target.value)} placeholder="如 运维值班员" data-testid="user-display-name" />
        {!editing && (
          <>
            <label className="form-label">初始密码<span className="req">*</span></label>
            <input className="input" name="password" type="password" autoComplete="new-password" value={password} onChange={(e) => setPassword(e.target.value)} placeholder="只写不读；用户首次登录须修改" data-testid="user-password" />
          </>
        )}
        {editing && (
          <>
            <label className="form-label">状态</label>
            <select className="input" value={status} onChange={(e) => setStatus(e.target.value)} data-testid="user-status">
              <option value="ACTIVE">启用（ACTIVE）</option>
              <option value="DISABLED">禁用（DISABLED）</option>
            </select>
          </>
        )}
        <label className="form-label">角色</label>
        <div className="check-list" data-testid="user-roles">
          {roles.length === 0 && <span className="muted small">暂无角色可选（角色列表未加载或为空）</span>}
          {roles.map((r) => (
            <label key={r.id} className="check-label">
              <input type="checkbox" checked={roleIds.includes(r.id)} onChange={() => toggleRole(r.id)} data-testid={`user-role-${r.code}`} />
              <span><strong>{r.name}</strong> <span className="mono small muted">{r.code}</span>{r.builtin ? <span className="type-tag type-db" style={{ marginLeft: 6 }}>内置</span> : null}</span>
            </label>
          ))}
        </div>
      </div>
      <div className="form-hint">
        {editing
          ? '修改角色在下一次请求即生效（权限以后端 PermissionService 实时判断为准）。'
          : `新用户创建后 MUST_CHANGE_PASSWORD=1（首次登录强制改密）。${POLICY_TEXT}`}
      </div>
      {err && <div className="form-error" role="alert" data-testid="user-form-error">{err}</div>}
    </Modal>
  );
}

function ResetPasswordDialog({ user, onClose, onSaved }: { user: UserAccount; onClose: () => void; onSaved: () => Promise<void> }) {
  const toast = useToast();
  const [newPassword, setNewPassword] = useState('');
  const [confirm, setConfirm] = useState('');
  const [busy, setBusy] = useState(false);
  const [err, setErr] = useState<string | null>(null);

  async function save() {
    setErr(null);
    const p = validatePassword(newPassword);
    if (p) { setErr(p); return; }
    if (newPassword !== confirm) { setErr('两次输入的新密码不一致'); return; }
    setBusy(true);
    try {
      await usersApi.resetPassword(user.id, newPassword);
      setNewPassword(''); setConfirm('');
      toast(`已重置“${user.username}”的密码（该用户全部会话已撤销，下次登录须改密）`, 'ok');
      await onSaved();
    } catch (e) {
      setErr(errorMessage(e));
    } finally {
      setBusy(false);
    }
  }

  return (
    <Modal title={`重置密码 - ${user.username}`} onClose={busy ? () => undefined : onClose} width={540} testId="reset-password-dialog"
      footer={<>
        <button type="button" className="btn" onClick={onClose} disabled={busy}>取消</button>
        <button type="button" className="btn btn-primary" onClick={() => void save()} disabled={busy} data-testid="reset-password-save">{busy ? '保存中…' : '重置密码'}</button>
      </>}>
      <div className="form-grid">
        <label className="form-label">新密码<span className="req">*</span></label>
        <input className="input" type="password" autoComplete="new-password" value={newPassword} onChange={(e) => setNewPassword(e.target.value)} placeholder="只写不读，不回显" data-testid="reset-password-new" />
        <label className="form-label">确认新密码<span className="req">*</span></label>
        <input className="input" type="password" autoComplete="new-password" value={confirm} onChange={(e) => setConfirm(e.target.value)} data-testid="reset-password-confirm" />
      </div>
      <div className="form-hint">{POLICY_TEXT} 重置成功后该用户全部会话被撤销并强制下次登录改密。</div>
      {err && <div className="form-error" role="alert" data-testid="reset-password-error">{err}</div>}
    </Modal>
  );
}
