import React, { useMemo, useState } from 'react';
import { api, errorMessage } from '../api';
import type { SystemConfigItem } from '../types';
import { useAsync, ErrorBanner, EmptyState, Modal, Spinner, useToast } from '../ui';
import { useRefreshOnTick, useShell } from '../Shell';
import { fmtTime } from '../format';
import { IconSearch } from '../Icons';
import { SystemTabs } from './SystemTabs';

/** 系统管理 → 系统配置最小页（对齐 W0-A 03-system-config-servicekey.png 的列：配置项 / 属性值 / 默认值 / 描述）。 */
export default function SystemConfigPage() {
  const toast = useToast();
  const { markUpdated, reloadConfig, me } = useShell();
  const [q, setQ] = useState('');
  const [editing, setEditing] = useState<SystemConfigItem | null>(null);
  const [savedKey, setSavedKey] = useState<string | null>(null);

  const { data, loading, error, reload } = useAsync<SystemConfigItem[]>(async () => {
    const r = await api<{ items: SystemConfigItem[] }>('/api/system-config');
    markUpdated();
    return r.items || [];
  });
  useRefreshOnTick(reload);

  const items = data || [];
  const filtered = useMemo(() => items.filter((c) => {
    if (!q.trim()) return true;
    const n = q.trim().toLowerCase();
    return c.configKey.toLowerCase().includes(n) || (c.description || '').toLowerCase().includes(n) || c.group.toLowerCase().includes(n);
  }), [items, q]);
  const groups = useMemo(() => {
    const g: { name: string; rows: SystemConfigItem[] }[] = [];
    for (const it of filtered) {
      let hit = g.find((x) => x.name === it.group);
      if (!hit) { hit = { name: it.group, rows: [] }; g.push(hit); }
      hit.rows.push(it);
    }
    return g;
  }, [filtered]);

  async function onSaved(key: string) {
    setEditing(null);
    setSavedKey(key);
    await reload(true);
    // 频率/阈值可能影响页面自动刷新倒计时
    void reloadConfig();
  }

  return (
    <>
      <SystemTabs />
      <div className="content-inner">
        <div className="toolbar" data-testid="sysconfig-toolbar">
          <div className="toolbar-title">配置列表</div>
          <div className="search-box">
            <IconSearch size={14} />
            <input placeholder="搜索配置项 / 属性值 / 描述" value={q} onChange={(e) => setQ(e.target.value)} aria-label="搜索配置项" data-testid="sysconfig-search" />
          </div>
          <button type="button" className="btn" onClick={() => void reload(false)}>刷新</button>
        </div>
        <div className="form-hint" style={{ marginBottom: 10 }}>
          W0-B 系统配置最小页：阈值/刷新频率读取自平台 <code>SYSTEM_CONFIG</code>，修改后立即生效并落库；
          <code>service_key</code> 为掩码项（只写不读）——界面与接口只显示 <code>******</code>，修改后不回显旧值或新值。
          用户管理、角色权限、资源组、审计日志见上方二级页签（W1）；系统状态/导出导入/加解密引擎/推送测试/高级配置不在 W1 范围。
        </div>
        {error && <ErrorBanner message={error} onRetry={() => void reload(false)} />}
        {loading && !data && <div className="card loading-card"><Spinner /> 加载中…</div>}
        {data && (
          <div className="card table-card">
            <table className="table sysconfig-table" data-testid="sysconfig-table">
              <thead>
                <tr>
                  <th style={{ minWidth: 230 }}>配置项</th>
                  <th style={{ minWidth: 180 }}>属性值</th>
                  <th style={{ minWidth: 130 }}>默认值</th>
                  <th style={{ minWidth: 360 }}>描述</th>
                  <th style={{ minWidth: 150 }}>更新时间</th>
                  <th style={{ minWidth: 110 }}>操作</th>
                </tr>
              </thead>
              <tbody>
                {groups.length === 0 && (<tr><td colSpan={6}><EmptyState>没有匹配的配置项</EmptyState></td></tr>)}
                {groups.map((g) => (
                  <React.Fragment key={g.name}>
                    <tr className="group-row"><td colSpan={6}><span className="group-caret">⌄</span> {g.name}（{g.rows.length}）</td></tr>
                    {g.rows.map((c) => (
                      <tr key={c.configKey} data-config-key={c.configKey} data-config-masked={c.masked ? '1' : '0'} data-config-value={c.masked ? '******' : c.configValue}>
                        <td className="mono">{c.configKey}</td>
                        <td>
                          {c.masked
                            ? <span className="mask-value" data-testid="service-key-masked" title="掩码项：明文不返回、不回显">{c.configValue || '******'}</span>
                            : <span className="config-value">{c.configValue}</span>}
                        </td>
                        <td>{c.masked ? '******' : (c.defaultValue || '—')}</td>
                        <td className="small">{c.description || '—'}</td>
                        <td>{c.masked ? '—' : fmtTime(c.updatedAt)}</td>
                        <td>{c.editable && me.superAdmin ? <button type="button" className="link-btn" onClick={() => setEditing(c)} data-testid={`config-edit-${c.configKey}`}>修改</button> : <span className="muted">{c.editable ? '仅超级管理员' : '只读'}</span>}</td>
                      </tr>
                    ))}
                  </React.Fragment>
                ))}
              </tbody>
            </table>
            <div className="table-foot-note">
              修改 <code>mf_invalid_time</code> / <code>db_invalid_time</code> 会立即影响后台失联判定（5s tick）；修改 <code>dem_page_refresh_freq</code> / <code>dashboard_refresh_freq</code> 会立即影响页面自动刷新间隔（最小 5s）。
              <code>process_invalid_time</code> 仅记录不实现（进程监控不在 W0-B 范围）。{savedKey && <span data-testid="sysconfig-saved-key"> 最近保存：{savedKey}</span>}
            </div>
          </div>
        )}
      </div>
      {editing && <ConfigDialog item={editing} onClose={() => setEditing(null)} onSaved={onSaved} notify={(m, t) => toast(m, t)} />}
    </>
  );
}

function ConfigDialog({ item, onClose, onSaved, notify }: { item: SystemConfigItem; onClose: () => void; onSaved: (key: string) => Promise<void>; notify: (m: string, t: 'ok' | 'error' | 'info') => void }) {
  const masked = item.masked || item.configKey === 'service_key';
  const [value, setValue] = useState(masked ? '' : item.configValue);
  const [busy, setBusy] = useState(false);
  const [err, setErr] = useState<string | null>(null);

  async function save() {
    setErr(null);
    if (masked && (!value.trim() || value.trim() === '******')) { setErr('请输入新的 service_key（不能为空或仅星号）'); return; }
    // agent_process_services 为空串表示“不允许任何服务”（合法，fail closed）；其他配置项不允许空值。
    if (!masked && value.trim() === '' && item.configKey !== 'agent_process_services') { setErr('配置值不能为空'); return; }
    setBusy(true);
    try {
      await api(`/api/system-config/${item.configKey}`, { method: 'PUT', body: { value: value.trim() } });
      notify(masked ? `${item.configKey} 已保存（新值不回显）` : `${item.configKey} 已保存`, 'ok');
      await onSaved(item.configKey);
    } catch (e) {
      setErr(errorMessage(e));
    } finally {
      setBusy(false);
    }
  }

  return (
    <Modal title={`修改配置 - ${item.configKey}`} onClose={busy ? () => undefined : onClose} width={560} testId="config-dialog"
      footer={<>
        <button type="button" className="btn" onClick={onClose} disabled={busy}>取消</button>
        <button type="button" className="btn btn-primary" onClick={() => void save()} disabled={busy} data-testid="config-save">{busy ? '保存中…' : '保存'}</button>
      </>}>
      <div className="form-grid">
        <label className="form-label">配置项</label>
        <div className="mono">{item.configKey}</div>
        <label className="form-label">属性值<span className="req">*</span></label>
        {masked ? (
          <input className="input" type="password" autoComplete="new-password" name="value" value={value} onChange={(e) => setValue(e.target.value)}
            placeholder="输入新的 service_key（8–128 字符）；保存后不回显" data-testid="config-value-input" />
        ) : (
          <input className="input" name="value" value={value} onChange={(e) => setValue(e.target.value)} inputMode={item.type === 'STRING' ? undefined : 'numeric'} data-testid="config-value-input" />
        )}
        <label className="form-label">原值</label>
        <div>{masked ? '******（不回显）' : item.configValue}</div>
        <label className="form-label">描述</label>
        <div className="small">{item.description || '—'}</div>
      </div>
      <div className="form-hint">
        {masked
          ? 'service_key 为只写掩码项：平台只保存新值、不返回明文；保存成功后页面、接口、日志都只出现 ******。'
          : item.type === 'STRING'
            ? '字符串配置：agent_process_services 为逗号分隔的 systemd unit 白名单（空=不允许任何服务，<=32 项）；agent_process_enabled=1 时进程控制命令才可用。'
            : '数值类配置需为整数（秒）：失联阈值 10–86400，刷新频率 5–3600。'}
      </div>
      {err && <div className="form-error" role="alert">{err}</div>}
    </Modal>
  );
}
