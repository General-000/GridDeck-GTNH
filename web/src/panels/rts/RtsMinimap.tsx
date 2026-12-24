import { useEffect, useRef } from 'preact/hooks';
import { tr } from '../../core/i18n';
import { UiLang } from '../../core/panelRegistry';
import { RtsAnchorInfo, RtsEntityMarker, RtsMachineOverlay, RtsMarkerInfo } from './RtsBinaryDecoder';
import { FogColumn } from './RtsFogMemory';
import { RtsDroneOverlay } from './RtsSceneRenderer';

interface RtsMinimapProps {
  lang?: UiLang;
  originX: number;
  originZ: number;
  dim: number;
  effectiveRadius: number;
  maxRadius: number;
  cameraRelX: number;
  cameraRelZ: number;
  cameraYaw: number;
  cameraHalfSpan: number;
  fogMemory: Map<string, FogColumn>;
  liveColumns: Map<string, FogColumn>;
  machines: RtsMachineOverlay[];
  entities: RtsEntityMarker[];
  markers: RtsMarkerInfo[];
  mobileAnchors: RtsAnchorInfo[];
  drones?: RtsDroneOverlay[];
  selectedDroneIds?: string[];
  renderTick: number;
  onJumpToRelative: (relX: number, relZ: number) => void;
}

const SIZE = 184;

const STATUS_DOT: Record<number, string> = {
  0: '#38bdf8', // idle
  1: '#22c55e', // running
  2: '#f59e0b', // warning
  3: '#ef4444', // error
  4: '#64748b', // disabled
  5: '#94a3b8'  // pipe
};

/**
 * Classic RTS bottom-right 2D Tactical Minimap with 3-tier Fog of War:
 * - Unexplored: deep obsidian (#060b16)
 * - Explored memory (outside current effectiveRadius): dimmed slate-tinted history
 * - Live vision (inside cylinder r): bright terrain + real-time machines/entities/markers/camera frustum
 * Click or drag anywhere to jump the 3D camera immediately.
 */
export function RtsMinimap(props: RtsMinimapProps) {
  const canvasRef = useRef<HTMLCanvasElement | null>(null);
  const draggingRef = useRef(false);

  const mapSpanRadius = Math.max(24, Math.max(props.effectiveRadius, props.maxRadius) + 8);

  useEffect(() => {
    const canvas = canvasRef.current;
    if (!canvas) return;
    const ctx = canvas.getContext('2d');
    if (!ctx) return;

    const scale = (SIZE / 2) / mapSpanRadius;
    const cx = SIZE / 2;
    const cy = SIZE / 2;

    // 1. Tier-0 Fog: Unexplored void
    ctx.fillStyle = '#050a14';
    ctx.fillRect(0, 0, SIZE, SIZE);

    // Subtle tactical radar grid
    ctx.strokeStyle = 'rgba(34, 211, 238, 0.08)';
    ctx.lineWidth = 1;
    for (let g = 1; g < 4; g++) {
      const p = (SIZE / 4) * g;
      ctx.beginPath(); ctx.moveTo(p, 0); ctx.lineTo(p, SIZE); ctx.stroke();
      ctx.beginPath(); ctx.moveTo(0, p); ctx.lineTo(SIZE, p); ctx.stroke();
    }

    const rSq = props.effectiveRadius * props.effectiveRadius;
    const cellPx = Math.max(1.6, scale * 1.15);

    // 2. Tier-1 Fog (dimmed memory) + Tier-2 Live Vision (full brightness inside cylinder)
    props.fogMemory.forEach((col, key) => {
      const comma = key.indexOf(',');
      if (comma < 0) return;
      const wx = Number(key.slice(0, comma));
      const wz = Number(key.slice(comma + 1));
      const dx = wx - props.originX;
      const dz = wz - props.originZ;
      const sx = cx + dx * scale;
      const sy = cy + dz * scale;
      if (sx < -2 || sx > SIZE + 2 || sy < -2 || sy > SIZE + 2) return;

      const inLive = (dx * dx + dz * dz <= rSq) && props.liveColumns.has(key);
      let r = (col.rgb >> 16) & 0xff;
      let g = (col.rgb >> 8) & 0xff;
      let b = col.rgb & 0xff;
      if (!inLive) {
        // Dimmed fog-of-war memory tone
        const gray = (r * 0.3 + g * 0.59 + b * 0.11);
        r = Math.round(gray * 0.36);
        g = Math.round(gray * 0.42);
        b = Math.round(gray * 0.52);
      }
      ctx.fillStyle = `rgb(${r},${g},${b})`;
      ctx.fillRect(sx - cellPx * 0.5, sy - cellPx * 0.5, cellPx, cellPx);
    });

    // 3. Primary circular vision ring
    ctx.strokeStyle = 'rgba(34, 211, 238, 0.85)';
    ctx.lineWidth = 1.4;
    ctx.beginPath();
    ctx.arc(cx, cy, props.effectiveRadius * scale, 0, Math.PI * 2);
    ctx.stroke();

    // 4. Mobile anchor rings (rts.anchor.v1)
    for (const ma of props.mobileAnchors) {
      if (ma.kind !== 'mobile' || ma.dim !== props.dim) continue;
      const mx = cx + (ma.x - props.originX) * scale;
      const my = cy + (ma.z - props.originZ) * scale;
      ctx.strokeStyle = 'rgba(232, 121, 249, 0.9)';
      ctx.lineWidth = 1.2;
      ctx.beginPath();
      ctx.arc(mx, my, ma.radius * scale, 0, Math.PI * 2);
      ctx.stroke();
    }

    // 5. Machine dots (non-pipe)
    for (const m of props.machines) {
      if (m.kindCode === 3) continue;
      const mx = cx + (m.worldX - props.originX) * scale;
      const my = cy + (m.worldZ - props.originZ) * scale;
      ctx.fillStyle = STATUS_DOT[m.statusCode] || '#38bdf8';
      ctx.fillRect(mx - 1.5, my - 1.5, 3, 3);
    }

    // 6. Player & entity pips
    for (const e of props.entities) {
      if (e.kind !== 0 && e.kind !== 1) continue;
      const ex = cx + (e.worldX - props.originX) * scale;
      const ey = cy + (e.worldZ - props.originZ) * scale;
      ctx.fillStyle = e.kind === 0 ? '#ffffff' : '#f87171';
      ctx.beginPath();
      ctx.arc(ex, ey, e.kind === 0 ? 2.6 : 1.6, 0, Math.PI * 2);
      ctx.fill();
    }

    // 7. Tactical markers & zones
    for (const mk of props.markers) {
      if (mk.dim !== props.dim) continue;
      ctx.strokeStyle = mk.color || '#22d3ee';
      ctx.fillStyle = mk.color || '#22d3ee';
      if (mk.kind === 'zone') {
        const x1 = cx + (Math.min(mk.x, mk.x2) - props.originX) * scale;
        const z1 = cy + (Math.min(mk.z, mk.z2) - props.originZ) * scale;
        const w = Math.max(4, Math.abs(mk.x2 - mk.x) * scale);
        const h = Math.max(4, Math.abs(mk.z2 - mk.z) * scale);
        ctx.lineWidth = 1.2;
        ctx.strokeRect(x1, z1, w, h);
      } else {
        const mx = cx + (mk.x - props.originX) * scale;
        const my = cy + (mk.z - props.originZ) * scale;
        ctx.beginPath();
        ctx.arc(mx, my, 3.2, 0, Math.PI * 2);
        ctx.fill();
      }
    }

    // 7b. Live flying drones (diamond) & ground rovers (amber square + heading) + path lines
    if (props.drones && props.drones.length > 0) {
      const selSet = new Set(props.selectedDroneIds || []);
      for (const d of props.drones) {
        if (!d.loaded || d.dim !== props.dim) continue;
        const dx = cx + (d.x - props.originX) * scale;
        const dy = cy + (d.z - props.originZ) * scale;
        const isSel = selSet.has(d.droneId);
        const isGround = (d.vehicleClass || '').toLowerCase() === 'ground';
        if (d.mode === 'moving' || d.mode === 'patrol' || d.mode === 'returning') {
          const tx = cx + (d.targetX - props.originX) * scale;
          const ty = cy + (d.targetZ - props.originZ) * scale;
          ctx.strokeStyle = isSel ? '#34d399' : (isGround ? 'rgba(245, 158, 11, 0.85)' : 'rgba(232, 121, 249, 0.8)');
          ctx.lineWidth = 1.2;
          ctx.beginPath();
          ctx.moveTo(dx, dy);
          ctx.lineTo(tx, ty);
          ctx.stroke();
        }
        if (isGround) {
          ctx.fillStyle = isSel ? '#34d399' : '#f59e0b';
          ctx.fillRect(dx - 3.5, dy - 3.5, 7, 7);
          const yawRad = ((d.yaw || 0) * Math.PI) / 180;
          ctx.strokeStyle = '#fef08a';
          ctx.lineWidth = 1.4;
          ctx.beginPath();
          ctx.moveTo(dx, dy);
          ctx.lineTo(dx - Math.sin(yawRad) * 6.5, dy + Math.cos(yawRad) * 6.5);
          ctx.stroke();
        } else {
          ctx.fillStyle = isSel ? '#34d399' : '#f0abfc';
          ctx.beginPath();
          ctx.moveTo(dx, dy - 4);
          ctx.lineTo(dx + 4, dy);
          ctx.lineTo(dx, dy + 4);
          ctx.lineTo(dx - 4, dy);
          ctx.closePath();
          ctx.fill();
        }
      }
    }

    // 8. Center RTS Node diamond
    ctx.fillStyle = '#22d3ee';
    ctx.beginPath();
    ctx.moveTo(cx, cy - 3.5); ctx.lineTo(cx + 3.5, cy);
    ctx.lineTo(cx, cy + 3.5); ctx.lineTo(cx - 3.5, cy);
    ctx.closePath();
    ctx.fill();

    // 9. Camera viewport indicator rectangle
    const camX = cx + props.cameraRelX * scale;
    const camY = cy + props.cameraRelZ * scale;
    const boxHalf = Math.max(5, Math.min(SIZE * 0.45, props.cameraHalfSpan * scale));
    ctx.save();
    ctx.translate(camX, camY);
    ctx.rotate(-props.cameraYaw);
    ctx.strokeStyle = 'rgba(255, 255, 255, 0.9)';
    ctx.lineWidth = 1.2;
    ctx.strokeRect(-boxHalf * 1.15, -boxHalf * 0.85, boxHalf * 2.3, boxHalf * 1.7);
    ctx.restore();
  }, [
    props.originX, props.originZ, props.dim, props.effectiveRadius, props.maxRadius,
    props.cameraRelX, props.cameraRelZ, props.cameraYaw, props.cameraHalfSpan,
    props.machines, props.entities, props.markers, props.mobileAnchors,
    props.drones, props.selectedDroneIds, props.renderTick
  ]);

  function jumpFromPointer(e: PointerEvent) {
    const canvas = canvasRef.current;
    if (!canvas) return;
    const rect = canvas.getBoundingClientRect();
    const scale = (SIZE / 2) / mapSpanRadius;
    const relX = ((e.clientX - rect.left) - SIZE / 2) / scale;
    const relZ = ((e.clientY - rect.top) - SIZE / 2) / scale;
    props.onJumpToRelative(relX, relZ);
  }

  return (
    <div
      class="rts-minimap-box"
      title={tr(
        props.lang,
        '点击或拖动小地图快速跳转视角 · 暗灰为战争迷雾历史记忆',
        'Click or drag minimap to jump camera · Dim gray marks explored fog-of-war memory'
      )}
    >
      <div class="rts-minimap-hdr">
        <span>{tr(props.lang, '战术小地图', 'Tactical Minimap')}</span>
        <span style="color:var(--cyan)">N↑</span>
      </div>
      <canvas
        ref={canvasRef}
        width={SIZE}
        height={SIZE}
        class="rts-minimap-canvas"
        onPointerDown={(e) => {
          if (e.button !== 0) return;
          draggingRef.current = true;
          (e.currentTarget as HTMLCanvasElement).setPointerCapture?.(e.pointerId);
          jumpFromPointer(e);
        }}
        onPointerMove={(e) => {
          if (draggingRef.current) jumpFromPointer(e);
        }}
        onPointerUp={(e) => {
          draggingRef.current = false;
          (e.currentTarget as HTMLCanvasElement).releasePointerCapture?.(e.pointerId);
        }}
      />
    </div>
  );
}
