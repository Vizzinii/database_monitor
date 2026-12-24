import React, { useState } from 'react';
import { useNavigate } from 'react-router-dom';
import { authApi } from '../api';
import { POLICY_TEXT, changePasswordErrorText, validatePassword } from '../auth';
import type { Me } from '../types';
import { Spinner } from '../ui';
import { IconLock, IconShield } from '../Icons';
import { BrandLogo } from '../BrandLogo';

/**
 * 强制改密页（W1）：MUST_CHANGE_PASSWORD=1 的会话只能访问 /api/auth/me|change-password|logout。
 * 管理员重置密码/首次引导登录后进入本页；成功后服务端撤销全部会话，必须用新密码重新登录。
 */
export default function ChangePasswordPage({ me, onChanged }: { me: Me; onChanged: () => Promise<void> }) {
  const navigate = useNavigate();
  const [currentPassword, setCurrentPassword] = useState('');
  const [newPassword, setNewPassword] = useState('');
  const [confirmPassword, setConfirmPassword] = useState('');
  const [error, setError] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  const name = me.displayName || me.username || '';

  async function submit(e: React.FormEvent) {
    e.preventDefault();
    setError(null);
    if (!currentPassword) { setError('请输入当前密码'); return; }
    const policy = validatePassword(newPassword);
    if (policy) { setError(policy); return; }
    if (newPassword !== confirmPassword) { setError('两次输入的新密码不一致'); return; }
    if (newPassword === currentPassword) { setError('新密码不能与当前密码相同'); return; }
    setBusy(true);
    try {
      await authApi.changePassword(currentPassword, newPassword);
      setCurrentPassword('');
      setNewPassword('');
      setConfirmPassword('');
      try { sessionStorage.setItem('demx:login-notice', '密码已修改，请使用新密码重新登录。'); } catch { /* ignore */ }
      await onChanged();
      navigate('/login', { replace: true });
    } catch (err) {
      setError(changePasswordErrorText(err));
    } finally {
      setBusy(false);
    }
  }

  return (
    <div className="login-page">
      <div className="login-brand">
        <div className="login-logo-row">
          <BrandLogo size={32} />
          <span className="login-logo-text">南网数据库监控平台软件</span>
          <span className="login-logo-divider" />
          <span className="login-logo-sub">V1.0</span>
        </div>
      </div>
      <div className="login-card force-change" data-testid="change-password-page">
        <h1 className="login-title">修改密码</h1>
        <div className="force-change-user">
          当前账号：<strong>{name}</strong>{me.username && me.username !== name ? `（${me.username}）` : ''}
        </div>
        <div className="force-change-tip">
          首次登录或密码被管理员重置后，必须先修改密码才能进入平台。修改成功后所有会话失效，请使用新密码重新登录。
        </div>
        <form onSubmit={submit} noValidate>
          <label className="login-field">
            <span className="login-field-icon"><IconLock size={18} /></span>
            <input name="currentPassword" type="password" autoComplete="current-password" placeholder="当前密码"
              value={currentPassword} onChange={(e) => setCurrentPassword(e.target.value)} aria-label="当前密码" autoFocus />
          </label>
          <label className="login-field">
            <span className="login-field-icon"><IconShield size={18} /></span>
            <input name="newPassword" type="password" autoComplete="new-password" placeholder="新密码（10–128 字符，三类字符）"
              value={newPassword} onChange={(e) => setNewPassword(e.target.value)} aria-label="新密码" />
          </label>
          <label className="login-field">
            <span className="login-field-icon"><IconShield size={18} /></span>
            <input name="confirmPassword" type="password" autoComplete="new-password" placeholder="确认新密码"
              value={confirmPassword} onChange={(e) => setConfirmPassword(e.target.value)} aria-label="确认新密码" />
          </label>
          <div className="login-policy">{POLICY_TEXT}</div>
          {error && <div className="login-error" role="alert" data-testid="change-password-error">{error}</div>}
          <button type="submit" className="login-submit" disabled={busy} data-testid="change-password-submit">
            {busy && <Spinner />}<span>确认修改密码</span>
          </button>
        </form>
      </div>
      <div className="login-footer">
        <span>修改密码后需重新登录</span><span>南网数据库监控平台软件 V1.0</span>
      </div>
    </div>
  );
}
