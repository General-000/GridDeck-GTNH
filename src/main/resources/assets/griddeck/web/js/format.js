export function fmtNum(n) {
  if (n === null || n === undefined) return '0';
  const abs = Math.abs(n);
  if (abs >= 1e9) return (n / 1e9).toFixed(2) + 'B';
  if (abs >= 1e6) return (n / 1e6).toFixed(2) + 'M';
  if (abs >= 1e4) return (n / 1e3).toFixed(1) + 'K';
  return Number(n).toLocaleString('en-US');
}

export function fmtCompact(n, isFluid = false) {
  if (!n) return '0';
  if (isFluid) {
    if (n >= 1e9) return (n / 1e9).toFixed(1) + 'MB';
    if (n >= 1e6) return (n / 1e6).toFixed(1) + 'kB';
    if (n >= 1000) return (n / 1000).toFixed(n >= 10000 ? 0 : 1) + 'B';
    return n + 'm';
  }
  const abs = Math.abs(n);
  if (abs >= 1e9) return (n / 1e9).toFixed(1) + 'G';
  if (abs >= 1e6) return (n / 1e6).toFixed(1) + 'M';
  if (abs >= 1e3) return (n / 1e3).toFixed(abs >= 1e4 ? 0 : 1) + 'K';
  return String(n);
}

export function fmtFluid(mb) {
  if (!mb) return '0 mB';
  if (mb >= 1e9) return (mb / 1e9).toFixed(2) + ' MB';
  if (mb >= 1e6) return (mb / 1e6).toFixed(2) + ' kB';
  if (mb >= 1000) return (mb / 1000).toFixed(mb % 1000 === 0 ? 0 : 2) + ' B';
  return `${mb} mB`;
}

export function fmtFlow(rate, isFluid = false) {
  if (!rate || Math.abs(rate) < 0.05) return '';
  const sign = rate > 0 ? '+' : '-';
  const abs = Math.abs(rate);
  if (isFluid) {
    return `${sign}${fmtFluid(Math.round(abs))}/s`;
  }
  const val = abs >= 100 ? fmtNum(Math.round(abs)) : abs.toFixed(1);
  return `${sign}${val}/s`;
}

export function fmtBytes(b) {
  if (!b) return '0 B';
  if (b >= 1024 * 1024 * 1024) return (b / (1024 * 1024 * 1024)).toFixed(2) + ' GB';
  if (b >= 1024 * 1024) return (b / (1024 * 1024)).toFixed(2) + ' MB';
  if (b >= 1024) return (b / 1024).toFixed(1) + ' KB';
  return `${b} B`;
}

export function fmtDuration(ms) {
  if (!ms || ms < 0) return '0s';
  const sec = Math.floor(ms / 1000);
  if (sec < 60) return `${sec}s`;
  const m = Math.floor(sec / 60);
  const s = sec % 60;
  if (m < 60) return `${m}m ${s}s`;
  const h = Math.floor(m / 60);
  return `${h}h ${m % 60}m`;
}

export function avatarColor(str) {
  let h = 0;
  for (let i = 0; i < (str || '').length; i++) {
    h = (h * 31 + str.charCodeAt(i)) >>> 0;
  }
  const hue = h % 360;
  return `background: hsla(${hue}, 60%, 42%, 0.2); color: hsl(${hue}, 82%, 74%);`;
}

export function escHtml(s) {
  return String(s ?? '')
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;');
}
