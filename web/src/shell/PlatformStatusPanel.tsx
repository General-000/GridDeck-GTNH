import { useEffect, useState } from 'preact/hooks';
import { socket } from '../core/GridDeckSocket';
import { labelExtName, labelExtState, t } from '../core/i18n';
import { UiLang } from '../core/panelRegistry';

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

interface PlatformStatusPanelProps {
  lang?: UiLang;
}

export function PlatformStatusPanel({ lang = 'zh' }: PlatformStatusPanelProps = {}) {
  const [data, setData] = useState<Record<string, unknown> | null>(null);
  const [msg, setMsg] = useState('');
  const [busy, setBusy] = useState(false);

  async function refresh() {
    setBusy(true);
    try {
      const res = await socket.request('platform.status');
      setData((res.payload as Record<string, unknown>) || null);
    } catch (e) {
      setMsg(e instanceof Error ? e.message : String(e));
    } finally {
      setBusy(false);
    }
  }

  useEffect(() => {
    void refresh();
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
      setMsg(e instanceof Error ? e.message : String(e));
    } finally {
      setBusy(false);
    }
  }

  const exts = (data?.extensions as ExtDiag[]) || [];

  function stateBadge(state: string) {
    if (state === 'ENABLED') return 'badge b-ok';
    if (state === 'DEGRADED' || state === 'WAITING_DEP') return 'badge b-warn';
    if (state === 'TRIPPED' || state === 'FAULTED' || state === 'REJECTED') return 'badge b-err';
    return 'badge';
  }

  return (
    <div>
      <div class="card">
        <div class="row" style="justify-content:space-between">
          <h3>{t(lang, 'platform.title')}</h3>
          <div class="row">
            <button type="button" class="btn" disabled={busy} onClick={() => void act('platform.ext.reload')}>
              {t(lang, 'platform.reloadWaiting')}
            </button>
            <button type="button" class="btn primary" disabled={busy} onClick={() => void refresh()}>
              {t(lang, 'common.refresh')}
            </button>
          </div>
        </div>
        {msg && <p class="muted" style="color:var(--cyan)">{msg}</p>}
        {data && (
          <div class="row" style="margin-top:8px">
            <span class="badge b-info">{t(lang, 'platform.protocol')} v{String(data.protocolVersion)}</span>
            <span class="badge b-info">{t(lang, 'platform.coreApi')} v{String(data.coreApiVersion)}</span>
            <span class="badge">{t(lang, 'platform.activeSessions')}: {String(data.activeSessions)}</span>
            <span class="badge">{t(lang, 'platform.totalSubs')}: {String(data.totalSubscriptions)}</span>
            <span class="badge">{t(lang, 'platform.tickUsed')}: {String(data.lastTickUsedMs)} ms</span>
          </div>
        )}
      </div>

      <div class="card">
        <h3>{t(lang, 'platform.discoveredExts')}</h3>
        <div class="gd-table-wrap">
          <table>
            <thead>
              <tr>
                <th>{t(lang, 'platform.col.ext')}</th>
                <th>{t(lang, 'platform.col.state')}</th>
                <th>{t(lang, 'platform.col.faultQuota')}</th>
                <th>{t(lang, 'platform.col.blocks')}</th>
                <th>{t(lang, 'platform.col.actions')}</th>
              </tr>
            </thead>
            <tbody>
              {exts.map((e) => (
                <tr key={e.id}>
                  <td>
                    <strong>{labelExtName(lang, e.id, e.name)}</strong> <code>{e.id}</code> v{e.version}
                    {e.runtimeOverride && <div class="muted">{t(lang, 'platform.runtimeOverride')}</div>}
                    {e.reason && <div class="muted">{e.reason}</div>}
                  </td>
                  <td>
                    <span class={stateBadge(e.state)}>{labelExtState(lang, e.state)}</span>
                  </td>
                  <td class="muted">
                    {t(lang, 'platform.failures')}: {e.recentFailures} · {t(lang, 'platform.retries')}: {e.autoRetries}
                    <br />
                    {t(lang, 'platform.tasks')}: {String(e.quota?.scheduledTasks ?? 0)} · {t(lang, 'platform.watchdog')}:{' '}
                    {String(e.quota?.watchdogAlerts ?? 0)}
                    {e.recentErrors.length > 0 && (
                      <div style="color:var(--red);margin-top:4px">{e.recentErrors[e.recentErrors.length - 1]}</div>
                    )}
                  </td>
                  <td class="muted">{(e.registeredBlocks || []).join(', ') || '—'}</td>
                  <td>
                    <div class="row">
                      <button
                        type="button"
                        class="btn"
                        disabled={busy || e.state === 'REJECTED'}
                        onClick={() => void act('platform.ext.enable', { id: e.id, persist: false })}
                      >
                        {t(lang, 'common.enable')}
                      </button>
                      <button
                        type="button"
                        class="btn"
                        disabled={busy || e.state === 'REJECTED'}
                        onClick={() => void act('platform.ext.disable', { id: e.id, persist: false })}
                      >
                        {t(lang, 'common.disable')}
                      </button>
                      <button
                        type="button"
                        class="btn"
                        disabled={busy || e.state === 'REJECTED'}
                        onClick={() => void act('platform.ext.reset', { id: e.id })}
                      >
                        {t(lang, 'common.reset')}
                      </button>
                    </div>
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      </div>
    </div>
  );
}
