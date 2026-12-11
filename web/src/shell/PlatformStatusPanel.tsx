import { useEffect, useState } from 'preact/hooks';
import { socket } from '../core/GridDeckSocket';

interface ExtDiag {
  id: string;
  name: string;
  version: string;
  minCoreApi: number;
  state: string;
  reason: string;
  runtimeOverride: boolean;
  requires: string[];
  recentFailures: number;
  autoRetries: number;
  quota: Record<string, unknown>;
  recentErrors: string[];
  registeredBlocks?: string[];
}

export function PlatformStatusPanel() {
  const [data, setData] = useState<Record<string, unknown> | null>(null);
  const [msg, setMsg] = useState('');
  const [busy, setBusy] = useState(false);

  async function refresh() {
    setBusy(true);
    try {
      const res = await socket.request('platform.status');
      setData((res.payload as Record<string, unknown>) || null);
    } catch (e) {
      setMsg((e as Error).message);
    } finally {
      setBusy(false);
    }
  }

  useEffect(() => {
    refresh();
  }, []);

  async function act(type: string, payload: Record<string, unknown> = {}) {
    setBusy(true);
    setMsg('');
    try {
      const res = await socket.request(type, { payload });
      const p = (res.payload as Record<string, unknown>) || {};
      if (typeof p.message === 'string') setMsg(p.message);
      await refresh();
    } catch (e) {
      setMsg((e as Error).message);
    } finally {
      setBusy(false);
    }
  }

  const exts = (data?.extensions as ExtDiag[]) || [];

  function stateBadge(state: string) {
    if (state === 'ENABLED') return 'badge b-ok';
    if (state === 'DEGRADED' || state === 'WAITING_DEP') return 'badge b-warn';
    if (state === 'TRIPPED' || state === 'REJECTED') return 'badge b-err';
    return 'badge';
  }

  return (
    <div>
      <div class="card">
        <div class="row" style="justify-content:space-between">
          <h3>平台状态（OP 专享）</h3>
          <div class="row">
            <button class="btn" disabled={busy} onClick={() => act('platform.ext.reload')}>重检 WAITING_DEP</button>
            <button class="btn primary" disabled={busy} onClick={refresh}>刷新</button>
          </div>
        </div>
        {msg && <p class="muted" style="color:var(--cyan)">{msg}</p>}
        {data && (
          <div class="row" style="margin-top:8px">
            <span class="badge b-info">协议 v{String(data.protocolVersion)}</span>
            <span class="badge b-info">Core API v{String(data.coreApiVersion)}</span>
            <span class="badge">在线会话: {String(data.activeSessions)}</span>
            <span class="badge">总订阅: {String(data.totalSubscriptions)}</span>
            <span class="badge">Tick 耗时: {String(data.lastTickUsedMs)} ms</span>
          </div>
        )}
      </div>

      <div class="card">
        <h3>已发现扩展与稳定性监控</h3>
        <table>
          <thead>
            <tr>
              <th>扩展</th>
              <th>状态</th>
              <th>故障 / 配额</th>
              <th>保留方块</th>
              <th>操作</th>
            </tr>
          </thead>
          <tbody>
            {exts.map((e) => (
              <tr key={e.id}>
                <td>
                  <strong>{e.name}</strong> <code>{e.id}</code> v{e.version}
                  {e.runtimeOverride && <div class="muted">[运行时覆盖]</div>}
                  {e.reason && <div class="muted">{e.reason}</div>}
                </td>
                <td><span class={stateBadge(e.state)}>{e.state}</span></td>
                <td class="muted">
                  异常: {e.recentFailures} · 重试: {e.autoRetries}<br />
                  任务: {String(e.quota?.scheduledTasks ?? 0)} · 看门狗: {String(e.quota?.watchdogAlerts ?? 0)}
                  {e.recentErrors.length > 0 && (
                    <div style="color:var(--red);margin-top:4px">{e.recentErrors[e.recentErrors.length - 1]}</div>
                  )}
                </td>
                <td class="muted">{(e.registeredBlocks || []).join(', ') || '—'}</td>
                <td>
                  <div class="row">
                    <button class="btn" disabled={busy || e.state === 'REJECTED'} onClick={() => act('platform.ext.enable', { id: e.id, persist: false })}>启用</button>
                    <button class="btn" disabled={busy || e.state === 'REJECTED'} onClick={() => act('platform.ext.disable', { id: e.id, persist: false })}>关闭</button>
                    <button class="btn" disabled={busy || e.state === 'REJECTED'} onClick={() => act('platform.ext.reset', { id: e.id })}>重置</button>
                  </div>
                </td>
              </tr>
            ))}
          </tbody>
        </table>
      </div>
    </div>
  );
}
