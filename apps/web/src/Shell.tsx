import React, { createContext, useCallback, useContext, useEffect, useMemo, useRef, useState } from 'react';
import { NavLink, Outlet, useLocation, useNavigate } from 'react-router-dom';
import { api, errorMessage } from './api';
import type { SystemConfigItem } from './types';
import { IconBell, IconHelp, IconHome, IconMonitor, IconRefresh, IconSettings, IconUser } from './Icons';

export interface Me {
  authEnabled: boolean;
  authenticated: boolean;
  username?: string | null;
}

interface ShellCtxValue {
  refreshTick: number;
  manualRefresh: () => void;
  auto: boolean;
  setAuto: (v: boolean) => void;
  countdown: number;
  pageInterval: number;
  dashboardInterval: number;
  lastUpdated: Date | null;
  markUpdated: () => void;
  user: string;
  authEnabled: boolean;
  logout: () => Promise<void>;
  reloadConfig: () => Promise<void>;
}

const ShellCtx = createContext<ShellCtxValue | null>(null);

export function useShell(): ShellCtxValue {
  const v = useContext(ShellCtx);
  if (!v) throw new Error('useShell must be used inside Shell');
  return v;
}

export function Shell({ me, onLogout }: { me: Me; onLogout: () => Promise<void> }) {
  const location = useLocation();
  const navigate = useNavigate();
  const [refreshTick, setRefreshTick] = useState(0);
  const [auto, setAuto] = useState(true);
  const [config, setConfig] = useState<SystemConfigItem[]>([]);
  const [lastUpdated, setLastUpdated] = useState<Date | null>(null);
  const [userMenu, setUserMenu] = useState(false);

  const pageInterval = useMemo(() => {
    const v = Number(config.find((c) => c.configKey === 'dem_page_refresh_freq')?.configValue);
    return Number.isFinite(v) && v >= 5 ? v : 60;
  }, [config]);
  const dashboardInterval = useMemo(() => {
    const v = Number(config.find((c) => c.configKey === 'dashboard_refresh_freq')?.configValue);
    return Number.isFinite(v) && v >= 5 ? v : 10;
  }, [config]);

  const reloadConfig = useCallback(async () => {
    try {
      const r = await api<{ items: SystemConfigItem[] }>('/api/system-config');
      setConfig(r.items || []);
    } catch {
      // 配置读取失败保留默认频率；页面数据请求会展示各自的错误
    }
  }, []);

  useEffect(() => {
    void reloadConfig();
  }, [reloadConfig]);

  const interval = location.pathname === '/' ? dashboardInterval : pageInterval;
  const [countdown, setCountdown] = useState(interval);

  useEffect(() => {
    setCountdown(interval);
  }, [interval]);

  useEffect(() => {
    if (!auto) return;
    const timer = window.setInterval(() => {
      setCountdown((c) => {
        if (c <= 1) {
          setRefreshTick((n) => n + 1);
          return interval;
        }
        return c - 1;
      });
    }, 1000);
    return () => window.clearInterval(timer);
  }, [auto, interval]);

  const manualRefresh = useCallback(() => {
    setRefreshTick((n) => n + 1);
    setCountdown(interval);
  }, [interval]);

  const markUpdated = useCallback(() => setLastUpdated(new Date()), []);

  const logout = useCallback(async () => {
    try {
      await api('/api/auth/logout', { method: 'POST' });
    } catch {
      // 即使接口失败也返回登录页（会话已在服务端失效或网络中断）
    }
    await onLogout();
    navigate('/login', { replace: true });
  }, [navigate, onLogout]);

  const value: ShellCtxValue = {
    refreshTick, manualRefresh, auto, setAuto, countdown, pageInterval, dashboardInterval,
    lastUpdated, markUpdated, user: me.username || 'admin', authEnabled: me.authEnabled, logout, reloadConfig,
  };

  const timeText = lastUpdated
    ? lastUpdated.toLocaleTimeString('zh-CN', { hour12: false, hour: '2-digit', minute: '2-digit', second: '2-digit' })
    : '—:—:—';

  return (
    <ShellCtx.Provider value={value}>
      <div className="app-shell">
        <aside className="rail" aria-label="主导航">
          <div className="rail-logo" title="DEMX 数据库监控平台">
            <svg width="34" height="34" viewBox="0 0 34 34" aria-hidden="true">
              <defs>
                <linearGradient id="lg" x1="0" y1="0" x2="1" y2="1">
                  <stop offset="0" stopColor="#2b6bff" /><stop offset="1" stopColor="#14b8d4" />
                </linearGradient>
              </defs>
              <rect x="1" y="1" width="32" height="32" rx="7" fill="url(#lg)" />
              <path d="M8 24V11l4.6 6.2L17.2 11v13" stroke="#fff" strokeWidth="2.4" fill="none" strokeLinecap="round" strokeLinejoin="round" />
              <path d="M21 24V11m0 0h4.6a5.2 5.2 0 0 1 0 10.4H21" stroke="#fff" strokeWidth="2.4" fill="none" strokeLinecap="round" strokeLinejoin="round" />
            </svg>
          </div>
          <nav className="rail-nav">
            <RailItem to="/" end icon={<IconHome size={22} />} label="首页" />
            <RailItem to="/hosts" icon={<IconMonitor size={22} />} label="监控" match={['/hosts', '/databases']} />
            <RailItem to="/alerts" icon={<IconBell size={22} />} label="告警" match={['/alerts']} />
            <RailItem to="/system" icon={<IconSettings size={22} />} label="系统" match={['/system']} />
          </nav>
          <div className="rail-bottom">
            <div className="rail-mini" title="帮助：参见仓库 docs/ 与验收记录"><IconHelp size={18} /></div>
            <div className="rail-avatar" title={value.user}>{value.user.slice(0, 1).toUpperCase()}</div>
          </div>
        </aside>
        <div className="main-area">
          <header className="topbar">
            <div className="topbar-left">
              <span className="topbar-crumb">{crumbFor(location.pathname)}</span>
            </div>
            <div className="topbar-right">
              <span className="refresh-time" data-testid="refresh-time">刷新时间：{timeText}</span>
              <button type="button" className="btn btn-sm" onClick={manualRefresh} title="立即刷新当前页数据">
                <IconRefresh size={14} /> 刷新
              </button>
              <button type="button" className={`btn btn-sm auto-btn ${auto ? 'auto-on' : ''}`} onClick={() => setAuto(!auto)}
                title={auto ? '点击暂停自动刷新' : '点击继续自动刷新'}>
                <span className="auto-count">{auto ? countdown : '⏸'}</span>
                <span>{auto ? '自动刷新' : '已暂停'}</span>
              </button>
              <div className="user-menu-wrap">
                <button type="button" className="icon-btn user-btn" onClick={() => setUserMenu((v) => !v)} title={value.user}>
                  <IconUser size={18} />
                </button>
                {userMenu && (
                  <div className="user-menu" onMouseLeave={() => setUserMenu(false)}>
                    <div className="user-menu-name">{value.user}</div>
                    <div className="user-menu-sub">最小会话登录（单管理员）</div>
                    <button type="button" className="btn btn-sm user-logout" onClick={() => { void logout(); }}>退出登录</button>
                  </div>
                )}
              </div>
            </div>
          </header>
          <main className="content">
            <Outlet />
          </main>
        </div>
      </div>
    </ShellCtx.Provider>
  );
}

function RailItem({ to, icon, label, end, match }: { to: string; icon: React.ReactNode; label: string; end?: boolean; match?: string[] }) {
  const location = useLocation();
  const active = end ? location.pathname === to : (match || [to]).some((m) => location.pathname === m || location.pathname.startsWith(m + '/'));
  return (
    <NavLink to={to} className={`rail-item ${active ? 'active' : ''}`} title={label} end={end}>
      <span className="rail-icon">{icon}</span>
      <span className="rail-label">{label}</span>
    </NavLink>
  );
}

function crumbFor(pathname: string): string {
  if (pathname === '/') return '首页';
  if (pathname.startsWith('/hosts')) return '监控 / 主机';
  if (pathname.startsWith('/databases')) return '监控 / 数据库';
  if (pathname.startsWith('/alerts')) return '告警';
  if (pathname.startsWith('/system')) return '系统 / 系统管理';
  return '';
}

/** 页面顶部的二级页签条（主机 / 数据库 / 进程等只渲染已实现入口）。 */
export function PageTabs({ items }: { items: { label: string; to: string; icon?: React.ReactNode }[] }) {
  const location = useLocation();
  return (
    <div className="page-tabs" role="tablist">
      {items.map((it) => {
        const active = location.pathname === it.to || (it.to !== '/' && location.pathname.startsWith(it.to + '/'));
        return (
          <NavLink key={it.to} to={it.to} role="tab" aria-selected={active} className={`page-tab ${active ? 'active' : ''}`}>
            {it.icon}
            <span>{it.label}</span>
          </NavLink>
        );
      })}
    </div>
  );
}

export function useRefreshOnTick(reload: (silent?: boolean) => void | Promise<void>) {
  const { refreshTick } = useShell();
  const reloadRef = useRef(reload);
  reloadRef.current = reload;
  const seen = useRef(refreshTick);
  useEffect(() => {
    if (refreshTick !== seen.current) {
      seen.current = refreshTick;
      void reloadRef.current(true);
    }
  }, [refreshTick]);
}

export function errorText(e: unknown): string {
  return errorMessage(e);
}
