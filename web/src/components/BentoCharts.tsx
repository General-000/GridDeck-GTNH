import { VNode } from 'preact';
import { useId, useState } from 'preact/hooks';

function safeSvgId(raw: string, prefix: string): string {
  const clean = raw.replace(/[^a-zA-Z0-9_-]/g, '');
  return `${prefix}-${clean || 'g'}`;
}

function fmtCompactTick(val: number): string {
  if (!Number.isFinite(val)) return '0';
  const abs = Math.abs(val);
  if (abs >= 1e9) return `${(val / 1e9).toFixed(1)}G`;
  if (abs >= 1e6) return `${(val / 1e6).toFixed(1)}M`;
  if (abs >= 1e3) return `${(val / 1e3).toFixed(1)}K`;
  if (Number.isInteger(val)) return String(val);
  return abs >= 10 ? val.toFixed(1) : val.toFixed(2);
}

interface Pt {
  x: number;
  y: number;
}

/**
 * Computes a monotone cubic Hermite (Fritsch-Carlson) SVG path (`M ... C ...`)
 * so telemetry sparklines stay smooth without ever overshooting peaks or valleys.
 */
function buildSmoothBezierPath(pts: Pt[]): string {
  const n = pts.length;
  if (n === 0) return '';
  if (n === 1) return `M ${pts[0].x.toFixed(2)} ${pts[0].y.toFixed(2)}`;
  if (n === 2) {
    const midX = (pts[0].x + pts[1].x) / 2;
    return `M ${pts[0].x.toFixed(2)} ${pts[0].y.toFixed(2)} C ${midX.toFixed(2)} ${pts[0].y.toFixed(2)}, ${midX.toFixed(2)} ${pts[1].y.toFixed(2)}, ${pts[1].x.toFixed(2)} ${pts[1].y.toFixed(2)}`;
  }

  const d: number[] = new Array<number>(n - 1);
  for (let i = 0; i < n - 1; i++) {
    const dx = pts[i + 1].x - pts[i].x;
    d[i] = Math.abs(dx) > 1e-6 ? (pts[i + 1].y - pts[i].y) / dx : 0;
  }

  const m: number[] = new Array<number>(n);
  m[0] = d[0];
  m[n - 1] = d[n - 2];
  for (let i = 1; i < n - 1; i++) {
    if (d[i - 1] * d[i] <= 0) {
      m[i] = 0;
    } else {
      m[i] = (d[i - 1] + d[i]) / 2;
    }
  }

  for (let i = 0; i < n - 1; i++) {
    if (Math.abs(d[i]) < 1e-9) {
      m[i] = 0;
      m[i + 1] = 0;
    } else {
      const a = m[i] / d[i];
      const b = m[i + 1] / d[i];
      const h = Math.hypot(a, b);
      if (h > 3) {
        const scale = 3 / h;
        m[i] = scale * a * d[i];
        m[i + 1] = scale * b * d[i];
      }
    }
  }

  let path = `M ${pts[0].x.toFixed(2)} ${pts[0].y.toFixed(2)}`;
  for (let i = 0; i < n - 1; i++) {
    const dx = (pts[i + 1].x - pts[i].x) / 3;
    const cp1x = pts[i].x + dx;
    const cp1y = pts[i].y + m[i] * dx;
    const cp2x = pts[i + 1].x - dx;
    const cp2y = pts[i + 1].y - m[i + 1] * dx;
    path += ` C ${cp1x.toFixed(2)} ${cp1y.toFixed(2)}, ${cp2x.toFixed(2)} ${cp2y.toFixed(2)}, ${pts[i + 1].x.toFixed(2)} ${pts[i + 1].y.toFixed(2)}`;
  }
  return path;
}

// ============================================================================
// 1. AreaSparkline
// ============================================================================

export interface AreaSparklineProps {
  values: number[];
  labels?: string[];
  color?: string;
  height?: number;
  showAxes?: boolean;
  unit?: string;
}

export function AreaSparkline({
  values,
  labels,
  color = 'var(--accent)',
  height = 104,
  showAxes = false,
  unit
}: AreaSparklineProps): VNode {
  const uid = safeSvgId(useId(), 'gd-area');
  const [hoverIdx, setHoverIdx] = useState<number | null>(null);

  const safeVals = values.map((v) => (Number.isFinite(v) ? v : 0));
  const vbW = 360;
  const vbH = Math.max(56, Math.round(height));
  const padTop = 14;
  const padBottom = showAxes ? 20 : 10;
  const padLeft = showAxes ? 34 : 8;
  const padRight = 12;
  const plotW = Math.max(40, vbW - padLeft - padRight);
  const plotH = Math.max(24, vbH - padTop - padBottom);
  const bottomY = padTop + plotH;

  if (safeVals.length === 0) {
    const midY = padTop + plotH / 2;
    return (
      <div class="gd-chart-wrap" style={{ position: 'relative', width: '100%' }}>
        <svg
          viewBox={`0 0 ${vbW} ${vbH}`}
          width="100%"
          height={height}
          style={{ display: 'block', width: '100%', height: `${height}px` }}
          role="img"
          aria-label="Sparkline chart (empty)"
        >
          <line
            x1={padLeft}
            y1={midY}
            x2={vbW - padRight}
            y2={midY}
            stroke="var(--border)"
            stroke-dasharray="4 4"
            stroke-width="1.2"
          />
        </svg>
      </div>
    );
  }

  let minV = safeVals[0];
  let maxV = safeVals[0];
  for (let i = 1; i < safeVals.length; i++) {
    if (safeVals[i] < minV) minV = safeVals[i];
    if (safeVals[i] > maxV) maxV = safeVals[i];
  }
  const span = maxV - minV;
  const lo = span > 1e-9 ? minV - span * 0.12 : minV - 1;
  const hi = span > 1e-9 ? maxV + span * 0.16 : maxV + 1;
  const denom = Math.max(1e-9, hi - lo);

  const pts: Pt[] = safeVals.map((v, idx) => {
    const t = safeVals.length === 1 ? 1 : idx / (safeVals.length - 1);
    const x = safeVals.length === 1 ? padLeft + plotW * 0.5 : padLeft + t * plotW;
    const norm = (v - lo) / denom;
    const y = bottomY - Math.max(0, Math.min(1, norm)) * plotH;
    return { x, y };
  });

  const linePath =
    pts.length === 1
      ? `M ${padLeft.toFixed(2)} ${pts[0].y.toFixed(2)} L ${(vbW - padRight).toFixed(2)} ${pts[0].y.toFixed(2)}`
      : buildSmoothBezierPath(pts);

  const areaStartX = pts.length === 1 ? padLeft : pts[0].x;
  const areaEndX = pts.length === 1 ? vbW - padRight : pts[pts.length - 1].x;
  const areaPath = `${linePath} L ${areaEndX.toFixed(2)} ${bottomY.toFixed(2)} L ${areaStartX.toFixed(2)} ${bottomY.toFixed(2)} Z`;

  const focusIdx = hoverIdx !== null && hoverIdx >= 0 && hoverIdx < pts.length ? hoverIdx : pts.length - 1;
  const focusPt = pts[focusIdx];
  const focusVal = safeVals[focusIdx];
  const focusLabel = labels?.[focusIdx];
  const suffix = unit ? ` ${unit}` : '';

  const hitStep = pts.length > 1 ? plotW / (pts.length - 1) : plotW;

  return (
    <div
      class="gd-chart-wrap"
      style={{ position: 'relative', width: '100%' }}
      onMouseLeave={() => setHoverIdx(null)}
    >
      {hoverIdx !== null && (
        <div class="gd-chart-hover-pill">
          {focusLabel ? `${focusLabel} · ` : ''}
          <strong>
            {fmtCompactTick(focusVal)}
            {suffix}
          </strong>
        </div>
      )}
      <svg
        viewBox={`0 0 ${vbW} ${vbH}`}
        width="100%"
        height={height}
        style={{ display: 'block', width: '100%', height: `${height}px`, overflow: 'visible' }}
        role="img"
        aria-label={`Sparkline chart, latest ${fmtCompactTick(safeVals[safeVals.length - 1])}${suffix}`}
      >
        <defs>
          <linearGradient id={uid} x1="0" y1="0" x2="0" y2="1">
            <stop offset="0%" stop-color={color} stop-opacity="0.34" />
            <stop offset="78%" stop-color={color} stop-opacity="0.06" />
            <stop offset="100%" stop-color={color} stop-opacity="0.0" />
          </linearGradient>
        </defs>

        {/* Subtle dashed horizontal gridlines */}
        {[0, 0.5, 1].map((frac) => {
          const gy = padTop + plotH * frac;
          return (
            <line
              key={frac}
              x1={padLeft}
              y1={gy}
              x2={vbW - padRight}
              y2={gy}
              stroke="var(--border)"
              stroke-opacity="0.55"
              stroke-dasharray="3 4"
              stroke-width="1"
            />
          );
        })}

        {/* Optional Y-axis tick labels */}
        {showAxes && (
          <g fill="var(--muted)" font-size="9.5" font-family="var(--mono)">
            <text x={padLeft - 5} y={padTop + 3} text-anchor="end">
              {fmtCompactTick(maxV)}
            </text>
            <text x={padLeft - 5} y={bottomY} text-anchor="end">
              {fmtCompactTick(minV)}
            </text>
          </g>
        )}

        {/* Gradient area fill */}
        <path d={areaPath} fill={`url(#${uid})`} />

        {/* Smooth cubic Bezier curve */}
        <path
          d={linePath}
          fill="none"
          stroke={color}
          stroke-width="2.2"
          stroke-linecap="round"
          stroke-linejoin="round"
        />

        {/* Hover guide hairline */}
        {hoverIdx !== null && (
          <line
            x1={focusPt.x}
            y1={padTop}
            x2={focusPt.x}
            y2={bottomY}
            stroke={color}
            stroke-opacity="0.45"
            stroke-dasharray="2 3"
            stroke-width="1"
          />
        )}

        {/* Glowing active/last data point */}
        <circle cx={focusPt.x} cy={focusPt.y} r="7.5" fill={color} fill-opacity="0.22" />
        <circle cx={focusPt.x} cy={focusPt.y} r="3.6" fill={color} stroke="var(--panel)" stroke-width="1.6" />

        {/* Invisible interactive hit columns with native tooltips */}
        {pts.map((pt, idx) => {
          const rx = Math.max(padLeft, pt.x - hitStep / 2);
          const rw = Math.min(vbW - padRight - rx, hitStep);
          const tipLabel = labels?.[idx] ? `${labels[idx]}: ` : '';
          return (
            <rect
              key={idx}
              x={rx}
              y={padTop}
              width={Math.max(4, rw)}
              height={plotH}
              fill="transparent"
              style={{ cursor: 'crosshair' }}
              onMouseEnter={() => setHoverIdx(idx)}
            >
              <title>{`${tipLabel}${fmtCompactTick(safeVals[idx])}${suffix}`}</title>
            </rect>
          );
        })}

        {/* Optional X-axis labels */}
        {showAxes && labels && labels.length > 0 && (
          <g fill="var(--muted)" font-size="9.5" font-family="var(--mono)">
            <text x={padLeft} y={vbH - 4} text-anchor="start">
              {labels[0]}
            </text>
            {labels.length > 2 && (
              <text x={padLeft + plotW / 2} y={vbH - 4} text-anchor="middle">
                {labels[Math.floor(labels.length / 2)]}
              </text>
            )}
            {labels.length > 1 && (
              <text x={vbW - padRight} y={vbH - 4} text-anchor="end">
                {labels[labels.length - 1]}
              </text>
            )}
          </g>
        )}
      </svg>
    </div>
  );
}

// ============================================================================
// 2. CapsuleBarChart
// ============================================================================

export interface CapsuleBarItem {
  label: string;
  value: number;
  secondary?: number;
  active?: boolean;
  color?: string;
  tooltip?: string;
}

export interface CapsuleBarChartProps {
  items: CapsuleBarItem[];
  height?: number;
  color?: string;
  highlightColor?: string;
  stacked?: boolean;
}

export function CapsuleBarChart({
  items,
  height = 112,
  color = 'var(--border-strong)',
  highlightColor = 'var(--accent)',
  stacked = false
}: CapsuleBarChartProps): VNode {
  const [hoverIdx, setHoverIdx] = useState<number | null>(null);

  const vbW = 360;
  const vbH = Math.max(70, Math.round(height));
  const padTop = 14;
  const padBottom = 26;
  const padX = 8;
  const plotW = vbW - padX * 2;
  const plotH = Math.max(28, vbH - padTop - padBottom);
  const bottomY = padTop + plotH;

  if (items.length === 0) {
    return (
      <div class="gd-chart-wrap" style={{ width: '100%' }}>
        <svg
          viewBox={`0 0 ${vbW} ${vbH}`}
          width="100%"
          height={height}
          style={{ display: 'block', width: '100%', height: `${height}px` }}
          role="img"
          aria-label="Bar chart (empty)"
        >
          <line
            x1={padX}
            y1={bottomY}
            x2={vbW - padX}
            y2={bottomY}
            stroke="var(--border)"
            stroke-dasharray="4 4"
            stroke-width="1.2"
          />
        </svg>
      </div>
    );
  }

  const sanitized = items.map((item) => {
    const primary = Number.isFinite(item.value) ? Math.max(0, item.value) : 0;
    const secondary = Number.isFinite(item.secondary ?? 0) ? Math.max(0, item.secondary ?? 0) : 0;
    return { item, primary, secondary, total: stacked ? primary + secondary : primary };
  });

  const hasExplicitActive = items.some((it) => it.active === true);
  let maxVal = 0;
  let maxIdx = 0;
  for (let i = 0; i < sanitized.length; i++) {
    if (sanitized[i].total > maxVal) {
      maxVal = sanitized[i].total;
      maxIdx = i;
    }
  }
  const scaleMax = maxVal > 0 ? maxVal : 1;

  const slotW = plotW / sanitized.length;
  const barW = Math.max(8, Math.min(28, slotW * 0.54));
  const radius = Math.min(6, barW / 2);

  return (
    <div
      class="gd-chart-wrap"
      style={{ position: 'relative', width: '100%' }}
      onMouseLeave={() => setHoverIdx(null)}
    >
      <svg
        viewBox={`0 0 ${vbW} ${vbH}`}
        width="100%"
        height={height}
        style={{ display: 'block', width: '100%', height: `${height}px` }}
        role="img"
        aria-label="Capsule bar chart"
      >
        {/* Subtle horizontal baseline */}
        <line
          x1={padX}
          y1={bottomY}
          x2={vbW - padX}
          y2={bottomY}
          stroke="var(--border)"
          stroke-opacity="0.5"
          stroke-width="1"
        />

        {sanitized.map((entry, idx) => {
          const cx = padX + slotW * idx + slotW / 2;
          const x = cx - barW / 2;
          const isActive = hasExplicitActive ? Boolean(entry.item.active) : idx === maxIdx && maxVal > 0;
          const isHovered = hoverIdx === idx;
          const barColor = entry.item.color || (isActive || isHovered ? highlightColor : color);
          const barOpacity = isActive || isHovered ? 1 : 0.62;

          const primaryH = entry.primary > 0 ? Math.max(4, (entry.primary / scaleMax) * plotH) : 0;
          const secondaryH =
            stacked && entry.secondary > 0
              ? Math.max(4, (entry.secondary / scaleMax) * plotH)
              : 0;

          const gap = primaryH > 0 && secondaryH > 0 ? 2.5 : 0;
          const totalDrawH = Math.min(plotH, primaryH + secondaryH + gap);
          const adjPrimaryH =
            primaryH + secondaryH + gap > plotH && primaryH + secondaryH > 0
              ? Math.max(3, (primaryH / (primaryH + secondaryH)) * (plotH - gap))
              : primaryH;
          const adjSecondaryH =
            secondaryH > 0
              ? Math.max(3, totalDrawH - adjPrimaryH - gap)
              : 0;

          const primaryY = bottomY - adjPrimaryH;
          const secondaryY = primaryY - gap - adjSecondaryH;
          const topY = secondaryH > 0 ? secondaryY : primaryY;

          const shortLabel =
            entry.item.label.length > 7 && sanitized.length > 7
              ? `${entry.item.label.slice(0, 6)}…`
              : entry.item.label;
          const tooltipText =
            entry.item.tooltip ||
            (stacked && entry.secondary > 0
              ? `${entry.item.label}: ${fmtCompactTick(entry.primary)} + ${fmtCompactTick(entry.secondary)}`
              : `${entry.item.label}: ${fmtCompactTick(entry.primary)}`);

          return (
            <g
              key={`${entry.item.label}-${idx}`}
              style={{ cursor: 'pointer' }}
              onMouseEnter={() => setHoverIdx(idx)}
            >
              <title>{tooltipText}</title>

              {/* Soft capsule background rail */}
              <rect
                x={x}
                y={padTop}
                width={barW}
                height={plotH}
                rx={radius}
                ry={radius}
                fill="var(--slot-bg)"
                fill-opacity="0.72"
              />

              {/* Primary bar capsule */}
              {adjPrimaryH > 0 && (
                <rect
                  x={x}
                  y={primaryY}
                  width={barW}
                  height={adjPrimaryH}
                  rx={radius}
                  ry={radius}
                  fill={barColor}
                  fill-opacity={barOpacity}
                  style={{ transition: 'fill-opacity 0.14s ease, y 0.25s ease, height 0.25s ease' }}
                />
              )}

              {/* Optional stacked secondary bar capsule */}
              {adjSecondaryH > 0 && (
                <rect
                  x={x}
                  y={secondaryY}
                  width={barW}
                  height={adjSecondaryH}
                  rx={radius}
                  ry={radius}
                  fill={isActive || isHovered ? 'var(--cyan)' : highlightColor}
                  fill-opacity={isActive || isHovered ? 0.96 : 0.78}
                  style={{ transition: 'fill-opacity 0.14s ease, y 0.25s ease, height 0.25s ease' }}
                />
              )}

              {/* Hover value callout */}
              {isHovered && (
                <text
                  x={cx}
                  y={Math.max(10, topY - 4)}
                  text-anchor="middle"
                  fill="var(--text)"
                  font-size="9.5"
                  font-weight="700"
                  font-family="var(--mono)"
                >
                  {fmtCompactTick(entry.total)}
                </text>
              )}

              {/* Bottom label */}
              <text
                x={cx}
                y={vbH - 6}
                text-anchor="middle"
                fill={isActive || isHovered ? 'var(--text)' : 'var(--muted)'}
                font-size="11.5"
                font-weight={isActive || isHovered ? '700' : '600'}
                font-family="var(--mono)"
              >
                {shortLabel}
              </text>
            </g>
          );
        })}
      </svg>
    </div>
  );
}

// ============================================================================
// 3. SemiGauge
// ============================================================================

export interface SemiGaugeProps {
  percent: number;
  valueText?: string;
  label?: string;
  subLabel?: string;
  color?: string;
  size?: number;
}

export function SemiGauge({
  percent,
  valueText,
  label,
  subLabel,
  color = 'var(--accent)',
  size = 160
}: SemiGaugeProps): VNode {
  const uid = safeSvgId(useId(), 'gd-gauge');
  const clamped = Number.isFinite(percent) ? Math.max(0, Math.min(100, percent)) : 0;
  const displayVal =
    valueText !== undefined
      ? valueText
      : `${clamped >= 100 || Number.isInteger(clamped) ? Math.round(clamped) : clamped.toFixed(1)}%`;

  const w = Math.max(110, Math.round(size));
  const sw = Math.max(9, Math.round(w * 0.088));
  const cx = w / 2;
  const r = (w - sw - 12) / 2;
  const cy = r + sw / 2 + 8;
  const h = Math.round(cy + (subLabel ? 26 : 14));
  const arcLen = Math.PI * r;
  const dashOffset = arcLen * (1 - clamped / 100);
  const startX = cx - r;
  const endX = cx + r;
  const arcD = `M ${startX.toFixed(2)} ${cy.toFixed(2)} A ${r.toFixed(2)} ${r.toFixed(2)} 0 0 1 ${endX.toFixed(2)} ${cy.toFixed(2)}`;

  const ticks = [0, 0.25, 0.5, 0.75, 1];
  const tickR1 = r - sw / 2 - 4;
  const tickR2 = r - sw / 2 - 8;

  return (
    <div class="gd-semi-gauge" style={{ display: 'inline-flex', flexDirection: 'column', alignItems: 'center' }}>
      <svg
        viewBox={`0 0 ${w} ${h}`}
        width={w}
        height={h}
        style={{ display: 'block', maxWidth: '100%', height: 'auto' }}
        role="img"
        aria-label={`${label || 'Gauge'} ${displayVal}`}
      >
        <defs>
          <linearGradient id={uid} x1="0%" y1="50%" x2="100%" y2="50%">
            <stop offset="0%" stop-color={color} stop-opacity="0.65" />
            <stop offset="100%" stop-color={color} stop-opacity="1" />
          </linearGradient>
        </defs>

        {/* Subtle inner radial ticks */}
        {ticks.map((frac) => {
          const angle = Math.PI * (1 - frac);
          const x1 = cx + Math.cos(angle) * tickR1;
          const y1 = cy - Math.sin(angle) * tickR1;
          const x2 = cx + Math.cos(angle) * tickR2;
          const y2 = cy - Math.sin(angle) * tickR2;
          return (
            <line
              key={frac}
              x1={x1.toFixed(2)}
              y1={y1.toFixed(2)}
              x2={x2.toFixed(2)}
              y2={y2.toFixed(2)}
              stroke="var(--border-strong)"
              stroke-opacity="0.55"
              stroke-width="1.2"
              stroke-linecap="round"
            />
          );
        })}

        {/* Track arc */}
        <path
          d={arcD}
          fill="none"
          stroke="var(--border)"
          stroke-opacity="0.55"
          stroke-width={sw}
          stroke-linecap="round"
        />

        {/* Subtle ambient glow behind active arc */}
        {clamped > 0 && (
          <path
            d={arcD}
            fill="none"
            stroke={color}
            stroke-opacity="0.2"
            stroke-width={sw + 5}
            stroke-linecap="round"
            stroke-dasharray={`${arcLen.toFixed(2)}`}
            stroke-dashoffset={dashOffset.toFixed(2)}
            style={{ transition: 'stroke-dashoffset 0.45s cubic-bezier(0.22, 1, 0.36, 1)' }}
          />
        )}

        {/* Active foreground arc */}
        <path
          d={arcD}
          fill="none"
          stroke={`url(#${uid})`}
          stroke-width={sw}
          stroke-linecap="round"
          stroke-dasharray={`${arcLen.toFixed(2)}`}
          stroke-dashoffset={dashOffset.toFixed(2)}
          style={{ transition: 'stroke-dashoffset 0.45s cubic-bezier(0.22, 1, 0.36, 1)' }}
        />

        {/* Centered KPI numeral */}
        <text
          x={cx}
          y={cy - Math.max(8, r * 0.2)}
          text-anchor="middle"
          fill="var(--text)"
          font-size={Math.max(16, Math.round(w * 0.145))}
          font-weight="700"
          font-family="var(--mono)"
        >
          {displayVal}
        </text>

        {/* Primary muted label */}
        {label && (
          <text
            x={cx}
            y={cy + 2}
            text-anchor="middle"
            fill="var(--muted)"
            font-size={Math.max(10, Math.round(w * 0.068))}
            font-weight="600"
          >
            {label}
          </text>
        )}

        {/* Optional sub-label */}
        {subLabel && (
          <text
            x={cx}
            y={cy + 17}
            text-anchor="middle"
            fill="var(--muted)"
            fill-opacity="0.82"
            font-size={Math.max(9.5, Math.round(w * 0.06))}
            font-family="var(--mono)"
          >
            {subLabel}
          </text>
        )}
      </svg>
    </div>
  );
}

// ============================================================================
// 4. RingDonut
// ============================================================================

export interface RingDonutSegment {
  label: string;
  value: number;
  color: string;
}

export interface RingDonutProps {
  segments: RingDonutSegment[];
  centerValue?: string;
  centerLabel?: string;
  size?: number;
  strokeWidth?: number;
}

export function RingDonut({
  segments,
  centerValue,
  centerLabel,
  size = 128,
  strokeWidth = 14
}: RingDonutProps): VNode {
  const [hoverIdx, setHoverIdx] = useState<number | null>(null);

  const d = Math.max(76, Math.round(size));
  const sw = Math.max(6, Math.min(strokeWidth, Math.floor(d / 4)));
  const cx = d / 2;
  const cy = d / 2;
  const r = Math.max(12, (d - sw - 4) / 2);
  const circ = 2 * Math.PI * r;

  const positive = segments.filter((s) => Number.isFinite(s.value) && s.value > 0);
  const total = positive.reduce((acc, s) => acc + s.value, 0);
  const gapLen = positive.length > 1 ? Math.min(sw * 1.2, circ * 0.06) : 0;

  let accum = 0;
  const slices = positive.map((seg) => {
    const frac = total > 0 ? seg.value / total : 0;
    const rawLen = frac * circ;
    const effectiveGap = positive.length > 1 ? Math.min(gapLen, rawLen * 0.45) : 0;
    const drawLen = positive.length > 1 ? Math.max(1.5, rawLen - effectiveGap) : rawLen;
    const offset = accum + effectiveGap / 2;
    accum += rawLen;
    const pct = total > 0 ? Math.round(frac * 100) : 0;
    return { seg, drawLen, offset, pct };
  });

  const hovered = hoverIdx !== null && slices[hoverIdx] ? slices[hoverIdx] : null;
  const displayValue = hovered ? `${hovered.pct}%` : centerValue;
  const displayLabel = hovered ? hovered.seg.label : centerLabel;

  return (
    <div
      class="gd-ring-donut"
      style={{ display: 'inline-flex', alignItems: 'center', justifyContent: 'center' }}
      onMouseLeave={() => setHoverIdx(null)}
    >
      <svg
        viewBox={`0 0 ${d} ${d}`}
        width={d}
        height={d}
        style={{ display: 'block', maxWidth: '100%', height: 'auto' }}
        role="img"
        aria-label={`${centerLabel || 'Donut'} ${centerValue || ''}`.trim()}
      >
        {/* Background ring track */}
        <circle
          cx={cx}
          cy={cy}
          r={r}
          fill="none"
          stroke="var(--border)"
          stroke-opacity="0.45"
          stroke-width={sw}
        />

        {/* Colored segments starting from 12 o'clock */}
        <g transform={`rotate(-90 ${cx} ${cy})`}>
          {slices.map((s, idx) => {
            const isDim = hoverIdx !== null && hoverIdx !== idx;
            return (
              <circle
                key={`${s.seg.label}-${idx}`}
                cx={cx}
                cy={cy}
                r={r}
                fill="none"
                stroke={s.seg.color}
                stroke-width={hoverIdx === idx ? sw + 1.5 : sw}
                stroke-linecap={positive.length > 1 ? 'round' : 'butt'}
                stroke-dasharray={`${s.drawLen.toFixed(2)} ${(circ - s.drawLen).toFixed(2)}`}
                stroke-dashoffset={(-s.offset).toFixed(2)}
                stroke-opacity={isDim ? 0.35 : 0.96}
                style={{ cursor: 'pointer', transition: 'stroke-opacity 0.16s ease, stroke-width 0.16s ease' }}
                onMouseEnter={() => setHoverIdx(idx)}
              >
                <title>{`${s.seg.label}: ${fmtCompactTick(s.seg.value)} (${s.pct}%)`}</title>
              </circle>
            );
          })}
        </g>

        {/* Centered KPI & label */}
        {displayValue && (
          <text
            x={cx}
            y={displayLabel ? cy - 2 : cy + 5}
            text-anchor="middle"
            fill="var(--text)"
            font-size={Math.max(14, Math.round(d * 0.165))}
            font-weight="700"
            font-family="var(--mono)"
          >
            {displayValue}
          </text>
        )}
        {displayLabel && (
          <text
            x={cx}
            y={cy + Math.max(12, Math.round(d * 0.12))}
            text-anchor="middle"
            fill="var(--muted)"
            font-size={Math.max(9.5, Math.round(d * 0.082))}
            font-weight="600"
          >
            {displayLabel.length > 12 ? `${displayLabel.slice(0, 11)}…` : displayLabel}
          </text>
        )}
      </svg>
    </div>
  );
}

// ============================================================================
// 5. MilestoneTrack
// ============================================================================

export type MilestoneStageStatus = 'done' | 'active' | 'warn' | 'pending';

export interface MilestoneStage {
  id?: string;
  label: string;
  percent: number;
  status?: MilestoneStageStatus;
  meta?: string;
}

export interface MilestoneTrackProps {
  stages: MilestoneStage[];
  compact?: boolean;
}

export function MilestoneTrack({ stages, compact = false }: MilestoneTrackProps): VNode {
  if (stages.length === 0) {
    return (
      <div class="muted mono-sm" style="padding:8px 0">
        —
      </div>
    );
  }

  return (
    <div class={`gd-milestone-list ${compact ? 'is-compact' : ''}`}>
      {stages.map((stage, idx) => {
        const pct = Number.isFinite(stage.percent) ? Math.max(0, Math.min(100, stage.percent)) : 0;
        const resolvedStatus: MilestoneStageStatus =
          stage.status ?? (pct >= 100 ? 'done' : pct > 0 ? 'active' : 'pending');
        const fillWidth = pct > 0 ? Math.max(4, pct) : 0;

        return (
          <div key={stage.id || `${stage.label}-${idx}`} class="gd-milestone-item">
            <div class="gd-milestone-hdr">
              <div class="gd-milestone-label-wrap">
                <span class={`gd-milestone-dot is-${resolvedStatus}`} aria-hidden="true" />
                <span class="gd-milestone-label" title={stage.label}>
                  {stage.label}
                </span>
              </div>
              <div class="gd-milestone-meta">
                {stage.meta && <span class="gd-milestone-meta-txt">{stage.meta}</span>}
                <span class={`gd-milestone-pct is-${resolvedStatus}`}>{Math.round(pct)}%</span>
              </div>
            </div>
            <div
              class="gd-milestone-track"
              role="progressbar"
              aria-valuenow={Math.round(pct)}
              aria-valuemin={0}
              aria-valuemax={100}
              aria-label={stage.label}
            >
              <div
                class={`gd-milestone-fill is-${resolvedStatus}`}
                style={{ width: `${fillWidth}%` }}
              />
            </div>
          </div>
        );
      })}
    </div>
  );
}

// ============================================================================
// 6. IsometricFactoryHero (< 3 KB inline wireframe industrial plant / ME core)
// ============================================================================

export interface IsometricFactoryHeroProps {
  isLight?: boolean;
}

export function IsometricFactoryHero({ isLight = false }: IsometricFactoryHeroProps): VNode {
  const op = isLight ? 0.18 : 0.14;
  return (
    <svg
      class="gd-iso-hero-svg"
      viewBox="0 0 420 180"
      fill="none"
      aria-hidden="true"
      style={{
        display: 'block',
        width: '100%',
        height: '100%',
        opacity: op,
        pointerEvents: 'none'
      }}
    >
      {/* Isometric floor grid */}
      <g stroke="var(--muted)" stroke-width="0.9" stroke-opacity="0.7">
        <path d="M40 140 L210 55 L380 140 L210 176 Z" />
        <path d="M96 112 L266 164 M153 84 L323 152 M153 164 L323 112 M96 152 L266 84" />
      </g>

      {/* Central ME Controller / Reactor Core */}
      <g stroke="var(--accent)" stroke-width="1.5" stroke-linejoin="round">
        <polygon points="210,36 254,58 210,80 166,58" fill="var(--accent)" fill-opacity="0.16" />
        <polygon points="166,58 210,80 210,126 166,104" />
        <polygon points="254,58 210,80 210,126 254,104" />
        <polyline points="184,67 210,80 236,67" />
        <line x1="210" y1="80" x2="210" y2="126" />
      </g>

      {/* Left Industrial Assembly / EBF Tower */}
      <g stroke="var(--cyan)" stroke-width="1.3" stroke-linejoin="round">
        <polygon points="116,74 148,90 116,106 84,90" fill="var(--cyan)" fill-opacity="0.14" />
        <polygon points="84,90 116,106 116,142 84,126" />
        <polygon points="148,90 116,106 116,142 148,126" />
        <path d="M98,82 L98,64 L116,56 L134,64 L134,82" />
      </g>

      {/* Right Sub-Station & Conduit Array */}
      <g stroke="var(--cyan)" stroke-width="1.3" stroke-linejoin="round">
        <polygon points="308,78 340,94 308,110 276,94" fill="var(--cyan)" fill-opacity="0.14" />
        <polygon points="276,94 308,110 308,140 276,124" />
        <polygon points="340,94 308,110 308,140 340,124" />
      </g>

      {/* Energy & ME Dense Conduit Lines + Nodes */}
      <g stroke="var(--accent)" stroke-width="1.3" stroke-dasharray="4 3">
        <path d="M148,112 L166,104 M254,104 L276,114 M210,36 L210,16" />
      </g>
      <g fill="var(--accent)">
        <circle cx="210" cy="16" r="3" />
        <circle cx="116" cy="56" r="2.5" />
        <circle cx="308" cy="78" r="2.5" />
      </g>
    </svg>
  );
}
