import { JSX } from 'preact';
import { useEffect, useRef, useState } from 'preact/hooks';
import { socket } from '../core/GridDeckSocket';

// Module-level live icon revision store subscribed once to WebSocket `icons.ready` events
const MAX_ICON_REVISIONS = 5000;
const iconRevisions = new Map<string, number>();
const keyListeners = new Map<string, Set<() => void>>();
const wildcardListeners = new Set<() => void>();
let globalRevision = 0;
let socketSubscribed = false;

function bumpIconRevision(key: string): number {
  const prev = iconRevisions.get(key) || 0;
  const nextRev = prev + 1;
  if (prev > 0) {
    iconRevisions.delete(key);
  }
  iconRevisions.set(key, nextRev);
  while (iconRevisions.size > MAX_ICON_REVISIONS) {
    const oldest = iconRevisions.keys().next().value;
    if (oldest === undefined) break;
    iconRevisions.delete(oldest);
  }
  return nextRev;
}

function ensureIconSocketSubscription(): void {
  if (socketSubscribed) return;
  socketSubscribed = true;
  socket.onText((msg) => {
    if (msg.type !== 'icons.ready') return;
    const payload = msg.payload && typeof msg.payload === 'object' ? (msg.payload as Record<string, unknown>) : null;
    const rawKeys = Array.isArray(msg.keys)
      ? msg.keys
      : payload && Array.isArray(payload.keys)
        ? payload.keys
        : null;
    if (!rawKeys || rawKeys.length === 0) return;

    const toNotify = new Set<() => void>();
    let broadcastAll = false;

    for (let i = 0; i < rawKeys.length; i++) {
      const k = typeof rawKeys[i] === 'string' ? rawKeys[i] : String(rawKeys[i] ?? '');
      if (!k) continue;
      if (k === '*') {
        broadcastAll = true;
        globalRevision++;
        continue;
      }
      bumpIconRevision(k);
      const set = keyListeners.get(k);
      if (set) {
        set.forEach((fn) => toNotify.add(fn));
      }
    }

    if (broadcastAll) {
      keyListeners.forEach((set) => set.forEach((fn) => toNotify.add(fn)));
    }
    wildcardListeners.forEach((fn) => toNotify.add(fn));
    toNotify.forEach((fn) => {
      try {
        fn();
      } catch {
        // isolate listener errors
      }
    });
  });
}

export function getIconRevision(iconKey?: string): number {
  if (!iconKey) return globalRevision;
  return (iconRevisions.get(iconKey) || 0) + globalRevision;
}

export function subscribeIconKey(iconKey: string, listener: () => void): () => void {
  ensureIconSocketSubscription();
  if (!iconKey || iconKey === '*') {
    wildcardListeners.add(listener);
    return () => {
      wildcardListeners.delete(listener);
    };
  }
  let set = keyListeners.get(iconKey);
  if (!set) {
    set = new Set();
    keyListeners.set(iconKey, set);
  }
  set.add(listener);
  return () => {
    const cur = keyListeners.get(iconKey);
    if (cur) {
      cur.delete(listener);
      if (cur.size === 0) {
        keyListeners.delete(iconKey);
      }
    }
  };
}

export function buildIconUrl(iconKey?: string, rev = 0, retryBump = 0): string {
  if (!iconKey) return '';
  const base = `/api/assets/icons?key=${encodeURIComponent(iconKey)}`;
  if (rev > 0) return `${base}&v=${rev}`;
  if (retryBump > 0) return `${base}&r=${retryBump}`;
  return base;
}

export function useIconRevision(iconKey?: string): number {
  const [rev, setRev] = useState<number>(() => getIconRevision(iconKey));

  useEffect(() => {
    ensureIconSocketSubscription();
    setRev(getIconRevision(iconKey));
    if (!iconKey) return;
    return subscribeIconKey(iconKey, () => {
      setRev(getIconRevision(iconKey));
    });
  }, [iconKey]);

  return rev;
}

function makeMonogram(label?: string): string {
  const clean = (label || '')
    .replace(/§[0-9a-fk-or]/gi, '')
    .replace(/^[\[\(【（\s]+/, '')
    .trim();
  if (!clean) return '?';
  const firstCode = clean.charCodeAt(0);
  // Show crisp single Chinese character for CJK names, or up to 2 ASCII characters
  if (firstCode >= 0x4e00 && firstCode <= 0x9fff) {
    return clean.slice(0, 1);
  }
  return clean.slice(0, 2).toUpperCase();
}

export interface GameIconProps {
  iconKey?: string;
  label?: string;
  size?: number;
  isFluid?: boolean;
  isEssentia?: boolean;
  eager?: boolean;
  className?: string;
  style?: JSX.CSSProperties;
  title?: string;
}

export function GameIcon({
  iconKey,
  label,
  size = 28,
  isFluid = false,
  isEssentia = false,
  eager = false,
  className,
  style,
  title
}: GameIconProps) {
  const rev = useIconRevision(iconKey);
  const [failed, setFailed] = useState(false);
  const [retryBump, setRetryBump] = useState(0);
  const retriedForKeyRef = useRef<string>('');
  const retryTimerRef = useRef<number | null>(null);

  // Reset error state whenever iconKey changes or `icons.ready` increments rev
  useEffect(() => {
    if (retryTimerRef.current !== null) {
      window.clearTimeout(retryTimerRef.current);
      retryTimerRef.current = null;
    }
    setFailed(false);
    if (retriedForKeyRef.current !== (iconKey || '')) {
      setRetryBump(0);
    }
    return () => {
      if (retryTimerRef.current !== null) {
        window.clearTimeout(retryTimerRef.current);
        retryTimerRef.current = null;
      }
    };
  }, [iconKey, rev]);

  function handleImgError() {
    setFailed(true);
    const keyVal = iconKey || '';
    // Schedule ONE gentle retry after 2800ms per mount/key if not already retried
    if (keyVal && retriedForKeyRef.current !== keyVal && retryTimerRef.current === null) {
      retriedForKeyRef.current = keyVal;
      retryTimerRef.current = window.setTimeout(() => {
        retryTimerRef.current = null;
        setRetryBump((n) => n + 1);
        setFailed(false);
      }, 2800);
    }
  }

  const url = buildIconUrl(iconKey, rev, retryBump);
  const radius = size >= 28 ? 6 : 4;

  if (!url || failed) {
    const monogram = makeMonogram(label);
    const fallbackStyle: JSX.CSSProperties = {
      width: `${size}px`,
      height: `${size}px`,
      minWidth: `${size}px`,
      minHeight: `${size}px`,
      borderRadius: `${radius}px`,
      display: 'inline-flex',
      alignItems: 'center',
      justifyContent: 'center',
      fontSize: `${Math.max(9, Math.round(size * 0.44))}px`,
      fontWeight: 700,
      lineHeight: 1,
      letterSpacing: '-0.02em',
      userSelect: 'none',
      flexShrink: 0,
      boxSizing: 'border-box',
      background: isFluid
        ? 'linear-gradient(135deg, rgba(14,116,144,0.88), rgba(8,51,68,0.95))'
        : isEssentia
          ? 'linear-gradient(135deg, rgba(109,40,217,0.82), rgba(59,7,100,0.95))'
          : 'linear-gradient(135deg, #1b2840, #0d1524)',
      border: isFluid
        ? '1px solid rgba(24,224,232,0.48)'
        : isEssentia
          ? '1px solid rgba(168,85,247,0.48)'
          : '1px solid rgba(71,95,128,0.45)',
      color: isFluid ? '#cffafe' : isEssentia ? '#ede9fe' : '#cbd5e1',
      ...style
    };

    return (
      <span
        class={className ? `gd-game-icon-fallback ${className}` : 'gd-game-icon-fallback'}
        style={fallbackStyle}
        title={title}
        aria-hidden="true"
      >
        {monogram}
      </span>
    );
  }

  const imgStyle: JSX.CSSProperties = {
    width: `${size}px`,
    height: `${size}px`,
    minWidth: `${size}px`,
    minHeight: `${size}px`,
    objectFit: 'contain',
    imageRendering: 'pixelated',
    flexShrink: 0,
    display: 'block',
    ...style
  };

  return (
    <img
      src={url}
      alt={label || ''}
      title={title}
      loading={eager ? 'eager' : 'lazy'}
      decoding="async"
      draggable={false}
      class={className}
      style={imgStyle}
      onLoad={(e) => {
        const el = e.currentTarget as HTMLImageElement;
        if (el.naturalWidth === 0 || el.naturalHeight === 0) {
          handleImgError();
        }
      }}
      onError={handleImgError}
    />
  );
}

export interface SvgGameIconProps {
  iconKey?: string;
  label?: string;
  x: number;
  y: number;
  size: number;
  fallbackText?: string;
  textColor?: string;
}

export function SvgGameIcon({
  iconKey,
  label,
  x,
  y,
  size,
  fallbackText,
  textColor = '#cbd5e1'
}: SvgGameIconProps) {
  const rev = useIconRevision(iconKey);
  const [failed, setFailed] = useState(false);
  const [retryBump, setRetryBump] = useState(0);
  const retriedForKeyRef = useRef<string>('');
  const retryTimerRef = useRef<number | null>(null);

  useEffect(() => {
    if (retryTimerRef.current !== null) {
      window.clearTimeout(retryTimerRef.current);
      retryTimerRef.current = null;
    }
    setFailed(false);
    if (retriedForKeyRef.current !== (iconKey || '')) {
      setRetryBump(0);
    }
    return () => {
      if (retryTimerRef.current !== null) {
        window.clearTimeout(retryTimerRef.current);
        retryTimerRef.current = null;
      }
    };
  }, [iconKey, rev]);

  function handleError() {
    setFailed(true);
    const keyVal = iconKey || '';
    if (keyVal && retriedForKeyRef.current !== keyVal && retryTimerRef.current === null) {
      retriedForKeyRef.current = keyVal;
      retryTimerRef.current = window.setTimeout(() => {
        retryTimerRef.current = null;
        setRetryBump((n) => n + 1);
        setFailed(false);
      }, 2800);
    }
  }

  const url = buildIconUrl(iconKey, rev, retryBump);
  const monogram = fallbackText || makeMonogram(label);

  if (!url || failed) {
    return (
      <text
        x={x + size / 2}
        y={y + size / 2 + size * 0.17}
        text-anchor="middle"
        fill={textColor}
        font-size={Math.max(7.5, Math.round(size * 0.52 * 10) / 10)}
        font-weight="700"
        style={{ pointerEvents: 'none', userSelect: 'none' }}
      >
        {monogram}
      </text>
    );
  }

  return (
    <image
      href={url}
      x={x}
      y={y}
      width={size}
      height={size}
      preserveAspectRatio="xMidYMid meet"
      style={{ imageRendering: 'pixelated', pointerEvents: 'none' }}
      onError={handleError}
    />
  );
}
