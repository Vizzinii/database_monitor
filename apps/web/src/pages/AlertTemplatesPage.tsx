import React, { useMemo, useState } from 'react';
import { alertPlatformApi, errorMessage } from '../api';
import type { AlertTemplate, AlertTemplateRule, MetricInfo } from '../types';
import { useAsync, ErrorBanner, EmptyState, Modal, ConfirmDialog, Spinner, useToast, SeverityBadge } from '../ui';
import { useRefreshOnTick, useShell, PageTabs } from '../Shell';
import { COMPARE_OPS, SEVERITIES, compareText, fmtTime, metricLabel } from '../format';
import { AlertTabs } from './AlertTabs';

export default function AlertTemplatesPage() {
  const toast = useToast();
  const { markUpdated, can, me } = useShell();
  // W2 二审尾项：模板写操作后端仅超级管理员可用（requireSuperAdmin），非超管不显示写按钮（避免点击后 403）。
  const canManage = can('alert.manage') && !!me.superAdmin;
  const [editing, setEditing] = useState<AlertTemplate | null | undefined>(undefined);
  const [deleting, setDeleting] = useState<AlertTemplate | null>(null);
  const [busy, setBusy] = useState(false);

  const { data, loading, error, reload } = useAsync<{ templates: AlertTemplate[]; catalog: MetricInfo[] }>(async () => {
    const [t, c] = await Promise.all([alertPlatformApi.templates(), apiMetricCatalog()]);
    markUpdated();
    return { templates: t, catalog: c };
  });
  useRefreshOnTick(reload);
  const templates = data?.templates || [];
  const catalog = data?.catalog || [];

  async function toggle(t: AlertTemplate) {
    try {
      await alertPlatformApi.updateTemplate(t.id, { enabled: !t.enabled });
      toast(!t.enabled ? '模板已启用，相关配置规则同步生效' : '模板已停用，其配置生成的活动事件将关闭', 'ok');
      await reload(true);
    } catch (e) { toast(errorMessage(e), 'error'); }
  }
  async function copy(t: AlertTemplate) {
    try {
      const r = await alertPlatformApi.copyTemplate(t.id);
      toast('已复制模板：' + r.name, 'ok');
      await reload(true);
    } catch (e) { toast(errorMessage(e), 'error'); }
  }
  async function doDelete() {
    if (!deleting) return;
    setBusy(true);
    try {
      await alertPlatformApi.deleteTemplate(deleting.id);
      toast('已删除模板 ' + deleting.name, 'ok');
      setDeleting(null);
      await reload(true);
    } catch (e) { toast(errorMessage(e), 'error'); } finally { setBusy(false); }
  }

  return (
    <>
      <AlertTabs active="templates" />
      <div className="content-inner">
        <div className="toolbar">
          <div className="toolbar-title">告警模板（{templates.length}）</div>
          <div className="toolbar-spacer" />
          {canManage && <button type="button" className="btn btn-primary" onClick={() => setEditing(null)} data-testid="template-add-btn">新建模板</button>}
        </div>
        <div className="form-hint" style={{ marginBottom: 10 }}>
          模板是告警阈值规则集合；告警配置把模板绑定到主机 / 数据库 / 进程资源后，系统自动生成对应规则并评估。
          当前版本按<strong>单样本 last</strong> 判定（windowSec 必须为 0、aggFunc 必须为 last）；窗口聚合/复合条件按计划为 P1 增量，未声称支持。
        </div>
        {error && <ErrorBanner message={error} onRetry={() => void reload(false)} />}
        {loading && !data && <div className="card loading-card"><Spinner /> 加载中…</div>}
        {data && (
          <div className="card table-card">
            <div className="table-scroll">
              <table className="table" data-testid="alert-templates-table">
                <thead><tr><th>模板名称</th><th>规则数</th><th>启用</th><th>更新时间</th><th>规则摘要</th><th>操作</th></tr></thead>
                <tbody>
                  {templates.length === 0 && <tr><td colSpan={6}><EmptyState>暂无告警模板，点击右上角“新建模板”。</EmptyState></td></tr>}
                  {templates.map((t) => (
                    <tr key={t.id} data-template-id={t.id}>
                      <td><strong>{t.name}</strong><div className="small muted">{t.description || ''}</div></td>
                      <td>{t.ruleCount ?? (t.rules || []).length}</td>
                      <td>{t.enabled ? <span className="w2-chip w2-chip-ok">启用</span> : <span className="w2-chip w2-chip-muted">停用</span>}</td>
                      <td>{fmtTime(t.updatedAt)}</td>
                      <td className="small">
                        {(t.rules || []).slice(0, 3).map((r) => (
                          <div key={r.id}>{metricLabel(r.metric)} {compareText(r.compareOp, r.thresholdValue)} · 连续{r.consecutiveTimes}次 · {r.severity}</div>
                        ))}
                        {(t.rules || []).length > 3 && <div className="muted">… 另有 {(t.rules || []).length - 3} 条</div>}
                      </td>
                      <td className="ops-cell">
                        {canManage && <button type="button" className="link-btn" onClick={() => setEditing(t)}>编辑</button>}
                        {canManage && <button type="button" className="link-btn" onClick={() => void toggle(t)}>{t.enabled ? '停用' : '启用'}</button>}
                        {canManage && <button type="button" className="link-btn" onClick={() => void copy(t)}>复制</button>}
                        {canManage && <button type="button" className="link-btn link-danger" onClick={() => setDeleting(t)}>删除</button>}
                      </td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
          </div>
        )}
      </div>
      {editing !== undefined && <TemplateDialog template={editing} catalog={catalog}
        onClose={() => setEditing(undefined)} onSaved={async () => { setEditing(undefined); await reload(true); }} />}
      {deleting && <ConfirmDialog title="删除告警模板" message={<>确定删除模板 <strong>{deleting.name}</strong>？被配置引用的模板需先删除配置。</>}
        confirmText="删除" danger busy={busy} onConfirm={() => void doDelete()} onCancel={() => setDeleting(null)} />}
    </>
  );
}

async function apiMetricCatalog(): Promise<MetricInfo[]> {
  const { metricsApi } = await import('../api');
  return metricsApi.catalog();
}

interface RuleDraft {
  id?: number | null;
  metric: string;
  compareOp: string;
  thresholdValue: string;
  consecutiveTimes: string;
  durationSec: string;
  severity: string;
  enabled: boolean;
  description: string;
}

function fromRule(r: AlertTemplateRule): RuleDraft {
  return { id: r.id, metric: r.metric, compareOp: r.compareOp, thresholdValue: String(r.thresholdValue),
    consecutiveTimes: String(r.consecutiveTimes), durationSec: String(r.durationSec || 0),
    severity: r.severity || 'WARN', enabled: r.enabled !== false, description: r.description || '' };
}

function TemplateDialog({ template, catalog, onClose, onSaved }: {
  template: AlertTemplate | null; catalog: MetricInfo[]; onClose: () => void; onSaved: () => Promise<void>;
}) {
  const toast = useToast();
  const editing = template !== null;
  const [name, setName] = useState(template?.name || '');
  const [description, setDescription] = useState(template?.description || '');
  const [enabled, setEnabled] = useState(template ? template.enabled : true);
  const [rules, setRules] = useState<RuleDraft[]>(() => {
    const rs = template?.rules || [];
    return rs.length ? rs.map(fromRule) : [{ metric: '', compareOp: '>', thresholdValue: '', consecutiveTimes: '1',
      durationSec: '0', severity: 'WARN', enabled: true, description: '' }];
  });
  const [busy, setBusy] = useState(false);
  const [err, setErr] = useState<string | null>(null);
  // 模板可绑定 HOST/DB/PROCESS，规则需要按指标族来选；所以下拉列出全部数值指标并带目标类型分组提示
  const numeric = useMemo(() => catalog.filter((m) => m.unit !== 'text' && !m.metric.endsWith('.mode')
    && !m.metric.endsWith('.version') && m.metric !== 'db.instance.open' && m.metric !== 'db.archive.mode'), [catalog]);

  function upd(i: number, patch: Partial<RuleDraft>) {
    setRules((list) => list.map((r, j) => j === i ? { ...r, ...patch } : r));
  }

  async function save() {
    setErr(null);
    if (!name.trim()) { setErr('模板名称必填'); return; }
    if (rules.length === 0) { setErr('至少需要 1 条规则'); return; }
    for (let i = 0; i < rules.length; i++) {
      const r = rules[i];
      if (!r.metric) { setErr('第 ' + (i + 1) + ' 条请选择指标'); return; }
      if (r.thresholdValue.trim() === '' || !Number.isFinite(Number(r.thresholdValue))) { setErr('第 ' + (i + 1) + ' 条阈值必须为数值'); return; }
      if (!/^\d+$/.test(r.consecutiveTimes) || Number(r.consecutiveTimes) < 1) { setErr('第 ' + (i + 1) + ' 条持续次数必须为正整数'); return; }
      if (!/^\d+$/.test(r.durationSec)) { setErr('第 ' + (i + 1) + ' 条持续时间必须为整数秒'); return; }
    }
    setBusy(true);
    try {
      const body = {
        name: name.trim(), description: description.trim(), enabled,
        rules: rules.map((r) => ({ ...(r.id ? { id: r.id } : {}), metric: r.metric, compareOp: r.compareOp, thresholdValue: Number(r.thresholdValue),
          windowSec: 0, aggFunc: 'last', consecutiveTimes: Number(r.consecutiveTimes),
          durationSec: Number(r.durationSec), severity: r.severity, enabled: r.enabled, description: r.description.trim() })),
      };
      if (editing) { await alertPlatformApi.updateTemplate(template!.id, body); toast('模板已更新，相关配置规则已同步', 'ok'); }
      else { await alertPlatformApi.createTemplate(body); toast('告警模板已创建', 'ok'); }
      await onSaved();
    } catch (e) { setErr(errorMessage(e)); } finally { setBusy(false); }
  }

  return (
    <Modal title={editing ? '编辑告警模板 - ' + template!.name : '新建告警模板'} onClose={busy ? () => undefined : onClose}
      width={980} testId="template-dialog" footer={<>
        <button type="button" className="btn" onClick={onClose} disabled={busy}>取消</button>
        <button type="button" className="btn btn-primary" onClick={() => void save()} disabled={busy} data-testid="template-save">{busy ? '保存中…' : '保存'}</button>
      </>}>
      <div className="form-grid">
        <label className="form-label">模板名称<span className="req">*</span></label>
        <input className="input" value={name} onChange={(e) => setName(e.target.value)} data-testid="template-name" />
        <label className="form-label">描述</label>
        <textarea className="input textarea" rows={2} value={description} onChange={(e) => setDescription(e.target.value)} />
        <label className="form-label">启用</label>
        <label className="check-label"><input type="checkbox" checked={enabled} onChange={(e) => setEnabled(e.target.checked)} /><span>启用该模板</span></label>
      </div>
      <div className="w2-toolbar" style={{ marginTop: 12 }}>
        <strong>规则（{rules.length}）</strong>
        <button type="button" className="btn btn-sm" onClick={() => setRules((l) => [...l, { metric: '', compareOp: '>', thresholdValue: '', consecutiveTimes: '1', durationSec: '0', severity: 'WARN', enabled: true, description: '' }])}>+ 添加规则</button>
      </div>
      {rules.map((r, i) => (
        <div className="w2-rule-item" key={i}>
          <div className="form-grid">
            <label className="form-label">指标<span className="req">*</span></label>
            <select className="input" value={r.metric} onChange={(e) => upd(i, { metric: e.target.value })} data-testid={'template-rule-metric-' + i}>
              <option value="">请选择数值指标</option>
              {['HOST', 'DB', 'PROCESS'].map((tt) => (
                <optgroup key={tt} label={tt}>
                  {numeric.filter((m) => m.targetType === tt).map((m) => <option key={m.metric} value={m.metric}>{m.label}（{m.metric}）</option>)}
                </optgroup>
              ))}
            </select>
            <label className="form-label">比较符 / 阈值<span className="req">*</span></label>
            <div style={{ display: 'flex', gap: 6 }}>
              <select className="input" style={{ width: 90 }} value={r.compareOp} onChange={(e) => upd(i, { compareOp: e.target.value })}>
                {COMPARE_OPS.map((o) => <option key={o} value={o}>{o}</option>)}
              </select>
              <input className="input" value={r.thresholdValue} onChange={(e) => upd(i, { thresholdValue: e.target.value })} inputMode="decimal" placeholder="阈值" data-testid={'template-rule-threshold-' + i} />
            </div>
            <label className="form-label">连续次数 / 持续秒</label>
            <div style={{ display: 'flex', gap: 6 }}>
              <input className="input" value={r.consecutiveTimes} onChange={(e) => upd(i, { consecutiveTimes: e.target.value })} inputMode="numeric" />
              <input className="input" value={r.durationSec} onChange={(e) => upd(i, { durationSec: e.target.value })} inputMode="numeric" />
            </div>
            <label className="form-label">级别 / 启用</label>
            <div style={{ display: 'flex', gap: 8, alignItems: 'center' }}>
              <select className="input" style={{ width: 120 }} value={r.severity} onChange={(e) => upd(i, { severity: e.target.value })}>
                {SEVERITIES.map((s) => <option key={s.value} value={s.value}>{s.label}（{s.value}）</option>)}
              </select>
              <label className="check-label"><input type="checkbox" checked={r.enabled} onChange={(e) => upd(i, { enabled: e.target.checked })} /><span>启用</span></label>
              <button type="button" className="link-btn link-danger" onClick={() => setRules((l) => l.filter((_, j) => j !== i))}>移除</button>
            </div>
            <label className="form-label">说明</label>
            <input className="input" value={r.description} onChange={(e) => upd(i, { description: e.target.value })} />
          </div>
          <div className="small muted" style={{ marginTop: 4 }}>
            当前评估方式：last（单样本）· 窗口 0s · 严重级别 <SeverityBadge severity={r.severity} /> · 条件 {compareText(r.compareOp, Number(r.thresholdValue) || 0)}
          </div>
        </div>
      ))}
      <div className="form-hint">规则修改/模板启停会清空对应配置规则的连续计数并保留活动事件；模板停用会关闭其配置生成的活动事件。</div>
      {err && <div className="form-error" role="alert">{err}</div>}
    </Modal>
  );
}
