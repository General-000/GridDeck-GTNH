import { useEffect, useState } from 'preact/hooks';
import { socket } from '../../core/GridDeckSocket';
import { formatDateTime } from '../../core/format';
import { tr } from '../../core/i18n';
import { UiLang } from '../../core/panelRegistry';
import { asArr, asRec } from '../../core/parse';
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
  lang?: UiLang;
  onReorder: (target: CraftTarget) => void;
  onNotify: (msg: string) => void;
}

export function AeOrderHistoryPanel({ bridgeId, canCraft, lang, onReorder, onNotify }: Props) {
  const [orders, setOrders] = useState<AeOrderRecord[]>([]);
  const [onlyCurrent, setOnlyCurrent] = useState(true);
  const [loading, setLoading] = useState(false);

  async function refresh() {
    setLoading(true);
    try {
      const res = await socket.request('ext.ae.orders.history', {
        payload: { bridgeId: onlyCurrent ? bridgeId : '', limit: 80 }
      });
      const p = asRec(res.payload);
      setOrders(asArr(p.orders) as AeOrderRecord[]);
    } catch (e) {
      onNotify(e instanceof Error ? e.message : String(e));
    } finally {
      setLoading(false);
    }
  }

  useEffect(() => {
    void refresh();
  }, [bridgeId, onlyCurrent]);

  return (
    <div class="card">
      <div class="row" style="justify-content:space-between;margin-bottom:12px">
        <div class="row">
          <h3 style="margin:0">{tr(lang, '持久化下单历史', 'Order History')}</h3>
          <span class="badge b-info">{tr(lang, `${orders.length} 条记录`, `${orders.length} records`)}</span>
        </div>
        <div class="row">
          <label class="row" style="gap:5px;font-size:0.95rem;cursor:pointer">
            <input
              type="checkbox"
              checked={onlyCurrent}
              onChange={(e) => setOnlyCurrent((e.target as HTMLInputElement).checked)}
            />
            <span>{tr(lang, '仅当前网络', 'Current Network Only')}</span>
          </label>
          <button type="button" class="btn" disabled={loading} onClick={refresh}>
            {tr(lang, '刷新', 'Refresh')}
          </button>
        </div>
      </div>

      {orders.length === 0 ? (
        <div class="muted" style="text-align:center;padding:30px">{tr(lang, '暂无下单记录', 'No order history yet')}</div>
      ) : (
        <div style="overflow-x:auto">
          <table>
            <thead>
              <tr>
                <th>{tr(lang, '时间', 'Time')}</th>
                <th>{tr(lang, '产物', 'Output')}</th>
                <th>{tr(lang, '数量', 'Amount')}</th>
                <th>{tr(lang, '来源 / 操作者', 'Source / Player')}</th>
                <th>CPU</th>
                <th>{tr(lang, '状态', 'Status')}</th>
                <th>{tr(lang, '操作', 'Action')}</th>
              </tr>
            </thead>
            <tbody>
              {orders.map((o) => (
                <tr key={o.id}>
                  <td class="muted mono-sm" style="font-size:0.88rem;white-space:nowrap">{formatDateTime(o.ts)}</td>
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
                        if (rq === 'web') return tr(lang, '网页端', 'Web');
                        if (rq === 'ingame' || rq === 'game') return tr(lang, '游戏内', 'In-Game');
                        if (rq === 'ai') return tr(lang, 'AI 助手', 'AI');
                        if (rq === 'planner') return tr(lang, '计划器', 'Planner');
                        return o.requester || tr(lang, '网页端', 'Web');
                      })()}
                    </span>{' '}
                    <span class="muted">{o.player}</span>
                  </td>
                  <td>{o.cpuName || '—'}</td>
                  <td>
                    <span class={`badge ${o.status === 'submitted' ? 'b-ok' : 'b-err'}`}>
                      {o.status === 'submitted' ? tr(lang, '已提交', 'Submitted') : tr(lang, '失败', 'Failed')}
                    </span>
                    {o.ignoreMissing && (
                      <span class="badge b-warn" style="margin-left:4px">{tr(lang, '忽略缺料', 'Ignore Missing')}</span>
                    )}
                  </td>
                  <td>
                    {canCraft && (
                      <button
                        type="button"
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
                        {tr(lang, '再次下单', 'Reorder')}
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
