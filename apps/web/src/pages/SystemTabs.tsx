import React from 'react';
import { PageTabs, useShell } from '../Shell';
import { IconList, IconSettings, IconShield, IconUsers } from '../Icons';

/** 系统管理二级页签：仅渲染当前账号有权限的已实现入口。 */
export function SystemTabs() {
  const { can } = useShell();
  const items = [
    ...(can('system.config') ? [{ label: '系统配置', to: '/system', icon: <IconSettings size={16} /> }] : []),
    ...(can('user.manage') ? [{ label: '用户管理', to: '/system/users', icon: <IconUsers size={16} /> }] : []),
    ...(can('role.manage') ? [{ label: '角色权限', to: '/system/roles', icon: <IconShield size={16} /> }] : []),
    ...(can('group.manage') ? [{ label: '资源组', to: '/system/groups', icon: <IconUsers size={16} /> }] : []),
    ...(can('audit.view') ? [{ label: '审计日志', to: '/system/audit', icon: <IconList size={16} /> }] : []),
  ];
  return <PageTabs items={items} />;
}
