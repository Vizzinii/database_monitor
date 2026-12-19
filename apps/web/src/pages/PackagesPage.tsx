import React, { useState } from 'react';
import { api, errorMessage, getCsrfToken } from '../api';
import { useAsync, ErrorBanner, EmptyState, Modal, Spinner, useToast } from '../ui';
import { useRefreshOnTick, useShell } from '../Shell';
import OpsTabs from './OpsTabs';

interface ResourcePackage { id: number; name: string; version: string; platform: string; arch: string; filename: string; sha256: string; sizeBytes: number; description?: string; uploadedBy?: string; createdAt?: string; downloads: number }

export default function PackagesPage() {
  const toast = useToast();
  const { can, me, markUpdated } = useShell();
  // 资源包是全局资产（W4 升级消费），后端写操作 requireSuperAdmin → 前端只对超管显示写按钮。
  const canManage = can('package.manage') && !!me.superAdmin;
  const [uploading, setUploading] = useState(false);
  const [busy, setBusy] = useState(false);
  const [name, setName] = useState('demx-agent');
  const [version, setVersion] = useState('0.1.0');
  const [platform, setPlatform] = useState('LINUX');
  const [arch, setArch] = useState('X86_64');
  const [description, setDescription] = useState('');
  const [file, setFile] = useState<File | null>(null);
  const { data, loading, error, reload } = useAsync<{ items: ResourcePackage[] }>(async () => {
    const r = await api<{ items: ResourcePackage[] }>('/api/resource-packages');
    markUpdated(); return r;
  }, []);
  useRefreshOnTick(reload);
  const items = data?.items || [];
  async function upload() {
    if (!file) { toast('请选择文件', 'error'); return; }
    setBusy(true);
    try {
      const fd = new FormData();
      fd.append('file', file); fd.append('name', name); fd.append('version', version); fd.append('platform', platform); fd.append('arch', arch); fd.append('description', description);
      const res = await fetch('/api/resource-packages', { method: 'POST', credentials: 'same-origin', headers: { 'X-CSRF-Token': getCsrfToken() || '' }, body: fd });
      const body = await res.json().catch(() => ({}));
      if (!res.ok) throw new Error(body.message || ('上传失败 HTTP ' + res.status));
      toast('上传成功', 'ok'); setUploading(false); setFile(null); await reload(true);
    } catch (e) { toast(errorMessage(e), 'error'); } finally { setBusy(false); }
  }
  async function remove(p: ResourcePackage) {
    if (!window.confirm('确认删除资源包「' + p.name + ' ' + p.version + '」？')) return;
    try { await api('/api/resource-packages/' + p.id, { method: 'DELETE' }); toast('已删除', 'ok'); await reload(true); }
    catch (e) { toast(errorMessage(e), 'error'); }
  }
  return (
    <>
      <OpsTabs />
      <div className="content-inner">
        <div className="toolbar">
          <div className="toolbar-title">资源包（{items.length}）</div>
          <div className="toolbar-spacer" />
          {canManage && <button type="button" className="btn btn-primary" data-testid="package-upload-btn" onClick={() => setUploading(true)}>上传资源包</button>}
        </div>
        <div className="form-hint" style={{ marginBottom: 10 }}>自研 Agent 安装包/资源（不含官方 DEM 资产）。上传写入 SHA-256、版本/平台/架构标签；下载走鉴权接口；删除写审计。</div>
        {error && <ErrorBanner message={error} onRetry={() => void reload(false)} />}
        {loading && !data && <div className="card loading-card"><Spinner /> 加载中…</div>}
        {data && <div className="card table-card"><div className="table-scroll"><table className="table" data-testid="packages-table">
          <thead><tr><th>名称</th><th>版本</th><th>平台/架构</th><th>文件</th><th>大小</th><th>SHA-256</th><th>下载</th><th>上传</th><th>操作</th></tr></thead>
          <tbody>
            {items.length === 0 && <tr><td colSpan={9}><EmptyState>暂无资源包</EmptyState></td></tr>}
            {items.map((p) => <tr key={p.id}>
              <td><strong>{p.name}</strong><div className="small muted">{p.description || ''}</div></td>
              <td>{p.version}</td><td>{p.platform} / {p.arch}</td><td className="small">{p.filename}</td>
              <td>{(p.sizeBytes / 1024).toFixed(1)} KB</td><td className="mono small" title={p.sha256}>{p.sha256.slice(0, 16)}…</td>
              <td>{p.downloads}</td><td className="small">{p.uploadedBy || '—'} {p.createdAt || ''}</td>
              <td className="ops-cell">
                <a className="link-btn" href={'/api/resource-packages/' + p.id + '/download'}>下载</a>
                {canManage && <button type="button" className="link-btn" onClick={() => void remove(p)}>删除</button>}
              </td>
            </tr>)}
          </tbody>
        </table></div></div>}
      </div>
      {uploading && <Modal title="上传资源包" onClose={() => setUploading(false)} width={560}
        footer={<><button type="button" className="btn" onClick={() => setUploading(false)}>取消</button><button type="button" className="btn btn-primary" disabled={busy} onClick={() => void upload()}>上传</button></>}>
        <div className="form-row"><label>文件（.tar.gz/.tgz/.zip/.jar，最大 100MB）</label><input type="file" onChange={(e) => setFile(e.target.files?.[0] || null)} /></div>
        <div className="form-row"><label>名称</label><input className="input" value={name} onChange={(e) => setName(e.target.value)} /></div>
        <div className="form-row"><label>版本</label><input className="input" value={version} onChange={(e) => setVersion(e.target.value)} /></div>
        <div className="form-row"><label>平台</label><select className="input" value={platform} onChange={(e) => setPlatform(e.target.value)}><option>LINUX</option><option>WINDOWS</option><option>ANY</option></select></div>
        <div className="form-row"><label>架构</label><select className="input" value={arch} onChange={(e) => setArch(e.target.value)}><option>X86_64</option><option>AMD64</option><option>ARM64</option><option>AARCH64</option><option>ANY</option></select></div>
        <div className="form-row"><label>描述</label><input className="input" value={description} onChange={(e) => setDescription(e.target.value)} /></div>
      </Modal>}
    </>
  );
}