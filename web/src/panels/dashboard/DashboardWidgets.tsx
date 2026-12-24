import { formatCompact, formatTime } from '../../core/format';
import { labelExtName, labelExtState, labelNetStatus, t, tr } from '../../core/i18n';
import { RouteHint, UiLang } from '../../core/panelRegistry';
import { HelloMessage } from '../../core/protocol';
import { DashboardStyleId, DashboardWidgetConfig, DEFAULT_DASHBOARD_WIDGETS } from '../../core/uiPrefs';
import { Icon } from '../../shell/icons';
import {
  AeSummary,
  AlertsSummary,
  ComputedDashboardMetrics,
  FleetSummary,
  fmtUptime,
  formatBigEu,
  formatNumRate,
  GtSummary,
  healthBadge,
  segmentedBarStyle,
  VitalsPayload,
  WIDGET_CATALOG
} from './dashboardMetrics';

export function DashboardViewSwitcher({
  lang,
  isBento,
  onChangeStyle
}: {
  lang?: UiLang;
  isBento: boolean;
  onChangeStyle: (next: DashboardStyleId) => void;
}) {
  return (
    <div class="gd-seg" role="group" aria-label={tr(lang, '仪表盘视图切换', 'Dashboard View Switcher')}>
      <button
        type="button"
        class={`gd-seg-btn ${isBento ? 'active' : ''}`}
        onClick={() => onChangeStyle('bento')}
      >
        {tr(lang, 'Bento 驾驶舱', 'Bento')}
      </button>
      <button
        type="button"
        class={`gd-seg-btn ${!isBento ? 'active' : ''}`}
        onClick={() => onChangeStyle('classic')}
      >
        {tr(lang, '经典卡片', 'Classic')}
      </button>
    </div>
  );
}

export function DashboardEditControls({
  lang,
  browsingMode,
  effectiveEdit,
  undoCount,
  redoCount,
  onToggleEdit,
  onToggleAdd,
  onUndo,
  onRedo,
  onReset
}: {
  lang?: UiLang;
  browsingMode?: boolean;
  effectiveEdit: boolean;
  undoCount: number;
  redoCount: number;
  onToggleEdit: () => void;
  onToggleAdd: () => void;
  onUndo: () => void;
  onRedo: () => void;
  onReset: (next: DashboardWidgetConfig[]) => void;
}) {
  const isEn = lang === 'en';
  if (browsingMode) return null;
  return (
    <>
      <button type="button" class={`btn ${effectiveEdit ? 'accent' : ''}`} onClick={onToggleEdit}>
        {effectiveEdit ? t(lang, 'dash.doneEdit') : t(lang, 'dash.edit')}
      </button>
      {effectiveEdit && (
        <>
          <button type="button" class="btn" onClick={onToggleAdd}>
            + {t(lang, 'dash.addWidget')}
          </button>
          <button type="button" class="btn" disabled={undoCount === 0} onClick={onUndo}>
            {isEn ? 'Undo' : '撤销'}
          </button>
          <button type="button" class="btn" disabled={redoCount === 0} onClick={onRedo}>
            {isEn ? 'Redo' : '重做'}
          </button>
          <button
            type="button"
            class="btn"
            onClick={() => onReset(DEFAULT_DASHBOARD_WIDGETS.map((w) => ({ ...w })))}
          >
            {t(lang, 'dash.reset')}
          </button>
        </>
      )}
    </>
  );
}

export function DashboardAddWidgetCard({
  lang,
  effectiveEdit,
  showAdd,
  onClose,
  onAddWidget
}: {
  lang?: UiLang;
  effectiveEdit: boolean;
  showAdd: boolean;
  onClose: () => void;
  onAddWidget: (type: DashboardWidgetConfig['type']) => void;
}) {
  const isEn = lang === 'en';
  if (!effectiveEdit || !showAdd) return null;
  return (
    <div class="card" style="border-color:var(--accent);border-left:3px solid var(--accent)">
      <div class="row" style="justify-content:space-between;margin-bottom:8px">
        <strong>{isEn ? 'Add Dashboard Widget (9 Modular Types)' : '选择要添加的仪表盘模块（共 9 种）'}</strong>
        <button type="button" class="btn btn-xs" onClick={onClose}>
          ×
        </button>
      </div>
      <div class="row" style="gap:6px">
        {WIDGET_CATALOG.map((item) => (
          <button key={item.type} type="button" class="btn" onClick={() => onAddWidget(item.type)}>
            <span style={`color:var(${item.accentVar});display:inline-flex`}>
              <Icon name={item.icon} size={13} />
            </span>
            <span>+ {isEn ? item.labelEn : item.labelZh}</span>
            <span class="muted mono-sm" style="font-size:0.85rem">
              {item.defaultSpan}x
            </span>
          </button>
        ))}
      </div>
    </div>
  );
}

export interface ModularWidgetGridProps {
  lang?: UiLang;
  hello: HelloMessage;
  browsingMode?: boolean;
  selectedNetworkId?: string;
  activeExtIds: Set<string>;
  widgets: DashboardWidgetConfig[];
  effectiveEdit: boolean;
  dragId: string | null;
  dragOverId: string | null;
  vitals: VitalsPayload | null;
  vitalsLastOkAt: number;
  aeSummary: AeSummary;
  gtSummary: GtSummary;
  alertsSummary: AlertsSummary;
  fleetSummary: FleetSummary;
  metrics: ComputedDashboardMetrics;
  onNavigate?: (navId: string, hint?: RouteHint) => void;
  onSelectNetwork?: (networkId: string) => void;
  onDragStart: (id: string) => void;
  onDragEnd: () => void;
  onDragOver: (id: string) => void;
  onDragLeave: (id: string) => void;
  onDropOn: (id: string) => void;
  onCycleSpan: (id: string) => void;
  onToggleLock: (id: string) => void;
  onRemoveWidget: (id: string) => void;
  onUpdateNote: (id: string, text: string) => void;
}

export function DashboardModularWidgetGrid({
  lang,
  hello,
  browsingMode,
  selectedNetworkId,
  activeExtIds,
  widgets,
  effectiveEdit,
  dragId,
  dragOverId,
  vitals,
  vitalsLastOkAt,
  aeSummary,
  gtSummary,
  alertsSummary,
  fleetSummary,
  metrics,
  onNavigate,
  onSelectNetwork,
  onDragStart,
  onDragEnd,
  onDragOver,
  onDragLeave,
  onDropOn,
  onCycleSpan,
  onToggleLock,
  onRemoveWidget,
  onUpdateNote
}: ModularWidgetGridProps) {
  const isEn = lang === 'en';
  const { hasVitals, vitalsStale, tpsVal, msptVal, heapPct, tpsColorCls, heapBarColor, gtHasWireless, aeOnlineNets } =
    metrics;

  function renderWidgetBody(w: DashboardWidgetConfig) {
    if (w.type === 'vitals') {
      return (
        <div>
          <div class="gd-kpi-grid gd-kpi-4">
            <div class="gd-kpi-mini">
              <div class="gd-kpi-label">TPS</div>
              <div class={`gd-kpi-val ${tpsColorCls}`}>{tpsVal !== null ? tpsVal.toFixed(1) : '—'}</div>
            </div>
            <div class="gd-kpi-mini">
              <div class="gd-kpi-label">MSPT</div>
              <div
                class={`gd-kpi-val ${
                  msptVal === null ? 'muted' : msptVal < 35 ? 'c-ok' : msptVal < 48 ? 'c-warn' : 'c-err'
                }`}
              >
                {msptVal !== null ? (
                  <>
                    {msptVal.toFixed(1)}
                    <span class="gd-kpi-unit">ms</span>
                  </>
                ) : (
                  '—'
                )}
              </div>
            </div>
            <div class="gd-kpi-mini">
              <div class="gd-kpi-label">{isEn ? 'Sessions' : '在线会话'}</div>
              <div class="gd-kpi-val">{hasVitals ? vitals!.activeSessions : '—'}</div>
            </div>
            <div class="gd-kpi-mini">
              <div class="gd-kpi-label">{isEn ? 'Uptime' : '运行时长'}</div>
              <div class="gd-kpi-val" style="font-size:1.21rem">
                {hasVitals ? fmtUptime(vitals!.uptimeSeconds, isEn) : '—'}
              </div>
            </div>
          </div>
          <div style="margin-top:11px">
            <div class="row" style="justify-content:space-between;margin-bottom:4px">
              <span class="muted">
                {isEn ? 'JVM Heap' : 'JVM 堆内存'}
                {vitalsStale && vitalsLastOkAt > 0
                  ? tr(lang, ` · 已过期 (${formatTime(vitalsLastOkAt)})`, ` · Stale (${formatTime(vitalsLastOkAt)})`)
                  : ''}
              </span>
              <span class="mono-sm" style="color:var(--text)">
                {hasVitals && heapPct !== null ? `${vitals!.heapUsedMb} / ${vitals!.heapMaxMb} MB (${heapPct}%)` : '—'}
              </span>
            </div>
            <div class="ae-progress-track">
              <div class="ae-progress-fill" style={segmentedBarStyle(heapPct ?? 0, heapBarColor)} />
            </div>
          </div>
        </div>
      );
    }

    if (w.type === 'networks') {
      const nets = vitals?.networks || [];
      return (
        <div>
          {nets.length === 0 ? (
            <div class="gd-kpi-mini muted">
              {isEn
                ? 'No active AE/RTS networks reported yet. Place an AE Bridge or RTS Node in loaded chunks.'
                : '暂未发现活跃网络。请在常加载区块放置 AE 中枢或 RTS 节点。'}
            </div>
          ) : (
            <div style="display:flex;flex-direction:column;gap:6px">
              {nets.map((n) => (
                <div
                  key={n.networkId}
                  class={`gd-list-row ${selectedNetworkId === n.networkId ? 'selected' : ''}`}
                  style="cursor:pointer"
                  onClick={() => onSelectNetwork?.(n.networkId)}
                >
                  <div style="min-width:0;overflow:hidden">
                    <div style="font-weight:600;white-space:nowrap;overflow:hidden;text-overflow:ellipsis">
                      {n.name}
                    </div>
                    <div class="muted mono-sm" style="font-size:0.85rem;white-space:nowrap;overflow:hidden;text-overflow:ellipsis">
                      {n.sourceExt ? `${isEn ? n.sourceExt.toUpperCase() : labelExtName(lang, n.sourceExt)} · ` : ''}
                      {n.networkId}
                    </div>
                  </div>
                  <span class={healthBadge(n.status)}>{labelNetStatus(lang, n.status)}</span>
                </div>
              ))}
            </div>
          )}
          {activeExtIds.has('ae') && (
            <div class="row" style="margin-top:9px">
              <button type="button" class="btn btn-xs" onClick={() => onNavigate?.('topology')}>
                {t(lang, 'nav.topology')}
              </button>
            </div>
          )}
        </div>
      );
    }

    if (w.type === 'gt_power') {
      if (!activeExtIds.has('gt')) {
        return (
          <div class="gd-kpi-mini muted">
            {isEn ? 'GT extension is currently disabled.' : 'GT5U 扩展当前未启用。'}
          </div>
        );
      }
      if (!gtSummary.loaded && (gtSummary.powerFailed || gtSummary.machinesFailed)) {
        return (
          <div class="gd-kpi-mini muted" style="border-left:3px solid var(--amber)">
            {tr(lang, 'GT5U 产线与电网遥测暂不可用。', 'GT5U grid and machinery telemetry unavailable.')}
          </div>
        );
      }
      const netLscEut = gtSummary.lscInputEut - gtSummary.lscOutputEut;
      const lscBarColor =
        gtSummary.lscFillPct < 20 ? 'var(--red)' : gtSummary.lscFillPct < 50 ? 'var(--amber)' : 'var(--gt-mv)';
      return (
        <div>
          <div class="gd-kpi-grid gd-kpi-2">
            <div class="gd-kpi-mini">
              <div class="gd-kpi-label">{gtHasWireless ? (isEn ? 'Wireless EU' : '无线电网 EU') : isEn ? 'LSC Stored' : 'LSC 储电'}</div>
              <div class="gd-kpi-val" style="font-size:1.14rem;color:var(--gt-hv)">
                {gtHasWireless ? formatBigEu(gtSummary.wirelessEu, 'EU') : formatBigEu(gtSummary.lscTotalStored, 'EU')}
              </div>
              <div class="mono-sm" style={`font-size:0.85rem;margin-top:2px;color:${(gtHasWireless ? gtSummary.wirelessDeltaEut : netLscEut) >= 0 ? 'var(--green)' : 'var(--red)'}`}>
                {formatNumRate(gtHasWireless ? gtSummary.wirelessDeltaEut : netLscEut, 'EU/t', true)}
              </div>
            </div>
            <div class="gd-kpi-mini">
              <div class="gd-kpi-label">{isEn ? 'LSC Charge' : 'LSC 储电率'}</div>
              <div class={`gd-kpi-val ${gtSummary.lscFillPct < 20 && gtSummary.lscCount > 0 ? 'c-err' : 'c-accent'}`} style="font-size:1.14rem">
                {gtSummary.lscCount > 0 ? `${gtSummary.lscFillPct.toFixed(1)}%` : '—'}
              </div>
              <div class="ae-progress-track" style="height:5px;margin-top:5px">
                <div
                  class="ae-progress-fill"
                  style={segmentedBarStyle(gtSummary.lscCount > 0 ? gtSummary.lscFillPct : 0, lscBarColor)}
                />
              </div>
            </div>
          </div>

          <div class="row" style="gap:5px;margin-top:9px">
            <span class="badge b-ok">
              {isEn ? 'Run' : '运行'} {gtSummary.machinesRunning}
            </span>
            <span class={`badge ${gtSummary.machinesIssue > 0 ? 'b-err' : ''}`}>
              {isEn ? 'Issue' : '异常'} {gtSummary.machinesIssue}
            </span>
            <span class="badge">
              {isEn ? 'Idle' : '待机'} {gtSummary.machinesIdle}
            </span>
            {gtSummary.machinesDisabled > 0 && (
              <span class="badge b-warn">
                {isEn ? 'Off' : '停机'} {gtSummary.machinesDisabled}
              </span>
            )}
          </div>

          <div class="row" style="margin-top:9px">
            <button type="button" class="btn btn-xs" onClick={() => onNavigate?.('power')}>
              {t(lang, 'nav.power')}
            </button>
            <button type="button" class="btn btn-xs" onClick={() => onNavigate?.('gt')}>
              {t(lang, 'nav.gt')}
            </button>
          </div>
        </div>
      );
    }

    if (w.type === 'ae_storage') {
      return (
        <div>
          <div class="gd-kpi-grid gd-kpi-2">
            <div class="gd-kpi-mini">
              <div class="gd-kpi-label">{isEn ? 'AE Bridges' : '在线 AE 网络'}</div>
              <div class="gd-kpi-val c-cyan">{aeOnlineNets}</div>
            </div>
            <div class="gd-kpi-mini">
              <div class="gd-kpi-label">{isEn ? 'Indexed Types' : '已索引种类'}</div>
              <div class="gd-kpi-val">{formatCompact(aeSummary.entries)}</div>
            </div>
          </div>
          {gtSummary.aeAvailable && gtSummary.aeAvgPowerUsage > 0 && (
            <div class="row" style="justify-content:space-between;margin-top:8px">
              <span class="muted">{isEn ? 'AE Grid Draw' : 'AE 电网功耗'}</span>
              <span class="mono-sm c-cyan">{formatNumRate(gtSummary.aeAvgPowerUsage, 'AE/t')}</span>
            </div>
          )}
          <div class="row" style="margin-top:10px">
            <button type="button" class="btn btn-xs" onClick={() => onNavigate?.('storage')}>
              {t(lang, 'nav.storage')}
            </button>
            <button type="button" class="btn btn-xs" onClick={() => onNavigate?.('fluids')}>
              {t(lang, 'nav.fluids')}
            </button>
            <button type="button" class="btn btn-xs" onClick={() => onNavigate?.('patterns')}>
              {t(lang, 'nav.patterns')}
            </button>
          </div>
        </div>
      );
    }

    if (w.type === 'ae_cpus') {
      const cpuPct =
        aeSummary.totalCpus > 0 ? Math.min(100, Math.round((aeSummary.busyCpus / aeSummary.totalCpus) * 100)) : 0;
      return (
        <div>
          <div class="gd-kpi-grid gd-kpi-2">
            <div class="gd-kpi-mini">
              <div class="gd-kpi-label">{isEn ? 'Busy CPUs' : '繁忙 CPU'}</div>
              <div class="gd-kpi-val c-cyan">{aeSummary.busyCpus}</div>
            </div>
            <div class="gd-kpi-mini">
              <div class="gd-kpi-label">{isEn ? 'Total CPUs' : '总 CPU 数'}</div>
              <div class="gd-kpi-val">{aeSummary.totalCpus}</div>
            </div>
          </div>

          <div style="margin-top:9px">
            <div class="row" style="justify-content:space-between;margin-bottom:3px">
              <span class="muted">{isEn ? 'Utilization' : '合成占用率'}</span>
              <span class="mono-sm">{cpuPct}%</span>
            </div>
            <div class="ae-progress-track" style="height:6px">
              <div
                class="ae-progress-fill"
                style={segmentedBarStyle(cpuPct, cpuPct >= 90 ? 'var(--amber)' : 'var(--cyan)')}
              />
            </div>
          </div>

          {aeSummary.activeJobs.length > 0 && (
            <div style="display:flex;flex-direction:column;gap:4px;margin-top:8px">
              {aeSummary.activeJobs.slice(0, 2).map((job, idx) => (
                <div key={`${job.cpuName}-${idx}`} class="gd-list-row" style="padding:5px 8px">
                  <span style="font-size:0.88rem;white-space:nowrap;overflow:hidden;text-overflow:ellipsis;min-width:0">
                    {job.outputName}
                  </span>
                  <span class={`badge ${job.suspended ? 'b-warn' : 'b-info'}`}>
                    {job.suspended ? (isEn ? 'Paused' : '暂停') : `×${formatCompact(job.remaining || job.startCount)}`}
                  </span>
                </div>
              ))}
            </div>
          )}

          <div class="row" style="margin-top:10px">
            <button type="button" class="btn btn-xs" onClick={() => onNavigate?.('cpus')}>
              {t(lang, 'nav.cpus')}
            </button>
            <button type="button" class="btn btn-xs" onClick={() => onNavigate?.('ordering')}>
              {t(lang, 'nav.ordering')}
            </button>
          </div>
        </div>
      );
    }

    if (w.type === 'alerts_live') {
      if (!activeExtIds.has('alerts')) {
        return (
          <div class="gd-kpi-mini muted">
            {isEn ? 'Alerts extension is currently disabled.' : '告警中心扩展当前未启用。'}
          </div>
        );
      }
      return (
        <div>
          <div class="row" style="justify-content:space-between;margin-bottom:8px">
            <div class="row" style="gap:5px">
              <span
                class={`badge ${
                  !alertsSummary.loaded || alertsSummary.failed
                    ? 'b-warn'
                    : alertsSummary.unackedCount > 0
                      ? 'b-err'
                      : 'b-ok'
                }`}
              >
                {!alertsSummary.loaded
                  ? alertsSummary.failed
                    ? tr(lang, '暂无数据', 'No Data')
                    : tr(lang, '加载中', 'Loading')
                  : alertsSummary.failed
                    ? tr(lang, '已过期', 'Stale')
                    : alertsSummary.unackedCount > 0
                      ? isEn
                        ? `${alertsSummary.unackedCount} Unacked`
                        : `${alertsSummary.unackedCount} 未确认`
                      : isEn
                        ? 'All Clear'
                        : '全部正常'}
              </span>
              <span class="muted mono-sm">
                {alertsSummary.loaded
                  ? isEn
                    ? `Total ${alertsSummary.total}`
                    : `共 ${alertsSummary.total} 条`
                  : '—'}
              </span>
            </div>
            <button type="button" class="btn btn-xs" onClick={() => onNavigate?.('alerts')}>
              {t(lang, 'nav.alerts')}
            </button>
          </div>

          {!alertsSummary.loaded ? (
            <div class="gd-kpi-mini muted" style="border-left:3px solid var(--amber)">
              {alertsSummary.failed
                ? tr(lang, '告警历史遥测暂不可用。', 'Alert history telemetry unavailable.')
                : tr(lang, '正在获取告警历史…', 'Loading alert history…')}
            </div>
          ) : alertsSummary.failed ? (
            <div class="gd-kpi-mini muted" style="border-left:3px solid var(--amber)">
              {alertsSummary.lastOkAt > 0
                ? tr(
                    lang,
                    `告警历史读数已过期（最后成功 ${formatTime(alertsSummary.lastOkAt)}）。`,
                    `Alert history stale (Last OK ${formatTime(alertsSummary.lastOkAt)}).`
                  )
                : tr(lang, '告警历史读数已过期。', 'Alert history stale.')}
            </div>
          ) : alertsSummary.recent.length === 0 ? (
            <div class="gd-kpi-mini muted" style="border-left:3px solid var(--green)">
              {isEn ? 'No recent alert events. Base telemetry nominal.' : '暂无告警记录，基地运行指标正常。'}
            </div>
          ) : (
            <div style="display:flex;flex-direction:column;gap:5px">
              {alertsSummary.recent.slice(0, 4).map((a) => {
                const borderCol =
                  a.severity === 'error' ? 'var(--red)' : a.severity === 'warn' ? 'var(--amber)' : 'var(--cyan)';
                const sevCls = a.severity === 'error' ? 'b-err' : a.severity === 'warn' ? 'b-warn' : 'b-info';
                return (
                  <div
                    key={a.id}
                    class="gd-list-row"
                    style={`padding:6px 8px;border-left:3px solid ${borderCol};cursor:pointer;opacity:${a.acked ? '0.72' : '1'}`}
                    onClick={() => onNavigate?.('alerts')}
                  >
                    <div style="min-width:0;overflow:hidden;flex:1">
                      <div style="font-size:0.88rem;font-weight:600;white-space:nowrap;overflow:hidden;text-overflow:ellipsis">
                        {a.title}
                      </div>
                      {a.message && (
                        <div class="muted" style="font-size:0.85rem;white-space:nowrap;overflow:hidden;text-overflow:ellipsis">
                          {a.message}
                        </div>
                      )}
                    </div>
                    <div style="display:flex;flex-direction:column;align-items:flex-end;gap:2px;flex-shrink:0">
                      <span class={`badge ${sevCls}`} style="font-size:0.85rem;padding:1px 5px">
                        {isEn
                          ? a.severity.toUpperCase()
                          : a.severity === 'error'
                            ? '严重'
                            : a.severity === 'warn'
                              ? '警告'
                              : '提示'}
                      </span>
                      <span class="muted mono-sm" style="font-size:0.85rem">
                        {formatTime(a.ts)}
                      </span>
                    </div>
                  </div>
                );
              })}
            </div>
          )}
        </div>
      );
    }

    if (w.type === 'rts_fleet') {
      return (
        <div>
          <div class="gd-kpi-grid gd-kpi-2">
            <div class="gd-kpi-mini">
              <div class="gd-kpi-label">{isEn ? 'RTS Anchors' : 'RTS 视野锚点'}</div>
              <div class="gd-kpi-val c-ok">{fleetSummary.rtsAnchors}</div>
            </div>
            <div class="gd-kpi-mini">
              <div class="gd-kpi-label">{isEn ? 'Active Fleet' : '在线无人机/载具'}</div>
              <div class="gd-kpi-val c-cyan">{fleetSummary.vehiclesTotal}</div>
            </div>
          </div>
          <div class="row" style="margin-top:10px">
            <button type="button" class="btn btn-xs primary" onClick={() => onNavigate?.('rts')}>
              {t(lang, 'nav.rts')}
            </button>
            <button type="button" class="btn btn-xs" onClick={() => onNavigate?.('vehicles')}>
              {t(lang, 'nav.vehicles')}
            </button>
          </div>
        </div>
      );
    }

    if (w.type === 'tick_budget') {
      const exts = vitals?.extensions || hello.extensions || [];
      const tickMs = vitals?.lastTickUsedMs ?? 0;
      const budgetPct = Math.min(100, Math.round((tickMs / 10) * 100));
      return (
        <div>
          <div class="row" style="justify-content:space-between;margin-bottom:8px">
            <span class="muted">
              {isEn ? 'GridDeck Tick Cost' : 'GridDeck 调度耗时'}:{' '}
              <strong style="color:var(--cyan)">{tickMs.toFixed(2)} ms</strong> ·{' '}
              {isEn ? 'Queue' : '队列'}: <strong>{vitals?.queueDepth ?? 0}</strong> ·{' '}
              {isEn ? 'This Tick' : '本 Tick 任务'}: <strong>{vitals?.tasksThisTick ?? 0}</strong> ·{' '}
              {isEn ? 'Subs' : '订阅'}: <strong>{vitals?.totalSubscriptions ?? 0}</strong>
            </span>
            {hello.user.op && (
              <button
                type="button"
                class="btn btn-xs"
                onClick={() => onNavigate?.('admin', { adminTab: 'diagnostics' })}
              >
                {isEn ? 'Open Diagnostics' : '进入性能诊断'}
              </button>
            )}
          </div>
          <div class="ae-progress-track" style="height:5px;margin-bottom:9px">
            <div
              class="ae-progress-fill"
              style={segmentedBarStyle(budgetPct, tickMs > 6 ? 'var(--red)' : tickMs > 3 ? 'var(--amber)' : 'var(--cyan)')}
            />
          </div>
          <div class="row" style="gap:5px">
            {exts.map((e) => (
              <span
                key={e.id}
                class={`badge ${
                  e.state === 'ENABLED'
                    ? 'b-ok'
                    : e.state === 'DISABLED'
                      ? ''
                      : e.state === 'FAULTED' || e.state === 'REJECTED' || e.state === 'TRIPPED'
                        ? 'b-err'
                        : 'b-warn'
                }`}
              >
                {isEn ? e.id : labelExtName(lang, e.id, e.name)} · {labelExtState(lang, e.state)}
              </span>
            ))}
          </div>
        </div>
      );
    }

    return (
      <div>
        <textarea
          class="gd-note-area"
          rows={4}
          readOnly={browsingMode}
          value={w.noteText || ''}
          placeholder={isEn ? 'Write GTNH production tasks, maintenance notes…' : '记录 GTNH 产线维护与扩张计划…'}
          onInput={(e) => onUpdateNote(w.id, (e.target as HTMLTextAreaElement).value)}
        />
        {browsingMode && (
          <div class="muted" style="font-size:0.85rem;margin-top:4px">
            {isEn ? 'Read-only in Browsing Mode' : '浏览模式下便签仅可读'}
          </div>
        )}
      </div>
    );
  }

  return (
    <div class="gd-dash-grid">
      {widgets.map((w) => {
        const def = WIDGET_CATALOG.find((c) => c.type === w.type);
        const title = def ? (isEn ? def.labelEn : def.labelZh) : w.type;
        const isDropTarget = effectiveEdit && dragOverId === w.id && dragId !== w.id && !w.locked;
        return (
          <section
            key={w.id}
            class={`card gd-widget span-${w.span} ${effectiveEdit ? 'editable' : ''} ${w.locked ? 'locked' : ''}`}
            style={`min-width:0;${isDropTarget ? 'border-color:var(--cyan);box-shadow:0 0 0 1px var(--cyan)' : ''}`}
            draggable={effectiveEdit && !w.locked}
            onDragStart={() => onDragStart(w.id)}
            onDragEnd={onDragEnd}
            onDragOver={(e) => {
              if (effectiveEdit) {
                e.preventDefault();
                if (!w.locked && dragOverId !== w.id) onDragOver(w.id);
              }
            }}
            onDragLeave={() => {
              if (dragOverId === w.id) onDragLeave(w.id);
            }}
            onDrop={() => onDropOn(w.id)}
          >
            <div class="gd-widget-hdr">
              <div class="row" style="gap:6px;min-width:0">
                {effectiveEdit && !w.locked && (
                  <span class="muted" style="cursor:grab;user-select:none">
                    ⋮⋮
                  </span>
                )}
                {def && (
                  <span style={`color:var(${def.accentVar});display:inline-flex`}>
                    <Icon name={def.icon} size={15} />
                  </span>
                )}
                <h3 style="margin:0;font-size:1rem;white-space:nowrap;overflow:hidden;text-overflow:ellipsis">
                  {title}
                </h3>
                {w.locked && (
                  <span class="badge" style="font-size:0.85rem">
                    {isEn ? 'Locked' : '已锁定'}
                  </span>
                )}
              </div>
              {effectiveEdit && (
                <div class="row" style="gap:4px;flex-shrink:0">
                  <button
                    type="button"
                    class="btn btn-xs"
                    title={isEn ? 'Cycle column span (1x/2x/3x)' : '切换跨列宽度 (1x/2x/3x)'}
                    onClick={() => onCycleSpan(w.id)}
                  >
                    {w.span}x
                  </button>
                  <button
                    type="button"
                    class="btn btn-xs"
                    title={isEn ? 'Lock / Unlock' : '锁定 / 解锁'}
                    onClick={() => onToggleLock(w.id)}
                  >
                    {w.locked ? '🔓' : '🔒'}
                  </button>
                  <button
                    type="button"
                    class="btn btn-xs danger"
                    title={isEn ? 'Remove widget' : '移除组件'}
                    onClick={() => onRemoveWidget(w.id)}
                  >
                    ×
                  </button>
                </div>
              )}
            </div>
            {renderWidgetBody(w)}
          </section>
        );
      })}
    </div>
  );
}
