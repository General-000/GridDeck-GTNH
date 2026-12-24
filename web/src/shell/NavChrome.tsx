import { RefObject } from 'preact';
import {
  labelExtName,
  labelNetStatus,
  labelRole,
  labelScaleLevel,
  labelTier,
  t,
  tr
} from '../core/i18n';
import { HelloMessage, NetworkDirectoryItem, ScaleReportMessage, TierPreset } from '../core/protocol';
import { NavLayoutId, UiPrefs } from '../core/uiPrefs';
import { Icon } from './icons';
import { NavItemDef, NavSectionKey, VisibleNavSection } from './navConfig';
import { QuickPrefsPopover } from './QuickPrefsPopover';

export function PixelGdEmblem() {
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

export function NetworkSelectorControls({
  prefs,
  networks,
  selectedNetworkId,
  compact = false,
  onSelectNetwork,
  onRefreshNetworks,
  onExitBrowsingMode
}: {
  prefs: UiPrefs;
  networks: NetworkDirectoryItem[];
  selectedNetworkId: string;
  compact?: boolean;
  onSelectNetwork: (id: string) => void;
  onRefreshNetworks: () => void;
  onExitBrowsingMode: () => void;
}) {
  const isEn = prefs.lang === 'en';
  return (
    <>
      <select
        class="gd-net-select"
        style={compact ? 'max-width:156px;flex:0 1 142px' : undefined}
        value={selectedNetworkId}
        onChange={(e) => onSelectNetwork((e.target as HTMLSelectElement).value)}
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
        onClick={onRefreshNetworks}
      >
        <Icon name="refresh" size={13} />
      </button>

      {prefs.browsingMode && (
        <button
          type="button"
          class="badge b-warn"
          style="cursor:pointer"
          title={t(prefs.lang, 'shell.exitReadOnly')}
          onClick={onExitBrowsingMode}
        >
          {t(prefs.lang, 'shell.readOnlyBadge')} ✕
        </button>
      )}
    </>
  );
}

export interface TopbarRightControlsProps {
  includeNetwork?: boolean;
  quickMenuRef: RefObject<HTMLDivElement>;
  prefs: UiPrefs;
  hello: HelloMessage | null;
  wsStatus: 'connecting' | 'open' | 'closed';
  bwText: string;
  rttMs: number;
  tierPreset: TierPreset;
  activeScale: ScaleReportMessage | null;
  aiEnabled: boolean;
  quickMenuOpen: boolean;
  navLayout: NavLayoutId;
  maxRank: number;
  visibleFullNavCount: number;
  networks: NetworkDirectoryItem[];
  selectedNetworkId: string;
  onSelectNetwork: (id: string) => void;
  onRefreshNetworks: () => void;
  onUpdatePrefs: (updater: (prev: UiPrefs) => UiPrefs) => void;
  onToggleQuickMenu: () => void;
  onLogout: () => void;
  onApplyTier: (tier: TierPreset) => void;
  onOpenCustomTier: () => void;
  onToggleFullscreen: () => void;
  onOpenSettings: () => void;
}

export function TopbarRightControls({
  includeNetwork = false,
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
  onSelectNetwork,
  onRefreshNetworks,
  onUpdatePrefs,
  onToggleQuickMenu,
  onLogout,
  onApplyTier,
  onOpenCustomTier,
  onToggleFullscreen,
  onOpenSettings
}: TopbarRightControlsProps) {
  const isEn = prefs.lang === 'en';
  return (
    <div class="gd-topbar-right" ref={quickMenuRef}>
      {includeNetwork && (
        <NetworkSelectorControls
          prefs={prefs}
          networks={networks}
          selectedNetworkId={selectedNetworkId}
          compact={true}
          onSelectNetwork={onSelectNetwork}
          onRefreshNetworks={onRefreshNetworks}
          onExitBrowsingMode={() => onUpdatePrefs((p) => ({ ...p, browsingMode: false }))}
        />
      )}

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
        onClick={() => onUpdatePrefs((p) => ({ ...p, aiCopilotOpen: !p.aiCopilotOpen }))}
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
        onClick={onToggleQuickMenu}
      >
        <Icon name="settings" size={14} />
      </button>

      <button type="button" class="btn btn-xs" onClick={onLogout}>
        {t(prefs.lang, 'logout')}
      </button>

      {quickMenuOpen && (
        <QuickPrefsPopover
          prefs={prefs}
          bwText={bwText}
          navLayout={navLayout}
          tierPreset={tierPreset}
          maxRank={maxRank}
          visibleFullNavCount={visibleFullNavCount}
          onUpdatePrefs={onUpdatePrefs}
          onApplyTier={onApplyTier}
          onOpenCustomTier={onOpenCustomTier}
          onToggleFullscreen={onToggleFullscreen}
          onOpenSettings={onOpenSettings}
        />
      )}
    </div>
  );
}

export function SidebarDrawer({
  mobileOverlayOnly,
  sidebarCompact,
  mobileNavOpen,
  modVersion,
  prefs,
  visibleSections,
  visibleFullNavCount,
  activeNav,
  onCloseMobile,
  onToggleSection,
  onNavigate,
  onUpdatePrefs
}: {
  mobileOverlayOnly: boolean;
  sidebarCompact: boolean;
  mobileNavOpen: boolean;
  modVersion: string;
  prefs: UiPrefs;
  visibleSections: VisibleNavSection[];
  visibleFullNavCount: number;
  activeNav: string;
  onCloseMobile: () => void;
  onToggleSection: (secKey: string) => void;
  onNavigate: (navId: string) => void;
  onUpdatePrefs: (updater: (prev: UiPrefs) => UiPrefs) => void;
}) {
  const isEn = prefs.lang === 'en';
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
          onClick={onCloseMobile}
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
                  onClick={() => onToggleSection(sec.key)}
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
                    onClick={() => onNavigate(it.id)}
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
            onClick={() => onUpdatePrefs((p) => ({ ...p, simpleNavMode: !p.simpleNavMode }))}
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
            onClick={() => onUpdatePrefs((p) => ({ ...p, sidebarCollapsed: !p.sidebarCollapsed }))}
          >
            <Icon name={prefs.sidebarCollapsed ? 'chevronRight' : 'chevronLeft'} size={14} />
            {!compact && <span>{t(prefs.lang, 'shell.collapse')}</span>}
          </button>
        )}
      </div>
    </aside>
  );
}

export function FloatingDockNav({
  dockRef,
  modVersion,
  prefs,
  visibleSections,
  activeSectionKey,
  activeNav,
  dockOpenSection,
  dockPopoverTop,
  quickMenuOpen,
  onNavigate,
  onSelectDockSection,
  onCloseDockSection,
  onToggleQuickMenu,
  onToggleCopilot
}: {
  dockRef: RefObject<HTMLElement>;
  modVersion: string;
  prefs: UiPrefs;
  visibleSections: VisibleNavSection[];
  activeSectionKey: NavSectionKey;
  activeNav: string;
  dockOpenSection: NavSectionKey | null;
  dockPopoverTop: number;
  quickMenuOpen: boolean;
  onNavigate: (navId: string) => void;
  onSelectDockSection: (secKey: NavSectionKey, top: number) => void;
  onCloseDockSection: () => void;
  onToggleQuickMenu: () => void;
  onToggleCopilot: () => void;
}) {
  const dockPopoverSection = dockOpenSection
    ? visibleSections.find((s) => s.key === dockOpenSection) || null
    : null;

  return (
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
        onClick={() => onNavigate('dashboard')}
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
                onNavigate(sec.items[0].id);
                return;
              }
              const btn = e.currentTarget;
              const estMax = Math.max(0, window.innerHeight - 360);
              onSelectDockSection(sec.key, Math.max(0, Math.min(btn.offsetTop, estMax)));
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
        onClick={onToggleQuickMenu}
      >
        <Icon name="layout" size={16} />
      </button>

      <button
        type="button"
        class={`gd-dock-btn ${prefs.aiCopilotOpen ? 'active' : ''}`}
        title={tr(prefs.lang, 'AI 工业副驾驶', 'AI Industrial Copilot')}
        aria-label={tr(prefs.lang, 'AI 工业副驾驶', 'AI Industrial Copilot')}
        aria-pressed={prefs.aiCopilotOpen}
        onClick={onToggleCopilot}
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
              onClick={onCloseDockSection}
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
                onClick={() => onNavigate(it.id)}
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
  );
}

export function TopNavHeaderSlot({
  navLayout,
  modVersion,
  prefs,
  mobileNavOpen,
  visibleSections,
  activeSectionKey,
  activeSectionObj,
  activeSectionItems,
  activeNav,
  currentNavDef,
  networks,
  selectedNetworkId,
  onToggleMobileNav,
  onNavigate,
  onNavigateToSection,
  onSelectNetwork,
  onRefreshNetworks,
  onExitBrowsingMode,
  rightControlsProps
}: {
  navLayout: NavLayoutId;
  modVersion: string;
  prefs: UiPrefs;
  mobileNavOpen: boolean;
  visibleSections: VisibleNavSection[];
  activeSectionKey: NavSectionKey;
  activeSectionObj?: VisibleNavSection;
  activeSectionItems: NavItemDef[];
  activeNav: string;
  currentNavDef?: NavItemDef;
  networks: NetworkDirectoryItem[];
  selectedNetworkId: string;
  onToggleMobileNav: () => void;
  onNavigate: (navId: string) => void;
  onNavigateToSection: (secKey: NavSectionKey) => void;
  onSelectNetwork: (id: string) => void;
  onRefreshNetworks: () => void;
  onExitBrowsingMode: () => void;
  rightControlsProps: Omit<TopbarRightControlsProps, 'includeNetwork'>;
}) {
  const isEn = prefs.lang === 'en';
  if (navLayout === 'topnav') {
    return (
      <>
        <header class="gd-topnav-bar">
          <div style="display:flex;align-items:center;gap:8px;flex-shrink:0">
            <button
              type="button"
              class="btn btn-icon gd-mobile-menu-btn"
              aria-label={t(prefs.lang, 'shell.openMenu')}
              aria-expanded={mobileNavOpen}
              title={t(prefs.lang, 'shell.openMenu')}
              onClick={onToggleMobileNav}
            >
              <Icon name="menu" size={16} />
            </button>

            <button
              type="button"
              onClick={() => onNavigate('dashboard')}
              title={`GridDeck GTNH v${modVersion}`}
              style="display:inline-flex;align-items:center;gap:8px;border:none;background:transparent;padding:0;cursor:pointer;color:var(--text)"
            >
              <PixelGdEmblem />
              <span class="gd-brand-text">GridDeck</span>
            </button>
          </div>

          <nav class="gd-topnav-tabs" aria-label={tr(prefs.lang, '主导航分组', 'Primary Navigation')}>
            {visibleSections.map((sec) => {
              const active = sec.key === activeSectionKey;
              return (
                <button
                  key={sec.key}
                  type="button"
                  class={`gd-tab gd-topnav-tab ${active ? 'active' : ''}`}
                  aria-current={active ? 'page' : undefined}
                  onClick={() => onNavigateToSection(sec.key)}
                >
                  <Icon name={sec.icon} size={14} />
                  <span>{t(prefs.lang, sec.i18nKey)}</span>
                </button>
              );
            })}
          </nav>

          <TopbarRightControls {...rightControlsProps} includeNetwork={true} />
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
                  onClick={() => onNavigate(it.id)}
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
    );
  }

  return (
    <header class="gd-topbar">
      <div class="gd-topbar-left">
        <button
          type="button"
          class="btn btn-icon gd-mobile-menu-btn"
          aria-label={t(prefs.lang, 'shell.openMenu')}
          aria-expanded={mobileNavOpen}
          title={t(prefs.lang, 'shell.openMenu')}
          onClick={onToggleMobileNav}
        >
          <Icon name="menu" size={16} />
        </button>

        <div class="gd-topbar-crumb">
          {currentNavDef && <Icon name={currentNavDef.icon} size={15} />}
          <span>{t(prefs.lang, `nav.${activeNav}`)}</span>
        </div>

        <NetworkSelectorControls
          prefs={prefs}
          networks={networks}
          selectedNetworkId={selectedNetworkId}
          compact={false}
          onSelectNetwork={onSelectNetwork}
          onRefreshNetworks={onRefreshNetworks}
          onExitBrowsingMode={onExitBrowsingMode}
        />
      </div>

      <TopbarRightControls {...rightControlsProps} includeNetwork={false} />
    </header>
  );
}
