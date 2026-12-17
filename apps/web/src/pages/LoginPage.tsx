import React, { useState } from 'react';
import { useLocation, useNavigate } from 'react-router-dom';
import { api, errorMessage } from '../api';
import { Spinner } from '../ui';
import { IconLock, IconUser } from '../Icons';

/**
 * 登录页（对齐 W0-A 01-login.png 的布局字段：左品牌区 + 右登录卡片，账号/密码/登录按钮，底部链接）。
 * 不使用官方图片素材：左侧为自绘 CSS 装饰（零官方依赖）；底部官网/社区为纯文本占位（W0-B 不提供外链）。
 */
export default function LoginPage({ onLoggedIn }: { onLoggedIn: () => Promise<void> }) {
  const navigate = useNavigate();
  const location = useLocation() as any;
  const from: string = location.state?.from && location.state.from !== '/login' ? location.state.from : '/';
  const [username, setUsername] = useState('');
  const [password, setPassword] = useState('');
  const [error, setError] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);

  async function submit(e: React.FormEvent) {
    e.preventDefault();
    if (!username.trim() || !password) {
      setError('请输入账号和密码');
      return;
    }
    setBusy(true);
    setError(null);
    try {
      await api('/api/auth/login', { method: 'POST', body: { username: username.trim(), password } });
      await onLoggedIn();
      navigate(from, { replace: true });
    } catch (err) {
      setError(errorMessage(err));
    } finally {
      setBusy(false);
    }
  }

  return (
    <div className="login-page">
      <div className="login-brand">
        <div className="login-logo-row">
          <span className="login-logo-mark">D</span>
          <span className="login-logo-text">DEMX</span>
          <span className="login-logo-divider" />
          <span className="login-logo-sub">自研数据库监控平台</span>
        </div>
        <div className="login-art" aria-hidden="true">
          <div className="art-grid" />
          <div className="art-tile t1" />
          <div className="art-tile t2" />
          <div className="art-tile t3" />
          <div className="art-tile t4" />
          <div className="art-core">
            <div className="art-core-inner">DB</div>
            <div className="art-ring r1" />
            <div className="art-ring r2" />
          </div>
        </div>
        <div className="login-art-caption">主机与数据库监控 · 真实采集 · 阈值告警</div>
      </div>
      <div className="login-card">
        <h1 className="login-title">达梦企业管理系统</h1>
        <form onSubmit={submit} noValidate>
          <label className="login-field">
            <span className="login-field-icon"><IconUser size={18} /></span>
            <input name="username" autoComplete="username" placeholder="账号" value={username}
              onChange={(e) => setUsername(e.target.value)} aria-label="账号" autoFocus />
          </label>
          <label className="login-field">
            <span className="login-field-icon"><IconLock size={18} /></span>
            <input name="password" type="password" autoComplete="current-password" placeholder="密码" value={password}
              onChange={(e) => setPassword(e.target.value)} aria-label="密码" />
          </label>
          {error && <div className="login-error" role="alert">{error}</div>}
          <button type="submit" className="login-submit" disabled={busy}>
            {busy && <Spinner />}<span>登录</span>
          </button>
        </form>
      </div>
      <div className="login-footer">
        <span>文档</span><span>官网</span><span>服务社区</span><span>DEMX V0.2.0</span>
      </div>
    </div>
  );
}
