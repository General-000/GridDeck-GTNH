import { ComponentType } from 'preact';
import { useEffect, useState } from 'preact/hooks';
import { socket } from './core/GridDeckSocket';
import { getPanel, PanelErrorBoundary, PanelProps, registerPanel } from './core/panelRegistry';
import { HelloMessage, isProtocolCompatible, ScaleReportMessage, TierPreset } from './core/protocol';
import { LoginView } from './shell/LoginView';
import { CustomTierDrawer } from './shell/CustomTierDrawer';
import { PlatformStatusPanel } from './shell/PlatformStatusPanel';
import { ExamplePanel } from './panels/example/ExamplePanel';

function LazyPanel({ loader, props }: { loader: () => Promise<{ default: ComponentType<PanelProps> }>; props: PanelProps }) {
  const [Comp, setComp] = useState<ComponentType<PanelProps> | null>(null);
  const [loadErr, setLoadErr] = useState<string | null>(null);
  useEffect(() => {
    let alive = true;
    setComp(null);
    setLoadErr(null);
    loader()
      .then((m) => { if (alive) setComp(() => m.default); })
      .catch((e: unknown) => { if (alive) setLoadErr(e instanceof Error ? e.message : String(e)); });
    return () => { alive = false; };
  }, [loader]);
  if (loadErr) return <div class="card error-boundary">扩展面板加载失败：{loadErr}</div>;
  if (!Comp) return <div class="card muted">正在按需加载扩展面板…</div>;
  return <Comp {...props} />;
}

const loadAePanel = () => import('./panels/ae/AeTerminalPanel');
const loadRtsPanel = () => import('./panels/rts/RtsSandboxPanel');
const loadVehiclePanel = () => import('./panels/vehicle/VehicleHangarPanel');

registerPanel({
  key: 'ae.terminal',
  title: 'AE 终端',
  extId: 'ae',
  render: (props) => <LazyPanel loader={loadAePanel} props={props} />
});

registerPanel({
  key: 'rts.sandbox',
  title: 'RTS 指挥沙盘',
  extId: 'rts',
  render: (props) => <LazyPanel loader={loadRtsPanel} props={props} />
});

registerPanel({
  key: 'vehicle.hangar',
  title: '载具与无人机机库',
  extId: 'vehicle',
  render: (props) => <LazyPanel loader={loadVehiclePanel} props={props} />
});

registerPanel({
  key: 'example.demo',
  title: '示例验证面板',
  extId: 'example',
  render: (props) => <ExamplePanel {...props} />
});

const TIER_ORDER: TierPreset[] = ['L1', 'L2', 'L3'];

export function App() {
  const [booted, setBooted] = useState(false);
  const [authed, setAuthed] = useState(false);
  const [allowLocal, setAllowLocal] = useState(false);
  const [wsEndpoint, setWsEndpoint] = useState('');
  const [modVersion, setModVersion] = useState('1.0.0-alpha.1');

  const [wsStatus, setWsStatus] = useState<'connecting' | 'open' | 'closed'>('closed');
  const [hello, setHello] = useState<HelloMessage | null>(null);
  const [activePanel, setActivePanel] = useState<string>('');
  const [tierPreset, setTierPreset] = useState<TierPreset>('L2');
  const [effectiveParams, setEffectiveParams] = useState<Record<string, Record<string, unknown>>>({});
  const [scales, setScales] = useState<ScaleReportMessage[]>([]);
  const [drawerOpen, setDrawerOpen] = useState(false);
  const [toast, setToast] = useState('');
  const [bwText, setBwText] = useState('0 KB/s');

  async function checkMe() {
    try {
      const resp = await fetch('/api/auth/me');
      const data = await resp.json();
      setAllowLocal(Boolean(data.allowLocalNoAuth));
      setWsEndpoint(data.wsEndpoint || '');
      if (data.modVersion) setModVersion(data.modVersion);
      setAuthed(Boolean(data.authenticated));
    } finally {
      setBooted(true);
    }
  }

  useEffect(() => {
    checkMe();
  }, []);

  useEffect(() => {
    if (!authed) return;
    const offStatus = socket.onStatus((s) => setWsStatus(s));
    const offText = socket.onText((msg) => {
      if (msg.type === 'hello') {
        const h = msg as unknown as HelloMessage;
        if (!isProtocolCompatible(h.protocolVersion)) {
          setToast(`协议主版本不兼容: ${h.protocolVersion}`);
          return;
        }
        setHello(h);
        setEffectiveParams(h.effectiveParams || {});
        const firstPanel = h.extensions.flatMap((e) => e.panels)[0] || (h.user.op ? '__platform' : '');
        setActivePanel((cur) => cur || firstPanel);
      } else if (msg.type === 'capabilities') {
        setHello((prev) => prev ? {
          ...prev,
          extensions: (msg.extensions as HelloMessage['extensions']) || prev.extensions,
          capabilities: (msg.capabilities as string[]) || prev.capabilities
        } : prev);
      } else if (msg.type === 'extension.state') {
        setToast(`扩展 ${String(msg.id)} 状态变为 ${String(msg.state)}${msg.reason ? `: ${String(msg.reason)}` : ''}`);
      } else if (msg.type === 'scale.report') {
        const sr = msg as unknown as ScaleReportMessage;
        setScales((prev) => [sr, ...prev.filter((x) => !(x.ext === sr.ext && x.target === sr.target))]);
      }
    });
    socket.connect(wsEndpoint);
    const statTimer = window.setInterval(() => {
      setBwText(`${(socket.bytesInLastSec / 1024).toFixed(1)} KB/s · ${socket.lastRttMs}ms`);
    }, 1000);

    return () => {
      offStatus();
      offText();
      window.clearInterval(statTimer);
      socket.disconnect();
    };
  }, [authed, wsEndpoint]);

  async function applyTier(preset: TierPreset, extOverrides?: Record<string, Record<string, unknown>>) {
    const res = await socket.request('tier.set', { preset, extOverrides });
    const eff = (res.effectivePreset as TierPreset) || preset;
    setTierPreset(eff);
    if (res.effectiveParams) {
      setEffectiveParams(res.effectiveParams as Record<string, Record<string, unknown>>);
    }
    if (res.clamped) {
      setToast(`档位已被服主上限钳制为 ${eff}`);
    }
  }

  async function logout() {
    await fetch('/api/auth/logout', { method: 'POST' });
    socket.disconnect();
    setHello(null);
    setAuthed(false);
  }

  if (!booted) {
    return <div class="login-wrap"><div class="muted">正在连接 GridDeck…</div></div>;
  }

  if (!authed) {
    return <LoginView allowLocalNoAuth={allowLocal} modVersion={modVersion} onLoggedIn={() => checkMe()} />;
  }

  const availablePanels = (hello?.extensions || []).flatMap((e) => e.panels);
  const maxRank = hello ? (hello.serverLimits.maxTier === 'L1' ? 1 : hello.serverLimits.maxTier === 'L2' ? 2 : 3) : 3;
  const activePanelDef = activePanel ? getPanel(activePanel) : undefined;
  const activeScale = (activePanelDef && scales.find((s) => s.ext === activePanelDef.extId)) || scales[0] || null;

  return (
    <div>
      <header class="topbar">
        <div class="brand">
          <div class="logo">GD</div>
          <span>GridDeck</span>
          <span class={`badge ${wsStatus === 'open' ? 'b-ok' : 'b-warn'}`}>{wsStatus}</span>
          {activeScale && (
            <span class="badge b-info">
              {activeScale.ext}:{activeScale.level.toUpperCase()} (推荐 {activeScale.recommendedTier})
            </span>
          )}
        </div>

        <div class="row">
          {TIER_ORDER.map((t, idx) => (
            <button
              key={t}
              class={`btn ${tierPreset === t ? 'active' : ''}`}
              disabled={idx + 1 > maxRank}
              onClick={() => applyTier(t)}
            >
              {t}
            </button>
          ))}
          <button class={`btn ${tierPreset === 'CUSTOM' ? 'active' : ''}`} onClick={() => setDrawerOpen(true)}>
            Custom
          </button>
          <span class="muted">{bwText}</span>
          <span class="badge">{hello?.user.name || '…'}</span>
          <button class="btn" onClick={logout}>退出</button>
        </div>
      </header>

      <div class="shell-body">
        <aside class="sidebar">
          <div class="muted" style="padding:4px 8px">扩展面板</div>
          {availablePanels.map((pk) => {
            const def = getPanel(pk);
            return (
              <button
                key={pk}
                class={`nav-item ${activePanel === pk ? 'active' : ''}`}
                onClick={() => setActivePanel(pk)}
              >
                {def ? def.title : pk}
              </button>
            );
          })}
          {availablePanels.length === 0 && <div class="muted" style="padding:8px">暂无已启用扩展面板</div>}

          {hello?.user.op && (
            <>
              <div class="muted" style="padding:12px 8px 4px">平台管理</div>
              <button
                class={`nav-item ${activePanel === '__platform' ? 'active' : ''}`}
                onClick={() => setActivePanel('__platform')}
              >
                平台状态（OP）
              </button>
            </>
          )}
        </aside>

        <main class={`content ${activePanel === 'rts.sandbox' ? 'content-wide' : ''}`}>
          {toast && (
            <div class="card" style="border-color:var(--amber);display:flex;justify-content:space-between;align-items:center">
              <span>{toast}</span>
              <button class="btn" onClick={() => setToast('')}>知道了</button>
            </div>
          )}

          {!hello ? (
            <div class="card"><span class="muted">正在等待 WebSocket hello 握手…</span></div>
          ) : activePanel === '__platform' && hello.user.op ? (
            <PlatformStatusPanel />
          ) : activePanel && getPanel(activePanel) ? (
            <PanelErrorBoundary key={activePanel} panelKey={activePanel}>
              {getPanel(activePanel)!.render({ hello, tierPreset, effectiveParams })}
            </PanelErrorBoundary>
          ) : (
            <div class="card">
              <h3>GridDeck Core 平台就绪</h3>
              <p class="muted">主体当前未挂载活跃面板（默认按 L2 运行）。可在右侧或游戏内 <code>/gd ext list</code> 管理扩展。</p>
            </div>
          )}
        </main>
      </div>

      {drawerOpen && hello && (
        <CustomTierDrawer
          extensions={hello.extensions}
          serverLimits={hello.serverLimits}
          currentPreset={tierPreset}
          effectiveParams={effectiveParams}
          onApply={applyTier}
          onClose={() => setDrawerOpen(false)}
        />
      )}
    </div>
  );
}
