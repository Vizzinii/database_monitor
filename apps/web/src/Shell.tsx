import React, { createContext, useCallback, useContext, useEffect, useMemo, useRef, useState } from 'react';
import { NavLink, Outlet, useLocation, useNavigate } from 'react-router-dom';
import { api, authApi, errorMessage } from './api';
import type { Me, SystemConfigItem } from './types';
import { hasPermission, meRoleLabels } from './auth';
import { IconBell, IconHelp, IconHome, IconMonitor, IconRefresh, IconSettings, IconUser } from './Icons';

export type { Me } from './types';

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
  /** 当前登录用户（/api/auth/me）。 */
  me: Me;
  /** 权限判断（仅用于前端隐藏；后端 PermissionService 仍是主判据）。 */
  can: (permission: string) => boolean;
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
  const [theme, setTheme] = useState<'light' | 'dark'>(() =>
    (typeof document !== 'undefined' && document.documentElement.dataset.theme === 'dark') ? 'dark' : 'light');
  const sseSig = useRef('');

  useEffect(() => {
    document.documentElement.dataset.theme = theme;
    // R1.4：主题切换同步 color-scheme，避免浏览器原生控件/滚动条仍按亮色渲染。
    document.documentElement.style.colorScheme = theme;
    try { window.localStorage.setItem('demx.theme', theme); } catch { /* ignore */ }
  }, [theme]);

  // W2.5：SSE 只推有变化的摘要；收到变化时触发既有局部刷新钩子。不支持/断开时仍保留定时轮询降级。
  useEffect(() => {
    if (typeof EventSource === 'undefined') return;
    let es: EventSource | null = null;
    let timer: number | null = null;
    let closed = false;
    const connect = () => {
      if (closed) return;
      try {
        es = new EventSource('/api/events/stream');
        es.addEventListener('snapshot', (ev: any) => {
          try {
            const d = JSON.parse(ev.data);
            const sig = String(d.signature || '');
            if (sig && sig !== sseSig.current) {
              const first = sseSig.current === '';
              sseSig.current = sig;
              if (!first) setRefreshTick((n) => n + 1);
            }
          } catch { /* ignore malformed */ }
        });
        es.onerror = () => {
          es?.close();
          es = null;
          if (!closed) timer = window.setTimeout(connect, 8000);
        };
      } catch { /* EventSource unavailable: polling remains */ }
    };
    // 延迟 2.5s 再连接 SSE：避免首屏加载期间 EventSource 长连接让“网络空闲”判定永远不成立
    // （W1 页面走查等使用 wait_until=networkidle 的自动化依赖这一点）；实时刷新在首屏后自动建立。
    const startTimer = window.setTimeout(connect, 2500);
    return () => {
      closed = true;
      window.clearTimeout(startTimer);
      es?.close();
      if (timer) window.clearTimeout(timer);
    };
  }, []);

  const can = useCallback((permission: string) => hasPermission(me, permission), [me]);

  const pageInterval = useMemo(() => {
    const v = Number(config.find((c) => c.configKey === 'dem_page_refresh_freq')?.configValue);
    return Number.isFinite(v) && v >= 5 ? v : 60;
  }, [config]);
  const dashboardInterval = useMemo(() => {
    const v = Number(config.find((c) => c.configKey === 'dashboard_refresh_freq')?.configValue);
    return Number.isFinite(v) && v >= 5 ? v : 10;
  }, [config]);

  const reloadConfig = useCallback(async () => {
    // 无系统配置权限的账号不请求配置接口（避免 403 噪音）；刷新间隔使用默认值。
    if (!hasPermission(me, 'system.config')) return;
    try {
      const r = await api<{ items: SystemConfigItem[] }>('/api/system-config');
      setConfig(r.items || []);
    } catch {
      // 配置读取失败保留默认频率；页面数据请求会展示各自的错误
    }
  }, [me]);

  useEffect(() => {
    void reloadConfig();
  }, [reloadConfig]);

  const interval = (location.pathname === '/' || location.pathname === '/dashboard')
    ? dashboardInterval : pageInterval;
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
      await authApi.logout();
    } catch {
      // 即使接口失败也返回登录页（会话已在服务端失效或网络中断）
    }
    setUserMenu(false);
    await onLogout();
    navigate('/login', { replace: true });
  }, [navigate, onLogout]);

  const value: ShellCtxValue = {
    refreshTick, manualRefresh, auto, setAuto, countdown, pageInterval, dashboardInterval,
    lastUpdated, markUpdated, user: me.username || me.displayName || '—', authEnabled: me.authEnabled, logout, reloadConfig,
    me, can,
  };

  // ---- 导航只渲染当前账号有权限的已实现入口（管理员全量时仍为 首页/监控/告警/系统）
  const canHosts = can('host.view');
  const canDbs = can('db.view');
  const canMonitor = canHosts || canDbs;
  const monitorTo = canHosts ? '/hosts' : '/databases';
  const canAlerts = can('alert.view');
  const systemLinks: { to: string; perm: string; adminOnly?: boolean }[] = [
    { to: '/system', perm: 'system.config' },
    { to: '/system/users', perm: 'user.manage', adminOnly: true },
    { to: '/system/roles', perm: 'role.manage', adminOnly: true },
    { to: '/system/groups', perm: 'group.manage', adminOnly: true },
    { to: '/system/audit', perm: 'audit.view' },
  ].filter((x) => can(x.perm) && (!x.adminOnly || !!me.superAdmin));
  const canSystem = systemLinks.length > 0;
  const systemTo = systemLinks[0]?.to || '/system';
  const canOps = can('inspect.view') || can('custom.view') || can('batch.view') || can('package.view');
  const opsLinks: { to: string; perm: string }[] = [
    { to: '/ops/inspect', perm: 'inspect.view' },
    { to: '/ops/custom', perm: 'custom.view' },
    { to: '/ops/batch', perm: 'batch.view' },
    { to: '/ops/packages', perm: 'package.view' },
  ].filter((x) => can(x.perm));
  const opsTo = opsLinks[0]?.to || '/ops/inspect';

  const displayName = me.displayName || me.username || '—';
  const roleText = meRoleLabels(me).join(' / ');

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
{canMonitor && <RailItem to={monitorTo} icon={<IconMonitor size={22} />} label="监控" match={['/hosts', '/databases', '/processes', '/dashboard']} />}
            {canAlerts && <RailItem to="/alerts" icon={<IconBell size={22} />} label="告警" match={['/alerts']} />}
            {canOps && <RailItem to={opsTo} icon={<IconSettings size={22} />} label="运维" match={['/ops']} />}
            {canSystem && <RailItem to={systemTo} icon={<IconSettings size={22} />} label="系统" match={['/system']} />}
          </nav>
          <div className="rail-bottom">
            <div className="rail-mini" title="帮助：参见仓库 docs/ 与验收记录"><IconHelp size={18} /></div>
            <div className="rail-avatar" title={`${displayName}${roleText ? `（${roleText}）` : ''}`}>{displayName.slice(0, 1).toUpperCase()}</div>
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
              <button type="button" className="btn btn-sm theme-toggle" data-testid="theme-toggle"
                onClick={() => setTheme(theme === 'dark' ? 'light' : 'dark')}
                title={theme === 'dark' ? '切换到浅色主题' : '切换到深色主题'}>
                {theme === 'dark' ? '浅色' : '深色'}
              </button>
              <button type="button" className={`btn btn-sm auto-btn ${auto ? 'auto-on' : ''}`} onClick={() => setAuto(!auto)}
                title={auto ? '点击暂停自动刷新' : '点击继续自动刷新'}>
                <span className="auto-count">{auto ? countdown : '⏸'}</span>
                <span>{auto ? '自动刷新' : '已暂停'}</span>
              </button>
              <div className="user-menu-wrap">
                <button type="button" className="icon-btn user-btn" onClick={() => setUserMenu((v) => !v)} title={`${displayName}${roleText ? `（${roleText}）` : ''}`} aria-label="用户菜单">
                  <IconUser size={18} />
                </button>
                {userMenu && (
                  <div className="user-menu" onMouseLeave={() => setUserMenu(false)} data-testid="user-menu">
                    <div className="user-menu-name">{displayName}</div>
                    {me.username && me.displayName && me.username !== me.displayName && (
                      <div className="user-menu-account mono" data-testid="user-menu-username">{me.username}</div>
                    )}
                    <div className="user-menu-sub" data-testid="user-menu-roles">
                      角色：{roleText || (me.authEnabled ? '—' : '开发模式（认证关闭）')}
                    </div>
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
  if (pathname.startsWith('/ops/inspect')) return '运维 / 联机巡检';
  if (pathname.startsWith('/ops/custom')) return '运维 / 自定义监控';
  if (pathname.startsWith('/ops/batch')) return '运维 / 批量执行';
  if (pathname.startsWith('/ops/packages')) return '运维 / 资源包';
  if (pathname.startsWith('/system/status')) return '系统 / 系统状态';
  if (pathname.startsWith('/system/users')) return '系统 / 用户管理';
  if (pathname.startsWith('/system/roles')) return '系统 / 角色权限';
  if (pathname.startsWith('/system/groups')) return '系统 / 资源组';
  if (pathname.startsWith('/system/audit')) return '系统 / 审计日志';
  if (pathname.startsWith('/system')) return '系统 / 系统配置';
  if (/^\/hosts\/[^/]+\/commands/.test(pathname)) return '监控 / 主机 / 远程命令';
  if (pathname.startsWith('/dashboard')) return '基础大盘';
  if (pathname.startsWith('/processes')) return '监控 / 进程';
  if (pathname.startsWith('/hosts')) return '监控 / 主机';
  if (pathname.startsWith('/databases')) return '监控 / 数据库';
  if (pathname.startsWith('/alerts/templates')) return '告警 / 告警模板';
  if (pathname.startsWith('/alerts/configs')) return '告警 / 告警配置';
  if (pathname.startsWith('/alerts/silences')) return '告警 / 静默';
  if (pathname.startsWith('/alerts/notify-channels')) return '告警 / 通知渠道';
  if (pathname.startsWith('/alerts/notify-records')) return '告警 / 通知记录';
  if (pathname.startsWith('/alerts/rules')) return '告警 / 告警规则';
  if (pathname.startsWith('/alerts')) return '告警';
  return '';
}

/** 页面顶部的二级页签条（只传入当前账号可见的已实现入口）。最长前缀匹配高亮。 */
export function PageTabs({ items }: { items: { label: string; to: string; icon?: React.ReactNode }[] }) {
  const location = useLocation();
  const matched = items.filter((it) => location.pathname === it.to || (it.to !== '/' && location.pathname.startsWith(it.to + '/')));
  const activeTo = matched.reduce<string | null>((best, it) => (best === null || it.to.length > best.length ? it.to : best), null);
  return (
    <div className="page-tabs" role="tablist">
      {items.map((it) => {
        const active = activeTo === it.to;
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
