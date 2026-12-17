import React, { useCallback, useEffect, useState } from 'react';
import { BrowserRouter, Navigate, Route, Routes, useLocation } from 'react-router-dom';
import { api, errorMessage } from './api';
import type { Me } from './Shell';
import { Shell } from './Shell';
import { Spinner, ToastProvider } from './ui';
import LoginPage from './pages/LoginPage';
import HomePage from './pages/HomePage';
import HostsPage from './pages/HostsPage';
import HostDetailPage from './pages/HostDetailPage';
import DatabasesPage from './pages/DatabasesPage';
import DatabaseDetailPage from './pages/DatabaseDetailPage';
import AlertsPage from './pages/AlertsPage';
import AlertRulesPage from './pages/AlertRulesPage';
import SystemConfigPage from './pages/SystemConfigPage';

function NotFound() {
  return (
    <div className="card page-notfound">
      <h2>页面不存在</h2>
      <p>请从左侧导航进入已实现的页面。</p>
      <a className="link-btn" href="/">回到首页</a>
    </div>
  );
}

function AuthGate() {
  const [me, setMe] = useState<Me | null>(null);
  const [bootError, setBootError] = useState<string | null>(null);
  const location = useLocation();

  const load = useCallback(async () => {
    try {
      const r = await api<Me>('/api/auth/me');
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
    window.addEventListener('demx:unauthorized', onUnauthorized);
    return () => window.removeEventListener('demx:unauthorized', onUnauthorized);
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

  if (!me.authenticated && location.pathname !== '/login') {
    return <Navigate to="/login" replace state={{ from: location.pathname + location.search }} />;
  }

  return (
    <Routes>
      <Route path="/login" element={me.authenticated ? <Navigate to="/" replace /> : <LoginPage onLoggedIn={load} />} />
      <Route element={<Shell me={me} onLogout={load} />}>
        <Route path="/" element={<HomePage />} />
        <Route path="/hosts" element={<HostsPage />} />
        <Route path="/hosts/:id" element={<HostDetailPage />} />
        <Route path="/databases" element={<DatabasesPage />} />
        <Route path="/databases/:id" element={<DatabaseDetailPage />} />
        <Route path="/alerts" element={<AlertsPage />} />
        <Route path="/alerts/rules" element={<AlertRulesPage />} />
        <Route path="/system" element={<SystemConfigPage />} />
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
