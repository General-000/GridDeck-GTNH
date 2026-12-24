import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { GridDeckSocket } from '../GridDeckSocket';

class MockWebSocket {
  public static readonly CONNECTING = 0;
  public static readonly OPEN = 1;
  public static readonly CLOSING = 2;
  public static readonly CLOSED = 3;
  public static instances: MockWebSocket[] = [];

  public readonly CONNECTING = 0;
  public readonly OPEN = 1;
  public readonly CLOSING = 2;
  public readonly CLOSED = 3;

  public url: string;
  public binaryType = 'blob';
  public readyState = MockWebSocket.CONNECTING;
  public sent: Array<string | ArrayBuffer> = [];
  public closeCalls: Array<{ code?: number; reason?: string }> = [];
  public sendThrows: Error | null = null;

  public onopen: ((ev: Event) => void) | null = null;
  public onmessage: ((ev: MessageEvent) => void) | null = null;
  public onclose: ((ev: CloseEvent) => void) | null = null;
  public onerror: ((ev: Event) => void) | null = null;

  constructor(url: string) {
    this.url = url;
    MockWebSocket.instances.push(this);
  }

  public send(data: string | ArrayBuffer): void {
    if (this.sendThrows) {
      throw this.sendThrows;
    }
    this.sent.push(data);
  }

  public close(code?: number, reason?: string): void {
    this.closeCalls.push({ code, reason });
    this.readyState = MockWebSocket.CLOSED;
    if (this.onclose) {
      this.onclose(new Event('close') as CloseEvent);
    }
  }

  public simulateOpen(): void {
    this.readyState = MockWebSocket.OPEN;
    if (this.onopen) {
      this.onopen(new Event('open'));
    }
  }

  public simulateText(payload: Record<string, unknown>): void {
    if (this.onmessage) {
      this.onmessage({ data: JSON.stringify(payload) } as MessageEvent);
    }
  }

  public simulateRemoteClose(): void {
    this.readyState = MockWebSocket.CLOSED;
    if (this.onclose) {
      this.onclose(new Event('close') as CloseEvent);
    }
  }
}

function parseSentJson(ws: MockWebSocket): Array<Record<string, unknown>> {
  return ws.sent
    .filter((x): x is string => typeof x === 'string')
    .map((s) => JSON.parse(s) as Record<string, unknown>);
}

function setDocumentHidden(hidden: boolean): void {
  Object.defineProperty(document, 'hidden', { configurable: true, get: () => hidden });
  Object.defineProperty(document, 'visibilityState', {
    configurable: true,
    get: () => (hidden ? 'hidden' : 'visible')
  });
}

describe('GridDeckSocket', () => {
  const originalWebSocket = globalThis.WebSocket;

  beforeEach(() => {
    vi.useFakeTimers();
    MockWebSocket.instances = [];
    vi.stubGlobal('WebSocket', MockWebSocket);
    setDocumentHidden(false);
  });

  afterEach(() => {
    vi.useRealTimers();
    vi.restoreAllMocks();
    vi.stubGlobal('WebSocket', originalWebSocket);
    setDocumentHidden(false);
  });

  it('closes zombie connection after 2 consecutive missed heartbeat pings and triggers reconnect', async () => {
    vi.spyOn(Math, 'random').mockReturnValue(0);
    const sock = new GridDeckSocket();
    sock.connect('ws://localhost:25580/ws');

    const ws1 = MockWebSocket.instances[0];
    expect(sock.isOpen).toBe(false);
    ws1.simulateOpen();
    expect(sock.isOpen).toBe(true);

    // 1st heartbeat at t=10s -> times out at t=14s (missedPings = 1, still open)
    await vi.advanceTimersByTimeAsync(10000);
    expect(parseSentJson(ws1).filter((m) => m.type === 'ping')).toHaveLength(1);
    await vi.advanceTimersByTimeAsync(4000);
    expect(ws1.closeCalls).toHaveLength(0);
    expect(sock.isOpen).toBe(true);

    // 2nd heartbeat at t=20s -> times out at t=24s (missedPings = 2 -> active close(4000))
    await vi.advanceTimersByTimeAsync(6000);
    expect(parseSentJson(ws1).filter((m) => m.type === 'ping')).toHaveLength(2);
    await vi.advanceTimersByTimeAsync(4000);

    expect(ws1.closeCalls).toHaveLength(1);
    expect(ws1.closeCalls[0]).toEqual({ code: 4000, reason: 'heartbeat timeout' });
    expect(sock.isOpen).toBe(false);

    // Reconnect kicks in after 1000ms backoff
    await vi.advanceTimersByTimeAsync(1000);
    expect(MockWebSocket.instances).toHaveLength(2);

    sock.disconnect();
  });

  it('resets missed ping counter when a ping succeeds', async () => {
    const sock = new GridDeckSocket();
    sock.connect('ws://localhost:25580/ws');
    const ws = MockWebSocket.instances[0];
    ws.simulateOpen();

    // 1st ping fails
    await vi.advanceTimersByTimeAsync(14000);
    expect(ws.closeCalls).toHaveLength(0);

    // 2nd ping succeeds
    await vi.advanceTimersByTimeAsync(6000);
    const pings = parseSentJson(ws).filter((m) => m.type === 'ping');
    expect(pings).toHaveLength(2);
    ws.simulateText({ type: 'pong', reqId: pings[1].reqId, tickMs: 12.5 });
    await vi.advanceTimersByTimeAsync(0);
    expect(sock.lastServerTickMs).toBe(12.5);

    // 3rd ping fails (only 1 consecutive miss -> must NOT close)
    await vi.advanceTimersByTimeAsync(14000);
    expect(ws.closeCalls).toHaveLength(0);
    expect(sock.isOpen).toBe(true);

    sock.disconnect();
  });

  it('ignores stale ws.onclose from superseded connection generation', async () => {
    const sock = new GridDeckSocket();
    const statuses: string[] = [];
    sock.onStatus((s) => statuses.push(s));

    sock.connect('ws://localhost:25580/ws');
    const ws1 = MockWebSocket.instances[0];
    const staleOnClose = ws1.onclose;
    ws1.simulateOpen();

    // Reconnect explicitly -> creates ws2 with higher connGen
    sock.connect('ws://localhost:25580/ws');
    const ws2 = MockWebSocket.instances[1];
    ws2.simulateOpen();
    expect(sock.isOpen).toBe(true);

    const statusCountBefore = statuses.length;
    const reqPromise = sock.request('platform.networks', {}, 5000);

    // Invoke captured old onclose handler manually to simulate race
    staleOnClose?.(new Event('close') as CloseEvent);

    expect(sock.isOpen).toBe(true);
    expect(statuses.length).toBe(statusCountBefore);
    expect(MockWebSocket.instances).toHaveLength(2);

    // Pending request on ws2 still resolves cleanly
    const sent = parseSentJson(ws2);
    ws2.simulateText({ type: 'platform.networks', reqId: sent[0].reqId, payload: { networks: [] } });
    try {
      await expect(reqPromise).resolves.toMatchObject({ type: 'platform.networks' });
    } finally {
      sock.disconnect();
    }
  });

  it('uses exponential backoff capped at 30s and defers reconnect while document is hidden', async () => {
    vi.spyOn(Math, 'random').mockReturnValue(0);
    const sock = new GridDeckSocket();
    sock.connect('ws://localhost:25580/ws');

    // Sequence of expected delays with random()=0: 1000, 2000, 4000, 8000, 16000, 30000, 30000
    const expectedDelays = [1000, 2000, 4000, 8000, 16000, 30000, 30000];
    for (let i = 0; i < expectedDelays.length; i++) {
      const current = MockWebSocket.instances[MockWebSocket.instances.length - 1];
      current.simulateRemoteClose();
      const countBefore = MockWebSocket.instances.length;

      await vi.advanceTimersByTimeAsync(expectedDelays[i] - 1);
      expect(MockWebSocket.instances.length).toBe(countBefore);

      await vi.advanceTimersByTimeAsync(1);
      expect(MockWebSocket.instances.length).toBe(countBefore + 1);
    }

    // Successful open resets backoff back to 1000ms
    const openedWs = MockWebSocket.instances[MockWebSocket.instances.length - 1];
    openedWs.simulateOpen();
    openedWs.simulateRemoteClose();
    const afterResetCount = MockWebSocket.instances.length;
    await vi.advanceTimersByTimeAsync(1000);
    expect(MockWebSocket.instances.length).toBe(afterResetCount + 1);

    // Hidden tab defers reconnect until visibilitychange back to visible
    setDocumentHidden(true);
    const hiddenWs = MockWebSocket.instances[MockWebSocket.instances.length - 1];
    hiddenWs.simulateRemoteClose();
    const countWhileHidden = MockWebSocket.instances.length;
    await vi.advanceTimersByTimeAsync(60000);
    expect(MockWebSocket.instances.length).toBe(countWhileHidden);

    setDocumentHidden(false);
    document.dispatchEvent(new Event('visibilitychange'));
    expect(MockWebSocket.instances.length).toBe(countWhileHidden + 1);

    sock.disconnect();
  });

  it('rejects all pending requests on disconnect and cleans up on synchronous ws.send failure', async () => {
    const sock = new GridDeckSocket();
    sock.setLang('en');
    sock.connect('ws://localhost:25580/ws');
    const ws = MockWebSocket.instances[0];
    ws.simulateOpen();

    const p1 = sock.request('test.op', {}, 5000);
    const p2 = sock.request('test.op2', {}, 5000);
    sock.disconnect();

    await expect(p1).rejects.toThrow('Connection closed');
    await expect(p2).rejects.toThrow('Connection closed');

    // Sync send throw clears pending immediately without dangling timeout
    sock.connect('ws://localhost:25580/ws');
    const ws2 = MockWebSocket.instances[1];
    ws2.simulateOpen();
    ws2.sendThrows = new Error('socket write failed');

    await expect(sock.request('test.fail', {}, 5000)).rejects.toThrow('socket write failed');
    // Advancing past timeout must not cause unhandled errors
    await vi.advanceTimersByTimeAsync(6000);

    sock.disconnect();
  });

  it('reference-counts subscribeTopic and automatically re-subscribes active topics on reconnect', async () => {
    vi.spyOn(Math, 'random').mockReturnValue(0);
    const sock = new GridDeckSocket();
    sock.connect('ws://localhost:25580/ws');
    const ws1 = MockWebSocket.instances[0];
    ws1.simulateOpen();

    // First subscriber: 0 -> 1 sends subscribe
    const unsub1 = sock.subscribeTopic('ext.alerts:live', { wantBinary: false });
    expect(parseSentJson(ws1).filter((m) => m.type === 'subscribe' && m.topic === 'ext.alerts:live')).toHaveLength(1);

    // Second subscriber on same topic: 1 -> 2 sends NO duplicate subscribe
    const unsub2 = sock.subscribeTopic('ext.alerts:live', { wantBinary: false });
    expect(parseSentJson(ws1).filter((m) => m.type === 'subscribe' && m.topic === 'ext.alerts:live')).toHaveLength(1);

    // Disposing first subscriber (twice, testing idempotency): 2 -> 1 sends NO unsubscribe
    unsub1();
    unsub1();
    expect(parseSentJson(ws1).filter((m) => m.type === 'unsubscribe')).toHaveLength(0);

    // Simulate drop & reconnect -> active topic MUST be re-subscribed automatically
    ws1.simulateRemoteClose();
    await vi.advanceTimersByTimeAsync(1000);
    const ws2 = MockWebSocket.instances[1];
    ws2.simulateOpen();

    const ws2Subs = parseSentJson(ws2).filter((m) => m.type === 'subscribe');
    expect(ws2Subs).toHaveLength(1);
    expect(ws2Subs[0]).toMatchObject({ type: 'subscribe', topic: 'ext.alerts:live', wantBinary: false });

    // Final disposer: 1 -> 0 sends unsubscribe
    unsub2();
    const ws2Unsubs = parseSentJson(ws2).filter((m) => m.type === 'unsubscribe');
    expect(ws2Unsubs).toHaveLength(1);
    expect(ws2Unsubs[0]).toMatchObject({ type: 'unsubscribe', topic: 'ext.alerts:live' });

    // Subsequent reconnect must NOT re-subscribe the unsubscribed topic
    ws2.simulateRemoteClose();
    await vi.advanceTimersByTimeAsync(1000);
    const ws3 = MockWebSocket.instances[2];
    ws3.simulateOpen();
    expect(parseSentJson(ws3).filter((m) => m.type === 'subscribe')).toHaveLength(0);

    sock.disconnect();
  });
});
