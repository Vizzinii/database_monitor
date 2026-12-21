import React, { useMemo, useState } from 'react';
import { api, errorMessage } from '../api';
import type { AlertRule, MetricInfo } from '../types';
import { useAsync, ErrorBanner, EmptyState, Modal, ConfirmDialog, Spinner, useToast, SeverityBadge } from '../ui';
import { useRefreshOnTick, useShell, PageTabs } from '../Shell';
import { compareText, fmtTime, metricLabel, COMPARE_OPS, SEVERITIES } from '../format';
import { IconAlert, IconBell, IconEdit, IconPlus, IconTrash } from '../Icons';
import { AlertTabs } from './AlertTabs';

export default function AlertRulesPage() {
  const toast = useToast();
  const { markUpdated, can, me } = useShell();
  const canManage = can('alert.manage');
  // R1.1：独立规则全域生效，后端只允许超级管理员新建/修改/删除；配置生成规则原本就只读。
  const canManageIndependent = canManage && !!me.superAdmin;
  const [editing, setEditing] = useState<AlertRule | null | undefined>(undefined);
  const [deleting, setDeleting] = useState<AlertRule | null>(null);
  const [busy, setBusy] = useState(false);

  const { data, loading, error, reload } = useAsync<{ rules: AlertRule[]; catalog: MetricInfo[] }>(async () => {
    const [r, c] = await Promise.all([
      api<{ items: AlertRule[] }>('/api/alert-rules'),
      api<{ items: MetricInfo[] }>('/api/metric-catalog'),
    ]);
    markUpdated();
    return { rules: r.items || [], catalog: c.items || [] };
  });
  useRefreshOnTick(reload);

  const rules = data?.rules || [];
  const catalog = data?.catalog || [];

  async function toggle(r: AlertRule) {
    try {
      await api(`/api/alert-rules/${r.id}`, { method: 'PUT', body: { enabled: !r.enabled } });
      toast(!r.enabled ? `已启用规则“${r.name}”` : `已停用规则“${r.name}”（活动事件随之关闭）`, 'ok');
      await reload(true);
    } catch (e) {
      toast(errorMessage(e), 'error');
    }
  }

  async function doDelete() {
    if (!deleting) return;
    setBusy(true);
    try {
      await api(`/api/alert-rules/${deleting.id}`, { method: 'DELETE' });
      toast(`已删除规则“${deleting.name}”`, 'ok');
      setDeleting(null);
      await reload(true);
    } catch (e) {
      toast(errorMessage(e), 'error');
    } finally {
      setBusy(false);
    }
  }

  return (
    <>
      <AlertTabs active="rules" />
      <div className="content-inner">
        <div className="toolbar">
          <div className="toolbar-title">告警规则（{rules.length}）</div>
          <div className="toolbar-spacer" />
          {canManageIndependent && <button type="button" className="btn btn-primary" onClick={() => setEditing(null)} data-testid="rule-add-btn"><IconPlus size={14} /> 添加规则</button>}
        </div>
        <div className="form-hint" style={{ marginBottom: 10 }}>
          规则只针对<strong>已采数值指标</strong>：指标 + 比较符 + 阈值 + 持续次数（+持续时间）+ 级别。每次收到 Agent 的 OK 样本即评估一次（60s 主机 / 30–60s 数据库等，取决于采集频率）；
          规则与采集配置分层存储在 <code>ALERT_RULE</code> / <code>COLLECT_CONFIG</code>。
        </div>
        {error && <ErrorBanner message={error} onRetry={() => void reload(false)} />}
        {loading && !data && <div className="card loading-card"><Spinner /> 加载中…</div>}
        {data && (
          <div className="card table-card">
            <div className="table-scroll">
              <table className="table rules-table" data-testid="alert-rules-table">
                <thead>
                  <tr>
                    <th style={{ minWidth: 150 }}>规则名称</th>
                    <th style={{ minWidth: 76 }}>目标类型</th>
                    <th style={{ minWidth: 190 }}>指标</th>
                    <th style={{ minWidth: 110 }}>条件</th>
                    <th style={{ minWidth: 78 }}>持续次数</th>
                    <th style={{ minWidth: 88 }}>持续时间</th>
                    <th style={{ minWidth: 64 }}>级别</th>
                    <th style={{ minWidth: 60 }}>启用</th>
                    <th style={{ minWidth: 200 }}>描述</th>
                    <th style={{ minWidth: 150 }}>更新时间</th>
                    <th style={{ minWidth: 150 }}>操作</th>
                  </tr>
                </thead>
                <tbody>
                  {rules.length === 0 && (
                    <tr><td colSpan={11}><EmptyState>暂无告警规则，点击右上角“添加规则”创建（例如：主机 CPU使用率 &gt; 80 连续 3 次，严重）</EmptyState></td></tr>
                  )}
                  {rules.map((r) => (
                    <tr key={r.id} data-rule-id={r.id} data-rule-enabled={r.enabled ? '1' : '0'}>
                      <td><strong>{r.name}</strong></td>
                      <td><span className={`type-tag ${r.targetType === 'DB' ? 'type-db' : 'type-host'}`}>{r.targetType === 'DB' ? '数据库' : r.targetType === 'PROCESS' ? '进程' : '主机'}</span></td>
                      <td><div>{metricLabel(r.metric)}</div><div className="mono small muted">{r.metric}</div>
                        {r.configId ? <span className="w2-chip">配置 #{r.configId}（只读）</span> : <span className="w2-chip w2-chip-muted">独立规则</span>}
                      </td>
                      <td className="mono">{compareText(r.compareOp, r.thresholdValue)}</td>
                      <td>{r.consecutiveTimes}</td>
                      <td>{r.durationSec > 0 ? `${r.durationSec}s` : '—'}</td>
                      <td><SeverityBadge severity={r.severity} /></td>
                      <td>{r.enabled ? <span className="sample-ok">启用</span> : <span className="muted">停用</span>}</td>
                      <td className="small">{r.description || '—'}</td>
                      <td>{fmtTime(r.updatedAt)}</td>
                      <td className="ops-cell">
                        {canManageIndependent && !r.configId && <button type="button" className="link-btn" onClick={() => setEditing(r)}><IconEdit size={13} /> 编辑</button>}
                        {canManageIndependent && !r.configId && <button type="button" className="link-btn" onClick={() => void toggle(r)}>{r.enabled ? '停用' : '启用'}</button>}
                        {canManageIndependent && !r.configId && <button type="button" className="link-btn link-danger" onClick={() => setDeleting(r)}><IconTrash size={13} /> 删除</button>}
                        {r.configId && <span className="muted small">由告警配置管理</span>}
                        {!r.configId && !canManageIndependent && <span className="muted small">{canManage ? '独立规则仅超级管理员可管理' : '只读（缺少 alert.manage）'}</span>}
                      </td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
            <div className="table-foot-note">
              修改规则（阈值/比较符/指标/持续次数/持续时间）会清空该规则的连续命中计数；已有的活动事件保留，下一次 OK 样本按新定义决定继续命中（更新同一事件）或恢复（RESOLVED）。
              停用/删除规则会关闭其活动事件并保留历史事件。
            </div>
          </div>
        )}
      </div>
      {editing !== undefined && (
        <RuleDialog rule={editing} catalog={catalog} onClose={() => setEditing(undefined)}
          onSaved={async () => { setEditing(undefined); await reload(true); }} />
      )}
      {deleting && (
        <ConfirmDialog title="删除告警规则" message={<>确定删除规则 <strong>{deleting.name}</strong> 吗？其活动事件将被关闭（历史事件保留）。</>}
          confirmText="删除" danger busy={busy} onConfirm={() => void doDelete()} onCancel={() => setDeleting(null)} />
      )}
    </>
  );
}

function RuleDialog({ rule, catalog, onClose, onSaved }: { rule: AlertRule | null; catalog: MetricInfo[]; onClose: () => void; onSaved: () => Promise<void> }) {
  const toast = useToast();
  const editing = rule !== null;
  const [name, setName] = useState(rule?.name || '');
  const [targetType, setTargetType] = useState(rule?.targetType || 'HOST');
  const [metric, setMetric] = useState(rule?.metric || '');
  const [compareOp, setCompareOp] = useState(rule?.compareOp || '>');
  const [threshold, setThreshold] = useState(rule ? String(rule.thresholdValue) : '');
  const [consecutiveTimes, setConsecutiveTimes] = useState(rule ? String(rule.consecutiveTimes) : '3');
  const [durationSec, setDurationSec] = useState(rule ? String(rule.durationSec) : '0');
  const [severity, setSeverity] = useState(rule?.severity || 'WARN');
  const [enabled, setEnabled] = useState(rule ? rule.enabled : true);
  const [description, setDescription] = useState(rule?.description || '');
  const [busy, setBusy] = useState(false);
  const [err, setErr] = useState<string | null>(null);

  const options = useMemo(() => catalog.filter((m) => m.targetType === targetType && m.unit !== 'text'), [catalog, targetType]);

  function onTargetChange(t: string) {
    setTargetType(t);
    const first = catalog.find((m) => m.targetType === t && m.unit !== 'text');
    setMetric(first ? first.metric : '');
  }

  async function save() {
    setErr(null);
    if (!name.trim()) { setErr('规则名称必填'); return; }
    if (!metric) { setErr('请选择指标'); return; }
    if (threshold.trim() === '' || !Number.isFinite(Number(threshold))) { setErr('阈值必须为数值'); return; }
    if (!/^\d+$/.test(consecutiveTimes) || Number(consecutiveTimes) < 1 || Number(consecutiveTimes) > 1000) { setErr('持续次数必须为 1–1000 的整数'); return; }
    if (!/^\d+$/.test(durationSec) || Number(durationSec) < 0 || Number(durationSec) > 86400) { setErr('持续时间（秒）必须为 0–86400 的整数（0 表示不要求持续时间）'); return; }
    setBusy(true);
    try {
      const body = {
        name: name.trim(), targetType, metric, compareOp, thresholdValue: Number(threshold),
        consecutiveTimes: Number(consecutiveTimes), durationSec: Number(durationSec), severity, enabled,
        description: description.trim(),
      };
      if (editing) {
        await api(`/api/alert-rules/${rule!.id}`, { method: 'PUT', body });
        toast('规则已更新（连续命中计数已清零）', 'ok');
      } else {
        await api('/api/alert-rules', { method: 'POST', body });
        toast('告警规则已创建', 'ok');
      }
      await onSaved();
    } catch (e) {
      setErr(errorMessage(e));
    } finally {
      setBusy(false);
    }
  }

  return (
    <Modal title={editing ? `编辑规则 - ${rule!.name}` : '添加告警规则'} onClose={busy ? () => undefined : onClose} width={680} testId="rule-dialog"
      footer={<>
        <button type="button" className="btn" onClick={onClose} disabled={busy}>取消</button>
        <button type="button" className="btn btn-primary" onClick={() => void save()} disabled={busy} data-testid="rule-save">{busy ? '保存中…' : '保存'}</button>
      </>}>
      <div className="form-grid">
        <label className="form-label">规则名称<span className="req">*</span></label>
        <input className="input" name="name" value={name} onChange={(e) => setName(e.target.value)} placeholder="如：主机 CPU 持续过高" data-testid="rule-name" />
        <label className="form-label">目标类型<span className="req">*</span></label>
        <select className="input" name="targetType" value={targetType} onChange={(e) => onTargetChange(e.target.value)} data-testid="rule-target-type">
          <option value="HOST">主机（HOST）</option>
          <option value="DB">数据库（DB）</option>
        </select>
        <label className="form-label">指标<span className="req">*</span></label>
        <select className="input" name="metric" value={metric} onChange={(e) => setMetric(e.target.value)} data-testid="rule-metric">
          <option value="">请选择指标</option>
          {options.map((m) => <option key={m.metric} value={m.metric}>{m.label}（{m.metric}）{m.unit ? ` · ${m.unit}` : ''}</option>)}
        </select>
        <label className="form-label">比较符<span className="req">*</span></label>
        <select className="input" name="compareOp" value={compareOp} onChange={(e) => setCompareOp(e.target.value)} data-testid="rule-compare-op">
          {COMPARE_OPS.map((op) => <option key={op} value={op}>{op}</option>)}
        </select>
        <label className="form-label">阈值<span className="req">*</span></label>
        <input className="input" name="thresholdValue" value={threshold} onChange={(e) => setThreshold(e.target.value)} inputMode="decimal" placeholder="如 80" data-testid="rule-threshold" />
        <label className="form-label">持续次数<span className="req">*</span></label>
        <input className="input" name="consecutiveTimes" value={consecutiveTimes} onChange={(e) => setConsecutiveTimes(e.target.value)} inputMode="numeric" data-testid="rule-consecutive" />
        <label className="form-label">持续时间（秒）</label>
        <input className="input" name="durationSec" value={durationSec} onChange={(e) => setDurationSec(e.target.value)} inputMode="numeric" data-testid="rule-duration" />
        <label className="form-label">严重级别<span className="req">*</span></label>
        <select className="input" name="severity" value={severity} onChange={(e) => setSeverity(e.target.value)} data-testid="rule-severity">
          {SEVERITIES.map((s) => <option key={s.value} value={s.value}>{s.label}（{s.value}）</option>)}
        </select>
        <label className="form-label">启用</label>
        <label className="check-label"><input type="checkbox" checked={enabled} onChange={(e) => setEnabled(e.target.checked)} name="enabled" data-testid="rule-enabled" /><span>启用该规则</span></label>
        <label className="form-label">描述</label>
        <textarea className="input textarea" name="description" value={description} onChange={(e) => setDescription(e.target.value)} rows={2} placeholder="可选说明" />
      </div>
      <div className="form-hint">
        持续次数 N：第 1…N-1 次命中只计数不报警，第 N 次命中（且自首次命中起的持续时间 ≥ 持续时间）创建一条 ACTIVE 事件；
        持续时间为 0 表示不要求持续时间。活动期间重复命中合并到同一事件；正常非命中样本自动 RESOLVED。
        采集失败（ERROR）/无数据（NO_DATA）不推进计数、不新建也不消警。连续计数持久化在 ALERT_STATE，平台重启不丢。
      </div>
      {err && <div className="form-error" role="alert">{err}</div>}
    </Modal>
  );
}
