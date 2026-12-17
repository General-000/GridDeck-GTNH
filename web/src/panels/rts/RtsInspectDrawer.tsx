import { useState } from 'preact/hooks';
import { RtsBlockInspect, RtsMachineInfo } from './RtsBinaryDecoder';

interface RtsInspectDrawerProps {
  block: RtsBlockInspect | null;
  inspectLoading: boolean;
  inspectError: string | null;
  machines: RtsMachineInfo[];
  machineTotal: number;
  faultCount: number;
  machineFilter: string;
  onChangeFilter: (f: string) => void;
  onFocusMachine: (m: RtsMachineInfo) => void;
  onRefreshMachines: () => void;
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

function stripMcFmt(s?: string): string {
  return s ? s.replace(/§[0-9a-fk-or]/gi, '') : '';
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
  onChangeFilter,
  onFocusMachine,
  onRefreshMachines
}: RtsInspectDrawerProps) {
  const [tab, setTab] = useState<'inspect' | 'machines'>('inspect');

  return (
    <aside class="rts-right-panel">
      <div class="rts-tabs">
        <button class={`btn ${tab === 'inspect' ? 'active' : ''}`} onClick={() => setTab('inspect')}>
          方块检视
        </button>
        <button class={`btn ${tab === 'machines' ? 'active' : ''}`} onClick={() => { setTab('machines'); onRefreshMachines(); }}>
          机器列表 ({machineTotal})
          {faultCount > 0 && <span class="badge b-err" style="margin-left:5px">{faultCount}</span>}
        </button>
      </div>

      {tab === 'inspect' ? (
        <div class="rts-inspect-body">
          {inspectLoading && <div class="muted">正在查询服务器方块与机器状态…</div>}
          {inspectError && <div class="rts-err-box">{inspectError}</div>}

          {!inspectLoading && !inspectError && !block && (
            <div class="muted" style="line-height:1.65">
              点击左侧 3D 沙盘中的任意方块或机器即可检视其只读详情：
              <ul style="padding-left:18px;margin:8px 0">
                <li>支持 GT5U 单机、多方块主控、扩展功率主控（lEUt）、舱口与管道</li>
                <li>实时展示中文名称、32×32 图标、EU 储量、进度、维护与停机原因</li>
                <li>点击「机器列表」可快速筛选异常机器并一键飞抵定位</li>
              </ul>
            </div>
          )}

          {block && (
            <div class="rts-block-card">
              <div class="row" style="align-items:flex-start;gap:10px">
                <IconThumb key={block.iconKey || block.regName} iconKey={block.iconKey} label={stripMcFmt(block.displayName)} />
                <div style="flex:1;min-width:0">
                  <div style="font-weight:700;font-size:15px;word-break:break-word">{stripMcFmt(block.displayName)}</div>
                  {block.enName && block.enName !== block.displayName && (
                    <div class="muted" style="font-size:12px">{stripMcFmt(block.enName)}</div>
                  )}
                  <div class="muted" style="font-family:var(--mono);font-size:11.5px;margin-top:3px">
                    D{block.dim} · ({block.x}, {block.y}, {block.z})
                  </div>
                </div>
              </div>

              <div class="rts-kv-list">
                <div><span class="muted">注册名</span><code>{block.regName}:{block.meta}</code></div>
                <div><span class="muted">分类</span><span class="badge b-info">{block.category}</span></div>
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
                          <div class="row" style="justify-content:space-between;font-size:12px;margin-bottom:3px">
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
                        <div><span class="muted">朝向</span><code>{block.machine.facing}</code></div>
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
                          </>
                        )}
                        {block.machine.ownerName && (
                          <div><span class="muted">所有者</span><span>{block.machine.ownerName}</span></div>
                        )}
                      </div>

                      {block.machine.recipeMessage && (
                        <div class="rts-note-box">
                          <div class="muted" style="font-size:11.5px">最近配方检查</div>
                          <div style="font-size:12.5px;margin-top:2px">{stripMcFmt(block.machine.recipeMessage)}</div>
                        </div>
                      )}

                      {block.machine.shutDownReason && (
                        <div class="rts-err-box" style="margin-top:8px">
                          <div style="font-weight:600;font-size:12px">停机原因</div>
                          <div style="font-size:12.5px;margin-top:2px">{stripMcFmt(block.machine.shutDownReason)}</div>
                        </div>
                      )}

                      <div class="rts-future-slot">
                        <button class="btn" disabled style="width:100%">远程启停 / 控制（RTS-2 开放）</button>
                      </div>
                    </>
                  )}
                </div>
              )}
            </div>
          )}
        </div>
      ) : (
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
                style="padding:4px 8px;font-size:12px"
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
                <div class="row" style="justify-content:space-between;width:100%;font-size:11.5px;margin-top:3px">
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
    </aside>
  );
}
