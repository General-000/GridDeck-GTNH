export function formatCompactCount(n: number, unit = ''): string {
  if (unit === 'mB') {
    if (n >= 1e9) return `${(n / 1e9).toFixed(1)}MB`;
    if (n >= 1e6) return `${(n / 1e6).toFixed(1)}kB`;
    if (n >= 1e3) return `${(n / 1e3).toFixed(1)}B`;
    return `${n}mB`;
  }
  if (n >= 1e12) return `${(n / 1e12).toFixed(1)}T`;
  if (n >= 1e9) return `${(n / 1e9).toFixed(1)}G`;
  if (n >= 1e6) return `${(n / 1e6).toFixed(1)}M`;
  if (n >= 1e4) return `${(n / 1e3).toFixed(1)}K`;
  if (n >= 1e3) return `${(n / 1e3).toFixed(1)}K`;
  return String(n);
}

export function formatExactCount(n: number, unit = ''): string {
  const formatted = n.toLocaleString('en-US');
  return unit ? `${formatted} ${unit}` : formatted;
}

export function formatFlow(flow: number, unit = ''): string {
  if (!flow || Math.abs(flow) < 0.05) return '';
  const sign = flow > 0 ? '+' : '';
  const abs = Math.abs(flow);
  const val = abs >= 1000 ? `${(flow / 1000).toFixed(1)}K` : flow.toFixed(1);
  return `${sign}${val}${unit ? ' ' + unit : ''}/s`;
}
