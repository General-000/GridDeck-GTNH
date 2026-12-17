import { useEffect, useRef, useState } from 'preact/hooks';
import { PanelProps } from '../../core/panelRegistry';
import { socket } from '../../core/GridDeckSocket';
import { DroneInfo, DroneWaypoint, VehicleSettings, droneModeBadgeClass, droneModeLabel } from './VehicleTypes';

type DroneGroupMap = Record<number, string[]>;
const GROUP_STORAGE_KEY = 'griddeck:vehicle:groups:v1';

function loadDroneGroups(): DroneGroupMap {
  try {
    const raw = window.localStorage.getItem(GROUP_STORAGE_KEY);
    return raw ? (JSON.parse(raw) as DroneGroupMap) : {};
  } catch {
    return {};
  }
}

function saveDroneGroups(map: DroneGroupMap): void {
  try {
    window.localStorage.setItem(GROUP_STORAGE_KEY, JSON.stringify(map));
  } catch { /* ignore */ }
}

/**
 * Standalone lazy-loaded {@code vehicle.hangar} panel for {@code ext.vehicle} (VEH-1).
 * Works 100% independently even when {@code ext.rts} is absent or disabled, and shows live
 * mobile anchor status when {@code ext.rts} is active.
 */
export default function VehicleHangarPanel({ hello }: PanelProps) {
  const [drones, setDrones] = useState<DroneInfo[]>([]);
  const [rtsAvailable, setRtsAvailable] = useState(false);
  const [settings, setSettings] = useState<VehicleSettings | null>(null);
  const [selectedIds, setSelectedIds] = useState<string[]>([]);
  const [groups, setGroups] = useState<DroneGroupMap>(() => loadDroneGroups());
  const [busy, setBusy] = useState(false);
  const [banner, setBanner] = useState('');

  // Flight target form
  const [tx, setTx] = useState('0');
  const [ty, setTy] = useState('70');
  const [tz, setTz] = useState('0');

  // Patrol waypoint editor
  const [patrolPoints, setPatrolPoints] = useState<DroneWaypoint[]>([]);
  const [patrolOpen, setPatrolOpen] = useState(false);

  // OP Spawn & Settings modals
  const [spawnOpen, setSpawnOpen] = useState(false);
  const [spawnDim, setSpawnDim] = useState(0);
  const [spawnX, setSpawnX] = useState(-1154);
  const [spawnY, setSpawnY] = useState(8);
  const [spawnZ, setSpawnZ] = useState(-1668);
  const [spawnTier, setSpawnTier] = useState(2);
  const [spawnName, setSpawnName] = useState('侦察一号');

  const [settingsOpen, setSettingsOpen] = useState(false);
  const [settingsDraft, setSettingsDraft] = useState<VehicleSettings | null>(null);

  const initializedCoordsRef = useRef(false);

  async function fetchFleet() {
    try {
      const res = await socket.request('ext.vehicle.fleet.list', { payload: {} }, 4000);
      const p = (res.payload || res) as Record<string, unknown>;
      if (p.ok) {
        const list = (p.drones as DroneInfo[]) || [];
        setDrones(list);
        setRtsAvailable(Boolean(p.rtsAvailable));
        if (p.settings) setSettings(p.settings as VehicleSettings);
        if (!initializedCoordsRef.current && list.length > 0) {
          initializedCoordsRef.current = true;
          setTx(String(Math.round(list[0].x)));
          setTy(String(Math.round(list[0].y + 2)));
          setTz(String(Math.round(list[0].z)));
        }
      }
    } catch (e: unknown) {
      setBanner(`加载机库列表失败: ${e instanceof Error ? e.message : String(e)}`);
    }
  }

  useEffect(() => {
    void fetchFleet();
    let subscribed = false;
    void socket.request('subscribe', { topic: 'ext.vehicle:fleet:live' }, 4000)
      .then(() => { subscribed = true; })
      .catch(() => {});

    const offText = socket.onText((msg) => {
      if (msg.type === 'ext.vehicle.fleet.telemetry') {
        const p = (msg.payload || msg) as Record<string, unknown>;
        if (Array.isArray(p.drones)) {
          setDrones(p.drones as DroneInfo[]);
        }
        if (typeof p.rtsAvailable === 'boolean') {
          setRtsAvailable(p.rtsAvailable);
        }
      }
    });

    return () => {
      offText();
      if (subscribed) {
        void socket.request('unsubscribe', { topic: 'ext.vehicle:fleet:live' }, 2000).catch(() => {});
      }
    };
  }, []);

  function toggleSelect(id: string) {
    setSelectedIds((prev) => prev.includes(id) ? prev.filter((x) => x !== id) : [...prev, id]);
  }

  function bindGroup(slot: number) {
    const next = { ...groups, [slot]: [...selectedIds] };
    setGroups(next);
    saveDroneGroups(next);
    setBanner(selectedIds.length > 0 ? `已将 ${selectedIds.length} 架无人机编入 [${slot}] 号机队` : `已清空 [${slot}] 号机队`);
  }

  function recallGroup(slot: number) {
    const ids = groups[slot] || [];
    if (ids.length === 0) return;
    setSelectedIds(ids);
  }

  async function sendCommand(action: string, extra: Record<string, unknown> = {}, overrideIds?: string[]) {
    const ids = overrideIds || selectedIds;
    if (ids.length === 0) {
      setBanner('请先选择至少 1 架无人机');
      return;
    }
    setBusy(true);
    try {
      const res = await socket.request('ext.vehicle.drone.command', {
        payload: { droneIds: ids, action, ...extra }
      }, 6000);
      const p = (res.payload || res) as Record<string, unknown>;
      if (!p.ok) {
        setBanner(`指令失败 [${String(p.code || 'err')}]: ${String(p.message || '')}`);
      } else {
        const okC = Number(p.succeeded || 0);
        const failC = Number(p.failed || 0);
        const firstErr = Array.isArray(p.results)
          ? (p.results as Array<Record<string, unknown>>).find((r) => !r.ok)
          : null;
        setBanner(
          `指令 ${action} 完成：成功 ${okC} 架`
          + (failC > 0 ? `，失败 ${failC} 架 (${String(firstErr?.message || firstErr?.code || '')})` : '')
        );
        if (action === 'recall') {
          setSelectedIds((prev) => prev.filter((id) => !ids.includes(id)));
        }
        void fetchFleet();
      }
    } catch (e: unknown) {
      setBanner(`请求异常: ${e instanceof Error ? e.message : String(e)}`);
    } finally {
      setBusy(false);
    }
  }

  async function handleRename(d: DroneInfo) {
    const next = window.prompt('输入无人机新名称（1..32 字符）：', d.name);
    if (!next || !next.trim()) return;
    setBusy(true);
    try {
      const res = await socket.request('ext.vehicle.drone.rename', {
        payload: { droneId: d.droneId, name: next.trim() }
      }, 4000);
      const p = (res.payload || res) as Record<string, unknown>;
      setBanner(p.ok ? `已重命名为「${next.trim()}」` : `改名失败: ${String(p.message || '')}`);
      void fetchFleet();
    } catch (e: unknown) {
      setBanner(`改名异常: ${e instanceof Error ? e.message : String(e)}`);
    } finally {
      setBusy(false);
    }
  }

  async function handleSpawnSubmit() {
    setBusy(true);
    try {
      const res = await socket.request('ext.vehicle.drone.spawn', {
        payload: { dim: spawnDim, x: spawnX, y: spawnY, z: spawnZ, tier: spawnTier, name: spawnName.trim() }
      }, 5000);
      const p = (res.payload || res) as Record<string, unknown>;
      if (!p.ok) {
        setBanner(`投放失败 [${String(p.code || 'err')}]: ${String(p.message || '')}`);
      } else {
        setBanner(String(p.message || '投放成功'));
        setSpawnOpen(false);
        void fetchFleet();
      }
    } catch (e: unknown) {
      setBanner(`投放异常: ${e instanceof Error ? e.message : String(e)}`);
    } finally {
      setBusy(false);
    }
  }

  async function saveOpSettings() {
    if (!settingsDraft) return;
    setBusy(true);
    try {
      const res = await socket.request('ext.vehicle.settings.set', { payload: settingsDraft }, 4000);
      const p = (res.payload || res) as Record<string, unknown>;
      if (p.maxDronesGlobal !== undefined) {
        setSettings(p as unknown as VehicleSettings);
        setSettingsOpen(false);
        setBanner('已更新全局载具配额与能源策略');
      }
    } catch (e: unknown) {
      setBanner(`保存设置失败: ${e instanceof Error ? e.message : String(e)}`);
    } finally {
      setBusy(false);
    }
  }

  const onlineCount = drones.filter((d) => d.loaded).length;

  return (
    <div style="display:flex;flex-direction:column;gap:12px">
      {/* Top Fleet Status Bar */}
      <div class="card" style="display:flex;flex-wrap:wrap;align-items:center;justify-content:space-between;gap:10px;padding:12px 14px">
        <div class="row" style="gap:8px;flex-wrap:wrap">
          <strong style="font-size:15px;color:var(--cyan)">✈ 无人机机库与编队调度</strong>
          <span class="badge b-info">总计 {drones.length} · 在线 {onlineCount}</span>
          <span class={`badge ${rtsAvailable ? 'b-ok' : 'b-warn'}`}>
            {rtsAvailable ? 'RTS 移动锚点已联动' : '独立运行模式（未启用 RTS）'}
          </span>
          {settings?.infiniteEnergy && <span class="badge b-warn">OP 无限能源</span>}
        </div>
        <div class="row" style="gap:6px">
          <button class="btn" onClick={() => void fetchFleet()}>刷新</button>
          <button class="btn" onClick={() => setSelectedIds(drones.filter((d) => d.loaded).map((d) => d.droneId))}>
            全选在线
          </button>
          <button class="btn" onClick={() => setSelectedIds([])}>清空选中</button>
          {hello.user.op && (
            <>
              <button class="btn primary" onClick={() => setSpawnOpen(true)}>+ 投放无人机 (OP)</button>
              <button class="btn" onClick={() => { setSettingsDraft(settings ? { ...settings } : null); setSettingsOpen(true); }}>
                OP 配额
              </button>
            </>
          )}
        </div>
      </div>

      {banner && (
        <div class="card" style="padding:8px 12px;border-color:var(--cyan);display:flex;justify-content:space-between;align-items:center">
          <span>{banner}</span>
          <button class="btn" style="padding:2px 8px;font-size:12px" onClick={() => setBanner('')}>关闭</button>
        </div>
      )}

      {/* Command Deck & Fleet Groups */}
      <div class="card" style="padding:12px 14px;display:flex;flex-direction:column;gap:10px">
        <div class="row" style="justify-content:space-between;flex-wrap:wrap;gap:8px">
          <div class="row" style="gap:5px;flex-wrap:wrap">
            <span class="muted" style="font-size:12px">机队编队</span>
            {[1, 2, 3, 4, 5, 6, 7, 8, 9].map((slot) => {
              const cnt = (groups[slot] || []).length;
              return (
                <button
                  key={slot}
                  class={`rts-grp-btn ${cnt > 0 ? 'has-units' : ''}`}
                  title={`单击选中 [${slot}] 号机队，右键绑定当前选中无人机`}
                  onClick={() => recallGroup(slot)}
                  onContextMenu={(e) => { e.preventDefault(); bindGroup(slot); }}
                >
                  <span>{slot}</span>
                  {cnt > 0 && <span class="rts-grp-cnt">{cnt}</span>}
                </button>
              );
            })}
            <span class="muted" style="font-size:11.5px;margin-left:4px">（右键槽位绑定当前选中）</span>
          </div>
          <span class={`badge ${selectedIds.length > 0 ? 'b-ok' : ''}`}>已选 {selectedIds.length} 架</span>
        </div>

        <div class="row" style="gap:8px;flex-wrap:wrap;align-items:flex-end">
          <div class="field" style="margin:0;width:96px">
            <label style="font-size:11px">目标 X</label>
            <input type="number" value={tx} onInput={(e) => setTx((e.target as HTMLInputElement).value)} />
          </div>
          <div class="field" style="margin:0;width:84px">
            <label style="font-size:11px">高度 Y</label>
            <input type="number" min={1} max={254} value={ty} onInput={(e) => setTy((e.target as HTMLInputElement).value)} />
          </div>
          <div class="field" style="margin:0;width:96px">
            <label style="font-size:11px">目标 Z</label>
            <input type="number" value={tz} onInput={(e) => setTz((e.target as HTMLInputElement).value)} />
          </div>
          <button
            class="btn primary"
            disabled={busy || selectedIds.length === 0}
            onClick={() => void sendCommand('move', { x: Number(tx), y: Number(ty), z: Number(tz) })}
          >
            ✈ 编队飞往坐标
          </button>
          <button class="btn" disabled={busy || selectedIds.length === 0} onClick={() => void sendCommand('hover')}>
            ⏸ 悬停待命
          </button>
          <button class="btn" disabled={busy || selectedIds.length === 0} onClick={() => void sendCommand('rth')}>
            ⌂ 一键返航充电
          </button>
          <button
            class="btn"
            disabled={busy || selectedIds.length === 0}
            onClick={() => {
              if (patrolPoints.length === 0) {
                const baseX = Number(tx) || 0;
                const baseY = Number(ty) || 70;
                const baseZ = Number(tz) || 0;
                setPatrolPoints([
                  { x: baseX, y: baseY, z: baseZ, label: '航点 A' },
                  { x: baseX + 12, y: baseY, z: baseZ + 12, label: '航点 B' }
                ]);
              }
              setPatrolOpen((v) => !v);
            }}
          >
            ⟳ 多点巡航 (Mk.II)
          </button>
          <button
            class="btn danger"
            disabled={busy || selectedIds.length === 0}
            onClick={() => {
              if (window.confirm(`确认回收并注销选中的 ${selectedIds.length} 架无人机？`)) {
                void sendCommand('recall');
              }
            }}
          >
            ✕ 远程回收
          </button>
        </div>

        {patrolOpen && (
          <div class="rts-note-box" style="margin-top:4px;display:flex;flex-direction:column;gap:6px">
            <div class="row" style="justify-content:space-between">
              <strong style="font-size:12.5px;color:var(--cyan)">Mk.II 多点循环巡航路径（2..12 个航点）</strong>
              <button
                class="btn"
                style="padding:3px 8px;font-size:11.5px"
                onClick={() => setPatrolPoints((p) => [...p, { x: Number(tx) || 0, y: Number(ty) || 70, z: Number(tz) || 0, label: `航点 ${p.length + 1}` }])}
              >
                + 添加航点
              </button>
            </div>
            {patrolPoints.map((wp, idx) => (
              <div key={idx} class="row" style="gap:6px;flex-wrap:wrap">
                <span class="muted" style="width:42px;font-size:12px">#{idx + 1}</span>
                <input type="number" style="width:82px" value={wp.x} onInput={(e) => {
                  const v = Number((e.target as HTMLInputElement).value);
                  setPatrolPoints((prev) => prev.map((it, i) => i === idx ? { ...it, x: v } : it));
                }} />
                <input type="number" style="width:72px" value={wp.y} onInput={(e) => {
                  const v = Number((e.target as HTMLInputElement).value);
                  setPatrolPoints((prev) => prev.map((it, i) => i === idx ? { ...it, y: v } : it));
                }} />
                <input type="number" style="width:82px" value={wp.z} onInput={(e) => {
                  const v = Number((e.target as HTMLInputElement).value);
                  setPatrolPoints((prev) => prev.map((it, i) => i === idx ? { ...it, z: v } : it));
                }} />
                <input type="text" style="width:120px" value={wp.label || ''} placeholder="备注" onInput={(e) => {
                  const v = (e.target as HTMLInputElement).value;
                  setPatrolPoints((prev) => prev.map((it, i) => i === idx ? { ...it, label: v } : it));
                }} />
                <button class="btn" style="padding:3px 7px;font-size:11px" onClick={() => setPatrolPoints((prev) => prev.filter((_, i) => i !== idx))}>
                  删除
                </button>
              </div>
            ))}
            <div class="row" style="gap:6px;margin-top:4px">
              <button class="btn primary" disabled={busy || patrolPoints.length < 2} onClick={() => void sendCommand('patrol_set', { waypoints: patrolPoints })}>
                启动循环巡航
              </button>
              <button class="btn" disabled={busy} onClick={() => void sendCommand('patrol_clear')}>
                清空巡航路径
              </button>
            </div>
          </div>
        )}
      </div>

      {/* Drone Fleet Grid */}
      {drones.length === 0 ? (
        <div class="card muted" style="padding:36px;text-align:center;line-height:1.8">
          <div style="font-size:15px;color:var(--cyan);font-weight:700;margin-bottom:6px">机库暂无已部署无人机</div>
          <div>在游戏中手持 <code>侦察无人机 Mk.I / Mk.II</code> 右键方块部署，或由 OP 点击右上角 <strong>+ 投放无人机</strong>。</div>
        </div>
      ) : (
        <div class="veh-grid">
          {drones.map((d) => {
            const sel = selectedIds.includes(d.droneId);
            return (
              <div
                key={d.droneId}
                class={`card veh-card ${sel ? 'selected' : ''}`}
                onClick={() => toggleSelect(d.droneId)}
              >
                <div class="row" style="justify-content:space-between;align-items:flex-start;margin-bottom:8px">
                  <div>
                    <div style="font-weight:700;font-size:14.5px;display:flex;align-items:center;gap:6px">
                      <span>{d.name}</span>
                      <span class={`badge ${d.tier >= 2 ? 'b-info' : ''}`}>Mk.{d.tier}</span>
                    </div>
                    <div class="muted" style="font-size:11.5px;font-family:var(--mono);margin-top:2px">
                      {d.droneId} · 所有者 {d.owner || '-'}
                    </div>
                  </div>
                  <span class={`badge ${d.loaded ? droneModeBadgeClass(d.mode) : ''}`}>
                    {d.loaded ? droneModeLabel(d.mode) : '未加载区块'}
                  </span>
                </div>

                <div class="rts-kv-list" style="margin-top:4px">
                  <div>
                    <span class="muted">当前位置</span>
                    <span style="font-family:var(--mono)">D{d.dim} ({d.x.toFixed(1)}, {d.y.toFixed(1)}, {d.z.toFixed(1)})</span>
                  </div>
                  <div>
                    <span class="muted">基座 / 视野</span>
                    <span style="font-family:var(--mono)">({Math.round(d.homeX)},{Math.round(d.homeY)},{Math.round(d.homeZ)}) · r={d.radius}</span>
                  </div>
                  <div>
                    <span class="muted">状态备注</span>
                    <span>{d.statusNote || '-'}</span>
                  </div>
                  {d.anchorId && (
                    <div>
                      <span class="muted">RTS 移动锚点</span>
                      <span class="badge b-ok" style="font-size:11px">{d.anchorId}</span>
                    </div>
                  )}
                </div>

                <div style="margin-top:8px">
                  <div class="row" style="justify-content:space-between;font-size:11.5px;margin-bottom:3px">
                    <span class="muted">电池续航 {d.charging ? '⚡充电中' : ''}</span>
                    <span style="font-family:var(--mono)">{d.energyPct}% ({d.energy.toLocaleString()}/{d.maxEnergy.toLocaleString()})</span>
                  </div>
                  <div class="rts-progress-track">
                    <div class="rts-progress-fill" style={`width:${d.energyPct}%;background:${d.energyPct < 20 ? '#f87171' : 'linear-gradient(90deg,#06b6d4,#34d399)'}`} />
                  </div>
                </div>

                <div class="row" style="gap:5px;margin-top:10px" onClick={(e) => e.stopPropagation()}>
                  <button class="btn" style="padding:3px 7px;font-size:11.5px" disabled={busy || !d.loaded} onClick={() => {
                    setTx(String(Math.round(d.x)));
                    setTy(String(Math.round(d.y)));
                    setTz(String(Math.round(d.z)));
                    setSelectedIds([d.droneId]);
                  }}>填坐标</button>
                  <button class="btn" style="padding:3px 7px;font-size:11.5px" disabled={busy || !d.loaded} onClick={() => void sendCommand('hover', {}, [d.droneId])}>悬停</button>
                  <button class="btn" style="padding:3px 7px;font-size:11.5px" disabled={busy || !d.loaded} onClick={() => void sendCommand('rth', {}, [d.droneId])}>返航</button>
                  <button class="btn" style="padding:3px 7px;font-size:11.5px" disabled={busy || !d.loaded} onClick={() => void handleRename(d)}>改名</button>
                </div>
              </div>
            );
          })}
        </div>
      )}

      {/* OP Spawn Modal */}
      {spawnOpen && (
        <div class="ae-modal-backdrop" onClick={() => setSpawnOpen(false)}>
          <div class="ae-modal" style="max-width:440px" onClick={(e) => e.stopPropagation()}>
            <h3 style="margin-top:0;color:var(--cyan)">投放侦察无人机（OP）</h3>
            <div class="field">
              <label>无人机名称</label>
              <input type="text" value={spawnName} onInput={(e) => setSpawnName((e.target as HTMLInputElement).value)} />
            </div>
            <div class="row" style="gap:8px">
              <div class="field" style="flex:1">
                <label>型号</label>
                <select value={spawnTier} onChange={(e) => setSpawnTier(Number((e.target as HTMLSelectElement).value))}>
                  <option value={1}>Mk.I 基础侦察（r=12）</option>
                  <option value={2}>Mk.II 工业巡检（r=16 · 巡航）</option>
                </select>
              </div>
              <div class="field" style="width:90px">
                <label>维度</label>
                <input type="number" value={spawnDim} onInput={(e) => setSpawnDim(Number((e.target as HTMLInputElement).value))} />
              </div>
            </div>
            <div class="row" style="gap:8px">
              <div class="field" style="flex:1"><label>X</label><input type="number" value={spawnX} onInput={(e) => setSpawnX(Number((e.target as HTMLInputElement).value))} /></div>
              <div class="field" style="flex:1"><label>Y</label><input type="number" min={2} max={253} value={spawnY} onInput={(e) => setSpawnY(Number((e.target as HTMLInputElement).value))} /></div>
              <div class="field" style="flex:1"><label>Z</label><input type="number" value={spawnZ} onInput={(e) => setSpawnZ(Number((e.target as HTMLInputElement).value))} /></div>
            </div>
            <div class="row" style="justify-content:flex-end;margin-top:10px">
              <button class="btn" onClick={() => setSpawnOpen(false)}>取消</button>
              <button class="btn primary" disabled={busy} onClick={() => void handleSpawnSubmit()}>确认投放</button>
            </div>
          </div>
        </div>
      )}

      {/* OP Quota Modal */}
      {settingsOpen && settingsDraft && (
        <div class="ae-modal-backdrop" onClick={() => setSettingsOpen(false)}>
          <div class="ae-modal" style="max-width:440px" onClick={(e) => e.stopPropagation()}>
            <h3 style="margin-top:0;color:var(--cyan)">ext.vehicle 全局配额配置（OP）</h3>
            <div class="field">
              <label>单玩家无人机上限 (1..16)</label>
              <input type="number" min={1} max={16} value={settingsDraft.maxDronesPerPlayer}
                onInput={(e) => setSettingsDraft({ ...settingsDraft, maxDronesPerPlayer: Number((e.target as HTMLInputElement).value) })} />
            </div>
            <div class="field">
              <label>全服无人机上限 (1..64)</label>
              <input type="number" min={1} max={64} value={settingsDraft.maxDronesGlobal}
                onInput={(e) => setSettingsDraft({ ...settingsDraft, maxDronesGlobal: Number((e.target as HTMLInputElement).value) })} />
            </div>
            <div class="field">
              <label>移动视野最大半径 (6..32)</label>
              <input type="number" min={6} max={32} value={settingsDraft.maxMobileRadius}
                onInput={(e) => setSettingsDraft({ ...settingsDraft, maxMobileRadius: Number((e.target as HTMLInputElement).value) })} />
            </div>
            <div class="field">
              <label>单次最大飞行航程 (32..1024)</label>
              <input type="number" min={32} max={1024} value={settingsDraft.maxCommandDistance}
                onInput={(e) => setSettingsDraft({ ...settingsDraft, maxCommandDistance: Number((e.target as HTMLInputElement).value) })} />
            </div>
            <label class="rts-check" style="margin:10px 0 14px">
              <input type="checkbox" checked={settingsDraft.infiniteEnergy}
                onChange={(e) => setSettingsDraft({ ...settingsDraft, infiniteEnergy: (e.target as HTMLInputElement).checked })} />
              <span>开启无限能源模式（测试/创意服免耗电）</span>
            </label>
            <div class="row" style="justify-content:flex-end">
              <button class="btn" onClick={() => setSettingsOpen(false)}>取消</button>
              <button class="btn primary" disabled={busy} onClick={() => void saveOpSettings()}>保存配置</button>
            </div>
          </div>
        </div>
      )}
    </div>
  );
}
