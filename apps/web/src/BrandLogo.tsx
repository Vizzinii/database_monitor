import React, { useId } from 'react';

/**
 * 南网数据库监控平台软件品牌徽标（数据库三层盘体 + 实时监控脉冲线）。
 * 使用 React useId 生成独立渐变 ID，支持同一页面多处复用及浅/深色主题。
 */
export function BrandLogo({ size = 34, className }: { size?: number; className?: string }) {
  const rawId = useId();
  const safeId = rawId.replace(/[^a-zA-Z0-9_-]/g, '');
  const bgId = `sg-db-bg-${safeId}`;
  const shineId = `sg-db-shine-${safeId}`;
  return (
    <svg
      width={size}
      height={size}
      viewBox="0 0 40 40"
      fill="none"
      xmlns="http://www.w3.org/2000/svg"
      className={className}
      aria-hidden="true"
      style={{ flexShrink: 0, display: 'block' }}
    >
      <defs>
        <linearGradient id={bgId} x1="4" y1="2" x2="36" y2="38" gradientUnits="userSpaceOnUse">
          <stop offset="0%" stopColor="#1d4ed8" />
          <stop offset="55%" stopColor="#2563eb" />
          <stop offset="100%" stopColor="#0891b2" />
        </linearGradient>
        <linearGradient id={shineId} x1="20" y1="0" x2="20" y2="18" gradientUnits="userSpaceOnUse">
          <stop offset="0%" stopColor="#ffffff" stopOpacity="0.28" />
          <stop offset="100%" stopColor="#ffffff" stopOpacity="0" />
        </linearGradient>
      </defs>
      <rect x="1" y="1" width="38" height="38" rx="10" fill={`url(#${bgId})`} />
      <rect x="1.5" y="1.5" width="37" height="37" rx="9.5" stroke={`url(#${shineId})`} strokeWidth="1" />
      {/* 顶层数据库盘面 */}
      <ellipse cx="20" cy="12" rx="9.5" ry="3.3" stroke="#ffffff" strokeWidth="2" fill="rgba(255,255,255,0.16)" />
      {/* 中层侧壁与下沿 */}
      <path d="M10.5 12v16c0 1.82 4.25 3.3 9.5 3.3s9.5-1.48 9.5-3.3V12" stroke="#ffffff" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round" />
      <path d="M10.5 28c0-0.2 0-0.2 0 0" stroke="none" />
      {/* 底层分割弧 */}
      <path d="M10.5 22.8c0 1.82 4.25 3.3 9.5 3.3s9.5-1.48 9.5-3.3" stroke="rgba(255,255,255,0.5)" strokeWidth="1.6" strokeLinecap="round" />
      {/* 实时监控脉冲线（置于中层视觉中心） */}
      <path
        d="M8 19.6h5.8l2.2-3.8 3.2 7.2 2.5-4.4 1.6 1H32"
        stroke="#67e8f9"
        strokeWidth="2.1"
        strokeLinecap="round"
        strokeLinejoin="round"
      />
      <circle cx="31.5" cy="19.6" r="1.4" fill="#a5f3fc" />
    </svg>
  );
}
