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
