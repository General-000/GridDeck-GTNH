import { escHtml } from './format.js';

export function renderSvgChart(containerEl, idSuffix, points, getter, color, fmtFn) {
  if (!containerEl) return;
  if (!points || points.length < 2) {
    containerEl.innerHTML = '<div class="muted small">采样累积中（每 10 秒 1 个点，稍等片刻即出曲线）...</div>';
    return;
  }
  const vals = points.map(getter);
  const minV = Math.min(...vals);
  const maxV = Math.max(...vals);
  const span = Math.max(1e-6, maxV - minV);
  const padL = 56, padR = 12, padT = 12, padB = 24;
  const W = 520, H = 175;
  const plotW = W - padL - padR;
  const plotH = H - padT - padB;

  const coords = points.map((p, idx) => {
    const x = padL + (idx / (points.length - 1)) * plotW;
    const norm = maxV === minV ? 0.5 : (vals[idx] - minV) / span;
    const y = padT + (1 - norm) * plotH;
    return [x, y];
  });

  const lineD = coords.map((c, i) => `${i === 0 ? 'M' : 'L'}${c[0].toFixed(1)},${c[1].toFixed(1)}`).join(' ');
  const areaD = `${lineD} L${(padL + plotW).toFixed(1)},${(padT + plotH).toFixed(1)} L${padL},${(padT + plotH).toFixed(1)} Z`;
  const gradId = `grad-${idSuffix}`;

  const firstTime = new Date(points[0].ts).toLocaleTimeString('zh-CN', { hour12: false });
  const lastTime = new Date(points[points.length - 1].ts).toLocaleTimeString('zh-CN', { hour12: false });

  containerEl.innerHTML = `
    <svg class="chart-svg" viewBox="0 0 ${W} ${H}" preserveAspectRatio="none">
      <defs>
        <linearGradient id="${gradId}" x1="0" y1="0" x2="0" y2="1">
          <stop offset="0%" stop-color="${color}" stop-opacity="0.32" />
          <stop offset="100%" stop-color="${color}" stop-opacity="0.01" />
        </linearGradient>
      </defs>
      <line x1="${padL}" y1="${padT}" x2="${W - padR}" y2="${padT}" stroke="#233047" stroke-dasharray="3,3" />
      <line x1="${padL}" y1="${padT + plotH / 2}" x2="${W - padR}" y2="${padT + plotH / 2}" stroke="#233047" stroke-dasharray="3,3" />
      <line x1="${padL}" y1="${padT + plotH}" x2="${W - padR}" y2="${padT + plotH}" stroke="#233047" />
      <path d="${areaD}" fill="url(#${gradId})" />
      <path d="${lineD}" fill="none" stroke="${color}" stroke-width="2.2" />
      <text x="${padL - 6}" y="${padT + 4}" text-anchor="end" fill="#8b9bb4" font-size="10" font-family="monospace">${escHtml(fmtFn(maxV))}</text>
      <text x="${padL - 6}" y="${padT + plotH + 3}" text-anchor="end" fill="#8b9bb4" font-size="10" font-family="monospace">${escHtml(fmtFn(minV))}</text>
      <text x="${padL}" y="${H - 6}" fill="#8b9bb4" font-size="10" font-family="monospace">${escHtml(firstTime)}</text>
      <text x="${W - padR}" y="${H - 6}" text-anchor="end" fill="#8b9bb4" font-size="10" font-family="monospace">${escHtml(lastTime)}</text>
    </svg>
  `;
}
