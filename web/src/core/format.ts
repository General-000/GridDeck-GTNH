/**
 * Shared numeric, byte, BigInteger, timestamp, and duration formatting utilities.
 */

const COMPACT_SUFFIXES = ['', 'K', 'M', 'G', 'T', 'P', 'E', 'Z', 'Y'];

function pad2(n: number): string {
  return n < 10 ? `0${n}` : String(n);
}

function stripTrailingZeroDecimals(text: string): string {
  if (!text.includes('.')) return text;
  return text.replace(/\.0+$/, '').replace(/(\.\d*[1-9])0+$/, '$1');
}

export function formatBytes(bytes: number): string {
  if (!Number.isFinite(bytes) || bytes <= 0) return '0 B';
  if (bytes < 1024) return `${Math.round(bytes)} B`;
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`;
  if (bytes < 1024 * 1024 * 1024) return `${(bytes / (1024 * 1024)).toFixed(2)} MB`;
  if (bytes < 1024 * 1024 * 1024 * 1024) return `${(bytes / (1024 * 1024 * 1024)).toFixed(2)} GB`;
  return `${(bytes / (1024 * 1024 * 1024 * 1024)).toFixed(2)} TB`;
}

export function formatCompact(n: number): string {
  if (!Number.isFinite(n)) return '0';
  const neg = n < 0;
  const abs = Math.abs(n);
  if (abs < 1000) {
    const raw = Number.isInteger(abs) ? String(abs) : stripTrailingZeroDecimals(abs.toFixed(abs < 10 ? 2 : 1));
    return neg && raw !== '0' ? `-${raw}` : raw;
  }
  let tier = Math.min(Math.floor(Math.log10(abs) / 3), COMPACT_SUFFIXES.length - 1);
  let scaled = abs / Math.pow(1000, tier);
  let digits = scaled >= 100 ? 0 : scaled >= 10 ? 1 : 2;
  if (Number(scaled.toFixed(digits)) >= 1000 && tier + 1 < COMPACT_SUFFIXES.length) {
    tier += 1;
    scaled /= 1000;
    digits = scaled >= 100 ? 0 : scaled >= 10 ? 1 : 2;
  }
  const numStr = stripTrailingZeroDecimals(scaled.toFixed(digits));
  return `${neg ? '-' : ''}${numStr}${COMPACT_SUFFIXES[tier]}`;
}

/**
 * Formats arbitrary-precision integer strings (e.g. Java BigInteger EU totals) without IEEE-754 overflow.
 */
export function formatCompactBig(raw: string | number): string {
  if (typeof raw === 'number') {
    return formatCompact(raw);
  }
  let s = String(raw ?? '').trim().replace(/,/g, '');
  if (!s) return '0';

  let neg = false;
  if (s.startsWith('-')) {
    neg = true;
    s = s.slice(1).trim();
  } else if (s.startsWith('+')) {
    s = s.slice(1).trim();
  }
  if (!s) return '0';

  if (s.includes('.') || s.includes('e') || s.includes('E')) {
    const n = Number(s);
    if (!Number.isFinite(n)) return '0';
    return formatCompact(neg ? -n : n);
  }

  if (!/^\d+$/.test(s)) return '0';
  s = s.replace(/^0+/, '') || '0';
  if (s === '0') return '0';
  if (s.length <= 3) {
    return `${neg ? '-' : ''}${s}`;
  }

  const group = Math.floor((s.length - 1) / 3);
  if (group < COMPACT_SUFFIXES.length) {
    const leadLen = s.length - group * 3;
    const intPart = s.slice(0, leadLen);
    const fracLen = leadLen === 1 ? 2 : leadLen === 2 ? 1 : 0;
    const fracPart = fracLen > 0 ? s.slice(leadLen, leadLen + fracLen) : '';
    const combined = fracPart ? stripTrailingZeroDecimals(`${intPart}.${fracPart}`) : intPart;
    return `${neg ? '-' : ''}${combined}${COMPACT_SUFFIXES[group]}`;
  }

  const exp = s.length - 1;
  const mantissa = stripTrailingZeroDecimals(`${s[0]}.${s.slice(1, 3)}`);
  return `${neg ? '-' : ''}${mantissa}e${exp}`;
}

export function formatTime(ts: number): string {
  if (!Number.isFinite(ts) || ts <= 0) return '—';
  const d = new Date(ts);
  if (Number.isNaN(d.getTime())) return '—';
  return `${pad2(d.getHours())}:${pad2(d.getMinutes())}:${pad2(d.getSeconds())}`;
}

export function formatDateTime(ts: number): string {
  if (!Number.isFinite(ts) || ts <= 0) return '—';
  const d = new Date(ts);
  if (Number.isNaN(d.getTime())) return '—';
  return `${d.getFullYear()}-${pad2(d.getMonth() + 1)}-${pad2(d.getDate())} ${pad2(d.getHours())}:${pad2(d.getMinutes())}:${pad2(d.getSeconds())}`;
}

export function formatDuration(sec: number): string {
  if (!Number.isFinite(sec) || sec <= 0) return '0s';
  if (sec < 1) {
    const sub = stripTrailingZeroDecimals(sec.toFixed(2));
    return `${sub}s`;
  }
  const totalSec = Math.round(sec);
  if (totalSec < 60) return `${totalSec}s`;

  const days = Math.floor(totalSec / 86400);
  const hours = Math.floor((totalSec % 86400) / 3600);
  const mins = Math.floor((totalSec % 3600) / 60);
  const secs = totalSec % 60;

  if (days > 0) {
    return hours > 0 ? `${days}d ${hours}h` : `${days}d`;
  }
  if (hours > 0) {
    return mins > 0 ? `${hours}h ${mins}m` : `${hours}h`;
  }
  return secs > 0 ? `${mins}m ${secs}s` : `${mins}m`;
}
