import { useEffect, useState } from 'preact/hooks';
import { socket } from '../../core/GridDeckSocket';
import { PanelProps } from '../../core/panelRegistry';
import { t } from '../../core/i18n';
import { DashboardWidgetConfig, DEFAULT_DASHBOARD_WIDGETS } from '../../core/uiPrefs';
import { Icon } from '../../shell/icons';

interface VitalsPayload {
  tps: number;
  mspt: number;
  lastTickUsedMs: number;
  uptimeSeconds: number;
  activeSessions: number;
  totalSubscriptions: number;
  queueDepth: number;
  tasksThisTick: number;
  heapUsedMb: number;
  heapMaxMb: number;
  networks?: Array<{
    networkId: string;
    sourceExt: string;
    name: string;
    owner: string;
    status: string;
    stale: boolean;
    evidence?: Record<string, unknown>;
  }>;
  extensions?: Array<{ id: string; name: string; state: string; version: string }>;
}

interface ExtraSummary {
  aeNetworks: number;
  aeEntries: number;
  aeBusyCpus: number;
  aeTotalCpus: number;
  rtsAnchors: number;
  vehiclesTotal: number;
}

interface DashboardProps extends PanelProps {
  widgets: DashboardWidgetConfig[];
  onChangeWidgets: (next: DashboardWidgetConfig[]) => void;
}

const WIDGET_CATALOG: Array<{ type: DashboardWidgetConfig['type']; labelZh: string; labelEn: string; defaultSpan: 1 | 2 | 3 }> = [
  { type: 'vitals', labelZh: '服务器生命体征', labelEn: 'Server Vitals', defaultSpan: 2 },
  { type: 'networks', labelZh: '网络健康核心', labelEn: 'Network Health Core', defaultSpan: 1 },
  { type: 'ae_storage', labelZh: 'AE 存储矩阵', labelEn: 'AE Storage Matrix', defaultSpan: 1 },
  { type: 'ae_cpus', labelZh: '合成队列与 CPU', labelEn: 'Crafting CPUs', defaultSpan: 1 },
  { type: 'rts_fleet', labelZh: '3D 沙盘与载具编队', labelEn: 'RTS & Vehicle Fleet', defaultSpan: 1 },
  { type: 'tick_budget', labelZh: 'Tick 与扩展状态', labelEn: 'Tick & Extensions', defaultSpan: 2 },
  { type: 'quick_note', labelZh: '文本便签', labelEn: 'Quick Note', defaultSpan: 1 }
];

function fmtUptime(sec: number): string {
  const h = Math.floor(sec / 3600);
  const m = Math.floor((sec % 3600) / 60);
  const s = Math.floor(sec % 60);
  return h > 0 ? `${h}h ${m}m` : `${m}m ${s}s`;
}

export default function DashboardPanel({
  hello,
  lang,
  browsingMode,
  selectedNetworkId,
  onNavigate,
  onSelectNetwork,
  widgets,
  onChangeWidgets
}: DashboardProps) {
  const [vitals, setVitals] = useState<VitalsPayload | null>(null);
  const [extra, setExtra] = useState<ExtraSummary>({
    aeNetworks: 0,
    aeEntries: 0,
    aeBusyCpus: 0,
    aeTotalCpus: 0,
    rtsAnchors: 0,
    vehiclesTotal: 0
  });
  const [editMode, setEditMode] = useState(false);
  const [showAdd, setShowAdd] = useState(false);
  const [dragId, setDragId] = useState<string | null>(null);
  const [undoStack, setUndoStack] = useState<DashboardWidgetConfig[][]>([]);
  const [redoStack, setRedoStack] = useState<DashboardWidgetConfig[][]>([]);
  const [loading, setLoading] = useState(false);

  const isEn = lang === 'en';
  const effectiveEdit = editMode && !browsingMode;

  async function refreshAll() {
    setLoading(true);
    try {
      const vRes = await socket.request('platform.vitals');
      if (vRes.payload) {
        setVitals(vRes.payload as VitalsPayload);
      }

      const activeExtIds = new Set((hello.extensions || []).filter((e) => e.state === 'ENABLED').map((e) => e.id));
      let aeNetworks = 0;
      let aeEntries = 0;
      let aeBusyCpus = 0;
      let aeTotalCpus = 0;
      let rtsAnchors = 0;
      let vehiclesTotal = 0;

      if (activeExtIds.has('ae')) {
        try {
          const nRes = await socket.request('ext.ae.networks.list');
          const p = (nRes.payload || {}) as { networks?: Array<{ bridgeId: string; entryCount?: number }> };
          const nets = p.networks || [];
          aeNetworks = nets.length;
          aeEntries = nets.reduce((acc, n) => acc + (n.entryCount || 0), 0);
          const targetId = selectedNetworkId || nets[0]?.bridgeId;
          if (targetId) {
            const cRes = await socket.request('ext.ae.cpu.status', { payload: { bridgeId: targetId } });
            const cp = (cRes.payload || {}) as { cpus?: Array<{ busy?: boolean }> };
            const cpus = cp.cpus || [];
            aeTotalCpus = cpus.length;
            aeBusyCpus = cpus.filter((c) => c.busy).length;
          }
        } catch {
          // AE optional
        }
      }
      if (activeExtIds.has('rts')) {
        try {
          const rRes = await socket.request('ext.rts.anchors.list');
          const rp = (rRes.payload || {}) as { anchors?: unknown[] };
          rtsAnchors = (rp.anchors || []).length;
        } catch {
          // RTS optional
        }
      }
      if (activeExtIds.has('vehicle')) {
        try {
          const fRes = await socket.request('ext.vehicle.fleet.list');
          const fp = (fRes.payload || {}) as { vehicles?: unknown[] };
          vehiclesTotal = (fp.vehicles || []).length;
        } catch {
          // Vehicle optional
        }
      }
      setExtra({ aeNetworks, aeEntries, aeBusyCpus, aeTotalCpus, rtsAnchors, vehiclesTotal });
    } catch {
      // ignore transient disconnects
    } finally {
      setLoading(false);
    }
  }

  useEffect(() => {
    refreshAll();
    const timer = window.setInterval(refreshAll, 5000);
    return () => window.clearInterval(timer);
  }, [selectedNetworkId]);

  function commitWidgets(next: DashboardWidgetConfig[]) {
    setUndoStack((prev) => [...prev.slice(-14), widgets]);
    setRedoStack([]);
    onChangeWidgets(next);
  }

  function undo() {
    if (undoStack.length === 0) return;
    const prev = undoStack[undoStack.length - 1];
    setUndoStack((s) => s.slice(0, -1));
    setRedoStack((r) => [...r, widgets]);
    onChangeWidgets(prev);
  }

  function redo() {
    if (redoStack.length === 0) return;
    const next = redoStack[redoStack.length - 1];
    setRedoStack((r) => r.slice(0, -1));
    setUndoStack((u) => [...u, widgets]);
    onChangeWidgets(next);
  }

  function addWidget(type: DashboardWidgetConfig['type']) {
    const def = WIDGET_CATALOG.find((c) => c.type === type);
    const id = `w-${type}-${Date.now().toString(36)}`;
    commitWidgets([
      ...widgets,
      {
        id,
        type,
        span: def ? def.defaultSpan : 1,
        noteText: type === 'quick_note' ? (isEn ? 'Base notes…' : '在此记录基地产线待办…') : undefined
      }
    ]);
    setShowAdd(false);
  }

  function removeWidget(id: string) {
    commitWidgets(widgets.filter((w) => w.id !== id));
  }

  function cycleSpan(id: string) {
    commitWidgets(
      widgets.map((w) => (w.id === id ? { ...w, span: (w.span === 3 ? 1 : ((w.span + 1) as 1 | 2 | 3)) } : w))
    );
  }

  function toggleLock(id: string) {
    commitWidgets(widgets.map((w) => (w.id === id ? { ...w, locked: !w.locked } : w)));
  }

  function updateNote(id: string, text: string) {
    onChangeWidgets(widgets.map((w) => (w.id === id ? { ...w, noteText: text } : w)));
  }

  function onDropOn(targetId: string) {
    if (!dragId || dragId === targetId) return;
    const fromIdx = widgets.findIndex((w) => w.id === dragId);
    const toIdx = widgets.findIndex((w) => w.id === targetId);
    if (fromIdx < 0 || toIdx < 0) return;
    if (widgets[fromIdx].locked || widgets[toIdx].locked) return;
    const copy = widgets.slice();
    const [moved] = copy.splice(fromIdx, 1);
    copy.splice(toIdx, 0, moved);
    commitWidgets(copy);
    setDragId(null);
  }

  function healthBadge(status: string) {
    if (status === 'healthy') return 'badge b-ok';
    if (status === 'degraded' || status === 'unknown') return 'badge b-warn';
    return 'badge b-err';
  }

  function renderWidgetBody(w: DashboardWidgetConfig) {
    if (w.type === 'vitals') {
      const heapPct = vitals ? Math.min(100, Math.round((vitals.heapUsedMb / Math.max(1, vitals.heapMaxMb)) * 100)) : 0;
      const tpsVal = vitals ? vitals.tps : 20.0;
      const msptVal = vitals ? vitals.mspt : 0.0;
      return (
        <div>
          <div class="gd-kpi-grid gd-kpi-4">
            <div class="gd-kpi-mini">
              <div class="gd-kpi-label">TPS</div>
              <div class={`gd-kpi-val ${tpsVal >= 19 ? 'c-ok' : tpsVal >= 15 ? 'c-warn' : 'c-err'}`}>
                {tpsVal.toFixed(1)}
              </div>
            </div>
            <div class="gd-kpi-mini">
              <div class="gd-kpi-label">MSPT</div>
              <div class={`gd-kpi-val ${msptVal < 35 ? 'c-ok' : msptVal < 48 ? 'c-warn' : 'c-err'}`}>
                {msptVal.toFixed(1)}<span class="gd-kpi-unit">ms</span>
              </div>
            </div>
            <div class="gd-kpi-mini">
              <div class="gd-kpi-label">{isEn ? 'Sessions' : '在线会话'}</div>
              <div class="gd-kpi-val">{vitals?.activeSessions ?? 0}</div>
            </div>
            <div class="gd-kpi-mini">
              <div class="gd-kpi-label">{isEn ? 'Uptime' : '运行时长'}</div>
              <div class="gd-kpi-val" style="font-size:18px">{fmtUptime(vitals?.uptimeSeconds ?? 0)}</div>
            </div>
          </div>
          <div style="margin-top:12px">
            <div class="row" style="justify-content:space-between;margin-bottom:4px">
              <span class="muted">JVM Heap</span>
              <span class="mono-sm">
                {vitals ? `${vitals.heapUsedMb} / ${vitals.heapMaxMb} MB (${heapPct}%)` : '—'}
              </span>
            </div>
            <div class="ae-progress-track">
              <div class="ae-progress-fill" style={`width:${heapPct}%`} />
            </div>
          </div>
        </div>
      );
    }

    if (w.type === 'networks') {
      const nets = vitals?.networks || [];
      return (
        <div>
          {nets.length === 0 ? (
            <div class="muted">
              {isEn
                ? 'No active AE/RTS networks reported yet. Place an AE Bridge or RTS Node in loaded chunks.'
                : '暂未发现活跃网络。请在常加载区块放置 AE 中枢或 RTS 节点。'}
            </div>
          ) : (
            <div style="display:flex;flex-direction:column;gap:6px">
              {nets.map((n) => (
                <div
                  key={n.networkId}
                  class={`gd-list-row ${selectedNetworkId === n.networkId ? 'selected' : ''}`}
                  onClick={() => onSelectNetwork && onSelectNetwork(n.networkId)}
                >
                  <div>
                    <div style="font-weight:600">{n.name}</div>
                    <div class="muted" style="font-size:11.5px">{n.networkId}</div>
                  </div>
                  <span class={healthBadge(n.status)}>{n.status}</span>
                </div>
              ))}
            </div>
          )}
        </div>
      );
    }

    if (w.type === 'ae_storage') {
      return (
        <div>
          <div class="gd-kpi-grid gd-kpi-2">
            <div class="gd-kpi-mini">
              <div class="gd-kpi-label">{isEn ? 'AE Bridges' : '在线 AE 网络'}</div>
              <div class="gd-kpi-val">{extra.aeNetworks}</div>
            </div>
            <div class="gd-kpi-mini">
              <div class="gd-kpi-label">{isEn ? 'Indexed Types' : '已索引种类'}</div>
              <div class="gd-kpi-val">{extra.aeEntries}</div>
            </div>
          </div>
          <div class="row" style="margin-top:10px">
            <button class="btn" onClick={() => onNavigate && onNavigate('storage')}>{t(lang, 'nav.storage')}</button>
            <button class="btn" onClick={() => onNavigate && onNavigate('fluids')}>{t(lang, 'nav.fluids')}</button>
            <button class="btn" onClick={() => onNavigate && onNavigate('patterns')}>{t(lang, 'nav.patterns')}</button>
          </div>
        </div>
      );
    }

    if (w.type === 'ae_cpus') {
      return (
        <div>
          <div class="gd-kpi-grid gd-kpi-2">
            <div class="gd-kpi-mini">
              <div class="gd-kpi-label">{isEn ? 'Busy CPUs' : '繁忙 CPU'}</div>
              <div class="gd-kpi-val c-cyan">{extra.aeBusyCpus}</div>
            </div>
            <div class="gd-kpi-mini">
              <div class="gd-kpi-label">{isEn ? 'Total CPUs' : '总 CPU 数'}</div>
              <div class="gd-kpi-val">{extra.aeTotalCpus}</div>
            </div>
          </div>
          <div class="row" style="margin-top:10px">
            <button class="btn" onClick={() => onNavigate && onNavigate('cpus')}>{t(lang, 'nav.cpus')}</button>
            <button class="btn" onClick={() => onNavigate && onNavigate('ordering')}>{t(lang, 'nav.ordering')}</button>
          </div>
        </div>
      );
    }

    if (w.type === 'rts_fleet') {
      return (
        <div>
          <div class="gd-kpi-grid gd-kpi-2">
            <div class="gd-kpi-mini">
              <div class="gd-kpi-label">{isEn ? 'RTS Nodes' : 'RTS 视野锚点'}</div>
              <div class="gd-kpi-val c-ok">{extra.rtsAnchors}</div>
            </div>
            <div class="gd-kpi-mini">
              <div class="gd-kpi-label">{isEn ? 'Active Fleet' : '在线无人机/漫游车'}</div>
              <div class="gd-kpi-val c-cyan">{extra.vehiclesTotal}</div>
            </div>
          </div>
          <div class="row" style="margin-top:10px">
            <button class="btn primary" onClick={() => onNavigate && onNavigate('rts')}>
              {t(lang, 'nav.rts')}
            </button>
            <button class="btn" onClick={() => onNavigate && onNavigate('vehicles')}>
              {t(lang, 'nav.vehicles')}
            </button>
          </div>
        </div>
      );
    }

    if (w.type === 'tick_budget') {
      const exts = vitals?.extensions || hello.extensions || [];
      return (
        <div>
          <div class="row" style="justify-content:space-between;margin-bottom:8px">
            <span class="muted">
              {isEn ? 'GridDeck Tick Cost' : 'GridDeck 调度耗时'}:{' '}
              <strong style="color:var(--cyan)">{(vitals?.lastTickUsedMs ?? 0).toFixed(2)} ms</strong> ·{' '}
              {isEn ? 'Queue' : '队列'}: <strong>{vitals?.queueDepth ?? 0}</strong> ·{' '}
              {isEn ? 'This Tick' : '本 Tick 任务'}: <strong>{vitals?.tasksThisTick ?? 0}</strong>
            </span>
            {hello.user.op && (
              <button class="btn" onClick={() => onNavigate && onNavigate('admin', { adminTab: 'diagnostics' })}>
                {isEn ? 'Open Diagnostics' : '进入性能诊断'}
              </button>
            )}
          </div>
          <div class="row" style="gap:6px">
            {exts.map((e) => (
              <span
                key={e.id}
                class={`badge ${e.state === 'ENABLED' ? 'b-ok' : e.state === 'DISABLED' ? '' : 'b-warn'}`}
              >
                {e.id} · {e.state}
              </span>
            ))}
          </div>
        </div>
      );
    }

    return (
      <textarea
        class="gd-note-area"
        rows={4}
        readOnly={browsingMode}
        value={w.noteText || ''}
        onInput={(e) => updateNote(w.id, (e.target as HTMLTextAreaElement).value)}
      />
    );
  }

  return (
    <div>
      <div class="gd-page-banner">
        <div>
          <div class="gd-page-title">
            <Icon name="dashboard" size={18} />
            <span>{t(lang, 'dash.title')}</span>
            <span class="gd-live-dot" />
          </div>
          <div class="muted">{t(lang, 'dash.subtitle')}</div>
        </div>
        <div class="row">
          {!browsingMode && (
            <>
              <button class={`btn ${effectiveEdit ? 'primary' : ''}`} onClick={() => setEditMode((v) => !v)}>
                {effectiveEdit ? t(lang, 'dash.doneEdit') : t(lang, 'dash.edit')}
              </button>
              {effectiveEdit && (
                <>
                  <button class="btn" onClick={() => setShowAdd((v) => !v)}>+ {t(lang, 'dash.addWidget')}</button>
                  <button class="btn" disabled={undoStack.length === 0} onClick={undo}>
                    {isEn ? 'Undo' : '撤销'}
                  </button>
                  <button class="btn" disabled={redoStack.length === 0} onClick={redo}>
                    {isEn ? 'Redo' : '重做'}
                  </button>
                  <button
                    class="btn"
                    onClick={() => commitWidgets(DEFAULT_DASHBOARD_WIDGETS.map((w) => ({ ...w })))}
                  >
                    {t(lang, 'dash.reset')}
                  </button>
                </>
              )}
            </>
          )}
          <button class="btn" disabled={loading} onClick={refreshAll}>
            {t(lang, 'dash.refresh')}
          </button>
        </div>
      </div>

      {effectiveEdit && showAdd && (
        <div class="card" style="border-color:var(--cyan)">
          <div class="row" style="justify-content:space-between;margin-bottom:8px">
            <strong>{isEn ? 'Add Dashboard Widget' : '选择要添加的仪表盘组件'}</strong>
            <button class="btn" onClick={() => setShowAdd(false)}>×</button>
          </div>
          <div class="row">
            {WIDGET_CATALOG.map((item) => (
              <button key={item.type} class="btn" onClick={() => addWidget(item.type)}>
                + {isEn ? item.labelEn : item.labelZh}
              </button>
            ))}
          </div>
        </div>
      )}

      <div class="gd-dash-grid">
        {widgets.map((w) => {
          const def = WIDGET_CATALOG.find((c) => c.type === w.type);
          const title = def ? (isEn ? def.labelEn : def.labelZh) : w.type;
          return (
            <section
              key={w.id}
              class={`card gd-widget span-${w.span} ${effectiveEdit ? 'editable' : ''} ${w.locked ? 'locked' : ''}`}
              draggable={effectiveEdit && !w.locked}
              onDragStart={() => setDragId(w.id)}
              onDragOver={(e) => { if (effectiveEdit) e.preventDefault(); }}
              onDrop={() => onDropOn(w.id)}
            >
              <div class="gd-widget-hdr">
                <div class="row" style="gap:6px">
                  {effectiveEdit && !w.locked && <span class="muted" style="cursor:grab">⋮⋮</span>}
                  <h3 style="margin:0;font-size:14.5px">{title}</h3>
                  {w.locked && <span class="badge" style="font-size:10px">{isEn ? 'Locked' : '已锁定'}</span>}
                </div>
                {effectiveEdit && (
                  <div class="row" style="gap:4px">
                    <button class="btn btn-xs" title="调整跨列宽度" onClick={() => cycleSpan(w.id)}>
                      {w.span}x
                    </button>
                    <button class="btn btn-xs" title="锁定/解锁" onClick={() => toggleLock(w.id)}>
                      {w.locked ? '🔓' : '🔒'}
                    </button>
                    <button class="btn btn-xs danger" title="移除组件" onClick={() => removeWidget(w.id)}>
                      ×
                    </button>
                  </div>
                )}
              </div>
              {renderWidgetBody(w)}
            </section>
          );
        })}
      </div>
    </div>
  );
}
