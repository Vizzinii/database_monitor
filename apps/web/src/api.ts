// W1：统一 API 请求封装（Cookie 会话、CSRF 双提交、错误码、401/403 广播、集中接口清单）。
// 页面只通过本文件发请求；后端路径/请求体若有调整只需改这里。
import type {
  AgentCommand, AuditLogPage, ChangePasswordResult, CommandPage, LoginResult, Me, MetricInfo,
  MetricQueryResult, MetricStep, PageResult, PermissionInfo, ResourceGrant, ResourceGroup, Role,
  UserAccount, AlertTemplate, AlertConfig, AlertSilence, AlertEventAction, NotifyChannel, NotifyRecord,
  ProcessDef, DeepSnapshot, ResourceMapData, OverviewDataW2, TopAlertItem,
} from './types';

export class ApiError extends Error {
  status: number;
  code: string;
  constructor(message: string, status: number, code: string) {
    super(message);
    this.status = status;
    this.code = code;
  }
}

const SAFE_METHODS = new Set(['GET', 'HEAD', 'OPTIONS']);
const CSRF_COOKIE = 'DEMX_CSRF';

/** 读取浏览器 Cookie（DEMX_CSRF 非 HttpOnly，作为 csrfToken 的内存兜底）。 */
export function readCookie(name: string): string | null {
  if (typeof document === 'undefined' || !document.cookie) return null;
  for (const part of document.cookie.split(';')) {
    const i = part.indexOf('=');
    if (i < 0) continue;
    if (part.slice(0, i).trim() === name) {
      const raw = part.slice(i + 1).trim();
      try { return decodeURIComponent(raw); } catch { return raw; }
    }
  }
  return null;
}

let csrfMemory: string | null = null;

/** CSRF 令牌：优先读最新的 DEMX_CSRF Cookie，其次用 login/me 响应里的 csrfToken。 */
export function getCsrfToken(): string | null {
  return readCookie(CSRF_COOKIE) || csrfMemory;
}
export function setCsrfToken(token?: string | null): void {
  csrfMemory = token || null;
}
export function clearCsrfToken(): void {
  csrfMemory = null;
}

function absorbAuthPayload(data: any): void {
  if (!data || typeof data !== 'object') return;
  if (typeof data.csrfToken === 'string' && data.csrfToken) csrfMemory = data.csrfToken;
  if (data.authenticated === false && !data.csrfToken) csrfMemory = null;
}

interface ApiOptions {
  method?: string;
  body?: any;
  signal?: AbortSignal;
}

/**
 * 统一请求：
 *  - credentials: same-origin（HttpOnly DEMX_SESSION Cookie 会话）
 *  - 所有非安全方法（POST/PUT/PATCH/DELETE，登录除外）附带 X-CSRF-Token
 *  - 403 CSRF_INVALID：清空内存令牌 → 重新 GET /api/auth/me 取新令牌 → 仅重试一次
 *  - 401（非 /api/auth/*）：广播 demx:unauthorized 让 AuthGate 回到登录页
 *  - 403 PASSWORD_CHANGE_REQUIRED：广播 demx:password-change-required 让 AuthGate 进入改密表单
 */
export async function api<T = any>(path: string, options: ApiOptions = {}): Promise<T> {
  const { method: rawMethod = 'GET', body, signal } = options;
  const method = rawMethod.toUpperCase();
  const mutation = !SAFE_METHODS.has(method);
  let csrfRetried = false;

  for (;;) {
    const headers: Record<string, string> = {};
    if (body !== undefined) headers['Content-Type'] = 'application/json';
    const needsCsrf = mutation && path !== '/api/auth/login';
    if (needsCsrf) {
      const token = getCsrfToken();
      if (token) headers['X-CSRF-Token'] = token;
    }

    let res: Response;
    try {
      res = await fetch(path, {
        method,
        credentials: 'same-origin',
        headers,
        body: body !== undefined ? JSON.stringify(body) : undefined,
        signal,
      });
    } catch (e: any) {
      if (e?.name === 'AbortError') throw e;
      throw new ApiError('无法连接平台服务（网络异常或服务不可用）', 0, 'NETWORK_ERROR');
    }

    let data: any = null;
    const ct = res.headers.get('content-type') || '';
    if (ct.includes('json')) {
      data = await res.json().catch(() => null);
    } else {
      const text = await res.text().catch(() => '');
      data = text ? { message: text.slice(0, 300) } : null;
    }

    if (res.ok) {
      absorbAuthPayload(data);
      return data as T;
    }

    const code = data?.code || `HTTP_${res.status}`;
    const message = data?.message || `请求失败（HTTP ${res.status}）`;

    // CSRF 令牌过期/被轮换：重新获取一次并重试同一请求（仅一次，避免死循环）。
    if (res.status === 403 && code === 'CSRF_INVALID' && needsCsrf && !csrfRetried) {
      csrfRetried = true;
      csrfMemory = null;
      try {
        await api('/api/auth/me');
      } catch {
        // /api/auth/me 自身失败时仍按原始 CSRF_INVALID 抛错
      }
      continue;
    }

    if (res.status === 401 && !path.startsWith('/api/auth/')) {
      window.dispatchEvent(new CustomEvent('demx:unauthorized'));
    }
    if (res.status === 403 && code === 'PASSWORD_CHANGE_REQUIRED') {
      window.dispatchEvent(new CustomEvent('demx:password-change-required'));
    }
    throw new ApiError(message, res.status, code);
  }
}

export function qs(params: Record<string, string | number | undefined | null>): string {
  const sp = new URLSearchParams();
  for (const [k, v] of Object.entries(params)) {
    if (v !== undefined && v !== null && v !== '') sp.set(k, String(v));
  }
  const s = sp.toString();
  return s ? `?${s}` : '';
}

export function errorMessage(e: any): string {
  if (e instanceof ApiError) return e.message;
  if (e instanceof Error) return e.message;
  return String(e);
}

/** 列表响应归一化：契约的 {items,total} 与裸数组都可解析。 */
export function itemsOf<T>(r: any): T[] {
  if (Array.isArray(r)) return r as T[];
  if (r && Array.isArray(r.items)) return r.items as T[];
  if (r && Array.isArray(r.commands)) return r.commands as T[];
  return [];
}

/** 把若干可选资源请求归一化：失败不拖垮整页，只在授权选择器中提示。 */
export async function settle<T>(p: Promise<T>): Promise<{ data: T | null; error: string | null }> {
  try {
    return { data: await p, error: null };
  } catch (e) {
    return { data: null, error: errorMessage(e) };
  }
}

// ============================================================================ 认证

export const authApi = {
  me: () => api<Me>('/api/auth/me'),
  login: (username: string, password: string) =>
    api<LoginResult>('/api/auth/login', { method: 'POST', body: { username, password } }),
  logout: async () => {
    try {
      return await api<{ ok: boolean }>('/api/auth/logout', { method: 'POST' });
    } finally {
      clearCsrfToken();
    }
  },
  changePassword: (currentPassword: string, newPassword: string) =>
    api<ChangePasswordResult>('/api/auth/change-password', { method: 'POST', body: { currentPassword, newPassword } }),
};

// ============================================================================ 用户 / 角色 / 权限 / 资源组 / 审计

export interface UserCreateBody {
  username: string;
  displayName: string;
  password: string;
  roleIds: number[];
}
export interface UserUpdateBody {
  displayName: string;
  roleIds: number[];
  status: string;
}
export interface RoleWriteBody {
  code?: string;
  name: string;
  description?: string;
  permissions: string[];
  grants: ResourceGrant[];
}
export interface ResourceGroupWriteBody {
  name: string;
  description?: string;
  members: ResourceGrant[];
}
export interface AuditQueryParams {
  from?: string;
  to?: string;
  userId?: string | number;
  action?: string;
  result?: string;
  resourceType?: string;
  resourceId?: string | number;
  page?: number;
  size?: number;
}

export const usersApi = {
  /**
   * 拉取用户列表。后端 GET /api/users 默认 page=1,size=20（最多 200）；页面管理需要看到全部用户时
   * 逐页拉取直到取满 total（审批整改：此前只取首页 20 条，用户超过 20 个后新增用户在管理页/下拉中不可见）。
   */
  list: async (): Promise<UserAccount[]> => {
    const size = 200;
    const first = await api<any>(`/api/users?page=1&size=${size}`);
    const firstItems = itemsOf<UserAccount>(first);
    const total = Number((first as any)?.total ?? firstItems.length);
    const all = [...firstItems];
    let page = 2;
    while (all.length < total && page <= 100 && firstItems.length > 0) {
      const next = await api<any>(`/api/users?page=${page}&size=${size}`);
      const items = itemsOf<UserAccount>(next);
      if (!items.length) break;
      all.push(...items);
      page += 1;
    }
    return all;
  },
  get: (id: number) => api<UserAccount>(`/api/users/${id}`),
  create: (body: UserCreateBody) => api<UserAccount>('/api/users', { method: 'POST', body }),
  update: (id: number, body: UserUpdateBody) => api<UserAccount>(`/api/users/${id}`, { method: 'PUT', body }),
  resetPassword: (id: number, newPassword: string) =>
    api<{ ok?: boolean }>(`/api/users/${id}/reset-password`, { method: 'POST', body: { newPassword } }),
};

export const rolesApi = {
  list: async (): Promise<Role[]> => itemsOf<Role>(await api('/api/roles')),
  get: (id: number) => api<Role>(`/api/roles/${id}`),
  create: (body: RoleWriteBody) => api<Role>('/api/roles', { method: 'POST', body }),
  update: (id: number, body: RoleWriteBody) => api<Role>(`/api/roles/${id}`, { method: 'PUT', body }),
  remove: (id: number) => api<{ ok?: boolean }>(`/api/roles/${id}`, { method: 'DELETE' }),
};

export const permissionsApi = {
  list: async (): Promise<PermissionInfo[]> => itemsOf<PermissionInfo>(await api('/api/permissions')),
};

export const groupsApi = {
  list: async (): Promise<ResourceGroup[]> => itemsOf<ResourceGroup>(await api('/api/resource-groups')),
  get: (id: number) => api<ResourceGroup>(`/api/resource-groups/${id}`),
  create: (body: ResourceGroupWriteBody) => api<ResourceGroup>('/api/resource-groups', { method: 'POST', body }),
  update: (id: number, body: ResourceGroupWriteBody) =>
    api<ResourceGroup>(`/api/resource-groups/${id}`, { method: 'PUT', body }),
  remove: (id: number) => api<{ ok?: boolean }>(`/api/resource-groups/${id}`, { method: 'DELETE' }),
  addMember: (id: number, member: ResourceGrant) =>
    api<ResourceGroup>(`/api/resource-groups/${id}/members`, { method: 'POST', body: member }),
  removeMember: (id: number, member: ResourceGrant) =>
    api<ResourceGroup>(`/api/resource-groups/${id}/members${qs({ resourceType: member.resourceType, resourceId: member.resourceId })}`, { method: 'DELETE' }),
};

export const auditApi = {
  /** 后端审计分页为 1-based（page<1 返回 400），入参/返回均按 1-based。 */
  list: async (params: AuditQueryParams): Promise<AuditLogPage> => {
    const uiPage = Math.max(1, Number(params.page ?? 1));
    const requestPage = uiPage;
    const d = await api<AuditLogPage>(`/api/audit-logs${qs({ ...params, page: requestPage })}`);
    const items = itemsOf<any>(d);
    const size = Number((d as any)?.size ?? params.size ?? 20);
    const total = Number((d as any)?.total ?? items.length);
    const serverPage = Number((d as any)?.page ?? requestPage);
    return { items, total, page: serverPage, size };
  },
};

// ============================================================================ 指标 / 趋势查询 / 目录

export const metricsApi = {
  query: (p: { resourceType: string; resourceId: string | number; metric: string; from: string; to: string; step: MetricStep }) =>
    api<MetricQueryResult>(`/api/metrics/query${qs({ ...p })}`),
  catalog: async (): Promise<MetricInfo[]> => itemsOf<MetricInfo>(await api('/api/metric-catalog')),
};

// ============================================================================ 主机（编辑/删除/分组，契约预期 API）
// 后端最终落地如不同，只需改这里。列表/详情里 groups/groupIds/groupNames 均兼容解析。

export interface HostUpdateBody {
  name?: string;
  os?: string;
  osVersion?: string;
  arch?: string;
  cpuCores?: number | null;
  memTotalMb?: number | null;
  diskTotalMb?: number | null;
}

export const hostsApi = {
  update: (id: number, body: HostUpdateBody) => api<any>(`/api/hosts/${id}`, { method: 'PUT', body }),
  remove: (id: number) => api<{ ok?: boolean }>(`/api/hosts/${id}`, { method: 'DELETE' }),
  /** {items:[{id,name}], groupIds:[...]}；部分后端可能给 groups 字段，一并兼容。 */
  getGroups: (id: number) =>
    api<{ items?: { id: number; name: string }[]; groups?: { id: number; name: string }[]; groupIds?: number[] }>(`/api/hosts/${id}/groups`),
  setGroups: (id: number, groupIds: number[]) =>
    api<{ ok?: boolean; groupIds?: number[] }>(`/api/hosts/${id}/groups`, { method: 'PUT', body: { groupIds } }),
  listGroups: async (): Promise<ResourceGroup[]> => itemsOf<ResourceGroup>(await api('/api/resource-groups')),
};

// ============================================================================ 远程命令

export interface CommandCreateBody {
  type: string;
  params?: Record<string, unknown>;
  timeoutSec?: number;
  expiresInSec?: number;
  idempotencyKey?: string;
}

export const commandsApi = {
  list: async (p: { hostId?: string | number; status?: string; type?: string; page?: number; size?: number }): Promise<CommandPage> => {
    const d = await api<CommandPage>(`/api/commands${qs({ ...p })}`);
    const items = itemsOf<AgentCommand>(d);
    return {
      items,
      total: Number((d as any)?.total ?? items.length),
      page: Number((d as any)?.page ?? p.page ?? 1),
      size: Number((d as any)?.size ?? p.size ?? 20),
    };
  },
  get: (id: number) => api<AgentCommand>(`/api/commands/${id}`),
  create: async (hostId: string | number, body: CommandCreateBody): Promise<AgentCommand> => {
    const r = await api<any>(`/api/hosts/${hostId}/commands`, { method: 'POST', body });
    return (r?.command ?? r?.item ?? r) as AgentCommand;
  },
  cancel: (id: number) => api<AgentCommand | { ok?: boolean }>(`/api/commands/${id}/cancel`, { method: 'POST' }),
};

export type { PageResult };

// ============================================================================ W2 告警平台 / 通知 / 进程 / 深度监控

export const alertPlatformApi = {
  templates: async (): Promise<AlertTemplate[]> => itemsOf<AlertTemplate>(await api('/api/alert-templates')),
  template: (id: number) => api<AlertTemplate>(`/api/alert-templates/${id}`),
  createTemplate: (body: any) => api<AlertTemplate>('/api/alert-templates', { method: 'POST', body }),
  updateTemplate: (id: number, body: any) => api<AlertTemplate>(`/api/alert-templates/${id}`, { method: 'PUT', body }),
  copyTemplate: (id: number) => api<AlertTemplate>(`/api/alert-templates/${id}/copy`, { method: 'POST' }),
  deleteTemplate: (id: number) => api<any>(`/api/alert-templates/${id}`, { method: 'DELETE' }),
  configs: async (): Promise<AlertConfig[]> => itemsOf<AlertConfig>(await api('/api/alert-configs')),
  config: (id: number) => api<AlertConfig>(`/api/alert-configs/${id}`),
  createConfig: (body: any) => api<AlertConfig>('/api/alert-configs', { method: 'POST', body }),
  updateConfig: (id: number, body: any) => api<AlertConfig>(`/api/alert-configs/${id}`, { method: 'PUT', body }),
  deleteConfig: (id: number) => api<any>(`/api/alert-configs/${id}`, { method: 'DELETE' }),
  silences: async (): Promise<AlertSilence[]> => itemsOf<AlertSilence>(await api('/api/alert-silences')),
  createSilence: (body: any) => api<AlertSilence>('/api/alert-silences', { method: 'POST', body }),
  cancelSilence: (id: number) => api<any>(`/api/alert-silences/${id}/cancel`, { method: 'POST' }),
  actions: async (eventId: number): Promise<AlertEventAction[]> =>
    itemsOf<AlertEventAction>(await api(`/api/alert-events/${eventId}/actions`)),
  dispose: (eventId: number, action: 'acknowledge' | 'ignore' | 'close', note?: string) =>
    api<any>(`/api/alert-events/${eventId}/${action}`, { method: 'POST', body: { note: note || '' } }),
};

export const notifyApi = {
  channels: async (): Promise<NotifyChannel[]> => itemsOf<NotifyChannel>(await api('/api/notify-channels')),
  createChannel: (body: any) => api<NotifyChannel>('/api/notify-channels', { method: 'POST', body }),
  updateChannel: (id: number, body: any) => api<NotifyChannel>(`/api/notify-channels/${id}`, { method: 'PUT', body }),
  deleteChannel: (id: number) => api<any>(`/api/notify-channels/${id}`, { method: 'DELETE' }),
  testChannel: (id: number) => api<any>(`/api/notify-channels/${id}/test`, { method: 'POST' }),
  records: async (p: { status?: string; channelId?: number; eventId?: number; limit?: number } = {}):
    Promise<NotifyRecord[]> => itemsOf<NotifyRecord>(await api(`/api/notify-records${qs(p)}`)),
  retryRecord: (id: number) => api<NotifyRecord>(`/api/notify-records/${id}/retry`, { method: 'POST' }),
};

export const processApi = {
  list: async (hostId?: number): Promise<ProcessDef[]> =>
    itemsOf<ProcessDef>(await api(`/api/processes${qs({ hostId })}`)),
  get: (id: number) => api<ProcessDef>(`/api/processes/${id}`),
  create: (body: any) => api<ProcessDef>('/api/processes', { method: 'POST', body }),
  update: (id: number, body: any) => api<ProcessDef>(`/api/processes/${id}`, { method: 'PUT', body }),
  remove: (id: number) => api<any>(`/api/processes/${id}`, { method: 'DELETE' }),
};

export const deepApi = {
  summary: async (dbId: number) => itemsOf<any>(await api(`/api/db-instances/${dbId}/deep-snapshots`)),
  latest: (dbId: number, kind: string) => api<DeepSnapshot>(`/api/db-instances/${dbId}/deep-snapshots/${kind}`),
  history: async (dbId: number, kind?: string, limit?: number) =>
    itemsOf<any>(await api(`/api/db-instances/${dbId}/deep-history${qs({ kind, limit })}`)),
};

export const overviewApi = {
  overview: () => api<OverviewDataW2>('/api/dashboard/overview'),
  topAlerts: async (limit = 10): Promise<TopAlertItem[]> =>
    itemsOf<TopAlertItem>(await api(`/api/dashboard/top-alerts${qs({ limit })}`)),
  resourceMap: () => api<ResourceMapData>('/api/dashboard/resource-map'),
};
