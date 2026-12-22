import { ComponentType } from 'preact';
import { useEffect, useState } from 'preact/hooks';
import { socket } from './core/GridDeckSocket';
import { getPanel, PanelErrorBoundary, PanelProps, registerPanel, RouteHint, RtsFocusTarget } from './core/panelRegistry';
import { HelloMessage, isProtocolCompatible, NetworkDirectoryItem, ScaleReportMessage, TierPreset } from './core/protocol';
import { t } from './core/i18n';
import { applyThemeToDocument, DashboardWidgetConfig, loadUiPrefs, saveUiPrefs, THEME_PRESETS, ThemePresetId, UiPrefs } from './core/uiPrefs';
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
  section: 'overview' | 'ae' | 'gt' | 'collab' | 'system';
  opOnly?: boolean;
  waveBadge?: string;
}

const NAV_ITEMS: NavItemDef[] = [
  // Overview & GridDeck Exclusive 3D RTS + Vehicles
  { id: 'dashboard', icon: 'dashboard', section: 'overview' },
  { id: 'rts', icon: 'rts', section: 'overview' },
  { id: 'vehicles', icon: 'vehicles', section: 'overview' },
  // AE2 & Logistics (all LIVE in Wave 2)
  { id: 'storage', icon: 'storage', section: 'ae' },
  { id: 'fluids', icon: 'fluids', section: 'ae' },
  { id: 'essentia', icon: 'essentia', section: 'ae' },
  { id: 'cpus', icon: 'cpus', section: 'ae' },
  { id: 'topology', icon: 'topology', section: 'ae' },
  { id: 'patterns', icon: 'patterns', section: 'ae' },
  { id: 'ordering', icon: 'ordering', section: 'ae' },
  // GregTech & Industry (ALL LIVE in Wave 3)
  { id: 'power', icon: 'power', section: 'gt' },
  { id: 'gt', icon: 'gt', section: 'gt' },
  { id: 'recipes', icon: 'recipes', section: 'gt' },
  { id: 'scanner', icon: 'scanner', section: 'gt' },
  { id: 'monitors', icon: 'monitors', section: 'gt' },
  { id: 'planner', icon: 'planner', section: 'gt' },
  { id: 'quests', icon: 'quests', section: 'gt' },
  // Collab & AI (ALL LIVE in v2.0.0)
  { id: 'chat', icon: 'chat', section: 'collab' },
  { id: 'ai', icon: 'ai', section: 'collab' },
  { id: 'alerts', icon: 'alerts', section: 'collab' },
  // System
  { id: 'admin', icon: 'admin', section: 'system', opOnly: true },
  { id: 'settings', icon: 'settings', section: 'system' }
];

const TIER_ORDER: TierPreset[] = ['L1', 'L2', 'L3'];

export function App() {
  const [booted, setBooted] = useState(false);
  const [authed, setAuthed] = useState(false);
  const [allowLocal, setAllowLocal] = useState(false);
  const [wsEndpoint, setWsEndpoint] = useState('');
  const [modVersion, setModVersion] = useState('2.0.0');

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
  const [toast, setToast] = useState('');
  const [bwText, setBwText] = useState('0 KB/s');

  useEffect(() => {
    applyThemeToDocument(prefs);
    saveUiPrefs(prefs);
  }, [prefs]);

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
        setEffectiveParams(h.effectiveParams || {});
        if (Array.isArray(h.networks)) {
          setNetworks(h.networks);
          if (h.networks.length > 0) {
            setSelectedNetworkId((cur) => cur || h.networks![0].networkId);
          }
        }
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
          // ignore notification API errors in headless or blocked environments
        }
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

  // Global subscription to live alerts when ext.alerts is enabled
  useEffect(() => {
    if (!authed || !hello || wsStatus !== 'open') return;
    const alertsEnabled = (hello.extensions || []).some((e) => e.id === 'alerts' && e.state === 'ENABLED');
    if (!alertsEnabled) return;
    socket.request('subscribe', { topic: 'ext.alerts:live', wantBinary: false }).catch(() => {});
  }, [authed, hello, wsStatus]);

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

  function navigate(navId: string, hint?: RouteHint) {
    setActiveNav(navId);
    setRouteHint(hint);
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

  if (!booted) {
    return <div class="login-wrap"><div class="muted">正在连接 GridDeck…</div></div>;
  }

  if (!authed) {
    return <LoginView allowLocalNoAuth={allowLocal} modVersion={modVersion} onLoggedIn={() => checkMe()} />;
  }

  const maxRank = hello ? (hello.serverLimits.maxTier === 'L1' ? 1 : hello.serverLimits.maxTier === 'L2' ? 2 : 3) : 3;
  const activeScale = scales[0] || null;
  const activeExtSet = new Set((hello?.extensions || []).filter((e) => e.state === 'ENABLED').map((e) => e.id));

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
            props={{ ...sharedPanelProps, prefs, onUpdatePrefs: (next: UiPrefs) => setPrefs(next) }}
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

    // Wave 3 & Wave 4 Panels: Recipes, Questbook, Planner, Monitor Binding, Chat, Alerts
    const extDedicatedMap: Record<string, { extId: string; loader: () => Promise<{ default: ComponentType<PanelProps> }> }> = {
      recipes: { extId: 'recipe', loader: loadRecipesPanel },
      quests: { extId: 'quest', loader: loadQuestbookPanel },
      planner: { extId: 'planner', loader: loadPlannerPanel },
      monitors: { extId: 'monitor', loader: loadMonitorPanel },
      chat: { extId: 'social', loader: loadChatPanel },
      alerts: { extId: 'alerts', loader: loadAlertsPanel },
      ai: { extId: 'ai', loader: loadAiPanel }
    };
    if (extDedicatedMap[activeNav]) {
      const entry = extDedicatedMap[activeNav];
      if (!activeExtSet.has(entry.extId)) {
        return <div class="card muted">扩展 <code>{entry.extId}</code> 当前未启用，可在管理控制台启用。</div>;
      }
      return (
        <PanelErrorBoundary key={`ext-${activeNav}`} panelKey={`ext-${activeNav}`}>
          <LazyPanel key={`lazy-ext-${activeNav}`} loader={entry.loader} props={sharedPanelProps} />
        </PanelErrorBoundary>
      );
    }

    // Wave 2 Dedicated GT Panels (ext.gt)
    if (activeNav === 'power' || activeNav === 'gt' || activeNav === 'scanner') {
      if (!activeExtSet.has('gt')) {
        return <div class="card muted">扩展 <code>gt</code> 当前未启用，可在管理控制台启用。</div>;
      }
      const gtLoader = activeNav === 'power'
        ? loadGtPowerPanel
        : activeNav === 'gt'
          ? loadGtMachinesPanel
          : loadGtScannerPanel;
      return (
        <PanelErrorBoundary key={`gt-${activeNav}`} panelKey={`gt-${activeNav}`}>
          <LazyPanel key={`lazy-gt-${activeNav}`} loader={gtLoader} props={sharedPanelProps} />
        </PanelErrorBoundary>
      );
    }

    // Wave 2 Dedicated AE2 Panels (ext.ae)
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
    { key: 'collab', i18nKey: 'sec.collab' },
    { key: 'system', i18nKey: 'sec.system' }
  ];

  return (
    <div class="gd-shell">
      <aside class={`gd-sidebar ${prefs.sidebarCollapsed ? 'collapsed' : ''}`}>
        <div class="gd-sidebar-brand">
          <div class="logo">GD</div>
          {!prefs.sidebarCollapsed && (
            <div style="overflow:hidden">
              <div class="gd-brand-text">GridDeck Web</div>
              <div class="muted" style="font-size:11px">v{modVersion}</div>
            </div>
          )}
        </div>

        <nav class="gd-nav-scroll">
          {sections.map((sec) => {
            const items = NAV_ITEMS.filter((it) => it.section === sec.key && (!it.opOnly || hello?.user.op));
            if (items.length === 0) return null;
            return (
              <div key={sec.key} class="gd-nav-group">
                {!prefs.sidebarCollapsed && <div class="gd-nav-sec">{t(prefs.lang, sec.i18nKey)}</div>}
                {items.map((it) => (
                  <button
                    key={it.id}
                    class={`gd-nav-item ${activeNav === it.id ? 'active' : ''}`}
                    title={t(prefs.lang, `nav.${it.id}`)}
                    onClick={() => navigate(it.id)}
                  >
                    <Icon name={it.icon} size={15} />
                    {!prefs.sidebarCollapsed && (
                      <>
                        <span class="gd-nav-label">{t(prefs.lang, `nav.${it.id}`)}</span>
                        {it.waveBadge && <span class="gd-wave-tag">{it.waveBadge}</span>}
                      </>
                    )}
                  </button>
                ))}
              </div>
            );
          })}
        </nav>

        <button
          class="gd-collapse-btn"
          title={prefs.sidebarCollapsed ? '展开侧栏' : '收起侧栏'}
          onClick={() => setPrefs((p) => ({ ...p, sidebarCollapsed: !p.sidebarCollapsed }))}
        >
          <Icon name={prefs.sidebarCollapsed ? 'chevronRight' : 'chevronLeft'} size={15} />
        </button>
      </aside>

      <div class="gd-main-col">
        <header class="gd-topbar">
          <div class="row" style="gap:8px">
            <select
              class="gd-net-select"
              value={selectedNetworkId}
              onChange={(e) => setSelectedNetworkId((e.target as HTMLSelectElement).value)}
              title="切换当前活跃网络"
            >
              <option value="">{t(prefs.lang, 'noNetwork')}</option>
              {networks.map((n) => (
                <option key={n.networkId} value={n.networkId}>
                  {n.name} ({n.status})
                </option>
              ))}
            </select>
            <button class="btn btn-icon" title={t(prefs.lang, 'refreshNetworks')} onClick={refreshNetworks}>
              <Icon name="refresh" size={14} />
            </button>
            <button
              class="btn btn-icon"
              title="快捷跳转 3D 指挥沙盘"
              onClick={() => navigate('rts')}
            >
              <Icon name="rts" size={14} />
            </button>
            {activeScale && (
              <span class="badge b-info" style="font-size:11px">
                {activeScale.ext}:{activeScale.level.toUpperCase()}
              </span>
            )}
          </div>

          <div class="row" style="gap:6px">
            {/* Tier Governor compact switcher */}
            <div class="gd-seg">
              {TIER_ORDER.map((tier, idx) => (
                <button
                  key={tier}
                  class={`gd-seg-btn ${tierPreset === tier ? 'active' : ''}`}
                  disabled={idx + 1 > maxRank}
                  onClick={() => applyTier(tier)}
                >
                  {tier}
                </button>
              ))}
              <button class={`gd-seg-btn ${tierPreset === 'CUSTOM' ? 'active' : ''}`} onClick={() => setDrawerOpen(true)}>
                C
              </button>
            </div>

            {/* Theme Preset selector */}
            <select
              class="gd-preset-select"
              value={prefs.theme}
              onChange={(e) => setPrefs((p) => ({ ...p, theme: (e.target as HTMLSelectElement).value as ThemePresetId }))}
              title={t(prefs.lang, 'preset')}
            >
              {THEME_PRESETS.map((tp) => (
                <option key={tp.id} value={tp.id}>
                  {prefs.lang === 'en' ? tp.labelEn : tp.labelZh}
                </option>
              ))}
            </select>

            {/* Browsing Mode toggle */}
            <button
              class={`btn btn-icon ${prefs.browsingMode ? 'active' : ''}`}
              title={t(prefs.lang, 'browsingMode')}
              onClick={() => setPrefs((p) => ({ ...p, browsingMode: !p.browsingMode }))}
            >
              <Icon name="monitors" size={14} />
            </button>

            {/* Language 中 / EN */}
            <div class="gd-seg">
              <button
                class={`gd-seg-btn ${prefs.lang === 'zh' ? 'active' : ''}`}
                onClick={() => setPrefs((p) => ({ ...p, lang: 'zh' }))}
              >
                中
              </button>
              <button
                class={`gd-seg-btn ${prefs.lang === 'en' ? 'active' : ''}`}
                onClick={() => setPrefs((p) => ({ ...p, lang: 'en' }))}
              >
                EN
              </button>
            </div>

            <span class="muted mono-sm" style="font-size:11.5px">{bwText}</span>

            <span class={`gd-conn-pill ${wsStatus === 'open' ? 'ok' : 'warn'}`}>
              <span class="gd-conn-dot" />
              {wsStatus === 'open' ? t(prefs.lang, 'connected') : wsStatus === 'connecting' ? t(prefs.lang, 'connecting') : t(prefs.lang, 'disconnected')}
            </span>

            <button class="btn btn-icon" title={t(prefs.lang, 'fullscreen')} onClick={toggleFullscreen}>
              <Icon name="expand" size={14} />
            </button>

            <span class={`badge ${hello?.user.role === 'GUEST' ? 'b-warn' : hello?.user.op ? 'b-info' : ''}`}>
              {hello?.user.name || '…'}
            </span>
            <button class="btn btn-xs" onClick={logout}>{t(prefs.lang, 'logout')}</button>
          </div>
        </header>

        <main class={`gd-content ${activeNav === 'rts' ? 'content-wide' : ''}`}>
          {toast && (
            <div class="card" style="border-color:var(--amber);padding:10px 14px;display:flex;justify-content:space-between;align-items:center">
              <span>{toast}</span>
              <button class="btn btn-xs" onClick={() => setToast('')}>知道了</button>
            </div>
          )}
          {renderMainContent()}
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
