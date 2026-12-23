import { useState } from 'preact/hooks';
import { RtsBlockInspect, RtsMachineInfo, RtsMarkerInfo } from './RtsBinaryDecoder';

interface RtsInspectDrawerProps {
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

const MAINT_TOOLS: Array<[string, string]> = [
  ['wrench', '扳手'],
  ['screwdriver', '螺丝刀'],
  ['soft_mallet', '软锤'],
  ['hard_hammer', '锻造锤'],
  ['soldering', '电烙铁'],
  ['crowbar', '撬棍']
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

function statusLabel(status: string): string {
  switch (status) {
    case 'running': return '运行中';
    case 'idle': return '空闲';
    case 'warning': return '警告/维护';
    case 'error': return '故障停机';
    case 'disabled': return '已停用';
    case 'pipe': return '管道/线缆';
    default: return status;
  }
}

function kindLabel(kind: string): string {
  switch (kind) {
    case 'multiblock': return 'GT 多方块主控';
    case 'machine': return 'GT 单方块机器';
    case 'hatch': return 'GT 多方块舱口';
    case 'pipe': return 'GT 管道/线缆';
    case 'ae': return 'AE2 网络设备';
    default: return kind;
  }
}

function blockCategoryLabel(cat: string): string {
  switch ((cat || '').toLowerCase()) {
    case 'terrain': return '地形方块';
    case 'building': return '建筑结构';
    case 'machine': return 'GT 机器';
    case 'pipe': return '管道/线缆';
    case 'ae': return 'AE2 设备';
    case 'fluid': return '流体';
    case 'air': return '空气';
    case 'other': return '其他';
    default: return cat;
  }
}

function facingLabel(facing?: string): string {
  switch ((facing || '').toLowerCase()) {
    case 'north': return '北';
    case 'south': return '南';
    case 'east': return '东';
    case 'west': return '西';
    case 'up': return '上';
    case 'down': return '下';
    default: return facing || '—';
  }
}

function markerKindLabel(kind: string): string {
  switch ((kind || '').toLowerCase()) {
    case 'rally': return '集结点';
    case 'alert': return '警报点';
    case 'zone': return '规划区';
    default: return kind;
  }
}

function formatBigEu(raw?: string): string {
  if (!raw || raw === '0') return '0';
  const neg = raw.startsWith('-');
  const digits = neg ? raw.slice(1) : raw;
  if (digits.length <= 6) {
    return (neg ? '-' : '') + digits.replace(/\B(?=(\d{3})+(?!\d))/g, ',');
  }
  const num = Number(digits);
  if (!Number.isFinite(num)) return raw;
  const units = ['', 'K', 'M', 'G', 'T', 'P', 'E'];
  let u = 0;
  let v = num;
  while (v >= 1000 && u < units.length - 1) {
    v /= 1000;
    u++;
  }
  return `${neg ? '-' : ''}${v.toFixed(v >= 100 ? 1 : 2)} ${units[u]}`;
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
    <aside class="rts-right-panel">
      <div class="rts-tabs">
        <button class={`btn ${tab === 'inspect' ? 'active' : ''}`} onClick={() => setTab('inspect')}>
          检视
        </button>
        <button class={`btn ${tab === 'machines' ? 'active' : ''}`} onClick={() => { setTab('machines'); onRefreshMachines(); }}>
          机器 ({machineTotal})
          {faultCount > 0 && <span class="badge b-err" style="margin-left:4px">{faultCount}</span>}
        </button>
        <button class={`btn ${tab === 'markers' ? 'active' : ''}`} onClick={() => setTab('markers')}>
          标记 ({markers.length})
        </button>
      </div>

      {tab === 'inspect' && (
        <div class="rts-inspect-body">
          {inspectLoading && <div class="muted">正在查询服务器方块与机器状态…</div>}
          {inspectError && <div class="rts-err-box">{inspectError}</div>}

          {!inspectLoading && !inspectError && !block && (
            <div class="muted" style="line-height:1.65">
              经典 RTS 操控指南：
              <ul style="padding-left:18px;margin:8px 0">
                <li><strong>左键单击</strong>检视方块；<strong>左键拖框</strong>批量选中机器；<strong>双击</strong>选同类机器</li>
                <li><strong>右键单击</strong>弹出战术指令菜单；<strong>右键拖拽</strong>旋转镜头</li>
                <li><strong>中键拖拽 / 空格+左键 / WASD</strong> 平移镜头；<strong>O</strong> 切正交/透视；<strong>V</strong> 切贴图/简模</li>
                <li><strong>Ctrl+1..9</strong> 绑定编队，按 <strong>1..9</strong> 选中，双击飞抵</li>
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
                    维度 {block.dim} · ({block.x}, {block.y}, {block.z})
                  </div>
                </div>
              </div>

              <div class="rts-kv-list">
                <div><span class="muted">注册名</span><code>{block.regName}:{block.meta}</code></div>
                <div><span class="muted">分类</span><span class="badge b-info">{blockCategoryLabel(block.category)}</span></div>
              </div>

              {block.machine && (
                <div class="rts-machine-box">
                  <div class="row" style="justify-content:space-between;margin-bottom:8px">
                    <span class="badge b-info">{kindLabel(block.machine.kind)}</span>
                    <span class={`badge ${statusBadgeClass(block.machine.status)}`}>
                      {statusLabel(block.machine.status)}
                    </span>
                  </div>

                  {block.machine.kind !== 'pipe' && (
                    <>
                      {block.machine.maxProgress > 0 && (
                        <div style="margin-bottom:10px">
                          <div class="row" style="justify-content:space-between;font-size:0.88rem;margin-bottom:3px">
                            <span class="muted">加工进度</span>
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
                        <div><span class="muted">朝向 / 消音</span><code>{facingLabel(block.machine.facing)} · {block.machine.muffled ? '已消音' : '未消音'}</code></div>
                        <div>
                          <span class="muted">EU 储量</span>
                          <code>{formatBigEu(block.machine.storedEU)} / {formatBigEu(block.machine.euCapacity)} EU</code>
                        </div>
                        {block.machine.multiblock && (
                          <>
                            <div><span class="muted">功率 EU/t</span><code>{formatBigEu(block.machine.eut)} EU/t</code></div>
                            <div>
                              <span class="muted">多方块结构</span>
                              <span class={`badge ${block.machine.structureValid ? 'b-ok' : 'b-warn'}`}>
                                {block.machine.structureValid ? '已成型' : '未成型'}
                              </span>
                            </div>
                            <div>
                              <span class="muted">维护状态</span>
                              <code>{block.machine.repairStatus} / {block.machine.idealStatus} (err={block.machine.errorDisplayId})</code>
                            </div>
                            {block.machine.supportsBatch && (
                              <div><span class="muted">批处理</span><span class={`badge ${block.machine.batchMode ? 'b-ok' : ''}`}>{block.machine.batchMode ? '开启' : '关闭'}</span></div>
                            )}
                            {block.machine.supportsModeSwitch && (
                              <div><span class="muted">工作模式</span><code>模式 #{block.machine.machineMode ?? 0}</code></div>
                            )}
                          </>
                        )}
                        {block.machine.ownerName && (
                          <div>
                            <span class="muted">所有者</span>
                            <span>{block.machine.ownerName}{block.machine.privateAccess ? ' 🔒私有' : ''}</span>
                          </div>
                        )}
                      </div>

                      {/* RTS-2 6-Tool Maintenance Diagnostics */}
                      {block.machine.multiblock && block.machine.hasMaintenanceChecks && (
                        <div class="rts-maint-grid">
                          {MAINT_TOOLS.map(([id, lbl]) => {
                            const missing = (block.machine?.maintMissing || []).includes(id);
                            return (
                              <span key={id} class={`badge ${missing ? 'b-err' : 'b-ok'}`} style="font-size:0.85rem;text-align:center">
                                {missing ? '✕ ' : '✓ '}{lbl}
                              </span>
                            );
                          })}
                        </div>
                      )}

                      {block.machine.recipeMessage && (
                        <div class="rts-note-box">
                          <div class="muted" style="font-size:0.85rem">最近配方检查</div>
                          <div style="font-size:0.92rem;margin-top:2px">{stripMcFmt(block.machine.recipeMessage)}</div>
                        </div>
                      )}

                      {block.machine.shutDownReason && (
                        <div class="rts-err-box" style="margin-top:8px">
                          <div style="font-weight:600;font-size:0.88rem">停机原因</div>
                          <div style="font-size:0.92rem;margin-top:2px">{stripMcFmt(block.machine.shutDownReason)}</div>
                        </div>
                      )}

                      {/* RTS-2 Live Tool Module Controls */}
                      {isControllableGt && (
                        <div class="rts-ctrl-grid">
                          <button
                            class="btn"
                            disabled={!hasMallet || controlBusy}
                            title={hasMallet ? '软锤启动' : '需安装软锤控制模块卡'}
                            onClick={() => onQuickMachineAction(block.x, block.y, block.z, 'enable')}
                          >▶ 启动</button>
                          <button
                            class="btn danger"
                            disabled={!hasMallet || controlBusy}
                            title={hasMallet ? '软锤暂停' : '需安装软锤控制模块卡'}
                            onClick={() => onQuickMachineAction(block.x, block.y, block.z, 'disable')}
                          >⏸ 暂停</button>
                          <button
                            class="btn"
                            disabled={!hasTool || controlBusy}
                            title={hasTool ? '切换消音状态' : '需安装维护与调校模块卡'}
                            onClick={() => onQuickMachineAction(block.x, block.y, block.z, block.machine?.muffled ? 'muffle_off' : 'muffle_on')}
                          >{block.machine.muffled ? '🔊 取消消音' : '🔇 消音'}</button>
                          {block.machine.multiblock && (
                            <button
                              class="btn"
                              disabled={!hasTool || controlBusy}
                              title={hasTool ? '手动复查多方块结构' : '需安装维护与调校模块卡'}
                              onClick={() => onQuickMachineAction(block.x, block.y, block.z, 'check_structure')}
                            >🔍 查结构</button>
                          )}
                          {block.machine.supportsBatch && (
                            <button
                              class="btn"
                              disabled={!hasTool || controlBusy}
                              onClick={() => onQuickMachineAction(block.x, block.y, block.z, block.machine?.batchMode ? 'batch_off' : 'batch_on')}
                            >{block.machine.batchMode ? '关闭批处理' : '开启批处理'}</button>
                          )}
                          {block.machine.supportsModeSwitch && (
                            <button
                              class="btn"
                              disabled={!hasTool || controlBusy}
                              onClick={() => onQuickMachineAction(block.x, block.y, block.z, 'next_mode')}
                            >⚙ 切换模式</button>
                          )}
                          {block.machine.multiblock && allowRemoteFix && (
                            <button
                              class="btn primary"
                              disabled={!hasTool || controlBusy}
                              onClick={() => onQuickMachineAction(block.x, block.y, block.z, 'fix_maintenance')}
                            >🔧 远程修机</button>
                          )}
                          {aeAvailable && (
                            <button
                              class="btn primary"
                              disabled={!hasAeLink || controlBusy}
                              title={hasAeLink ? '通过 ae.craft.v1 下单补货' : '需安装 AE 物流联动模块卡'}
                              onClick={() => onOpenAeRestockForBlock(`${stripMcFmt(block.displayName)} (${block.x},${block.y},${block.z})`)}
                            >✦ AE 补货</button>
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
              ['all', '全部'],
              ['fault', '异常'],
              ['running', '运行中'],
              ['multiblock', '多方块']
            ].map(([val, lbl]) => (
              <button
                key={val}
                class={`btn ${machineFilter === val ? 'active' : ''}`}
                style="padding:4px 8px;font-size:0.88rem"
                onClick={() => onChangeFilter(val)}
              >
                {lbl}
              </button>
            ))}
          </div>

          <div class="rts-machine-list">
            {machines.length === 0 && <div class="muted">当前视野范围内暂无匹配机器。</div>}
            {machines.map((m) => (
              <button
                key={`${m.x},${m.y},${m.z}`}
                class="rts-machine-item"
                onClick={() => { onFocusMachine(m); setTab('inspect'); }}
              >
                <div class="row" style="justify-content:space-between;width:100%">
                  <span style="font-weight:600;text-align:left;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;max-width:170px">
                    {stripMcFmt(m.displayName)}
                  </span>
                  <span class={`badge ${statusBadgeClass(m.status)}`}>{statusLabel(m.status)}</span>
                </div>
                <div class="row" style="justify-content:space-between;width:100%;font-size:0.85rem;margin-top:3px">
                  <span class="muted" style="font-family:var(--mono)">({m.x}, {m.y}, {m.z})</span>
                  <span class="muted">
                    {m.multiblock ? `${formatBigEu(m.eut)} EU/t` : kindLabel(m.kind)}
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
            战术标记按存档持久化，并通过 <code>rts.marker.v1</code> 开放给未来无人机/载具扩展。
          </div>
          <div class="rts-machine-list">
            {markers.length === 0 && <div class="muted">暂无战术标记。在沙盘中右键地图或点击底部按钮即可创建。</div>}
            {markers.map((mk) => (
              <div key={mk.id} class="rts-machine-item" style="cursor:default">
                <div class="row" style="justify-content:space-between;width:100%">
                  <button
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
                        class="btn"
                        style="padding:2px 6px;font-size:0.85rem;color:var(--cyan)"
                        title="派遣无人机飞往该标记点上方巡检"
                        onClick={() => onDispatchDronesToPos(mk.x + 0.5, Math.min(252, mk.y + 3), mk.z + 0.5, mk.name)}
                      >
                        ✈ 派机
                      </button>
                    )}
                    <button class="btn danger" style="padding:2px 6px;font-size:0.85rem" onClick={() => onDeleteMarker(mk.id)}>删除</button>
                  </div>
                </div>
                <div class="row" style="justify-content:space-between;width:100%;font-size:0.85rem;margin-top:3px">
                  <span class="muted">{markerKindLabel(mk.kind)} · 维度 {mk.dim} ({mk.x}, {mk.y}, {mk.z})</span>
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
