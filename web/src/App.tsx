import { ComponentType } from 'preact';
import { useEffect, useRef, useState } from 'preact/hooks';
import { socket } from './core/GridDeckSocket';
import { clearPersonalAiKey, isBrowserNotifyEnabled } from './core/notify';
import {
  getPanel,
  PanelErrorBoundary,
  PanelProps,
  registerPanel,
  RouteHint,
  RtsFocusTarget,
  UiLang
} from './core/panelRegistry';
import { HelloMessage, isProtocolCompatible, NetworkDirectoryItem, ScaleReportMessage, TierPreset } from './core/protocol';
import {
  labelExtName,
  labelExtState,
  labelNetStatus,
  labelRole,
  labelScaleLevel,
  labelTier,
  t,
  tr
} from './core/i18n';
import {
  applyThemeToDocument,
  applyThemeWithStylePack,
  DashboardStyleId,
  DashboardWidgetConfig,
  loadUiPrefs,
  NavLayoutId,
  saveUiPrefs,
  SurfaceStyleId,
  THEME_PRESETS,
  UiPrefs
} from './core/uiPrefs';
import { LoginView } from './shell/LoginView';
import { CustomTierDrawer } from './shell/CustomTierDrawer';
import { Icon } from './shell/icons';
import { ExamplePanel } from './panels/example/ExamplePanel';

const loadAiCopilotDrawer = () => import('./shell/AiCopilotDrawer');

function LazyPanel<P extends object>({
  loader,
  props,
  lang
}: {
  loader: () => Promise<{ default: ComponentType<P> }>;
  props: P;
  lang?: UiLang;
}) {
  const [loaded, setLoaded] = useState<{
    loader: () => Promise<{ default: ComponentType<P> }>;
    Comp: ComponentType<P>;
  } | null>(null);
  const [loadErr, setLoadErr] = useState<string | null>(null);
  useEffect(() => {
    let alive = true;
    setLoadErr(null);
    loader()
      .then((m) => {
        if (alive) setLoaded({ loader, Comp: m.default });
      })
      .catch((e: unknown) => {
        if (alive) setLoadErr(e instanceof Error ? e.message : String(e));
      });
    return () => {
      alive = false;
    };
  }, [loader]);
  if (loadErr) {
    return (
      <div class="card error-boundary">
        {t(lang, 'shell.moduleLoadFailed')}：{loadErr}
      </div>
    );
  }
  if (!loaded || loaded.loader !== loader) {
    return <div class="card muted">{t(lang, 'shell.loadingModule')}</div>;
  }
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
  title: 'AE Terminal',
  extId: 'ae',
  render: (props) => <LazyPanel loader={loadAePanel} props={props} lang={props.lang} />
});

registerPanel({
  key: 'rts.sandbox',
  title: '3D RTS Sandbox',
  extId: 'rts',
  render: (props) => <LazyPanel loader={loadRtsPanel} props={props} lang={props.lang} />
});

registerPanel({
  key: 'vehicle.hangar',
  title: 'Vehicle Hangar',
  extId: 'vehicle',
  render: (props) => <LazyPanel loader={loadVehiclePanel} props={props} lang={props.lang} />
});

registerPanel({
  key: 'example.demo',
  title: 'Example Panel',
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
const UI_BUNDLE_VERSION = typeof __APP_VERSION__ === 'string' && __APP_VERSION__ ? __APP_VERSION__ : '2.7.0';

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

interface AuthMeResponse {
  authenticated?: boolean;
  allowLocalNoAuth?: boolean;
  wsEndpoint?: string;
  modVersion?: string;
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
  const [mobileNavOpen, setMobileNavOpen] = useState(false);
  const [dockOpenSection, setDockOpenSection] = useState<NavItemDef['section'] | null>(null);
  const [dockPopoverTop, setDockPopoverTop] = useState<number>(64);
  const [toast, setToast] = useState('');
  const [bwText, setBwText] = useState('0.0 KB/s · 0ms');
  const [rttMs, setRttMs] = useState(0);

  const quickMenuRef = useRef<HTMLDivElement | null>(null);
  const dockRef = useRef<HTMLElement | null>(null);
  const lastNavBySectionRef = useRef<Partial<Record<NavItemDef['section'], string>>>({});
  const langRef = useRef<UiLang>(prefs.lang);
  langRef.current = prefs.lang;

  useEffect(() => {
    applyThemeToDocument(prefs);
    saveUiPrefs(prefs);
    socket.setLang(prefs.lang);
  }, [prefs]);

  useEffect(() => {
    const def = NAV_ITEMS.find((it) => it.id === activeNav);
    if (def) {
      lastNavBySectionRef.current[def.section] = def.id;
    }
  }, [activeNav]);

  useEffect(() => {
    if (!quickMenuOpen) return;
    const onDocClick = (e: MouseEvent) => {
      const target = e.target as HTMLElement | null;
      if (target && target.closest('[data-quick-trigger="1"]')) {
        return;
      }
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

  useEffect(() => {
    if (!dockOpenSection) return;
    const onDocClick = (e: MouseEvent) => {
      if (dockRef.current && !dockRef.current.contains(e.target as Node)) {
        setDockOpenSection(null);
      }
    };
    const onKey = (e: KeyboardEvent) => {
      if (e.key === 'Escape') setDockOpenSection(null);
    };
    document.addEventListener('mousedown', onDocClick);
    document.addEventListener('keydown', onKey);
    return () => {
      document.removeEventListener('mousedown', onDocClick);
      document.removeEventListener('keydown', onKey);
    };
  }, [dockOpenSection]);

  useEffect(() => {
    if (prefs.navLayout !== 'floating_dock') {
      setDockOpenSection(null);
    }
  }, [prefs.navLayout]);

  useEffect(() => {
    if (!mobileNavOpen) return;
    const onKey = (e: KeyboardEvent) => {
      if (e.key === 'Escape') setMobileNavOpen(false);
    };
    document.addEventListener('keydown', onKey);
    return () => document.removeEventListener('keydown', onKey);
  }, [mobileNavOpen]);

  async function checkMe() {
    try {
      const resp = await fetch('/api/auth/me');
      const data = (await resp.json()) as AuthMeResponse;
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
    void checkMe();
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
      const activeLang = langRef.current;
      if (msg.type === 'hello') {
        const h = msg as unknown as HelloMessage;
        if (!isProtocolCompatible(h.protocolVersion)) {
          setToast(
            tr(
              activeLang,
              `协议主版本不兼容: ${h.protocolVersion}`,
              `Incompatible protocol major version: ${h.protocolVersion}`
            )
          );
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
        const extLabel = labelExtName(activeLang, String(msg.id));
        const stLabel = labelExtState(activeLang, String(msg.state));
        const reason = msg.reason ? String(msg.reason) : '';
        setToast(
          tr(
            activeLang,
            `扩展「${extLabel}」状态变为「${stLabel}」${reason ? `：${reason}` : ''}`,
            `Extension "${extLabel}" changed state to "${stLabel}"${reason ? `: ${reason}` : ''}`
          )
        );
      } else if (msg.type === 'scale.report') {
        const sr = msg as unknown as ScaleReportMessage;
        setScales((prev) => [sr, ...prev.filter((x) => !(x.ext === sr.ext && x.target === sr.target))]);
      } else if (msg.type === 'ext.alerts.alert.fired') {
        const ap = (msg.payload || {}) as Record<string, unknown>;
        const sev = String(ap.severity || 'warn').toUpperCase();
        const title = String(ap.title || ap.ruleName || t(activeLang, 'shell.systemAlert'));
        const body = String(ap.message || '');
        setToast(`[${sev}] ${title}${body ? ` — ${body}` : ''}`);
        try {
          if (
            typeof Notification !== 'undefined' &&
            Notification.permission === 'granted' &&
            isBrowserNotifyEnabled()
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

  // Reference-counted global subscription to live alerts when ext.alerts is enabled
  useEffect(() => {
    if (!authed || !hello) return;
    const alertsEnabled = (hello.extensions || []).some((e) => e.id === 'alerts' && e.state === 'ENABLED');
    if (!alertsEnabled) return;
    return socket.subscribeTopic('ext.alerts:live', { wantBinary: false });
  }, [authed, hello]);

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
      const label = labelTier(prefs.lang, eff);
      setToast(
        tr(
          prefs.lang,
          `档位已被服主上限钳制为 ${label}`,
          `Bandwidth tier was clamped by server policy to ${label}`
        )
      );
    }
  }

  async function logout() {
    clearPersonalAiKey();
    try {
      await fetch('/api/auth/logout', { method: 'POST' });
    } finally {
      socket.disconnect();
      setHello(null);
      setAuthed(false);
      setMobileNavOpen(false);
      setQuickMenuOpen(false);
      setDockOpenSection(null);
    }
  }

  function navigate(navId: string, hint?: RouteHint) {
    setActiveNav(navId);
    setRouteHint(hint);
    setQuickMenuOpen(false);
    setMobileNavOpen(false);
    setDockOpenSection(null);
  }

  function focusInRts(target: RtsFocusTarget) {
    setRtsFocusTarget({ ...target });
    setActiveNav('rts');
    setRouteHint(undefined);
    setMobileNavOpen(false);
    setDockOpenSection(null);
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
            <span class="muted">{t(prefs.lang, 'shell.connectingHub')}</span>
          </div>
        </div>
      </div>
    );
  }

  if (!authed) {
    return (
      <LoginView
        allowLocalNoAuth={allowLocal}
        modVersion={modVersion}
        lang={prefs.lang}
        onChangeLang={(nextLang) => setPrefs((p) => ({ ...p, lang: nextLang }))}
        onLoggedIn={() => void checkMe()}
      />
    );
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
  const sidebarCompact = prefs.sidebarCollapsed && !mobileNavOpen;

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

  function renderExtDisabledCard(extId: string, missingHint = false) {
    return (
      <div class="card muted">
        {isEn ? 'Extension ' : '扩展 '}
        <code>{extId}</code>{' '}
        {missingHint ? t(prefs.lang, 'shell.extMissing') : t(prefs.lang, 'shell.extDisabled')}
      </div>
    );
  }

  function renderMainContent() {
    if (!hello) {
      return (
        <div class="card">
          <span class="muted">{t(prefs.lang, 'shell.waitingHello')}</span>
        </div>
      );
    }

    if (activeNav === 'dashboard') {
      return (
        <PanelErrorBoundary key="dashboard" panelKey="dashboard" lang={prefs.lang}>
          <LazyPanel
            key="lazy-dashboard"
            loader={loadDashboardPanel}
            lang={prefs.lang}
            props={{
              ...sharedPanelProps,
              widgets: prefs.dashboardWidgets,
              onChangeWidgets: (next: DashboardWidgetConfig[]) => setPrefs((p) => ({ ...p, dashboardWidgets: next })),
              prefs,
              onUpdatePrefs: (next: UiPrefs) => setPrefs(next)
            }}
          />
        </PanelErrorBoundary>
      );
    }

    if (activeNav === 'admin' && hello.user.op) {
      return (
        <PanelErrorBoundary key="admin" panelKey="admin" lang={prefs.lang}>
          <LazyPanel key="lazy-admin" loader={loadAdminConsolePanel} props={sharedPanelProps} lang={prefs.lang} />
        </PanelErrorBoundary>
      );
    }

    if (activeNav === 'settings') {
      return (
        <PanelErrorBoundary key="settings" panelKey="settings" lang={prefs.lang}>
          <LazyPanel
            key="lazy-settings"
            loader={loadSettingsPanel}
            lang={prefs.lang}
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
        return renderExtDisabledCard('rts');
      }
      return (
        <PanelErrorBoundary key="rts.sandbox" panelKey="rts.sandbox" lang={prefs.lang}>
          {getPanel('rts.sandbox')!.render(sharedPanelProps)}
        </PanelErrorBoundary>
      );
    }

    if (activeNav === 'vehicles') {
      if (!activeExtSet.has('vehicle')) {
        return renderExtDisabledCard('vehicle');
      }
      return (
        <PanelErrorBoundary key="vehicle.hangar" panelKey="vehicle.hangar" lang={prefs.lang}>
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
      drawers: {
        extId: 'storage_plus',
        requiredCapability: 'ext.storage_plus.functionalstorage',
        loader: loadStoragePlusPanel
      },
      gtsr: { extId: 'gtsr', loader: loadGtsrPanel }
    };
    if (extDedicatedMap[activeNav]) {
      const entry = extDedicatedMap[activeNav];
      if (!activeExtSet.has(entry.extId) || (entry.requiredCapability && !capSet.has(entry.requiredCapability))) {
        return renderExtDisabledCard(entry.extId, true);
      }
      return (
        <PanelErrorBoundary key={`ext-${activeNav}`} panelKey={`ext-${activeNav}`} lang={prefs.lang}>
          <LazyPanel key={`lazy-ext-${activeNav}`} loader={entry.loader} props={sharedPanelProps} lang={prefs.lang} />
        </PanelErrorBoundary>
      );
    }

    if (activeNav === 'power' || activeNav === 'gt' || activeNav === 'scanner') {
      if (!activeExtSet.has('gt')) {
        return renderExtDisabledCard('gt');
      }
      const gtLoader =
        activeNav === 'power' ? loadGtPowerPanel : activeNav === 'gt' ? loadGtMachinesPanel : loadGtScannerPanel;
      return (
        <PanelErrorBoundary key={`gt-${activeNav}`} panelKey={`gt-${activeNav}`} lang={prefs.lang}>
          <LazyPanel key={`lazy-gt-${activeNav}`} loader={gtLoader} props={sharedPanelProps} lang={prefs.lang} />
        </PanelErrorBoundary>
      );
    }

    if (activeNav === 'storage') {
      if (!activeExtSet.has('ae')) {
        return renderExtDisabledCard('ae');
      }
      const mergedProps: PanelProps = {
        ...sharedPanelProps,
        routeHint: { subTab: 'storage', stackFilter: 'all', craftableOnly: false, ...(routeHint || {}) }
      };
      return (
        <PanelErrorBoundary key="ae.terminal" panelKey="ae-storage" lang={prefs.lang}>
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
        return renderExtDisabledCard('ae');
      }
      return (
        <PanelErrorBoundary key={`ae-${activeNav}`} panelKey={`ae-${activeNav}`} lang={prefs.lang}>
          <LazyPanel
            key={`lazy-ae-${activeNav}`}
            loader={aeDedicatedMap[activeNav]}
            props={sharedPanelProps}
            lang={prefs.lang}
          />
        </PanelErrorBoundary>
      );
    }

    return (
      <div class="card" style="max-width:640px">
        <h3>{t(prefs.lang, 'shell.navUnavailableTitle')}</h3>
        <p class="muted">
          {t(prefs.lang, 'shell.navUnavailableDesc')} (<code>{activeNav}</code>)
        </p>
        <button type="button" class="btn primary" onClick={() => navigate('dashboard')}>
          {t(prefs.lang, 'wave.openDash')}
        </button>
      </div>
    );
  }

  const sections: Array<{ key: NavItemDef['section']; i18nKey: string; icon: string }> = [
    { key: 'overview', i18nKey: 'sec.overview', icon: 'dashboard' },
    { key: 'ae', i18nKey: 'sec.ae', icon: 'storage' },
    { key: 'gt', i18nKey: 'sec.gt', icon: 'gt' },
    { key: 'addons', i18nKey: 'sec.addons', icon: 'addons' },
    { key: 'collab', i18nKey: 'sec.collab', icon: 'spark' },
    { key: 'system', i18nKey: 'sec.system', icon: 'settings' }
  ];

  const visibleSections = sections
    .map((sec) => ({
      ...sec,
      items: NAV_ITEMS.filter(
        (it) =>
          it.section === sec.key &&
          isNavItemVisible(it) &&
          (!prefs.simpleNavMode || SIMPLE_NAV_IDS.has(it.id))
      )
    }))
    .filter((sec) => sec.items.length > 0);

  const activeSectionKey: NavItemDef['section'] =
    currentNavDef && visibleSections.some((s) => s.key === currentNavDef.section)
      ? currentNavDef.section
      : visibleSections[0]?.key || 'overview';
  const activeSectionObj = visibleSections.find((s) => s.key === activeSectionKey);
  const activeSectionItems = activeSectionObj?.items || [];

  const navLayout: NavLayoutId = prefs.navLayout || 'classic';
  const aiEnabled = activeExtSet.has('ai');
  const isWideView = activeNav === 'rts' || activeNav === 'quests' || activeNav === 'topology' || activeNav === 'gtmb';

  const studioThemes = THEME_PRESETS.filter((tp) => tp.category === 'studio');
  const classicThemes = THEME_PRESETS.filter((tp) => tp.category !== 'studio');
  const activeThemeMeta = THEME_PRESETS.find((tp) => tp.id === prefs.theme);
  const activeThemeLabel =
    prefs.theme === 'custom'
      ? t(prefs.lang, 'shell.themeCustom')
      : activeThemeMeta
        ? isEn
          ? activeThemeMeta.labelEn
          : activeThemeMeta.labelZh
        : prefs.theme;

  function navigateToSection(secKey: NavItemDef['section']) {
    const sec = visibleSections.find((s) => s.key === secKey);
    if (!sec || sec.items.length === 0) return;
    if (activeSectionKey === secKey && sec.items.some((it) => it.id === activeNav)) {
      return;
    }
    const remembered = lastNavBySectionRef.current[secKey];
    const target =
      (remembered && sec.items.find((it) => it.id === remembered)) || sec.items[0];
    navigate(target.id);
  }

  function renderNetworkSelector(compact = false) {
    return (
      <>
        <select
          class="gd-net-select"
          style={compact ? 'max-width:156px;flex:0 1 142px' : undefined}
          value={selectedNetworkId}
          onChange={(e) => setSelectedNetworkId((e.target as HTMLSelectElement).value)}
          title={t(prefs.lang, 'shell.switchNetwork')}
        >
          <option value="">{t(prefs.lang, 'noNetwork')}</option>
          {networks.map((n) => (
            <option key={n.networkId} value={n.networkId}>
              {isEn
                ? `${n.name} (${labelNetStatus(prefs.lang, n.status)})`
                : `${n.name}（${labelNetStatus(prefs.lang, n.status)}）`}
            </option>
          ))}
        </select>

        <button
          type="button"
          class="btn btn-icon"
          title={t(prefs.lang, 'refreshNetworks')}
          aria-label={t(prefs.lang, 'refreshNetworks')}
          onClick={() => void refreshNetworks()}
        >
          <Icon name="refresh" size={13} />
        </button>

        {prefs.browsingMode && (
          <button
            type="button"
            class="badge b-warn"
            style="cursor:pointer"
            title={t(prefs.lang, 'shell.exitReadOnly')}
            onClick={() => setPrefs((p) => ({ ...p, browsingMode: false }))}
          >
            {t(prefs.lang, 'shell.readOnlyBadge')} ✕
          </button>
        )}
      </>
    );
  }

  function renderQuickPopover() {
    return (
      <div
        class="gd-quick-popover"
        style="width:342px;max-height:calc(100vh - 64px);overflow-y:auto"
      >
        <div class="gd-quick-row">
          <strong style="color:var(--accent)">{t(prefs.lang, 'shell.quickHeader')}</strong>
          <span class="muted mono-sm" style="font-size:0.82rem">{bwText}</span>
        </div>

        <div class="gd-quick-divider" />

        {/* Studio Style Packs (6) */}
        <div style="display:flex;flex-direction:column;gap:6px">
          <div class="gd-quick-row">
            <span style="font-size:0.82rem;font-weight:700;color:var(--text)">
              {tr(prefs.lang, `全新视觉风格 (${studioThemes.length} 套)`, `Studio Style Packs (${studioThemes.length})`)}
            </span>
            <span class="muted" style="font-size:0.75rem">
              {tr(prefs.lang, '含推荐布局', 'With layout')}
            </span>
          </div>
          <div style="display:grid;grid-template-columns:repeat(2, minmax(0, 1fr));gap:6px">
            {studioThemes.map((tp) => {
              const active = prefs.theme === tp.id;
              return (
                <button
                  key={tp.id}
                  type="button"
                  title={isEn ? tp.descEn : tp.descZh}
                  onClick={() => setPrefs((p) => applyThemeWithStylePack(p, tp.id, true))}
                  style={`display:flex;flex-direction:column;gap:4px;padding:6px 8px;border-radius:var(--radius-sm, 6px);border:1px solid ${active ? 'var(--accent)' : 'var(--border)'};background:${active ? 'var(--accent-dim)' : 'var(--slot-bg)'};color:var(--text);cursor:pointer;text-align:left;transition:border-color 0.12s`}
                >
                  <div style="display:flex;align-items:center;justify-content:space-between;gap:4px">
                    <span style="display:inline-flex;gap:3px;align-items:center">
                      {tp.swatches.map((hex, i) => (
                        <span
                          key={i}
                          class="gd-swatch"
                          style={`background:${hex};width:10px;height:10px;border-radius:50%`}
                        />
                      ))}
                    </span>
                    {(tp.badgeZh || tp.badgeEn) && (
                      <span
                        class="mono-sm"
                        style="font-size:0.68rem;color:var(--accent);white-space:nowrap"
                      >
                        {isEn ? tp.badgeEn : tp.badgeZh}
                      </span>
                    )}
                  </div>
                  <span style="font-size:0.78rem;font-weight:600;white-space:nowrap;overflow:hidden;text-overflow:ellipsis;width:100%">
                    {isEn ? tp.labelEn : tp.labelZh}
                  </span>
                </button>
              );
            })}
          </div>
        </div>

        {/* Classic Preserved Themes Compact Swatches */}
        <div style="display:flex;flex-direction:column;gap:5px">
          <div class="gd-quick-row">
            <span class="muted" style="font-size:0.8rem;font-weight:600">
              {tr(prefs.lang, '经典保留主题', 'Classic Themes')}
            </span>
            <span class="muted" style="font-size:0.75rem;max-width:168px;overflow:hidden;text-overflow:ellipsis;white-space:nowrap">
              {activeThemeLabel}
            </span>
          </div>
          <div style="display:grid;grid-template-columns:repeat(5, minmax(0, 1fr));gap:5px">
            {classicThemes.map((tp) => {
              const active = prefs.theme === tp.id;
              return (
                <button
                  key={tp.id}
                  type="button"
                  title={isEn ? `${tp.labelEn} — ${tp.descEn}` : `${tp.labelZh} — ${tp.descZh}`}
                  aria-label={isEn ? tp.labelEn : tp.labelZh}
                  onClick={() => setPrefs((p) => applyThemeWithStylePack(p, tp.id, false))}
                  style={`display:flex;align-items:center;justify-content:center;gap:2px;padding:5px 4px;border-radius:var(--radius-sm, 5px);border:1px solid ${active ? 'var(--accent)' : 'var(--border)'};background:${tp.swatches[0]};cursor:pointer;box-shadow:${active ? '0 0 0 1px var(--accent)' : 'none'}`}
                >
                  <span style={`width:9px;height:9px;border-radius:2px;background:${tp.swatches[1]};border:1px solid rgba(128,128,128,0.35)`} />
                  <span style={`width:9px;height:9px;border-radius:50%;background:${tp.swatches[2]}`} />
                </button>
              );
            })}
          </div>
        </div>

        <div class="gd-quick-divider" />

        {/* 1-Click Navigation Layout Toggle */}
        <div class="gd-quick-row">
          <span class="muted">{tr(prefs.lang, '导航布局', 'Nav Layout')}</span>
          <div class="gd-seg">
            {([
              ['classic', '经典侧栏', 'Classic'],
              ['topnav', '顶部导航', 'TopNav'],
              ['floating_dock', '悬浮 Dock', 'Dock']
            ] as Array<[NavLayoutId, string, string]>).map(([id, zh, en]) => (
              <button
                key={id}
                type="button"
                class={`gd-seg-btn ${navLayout === id ? 'active' : ''}`}
                onClick={() => setPrefs((p) => ({ ...p, navLayout: id }))}
              >
                {isEn ? en : zh}
              </button>
            ))}
          </div>
        </div>

        {/* 1-Click Dashboard Style Toggle */}
        <div class="gd-quick-row">
          <span class="muted">{tr(prefs.lang, '仪表盘风格', 'Dashboard')}</span>
          <div class="gd-seg">
            {([
              ['bento', 'Bento 驾驶舱', 'Bento'],
              ['classic', '经典卡片', 'Classic']
            ] as Array<[DashboardStyleId, string, string]>).map(([id, zh, en]) => (
              <button
                key={id}
                type="button"
                class={`gd-seg-btn ${(prefs.dashboardStyle || 'classic') === id ? 'active' : ''}`}
                onClick={() => setPrefs((p) => ({ ...p, dashboardStyle: id }))}
              >
                {isEn ? en : zh}
              </button>
            ))}
          </div>
        </div>

        <div class="gd-quick-row">
          <span class="muted">{t(prefs.lang, 'shell.surface')}</span>
          <div class="gd-seg">
            {([
              ['soft', '轻盈', 'Soft'],
              ['industrial', '立体', '3D'],
              ['flat', '扁平', 'Flat'],
              ['glass', '玻璃', 'Glass']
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
          <span class="muted">{t(prefs.lang, 'shell.fontSize')}</span>
          <div class="gd-seg">
            <button
              type="button"
              class="gd-seg-btn"
              disabled={prefs.fontSize <= 12.5}
              onClick={() =>
                setPrefs((p) => ({ ...p, fontSize: Math.max(12.5, Math.round((p.fontSize - 0.5) * 2) / 2) }))
              }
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
              onClick={() =>
                setPrefs((p) => ({ ...p, fontSize: Math.min(20, Math.round((p.fontSize + 0.5) * 2) / 2) }))
              }
            >
              A+
            </button>
          </div>
        </div>

        <div class="gd-quick-row">
          <span class="muted">{t(prefs.lang, 'shell.language')}</span>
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
          <span class="muted">{t(prefs.lang, 'shell.bandwidthTier')}</span>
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
              title={t(prefs.lang, 'shell.customTierTitle')}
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
              onChange={(e) =>
                setPrefs((p) => ({ ...p, simpleNavMode: (e.target as HTMLInputElement).checked }))
              }
            />
            <span>{t(prefs.lang, 'shell.simpleNavMode')}</span>
          </label>
          <span class="muted mono-sm" style="font-size:0.84rem">
            {prefs.simpleNavMode
              ? isEn
                ? 'Core'
                : '精简'
              : isEn
                ? `All ${visibleFullNavCount}`
                : `全部 ${visibleFullNavCount}`}
          </span>
        </div>

        <div class="gd-quick-row">
          <label class="rts-check" style="font-size:0.86rem">
            <input
              type="checkbox"
              checked={prefs.browsingMode}
              onChange={(e) =>
                setPrefs((p) => ({ ...p, browsingMode: (e.target as HTMLInputElement).checked }))
              }
            />
            <span>{t(prefs.lang, 'shell.readOnlyBrowsing')}</span>
          </label>
          <button type="button" class="btn btn-xs" onClick={toggleFullscreen}>
            <Icon name="expand" size={12} />
            <span>{t(prefs.lang, 'fullscreen')}</span>
          </button>
        </div>

        <div class="gd-quick-divider" />

        <div class="gd-quick-row" style="gap:6px">
          <button
            type="button"
            class="btn btn-xs"
            style="white-space:nowrap"
            title={tr(prefs.lang, '一键恢复经典柔雾石板主题 + 经典侧栏 + 经典卡片仪表盘', 'Reset to Classic Soft Slate theme, sidebar & dashboard')}
            onClick={() => setPrefs((p) => applyThemeWithStylePack(p, 'gtnh-soft-slate', true))}
          >
            {tr(prefs.lang, '恢复经典外观', 'Restore Classic')}
          </button>
          <button
            type="button"
            class="btn btn-xs"
            style="flex:1;justify-content:center"
            onClick={() => navigate('settings')}
          >
            {tr(prefs.lang, '完整设置 →', 'All Settings →')}
          </button>
        </div>
      </div>
    );
  }

  function renderTopbarRightControls(includeNetwork = false) {
    return (
      <div class="gd-topbar-right" ref={quickMenuRef}>
        {includeNetwork && renderNetworkSelector(true)}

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

        <button
          type="button"
          class={`btn btn-xs ${prefs.aiCopilotOpen ? 'active' : ''}`}
          title={
            aiEnabled
              ? tr(prefs.lang, '展开 / 收起右侧 AI 工业副驾驶', 'Toggle Right AI Copilot Drawer')
              : tr(prefs.lang, 'AI 副驾驶（ext.ai 当前未启用）', 'AI Copilot (ext.ai disabled)')
          }
          aria-pressed={prefs.aiCopilotOpen}
          onClick={() => setPrefs((p) => ({ ...p, aiCopilotOpen: !p.aiCopilotOpen }))}
        >
          <Icon name="spark" size={13} />
          <span>{tr(prefs.lang, 'AI 副驾驶', 'AI')}</span>
        </button>

        <span class={`badge ${hello?.user.role === 'GUEST' ? 'b-warn' : hello?.user.op ? 'b-info' : ''}`}>
          {hello?.user.name || '…'}
          {hello?.user.op || hello?.user.role === 'GUEST'
            ? ` · ${labelRole(prefs.lang, hello?.user.role, hello?.user.op)}`
            : ''}
        </span>

        <button
          type="button"
          data-quick-trigger="1"
          class={`btn btn-icon ${quickMenuOpen ? 'active' : ''}`}
          title={t(prefs.lang, 'shell.quickPrefsTitle')}
          aria-label={t(prefs.lang, 'shell.quickPrefsTitle')}
          onClick={() => setQuickMenuOpen((v) => !v)}
        >
          <Icon name="settings" size={14} />
        </button>

        <button type="button" class="btn btn-xs" onClick={() => void logout()}>
          {t(prefs.lang, 'logout')}
        </button>

        {quickMenuOpen && renderQuickPopover()}
      </div>
    );
  }

  function renderSidebarDrawer(mobileOverlayOnly: boolean) {
    const compact = mobileOverlayOnly ? false : sidebarCompact;
    return (
      <aside class={`gd-sidebar ${compact ? 'collapsed' : ''} ${mobileNavOpen ? 'mobile-open' : ''}`}>
        <div class="gd-sidebar-brand">
          <PixelGdEmblem />
          {!compact && (
            <div style="overflow:hidden;line-height:1.18;flex:1">
              <div class="gd-brand-text">GridDeck</div>
              <div class="gd-brand-ver">GTNH v{modVersion}</div>
            </div>
          )}
          <button
            type="button"
            class="btn btn-icon gd-mobile-close-btn"
            aria-label={t(prefs.lang, 'shell.closeMenu')}
            title={t(prefs.lang, 'shell.closeMenu')}
            onClick={() => setMobileNavOpen(false)}
          >
            <Icon name="close" size={14} />
          </button>
        </div>

        <nav class="gd-nav-scroll">
          {visibleSections.map((sec) => {
            const isGroupCollapsed = !compact && Boolean(prefs.collapsedSections[sec.key]);
            const hasActiveChild = sec.items.some((it) => it.id === activeNav);

            return (
              <div key={sec.key} class="gd-nav-group">
                {!compact && (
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
                  sec.items.map((it) => (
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
                      {!compact && (
                        <>
                          <span class="gd-nav-label">{t(prefs.lang, `nav.${it.id}`)}</span>
                          {it.experimental && (
                            <span class="gd-nav-exp-badge">{t(prefs.lang, 'shell.experimental')}</span>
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
          {!compact && (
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
                  ? `${t(prefs.lang, 'shell.fullMenu')} (${visibleFullNavCount})`
                  : t(prefs.lang, 'shell.simpleMode')}
              </span>
            </button>
          )}
          {!mobileOverlayOnly && (
            <button
              type="button"
              class="gd-collapse-btn gd-desktop-collapse-btn"
              title={prefs.sidebarCollapsed ? t(prefs.lang, 'shell.expand') : t(prefs.lang, 'shell.collapse')}
              onClick={() => setPrefs((p) => ({ ...p, sidebarCollapsed: !p.sidebarCollapsed }))}
            >
              <Icon name={prefs.sidebarCollapsed ? 'chevronRight' : 'chevronLeft'} size={14} />
              {!compact && <span>{t(prefs.lang, 'shell.collapse')}</span>}
            </button>
          )}
        </div>
      </aside>
    );
  }

  function renderWorkspaceRow() {
    return (
      <div class="gd-workspace-row">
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
                {t(prefs.lang, 'shell.refreshNow')}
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
                {t(prefs.lang, 'common.dismiss')}
              </button>
            </div>
          )}
          {renderMainContent()}
        </main>

        {prefs.aiCopilotOpen && (
          <LazyPanel
            loader={loadAiCopilotDrawer}
            lang={prefs.lang}
            props={{
              socket,
              lang: prefs.lang,
              activeBridgeId: selectedNetworkId,
              aiEnabled,
              isGuest: hello?.user.role === 'GUEST',
              browsingMode: prefs.browsingMode,
              onClose: () => setPrefs((p) => ({ ...p, aiCopilotOpen: false })),
              onOpenFullAi: () => {
                setPrefs((p) => ({ ...p, aiCopilotOpen: false }));
                navigate('ai');
              }
            }}
          />
        )}
      </div>
    );
  }

  const dockPopoverSection = dockOpenSection
    ? visibleSections.find((s) => s.key === dockOpenSection) || null
    : null;

  const shellClass =
    navLayout === 'topnav'
      ? 'gd-shell gd-shell-topnav'
      : navLayout === 'floating_dock'
        ? 'gd-shell gd-shell-dock'
        : 'gd-shell';

  return (
    <div class={shellClass}>
      {mobileNavOpen && (
        <div
          class="gd-mobile-backdrop"
          onClick={() => setMobileNavOpen(false)}
          aria-hidden="true"
        />
      )}

      {/* Classic Layout: Left Sidebar (also serves as mobile drawer) */}
      {navLayout === 'classic' && renderSidebarDrawer(false)}

      {/* TopNav / Floating Dock: Mobile-only slide-over drawer when opened */}
      {navLayout !== 'classic' && mobileNavOpen && renderSidebarDrawer(true)}

      {/* Floating Pill Dock Layout */}
      {navLayout === 'floating_dock' && (
        <aside
          class="gd-floating-dock"
          ref={dockRef}
          aria-label={tr(prefs.lang, '悬浮主导航', 'Floating Navigation Dock')}
        >
          <button
            type="button"
            class="gd-dock-btn"
            style="margin-bottom:2px"
            title={`GridDeck GTNH v${modVersion}`}
            aria-label={t(prefs.lang, 'nav.dashboard')}
            onClick={() => navigate('dashboard')}
          >
            <PixelGdEmblem />
          </button>

          {visibleSections.map((sec) => {
            const isActive = sec.key === activeSectionKey || dockOpenSection === sec.key;
            const isMulti = sec.items.length > 1;
            return (
              <button
                key={sec.key}
                type="button"
                class={`gd-dock-btn ${isActive ? 'active' : ''}`}
                title={t(prefs.lang, sec.i18nKey)}
                aria-label={t(prefs.lang, sec.i18nKey)}
                aria-expanded={isMulti ? dockOpenSection === sec.key : undefined}
                onClick={(e) => {
                  if (!isMulti) {
                    navigate(sec.items[0].id);
                    return;
                  }
                  const btn = e.currentTarget;
                  const estMax = Math.max(0, window.innerHeight - 360);
                  setDockPopoverTop(Math.max(0, Math.min(btn.offsetTop, estMax)));
                  setDockOpenSection((cur) => (cur === sec.key ? null : sec.key));
                }}
              >
                <Icon name={sec.icon} size={17} />
              </button>
            );
          })}

          <div style="width:24px;height:1px;background:var(--border);margin:4px 0" />

          <button
            type="button"
            data-quick-trigger="1"
            class={`gd-dock-btn ${quickMenuOpen ? 'active' : ''}`}
            title={t(prefs.lang, 'shell.quickPrefsTitle')}
            aria-label={t(prefs.lang, 'shell.quickPrefsTitle')}
            onClick={() => {
              setDockOpenSection(null);
              setQuickMenuOpen((v) => !v);
            }}
          >
            <Icon name="layout" size={16} />
          </button>

          <button
            type="button"
            class={`gd-dock-btn ${prefs.aiCopilotOpen ? 'active' : ''}`}
            title={tr(prefs.lang, 'AI 工业副驾驶', 'AI Industrial Copilot')}
            aria-label={tr(prefs.lang, 'AI 工业副驾驶', 'AI Industrial Copilot')}
            aria-pressed={prefs.aiCopilotOpen}
            onClick={() => {
              setDockOpenSection(null);
              setPrefs((p) => ({ ...p, aiCopilotOpen: !p.aiCopilotOpen }));
            }}
          >
            <Icon name="spark" size={16} />
          </button>

          {dockPopoverSection && (
            <div
              class="gd-dock-popover"
              role="menu"
              style={`top:${dockPopoverTop}px`}
              aria-label={t(prefs.lang, dockPopoverSection.i18nKey)}
            >
              <div style="display:flex;align-items:center;justify-content:space-between;gap:8px;padding:4px 6px 6px;border-bottom:1px solid var(--border);margin-bottom:4px">
                <span style="display:inline-flex;align-items:center;gap:6px;font-size:0.84rem;font-weight:700;color:var(--accent)">
                  <Icon name={dockPopoverSection.icon} size={14} />
                  <span>{t(prefs.lang, dockPopoverSection.i18nKey)}</span>
                </span>
                <button
                  type="button"
                  class="btn btn-icon"
                  style="min-width:22px;min-height:22px;padding:2px"
                  aria-label={t(prefs.lang, 'common.close')}
                  onClick={() => setDockOpenSection(null)}
                >
                  <Icon name="close" size={12} />
                </button>
              </div>
              <div style="display:flex;flex-direction:column;gap:2px">
                {dockPopoverSection.items.map((it) => (
                  <button
                    key={it.id}
                    type="button"
                    role="menuitem"
                    class={`gd-nav-item ${activeNav === it.id ? 'active' : ''}`}
                    onClick={() => navigate(it.id)}
                  >
                    <Icon name={it.icon} size={14} />
                    <span class="gd-nav-label">{t(prefs.lang, `nav.${it.id}`)}</span>
                    {it.experimental && (
                      <span class="gd-nav-exp-badge">{t(prefs.lang, 'shell.experimental')}</span>
                    )}
                  </button>
                ))}
              </div>
            </div>
          )}
        </aside>
      )}

      {/* Unified Main Column: stable header slot + stable workspace row (U2: never remounts active panel on nav switch) */}
      <div class="gd-main-col" key="main-col">
        <div class="gd-topnav-header">
          {navLayout === 'topnav' ? (
            <>
              <header class="gd-topnav-bar">
                <div style="display:flex;align-items:center;gap:8px;flex-shrink:0">
                  <button
                    type="button"
                    class="btn btn-icon gd-mobile-menu-btn"
                    aria-label={t(prefs.lang, 'shell.openMenu')}
                    aria-expanded={mobileNavOpen}
                    title={t(prefs.lang, 'shell.openMenu')}
                    onClick={() => setMobileNavOpen((v) => !v)}
                  >
                    <Icon name="menu" size={16} />
                  </button>

                  <button
                    type="button"
                    onClick={() => navigate('dashboard')}
                    title={`GridDeck GTNH v${modVersion}`}
                    style="display:inline-flex;align-items:center;gap:8px;border:none;background:transparent;padding:0;cursor:pointer;color:var(--text)"
                  >
                    <PixelGdEmblem />
                    <span class="gd-brand-text">GridDeck</span>
                  </button>
                </div>

                <nav
                  class="gd-topnav-tabs"
                  aria-label={tr(prefs.lang, '主导航分组', 'Primary Navigation')}
                >
                  {visibleSections.map((sec) => {
                    const active = sec.key === activeSectionKey;
                    return (
                      <button
                        key={sec.key}
                        type="button"
                        class={`gd-tab gd-topnav-tab ${active ? 'active' : ''}`}
                        aria-current={active ? 'page' : undefined}
                        onClick={() => navigateToSection(sec.key)}
                      >
                        <Icon name={sec.icon} size={14} />
                        <span>{t(prefs.lang, sec.i18nKey)}</span>
                      </button>
                    );
                  })}
                </nav>

                {renderTopbarRightControls(true)}
              </header>

              {activeSectionItems.length > 0 && (
                <div
                  class="gd-topnav-subbar"
                  role="navigation"
                  aria-label={activeSectionObj ? t(prefs.lang, activeSectionObj.i18nKey) : undefined}
                >
                  {activeSectionItems.map((it) => {
                    const active = activeNav === it.id;
                    return (
                      <button
                        key={it.id}
                        type="button"
                        class={`gd-tab gd-topnav-pill ${active ? 'active' : ''}`}
                        aria-current={active ? 'page' : undefined}
                        title={
                          it.experimental
                            ? `${t(prefs.lang, `nav.${it.id}`)} (${isEn ? 'Experimental' : '实验'})`
                            : t(prefs.lang, `nav.${it.id}`)
                        }
                        onClick={() => navigate(it.id)}
                      >
                        <Icon name={it.icon} size={13} />
                        <span>{t(prefs.lang, `nav.${it.id}`)}</span>
                        {it.experimental && (
                          <span class="gd-nav-exp-badge">{t(prefs.lang, 'shell.experimental')}</span>
                        )}
                      </button>
                    );
                  })}
                </div>
              )}
            </>
          ) : (
            /* Classic & Floating Dock Topbar */
            <header class="gd-topbar">
              <div class="gd-topbar-left">
                <button
                  type="button"
                  class="btn btn-icon gd-mobile-menu-btn"
                  aria-label={t(prefs.lang, 'shell.openMenu')}
                  aria-expanded={mobileNavOpen}
                  title={t(prefs.lang, 'shell.openMenu')}
                  onClick={() => setMobileNavOpen((v) => !v)}
                >
                  <Icon name="menu" size={16} />
                </button>

                <div class="gd-topbar-crumb">
                  {currentNavDef && <Icon name={currentNavDef.icon} size={15} />}
                  <span>{t(prefs.lang, `nav.${activeNav}`)}</span>
                </div>

                {renderNetworkSelector(false)}
              </div>

              {renderTopbarRightControls(false)}
            </header>
          )}
        </div>

        {renderWorkspaceRow()}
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
