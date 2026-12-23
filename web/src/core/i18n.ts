import { UiLang } from './panelRegistry';

const ZH: Record<string, string> = {
  brand: 'GridDeck 网格中枢',
  connected: '已连接',
  connecting: '连接中',
  disconnected: '已断开',
  logout: '退出',
  preset: '预设',
  browsingMode: '浏览模式',
  fullscreen: '全屏',
  noNetwork: '默认全局视角',
  refreshNetworks: '刷新网络列表',
  // Sidebar 20+ items
  'nav.dashboard': '仪表盘',
  'nav.storage': '存储',
  'nav.fluids': '流体库存',
  'nav.essentia': '源质',
  'nav.cpus': '合成处理器',
  'nav.power': '电力',
  'nav.topology': '网络拓扑',
  'nav.gt': 'GT 机器',
  'nav.recipes': '配方',
  'nav.patterns': '样板编辑器',
  'nav.ordering': 'AE 下单',
  'nav.chat': '聊天',
  'nav.scanner': '链接扫描器',
  'nav.monitors': '监视器绑定',
  'nav.planner': '计划器',
  'nav.quests': '任务书',
  'nav.ai': 'AI 助手',
  'nav.alerts': '告警历史',
  'nav.admin': '管理控制台',
  'nav.settings': '设置',
  'nav.rts': '3D 指挥沙盘',
  'nav.vehicles': '载具机库',
  'nav.gtswn': '无线与量子网',
  'nav.gtmb': '喵蓝图库',
  'nav.drawers': '抽屉与自适应仓储',
  'nav.gtsr': '蒸汽枢纽终端',
  // Sidebar sections
  'sec.overview': '总览与指挥',
  'sec.ae': 'AE2 与物流',
  'sec.gt': '格雷科技与生产',
  'sec.addons': '拓展生态',
  'sec.collab': '协同与智能',
  'sec.system': '系统管理',
  // Admin Console tabs
  'admin.title': '管理控制台',
  'admin.subtitle': '服务端命令、强制刷新、性能诊断、热点分析、玩家网络与资源管理。',
  'admin.tab.status': '状态',
  'admin.tab.refresh': '运维刷新',
  'admin.tab.service': '服务',
  'admin.tab.diagnostics': '性能诊断',
  'admin.tab.profiler': '性能分析',
  'admin.tab.qq': 'QQ 群机器人',
  'admin.tab.console': '服务端后台',
  'admin.tab.networks': '玩家网络',
  'admin.tab.resources': '资源',
  'admin.tab.dh': 'DH 远景运维',
  // Dashboard
  'dash.title': '基地总览仪表盘',
  'dash.subtitle': '实时汇总服务端体征、网络健康、AE 存储、合成队列与 3D RTS/载具编队，支持拖拽重排与浏览模式。',
  'dash.edit': '编辑布局',
  'dash.doneEdit': '完成编辑',
  'dash.addWidget': '添加组件',
  'dash.reset': '重置默认',
  'dash.refresh': '刷新数据',
  // Settings
  'set.title': '系统设置与个性化',
  'set.subtitle': '多套浅色/柔灰/工业主题、自定义配色、字体字号、轻重质感、带宽档位与布局备份。',
  'wave.planned': '功能建设中（已纳入路线图）',
  'wave.openRts': '前往 3D RTS 沙盘查看现有功能',
  'wave.openDash': '返回仪表盘'
};

const EN: Record<string, string> = {
  brand: 'GridDeck Command',
  connected: 'Connected',
  connecting: 'Connecting',
  disconnected: 'Disconnected',
  logout: 'Logout',
  preset: 'Preset',
  browsingMode: 'Browsing Mode',
  fullscreen: 'Fullscreen',
  noNetwork: 'All Networks',
  refreshNetworks: 'Refresh Networks',
  'nav.dashboard': 'Dashboard',
  'nav.storage': 'Storage',
  'nav.fluids': 'Fluid Storage',
  'nav.essentia': 'Essentia',
  'nav.cpus': 'Crafting CPUs',
  'nav.power': 'Power',
  'nav.topology': 'Network Topology',
  'nav.gt': 'GT Machines',
  'nav.recipes': 'Recipes',
  'nav.patterns': 'Pattern Editor',
  'nav.ordering': 'AE Ordering',
  'nav.chat': 'Chat',
  'nav.scanner': 'Link Scanner',
  'nav.monitors': 'Monitor Binding',
  'nav.planner': 'Planner',
  'nav.quests': 'Questbook',
  'nav.ai': 'AI Assistant',
  'nav.alerts': 'Alert History',
  'nav.admin': 'Admin Console',
  'nav.settings': 'Settings',
  'nav.rts': '3D RTS Sandbox',
  'nav.vehicles': 'Vehicle Hangar',
  'nav.gtswn': 'Wireless & Quantum',
  'nav.gtmb': 'Blueprint Library',
  'nav.drawers': 'Drawers & Storage',
  'nav.gtsr': 'Steam Hub Terminal',
  'sec.overview': 'Overview & RTS',
  'sec.ae': 'AE2 & Logistics',
  'sec.gt': 'GregTech & Industry',
  'sec.addons': 'Mod Addons',
  'sec.collab': 'Collab & AI',
  'sec.system': 'System',
  'admin.title': 'Admin Console',
  'admin.subtitle': 'Server commands, forced refresh, performance diagnostics, JVM hotspot profiling, player networks & resources.',
  'admin.tab.status': 'Status',
  'admin.tab.refresh': 'Ops Refresh',
  'admin.tab.service': 'Service',
  'admin.tab.diagnostics': 'Diagnostics',
  'admin.tab.profiler': 'Profiler',
  'admin.tab.qq': 'QQ Group Bot',
  'admin.tab.console': 'Server Console',
  'admin.tab.networks': 'Player Networks',
  'admin.tab.resources': 'Resources',
  'admin.tab.dh': 'DH Ops',
  'dash.title': 'Base Operations Dashboard',
  'dash.subtitle': 'Unified live vitals, network health, AE storage, crafting queues, and 3D RTS/Vehicle fleet overview.',
  'dash.edit': 'Edit Layout',
  'dash.doneEdit': 'Done Editing',
  'dash.addWidget': 'Add Widget',
  'dash.reset': 'Reset Default',
  'dash.refresh': 'Refresh',
  'set.title': 'Settings & Personalization',
  'set.subtitle': 'Light/soft/industrial themes, custom colors, typography, font size, tier governor & JSON backup.',
  'wave.planned': 'Scheduled in Roadmap',
  'wave.openRts': 'Open 3D RTS Sandbox',
  'wave.openDash': 'Back to Dashboard'
};

export function t(lang: UiLang | undefined, key: string): string {
  const dict = lang === 'en' ? EN : ZH;
  return dict[key] || ZH[key] || key;
}

// ---- Centralized Chinese/English Enum & Status Translators ----

const TIER_PARAM_ENUM_ZH: Record<string, string> = {
  // 3D renderQuality
  low: '低画质（省性能）',
  medium: '中画质（均衡推荐）',
  high: '高画质（精细）',
  // AE iconPreload
  viewport: '仅加载可见区域',
  prefetch1: '预加载相邻页（推荐）',
  eager: '全量积极预加载',
  // RTS visualMode
  textures: '真实方块贴图',
  tactical: '战术色块视角',
  // Generic fallbacks
  off: '关闭',
  on: '开启',
  auto: '自动',
  fast: '极速',
  balanced: '均衡',
  rich: '丰富',
  none: '无',
  all: '全部',
  compact: '紧凑',
  normal: '标准',
  relaxed: '舒展'
};

const TIER_PARAM_ENUM_EN: Record<string, string> = {
  low: 'Low (Performance)',
  medium: 'Medium (Balanced)',
  high: 'High (Detailed)',
  viewport: 'Viewport Only',
  prefetch1: 'Prefetch Next Page',
  eager: 'Eager Preload All',
  textures: 'Real Block Textures',
  tactical: 'Tactical Color Blocks',
  off: 'Off',
  on: 'On',
  auto: 'Auto',
  fast: 'Fast',
  balanced: 'Balanced',
  rich: 'Rich',
  none: 'None',
  all: 'All',
  compact: 'Compact',
  normal: 'Normal',
  relaxed: 'Relaxed'
};

export function labelTierEnumOption(lang: UiLang | undefined, value: string): string {
  const key = String(value || '').trim().toLowerCase();
  const map = lang === 'en' ? TIER_PARAM_ENUM_EN : TIER_PARAM_ENUM_ZH;
  return map[key] || value;
}

const EXT_STATE_ZH: Record<string, string> = {
  ENABLED: '运行中',
  DISABLED: '已停用',
  WAITING_DEP: '等待依赖',
  DEGRADED: '已降级',
  FAULTED: '异常熔断',
  REJECTED: '版本不兼容',
  STARTING: '启动中',
  STOPPING: '停止中',
  DISCOVERED: '已发现'
};

export function labelExtState(lang: UiLang | undefined, state: string): string {
  if (lang === 'en') return state;
  return EXT_STATE_ZH[String(state || '').toUpperCase()] || state;
}

const NET_STATUS_ZH: Record<string, string> = {
  healthy: '正常',
  ok: '正常',
  online: '在线',
  active: '活跃',
  running: '运行中',
  degraded: '降级',
  warning: '警告',
  warn: '警告',
  stale: '陈旧',
  offline: '离线',
  down: '断开',
  error: '异常',
  unknown: '未知',
  idle: '空闲',
  paused: '暂停',
  stopped: '已停止',
  busy: '忙碌'
};

export function labelNetStatus(lang: UiLang | undefined, status: string): string {
  const s = String(status || '').trim().toLowerCase();
  if (lang === 'en') return status;
  return NET_STATUS_ZH[s] || status;
}

const ROLE_ZH: Record<string, string> = {
  OP: '管理员',
  OWNER: '主人',
  GUEST: '访客'
};

export function labelRole(lang: UiLang | undefined, role: string | undefined, isOp?: boolean): string {
  const r = String(role || (isOp ? 'OP' : 'OWNER')).toUpperCase();
  if (lang === 'en') return r;
  return ROLE_ZH[r] || r;
}

const TIER_ZH: Record<string, string> = {
  L1: 'L1 省流',
  L2: 'L2 均衡',
  L3: 'L3 高刷',
  CUSTOM: '自定义'
};

export function labelTier(lang: UiLang | undefined, tier: string): string {
  const k = String(tier || '').toUpperCase();
  if (lang === 'en') return k === 'CUSTOM' ? 'Custom' : k;
  return TIER_ZH[k] || tier;
}

const EXT_NAME_ZH: Record<string, string> = {
  ae: 'AE2 仓储与合成',
  gt: '格雷科技电力与机器',
  rts: '3D 指挥沙盘',
  vehicle: '载具与无人机编队',
  recipe: 'NEI 配方库',
  quest: 'BetterQuesting 任务书',
  planner: '工业生产计划器',
  monitor: '监视器绑定',
  social: '双向聊天与截图',
  alerts: '多通道实时告警',
  ai: 'AI 工业指挥官',
  example: '示例验证扩展',
  gtswn: 'GTSWN 无线与量子网',
  gtnl: 'GTNL 无线蒸汽与 ME',
  tst: 'TST 戴森球与无线算力',
  gtmb: 'GTMB 喵蓝图库',
  storage_plus: '抽屉与 AE2 仓储拓展',
  gtsr: 'GTSR 蒸汽枢纽终端',
  dh: 'Distant Horizons 远景运维',
  addons: '特色拓展遥测包'
};

export function labelExtName(lang: UiLang | undefined, extId: string, fallbackName?: string): string {
  if (lang === 'en') return fallbackName || extId;
  return EXT_NAME_ZH[String(extId || '').toLowerCase()] || fallbackName || extId;
}

const SCALE_LEVEL_ZH: Record<string, string> = {
  small: '小型',
  medium: '中型',
  large: '大型',
  huge: '超大型'
};

export function labelScaleLevel(lang: UiLang | undefined, level: string): string {
  const k = String(level || '').toLowerCase();
  if (lang === 'en') return k.toUpperCase();
  return SCALE_LEVEL_ZH[k] || level;
}
