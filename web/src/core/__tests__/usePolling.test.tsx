import { render } from 'preact';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { GridDeckSocket } from '../GridDeckSocket';
import { usePolling } from '../usePolling';

function setHidden(hidden: boolean): void {
  Object.defineProperty(document, 'hidden', { configurable: true, get: () => hidden });
  Object.defineProperty(document, 'visibilityState', {
    configurable: true,
    get: () => (hidden ? 'hidden' : 'visible')
  });
}

class StubWebSocket {
  public static readonly CONNECTING = 0;
  public static readonly OPEN = 1;
  public static readonly CLOSING = 2;
  public static readonly CLOSED = 3;
  public static latest: StubWebSocket | null = null;

  public readyState = StubWebSocket.CONNECTING;
  public binaryType = 'blob';
  public onopen: ((ev: Event) => void) | null = null;
  public onmessage: ((ev: MessageEvent) => void) | null = null;
  public onclose: ((ev: CloseEvent) => void) | null = null;
  public onerror: ((ev: Event) => void) | null = null;

  constructor(_url: string) {
    StubWebSocket.latest = this;
  }
  public send(_data: string | ArrayBuffer): void {}
  public close(): void {
    this.readyState = StubWebSocket.CLOSED;
    this.onclose?.(new Event('close') as CloseEvent);
  }
  public openNow(): void {
    this.readyState = StubWebSocket.OPEN;
    this.onopen?.(new Event('open'));
  }
}

function PollingHarness({
  fn,
  intervalMs,
  enabled = true,
  immediate = true,
  socket
}: {
  fn: () => void | Promise<void>;
  intervalMs: number;
  enabled?: boolean;
  immediate?: boolean;
  socket?: GridDeckSocket;
}) {
  usePolling(fn, intervalMs, { enabled, immediate, socket });
  return <div />;
}

async function flushEffects(): Promise<void> {
  // Preact schedules useEffect via requestAnimationFrame / setTimeout(100) fallback
  await vi.advanceTimersByTimeAsync(120);
}

describe('usePolling', () => {
  const originalWebSocket = globalThis.WebSocket;
  let container: HTMLDivElement;

  beforeEach(() => {
    vi.useFakeTimers();
    setHidden(false);
    StubWebSocket.latest = null;
    vi.stubGlobal('WebSocket', StubWebSocket);
    container = document.createElement('div');
    document.body.appendChild(container);
  });

  afterEach(() => {
    render(null, container);
    container.remove();
    vi.useRealTimers();
    vi.restoreAllMocks();
    vi.stubGlobal('WebSocket', originalWebSocket);
    setHidden(false);
  });

  it('pauses when hidden, skips overlapping async ticks, catches up on visible, and stops when disabled', async () => {
    const gate: { release: (() => void) | null } = { release: null };
    const tick = vi.fn<() => Promise<void>>(
      () =>
        new Promise<void>((res) => {
          gate.release = res;
        })
    );

    render(<PollingHarness fn={tick} intervalMs={1000} enabled={true} />, container);
    await flushEffects();
    expect(tick).toHaveBeenCalledTimes(1);

    // While first promise is still in-flight, interval ticks MUST NOT overlap
    await vi.advanceTimersByTimeAsync(3500);
    expect(tick).toHaveBeenCalledTimes(1);

    // Release first call -> next interval fires cleanly
    gate.release?.();
    await Promise.resolve();
    await vi.advanceTimersByTimeAsync(1000);
    expect(tick).toHaveBeenCalledTimes(2);
    gate.release?.();
    await Promise.resolve();

    // Hide document -> ticks are skipped
    setHidden(true);
    await vi.advanceTimersByTimeAsync(5000);
    expect(tick).toHaveBeenCalledTimes(2);

    // Restore visibility -> immediate catch-up tick fires
    setHidden(false);
    document.dispatchEvent(new Event('visibilitychange'));
    expect(tick).toHaveBeenCalledTimes(3);
    gate.release?.();
    await Promise.resolve();

    // Flip enabled -> false -> stops all polling
    render(<PollingHarness fn={tick} intervalMs={1000} enabled={false} />, container);
    await flushEffects();
    await vi.advanceTimersByTimeAsync(5000);
    expect(tick).toHaveBeenCalledTimes(3);
  });

  it('skips ticks while socket is closed and catches up immediately when socket opens', async () => {
    const sock = new GridDeckSocket();
    sock.connect('ws://localhost:25580/ws');
    const tick = vi.fn<() => void>();

    render(<PollingHarness fn={tick} intervalMs={1000} socket={sock} />, container);
    await flushEffects();
    // Socket is still CONNECTING (not open) -> no ticks yet
    expect(tick).toHaveBeenCalledTimes(0);
    await vi.advanceTimersByTimeAsync(3000);
    expect(tick).toHaveBeenCalledTimes(0);

    // Socket transitions to open -> immediate catch-up tick!
    StubWebSocket.latest?.openNow();
    expect(tick).toHaveBeenCalledTimes(1);

    await vi.advanceTimersByTimeAsync(1000);
    expect(tick).toHaveBeenCalledTimes(2);

    sock.disconnect();
  });
});
