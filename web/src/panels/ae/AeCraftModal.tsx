import { useEffect, useState } from 'preact/hooks';
import { GameIcon } from '../../components/GameIcon';
import { socket } from '../../core/GridDeckSocket';
import { formatBytes } from '../../core/format';
import { tr } from '../../core/i18n';
import { UiLang } from '../../core/panelRegistry';
import { asBool, asRec, asStr } from '../../core/parse';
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
  lang?: UiLang;
  onClose: () => void;
  onSubmitted: (msg: string) => void;
}

const QUICK_AMOUNTS = [1, 16, 64, 256, 1000, 10000];

export function AeCraftModal({ bridgeId, target, supportsIgnoreMissing, lang, onClose, onSubmitted }: Props) {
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
      const data = asRec(res.payload) as unknown as AeCraftSimResult;
      setSim(data);
      setSelectedCpu(-1);
      if (data.error) {
        setErr(data.error);
      }
    } catch (e) {
      setErr(e instanceof Error ? e.message : String(e));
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
      const p = asRec(res.payload);
      if (asBool(p.submitted)) {
        const cpuLabel = asStr(p.cpuName, tr(lang, '自动 CPU', 'Auto CPU'));
        onSubmitted(
          tr(
            lang,
            `已下单合成 ${target.displayName} × ${sim.amount}（${cpuLabel}）`,
            `Submitted craft order: ${target.displayName} × ${sim.amount} (${cpuLabel})`
          )
        );
        onClose();
      } else {
        setErr(asStr(p.message, tr(lang, '下单未成功', 'Order submission failed')));
      }
    } catch (e) {
      setErr(e instanceof Error ? e.message : String(e));
    } finally {
      setSubmitting(false);
    }
  }

  useEffect(() => {
    void runSimulate(Math.max(1, target.initialAmount || 1), false, false);
  }, [bridgeId, target.key]);

  const missingLines = (sim?.plan || []).filter((l) => l.missing > 0);

  return (
    <div
      class="ae-modal-backdrop"
      role="dialog"
      aria-modal="true"
      aria-label={tr(lang, `下单合成：${target.displayName}`, `Craft Order: ${target.displayName}`)}
      onClick={onClose}
    >
      <div class="ae-modal" onClick={(e) => e.stopPropagation()}>
        <div class="row" style="justify-content:space-between;margin-bottom:12px">
          <div class="row">
            <GameIcon iconKey={target.iconKey} label={target.displayName} size={36} isFluid={target.stackType === 'fluid'} />
            <div>
              <h3 style="margin:0;color:var(--cyan)">
                {tr(lang, '下单合成：', 'Craft Order: ')}{target.displayName}
              </h3>
              <div class="muted" style="font-size:0.88rem">
                {target.enName && target.enName !== target.displayName ? `${target.enName} · ` : ''}
                <code>{target.key}</code>
              </div>
            </div>
          </div>
          <button type="button" class="btn" aria-label={tr(lang, '关闭', 'Close')} onClick={onClose}>✕</button>
        </div>

        <div class="row" style="margin-bottom:8px">
          <input
            type="number"
            min={1}
            max={10000000}
            style="width:150px"
            value={amount}
            onInput={(e) => setAmount(Number((e.target as HTMLInputElement).value))}
            onKeyDown={(e) => { if (e.key === 'Enter') void runSimulate(); }}
          />
          <button type="button" class="btn primary" disabled={calculating} onClick={() => void runSimulate()}>
            {calculating ? tr(lang, '计算中…', 'Simulating…') : tr(lang, '计算合成计划', 'Simulate Plan')}
          </button>
          {QUICK_AMOUNTS.map((n) => (
            <button
              key={n}
              type="button"
              class={`btn ${amount === n ? 'active' : ''}`}
              disabled={calculating}
              onClick={() => void runSimulate(n, ignoreMissing, liteMode)}
            >
              {n >= 1000 ? `${n / 1000}K` : n}
            </button>
          ))}
        </div>

        {supportsIgnoreMissing && (
          <div class="row" style="margin-bottom:10px;font-size:0.95rem">
            <label class="row" style="gap:5px;cursor:pointer">
              <input
                type="checkbox"
                checked={ignoreMissing}
                onChange={(e) => {
                  const v = (e.target as HTMLInputElement).checked;
                  setIgnoreMissing(v);
                  void runSimulate(amount, v, liteMode);
                }}
              />
              <span>{tr(lang, '忽略缺料下单', 'Allow missing items')}</span>
            </label>
            <label class="row" style="gap:5px;cursor:pointer;margin-left:10px">
              <input
                type="checkbox"
                checked={liteMode}
                onChange={(e) => {
                  const v = (e.target as HTMLInputElement).checked;
                  setLiteMode(v);
                  void runSimulate(amount, ignoreMissing, v);
                }}
              />
              <span>{tr(lang, '轻量计算模式', 'Lite calculation mode')}</span>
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
                <span class="badge b-info">{tr(lang, '所需存储：', 'Bytes: ')}{formatBytes(sim.byteTotal)}</span>
                {missingLines.length > 0 ? (
                  <span class="badge b-err">{tr(lang, `缺料 ${missingLines.length} 种`, `${missingLines.length} Missing`)}</span>
                ) : (
                  <span class="badge b-ok">{tr(lang, '材料充足', 'Materials Ready')}</span>
                )}
                {sim.simulation && !sim.ignoreMissing && (
                  <span class="badge b-warn">{tr(lang, '仅模拟（不可直接提交）', 'Simulation Only')}</span>
                )}
              </div>

              <div class="row">
                <span class="muted">{tr(lang, '分配 CPU：', 'CPU:')}</span>
                <select
                  value={selectedCpu}
                  onChange={(e) => setSelectedCpu(Number((e.target as HTMLSelectElement).value))}
                >
                  <option value={-1}>{tr(lang, '自动选择最小空闲兼容 CPU', 'Auto-select smallest idle CPU')}</option>
                  {(sim.compatibleCpus || []).map((c) => (
                    <option key={c.index} value={c.index} disabled={!c.fits}>
                      {c.name} ({formatBytes(c.storageBytes)} · {tr(lang, '并行', 'Co-Proc')}×{c.coProcessors})
                      {c.busy
                        ? tr(lang, ' [忙碌]', ' [Busy]')
                        : !c.fits
                          ? tr(lang, ' [容量不足]', ' [Too Small]')
                          : tr(lang, ' [可用]', ' [Ready]')}
                    </option>
                  ))}
                </select>
              </div>
            </div>

            <div class="ae-plan-scroll">
              <table>
                <thead>
                  <tr>
                    <th>{tr(lang, '物品 / 流体', 'Item / Fluid')}</th>
                    <th style="width:110px">{tr(lang, '现有使用', 'Stored')}</th>
                    <th style="width:110px">{tr(lang, '待合成', 'To Craft')}</th>
                    <th style="width:110px">{tr(lang, '缺失', 'Missing')}</th>
                  </tr>
                </thead>
                <tbody>
                  {(sim.plan || []).map((line) => (
                    <tr key={line.key} style={line.missing > 0 ? 'background:rgba(248,113,113,0.09)' : ''}>
                      <td>
                        <div class="row" style="gap:6px">
                          <GameIcon iconKey={line.iconKey} label={line.displayName} size={20} isFluid={line.stackType === 'fluid'} />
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
          <button type="button" class="btn" onClick={onClose}>{tr(lang, '关闭', 'Close')}</button>
          <button
            type="button"
            class="btn primary"
            disabled={!sim || !sim.canSubmit || calculating || submitting}
            onClick={handleSubmit}
          >
            {submitting ? tr(lang, '提交中…', 'Submitting…') : tr(lang, '确认下单', 'Start Craft')}
          </button>
        </div>
      </div>
    </div>
  );
}
