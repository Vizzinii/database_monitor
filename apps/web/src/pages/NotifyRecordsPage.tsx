import React, { useState } from 'react';
import { errorMessage, notifyApi } from '../api';
import type { NotifyRecord } from '../types';
import { useAsync, ErrorBanner, EmptyState, Spinner, useToast } from '../ui';
import { useRefreshOnTick, useShell } from '../Shell';
import { fmtTime } from '../format';
import { NotifyTabs } from './NotifyChannelsPage';
import { AlertTabs } from './AlertTabs';

export default function NotifyRecordsPage() {
  const toast = useToast();
  const { markUpdated, can } = useShell();
  const canManage = can('alert.manage');
  const [status, setStatus] = useState('');
  const [busyId, setBusyId] = useState<number | null>(null);
  const { data, loading, error, reload } = useAsync<NotifyRecord[]>(async () => {
    const r = await notifyApi.records({ status: status || undefined, limit: 200 }); markUpdated(); return r;
  }, [status]);
  useRefreshOnTick(reload);
  const records = data || [];
  async function retry(r: NotifyRecord) {
    setBusyId(r.id);
    try { await notifyApi.retryRecord(r.id); toast('已重置为待发送并纳入下一轮发送', 'ok'); await reload(true); }
    catch (e) { toast(errorMessage(e), 'error'); } finally { setBusyId(null); }
  }
  return (
    <>
      <AlertTabs active="notify-records" />
      <div className="content-inner">
        <div className="toolbar">
          <div className="toolbar-title">通知记录（{records.length}）</div>
          <div className="filter-group">
            {[{ v: '', l: '全部' }, { v: 'PENDING', l: '待发送' }, { v: 'SENDING', l: '发送中' }, { v: 'SENT', l: '已发送' }, { v: 'FAILED', l: '最终失败' }].map((o) => (
              <button key={o.v} type="button" className={'chip' + (status === o.v ? ' chip-active' : '')} onClick={() => setStatus(o.v)}>{o.l}</button>
            ))}
          </div>
          <div className="toolbar-spacer" />
        </div>
        <div className="form-hint" style={{ marginBottom: 10 }}>
          状态：PENDING → SENDING → SENT / FAILED；失败按 attempts 指数退避（notify_retry_base_sec），达到 notify_max_attempts 后为最终 FAILED，可点“重试”重置。
          记录按 事件×渠道×状态转换 唯一去重（DEDUP_KEY），重启后续发 PENDING/到期记录。
        </div>
        {error && <ErrorBanner message={error} onRetry={() => void reload(false)} />}
        {loading && !data && <div className="card loading-card"><Spinner /> 加载中…</div>}
        {data && (
          <div className="card table-card">
            <div className="table-scroll">
              <table className="table" data-testid="notify-records-table">
                <thead><tr><th>ID</th><th>事件</th><th>渠道</th><th>转换</th><th>状态</th><th>尝试</th><th>下次尝试</th><th>发送时间</th><th>耗时</th><th>最后错误</th><th>操作</th></tr></thead>
                <tbody>
                  {records.length === 0 && <tr><td colSpan={11}><EmptyState>暂无通知记录。</EmptyState></td></tr>}
                  {records.map((r) => (
                    <tr key={r.id} data-record-id={r.id} data-record-status={r.status}>
                      <td>{r.id}</td><td>{r.eventId ?? '—'}</td><td>#{r.channelId}</td>
                      <td><span className="w2-chip">{r.transition}</span></td>
                      <td><span className={'w2-chip ' + (r.status === 'SENT' ? 'w2-chip-ok' : r.status === 'FAILED' ? 'w2-chip-err' : 'w2-chip-warn')}>{r.status}</span></td>
                      <td>{r.attempts}</td><td>{fmtTime(r.nextAttemptAt)}</td><td>{fmtTime(r.sentAt)}</td><td>{r.durationMs == null ? '—' : r.durationMs + 'ms'}</td>
                      <td className="small err-text" style={{ maxWidth: 280, wordBreak: 'break-all' }}>{r.lastError || '—'}</td>
                      <td>{canManage && r.status !== 'SENT' && <button type="button" className="link-btn" disabled={busyId === r.id} onClick={() => void retry(r)}>重试</button>}</td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
          </div>
        )}
      </div>
    </>
  );
}
