import { useEffect, useState } from 'preact/hooks';
import { socket } from '../../core/GridDeckSocket';

interface RtsAeRestockModalProps {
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
export function RtsAeRestockModal({ anchorId, sourceLabel, onClose, onOrderSuccess }: RtsAeRestockModalProps) {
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
        const p = (res.payload || res) as Record<string, unknown>;
        if (p.ok && p.data && typeof p.data === 'object') {
          const d = p.data as Record<string, unknown>;
          const nets = Array.isArray(d.networks) ? (d.networks as AeNetworkOption[]) : [];
          setNetworks(nets);
          if (nets.length > 0) setBridgeId(nets[0].bridgeId);
        }
      } catch { /* ignore */ }
    })();
  }, [anchorId]);

  async function doQuery() {
    if (!itemKey.trim()) {
      setErr('请输入物品 Key（例如 item:minecraft:iron_ingot:0 或从 AE 终端复制的 Key）');
      return;
    }
    setErr('');
    setLoading(true);
    try {
      const res = await socket.request('ext.rts.ae.query', {
        payload: { anchorId, bridgeId, key: itemKey.trim() }
      }, 4000);
      const p = (res.payload || res) as Record<string, unknown>;
      if (!p.ok) {
        setErr(String(p.message || p.code || '查询失败'));
        setQueryInfo(null);
      } else {
        setQueryInfo((p.data || {}) as AeQueryResult);
      }
    } catch (e: unknown) {
      setErr(e instanceof Error ? e.message : String(e));
    } finally {
      setLoading(false);
    }
  }

  async function doOrder() {
    if (!itemKey.trim() || amount <= 0) {
      setErr('请输入有效的物品 Key 与数量');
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
      const p = (res.payload || res) as Record<string, unknown>;
      if (!p.ok) {
        setErr(String(p.message || p.code || '下单失败'));
      } else {
        onOrderSuccess(`已通过 ae.craft.v1 下单合成 ${itemKey.trim()} × ${amount}`);
        onClose();
      }
    } catch (e: unknown) {
      setErr(e instanceof Error ? e.message : String(e));
    } finally {
      setLoading(false);
    }
  }

  return (
    <div class="ae-modal-backdrop" onClick={onClose}>
      <div class="ae-modal" style="max-width:500px" onClick={(e) => e.stopPropagation()}>
        <h3 style="margin-top:0;color:var(--cyan)">跨扩展 AE 补货下单（ae.craft.v1）</h3>
        <div class="muted" style="font-size:12px;margin-bottom:12px">
          来源定位：{sourceLabel || 'RTS 指挥沙盘'} · 经由 Core 契约总线调用 AE，零扩展硬耦合
        </div>

        {networks.length > 0 && (
          <div class="field">
            <label>目标 AE 网络</label>
            <select value={bridgeId} onChange={(e) => setBridgeId((e.target as HTMLSelectElement).value)}>
              {networks.map((n) => (
                <option key={n.bridgeId} value={n.bridgeId}>
                  {n.name} ({n.active ? '在线' : '离线'})
                </option>
              ))}
            </select>
          </div>
        )}

        <div class="field">
          <label>物品 / 流体 Key（如 item:minecraft:diamond_block:0）</label>
          <div class="row" style="gap:6px">
            <input
              type="text"
              style="flex:1"
              placeholder="item:minecraft:iron_ingot:0"
              value={itemKey}
              onInput={(e) => setItemKey((e.target as HTMLInputElement).value)}
            />
            <button class="btn" disabled={loading} onClick={doQuery}>查库存</button>
          </div>
        </div>

        {queryInfo && (
          <div class="rts-note-box" style="margin-bottom:12px">
            <div>库存：<strong>{(queryInfo.count ?? queryInfo.stored ?? 0).toLocaleString()}</strong> · 可自动合成：<strong>{queryInfo.craftable ? '是' : '否'}</strong></div>
            {queryInfo.displayName && <div class="muted" style="font-size:12px">{queryInfo.displayName}</div>}
          </div>
        )}

        <div class="field">
          <label>下单数量</label>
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
              <button key={n} class="btn" style="padding:4px 8px;font-size:12px" onClick={() => setAmount(n)}>
                {n}
              </button>
            ))}
          </div>
        </div>

        <div class="row" style="gap:14px;margin-bottom:12px">
          <label class="rts-check">
            <input type="checkbox" checked={ignoreMissing} onChange={(e) => setIgnoreMissing((e.target as HTMLInputElement).checked)} />
            <span>允许缺料继续 (IGNORE_MISSING)</span>
          </label>
          <label class="rts-check">
            <input type="checkbox" checked={liteMode} onChange={(e) => setLiteMode((e.target as HTMLInputElement).checked)} />
            <span>轻量模式 (LiteMode)</span>
          </label>
        </div>

        {err && <div class="rts-err-box" style="margin-bottom:10px">{err}</div>}

        <div class="row" style="justify-content:flex-end">
          <button class="btn" onClick={onClose}>取消</button>
          <button class="btn primary" disabled={loading} onClick={doOrder}>
            {loading ? '执行中…' : '确认下单补货'}
          </button>
        </div>
      </div>
    </div>
  );
}
