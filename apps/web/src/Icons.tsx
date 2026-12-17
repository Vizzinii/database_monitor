import React from 'react';

type P = { size?: number; className?: string };
const S = (p: P) => ({ width: p.size ?? 20, height: p.size ?? 20, viewBox: '0 0 24 24', fill: 'none', stroke: 'currentColor', strokeWidth: 1.7, strokeLinecap: 'round' as const, strokeLinejoin: 'round' as const, className: p.className });

export const IconHome = (p: P) => (<svg {...S(p)}><path d="M3 11.5 12 4l9 7.5"/><path d="M5.5 10v9h13v-9"/><path d="M10 19v-5h4v5"/></svg>);
export const IconMonitor = (p: P) => (<svg {...S(p)}><rect x="3" y="4" width="18" height="12" rx="1.5"/><path d="M8 20h8M12 16v4"/><path d="M6 10h1.5l1.5-3 2.5 6 1.5-3H18"/></svg>);
export const IconBell = (p: P) => (<svg {...S(p)}><path d="M12 3.5c-3.2 0-5.2 2.4-5.2 5.5 0 4.2-1.6 5.6-2.3 6.3h15c-.7-.7-2.3-2.1-2.3-6.3 0-3.1-2-5.5-5.2-5.5Z"/><path d="M9.8 18.5a2.3 2.3 0 0 0 4.4 0"/></svg>);
export const IconSettings = (p: P) => (<svg {...S(p)}><path d="M4 7h10M18 7h2M4 12h2M10 12h10M4 17h8M16 17h4"/><circle cx="16" cy="7" r="2"/><circle cx="8" cy="12" r="2"/><circle cx="14" cy="17" r="2"/></svg>);
export const IconRefresh = (p: P) => (<svg {...S(p)}><path d="M20 11a8 8 0 0 0-14.5-4.5L4 8"/><path d="M4 4v4h4"/><path d="M4 13a8 8 0 0 0 14.5 4.5L20 16"/><path d="M20 20v-4h-4"/></svg>);
export const IconSearch = (p: P) => (<svg {...S(p)}><circle cx="11" cy="11" r="6.5"/><path d="m16 16 4 4"/></svg>);
export const IconPlus = (p: P) => (<svg {...S(p)}><path d="M12 5v14M5 12h14"/></svg>);
export const IconDots = (p: P) => (<svg {...S(p)}><circle cx="5" cy="12" r="1.2" fill="currentColor"/><circle cx="12" cy="12" r="1.2" fill="currentColor"/><circle cx="19" cy="12" r="1.2" fill="currentColor"/></svg>);
export const IconChevron = (p: P) => (<svg {...S(p)}><path d="m6 9 6 6 6-6"/></svg>);
export const IconArrowRight = (p: P) => (<svg {...S(p)}><path d="M5 12h14M13 6l6 6-6 6"/></svg>);
export const IconClose = (p: P) => (<svg {...S(p)}><path d="M6 6l12 12M18 6 6 18"/></svg>);
export const IconCheckCircle = (p: P) => (<svg {...S(p)}><circle cx="12" cy="12" r="9"/><path d="m8 12.5 2.7 2.7L16 9.5"/></svg>);
export const IconAlert = (p: P) => (<svg {...S(p)}><path d="M12 3.5 2.8 19.5h18.4L12 3.5Z"/><path d="M12 9.5v4.5M12 16.8v.3"/></svg>);
export const IconHelp = (p: P) => (<svg {...S(p)}><circle cx="12" cy="12" r="9"/><path d="M9.4 9.3a2.7 2.7 0 1 1 4.1 2.3c-.9.5-1.5 1-1.5 2"/><path d="M12 16.5v.4"/></svg>);
export const IconUser = (p: P) => (<svg {...S(p)}><circle cx="12" cy="8" r="4"/><path d="M4.5 20c.8-3.6 3.7-5.5 7.5-5.5s6.7 1.9 7.5 5.5"/></svg>);
export const IconLock = (p: P) => (<svg {...S(p)}><rect x="5" y="11" width="14" height="9" rx="1.5"/><path d="M8 11V8a4 4 0 0 1 8 0v3"/></svg>);
export const IconHost = (p: P) => (<svg {...S(p)}><rect x="3" y="4" width="18" height="6" rx="1.5"/><rect x="3" y="14" width="18" height="6" rx="1.5"/><path d="M7 7h.01M7 17h.01"/></svg>);
export const IconDatabase = (p: P) => (<svg {...S(p)}><ellipse cx="12" cy="5.5" rx="8" ry="2.8"/><path d="M4 5.5v6c0 1.5 3.6 2.8 8 2.8s8-1.3 8-2.8v-6"/><path d="M4 11.5v6c0 1.5 3.6 2.8 8 2.8s8-1.3 8-2.8v-6"/></svg>);
export const IconTrash = (p: P) => (<svg {...S(p)}><path d="M4 7h16M9.5 7V4.5h5V7M6.5 7l.9 12.5h9.2L17.5 7"/></svg>);
export const IconEdit = (p: P) => (<svg {...S(p)}><path d="M4 20h4.2L19.5 8.7l-4.2-4.2L4 15.8V20Z"/><path d="m13.5 6.3 4.2 4.2"/></svg>);
export const IconClock = (p: P) => (<svg {...S(p)}><circle cx="12" cy="12" r="8.5"/><path d="M12 7.5V12l3 2"/></svg>);
export const IconShield = (p: P) => (<svg {...S(p)}><path d="M12 3 4.5 6v6c0 4.4 3.2 7.8 7.5 9 4.3-1.2 7.5-4.6 7.5-9V6L12 3Z"/><path d="m8.5 12 2.4 2.4 4.6-4.8"/></svg>);
