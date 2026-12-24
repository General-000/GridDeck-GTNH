import { useEffect, useRef, useState } from 'preact/hooks';
import { socket } from '../../core/GridDeckSocket';
import { formatCompact } from '../../core/format';
import { tr } from '../../core/i18n';
import { PanelProps } from '../../core/panelRegistry';
import { asArr, asBool, asNum, asRec, asStr } from '../../core/parse';
import { usePolling } from '../../core/usePolling';
import {
  DroneInfo,
  DroneWaypoint,
  VehicleSettings,
  droneModeBadgeClass,
  droneModeLabel,
  isGroundRover
} from './VehicleTypes';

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
 * Standalone lazy-loaded {@code vehicle.hangar} panel for {@code ext.vehicle} (VEH-1 + VEH-2).
 * Supports both flying scout drones and heavy tracked ground rovers, including multi-waypoint
 * patrol editing and Web WASD / D-Pad direct manual driving.
 */
export default function VehicleHangarPanel({ hello, lang }: PanelProps) {
  const [drones, setDrones] = useState<DroneInfo[]>([]);
  const [rtsAvailable, setRtsAvailable] = useState(false);
  const [settings, setSettings] = useState<VehicleSettings | null>(null);
  const [classFilter, setClassFilter] = useState<'all' | 'air' | 'ground'>('all');
  const [selectedIds, setSelectedIds] = useState<string[]>([]);
  const [groups, setGroups] = useState<DroneGroupMap>(() => loadDroneGroups());
  const [busy, setBusy] = useState(false);
  const [banner, setBanner] = useState('');

  // Direct Drive cockpit state (VEH-2)
  const [kbDriveActive, setKbDriveActive] = useState(false);
  const driveKeysRef = useRef<Set<string>>(new Set());
  const drivePadRef = useRef<{ throttle: number; steer: number } | null>(null);

  // Flight / Drive target form
  const [tx, setTx] = useState('0');
  const [ty, setTy] = useState('70');
  const [tz, setTz] = useState('0');

  // Patrol waypoint editor
  const [patrolPoints, setPatrolPoints] = useState<DroneWaypoint[]>([]);
  const [patrolOpen, setPatrolOpen] = useState(false);

  // OP Spawn & Settings modals
  const [spawnOpen, setSpawnOpen] = useState(false);
  const [spawnClass, setSpawnClass] = useState<'air' | 'ground'>('ground');
  const [spawnDim, setSpawnDim] = useState(0);
  const [spawnX, setSpawnX] = useState(-1154);
  const [spawnY, setSpawnY] = useState(8);
  const [spawnZ, setSpawnZ] = useState(-1668);
  const [spawnTier, setSpawnTier] = useState(2);
  const [spawnName, setSpawnName] = useState(() => tr(lang, '工程履带一号', 'Tracked Rover #1'));

  const [settingsOpen, setSettingsOpen] = useState(false);
  const [settingsDraft, setSettingsDraft] = useState<VehicleSettings | null>(null);

  const initializedCoordsRef = useRef(false);

  const selectedDrones = drones.filter((d) => selectedIds.includes(d.droneId));
  const activeRover = selectedDrones.length === 1 && isGroundRover(selectedDrones[0]) && selectedDrones[0].loaded
    ? selectedDrones[0]
    : null;
  const activeRoverIdRef = useRef<string | null>(null);
  activeRoverIdRef.current = activeRover ? activeRover.droneId : null;

  async function fetchFleet() {
    try {
      const res = await socket.request('ext.vehicle.fleet.list', { payload: {} }, 4000);
      const p = asRec(res.payload ?? res);
      if (asBool(p.ok, true)) {
        const list = asArr(p.drones ?? p.vehicles) as DroneInfo[];
        setDrones(list);
        setRtsAvailable(asBool(p.rtsAvailable));
        if (p.settings && typeof p.settings === 'object') {
          setSettings(p.settings as VehicleSettings);
        }
        if (!initializedCoordsRef.current && list.length > 0) {
          initializedCoordsRef.current = true;
          setTx(String(Math.round(list[0].x)));
          setTy(String(Math.round(list[0].y + (isGroundRover(list[0]) ? 0 : 2))));
          setTz(String(Math.round(list[0].z)));
        }
      }
    } catch (e: unknown) {
      setBanner(
        tr(
          lang,
          `加载载具列表失败: ${e instanceof Error ? e.message : String(e)}`,
          `Failed to load fleet: ${e instanceof Error ? e.message : String(e)}`
        )
      );
    }
  }

  usePolling(() => fetchFleet(), 10000, { socket, enabled: true, immediate: true });

  useEffect(() => {
    const offTopic = socket.subscribeTopic('ext.vehicle:fleet:live');

    const offText = socket.onText((msg) => {
      if (msg.type === 'ext.vehicle.fleet.telemetry') {
        const p = asRec(msg.payload ?? msg);
        if (Array.isArray(p.drones)) {
          setDrones(p.drones as DroneInfo[]);
        } else if (Array.isArray(p.vehicles)) {
          setDrones(p.vehicles as DroneInfo[]);
        }
        if (typeof p.rtsAvailable === 'boolean') {
          setRtsAvailable(p.rtsAvailable);
        }
      }
    });

    return () => {
      offText();
      offTopic();
    };
  }, []);

  async function sendDrivePulse(droneId: string, throttle: number, steer: number, brake: boolean) {
    try {
      await socket.request('ext.vehicle.vehicle.drive', {
        payload: { droneId, throttle, steer, brake }
      }, 2000);
    } catch { /* ignore */ }
  }

  // Direct Drive keyboard + continuous 160ms pulse loop
  useEffect(() => {
    if (!activeRover) {
      setKbDriveActive(false);
      driveKeysRef.current.clear();
      drivePadRef.current = null;
      return;
    }

    const onKeyDown = (e: KeyboardEvent) => {
      if (!kbDriveActive) return;
      const tag = (e.target as HTMLElement | null)?.tagName;
      if (tag === 'INPUT' || tag === 'TEXTAREA' || tag === 'SELECT') return;
      const k = e.key.toLowerCase();
      if (k === 'escape') {
        setKbDriveActive(false);
        driveKeysRef.current.clear();
        if (activeRoverIdRef.current) void sendDrivePulse(activeRoverIdRef.current, 0, 0, true);
        return;
      }
      if (k === ' ') {
        e.preventDefault();
        driveKeysRef.current.clear();
        if (activeRoverIdRef.current) void sendDrivePulse(activeRoverIdRef.current, 0, 0, true);
        return;
      }
      if (['w', 'a', 's', 'd', 'arrowup', 'arrowdown', 'arrowleft', 'arrowright'].includes(k)) {
        e.preventDefault();
        driveKeysRef.current.add(k);
      }
    };
    const onKeyUp = (e: KeyboardEvent) => {
      const k = e.key.toLowerCase();
      driveKeysRef.current.delete(k);
    };
    const onBlur = () => {
      driveKeysRef.current.clear();
      drivePadRef.current = null;
      if (activeRoverIdRef.current) void sendDrivePulse(activeRoverIdRef.current, 0, 0, true);
    };

    window.addEventListener('keydown', onKeyDown);
    window.addEventListener('keyup', onKeyUp);
    window.addEventListener('blur', onBlur);
    const timer = window.setInterval(() => {
      const id = activeRoverIdRef.current;
      if (!id) return;
      let thr = 0;
      let str = 0;
      const pad = drivePadRef.current;
      if (pad) {
        thr = pad.throttle;
        str = pad.steer;
      } else if (kbDriveActive) {
        const ks = driveKeysRef.current;
        if (ks.has('w') || ks.has('arrowup')) thr += 1;
        if (ks.has('s') || ks.has('arrowdown')) thr -= 1;
        if (ks.has('a') || ks.has('arrowleft')) str -= 1;
        if (ks.has('d') || ks.has('arrowright')) str += 1;
      }
      if (thr !== 0 || str !== 0) {
        void sendDrivePulse(id, thr, str, false);
      }
    }, 160);

    return () => {
      window.removeEventListener('keydown', onKeyDown);
      window.removeEventListener('keyup', onKeyUp);
      window.removeEventListener('blur', onBlur);
      window.clearInterval(timer);
    };
  }, [activeRover?.droneId, kbDriveActive]);

  function toggleSelect(id: string) {
    setSelectedIds((prev) => prev.includes(id) ? prev.filter((x) => x !== id) : [...prev, id]);
  }

  function bindGroup(slot: number) {
    const next = { ...groups, [slot]: [...selectedIds] };
    setGroups(next);
    saveDroneGroups(next);
    setBanner(
      selectedIds.length > 0
        ? tr(lang, `已将 ${selectedIds.length} 台载具编入 [${slot}] 号编队`, `Assigned ${selectedIds.length} unit(s) to Squad [${slot}]`)
        : tr(lang, `已清空 [${slot}] 号编队`, `Cleared Squad [${slot}]`)
    );
  }

  function recallGroup(slot: number) {
    const ids = groups[slot] || [];
    if (ids.length === 0) return;
    setSelectedIds(ids);
  }

  async function sendCommand(action: string, extra: Record<string, unknown> = {}, overrideIds?: string[]) {
    const ids = overrideIds || selectedIds;
    if (ids.length === 0) {
      setBanner(tr(lang, '请先选择至少 1 台载具', 'Select at least 1 vehicle first'));
      return;
    }
    setBusy(true);
    try {
      const res = await socket.request('ext.vehicle.drone.command', {
        payload: { droneIds: ids, action, ...extra }
      }, 6000);
      const p = asRec(res.payload ?? res);
      if (!asBool(p.ok)) {
        setBanner(
          tr(
            lang,
            `指令失败 [${asStr(p.code, 'err')}]: ${asStr(p.message)}`,
            `Command failed [${asStr(p.code, 'err')}]: ${asStr(p.message)}`
          )
        );
      } else {
        const okC = asNum(p.succeeded, 0);
        const failC = asNum(p.failed, 0);
        const firstErr = asArr(p.results)
          .map((r) => asRec(r))
          .find((r) => !asBool(r.ok));
        const actionLabels: Record<string, string> = {
          move: tr(lang, '编队前往', 'Move Squad'),
          hover: tr(lang, '悬停/驻车', 'Hover / Park'),
          rth: tr(lang, '返航充电', 'Return to Base'),
          patrol_set: tr(lang, '启动巡航', 'Start Patrol'),
          patrol_clear: tr(lang, '清空巡航', 'Clear Patrol'),
          recall: tr(lang, '远程回收', 'Remote Recall')
        };
        const label = actionLabels[action] || action;
        const failDetail = firstErr ? asStr(firstErr.message ?? firstErr.code) : '';
        setBanner(
          tr(
            lang,
            `指令「${label}」完成：成功 ${okC} 台` + (failC > 0 ? `，失败 ${failC} 台 (${failDetail})` : ''),
            `Command "${label}" complete: ${okC} succeeded` + (failC > 0 ? `, ${failC} failed (${failDetail})` : '')
          )
        );
        if (action === 'recall') {
          setSelectedIds((prev) => prev.filter((id) => !ids.includes(id)));
        }
        void fetchFleet();
      }
    } catch (e: unknown) {
      setBanner(
        tr(
          lang,
          `请求异常: ${e instanceof Error ? e.message : String(e)}`,
          `Request error: ${e instanceof Error ? e.message : String(e)}`
        )
      );
    } finally {
      setBusy(false);
    }
  }

  async function handleRename(d: DroneInfo) {
    const next = window.prompt(tr(lang, '输入载具新名称（1..32 字符）：', 'Enter new vehicle name (1..32 chars):'), d.name);
    if (!next || !next.trim()) return;
    setBusy(true);
    try {
      const res = await socket.request('ext.vehicle.drone.rename', {
        payload: { droneId: d.droneId, name: next.trim() }
      }, 4000);
      const p = asRec(res.payload ?? res);
      setBanner(
        asBool(p.ok)
          ? tr(lang, `已重命名为「${next.trim()}」`, `Renamed to "${next.trim()}"`)
          : tr(lang, `改名失败: ${asStr(p.message)}`, `Rename failed: ${asStr(p.message)}`)
      );
      void fetchFleet();
    } catch (e: unknown) {
      setBanner(
        tr(
          lang,
          `改名异常: ${e instanceof Error ? e.message : String(e)}`,
          `Rename error: ${e instanceof Error ? e.message : String(e)}`
        )
      );
    } finally {
      setBusy(false);
    }
  }

  async function handleSpawnSubmit() {
    setBusy(true);
    try {
      const res = await socket.request('ext.vehicle.drone.spawn', {
        payload: {
          dim: spawnDim, x: spawnX, y: spawnY, z: spawnZ,
          tier: spawnTier, vehicleClass: spawnClass, name: spawnName.trim()
        }
      }, 5000);
      const p = asRec(res.payload ?? res);
      if (!asBool(p.ok)) {
        setBanner(
          tr(
            lang,
            `投放失败 [${asStr(p.code, 'err')}]: ${asStr(p.message)}`,
            `Spawn failed [${asStr(p.code, 'err')}]: ${asStr(p.message)}`
          )
        );
      } else {
        setBanner(asStr(p.message, tr(lang, '投放成功', 'Vehicle spawned')));
        setSpawnOpen(false);
        void fetchFleet();
      }
    } catch (e: unknown) {
      setBanner(
        tr(
          lang,
          `投放异常: ${e instanceof Error ? e.message : String(e)}`,
          `Spawn error: ${e instanceof Error ? e.message : String(e)}`
        )
      );
    } finally {
      setBusy(false);
    }
  }

  async function saveOpSettings() {
    if (!settingsDraft) return;
    setBusy(true);
    try {
      const res = await socket.request('ext.vehicle.settings.set', { payload: settingsDraft }, 4000);
      const p = asRec(res.payload ?? res);
      if (p.maxDronesGlobal !== undefined) {
        setSettings(p as unknown as VehicleSettings);
        setSettingsOpen(false);
        setBanner(tr(lang, '已更新全局载具配额与能源策略', 'Updated global vehicle quotas and energy policy'));
      }
    } catch (e: unknown) {
      setBanner(
        tr(
          lang,
          `保存设置失败: ${e instanceof Error ? e.message : String(e)}`,
          `Failed to save settings: ${e instanceof Error ? e.message : String(e)}`
        )
      );
    } finally {
      setBusy(false);
    }
  }

  const airCount = drones.filter((d) => !isGroundRover(d)).length;
  const groundCount = drones.filter((d) => isGroundRover(d)).length;
  const onlineCount = drones.filter((d) => d.loaded).length;
  const filteredDrones = drones.filter((d) => {
    if (classFilter === 'air') return !isGroundRover(d);
    if (classFilter === 'ground') return isGroundRover(d);
    return true;
  });

  function holdPad(throttle: number, steer: number) {
    if (!activeRover) return;
    drivePadRef.current = { throttle, steer };
    void sendDrivePulse(activeRover.droneId, throttle, steer, false);
  }
  function releasePad() {
    drivePadRef.current = null;
    if (activeRover) void sendDrivePulse(activeRover.droneId, 0, 0, true);
  }

  return (
    <div style="display:flex;flex-direction:column;gap:12px">
      {/* Top Fleet Status Bar */}
      <div class="card" style="display:flex;flex-wrap:wrap;align-items:center;justify-content:space-between;gap:10px;padding:12px 14px">
        <div class="row" style="gap:8px;flex-wrap:wrap">
          <strong style="font-size:1.07rem;color:var(--cyan)">
            ✈/🚜 {tr(lang, '载具与无人机机库', 'Vehicle & Drone Hangar')}
          </strong>
          <span class="badge b-info">
            {tr(
              lang,
              `总计 ${drones.length}（空 ${airCount} / 陆 ${groundCount}）· 在线 ${onlineCount}`,
              `Total ${drones.length} (Air ${airCount} / Ground ${groundCount}) · Online ${onlineCount}`
            )}
          </span>
          <span class={`badge ${rtsAvailable ? 'b-ok' : 'b-warn'}`}>
            {rtsAvailable
              ? tr(lang, 'RTS 移动锚点已联动', 'RTS Mobile Anchors Linked')
              : tr(lang, '独立运行模式（未启用 RTS）', 'Standalone Mode (RTS Disabled)')}
          </span>
          {settings?.infiniteEnergy && (
            <span class="badge b-warn">{tr(lang, '管理员无限能源', 'OP Infinite Energy')}</span>
          )}
        </div>
        <div class="row" style="gap:6px;flex-wrap:wrap">
          <button type="button" class={`btn ${classFilter === 'all' ? 'active' : ''}`} onClick={() => setClassFilter('all')}>
            {tr(lang, '全部', 'All')}
          </button>
          <button type="button" class={`btn ${classFilter === 'air' ? 'active' : ''}`} onClick={() => setClassFilter('air')}>
            ✈ {tr(lang, '空中', 'Air')} ({airCount})
          </button>
          <button type="button" class={`btn ${classFilter === 'ground' ? 'active' : ''}`} onClick={() => setClassFilter('ground')}>
            🚜 {tr(lang, '陆地', 'Ground')} ({groundCount})
          </button>
          <button type="button" class="btn" onClick={() => void fetchFleet()}>
            {tr(lang, '刷新', 'Refresh')}
          </button>
          <button
            type="button"
            class="btn"
            onClick={() => setSelectedIds(filteredDrones.filter((d) => d.loaded).map((d) => d.droneId))}
          >
            {tr(lang, '全选在线', 'Select Online')}
          </button>
          <button type="button" class="btn" onClick={() => setSelectedIds([])}>
            {tr(lang, '清空', 'Clear')}
          </button>
          {hello.user.op && (
            <>
              <button type="button" class="btn primary" onClick={() => setSpawnOpen(true)}>
                + {tr(lang, '投放载具', 'Spawn Vehicle')}
              </button>
              <button
                type="button"
                class="btn"
                onClick={() => {
                  setSettingsDraft(settings ? { ...settings } : null);
                  setSettingsOpen(true);
                }}
              >
                {tr(lang, '载具配额', 'Quotas')}
              </button>
            </>
          )}
        </div>
      </div>

      {banner && (
        <div class="card" style="padding:8px 12px;border-color:var(--cyan);display:flex;justify-content:space-between;align-items:center">
          <span>{banner}</span>
          <button type="button" class="btn" style="padding:2px 8px;font-size:0.88rem" onClick={() => setBanner('')}>
            {tr(lang, '关闭', 'Close')}
          </button>
        </div>
      )}

      {/* VEH-2 Ground Rover Direct-Drive Cockpit */}
      {activeRover && (
        <div class="card" style="padding:12px 14px;border-color:var(--amber);display:flex;flex-wrap:wrap;align-items:center;justify-content:space-between;gap:14px">
          <div style="flex:1;min-width:240px">
            <div class="row" style="gap:8px;margin-bottom:6px">
              <strong style="color:var(--amber)">
                🎮 {tr(lang, '陆地载具方向直控驾驶台', 'Ground Rover Direct-Drive Cockpit')} · {activeRover.name}
              </strong>
              <span class={`badge ${droneModeBadgeClass(activeRover.mode)}`}>
                {droneModeLabel(activeRover.mode, 'ground', lang)}
              </span>
            </div>
            <div class="muted" style="font-size:0.88rem;line-height:1.6">
              {tr(lang, '坐标', 'Pos')}{' '}
              <code style="color:var(--text)">
                {tr(lang, '维度', 'Dim')} {activeRover.dim} ({activeRover.x.toFixed(1)}, {activeRover.y.toFixed(1)}, {activeRover.z.toFixed(1)})
              </code>{' '}
              · {tr(lang, '航向', 'Heading')}{' '}
              <code style="color:var(--amber)">{Math.round(activeRover.yaw)}°</code> ·{' '}
              {tr(lang, '状态', 'Status')}: {activeRover.statusNote}{' '}
              {tr(
                lang,
                '（松键 0.65s 自动安全制动，自动防悬崖/熔岩/未加载区块）',
                '(Auto-brakes 0.65s after release; cliff, lava & unloaded-chunk protection active)'
              )}
            </div>
            <div class="row" style="gap:8px;margin-top:8px">
              <button
                type="button"
                class={`btn ${kbDriveActive ? 'primary' : ''}`}
                onClick={() => setKbDriveActive((v) => !v)}
              >
                {kbDriveActive
                  ? tr(lang, '⌨ 键盘 WASD 直控已激活（按 Esc 退出）', '⌨ Keyboard WASD Active (Esc to Exit)')
                  : tr(lang, '⌨ 开启键盘 WASD 直控', '⌨ Enable Keyboard WASD Drive')}
              </button>
              <button type="button" class="btn danger" onClick={() => void sendDrivePulse(activeRover.droneId, 0, 0, true)}>
                ⛔ {tr(lang, '紧急驻车 (Space)', 'Emergency Brake (Space)')}
              </button>
            </div>
          </div>

          <div class="veh-dpad" style="margin-top:0">
            <div />
            <button
              type="button"
              class="btn"
              onPointerDown={() => holdPad(1, 0)}
              onPointerUp={releasePad}
              onPointerLeave={releasePad}
              onClick={() => void sendDrivePulse(activeRover.droneId, 1, 0, false)}
            >▲ W</button>
            <div />
            <button
              type="button"
              class="btn"
              onPointerDown={() => holdPad(0, -1)}
              onPointerUp={releasePad}
              onPointerLeave={releasePad}
              onClick={() => void sendDrivePulse(activeRover.droneId, 0, -1, false)}
            >◀ A</button>
            <button type="button" class="btn danger" onClick={() => void sendDrivePulse(activeRover.droneId, 0, 0, true)}>
              ■ {tr(lang, '停', 'STOP')}
            </button>
            <button
              type="button"
              class="btn"
              onPointerDown={() => holdPad(0, 1)}
              onPointerUp={releasePad}
              onPointerLeave={releasePad}
              onClick={() => void sendDrivePulse(activeRover.droneId, 0, 1, false)}
            >▶ D</button>
            <div />
            <button
              type="button"
              class="btn"
              onPointerDown={() => holdPad(-1, 0)}
              onPointerUp={releasePad}
              onPointerLeave={releasePad}
              onClick={() => void sendDrivePulse(activeRover.droneId, -1, 0, false)}
            >▼ S</button>
            <div />
          </div>
        </div>
      )}

      {/* Command Deck & Fleet Groups */}
      <div class="card" style="padding:12px 14px;display:flex;flex-direction:column;gap:10px">
        <div class="row" style="justify-content:space-between;flex-wrap:wrap;gap:8px">
          <div class="row" style="gap:5px;flex-wrap:wrap">
            <span class="muted" style="font-size:0.88rem">{tr(lang, '载具编队', 'Squads')}</span>
            {[1, 2, 3, 4, 5, 6, 7, 8, 9].map((slot) => {
              const cnt = (groups[slot] || []).length;
              return (
                <button
                  key={slot}
                  type="button"
                  class={`rts-grp-btn ${cnt > 0 ? 'has-units' : ''}`}
                  title={tr(
                    lang,
                    `单击选中 [${slot}] 号编队，右键绑定当前选中载具`,
                    `Left-click to select Squad [${slot}]; right-click to assign current selection`
                  )}
                  onClick={() => recallGroup(slot)}
                  onContextMenu={(e) => { e.preventDefault(); bindGroup(slot); }}
                >
                  <span>{slot}</span>
                  {cnt > 0 && <span class="rts-grp-cnt">{cnt}</span>}
                </button>
              );
            })}
            <span class="muted" style="font-size:0.85rem;margin-left:4px">
              {tr(lang, '（右键槽位绑定当前选中）', '(Right-click slot to bind selection)')}
            </span>
          </div>
          <span class={`badge ${selectedIds.length > 0 ? 'b-ok' : ''}`}>
            {tr(lang, `已选 ${selectedIds.length} 台`, `${selectedIds.length} Selected`)}
          </span>
        </div>

        <div class="row" style="gap:8px;flex-wrap:wrap;align-items:flex-end">
          <div class="field" style="margin:0;width:96px">
            <label style="font-size:0.85rem">{tr(lang, '目标 X', 'Target X')}</label>
            <input type="number" value={tx} onInput={(e) => setTx((e.target as HTMLInputElement).value)} />
          </div>
          <div class="field" style="margin:0;width:84px">
            <label style="font-size:0.85rem">{tr(lang, '高度 Y', 'Alt Y')}</label>
            <input type="number" min={1} max={254} value={ty} onInput={(e) => setTy((e.target as HTMLInputElement).value)} />
          </div>
          <div class="field" style="margin:0;width:96px">
            <label style="font-size:0.85rem">{tr(lang, '目标 Z', 'Target Z')}</label>
            <input type="number" value={tz} onInput={(e) => setTz((e.target as HTMLInputElement).value)} />
          </div>
          <button
            type="button"
            class="btn primary"
            disabled={busy || selectedIds.length === 0}
            onClick={() => void sendCommand('move', { x: Number(tx), y: Number(ty), z: Number(tz) })}
          >
            ➤ {tr(lang, '编队前往坐标', 'Move to Coords')}
          </button>
          <button type="button" class="btn" disabled={busy || selectedIds.length === 0} onClick={() => void sendCommand('hover')}>
            ⏸ {tr(lang, '悬停/驻车', 'Hover / Park')}
          </button>
          <button type="button" class="btn" disabled={busy || selectedIds.length === 0} onClick={() => void sendCommand('rth')}>
            ⌂ {tr(lang, '一键返航充电', 'Return & Charge')}
          </button>
          <button
            type="button"
            class="btn"
            disabled={busy || selectedIds.length === 0}
            onClick={() => {
              if (patrolPoints.length === 0) {
                const baseX = Number(tx) || 0;
                const baseY = Number(ty) || 64;
                const baseZ = Number(tz) || 0;
                setPatrolPoints([
                  { x: baseX, y: baseY, z: baseZ, label: tr(lang, '路径点 A', 'Waypoint A') },
                  { x: baseX + 10, y: baseY, z: baseZ + 10, label: tr(lang, '路径点 B', 'Waypoint B') }
                ]);
              }
              setPatrolOpen((v) => !v);
            }}
          >
            ⟳ {tr(lang, '多点路径巡航', 'Waypoint Patrol')}
          </button>
          <button
            type="button"
            class="btn danger"
            disabled={busy || selectedIds.length === 0}
            onClick={() => {
              if (
                window.confirm(
                  tr(
                    lang,
                    `确认回收并注销选中的 ${selectedIds.length} 台载具？`,
                    `Recall and deregister the ${selectedIds.length} selected vehicle(s)?`
                  )
                )
              ) {
                void sendCommand('recall');
              }
            }}
          >
            ✕ {tr(lang, '远程回收', 'Remote Recall')}
          </button>
        </div>

        {patrolOpen && (
          <div class="rts-note-box" style="margin-top:4px;display:flex;flex-direction:column;gap:6px">
            <div class="row" style="justify-content:space-between">
              <strong style="font-size:0.92rem;color:var(--cyan)">
                {tr(
                  lang,
                  '循环路径点巡航（陆地载具全型号 / 空中 Mk.II 支持，最多 16 点）',
                  'Looping Waypoint Patrol (All Rovers / Air Mk.II, up to 16 points)'
                )}
              </strong>
              <button
                type="button"
                class="btn"
                style="padding:3px 8px;font-size:0.85rem"
                onClick={() =>
                  setPatrolPoints((p) => [
                    ...p,
                    {
                      x: Number(tx) || 0,
                      y: Number(ty) || 64,
                      z: Number(tz) || 0,
                      label: tr(lang, `路径点 ${p.length + 1}`, `Waypoint ${p.length + 1}`)
                    }
                  ])
                }
              >
                + {tr(lang, '添加路径点', 'Add Waypoint')}
              </button>
            </div>
            {patrolPoints.map((wp, idx) => (
              <div key={idx} class="row" style="gap:6px;flex-wrap:wrap">
                <span class="muted" style="width:42px;font-size:0.88rem">#{idx + 1}</span>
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
                <input
                  type="text"
                  style="width:120px"
                  value={wp.label || ''}
                  placeholder={tr(lang, '备注', 'Label')}
                  onInput={(e) => {
                    const v = (e.target as HTMLInputElement).value;
                    setPatrolPoints((prev) => prev.map((it, i) => i === idx ? { ...it, label: v } : it));
                  }}
                />
                <button
                  type="button"
                  class="btn"
                  style="padding:3px 7px;font-size:0.85rem"
                  onClick={() => setPatrolPoints((prev) => prev.filter((_, i) => i !== idx))}
                >
                  {tr(lang, '删除', 'Remove')}
                </button>
              </div>
            ))}
            <div class="row" style="gap:6px;margin-top:4px">
              <button
                type="button"
                class="btn primary"
                disabled={busy || patrolPoints.length < 2}
                onClick={() => void sendCommand('patrol_set', { waypoints: patrolPoints })}
              >
                {tr(lang, '启动循环巡航', 'Start Patrol Loop')}
              </button>
              <button type="button" class="btn" disabled={busy} onClick={() => void sendCommand('patrol_clear')}>
                {tr(lang, '清空巡航路径', 'Clear Patrol')}
              </button>
            </div>
          </div>
        )}
      </div>

      {/* Mixed Air & Ground Fleet Grid */}
      {filteredDrones.length === 0 ? (
        <div class="card muted" style="padding:36px;text-align:center;line-height:1.8">
          <div style="font-size:1.07rem;color:var(--cyan);font-weight:700;margin-bottom:6px">
            {tr(lang, '暂无匹配的已部署载具', 'No Deployed Vehicles Found')}
          </div>
          <div>
            {tr(
              lang,
              '在游戏中手持「侦察无人机」或「重型履带巡逻/勘探车」右键部署，或由管理员点击右上角「+ 投放载具」。',
              'Right-click in-game with a Scout Drone or Heavy Tracked Rover item to deploy, or click "+ Spawn Vehicle" (OP).'
            )}
          </div>
        </div>
      ) : (
        <div class="veh-grid">
          {filteredDrones.map((d) => {
            const sel = selectedIds.includes(d.droneId);
            const gnd = isGroundRover(d);
            return (
              <div
                key={d.droneId}
                class={`card veh-card ${sel ? 'selected' : ''}`}
                onClick={() => toggleSelect(d.droneId)}
              >
                <div class="row" style="justify-content:space-between;align-items:flex-start;margin-bottom:8px">
                  <div>
                    <div style="font-weight:700;font-size:1.04rem;display:flex;align-items:center;gap:6px;flex-wrap:wrap">
                      <span>{gnd ? '🚜' : '✈'} {d.name}</span>
                      <span class={`badge ${gnd ? 'b-warn' : 'b-info'}`}>
                        {gnd ? tr(lang, `陆地 Mk.${d.tier}`, `Ground Mk.${d.tier}`) : tr(lang, `空中 Mk.${d.tier}`, `Air Mk.${d.tier}`)}
                      </span>
                    </div>
                    <div class="muted" style="font-size:0.85rem;font-family:var(--mono);margin-top:2px">
                      {d.droneId} · {tr(lang, '所有者', 'Owner')} {d.owner || '-'}
                    </div>
                  </div>
                  <span class={`badge ${d.loaded ? droneModeBadgeClass(d.mode) : ''}`}>
                    {d.loaded ? droneModeLabel(d.mode, d.vehicleClass, lang) : tr(lang, '未加载区块', 'Unloaded Chunk')}
                  </span>
                </div>

                <div class="rts-kv-list" style="margin-top:4px">
                  <div>
                    <span class="muted">{tr(lang, '当前位置', 'Position')}</span>
                    <span style="font-family:var(--mono)">
                      {tr(lang, '维度', 'Dim')} {d.dim} ({d.x.toFixed(1)}, {d.y.toFixed(1)}, {d.z.toFixed(1)})
                    </span>
                  </div>
                  <div>
                    <span class="muted">{tr(lang, '基座 / 视野 / 航向', 'Home / Vision / Yaw')}</span>
                    <span style="font-family:var(--mono)">
                      ({Math.round(d.homeX)},{Math.round(d.homeZ)}) · r={d.radius} · {Math.round(d.yaw)}°
                    </span>
                  </div>
                  <div>
                    <span class="muted">{tr(lang, '状态备注', 'Note')}</span>
                    <span>{d.statusNote || '-'}</span>
                  </div>
                  {d.anchorId && (
                    <div>
                      <span class="muted">{tr(lang, 'RTS 移动锚点', 'RTS Mobile Anchor')}</span>
                      <span class="badge b-ok" style="font-size:0.85rem">{d.anchorId}</span>
                    </div>
                  )}
                </div>

                <div style="margin-top:8px">
                  <div class="row" style="justify-content:space-between;font-size:0.85rem;margin-bottom:3px">
                    <span class="muted">
                      {tr(lang, '电池续航', 'Battery')} {d.charging ? tr(lang, '⚡充电中', '⚡Charging') : ''}
                    </span>
                    <span style="font-family:var(--mono)">
                      {d.energyPct}% ({formatCompact(d.energy)}/{formatCompact(d.maxEnergy)})
                    </span>
                  </div>
                  <div class="rts-progress-track">
                    <div
                      class="rts-progress-fill"
                      style={`width:${d.energyPct}%;background:${d.energyPct < 20 ? '#f87171' : (gnd ? 'linear-gradient(90deg,#f59e0b,#34d399)' : 'linear-gradient(90deg,#06b6d4,#34d399)')}`}
                    />
                  </div>
                </div>

                <div class="row" style="gap:5px;margin-top:10px" onClick={(e) => e.stopPropagation()}>
                  {gnd && (
                    <button
                      type="button"
                      class="btn primary"
                      style="padding:3px 7px;font-size:0.85rem"
                      disabled={busy || !d.loaded}
                      onClick={() => { setSelectedIds([d.droneId]); setKbDriveActive(true); }}
                    >
                      🎮 {tr(lang, '直控', 'Drive')}
                    </button>
                  )}
                  <button
                    type="button"
                    class="btn"
                    style="padding:3px 7px;font-size:0.85rem"
                    disabled={busy || !d.loaded}
                    onClick={() => {
                      setTx(String(Math.round(d.x)));
                      setTy(String(Math.round(d.y)));
                      setTz(String(Math.round(d.z)));
                      setSelectedIds([d.droneId]);
                    }}
                  >
                    {tr(lang, '填坐标', 'Copy Pos')}
                  </button>
                  <button
                    type="button"
                    class="btn"
                    style="padding:3px 7px;font-size:0.85rem"
                    disabled={busy || !d.loaded}
                    onClick={() => void sendCommand('hover', {}, [d.droneId])}
                  >
                    {gnd ? tr(lang, '驻车', 'Park') : tr(lang, '悬停', 'Hover')}
                  </button>
                  <button
                    type="button"
                    class="btn"
                    style="padding:3px 7px;font-size:0.85rem"
                    disabled={busy || !d.loaded}
                    onClick={() => void sendCommand('rth', {}, [d.droneId])}
                  >
                    {tr(lang, '返航', 'RTH')}
                  </button>
                  <button
                    type="button"
                    class="btn"
                    style="padding:3px 7px;font-size:0.85rem"
                    disabled={busy || !d.loaded}
                    onClick={() => void handleRename(d)}
                  >
                    {tr(lang, '改名', 'Rename')}
                  </button>
                </div>
              </div>
            );
          })}
        </div>
      )}

      {/* OP Spawn Modal */}
      {spawnOpen && (
        <div
          class="ae-modal-backdrop"
          role="dialog"
          aria-modal="true"
          aria-label={tr(lang, '投放空中 / 陆地载具', 'Spawn Air / Ground Vehicle')}
          onClick={() => setSpawnOpen(false)}
        >
          <div class="ae-modal" style="max-width:460px" onClick={(e) => e.stopPropagation()}>
            <h3 style="margin-top:0;color:var(--cyan)">
              {tr(lang, '投放空中 / 陆地载具（管理员）', 'Spawn Air / Ground Vehicle (OP)')}
            </h3>
            <div class="field">
              <label>{tr(lang, '载具类型', 'Vehicle Class')}</label>
              <select value={spawnClass} onChange={(e) => {
                const v = (e.target as HTMLSelectElement).value as 'air' | 'ground';
                setSpawnClass(v);
                setSpawnName(v === 'ground' ? tr(lang, '工程履带一号', 'Tracked Rover #1') : tr(lang, '侦察无人机', 'Scout Drone'));
              }}>
                <option value="ground">
                  🚜 {tr(lang, '陆地履带载具（爬阶 / 路径点 / 网页 WASD 直控）', 'Tracked Ground Rover (Step-climb / Patrol / Web WASD)')}
                </option>
                <option value="air">
                  ✈ {tr(lang, '飞行悬停无人机（3D 越障 / 空中侦察）', 'Flying Scout Drone (3D Flight / Aerial Recon)')}
                </option>
              </select>
            </div>
            <div class="field">
              <label>{tr(lang, '载具名称', 'Vehicle Name')}</label>
              <input type="text" value={spawnName} onInput={(e) => setSpawnName((e.target as HTMLInputElement).value)} />
            </div>
            <div class="row" style="gap:8px">
              <div class="field" style="flex:1">
                <label>{tr(lang, '型号', 'Tier')}</label>
                <select value={spawnTier} onChange={(e) => setSpawnTier(Number((e.target as HTMLSelectElement).value))}>
                  {spawnClass === 'ground' ? (
                    <>
                      <option value={1}>{tr(lang, 'Mk.I 重型巡逻车（r=14 · 600K）', 'Mk.I Heavy Patrol Rover (r=14 · 600K)')}</option>
                      <option value={2}>{tr(lang, 'Mk.II 重型工程车（r=18 · 1.5M）', 'Mk.II Heavy Engineering Rover (r=18 · 1.5M)')}</option>
                    </>
                  ) : (
                    <>
                      <option value={1}>{tr(lang, 'Mk.I 基础侦察机（r=12 · 100K）', 'Mk.I Scout Drone (r=12 · 100K)')}</option>
                      <option value={2}>{tr(lang, 'Mk.II 工业巡检机（r=16 · 400K）', 'Mk.II Industrial Drone (r=16 · 400K)')}</option>
                    </>
                  )}
                </select>
              </div>
              <div class="field" style="width:90px">
                <label>{tr(lang, '维度', 'Dim')}</label>
                <input type="number" value={spawnDim} onInput={(e) => setSpawnDim(Number((e.target as HTMLInputElement).value))} />
              </div>
            </div>
            <div class="row" style="gap:8px">
              <div class="field" style="flex:1"><label>X</label><input type="number" value={spawnX} onInput={(e) => setSpawnX(Number((e.target as HTMLInputElement).value))} /></div>
              <div class="field" style="flex:1"><label>Y</label><input type="number" min={2} max={253} value={spawnY} onInput={(e) => setSpawnY(Number((e.target as HTMLInputElement).value))} /></div>
              <div class="field" style="flex:1"><label>Z</label><input type="number" value={spawnZ} onInput={(e) => setSpawnZ(Number((e.target as HTMLInputElement).value))} /></div>
            </div>
            <div class="row" style="justify-content:flex-end;margin-top:10px">
              <button type="button" class="btn" onClick={() => setSpawnOpen(false)}>{tr(lang, '取消', 'Cancel')}</button>
              <button type="button" class="btn primary" disabled={busy} onClick={() => void handleSpawnSubmit()}>
                {tr(lang, '确认投放', 'Spawn')}
              </button>
            </div>
          </div>
        </div>
      )}

      {/* OP Quota Modal */}
      {settingsOpen && settingsDraft && (
        <div
          class="ae-modal-backdrop"
          role="dialog"
          aria-modal="true"
          aria-label={tr(lang, '载具全局配额配置', 'Global Vehicle Quotas')}
          onClick={() => setSettingsOpen(false)}
        >
          <div class="ae-modal" style="max-width:440px" onClick={(e) => e.stopPropagation()}>
            <h3 style="margin-top:0;color:var(--cyan)">
              {tr(lang, '载具全局配额配置（管理员）', 'Global Vehicle Quotas (OP)')}
            </h3>
            <div class="field">
              <label>{tr(lang, '单玩家载具上限 (1..16)', 'Max Vehicles per Player (1..16)')}</label>
              <input type="number" min={1} max={16} value={settingsDraft.maxDronesPerPlayer}
                onInput={(e) => setSettingsDraft({ ...settingsDraft, maxDronesPerPlayer: Number((e.target as HTMLInputElement).value) })} />
            </div>
            <div class="field">
              <label>{tr(lang, '全服载具上限 (1..64)', 'Max Global Vehicles (1..64)')}</label>
              <input type="number" min={1} max={64} value={settingsDraft.maxDronesGlobal}
                onInput={(e) => setSettingsDraft({ ...settingsDraft, maxDronesGlobal: Number((e.target as HTMLInputElement).value) })} />
            </div>
            <div class="field">
              <label>{tr(lang, '移动视野最大半径 (6..32)', 'Max Mobile Vision Radius (6..32)')}</label>
              <input type="number" min={6} max={32} value={settingsDraft.maxMobileRadius}
                onInput={(e) => setSettingsDraft({ ...settingsDraft, maxMobileRadius: Number((e.target as HTMLInputElement).value) })} />
            </div>
            <div class="field">
              <label>{tr(lang, '单次最大航程 (32..1024)', 'Max Command Distance (32..1024)')}</label>
              <input type="number" min={32} max={1024} value={settingsDraft.maxCommandDistance}
                onInput={(e) => setSettingsDraft({ ...settingsDraft, maxCommandDistance: Number((e.target as HTMLInputElement).value) })} />
            </div>
            <label class="rts-check" style="margin:10px 0 14px">
              <input type="checkbox" checked={settingsDraft.infiniteEnergy}
                onChange={(e) => setSettingsDraft({ ...settingsDraft, infiniteEnergy: (e.target as HTMLInputElement).checked })} />
              <span>{tr(lang, '开启无限能源模式（测试/创意服免耗电）', 'Enable Infinite Energy (Creative / Test mode)')}</span>
            </label>
            <div class="row" style="justify-content:flex-end">
              <button type="button" class="btn" onClick={() => setSettingsOpen(false)}>{tr(lang, '取消', 'Cancel')}</button>
              <button type="button" class="btn primary" disabled={busy} onClick={() => void saveOpSettings()}>
                {tr(lang, '保存配置', 'Save Settings')}
              </button>
            </div>
          </div>
        </div>
      )}
    </div>
  );
}
