import { useEffect, useState } from 'preact/hooks';
import { socket } from '../../core/GridDeckSocket';
import { CraftTarget } from './AeCraftModal';
import { formatExactCount } from './format';

interface AeOrderRecord {
  id: string;
  ts: number;
  player: string;
  requester: string;
  bridgeId: string;
  key: string;
  displayName: string;
  enName?: string;
  iconKey: string;
  stackType: string;
  unit: string;
  amount: number;
  byteTotal: number;
  cpuName: string;
  ignoreMissing: boolean;
  liteMode: boolean;
  status: string;
  message: string;
}

interface Props {
  bridgeId: string;
  canCraft: boolean;
  onReorder: (target: CraftTarget) => void;
  onNotify: (msg: string) => void;
}

function formatTime(ts: number): string {
  try {
    return new Date(ts).toLocaleString('zh-CN', { hour12: false });
  } catch {
    return String(ts);
  }
}

export function AeOrderHistoryPanel({ bridgeId, canCraft, onReorder, onNotify }: Props) {
  const [orders, setOrders] = useState<AeOrderRecord[]>([]);
  const [onlyCurrent, setOnlyCurrent] = useState(true);
  const [loading, setLoading] = useState(false);

  async function refresh() {
    setLoading(true);
    try {
      const res = await socket.request('ext.ae.orders.history', {
        payload: { bridgeId: onlyCurrent ? bridgeId : '', limit: 80 }
      });
      const p = (res.payload || {}) as { orders?: AeOrderRecord[] };
      setOrders(p.orders || []);
    } catch (e) {
      onNotify((e as Error).message);
    } finally {
      setLoading(false);
    }
  }

  useEffect(() => {
    refresh();
  }, [bridgeId, onlyCurrent]);

  return (
    <div class="card">
      <div class="row" style="justify-content:space-between;margin-bottom:12px">
        <div class="row">
          <h3 style="margin:0">持久化下单历史</h3>
          <span class="badge b-info">{orders.length} 条记录</span>
        </div>
        <div class="row">
          <label class="row" style="gap:5px;font-size:0.95rem;cursor:pointer">
            <input
              type="checkbox"
              checked={onlyCurrent}
              onChange={(e) => setOnlyCurrent((e.target as HTMLInputElement).checked)}
            />
            <span>仅当前网络</span>
          </label>
          <button class="btn" disabled={loading} onClick={refresh}>刷新</button>
        </div>
      </div>

      {orders.length === 0 ? (
        <div class="muted" style="text-align:center;padding:30px">暂无下单记录</div>
      ) : (
        <div style="overflow-x:auto">
          <table>
            <thead>
              <tr>
                <th>时间</th>
                <th>产物</th>
                <th>数量</th>
                <th>来源 / 操作者</th>
                <th>CPU</th>
                <th>状态</th>
                <th>操作</th>
              </tr>
            </thead>
            <tbody>
              {orders.map((o) => (
                <tr key={o.id}>
                  <td class="muted" style="font-size:0.88rem;white-space:nowrap">{formatTime(o.ts)}</td>
                  <td>
                    <div class="row" style="gap:6px">
                      {o.iconKey && (
                        <img
                          style="width:20px;height:20px;image-rendering:pixelated"
                          src={`/api/assets/icons?key=${encodeURIComponent(o.iconKey)}`}
                          alt=""
                          onError={(e) => { (e.target as HTMLImageElement).style.display = 'none'; }}
                        />
                      )}
                      <span>{o.displayName || o.key}</span>
                    </div>
                  </td>
                  <td><code>{formatExactCount(o.amount, o.unit || '')}</code></td>
                  <td>
                    <span class="badge">
                      {(() => {
                        const rq = (o.requester || 'web').toLowerCase();
                        if (rq === 'web') return '网页端';
                        if (rq === 'ingame' || rq === 'game') return '游戏内';
                        if (rq === 'ai') return 'AI 助手';
                        if (rq === 'planner') return '计划器';
                        return o.requester || '网页端';
                      })()}
                    </span>{' '}
                    <span class="muted">{o.player}</span>
                  </td>
                  <td>{o.cpuName || '—'}</td>
                  <td>
                    <span class={`badge ${o.status === 'submitted' ? 'b-ok' : 'b-err'}`}>
                      {o.status === 'submitted' ? '已提交' : '失败'}
                    </span>
                    {o.ignoreMissing && <span class="badge b-warn" style="margin-left:4px">忽略缺料</span>}
                  </td>
                  <td>
                    {canCraft && (
                      <button
                        class="btn"
                        onClick={() => onReorder({
                          key: o.key,
                          displayName: o.displayName || o.key,
                          enName: o.enName,
                          iconKey: o.iconKey || '',
                          stackType: o.stackType || 'item',
                          unit: o.unit || '',
                          initialAmount: o.amount
                        })}
                      >
                        再次下单
                      </button>
                    )}
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      )}
    </div>
  );
}
