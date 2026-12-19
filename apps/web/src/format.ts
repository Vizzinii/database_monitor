import type { Sample } from './types';

// ---------- 时间 ----------
export function fmtTime(iso?: string | null, withSeconds = true): string {
  if (!iso) return '—';
  const s = iso.slice(0, 19).replace('T', ' ');
  return withSeconds ? s : s.slice(0, 16);
}

export function fmtClock(iso?: string | null): string {
  if (!iso) return '—';
  const d = new Date(iso);
  if (Number.isNaN(d.getTime())) return '—';
  return d.toLocaleTimeString('zh-CN', { hour12: false, hour: '2-digit', minute: '2-digit', second: '2-digit' });
}

export function fmtUptime(seconds?: number | null): string {
  if (seconds === null || seconds === undefined || !Number.isFinite(seconds) || seconds < 0) return '—';
  const s = Number(seconds);
  if (s >= 86400) return `${(s / 86400).toFixed(2)}天`;
  if (s >= 3600) return `${(s / 3600).toFixed(2)}小时`;
  if (s >= 60) return `${(s / 60).toFixed(1)}分钟`;
  return `${Math.round(s)}秒`;
}

// ---------- 数值 ----------
export function trimNum(v: number, digits = 2): string {
  if (!Number.isFinite(v)) return '—';
  const s = v.toFixed(digits);
  return s.replace(/\.?0+$/, '') || '0';
}

export function fmtUnitValue(v: number | null | undefined, unit?: string | null): string {
  if (v === null || v === undefined || !Number.isFinite(v)) return '—';
  const u = (unit || '').trim();
  if (u === '%') return `${trimNum(v)}%`;
  if (u === 's') return `${trimNum(v, 1)}s`;
  if (u === 'MB') return `${trimNum(v)} MB`;
  if (u === 'kbit/s') return `${trimNum(v, 2)} kbit/s`;
  if (u === 'KB/s') return `${trimNum(v, 2)} KB/s`;
  if (u === 'count' || u === 'bool' || u === '') return trimNum(v);
  if (u === 'day') return `${trimNum(v)} 天`;
  if (u === '/s') return `${trimNum(v)}/s`;
  return `${trimNum(v)} ${u}`;
}

/**
 * 指标值展示：
 *  - 资源不在线（失联）→ '—'（不显示过期缓存，更不显示 0/正常）
 *  - 无样本 → '—'
 *  - ERROR → '采集失败'；NO_DATA → '无数据'
 *  - OK：数值/文本按指标格式展示
 */
export function metricText(metric: string, sample: Sample | undefined, live: boolean): string {
  if (!live) return '—';
  if (!sample) return '—';
  if (sample.status === 'ERROR') return '采集失败';
  if (sample.status === 'NO_DATA') return '无数据';
  if (sample.status !== 'OK') return '—';
  if (metric === 'host.uptime_seconds' || metric === 'db.uptime_seconds') {
    return fmtUptime(sample.value);
  }
  if (metric === 'db.license.days_remaining') {
    return sample.value === null || sample.value === undefined ? '—' : `${trimNum(sample.value)}天`;
  }
  if (sample.value !== null && sample.value !== undefined) {
    return fmtUnitValue(sample.value, sample.unit);
  }
  return sample.valueText ?? '—';
}

/** 原始值（数值类指标画图/计算用），非 OK 或失联返回 null。 */
export function metricNumber(metric: string, sample: Sample | undefined, live: boolean): number | null {
  if (!live || !sample || sample.status !== 'OK' || sample.value === null || sample.value === undefined) return null;
  return Number(sample.value);
}

// ---------- 状态 ----------
export type Tone = 'ok' | 'warn' | 'error' | 'unknown' | 'muted';

export function hostStatus(status: string): { text: string; tone: Tone } {
  if (status === 'ONLINE') return { text: '正常', tone: 'ok' };
  if (status === 'ERROR') return { text: '异常', tone: 'error' };
  if (status === 'OFFLINE') return { text: '未知', tone: 'unknown' };
  return { text: '未知', tone: 'unknown' };
}

export function dbStatus(status: string, enabled: boolean): { text: string; tone: Tone } {
  if (!enabled) return { text: '禁用', tone: 'muted' };
  if (status === 'ONLINE') return { text: '正常', tone: 'ok' };
  if (status === 'ERROR') return { text: '异常', tone: 'error' };
  return { text: '未知', tone: 'unknown' };
}

export function severityText(sev?: string | null): string {
  if (sev === 'CRITICAL') return '严重';
  if (sev === 'WARN') return '一般';
  if (sev === 'INFO') return '轻微';
  return sev || '—';
}

export function severityTone(sev?: string | null): 'critical' | 'warn' | 'info' {
  if (sev === 'CRITICAL') return 'critical';
  if (sev === 'WARN') return 'warn';
  return 'info';
}

export function eventStatusText(status: string): string {
  if (status === 'ACTIVE') return '活动';
  if (status === 'ACKNOWLEDGED') return '已认领';
  if (status === 'IGNORED') return '已忽略';
  if (status === 'RESOLVED') return '已恢复';
  if (status === 'CLOSED') return '已关闭';
  return status;
}

/** W2：未恢复/未关闭（活动口径）。与后端 AlertEngine.OPEN_STATUSES 一致。 */
export function isOpenEvent(status: string): boolean {
  return status === 'ACTIVE' || status === 'ACKNOWLEDGED' || status === 'IGNORED';
}

/**
 * 健康度（W0-B 最小口径，均基于真实活动告警，不编造指标）：
 *   100 - 严重×30 - 一般×15 - 轻微×5，最低 0；失联/禁用/非正常状态 → '—'；
 *   没有活动告警的正常对象 = 100。详细说明见 docs/acceptance W0-B-M2 核对记录。
 */
export function healthScore(activeAlerts: number, severityCounts: { critical: number; warn: number; info: number }, live: boolean): number | null {
  if (!live) return null;
  const score = 100 - severityCounts.critical * 30 - severityCounts.warn * 15 - severityCounts.info * 5 - Math.max(0, activeAlerts - severityCounts.critical - severityCounts.warn - severityCounts.info) * 5;
  return Math.max(0, score);
}

// 由告警事件列表统计某对象的各级别活动告警数
export function severityCountsFor(events: { resourceType: string; resourceId: number; status: string; severity?: string | null }[], resourceType: string, resourceId: number) {
  const counts = { critical: 0, warn: 0, info: 0 };
  for (const e of events) {
    if (!isOpenEvent(e.status) || e.resourceType !== resourceType || e.resourceId !== resourceId) continue;
    if (e.severity === 'CRITICAL') counts.critical++;
    else if (e.severity === 'WARN') counts.warn++;
    else counts.info++;
  }
  return counts;
}

// ---------- 展示元信息 ----------
export const METRIC_LABELS: Record<string, { label: string; unit: string }> = {
  'host.cpu.usage_percent': { label: 'CPU使用率', unit: '%' },
  'host.memory.usage_percent': { label: '内存使用率', unit: '%' },
  'host.swap.usage_percent': { label: '交换区使用率', unit: '%' },
  'host.disk.usage_percent': { label: '文件系统使用率', unit: '%' },
  'host.load.1m': { label: '1分钟负载', unit: '' },
  'host.load.5m': { label: '5分钟负载', unit: '' },
  'host.load.15m': { label: '15分钟负载', unit: '' },
  'host.net.rx_kbps': { label: '网络接收速率', unit: 'kbit/s' },
  'host.net.tx_kbps': { label: '网络发送速率', unit: 'kbit/s' },
  'host.disk.read_kbps': { label: '磁盘读速率', unit: 'KB/s' },
  'host.disk.write_kbps': { label: '磁盘写速率', unit: 'KB/s' },
  'host.uptime_seconds': { label: '主机运行时长', unit: 's' },
  'db.instance.open': { label: '实例是否OPEN', unit: '' },
  'db.instance.mode': { label: '实例模式', unit: '' },
  'db.instance.version': { label: '数据库版本', unit: '' },
  'db.uptime_seconds': { label: '实例运行时长', unit: 's' },
  'db.license.days_remaining': { label: '许可证到期天数', unit: '天' },
  'db.sessions.total': { label: '会话总数', unit: '' },
  'db.sessions.active': { label: '活跃会话', unit: '' },
  'db.tps': { label: 'TPS', unit: '/s' },
  'db.qps': { label: 'QPS', unit: '/s' },
  'db.locks.total': { label: '锁数', unit: '' },
  'db.trx.wait_count': { label: '等待任务数', unit: '' },
  'db.tablespace.usage_percent': { label: '表空间总体使用率', unit: '%' },
  'db.tablespace.max_usage_percent': { label: '表空间最高使用率', unit: '%' },
  'db.tablespace.total_mb': { label: '表空间总容量', unit: 'MB' },
  'db.tablespace.used_mb': { label: '表空间已用', unit: 'MB' },
  'db.tablespace.free_mb': { label: '表空间空闲', unit: 'MB' },
  'db.tablespace.count': { label: '表空间数', unit: '' },
  'db.archive.mode': { label: '归档模式', unit: '' },
  'db.archive.enabled': { label: '是否开启归档', unit: '' },
  'db.archived_log.count': { label: '归档日志记录数', unit: '' },
  // ---- W1.4 第一批新指标（本地标签兜底；最终以后端 /api/metric-catalog 为准；未采集显示 —）
  'host.disk.read_wait_ms_per_op': { label: '磁盘平均读等待', unit: 'ms/op' },
  'host.disk.write_wait_ms_per_op': { label: '磁盘平均写等待', unit: 'ms/op' },
  'db.memory.buffer_pool_mb': { label: '缓冲池总大小', unit: 'MB' },
  'db.memory.buffer_pool_free_mb': { label: '缓冲池空闲页容量', unit: 'MB' },
  'db.memory.buffer_pool_hit_percent': { label: '缓冲池命中率', unit: '%' },
  'db.memory.pool_used_mb': { label: '内存池已用数据区', unit: 'MB' },
  'db.memory.pool_total_mb': { label: '内存池总大小', unit: 'MB' },
  'db.memory.pool_used_percent': { label: '内存池数据区占用率', unit: '%' },
  'db.redo.total_mb': { label: '重做日志总空间', unit: 'MB' },
  'db.redo.used_mb': { label: '重做日志已用空间', unit: 'MB' },
  'db.redo.free_mb': { label: '重做日志可用空间', unit: 'MB' },
  'db.redo.usage_percent': { label: '重做日志使用率', unit: '%' },
  'db.trx.active_count': { label: '活跃事务数', unit: '' },
  'db.trx.deadlock_count': { label: '死锁累计次数', unit: '' },
  'process.exists': { label: '进程是否存在', unit: 'bool' },
  'process.cpu.usage_percent': { label: '进程 CPU 使用率', unit: '%' },
  'process.memory.usage_percent': { label: '进程内存占用率', unit: '%' },
  'process.threads': { label: '进程线程数', unit: '' },
  'process.uptime_seconds': { label: '进程运行时长', unit: 's' },
};

export function metricLabel(metric: string): string {
  return METRIC_LABELS[metric]?.label || metric;
}

export function compareText(op?: string | null, threshold?: number | null): string {
  if (!op) return '—';
  return `${op} ${threshold ?? ''}`;
}

// ---------- 下拉选项 ----------
export const COMPARE_OPS = ['>', '>=', '<', '<=', '==', '!='];
export const SEVERITIES = [
  { value: 'CRITICAL', label: '严重' },
  { value: 'WARN', label: '一般' },
  { value: 'INFO', label: '轻微' },
];

export const DB_FREQ_FIELDS: { key: string; label: string }[] = [
  { key: 'gather_db_info_freq', label: '数据库信息采集频率 gather_db_info_freq' },
  { key: 'gather_db_stat_freq', label: '数据库状态采集频率 gather_db_stat_freq' },
  { key: 'gather_db_tablespace_freq', label: '表空间采集频率 gather_db_tablespace_freq' },
  { key: 'gather_db_arch_freq', label: '归档采集频率 gather_db_arch_freq' },
  // W1.4 新增三族（审批整改：编辑数据库时必须回显并提交，否则会把自定义频率静默重置为默认 60）
  { key: 'gather_db_memory_freq', label: '数据库内存采集频率 gather_db_memory_freq' },
  { key: 'gather_db_redo_freq', label: '重做日志采集频率 gather_db_redo_freq' },
  { key: 'gather_db_trx_freq', label: '事务/锁采集频率 gather_db_trx_freq' },
];
