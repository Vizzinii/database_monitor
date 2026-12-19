import React, { useEffect, useMemo, useState } from 'react';
import { api, alertPlatformApi, errorMessage, itemsOf, notifyApi } from '../api';
import type { AlertConfig, AlertTemplate, NotifyChannel, DbInstance, Host, ProcessDef } from '../types';
import { useAsync, ErrorBanner, EmptyState, Modal, ConfirmDialog, Spinner, useToast } from '../ui';
import { useRefreshOnTick, useShell } from '../Shell';
import { fmtTime } from '../format';
import { AlertTabs } from './AlertTabs';

interface Targets { hosts: Host[]; dbs: DbInstance[]; processes: ProcessDef[]; }

async function loadTargets(): Promise<Targets> {
  const [h, d, p] = await Promise.all([
    api<{ items: Host[] }>('/api/hosts').catch(() => ({ items: [] as Host[] })),
    api<{ items: DbInstance[] }>('/api/db-instances').catch(() => ({ items: [] as DbInstance[] })),
    api<{ items: ProcessDef[] }>('/api/processes').catch(() => ({ items: [] as ProcessDef[] })),
  ]);
  return { hosts: h.items || [], dbs: d.items || [], processes: p.items || [] };
}

export default function AlertConfigsPage() {
  const toast = useToast();
  const { markUpdated, can } = useShell();
  const canManage = can('alert.manage');
  const [editing, setEditing] = useState<AlertConfig | null | undefined>(undefined);
  const [deleting, setDeleting] = useState<AlertConfig | null>(null);
  const [busy, setBusy] = useState(false);
  const { data, loading, error, reload } = useAsync<{ configs: AlertConfig[]; templates: AlertTemplate[]; channels: NotifyChannel[]; targets: Targets }>(async () => {
    const [c, t, ch, targets] = await Promise.all([alertPlatformApi.configs(), alertPlatformApi.templates(), notifyApi.channels(), loadTargets()]);
    markUpdated();
    return { configs: c, templates: t, channels: ch, targets };
  });
  useRefreshOnTick(reload);
  const configs = data?.configs || [];

  async function toggle(c: AlertConfig) {
    try {
      await alertPlatformApi.updateConfig(c.id, { enabled: !c.enabled });
      toast(!c.enabled ? '配置已启用并同步生成规则' : '配置已停用，活动事件关闭', 'ok');
      await reload(true);
    } catch (e) { toast(errorMessage(e), 'error'); }
  }
  async function doDelete() {
    if (!deleting) return;
    setBusy(true);
    try {
      await alertPlatformApi.deleteConfig(deleting.id);
      toast('已删除告警配置 ' + deleting.name, 'ok');
      setDeleting(null); await reload(true);
    } catch (e) { toast(errorMessage(e), 'error'); } finally { setBusy(false); }
  }
  const tgtName = (type: string, id: number) => type === 'HOST'
    ? (data?.targets.hosts.find((h) => h.id === id)?.name || '主机 #' + id)
    : type === 'DB' ? (data?.targets.dbs.find((d) => d.id === id)?.name || '数据库 #' + id)
    : (data?.targets.processes.find((p) => p.id === id)?.name || '进程 #' + id);

  return (
    <>
      <AlertTabs active="configs" />
      <div className="content-inner">
        <div className="toolbar">
          <div className="toolbar-title">告警配置（{configs.length}）</div>
          <div className="toolbar-spacer" />
          {canManage && <button type="button" className="btn btn-primary" onClick={() => setEditing(null)} data-testid="config-add-btn">新建配置</button>}
        </div>
        <div className="form-hint" style={{ marginBottom: 10 }}>
          告警配置 = 选择告警模板（条件集合）+ 绑定到具体 HOST / DB / PROCESS 资源 + 可选通知渠道。
          启用后系统自动生成/同步规则（来源为“配置”，在规则页只读）；历史独立规则仍可继续使用。静默只抑制通知，不阻止事件生成。
        </div>
        {error && <ErrorBanner message={error} onRetry={() => void reload(false)} />}
        {loading && !data && <div className="card loading-card"><Spinner /> 加载中…</div>}
        {data && (
          <div className="card table-card">
            <div className="table-scroll">
              <table className="table" data-testid="alert-configs-table">
                <thead><tr><th>配置名称</th><th>模板</th><th>目标对象</th><th>状态</th><th>生成规则</th><th>通知渠道</th><th>更新时间</th><th>操作</th></tr></thead>
                <tbody>
                  {configs.length === 0 && <tr><td colSpan={8}><EmptyState>暂无告警配置。先创建告警模板，再点击右上角“新建配置”。</EmptyState></td></tr>}
                  {configs.map((c) => (
                    <tr key={c.id} data-config-id={c.id}>
                      <td><strong>{c.name}</strong><div className="small muted">{c.description || ''}</div></td>
                      <td>{c.templateName || '#' + c.templateId}</td>
                      <td><span className="w2-chip">{c.targetType}</span> {c.targetName || tgtName(c.targetType, c.targetId)} <span className="muted small">#{c.targetId}</span></td>
                      <td>{c.enabled ? <span className="w2-chip w2-chip-ok">启用</span> : <span className="w2-chip w2-chip-muted">停用</span>}</td>
                      <td>{c.generatedRuleCount ?? 0}</td>
                      <td className="small">{(c.channelIds || []).length === 0 ? '—' : (c.channelIds || []).map((id) => data.channels.find((x) => x.id === id)?.name || '#' + id).join('、')}</td>
                      <td>{fmtTime(c.updatedAt)}</td>
                      <td className="ops-cell">
                        {canManage && <button type="button" className="link-btn" onClick={() => setEditing(c)}>编辑</button>}
                        {canManage && <button type="button" className="link-btn" onClick={() => void toggle(c)}>{c.enabled ? '停用' : '启用'}</button>}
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
      {editing !== undefined && data && <ConfigDialog config={editing} templates={data.templates} channels={data.channels}
        targets={data.targets} onClose={() => setEditing(undefined)} onSaved={async () => { setEditing(undefined); await reload(true); }} />}
      {deleting && <ConfirmDialog title="删除告警配置" message={<>确定删除 <strong>{deleting.name}</strong>？其生成规则将停用，活动事件关闭，历史事件保留。</>}
        confirmText="删除" danger busy={busy} onConfirm={() => void doDelete()} onCancel={() => setDeleting(null)} />}
    </>
  );
}

function ConfigDialog({ config, templates, channels, targets, onClose, onSaved }: {
  config: AlertConfig | null; templates: AlertTemplate[]; channels: NotifyChannel[]; targets: Targets;
  onClose: () => void; onSaved: () => Promise<void>;
}) {
  const toast = useToast();
  const editing = config !== null;
  const [name, setName] = useState(config?.name || '');
  const [description, setDescription] = useState(config?.description || '');
  const [templateId, setTemplateId] = useState<string>(config ? String(config.templateId) : (templates[0] ? String(templates[0].id) : ''));
  const [targetType, setTargetType] = useState(config?.targetType || 'HOST');
  const [targetId, setTargetId] = useState<string>(config ? String(config.targetId) : '');
  const [enabled, setEnabled] = useState(config ? config.enabled : true);
  const [channelIds, setChannelIds] = useState<number[]>(config?.channelIds || []);
  const [busy, setBusy] = useState(false);
  const [err, setErr] = useState<string | null>(null);

  const options = useMemo(() => targetType === 'HOST'
    ? targets.hosts.map((h) => ({ id: h.id, name: h.name + '（' + h.status + '）' }))
    : targetType === 'DB' ? targets.dbs.map((d) => ({ id: d.id, name: d.name + '（' + d.status + '）' }))
    : targets.processes.map((p) => ({ id: p.id, name: p.name + '（' + (p.hostName || '主机 #' + p.hostId) + '）' })), [targetType, targets]);
  useEffect(() => { setTargetId((cur) => options.some((o) => String(o.id) === cur) ? cur : (options[0] ? String(options[0].id) : '')); }, [options]);

  async function save() {
    setErr(null);
    if (!name.trim()) { setErr('配置名称必填'); return; }
    if (!templateId) { setErr('请选择告警模板'); return; }
    if (!targetId) { setErr('请选择目标对象'); return; }
    setBusy(true);
    try {
      const body = { name: name.trim(), description: description.trim(), templateId: Number(templateId), targetType,
        targetId: Number(targetId), enabled, channelIds };
      if (editing) { await alertPlatformApi.updateConfig(config!.id, body); toast('告警配置已更新', 'ok'); }
      else { await alertPlatformApi.createConfig(body); toast('告警配置已创建并生成规则', 'ok'); }
      await onSaved();
    } catch (e) { setErr(errorMessage(e)); } finally { setBusy(false); }
  }
  const selectedTemplate = templates.find((t) => String(t.id) === templateId);
  return (
    <Modal title={editing ? '编辑告警配置 - ' + config!.name : '新建告警配置'} onClose={busy ? () => undefined : onClose}
      width={760} testId="config-dialog" footer={<>
        <button type="button" className="btn" onClick={onClose} disabled={busy}>取消</button>
        <button type="button" className="btn btn-primary" onClick={() => void save()} disabled={busy} data-testid="config-save">{busy ? '保存中…' : '保存'}</button>
      </>}>
      <div className="form-grid">
        <label className="form-label">配置名称<span className="req">*</span></label>
        <input className="input" value={name} onChange={(e) => setName(e.target.value)} data-testid="config-name" />
        <label className="form-label">描述</label>
        <input className="input" value={description} onChange={(e) => setDescription(e.target.value)} />
        <label className="form-label">告警模板<span className="req">*</span></label>
        <select className="input" value={templateId} onChange={(e) => setTemplateId(e.target.value)} data-testid="config-template">
          <option value="">请选择模板</option>
          {templates.map((t) => <option key={t.id} value={t.id}>{t.name}（{t.ruleCount ?? (t.rules || []).length} 条规则{t.enabled ? '' : '，已停用'}）</option>)}
        </select>
        <label className="form-label">目标类型<span className="req">*</span></label>
        <select className="input" value={targetType} onChange={(e) => setTargetType(e.target.value)} data-testid="config-target-type">
          <option value="HOST">主机（HOST）</option><option value="DB">数据库（DB）</option><option value="PROCESS">进程（PROCESS）</option>
        </select>
        <label className="form-label">目标对象<span className="req">*</span></label>
        <select className="input" value={targetId} onChange={(e) => setTargetId(e.target.value)} data-testid="config-target">
          <option value="">请选择对象</option>
          {options.map((o) => <option key={o.id} value={o.id}>{o.name}</option>)}
        </select>
        <label className="form-label">启用 / 通知渠道</label>
        <div>
          <label className="check-label" style={{ marginBottom: 6 }}><input type="checkbox" checked={enabled} onChange={(e) => setEnabled(e.target.checked)} data-testid="config-enabled" /><span>启用该配置</span></label>
          {channels.length === 0 ? <div className="w2-notify-note">暂无通知渠道；可先到“告警 / 通知渠道”创建。</div> : (
            <div style={{ display: 'flex', flexWrap: 'wrap', gap: 8 }}>
              {channels.map((c) => <label className="check-label" key={c.id}><input type="checkbox" checked={channelIds.includes(c.id)}
                onChange={(e) => setChannelIds((l) => e.target.checked ? [...new Set([...l, c.id])] : l.filter((x) => x !== c.id))} /><span>{c.name}（{c.type}{c.enabled ? '' : ' 停用'}）</span></label>)}
            </div>
          )}
        </div>
      </div>
      {selectedTemplate && (
        <div className="form-hint">
          模板规则：{(selectedTemplate.rules || []).map((r) => r.metric + ' ' + r.compareOp + ' ' + r.thresholdValue).join('；') || '—'}
          <br />仅与所选目标类型匹配的启用规则会生成规则。
        </div>
      )}
      {err && <div className="form-error" role="alert">{err}</div>}
    </Modal>
  );
}
