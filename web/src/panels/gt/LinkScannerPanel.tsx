import { useEffect, useMemo, useState } from 'preact/hooks';
import { socket } from '../../core/GridDeckSocket';
import { labelNetStatus } from '../../core/i18n';
import { PanelProps } from '../../core/panelRegistry';
import { Icon } from '../../shell/icons';
import { matchesSearch } from '../ae/pinyin';

type ScannerCategory = 'all' | 'gt_machine' | 'lsc' | 'ae_node' | 'other';

interface ScannerBookmark {
  id: string;
  alias: string;
  blockName: string;
  category: Exclude<ScannerCategory, 'all'>;
  dim: number;
  x: number;
  y: number;
  z: number;
  owner: string;
  loaded: boolean;
  active: boolean;
  statusText: string;
  createdAt: number;
}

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

function normalizeCategory(raw: string): Exclude<ScannerCategory, 'all'> {
  const s = (raw || '').toLowerCase();
  if (s === 'lsc' || s.includes('capacitor') || s.includes('power')) return 'lsc';
  if (s === 'gt_machine' || s === 'gt' || s.includes('machine')) return 'gt_machine';
  if (s === 'ae_node' || s === 'ae' || s.includes('controller') || s.includes('interface')) return 'ae_node';
  return 'other';
}

function parseBookmarks(payload: unknown): ScannerBookmark[] {
  const p = asRec(payload);
  const raw = asArr(p.bookmarks || p.entries || p.items || p.list || payload);
  return raw.map((it, idx) => {
    const r = asRec(it);
    return {
      id: asStr(r.id, `bm-${idx}`),
      alias: asStr(r.label ?? r.alias ?? r.name, asStr(r.blockName, 'Waypoint')),
      blockName: asStr(r.blockName ?? r.block ?? r.displayName, ''),
      category: normalizeCategory(asStr(r.category, 'other')),
      dim: asNum(r.dim ?? r.dimension, 0),
      x: asNum(r.x, 0),
      y: asNum(r.y, 0),
      z: asNum(r.z, 0),
      owner: asStr(r.owner ?? r.createdBy ?? r.player, ''),
      loaded: Boolean(r.loaded ?? r.chunkLoaded ?? false),
      active: Boolean(r.active ?? r.running ?? false),
      statusText: asStr(r.statusText ?? r.status, ''),
      createdAt: asNum(r.createdAt ?? r.ts, 0)
    };
  });
}

const CAT_META: Array<{ id: ScannerCategory; zh: string; en: string }> = [
  { id: 'all', zh: '全部', en: 'All' },
  { id: 'gt_machine', zh: 'GT 机器', en: 'GT Machines' },
  { id: 'lsc', zh: 'LSC 电容', en: 'LSC Power' },
  { id: 'ae_node', zh: 'AE 节点', en: 'AE Nodes' },
  { id: 'other', zh: '其他', en: 'Other' }
];

export default function LinkScannerPanel({ hello, lang, browsingMode, onFocusInRts }: PanelProps) {
  const isEn = lang === 'en';
  const isOp = Boolean(hello?.user?.op);
  const isGuest = hello?.user?.role === 'GUEST';
  const canEdit = !isGuest && !browsingMode;

  const [bookmarks, setBookmarks] = useState<ScannerBookmark[]>([]);
  const [category, setCategory] = useState<ScannerCategory>('all');
  const [query, setQuery] = useState('');
  const [loading, setLoading] = useState(false);
  const [notice, setNotice] = useState('');
  const [err, setErr] = useState('');

  // Inline manual add form
  const [showAdd, setShowAdd] = useState(false);
  const [addDim, setAddDim] = useState(0);
  const [addX, setAddX] = useState(0);
  const [addY, setAddY] = useState(64);
  const [addZ, setAddZ] = useState(0);
  const [addAlias, setAddAlias] = useState('');
  const [addCategory, setAddCategory] = useState<Exclude<ScannerCategory, 'all'>>('gt_machine');
  const [submittingAdd, setSubmittingAdd] = useState(false);

  // Inline rename
  const [renamingId, setRenamingId] = useState<string | null>(null);
  const [renameText, setRenameText] = useState('');

  // Confirm delete
  const [confirmDelId, setConfirmDelId] = useState<string | null>(null);

  async function refresh() {
    setLoading(true);
    try {
      const res = await socket.request('ext.gt.scanner.list', { payload: {} }, 6000);
      setBookmarks(parseBookmarks(res.payload));
      setErr('');
    } catch (e) {
      setErr((e as Error).message);
    } finally {
      setLoading(false);
    }
  }

  useEffect(() => {
    refresh();
  }, []);

  useEffect(() => {
    if (!confirmDelId) return;
    const t = window.setTimeout(() => setConfirmDelId(null), 4000);
    return () => window.clearTimeout(t);
  }, [confirmDelId]);

  const filtered = useMemo(() => {
    return bookmarks.filter((b) => {
      if (category !== 'all' && b.category !== category) return false;
      if (query.trim()) {
        const coord = `${b.dim} ${b.x} ${b.y} ${b.z}`;
        if (!matchesSearch(query, b.alias, b.blockName, b.owner, coord)) return false;
      }
      return true;
    });
  }, [bookmarks, category, query]);

  async function handleAdd(e: Event) {
    e.preventDefault();
    if (!canEdit) return;
    const alias = addAlias.trim();
    if (!alias) {
      setNotice(isEn ? 'Alias is required' : '请填写坐标点别名');
      return;
    }
    setSubmittingAdd(true);
    try {
      await socket.request(
        'ext.gt.scanner.add',
        {
          payload: {
            dim: Math.trunc(addDim),
            x: Math.trunc(addX),
            y: Math.trunc(addY),
            z: Math.trunc(addZ),
            label: alias,
            alias,
            category: addCategory
          }
        },
        6000
      );
      setAddAlias('');
      setShowAdd(false);
      setNotice(isEn ? `Added bookmark "${alias}"` : `已添加坐标书签「${alias}」`);
      refresh();
    } catch (ex) {
      setNotice((ex as Error).message);
    } finally {
      setSubmittingAdd(false);
    }
  }

  async function handleSaveRename(id: string) {
    const next = renameText.trim();
    if (!next) return;
    try {
      await socket.request('ext.gt.scanner.rename', { payload: { id, label: next, alias: next } }, 6000);
      setRenamingId(null);
      setNotice(isEn ? 'Bookmark renamed' : '书签别名已更新');
      refresh();
    } catch (ex) {
      setNotice((ex as Error).message);
    }
  }

  async function handleDelete(id: string) {
    if (confirmDelId !== id) {
      setConfirmDelId(id);
      return;
    }
    setConfirmDelId(null);
    try {
      await socket.request('ext.gt.scanner.delete', { payload: { id } }, 6000);
      setNotice(isEn ? 'Bookmark deleted' : '已删除书签');
      refresh();
    } catch (ex) {
      setNotice((ex as Error).message);
    }
  }

  async function handleTeleport(bm: ScannerBookmark) {
    if (!isOp || browsingMode) return;
    try {
      const res = await socket.request(
        'ext.gt.scanner.teleport',
        { payload: { id: bm.id, dim: bm.dim, x: bm.x, y: bm.y, z: bm.z } },
        6000
      );
      const p = asRec(res.payload);
      setNotice(asStr(p.message, isEn ? `Teleported to ${bm.alias}` : `已传送至「${bm.alias}」(${bm.x}, ${bm.y}, ${bm.z})`));
    } catch (ex) {
      setNotice((ex as Error).message);
    }
  }

  function catLabel(c: Exclude<ScannerCategory, 'all'>): string {
    const found = CAT_META.find((m) => m.id === c);
    return found ? (isEn ? found.en : found.zh) : c;
  }

  function catBadgeClass(c: Exclude<ScannerCategory, 'all'>): string {
    if (c === 'gt_machine') return 'badge b-warn';
    if (c === 'lsc') return 'badge b-ok';
    if (c === 'ae_node') return 'badge b-info';
    return 'badge';
  }

  return (
    <div>
      {/* Banner */}
      <div class="gd-page-banner">
        <div>
          <div class="gd-page-title">
            <span class="gd-live-dot" />
            <Icon name="scanner" size={18} />
            <span>{isEn ? 'Grid Link Scanner & Bookmarks' : '网格链接扫描器与坐标书签'}</span>
          </div>
          <div class="muted" style="font-size:0.92rem">
            {isEn
              ? 'Manage blocks & machines bookmarked in-game or manually, with instant 3D RTS focus and OP teleport.'
              : '集中管理游戏内扫描收藏的关键机器、LSC 电容与 AE 节点坐标，支持一键 3D RTS 沙盘定位与管理员传送。'}
          </div>
        </div>
        <div class="row">
          {canEdit && (
            <button class={`btn ${showAdd ? 'active' : 'primary'}`} onClick={() => setShowAdd((v) => !v)}>
              {showAdd ? (isEn ? 'Hide Form' : '收起表单') : (isEn ? '+ Add Coordinate' : '+ 手动添加坐标点')}
            </button>
          )}
          <button class="btn" disabled={loading} onClick={refresh}>
            {loading ? (isEn ? 'Loading…' : '刷新中…') : (isEn ? 'Refresh' : '刷新')}
          </button>
        </div>
      </div>

      {/* In-Game Item Tip */}
      <div class="card" style="border-color:rgba(24,224,232,0.32);background:rgba(24,224,232,0.05);padding:10px 14px">
        <div class="row" style="justify-content:space-between">
          <div style="font-size:0.95rem">
            <span class="badge b-info" style="margin-right:8px">griddeck:link_scanner</span>
            {isEn ? (
              <span>
                Craft or hold the in-game <strong>GridDeck Link Scanner</strong> and right-click any GT machine, LSC controller, or ME node to register it automatically.
              </span>
            ) : (
              <span>
                在游戏内手持 <strong>GridDeck 网格链接扫描器</strong>（<code>griddeck:link_scanner</code>）右键任意 GT 机器、LSC 电容或 AE 节点，即可自动采集坐标并同步至本页面。
              </span>
            )}
          </div>
          <span class="badge">{bookmarks.length} {isEn ? 'saved' : '个坐标点'}</span>
        </div>
      </div>

      {notice && (
        <div class="card" style="border-color:var(--cyan);padding:9px 14px;display:flex;justify-content:space-between;align-items:center">
          <span>{notice}</span>
          <button class="btn btn-xs" onClick={() => setNotice('')}>✕</button>
        </div>
      )}
      {err && <div class="card" style="border-color:var(--red);color:var(--red);padding:9px 14px">{err}</div>}

      {/* Inline Manual Add Form */}
      {showAdd && canEdit && (
        <form class="card" style="border-color:var(--cyan)" onSubmit={handleAdd}>
          <h3 style="margin:0 0 10px">{isEn ? 'Add Coordinate Bookmark' : '手动添加坐标点'}</h3>
          <div class="row" style="gap:10px;align-items:flex-end">
            <div class="field" style="margin:0;flex:1;min-width:170px">
              <label class="muted" style="font-size:0.88rem">{isEn ? 'Alias' : '别名'}</label>
              <input
                type="text"
                placeholder={isEn ? 'e.g. Main EBF Line' : '例如：主基地高炉产线'}
                value={addAlias}
                onInput={(e) => setAddAlias((e.target as HTMLInputElement).value)}
              />
            </div>
            <div class="field" style="margin:0;width:130px">
              <label class="muted" style="font-size:0.88rem">{isEn ? 'Category' : '分类'}</label>
              <select
                value={addCategory}
                onChange={(e) => setAddCategory((e.target as HTMLSelectElement).value as Exclude<ScannerCategory, 'all'>)}
              >
                <option value="gt_machine">{isEn ? 'GT Machine' : 'GT 机器'}</option>
                <option value="lsc">{isEn ? 'LSC Power' : 'LSC 电容'}</option>
                <option value="ae_node">{isEn ? 'AE Node' : 'AE 节点'}</option>
                <option value="other">{isEn ? 'Other' : '其他'}</option>
              </select>
            </div>
            <div class="field" style="margin:0;width:74px">
              <label class="muted" style="font-size:0.88rem">{isEn ? 'Dim' : '维度'}</label>
              <input type="number" value={addDim} onInput={(e) => setAddDim(Number((e.target as HTMLInputElement).value))} />
            </div>
            <div class="field" style="margin:0;width:86px">
              <label class="muted" style="font-size:0.88rem">X</label>
              <input type="number" value={addX} onInput={(e) => setAddX(Number((e.target as HTMLInputElement).value))} />
            </div>
            <div class="field" style="margin:0;width:76px">
              <label class="muted" style="font-size:0.88rem">Y</label>
              <input type="number" value={addY} onInput={(e) => setAddY(Number((e.target as HTMLInputElement).value))} />
            </div>
            <div class="field" style="margin:0;width:86px">
              <label class="muted" style="font-size:0.88rem">Z</label>
              <input type="number" value={addZ} onInput={(e) => setAddZ(Number((e.target as HTMLInputElement).value))} />
            </div>
            <button class="btn primary" type="submit" disabled={submittingAdd}>
              {submittingAdd ? '…' : (isEn ? 'Save' : '保存书签')}
            </button>
          </div>
        </form>
      )}

      {/* Category Tabs + Search */}
      <div class="row" style="justify-content:space-between;margin-bottom:12px;gap:10px">
        <div class="gd-tabbar" style="margin:0;border:none;padding:0">
          {CAT_META.map((cat) => {
            const count = cat.id === 'all' ? bookmarks.length : bookmarks.filter((b) => b.category === cat.id).length;
            return (
              <button
                key={cat.id}
                class={`gd-tab ${category === cat.id ? 'active' : ''}`}
                onClick={() => setCategory(cat.id)}
              >
                <span>{isEn ? cat.en : cat.zh}</span>
                <span class="muted" style="font-size:0.85rem">({count})</span>
              </button>
            );
          })}
        </div>

        <input
          type="text"
          style="width:240px"
          placeholder={isEn ? 'Filter alias / owner / coord…' : '搜索别名 / 所有者 / 坐标…'}
          value={query}
          onInput={(e) => setQuery((e.target as HTMLInputElement).value)}
          onCompositionEnd={(e) => setQuery((e.target as HTMLInputElement).value)}
        />
      </div>

      {/* Bookmarks Grid */}
      {filtered.length === 0 ? (
        <div class="card muted" style="text-align:center;padding:36px">
          {loading
            ? (isEn ? 'Loading bookmarks…' : '正在读取坐标书签…')
            : (isEn ? 'No bookmarks found. Scan blocks in-game or add one manually.' : '暂无坐标书签。请在游戏内使用链接扫描器右键方块，或点击上方「手动添加坐标点」。')}
        </div>
      ) : (
        <div style="display:grid;grid-template-columns:repeat(auto-fill,minmax(330px,1fr));gap:12px">
          {filtered.map((bm) => {
            const isRenaming = renamingId === bm.id;
            const isConfirmDel = confirmDelId === bm.id;
            return (
              <div key={bm.id} class="card" style="margin-bottom:0;display:flex;flex-direction:column;gap:8px">
                <div class="row" style="justify-content:space-between;align-items:flex-start">
                  <div style="flex:1;min-width:0">
                    {isRenaming ? (
                      <div class="row" style="gap:5px">
                        <input
                          type="text"
                          style="flex:1;padding:4px 8px;font-size:0.95rem"
                          value={renameText}
                          onInput={(e) => setRenameText((e.target as HTMLInputElement).value)}
                          onKeyDown={(e) => {
                            if (e.key === 'Enter') handleSaveRename(bm.id);
                            if (e.key === 'Escape') setRenamingId(null);
                          }}
                        />
                        <button class="btn btn-xs primary" onClick={() => handleSaveRename(bm.id)}>✓</button>
                        <button class="btn btn-xs" onClick={() => setRenamingId(null)}>✕</button>
                      </div>
                    ) : (
                      <div style="font-weight:700;font-size:1.07rem;white-space:nowrap;overflow:hidden;text-overflow:ellipsis">
                        {bm.alias}
                      </div>
                    )}
                    {bm.blockName && (
                      <div class="muted" style="font-size:0.88rem;margin-top:2px">{bm.blockName}</div>
                    )}
                  </div>
                  <span class={catBadgeClass(bm.category)}>{catLabel(bm.category)}</span>
                </div>

                <div class="row" style="justify-content:space-between;font-size:0.88rem">
                  <code class="c-cyan">{isEn ? `Dim ${bm.dim}` : `维度 ${bm.dim}`} ({bm.x}, {bm.y}, {bm.z})</code>
                  <div class="row" style="gap:5px">
                    <span class={`gd-pill ${bm.loaded ? 'pill-ok' : 'pill-warn'}`}>
                      {bm.loaded ? (isEn ? 'Loaded' : '已加载') : (isEn ? 'Unloaded' : '未加载')}
                    </span>
                    {bm.active && <span class="gd-pill pill-ok">{isEn ? 'Active' : '运行中'}</span>}
                  </div>
                </div>

                <div class="row" style="justify-content:space-between;font-size:0.85rem;color:var(--muted)">
                  <span>{bm.owner ? `${isEn ? 'Owner' : '标记人'}: ${bm.owner}` : ''}</span>
                  <span>{bm.statusText ? labelNetStatus(lang, bm.statusText) : ''}</span>
                </div>

                <div class="row" style="justify-content:flex-end;gap:6px;padding-top:6px;border-top:1px solid var(--border)">
                  {onFocusInRts && (
                    <button
                      class="btn btn-xs primary"
                      onClick={() => onFocusInRts({ dim: bm.dim, x: bm.x, y: bm.y, z: bm.z, label: bm.alias })}
                    >
                      🎯 {isEn ? '3D Focus' : '3D 定位'}
                    </button>
                  )}
                  {isOp && !browsingMode && (
                    <button class="btn btn-xs" onClick={() => handleTeleport(bm)}>
                      ⚡ {isEn ? 'Teleport' : '传送'}
                    </button>
                  )}
                  {canEdit && !isRenaming && (
                    <button
                      class="btn btn-xs"
                      onClick={() => {
                        setRenamingId(bm.id);
                        setRenameText(bm.alias);
                      }}
                    >
                      {isEn ? 'Rename' : '重命名'}
                    </button>
                  )}
                  {canEdit && (
                    <button
                      class={`btn btn-xs danger ${isConfirmDel ? 'active' : ''}`}
                      onClick={() => handleDelete(bm.id)}
                    >
                      {isConfirmDel ? (isEn ? 'Confirm?' : '确认删除?') : (isEn ? 'Delete' : '删除')}
                    </button>
                  )}
                </div>
              </div>
            );
          })}
        </div>
      )}
    </div>
  );
}
