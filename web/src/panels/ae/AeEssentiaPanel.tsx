import { useEffect, useMemo, useState } from 'preact/hooks';
import { socket } from '../../core/GridDeckSocket';
import { PanelProps } from '../../core/panelRegistry';
import { Icon } from '../../shell/icons';
import { formatCompactCount, formatExactCount } from './format';
import { matchesSearch } from './pinyin';

interface AeNetOption {
  bridgeId: string;
  name: string;
}

interface EssentiaEntry {
  key: string;
  tag: string;
  displayName: string;
  localizedName: string;
  enName: string;
  iconKey: string;
  colorHex: string;
  primal: boolean;
  components: string[];
  amount: number;
}

type EssentiaFilter = 'all' | 'primal' | 'compound';

function asRec(v: unknown): Record<string, unknown> {
  return v && typeof v === 'object' ? (v as Record<string, unknown>) : {};
}

function asArr(v: unknown): unknown[] {
  return Array.isArray(v) ? v : [];
}

function asStr(v: unknown, def = ''): string {
  return v === null || v === undefined ? def : String(v);
}

function asNum(v: unknown, def = 0): number {
  if (typeof v === 'number' && Number.isFinite(v)) return v;
  const n = Number(v);
  return Number.isFinite(n) ? n : def;
}

function sanitizeHex(hex: string): string {
  const clean = (hex || '').trim();
  if (/^#[0-9a-fA-F]{6}$/.test(clean)) return clean;
  if (/^[0-9a-fA-F]{6}$/.test(clean)) return `#${clean}`;
  return '#a855f7';
}

function AspectGlyph({ colorHex, tag, iconKey, primal }: { colorHex: string; tag: string; iconKey: string; primal: boolean }) {
  const [imgFailed, setImgFailed] = useState(false);
  const abbr = (tag || '?').slice(0, 2).toUpperCase();

  return (
    <div
      style={`position:relative;width:54px;height:54px;flex-shrink:0;display:flex;align-items:center;justify-content:center;border-radius:50%;background:radial-gradient(circle at 35% 30%, ${colorHex}44, #080e1c 74%);border:2px solid ${colorHex};box-shadow:0 0 14px ${colorHex}55, inset 0 0 10px ${colorHex}33`}
    >
      {/* Subtle geometric alchemical ring */}
      <svg
        width="54"
        height="54"
        viewBox="0 0 54 54"
        style="position:absolute;inset:-2px;pointer-events:none;opacity:0.55"
      >
        {primal ? (
          <polygon points="27,5 47,39 7,39" fill="none" stroke={colorHex} stroke-width="1" />
        ) : (
          <polygon points="27,5 46,16 46,38 27,49 8,38 8,16" fill="none" stroke={colorHex} stroke-width="1" />
        )}
      </svg>
      {iconKey && !imgFailed ? (
        <img
          style="width:30px;height:30px;image-rendering:pixelated;position:relative;z-index:1"
          src={`/api/assets/icons?key=${encodeURIComponent(iconKey)}`}
          alt={tag}
          loading="lazy"
          onError={() => setImgFailed(true)}
        />
      ) : (
        <span
          style={`position:relative;z-index:1;font-family:var(--mono);font-size:15px;font-weight:800;color:${colorHex};text-shadow:0 0 8px ${colorHex}aa`}
        >
          {abbr}
        </span>
      )}
    </div>
  );
}

export default function AeEssentiaPanel({ lang, selectedNetworkId, onSelectNetwork }: PanelProps) {
  const isEn = lang === 'en';
  const [networks, setNetworks] = useState<AeNetOption[]>([]);
  const [bridgeId, setBridgeId] = useState(selectedNetworkId || '');
  const [entries, setEntries] = useState<EssentiaEntry[]>([]);
  const [filter, setFilter] = useState<EssentiaFilter>('all');
  const [query, setQuery] = useState('');
  const [thaumAvailable, setThaumAvailable] = useState(true);
  const [loading, setLoading] = useState(false);
  const [err, setErr] = useState('');

  async function loadNetworks() {
    try {
      const res = await socket.request('ext.ae.networks.list', {}, 6000);
      const p = asRec(res.payload);
      const list: AeNetOption[] = asArr(p.networks).map((n) => {
        const r = asRec(n);
        return { bridgeId: asStr(r.bridgeId), name: asStr(r.name, asStr(r.bridgeId)) };
      }).filter((n) => n.bridgeId);
      setNetworks(list);
      if (list.length > 0) {
        setBridgeId((cur) => {
          if (selectedNetworkId && list.some((n) => n.bridgeId === selectedNetworkId)) return selectedNetworkId;
          if (cur && list.some((n) => n.bridgeId === cur)) return cur;
          return list[0].bridgeId;
        });
      }
    } catch (e) {
      setErr((e as Error).message);
    }
  }

  useEffect(() => {
    loadNetworks();
  }, []);

  useEffect(() => {
    if (selectedNetworkId && networks.some((n) => n.bridgeId === selectedNetworkId)) {
      setBridgeId(selectedNetworkId);
    }
  }, [selectedNetworkId, networks]);

  async function refresh(targetBridge = bridgeId, nextFilter = filter, nextQuery = query, silent = false) {
    if (!targetBridge) return;
    if (!silent) setLoading(true);
    try {
      const res = await socket.request(
        'ext.ae.essentia.list',
        { payload: { bridgeId: targetBridge, query: nextQuery.trim(), filter: nextFilter } },
        7000
      );
      const p = asRec(res.payload);
      if (p.thaumcraftAvailable !== undefined) {
        setThaumAvailable(Boolean(p.thaumcraftAvailable));
      }
      const raw = asArr(p.essentia || p.aspects || p.entries || p.items);
      const list: EssentiaEntry[] = raw.map((item) => {
        const r = asRec(item);
        const tag = asStr(r.tag ?? r.aspectTag, asStr(r.key));
        const components = asArr(r.components).map((c) => String(c)).filter(Boolean);
        return {
          key: asStr(r.key, tag),
          tag,
          displayName: asStr(r.displayName ?? r.localizedName ?? r.name, tag),
          localizedName: asStr(r.localizedName ?? r.displayName, tag),
          enName: asStr(r.enName, tag),
          iconKey: asStr(r.iconKey, ''),
          colorHex: sanitizeHex(asStr(r.colorHex ?? r.color, '#a855f7')),
          primal: Boolean(r.primal ?? r.isPrimal ?? components.length === 0),
          components,
          amount: asNum(r.amount ?? r.count, 0)
        };
      });
      setEntries(list);
      setErr('');
    } catch (e) {
      setErr((e as Error).message);
    } finally {
      if (!silent) setLoading(false);
    }
  }

  useEffect(() => {
    if (!bridgeId) return;
    const t = window.setTimeout(() => refresh(bridgeId, filter, query, false), 120);
    const interval = window.setInterval(() => refresh(bridgeId, filter, query, true), 5000);
    return () => {
      window.clearTimeout(t);
      window.clearInterval(interval);
    };
  }, [bridgeId, filter, query]);

  const filtered = useMemo(() => {
    return entries
      .filter((a) => {
        if (filter === 'primal' && !a.primal) return false;
        if (filter === 'compound' && a.primal) return false;
        if (query.trim()) {
          if (!matchesSearch(query, a.localizedName, a.displayName, a.tag, a.enName, a.components.join(' '))) {
            return false;
          }
        }
        return true;
      })
      .sort((a, b) => b.amount - a.amount);
  }, [entries, filter, query]);

  const totalAmount = useMemo(() => entries.reduce((acc, a) => acc + Math.max(0, a.amount), 0), [entries]);
  const primalCount = useMemo(() => entries.filter((a) => a.primal).length, [entries]);
  const compoundCount = entries.length - primalCount;

  return (
    <div>
      {/* Banner */}
      <div class="gd-page-banner">
        <div>
          <div class="gd-page-title">
            <span class="gd-live-dot" />
            <Icon name="essentia" size={18} />
            <span>{isEn ? 'Thaumic Energistics Essentia Vault' : '神秘能源源质库 (Essentia)'}</span>
          </div>
          <div class="muted" style="font-size:12.5px">
            {isEn
              ? 'Real Thaumcraft 4 Aspect color signatures, Primal / Compound taxonomy, and live AE2 Essentia storage.'
              : '实时读取 Thaumic Energistics 源质网络与 Thaumcraft 4 真实要素 RGB 色环、本源/复合配方分类。'}
          </div>
        </div>
        <div class="row">
          <select
            class="gd-net-select"
            value={bridgeId}
            onChange={(e) => {
              const v = (e.target as HTMLSelectElement).value;
              setBridgeId(v);
              onSelectNetwork?.(v);
            }}
          >
            {networks.length === 0 && <option value="">{isEn ? 'No AE Network' : '暂无 AE 网络'}</option>}
            {networks.map((n) => (
              <option key={n.bridgeId} value={n.bridgeId}>{n.name}</option>
            ))}
          </select>
          <button class="btn primary" disabled={loading || !bridgeId} onClick={() => refresh(bridgeId, filter, query, false)}>
            {loading ? (isEn ? 'Refreshing…' : '刷新中…') : (isEn ? 'Refresh' : '刷新')}
          </button>
        </div>
      </div>

      {!thaumAvailable && (
        <div class="card" style="border-color:var(--amber);color:var(--amber);padding:9px 14px">
          {isEn
            ? 'Thaumcraft Aspect metadata API not detected; showing fallback tags.'
            : '未检测到 Thaumcraft 要素元数据反射接口，当前以基础回退模式展示源质列表。'}
        </div>
      )}
      {err && <div class="card" style="border-color:var(--red);color:var(--red);padding:9px 14px">{err}</div>}

      {/* KPI Strip */}
      <div class="gd-kpi-grid gd-kpi-4" style="margin-bottom:14px">
        <div class="gd-kpi-card">
          <div class="gd-kpi-label">{isEn ? 'Total Essentia' : '源质总量'}</div>
          <div class="gd-kpi-big c-cyan">{formatCompactCount(totalAmount)}</div>
          <div class="muted mono-sm" style="font-size:11.5px;margin-top:4px">{formatExactCount(totalAmount)}</div>
        </div>
        <div class="gd-kpi-card">
          <div class="gd-kpi-label">{isEn ? 'Aspect Types' : '已存储要素种类'}</div>
          <div class="gd-kpi-big">{entries.length}</div>
        </div>
        <div class="gd-kpi-card">
          <div class="gd-kpi-label">{isEn ? 'Primal Aspects' : '本源要素 (Primal)'}</div>
          <div class="gd-kpi-big" style="color:var(--amber)">{primalCount}</div>
        </div>
        <div class="gd-kpi-card">
          <div class="gd-kpi-label">{isEn ? 'Compound Aspects' : '复合要素 (Compound)'}</div>
          <div class="gd-kpi-big" style="color:var(--indigo)">{compoundCount}</div>
        </div>
      </div>

      {/* Filter Toolbar */}
      <div class="card" style="padding:12px 14px">
        <div class="row" style="justify-content:space-between;gap:10px">
          <div class="row" style="gap:6px">
            <button class={`btn btn-xs ${filter === 'all' ? 'active' : ''}`} onClick={() => setFilter('all')}>
              {isEn ? 'All' : '全部'} ({entries.length})
            </button>
            <button class={`btn btn-xs ${filter === 'primal' ? 'active' : ''}`} onClick={() => setFilter('primal')}>
              {isEn ? 'Primal' : '本源要素 Primal'} ({primalCount})
            </button>
            <button class={`btn btn-xs ${filter === 'compound' ? 'active' : ''}`} onClick={() => setFilter('compound')}>
              {isEn ? 'Compound' : '复合要素 Compound'} ({compoundCount})
            </button>
          </div>

          <input
            type="text"
            style="width:240px"
            placeholder={isEn ? 'Search aspect name / tag / component…' : '搜索要素名 / 拉丁标签 / 合成原料…'}
            value={query}
            onInput={(e) => setQuery((e.target as HTMLInputElement).value)}
            onCompositionEnd={(e) => setQuery((e.target as HTMLInputElement).value)}
          />
        </div>
      </div>

      {/* Aspect Card Grid */}
      {filtered.length === 0 ? (
        <div class="card muted" style="text-align:center;padding:42px">
          {loading
            ? (isEn ? 'Loading essentia aspects…' : '正在读取网络源质…')
            : (isEn ? 'No Essentia stored in this AE network matching filters.' : '当前 AE 网络未存储符合筛选条件的源质')}
        </div>
      ) : (
        <div style="display:grid;grid-template-columns:repeat(auto-fill,minmax(240px,1fr));gap:12px">
          {filtered.map((asp) => (
            <div
              key={asp.key}
              class="card"
              style={`margin-bottom:0;padding:13px 14px;border-color:${asp.colorHex}55;background:linear-gradient(155deg, ${asp.colorHex}14 0%, var(--panel) 55%);display:flex;flex-direction:column;gap:10px`}
            >
              <div class="row" style="gap:12px;flex-wrap:nowrap">
                <AspectGlyph colorHex={asp.colorHex} tag={asp.tag} iconKey={asp.iconKey} primal={asp.primal} />
                <div style="flex:1;min-width:0">
                  <div class="row" style="justify-content:space-between;gap:4px;flex-wrap:nowrap">
                    <strong style="font-size:14.5px;white-space:nowrap;overflow:hidden;text-overflow:ellipsis">
                      {asp.localizedName}
                    </strong>
                    <span
                      class="badge"
                      style={`font-size:10px;border-color:${asp.colorHex}66;color:${asp.colorHex};background:${asp.colorHex}18;flex-shrink:0`}
                    >
                      {asp.primal ? (isEn ? 'Primal' : '本源') : (isEn ? 'Compound' : '复合')}
                    </span>
                  </div>
                  <div class="muted mono-sm" style="font-size:11.5px;margin-top:2px">
                    {asp.tag}
                  </div>
                  <div
                    class="mono-sm"
                    style="font-size:18px;font-weight:700;color:var(--text);margin-top:4px"
                    title={formatExactCount(asp.amount)}
                  >
                    {formatCompactCount(asp.amount)}
                    <span class="muted" style="font-size:11px;margin-left:5px">({formatExactCount(asp.amount)})</span>
                  </div>
                </div>
              </div>

              <div class="row" style="justify-content:space-between;padding-top:7px;border-top:1px solid var(--border);font-size:11.5px">
                {asp.components.length > 0 ? (
                  <div class="row" style="gap:4px">
                    <span class="muted">{isEn ? 'Recipe:' : '构成:'}</span>
                    {asp.components.map((c, idx) => (
                      <span key={`${c}-${idx}`} class="badge" style="font-size:10.5px;padding:1px 6px">
                        {c}
                      </span>
                    ))}
                  </div>
                ) : (
                  <span class="muted">{isEn ? 'Primal Element' : '基础本源元素'}</span>
                )}
                <span class="mono-sm muted" style="font-size:10.5px">{asp.colorHex}</span>
              </div>
            </div>
          ))}
        </div>
      )}
    </div>
  );
}
