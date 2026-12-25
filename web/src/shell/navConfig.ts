import { TierPreset } from '../core/protocol';

export type NavSectionKey = 'overview' | 'ae' | 'gt' | 'addons' | 'collab' | 'system';

export interface NavItemDef {
  id: string;
  icon: string;
  section: NavSectionKey;
  opOnly?: boolean;
  experimental?: boolean;
  extId?: string;
  requiredCapability?: string;
  hideWhenInactive?: boolean;
}

export interface NavSectionDef {
  key: NavSectionKey;
  i18nKey: string;
  icon: string;
}

export interface VisibleNavSection extends NavSectionDef {
  items: NavItemDef[];
}

export const NAV_ITEMS: NavItemDef[] = [
  // Overview & 3D Command
  { id: 'dashboard', icon: 'dashboard', section: 'overview' },
  { id: 'rts', icon: 'rts', section: 'overview', extId: 'rts' },
  { id: 'vehicles', icon: 'vehicles', section: 'overview', experimental: true, extId: 'vehicle' },
  // AE2 & Logistics
  { id: 'storage', icon: 'storage', section: 'ae', extId: 'ae' },
  { id: 'fluids', icon: 'fluids', section: 'ae', extId: 'ae' },
  { id: 'essentia', icon: 'essentia', section: 'ae', extId: 'ae' },
  { id: 'cpus', icon: 'cpus', section: 'ae', extId: 'ae' },
  { id: 'topology', icon: 'topology', section: 'ae', extId: 'ae' },
  { id: 'patterns', icon: 'patterns', section: 'ae', extId: 'ae' },
  { id: 'ordering', icon: 'ordering', section: 'ae', extId: 'ae' },
  // GregTech & Industry
  { id: 'power', icon: 'power', section: 'gt', extId: 'gt' },
  { id: 'gt', icon: 'gt', section: 'gt', extId: 'gt' },
  { id: 'recipes', icon: 'recipes', section: 'gt', extId: 'recipe' },
  { id: 'quests', icon: 'quests', section: 'gt', extId: 'quest' },
  { id: 'planner', icon: 'planner', section: 'gt', extId: 'planner' },
  { id: 'scanner', icon: 'scanner', section: 'gt', extId: 'gt' },
  { id: 'monitors', icon: 'monitors', section: 'gt', extId: 'monitor' },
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
  { id: 'chat', icon: 'chat', section: 'collab', extId: 'social' },
  { id: 'ai', icon: 'ai', section: 'collab', extId: 'ai' },
  { id: 'alerts', icon: 'alerts', section: 'collab', extId: 'alerts' },
  // System
  { id: 'admin', icon: 'admin', section: 'system', opOnly: true },
  { id: 'settings', icon: 'settings', section: 'system' }
];

export const NAV_SECTIONS: NavSectionDef[] = [
  { key: 'overview', i18nKey: 'sec.overview', icon: 'dashboard' },
  { key: 'ae', i18nKey: 'sec.ae', icon: 'storage' },
  { key: 'gt', i18nKey: 'sec.gt', icon: 'gt' },
  { key: 'addons', i18nKey: 'sec.addons', icon: 'addons' },
  { key: 'collab', i18nKey: 'sec.collab', icon: 'spark' },
  { key: 'system', i18nKey: 'sec.system', icon: 'settings' }
];

export const SIMPLE_NAV_IDS = new Set(['dashboard', 'storage', 'recipes', 'quests', 'power', 'alerts', 'admin', 'settings']);
export const TIER_ORDER: TierPreset[] = ['L1', 'L2', 'L3'];

export function isNavItemVisible(
  it: NavItemDef,
  opts: { isOp: boolean; activeExtSet: Set<string>; capSet: Set<string> }
): boolean {
  if (it.opOnly && !opts.isOp) return false;
  if (it.hideWhenInactive) {
    if (it.extId && !opts.activeExtSet.has(it.extId)) return false;
    if (it.requiredCapability && !opts.capSet.has(it.requiredCapability)) return false;
  }
  return true;
}

export type ExtensionCapabilityStatus =
  | 'active'
  | 'disabled'
  | 'waiting_dep'
  | 'faulted'
  | 'uninstalled'
  | 'missing_capability';

export interface ExtensionStatusInfo {
  status: ExtensionCapabilityStatus;
  extId: string;
  rawState?: string;
  name?: string;
  missingCapability?: string;
}

/**
 * Classifies a panel's backing extension into an unambiguous lifecycle status so the UI
 * distinguishes uninstalled, waiting_dep, faulted, disabled, missing_capability, and active.
 */
export function resolveExtensionStatus(
  extId: string,
  extensions: Array<{ id: string; name?: string; state: string }>,
  capSet: Set<string>,
  requiredCapability?: string
): ExtensionStatusInfo {
  const ext = extensions.find((e) => e.id === extId);
  if (!ext) {
    return { status: 'uninstalled', extId };
  }
  const st = String(ext.state || '').toUpperCase();
  if (st === 'ENABLED' || st === 'DEGRADED') {
    if (requiredCapability && !capSet.has(requiredCapability)) {
      return {
        status: 'missing_capability',
        extId,
        rawState: st,
        name: ext.name,
        missingCapability: requiredCapability
      };
    }
    return { status: 'active', extId, rawState: st, name: ext.name };
  }
  if (st === 'WAITING_DEP') {
    return { status: 'waiting_dep', extId, rawState: st, name: ext.name };
  }
  if (st === 'FAULTED' || st === 'TRIPPED' || st === 'REJECTED') {
    return { status: 'faulted', extId, rawState: st, name: ext.name };
  }
  return { status: 'disabled', extId, rawState: st, name: ext.name };
}

/** Filters panel keys announced by extensions against registered host panels, safely skipping unknown keys. */
export function filterKnownPanels(panelKeys: string[], knownPanelKeys: Set<string>): string[] {
  return panelKeys.filter((k) => knownPanelKeys.has(k));
}

export function buildVisibleNavSections(opts: {
  isOp: boolean;
  activeExtSet: Set<string>;
  capSet: Set<string>;
  simpleNavMode: boolean;
}): { visibleSections: VisibleNavSection[]; visibleFullNavCount: number } {
  const visibleFullNavCount = NAV_ITEMS.filter((it) => isNavItemVisible(it, opts)).length;
  const visibleSections = NAV_SECTIONS.map((sec) => ({
    ...sec,
    items: NAV_ITEMS.filter(
      (it) =>
        it.section === sec.key &&
        isNavItemVisible(it, opts) &&
        (!opts.simpleNavMode || SIMPLE_NAV_IDS.has(it.id))
    )
  })).filter((sec) => sec.items.length > 0);
  return { visibleSections, visibleFullNavCount };
}
