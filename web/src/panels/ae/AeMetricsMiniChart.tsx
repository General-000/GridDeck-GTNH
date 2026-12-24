import { tr } from '../../core/i18n';
import { UiLang } from '../../core/panelRegistry';

export interface AeMetricsPoint {
  ts: number;
  avgPowerUsage: number;
  storedPower: number;
  entryCount: number;
}

interface Props {
  points: AeMetricsPoint[];
  lang?: UiLang;
}

export function AeMetricsMiniChart({ points, lang }: Props) {
  if (!points || points.length < 2) {
    return <span class="muted">{tr(lang, '30m 趋势采集中…', 'Collecting 30m trend…')}</span>;
  }
  const w = 220;
  const h = 36;
  const vals = points.map((p) => p.avgPowerUsage);
  const max = Math.max(1, ...vals);
  const min = Math.min(0, ...vals);
  const span = Math.max(1, max - min);
  const coords = vals.map((v, i) => {
    const x = (i / (vals.length - 1)) * (w - 4) + 2;
    const y = h - 3 - ((v - min) / span) * (h - 6);
    return `${x.toFixed(1)},${y.toFixed(1)}`;
  }).join(' ');

  return (
    <div
      class="row"
      title={tr(
        lang,
        `近 30 分钟 AE/t 功耗趋势（${points.length} 采样点，峰值 ${max.toFixed(1)} AE/t）`,
        `30m AE/t power trend (${points.length} samples, peak ${max.toFixed(1)} AE/t)`
      )}
    >
      <span class="muted">{tr(lang, '功耗趋势', 'Power Trend')}</span>
      <svg
        width={w}
        height={h}
        viewBox={`0 0 ${w} ${h}`}
        style="background:var(--slot-bg);border:1px solid var(--border);border-radius:6px"
      >
        <polyline fill="none" stroke="var(--cyan)" stroke-width="1.8" points={coords} />
      </svg>
    </div>
  );
}
