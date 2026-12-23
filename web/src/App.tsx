import { ComponentType } from 'preact';
import { useEffect, useRef, useState } from 'preact/hooks';
import { socket } from './core/GridDeckSocket';
import { getPanel, PanelErrorBoundary, PanelProps, registerPanel, RouteHint, RtsFocusTarget } from './core/panelRegistry';
import { HelloMessage, isProtocolCompatible, NetworkDirectoryItem, ScaleReportMessage, TierPreset } from './core/protocol';
import {
  labelExtName,
  labelExtState,
  labelNetStatus,
  labelRole,
  labelScaleLevel,
  labelTier,
  t
} from './core/i18n';
import {
  applyThemeToDocument,
  DashboardWidgetConfig,
  loadUiPrefs,
  saveUiPrefs,
  SurfaceStyleId,
  THEME_PRESETS,
  ThemePresetId,
  UiPrefs
} from './core/uiPrefs';
import { LoginView } from './shell/LoginView';
import { CustomTierDrawer } from './shell/CustomTierDrawer';
import { Icon } from './shell/icons';
import { ExamplePanel } from './panels/example/ExamplePanel';
import { PlannedWavePanel } from './panels/common/PlannedWavePanel';

function LazyPanel<P extends object>({ loader, props }: { loader: () => Promise<{ default: ComponentType<P> }>; props: P }) {
  const [loaded, setLoaded] = useState<{
    loader: () => Promise<{ default: ComponentType<P> }>;
    Comp: ComponentType<P>;
  } | null>(null);
  const [loadErr, setLoadErr] = useState<string | null>(null);
  useEffect(() => {
    let alive = true;
    setLoadErr(null);
    loader()
      .then((m) => { if (alive) setLoaded({ loader, Comp: m.default }); })
      .catch((e: unknown) => { if (alive) setLoadErr(e instanceof Error ? e.message : String(e)); });
    return () => { alive = false; };
  }, [loader]);
  if (loadErr) return <div class="card error-boundary">扩展面板加载失败：{loadErr}</div>;
  if (!loaded || loaded.loader !== loader) return <div class="card muted">正在按需加载模块…</div>;
  const Comp = loaded.Comp;
  return <Comp {...props} />;
}

const loadDashboardPanel = () => import('./panels/dashboard/DashboardPanel');
const loadAdminConsolePanel = () => import('./panels/admin/AdminConsolePanel');
const loadSettingsPanel = () => import('./panels/settings/SettingsPanel');
const loadAePanel = () => import('./panels/ae/AeTerminalPanel');
const loadAeFluidPanel = () => import('./panels/ae/AeFluidPanel');
const loadAeEssentiaPanel = () => import('./panels/ae/AeEssentiaPanel');
const loadAeTopologyPanel = () => import('./panels/ae/AeTopologyPanel');
const loadAeCpuAnalyticsPanel = () => import('./panels/ae/AeCpuAnalyticsPanel');
const loadAePatternWorkbenchPanel = () => import('./panels/ae/AePatternWorkbenchPanel');
const loadAeOrderingPanel = () => import('./panels/ae/AeOrderingPanel');
const loadGtPowerPanel = () => import('./panels/gt/PowerPanel');
const loadGtMachinesPanel = () => import('./panels/gt/GtMachinesPanel');
const loadGtScannerPanel = () => import('./panels/gt/LinkScannerPanel');
const loadRecipesPanel = () => import('./panels/recipe/RecipesPanel');
const loadQuestbookPanel = () => import('./panels/quest/QuestbookPanel');
const loadPlannerPanel = () => import('./panels/planner/PlannerPanel');
const loadMonitorPanel = () => import('./panels/monitor/MonitorBindingPanel');
const loadChatPanel = () => import('./panels/social/ChatPanel');
const loadAlertsPanel = () => import('./panels/alerts/AlertsPanel');
const loadAiPanel = () => import('./panels/ai/AiAssistantPanel');
const loadRtsPanel = () => import('./panels/rts/RtsSandboxPanel');
const loadVehiclePanel = () => import('./panels/vehicle/VehicleHangarPanel');
const loadGtswnPanel = () => import('./panels/addons/GtswnPanel');
const loadGtmbPanel = () => import('./panels/addons/GtmbBlueprintPanel');
const loadStoragePlusPanel = () => import('./panels/addons/StoragePlusPanel');
const loadGtsrPanel = () => import('./panels/addons/GtsrHubPanel');

registerPanel({
  key: 'ae.terminal',
  title: 'AE 终端',
  extId: 'ae',
  render: (props) => <LazyPanel loader={loadAePanel} props={props} />
});

registerPanel({
  key: 'rts.sandbox',
  title: '3D 指挥沙盘',
  extId: 'rts',
  render: (props) => <LazyPanel loader={loadRtsPanel} props={props} />
});

registerPanel({
  key: 'vehicle.hangar',
  title: '载具机库',
  extId: 'vehicle',
  render: (props) => <LazyPanel loader={loadVehiclePanel} props={props} />
});

registerPanel({
  key: 'example.demo',
  title: '示例验证面板',
  extId: 'example',
  render: (props) => <ExamplePanel {...props} />
});

interface NavItemDef {
  id: string;
  icon: string;
  section: 'overview' | 'ae' | 'gt' | 'addons' | 'collab' | 'system';
  opOnly?: boolean;
  experimental?: boolean;
  extId?: string;
  requiredCapability?: string;
  hideWhenInactive?: boolean;
}

const NAV_ITEMS: NavItemDef[] = [
  // Overview & 3D Command
  { id: 'dashboard', icon: 'dashboard', section: 'overview' },
  { id: 'rts', icon: 'rts', section: 'overview' },
  { id: 'vehicles', icon: 'vehicles', section: 'overview', experimental: true },
  // AE2 & Logistics
  { id: 'storage', icon: 'storage', section: 'ae' },
  { id: 'fluids', icon: 'fluids', section: 'ae' },
  { id: 'essentia', icon: 'essentia', section: 'ae' },
  { id: 'cpus', icon: 'cpus', section: 'ae' },
  { id: 'topology', icon: 'topology', section: 'ae' },
  { id: 'patterns', icon: 'patterns', section: 'ae' },
  { id: 'ordering', icon: 'ordering', section: 'ae' },
  // GregTech & Industry
  { id: 'power', icon: 'power', section: 'gt' },
  { id: 'gt', icon: 'gt', section: 'gt' },
  { id: 'recipes', icon: 'recipes', section: 'gt' },
  { id: 'quests', icon: 'quests', section: 'gt' },
  { id: 'planner', icon: 'planner', section: 'gt' },
  { id: 'scanner', icon: 'scanner', section: 'gt' },
  { id: 'monitors', icon: 'monitors', section: 'gt' },
  // Optional Mod Addons (auto-hidden when target mod is absent)
  { id: 'gtswn', icon: 'gtswn', section: 'addons', extId: 'gtswn', hideWhenInactive: true },
  { id: 'gtmb', icon: 'gtmb', section: 'addons', extId: 'gtmb', hideWhenInactive: true },
  {
    id: 'drawers',
    icon: 'drawers',
    section: 'addons',
    extId: 'storage_plus',
    requiredCapability: 'ext.storage_plus.functionalstorage',
    hideWhenInactive: true
  },
  { id: 'gtsr', icon: 'gtsr', section: 'addons', extId: 'gtsr', hideWhenInactive: true },
  // Collab & AI
  { id: 'chat', icon: 'chat', section: 'collab' },
  { id: 'ai', icon: 'ai', section: 'collab' },
  { id: 'alerts', icon: 'alerts', section: 'collab' },
  // System
  { id: 'admin', icon: 'admin', section: 'system', opOnly: true },
  { id: 'settings', icon: 'settings', section: 'system' }
];

const SIMPLE_NAV_IDS = new Set(['dashboard', 'storage', 'recipes', 'quests', 'power', 'alerts', 'admin', 'settings']);
const TIER_ORDER: TierPreset[] = ['L1', 'L2', 'L3'];
const UI_BUNDLE_VERSION = '2.5.0';

function PixelGdEmblem() {
  return (
    <div class="logo" aria-hidden="true">
      <svg width="18" height="18" viewBox="0 0 18 18" shape-rendering="crispEdges">
        <rect x="1" y="1" width="6" height="6" fill="var(--accent)" />
        <rect x="9" y="1" width="8" height="4" fill="var(--cyan)" />
        <rect x="1" y="9" width="8" height="8" fill="#3a4252" />
        <rect x="3" y="11" width="4" height="4" fill="var(--green)" />
        <rect x="11" y="7" width="6" height="10" fill="var(--accent)" opacity="0.82" />
        <rect x="13" y="9" width="2" height="6" fill="var(--slot-bg)" />
      </svg>
    </div>
  );
}

export function App() {
  const [booted, setBooted] = useState(false);
  const [authed, setAuthed] = useState(false);
  const [allowLocal, setAllowLocal] = useState(false);
  const [wsEndpoint, setWsEndpoint] = useState('');
  const [modVersion, setModVersion] = useState(UI_BUNDLE_VERSION);
  const [staleBundleVer, setStaleBundleVer] = useState<string>('');

  const [prefs, setPrefs] = useState<UiPrefs>(() => loadUiPrefs());
  const [wsStatus, setWsStatus] = useState<'connecting' | 'open' | 'closed'>('closed');
  const [hello, setHello] = useState<HelloMessage | null>(null);
  const [activeNav, setActiveNav] = useState<string>('dashboard');
  const [routeHint, setRouteHint] = useState<RouteHint | undefined>(undefined);
  const [rtsFocusTarget, setRtsFocusTarget] = useState<RtsFocusTarget | null>(null);
  const [networks, setNetworks] = useState<NetworkDirectoryItem[]>([]);
  const [selectedNetworkId, setSelectedNetworkId] = useState<string>('');
  const [tierPreset, setTierPreset] = useState<TierPreset>('L2');
  const [effectiveParams, setEffectiveParams] = useState<Record<string, Record<string, unknown>>>({});
  const [scales, setScales] = useState<ScaleReportMessage[]>([]);
  const [drawerOpen, setDrawerOpen] = useState(false);
  const [quickMenuOpen, setQuickMenuOpen] = useState(false);
  const [toast, setToast] = useState('');
  const [bwText, setBwText] = useState('0.0 KB/s · 0ms');
  const [rttMs, setRttMs] = useState(0);

  const quickMenuRef = useRef<HTMLDivElement | null>(null);

  useEffect(() => {
    applyThemeToDocument(prefs);
    saveUiPrefs(prefs);
  }, [prefs]);

  useEffect(() => {
    if (!quickMenuOpen) return;
    const onDocClick = (e: MouseEvent) => {
      if (quickMenuRef.current && !quickMenuRef.current.contains(e.target as Node)) {
        setQuickMenuOpen(false);
      }
    };
    const onKey = (e: KeyboardEvent) => {
      if (e.key === 'Escape') setQuickMenuOpen(false);
    };
    document.addEventListener('mousedown', onDocClick);
    document.addEventListener('keydown', onKey);
    return () => {
      document.removeEventListener('mousedown', onDocClick);
      document.removeEventListener('keydown', onKey);
    };
  }, [quickMenuOpen]);

  async function checkMe() {
    try {
      const resp = await fetch('/api/auth/me');
      const data = await resp.json();
      setAllowLocal(Boolean(data.allowLocalNoAuth));
      setWsEndpoint(data.wsEndpoint || '');
      if (data.modVersion) {
        setModVersion(data.modVersion);
        if (data.modVersion !== UI_BUNDLE_VERSION) {
          setStaleBundleVer(String(data.modVersion));
          try {
            const key = 'gd_auto_reloaded_ver';
            if (sessionStorage.getItem(key) !== String(data.modVersion)) {
              sessionStorage.setItem(key, String(data.modVersion));
              window.location.reload();
              return;
            }
          } catch {
            // ignore storage restrictions
          }
        }
      }
      setAuthed(Boolean(data.authenticated));
    } finally {
      setBooted(true);
    }
  }

  useEffect(() => {
    checkMe();
  }, []);

  async function refreshNetworks() {
    try {
      const res = await socket.request('platform.networks');
      const list = ((res.payload as { networks?: NetworkDirectoryItem[] })?.networks) || [];
      setNetworks(list);
      if (list.length > 0 && !selectedNetworkId) {
        setSelectedNetworkId(list[0].networkId);
      }
    } catch {
      // ignore
    }
  }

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
        if (h.modVersion) {
          setModVersion(h.modVersion);
          if (h.modVersion !== UI_BUNDLE_VERSION) {
            setStaleBundleVer(h.modVersion);
          }
        }
        setEffectiveParams(h.effectiveParams || {});
        if (Array.isArray(h.networks)) {
          setNetworks(h.networks);
          if (h.networks.length > 0) {
            setSelectedNetworkId((cur) => cur || h.networks![0].networkId);
          }
        }
      } else if (msg.type === 'capabilities') {
        setHello((prev) =>
          prev
            ? {
                ...prev,
                extensions: (msg.extensions as HelloMessage['extensions']) || prev.extensions,
                capabilities: (msg.capabilities as string[]) || prev.capabilities
              }
            : prev
        );
      } else if (msg.type === 'extension.state') {
        const extLabel = labelExtName(prefs.lang, String(msg.id));
        const stLabel = labelExtState(prefs.lang, String(msg.state));
        setToast(`扩展「${extLabel}」状态变为「${stLabel}」${msg.reason ? `：${String(msg.reason)}` : ''}`);
      } else if (msg.type === 'scale.report') {
        const sr = msg as unknown as ScaleReportMessage;
        setScales((prev) => [sr, ...prev.filter((x) => !(x.ext === sr.ext && x.target === sr.target))]);
      } else if (msg.type === 'ext.alerts.alert.fired') {
        const ap = (msg.payload || {}) as Record<string, unknown>;
        const sev = String(ap.severity || 'warn').toUpperCase();
        const title = String(ap.title || ap.ruleName || '系统告警');
        const body = String(ap.message || '');
        setToast(`[${sev}] ${title}${body ? ` — ${body}` : ''}`);
        try {
          if (
            typeof Notification !== 'undefined' &&
            Notification.permission === 'granted' &&
            localStorage.getItem('griddeck_browser_notify') === '1'
          ) {
            new Notification(`GridDeck [${sev}] ${title}`, { body });
          }
        } catch {
          // ignore notification API errors
        }
      }
    });
    socket.connect(wsEndpoint);
    const statTimer = window.setInterval(() => {
      setRttMs(socket.lastRttMs);
      setBwText(`${(socket.bytesInLastSec / 1024).toFixed(1)} KB/s · ${socket.lastRttMs}ms`);
    }, 1000);

    return () => {
      offStatus();
      offText();
      window.clearInterval(statTimer);
      socket.disconnect();
    };
  }, [authed, wsEndpoint]);

  // Global subscription to live alerts when ext.alerts is enabled
  useEffect(() => {
    if (!authed || !hello || wsStatus !== 'open') return;
    const alertsEnabled = (hello.extensions || []).some((e) => e.id === 'alerts' && e.state === 'ENABLED');
    if (!alertsEnabled) return;
    socket.request('subscribe', { topic: 'ext.alerts:live', wantBinary: false }).catch(() => {});
  }, [authed, hello, wsStatus]);

  // Auto-redirect away from optional addon panel if its extension becomes inactive
  useEffect(() => {
    if (!hello) return;
    const def = NAV_ITEMS.find((it) => it.id === activeNav);
    if (!def || !def.hideWhenInactive) return;
    const activeExts = new Set(
      (hello.extensions || []).filter((e) => e.state === 'ENABLED' || e.state === 'DEGRADED').map((e) => e.id)
    );
    const caps = new Set(hello.capabilities || []);
    const ok = (!def.extId || activeExts.has(def.extId)) && (!def.requiredCapability || caps.has(def.requiredCapability));
    if (!ok) {
      setActiveNav('dashboard');
    }
  }, [hello, activeNav]);

  async function applyTier(preset: TierPreset, extOverrides?: Record<string, Record<string, unknown>>) {
    const res = await socket.request('tier.set', { preset, extOverrides });
    const eff = (res.effectivePreset as TierPreset) || preset;
    setTierPreset(eff);
    if (res.effectiveParams) {
      setEffectiveParams(res.effectiveParams as Record<string, Record<string, unknown>>);
    }
    if (res.clamped) {
      setToast(`档位已被服主上限钳制为 ${labelTier(prefs.lang, eff)}`);
    }
  }

  async function logout() {
    await fetch('/api/auth/logout', { method: 'POST' });
    socket.disconnect();
    setHello(null);
    setAuthed(false);
  }

  function navigate(navId: string, hint?: RouteHint) {
    setActiveNav(navId);
    setRouteHint(hint);
    setQuickMenuOpen(false);
  }

  function focusInRts(target: RtsFocusTarget) {
    setRtsFocusTarget({ ...target });
    setActiveNav('rts');
    setRouteHint(undefined);
  }

  function toggleFullscreen() {
    if (!document.fullscreenElement) {
      document.documentElement.requestFullscreen?.().catch(() => {});
    } else {
      document.exitFullscreen?.().catch(() => {});
    }
  }

  function toggleSection(secKey: string) {
    setPrefs((p) => ({
      ...p,
      collapsedSections: {
        ...p.collapsedSections,
        [secKey]: !p.collapsedSections[secKey]
      }
    }));
  }

  if (!booted) {
    return (
      <div class="login-wrap">
        <div class="card" style="padding:18px 24px">
          <div class="row" style="gap:10px">
            <PixelGdEmblem />
            <span class="muted">正在连接 GridDeck 工业中枢…</span>
          </div>
        </div>
      </div>
    );
  }

  if (!authed) {
    return <LoginView allowLocalNoAuth={allowLocal} modVersion={modVersion} onLoggedIn={() => checkMe()} />;
  }

  const maxRank = hello ? (hello.serverLimits.maxTier === 'L1' ? 1 : hello.serverLimits.maxTier === 'L2' ? 2 : 3) : 3;
  const activeScale = scales[0] || null;
  const activeExtSet = new Set(
    (hello?.extensions || []).filter((e) => e.state === 'ENABLED' || e.state === 'DEGRADED').map((e) => e.id)
  );
  const capSet = new Set(hello?.capabilities || []);
  const isNavItemVisible = (it: NavItemDef): boolean => {
    if (it.opOnly && !hello?.user.op) return false;
    if (it.hideWhenInactive) {
      if (it.extId && !activeExtSet.has(it.extId)) return false;
      if (it.requiredCapability && !capSet.has(it.requiredCapability)) return false;
    }
    return true;
  };
  const visibleFullNavCount = NAV_ITEMS.filter(isNavItemVisible).length;
  const currentNavDef = NAV_ITEMS.find((it) => it.id === activeNav);
  const isEn = prefs.lang === 'en';

  const sharedPanelProps: PanelProps = {
    hello: hello!,
    tierPreset,
    effectiveParams,
    lang: prefs.lang,
    browsingMode: prefs.browsingMode,
    selectedNetworkId,
    networks,
    routeHint,
    rtsFocusTarget,
    onNavigate: navigate,
    onFocusInRts: focusInRts,
    onSelectNetwork: (id) => setSelectedNetworkId(id),
    onOpenTierDrawer: () => setDrawerOpen(true)
  };

  function renderMainContent() {
    if (!hello) {
      return <div class="card"><span class="muted">正在等待 WebSocket hello 握手…</span></div>;
    }

    if (activeNav === 'dashboard') {
      return (
        <PanelErrorBoundary key="dashboard" panelKey="dashboard">
          <LazyPanel
            key="lazy-dashboard"
            loader={loadDashboardPanel}
            props={{
              ...sharedPanelProps,
              widgets: prefs.dashboardWidgets,
              onChangeWidgets: (next: DashboardWidgetConfig[]) => setPrefs((p) => ({ ...p, dashboardWidgets: next }))
            }}
          />
        </PanelErrorBoundary>
      );
    }

    if (activeNav === 'admin' && hello.user.op) {
      return (
        <PanelErrorBoundary key="admin" panelKey="admin">
          <LazyPanel key="lazy-admin" loader={loadAdminConsolePanel} props={sharedPanelProps} />
        </PanelErrorBoundary>
      );
    }

    if (activeNav === 'settings') {
      return (
        <PanelErrorBoundary key="settings" panelKey="settings">
          <LazyPanel
            key="lazy-settings"
            loader={loadSettingsPanel}
            props={{
              ...sharedPanelProps,
              prefs,
              onUpdatePrefs: (next: UiPrefs) => setPrefs(next),
              onApplyTier: (preset: TierPreset) => void applyTier(preset),
              onToggleFullscreen: toggleFullscreen,
              maxRank
            }}
          />
        </PanelErrorBoundary>
      );
    }

    if (activeNav === 'rts') {
      if (!activeExtSet.has('rts')) {
        return <div class="card muted">扩展 <code>rts</code> 当前未启用，可在管理控制台启用。</div>;
      }
      return (
        <PanelErrorBoundary key="rts.sandbox" panelKey="rts.sandbox">
          {getPanel('rts.sandbox')!.render(sharedPanelProps)}
        </PanelErrorBoundary>
      );
    }

    if (activeNav === 'vehicles') {
      if (!activeExtSet.has('vehicle')) {
        return <div class="card muted">扩展 <code>vehicle</code> 当前未启用，可在管理控制台启用。</div>;
      }
      return (
        <PanelErrorBoundary key="vehicle.hangar" panelKey="vehicle.hangar">
          {getPanel('vehicle.hangar')!.render(sharedPanelProps)}
        </PanelErrorBoundary>
      );
    }

    const extDedicatedMap: Record<
      string,
      { extId: string; requiredCapability?: string; loader: () => Promise<{ default: ComponentType<PanelProps> }> }
    > = {
      recipes: { extId: 'recipe', loader: loadRecipesPanel },
      quests: { extId: 'quest', loader: loadQuestbookPanel },
      planner: { extId: 'planner', loader: loadPlannerPanel },
      monitors: { extId: 'monitor', loader: loadMonitorPanel },
      chat: { extId: 'social', loader: loadChatPanel },
      alerts: { extId: 'alerts', loader: loadAlertsPanel },
      ai: { extId: 'ai', loader: loadAiPanel },
      gtswn: { extId: 'gtswn', loader: loadGtswnPanel },
      gtmb: { extId: 'gtmb', loader: loadGtmbPanel },
      drawers: { extId: 'storage_plus', requiredCapability: 'ext.storage_plus.functionalstorage', loader: loadStoragePlusPanel },
      gtsr: { extId: 'gtsr', loader: loadGtsrPanel }
    };
    if (extDedicatedMap[activeNav]) {
      const entry = extDedicatedMap[activeNav];
      if (!activeExtSet.has(entry.extId) || (entry.requiredCapability && !capSet.has(entry.requiredCapability))) {
        return <div class="card muted">扩展 <code>{entry.extId}</code> 当前未启用或未检测到对应模组，可在管理控制台查看状态。</div>;
      }
      return (
        <PanelErrorBoundary key={`ext-${activeNav}`} panelKey={`ext-${activeNav}`}>
          <LazyPanel key={`lazy-ext-${activeNav}`} loader={entry.loader} props={sharedPanelProps} />
        </PanelErrorBoundary>
      );
    }

    if (activeNav === 'power' || activeNav === 'gt' || activeNav === 'scanner') {
      if (!activeExtSet.has('gt')) {
        return <div class="card muted">扩展 <code>gt</code> 当前未启用，可在管理控制台启用。</div>;
      }
      const gtLoader =
        activeNav === 'power' ? loadGtPowerPanel : activeNav === 'gt' ? loadGtMachinesPanel : loadGtScannerPanel;
      return (
        <PanelErrorBoundary key={`gt-${activeNav}`} panelKey={`gt-${activeNav}`}>
          <LazyPanel key={`lazy-gt-${activeNav}`} loader={gtLoader} props={sharedPanelProps} />
        </PanelErrorBoundary>
      );
    }

    if (activeNav === 'storage') {
      if (!activeExtSet.has('ae')) {
        return <div class="card muted">扩展 <code>ae</code> 当前未启用，可在管理控制台启用。</div>;
      }
      const mergedProps: PanelProps = {
        ...sharedPanelProps,
        routeHint: { subTab: 'storage', stackFilter: 'all', craftableOnly: false, ...(routeHint || {}) }
      };
      return (
        <PanelErrorBoundary key="ae.terminal" panelKey="ae-storage">
          {getPanel('ae.terminal')!.render(mergedProps)}
        </PanelErrorBoundary>
      );
    }

    const aeDedicatedMap: Record<string, () => Promise<{ default: ComponentType<PanelProps> }>> = {
      fluids: loadAeFluidPanel,
      essentia: loadAeEssentiaPanel,
      cpus: loadAeCpuAnalyticsPanel,
      topology: loadAeTopologyPanel,
      patterns: loadAePatternWorkbenchPanel,
      ordering: loadAeOrderingPanel
    };
    if (aeDedicatedMap[activeNav]) {
      if (!activeExtSet.has('ae')) {
        return <div class="card muted">扩展 <code>ae</code> 当前未启用，可在管理控制台启用。</div>;
      }
      return (
        <PanelErrorBoundary key={`ae-${activeNav}`} panelKey={`ae-${activeNav}`}>
          <LazyPanel key={`lazy-ae-${activeNav}`} loader={aeDedicatedMap[activeNav]} props={sharedPanelProps} />
        </PanelErrorBoundary>
      );
    }

    return <PlannedWavePanel {...sharedPanelProps} navId={activeNav} />;
  }

  const sections: Array<{ key: NavItemDef['section']; i18nKey: string }> = [
    { key: 'overview', i18nKey: 'sec.overview' },
    { key: 'ae', i18nKey: 'sec.ae' },
    { key: 'gt', i18nKey: 'sec.gt' },
    { key: 'addons', i18nKey: 'sec.addons' },
    { key: 'collab', i18nKey: 'sec.collab' },
    { key: 'system', i18nKey: 'sec.system' }
  ];

  const isWideView = activeNav === 'rts' || activeNav === 'quests' || activeNav === 'topology' || activeNav === 'gtmb';

  return (
    <div class="gd-shell">
      <aside class={`gd-sidebar ${prefs.sidebarCollapsed ? 'collapsed' : ''}`}>
        <div class="gd-sidebar-brand">
          <PixelGdEmblem />
          {!prefs.sidebarCollapsed && (
            <div style="overflow:hidden;line-height:1.18">
              <div class="gd-brand-text">GridDeck</div>
              <div class="gd-brand-ver">GTNH v{modVersion}</div>
            </div>
          )}
        </div>

        <nav class="gd-nav-scroll">
          {sections.map((sec) => {
            const items = NAV_ITEMS.filter(
              (it) =>
                it.section === sec.key &&
                isNavItemVisible(it) &&
                (!prefs.simpleNavMode || SIMPLE_NAV_IDS.has(it.id))
            );
            if (items.length === 0) return null;
            const isGroupCollapsed = !prefs.sidebarCollapsed && Boolean(prefs.collapsedSections[sec.key]);
            const hasActiveChild = items.some((it) => it.id === activeNav);

            return (
              <div key={sec.key} class="gd-nav-group">
                {!prefs.sidebarCollapsed && (
                  <button
                    type="button"
                    class="gd-nav-sec-btn"
                    onClick={() => toggleSection(sec.key)}
                    style={hasActiveChild && isGroupCollapsed ? 'color:var(--accent)' : ''}
                  >
                    <span>{t(prefs.lang, sec.i18nKey)}</span>
                    <span style="font-size:0.85rem;opacity:0.75">{isGroupCollapsed ? '▸' : '▾'}</span>
                  </button>
                )}
                {!isGroupCollapsed &&
                  items.map((it) => (
                    <button
                      key={it.id}
                      type="button"
                      class={`gd-nav-item ${activeNav === it.id ? 'active' : ''}`}
                      title={
                        it.experimental
                          ? `${t(prefs.lang, `nav.${it.id}`)} (${isEn ? 'Experimental' : '实验'})`
                          : t(prefs.lang, `nav.${it.id}`)
                      }
                      onClick={() => navigate(it.id)}
                    >
                      <Icon name={it.icon} size={15} />
                      {!prefs.sidebarCollapsed && (
                        <>
                          <span class="gd-nav-label">{t(prefs.lang, `nav.${it.id}`)}</span>
                          {it.experimental && (
                            <span class="gd-nav-exp-badge">{isEn ? 'Exp' : '实验'}</span>
                          )}
                        </>
                      )}
                    </button>
                  ))}
              </div>
            );
          })}
        </nav>

        <div class="gd-sidebar-footer">
          {!prefs.sidebarCollapsed && (
            <button
              type="button"
              class={`gd-collapse-btn ${prefs.simpleNavMode ? 'active' : ''}`}
              title={
                prefs.simpleNavMode
                  ? isEn
                    ? `Show all ${visibleFullNavCount} navigation entries`
                    : `展开完整 ${visibleFullNavCount} 项侧栏菜单`
                  : isEn
                    ? 'Switch to Simple Mode (keep essential pages only)'
                    : '切换简洁模式（仅保留常用核心页面）'
              }
              onClick={() => setPrefs((p) => ({ ...p, simpleNavMode: !p.simpleNavMode }))}
            >
              <Icon name={prefs.simpleNavMode ? 'dashboard' : 'settings'} size={13} />
              <span>
                {prefs.simpleNavMode
                  ? isEn
                    ? `Full Menu (${visibleFullNavCount})`
                    : `完整菜单 (${visibleFullNavCount})`
                  : isEn
                    ? 'Simple Mode'
                    : '简洁模式'}
              </span>
            </button>
          )}
          <button
            type="button"
            class="gd-collapse-btn"
            title={prefs.sidebarCollapsed ? (isEn ? 'Expand sidebar' : '展开侧栏') : isEn ? 'Collapse sidebar' : '收起侧栏'}
            onClick={() => setPrefs((p) => ({ ...p, sidebarCollapsed: !p.sidebarCollapsed }))}
          >
            <Icon name={prefs.sidebarCollapsed ? 'chevronRight' : 'chevronLeft'} size={14} />
            {!prefs.sidebarCollapsed && <span>{isEn ? 'Collapse' : '收起菜单'}</span>}
          </button>
        </div>
      </aside>

      <div class="gd-main-col">
        {/* Slim 46px Industrial Topbar: Page Title + Network Selector | Status + User + Quick Settings */}
        <header class="gd-topbar">
          <div class="gd-topbar-left">
            <div class="gd-topbar-crumb">
              {currentNavDef && <Icon name={currentNavDef.icon} size={15} />}
              <span>{t(prefs.lang, `nav.${activeNav}`)}</span>
            </div>

            <select
              class="gd-net-select"
              value={selectedNetworkId}
              onChange={(e) => setSelectedNetworkId((e.target as HTMLSelectElement).value)}
              title={isEn ? 'Switch active AE/Base network' : '切换当前活跃网络'}
            >
              <option value="">{t(prefs.lang, 'noNetwork')}</option>
              {networks.map((n) => (
                <option key={n.networkId} value={n.networkId}>
                  {n.name}（{labelNetStatus(prefs.lang, n.status)}）
                </option>
              ))}
            </select>

            <button type="button" class="btn btn-icon" title={t(prefs.lang, 'refreshNetworks')} onClick={refreshNetworks}>
              <Icon name="refresh" size={13} />
            </button>

            {prefs.browsingMode && (
              <button
                type="button"
                class="badge b-warn"
                style="cursor:pointer"
                title={isEn ? 'Click to exit Browsing Mode' : '点击退出只读浏览模式'}
                onClick={() => setPrefs((p) => ({ ...p, browsingMode: false }))}
              >
                {isEn ? 'READ-ONLY' : '浏览模式'} ✕
              </button>
            )}
          </div>

          <div class="gd-topbar-right" ref={quickMenuRef}>
            <span
              class={`gd-conn-pill ${wsStatus === 'open' ? 'ok' : 'warn'}`}
              title={`${bwText} · ${isEn ? 'Tier' : '档位'} ${labelTier(prefs.lang, tierPreset)}${activeScale ? ` · ${labelExtName(prefs.lang, activeScale.ext)}:${labelScaleLevel(prefs.lang, activeScale.level)}` : ''}`}
            >
              <span class="gd-conn-dot" />
              <span>
                {wsStatus === 'open'
                  ? `${t(prefs.lang, 'connected')}${rttMs > 0 ? ` · ${rttMs}ms` : ''}`
                  : wsStatus === 'connecting'
                    ? t(prefs.lang, 'connecting')
                    : t(prefs.lang, 'disconnected')}
              </span>
            </span>

            <span class={`badge ${hello?.user.role === 'GUEST' ? 'b-warn' : hello?.user.op ? 'b-info' : ''}`}>
              {hello?.user.name || '…'}
              {hello?.user.op || hello?.user.role === 'GUEST'
                ? ` · ${labelRole(prefs.lang, hello?.user.role, hello?.user.op)}`
                : ''}
            </span>

            <button
              type="button"
              class={`btn btn-icon ${quickMenuOpen ? 'active' : ''}`}
              title={isEn ? 'Quick Preferences (Theme / Font / Surface / Tier)' : '快捷偏好（主题 / 质感 / 字号 / 语言 / 档位）'}
              onClick={() => setQuickMenuOpen((v) => !v)}
            >
              <Icon name="settings" size={14} />
            </button>

            <button type="button" class="btn btn-xs" onClick={logout}>
              {t(prefs.lang, 'logout')}
            </button>

            {quickMenuOpen && (
              <div class="gd-quick-popover">
                <div class="gd-quick-row">
                  <strong style="color:var(--accent)">
                    {isEn ? 'Quick Appearance & Controls' : '快捷外观与中枢控制'}
                  </strong>
                  <span class="muted mono-sm" style="font-size:0.85rem">{bwText}</span>
                </div>

                <div class="gd-quick-divider" />

                <div class="gd-quick-row">
                  <span class="muted">{isEn ? 'Theme' : '界面主题'}</span>
                  <select
                    style="padding:3px 7px;font-size:0.86rem;max-width:176px"
                    value={prefs.theme}
                    onChange={(e) => setPrefs((p) => ({ ...p, theme: (e.target as HTMLSelectElement).value as ThemePresetId }))}
                  >
                    <optgroup label={isEn ? 'Light / Airy' : '浅色清爽系'}>
                      {THEME_PRESETS.filter((tp) => tp.category === 'light').map((tp) => (
                        <option key={tp.id} value={tp.id}>
                          {isEn ? tp.labelEn : tp.labelZh}
                        </option>
                      ))}
                    </optgroup>
                    <optgroup label={isEn ? 'Soft Dark' : '柔灰轻暗系'}>
                      {THEME_PRESETS.filter((tp) => tp.category === 'soft').map((tp) => (
                        <option key={tp.id} value={tp.id}>
                          {isEn ? tp.labelEn : tp.labelZh}
                        </option>
                      ))}
                    </optgroup>
                    <optgroup label={isEn ? 'GTNH Industrial Dark' : '经典工业深色系'}>
                      {THEME_PRESETS.filter((tp) => tp.category === 'dark').map((tp) => (
                        <option key={tp.id} value={tp.id}>
                          {isEn ? tp.labelEn : tp.labelZh}
                        </option>
                      ))}
                    </optgroup>
                    <option value="custom">{isEn ? 'Custom Theme…' : '自定义主题配色…'}</option>
                  </select>
                </div>

                <div class="gd-quick-row">
                  <span class="muted">{isEn ? 'Surface' : '界面质感'}</span>
                  <div class="gd-seg">
                    {([
                      ['soft', '轻盈', 'Soft'],
                      ['industrial', '立体', '3D'],
                      ['flat', '扁平', 'Flat']
                    ] as Array<[SurfaceStyleId, string, string]>).map(([id, zh, en]) => (
                      <button
                        key={id}
                        type="button"
                        class={`gd-seg-btn ${prefs.surfaceStyle === id ? 'active' : ''}`}
                        onClick={() => setPrefs((p) => ({ ...p, surfaceStyle: id }))}
                      >
                        {isEn ? en : zh}
                      </button>
                    ))}
                  </div>
                </div>

                <div class="gd-quick-row">
                  <span class="muted">{isEn ? 'Font Size' : '字体大小'}</span>
                  <div class="gd-seg">
                    <button
                      type="button"
                      class="gd-seg-btn"
                      disabled={prefs.fontSize <= 12.5}
                      onClick={() => setPrefs((p) => ({ ...p, fontSize: Math.max(12.5, Math.round((p.fontSize - 0.5) * 2) / 2) }))}
                    >
                      A-
                    </button>
                    <span class="gd-seg-btn" style="cursor:default;color:var(--text)">
                      {prefs.fontSize}px
                    </span>
                    <button
                      type="button"
                      class="gd-seg-btn"
                      disabled={prefs.fontSize >= 20}
                      onClick={() => setPrefs((p) => ({ ...p, fontSize: Math.min(20, Math.round((p.fontSize + 0.5) * 2) / 2) }))}
                    >
                      A+
                    </button>
                  </div>
                </div>

                <div class="gd-quick-row">
                  <span class="muted">{isEn ? 'Language' : '界面语言'}</span>
                  <div class="gd-seg">
                    <button
                      type="button"
                      class={`gd-seg-btn ${prefs.lang === 'zh' ? 'active' : ''}`}
                      onClick={() => setPrefs((p) => ({ ...p, lang: 'zh' }))}
                    >
                      中
                    </button>
                    <button
                      type="button"
                      class={`gd-seg-btn ${prefs.lang === 'en' ? 'active' : ''}`}
                      onClick={() => setPrefs((p) => ({ ...p, lang: 'en' }))}
                    >
                      EN
                    </button>
                  </div>
                </div>

                <div class="gd-quick-row">
                  <span class="muted">{isEn ? 'Bandwidth Tier' : '传输档位'}</span>
                  <div class="gd-seg">
                    {TIER_ORDER.map((tier, idx) => (
                      <button
                        key={tier}
                        type="button"
                        class={`gd-seg-btn ${tierPreset === tier ? 'active' : ''}`}
                        disabled={idx + 1 > maxRank}
                        title={labelTier(prefs.lang, tier)}
                        onClick={() => void applyTier(tier)}
                      >
                        {tier}
                      </button>
                    ))}
                    <button
                      type="button"
                      class={`gd-seg-btn ${tierPreset === 'CUSTOM' ? 'active' : ''}`}
                      title={isEn ? 'Custom Tier Parameters' : '自定义传输参数'}
                      onClick={() => {
                        setQuickMenuOpen(false);
                        setDrawerOpen(true);
                      }}
                    >
                      {isEn ? 'C' : '自'}
                    </button>
                  </div>
                </div>

                <div class="gd-quick-row">
                  <label class="rts-check" style="font-size:0.86rem">
                    <input
                      type="checkbox"
                      checked={prefs.simpleNavMode}
                      onChange={(e) => setPrefs((p) => ({ ...p, simpleNavMode: (e.target as HTMLInputElement).checked }))}
                    />
                    <span>{isEn ? 'Simple Nav Mode' : '简洁导航模式'}</span>
                  </label>
                  <span class="muted mono-sm" style="font-size:0.86rem">
                    {prefs.simpleNavMode ? (isEn ? 'Core' : '精简') : isEn ? `All ${visibleFullNavCount}` : `全部 ${visibleFullNavCount}`}
                  </span>
                </div>

                <div class="gd-quick-row">
                  <label class="rts-check" style="font-size:0.86rem">
                    <input
                      type="checkbox"
                      checked={prefs.browsingMode}
                      onChange={(e) => setPrefs((p) => ({ ...p, browsingMode: (e.target as HTMLInputElement).checked }))}
                    />
                    <span>{isEn ? 'Read-Only Browsing' : '只读浏览模式'}</span>
                  </label>
                  <button type="button" class="btn btn-xs" onClick={toggleFullscreen}>
                    <Icon name="expand" size={12} />
                    <span>{t(prefs.lang, 'fullscreen')}</span>
                  </button>
                </div>

                <div class="gd-quick-divider" />

                <div class="gd-quick-row">
                  <button
                    type="button"
                    class="btn btn-xs"
                    style="width:100%"
                    onClick={() => navigate('settings')}
                  >
                    {isEn ? 'Open Full Theme & Font Studio →' : '打开完整主题、配色与字体设置 →'}
                  </button>
                </div>
              </div>
            )}
          </div>
        </header>

        <main class={`gd-content ${isWideView ? 'content-wide' : ''}`}>
          {staleBundleVer && (
            <div
              class="card"
              style="border-color:var(--cyan);border-left:3px solid var(--cyan);padding:9px 13px;display:flex;justify-content:space-between;align-items:center;gap:10px"
            >
              <span>
                {isEn
                  ? `Server upgraded to v${staleBundleVer} (browser cached v${UI_BUNDLE_VERSION}). Refresh to load latest UI.`
                  : `检测到服务端已升级至 v${staleBundleVer}（当前标签页缓存为 v${UI_BUNDLE_VERSION}），请刷新加载新版界面。`}
              </span>
              <button type="button" class="btn primary btn-xs" onClick={() => window.location.reload()}>
                {isEn ? 'Refresh Now' : '立即刷新'}
              </button>
            </div>
          )}
          {toast && (
            <div
              class="card"
              style="border-color:var(--amber);border-left:3px solid var(--amber);padding:9px 13px;display:flex;justify-content:space-between;align-items:center;gap:10px"
            >
              <span>{toast}</span>
              <button type="button" class="btn btn-xs" onClick={() => setToast('')}>
                {isEn ? 'Dismiss' : '知道了'}
              </button>
            </div>
          )}
          {renderMainContent()}
        </main>
      </div>

      {drawerOpen && hello && (
        <CustomTierDrawer
          lang={prefs.lang}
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
