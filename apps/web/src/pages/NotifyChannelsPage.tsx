import React, { useState } from 'react';
import { errorMessage, notifyApi } from '../api';
import type { NotifyChannel } from '../types';
import { useAsync, ErrorBanner, EmptyState, Modal, ConfirmDialog, Spinner, useToast } from '../ui';
import { useRefreshOnTick, useShell, PageTabs } from '../Shell';
import { fmtTime } from '../format';
import { IconAlert, IconBell } from '../Icons';
import { AlertTabs } from './AlertTabs';

export function NotifyTabs({ active }: { active: 'channels' | 'records' }) {
  return <AlertTabs active={active === 'channels' ? 'notify-channels' : 'notify-records'} />;
}

export default function NotifyChannelsPage() {
  const toast = useToast();
  const { markUpdated, can, me } = useShell();
  // W2 二审尾项：通知渠道写操作/测试发送后端仅超级管理员可用（requireSuperAdmin），非超管不显示写按钮。
  const canManage = can('alert.manage') && !!me.superAdmin;
  const [editing, setEditing] = useState<NotifyChannel | null | undefined>(undefined);
  const [deleting, setDeleting] = useState<NotifyChannel | null>(null);
  const [busy, setBusy] = useState(false);
  const [testingId, setTestingId] = useState<number | null>(null);
  const { data, loading, error, reload } = useAsync<NotifyChannel[]>(async () => {
    const r = await notifyApi.channels(); markUpdated(); return r;
  });
  useRefreshOnTick(reload);
  const channels = data || [];
  async function test(c: NotifyChannel) {
    setTestingId(c.id);
    try { const r = await notifyApi.testChannel(c.id); toast((r.ok ? '发送成功：' : '发送失败：') + (r.message || ''), r.ok ? 'ok' : 'error'); await reload(true); }
    catch (e) { toast(errorMessage(e), 'error'); } finally { setTestingId(null); }
  }
  async function doDelete() {
    if (!deleting) return;
    setBusy(true);
    try { await notifyApi.deleteChannel(deleting.id); toast('已删除通知渠道', 'ok'); setDeleting(null); await reload(true); }
    catch (e) { toast(errorMessage(e), 'error'); } finally { setBusy(false); }
  }
  return (
    <>
      <AlertTabs active="notify-channels" />
      <div className="content-inner">
        <div className="toolbar">
          <div className="toolbar-title">通知渠道（{channels.length}）</div>
          <div className="toolbar-spacer" />
          {canManage && <button type="button" className="btn btn-primary" onClick={() => setEditing(null)} data-testid="channel-add-btn">新建渠道</button>}
        </div>
        <div className="form-hint" style={{ marginBottom: 10 }}>
          支持 SMTP 与 Webhook。含口令/secret 的配置用主密钥（用途 notify-channel）加密落库，GET 只返回掩码，日志/审计/通知记录不出现明文。
          默认禁止内网/回环目标（SSRF 防护）；确认为受信内网通知目标才勾选“允许内网地址”。
          通知为异步 outbox：事件状态转换事务中入队（事件×渠道×转换唯一去重），后台每 5s 发送，失败指数退避重试。
        </div>
        {error && <ErrorBanner message={error} onRetry={() => void reload(false)} />}
        {loading && !data && <div className="card loading-card"><Spinner /> 加载中…</div>}
        {data && (
          <div className="card table-card">
            <div className="table-scroll">
              <table className="table" data-testid="notify-channels-table">
                <thead><tr><th>名称</th><th>类型</th><th>配置（掩码）</th><th>状态</th><th>更新时间</th><th>操作</th></tr></thead>
                <tbody>
                  {channels.length === 0 && <tr><td colSpan={6}><EmptyState>暂无通知渠道。</EmptyState></td></tr>}
                  {channels.map((c) => (
                    <tr key={c.id} data-channel-id={c.id}>
                      <td><strong>{c.name}</strong></td>
                      <td><span className="w2-chip">{c.type}</span></td>
                      <td className="small">
                        {c.type === 'SMTP' ? (<>
                          {c.config.host}:{c.config.port} · TLS {c.config.tls} · 发件人 {c.config.from} · 收件人 {Array.isArray(c.config.recipients) ? c.config.recipients.join(', ') : ''}
                          <div className="w2-notify-note">密码：{c.config.password || '未设置'}</div>
                        </>) : (<>
                          {c.config.urlMasked || c.config.url} · {c.config.method}
                          <div className="w2-notify-note">secret：{c.config.secret || '未设置'} · headers：{Array.isArray(c.config.headerNames) ? c.config.headerNames.join(', ') : '—'}</div>
                        </>)}
                        <div className="w2-notify-note">timeout {c.config.timeoutSec}s · allowPrivate {String(c.config.allowPrivate)}</div>
                      </td>
                      <td>{c.enabled ? <span className="w2-chip w2-chip-ok">启用</span> : <span className="w2-chip w2-chip-muted">停用</span>}</td>
                      <td>{fmtTime(c.updatedAt)}</td>
                      <td className="ops-cell">
                        {canManage && <button type="button" className="link-btn" onClick={() => setEditing(c)}>编辑</button>}
                        {canManage && <button type="button" className="link-btn" disabled={testingId === c.id} onClick={() => void test(c)} data-testid={'channel-test-' + c.id}>{testingId === c.id ? '发送中…' : '测试发送'}</button>}
                        {canManage && <button type="button" className="link-btn link-danger" onClick={() => setDeleting(c)}>删除</button>}
                      </td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
          </div>
        )}
      </div>
      {editing !== undefined && <ChannelDialog channel={editing} onClose={() => setEditing(undefined)}
        onSaved={async () => { setEditing(undefined); await reload(true); }} />}
      {deleting && <ConfirmDialog title="删除通知渠道" message={<>确定删除渠道 <strong>{deleting.name}</strong>？</>}
        confirmText="删除" danger busy={busy} onConfirm={() => void doDelete()} onCancel={() => setDeleting(null)} />}
    </>
  );
}

function ChannelDialog({ channel, onClose, onSaved }: { channel: NotifyChannel | null; onClose: () => void; onSaved: () => Promise<void> }) {
  const toast = useToast();
  const editing = channel !== null;
  const cfg = (channel?.config || {}) as any;
  const [name, setName] = useState(channel?.name || '');
  const [type, setType] = useState(channel?.type || 'SMTP');
  const [enabled, setEnabled] = useState(channel ? channel.enabled : true);
  const [host, setHost] = useState(cfg.host || '');
  const [port, setPort] = useState(String(cfg.port || 25));
  const [tls, setTls] = useState(cfg.tls || 'NONE');
  const [from, setFrom] = useState(cfg.from || '');
  const [username, setUsername] = useState(cfg.username || '');
  const [password, setPassword] = useState('');
  const [recipients, setRecipients] = useState<string>(Array.isArray(cfg.recipients) ? String(cfg.recipients.join(', ')) : '');
  const [url, setUrl] = useState('');
  const [method, setMethod] = useState(cfg.method || 'POST');
  const [headers, setHeaders] = useState('');
  const [secret, setSecret] = useState('');
  const [timeoutSec, setTimeoutSec] = useState(String(cfg.timeoutSec || 10));
  const [allowPrivate, setAllowPrivate] = useState(!!cfg.allowPrivate);
  const [busy, setBusy] = useState(false);
  const [err, setErr] = useState<string | null>(null);
  const testNote = editing ? ('已存密码：' + (cfg.password || '未设置') + '；留空表示保持不变') : '';

  async function save() {
    setErr(null);
    if (!name.trim()) { setErr('渠道名称必填'); return; }
    setBusy(true);
    try {
      let config: any;
      if (type === 'SMTP') {
        config = { host: host.trim(), port: Number(port) || 25, tls, from: from.trim(), username: username.trim(),
          recipients: recipients.split(/[,;\n]/).map((s) => s.trim()).filter(Boolean), timeoutSec: Number(timeoutSec) || 10, allowPrivate };
        if (password) config.password = password;
      } else {
        config = { url: url.trim(), method, secret: secret || undefined, timeoutSec: Number(timeoutSec) || 10, allowPrivate,
          headers: headers.split('\n').map((l) => l.trim()).filter(Boolean).reduce((acc: Record<string, string>, line) => {
            const i = line.indexOf(':'); if (i > 0) acc[line.slice(0, i).trim()] = line.slice(i + 1).trim(); return acc;
          }, {}) };
        if (secret === '') delete config.secret;
      }
      const body = { name: name.trim(), type, enabled, config };
      if (editing) await notifyApi.updateChannel(channel!.id, body); else await notifyApi.createChannel(body);
      toast(editing ? '渠道已更新' : '渠道已创建', 'ok'); await onSaved();
    } catch (e) { setErr(errorMessage(e)); } finally { setBusy(false); }
  }
  return (
    <Modal title={editing ? '编辑通知渠道 - ' + channel!.name : '新建通知渠道'} onClose={busy ? () => undefined : onClose} width={640} testId="channel-dialog"
      footer={<><button type="button" className="btn" onClick={onClose} disabled={busy}>取消</button>
        <button type="button" className="btn btn-primary" onClick={() => void save()} disabled={busy} data-testid="channel-save">{busy ? '保存中…' : '保存'}</button></>}>
      <div className="form-grid">
        <label className="form-label">名称<span className="req">*</span></label>
        <input className="input" value={name} onChange={(e) => setName(e.target.value)} data-testid="channel-name" />
        <label className="form-label">类型<span className="req">*</span></label>
        <select className="input" value={type} onChange={(e) => setType(e.target.value)} data-testid="channel-type">
          <option value="SMTP">SMTP 邮件</option><option value="WEBHOOK">Webhook</option></select>
        <label className="form-label">启用</label>
        <label className="check-label"><input type="checkbox" checked={enabled} onChange={(e) => setEnabled(e.target.checked)} /><span>启用该渠道</span></label>
        {type === 'SMTP' ? (<>
          <label className="form-label">SMTP 主机 / 端口<span className="req">*</span></label>
          <div style={{ display: 'flex', gap: 6 }}><input className="input" value={host} onChange={(e) => setHost(e.target.value)} placeholder="127.0.0.1" data-testid="smtp-host" />
            <input className="input" style={{ width: 90 }} value={port} onChange={(e) => setPort(e.target.value)} inputMode="numeric" /></div>
          <label className="form-label">TLS 方式</label>
          <select className="input" value={tls} onChange={(e) => setTls(e.target.value)}><option value="NONE">NONE</option><option value="STARTTLS">STARTTLS</option><option value="SSL">SSL</option></select>
          <label className="form-label">发件人 from<span className="req">*</span></label>
          <input className="input" value={from} onChange={(e) => setFrom(e.target.value)} placeholder="alerts@example.com" />
          <label className="form-label">账号 / 口令</label>
          <div style={{ display: 'flex', gap: 6 }}><input className="input" value={username} onChange={(e) => setUsername(e.target.value)} placeholder="可选（AUTH LOGIN）" />
            <input className="input" type="password" value={password} onChange={(e) => setPassword(e.target.value)} placeholder="留空不改" autoComplete="new-password" /></div>
          <label className="form-label">收件人（逗号分隔）<span className="req">*</span></label>
          <input className="input" value={recipients} onChange={(e) => setRecipients(e.target.value)} placeholder="ops@example.com, dba@example.com" data-testid="smtp-recipients" />
        </>) : (<>
          <label className="form-label">Webhook URL<span className="req">*</span></label>
          <input className="input" value={url} onChange={(e) => setUrl(e.target.value)} placeholder={editing ? ('已存：' + (cfg.urlMasked || '（不回显完整地址）')) : 'https://example.com/hook'} data-testid="webhook-url" />
          <label className="form-label">方法</label>
          <select className="input" value={method} onChange={(e) => setMethod(e.target.value)}><option value="POST">POST</option><option value="PUT">PUT</option><option value="PATCH">PATCH</option></select>
          <label className="form-label">Secret（HMAC-SHA256 签名）</label>
          <input className="input" type="password" value={secret} onChange={(e) => setSecret(e.target.value)} placeholder={editing ? '留空保持不变' : '可选'} autoComplete="new-password" />
          <label className="form-label">Headers（每行 Key: Value）</label>
          <textarea className="input textarea" rows={2} value={headers} onChange={(e) => setHeaders(e.target.value)}
            placeholder={editing ? ('留空保持不变（已存 header 名：' + ((cfg.headerNames || []).join(', ') || '无') + '）') : '每行一个，如 X-Token: abc'} data-testid="webhook-headers" />
        </>)}
        <label className="form-label">超时秒数</label>
        <input className="input" value={timeoutSec} onChange={(e) => setTimeoutSec(e.target.value)} inputMode="numeric" />
        <label className="form-label">内网目标</label>
        <label className="check-label"><input type="checkbox" checked={allowPrivate} onChange={(e) => setAllowPrivate(e.target.checked)} /><span>允许内网/回环地址（SSRF 防护例外，确认是受信目标才勾选）</span></label>
      </div>
      {testNote && <div className="form-hint">{testNote}</div>}
      <div className="form-hint">保存后可在列表使用“测试发送”。测试发送会写一条通知记录（transition=TEST）。</div>
      {err && <div className="form-error" role="alert">{err}</div>}
    </Modal>
  );
}
