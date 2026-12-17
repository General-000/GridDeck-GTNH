import { useEffect, useRef, useState } from 'preact/hooks';
import { socket } from '../../core/GridDeckSocket';
import { PanelProps } from '../../core/panelRegistry';
import {
  RtsAnchorInfo,
  RtsBinaryDecoder,
  RtsBlockInspect,
  RtsMachineInfo,
  RtsSettings
} from './RtsBinaryDecoder';
import { LayerFilter, RtsSceneRenderer } from './RtsSceneRenderer';
import { RtsInspectDrawer } from './RtsInspectDrawer';

interface ActiveViewHandle {
  viewId: string;
  epoch: number;
  topic: string;
  binaryChannel: number;
  anchorId: string;
  effectiveRadius: number;
  offBinary: () => void;
  decoder: RtsBinaryDecoder;
}

export default function RtsSandboxPanel({ hello, tierPreset, effectiveParams }: PanelProps) {
  const [anchors, setAnchors] = useState<RtsAnchorInfo[]>([]);
  const [selectedAnchorId, setSelectedAnchorId] = useState<string>('');
  const [activeAnchor, setActiveAnchor] = useState<RtsAnchorInfo | null>(null);
  const [effectiveRadius, setEffectiveRadius] = useState<number>(16);
  const [gtAvailable, setGtAvailable] = useState<boolean>(false);
  const [viewStatus, setViewStatus] = useState<string>('待选择 RTS 节点');
  const [contextLost, setContextLost] = useState<boolean>(false);
  const [stats, setStats] = useState<{ chunks: number; visibleVoxels: number; fps: number }>({
    chunks: 0,
    visibleVoxels: 0,
    fps: 0
  });

  // Y-axis slice slider state (D4-A: instant preview while dragging + on-demand view.slice on release)
  const [yMin, setYMin] = useState<number>(0);
  const [yMax, setYMax] = useState<number>(255);
  const [sliceBusy, setSliceBusy] = useState<boolean>(false);

  // Layer toggles
  const [layers, setLayers] = useState<LayerFilter>({
    terrain: true,
    building: true,
    machine: true,
    pipe: true,
    ae: true,
    fluid: true,
    entities: true,
    unloaded: true,
    mobileRings: true
  });

  // Inspector & machine list state
  const [inspectedBlock, setInspectedBlock] = useState<RtsBlockInspect | null>(null);
  const [inspectLoading, setInspectLoading] = useState<boolean>(false);
  const [inspectError, setInspectError] = useState<string | null>(null);
  const [machines, setMachines] = useState<RtsMachineInfo[]>([]);
  const [machineTotal, setMachineTotal] = useState<number>(0);
  const [faultCount, setFaultCount] = useState<number>(0);
  const [machineFilter, setMachineFilter] = useState<string>('all');

  // OP settings modal
  const [settingsOpen, setSettingsOpen] = useState<boolean>(false);
  const [settings, setSettings] = useState<RtsSettings | null>(null);
  const [settingsSaving, setSettingsSaving] = useState<boolean>(false);
  const [banner, setBanner] = useState<string>('');

  const viewportRef = useRef<HTMLDivElement | null>(null);
  const rendererRef = useRef<RtsSceneRenderer | null>(null);
  const activeViewRef = useRef<ActiveViewHandle | null>(null);
  const activeAnchorRef = useRef<RtsAnchorInfo | null>(null);

  const rtsTierParams = (effectiveParams?.rts || {}) as Record<string, unknown>;
  const renderQuality = typeof rtsTierParams.renderQuality === 'string' ? rtsTierParams.renderQuality : 'medium';

  // ---- 1. Mount & Dispose Three.js Renderer cleanly (R4) ----
  useEffect(() => {
    const el = viewportRef.current;
    if (!el) return;
    const renderer = new RtsSceneRenderer(el, {
      onBlockPick: (wx, wy, wz) => {
        void inspectCoordinates(wx, wy, wz);
      },
      onContextLost: (lost) => setContextLost(lost),
      onStats: (s) => setStats(s)
    });
    rendererRef.current = renderer;
    renderer.setRenderQuality(renderQuality);
    renderer.setLayers(layers);

    return () => {
      void closeCurrentView();
      renderer.dispose();
      rendererRef.current = null;
    };
  }, []);

  // Sync render quality & effective tier changes
  useEffect(() => {
    rendererRef.current?.setRenderQuality(renderQuality);
  }, [renderQuality]);

  useEffect(() => {
    const tierMaxR = typeof rtsTierParams.maxVisibleRadius === 'number' ? rtsTierParams.maxVisibleRadius : null;
    const anchor = activeAnchorRef.current;
    if (tierMaxR !== null && anchor) {
      const nextEff = Math.min(anchor.radius, tierMaxR);
      setEffectiveRadius(nextEff);
      rendererRef.current?.setAnchorOrigin(anchor.dim, anchor.x, anchor.y, anchor.z, nextEff);
    }
  }, [tierPreset, rtsTierParams.maxVisibleRadius, rtsTierParams.showPipes]);

  // ---- 2. Poll anchor list (supports live fixed upgrades + mobile rts.anchor.v1 overlays per R8) ----
  async function fetchAnchors(autoSelect = false) {
    try {
      const res = await socket.request('ext.rts.nodes.list', { payload: {} }, 4000);
      const p = (res.payload || res) as Record<string, unknown>;
      const list = Array.isArray(p.anchors) ? (p.anchors as RtsAnchorInfo[]) : [];
      setGtAvailable(Boolean(p.gtAvailable));
      setAnchors(list);
      rendererRef.current?.setOverlayAnchors(list);

      if (autoSelect && list.length > 0 && !selectedAnchorId) {
        const preferred = list.find((a) => a.kind === 'fixed' && a.loaded) || list[0];
        setSelectedAnchorId(preferred.anchorId);
      }
      // Keep active anchor info synced if it changed (e.g. upgraded T1->T2->T3)
      const cur = activeAnchorRef.current;
      if (cur) {
        const fresh = list.find((a) => a.anchorId === cur.anchorId);
        if (fresh) {
          activeAnchorRef.current = fresh;
          setActiveAnchor(fresh);
          const tierMaxR = typeof rtsTierParams.maxVisibleRadius === 'number' ? rtsTierParams.maxVisibleRadius : 64;
          const nextEff = Math.min(fresh.radius, tierMaxR);
          if (nextEff !== effectiveRadius || fresh.x !== cur.x || fresh.y !== cur.y || fresh.z !== cur.z) {
            setEffectiveRadius(nextEff);
            rendererRef.current?.setAnchorOrigin(fresh.dim, fresh.x, fresh.y, fresh.z, nextEff);
          }
        }
      }
    } catch {
      // ignore transient reconnect hiccups
    }
  }

  useEffect(() => {
    void fetchAnchors(true);
    const timer = window.setInterval(() => {
      void fetchAnchors(false);
    }, 2500);
    return () => window.clearInterval(timer);
  }, []);

  // ---- 3. Open / Close per-session isolated RTS viewing stream (D1-A) ----
  async function closeCurrentView(): Promise<void> {
    const h = activeViewRef.current;
    activeViewRef.current = null;
    if (!h) return;
    h.offBinary();
    h.decoder.dispose();
    try {
      await socket.request('unsubscribe', { topic: h.topic }, 2000);
    } catch { /* ignore */ }
    try {
      await socket.request('ext.rts.view.close', { payload: { viewId: h.viewId } }, 2000);
    } catch { /* ignore */ }
  }

  async function openAnchorView(anchorId: string): Promise<void> {
    await closeCurrentView();
    if (!anchorId) {
      setActiveAnchor(null);
      activeAnchorRef.current = null;
      setViewStatus('暂无活跃节点');
      rendererRef.current?.clearAllWorldMeshes();
      return;
    }

    setViewStatus('正在建立隔离观看通道…');
    setInspectedBlock(null);
    setInspectError(null);
    setYMin(0);
    setYMax(255);
    rendererRef.current?.setYRange(0, 255);

    try {
      const openRes = await socket.request('ext.rts.view.open', { payload: { anchorId } }, 5000);
      const p = (openRes.payload || openRes) as Record<string, unknown>;
      if (!p.ok) {
        setViewStatus(`打开失败: ${String(p.message || p.code || 'unknown')}`);
        return;
      }

      const viewId = String(p.viewId);
      const epoch = Number(p.epoch);
      const topic = String(p.topic);
      const anchor = p.anchor as RtsAnchorInfo;
      const effR = Number(p.effectiveRadius || anchor.radius || 16);

      activeAnchorRef.current = anchor;
      setActiveAnchor(anchor);
      setEffectiveRadius(effR);
      rendererRef.current?.setAnchorOrigin(anchor.dim, anchor.x, anchor.y, anchor.z, effR);
      rendererRef.current?.setOverlayAnchors(anchors);

      const subRes = await socket.request('subscribe', { topic, wantBinary: true }, 4000);
      const binaryChannel = Number(subRes.binaryChannel || 0);
      if (!binaryChannel) {
        setViewStatus('未能分配二进制通道');
        return;
      }

      const decoder = new RtsBinaryDecoder(viewId, epoch, {
        onPaletteUpdated: (pal) => {
          rendererRef.current?.setPalette(pal);
        },
        onChunkVoxels: (cx, cz, rev, packed) => {
          rendererRef.current?.applyChunkVoxels(cx, cz, rev, packed);
        },
        onSliceVoxels: (sliceSeq, sMin, sMax, cx, cz, packed) => {
          rendererRef.current?.applySliceVoxels(sliceSeq, sMin, sMax, cx, cz, packed);
        },
        onEntities: (ents, machs) => {
          rendererRef.current?.updateEntitiesAndMachines(ents, machs);
        },
        onUnloadedChunks: (list) => {
          rendererRef.current?.updateUnloadedChunks(list);
        },
        onNeedResync: () => {
          void triggerSync(viewId, epoch, decoder);
        }
      });

      const offBinary = socket.onBinaryChannel(binaryChannel, decoder.handleFrame);
      activeViewRef.current = {
        viewId,
        epoch,
        topic,
        binaryChannel,
        anchorId,
        effectiveRadius: effR,
        offBinary,
        decoder
      };

      setViewStatus(`实时流已连接 · CH#${binaryChannel}`);
      await triggerSync(viewId, epoch, decoder);
      void refreshMachinesList(anchorId, viewId, machineFilter);
    } catch (e: unknown) {
      setViewStatus(`连接异常: ${e instanceof Error ? e.message : String(e)}`);
    }
  }

  async function triggerSync(viewId: string, epoch: number, decoder: RtsBinaryDecoder): Promise<void> {
    try {
      await socket.request('ext.rts.node.sync', {
        payload: {
          viewId,
          epoch,
          knownPaletteRev: decoder.paletteRev,
          knownChunks: decoder.getKnownChunksObject()
        }
      }, 4000);
    } catch { /* ignore */ }
  }

  useEffect(() => {
    if (selectedAnchorId) {
      void openAnchorView(selectedAnchorId);
    }
  }, [selectedAnchorId]);

  // ---- 4. Y-axis Slider (D4-A: live preview + server Y-slice fill on release) ----
  function handleYChange(nextMin: number, nextMax: number) {
    const a = Math.max(0, Math.min(255, nextMin));
    const b = Math.max(a, Math.min(255, nextMax));
    setYMin(a);
    setYMax(b);
    rendererRef.current?.setYRange(a, b);
  }

  async function commitYSlice(nextMin: number, nextMax: number) {
    const h = activeViewRef.current;
    if (!h) return;
    if (nextMin === 0 && nextMax === 255) {
      rendererRef.current?.clearSliceOverlay();
      return;
    }
    setSliceBusy(true);
    try {
      await socket.request('ext.rts.view.slice', {
        payload: {
          viewId: h.viewId,
          epoch: h.epoch,
          yMin: nextMin,
          yMax: nextMax
        }
      }, 4000);
    } catch {
      // ignore transient errors
    } finally {
      setSliceBusy(false);
    }
  }

  // ---- 5. Block Inspection & Machine List ----
  async function inspectCoordinates(wx: number, wy: number, wz: number): Promise<void> {
    const anchor = activeAnchorRef.current;
    const h = activeViewRef.current;
    if (!anchor) return;
    setInspectLoading(true);
    setInspectError(null);
    try {
      const res = await socket.request('ext.rts.inspect.block', {
        payload: {
          anchorId: anchor.anchorId,
          viewId: h?.viewId || '',
          dim: anchor.dim,
          x: wx,
          y: wy,
          z: wz
        }
      }, 4000);
      const p = (res.payload || res) as Record<string, unknown>;
      if (!p.ok) {
        setInspectedBlock(null);
        setInspectError(`[${String(p.code || 'error')}] ${String(p.message || '检视失败')}`);
      } else {
        setInspectedBlock(p.block as RtsBlockInspect);
      }
    } catch (e: unknown) {
      setInspectError(e instanceof Error ? e.message : String(e));
    } finally {
      setInspectLoading(false);
    }
  }

  async function refreshMachinesList(anchorId?: string, viewId?: string, filter?: string): Promise<void> {
    const aid = anchorId || activeAnchorRef.current?.anchorId;
    if (!aid) return;
    const f = filter ?? machineFilter;
    try {
      const res = await socket.request('ext.rts.machines.list', {
        payload: {
          anchorId: aid,
          viewId: viewId || activeViewRef.current?.viewId || '',
          status: f,
          page: 1,
          pageSize: 100
        }
      }, 4000);
      const p = (res.payload || res) as Record<string, unknown>;
      if (p.ok) {
        setMachines((p.machines as RtsMachineInfo[]) || []);
        setMachineTotal(Number(p.total || 0));
        setFaultCount(Number(p.faultCount || 0));
      }
    } catch { /* ignore */ }
  }

  async function handleRenameNode() {
    const anchor = activeAnchorRef.current;
    if (!anchor || anchor.kind !== 'fixed') return;
    const nextName = window.prompt('输入新的 RTS 指挥节点名称：', anchor.name);
    if (!nextName || !nextName.trim()) return;
    try {
      await socket.request('ext.rts.nodes.rename', { payload: { anchorId: anchor.anchorId, name: nextName.trim() } }, 4000);
      setBanner(`已重命名为 ${nextName.trim()}`);
      void fetchAnchors(false);
    } catch (e: unknown) {
      setBanner(`重命名失败: ${e instanceof Error ? e.message : String(e)}`);
    }
  }

  async function openOpSettings() {
    try {
      const res = await socket.request('ext.rts.settings.get', { payload: {} }, 4000);
      const p = (res.payload || res) as unknown as RtsSettings;
      setSettings(p);
      setSettingsOpen(true);
    } catch (e: unknown) {
      setBanner(`读取配置失败: ${e instanceof Error ? e.message : String(e)}`);
    }
  }

  async function saveOpSettings() {
    if (!settings) return;
    setSettingsSaving(true);
    try {
      const res = await socket.request('ext.rts.settings.set', { payload: settings }, 4000);
      setSettings((res.payload || res) as unknown as RtsSettings);
      setSettingsOpen(false);
      setBanner('已保存 RTS 全局配额配置');
      void fetchAnchors(false);
    } catch (e: unknown) {
      setBanner(`保存失败: ${e instanceof Error ? e.message : String(e)}`);
    } finally {
      setSettingsSaving(false);
    }
  }

  function toggleLayer(k: keyof LayerFilter) {
    setLayers((prev) => {
      const next = { ...prev, [k]: !prev[k] };
      rendererRef.current?.setLayers(next);
      return next;
    });
  }

  return (
    <div class="rts-root">
      {/* Top Toolbar */}
      <div class="rts-toolbar card">
        <div class="row" style="gap:8px;flex:1;min-width:260px">
          <select
            value={selectedAnchorId}
            onChange={(e) => setSelectedAnchorId((e.target as HTMLSelectElement).value)}
            style="min-width:240px"
          >
            {anchors.length === 0 && <option value="">暂无 RTS 节点（请在游戏内放置 RTS 指挥节点）</option>}
            {anchors.map((a) => (
              <option key={a.anchorId} value={a.anchorId}>
                {a.kind === 'mobile' ? `[移动 · ${a.ownerExt}] ` : `[T${a.tier}] `}
                {a.name} · D{a.dim} ({a.x},{a.y},{a.z}) · r={a.radius}
                {a.kind === 'fixed' && !a.loaded ? ' [离线索引]' : ''}
                {a.hasChunkLoader ? ' ★常驻' : ''}
              </option>
            ))}
          </select>

          <button class="btn" onClick={() => void fetchAnchors(false)}>刷新</button>
          {activeAnchor && activeAnchor.kind === 'fixed' && (
            <button class="btn" onClick={handleRenameNode}>改名</button>
          )}
          <button class="btn" onClick={() => rendererRef.current?.resetCamera()}>重置视角 (R)</button>
          <button class="btn" onClick={() => rendererRef.current?.setTopDownView()}>俯视</button>
          {hello.user.op && (
            <button class="btn" onClick={openOpSettings}>OP 配额设置</button>
          )}
        </div>

        <div class="row" style="gap:8px;font-size:12.5px">
          <span class={`badge ${gtAvailable ? 'b-ok' : 'b-warn'}`}>
            GT5U {gtAvailable ? '已桥接' : '未检测到'}
          </span>
          <span class="badge b-info">圆柱 r={effectiveRadius}</span>
          <span class="muted">
            区块 {stats.chunks} · 体素 {stats.visibleVoxels.toLocaleString()} · {stats.fps} FPS
          </span>
          <span class="muted">{viewStatus}</span>
        </div>
      </div>

      {banner && (
        <div class="card" style="padding:8px 12px;margin-bottom:10px;border-color:var(--cyan);display:flex;justify-content:space-between;align-items:center">
          <span>{banner}</span>
          <button class="btn" style="padding:3px 8px" onClick={() => setBanner('')}>关闭</button>
        </div>
      )}

      {contextLost && (
        <div class="card error-boundary" style="padding:10px 14px;margin-bottom:10px">
          WebGL 上下文已丢失，正在等待浏览器恢复渲染…
        </div>
      )}

      {/* Main 3-Column Tactical Layout */}
      <div class="rts-workspace">
        {/* Left Control Rail: Y-Slice + Layers */}
        <aside class="rts-left-rail">
          <div class="rts-section-title">Y 轴剖面切层 (D4-A)</div>
          <div class="muted" style="font-family:var(--mono);font-size:12px;margin-bottom:6px">
            Y: {yMin} .. {yMax} {sliceBusy ? '· 补片扫描中…' : ''}
          </div>
          <div class="field" style="margin-bottom:8px">
            <label class="muted" style="font-size:11.5px">上限 yMax ({yMax})</label>
            <input
              type="range"
              min={0}
              max={255}
              value={yMax}
              onInput={(e) => handleYChange(yMin, Number((e.target as HTMLInputElement).value))}
              onChange={(e) => void commitYSlice(yMin, Number((e.target as HTMLInputElement).value))}
            />
          </div>
          <div class="field" style="margin-bottom:8px">
            <label class="muted" style="font-size:11.5px">下限 yMin ({yMin})</label>
            <input
              type="range"
              min={0}
              max={255}
              value={yMin}
              onInput={(e) => handleYChange(Number((e.target as HTMLInputElement).value), yMax)}
              onChange={(e) => void commitYSlice(Number((e.target as HTMLInputElement).value), yMax)}
            />
          </div>
          <div class="row" style="gap:4px;margin-bottom:14px">
            <button class="btn" style="padding:3px 7px;font-size:11.5px" onClick={() => { handleYChange(0, 255); void commitYSlice(0, 255); }}>全高</button>
            <button class="btn" style="padding:3px 7px;font-size:11.5px" onClick={() => {
              const ay = activeAnchor?.y ?? 64;
              const lo = Math.max(0, ay - 24);
              const hi = Math.min(255, ay + 4);
              handleYChange(lo, hi);
              void commitYSlice(lo, hi);
            }}>地下剖面</button>
            <button class="btn" style="padding:3px 7px;font-size:11.5px" onClick={() => {
              const ay = activeAnchor?.y ?? 64;
              const lo = Math.max(0, ay - 4);
              const hi = Math.min(255, ay + 40);
              handleYChange(lo, hi);
              void commitYSlice(lo, hi);
            }}>地表建筑</button>
          </div>

          <div class="rts-section-title">沙盘图层</div>
          <div class="rts-layer-list">
            {([
              ['terrain', '地形方块'],
              ['building', '建筑与结构'],
              ['machine', 'GT 机器与多方块'],
              ['pipe', 'GT 管道与线缆'],
              ['ae', 'AE2 设备'],
              ['fluid', '流体'],
              ['entities', '实时实体标记'],
              ['unloaded', '未加载区块框'],
              ['mobileRings', '移动锚点范围圈']
            ] as Array<[keyof LayerFilter, string]>).map(([k, label]) => (
              <label key={k} class="rts-check">
                <input type="checkbox" checked={layers[k]} onChange={() => toggleLayer(k)} />
                <span>{label}</span>
              </label>
            ))}
          </div>

          {activeAnchor && (
            <div class="rts-anchor-meta">
              <div class="rts-section-title" style="margin-top:12px">当前节点信息</div>
              <div class="muted" style="font-size:12px;line-height:1.6">
                <div>类型：{activeAnchor.kind === 'fixed' ? `固定节点 T${activeAnchor.tier}` : `移动锚点 (${activeAnchor.ownerExt})`}</div>
                <div>坐标：D{activeAnchor.dim} ({activeAnchor.x}, {activeAnchor.y}, {activeAnchor.z})</div>
                <div>强载区块：{activeAnchor.forcedChunks} {activeAnchor.hasChunkLoader ? '(常驻卡)' : '(按需)'}</div>
                {activeAnchor.ownerPlayer && <div>放置者：{activeAnchor.ownerPlayer}</div>}
              </div>
            </div>
          )}
        </aside>

        {/* Center 3D WebGL Viewport */}
        <div class="rts-viewport-wrap">
          <div ref={viewportRef} class="rts-viewport-canvas" />
          <div class="rts-controls-hint">
            左键拖动平移 · 右键/Shift 旋转 · 滚轮缩放 · WASD/QE 移动 · 点击体素检视
          </div>
          {anchors.length === 0 && (
            <div class="rts-empty-overlay">
              <div style="font-size:16px;font-weight:700;color:var(--cyan);margin-bottom:6px">尚未发现 RTS 指挥节点</div>
              <div class="muted">请在游戏内放置 <code>RTS 指挥节点（GridDeck）</code> 方块，或由扩展通过 <code>rts.anchor.v1</code> 注册移动锚点。</div>
            </div>
          )}
        </div>

        {/* Right Read-Only Inspector & Machine List */}
        <RtsInspectDrawer
          block={inspectedBlock}
          inspectLoading={inspectLoading}
          inspectError={inspectError}
          machines={machines}
          machineTotal={machineTotal}
          faultCount={faultCount}
          machineFilter={machineFilter}
          onChangeFilter={(f) => {
            setMachineFilter(f);
            void refreshMachinesList(undefined, undefined, f);
          }}
          onFocusMachine={(m) => {
            rendererRef.current?.focusWorldBlock(m.x, m.y, m.z);
            void inspectCoordinates(m.x, m.y, m.z);
          }}
          onRefreshMachines={() => void refreshMachinesList()}
        />
      </div>

      {/* OP Settings Modal */}
      {settingsOpen && settings && (
        <div class="ae-modal-backdrop" onClick={() => setSettingsOpen(false)}>
          <div class="ae-modal" style="max-width:460px" onClick={(e) => e.stopPropagation()}>
            <h3 style="margin-top:0;color:var(--cyan)">RTS 沙盘全局配额配置（OP）</h3>
            <div class="field">
              <label>最大水平圆柱半径 (8..64)</label>
              <input
                type="number"
                value={settings.maxRadius}
                onInput={(e) => setSettings({ ...settings, maxRadius: Number((e.target as HTMLInputElement).value) })}
              />
            </div>
            <div class="field">
              <label>单节点最大强载区块数 (0..81)</label>
              <input
                type="number"
                value={settings.maxForcedChunksPerNode}
                onInput={(e) => setSettings({ ...settings, maxForcedChunksPerNode: Number((e.target as HTMLInputElement).value) })}
              />
            </div>
            <div class="field">
              <label>全局最大强载区块数 (0..256)</label>
              <input
                type="number"
                value={settings.maxForcedChunksGlobal}
                onInput={(e) => setSettings({ ...settings, maxForcedChunksGlobal: Number((e.target as HTMLInputElement).value) })}
              />
            </div>
            <div class="field">
              <label>每会话二进制预算 (Bytes/s)</label>
              <input
                type="number"
                value={settings.sessionBinaryBudgetBytesPerSec}
                onInput={(e) => setSettings({ ...settings, sessionBinaryBudgetBytesPerSec: Number((e.target as HTMLInputElement).value) })}
              />
            </div>
            <label class="rts-check" style="margin-bottom:14px">
              <input
                type="checkbox"
                checked={settings.allowPersistentChunkLoading}
                onChange={(e) => setSettings({ ...settings, allowPersistentChunkLoading: (e.target as HTMLInputElement).checked })}
              />
              <span>允许 RTS 区块常驻升级卡生效</span>
            </label>
            <div class="row" style="justify-content:flex-end">
              <button class="btn" onClick={() => setSettingsOpen(false)}>取消</button>
              <button class="btn primary" disabled={settingsSaving} onClick={saveOpSettings}>
                {settingsSaving ? '保存中…' : '保存生效'}
              </button>
            </div>
          </div>
        </div>
      )}
    </div>
  );
}
