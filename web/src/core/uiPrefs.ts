import { UiLang } from './panelRegistry';

export type ThemePresetId = 'cyber-cyan' | 'obsidian-emerald' | 'amber-industrial' | 'slate-contrast';

export interface DashboardWidgetConfig {
  id: string;
  type: 'vitals' | 'networks' | 'ae_storage' | 'ae_cpus' | 'rts_fleet' | 'tick_budget' | 'quick_note';
  span: 1 | 2 | 3;
  locked?: boolean;
  noteText?: string;
}

export interface UiPrefs {
  lang: UiLang;
  theme: ThemePresetId;
  browsingMode: boolean;
  sidebarCollapsed: boolean;
  compactDensity: boolean;
  dashboardWidgets: DashboardWidgetConfig[];
}

export const THEME_PRESETS: Array<{ id: ThemePresetId; labelZh: string; labelEn: string; accent: string }> = [
  { id: 'cyber-cyan', labelZh: '赛博青蓝（默认）', labelEn: 'Cyber Cyan (Default)', accent: '#22d3ee' },
  { id: 'obsidian-emerald', labelZh: '黑曜翠绿', labelEn: 'Obsidian Emerald', accent: '#34d399' },
  { id: 'amber-industrial', labelZh: '格雷琥珀工业', labelEn: 'GregTech Amber', accent: '#f59e0b' },
  { id: 'slate-contrast', labelZh: '高对比战情室', labelEn: 'High-Contrast Tactical', accent: '#60a5fa' }
];

export const DEFAULT_DASHBOARD_WIDGETS: DashboardWidgetConfig[] = [
  { id: 'w-vitals', type: 'vitals', span: 2 },
  { id: 'w-networks', type: 'networks', span: 1 },
  { id: 'w-ae-storage', type: 'ae_storage', span: 1 },
  { id: 'w-ae-cpus', type: 'ae_cpus', span: 1 },
  { id: 'w-rts-fleet', type: 'rts_fleet', span: 1 },
  { id: 'w-tick-budget', type: 'tick_budget', span: 2 },
  { id: 'w-note', type: 'quick_note', span: 1, noteText: 'GridDeck 2.0 基地指挥中枢就绪。\n可在编辑模式下调整组件顺序、宽度或添加自定义便签。' }
];

const PREFS_KEY = 'griddeck_ui_prefs_v2';

export function defaultUiPrefs(): UiPrefs {
  return {
    lang: 'zh',
    theme: 'cyber-cyan',
    browsingMode: false,
    sidebarCollapsed: false,
    compactDensity: false,
    dashboardWidgets: DEFAULT_DASHBOARD_WIDGETS.map((w) => ({ ...w }))
  };
}

export function loadUiPrefs(): UiPrefs {
  try {
    const raw = localStorage.getItem(PREFS_KEY);
    if (!raw) return defaultUiPrefs();
    const parsed = JSON.parse(raw) as Partial<UiPrefs>;
    const def = defaultUiPrefs();
    return {
      lang: parsed.lang === 'en' ? 'en' : 'zh',
      theme: THEME_PRESETS.some((p) => p.id === parsed.theme) ? (parsed.theme as ThemePresetId) : def.theme,
      browsingMode: Boolean(parsed.browsingMode),
      sidebarCollapsed: Boolean(parsed.sidebarCollapsed),
      compactDensity: Boolean(parsed.compactDensity),
      dashboardWidgets: Array.isArray(parsed.dashboardWidgets) && parsed.dashboardWidgets.length > 0
        ? parsed.dashboardWidgets
        : def.dashboardWidgets
    };
  } catch {
    return defaultUiPrefs();
  }
}

export function saveUiPrefs(prefs: UiPrefs): void {
  try {
    localStorage.setItem(PREFS_KEY, JSON.stringify(prefs));
  } catch {
    // ignore quota errors
  }
}

export function applyThemeToDocument(prefs: UiPrefs): void {
  document.documentElement.setAttribute('data-theme', prefs.theme);
  document.documentElement.setAttribute('data-density', prefs.compactDensity ? 'compact' : 'normal');
}
