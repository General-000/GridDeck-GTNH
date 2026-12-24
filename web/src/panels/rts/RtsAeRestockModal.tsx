import { useEffect, useState } from 'preact/hooks';
import { socket } from '../../core/GridDeckSocket';
import { tr } from '../../core/i18n';
import { UiLang } from '../../core/panelRegistry';
import { asArr, asBool, asRec, asStr } from '../../core/parse';

interface RtsAeRestockModalProps {
  lang?: UiLang;
  anchorId: string;
  sourceLabel: string;
  onClose: () => void;
  onOrderSuccess: (msg: string) => void;
}

interface AeNetworkOption {
  bridgeId: string;
  name: string;
  active: boolean;
}

interface AeQueryResult {
  bridgeId?: string;
  found?: boolean;
  count?: number;
  stored?: number;
  craftable?: boolean;
  displayName?: string;
  networks?: AeNetworkOption[];
}

/**
 * Cross-extension AE restock dialog strictly invoking {@code ext.rts.ae.query} &amp; {@code ext.rts.ae.order}
 * (backed by Core ContractBus {@code ae.storage.query.v1} / {@code ae.craft.v1} — zero ext.ae import).
 */
export function RtsAeRestockModal({ lang, anchorId, sourceLabel, onClose, onOrderSuccess }: RtsAeRestockModalProps) {
  const [networks, setNetworks] = useState<AeNetworkOption[]>([]);
  const [bridgeId, setBridgeId] = useState('');
  const [itemKey, setItemKey] = useState('');
  const [amount, setAmount] = useState(16);
  const [ignoreMissing, setIgnoreMissing] = useState(false);
  const [liteMode, setLiteMode] = useState(false);
  const [queryInfo, setQueryInfo] = useState<AeQueryResult | null>(null);
  const [loading, setLoading] = useState(false);
  const [err, setErr] = useState('');

  useEffect(() => {
    void (async () => {
      try {
        const res = await socket.request('ext.rts.ae.query', { payload: { anchorId } }, 4000);
        const p = asRec(res.payload ?? res);
        if (asBool(p.ok) && p.data && typeof p.data === 'object') {
          const d = asRec(p.data);
          const nets = asArr(d.networks) as AeNetworkOption[];
          setNetworks(nets);
          if (nets.length > 0) setBridgeId(nets[0].bridgeId);
        }
      } catch { /* ignore */ }
    })();
  }, [anchorId]);

  async function doQuery() {
    if (!itemKey.trim()) {
      setErr(
        tr(
          lang,
          '请输入物品 Key（例如 item:minecraft:iron_ingot:0 或从 AE 终端复制的 Key）',
          'Enter an item Key (e.g. item:minecraft:iron_ingot:0 or copied from AE Terminal)'
        )
      );
      return;
    }
    setErr('');
    setLoading(true);
    try {
      const res = await socket.request('ext.rts.ae.query', {
        payload: { anchorId, bridgeId, key: itemKey.trim() }
      }, 4000);
      const p = asRec(res.payload ?? res);
      if (!asBool(p.ok)) {
        setErr(asStr(p.message ?? p.code, tr(lang, '查询失败', 'Query failed')));
        setQueryInfo(null);
      } else {
        setQueryInfo(asRec(p.data) as AeQueryResult);
      }
    } catch (e: unknown) {
      setErr(e instanceof Error ? e.message : String(e));
    } finally {
      setLoading(false);
    }
  }

  async function doOrder() {
    if (!itemKey.trim() || amount <= 0) {
      setErr(tr(lang, '请输入有效的物品 Key 与数量', 'Please enter a valid item Key and quantity'));
      return;
    }
    setErr('');
    setLoading(true);
    try {
      const res = await socket.request('ext.rts.ae.order', {
        payload: {
          anchorId,
          bridgeId,
          key: itemKey.trim(),
          amount,
          ignoreMissing,
          liteMode,
          sourceLabel
        }
      }, 27000);
      const p = asRec(res.payload ?? res);
      if (!asBool(p.ok)) {
        setErr(asStr(p.message ?? p.code, tr(lang, '下单失败', 'Order failed')));
      } else {
        onOrderSuccess(
          tr(
            lang,
            `已通过 ae.craft.v1 下单合成 ${itemKey.trim()} × ${amount}`,
            `Ordered ${itemKey.trim()} × ${amount} via ae.craft.v1`
          )
        );
        onClose();
      }
    } catch (e: unknown) {
      setErr(e instanceof Error ? e.message : String(e));
    } finally {
      setLoading(false);
    }
  }

  return (
    <div
      class="ae-modal-backdrop"
      role="dialog"
      aria-modal="true"
      aria-label={tr(lang, '跨扩展 AE 补货下单', 'Cross-Extension AE Restock Order')}
      onClick={onClose}
    >
      <div class="ae-modal" style="max-width:500px" onClick={(e) => e.stopPropagation()}>
        <h3 style="margin-top:0;color:var(--cyan)">
          {tr(lang, '跨扩展 AE 补货下单（ae.craft.v1）', 'Cross-Extension AE Restock (ae.craft.v1)')}
        </h3>
        <div class="muted" style="font-size:0.88rem;margin-bottom:12px">
          {tr(lang, '来源定位', 'Source')}: {sourceLabel || tr(lang, 'RTS 指挥沙盘', 'RTS Sandbox')} ·{' '}
          {tr(lang, '经由 Core 契约总线调用 AE，零扩展硬耦合', 'Invokes AE via Core ContractBus with zero hard coupling')}
        </div>

        {networks.length > 0 && (
          <div class="field">
            <label>{tr(lang, '目标 AE 网络', 'Target AE Network')}</label>
            <select value={bridgeId} onChange={(e) => setBridgeId((e.target as HTMLSelectElement).value)}>
              {networks.map((n) => (
                <option key={n.bridgeId} value={n.bridgeId}>
                  {n.name} ({n.active ? tr(lang, '在线', 'Online') : tr(lang, '离线', 'Offline')})
                </option>
              ))}
            </select>
          </div>
        )}

        <div class="field">
          <label>{tr(lang, '物品 / 流体 Key（如 item:minecraft:diamond_block:0）', 'Item / Fluid Key (e.g. item:minecraft:diamond_block:0)')}</label>
          <div class="row" style="gap:6px">
            <input
              type="text"
              style="flex:1"
              placeholder="item:minecraft:iron_ingot:0"
              value={itemKey}
              onInput={(e) => setItemKey((e.target as HTMLInputElement).value)}
            />
            <button type="button" class="btn" disabled={loading} onClick={doQuery}>
              {tr(lang, '查库存', 'Query Stock')}
            </button>
          </div>
        </div>

        {queryInfo && (
          <div class="rts-note-box" style="margin-bottom:12px">
            <div>
              {tr(lang, '库存', 'Stored')}:{' '}
              <strong>{(queryInfo.count ?? queryInfo.stored ?? 0).toLocaleString()}</strong> ·{' '}
              {tr(lang, '可自动合成', 'Craftable')}:{' '}
              <strong>{queryInfo.craftable ? tr(lang, '是', 'Yes') : tr(lang, '否', 'No')}</strong>
            </div>
            {queryInfo.displayName && <div class="muted" style="font-size:0.88rem">{queryInfo.displayName}</div>}
          </div>
        )}

        <div class="field">
          <label>{tr(lang, '下单数量', 'Quantity')}</label>
          <div class="row" style="gap:6px">
            <input
              type="number"
              min={1}
              max={1000000}
              style="width:120px"
              value={amount}
              onInput={(e) => setAmount(Math.max(1, Number((e.target as HTMLInputElement).value)))}
            />
            {[1, 16, 64, 256].map((n) => (
              <button key={n} type="button" class="btn" style="padding:4px 8px;font-size:0.88rem" onClick={() => setAmount(n)}>
                {n}
              </button>
            ))}
          </div>
        </div>

        <div class="row" style="gap:14px;margin-bottom:12px">
          <label class="rts-check">
            <input type="checkbox" checked={ignoreMissing} onChange={(e) => setIgnoreMissing((e.target as HTMLInputElement).checked)} />
            <span>{tr(lang, '允许缺料继续', 'Ignore missing items')}</span>
          </label>
          <label class="rts-check">
            <input type="checkbox" checked={liteMode} onChange={(e) => setLiteMode((e.target as HTMLInputElement).checked)} />
            <span>{tr(lang, '轻量模式', 'Lite mode')}</span>
          </label>
        </div>

        {err && <div class="rts-err-box" style="margin-bottom:10px">{err}</div>}

        <div class="row" style="justify-content:flex-end">
          <button type="button" class="btn" onClick={onClose}>{tr(lang, '取消', 'Cancel')}</button>
          <button type="button" class="btn primary" disabled={loading} onClick={doOrder}>
            {loading ? tr(lang, '执行中…', 'Ordering…') : tr(lang, '确认下单补货', 'Confirm Order')}
          </button>
        </div>
      </div>
    </div>
  );
}
