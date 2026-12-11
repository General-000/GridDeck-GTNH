import { useEffect, useState } from 'preact/hooks';
import { socket } from '../../core/GridDeckSocket';
import { formatExactCount } from './format';

export interface CraftTarget {
  key: string;
  displayName: string;
  enName?: string;
  iconKey: string;
  stackType: string;
  unit: string;
  initialAmount?: number;
}

export interface AeCpuInfo {
  index: number;
  name: string;
  busy: boolean;
  suspended: boolean;
  fits: boolean;
  storageBytes: number;
  usedBytes: number;
  coProcessors: number;
  outputName?: string;
  outputEnName?: string;
  outputIconKey?: string;
  outputStackType?: string;
  outputUnit?: string;
  outputAmount?: number;
  remaining: number;
  startCount: number;
  elapsedSec: number;
  sourcePlayer?: string;
}

export interface AeCraftPlanItem {
  key: string;
  displayName: string;
  enName?: string;
  iconKey: string;
  stackType: string;
  unit: string;
  stored: number;
  toCraft: number;
  missing: number;
}

interface AeCraftSimResult {
  simId?: string;
  bridgeId: string;
  targetKey: string;
  displayName: string;
  enName?: string;
  iconKey: string;
  stackType: string;
  unit: string;
  amount: number;
  byteTotal: number;
  simulation: boolean;
  ignoreMissing: boolean;
  liteMode: boolean;
  canSubmit: boolean;
  error?: string;
  compatibleCpus: AeCpuInfo[];
  plan: AeCraftPlanItem[];
}

interface Props {
  bridgeId: string;
  target: CraftTarget;
  supportsIgnoreMissing: boolean;
  onClose: () => void;
  onSubmitted: (msg: string) => void;
}

const QUICK_AMOUNTS = [1, 16, 64, 256, 1000, 10000];

function formatBytes(b: number): string {
  if (b >= 1_048_576) return `${(b / 1_048_576).toFixed(2)} MB`;
  if (b >= 1024) return `${(b / 1024).toFixed(1)} KB`;
  return `${b} B`;
}

export function AeCraftModal({ bridgeId, target, supportsIgnoreMissing, onClose, onSubmitted }: Props) {
  const [amount, setAmount] = useState(Math.max(1, target.initialAmount || 1));
  const [ignoreMissing, setIgnoreMissing] = useState(false);
  const [liteMode, setLiteMode] = useState(false);
  const [sim, setSim] = useState<AeCraftSimResult | null>(null);
  const [selectedCpu, setSelectedCpu] = useState(-1);
  const [calculating, setCalculating] = useState(false);
  const [submitting, setSubmitting] = useState(false);
  const [err, setErr] = useState('');

  async function runSimulate(nextAmount = amount, nextIgnore = ignoreMissing, nextLite = liteMode) {
    const cleanAmt = Math.max(1, Math.min(10_000_000, Math.floor(Number(nextAmount) || 1)));
    setAmount(cleanAmt);
    setCalculating(true);
    setErr('');
    try {
      const res = await socket.request(
        'ext.ae.craft.simulate',
        {
          payload: {
            bridgeId,
            key: target.key,
            amount: cleanAmt,
            ignoreMissing: supportsIgnoreMissing && nextIgnore,
            liteMode: supportsIgnoreMissing && nextLite
          }
        },
        18000
      );
      const data = (res.payload || {}) as AeCraftSimResult;
      setSim(data);
      setSelectedCpu(-1);
      if (data.error) {
        setErr(data.error);
      }
    } catch (e) {
      setErr((e as Error).message);
      setSim(null);
    } finally {
      setCalculating(false);
    }
  }

  async function handleSubmit() {
    if (!sim || !sim.simId || !sim.canSubmit) return;
    setSubmitting(true);
    setErr('');
    try {
      const res = await socket.request(
        'ext.ae.craft.submit',
        {
          payload: {
            bridgeId,
            simId: sim.simId,
            cpuIndex: selectedCpu
          }
        },
        8000
      );
      const p = (res.payload || {}) as { submitted?: boolean; message?: string; cpuName?: string };
      if (p.submitted) {
        onSubmitted(`已下单合成 ${target.displayName} × ${sim.amount}（${p.cpuName || '自动 CPU'}）`);
        onClose();
      } else {
        setErr(p.message || '下单未成功');
      }
    } catch (e) {
      setErr((e as Error).message);
    } finally {
      setSubmitting(false);
    }
  }

  useEffect(() => {
    runSimulate(Math.max(1, target.initialAmount || 1), false, false);
  }, [bridgeId, target.key]);

  const missingLines = (sim?.plan || []).filter((l) => l.missing > 0);
  const iconSrc = target.iconKey ? `/api/assets/icons?key=${encodeURIComponent(target.iconKey)}` : '';

  return (
    <div class="ae-modal-backdrop" onClick={onClose}>
      <div class="ae-modal" onClick={(e) => e.stopPropagation()}>
        <div class="row" style="justify-content:space-between;margin-bottom:12px">
          <div class="row">
            {iconSrc && <img class="ae-icon-img" src={iconSrc} alt={target.displayName} />}
            <div>
              <h3 style="margin:0;color:var(--cyan)">下单合成：{target.displayName}</h3>
              <div class="muted" style="font-size:12px">
                {target.enName && target.enName !== target.displayName ? `${target.enName} · ` : ''}
                <code>{target.key}</code>
              </div>
            </div>
          </div>
          <button class="btn" onClick={onClose}>✕</button>
        </div>

        <div class="row" style="margin-bottom:8px">
          <input
            type="number"
            min={1}
            max={10000000}
            style="width:150px"
            value={amount}
            onInput={(e) => setAmount(Number((e.target as HTMLInputElement).value))}
            onKeyDown={(e) => { if (e.key === 'Enter') runSimulate(); }}
          />
          <button class="btn primary" disabled={calculating} onClick={() => runSimulate()}>
            {calculating ? '计算中…' : '计算合成计划'}
          </button>
          {QUICK_AMOUNTS.map((n) => (
            <button
              key={n}
              class={`btn ${amount === n ? 'active' : ''}`}
              disabled={calculating}
              onClick={() => runSimulate(n, ignoreMissing, liteMode)}
            >
              {n >= 1000 ? `${n / 1000}K` : n}
            </button>
          ))}
        </div>

        {supportsIgnoreMissing && (
          <div class="row" style="margin-bottom:10px;font-size:13px">
            <label class="row" style="gap:5px;cursor:pointer">
              <input
                type="checkbox"
                checked={ignoreMissing}
                onChange={(e) => {
                  const v = (e.target as HTMLInputElement).checked;
                  setIgnoreMissing(v);
                  runSimulate(amount, v, liteMode);
                }}
              />
              <span>忽略缺料下单（IGNORE_MISSING）</span>
            </label>
            <label class="row" style="gap:5px;cursor:pointer;margin-left:10px">
              <input
                type="checkbox"
                checked={liteMode}
                onChange={(e) => {
                  const v = (e.target as HTMLInputElement).checked;
                  setLiteMode(v);
                  runSimulate(amount, ignoreMissing, v);
                }}
              />
              <span>轻量计算模式（LiteMode）</span>
            </label>
          </div>
        )}

        {err && (
          <div class="card" style="border-color:var(--red);background:rgba(248,113,113,0.1);padding:10px 12px;margin-bottom:10px;color:var(--red)">
            {err}
          </div>
        )}

        {sim && (
          <>
            <div class="row" style="justify-content:space-between;margin-bottom:10px">
              <div class="row">
                <span class="badge b-info">所需存储：{formatBytes(sim.byteTotal)}</span>
                {missingLines.length > 0 ? (
                  <span class="badge b-err">缺料 {missingLines.length} 种</span>
                ) : (
                  <span class="badge b-ok">材料充足</span>
                )}
                {sim.simulation && !sim.ignoreMissing && (
                  <span class="badge b-warn">仅模拟（不可直接提交）</span>
                )}
              </div>

              <div class="row">
                <span class="muted">分配 CPU：</span>
                <select
                  value={selectedCpu}
                  onChange={(e) => setSelectedCpu(Number((e.target as HTMLSelectElement).value))}
                >
                  <option value={-1}>自动选择最小空闲兼容 CPU</option>
                  {(sim.compatibleCpus || []).map((c) => (
                    <option key={c.index} value={c.index} disabled={!c.fits}>
                      {c.name} ({formatBytes(c.storageBytes)} · 并行×{c.coProcessors}){c.busy ? ' [忙碌]' : !c.fits ? ' [容量不足]' : ' [可用]'}
                    </option>
                  ))}
                </select>
              </div>
            </div>

            <div class="ae-plan-scroll">
              <table>
                <thead>
                  <tr>
                    <th>物品 / 流体</th>
                    <th style="width:110px">现有使用</th>
                    <th style="width:110px">待合成</th>
                    <th style="width:110px">缺失</th>
                  </tr>
                </thead>
                <tbody>
                  {(sim.plan || []).map((line) => (
                    <tr key={line.key} style={line.missing > 0 ? 'background:rgba(248,113,113,0.09)' : ''}>
                      <td>
                        <div class="row" style="gap:6px">
                          {line.iconKey && (
                            <img
                              style="width:20px;height:20px;image-rendering:pixelated"
                              src={`/api/assets/icons?key=${encodeURIComponent(line.iconKey)}`}
                              alt=""
                              onError={(e) => { (e.target as HTMLImageElement).style.display = 'none'; }}
                            />
                          )}
                          <span>{line.displayName}</span>
                        </div>
                      </td>
                      <td><code>{line.stored > 0 ? formatExactCount(line.stored, line.unit) : '—'}</code></td>
                      <td style="color:var(--cyan)"><code>{line.toCraft > 0 ? formatExactCount(line.toCraft, line.unit) : '—'}</code></td>
                      <td style={line.missing > 0 ? 'color:var(--red);font-weight:700' : 'color:var(--muted)'}>
                        <code>{line.missing > 0 ? formatExactCount(line.missing, line.unit) : '—'}</code>
                      </td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
          </>
        )}

        <div class="row" style="justify-content:flex-end;margin-top:14px">
          <button class="btn" onClick={onClose}>关闭</button>
          <button
            class="btn primary"
            disabled={!sim || !sim.canSubmit || calculating || submitting}
            onClick={handleSubmit}
          >
            {submitting ? '提交中…' : '确认下单'}
          </button>
        </div>
      </div>
    </div>
  );
}
