import React from 'react';
import { PageTabs, useShell } from '../Shell';
import { IconList, IconSettings, IconShield, IconUsers } from '../Icons';

/** 系统管理二级页签：仅渲染当前账号有权限的已实现入口。 */
export function SystemTabs() {
  const { can, me } = useShell();
  // 复审整改：用户/角色/资源组管理在服务端仅超级管理员可写；页签仅对 superAdmin 显示，与后端一致（避免 403 空页）
  const admin = !!me?.superAdmin;
  const items = [
    ...(can('system.config') ? [{ label: '系统配置', to: '/system', icon: <IconSettings size={16} /> }] : []),
    ...(can('user.manage') && admin ? [{ label: '用户管理', to: '/system/users', icon: <IconUsers size={16} /> }] : []),
    ...(can('role.manage') && admin ? [{ label: '角色权限', to: '/system/roles', icon: <IconShield size={16} /> }] : []),
    ...(can('group.manage') && admin ? [{ label: '资源组', to: '/system/groups', icon: <IconUsers size={16} /> }] : []),
    ...(can('audit.view') ? [{ label: '审计日志', to: '/system/audit', icon: <IconList size={16} /> }] : []),
    ...(can('system.config') && admin ? [{ label: '系统状态', to: '/system/status', icon: <IconList size={16} /> }] : []),
  ];
  return <PageTabs items={items} />;
}
