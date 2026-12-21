import React from 'react';
import ReactDOM from 'react-dom/client';
import App from './App';
import './styles.css';

// W2.6 主题偏好持久化：在渲染前恢复（默认浅色）
try {
  const saved = window.localStorage.getItem('demx.theme');
  if (saved === 'dark' || saved === 'light') {
    document.documentElement.dataset.theme = saved;
    document.documentElement.style.colorScheme = saved;
  }
} catch {
  // localStorage 不可用时保持默认浅色
}

ReactDOM.createRoot(document.getElementById('root') as HTMLElement).render(
  <React.StrictMode>
    <App />
  </React.StrictMode>,
);
