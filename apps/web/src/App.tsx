import React, { useCallback, useEffect, useState } from 'react';
import { BrowserRouter, Link, Navigate, Route, Routes, useLocation } from 'react-router-dom';
import { authApi, errorMessage, setCsrfToken } from './api';
import type { Me } from './Shell';
import { Shell, useShell } from './Shell';
import { Spinner, ToastProvider } from './ui';
import LoginPage from './pages/LoginPage';
import ChangePasswordPage from './pages/ChangePasswordPage';
import HomePage from './pages/HomePage';
import HostsPage from './pages/HostsPage';
import HostDetailPage from './pages/HostDetailPage';
import HostCommandsPage from './pages/HostCommandsPage';
import DatabasesPage from './pages/DatabasesPage';
import DatabaseDetailPage from './pages/DatabaseDetailPage';
import AlertsPage from './pages/AlertsPage';
import AlertRulesPage from './pages/AlertRulesPage';
import SystemConfigPage from './pages/SystemConfigPage';
import SystemUsersPage from './pages/SystemUsersPage';
import SystemRolesPage from './pages/SystemRolesPage';
import SystemGroupsPage from './pages/SystemGroupsPage';
import SystemAuditPage from './pages/SystemAuditPage';
import DashboardPage from './pages/DashboardPage';
import AlertTemplatesPage from './pages/AlertTemplatesPage';
import AlertConfigsPage from './pages/AlertConfigsPage';
import AlertSilencesPage from './pages/AlertSilencesPage';
import NotifyChannelsPage from './pages/NotifyChannelsPage';
import NotifyRecordsPage from './pages/NotifyRecordsPage';
import ProcessesPage from './pages/ProcessesPage';
import InspectPage from './pages/InspectPage';
import CustomMonitorsPage from './pages/CustomMonitorsPage';
import BatchPage from './pages/BatchPage';
import PackagesPage from './pages/PackagesPage';
import SystemStatusPage from './pages/SystemStatusPage';

function NotFound() {
  return (
    <div className="card page-notfound">
      <h2>页面不存在</h2>
      <p>请从左侧导航进入已实现的页面。</p>
      <a className="link-btn" href="/">回到首页</a>
    </div>
  );
}

/** 权限门：页面内容按 /api/auth/me 的权限点隐藏；后端 PermissionService 仍会拒绝越权请求。 */
function RequirePerm({ perm, adminOnly, children }: { perm: string; adminOnly?: boolean; children: React.ReactNode }) {
  const { can, me } = useShell();
  if (!can(perm) || (adminOnly && !me.superAdmin)) {
    return (
      <div className="card page-notfound" data-testid="forbidden-page">
        <h2>无权限访问</h2>
        <p>当前账号缺少所需权限（<code>{perm}</code>），请联系管理员授权。</p>
        <Link className="link-btn" to="/">返回首页</Link>
      </div>
    );
  }
  return <>{children}</>;
}

function AuthGate() {
  const [me, setMe] = useState<Me | null>(null);
  const [bootError, setBootError] = useState<string | null>(null);
  const location = useLocation();

  const load = useCallback(async () => {
    try {
      const r = await authApi.me();
      if (r.csrfToken) setCsrfToken(r.csrfToken);
      setMe(r);
      setBootError(null);
    } catch (e) {
      setBootError(errorMessage(e));
    }
  }, []);

  useEffect(() => {
    void load();
  }, [load]);

  useEffect(() => {
    const onUnauthorized = () => { void load(); };
    const onPasswordChangeRequired = () => { void load(); };
    window.addEventListener('demx:unauthorized', onUnauthorized);
    window.addEventListener('demx:password-change-required', onPasswordChangeRequired);
    return () => {
      window.removeEventListener('demx:unauthorized', onUnauthorized);
      window.removeEventListener('demx:password-change-required', onPasswordChangeRequired);
    };
  }, [load]);

  if (!me) {
    return (
      <div className="splash">
        {bootError ? (
          <div className="card splash-error">
            <h3>无法连接平台</h3>
            <p>{bootError}</p>
            <button type="button" className="btn btn-primary" onClick={() => { setBootError(null); void load(); }}>重试</button>
          </div>
        ) : (
          <><Spinner size={20} /><span>加载中…</span></>
        )}
      </div>
    );
  }

  if (!me.authenticated) {
    if (location.pathname !== '/login') {
      return <Navigate to="/login" replace state={{ from: location.pathname + location.search }} />;
    }
    return (
      <Routes>
        <Route path="/login" element={<LoginPage onLoggedIn={load} />} />
        <Route path="*" element={<Navigate to="/login" replace />} />
      </Routes>
    );
  }

  // 首次改密/管理员重置后的强制改密：会话只能访问 /api/auth/me|change-password|logout。
  if (me.mustChangePassword) {
    return <ChangePasswordPage me={me} onChanged={load} />;
  }

  return (
    <Routes>
      <Route path="/login" element={<Navigate to="/" replace />} />
      <Route element={<Shell me={me} onLogout={load} />}>
        <Route path="/" element={<HomePage />} />
        <Route path="/dashboard" element={<DashboardPage />} />
        <Route path="/hosts" element={<RequirePerm perm="host.view"><HostsPage /></RequirePerm>} />
        <Route path="/hosts/:id" element={<RequirePerm perm="host.view"><HostDetailPage /></RequirePerm>} />
        <Route path="/hosts/:id/commands" element={<RequirePerm perm="command.view"><HostCommandsPage /></RequirePerm>} />
        <Route path="/databases" element={<RequirePerm perm="db.view"><DatabasesPage /></RequirePerm>} />
        <Route path="/databases/:id" element={<RequirePerm perm="db.view"><DatabaseDetailPage /></RequirePerm>} />
        <Route path="/alerts" element={<RequirePerm perm="alert.view"><AlertsPage /></RequirePerm>} />
        <Route path="/alerts/rules" element={<RequirePerm perm="alert.view"><AlertRulesPage /></RequirePerm>} />
        <Route path="/alerts/templates" element={<RequirePerm perm="alert.view"><AlertTemplatesPage /></RequirePerm>} />
        <Route path="/alerts/configs" element={<RequirePerm perm="alert.view"><AlertConfigsPage /></RequirePerm>} />
        <Route path="/alerts/silences" element={<RequirePerm perm="alert.view"><AlertSilencesPage /></RequirePerm>} />
        <Route path="/alerts/notify-channels" element={<RequirePerm perm="alert.view"><NotifyChannelsPage /></RequirePerm>} />
        <Route path="/alerts/notify-records" element={<RequirePerm perm="alert.view"><NotifyRecordsPage /></RequirePerm>} />
        <Route path="/processes" element={<RequirePerm perm="host.view"><ProcessesPage /></RequirePerm>} />
        <Route path="/system" element={<RequirePerm perm="system.config"><SystemConfigPage /></RequirePerm>} />
  <Route path="/system/users" element={<RequirePerm perm="user.manage" adminOnly><SystemUsersPage /></RequirePerm>} />
  <Route path="/system/roles" element={<RequirePerm perm="role.manage" adminOnly><SystemRolesPage /></RequirePerm>} />
  <Route path="/system/groups" element={<RequirePerm perm="group.manage" adminOnly><SystemGroupsPage /></RequirePerm>} />
        <Route path="/system/audit" element={<RequirePerm perm="audit.view"><SystemAuditPage /></RequirePerm>} />
        <Route path="/system/status" element={<RequirePerm perm="system.config" adminOnly><SystemStatusPage /></RequirePerm>} />
        <Route path="/ops/inspect" element={<RequirePerm perm="inspect.view"><InspectPage /></RequirePerm>} />
        <Route path="/ops/custom" element={<RequirePerm perm="custom.view"><CustomMonitorsPage /></RequirePerm>} />
        <Route path="/ops/batch" element={<RequirePerm perm="batch.view"><BatchPage /></RequirePerm>} />
        <Route path="/ops/packages" element={<RequirePerm perm="package.view"><PackagesPage /></RequirePerm>} />
        <Route path="*" element={<NotFound />} />
      </Route>
    </Routes>
  );
}

export default function App() {
  return (
    <ToastProvider>
      <BrowserRouter>
        <AuthGate />
      </BrowserRouter>
    </ToastProvider>
  );
}
