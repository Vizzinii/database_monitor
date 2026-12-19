import React from 'react';
import { useShell, PageTabs } from '../Shell';

/** W3 日常运维页签（按权限显示已实现入口）。 */
export default function OpsTabs() {
  const { can } = useShell();
  const items = [
    ...(can('inspect.view') ? [{ label: '联机巡检', to: '/ops/inspect' }] : []),
    ...(can('custom.view') ? [{ label: '自定义监控', to: '/ops/custom' }] : []),
    ...(can('batch.view') ? [{ label: '批量执行', to: '/ops/batch' }] : []),
    ...(can('package.view') ? [{ label: '资源包', to: '/ops/packages' }] : []),
  ];
  if (items.length === 0) return null;
  return <PageTabs items={items} />;
}
