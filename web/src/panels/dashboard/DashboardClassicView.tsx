import { ComponentChildren } from 'preact';
import { formatCompact, formatTime } from '../../core/format';
import { t, tr } from '../../core/i18n';
import { RouteHint, UiLang } from '../../core/panelRegistry';
import { HelloMessage } from '../../core/protocol';
import { Icon } from '../../shell/icons';
import {
  AeSummary,
  AlertsSummary,
  ComputedDashboardMetrics,
  GtSummary,
  onTileKeyDown,
  PlayersSummary,
  QuestSummary,
  QUICK_LAUNCH_TILES,
  RecipeSummary,
  segmentedBarStyle
} from './dashboardMetrics';

export interface DashboardClassicViewProps {
  hello: HelloMessage;
  lang?: UiLang;
  activeExtIds: Set<string>;
  vitalsLastOkAt: number;
  vitalsFailed: boolean;
  aeSummary: AeSummary;
  gtSummary: GtSummary;
  questSummary: QuestSummary;
  recipeSummary: RecipeSummary;
  alertsSummary: AlertsSummary;
  playersSummary: PlayersSummary;
  loading: boolean;
  lastUpdatedAt: number;
  degradedSources: string[];
  metrics: ComputedDashboardMetrics;
  onManualRefresh: () => void;
  onNavigate?: (navId: string, hint?: RouteHint) => void;
  tile1Click: () => void;
  tile2Click: () => void;
  tile3Click: () => void;
  tile4Click: () => void;
  tile5Click: () => void;
  tile6Click: () => void;
  viewSwitcher: ComponentChildren;
  editControls: ComponentChildren;
  addWidgetCard: ComponentChildren;
  modularWidgetGrid: ComponentChildren;
}

export function DashboardClassicView({
  hello,
  lang,
  activeExtIds,
  vitalsLastOkAt,
  vitalsFailed,
  aeSummary,
  gtSummary,
  questSummary,
  recipeSummary,
  alertsSummary,
  playersSummary,
  loading,
  lastUpdatedAt,
  degradedSources,
  metrics,
  onManualRefresh,
  onNavigate,
  tile1Click,
  tile2Click,
  tile3Click,
  tile4Click,
  tile5Click,
  tile6Click,
  viewSwitcher,
  editControls,
  addWidgetCard,
  modularWidgetGrid
}: DashboardClassicViewProps) {
  const isEn = lang === 'en';
  const {
    hasVitals,
    vitalsStale,
    tpsVal,
    msptVal,
    heapPct,
    tpsTier,
    tpsColorCls,
    heapBarColor,
    gtHasWireless,
    gtMainText,
    questPct,
    aeOnlineNets
  } = metrics;

  return (
    <div style="min-width:0;max-width:100%">
      {/* Industrial Page Banner */}
      <div class="gd-page-banner">
        <div style="min-width:0">
          <div class="gd-page-title">
            <Icon name="dashboard" size={18} />
            <span>{t(lang, 'dash.title')}</span>
            <span class="gd-live-dot" title={isEn ? 'Live 6s Telemetry' : '6 秒实时遥测'} />
            {lastUpdatedAt > 0 && (
              <span class="badge" style="font-size:0.85rem">
                {formatTime(lastUpdatedAt)}
              </span>
            )}
            {degradedSources.length > 0 && (
              <span
                class="badge b-warn"
                style="font-size:0.85rem"
                title={tr(
                  lang,
                  `部分数据源读取异常：${degradedSources.join(', ')}`,
                  `Partial telemetry degraded: ${degradedSources.join(', ')}`
                )}
              >
                {tr(lang, `降级 ${degradedSources.length}`, `Degraded ${degradedSources.length}`)}
              </span>
            )}
          </div>
          <div class="muted">{t(lang, 'dash.subtitle')}</div>
        </div>
        <div class="row">
          {viewSwitcher}
          {editControls}
          <button type="button" class="btn" disabled={loading} onClick={onManualRefresh}>
            <Icon name="refresh" size={13} />
            <span>{t(lang, 'dash.refresh')}</span>
          </button>
        </div>
      </div>

      {/* Add Widget Selector Card */}
      {addWidgetCard}

      {/* 1. Top GTNH Base Status Ribbon (6 Clickable Industrial Gauges) */}
      <div class="gd-status-ribbon">
        {/* Tile 1: TPS & MSPT */}
        <div
          role="button"
          tabIndex={0}
          class={`gd-gauge-tile ${tpsTier}`}
          title={hello.user.op ? (isEn ? 'Open Diagnostics' : '点击进入性能诊断') : isEn ? 'Refresh Vitals' : '点击刷新服务器体征'}
          onClick={tile1Click}
          onKeyDown={(e) => onTileKeyDown(e, tile1Click)}
        >
          <div class="gd-gauge-hdr">
            <span>TPS & MSPT</span>
            <span class={tpsColorCls} style="display:inline-flex">
              <Icon name="activity" size={14} />
            </span>
          </div>
          <div class={`gd-gauge-main ${tpsColorCls}`}>
            {tpsVal !== null ? (
              <>
                {tpsVal.toFixed(1)}
                <span class="gd-kpi-unit">TPS</span>
              </>
            ) : (
              tr(lang, '暂无数据', 'No Data')
            )}
          </div>
          <div class="gd-gauge-sub">
            {hasVitals && msptVal !== null && heapPct !== null
              ? `${msptVal.toFixed(1)} MSPT · ${isEn ? 'Heap' : '堆内存'} ${heapPct}%${
                  vitalsStale && vitalsLastOkAt > 0
                    ? tr(lang, ` · 已过期 ${formatTime(vitalsLastOkAt)}`, ` · Stale ${formatTime(vitalsLastOkAt)}`)
                    : ''
                }`
              : vitalsFailed
                ? tr(lang, '遥测读取失败', 'Telemetry failed')
                : tr(lang, '等待采样…', 'Loading…')}
          </div>
          <div class="ae-progress-track" style="height:4px;margin-top:5px">
            <div class="ae-progress-fill" style={segmentedBarStyle(heapPct ?? 0, heapBarColor)} />
          </div>
        </div>

        {/* Tile 2: AE2 Storage & Crafting */}
        <div
          role="button"
          tabIndex={0}
          class="gd-gauge-tile tier-ev"
          title={isEn ? 'Open AE Storage Terminal' : '点击前往 AE 存储终端'}
          onClick={tile2Click}
          onKeyDown={(e) => onTileKeyDown(e, tile2Click)}
        >
          <div class="gd-gauge-hdr">
            <span>{isEn ? 'AE2 Storage & Craft' : 'AE2 存储与合成'}</span>
            {activeExtIds.has('ae') ? (
              <span class="badge b-info" style="font-size:0.85rem;padding:1px 5px">
                {aeSummary.busyCpus}/{aeSummary.totalCpus} CPU
              </span>
            ) : (
              <span style="color:var(--gt-ev);display:inline-flex">
                <Icon name="storage" size={14} />
              </span>
            )}
          </div>
          <div class="gd-gauge-main">
            {activeExtIds.has('ae') ? (
              <>
                {formatCompact(aeSummary.entries)}
                <span class="gd-kpi-unit">{isEn ? 'items/fluids' : '物品/流体'}</span>
              </>
            ) : (
              <span class="muted" style="font-size:1.07rem">
                {isEn ? 'Disabled' : '未启用'}
              </span>
            )}
          </div>
          <div class="gd-gauge-sub">
            {activeExtIds.has('ae')
              ? isEn
                ? `${aeSummary.busyCpus}/${aeSummary.totalCpus} CPU · ${aeOnlineNets} online net`
                : `${aeSummary.busyCpus}/${aeSummary.totalCpus} CPU · ${aeOnlineNets} 个在线网络`
              : isEn
                ? 'AE2 extension offline'
                : 'AE2 扩展未启用'}
          </div>
        </div>

        {/* Tile 3: GT5U Power & Machines */}
        <div
          role="button"
          tabIndex={0}
          class="gd-gauge-tile tier-warn"
          title={isEn ? 'Open GT5U Power Monitor' : '点击前往 GT5U 电力监控'}
          onClick={tile3Click}
          onKeyDown={(e) => onTileKeyDown(e, tile3Click)}
        >
          <div class="gd-gauge-hdr">
            <span>{isEn ? 'GT5U Power & Units' : 'GT5U 电力与机器'}</span>
            {activeExtIds.has('gt') && gtSummary.machinesIssue > 0 ? (
              <span
                class="badge b-err"
                style="font-size:0.85rem;padding:1px 5px;cursor:pointer"
                title={isEn ? 'Inspect problem machines' : '查看异常机器'}
                onClick={(e) => {
                  e.stopPropagation();
                  onNavigate?.('gt');
                }}
              >
                {isEn ? `Issue ${gtSummary.machinesIssue}` : `异常 ${gtSummary.machinesIssue}`}
              </span>
            ) : (
              <span style="color:var(--gt-mv);display:inline-flex">
                <Icon name="power" size={14} />
              </span>
            )}
          </div>
          <div class="gd-gauge-main" style={gtHasWireless ? 'color:var(--gt-hv)' : ''}>
            {gtMainText}
          </div>
          <div class="gd-gauge-sub">
            {activeExtIds.has('gt')
              ? !gtSummary.loaded && (gtSummary.powerFailed || gtSummary.machinesFailed)
                ? tr(lang, 'GT 遥测读取失败', 'GT telemetry failed')
                : !gtSummary.loaded
                  ? tr(lang, '正在读取 GT 遥测…', 'Loading GT telemetry…')
                  : `${
                      gtSummary.machinesLoaded
                        ? isEn
                          ? `Run ${gtSummary.machinesRunning} · Issue ${gtSummary.machinesIssue}`
                          : `运行 ${gtSummary.machinesRunning} · 异常 ${gtSummary.machinesIssue}`
                        : tr(lang, '机器状态暂不可用', 'Machines unavailable')
                    }${gtHasWireless && gtSummary.lscCount > 0 ? ` · LSC ${gtSummary.lscFillPct.toFixed(0)}%` : ''}${
                      gtSummary.powerFailed || gtSummary.machinesFailed
                        ? tr(lang, ' · 已降级', ' · Degraded')
                        : ''
                    }`
              : isEn
                ? 'GT5U extension offline'
                : 'GT5U 扩展未启用'}
          </div>
        </div>

        {/* Tile 4: BetterQuesting Quest Progress */}
        <div
          role="button"
          tabIndex={0}
          class="gd-gauge-tile tier-zpm"
          title={isEn ? 'Open BetterQuesting Questbook' : '点击打开 BetterQuesting 任务书'}
          onClick={tile4Click}
          onKeyDown={(e) => onTileKeyDown(e, tile4Click)}
        >
          <div class="gd-gauge-hdr">
            <span>{isEn ? 'BetterQuesting' : 'BetterQuesting 任务'}</span>
            {questSummary.unclaimed > 0 ? (
              <span class="badge b-warn" style="font-size:0.85rem;padding:1px 5px">
                {isEn ? `Claim ${questSummary.unclaimed}` : `待领奖 ${questSummary.unclaimed}`}
              </span>
            ) : (
              <span style="color:var(--gt-zpm);display:inline-flex">
                <Icon name="quests" size={14} />
              </span>
            )}
          </div>
          <div class="gd-gauge-main">
            {!activeExtIds.has('quest') ? (
              <span class="muted" style="font-size:1.07rem">
                {isEn ? 'Disabled' : '未启用'}
              </span>
            ) : questSummary.loaded ? (
              <>
                {questSummary.completed}
                <span class="gd-kpi-unit">/ {questSummary.total}</span>
              </>
            ) : (
              '—'
            )}
          </div>
          <div class="gd-gauge-sub">
            {!activeExtIds.has('quest')
              ? isEn
                ? 'Quest extension offline'
                : '任务书扩展未启用'
              : questSummary.loaded
                ? isEn
                  ? `${questPct}% done · ${questSummary.chapters} chapters${questSummary.unclaimed > 0 ? ` · ${questSummary.unclaimed} unclaimed` : ''}`
                  : `完成 ${questPct}% · ${questSummary.chapters} 章节${questSummary.unclaimed > 0 ? ` · 待领奖 ${questSummary.unclaimed}` : ''}`
                : isEn
                  ? 'Loading questbook…'
                  : '正在同步任务进度…'}
          </div>
        </div>

        {/* Tile 5: NEI Recipe Index */}
        <div
          role="button"
          tabIndex={0}
          class="gd-gauge-tile tier-uv"
          title={isEn ? 'Open NEI Recipe Browser' : '点击打开 NEI 配方索引库'}
          onClick={tile5Click}
          onKeyDown={(e) => onTileKeyDown(e, tile5Click)}
        >
          <div class="gd-gauge-hdr">
            <span>{isEn ? 'NEI Recipe Index' : 'NEI 配方索引库'}</span>
            {recipeSummary.building ? (
              <span class="badge b-warn" style="font-size:0.85rem;padding:1px 5px">
                {isEn ? 'Indexing' : '构建中'}
              </span>
            ) : (
              <span style="color:var(--gt-uv);display:inline-flex">
                <Icon name="recipes" size={14} />
              </span>
            )}
          </div>
          <div class="gd-gauge-main">
            {!activeExtIds.has('recipe') ? (
              <span class="muted" style="font-size:1.07rem">
                {isEn ? 'Disabled' : '未启用'}
              </span>
            ) : recipeSummary.loaded ? (
              <>
                {formatCompact(recipeSummary.totalRecipes)}
                <span class="gd-kpi-unit">{isEn ? 'recipes' : '配方'}</span>
              </>
            ) : (
              '—'
            )}
          </div>
          <div class="gd-gauge-sub">
            {!activeExtIds.has('recipe')
              ? isEn
                ? 'Recipe extension offline'
                : '配方扩展未启用'
              : recipeSummary.loaded
                ? isEn
                  ? `${recipeSummary.catCount} machines · ${recipeSummary.building ? 'building…' : recipeSummary.totalRecipes > 0 ? 'ready' : 'empty'}`
                  : `${recipeSummary.catCount} 种机器 · ${recipeSummary.building ? '索引构建中…' : recipeSummary.totalRecipes > 0 ? '索引就绪' : '待构建'}`
                : isEn
                  ? 'Loading index meta…'
                  : '正在读取配方索引…'}
          </div>
        </div>

        {/* Tile 6: Alerts & Online Players */}
        <div
          role="button"
          tabIndex={0}
          class={`gd-gauge-tile ${
            alertsSummary.unackedCount > 0
              ? 'tier-err'
              : activeExtIds.has('alerts') && alertsSummary.failed
                ? 'tier-warn'
                : 'tier-ok'
          }`}
          title={
            alertsSummary.unackedCount > 0
              ? isEn
                ? 'Open Alert History'
                : '点击处理未确认告警'
              : isEn
                ? 'Open Chat & Online Players'
                : '点击查看聊天与在线玩家'
          }
          onClick={tile6Click}
          onKeyDown={(e) => onTileKeyDown(e, tile6Click)}
        >
          <div class="gd-gauge-hdr">
            <span>{isEn ? 'Alerts & Players' : '告警 & 在线玩家'}</span>
            {alertsSummary.unackedCount > 0 ? (
              <span class="badge b-err" style="font-size:0.85rem;padding:1px 5px">
                {alertsSummary.unackedCount} {isEn ? 'Alert' : '未确认'}
              </span>
            ) : (
              <span style="color:var(--gt-iv);display:inline-flex">
                <Icon name="users" size={14} />
              </span>
            )}
          </div>
          <div class="gd-gauge-main">
            {alertsSummary.unackedCount > 0 ? (
              <>
                <span class="c-err">{alertsSummary.unackedCount}</span>
                <span class="gd-kpi-unit">{isEn ? 'unacked' : '条告警'}</span>
              </>
            ) : (
              <>
                <span class="c-ok">{playersSummary.onlineCount}</span>
                <span class="gd-kpi-unit">
                  {playersSummary.maxPlayers > 0
                    ? `/ ${playersSummary.maxPlayers}`
                    : isEn
                      ? 'online'
                      : '人在线'}
                </span>
              </>
            )}
          </div>
          <div class="gd-gauge-sub">
            {activeExtIds.has('alerts') && !alertsSummary.loaded && alertsSummary.failed
              ? tr(
                  lang,
                  `告警遥测暂不可用 · 在线玩家 ${playersSummary.onlineCount}${playersSummary.maxPlayers > 0 ? `/${playersSummary.maxPlayers}` : ''}`,
                  `Alerts unavailable · Online ${playersSummary.onlineCount}${playersSummary.maxPlayers > 0 ? `/${playersSummary.maxPlayers}` : ''}`
                )
              : isEn
                ? `Alerts ${alertsSummary.unackedCount}${alertsSummary.failed ? ' (stale)' : ''} · Online ${playersSummary.onlineCount}${playersSummary.maxPlayers > 0 ? `/${playersSummary.maxPlayers}` : ''}`
                : `活跃告警 ${alertsSummary.unackedCount}${alertsSummary.failed ? ' (已过期)' : ''} · 在线玩家 ${playersSummary.onlineCount}${playersSummary.maxPlayers > 0 ? `/${playersSummary.maxPlayers}` : ''}`}
          </div>
        </div>
      </div>

      {/* 2. Quick Launch Industrial Command Deck */}
      <div class="gd-launch-grid">
        {QUICK_LAUNCH_TILES.map((item) => {
          const enabled = activeExtIds.has(item.extId);
          return (
            <button
              key={item.navId}
              type="button"
              class="gd-launch-tile"
              style={enabled ? '' : 'opacity:0.55'}
              title={
                enabled
                  ? isEn
                    ? `Open ${item.labelEn}`
                    : `前往 ${item.labelZh}`
                  : isEn
                    ? `${item.labelEn} (extension disabled)`
                    : `${item.labelZh}（扩展未启用）`
              }
              onClick={() => onNavigate?.(item.navId)}
            >
              <div class="gd-launch-icon" style={`color:var(${item.colorVar})`}>
                <Icon name={item.icon} size={16} />
              </div>
              <div style="min-width:0;overflow:hidden;flex:1">
                <div style="font-size:0.92rem;font-weight:700;white-space:nowrap;overflow:hidden;text-overflow:ellipsis">
                  {isEn ? item.labelEn : item.labelZh}
                </div>
                <div class={isEn ? 'mono-sm' : ''} style="font-size:0.85rem;color:var(--muted);white-space:nowrap;overflow:hidden;text-overflow:ellipsis">
                  {enabled ? (isEn ? item.subEn : item.subZh) : isEn ? 'Offline' : '未启用'}
                </div>
              </div>
            </button>
          );
        })}
      </div>

      {/* 3. Customizable Modular Widget Grid */}
      {modularWidgetGrid}
    </div>
  );
}
