import { PanelProps } from '../../core/panelRegistry';
import { t } from '../../core/i18n';
import { Icon } from '../../shell/icons';

interface PlannedMeta {
  navId: string;
  icon: string;
  wave: string;
  summaryZh: string;
  summaryEn: string;
  verifiedApis: string[];
  linkToLive?: { navId: string; labelZh: string; labelEn: string };
}

const PLANNED_INFO: Record<string, PlannedMeta> = {
  power: {
    navId: 'power',
    icon: 'power',
    wave: 'Wave 2',
    summaryZh: '将接入 GT5U 无线电网、兰波顿超级电容（LSC）入/出速率与 AE2 电网，提供实时 EU/t 仪表盘与双序列趋势图。',
    summaryEn: 'GT5U Wireless EU Network, Lapotronic Supercapacitor (LSC) I/O telemetry, and AE2 power charts.',
    verifiedApis: [
      'gregtech.common.misc.WirelessNetworkManager.getUserEU(UUID)',
      'kekztech.common.tileentities.MTELapotronicSuperCapacitor',
      'appeng.api.networking.energy.IEnergyGrid'
    ]
  },
  topology: {
    navId: 'topology',
    icon: 'topology',
    wave: 'Wave 2',
    summaryZh: '提供频道预算逻辑图（32→4×8）、空间分区、P2P 频率配对表（CSV 导出）与世界地图 AE 透视层，并打通一键跳转 3D RTS 沙盘。',
    summaryEn: '4-view AE2 Topology: Channel Budget, Spatial Zones, P2P Frequency table (CSV), and Worldmap overlay with 3D RTS jump.',
    verifiedApis: [
      'appeng.me.GridNode.usedChannels()',
      'appeng.api.networking.pathing.IPathingGrid',
      'appeng.parts.p2p.PartP2PTunnel'
    ],
    linkToLive: { navId: 'rts', labelZh: '先在 3D RTS 沙盘查看实景基地', labelEn: 'Open 3D RTS Sandbox' }
  },
  gt: {
    navId: 'gt',
    icon: 'gt',
    wave: 'Wave 2',
    summaryZh: '独立全局 GT 单方块/多方块机器表（当前配方、输入输出仓、维护状态与筛选排序），并与 3D RTS 沙盘远程启停/维修联动。',
    summaryEn: 'Global GT5U machine monitor table with recipe, hatch contents, maintenance breakdown, and 3D RTS focus.',
    verifiedApis: [
      'gregtech.api.interfaces.tileentity.IGregTechTileEntity',
      'gregtech.api.interfaces.metatileentity.IMetaTileEntity'
    ],
    linkToLive: { navId: 'rts', labelZh: '当前可在 3D RTS 沙盘实时查看与控制 GT 机器', labelEn: 'Inspect GT Machines in 3D RTS Now' }
  },
  scanner: {
    navId: 'scanner',
    icon: 'scanner',
    wave: 'Wave 2',
    summaryZh: '配合游戏内轻量「网格链接扫描器」物品，在网页浏览/筛选所有已扫描收藏的机器、节点别名与坐标，并一键在 3D 沙盘聚焦。',
    summaryEn: 'Browse scanned GT machines, AE nodes, custom aliases, and jump directly to 3D RTS focus.',
    verifiedApis: ['ext.gt + ext.rts ContractBus', 'ItemLinkScanner (zero-crash lightweight item)'],
    linkToLive: { navId: 'rts', labelZh: '前往 3D RTS 沙盘管理战术标记', labelEn: 'Manage RTS Markers Now' }
  },
  recipes: {
    navId: 'recipes',
    icon: 'recipes',
    wave: 'Wave 3',
    summaryZh: '服务端采集 GT5U/BartWorks/TecTech/NEI 全量配方落盘，浏览器分块同步至 IndexedDB，支持毫秒级模糊搜索与一键导入样板编辑器。',
    summaryEn: 'Server/NEI recipe index synced in chunks to browser IndexedDB for instant fuzzy search & one-click pattern fill.',
    verifiedApis: ['gregtech.api.recipe.RecipeMaps', 'BartWorksRecipeMaps / TecTechRecipeMaps / GoodGeneratorRecipeMaps']
  },
  monitors: {
    navId: 'monitors',
    icon: 'monitors',
    wave: 'Wave 3',
    summaryZh: '网页遥测看板槽位绑定与只读图表预览（数值/进度/折线/柱状/饼图/表格，最多 240 点），稳定零客户端崩溃风险。',
    summaryEn: 'Telemetry monitor slot bindings with read-only numeric, progress, line, bar, pie, and table previews.',
    verifiedApis: ['ext.monitor Telemetry Slot Store + Dashboard Bridge']
  },
  planner: {
    navId: 'planner',
    icon: 'planner',
    wave: 'Wave 3',
    summaryZh: '基地生产计划与阶段待办清单，关联 AE 实时库存缺口、一键跳转下单并与 AI 助手同步。',
    summaryEn: 'Base production planner synced with AE stock shortfalls and AI assistant intents.',
    verifiedApis: ['ext.planner Store + ae.storage.query.v1']
  },
  quests: {
    navId: 'quests',
    icon: 'quests',
    wave: 'Wave 3',
    summaryZh: '完整 BetterQuesting 三栏路线图，支持网页端通过 AE 虚拟 Escrow 锁直接提交物品/流体任务、链式前置提交，以及奖励一键领取至 AE 网络。',
    summaryEn: 'BetterQuesting 3-pane roadmap with AE virtual-escrow task submission, chained prerequisites, and claim-to-AE rewards.',
    verifiedApis: [
      'betterquesting.questing.QuestDatabase.INSTANCE',
      'betterquesting.questing.QuestLineDatabase.INSTANCE',
      'betterquesting.questing.party.PartyManager.INSTANCE'
    ]
  },
  chat: {
    navId: 'chat',
    icon: 'chat',
    wave: 'Wave 4',
    summaryZh: '网页与游戏内实时双向聊天、在线玩家状态，以及游戏内截图鉴权上传与大图预览。',
    summaryEn: 'Real-time Web ↔ Minecraft chat bridge, online player roster, and authenticated in-game screenshot sharing.',
    verifiedApis: ['net.minecraftforge.event.ServerChatEvent', 'Authenticated screenshot store']
  },
  alerts: {
    navId: 'alerts',
    icon: 'alerts',
    wave: 'Wave 4',
    summaryZh: '自动化事件规则引擎（AE 满载/电力骤降/GT 故障/TPS 过低）与多通道推送（浏览器通知/游戏内 HUD/Webhook），全量历史审计可回溯。',
    summaryEn: 'Automated threshold rules with browser, in-game chat/HUD, and Webhook alerts plus persistent alert history.',
    verifiedApis: ['ContractBus Event Subscriptions', 'Core SecretVault (AES-256-GCM)']
  },
  ai: {
    navId: 'ai',
    icon: 'ai',
    wave: 'Wave 5',
    summaryZh: '支持 OpenAI-compatible / Gemini / Anthropic 双模式接入，自然语言查库存/配方/电力/故障简报，支持确认后发起 AE 下单与载具巡检。',
    summaryEn: 'Multi-provider AI Assistant (OpenAI / Gemini / Anthropic) with safe confirmation-gated ContractBus tools.',
    verifiedApis: ['Core SecretVault (AES-256-GCM)', 'ContractBus Unified Tool Flow']
  }
};

export function PlannedWavePanel({ navId, lang, onNavigate }: PanelProps & { navId: string }) {
  const isEn = lang === 'en';
  const info = PLANNED_INFO[navId] || {
    navId,
    icon: 'dashboard',
    wave: 'Upcoming',
    summaryZh: '该模块已纳入 GridDeck 2.0 扩展计划，敬请期待。',
    summaryEn: 'Scheduled in the GridDeck 2.0 extension roadmap.',
    verifiedApis: []
  };

  return (
    <div class="card" style="max-width:780px">
      <div class="row" style="justify-content:space-between;margin-bottom:10px">
        <div class="gd-page-title">
          <Icon name={info.icon} size={20} />
          <span>{t(lang, `nav.${navId}`)}</span>
        </div>
        <span class="badge b-info">{info.wave} · {t(lang, 'wave.planned')}</span>
      </div>
      <p style="line-height:1.65;color:var(--text)">{isEn ? info.summaryEn : info.summaryZh}</p>
      {info.verifiedApis.length > 0 && (
        <div style="margin-top:12px">
          <div class="muted" style="margin-bottom:6px">
            {isEn ? 'GTNH 2.9.0 Verified Implementation Targets:' : '已完成字节码实测的 GTNH 2.9.0 目标接口：'}
          </div>
          <div style="display:flex;flex-direction:column;gap:4px">
            {info.verifiedApis.map((api) => (
              <code key={api} style="font-size:0.88rem;color:var(--cyan)">• {api}</code>
            ))}
          </div>
        </div>
      )}
      <div class="row" style="margin-top:16px">
        {info.linkToLive && (
          <button class="btn primary" onClick={() => onNavigate && onNavigate(info.linkToLive!.navId)}>
            {isEn ? info.linkToLive.labelEn : info.linkToLive.labelZh}
          </button>
        )}
        <button class="btn" onClick={() => onNavigate && onNavigate('dashboard')}>
          {t(lang, 'wave.openDash')}
        </button>
      </div>
    </div>
  );
}
