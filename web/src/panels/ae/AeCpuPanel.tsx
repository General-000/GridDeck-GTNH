import { useEffect, useState } from 'preact/hooks';
import { socket } from '../../core/GridDeckSocket';
import { AeCpuInfo } from './AeCraftModal';
import { formatExactCount } from './format';

interface Props {
  bridgeId: string;
  canControl: boolean;
  onNotify: (msg: string) => void;
}

function formatBytes(b: number): string {
  if (b >= 1_048_576) return `${(b / 1_048_576).toFixed(2)} MB`;
  if (b >= 1024) return `${(b / 1024).toFixed(1)} KB`;
  return `${b} B`;
}

export function AeCpuPanel({ bridgeId, canControl, onNotify }: Props) {
  const [cpus, setCpus] = useState<AeCpuInfo[]>([]);
  const [loading, setLoading] = useState(false);
  const [confirmKey, setConfirmKey] = useState<string | null>(null);

  async function refresh() {
    if (!bridgeId) return;
    setLoading(true);
    try {
      const res = await socket.request('ext.ae.cpu.status', { payload: { bridgeId } });
      const p = (res.payload || {}) as { cpus?: AeCpuInfo[] };
      setCpus(p.cpus || []);
    } catch (e) {
      onNotify((e as Error).message);
    } finally {
      setLoading(false);
    }
  }

  // Subscribe strictly while AeCpuPanel is mounted (zero-subscriber hibernation when user switches away!)
  useEffect(() => {
    if (!bridgeId) return;
    const topic = `ext.ae:network:${bridgeId}:cpus`;
    refresh();
    socket.request('subscribe', { topic }).catch(() => {});
    const off = socket.onText((msg) => {
      if (msg.type === 'ext.ae.cpu.update' && msg.topic === topic) {
        const p = (msg.payload || {}) as { cpus?: AeCpuInfo[] };
        if (p.cpus) setCpus(p.cpus);
      }
    });
    return () => {
      off();
      socket.request('unsubscribe', { topic }).catch(() => {});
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
      const p = (res.payload || {}) as { suspended?: boolean };
      onNotify(`${cpu.name} 已${p.suspended ? '暂停' : '恢复运行'}`);
      refresh();
    } catch (e) {
      onNotify((e as Error).message);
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
      const p = (res.payload || {}) as { cancelled?: boolean };
      onNotify(p.cancelled ? `已取消 ${cpu.name} 的合成任务` : `${cpu.name} 当前无任务可取消`);
      refresh();
    } catch (e) {
      onNotify((e as Error).message);
    }
  }

  const busyCount = cpus.filter((c) => c.busy).length;

  return (
    <div class="card">
      <div class="row" style="justify-content:space-between;margin-bottom:12px">
        <div class="row">
          <h3 style="margin:0">合成 CPU 实时监控</h3>
          <span class="badge b-info">共 {cpus.length} 个 CPU</span>
          <span class={`badge ${busyCount > 0 ? 'b-warn' : 'b-ok'}`}>忙碌 {busyCount} / 空闲 {cpus.length - busyCount}</span>
        </div>
        <button class="btn" disabled={loading} onClick={refresh}>手动刷新</button>
      </div>

      {cpus.length === 0 ? (
        <div class="muted" style="text-align:center;padding:30px">当前 AE 网络未检测到任何合成 CPU 多方块</div>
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
                    cpu.suspended ? <span class="badge b-warn">已暂停</span> : <span class="badge b-info">合成中 {pct}%</span>
                  ) : (
                    <span class="badge b-ok">空闲</span>
                  )}
                </div>

                <div class="muted" style="font-size:0.88rem;margin-bottom:8px">
                  存储 {formatBytes(cpu.storageBytes)}
                  {cpu.busy && cpu.usedBytes > 0 ? ` (已用 ${formatBytes(cpu.usedBytes)})` : ''}
                  {' · '}并行处理 ×{cpu.coProcessors}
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
                          {cpu.outputName || '正在合成任务'}
                        </div>
                        <div class="muted" style="font-size:0.88rem">
                          目标 {formatExactCount(cpu.outputAmount || 0, cpu.outputUnit || '')} · 剩余 {cpu.remaining} · 耗时 {cpu.elapsedSec} 秒
                        </div>
                      </div>
                    </div>

                    <div class="ae-progress-track">
                      <div class="ae-progress-fill" style={`width:${pct}%`} />
                    </div>

                    {canControl && (
                      <div class="row" style="justify-content:flex-end;margin-top:10px">
                        <button
                          class={`btn ${susConfirm ? 'primary' : ''}`}
                          onClick={() => handleSuspend(cpu)}
                        >
                          {susConfirm ? (cpu.suspended ? '确认继续?' : '确认暂停?') : (cpu.suspended ? '继续' : '暂停')}
                        </button>
                        <button
                          class={`btn danger ${canConfirm ? 'active' : ''}`}
                          onClick={() => handleCancel(cpu)}
                        >
                          {canConfirm ? '确认取消任务?' : '取消任务'}
                        </button>
                      </div>
                    )}
                  </>
                ) : (
                  <div class="muted" style="font-size:0.92rem;padding:12px 0">待命中，随时可接收远程合成订单</div>
                )}
              </div>
            );
          })}
        </div>
      )}
    </div>
  );
}
