import { tr } from '../../core/i18n';
import { UiLang } from '../../core/panelRegistry';

export interface ControlGroupMap {
  [slot: number]: Array<{ x: number; y: number; z: number }>;
}

interface RtsCommandBarProps {
  lang?: UiLang;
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
  lang,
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
        <span class="muted" style="font-size:0.85rem;margin-right:4px">{tr(lang, '编队', 'Groups')}</span>
        {[1, 2, 3, 4, 5, 6, 7, 8, 9].map((slot) => {
          const count = (controlGroups[slot] || []).length;
          return (
            <button
              key={slot}
              type="button"
              class={`rts-grp-btn ${count > 0 ? 'has-units' : ''}`}
              title={
                count > 0
                  ? tr(
                      lang,
                      `编队 ${slot} (${count} 台) · 单击选中 / 双击聚焦 / Ctrl+${slot} 覆盖`,
                      `Group ${slot} (${count} units) · Click select / Double-click focus / Ctrl+${slot} overwrite`
                    )
                  : tr(
                      lang,
                      `空编队 ${slot} · Ctrl+${slot} 或右键绑定当前选中`,
                      `Empty Group ${slot} · Ctrl+${slot} or right-click to bind selection`
                    )
              }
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
          {tr(lang, `已选 ${selectedCount} 台`, `${selectedCount} Selected`)}
        </span>
        {selectedCount > 0 && (
          <button type="button" class="btn" style="padding:3px 7px;font-size:0.85rem" onClick={onClearSelection}>
            {tr(lang, '取消', 'Clear')}
          </button>
        )}

        <span class="rts-divider" />

        <button
          type="button"
          class="btn"
          style="padding:4px 9px;font-size:0.88rem"
          disabled={noSel || !hasMallet}
          title={
            hasMallet
              ? tr(lang, '软锤启动选中 GT 机器', 'Enable selected GT machines (Soft Mallet)')
              : tr(lang, '需安装「RTS 软锤控制模块卡」(或管理员关闭模块门禁)', 'Requires RTS Soft Mallet Module Card (or disable module gating as OP)')
          }
          onClick={() => onAction('enable')}
        >
          ▶ {tr(lang, '软锤启动', 'Enable')}
        </button>
        <button
          type="button"
          class="btn danger"
          style="padding:4px 9px;font-size:0.88rem"
          disabled={noSel || !hasMallet}
          title={
            hasMallet
              ? tr(lang, '软锤暂停选中 GT 机器', 'Pause selected GT machines (Soft Mallet)')
              : tr(lang, '需安装「RTS 软锤控制模块卡」(或管理员关闭模块门禁)', 'Requires RTS Soft Mallet Module Card (or disable module gating as OP)')
          }
          onClick={() => onAction('disable')}
        >
          ⏸ {tr(lang, '软锤暂停', 'Pause')}
        </button>

        <span class="rts-divider" />

        <button
          type="button"
          class="btn"
          style="padding:4px 8px;font-size:0.88rem"
          disabled={noSel || !hasTool}
          title={hasTool ? tr(lang, '开启选中机器消音', 'Muffle selected machines') : tr(lang, '需安装「RTS 维护与调校模块卡」', 'Requires RTS Maintenance & Tool Module Card')}
          onClick={() => onAction('muffle_on')}
        >
          🔇 {tr(lang, '消音', 'Muffle')}
        </button>
        <button
          type="button"
          class="btn"
          style="padding:4px 8px;font-size:0.88rem"
          disabled={noSel || !hasTool}
          title={hasTool ? tr(lang, '切换多方块工作模式', 'Cycle multiblock machine mode') : tr(lang, '需安装「RTS 维护与调校模块卡」', 'Requires RTS Maintenance & Tool Module Card')}
          onClick={() => onAction('next_mode')}
        >
          ⚙ {tr(lang, '切模式', 'Mode')}
        </button>
        <button
          type="button"
          class="btn"
          style="padding:4px 8px;font-size:0.88rem"
          disabled={noSel || !hasTool}
          title={hasTool ? tr(lang, '开启多方块批处理模式', 'Enable multiblock batch mode') : tr(lang, '需安装「RTS 维护与调校模块卡」', 'Requires RTS Maintenance & Tool Module Card')}
          onClick={() => onAction('batch_on')}
        >
          📦 {tr(lang, '批处理', 'Batch')}
        </button>
        <button
          type="button"
          class="btn"
          style="padding:4px 8px;font-size:0.88rem"
          disabled={noSel || !hasTool}
          title={hasTool ? tr(lang, '手动触发多方块结构复查', 'Trigger multiblock structure check') : tr(lang, '需安装「RTS 维护与调校模块卡」', 'Requires RTS Maintenance & Tool Module Card')}
          onClick={() => onAction('check_structure')}
        >
          🔍 {tr(lang, '查结构', 'Check Struct')}
        </button>
        {allowRemoteFix && (
          <button
            type="button"
            class="btn primary"
            style="padding:4px 8px;font-size:0.88rem"
            disabled={noSel || !hasTool}
            title={tr(lang, '管理员已授权远程维护修复', 'Remote maintenance fix enabled by OP')}
            onClick={() => onAction('fix_maintenance')}
          >
            🔧 {tr(lang, '远程修机', 'Remote Fix')}
          </button>
        )}

        <span class="rts-divider" />

        {aeAvailable && (
          <button
            type="button"
            class="btn primary"
            style="padding:4px 9px;font-size:0.88rem"
            disabled={!hasAeLink || busy}
            title={
              hasAeLink
                ? tr(lang, '通过 ae.craft.v1 跨扩展查库存并下单补货', 'Query AE storage & order restock via ae.craft.v1')
                : tr(lang, '需安装「RTS 物流联动模块卡」(或管理员关闭模块门禁)', 'Requires RTS AE Logistics Module Card (or disable gating as OP)')
            }
            onClick={onOpenAeRestock}
          >
            ✦ {tr(lang, 'AE 补货', 'AE Restock')}
          </button>
        )}

        <button
          type="button"
          class="btn"
          style="padding:4px 8px;font-size:0.88rem"
          onClick={() => onPlaceMarkerMode('rally')}
          title={tr(lang, '在当前选点插集结点 (VEH-1 可读取)', 'Place rally point at selected block (readable by Vehicles)')}
        >
          🚩 {tr(lang, '集结点', 'Rally')}
        </button>
        <button
          type="button"
          class="btn"
          style="padding:4px 8px;font-size:0.88rem"
          onClick={() => onPlaceMarkerMode('alert')}
          title={tr(lang, '在当前选点插警报/待修标记', 'Place alert / repair marker at selected block')}
        >
          ⚠ {tr(lang, '警报点', 'Alert')}
        </button>
        <button
          type="button"
          class="btn"
          style="padding:4px 8px;font-size:0.88rem"
          onClick={() => onPlaceMarkerMode('zone')}
          title={tr(lang, '围绕当前选点创建战术规划区', 'Create planning zone around selected block')}
        >
          ▢ {tr(lang, '规划区', 'Zone')}
        </button>
      </div>
    </div>
  );
}
