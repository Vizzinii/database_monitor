// W1：权限/角色/密码策略/错误文案的纯前端辅助（后端校验仍是主判据）。
import { ApiError, errorMessage } from './api';
import type { AgentCommand, Me, PermissionInfo, Role, RoleRef, UserAccount } from './types';

// ---------------------------------------------------------------- 权限

/** 前端隐藏依据：/api/auth/me 的 permissions；ADMIN/superAdmin 全部可见；认证关闭时全部可见。
 *  兼容 W0-B 旧后端（无 permissions 字段）：保持原管理员全部可见。 */
export function hasPermission(me: Me | null | undefined, permission: string): boolean {
  if (!me) return false;
  if (!me.authEnabled) return true;
  if (me.superAdmin) return true;
  // ADMIN 角色按契约隐式拥有全部权限（即使 permissions 列表未展开）。
  if ((me.roles || []).some((r) => roleCodeOf(r) === 'ADMIN')) return true;
  if (!Array.isArray(me.permissions)) return true;
  return me.permissions.includes(permission);
}

/** 契约 §2 的权限目录（/api/permissions 不可用时的本地兜底，仅用于展示与勾选）。 */
export const PERMISSION_FALLBACK: PermissionInfo[] = [
  { code: 'host.view', label: '查看主机', group: '监控资源' },
  { code: 'host.manage', label: '管理主机（编辑/删除/分组）', group: '监控资源' },
  { code: 'db.view', label: '查看数据库', group: '监控资源' },
  { code: 'db.manage', label: '管理数据库（增删改/测试/频率）', group: '监控资源' },
  { code: 'alert.view', label: '查看告警规则与事件', group: '告警' },
  { code: 'alert.manage', label: '管理告警规则与事件', group: '告警' },
  { code: 'command.view', label: '查看远程命令', group: '远程命令' },
  { code: 'command.execute', label: '创建/取消远程命令', group: '远程命令' },
  { code: 'audit.view', label: '查询审计日志', group: '系统治理' },
  { code: 'system.config', label: '查看与修改系统配置', group: '系统治理' },
  { code: 'user.manage', label: '管理用户', group: '系统治理' },
  { code: 'role.manage', label: '管理角色与授权', group: '系统治理' },
  { code: 'group.manage', label: '管理资源组', group: '系统治理' },
  { code: 'export', label: '导出（W1 仅授权，W3 使用）', group: '导出' },
];

export const POLICY_TEXT = '密码 10–128 个字符，不含空白，且至少包含大写字母、小写字母、数字、特殊字符中的三类。';

/** 客户端密码策略校验（与契约 §3 一致）；返回 null 表示通过。 */
export function validatePassword(password: string): string | null {
  if (!password) return '请输入密码';
  if (/\s/.test(password)) return '密码不能包含空白字符';
  if (password.length < 10 || password.length > 128) return `密码长度须为 10–128 个字符（当前 ${password.length} 个）`;
  const classes = [/[A-Z]/, /[a-z]/, /[0-9]/, /[^A-Za-z0-9]/].filter((re) => re.test(password)).length;
  if (classes < 3) return '密码至少包含大写字母、小写字母、数字、特殊字符中的三类';
  return null;
}

// ---------------------------------------------------------------- 角色显示

const BUILTIN_ROLE_LABELS: Record<string, string> = {
  ADMIN: '超级管理员',
  OPERATOR: '操作员',
  VIEWER: '只读用户',
};

export function roleCodeOf(r: RoleRef | null | undefined): string {
  if (!r) return '';
  if (typeof r === 'string') return r;
  return r.code || r.name || '';
}

export function roleDisplay(code?: string | null): string {
  if (!code) return '';
  return BUILTIN_ROLE_LABELS[code] || code;
}

export function meRoleLabels(me: Me | null | undefined): string[] {
  if (!me) return [];
  const base: Array<RoleRef | string> = (me.roleRefs && me.roleRefs.length ? me.roleRefs : (me.roles || []));
  return base.map((r) => {
    if (typeof r === 'string') return roleDisplay(r);
    return r.name || roleDisplay(r.code || '');
  }).filter(Boolean);
}

export function userRoleIds(user: UserAccount, roles: Role[] = []): number[] {
  if (Array.isArray(user.roleIds)) return user.roleIds.map(Number).filter((n) => Number.isFinite(n));
  const ids: number[] = [];
  for (const r of user.roles || []) {
    if (typeof r === 'object' && r.id !== undefined) ids.push(Number(r.id));
    else if (typeof r === 'string') {
      const hit = roles.find((x) => x.code === r);
      if (hit) ids.push(hit.id);
    }
  }
  return ids;
}

export function userRoleLabels(user: UserAccount, roles: Role[] = []): string {
  const refs = (user.roles || []).map((r) => {
    if (typeof r === 'string') return roleDisplay(r);
    return r.name || roleDisplay(r.code || '');
  }).filter(Boolean);
  if (refs.length) return refs.join('、');
  const labels = userRoleIds(user, roles).map((id) => {
    const hit = roles.find((x) => x.id === id);
    return hit ? (hit.name || roleDisplay(hit.code)) : `#${id}`;
  });
  return labels.length ? labels.join('、') : '—';
}

// ---------------------------------------------------------------- 错误文案

/** 登录失败提示：禁用/锁定/节流/错误口令/首次改密等。 */
export function loginErrorText(e: unknown): string {
  if (e instanceof ApiError) {
    switch (e.code) {
      case 'BAD_CREDENTIALS':
        return '账号或密码错误';
      case 'ACCOUNT_LOCKED':
        return e.message && e.message !== 'ACCOUNT_LOCKED' ? e.message : '账号已被锁定，请稍后再试';
      case 'TOO_MANY_ATTEMPTS':
        return e.message && e.message !== 'TOO_MANY_ATTEMPTS' ? e.message : '登录尝试过于频繁，请稍后再试';
      case 'ACCOUNT_DISABLED':
      case 'USER_DISABLED':
      case 'DISABLED':
        return e.message && e.message !== e.code ? e.message : '账号已禁用，请联系管理员';
      case 'PASSWORD_CHANGE_REQUIRED':
        return '首次登录或密码被重置，请先修改密码';
      case 'CSRF_INVALID':
        return '会话校验失败（CSRF），请刷新页面后重试';
      default:
        if (e.status === 401) return e.message || '账号或密码错误';
        if (e.status === 429) return e.message || '请求过于频繁，请稍后再试';
        if (e.status === 403) return e.message || '账号不可用，请联系管理员';
        return e.message;
    }
  }
  return errorMessage(e);
}

export function changePasswordErrorText(e: unknown): string {
  if (e instanceof ApiError) {
    switch (e.code) {
      case 'BAD_CREDENTIALS':
      case 'CURRENT_PASSWORD_INVALID':
        return '当前密码不正确';
      case 'PASSWORD_POLICY_VIOLATION':
      case 'WEAK_PASSWORD':
      case 'INVALID_PASSWORD':
        return e.message && e.message !== e.code ? e.message : `新密码不符合策略：${POLICY_TEXT}`;
      case 'CSRF_INVALID':
        return '会话校验失败（CSRF），请刷新页面后重试';
      default:
        return e.message;
    }
  }
  return errorMessage(e);
}

// ---------------------------------------------------------------- 命令状态

export type CmdTone = 'wait' | 'run' | 'ok' | 'err' | 'muted';

export function commandStatusLabel(status?: string | null): string {
  switch (status) {
    case 'PENDING': return '待领取';
    case 'CLAIMED': return '已领取';
    case 'RUNNING': return '执行中';
    case 'SUCCEEDED': return '成功';
    case 'FAILED': return '失败';
    case 'TIMEOUT': return '超时';
    case 'CANCELLED': return '已取消';
    case 'EXPIRED': return '已过期';
    default: return status || '—';
  }
}

export function commandStatusTone(status?: string | null): CmdTone {
  if (status === 'SUCCEEDED') return 'ok';
  if (status === 'FAILED' || status === 'TIMEOUT' || status === 'EXPIRED') return 'err';
  if (status === 'PENDING' || status === 'CLAIMED' || status === 'RUNNING') return 'run';
  if (status === 'CANCELLED') return 'muted';
  return 'wait';
}

export function commandActionable(status?: string | null): boolean {
  return status === 'PENDING' || status === 'CLAIMED' || status === 'RUNNING';
}

export const COMMAND_TYPES: { value: string; label: string; hint: string }[] = [
  { value: 'agent.ping', label: 'agent.ping · 连通性探测', hint: '让 Agent 立即回传平台时间/版本，验证命令通道可用。' },
  { value: 'agent.sync_config', label: 'agent.sync_config · 立即同步配置', hint: '让 Agent 立刻重新拉取配置（采集频率、监控对象等）。' },
  { value: 'collect.now', label: 'collect.now · 立即采集', hint: '让 Agent 立即执行一次主机/已启用数据库采集。' },
  { value: 'script.run', label: 'script.run · 受控脚本（W3/W4）', hint: '内联 sh 脚本，必须附带 SHA-256；增强参数 args/cwd/env/outputLimit 需 Agent exec.v2 能力。平台侧 agent_script_enabled 默认关。' },
  { value: 'process.start', label: 'process.start · 启动受管服务（W4）', hint: '仅对本机白名单内的 systemd unit 以 argv 方式执行 systemctl start；平台与 Agent 双重白名单，默认关闭。' },
  { value: 'process.stop', label: 'process.stop · 停止受管服务（W4）', hint: '仅对本机白名单内的 systemd unit 以 argv 方式执行 systemctl stop；平台与 Agent 双重白名单，默认关闭。' },
  { value: 'process.restart', label: 'process.restart · 重启受管服务（W4）', hint: '仅对本机白名单内的 systemd unit 以 argv 方式执行 systemctl restart；平台与 Agent 双重白名单，默认关闭。' },
];

export function commandTypeLabel(type?: string | null): string {
  if (type === 'agent.ping') return '连通性探测';
  if (type === 'agent.sync_config') return '立即同步配置';
  if (type === 'collect.now') return '立即采集';
  if (type === 'script.run') return '受控脚本';
  if (type === 'process.start') return '启动服务';
  if (type === 'process.stop') return '停止服务';
  if (type === 'process.restart') return '重启服务';
  return type || '—';
}

export function prettyJson(v: unknown): string {
  if (v === null || v === undefined || v === '') return '—';
  let obj: unknown = v;
  if (typeof v === 'string') {
    try { obj = JSON.parse(v); } catch { return v; }
  }
  try { return JSON.stringify(obj, null, 2); } catch { return String(v); }
}

// ---------------------------------------------------------------- 用户/审计状态

export function userStatusLabel(status?: string | null): string {
  if (status === 'ACTIVE') return '启用';
  if (status === 'DISABLED') return '禁用';
  if (status === 'LOCKED') return '锁定';
  return status || '—';
}

export function userStatusTone(status?: string | null): 'ok' | 'warn' | 'error' | 'muted' {
  if (status === 'ACTIVE') return 'ok';
  if (status === 'LOCKED') return 'warn';
  if (status === 'DISABLED') return 'error';
  return 'muted';
}

export function auditResultLabel(result?: string | null): string {
  const r = (result || '').toUpperCase();
  if (r === 'SUCCESS' || r === 'OK') return '成功';
  if (r === 'FAILURE' || r === 'FAILED' || r === 'FAIL') return '失败';
  if (r === 'DENIED' || r === 'FORBIDDEN') return '拒绝';
  return result || '—';
}

export function auditResultTone(result?: string | null): 'ok' | 'warn' | 'error' | 'muted' {
  const r = (result || '').toUpperCase();
  if (r === 'SUCCESS' || r === 'OK') return 'ok';
  if (r === 'DENIED' || r === 'FORBIDDEN') return 'warn';
  if (r === 'FAILURE' || r === 'FAILED' || r === 'FAIL') return 'error';
  return 'muted';
}

export function resourceTypeLabel(t?: string | null): string {
  if (t === 'HOST') return '主机';
  if (t === 'DB') return '数据库';
  if (t === 'RESOURCE_GROUP') return '资源组';
  if (t === 'USER') return '用户';
  if (t === 'ROLE') return '角色';
  if (t === 'COMMAND' || t === 'AGENT_COMMAND') return '远程命令';
  if (t === 'ALERT_RULE') return '告警规则';
  if (t === 'SYSTEM_CONFIG') return '系统配置';
  if (t === 'AUTH') return '认证';
  return t || '—';
}

/** 命令对象的统一取值（params/result 在 JSON 字符串与对象之间兼容）。 */
export function commandParamsText(cmd: AgentCommand): string {
  if (cmd.params !== undefined) return prettyJson(cmd.params);
  return prettyJson(cmd.paramsJson);
}

export function commandResultText(cmd: AgentCommand): string {
  if (cmd.result !== undefined && cmd.result !== null) return prettyJson(cmd.result);
  return prettyJson(cmd.resultJson);
}
