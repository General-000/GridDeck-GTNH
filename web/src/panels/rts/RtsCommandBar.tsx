export interface ControlGroupMap {
  [slot: number]: Array<{ x: number; y: number; z: number }>;
}

interface RtsCommandBarProps {
  selectedCount: number;
  controlGroups: ControlGroupMap;
  hasMallet: boolean;
  hasTool: boolean;
  hasAeLink: boolean;
  aeAvailable: boolean;
  allowRemoteFix: boolean;
  busy: boolean;
  onAction: (action: string) => void;
  onOpenAeRestock: () => void;
  onPlaceMarkerMode: (kind: 'rally' | 'alert' | 'zone') => void;
  onClearSelection: () => void;
  onRecallGroup: (slot: number, focus: boolean) => void;
  onBindGroup: (slot: number) => void;
}

/**
 * Classic bottom RTS Tactical Command Bar:
 * - Control Groups 1..9 (Ctrl+1..9 bind, click recall, double-click snap camera)
 * - Plug-in Module-gated GT5U batch factory commands (Soft Mallet / Maintenance & Tool / AE Link)
 * - Tactical marker & zone placement actions
 */
export function RtsCommandBar({
  selectedCount,
  controlGroups,
  hasMallet,
  hasTool,
  hasAeLink,
  aeAvailable,
  allowRemoteFix,
  busy,
  onAction,
  onOpenAeRestock,
  onPlaceMarkerMode,
  onClearSelection,
  onRecallGroup,
  onBindGroup
}: RtsCommandBarProps) {
  const noSel = selectedCount === 0 || busy;

  return (
    <div class="rts-cmdbar card">
      {/* Control Groups 1..9 */}
      <div class="rts-cmd-section">
        <span class="muted" style="font-size:0.85rem;margin-right:4px">编队</span>
        {[1, 2, 3, 4, 5, 6, 7, 8, 9].map((slot) => {
          const count = (controlGroups[slot] || []).length;
          return (
            <button
              key={slot}
              class={`rts-grp-btn ${count > 0 ? 'has-units' : ''}`}
              title={count > 0 ? `编队 ${slot} (${count} 台) · 单击选中 / 双击聚焦 / Ctrl+${slot} 覆盖` : `空编队 ${slot} · Ctrl+${slot} 或右键绑定当前选中`}
              onClick={(e) => {
                if (e.ctrlKey) onBindGroup(slot);
                else onRecallGroup(slot, false);
              }}
              onDblClick={() => onRecallGroup(slot, true)}
              onContextMenu={(e) => { e.preventDefault(); onBindGroup(slot); }}
            >
              <span>{slot}</span>
              {count > 0 && <small>{count}</small>}
            </button>
          );
        })}
      </div>

      {/* Batch Selection Status & Soft Mallet Module */}
      <div class="rts-cmd-section">
        <span class={`badge ${selectedCount > 0 ? 'b-ok' : ''}`}>
          已选 {selectedCount} 台
        </span>
        {selectedCount > 0 && (
          <button class="btn" style="padding:3px 7px;font-size:0.85rem" onClick={onClearSelection}>取消</button>
        )}

        <span class="rts-divider" />

        <button
          class="btn"
          style="padding:4px 9px;font-size:0.88rem"
          disabled={noSel || !hasMallet}
          title={hasMallet ? '软锤启动选中 GT 机器' : '需安装「RTS 软锤控制模块卡」(或管理员关闭模块门禁)'}
          onClick={() => onAction('enable')}
        >
          ▶ 软锤启动
        </button>
        <button
          class="btn danger"
          style="padding:4px 9px;font-size:0.88rem"
          disabled={noSel || !hasMallet}
          title={hasMallet ? '软锤暂停选中 GT 机器' : '需安装「RTS 软锤控制模块卡」(或管理员关闭模块门禁)'}
          onClick={() => onAction('disable')}
        >
          ⏸ 软锤暂停
        </button>

        <span class="rts-divider" />

        <button
          class="btn"
          style="padding:4px 8px;font-size:0.88rem"
          disabled={noSel || !hasTool}
          title={hasTool ? '开启选中机器消音' : '需安装「RTS 维护与调校模块卡」'}
          onClick={() => onAction('muffle_on')}
        >
          🔇 消音
        </button>
        <button
          class="btn"
          style="padding:4px 8px;font-size:0.88rem"
          disabled={noSel || !hasTool}
          title={hasTool ? '切换多方块工作模式' : '需安装「RTS 维护与调校模块卡」'}
          onClick={() => onAction('next_mode')}
        >
          ⚙ 切模式
        </button>
        <button
          class="btn"
          style="padding:4px 8px;font-size:0.88rem"
          disabled={noSel || !hasTool}
          title={hasTool ? '开启多方块批处理模式' : '需安装「RTS 维护与调校模块卡」'}
          onClick={() => onAction('batch_on')}
        >
          📦 批处理
        </button>
        <button
          class="btn"
          style="padding:4px 8px;font-size:0.88rem"
          disabled={noSel || !hasTool}
          title={hasTool ? '手动触发多方块结构复查' : '需安装「RTS 维护与调校模块卡」'}
          onClick={() => onAction('check_structure')}
        >
          🔍 查结构
        </button>
        {allowRemoteFix && (
          <button
            class="btn primary"
            style="padding:4px 8px;font-size:0.88rem"
            disabled={noSel || !hasTool}
            title="管理员已授权远程维护修复"
            onClick={() => onAction('fix_maintenance')}
          >
            🔧 远程修机
          </button>
        )}

        <span class="rts-divider" />

        {aeAvailable && (
          <button
            class="btn primary"
            style="padding:4px 9px;font-size:0.88rem"
            disabled={!hasAeLink || busy}
            title={hasAeLink ? '通过 ae.craft.v1 跨扩展查库存并下单补货' : '需安装「RTS 物流联动模块卡」(或管理员关闭模块门禁)'}
            onClick={onOpenAeRestock}
          >
            ✦ AE 补货
          </button>
        )}

        <button class="btn" style="padding:4px 8px;font-size:0.88rem" onClick={() => onPlaceMarkerMode('rally')} title="在当前选点插集结点 (VEH-1 可读取)">
          🚩 集结点
        </button>
        <button class="btn" style="padding:4px 8px;font-size:0.88rem" onClick={() => onPlaceMarkerMode('alert')} title="在当前选点插警报/待修标记">
          ⚠ 警报点
        </button>
        <button class="btn" style="padding:4px 8px;font-size:0.88rem" onClick={() => onPlaceMarkerMode('zone')} title="围绕当前选点创建战术规划区">
          ▢ 规划区
        </button>
      </div>
    </div>
  );
}
