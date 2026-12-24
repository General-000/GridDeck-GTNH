import { ComponentChildren } from 'preact';
import {
  AreaSparkline,
  CapsuleBarChart,
  CapsuleBarItem,
  IsometricFactoryHero,
  MilestoneStage,
  MilestoneTrack,
  RingDonut,
  RingDonutSegment,
  SemiGauge
} from '../../components/BentoCharts';
import { formatCompact, formatTime } from '../../core/format';
import { t, tr } from '../../core/i18n';
import { RouteHint, UiLang } from '../../core/panelRegistry';
import { HelloMessage } from '../../core/protocol';
import { UiPrefs } from '../../core/uiPrefs';
import { Icon } from '../../shell/icons';
import {
  AeSummary,
  AlertsSummary,
  BENTO_QUICK_PILLS,
  ComputedDashboardMetrics,
  FleetSummary,
  fmtUptime,
  formatNumRate,
  GtSummary,
  HISTORY_LIMIT,
  onTileKeyDown,
  PlayersSummary,
  QuestSummary,
  RecipeSummary,
  TelemetryHistory,
  TrendMetricKey,
  VitalsPayload
} from './dashboardMetrics';

export interface DashboardBentoViewProps {
  hello: HelloMessage;
  lang?: UiLang;
  prefs?: UiPrefs;
  isLightTheme: boolean;
  activeExtIds: Set<string>;
  vitals: VitalsPayload | null;
  vitalsLastOkAt: number;
  vitalsFailed: boolean;
  aeSummary: AeSummary;
  gtSummary: GtSummary;
  questSummary: QuestSummary;
  recipeSummary: RecipeSummary;
  alertsSummary: AlertsSummary;
  playersSummary: PlayersSummary;
  fleetSummary: FleetSummary;
  history: TelemetryHistory;
  trendMetric: TrendMetricKey;
  onChangeTrendMetric: (next: TrendMetricKey) => void;
  loading: boolean;
  lastUpdatedAt: number;
  degradedSources: string[];
  metrics: ComputedDashboardMetrics;
  effectiveEdit: boolean;
  showWidgetsInBento: boolean;
  widgetsCount: number;
  onToggleShowWidgets: () => void;
  onManualRefresh: () => void;
  onToggleCopilot: () => void;
  onNavigate?: (navId: string, hint?: RouteHint) => void;
  tile1Click: () => void;
  tile2Click: () => void;
  tile3Click: () => void;
  tile4Click: () => void;
  tile5Click: () => void;
  viewSwitcher: ComponentChildren;
  editControls: ComponentChildren;
  addWidgetCard: ComponentChildren;
  modularWidgetGrid: ComponentChildren;
}

export function DashboardBentoView({
  hello,
  lang,
  prefs,
  isLightTheme,
  activeExtIds,
  vitals,
  vitalsLastOkAt,
  vitalsFailed,
  aeSummary,
  gtSummary,
  questSummary,
  recipeSummary,
  alertsSummary,
  playersSummary,
  fleetSummary,
  history,
  trendMetric,
  onChangeTrendMetric,
  loading,
  lastUpdatedAt,
  degradedSources,
  metrics,
  effectiveEdit,
  showWidgetsInBento,
  widgetsCount,
  onToggleShowWidgets,
  onManualRefresh,
  onToggleCopilot,
  onNavigate,
  tile1Click,
  tile2Click,
  tile3Click,
  tile4Click,
  tile5Click,
  viewSwitcher,
  editControls,
  addWidgetCard,
  modularWidgetGrid
}: DashboardBentoViewProps) {
  const isEn = lang === 'en';
  const {
    hasVitals,
    vitalsStale,
    tpsVal,
    msptVal,
    heapPct,
    tpsColorCls,
    heapBarColor,
    vitalsHealthPct,
    vitalsHealthColor,
    gtHasWireless,
    gtNetEut,
    gtMainText,
    questPct,
    enabledExtsCount,
    faultedExtsCount,
    totalExtsCount,
    extHealthPct,
    aeOnlineNets,
    aeOfflineNets,
    aeStaleNets,
    aeIdleCpus,
    selectedNetMeta
  } = metrics;

  const msptSeries = history.msptHistory;
  const tpsSeries = history.tpsHistory;
  const heapSeries = history.heapHistory;
  const powerSeries = history.powerNetHistory.length > 0 ? history.powerNetHistory : gtSummary.loaded ? [gtNetEut] : [];
  const seriesLabels =
    history.labels.length > 0 ? history.labels : [lastUpdatedAt > 0 ? formatTime(lastUpdatedAt) : '--:--'];

  const msptColor =
    msptVal === null ? 'var(--muted)' : msptVal < 35 ? 'var(--green)' : msptVal < 48 ? 'var(--amber)' : 'var(--red)';

  // AE2 Donut segments: Online / Offline / Stale networks + Busy / Idle CPUs (D3: each network counted once)
  const aeDonutSegments: RingDonutSegment[] = [
    { label: tr(lang, '在线网络', 'Online Nets'), value: aeOnlineNets, color: 'var(--cyan)' },
    { label: tr(lang, '离线网络', 'Offline Nets'), value: aeOfflineNets, color: 'var(--red)' },
    ...(aeStaleNets > 0
      ? [{ label: tr(lang, '过期网络', 'Stale Nets'), value: aeStaleNets, color: 'var(--amber)' }]
      : []),
    { label: tr(lang, '繁忙 CPU', 'Busy CPUs'), value: aeSummary.busyCpus, color: 'var(--accent)' },
    { label: tr(lang, '空闲 CPU', 'Idle CPUs'), value: aeIdleCpus, color: 'var(--green)' }
  ];

  // GT5U Machine capsule bars
  const gtMachineBars: CapsuleBarItem[] = [
    {
      label: tr(lang, '运行', 'Run'),
      value: gtSummary.machinesRunning,
      active: gtSummary.machinesRunning > 0 && gtSummary.machinesIssue === 0,
      color: 'var(--green)',
      tooltip: `${tr(lang, '运行中机器', 'Running')}: ${gtSummary.machinesRunning}`
    },
    {
      label: tr(lang, '待机', 'Idle'),
      value: gtSummary.machinesIdle,
      color: 'var(--cyan)',
      tooltip: `${tr(lang, '待机机器', 'Idle')}: ${gtSummary.machinesIdle}`
    },
    {
      label: tr(lang, '异常', 'Issue'),
      value: gtSummary.machinesIssue,
      active: gtSummary.machinesIssue > 0,
      color: 'var(--red)',
      tooltip: `${tr(lang, '异常/待维护', 'Issue')}: ${gtSummary.machinesIssue}`
    },
    {
      label: tr(lang, '停机', 'Off'),
      value: gtSummary.machinesDisabled,
      color: 'var(--amber)',
      tooltip: `${tr(lang, '停机/关闭', 'Stopped')}: ${gtSummary.machinesDisabled}`
    }
  ];

  // Base Milestones stages
  const recipeReadyPct = !activeExtIds.has('recipe')
    ? 0
    : recipeSummary.building
      ? 55
      : recipeSummary.totalRecipes > 0
        ? 100
        : recipeSummary.loaded
          ? 15
          : 0;
  const fleetCount = fleetSummary.rtsAnchors + fleetSummary.vehiclesTotal;
  const fleetPct =
    !activeExtIds.has('rts') && !activeExtIds.has('vehicle')
      ? 0
      : fleetCount > 0
        ? Math.min(100, 35 + fleetCount * 15)
        : 20;

  const milestoneStages: MilestoneStage[] = [
    {
      id: 'quest',
      label: tr(lang, 'BetterQuesting 主线进度', 'BetterQuesting Progress'),
      percent: activeExtIds.has('quest') ? questPct : 0,
      status: !activeExtIds.has('quest')
        ? 'pending'
        : questSummary.unclaimed > 0
          ? 'warn'
          : questPct >= 100
            ? 'done'
            : 'active',
      meta: !activeExtIds.has('quest')
        ? tr(lang, '未启用', 'Off')
        : questSummary.loaded
          ? `${questSummary.completed}/${questSummary.total}`
          : '…'
    },
    {
      id: 'recipe',
      label: tr(lang, 'NEI 配方索引库', 'NEI Recipe Index'),
      percent: recipeReadyPct,
      status: !activeExtIds.has('recipe')
        ? 'pending'
        : recipeSummary.building
          ? 'warn'
          : recipeSummary.totalRecipes > 0
            ? 'done'
            : 'pending',
      meta: !activeExtIds.has('recipe')
        ? tr(lang, '未启用', 'Off')
        : recipeSummary.loaded
          ? `${formatCompact(recipeSummary.totalRecipes)}`
          : '…'
    },
    {
      id: 'ext',
      label: tr(lang, '扩展生态健康度', 'Active Extensions'),
      percent: extHealthPct,
      status: faultedExtsCount > 0 ? 'warn' : enabledExtsCount > 0 ? 'done' : 'pending',
      meta: `${enabledExtsCount}/${totalExtsCount}`
    },
    {
      id: 'fleet',
      label: tr(lang, 'RTS 视野与载具编队', 'RTS & Vehicle Fleet'),
      percent: fleetPct,
      status: fleetCount > 0 ? 'active' : 'pending',
      meta: `${fleetSummary.rtsAnchors} RTS · ${fleetSummary.vehiclesTotal} ${tr(lang, '载具', 'Units')}`
    }
  ];

  // Wide trend card metric configuration
  const activeTrend: {
    values: number[];
    color: string;
    unit: string;
    headline: string;
    sub: string;
  } =
    trendMetric === 'tps'
      ? {
          values: tpsSeries,
          color:
            tpsVal === null ? 'var(--muted)' : tpsVal >= 19 ? 'var(--green)' : tpsVal >= 15 ? 'var(--amber)' : 'var(--red)',
          unit: 'TPS',
          headline: tpsVal !== null ? `${tpsVal.toFixed(2)} TPS` : tr(lang, '暂无数据', 'No Data'),
          sub: tr(lang, '目标 20.0 TPS · 最近 16 次遥测采样', 'Target 20.0 TPS · Last 16 live samples')
        }
      : trendMetric === 'heap'
        ? {
            values: heapSeries,
            color: heapBarColor,
            unit: '%',
            headline:
              hasVitals && heapPct !== null
                ? `${vitals!.heapUsedMb} / ${vitals!.heapMaxMb} MB (${heapPct}%)`
                : tr(lang, '暂无数据', 'No Data'),
            sub: tr(lang, 'JVM 堆内存占用率实时轨迹', 'Live JVM heap occupancy trajectory')
          }
        : trendMetric === 'power'
          ? {
              values: powerSeries,
              color: gtSummary.loaded ? (gtNetEut >= 0 ? 'var(--green)' : 'var(--red)') : 'var(--muted)',
              unit: 'EU/t',
              headline: gtSummary.loaded ? formatNumRate(gtNetEut, 'EU/t', true) : tr(lang, '暂无数据', 'No Data'),
              sub: tr(lang, 'GT5U 无线电网 / LSC 净功率变化率', 'GT5U wireless / LSC net power delta')
            }
          : {
              values: msptSeries,
              color: msptColor,
              unit: 'ms',
              headline: msptVal !== null ? `${msptVal.toFixed(2)} ms` : tr(lang, '暂无数据', 'No Data'),
              sub: tr(lang, '50 ms 单 Tick 预算内越低越流畅', 'Lower is smoother within 50 ms tick budget')
            };

  // Stacked tick-budget & subsystem breakdown bars (all scaled 0..100%)
  const tickMs = hasVitals ? vitals!.lastTickUsedMs : 0;
  const msptNum = msptVal ?? 0;
  const heapNum = heapPct ?? 0;
  const worldTickPct = hasVitals ? Math.min(100, Math.round((Math.max(0, msptNum - tickMs) / 50) * 100)) : 0;
  const gdTickPct = hasVitals ? Math.min(100, Math.round((tickMs / 50) * 100)) : 0;
  const cpuUtilPct =
    aeSummary.totalCpus > 0 ? Math.min(100, Math.round((aeSummary.busyCpus / aeSummary.totalCpus) * 100)) : 0;
  const gtRunPct =
    gtSummary.machinesTotal > 0
      ? Math.min(100, Math.round((gtSummary.machinesRunning / gtSummary.machinesTotal) * 100))
      : 0;
  const gtIssuePct =
    gtSummary.machinesTotal > 0
      ? Math.min(100, Math.round((gtSummary.machinesIssue / gtSummary.machinesTotal) * 100))
      : 0;
  const tasksLoadPct = hasVitals ? Math.min(100, vitals!.tasksThisTick * 6) : 0;
  const queueBacklogPct = hasVitals ? Math.min(100, vitals!.queueDepth * 6) : 0;
  const extFaultPct = totalExtsCount > 0 ? Math.round((faultedExtsCount / totalExtsCount) * 100) : 0;

  const subsystemBars: CapsuleBarItem[] = [
    {
      label: 'Tick',
      value: worldTickPct,
      secondary: gdTickPct,
      active: hasVitals && worldTickPct + gdTickPct >= 75,
      color: msptColor,
      tooltip: hasVitals
        ? `World ${Math.max(0, msptNum - tickMs).toFixed(1)} ms + GridDeck ${tickMs.toFixed(2)} ms / 50 ms`
        : tr(lang, 'Tick 数据未知', 'Tick telemetry unavailable')
    },
    {
      label: 'Heap',
      value: heapNum,
      active: hasVitals && heapNum >= 80,
      color: heapBarColor,
      tooltip: hasVitals
        ? `${tr(lang, 'JVM 堆内存', 'JVM Heap')}: ${heapNum}%`
        : tr(lang, '堆内存数据未知', 'Heap telemetry unavailable')
    },
    {
      label: 'CPU',
      value: cpuUtilPct,
      color: 'var(--accent)',
      tooltip: `${tr(lang, 'AE 合成 CPU 占用', 'AE CPU Utilization')}: ${aeSummary.busyCpus}/${aeSummary.totalCpus} (${cpuUtilPct}%)`
    },
    {
      label: 'GT',
      value: gtRunPct,
      secondary: gtIssuePct,
      active: gtIssuePct > 0,
      color: 'var(--green)',
      tooltip: `${tr(lang, 'GT 运行/异常', 'GT Run/Issue')}: ${gtSummary.machinesRunning}/${gtSummary.machinesIssue} (${gtSummary.machinesTotal})`
    },
    {
      label: 'EXT',
      value: extHealthPct,
      secondary: extFaultPct,
      color: 'var(--cyan)',
      tooltip: `${tr(lang, '扩展启用/异常', 'EXT Enabled/Fault')}: ${enabledExtsCount}/${faultedExtsCount} (${totalExtsCount})`
    },
    {
      label: 'Queue',
      value: tasksLoadPct,
      secondary: queueBacklogPct,
      color: 'var(--indigo)',
      tooltip: `${tr(lang, '本 Tick 任务', 'Tick Tasks')}: ${vitals?.tasksThisTick ?? 0} + ${tr(lang, '排队', 'Queue')}: ${vitals?.queueDepth ?? 0}`
    }
  ];

  return (
    <div class="gd-bento-root" style="min-width:0;max-width:100%">
      {/* ---- Bento Hero Banner ---- */}
      <section class="gd-bento-hero">
        {isLightTheme && (
          <div class="gd-bento-hero-bg" aria-hidden="true">
            <IsometricFactoryHero isLight={true} />
          </div>
        )}

        <div class="gd-bento-hero-content">
          <div class="gd-page-title" style="margin-bottom:4px">
            <Icon name="dashboard" size={19} />
            <span>
              {isLightTheme
                ? tr(lang, '工业智能中枢 · 基地驾驶舱', 'Industrial Smart Hub · Cockpit')
                : tr(lang, '基地总览 · Bento 视觉驾驶舱', 'Base Command · Bento Cockpit')}
            </span>
            <span class="gd-live-dot" title={isEn ? 'Live 6s Telemetry' : '6 秒实时遥测'} />
            {lastUpdatedAt > 0 && (
              <span class="badge" style="font-size:0.8rem">
                {formatTime(lastUpdatedAt)}
              </span>
            )}
            {degradedSources.length > 0 && (
              <span
                class="badge b-warn"
                style="font-size:0.8rem"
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

          <div class="muted" style="margin-bottom:10px">
            {tr(
              lang,
              '实时汇聚 TPS/MSPT、AE2 物流与合成、GT5U 电力机器与主线里程碑，所有图表基于 6 秒增量遥测自动演化。',
              'Live telemetry across TPS/MSPT, AE2 storage & crafting, GT5U power & machines, and base milestones.'
            )}
          </div>

          <div class="gd-bento-pill-row">
            <button
              type="button"
              class="gd-bento-pill"
              style="cursor:pointer"
              onClick={() => onNavigate?.('topology')}
              title={tr(lang, '查看网络拓扑', 'Open Network Topology')}
            >
              <span style="color:var(--cyan);display:inline-flex">
                <Icon name="topology" size={12} />
              </span>
              <span>
                {selectedNetMeta
                  ? selectedNetMeta.name
                  : tr(lang, `全局网络 (${aeOnlineNets} 在线)`, `All Networks (${aeOnlineNets} online)`)}
              </span>
            </button>
            <span class="gd-bento-pill">
              <span style="color:var(--accent);display:inline-flex">
                <Icon name="activity" size={12} />
              </span>
              <span>
                {tr(lang, '运行', 'Up')} {fmtUptime(vitals?.uptimeSeconds ?? 0, isEn)}
              </span>
            </span>
            <span class="gd-bento-pill">
              <span style="color:var(--green);display:inline-flex">
                <Icon name="users" size={12} />
              </span>
              <span>
                {playersSummary.onlineCount}
                {playersSummary.maxPlayers > 0 ? `/${playersSummary.maxPlayers}` : ''} {tr(lang, '在线', 'Online')}
              </span>
            </span>
            {alertsSummary.unackedCount > 0 && (
              <button
                type="button"
                class="badge b-err"
                style="cursor:pointer"
                onClick={() => onNavigate?.('alerts')}
              >
                <Icon name="alerts" size={12} />
                <span>
                  {alertsSummary.unackedCount} {tr(lang, '条未确认告警', 'Unacked Alerts')}
                </span>
              </button>
            )}
          </div>
        </div>

        <div class="row" style="position:relative;z-index:1;gap:7px;align-items:center;flex-shrink:0">
          {viewSwitcher}
          {editControls}
          <button type="button" class="btn" disabled={loading} onClick={onManualRefresh}>
            <Icon name="refresh" size={13} />
            <span>{t(lang, 'dash.refresh')}</span>
          </button>
          <button
            type="button"
            class={`btn ${prefs?.aiCopilotOpen ? 'accent' : ''}`}
            onClick={onToggleCopilot}
            title={tr(lang, '展开或收起右侧 AI 副驾驶', 'Toggle right AI Copilot drawer')}
          >
            <Icon name="ai" size={13} />
            <span>{tr(lang, 'AI 副驾驶', 'AI Copilot')}</span>
          </button>
        </div>
      </section>

      {addWidgetCard}

      {/* ---- Row 1: 4 High-Impact Bento KPI & Visual Cards ---- */}
      <div class="gd-bento-grid">
        {/* Bento Card 1: TPS & MSPT Vitals */}
        <article class="gd-bento-card span-3">
          <div class="gd-bento-card-hdr">
            <div class="gd-bento-card-title">
              <span style={`color:${vitalsHealthColor};display:inline-flex`}>
                <Icon name="activity" size={15} />
              </span>
              <span style="white-space:nowrap;overflow:hidden;text-overflow:ellipsis">
                {tr(lang, 'TPS & MSPT 生命体征', 'TPS & MSPT Vitals')}
              </span>
            </div>
            <button
              type="button"
              class={`badge ${
                !hasVitals
                  ? vitalsFailed
                    ? 'b-warn'
                    : ''
                  : vitalsStale
                    ? 'b-warn'
                    : vitalsHealthPct! >= 85
                      ? 'b-ok'
                      : vitalsHealthPct! >= 60
                        ? 'b-warn'
                        : 'b-err'
              }`}
              style="cursor:pointer"
              onClick={tile1Click}
              title={
                vitalsStale && vitalsLastOkAt > 0
                  ? tr(
                      lang,
                      `最近刷新失败，显示上次成功采样 (${formatTime(vitalsLastOkAt)})`,
                      `Latest poll failed; showing last OK sample (${formatTime(vitalsLastOkAt)})`
                    )
                  : hello.user.op
                    ? tr(lang, '进入性能诊断', 'Open Diagnostics')
                    : tr(lang, '刷新遥测', 'Refresh Vitals')
              }
            >
              {!hasVitals
                ? vitalsFailed
                  ? tr(lang, '暂无数据', 'No Data')
                  : tr(lang, '采样中', 'Loading')
                : vitalsStale
                  ? tr(lang, `已过期 ${formatTime(vitalsLastOkAt)}`, `Stale ${formatTime(vitalsLastOkAt)}`)
                  : vitalsHealthPct! >= 85
                    ? tr(lang, '流畅', 'Healthy')
                    : vitalsHealthPct! >= 60
                      ? tr(lang, '波动', 'Fair')
                      : tr(lang, '过载', 'Heavy')}
            </button>
          </div>

          <div style="display:flex;align-items:center;justify-content:space-between;gap:8px">
            <div style="min-width:0">
              <div class={`gd-bento-kpi-xl ${tpsColorCls}`}>
                {tpsVal !== null ? (
                  <>
                    {tpsVal.toFixed(1)}
                    <span class="gd-kpi-unit" style="font-size:0.86rem">
                      TPS
                    </span>
                  </>
                ) : (
                  '—'
                )}
              </div>
              <div class="muted mono-sm" style="margin-top:4px;font-size:0.84rem">
                {hasVitals && msptVal !== null && heapPct !== null
                  ? `${msptVal.toFixed(1)} ms · ${tr(lang, '堆', 'Heap')} ${heapPct}%`
                  : vitalsFailed
                    ? tr(lang, '遥测暂无数据', 'Telemetry unavailable')
                    : tr(lang, '等待遥测采样…', 'Waiting for sample…')}
              </div>
              <div class="muted" style="font-size:0.8rem;margin-top:2px">
                {hasVitals ? `${vitals!.heapUsedMb} / ${vitals!.heapMaxMb} MB` : '—'}
              </div>
            </div>
            <SemiGauge
              percent={vitalsHealthPct ?? 0}
              valueText={vitalsHealthPct !== null ? `${vitalsHealthPct}%` : '—'}
              label={tr(lang, '健康度', 'Health')}
              color={vitalsHealthColor}
              size={112}
            />
          </div>

          <div style="margin-top:auto">
            <div class="row" style="justify-content:space-between;margin-bottom:2px">
              <span class="muted" style="font-size:0.78rem">
                {tr(lang, '近期 MSPT 脉搏', 'Recent MSPT Pulse')}
              </span>
              <span class="mono-sm" style="font-size:0.78rem;color:var(--muted)">
                {history.msptHistory.length}/{HISTORY_LIMIT}
              </span>
            </div>
            <AreaSparkline values={msptSeries} labels={seriesLabels} color={msptColor} height={64} unit="ms" />
          </div>
        </article>

        {/* Bento Card 2: AE2 Storage & Crafting Network */}
        <article
          class="gd-bento-card span-3"
          style="cursor:pointer"
          role="button"
          tabIndex={0}
          title={tr(lang, '点击前往 AE 存储终端', 'Click to open AE Storage Terminal')}
          onClick={tile2Click}
          onKeyDown={(e) => onTileKeyDown(e, tile2Click)}
        >
          <div class="gd-bento-card-hdr">
            <div class="gd-bento-card-title">
              <span style="color:var(--gt-ev);display:inline-flex">
                <Icon name="storage" size={15} />
              </span>
              <span style="white-space:nowrap;overflow:hidden;text-overflow:ellipsis">
                {tr(lang, 'AE2 存储与合成网络', 'AE2 Storage & Crafting')}
              </span>
            </div>
            <span class="badge b-info">
              {aeSummary.busyCpus}/{aeSummary.totalCpus} CPU
            </span>
          </div>

          <div style="display:flex;align-items:center;justify-content:space-between;gap:10px;flex:1">
            <RingDonut
              segments={activeExtIds.has('ae') ? aeDonutSegments : []}
              centerValue={activeExtIds.has('ae') ? formatCompact(aeSummary.entries) : '—'}
              centerLabel={tr(lang, '物品/流体', 'Items')}
              size={120}
              strokeWidth={13}
            />
            <div style="display:flex;flex-direction:column;gap:5px;flex:1;min-width:0">
              <div class="row" style="justify-content:space-between;font-size:0.84rem">
                <span class="row" style="gap:5px">
                  <span style="width:8px;height:8px;border-radius:99px;background:var(--cyan);display:inline-block" />
                  <span class="muted">{tr(lang, '在线网络', 'Online Net')}</span>
                </span>
                <strong class="mono-sm">{aeOnlineNets}</strong>
              </div>
              <div class="row" style="justify-content:space-between;font-size:0.84rem">
                <span class="row" style="gap:5px">
                  <span style="width:8px;height:8px;border-radius:99px;background:var(--red);display:inline-block" />
                  <span class="muted">{tr(lang, '离线网络', 'Offline')}</span>
                </span>
                <strong class="mono-sm">{aeOfflineNets}</strong>
              </div>
              {aeStaleNets > 0 && (
                <div class="row" style="justify-content:space-between;font-size:0.84rem">
                  <span class="row" style="gap:5px">
                    <span style="width:8px;height:8px;border-radius:99px;background:var(--amber);display:inline-block" />
                    <span class="muted">{tr(lang, '过期网络', 'Stale')}</span>
                  </span>
                  <strong class="mono-sm">{aeStaleNets}</strong>
                </div>
              )}
              <div class="row" style="justify-content:space-between;font-size:0.84rem">
                <span class="row" style="gap:5px">
                  <span style="width:8px;height:8px;border-radius:99px;background:var(--accent);display:inline-block" />
                  <span class="muted">{tr(lang, '繁忙 CPU', 'Busy CPU')}</span>
                </span>
                <strong class="mono-sm">{aeSummary.busyCpus}</strong>
              </div>
              <div class="row" style="justify-content:space-between;font-size:0.84rem">
                <span class="row" style="gap:5px">
                  <span style="width:8px;height:8px;border-radius:99px;background:var(--green);display:inline-block" />
                  <span class="muted">{tr(lang, '空闲 CPU', 'Idle CPU')}</span>
                </span>
                <strong class="mono-sm">{aeIdleCpus}</strong>
              </div>
              {gtSummary.aeAvailable && gtSummary.aeAvgPowerUsage > 0 && (
                <div class="muted mono-sm" style="font-size:0.78rem;padding-top:2px;border-top:1px dashed var(--border)">
                  {formatNumRate(gtSummary.aeAvgPowerUsage, 'AE/t')}
                </div>
              )}
            </div>
          </div>

          <div class="row" style="gap:5px;margin-top:auto" onClick={(e) => e.stopPropagation()}>
            <button type="button" class="btn btn-xs" onClick={() => onNavigate?.('storage')}>
              {tr(lang, '存储终端', 'Storage')}
            </button>
            <button type="button" class="btn btn-xs" onClick={() => onNavigate?.('cpus')}>
              {tr(lang, '合成 CPU', 'CPUs')}
            </button>
            <button type="button" class="btn btn-xs" onClick={() => onNavigate?.('ordering')}>
              {tr(lang, '下单', 'Order')}
            </button>
          </div>
        </article>

        {/* Bento Card 3: GT5U Power & Machines */}
        <article class="gd-bento-card span-3">
          <div class="gd-bento-card-hdr">
            <div class="gd-bento-card-title">
              <span style="color:var(--gt-mv);display:inline-flex">
                <Icon name="power" size={15} />
              </span>
              <span style="white-space:nowrap;overflow:hidden;text-overflow:ellipsis">
                {tr(lang, 'GT5U 电力与机器状态', 'GT5U Power & Machines')}
              </span>
            </div>
            {gtSummary.machinesIssue > 0 ? (
              <button
                type="button"
                class="badge b-err"
                style="cursor:pointer"
                onClick={() => onNavigate?.('gt')}
              >
                {tr(lang, `异常 ${gtSummary.machinesIssue}`, `Issue ${gtSummary.machinesIssue}`)}
              </button>
            ) : !gtSummary.loaded && (gtSummary.powerFailed || gtSummary.machinesFailed) ? (
              <span class="badge b-warn">{tr(lang, '暂无数据', 'No Data')}</span>
            ) : gtSummary.powerFailed || gtSummary.machinesFailed ? (
              <span class="badge b-warn">{tr(lang, '已降级', 'Degraded')}</span>
            ) : !gtSummary.loaded ? (
              <span class="badge">{tr(lang, '加载中', 'Loading')}</span>
            ) : (
              <span class="badge b-ok">
                {gtSummary.lscCount > 0
                  ? `LSC ${gtSummary.lscFillPct.toFixed(0)}%`
                  : `${gtSummary.machinesRunning}/${gtSummary.machinesTotal}`}
              </span>
            )}
          </div>

          <div style="display:flex;align-items:baseline;justify-content:space-between;gap:8px;flex-wrap:wrap">
            <div
              class="gd-bento-kpi-xl"
              style={`font-size:1.58rem;cursor:pointer;${gtHasWireless ? 'color:var(--gt-hv)' : ''}`}
              onClick={tile3Click}
            >
              {gtMainText}
            </div>
            {activeExtIds.has('gt') && gtSummary.loaded && (
              <span
                class="mono-sm"
                style={`font-size:0.84rem;font-weight:700;color:${gtNetEut >= 0 ? 'var(--green)' : 'var(--red)'}`}
              >
                {formatNumRate(gtNetEut, 'EU/t', true)}
              </span>
            )}
          </div>

          <div style="flex:1;display:flex;align-items:center">
            <CapsuleBarChart items={gtMachineBars} height={102} highlightColor="var(--accent)" />
          </div>

          <div class="row" style="gap:5px;margin-top:auto">
            <button type="button" class="btn btn-xs" onClick={() => onNavigate?.('power')}>
              {t(lang, 'nav.power')}
            </button>
            <button type="button" class="btn btn-xs" onClick={() => onNavigate?.('gt')}>
              {t(lang, 'nav.gt')}
            </button>
            <span class="muted mono-sm" style="margin-left:auto;font-size:0.8rem">
              {gtSummary.machinesLoaded
                ? tr(lang, `共 ${gtSummary.machinesTotal} 台`, `${gtSummary.machinesTotal} units`)
                : '—'}
            </span>
          </div>
        </article>

        {/* Bento Card 4: Quests & Base Milestones */}
        <article class="gd-bento-card span-3">
          <div class="gd-bento-card-hdr">
            <div class="gd-bento-card-title">
              <span style="color:var(--gt-zpm);display:inline-flex">
                <Icon name="quests" size={15} />
              </span>
              <span style="white-space:nowrap;overflow:hidden;text-overflow:ellipsis">
                {tr(lang, '任务进度与基地里程碑', 'Quests & Base Milestones')}
              </span>
            </div>
            {questSummary.unclaimed > 0 ? (
              <button type="button" class="badge b-warn" style="cursor:pointer" onClick={tile4Click}>
                {tr(lang, `待领奖 ${questSummary.unclaimed}`, `Claim ${questSummary.unclaimed}`)}
              </button>
            ) : (
              <span class="badge b-ok">
                {enabledExtsCount}/{totalExtsCount} EXT
              </span>
            )}
          </div>

          <div style="flex:1;display:flex;flex-direction:column;justify-content:center">
            <MilestoneTrack stages={milestoneStages} compact={true} />
          </div>

          <div class="row" style="gap:5px;margin-top:auto">
            <button type="button" class="btn btn-xs" onClick={tile4Click}>
              {t(lang, 'nav.quests')}
            </button>
            <button type="button" class="btn btn-xs" onClick={tile5Click}>
              {t(lang, 'nav.recipes')}
            </button>
            <button type="button" class="btn btn-xs" onClick={() => onNavigate?.('rts')}>
              {tr(lang, '3D 沙盘', 'RTS')}
            </button>
          </div>
        </article>
      </div>

      {/* ---- Row 2: Live Trend & Telemetry Bento Grid ---- */}
      <div class="gd-bento-grid">
        <article class="gd-bento-card span-7">
          <div class="gd-bento-card-hdr" style="flex-wrap:wrap">
            <div>
              <div class="gd-bento-card-title" style="color:var(--text);font-size:0.98rem">
                <span style="color:var(--cyan);display:inline-flex">
                  <Icon name="terminal" size={15} />
                </span>
                <span>{tr(lang, '服务器 Tick 与内存趋势', 'Server Tick & Memory Trend')}</span>
              </div>
              <div class="muted" style="font-size:0.82rem;margin-top:2px">
                {activeTrend.sub}
              </div>
            </div>

            <div class="gd-seg">
              {([
                ['mspt', 'MSPT', 'MSPT'],
                ['tps', 'TPS', 'TPS'],
                ['heap', '堆内存', 'Heap'],
                ['power', '净电力', 'Power']
              ] as Array<[TrendMetricKey, string, string]>).map(([key, zh, en]) => (
                <button
                  key={key}
                  type="button"
                  class={`gd-seg-btn ${trendMetric === key ? 'active' : ''}`}
                  onClick={() => onChangeTrendMetric(key)}
                >
                  {isEn ? en : zh}
                </button>
              ))}
            </div>
          </div>

          <div class="row" style="justify-content:space-between;align-items:baseline">
            <div class="gd-bento-kpi-xl" style={`color:${activeTrend.color};font-size:1.52rem`}>
              {activeTrend.headline}
            </div>
            <span class="muted mono-sm" style="font-size:0.82rem">
              {tr(lang, 'GridDeck 耗时', 'GD Tick')}: <strong>{tickMs.toFixed(2)} ms</strong> ·{' '}
              {tr(lang, '队列', 'Q')}: <strong>{vitals?.queueDepth ?? 0}</strong> ·{' '}
              {tr(lang, '订阅', 'Subs')}: <strong>{vitals?.totalSubscriptions ?? 0}</strong>
            </span>
          </div>

          <AreaSparkline
            values={activeTrend.values}
            labels={seriesLabels}
            color={activeTrend.color}
            height={134}
            showAxes={true}
            unit={activeTrend.unit}
          />

          <div style="border-top:1px solid var(--border);padding-top:10px">
            <div class="row" style="justify-content:space-between;margin-bottom:4px">
              <span style="font-size:0.86rem;font-weight:600">
                {tr(lang, '实时 Tick 预算与子系统负载分布 (%)', 'Live Tick-Budget & Subsystem Load (%)')}
              </span>
              {hello.user.op && (
                <button
                  type="button"
                  class="btn btn-xs"
                  onClick={() => onNavigate?.('admin', { adminTab: 'diagnostics' })}
                >
                  {tr(lang, '性能诊断', 'Diagnostics')}
                </button>
              )}
            </div>
            <CapsuleBarChart
              items={subsystemBars}
              height={96}
              highlightColor="var(--accent)"
              stacked={true}
            />
          </div>
        </article>

        {/* Side Card: Recent Alerts & Vivid Status Strips + Quick Launch */}
        <article class="gd-bento-card span-5">
          <div class="gd-bento-card-hdr">
            <div class="gd-bento-card-title" style="color:var(--text);font-size:0.98rem">
              <span style="color:var(--accent);display:inline-flex">
                <Icon name="alerts" size={15} />
              </span>
              <span>{tr(lang, '实时告警与快捷指挥', 'Recent Alerts & Quick Launch')}</span>
            </div>
            <button type="button" class="btn btn-xs" onClick={() => onNavigate?.('alerts')}>
              {tr(lang, '告警中心', 'All Alerts')}
            </button>
          </div>

          <div style="display:flex;flex-direction:column;gap:7px">
            <div
              class="gd-status-strip"
              role="button"
              tabIndex={0}
              onClick={tile1Click}
              onKeyDown={(e) => onTileKeyDown(e, tile1Click)}
              style={`margin-bottom:0;padding:9px 12px;cursor:pointer;border-left:3.5px solid ${
                !hasVitals || vitalsStale
                  ? 'var(--amber)'
                  : vitals!.tps >= 19
                    ? 'var(--green)'
                    : vitals!.tps >= 15
                      ? 'var(--amber)'
                      : 'var(--red)'
              };background:${
                !hasVitals || vitalsStale
                  ? 'rgba(240, 173, 56, 0.12)'
                  : vitals!.tps >= 19
                    ? 'rgba(61, 214, 140, 0.11)'
                    : vitals!.tps >= 15
                      ? 'rgba(240, 173, 56, 0.13)'
                      : 'rgba(239, 100, 97, 0.13)'
              }`}
            >
              <span class="gd-status-strip-item" style="font-weight:600">
                {!hasVitals
                  ? vitalsFailed
                    ? tr(lang, '服务端主循环遥测暂无数据', 'Server Tick Telemetry Unavailable')
                    : tr(lang, '正在获取服务端主循环遥测…', 'Loading Server Telemetry…')
                  : vitalsStale
                    ? tr(
                        lang,
                        `服务端主循环读数已过期（最后成功 ${formatTime(vitalsLastOkAt)}）`,
                        `Server Telemetry Stale (Last OK ${formatTime(vitalsLastOkAt)})`
                      )
                    : vitals!.tps >= 19
                      ? tr(lang, '服务端主循环运行平稳', 'Server Tick Loop Nominal')
                      : vitals!.tps >= 15
                        ? tr(lang, '服务端 TPS 轻度波动', 'Server TPS Slight Dip')
                        : tr(lang, '服务端 TPS 过载告警', 'Server TPS Overloaded')}
              </span>
              <span
                class={`gd-pill ${
                  !hasVitals || vitalsStale
                    ? 'pill-warn'
                    : vitals!.tps >= 19
                      ? 'pill-ok'
                      : vitals!.tps >= 15
                        ? 'pill-warn'
                        : 'pill-err'
                }`}
              >
                {hasVitals && msptVal !== null
                  ? `${vitals!.tps.toFixed(1)} TPS · ${msptVal.toFixed(1)} ms`
                  : tr(lang, '暂无数据', 'No Data')}
              </span>
            </div>

            {activeExtIds.has('gt') &&
              (() => {
                const gtAnyLoaded = gtSummary.powerLoaded || gtSummary.machinesLoaded;
                const gtAnyFailed = gtSummary.powerFailed || gtSummary.machinesFailed;
                const gtBothLoaded = gtSummary.powerLoaded && gtSummary.machinesLoaded;
                const gtStaleTs =
                  gtSummary.machinesFailed && gtSummary.machinesLastOkAt > 0
                    ? gtSummary.machinesLastOkAt
                    : gtSummary.powerFailed && gtSummary.powerLastOkAt > 0
                      ? gtSummary.powerLastOkAt
                      : 0;
                const gtFresh = gtBothLoaded && !gtAnyFailed;
                const gtBorder = !gtFresh
                  ? 'var(--amber)'
                  : gtSummary.machinesIssue > 0
                    ? 'var(--red)'
                    : gtSummary.lscCount > 0 && gtSummary.lscFillPct < 20
                      ? 'var(--amber)'
                      : 'var(--green)';
                const gtBg = !gtFresh
                  ? 'rgba(240, 173, 56, 0.12)'
                  : gtSummary.machinesIssue > 0
                    ? 'rgba(239, 100, 97, 0.13)'
                    : gtSummary.lscCount > 0 && gtSummary.lscFillPct < 20
                      ? 'rgba(240, 173, 56, 0.13)'
                      : 'rgba(61, 214, 140, 0.11)';
                const gtLabel = !gtAnyLoaded
                  ? gtAnyFailed
                    ? tr(lang, 'GT5U 产线与电网遥测暂不可用', 'GT5U Grid & Machinery Telemetry Unavailable')
                    : tr(lang, '正在获取 GT5U 产线与电网状态…', 'Loading GT5U Grid & Machinery…')
                  : gtAnyFailed
                    ? gtStaleTs > 0
                      ? tr(
                          lang,
                          `GT5U 状态读数已过期（最后成功 ${formatTime(gtStaleTs)}）`,
                          `GT5U Status Stale (Last OK ${formatTime(gtStaleTs)})`
                        )
                      : tr(lang, 'GT5U 部分遥测暂不可用', 'GT5U Telemetry Partially Degraded')
                    : !gtBothLoaded
                      ? tr(lang, '正在同步 GT5U 产线与电网状态…', 'Syncing GT5U Grid & Machinery…')
                      : gtSummary.machinesIssue > 0
                        ? tr(
                            lang,
                            `${gtSummary.machinesIssue} 台 GT 机器需要维护`,
                            `${gtSummary.machinesIssue} GT Units Need Maintenance`
                          )
                        : tr(lang, 'GT5U 产线与电网状态正常', 'GT5U Grid & Machinery Healthy');
                const gtPillCls = !gtFresh
                  ? 'pill-warn'
                  : gtSummary.machinesIssue > 0
                    ? 'pill-err'
                    : gtSummary.lscCount > 0 && gtSummary.lscFillPct < 20
                      ? 'pill-warn'
                      : 'pill-ok';
                const gtPillText = !gtAnyLoaded
                  ? gtAnyFailed
                    ? tr(lang, '暂无数据', 'No Data')
                    : tr(lang, '加载中', 'Loading')
                  : gtAnyFailed
                    ? gtStaleTs > 0
                      ? tr(lang, '已过期', 'Stale')
                      : tr(lang, '部分降级', 'Degraded')
                    : !gtBothLoaded
                      ? tr(lang, '同步中', 'Syncing')
                      : tr(lang, `运行 ${gtSummary.machinesRunning}`, `Run ${gtSummary.machinesRunning}`);
                return (
                  <div
                    class="gd-status-strip"
                    role="button"
                    tabIndex={0}
                    onClick={() => onNavigate?.(gtSummary.machinesIssue > 0 ? 'gt' : 'power')}
                    onKeyDown={(e) => onTileKeyDown(e, () => onNavigate?.(gtSummary.machinesIssue > 0 ? 'gt' : 'power'))}
                    style={`margin-bottom:0;padding:9px 12px;cursor:pointer;border-left:3.5px solid ${gtBorder};background:${gtBg}`}
                  >
                    <span class="gd-status-strip-item" style="font-weight:600">
                      {gtLabel}
                    </span>
                    <span class={`gd-pill ${gtPillCls}`}>{gtPillText}</span>
                  </div>
                );
              })()}

            {!activeExtIds.has('alerts') ? (
              <div
                class="gd-status-strip"
                style="margin-bottom:0;padding:9px 12px;border-left:3.5px solid var(--border);background:rgba(148, 163, 184, 0.08)"
              >
                <span class="gd-status-strip-item muted" style="font-weight:600">
                  {tr(lang, '告警中心扩展未启用', 'Alerts Extension Disabled')}
                </span>
                <span class="gd-pill">{tr(lang, '未启用', 'Disabled')}</span>
              </div>
            ) : !alertsSummary.loaded ? (
              <div
                class="gd-status-strip"
                role="button"
                tabIndex={0}
                onClick={() => onNavigate?.('alerts')}
                onKeyDown={(e) => onTileKeyDown(e, () => onNavigate?.('alerts'))}
                style="margin-bottom:0;padding:9px 12px;cursor:pointer;border-left:3.5px solid var(--amber);background:rgba(240, 173, 56, 0.12)"
              >
                <span class="gd-status-strip-item" style="font-weight:600">
                  {alertsSummary.failed
                    ? tr(lang, '告警历史遥测暂不可用', 'Alert History Telemetry Unavailable')
                    : tr(lang, '正在获取告警历史…', 'Loading Alert History…')}
                </span>
                <span class="gd-pill pill-warn">
                  {alertsSummary.failed ? tr(lang, '暂无数据', 'No Data') : tr(lang, '加载中', 'Loading')}
                </span>
              </div>
            ) : alertsSummary.failed ? (
              <div
                class="gd-status-strip"
                role="button"
                tabIndex={0}
                onClick={() => onNavigate?.('alerts')}
                onKeyDown={(e) => onTileKeyDown(e, () => onNavigate?.('alerts'))}
                style="margin-bottom:0;padding:9px 12px;cursor:pointer;border-left:3.5px solid var(--amber);background:rgba(240, 173, 56, 0.12)"
              >
                <span class="gd-status-strip-item" style="font-weight:600">
                  {alertsSummary.lastOkAt > 0
                    ? tr(
                        lang,
                        `告警历史读数已过期（最后成功 ${formatTime(alertsSummary.lastOkAt)}）`,
                        `Alert History Stale (Last OK ${formatTime(alertsSummary.lastOkAt)})`
                      )
                    : tr(lang, '告警历史读数已过期', 'Alert History Stale')}
                </span>
                <span class="gd-pill pill-warn">{tr(lang, '已过期', 'Stale')}</span>
              </div>
            ) : alertsSummary.recent.length === 0 ? (
              <div
                class="gd-status-strip"
                style="margin-bottom:0;padding:9px 12px;border-left:3.5px solid var(--green);background:rgba(61, 214, 140, 0.1)"
              >
                <span class="gd-status-strip-item" style="font-weight:600">
                  {tr(lang, '暂无活跃告警事件', 'No Active Alert Events')}
                </span>
                <span class="gd-pill pill-ok">{tr(lang, '全部正常', 'All Clear')}</span>
              </div>
            ) : (
              alertsSummary.recent.slice(0, 3).map((a) => {
                const borderCol =
                  a.severity === 'error' ? 'var(--red)' : a.severity === 'warn' ? 'var(--amber)' : 'var(--green)';
                const bgCol =
                  a.severity === 'error'
                    ? 'rgba(239, 100, 97, 0.12)'
                    : a.severity === 'warn'
                      ? 'rgba(240, 173, 56, 0.12)'
                      : 'rgba(61, 214, 140, 0.1)';
                const pillCls = a.severity === 'error' ? 'pill-err' : a.severity === 'warn' ? 'pill-warn' : 'pill-ok';
                return (
                  <div
                    key={a.id}
                    class="gd-status-strip"
                    role="button"
                    tabIndex={0}
                    style={`margin-bottom:0;padding:8px 12px;cursor:pointer;border-left:3.5px solid ${borderCol};background:${bgCol};opacity:${a.acked ? '0.72' : '1'}`}
                    onClick={() => onNavigate?.('alerts')}
                    onKeyDown={(e) => onTileKeyDown(e, () => onNavigate?.('alerts'))}
                  >
                    <div style="min-width:0;flex:1">
                      <div style="font-weight:600;font-size:0.87rem;white-space:nowrap;overflow:hidden;text-overflow:ellipsis">
                        {a.title}
                      </div>
                      {a.message && (
                        <div class="muted" style="font-size:0.8rem;white-space:nowrap;overflow:hidden;text-overflow:ellipsis">
                          {a.message}
                        </div>
                      )}
                    </div>
                    <span class={`gd-pill ${pillCls}`} style="flex-shrink:0">
                      {formatTime(a.ts)}
                    </span>
                  </div>
                );
              })
            )}
          </div>

          <div style="border-top:1px solid var(--border);padding-top:10px;margin-top:auto">
            <div class="muted" style="font-size:0.82rem;font-weight:600;margin-bottom:7px">
              {tr(lang, '高频控制台直达', 'Quick Command Navigation')}
            </div>
            <div class="gd-bento-pill-row">
              {BENTO_QUICK_PILLS.map((item) => {
                const enabled = activeExtIds.has(item.extId);
                return (
                  <button
                    key={item.navId}
                    type="button"
                    class="btn btn-xs"
                    style={enabled ? '' : 'opacity:0.5'}
                    onClick={() => onNavigate?.(item.navId)}
                  >
                    <Icon name={item.icon} size={13} />
                    <span>{isEn ? item.labelEn : item.labelZh}</span>
                  </button>
                );
              })}
            </div>
          </div>
        </article>
      </div>

      {/* ---- Accessible Drag-and-Drop Custom Widget Grid inside Bento Mode ---- */}
      <div class="gd-status-strip" style="padding:9px 14px;margin-bottom:12px">
        <div class="gd-status-strip-item">
          <Icon name="patterns" size={14} />
          <strong style="font-size:0.93rem">
            {tr(lang, '自定义拖拽组件区（含网络列表与基地便签）', 'Custom Modular Widgets (Drag-and-Drop & Notes)')}
          </strong>
          <span class="badge">{widgetsCount}</span>
        </div>
        <button type="button" class="btn btn-xs" onClick={onToggleShowWidgets}>
          {showWidgetsInBento || effectiveEdit
            ? tr(lang, '收起组件区', 'Collapse Grid')
            : tr(lang, '展开组件区', 'Expand Widgets')}
        </button>
      </div>

      {(showWidgetsInBento || effectiveEdit) && modularWidgetGrid}
    </div>
  );
}
