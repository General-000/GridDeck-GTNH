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

  // Common actions & states
  'common.refresh': '刷新',
  'common.save': '保存',
  'common.cancel': '取消',
  'common.confirm': '确认',
  'common.close': '关闭',
  'common.delete': '删除',
  'common.reset': '重置',
  'common.search': '搜索',
  'common.loading': '加载中…',
  'common.retry': '重试',
  'common.enable': '启用',
  'common.disable': '关闭',
  'common.enabled': '已启用',
  'common.disabled': '已停用',
  'common.unknown': '未知',
  'common.copy': '复制',
  'common.copied': '已复制',
  'common.export': '导出',
  'common.import': '导入',
  'common.dismiss': '知道了',
  'common.yes': '是',
  'common.no': '否',
  'common.all': '全部',
  'common.none': '无',
  'common.online': '在线',
  'common.offline': '离线',
  'common.error': '错误',
  'common.warning': '警告',
  'common.ok': '正常',
  'common.noData': '暂无数据',

  // Login screen
  'login.banner': '网格中枢控制台 · GTNH 2.9.0+',
  'login.title': 'GridDeck 网格中枢',
  'login.subtitle': '工业基地控制终端',
  'login.mode.code': '登录码',
  'login.mode.password': '长期密码',
  'login.mode.token': '访问令牌',
  'login.username': '玩家名',
  'login.usernamePlaceholder': '例如 Starshards456',
  'login.secret.code': '6 位一次性登录码',
  'login.secret.password': '登录密码',
  'login.secret.token': '主人 / 访客令牌',
  'login.placeholder.code': '游戏内输入 /gd code 获取',
  'login.placeholder.password': '输入 /gd passwd 或网页设置中配置的密码',
  'login.placeholder.token': '粘贴 gdo_... 或 gdg_... 令牌',
  'login.submit': '接入中枢终端',
  'login.busy': '正在鉴权…',
  'login.localDirect': '单人免密直连',
  'login.errFailed': '登录失败',
  'login.errUnreachable': '无法连接 GridDeck 服务端',
  'login.errLocalUnavailable': '本地免密登录不可用',
  'login.hint.code': '在游戏聊天栏输入 /gd code（或在控制台输入 gd code 玩家名）即可生成 5 分钟有效登录码。',
  'login.hint.password': '在游戏内执行 /gd passwd 你的密码 设置长期登录密码；登录后也可在「设置」中通过 /api/auth/password 在线修改密码（PBKDF2 哈希安全落盘）。',
  'login.hint.token': '在游戏内执行 /gd token 或 /gd token guest 访客名 签发只读/主人令牌。',

  // Shell & App
  'shell.connectingHub': '正在连接 GridDeck 工业中枢…',
  'shell.waitingHello': '正在等待 WebSocket hello 握手…',
  'shell.loadingModule': '正在按需加载模块…',
  'shell.moduleLoadFailed': '扩展面板加载失败',
  'shell.extDisabled': '当前未启用，可在管理控制台启用。',
  'shell.extMissing': '当前未启用或未检测到对应模组，可在管理控制台查看状态。',
  'shell.openMenu': '打开导航菜单',
  'shell.closeMenu': '关闭导航菜单',
  'shell.simpleMode': '简洁模式',
  'shell.fullMenu': '完整菜单',
  'shell.collapse': '收起菜单',
  'shell.expand': '展开侧栏',
  'shell.readOnlyBadge': '浏览模式',
  'shell.exitReadOnly': '点击退出只读浏览模式',
  'shell.switchNetwork': '切换当前活跃网络',
  'shell.quickPrefsTitle': '快捷偏好（主题 / 质感 / 字号 / 语言 / 档位）',
  'shell.quickHeader': '快捷外观与中枢控制',
  'shell.theme': '界面主题',
  'shell.themeLight': '浅色清爽系',
  'shell.themeSoft': '柔灰轻暗系',
  'shell.themeDark': '经典工业深色系',
  'shell.themeCustom': '自定义主题配色…',
  'shell.surface': '界面质感',
  'shell.fontSize': '字体大小',
  'shell.language': '界面语言',
  'shell.bandwidthTier': '传输档位',
  'shell.customTierTitle': '自定义传输参数',
  'shell.simpleNavMode': '简洁导航模式',
  'shell.readOnlyBrowsing': '只读浏览模式',
  'shell.openSettings': '打开完整主题、配色与字体设置 →',
  'shell.refreshNow': '立即刷新',
  'shell.systemAlert': '系统告警',
  'shell.experimental': '实验',
  'shell.navUnavailableTitle': '面板不可用',
  'shell.navUnavailableDesc': '当前导航目标未注册或对应扩展不可用。',

  // Error Boundary
  'boundary.title': '面板运行异常（已被主体错误边界隔离）',
  'boundary.descPrefix': '面板',
  'boundary.descSuffix': '抛出未捕获错误，GridDeck 外壳与其他面板不受影响。',
  'boundary.retry': '重新挂载面板',

  // Platform Status Panel
  'platform.title': '平台状态（OP 专享）',
  'platform.reloadWaiting': '重检 WAITING_DEP',
  'platform.protocol': '协议',
  'platform.coreApi': 'Core API',
  'platform.activeSessions': '在线会话',
  'platform.totalSubs': '总订阅',
  'platform.tickUsed': 'Tick 耗时',
  'platform.discoveredExts': '已发现扩展与稳定性监控',
  'platform.col.ext': '扩展',
  'platform.col.state': '状态',
  'platform.col.faultQuota': '故障 / 配额',
  'platform.col.blocks': '保留方块',
  'platform.col.actions': '操作',
  'platform.runtimeOverride': '[运行时覆盖]',
  'platform.failures': '异常',
  'platform.retries': '重试',
  'platform.tasks': '任务',
  'platform.watchdog': '看门狗',

  // Socket errors
  'socket.notConnected': 'WebSocket 未连接',
  'socket.disconnected': '连接已断开',
  'socket.timeout': '请求超时',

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
  'set.passwordTitle': '登录密码管理',
  'set.importInvalid': '导入失败：JSON 格式无效',
  'set.importSuccess': '配置已安全校验并导入',

  // Wave 3 shared panel strings
  'alerts.title': '告警历史与阈值规则',
  'alerts.browserNotify': '浏览器桌面通知',
  'alerts.ack': '确认告警',
  'alerts.ackAll': '全部确认',
  'ai.title': 'AI 工业指挥官',
  'ai.ephemeralKeyHint': '个人 API Key 仅保留在当前会话内存中，绝不写入 localStorage，退出登录时自动清除。',
  'ai.rememberSession': '在当前标签页会话中记住（关闭标签页即清除）',
  'gt.machines.title': 'GT5U 机器监控',
  'gt.power.title': '电力与电网遥测',
  'ae.storage.title': 'AE2 存储终端',
  'ae.cpus.title': 'AE2 合成处理器分析',
  'rts.title': '3D 基地指挥沙盘',
  'recipe.title': 'NEI 配方检索',
  'quest.title': 'BetterQuesting 任务书',
  'planner.title': '基地生产计划器',
  'monitor.title': '遥测监视器绑定',
  'social.title': '双向聊天与截图',
  'vehicle.title': '载具与无人机机库',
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

  // Common actions & states
  'common.refresh': 'Refresh',
  'common.save': 'Save',
  'common.cancel': 'Cancel',
  'common.confirm': 'Confirm',
  'common.close': 'Close',
  'common.delete': 'Delete',
  'common.reset': 'Reset',
  'common.search': 'Search',
  'common.loading': 'Loading…',
  'common.retry': 'Retry',
  'common.enable': 'Enable',
  'common.disable': 'Disable',
  'common.enabled': 'Enabled',
  'common.disabled': 'Disabled',
  'common.unknown': 'Unknown',
  'common.copy': 'Copy',
  'common.copied': 'Copied',
  'common.export': 'Export',
  'common.import': 'Import',
  'common.dismiss': 'Dismiss',
  'common.yes': 'Yes',
  'common.no': 'No',
  'common.all': 'All',
  'common.none': 'None',
  'common.online': 'Online',
  'common.offline': 'Offline',
  'common.error': 'Error',
  'common.warning': 'Warning',
  'common.ok': 'OK',
  'common.noData': 'No data',

  // Login screen
  'login.banner': 'GRIDDECK COMMAND CONSOLE · GTNH 2.9.0+',
  'login.title': 'GridDeck Command',
  'login.subtitle': 'Industrial Base Control Terminal',
  'login.mode.code': 'Login Code',
  'login.mode.password': 'Password',
  'login.mode.token': 'Access Token',
  'login.username': 'Player Name',
  'login.usernamePlaceholder': 'e.g. Starshards456',
  'login.secret.code': '6-Digit One-Time Code',
  'login.secret.password': 'Login Password',
  'login.secret.token': 'Owner / Guest Token',
  'login.placeholder.code': 'Run /gd code in-game to generate',
  'login.placeholder.password': 'Password set via /gd passwd or Web Settings',
  'login.placeholder.token': 'Paste gdo_... or gdg_... token',
  'login.submit': 'Connect to Command Hub',
  'login.busy': 'Authenticating…',
  'login.localDirect': 'Local Direct Sign-In',
  'login.errFailed': 'Authentication failed',
  'login.errUnreachable': 'Unable to reach GridDeck server',
  'login.errLocalUnavailable': 'Local passwordless sign-in is unavailable',
  'login.hint.code': 'Run /gd code in-game chat (or gd code <player> in server console) to issue a 5-minute one-time code.',
  'login.hint.password': 'Set a persistent password in-game via /gd passwd <password>, or update it anytime in Settings via POST /api/auth/password (stored with PBKDF2 hashing).',
  'login.hint.token': 'Run /gd token or /gd token guest <guestName> in-game to mint an owner or read-only guest token.',

  // Shell & App
  'shell.connectingHub': 'Connecting to GridDeck Command Hub…',
  'shell.waitingHello': 'Waiting for WebSocket hello handshake…',
  'shell.loadingModule': 'Loading module on demand…',
  'shell.moduleLoadFailed': 'Failed to load extension panel',
  'shell.extDisabled': 'is currently disabled. Enable it in the Admin Console.',
  'shell.extMissing': 'is disabled or its target mod was not detected. Check status in the Admin Console.',
  'shell.openMenu': 'Open navigation menu',
  'shell.closeMenu': 'Close navigation menu',
  'shell.simpleMode': 'Simple Mode',
  'shell.fullMenu': 'Full Menu',
  'shell.collapse': 'Collapse',
  'shell.expand': 'Expand sidebar',
  'shell.readOnlyBadge': 'READ-ONLY',
  'shell.exitReadOnly': 'Click to exit Read-Only Browsing Mode',
  'shell.switchNetwork': 'Switch active AE/Base network',
  'shell.quickPrefsTitle': 'Quick Preferences (Theme / Surface / Font / Language / Tier)',
  'shell.quickHeader': 'Quick Appearance & Controls',
  'shell.theme': 'Theme',
  'shell.themeLight': 'Light / Airy',
  'shell.themeSoft': 'Soft Dark',
  'shell.themeDark': 'GTNH Industrial Dark',
  'shell.themeCustom': 'Custom Theme…',
  'shell.surface': 'Surface',
  'shell.fontSize': 'Font Size',
  'shell.language': 'Language',
  'shell.bandwidthTier': 'Bandwidth Tier',
  'shell.customTierTitle': 'Custom Tier Parameters',
  'shell.simpleNavMode': 'Simple Nav Mode',
  'shell.readOnlyBrowsing': 'Read-Only Browsing',
  'shell.openSettings': 'Open Full Theme & Font Studio →',
  'shell.refreshNow': 'Refresh Now',
  'shell.systemAlert': 'System Alert',
  'shell.experimental': 'Exp',
  'shell.navUnavailableTitle': 'Panel Unavailable',
  'shell.navUnavailableDesc': 'This navigation view is unregistered or its backing extension is unavailable.',

  // Error Boundary
  'boundary.title': 'Panel Runtime Error (Isolated by Error Boundary)',
  'boundary.descPrefix': 'Panel',
  'boundary.descSuffix': 'threw an uncaught error. The GridDeck shell and other panels remain unaffected.',
  'boundary.retry': 'Remount Panel',

  // Platform Status Panel
  'platform.title': 'Platform Status (OP Only)',
  'platform.reloadWaiting': 'Recheck WAITING_DEP',
  'platform.protocol': 'Protocol',
  'platform.coreApi': 'Core API',
  'platform.activeSessions': 'Active Sessions',
  'platform.totalSubs': 'Total Subs',
  'platform.tickUsed': 'Tick Budget',
  'platform.discoveredExts': 'Discovered Extensions & Stability Monitor',
  'platform.col.ext': 'Extension',
  'platform.col.state': 'State',
  'platform.col.faultQuota': 'Faults / Quota',
  'platform.col.blocks': 'Reserved Blocks',
  'platform.col.actions': 'Actions',
  'platform.runtimeOverride': '[Runtime Override]',
  'platform.failures': 'Errors',
  'platform.retries': 'Retries',
  'platform.tasks': 'Tasks',
  'platform.watchdog': 'Watchdog',

  // Socket errors
  'socket.notConnected': 'WebSocket is not connected',
  'socket.disconnected': 'Connection closed',
  'socket.timeout': 'Request timed out',

  // Sidebar 20+ items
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

  // Sidebar sections
  'sec.overview': 'Overview & RTS',
  'sec.ae': 'AE2 & Logistics',
  'sec.gt': 'GregTech & Industry',
  'sec.addons': 'Mod Addons',
  'sec.collab': 'Collab & AI',
  'sec.system': 'System',

  // Admin Console tabs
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

  // Dashboard
  'dash.title': 'Base Operations Dashboard',
  'dash.subtitle': 'Unified live vitals, network health, AE storage, crafting queues, and 3D RTS/Vehicle fleet overview.',
  'dash.edit': 'Edit Layout',
  'dash.doneEdit': 'Done Editing',
  'dash.addWidget': 'Add Widget',
  'dash.reset': 'Reset Default',
  'dash.refresh': 'Refresh',

  // Settings
  'set.title': 'Settings & Personalization',
  'set.subtitle': 'Light/soft/industrial themes, custom colors, typography, font size, tier governor & JSON backup.',
  'set.passwordTitle': 'Password Management',
  'set.importInvalid': 'Import failed: invalid JSON format',
  'set.importSuccess': 'Preferences validated and imported',

  // Wave 3 shared panel strings
  'alerts.title': 'Alert History & Threshold Rules',
  'alerts.browserNotify': 'Browser Desktop Notifications',
  'alerts.ack': 'Acknowledge',
  'alerts.ackAll': 'Acknowledge All',
  'ai.title': 'AI Industrial Commander',
  'ai.ephemeralKeyHint': 'Personal API keys stay in ephemeral memory only — never written to localStorage — and are cleared on logout.',
  'ai.rememberSession': 'Remember in current tab session (cleared when tab closes)',
  'gt.machines.title': 'GT5U Machine Monitor',
  'gt.power.title': 'Power & Grid Telemetry',
  'ae.storage.title': 'AE2 Storage Terminal',
  'ae.cpus.title': 'AE2 Crafting CPU Analytics',
  'rts.title': '3D Base Command Sandbox',
  'recipe.title': 'NEI Recipe Explorer',
  'quest.title': 'BetterQuesting Questbook',
  'planner.title': 'Base Production Planner',
  'monitor.title': 'Telemetry Monitor Binding',
  'social.title': 'Bidirectional Chat & Screenshots',
  'vehicle.title': 'Vehicle & Drone Hangar',
  'wave.planned': 'Scheduled in Roadmap',
  'wave.openRts': 'Open 3D RTS Sandbox',
  'wave.openDash': 'Back to Dashboard'
};

export function t(lang: UiLang | undefined, key: string): string {
  const dict = lang === 'en' ? EN : ZH;
  return dict[key] || ZH[key] || key;
}

export function tr(lang: UiLang | undefined, zh: string, en: string): string {
  return lang === 'en' ? en : zh;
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
  TRIPPED: '异常熔断',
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
