import React from 'react';
import { PageTabs } from '../Shell';
import { IconAlert, IconBell, IconList, IconShield, IconSettings } from '../Icons';

export type AlertTabKey = 'events' | 'rules' | 'templates' | 'configs' | 'silences' | 'notify-channels' | 'notify-records';

/** W2 告警页签统一入口：只渲染已实现的页面（含通知渠道/通知记录 — P0-7 修复：此前 UI 无入口）。 */
export function AlertTabs({ active }: { active: AlertTabKey }) {
  const items = [
    { label: '告警概览', to: '/alerts', icon: <IconBell size={16} /> },
    { label: '告警规则', to: '/alerts/rules', icon: <IconAlert size={16} /> },
    { label: '告警模板', to: '/alerts/templates', icon: <IconList size={16} /> },
    { label: '告警配置', to: '/alerts/configs', icon: <IconShield size={16} /> },
    { label: '静默', to: '/alerts/silences', icon: <IconAlert size={16} /> },
    { label: '通知渠道', to: '/alerts/notify-channels', icon: <IconSettings size={16} /> },
    { label: '通知记录', to: '/alerts/notify-records', icon: <IconList size={16} /> },
  ];
  return <PageTabs items={items} />;
}
