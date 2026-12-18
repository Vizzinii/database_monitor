// 与平台 API 响应对应的最小类型（阶段二）。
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
  recentAlertTotal: number;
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
