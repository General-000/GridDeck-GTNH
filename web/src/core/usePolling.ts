import { useEffect, useRef } from 'preact/hooks';
import { GridDeckSocket } from './GridDeckSocket';

export interface UsePollingOptions {
  enabled?: boolean;
  immediate?: boolean;
  socket?: GridDeckSocket;
  pauseWhenHidden?: boolean;
}

/**
 * Visibility-aware, socket-aware, non-overlapping polling hook.
 *
 * - Skips ticks when `document.hidden` (when `pauseWhenHidden` is true, default) or
 *   when `socket` is supplied and `!socket.isOpen`.
 * - Prevents overlapping concurrent invocations via `inFlightRef`.
 * - Fires an immediate catch-up tick when the tab becomes visible again or the socket opens.
 * - Cleans up intervals & event listeners on unmount or when `enabled` becomes false.
 */
export function usePolling(
  fn: () => void | Promise<void>,
  intervalMs: number,
  options?: UsePollingOptions
): void {
  const enabled = options?.enabled ?? true;
  const immediate = options?.immediate ?? true;
  const sock = options?.socket;
  const pauseWhenHidden = options?.pauseWhenHidden ?? true;

  const fnRef = useRef(fn);
  fnRef.current = fn;
  const inFlightRef = useRef(false);

  useEffect(() => {
    if (!enabled) return;

    let active = true;

    const canRun = (): boolean => {
      if (!active) return false;
      if (pauseWhenHidden && typeof document !== 'undefined' && document.hidden) return false;
      if (sock && !sock.isOpen) return false;
      return true;
    };

    const invoke = (): void => {
      if (!canRun() || inFlightRef.current) return;
      inFlightRef.current = true;
      try {
        const result = fnRef.current();
        if (result && typeof (result as Promise<void>).then === 'function') {
          (result as Promise<void>)
            .catch(() => {
              // Callers handle their own errors; suppress unhandled rejection in poller.
            })
            .finally(() => {
              inFlightRef.current = false;
            });
        } else {
          inFlightRef.current = false;
        }
      } catch {
        inFlightRef.current = false;
      }
    };

    if (immediate) {
      invoke();
    }

    const safeInterval = Math.max(50, Math.floor(intervalMs));
    const timer = window.setInterval(invoke, safeInterval);

    const onVisibilityChange = (): void => {
      if (typeof document !== 'undefined' && document.visibilityState === 'visible') {
        invoke();
      }
    };

    if (pauseWhenHidden && typeof document !== 'undefined') {
      document.addEventListener('visibilitychange', onVisibilityChange);
    }

    const offStatus = sock
      ? sock.onStatus((status) => {
          if (status === 'open') {
            invoke();
          }
        })
      : null;

    return () => {
      active = false;
      window.clearInterval(timer);
      if (pauseWhenHidden && typeof document !== 'undefined') {
        document.removeEventListener('visibilitychange', onVisibilityChange);
      }
      if (offStatus) {
        offStatus();
      }
    };
  }, [intervalMs, enabled, immediate, sock, pauseWhenHidden]);
}
