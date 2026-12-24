import { useState } from 'preact/hooks';
import { formatCompactBig } from '../../core/format';
import { tr } from '../../core/i18n';
import { UiLang } from '../../core/panelRegistry';
import { RtsBlockInspect, RtsMachineInfo, RtsMarkerInfo } from './RtsBinaryDecoder';

interface RtsInspectDrawerProps {
  lang?: UiLang;
  block: RtsBlockInspect | null;
  inspectLoading: boolean;
  inspectError: string | null;
  machines: RtsMachineInfo[];
  machineTotal: number;
  faultCount: number;
  machineFilter: string;
  markers: RtsMarkerInfo[];
  hasMallet: boolean;
  hasTool: boolean;
  hasAeLink: boolean;
  aeAvailable: boolean;
  allowRemoteFix: boolean;
  controlBusy: boolean;
  onChangeFilter: (f: string) => void;
  onFocusMachine: (m: RtsMachineInfo) => void;
  onRefreshMachines: () => void;
  onQuickMachineAction: (x: number, y: number, z: number, action: string) => void;
  onOpenAeRestockForBlock: (label: string) => void;
  onFocusMarker: (mk: RtsMarkerInfo) => void;
  onDeleteMarker: (id: string) => void;
  onDispatchDronesToPos?: (x: number, y: number, z: number, label: string) => void;
}

const MAINT_TOOLS: Array<[string, string, string]> = [
  ['wrench', '扳手', 'Wrench'],
  ['screwdriver', '螺丝刀', 'Screwdriver'],
  ['soft_mallet', '软锤', 'Soft Mallet'],
  ['hard_hammer', '锻造锤', 'Hard Hammer'],
  ['soldering', '电烙铁', 'Soldering'],
  ['crowbar', '撬棍', 'Crowbar']
];

function stripMcFmt(s?: string): string {
  return s ? s.replace(/§[0-9a-fk-or]/gi, '') : '';
}

function statusBadgeClass(status: string): string {
  switch (status) {
    case 'running': return 'b-ok';
    case 'warning': return 'b-warn';
    case 'error': return 'b-err';
    case 'pipe': return 'b-info';
    default: return '';
  }
}

function statusLabel(status: string, lang?: UiLang): string {
  switch (status) {
    case 'running': return tr(lang, '运行中', 'Running');
    case 'idle': return tr(lang, '空闲', 'Idle');
    case 'warning': return tr(lang, '警告/维护', 'Warning / Maint');
    case 'error': return tr(lang, '故障停机', 'Fault / Halted');
    case 'disabled': return tr(lang, '已停用', 'Disabled');
    case 'pipe': return tr(lang, '管道/线缆', 'Pipe / Cable');
    default: return status;
  }
}

function kindLabel(kind: string, lang?: UiLang): string {
  switch (kind) {
    case 'multiblock': return tr(lang, 'GT 多方块主控', 'GT Multiblock Controller');
    case 'machine': return tr(lang, 'GT 单方块机器', 'GT Singleblock Machine');
    case 'hatch': return tr(lang, 'GT 多方块舱口', 'GT Multiblock Hatch');
    case 'pipe': return tr(lang, 'GT 管道/线缆', 'GT Pipe / Cable');
    case 'ae': return tr(lang, 'AE2 网络设备', 'AE2 Device');
    default: return kind;
  }
}

function blockCategoryLabel(cat: string, lang?: UiLang): string {
  switch ((cat || '').toLowerCase()) {
    case 'terrain': return tr(lang, '地形方块', 'Terrain');
    case 'building': return tr(lang, '建筑结构', 'Structure');
    case 'machine': return tr(lang, 'GT 机器', 'GT Machine');
    case 'pipe': return tr(lang, '管道/线缆', 'Pipe / Cable');
    case 'ae': return tr(lang, 'AE2 设备', 'AE2 Device');
    case 'fluid': return tr(lang, '流体', 'Fluid');
    case 'air': return tr(lang, '空气', 'Air');
    case 'other': return tr(lang, '其他', 'Other');
    default: return cat;
  }
}

function facingLabel(facing?: string, lang?: UiLang): string {
  switch ((facing || '').toLowerCase()) {
    case 'north': return tr(lang, '北', 'North');
    case 'south': return tr(lang, '南', 'South');
    case 'east': return tr(lang, '东', 'East');
    case 'west': return tr(lang, '西', 'West');
    case 'up': return tr(lang, '上', 'Up');
    case 'down': return tr(lang, '下', 'Down');
    default: return facing || '—';
  }
}

function markerKindLabel(kind: string, lang?: UiLang): string {
  switch ((kind || '').toLowerCase()) {
    case 'rally': return tr(lang, '集结点', 'Rally');
    case 'alert': return tr(lang, '警报点', 'Alert');
    case 'zone': return tr(lang, '规划区', 'Zone');
    default: return kind;
  }
}

function formatBigEu(raw?: string): string {
  if (!raw || raw === '0') return '0';
  return formatCompactBig(raw);
}

function IconThumb({ iconKey, label }: { iconKey?: string; label: string }) {
  const [failed, setFailed] = useState(false);
  if (!iconKey || failed) {
    return (
      <div class="rts-icon-fallback" title={label}>
        {(label || '?').slice(0, 2)}
      </div>
    );
  }
  return (
    <img
      class="rts-icon-img"
      src={`/api/assets/icons?key=${encodeURIComponent(iconKey)}`}
      alt={label}
      onError={() => setFailed(true)}
    />
  );
}

export function RtsInspectDrawer({
  lang,
  block,
  inspectLoading,
  inspectError,
  machines,
  machineTotal,
  faultCount,
  machineFilter,
  markers,
  hasMallet,
  hasTool,
  hasAeLink,
  aeAvailable,
  allowRemoteFix,
  controlBusy,
  onChangeFilter,
  onFocusMachine,
  onRefreshMachines,
  onQuickMachineAction,
  onOpenAeRestockForBlock,
  onFocusMarker,
  onDeleteMarker,
  onDispatchDronesToPos
}: RtsInspectDrawerProps) {
  const [tab, setTab] = useState<'inspect' | 'machines' | 'markers'>('inspect');

  const isControllableGt = Boolean(block && block.machine && block.machine.kind !== 'pipe' && block.machine.kind !== 'ae');

  return (
    <aside class="rts-right-panel" aria-label={tr(lang, 'RTS 检视与战术抽屉', 'RTS Inspector & Tactical Drawer')}>
      <div class="rts-tabs">
        <button type="button" class={`btn ${tab === 'inspect' ? 'active' : ''}`} onClick={() => setTab('inspect')}>
          {tr(lang, '检视', 'Inspect')}
        </button>
        <button
          type="button"
          class={`btn ${tab === 'machines' ? 'active' : ''}`}
          onClick={() => { setTab('machines'); onRefreshMachines(); }}
        >
          {tr(lang, '机器', 'Units')} ({machineTotal})
          {faultCount > 0 && <span class="badge b-err" style="margin-left:4px">{faultCount}</span>}
        </button>
        <button type="button" class={`btn ${tab === 'markers' ? 'active' : ''}`} onClick={() => setTab('markers')}>
          {tr(lang, '标记', 'Markers')} ({markers.length})
        </button>
      </div>

      {tab === 'inspect' && (
        <div class="rts-inspect-body">
          {inspectLoading && <div class="muted">{tr(lang, '正在查询服务器方块与机器状态…', 'Inspecting block & machine state…')}</div>}
          {inspectError && <div class="rts-err-box">{inspectError}</div>}

          {!inspectLoading && !inspectError && !block && (
            <div class="muted" style="line-height:1.65">
              {tr(lang, '经典 RTS 操控指南：', 'Classic RTS Controls:')}
              <ul style="padding-left:18px;margin:8px 0">
                <li>
                  {lang === 'en' ? (
                    <><strong>Left-click</strong> inspect block; <strong>Left-drag</strong> box-select machines; <strong>Double-click</strong> select same type</>
                  ) : (
                    <><strong>左键单击</strong>检视方块；<strong>左键拖框</strong>批量选中机器；<strong>双击</strong>选同类机器</>
                  )}
                </li>
                <li>
                  {lang === 'en' ? (
                    <><strong>Right-click</strong> tactical command menu; <strong>Right-drag</strong> orbit camera</>
                  ) : (
                    <><strong>右键单击</strong>弹出战术指令菜单；<strong>右键拖拽</strong>旋转镜头</>
                  )}
                </li>
                <li>
                  {lang === 'en' ? (
                    <><strong>Middle-drag / Space+Left / WASD</strong> pan; <strong>O</strong> ortho/persp; <strong>V</strong> textures/tactical</>
                  ) : (
                    <><strong>中键拖拽 / 空格+左键 / WASD</strong> 平移镜头；<strong>O</strong> 切正交/透视；<strong>V</strong> 切贴图/简模</>
                  )}
                </li>
                <li>
                  {lang === 'en' ? (
                    <><strong>Ctrl+1..9</strong> bind control group, <strong>1..9</strong> select, double-tap focus</>
                  ) : (
                    <><strong>Ctrl+1..9</strong> 绑定编队，按 <strong>1..9</strong> 选中，双击飞抵</>
                  )}
                </li>
              </ul>
            </div>
          )}

          {block && (
            <div class="rts-block-card">
              <div class="row" style="align-items:flex-start;gap:10px">
                <IconThumb key={block.iconKey || block.regName} iconKey={block.iconKey} label={stripMcFmt(block.displayName)} />
                <div style="flex:1;min-width:0">
                  <div style="font-weight:700;font-size:1.07rem;word-break:break-word">{stripMcFmt(block.displayName)}</div>
                  {block.enName && block.enName !== block.displayName && (
                    <div class="muted" style="font-size:0.88rem">{stripMcFmt(block.enName)}</div>
                  )}
                  <div class="muted" style="font-family:var(--mono);font-size:0.85rem;margin-top:3px">
                    {tr(lang, '维度', 'Dim')} {block.dim} · ({block.x}, {block.y}, {block.z})
                  </div>
                </div>
              </div>

              <div class="rts-kv-list">
                <div><span class="muted">{tr(lang, '注册名', 'Registry')}</span><code>{block.regName}:{block.meta}</code></div>
                <div><span class="muted">{tr(lang, '分类', 'Category')}</span><span class="badge b-info">{blockCategoryLabel(block.category, lang)}</span></div>
              </div>

              {block.machine && (
                <div class="rts-machine-box">
                  <div class="row" style="justify-content:space-between;margin-bottom:8px">
                    <span class="badge b-info">{kindLabel(block.machine.kind, lang)}</span>
                    <span class={`badge ${statusBadgeClass(block.machine.status)}`}>
                      {statusLabel(block.machine.status, lang)}
                    </span>
                  </div>

                  {block.machine.kind !== 'pipe' && (
                    <>
                      {block.machine.maxProgress > 0 && (
                        <div style="margin-bottom:10px">
                          <div class="row" style="justify-content:space-between;font-size:0.88rem;margin-bottom:3px">
                            <span class="muted">{tr(lang, '加工进度', 'Progress')}</span>
                            <code>{block.machine.progress} / {block.machine.maxProgress} t ({block.machine.progressPct}%)</code>
                          </div>
                          <div class="rts-progress-track">
                            <div class="rts-progress-fill" style={`width:${block.machine.progressPct}%`} />
                          </div>
                        </div>
                      )}

                      <div class="rts-kv-list">
                        {block.machine.metaTileId >= 0 && (
                          <div><span class="muted">MetaTileID</span><code>#{block.machine.metaTileId}</code></div>
                        )}
                        <div>
                          <span class="muted">{tr(lang, '朝向 / 消音', 'Facing / Muffle')}</span>
                          <code>
                            {facingLabel(block.machine.facing, lang)} · {block.machine.muffled ? tr(lang, '已消音', 'Muffled') : tr(lang, '未消音', 'Audible')}
                          </code>
                        </div>
                        <div>
                          <span class="muted">{tr(lang, 'EU 储量', 'Stored EU')}</span>
                          <code>{formatBigEu(block.machine.storedEU)} / {formatBigEu(block.machine.euCapacity)} EU</code>
                        </div>
                        {block.machine.multiblock && (
                          <>
                            <div><span class="muted">{tr(lang, '功率 EU/t', 'Power EU/t')}</span><code>{formatBigEu(block.machine.eut)} EU/t</code></div>
                            <div>
                              <span class="muted">{tr(lang, '多方块结构', 'Structure')}</span>
                              <span class={`badge ${block.machine.structureValid ? 'b-ok' : 'b-warn'}`}>
                                {block.machine.structureValid ? tr(lang, '已成型', 'Formed') : tr(lang, '未成型', 'Incomplete')}
                              </span>
                            </div>
                            <div>
                              <span class="muted">{tr(lang, '维护状态', 'Maintenance')}</span>
                              <code>{block.machine.repairStatus} / {block.machine.idealStatus} (err={block.machine.errorDisplayId})</code>
                            </div>
                            {block.machine.supportsBatch && (
                              <div>
                                <span class="muted">{tr(lang, '批处理', 'Batch Mode')}</span>
                                <span class={`badge ${block.machine.batchMode ? 'b-ok' : ''}`}>
                                  {block.machine.batchMode ? tr(lang, '开启', 'On') : tr(lang, '关闭', 'Off')}
                                </span>
                              </div>
                            )}
                            {block.machine.supportsModeSwitch && (
                              <div>
                                <span class="muted">{tr(lang, '工作模式', 'Machine Mode')}</span>
                                <code>{tr(lang, `模式 #${block.machine.machineMode ?? 0}`, `Mode #${block.machine.machineMode ?? 0}`)}</code>
                              </div>
                            )}
                          </>
                        )}
                        {block.machine.ownerName && (
                          <div>
                            <span class="muted">{tr(lang, '所有者', 'Owner')}</span>
                            <span>{block.machine.ownerName}{block.machine.privateAccess ? tr(lang, ' 🔒私有', ' 🔒Private') : ''}</span>
                          </div>
                        )}
                      </div>

                      {/* RTS-2 6-Tool Maintenance Diagnostics */}
                      {block.machine.multiblock && block.machine.hasMaintenanceChecks && (
                        <div class="rts-maint-grid">
                          {MAINT_TOOLS.map(([id, zh, en]) => {
                            const missing = (block.machine?.maintMissing || []).includes(id);
                            return (
                              <span key={id} class={`badge ${missing ? 'b-err' : 'b-ok'}`} style="font-size:0.85rem;text-align:center">
                                {missing ? '✕ ' : '✓ '}{tr(lang, zh, en)}
                              </span>
                            );
                          })}
                        </div>
                      )}

                      {block.machine.recipeMessage && (
                        <div class="rts-note-box">
                          <div class="muted" style="font-size:0.85rem">{tr(lang, '最近配方检查', 'Last Recipe Check')}</div>
                          <div style="font-size:0.92rem;margin-top:2px">{stripMcFmt(block.machine.recipeMessage)}</div>
                        </div>
                      )}

                      {block.machine.shutDownReason && (
                        <div class="rts-err-box" style="margin-top:8px">
                          <div style="font-weight:600;font-size:0.88rem">{tr(lang, '停机原因', 'Shutdown Reason')}</div>
                          <div style="font-size:0.92rem;margin-top:2px">{stripMcFmt(block.machine.shutDownReason)}</div>
                        </div>
                      )}

                      {/* RTS-2 Live Tool Module Controls */}
                      {isControllableGt && (
                        <div class="rts-ctrl-grid">
                          <button
                            type="button"
                            class="btn"
                            disabled={!hasMallet || controlBusy}
                            title={hasMallet ? tr(lang, '软锤启动', 'Enable (Soft Mallet)') : tr(lang, '需安装软锤控制模块卡', 'Requires Soft Mallet Module Card')}
                            onClick={() => onQuickMachineAction(block.x, block.y, block.z, 'enable')}
                          >▶ {tr(lang, '启动', 'Enable')}</button>
                          <button
                            type="button"
                            class="btn danger"
                            disabled={!hasMallet || controlBusy}
                            title={hasMallet ? tr(lang, '软锤暂停', 'Pause (Soft Mallet)') : tr(lang, '需安装软锤控制模块卡', 'Requires Soft Mallet Module Card')}
                            onClick={() => onQuickMachineAction(block.x, block.y, block.z, 'disable')}
                          >⏸ {tr(lang, '暂停', 'Pause')}</button>
                          <button
                            type="button"
                            class="btn"
                            disabled={!hasTool || controlBusy}
                            title={hasTool ? tr(lang, '切换消音状态', 'Toggle muffle') : tr(lang, '需安装维护与调校模块卡', 'Requires Tool Module Card')}
                            onClick={() => onQuickMachineAction(block.x, block.y, block.z, block.machine?.muffled ? 'muffle_off' : 'muffle_on')}
                          >{block.machine.muffled ? tr(lang, '🔊 取消消音', '🔊 Unmuffle') : tr(lang, '🔇 消音', '🔇 Muffle')}</button>
                          {block.machine.multiblock && (
                            <button
                              type="button"
                              class="btn"
                              disabled={!hasTool || controlBusy}
                              title={hasTool ? tr(lang, '手动复查多方块结构', 'Re-check structure') : tr(lang, '需安装维护与调校模块卡', 'Requires Tool Module Card')}
                              onClick={() => onQuickMachineAction(block.x, block.y, block.z, 'check_structure')}
                            >🔍 {tr(lang, '查结构', 'Check Struct')}</button>
                          )}
                          {block.machine.supportsBatch && (
                            <button
                              type="button"
                              class="btn"
                              disabled={!hasTool || controlBusy}
                              onClick={() => onQuickMachineAction(block.x, block.y, block.z, block.machine?.batchMode ? 'batch_off' : 'batch_on')}
                            >{block.machine.batchMode ? tr(lang, '关闭批处理', 'Disable Batch') : tr(lang, '开启批处理', 'Enable Batch')}</button>
                          )}
                          {block.machine.supportsModeSwitch && (
                            <button
                              type="button"
                              class="btn"
                              disabled={!hasTool || controlBusy}
                              onClick={() => onQuickMachineAction(block.x, block.y, block.z, 'next_mode')}
                            >⚙ {tr(lang, '切换模式', 'Next Mode')}</button>
                          )}
                          {block.machine.multiblock && allowRemoteFix && (
                            <button
                              type="button"
                              class="btn primary"
                              disabled={!hasTool || controlBusy}
                              onClick={() => onQuickMachineAction(block.x, block.y, block.z, 'fix_maintenance')}
                            >🔧 {tr(lang, '远程修机', 'Remote Fix')}</button>
                          )}
                          {aeAvailable && (
                            <button
                              type="button"
                              class="btn primary"
                              disabled={!hasAeLink || controlBusy}
                              title={hasAeLink ? tr(lang, '通过 ae.craft.v1 下单补货', 'Order via ae.craft.v1') : tr(lang, '需安装 AE 物流联动模块卡', 'Requires AE Link Module Card')}
                              onClick={() => onOpenAeRestockForBlock(`${stripMcFmt(block.displayName)} (${block.x},${block.y},${block.z})`)}
                            >✦ {tr(lang, 'AE 补货', 'AE Restock')}</button>
                          )}
                        </div>
                      )}
                    </>
                  )}
                </div>
              )}
            </div>
          )}
        </div>
      )}

      {tab === 'machines' && (
        <div class="rts-machines-body">
          <div class="row" style="margin-bottom:8px;gap:5px">
            {[
              ['all', tr(lang, '全部', 'All')],
              ['fault', tr(lang, '异常', 'Fault')],
              ['running', tr(lang, '运行中', 'Running')],
              ['multiblock', tr(lang, '多方块', 'Multiblock')]
            ].map(([val, lbl]) => (
              <button
                key={val}
                type="button"
                class={`btn ${machineFilter === val ? 'active' : ''}`}
                style="padding:4px 8px;font-size:0.88rem"
                onClick={() => onChangeFilter(val)}
              >
                {lbl}
              </button>
            ))}
          </div>

          <div class="rts-machine-list">
            {machines.length === 0 && (
              <div class="muted">{tr(lang, '当前视野范围内暂无匹配机器。', 'No matching machines in vision range.')}</div>
            )}
            {machines.map((m) => (
              <button
                key={`${m.x},${m.y},${m.z}`}
                type="button"
                class="rts-machine-item"
                onClick={() => { onFocusMachine(m); setTab('inspect'); }}
              >
                <div class="row" style="justify-content:space-between;width:100%">
                  <span style="font-weight:600;text-align:left;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;max-width:170px">
                    {stripMcFmt(m.displayName)}
                  </span>
                  <span class={`badge ${statusBadgeClass(m.status)}`}>{statusLabel(m.status, lang)}</span>
                </div>
                <div class="row" style="justify-content:space-between;width:100%;font-size:0.85rem;margin-top:3px">
                  <span class="muted" style="font-family:var(--mono)">({m.x}, {m.y}, {m.z})</span>
                  <span class="muted">
                    {m.multiblock ? `${formatBigEu(m.eut)} EU/t` : kindLabel(m.kind, lang)}
                  </span>
                </div>
              </button>
            ))}
          </div>
        </div>
      )}

      {tab === 'markers' && (
        <div class="rts-machines-body">
          <div class="muted" style="font-size:0.88rem;margin-bottom:8px">
            {tr(
              lang,
              '战术标记按存档持久化，并通过 rts.marker.v1 开放给无人机/载具扩展。',
              'Tactical markers persist per world save and are exposed to Vehicle extensions via rts.marker.v1.'
            )}
          </div>
          <div class="rts-machine-list">
            {markers.length === 0 && (
              <div class="muted">
                {tr(
                  lang,
                  '暂无战术标记。在沙盘中右键地图或点击底部按钮即可创建。',
                  'No tactical markers yet. Right-click the map or use the command bar to create one.'
                )}
              </div>
            )}
            {markers.map((mk) => (
              <div key={mk.id} class="rts-machine-item" style="cursor:default">
                <div class="row" style="justify-content:space-between;width:100%">
                  <button
                    type="button"
                    class="btn"
                    style="padding:2px 6px;font-size:0.88rem;text-align:left;border:none;background:transparent"
                    onClick={() => onFocusMarker(mk)}
                  >
                    <span style={`color:${mk.color || '#22d3ee'};margin-right:5px`}>●</span>
                    <strong>{mk.name}</strong>
                  </button>
                  <div class="row" style="gap:4px">
                    {onDispatchDronesToPos && (
                      <button
                        type="button"
                        class="btn"
                        style="padding:2px 6px;font-size:0.85rem;color:var(--cyan)"
                        title={tr(lang, '派遣无人机飞往该标记点上方巡检', 'Dispatch drone(s) to inspect above this marker')}
                        onClick={() => onDispatchDronesToPos(mk.x + 0.5, Math.min(252, mk.y + 3), mk.z + 0.5, mk.name)}
                      >
                        ✈ {tr(lang, '派机', 'Send')}
                      </button>
                    )}
                    <button
                      type="button"
                      class="btn danger"
                      style="padding:2px 6px;font-size:0.85rem"
                      onClick={() => onDeleteMarker(mk.id)}
                    >
                      {tr(lang, '删除', 'Delete')}
                    </button>
                  </div>
                </div>
                <div class="row" style="justify-content:space-between;width:100%;font-size:0.85rem;margin-top:3px">
                  <span class="muted">
                    {markerKindLabel(mk.kind, lang)} · {tr(lang, '维度', 'Dim')} {mk.dim} ({mk.x}, {mk.y}, {mk.z})
                  </span>
                  <span class="muted">{mk.ownerExt === 'rts' ? mk.owner : `ext:${mk.ownerExt}`}</span>
                </div>
              </div>
            ))}
          </div>
        </div>
      )}
    </aside>
  );
}
