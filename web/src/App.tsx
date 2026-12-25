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
import { labelExtName, labelExtState, labelTier, t, tr } from './core/i18n';
import {
  applyThemeToDocument,
  DashboardWidgetConfig,
  loadUiPrefs,
  NavLayoutId,
  saveUiPrefs,
  UiPrefs
} from './core/uiPrefs';
import { LoginView } from './shell/LoginView';
import { CustomTierDrawer } from './shell/CustomTierDrawer';
import { buildVisibleNavSections, NAV_ITEMS, NavSectionKey, resolveExtensionStatus } from './shell/navConfig';
import { FloatingDockNav, PixelGdEmblem, SidebarDrawer, TopNavHeaderSlot } from './shell/NavChrome';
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

const UI_BUNDLE_VERSION = typeof __APP_VERSION__ === 'string' && __APP_VERSION__ ? __APP_VERSION__ : '2.7.2';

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
  const [dockOpenSection, setDockOpenSection] = useState<NavSectionKey | null>(null);
  const [dockPopoverTop, setDockPopoverTop] = useState<number>(64);
  const [toast, setToast] = useState('');
  const [bwText, setBwText] = useState('0.0 KB/s · 0ms');
  const [rttMs, setRttMs] = useState(0);

  const quickMenuRef = useRef<HTMLDivElement | null>(null);
  const dockRef = useRef<HTMLElement | null>(null);
  const lastNavBySectionRef = useRef<Partial<Record<NavSectionKey, string>>>({});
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
  const { visibleSections, visibleFullNavCount } = buildVisibleNavSections({
    isOp: Boolean(hello?.user.op),
    activeExtSet,
    capSet,
    simpleNavMode: prefs.simpleNavMode
  });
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

  function renderExtDisabledCard(extId: string, requiredCapability?: string) {
    const info = resolveExtensionStatus(extId, hello?.extensions || [], capSet, requiredCapability);
    let badgeText: string;
    let badgeCls: string;
    let desc: string;
    switch (info.status) {
      case 'uninstalled':
        badgeText = isEn ? 'Not Installed' : '未安装';
        badgeCls = 'badge';
        desc = isEn
          ? 'is not installed on this server (no matching extension JAR loaded).'
          : '未在服务端安装或加载（未发现对应扩展提供者）。';
        break;
      case 'waiting_dep':
        badgeText = isEn ? 'Missing Dependency' : '缺依赖休眠';
        badgeCls = 'badge b-warn';
        desc = isEn
          ? 'is hibernating in WAITING_DEP because required mod(s) or contract(s) are absent.'
          : '因缺少所需前置模组或契约处于 WAITING_DEP 自动休眠状态。';
        break;
      case 'faulted':
        badgeText = info.rawState || (isEn ? 'Faulted' : '异常');
        badgeCls = 'badge b-err';
        desc = isEn
          ? 'is currently faulted or tripped. An OP can inspect diagnostics and reset it in Admin Console.'
          : '当前处于异常或熔断状态，请管理员在「管理控制台 → 状态」查看报错详情并重置。';
        break;
      case 'missing_capability':
        badgeText = isEn ? 'Capability Absent' : '缺少能力';
        badgeCls = 'badge b-warn';
        desc = isEn
          ? `is enabled, but required capability ${info.missingCapability || ''} is not active (optional mod not installed).`
          : `已启用，但所需运行能力 ${info.missingCapability || ''} 未就绪（对应可选模组未安装）。`;
        break;
      default:
        badgeText = isEn ? 'Disabled' : '已关闭';
        badgeCls = 'badge';
        desc = t(prefs.lang, 'shell.extDisabled');
        break;
    }
    return (
      <div class="card" style="max-width:680px">
        <div class="row" style="gap:8px;margin-bottom:6px;align-items:center">
          <strong>{labelExtName(prefs.lang, extId, info.name)}</strong>
          <code>{extId}</code>
          <span class={badgeCls}>{badgeText}</span>
        </div>
        <div class="muted">
          {isEn ? 'Extension ' : '扩展 '}
          <code>{extId}</code> {desc}
        </div>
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
      const rtsPanel = getPanel('rts.sandbox');
      if (!activeExtSet.has('rts') || !rtsPanel) {
        return renderExtDisabledCard('rts');
      }
      return (
        <PanelErrorBoundary key="rts.sandbox" panelKey="rts.sandbox" lang={prefs.lang}>
          {rtsPanel.render(sharedPanelProps)}
        </PanelErrorBoundary>
      );
    }

    if (activeNav === 'vehicles') {
      const vehPanel = getPanel('vehicle.hangar');
      if (!activeExtSet.has('vehicle') || !vehPanel) {
        return renderExtDisabledCard('vehicle');
      }
      return (
        <PanelErrorBoundary key="vehicle.hangar" panelKey="vehicle.hangar" lang={prefs.lang}>
          {vehPanel.render(sharedPanelProps)}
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
        return renderExtDisabledCard(entry.extId, entry.requiredCapability);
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
      const aePanel = getPanel('ae.terminal');
      if (!activeExtSet.has('ae') || !aePanel) {
        return renderExtDisabledCard('ae');
      }
      const mergedProps: PanelProps = {
        ...sharedPanelProps,
        routeHint: { subTab: 'storage', stackFilter: 'all', craftableOnly: false, ...(routeHint || {}) }
      };
      return (
        <PanelErrorBoundary key="ae.terminal" panelKey="ae-storage" lang={prefs.lang}>
          {aePanel.render(mergedProps)}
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

  const activeSectionKey: NavSectionKey =
    currentNavDef && visibleSections.some((s) => s.key === currentNavDef.section)
      ? currentNavDef.section
      : visibleSections[0]?.key || 'overview';
  const activeSectionObj = visibleSections.find((s) => s.key === activeSectionKey);
  const activeSectionItems = activeSectionObj?.items || [];

  const navLayout: NavLayoutId = prefs.navLayout || 'classic';
  const aiEnabled = activeExtSet.has('ai');
  const isWideView = activeNav === 'rts' || activeNav === 'quests' || activeNav === 'topology' || activeNav === 'gtmb';

  function navigateToSection(secKey: NavSectionKey) {
    const sec = visibleSections.find((s) => s.key === secKey);
    if (!sec || sec.items.length === 0) return;
    if (activeSectionKey === secKey && sec.items.some((it) => it.id === activeNav)) {
      return;
    }
    const remembered = lastNavBySectionRef.current[secKey];
    const target = (remembered && sec.items.find((it) => it.id === remembered)) || sec.items[0];
    navigate(target.id);
  }

  const rightControlsProps = {
    quickMenuRef,
    prefs,
    hello,
    wsStatus,
    bwText,
    rttMs,
    tierPreset,
    activeScale,
    aiEnabled,
    quickMenuOpen,
    navLayout,
    maxRank,
    visibleFullNavCount,
    networks,
    selectedNetworkId,
    onSelectNetwork: (id: string) => setSelectedNetworkId(id),
    onRefreshNetworks: () => void refreshNetworks(),
    onUpdatePrefs: setPrefs,
    onToggleQuickMenu: () => setQuickMenuOpen((v) => !v),
    onLogout: () => void logout(),
    onApplyTier: (tier: TierPreset) => void applyTier(tier),
    onOpenCustomTier: () => {
      setQuickMenuOpen(false);
      setDrawerOpen(true);
    },
    onToggleFullscreen: toggleFullscreen,
    onOpenSettings: () => navigate('settings')
  };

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
      {navLayout === 'classic' && (
        <SidebarDrawer
          mobileOverlayOnly={false}
          sidebarCompact={sidebarCompact}
          mobileNavOpen={mobileNavOpen}
          modVersion={modVersion}
          prefs={prefs}
          visibleSections={visibleSections}
          visibleFullNavCount={visibleFullNavCount}
          activeNav={activeNav}
          onCloseMobile={() => setMobileNavOpen(false)}
          onToggleSection={toggleSection}
          onNavigate={navigate}
          onUpdatePrefs={setPrefs}
        />
      )}

      {/* TopNav / Floating Dock: Mobile-only slide-over drawer when opened */}
      {navLayout !== 'classic' && mobileNavOpen && (
        <SidebarDrawer
          mobileOverlayOnly={true}
          sidebarCompact={false}
          mobileNavOpen={mobileNavOpen}
          modVersion={modVersion}
          prefs={prefs}
          visibleSections={visibleSections}
          visibleFullNavCount={visibleFullNavCount}
          activeNav={activeNav}
          onCloseMobile={() => setMobileNavOpen(false)}
          onToggleSection={toggleSection}
          onNavigate={navigate}
          onUpdatePrefs={setPrefs}
        />
      )}

      {/* Floating Pill Dock Layout */}
      {navLayout === 'floating_dock' && (
        <FloatingDockNav
          dockRef={dockRef}
          modVersion={modVersion}
          prefs={prefs}
          visibleSections={visibleSections}
          activeSectionKey={activeSectionKey}
          activeNav={activeNav}
          dockOpenSection={dockOpenSection}
          dockPopoverTop={dockPopoverTop}
          quickMenuOpen={quickMenuOpen}
          onNavigate={navigate}
          onSelectDockSection={(secKey, top) => {
            setDockPopoverTop(top);
            setDockOpenSection((cur) => (cur === secKey ? null : secKey));
          }}
          onCloseDockSection={() => setDockOpenSection(null)}
          onToggleQuickMenu={() => {
            setDockOpenSection(null);
            setQuickMenuOpen((v) => !v);
          }}
          onToggleCopilot={() => {
            setDockOpenSection(null);
            setPrefs((p) => ({ ...p, aiCopilotOpen: !p.aiCopilotOpen }));
          }}
        />
      )}

      {/* Unified Main Column: stable header slot + stable workspace row (U2: never remounts active panel on nav switch) */}
      <div class="gd-main-col" key="main-col">
        <div class="gd-topnav-header">
          <TopNavHeaderSlot
            navLayout={navLayout}
            modVersion={modVersion}
            prefs={prefs}
            mobileNavOpen={mobileNavOpen}
            visibleSections={visibleSections}
            activeSectionKey={activeSectionKey}
            activeSectionObj={activeSectionObj}
            activeSectionItems={activeSectionItems}
            activeNav={activeNav}
            currentNavDef={currentNavDef}
            networks={networks}
            selectedNetworkId={selectedNetworkId}
            onToggleMobileNav={() => setMobileNavOpen((v) => !v)}
            onNavigate={navigate}
            onNavigateToSection={navigateToSection}
            onSelectNetwork={(id) => setSelectedNetworkId(id)}
            onRefreshNetworks={() => void refreshNetworks()}
            onExitBrowsingMode={() => setPrefs((p) => ({ ...p, browsingMode: false }))}
            rightControlsProps={rightControlsProps}
          />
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
