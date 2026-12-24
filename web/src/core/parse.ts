/**
 * Safe runtime value narrowing & sanitization helpers shared across GridDeck web panels.
 */

export function asRec(v: unknown): Record<string, unknown> {
  return v !== null && typeof v === 'object' && !Array.isArray(v)
    ? (v as Record<string, unknown>)
    : {};
}

export function asArr(v: unknown): unknown[] {
  return Array.isArray(v) ? v : [];
}

export function asStr(v: unknown, fallback = ''): string {
  if (v === null || v === undefined) return fallback;
  if (typeof v === 'string') return v;
  if (typeof v === 'number') return Number.isFinite(v) ? String(v) : fallback;
  if (typeof v === 'boolean' || typeof v === 'bigint') return String(v);
  return fallback;
}

export function asNum(v: unknown, fallback = 0): number {
  if (typeof v === 'number' && Number.isFinite(v)) return v;
  if (typeof v === 'string' && v.trim() !== '') {
    const n = Number(v);
    if (Number.isFinite(n)) return n;
  }
  return fallback;
}

export function asBool(v: unknown, fallback = false): boolean {
  if (typeof v === 'boolean') return v;
  if (typeof v === 'number' && Number.isFinite(v)) return v !== 0;
  if (typeof v === 'string') {
    const s = v.trim().toLowerCase();
    if (s === 'true' || s === '1' || s === 'yes' || s === 'on') return true;
    if (s === 'false' || s === '0' || s === 'no' || s === 'off') return false;
  }
  return fallback;
}

/**
 * Sanitizes an untrusted identifier into a bounded safe token without path traversal or HTML chars.
 */
export function safeId(v: unknown): string {
  const raw = asStr(v, '').trim();
  if (!raw) return '';
  return raw
    .replace(/[^A-Za-z0-9._:-]/g, '_')
    .replace(/\.{2,}/g, '_')
    .slice(0, 128);
}
