import React from 'react';
import { PageTabs } from '../Shell';
import { IconAlert, IconBell, IconList, IconShield } from '../Icons';

/** W2 告警页签统一入口：只渲染已实现的页面。 */
export function AlertTabs({ active }: { active: 'events' | 'rules' | 'templates' | 'configs' | 'silences' }) {
  const items = [
    { label: '告警概览', to: '/alerts', icon: <IconBell size={16} /> },
    { label: '告警规则', to: '/alerts/rules', icon: <IconAlert size={16} /> },
    { label: '告警模板', to: '/alerts/templates', icon: <IconList size={16} /> },
    { label: '告警配置', to: '/alerts/configs', icon: <IconShield size={16} /> },
    { label: '静默', to: '/alerts/silences', icon: <IconAlert size={16} /> },
  ];
  return <PageTabs items={items} />;
}
