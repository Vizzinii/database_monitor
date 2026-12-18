// 与平台 API 响应对应的最小类型（W1）。
export interface Sample {
  value: number | null;
  valueText?: string | null;
  unit?: string | null;
  status: 'OK' | 'ERROR' | 'NO_DATA' | string;
  error?: string | null;
  collectedAt?: string | null;
  receivedAt?: string | null;
}

export interface LatestMap {
  [metric: string]: Sample;
}

export interface Host {
  id: number;
  agentId: string;
  name: string;
  os?: string | null;
  osVersion?: string | null;
  arch?: string | null;
  cpuCores?: number | null;
  memTotalMb?: number | null;
  diskTotalMb?: number | null;
  status: string;
  innerIp?: string | null;
  outerIp?: string | null;
  ipList: string[];
  lastHeartbeatAt?: string | null;
  heartbeatAgeSec?: number | null;
  lastReportAt?: string | null;
  registeredAt?: string | null;
  latest: LatestMap;
  activeAlerts: number;
  uptimeSeconds?: number | null;
  // W1：主机分组（不同后端版本可能给其中一种/多种，页面统一归一化）
  groups?: HostGroupRef[] | string[] | null;
  groupIds?: number[] | null;
  groupNames?: (string | null)[] | null;
  protocolVersion?: string | null;
}

export interface HostGroupRef {
  id?: number;
  name: string;
}

export interface DbInstance {
  id: number;
  hostId: number;
  name: string;
  dbType: string;
  host: string;
  port: number;
  instanceName?: string | null;
  serviceName?: string | null;
  siteType?: string | null;
  monitorMode?: string | null;
  enabled: boolean;
  status: string;
  version?: string | null;
  connectParams?: string | null;
  description?: string | null;
  lastSuccessAt?: string | null;   lastReportAt?: string | null;   reportAgeSec?: number | null;
  lastError?: string | null;
  username?: string | null;
  hasPassword?: boolean;
  createdAt?: string | null;
  updatedAt?: string | null;
  frequencies: Record<string, number>;
  latest: LatestMap;
  activeAlerts: number;
}

export interface AgentNode {
  id: number;
  agentId: string;
  hostId?: number | null;
  hostname: string;
  os?: string;
  osVersion?: string;
  arch?: string;
  ipList: string[];
  cpuCores?: number;
  memTotalMb?: number;
  diskTotalMb?: number;
  version?: string;
  capabilities?: string[];
  protocolVersion?: string | null;
  status: string;
  lastHeartbeatAt?: string | null;
  heartbeatAgeSec?: number | null;
  registeredAt?: string | null;
  agentKeyMasked: string;
}

export interface AlertRule {
  id: number;
  name: string;
  targetType: 'HOST' | 'DB' | string;
  metric: string;
  compareOp: string;
  thresholdValue: number;
  consecutiveTimes: number;
  durationSec: number;
  severity: 'CRITICAL' | 'WARN' | 'INFO' | string;
  enabled: boolean;
  description?: string | null;
  createdAt?: string | null;
  updatedAt?: string | null;
}

export interface AlertEvent {
  id: number;
  ruleId: number;
  ruleName?: string | null;
  severity?: string | null;
  metric?: string | null;
  compareOp?: string | null;
  thresholdValue?: number | null;
  resourceType: string;
  resourceId: number;
  resourceName?: string | null;
  status: 'ACTIVE' | 'RESOLVED' | string;
  startedAt?: string | null;
  resolvedAt?: string | null;
  triggerValue?: number | null;
  lastValue?: number | null;
  consecutiveCount: number;
  lastEvaluatedAt?: string | null;
  message?: string | null;
}

export interface HealthRow {
  id: number;
  family: string;
  lastSuccessAt?: string | null;
  lastAttemptAt?: string | null;
  lastError?: string | null;
  consecutiveFailures: number;
  delayMs?: number | null;
  updatedAt?: string | null;
}

export interface DashboardData {
  generatedAt: string;
  hosts: { total: number; normal: number; warning: number; unknown: number };
  databases: { total: number; normal: number; warning: number; stopped: number; disabled: number; unknown: number };
  alerts: { activeTotal: number; bySeverity: Record<string, number>; hostActive: number; dbActive: number };
  recentAlerts: AlertEvent[];
  /** KI-03（W1）：全部 ACTIVE 告警总数，与 alerts.activeTotal 一致；旧字段 recentAlertTotal 已移除。 */
  activeAlertTotal?: number;
}

export interface SystemConfigItem {
  configKey: string;
  configValue: string;
  masked: boolean;
  defaultValue: string;
  description?: string | null;
  group: string;
  editable: boolean;
  updatedAt?: string | null;
}

export interface MetricInfo {
  metric: string;
  label: string;
  unit: string;
  targetType: string;
  family: string;
}

export interface OverviewData {
  host?: Host;
  database?: DbInstance;
  health: HealthRow[];
  history: Record<string, { value: number | null; status: string; collectedAt: string }[]>;
}

export interface ProbeResult {
  probeId?: string;
  status: 'SUCCESS' | 'FAILED' | 'TIMEOUT' | 'AGENT_OFFLINE' | 'PENDING' | string;
  success?: boolean;
  message?: string;
  latencyMs?: number | null;
  finishedAt?: string | null;
}

export interface DirectTestResult {
  success: boolean;
  message: string;
  latencyMs?: number;
  mode?: string;
}

// ============================================================================ W1 身份/授权

export type RoleRef = string | { id?: number; code?: string; name?: string };

/** /api/auth/login、/api/auth/me 的用户字段（契约 §3）。 */
export interface Me {
  authenticated: boolean;
  authEnabled: boolean;
  username?: string | null;
  displayName?: string | null;
  roles?: RoleRef[] | null;
  /** W1.7：服务端附带角色引用（id/code/name），用户菜单展示自定义角色名用。 */
  roleRefs?: RoleRef[] | null;
  permissions?: string[] | null;
  mustChangePassword?: boolean;
  superAdmin?: boolean;
  csrfToken?: string | null;
}

export interface LoginResult extends Me {
  csrfToken?: string | null;
}

export interface ChangePasswordResult {
  changed: boolean;
  reloginRequired?: boolean;
}

export type UserStatus = 'ACTIVE' | 'DISABLED' | 'LOCKED' | string;

export interface UserAccount {
  id: number;
  username: string;
  displayName?: string | null;
  status: UserStatus;
  mustChangePassword?: boolean;
  roleIds?: number[] | null;
  roles?: RoleRef[] | null;
  lastLoginAt?: string | null;
  createdAt?: string | null;
  updatedAt?: string | null;
  failedLoginCount?: number | null;
  lockedUntil?: string | null;
}

export interface PermissionInfo {
  code: string;
  label: string;
  group?: string | null;
}

export type ResourceType = 'HOST' | 'DB' | 'RESOURCE_GROUP' | string;

export interface ResourceGrant {
  resourceType: ResourceType;
  resourceId: number;
}

export interface Role {
  id: number;
  code: string;
  name: string;
  description?: string | null;
  builtin?: boolean;
  permissions?: string[] | null;
  grants?: ResourceGrant[] | null;
  userCount?: number | null;
  createdAt?: string | null;
  updatedAt?: string | null;
}

export interface ResourceGroupMember {
  resourceType: ResourceType;
  resourceId: number;
}

export interface ResourceGroup {
  id: number;
  name: string;
  description?: string | null;
  members?: ResourceGroupMember[] | null;
  hostIds?: number[] | null;
  dbIds?: number[] | null;
  createdAt?: string | null;
  updatedAt?: string | null;
}

export interface AuditLogItem {
  id: number;
  eventTime?: string | null;
  timestamp?: string | null;
  createdAt?: string | null;
  actorUserId?: number | null;
  actorName?: string | null;
  action?: string | null;
  result?: string | null;
  resourceType?: string | null;
  resourceId?: string | number | null;
  detailJson?: string | null;
  detail?: unknown;
  requestId?: string | null;
  clientIp?: string | null;
}

export interface AuditLogPage {
  items: AuditLogItem[];
  total: number;
  page: number;
  size: number;
}

export interface PageResult<T> {
  items: T[];
  total?: number;
  page?: number;
  size?: number;
}

// ============================================================================ W1 时序汇总查询

export interface MetricPoint {
  t: string;
  avg?: number | null;
  min?: number | null;
  max?: number | null;
  last?: number | null;
  count?: number | null;
  okCount?: number | null;
  errorCount?: number | null;
  noDataCount?: number | null;
  lastText?: string | null;
  hasError?: boolean;
}

export interface MetricQueryResult {
  resourceType: string;
  resourceId: number;
  metric: string;
  from: string;
  to: string;
  requestedStep: string;
  step: string;
  points: MetricPoint[];
  pointCount: number;
}

export type MetricStep = 'auto' | 'raw' | '5m' | '1h' | '12h';

// ============================================================================ W1 远程命令

export type CommandStatus =
  | 'PENDING' | 'CLAIMED' | 'RUNNING' | 'SUCCEEDED' | 'FAILED' | 'TIMEOUT' | 'CANCELLED' | 'EXPIRED'
  | string;

export interface AgentCommand {
  id: number;
  commandId?: string | null;
  hostId?: number | null;
  agentId?: string | null;
  type: string;
  params?: unknown;
  paramsJson?: string | null;
  status: CommandStatus;
  idempotencyKey?: string | null;
  createdBy?: string | number | null;
  createdAt?: string | null;
  expiresAt?: string | null;
  claimedAt?: string | null;
  leaseUntil?: string | null;
  startedAt?: string | null;
  finishedAt?: string | null;
  timeoutSec?: number | null;
  attempts?: number | null;
  resultCode?: string | null;
  resultMessage?: string | null;
  resultJson?: string | null;
  result?: unknown;
  durationMs?: number | null;
  error?: string | null;
}

export interface CommandPage {
  items: AgentCommand[];
  total: number;
  page: number;
  size: number;
}
