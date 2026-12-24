import { UiLang } from './panelRegistry';

export type ThemePresetId =
  | 'gtnh-soft-slate'
  | 'gtnh-daylight'
  | 'gtnh-paper'
  | 'gtnh-mint-light'
  | 'gtnh-nord'
  | 'gtnh-matcha'
  | 'gtnh-slate'
  | 'gtnh-bronze'
  | 'gtnh-ae2'
  | 'gtnh-uv'
  | 'studio-charcoal'
  | 'studio-obsidian'
  | 'studio-glass-warm'
  | 'studio-glass-cobalt'
  | 'studio-industrial-light'
  | 'studio-aurora-ai'
  | 'custom';

export type SurfaceStyleId = 'soft' | 'industrial' | 'flat' | 'glass';
export type NavLayoutId = 'classic' | 'topnav' | 'floating_dock';
export type DashboardStyleId = 'classic' | 'bento';
export type GlassBackdropId = 'auto' | 'ambient-dark' | 'studio-warm' | 'aurora-grid' | 'clean';
export type FontPresetId = 'system' | 'yahei' | 'serif' | 'mono' | 'custom';
export type MonoPresetId = 'default' | 'cascadia' | 'jetbrains' | 'consolas';
export type DensityId = 'compact' | 'normal' | 'relaxed';

export interface CustomThemeColors {
  isLight: boolean;
  bg: string;
  panel: string;
  panelAlt: string;
  slotBg: string;
  border: string;
  text: string;
  muted: string;
  accent: string;
  cyan: string;
}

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
  customColors: CustomThemeColors;
  surfaceStyle: SurfaceStyleId;
  borderRadius: number; // 0 ~ 20 px
  showGrid: boolean;
  navLayout: NavLayoutId;
  dashboardStyle: DashboardStyleId;
  aiCopilotOpen: boolean;
  glassBackdrop: GlassBackdropId;
  fontPreset: FontPresetId;
  customFontName: string;
  monoPreset: MonoPresetId;
  fontSize: number; // 12.5 ~ 20 px
  density: DensityId;
  browsingMode: boolean;
  simpleNavMode: boolean;
  sidebarCollapsed: boolean;
  compactDensity: boolean; // legacy mirror of density === 'compact'
  collapsedSections: Record<string, boolean>;
  dashboardWidgets: DashboardWidgetConfig[];
}

export interface ThemePresetMeta {
  id: Exclude<ThemePresetId, 'custom'>;
  category: 'studio' | 'light' | 'soft' | 'dark';
  labelZh: string;
  labelEn: string;
  descZh: string;
  descEn: string;
  accent: string;
  swatches: [string, string, string];
  palette: CustomThemeColors;
  recommendedLayout?: NavLayoutId;
  recommendedSurface?: SurfaceStyleId;
  recommendedRadius?: number;
  recommendedDashboard?: DashboardStyleId;
  recommendedCopilot?: boolean;
  recommendedBackdrop?: GlassBackdropId;
  badgeZh?: string;
  badgeEn?: string;
}

export const THEME_PRESETS: ThemePresetMeta[] = [
  // ---- Studio Style Packs (Modern Cockpit / Ambient SaaS / Spatial Glass / Smart Hub) ----
  {
    id: 'studio-charcoal',
    category: 'studio',
    labelZh: '哑光炭黑监控台',
    labelEn: 'Matte Charcoal Cockpit',
    descZh: '无边框哑光深炭灰卡片 + 琥珀与青蓝强对比，极简数字仪控舱',
    descEn: 'Borderless matte charcoal cockpit with crisp amber & cyan telemetry',
    badgeZh: '极简仪控',
    badgeEn: 'Cockpit',
    accent: '#f59e0b',
    swatches: ['#16181c', '#1f2228', '#f59e0b'],
    recommendedLayout: 'classic',
    recommendedSurface: 'flat',
    recommendedRadius: 10,
    recommendedDashboard: 'bento',
    recommendedBackdrop: 'clean',
    palette: {
      isLight: false,
      bg: '#16181c',
      panel: '#1f2228',
      panelAlt: '#1a1d22',
      slotBg: '#131519',
      border: '#2d313a',
      text: '#f3f5f8',
      muted: '#969eab',
      accent: '#f59e0b',
      cyan: '#22d3ee'
    }
  },
  {
    id: 'studio-obsidian',
    category: 'studio',
    labelZh: '暗夜黑曜石 SaaS',
    labelEn: 'Obsidian Ambient SaaS',
    descZh: '深邃黑曜石底 + 顶部冷蓝微光晕染与靛蓝边框高光，现代工程监控终端',
    descEn: 'Deep obsidian canvas with ambient top bloom & luminous indigo accents',
    badgeZh: '微光黑曜',
    badgeEn: 'Ambient',
    accent: '#818cf8',
    swatches: ['#090c14', '#121726', '#818cf8'],
    recommendedLayout: 'topnav',
    recommendedSurface: 'soft',
    recommendedRadius: 14,
    recommendedDashboard: 'bento',
    recommendedBackdrop: 'ambient-dark',
    palette: {
      isLight: false,
      bg: '#090c14',
      panel: '#121726',
      panelAlt: '#0e121f',
      slotBg: '#0b0e18',
      border: '#232c42',
      text: '#f1f5f9',
      muted: '#8f9db8',
      accent: '#818cf8',
      cyan: '#60a5fa'
    }
  },
  {
    id: 'studio-glass-warm',
    category: 'studio',
    labelZh: '空间毛玻璃·暖橙',
    labelEn: 'Spatial Glass · Warm Coral',
    descZh: '建筑暖焦糖光斑底景 + 高透磨砂玻璃镜面棱边 + 暖珊瑚橙强调',
    descEn: 'Warm architectural studio bokeh with frosted specular glass & coral highlights',
    badgeZh: '毛玻璃',
    badgeEn: 'Glass',
    accent: '#ff6b3d',
    swatches: ['#2c2927', '#3c3936', '#ff6b3d'],
    recommendedLayout: 'topnav',
    recommendedSurface: 'glass',
    recommendedRadius: 16,
    recommendedDashboard: 'bento',
    recommendedBackdrop: 'studio-warm',
    palette: {
      isLight: false,
      bg: '#2c2927',
      panel: '#3c3936',
      panelAlt: '#322f2d',
      slotBg: '#242220',
      border: '#66605a',
      text: '#fafaf9',
      muted: '#c7c1ba',
      accent: '#ff6b3d',
      cyan: '#34d399'
    }
  },
  {
    id: 'studio-glass-cobalt',
    category: 'studio',
    labelZh: '空间毛玻璃·钴蓝悬浮',
    labelEn: 'Spatial Glass · Cobalt Dock',
    descZh: '冷调毛玻璃浮层 + 左侧悬浮胶囊停靠栏，释放全宽工业画布视野',
    descEn: 'Frosted cobalt glass panels with floating pill dock for maximum viewport width',
    badgeZh: '悬浮坞',
    badgeEn: 'Pill Dock',
    accent: '#3b82f6',
    swatches: ['#232730', '#323743', '#3b82f6'],
    recommendedLayout: 'floating_dock',
    recommendedSurface: 'glass',
    recommendedRadius: 16,
    recommendedDashboard: 'bento',
    recommendedBackdrop: 'ambient-dark',
    palette: {
      isLight: false,
      bg: '#232730',
      panel: '#323743',
      panelAlt: '#2a2f3a',
      slotBg: '#1d2129',
      border: '#555e70',
      text: '#f8fafc',
      muted: '#b4bfd2',
      accent: '#3b82f6',
      cyan: '#60a5fa'
    }
  },
  {
    id: 'studio-industrial-light',
    category: 'studio',
    labelZh: '浅色工业智能中枢',
    labelEn: 'Industrial Smart Hub',
    descZh: '纯净冷白浮卡 + 工业线框英雄横幅 + 钴蓝仪表与右侧 AI 伴随助手',
    descEn: 'Crisp light industrial cards, wireframe hero banner, cobalt telemetry & AI copilot',
    badgeZh: '智能中枢',
    badgeEn: 'Smart Hub',
    accent: '#2563eb',
    swatches: ['#f2f5fa', '#ffffff', '#2563eb'],
    recommendedLayout: 'topnav',
    recommendedSurface: 'soft',
    recommendedRadius: 12,
    recommendedDashboard: 'bento',
    recommendedCopilot: true,
    recommendedBackdrop: 'clean',
    palette: {
      isLight: true,
      bg: '#f2f5fa',
      panel: '#ffffff',
      panelAlt: '#f7f9fc',
      slotBg: '#e8eef6',
      border: '#dce4f0',
      text: '#111827',
      muted: '#64748b',
      accent: '#2563eb',
      cyan: '#0ea5e9'
    }
  },
  {
    id: 'studio-aurora-ai',
    category: 'studio',
    labelZh: '紫白轻盈 AI 工作台',
    labelEn: 'Aurora Lavender AI',
    descZh: '薰衣草极光柔白画布 + 悬浮白卡 + 紫罗兰流光操作按钮',
    descEn: 'Airy lavender aurora backdrop with crisp white cards & luminous violet AI accents',
    badgeZh: 'AI 极光',
    badgeEn: 'Aurora AI',
    accent: '#7c3aed',
    swatches: ['#f7f5ff', '#ffffff', '#7c3aed'],
    recommendedLayout: 'topnav',
    recommendedSurface: 'soft',
    recommendedRadius: 14,
    recommendedDashboard: 'bento',
    recommendedBackdrop: 'aurora-grid',
    palette: {
      isLight: true,
      bg: '#f7f5ff',
      panel: '#ffffff',
      panelAlt: '#f4f1ff',
      slotBg: '#ece7ff',
      border: '#ddd6fe',
      text: '#1e1b4b',
      muted: '#6b6593',
      accent: '#7c3aed',
      cyan: '#6366f1'
    }
  },

  // ---- Light / Airy Themes ----
  {
    id: 'gtnh-daylight',
    category: 'light',
    labelZh: '纯净浅灰工作台',
    labelEn: 'Daylight Clean Workbench',
    descZh: '洁白卡片 + 清爽浅灰底，明亮通透零压抑',
    descEn: 'Clean light-slate canvas with crisp white cards',
    accent: '#0284c7',
    swatches: ['#f1f4f8', '#ffffff', '#0284c7'],
    palette: {
      isLight: true,
      bg: '#eef2f6',
      panel: '#ffffff',
      panelAlt: '#f6f8fb',
      slotBg: '#e2e7ef',
      border: '#cfd7e3',
      text: '#1b2330',
      muted: '#5e6b7e',
      accent: '#c27b14',
      cyan: '#0284c7'
    }
  },
  {
    id: 'gtnh-paper',
    category: 'light',
    labelZh: '暖白羊皮任务书',
    labelEn: 'Warm Parchment Book',
    descZh: '护眼米白纸面 + 青铜琥珀，适合长时间阅读',
    descEn: 'Eye-friendly warm paper & bronze accents',
    accent: '#b86f18',
    swatches: ['#f5f0e6', '#fffdf8', '#b86f18'],
    palette: {
      isLight: true,
      bg: '#f2ece0',
      panel: '#fffcf6',
      panelAlt: '#f7f2e8',
      slotBg: '#e7dfd0',
      border: '#d6cab6',
      text: '#2d241b',
      muted: '#6f6150',
      accent: '#b86f18',
      cyan: '#0f766e'
    }
  },
  {
    id: 'gtnh-mint-light',
    category: 'light',
    labelZh: '清风浅薄荷',
    labelEn: 'Fresh Mint Daylight',
    descZh: '淡青灰底 + 柔和薄荷翡翠点缀，轻盈护眼',
    descEn: 'Soft mint-tinted canvas with emerald accents',
    accent: '#0d9488',
    swatches: ['#ebf4f2', '#ffffff', '#0d9488'],
    palette: {
      isLight: true,
      bg: '#ebf3f1',
      panel: '#ffffff',
      panelAlt: '#f4faf8',
      slotBg: '#dceae6',
      border: '#c3dad4',
      text: '#172926',
      muted: '#52706a',
      accent: '#0d9488',
      cyan: '#0284c7'
    }
  },

  // ---- Soft-Dark / Airy Balanced Themes ----
  {
    id: 'gtnh-soft-slate',
    category: 'soft',
    labelZh: '柔雾石板（推荐）',
    labelEn: 'Soft Mist Slate (Recommended)',
    descZh: '柔和中炭灰 + 细腻层次，比纯黑轻盈不沉重',
    descEn: 'Balanced medium-slate tones — airy and easy on eyes',
    accent: '#e5a93c',
    swatches: ['#222731', '#2b313e', '#e5a93c'],
    palette: {
      isLight: false,
      bg: '#222731',
      panel: '#2b313e',
      panelAlt: '#262b36',
      slotBg: '#1b1f28',
      border: '#3e4758',
      text: '#edf1f7',
      muted: '#a2aec0',
      accent: '#e5a93c',
      cyan: '#56c2f6'
    }
  },
  {
    id: 'gtnh-nord',
    category: 'soft',
    labelZh: '北欧霜蓝',
    labelEn: 'Nordic Frost',
    descZh: '经典北欧冷灰底 + 冰霜蓝，清爽克制耐看',
    descEn: 'Classic calm Nordic frost-gray & arctic cyan',
    accent: '#88c0d0',
    swatches: ['#242933', '#2e3440', '#88c0d0'],
    palette: {
      isLight: false,
      bg: '#242933',
      panel: '#2e3440',
      panelAlt: '#292e39',
      slotBg: '#1f242d',
      border: '#434c5e',
      text: '#eceff4',
      muted: '#9aa6ba',
      accent: '#88c0d0',
      cyan: '#81a1c1'
    }
  },
  {
    id: 'gtnh-matcha',
    category: 'soft',
    labelZh: '静谧苔绿',
    labelEn: 'Calm Moss Slate',
    descZh: '柔和深苔灰 + 柔翠绿点缀，长时运维护眼',
    descEn: 'Soft moss-tinted dark gray with gentle jade',
    accent: '#4cc38a',
    swatches: ['#1d2521', '#26312b', '#4cc38a'],
    palette: {
      isLight: false,
      bg: '#1d2521',
      panel: '#26312b',
      panelAlt: '#212b26',
      slotBg: '#171e1a',
      border: '#394a41',
      text: '#eaf4ee',
      muted: '#96ada0',
      accent: '#4cc38a',
      cyan: '#4dc2d4'
    }
  },

  // ---- Classic GTNH Industrial Dark Themes ----
  {
    id: 'gtnh-slate',
    category: 'dark',
    labelZh: 'GTNH 暗石板工业',
    labelEn: 'GTNH Dark Slate',
    descZh: '经典深石板灰机壳 + 格雷电压色阶',
    descEn: 'Classic GTNH dark steel casing & voltage accents',
    accent: '#e5a93c',
    swatches: ['#14171d', '#1e222a', '#e5a93c'],
    palette: {
      isLight: false,
      bg: '#14171d',
      panel: '#1e222a',
      panelAlt: '#181b22',
      slotBg: '#101318',
      border: '#343b49',
      text: '#e8edf4',
      muted: '#96a1b2',
      accent: '#e5a93c',
      cyan: '#38bdf8'
    }
  },
  {
    id: 'gtnh-bronze',
    category: 'dark',
    labelZh: '蒸汽青铜高炉',
    labelEn: 'Bronze Steam & EBF',
    descZh: '暖青铜锻铁底色 + 高炉炽琥珀点缀',
    descEn: 'Warm bronze iron casing with blast furnace amber',
    accent: '#f59e0b',
    swatches: ['#181411', '#241e19', '#f59e0b'],
    palette: {
      isLight: false,
      bg: '#181411',
      panel: '#241e19',
      panelAlt: '#1d1814',
      slotBg: '#13100d',
      border: '#473a2e',
      text: '#f4ede4',
      muted: '#b4a390',
      accent: '#f59e0b',
      cyan: '#f5a623'
    }
  },
  {
    id: 'gtnh-ae2',
    category: 'dark',
    labelZh: 'AE2 蓝钢量子终端',
    labelEn: 'AE2 Fluix Terminal',
    descZh: '深钢蓝底 + 赛特斯青蓝 + 福鲁伊克斯紫',
    descEn: 'ME terminal steel blue with Certus cyan & Fluix violet',
    accent: '#38bdf8',
    swatches: ['#11161f', '#1a212d', '#38bdf8'],
    palette: {
      isLight: false,
      bg: '#11161f',
      panel: '#1a212d',
      panelAlt: '#151b25',
      slotBg: '#0d1118',
      border: '#303d52',
      text: '#e8f1fb',
      muted: '#8fa3bc',
      accent: '#38bdf8',
      cyan: '#38bdf8'
    }
  },
  {
    id: 'gtnh-uv',
    category: 'dark',
    labelZh: '高阶紫外黑曜',
    labelEn: 'UV Obsidian Industrial',
    descZh: '高对比暗曜石 + 紫外青碧 + 聚变品红',
    descEn: 'High-contrast obsidian with UV teal & fusion magenta',
    accent: '#2dd4bf',
    swatches: ['#12121a', '#1d1d29', '#2dd4bf'],
    palette: {
      isLight: false,
      bg: '#12121a',
      panel: '#1d1d29',
      panelAlt: '#171722',
      slotBg: '#0e0e15',
      border: '#36364d',
      text: '#efeff8',
      muted: '#9c9ab5',
      accent: '#2dd4bf',
      cyan: '#2dd4bf'
    }
  }
];

export const FONT_PRESETS: Array<{ id: FontPresetId; labelZh: string; labelEn: string; stack: string }> = [
  {
    id: 'system',
    labelZh: '系统默认无衬线',
    labelEn: 'System Sans',
    stack: '-apple-system, BlinkMacSystemFont, "Segoe UI", "PingFang SC", "Microsoft YaHei", sans-serif'
  },
  {
    id: 'yahei',
    labelZh: '雅黑 / 思源清雅体',
    labelEn: 'Clean CJK Sans',
    stack: '"Microsoft YaHei UI", "Microsoft YaHei", "Noto Sans SC", "PingFang SC", sans-serif'
  },
  {
    id: 'serif',
    labelZh: '书卷衬线体（任务书风）',
    labelEn: 'Book Serif',
    stack: '"Noto Serif SC", "Source Han Serif SC", "Songti SC", "SimSun", Georgia, serif'
  },
  {
    id: 'mono',
    labelZh: '等宽像素终端体',
    labelEn: 'Industrial Monospace',
    stack: '"Cascadia Mono", "JetBrains Mono", Consolas, "Microsoft YaHei", monospace'
  },
  {
    id: 'custom',
    labelZh: '自定义本机字体',
    labelEn: 'Custom Local Font',
    stack: ''
  }
];

export const MONO_PRESETS: Array<{ id: MonoPresetId; labelZh: string; labelEn: string; stack: string }> = [
  {
    id: 'default',
    labelZh: '系统默认等宽',
    labelEn: 'System Mono',
    stack: 'ui-monospace, "Cascadia Mono", "JetBrains Mono", SFMono-Regular, Menlo, Consolas, monospace'
  },
  {
    id: 'cascadia',
    labelZh: 'Cascadia Mono',
    labelEn: 'Cascadia Mono',
    stack: '"Cascadia Mono", "Cascadia Code", Consolas, monospace'
  },
  {
    id: 'jetbrains',
    labelZh: 'JetBrains Mono',
    labelEn: 'JetBrains Mono',
    stack: '"JetBrains Mono", Consolas, monospace'
  },
  {
    id: 'consolas',
    labelZh: 'Consolas 经典等宽',
    labelEn: 'Consolas',
    stack: 'Consolas, "Courier New", monospace'
  }
];

const SOFT_SLATE_PRESET = THEME_PRESETS.find((p) => p.id === 'gtnh-soft-slate') ?? THEME_PRESETS[0];

export const DEFAULT_CUSTOM_COLORS: CustomThemeColors = { ...SOFT_SLATE_PRESET.palette };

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

const PREFS_KEY_V5 = 'griddeck_ui_prefs_v5';
const PREFS_KEY_V4 = 'griddeck_ui_prefs_v4';
const PREFS_KEY_V3 = 'griddeck_ui_prefs_v3';

export function defaultUiPrefs(): UiPrefs {
  return {
    lang: 'zh',
    theme: 'gtnh-soft-slate',
    customColors: { ...DEFAULT_CUSTOM_COLORS },
    surfaceStyle: 'soft',
    borderRadius: 4,
    showGrid: true,
    navLayout: 'classic',
    dashboardStyle: 'classic',
    aiCopilotOpen: false,
    glassBackdrop: 'auto',
    fontPreset: 'system',
    customFontName: '',
    monoPreset: 'default',
    fontSize: 14,
    density: 'normal',
    browsingMode: false,
    simpleNavMode: false,
    sidebarCollapsed: false,
    compactDensity: false,
    collapsedSections: {},
    dashboardWidgets: DEFAULT_DASHBOARD_WIDGETS.map((w) => ({ ...w }))
  };
}

/**
 * Applies a theme preset and optionally adopts its recommended Studio style pack layout/surface/radius/dashboard/copilot defaults
 * (or restores classic defaults cleanly when switching back to a classic GTNH preset).
 */
export function applyThemeWithStylePack(
  prefs: UiPrefs,
  themeId: Exclude<ThemePresetId, 'custom'>,
  applyLayoutDefaults: boolean
): UiPrefs {
  if (!applyLayoutDefaults) {
    return {
      ...prefs,
      theme: themeId
    };
  }
  const meta = THEME_PRESETS.find((p) => p.id === themeId);
  if (meta && meta.category === 'studio') {
    return {
      ...prefs,
      theme: themeId,
      navLayout: meta.recommendedLayout ?? prefs.navLayout,
      surfaceStyle: meta.recommendedSurface ?? prefs.surfaceStyle,
      borderRadius: meta.recommendedRadius ?? prefs.borderRadius,
      dashboardStyle: meta.recommendedDashboard ?? prefs.dashboardStyle,
      aiCopilotOpen: meta.recommendedCopilot ?? false,
      glassBackdrop: meta.recommendedBackdrop ?? 'auto'
    };
  }
  return {
    ...prefs,
    theme: themeId,
    navLayout: 'classic',
    surfaceStyle: 'soft',
    borderRadius: 4,
    dashboardStyle: 'classic',
    aiCopilotOpen: false,
    glassBackdrop: 'auto'
  };
}

function isValidTheme(id: unknown): id is ThemePresetId {
  return id === 'custom' || THEME_PRESETS.some((p) => p.id === id);
}

function isValidSurfaceStyle(v: unknown): v is SurfaceStyleId {
  return v === 'soft' || v === 'industrial' || v === 'flat' || v === 'glass';
}

function isValidNavLayout(v: unknown): v is NavLayoutId {
  return v === 'classic' || v === 'topnav' || v === 'floating_dock';
}

function isValidDashboardStyle(v: unknown): v is DashboardStyleId {
  return v === 'classic' || v === 'bento';
}

function isValidGlassBackdrop(v: unknown): v is GlassBackdropId {
  return v === 'auto' || v === 'ambient-dark' || v === 'studio-warm' || v === 'aurora-grid' || v === 'clean';
}

function isSafeHexColor(v: unknown): v is string {
  return typeof v === 'string' && /^#([0-9a-fA-F]{3}|[0-9a-fA-F]{6})$/.test(v.trim());
}

const VALID_WIDGET_TYPES = new Set<DashboardWidgetConfig['type']>([
  'vitals',
  'networks',
  'ae_storage',
  'ae_cpus',
  'gt_power',
  'alerts_live',
  'rts_fleet',
  'tick_budget',
  'quick_note'
]);

const FORBIDDEN_KEYS = new Set(['__proto__', 'constructor', 'prototype']);

function clampFontSize(v: unknown, def: number): number {
  const n = typeof v === 'number' ? v : Number(v);
  if (!Number.isFinite(n)) return def;
  return Math.max(12.5, Math.min(20, Math.round(n * 2) / 2));
}

function sanitizeCustomColors(raw: unknown): CustomThemeColors {
  if (!raw || typeof raw !== 'object' || Array.isArray(raw)) {
    return { ...DEFAULT_CUSTOM_COLORS };
  }
  const c = raw as Record<string, unknown>;
  const pick = (key: keyof Omit<CustomThemeColors, 'isLight'>): string =>
    isSafeHexColor(c[key]) ? c[key].trim() : DEFAULT_CUSTOM_COLORS[key];
  return {
    isLight: typeof c.isLight === 'boolean' ? c.isLight : DEFAULT_CUSTOM_COLORS.isLight,
    bg: pick('bg'),
    panel: pick('panel'),
    panelAlt: pick('panelAlt'),
    slotBg: pick('slotBg'),
    border: pick('border'),
    text: pick('text'),
    muted: pick('muted'),
    accent: pick('accent'),
    cyan: pick('cyan')
  };
}

function sanitizeCollapsedSections(raw: unknown): Record<string, boolean> {
  if (!raw || typeof raw !== 'object' || Array.isArray(raw)) return {};
  const out: Record<string, boolean> = {};
  for (const [k, v] of Object.entries(raw as Record<string, unknown>)) {
    if (FORBIDDEN_KEYS.has(k) || !k || k.length > 64) continue;
    if (typeof v === 'boolean') {
      out[k] = v;
    }
  }
  return out;
}

function sanitizeDashboardWidgets(raw: unknown, fallback: DashboardWidgetConfig[]): DashboardWidgetConfig[] {
  if (!Array.isArray(raw)) return fallback;
  const seen = new Set<string>();
  const valid: DashboardWidgetConfig[] = [];
  for (let i = 0; i < raw.length && valid.length < 32; i++) {
    const item = raw[i];
    if (!item || typeof item !== 'object' || Array.isArray(item)) continue;
    const r = item as Record<string, unknown>;
    const type = r.type as DashboardWidgetConfig['type'];
    if (typeof type !== 'string' || !VALID_WIDGET_TYPES.has(type)) continue;
    const rawId = typeof r.id === 'string' && r.id.trim() ? r.id.trim().slice(0, 64) : `w-${type}-${i}`;
    if (seen.has(rawId)) continue;
    seen.add(rawId);
    const spanNum = Number(r.span);
    const span: 1 | 2 | 3 = spanNum === 3 ? 3 : spanNum === 2 ? 2 : 1;
    const widget: DashboardWidgetConfig = { id: rawId, type, span };
    if (typeof r.locked === 'boolean') widget.locked = r.locked;
    if (typeof r.noteText === 'string') widget.noteText = r.noteText.slice(0, 4000);
    valid.push(widget);
  }
  return valid.length > 0 ? valid : fallback;
}

/**
 * Validates and normalizes untrusted UI preference payloads (from localStorage or JSON import).
 */
export function sanitizeUiPrefs(raw: unknown): UiPrefs {
  const def = defaultUiPrefs();
  if (!raw || typeof raw !== 'object' || Array.isArray(raw)) {
    return def;
  }
  const parsed = raw as Record<string, unknown>;
  const density: DensityId =
    parsed.density === 'compact' || parsed.density === 'relaxed' || parsed.density === 'normal'
      ? parsed.density
      : parsed.compactDensity === true
        ? 'compact'
        : 'normal';

  const borderRadiusRaw = typeof parsed.borderRadius === 'number' ? parsed.borderRadius : Number(parsed.borderRadius);
  const borderRadius = Number.isFinite(borderRadiusRaw)
    ? Math.max(0, Math.min(20, Math.round(borderRadiusRaw)))
    : def.borderRadius;

  const fontPreset =
    typeof parsed.fontPreset === 'string' && FONT_PRESETS.some((f) => f.id === parsed.fontPreset)
      ? (parsed.fontPreset as FontPresetId)
      : def.fontPreset;

  const monoPreset =
    typeof parsed.monoPreset === 'string' && MONO_PRESETS.some((m) => m.id === parsed.monoPreset)
      ? (parsed.monoPreset as MonoPresetId)
      : def.monoPreset;

  const customFontName =
    typeof parsed.customFontName === 'string'
      ? parsed.customFontName.replace(/["';{}<>\\]/g, '').trim().slice(0, 80)
      : '';

  return {
    lang: parsed.lang === 'en' ? 'en' : 'zh',
    theme: isValidTheme(parsed.theme) ? parsed.theme : def.theme,
    customColors: sanitizeCustomColors(parsed.customColors),
    surfaceStyle: isValidSurfaceStyle(parsed.surfaceStyle) ? parsed.surfaceStyle : def.surfaceStyle,
    borderRadius,
    showGrid: typeof parsed.showGrid === 'boolean' ? parsed.showGrid : def.showGrid,
    navLayout: isValidNavLayout(parsed.navLayout) ? parsed.navLayout : def.navLayout,
    dashboardStyle: isValidDashboardStyle(parsed.dashboardStyle) ? parsed.dashboardStyle : def.dashboardStyle,
    aiCopilotOpen: Boolean(parsed.aiCopilotOpen),
    glassBackdrop: isValidGlassBackdrop(parsed.glassBackdrop) ? parsed.glassBackdrop : def.glassBackdrop,
    fontPreset,
    customFontName,
    monoPreset,
    fontSize: clampFontSize(parsed.fontSize, def.fontSize),
    density,
    browsingMode: Boolean(parsed.browsingMode),
    simpleNavMode: Boolean(parsed.simpleNavMode),
    sidebarCollapsed: Boolean(parsed.sidebarCollapsed),
    compactDensity: density === 'compact',
    collapsedSections: sanitizeCollapsedSections(parsed.collapsedSections),
    dashboardWidgets: sanitizeDashboardWidgets(parsed.dashboardWidgets, def.dashboardWidgets)
  };
}

export function loadUiPrefs(): UiPrefs {
  const def = defaultUiPrefs();
  try {
    const rawV5 = localStorage.getItem(PREFS_KEY_V5);
    const rawV4 = localStorage.getItem(PREFS_KEY_V4);
    const raw = rawV5 || rawV4 || localStorage.getItem(PREFS_KEY_V3);
    if (!raw) return def;
    const isV5 = Boolean(rawV5);
    const isV4OrNewer = Boolean(rawV5 || rawV4);
    const parsed: unknown = JSON.parse(raw);
    const sanitized = sanitizeUiPrefs(parsed);
    const rawRec = parsed && typeof parsed === 'object' && !Array.isArray(parsed)
      ? (parsed as Record<string, unknown>)
      : {};
    return {
      ...sanitized,
      theme: isV4OrNewer ? sanitized.theme : def.theme,
      fontSize: !isV5 && rawRec.fontSize === 13.5 ? def.fontSize : sanitized.fontSize
    };
  } catch {
    return def;
  }
}

export function saveUiPrefs(prefs: UiPrefs): void {
  try {
    localStorage.setItem(PREFS_KEY_V5, JSON.stringify(prefs));
  } catch {
    // ignore quota errors
  }
}

function hexToRgba(hex: string, alpha: number): string {
  const clean = hex.replace('#', '').trim();
  const full = clean.length === 3 ? clean.split('').map((c) => c + c).join('') : clean;
  if (full.length !== 6) return `rgba(229, 169, 60, ${alpha})`;
  const r = parseInt(full.slice(0, 2), 16);
  const g = parseInt(full.slice(2, 4), 16);
  const b = parseInt(full.slice(4, 6), 16);
  if ([r, g, b].some((n) => Number.isNaN(n))) return `rgba(229, 169, 60, ${alpha})`;
  return `rgba(${r}, ${g}, ${b}, ${alpha})`;
}

function adjustHex(hex: string, delta: number): string {
  const clean = hex.replace('#', '').trim();
  const full = clean.length === 3 ? clean.split('').map((c) => c + c).join('') : clean;
  if (full.length !== 6) return hex;
  const clamp = (n: number) => Math.max(0, Math.min(255, n));
  const r = clamp(parseInt(full.slice(0, 2), 16) + delta);
  const g = clamp(parseInt(full.slice(2, 4), 16) + delta);
  const b = clamp(parseInt(full.slice(4, 6), 16) + delta);
  return `#${[r, g, b].map((n) => n.toString(16).padStart(2, '0')).join('')}`;
}

const CUSTOM_CSS_VAR_KEYS = [
  '--bg',
  '--panel',
  '--panel-alt',
  '--panel-elev',
  '--surface-deep',
  '--slot-bg',
  '--slot-hover',
  '--border',
  '--border-strong',
  '--text',
  '--muted',
  '--accent',
  '--accent-dim',
  '--cyan',
  '--slot-lo',
  '--slot-hi',
  '--bevel-hi',
  '--bevel-lo',
  '--btn-hover-bg',
  '--btn-hover-text',
  '--nav-active-text',
  '--bg-grid',
  '--glass-panel',
  '--glass-panel-alt',
  '--glass-border'
];

export type ResolvedBackdropId = Exclude<GlassBackdropId, 'auto'> | 'none';

export function resolveBackdrop(prefs: UiPrefs): ResolvedBackdropId {
  if (prefs.glassBackdrop && prefs.glassBackdrop !== 'auto') {
    return prefs.glassBackdrop;
  }
  const presetMeta = THEME_PRESETS.find((p) => p.id === prefs.theme);
  if (presetMeta?.recommendedBackdrop && presetMeta.recommendedBackdrop !== 'auto') {
    return presetMeta.recommendedBackdrop;
  }
  const isLight =
    prefs.theme === 'custom'
      ? Boolean(prefs.customColors.isLight)
      : Boolean(presetMeta?.palette.isLight);
  if (prefs.surfaceStyle === 'glass') {
    return isLight ? 'aurora-grid' : 'ambient-dark';
  }
  return 'none';
}

export function applyThemeToDocument(prefs: UiPrefs): void {
  const root = document.documentElement;
  const presetMeta = THEME_PRESETS.find((p) => p.id === prefs.theme);
  const isLight =
    prefs.theme === 'custom'
      ? Boolean(prefs.customColors.isLight)
      : Boolean(presetMeta?.palette.isLight);
  const isStudio = prefs.theme !== 'custom' && (prefs.theme.startsWith('studio-') || presetMeta?.category === 'studio');
  const resolvedBackdrop = resolveBackdrop(prefs);

  root.lang = prefs.lang === 'en' ? 'en' : 'zh-CN';
  document.title =
    prefs.lang === 'en'
      ? 'GridDeck — GTNH 2.9.0 Command Platform'
      : 'GridDeck 网格中枢 — GTNH 2.9.0 指挥平台';

  root.setAttribute('data-theme', prefs.theme);
  root.setAttribute('data-scheme', isLight ? 'light' : 'dark');
  root.setAttribute('data-surface', prefs.surfaceStyle || 'soft');
  root.setAttribute('data-grid', prefs.showGrid ? 'on' : 'off');
  root.setAttribute('data-density', prefs.density || (prefs.compactDensity ? 'compact' : 'normal'));
  root.setAttribute('data-nav-layout', prefs.navLayout || 'classic');
  root.setAttribute('data-studio', isStudio ? '1' : '0');
  root.setAttribute('data-backdrop', resolvedBackdrop);

  // Clear or apply custom theme inline variables
  if (prefs.theme === 'custom') {
    const c = prefs.customColors;
    const s = root.style;
    s.setProperty('--bg', c.bg);
    s.setProperty('--panel', c.panel);
    s.setProperty('--panel-alt', c.panelAlt);
    s.setProperty('--panel-elev', adjustHex(c.panel, c.isLight ? -7 : 10));
    s.setProperty('--surface-deep', adjustHex(c.slotBg, c.isLight ? -8 : -8));
    s.setProperty('--slot-bg', c.slotBg);
    s.setProperty('--slot-hover', adjustHex(c.slotBg, c.isLight ? -10 : 18));
    s.setProperty('--border', c.border);
    s.setProperty('--border-strong', adjustHex(c.border, c.isLight ? -24 : 22));
    s.setProperty('--text', c.text);
    s.setProperty('--muted', c.muted);
    s.setProperty('--accent', c.accent);
    s.setProperty('--accent-dim', hexToRgba(c.accent, c.isLight ? 0.14 : 0.16));
    s.setProperty('--cyan', c.cyan);
    s.setProperty('--slot-lo', adjustHex(c.slotBg, c.isLight ? -42 : -14));
    s.setProperty('--slot-hi', c.isLight ? '#ffffff' : adjustHex(c.border, 16));
    s.setProperty('--bevel-hi', c.isLight ? 'rgba(255,255,255,0.7)' : 'rgba(255,255,255,0.07)');
    s.setProperty('--bevel-lo', c.isLight ? 'rgba(15,23,42,0.08)' : 'rgba(0,0,0,0.42)');
    s.setProperty('--btn-hover-bg', adjustHex(c.panel, c.isLight ? -12 : 18));
    s.setProperty('--btn-hover-text', c.isLight ? c.text : '#ffffff');
    s.setProperty('--nav-active-text', c.isLight ? c.text : '#ffffff');
    s.setProperty('--bg-grid', c.isLight ? 'rgba(15,23,42,0.04)' : 'rgba(255,255,255,0.028)');
    s.setProperty('--glass-panel', hexToRgba(c.panel, c.isLight ? 0.74 : 0.56));
    s.setProperty('--glass-panel-alt', hexToRgba(c.panelAlt, c.isLight ? 0.8 : 0.66));
    s.setProperty('--glass-border', c.isLight ? 'rgba(15,23,42,0.12)' : 'rgba(255,255,255,0.16)');
  } else {
    for (const k of CUSTOM_CSS_VAR_KEYS) {
      root.style.removeProperty(k);
    }
  }

  // Typography & Scale
  const fontDef = FONT_PRESETS.find((f) => f.id === prefs.fontPreset) || FONT_PRESETS[0];
  let sansStack = fontDef.stack;
  if (prefs.fontPreset === 'custom' && prefs.customFontName.trim()) {
    const cleanName = prefs.customFontName.trim().replace(/["';{}]/g, '');
    sansStack = `"${cleanName}", ${FONT_PRESETS[0].stack}`;
  } else if (!sansStack) {
    sansStack = FONT_PRESETS[0].stack;
  }
  const monoDef = MONO_PRESETS.find((m) => m.id === prefs.monoPreset) || MONO_PRESETS[0];
  const rMd = Math.max(0, Math.min(20, prefs.borderRadius ?? 4));
  const rSm = Math.max(0, Math.round(rMd * 0.75));
  const rLg = Math.min(24, rMd + 4);
  const fSize = clampFontSize(prefs.fontSize, 14);

  root.style.setProperty('--font-sans', sansStack);
  root.style.setProperty('--mono', monoDef.stack);
  root.style.setProperty('--base-font-size', `${fSize}px`);
  root.style.setProperty('--radius-md', `${rMd}px`);
  root.style.setProperty('--radius-sm', `${rSm}px`);
  root.style.setProperty('--radius-lg', `${rLg}px`);
}
