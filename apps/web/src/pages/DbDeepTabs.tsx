import React from 'react';
import { deepApi } from '../api';
import type { DeepSnapshot } from '../types';
import { useAsync, EmptyState, Spinner, ErrorBanner } from '../ui';
import { useRefreshOnTick } from '../Shell';
import { fmtTime } from '../format';

export type DeepKind = 'SQL_STAT' | 'SQL_DETAIL' | 'INI' | 'INSTANCE_LOG' | 'BACKUP' | 'JOB';

export const DEEP_KINDS: { kind: DeepKind; label: string; source: string }[] = [
  { kind: 'SQL_STAT', label: 'SQL 统计', source: 'V$SQL_STAT 按 EXEC_TIME 倒序 Top 50' },
  { kind: 'SQL_DETAIL', label: 'SQL 明细', source: 'V$LONG_EXEC_SQLS 长时执行 SQL Top 50' },
  { kind: 'INI', label: 'INI 参数', source: 'V$DM_INI（最多 1000 个参数）' },
  { kind: 'INSTANCE_LOG', label: '运行日志', source: 'V$INSTANCE_LOG_HISTORY 最近 200 条' },
  { kind: 'BACKUP', label: '备份', source: 'V$BACKUP_HISTORY 最近 100 条' },
  { kind: 'JOB', label: '作业', source: 'V$JOBS_RUNNING 当前运行作业（仅运行时视图）' },
];

export function DbDeepPanel({ dbId, kind }: { dbId: number; kind: DeepKind }) {
  const meta = DEEP_KINDS.find((k) => k.kind === kind)!;
  const { data, loading, error, reload } = useAsync<DeepSnapshot>(() => deepApi.latest(dbId, kind), [dbId, kind]);
  useRefreshOnTick(reload);

  if (loading && !data) return <div className="card loading-card"><Spinner /> 加载中…</div>;
  if (error && !data) return <ErrorBanner message={error} onRetry={() => void reload(false)} />;
  if (!data) return <EmptyState>暂无数据</EmptyState>;
  if (!data.hasData) return (
    <div className="card w2-card" data-testid={'deep-empty-' + kind}>
      <EmptyState>{data.message || '尚未收到该类型快照（无数据，不显示 0）。'}</EmptyState>
      <div className="form-hint">数据来源：{meta.source}。Agent 默认每 60s 采集一次；若持续无数据请检查 Agent 配置/DB 连接。</div>
    </div>
  );
  const rows = data.rows || [];
  const columns = Array.from(new Set(rows.flatMap((r) => Object.keys(r))));
  return (
    <div className="card w2-card" data-testid={'deep-panel-' + kind}>
      <div className="w2-toolbar">
        <strong>{meta.label}</strong>
        <span className={'w2-chip ' + (data.status === 'OK' ? 'w2-chip-ok' : 'w2-chip-err')}>{data.status}</span>
        <span className="muted small">行数 {data.rowCount ?? rows.length} · 采集时间 {fmtTime(data.collectedAt)}</span>
        <span className="muted small">来源：{meta.source}</span>
      </div>
      {data.status === 'ERROR' && <div className="error-banner" role="alert"><strong>采集失败：</strong>{data.error || '未知错误'}</div>}
      {data.status === 'OK' && rows.length === 0 ? (
        <EmptyState>查询成功，但视图当前没有记录（这是真实空结果，不是 0 假数据）。</EmptyState>
      ) : rows.length > 0 && (
        <div className="table-scroll">
          <table className="table w2-deep-table">
            <thead><tr>{columns.map((c) => <th key={c}>{c}</th>)}</tr></thead>
            <tbody>
              {rows.map((r, i) => (
                <tr key={i}>{columns.map((c) => {
                  const v = r[c];
                  const text = v === null || v === undefined ? '—' : (typeof v === 'object' ? JSON.stringify(v) : String(v));
                  const wide = /SQL_TXT|SQL_TEXT|TXT|DESCRIPTION|PARA_VALUE|DEFAULT_VALUE|ERROR/i.test(c);
                  return <td key={c} className={wide ? 'w2-sql' : ''}>{text}</td>;
                })}</tr>
              ))}
            </tbody>
          </table>
        </div>
      )}
      <div className="form-hint">
        SQL 文本仅作为数据展示（React 文本节点转义，不使用 dangerouslySetInnerHTML）；长文本已由 Agent 截断到安全长度。
        本页仅展示 DM8 实机视图原始列，不推算官方未定义的“健康度”等评分。
      </div>
    </div>
  );
}
