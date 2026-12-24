import { useEffect, useState } from 'preact/hooks';
import { socket } from '../../core/GridDeckSocket';
import { formatBytes } from '../../core/format';
import { tr } from '../../core/i18n';
import { UiLang } from '../../core/panelRegistry';
import { asArr, asBool, asRec } from '../../core/parse';
import { AeCpuInfo } from './AeCraftModal';
import { formatExactCount } from './format';

interface Props {
  bridgeId: string;
  canControl: boolean;
  lang?: UiLang;
  onNotify: (msg: string) => void;
}

export function AeCpuPanel({ bridgeId, canControl, lang, onNotify }: Props) {
  const [cpus, setCpus] = useState<AeCpuInfo[]>([]);
  const [loading, setLoading] = useState(false);
  const [confirmKey, setConfirmKey] = useState<string | null>(null);

  async function refresh() {
    if (!bridgeId) return;
    setLoading(true);
    try {
      const res = await socket.request('ext.ae.cpu.status', { payload: { bridgeId } });
      const p = asRec(res.payload);
      setCpus(asArr(p.cpus) as AeCpuInfo[]);
    } catch (e) {
      onNotify(e instanceof Error ? e.message : String(e));
    } finally {
      setLoading(false);
    }
  }

  // Ref-counted auto-resubscribing topic strictly while AeCpuPanel is mounted
  useEffect(() => {
    if (!bridgeId) return;
    const topic = `ext.ae:network:${bridgeId}:cpus`;
    void refresh();
    const offTopic = socket.subscribeTopic(topic);
    const offText = socket.onText((msg) => {
      if (msg.type === 'ext.ae.cpu.update' && msg.topic === topic) {
        const p = asRec(msg.payload);
        if (Array.isArray(p.cpus)) setCpus(p.cpus as AeCpuInfo[]);
      }
    });
    return () => {
      offText();
      offTopic();
    };
  }, [bridgeId]);

  useEffect(() => {
    if (!confirmKey) return;
    const t = window.setTimeout(() => setConfirmKey(null), 4000);
    return () => window.clearTimeout(t);
  }, [confirmKey]);

  async function handleSuspend(cpu: AeCpuInfo) {
    const key = `suspend:${cpu.index}`;
    if (confirmKey !== key) {
      setConfirmKey(key);
      return;
    }
    setConfirmKey(null);
    try {
      const res = await socket.request('ext.ae.cpu.suspend', { payload: { bridgeId, cpuIndex: cpu.index } });
      const p = asRec(res.payload);
      const suspended = asBool(p.suspended);
      onNotify(
        suspended
          ? tr(lang, `${cpu.name} 已暂停`, `${cpu.name} suspended`)
          : tr(lang, `${cpu.name} 已恢复运行`, `${cpu.name} resumed`)
      );
      void refresh();
    } catch (e) {
      onNotify(e instanceof Error ? e.message : String(e));
    }
  }

  async function handleCancel(cpu: AeCpuInfo) {
    const key = `cancel:${cpu.index}`;
    if (confirmKey !== key) {
      setConfirmKey(key);
      return;
    }
    setConfirmKey(null);
    try {
      const res = await socket.request('ext.ae.cpu.cancel', { payload: { bridgeId, cpuIndex: cpu.index } });
      const p = asRec(res.payload);
      onNotify(
        asBool(p.cancelled)
          ? tr(lang, `已取消 ${cpu.name} 的合成任务`, `Cancelled crafting job on ${cpu.name}`)
          : tr(lang, `${cpu.name} 当前无任务可取消`, `No active job to cancel on ${cpu.name}`)
      );
      void refresh();
    } catch (e) {
      onNotify(e instanceof Error ? e.message : String(e));
    }
  }

  const busyCount = cpus.filter((c) => c.busy).length;

  return (
    <div class="card">
      <div class="row" style="justify-content:space-between;margin-bottom:12px">
        <div class="row">
          <h3 style="margin:0">{tr(lang, '合成 CPU 实时监控', 'Live Crafting CPUs')}</h3>
          <span class="badge b-info">{tr(lang, `共 ${cpus.length} 个 CPU`, `${cpus.length} CPUs`)}</span>
          <span class={`badge ${busyCount > 0 ? 'b-warn' : 'b-ok'}`}>
            {tr(lang, `忙碌 ${busyCount} / 空闲 ${cpus.length - busyCount}`, `Busy ${busyCount} / Idle ${cpus.length - busyCount}`)}
          </span>
        </div>
        <button type="button" class="btn" disabled={loading} onClick={refresh}>
          {tr(lang, '手动刷新', 'Refresh')}
        </button>
      </div>

      {cpus.length === 0 ? (
        <div class="muted" style="text-align:center;padding:30px">
          {tr(lang, '当前 AE 网络未检测到任何合成 CPU 多方块', 'No Crafting CPU multiblocks detected in this AE network')}
        </div>
      ) : (
        <div class="ae-cpu-grid">
          {cpus.map((cpu) => {
            const pct = cpu.busy && cpu.startCount > 0
              ? Math.max(0, Math.min(100, Math.round(((cpu.startCount - cpu.remaining) / cpu.startCount) * 100)))
              : 0;
            const susConfirm = confirmKey === `suspend:${cpu.index}`;
            const canConfirm = confirmKey === `cancel:${cpu.index}`;
            return (
              <div key={cpu.index} class={`ae-cpu-card ${cpu.busy ? (cpu.suspended ? 'suspended' : 'busy') : ''}`}>
                <div class="row" style="justify-content:space-between;margin-bottom:6px">
                  <strong>{cpu.name}</strong>
                  {cpu.busy ? (
                    cpu.suspended ? (
                      <span class="badge b-warn">{tr(lang, '已暂停', 'Suspended')}</span>
                    ) : (
                      <span class="badge b-info">{tr(lang, `合成中 ${pct}%`, `Crafting ${pct}%`)}</span>
                    )
                  ) : (
                    <span class="badge b-ok">{tr(lang, '空闲', 'Idle')}</span>
                  )}
                </div>

                <div class="muted" style="font-size:0.88rem;margin-bottom:8px">
                  {tr(lang, '存储', 'Storage')} {formatBytes(cpu.storageBytes)}
                  {cpu.busy && cpu.usedBytes > 0 ? tr(lang, ` (已用 ${formatBytes(cpu.usedBytes)})`, ` (Used ${formatBytes(cpu.usedBytes)})`) : ''}
                  {' · '}{tr(lang, '并行处理', 'Co-Proc')} ×{cpu.coProcessors}
                </div>

                {cpu.busy ? (
                  <>
                    <div class="row" style="gap:8px;margin-bottom:8px">
                      {cpu.outputIconKey && (
                        <img
                          class="ae-icon-img"
                          style="width:28px;height:28px"
                          src={`/api/assets/icons?key=${encodeURIComponent(cpu.outputIconKey)}`}
                          alt=""
                          onError={(e) => { (e.target as HTMLImageElement).style.display = 'none'; }}
                        />
                      )}
                      <div style="flex:1;min-width:0">
                        <div style="font-weight:600;white-space:nowrap;overflow:hidden;text-overflow:ellipsis">
                          {cpu.outputName || tr(lang, '正在合成任务', 'Active Crafting Job')}
                        </div>
                        <div class="muted" style="font-size:0.88rem">
                          {tr(lang, '目标', 'Target')} {formatExactCount(cpu.outputAmount || 0, cpu.outputUnit || '')} ·{' '}
                          {tr(lang, '剩余', 'Rem')} {cpu.remaining} ·{' '}
                          {tr(lang, `耗时 ${cpu.elapsedSec} 秒`, `${cpu.elapsedSec}s`)}
                        </div>
                      </div>
                    </div>

                    <div class="ae-progress-track">
                      <div class="ae-progress-fill" style={`width:${pct}%`} />
                    </div>

                    {canControl && (
                      <div class="row" style="justify-content:flex-end;margin-top:10px">
                        <button
                          type="button"
                          class={`btn ${susConfirm ? 'primary' : ''}`}
                          onClick={() => handleSuspend(cpu)}
                        >
                          {susConfirm
                            ? cpu.suspended
                              ? tr(lang, '确认继续?', 'Confirm Resume?')
                              : tr(lang, '确认暂停?', 'Confirm Pause?')
                            : cpu.suspended
                              ? tr(lang, '继续', 'Resume')
                              : tr(lang, '暂停', 'Pause')}
                        </button>
                        <button
                          type="button"
                          class={`btn danger ${canConfirm ? 'active' : ''}`}
                          onClick={() => handleCancel(cpu)}
                        >
                          {canConfirm ? tr(lang, '确认取消任务?', 'Confirm Cancel?') : tr(lang, '取消任务', 'Cancel Job')}
                        </button>
                      </div>
                    )}
                  </>
                ) : (
                  <div class="muted" style="font-size:0.92rem;padding:12px 0">
                    {tr(lang, '待命中，随时可接收远程合成订单', 'Standby — ready for remote crafting orders')}
                  </div>
                )}
              </div>
            );
          })}
        </div>
      )}
    </div>
  );
}
