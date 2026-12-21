import React, { createContext, useCallback, useContext, useEffect, useMemo, useRef, useState } from 'react';
import { createPortal } from 'react-dom';
import { IconAlert, IconCheckCircle, IconClose } from './Icons';
import type { Tone } from './format';

// ---------------------------------------------------------------- toast

type ToastTone = 'ok' | 'error' | 'info';
interface ToastItem { id: number; text: string; tone: ToastTone }
const ToastCtx = createContext<(text: string, tone?: ToastTone) => void>(() => undefined);

export function ToastProvider({ children }: { children: React.ReactNode }) {
  const [items, setItems] = useState<ToastItem[]>([]);
  const seq = useRef(1);
  const toast = useCallback((text: string, tone: ToastTone = 'info') => {
    const id = seq.current++;
    setItems((list) => [...list, { id, text, tone }]);
    window.setTimeout(() => setItems((list) => list.filter((i) => i.id !== id)), 3600);
  }, []);
  return (
    <ToastCtx.Provider value={toast}>
      {children}
      <div className="toast-stack" aria-live="polite">
        {items.map((i) => (
          <div key={i.id} className={`toast toast-${i.tone}`}>{i.text}</div>
        ))}
      </div>
    </ToastCtx.Provider>
  );
}
export function useToast() {
  return useContext(ToastCtx);
}

// ---------------------------------------------------------------- modal

export function Modal(props: {
  title: string;
  onClose: () => void;
  children: React.ReactNode;
  footer?: React.ReactNode;
  width?: number;
  testId?: string;
}) {
  const { title, onClose, children, footer, width = 720, testId } = props;
  useEffect(() => {
    const onKey = (e: KeyboardEvent) => {
      if (e.key === 'Escape') onClose();
    };
    window.addEventListener('keydown', onKey);
    return () => window.removeEventListener('keydown', onKey);
  }, [onClose]);
  return createPortal(
    <div className="modal-overlay" onMouseDown={(e) => { if (e.target === e.currentTarget) onClose(); }}>
      <div className="modal" role="dialog" aria-modal="true" aria-label={title} style={{ width: `min(${width}px, 94vw)` }} data-testid={testId}>
        <div className="modal-head">
          <div className="modal-title">{title}</div>
          <button type="button" className="icon-btn" onClick={onClose} aria-label="关闭"><IconClose size={18} /></button>
        </div>
        <div className="modal-body">{children}</div>
        {footer && <div className="modal-foot">{footer}</div>}
      </div>
    </div>,
    document.body,
  );
}

export function ConfirmDialog(props: {
  title: string;
  message: React.ReactNode;
  confirmText?: string;
  danger?: boolean;
  busy?: boolean;
  onConfirm: () => void;
  onCancel: () => void;
}) {
  const { title, message, confirmText = '确定', danger, busy, onConfirm, onCancel } = props;
  return (
    <Modal title={title} onClose={busy ? () => undefined : onCancel} width={440}
      footer={<>
        <button type="button" className="btn" onClick={onCancel} disabled={busy}>取消</button>
        <button type="button" className={`btn ${danger ? 'btn-danger' : 'btn-primary'}`} onClick={onConfirm} disabled={busy}>
          {busy ? '处理中…' : confirmText}
        </button>
      </>}>
      <div className="confirm-msg">{message}</div>
    </Modal>
  );
}

// ---------------------------------------------------------------- status & small visuals

export function StatusBadge({ tone, text }: { tone: Tone; text: string }) {
  return (
    <span className={`status status-${tone}`}>
      {tone === 'ok' && <IconCheckCircle size={15} />}
      {tone === 'error' && <IconAlert size={15} />}
      {tone === 'warn' && <IconAlert size={15} />}
      {tone === 'unknown' && <span className="status-dash">—</span>}
      <span>{text}</span>
    </span>
  );
}

export function SeverityBadge({ severity, solid }: { severity?: string | null; solid?: boolean }) {
  const cls = severity === 'CRITICAL' ? 'critical' : severity === 'WARN' ? 'warn' : 'info';
  const label = severity === 'CRITICAL' ? '严重' : severity === 'WARN' ? '一般' : severity === 'INFO' ? '轻微' : '—';
  return <span className={`sev sev-${cls} ${solid ? 'sev-solid' : ''}`}>{label}</span>;
}

export function ProgressBar({ value, tone = 'blue', height = 4 }: { value: number | null; tone?: 'blue' | 'orange' | 'green' | 'red'; height?: number }) {
  const v = value === null || !Number.isFinite(value) ? 0 : Math.max(0, Math.min(100, value));
  return (
    <div className={`pbar pbar-${tone}`} style={{ height }}>
      <div className="pbar-fill" style={{ width: `${v}%` }} />
    </div>
  );
}

export function Sparkline({ data, width = 240, height = 48, color = 'var(--blue)' }: { data: (number | null)[]; width?: number; height?: number; color?: string }) {
  const pts = data.filter((d): d is number => d !== null && Number.isFinite(d));
  if (pts.length < 2) return <div className="spark-empty" style={{ width, height }}>暂无趋势</div>;
  const min = Math.min(...pts);
  const max = Math.max(...pts);
  const span = max - min || 1;
  const pad = 3;
  const n = data.length;
  const x = (i: number) => pad + (i * (width - pad * 2)) / Math.max(1, n - 1);
  const y = (v: number) => height - pad - ((v - min) / span) * (height - pad * 2);
  const paths: string[] = [];
  let cur = '';
  data.forEach((v, i) => {
    if (v === null || !Number.isFinite(v)) {
      if (cur) { paths.push(cur); cur = ''; }
      return;
    }
    cur += `${cur ? ' L' : 'M'}${x(i).toFixed(1)} ${y(v).toFixed(1)}`;
  });
  if (cur) paths.push(cur);
  return (
    <svg className="spark" width={width} height={height} viewBox={`0 0 ${width} ${height}`} aria-hidden="true">
      {paths.map((d, i) => <path key={i} d={d} fill="none" stroke={color} strokeWidth="1.6" strokeLinejoin="round" strokeLinecap="round" />)}
    </svg>
  );
}

export function Spinner({ size = 14 }: { size?: number }) {
  return <span className="spinner" style={{ width: size, height: size }} aria-hidden="true" />;
}

export function EmptyState({ children }: { children: React.ReactNode }) {
  return <div className="empty">{children}</div>;
}

export function ErrorBanner({ message, onRetry }: { message: string; onRetry?: () => void }) {
  return (
    <div className="error-banner" role="alert">
      <IconAlert size={16} />
      <span>{message}</span>
      {onRetry && <button type="button" className="link-btn" onClick={onRetry}>重试</button>}
    </div>
  );
}

// ---------------------------------------------------------------- data loading hook

export function useAsync<T>(loader: () => Promise<T>, deps: React.DependencyList = []) {
  const [data, setData] = useState<T | null>(null);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState<string | null>(null);
  const loaderRef = useRef(loader);
  loaderRef.current = loader;
  const seq = useRef(0);
  const load = useCallback(async (silent = false) => {
    const my = ++seq.current;
    if (!silent) setLoading(true);
    try {
      const d = await loaderRef.current();
      if (my === seq.current) {
        setData(d);
        setError(null);
      }
    } catch (e: any) {
      if (my === seq.current) setError(e?.message || String(e));
    } finally {
      if (my === seq.current) setLoading(false);
    }
  }, []);
  useEffect(() => {
    void load(false);
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, deps);
  return { data, loading, error, reload: load, setData };
}

export function useMounted() {
  const mounted = useRef(true);
  useEffect(() => () => { mounted.current = false; }, []);
  return mounted;
}

// ---------------------------------------------------------------- metric tile

export function MetricTile(props: { label: string; value: string; sub?: string; hint?: string; bar?: number | null; tone?: 'blue' | 'orange' | 'green' | 'red' }) {
  const { label, value, sub, hint, bar, tone } = props;
  return (
    <div className="metric-tile" title={hint}>
      <div className="metric-tile-label">{label}</div>
      <div className="metric-tile-value">{value}</div>
      {bar !== undefined && bar !== null && <ProgressBar value={bar} tone={tone || 'blue'} />}
      {sub && <div className="metric-tile-sub">{sub}</div>}
    </div>
  );
}

export function useClickOutside(onOutside: () => void) {
  const ref = useRef<HTMLDivElement>(null);
  useEffect(() => {
    const h = (e: MouseEvent) => {
      if (ref.current && !ref.current.contains(e.target as Node)) onOutside();
    };
    document.addEventListener('mousedown', h);
    return () => document.removeEventListener('mousedown', h);
  }, [onOutside]);
  return ref;
}

export { useMemo };
