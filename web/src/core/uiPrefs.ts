import { UiLang } from './panelRegistry';

export type ThemePresetId = 'gtnh-slate' | 'gtnh-bronze' | 'gtnh-ae2' | 'gtnh-uv';

export interface DashboardWidgetConfig {
  id: string;
  type:
    | 'vitals'
    | 'networks'
    | 'ae_storage'
    | 'ae_cpus'
    | 'gt_power'
    | 'alerts_live'
    | 'rts_fleet'
    | 'tick_budget'
    | 'quick_note';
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
  collapsedSections: Record<string, boolean>;
  dashboardWidgets: DashboardWidgetConfig[];
}

export const THEME_PRESETS: Array<{
  id: ThemePresetId;
  labelZh: string;
  labelEn: string;
  descZh: string;
  descEn: string;
  accent: string;
  swatches: [string, string, string];
}> = [
  {
    id: 'gtnh-slate',
    labelZh: 'GTNH 暗石板工业（默认）',
    labelEn: 'GTNH Dark Slate (Default)',
    descZh: '深石板灰机壳 + 格雷电压色阶 + MC 凹凸槽位',
    descEn: 'Dark steel casing, GT voltage accents & MC beveled slots',
    accent: '#e5a93c',
    swatches: ['#1d2128', '#e5a93c', '#38bdf8']
  },
  {
    id: 'gtnh-bronze',
    labelZh: '蒸汽青铜高炉',
    labelEn: 'Bronze Steam & EBF',
    descZh: '暖青铜锻铁底色 + 高炉炽琥珀点缀',
    descEn: 'Warm bronze iron casing with blast furnace amber',
    accent: '#f59e0b',
    swatches: ['#201b16', '#f59e0b', '#fb7185']
  },
  {
    id: 'gtnh-ae2',
    labelZh: 'AE2 蓝钢量子终端',
    labelEn: 'AE2 Fluix Terminal',
    descZh: '深钢蓝底 + 赛特斯青蓝 + 福鲁伊克斯紫',
    descEn: 'ME terminal steel blue with Certus cyan & Fluix violet',
    accent: '#38bdf8',
    swatches: ['#161c26', '#38bdf8', '#a78bfa']
  },
  {
    id: 'gtnh-uv',
    labelZh: '高阶紫外黑曜',
    labelEn: 'UV Obsidian Industrial',
    descZh: '高对比暗曜石 + 紫外青碧 + 聚变品红',
    descEn: 'High-contrast obsidian with UV teal & fusion magenta',
    accent: '#2dd4bf',
    swatches: ['#14141c', '#2dd4bf', '#c084fc']
  }
];

export const DEFAULT_DASHBOARD_WIDGETS: DashboardWidgetConfig[] = [
  { id: 'w-vitals', type: 'vitals', span: 2 },
  { id: 'w-networks', type: 'networks', span: 1 },
  { id: 'w-gt-power', type: 'gt_power', span: 1 },
  { id: 'w-ae-storage', type: 'ae_storage', span: 1 },
  { id: 'w-ae-cpus', type: 'ae_cpus', span: 1 },
  { id: 'w-alerts-live', type: 'alerts_live', span: 1 },
  { id: 'w-rts-fleet', type: 'rts_fleet', span: 1 },
  {
    id: 'w-note',
    type: 'quick_note',
    span: 1,
    noteText: 'GTNH 基地运行备忘：\n• 检查高炉/化反产线供电与维护仓\n• 定期清理 AE 合成堵塞与任务书领奖'
  },
  { id: 'w-tick-budget', type: 'tick_budget', span: 3 }
];

const PREFS_KEY_V3 = 'griddeck_ui_prefs_v3';
const PREFS_KEY_V2 = 'griddeck_ui_prefs_v2';

export function defaultUiPrefs(): UiPrefs {
  return {
    lang: 'zh',
    theme: 'gtnh-slate',
    browsingMode: false,
    sidebarCollapsed: false,
    compactDensity: false,
    collapsedSections: {},
    dashboardWidgets: DEFAULT_DASHBOARD_WIDGETS.map((w) => ({ ...w }))
  };
}

export function loadUiPrefs(): UiPrefs {
  try {
    const rawV3 = localStorage.getItem(PREFS_KEY_V3);
    const def = defaultUiPrefs();
    if (rawV3) {
      const parsed = JSON.parse(rawV3) as Partial<UiPrefs>;
      return {
        lang: parsed.lang === 'en' ? 'en' : 'zh',
        theme: THEME_PRESETS.some((p) => p.id === parsed.theme) ? (parsed.theme as ThemePresetId) : def.theme,
        browsingMode: Boolean(parsed.browsingMode),
        sidebarCollapsed: Boolean(parsed.sidebarCollapsed),
        compactDensity: Boolean(parsed.compactDensity),
        collapsedSections:
          parsed.collapsedSections && typeof parsed.collapsedSections === 'object' ? parsed.collapsedSections : {},
        dashboardWidgets:
          Array.isArray(parsed.dashboardWidgets) && parsed.dashboardWidgets.length > 0
            ? parsed.dashboardWidgets
            : def.dashboardWidgets
      };
    }

    // Smooth one-time migration from v2 prefs -> new GTNH pixel-industrial default theme & dashboard
    const rawV2 = localStorage.getItem(PREFS_KEY_V2);
    if (rawV2) {
      const old = JSON.parse(rawV2) as Partial<UiPrefs>;
      return {
        ...def,
        lang: old.lang === 'en' ? 'en' : 'zh',
        browsingMode: Boolean(old.browsingMode),
        sidebarCollapsed: Boolean(old.sidebarCollapsed),
        compactDensity: Boolean(old.compactDensity)
      };
    }
    return def;
  } catch {
    return defaultUiPrefs();
  }
}

export function saveUiPrefs(prefs: UiPrefs): void {
  try {
    localStorage.setItem(PREFS_KEY_V3, JSON.stringify(prefs));
  } catch {
    // ignore quota errors
  }
}

export function applyThemeToDocument(prefs: UiPrefs): void {
  document.documentElement.setAttribute('data-theme', prefs.theme);
  document.documentElement.setAttribute('data-density', prefs.compactDensity ? 'compact' : 'normal');
}
