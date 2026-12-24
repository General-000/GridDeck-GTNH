import { UiLang } from './panelRegistry';
import { BinaryFrame } from './protocol';

type TextListener = (msg: Record<string, unknown>) => void;
type BinaryListener = (frame: BinaryFrame) => void;
type StatusListener = (status: 'connecting' | 'open' | 'closed') => void;

interface PendingRequest {
  resolve: (v: Record<string, unknown>) => void;
  reject: (e: Error) => void;
  timer: number;
}

interface TopicSubEntry {
  count: number;
  wantBinary: boolean;
}

const HEADER_SIZE = 12;
const FLAG_DEFLATED = 1;
const FLAG_LAST_CHUNK = 1 << 1;

const RECONNECT_BASE_MS = 1000;
const RECONNECT_MAX_MS = 30000;
const HEARTBEAT_INTERVAL_MS = 10000;
const HEARTBEAT_TIMEOUT_MS = 4000;
const MAX_MISSED_PINGS = 2;

function resolveUiLang(explicit?: UiLang): UiLang {
  if (explicit === 'en' || explicit === 'zh') return explicit;
  if (typeof document !== 'undefined') {
    const docLang = (document.documentElement?.lang || '').trim().toLowerCase();
    if (docLang.startsWith('en')) return 'en';
  }
  return 'zh';
}

async function inflateZlib(data: Uint8Array, lang: UiLang): Promise<Uint8Array> {
  if (typeof DecompressionStream !== 'undefined') {
    const ds = new DecompressionStream('deflate');
    const writer = ds.writable.getWriter();
    writer.write(data as unknown as BufferSource);
    writer.close();
    const out = await new Response(ds.readable).arrayBuffer();
    return new Uint8Array(out);
  }
  throw new Error(
    lang === 'en'
      ? 'Browser lacks DecompressionStream("deflate") for compressed binary frames'
      : '当前浏览器不支持 DecompressionStream("deflate")，无法解压二进制帧'
  );
}

export class GridDeckSocket {
  private ws: WebSocket | null = null;
  private url = '';
  private reqCounter = 0;
  private reconnectTimer: number | null = null;
  private pingTimer: number | null = null;
  private intentionalClose = false;
  private reconnectAttempts = 0;
  private deferredReconnect = false;
  private missedPings = 0;
  private langOverride?: UiLang;
  private visibilityListenerAttached = false;

  private pending = new Map<string, PendingRequest>();
  private textListeners = new Set<TextListener>();
  private binaryListeners = new Map<number, Set<{ gen: number; fn: BinaryListener }>>();
  private binaryChannelGen = new Map<number, number>();
  private binaryChannelQueue = new Map<number, Promise<void>>();
  private topicSubs = new Map<string, TopicSubEntry>();
  private connGen = 0;
  private statusListeners = new Set<StatusListener>();

  public bytesInLastSec = 0;
  private bytesInWindow = 0;
  private bwTimer: number | null = null;
  public lastRttMs = 0;
  public lastServerTickMs = 0;

  public get isOpen(): boolean {
    return this.ws !== null && this.ws.readyState === WebSocket.OPEN;
  }

  public setLang(lang: UiLang): void {
    this.langOverride = lang;
  }

  private errText(zh: string, en: string): string {
    return resolveUiLang(this.langOverride) === 'en' ? en : zh;
  }

  private readonly onVisibilityChange = (): void => {
    if (this.intentionalClose) return;
    if (typeof document === 'undefined' || document.hidden) return;
    if (this.isOpen) return;
    if (this.deferredReconnect || this.reconnectTimer !== null || this.ws === null) {
      if (this.reconnectTimer !== null) {
        window.clearTimeout(this.reconnectTimer);
        this.reconnectTimer = null;
      }
      this.deferredReconnect = false;
      this.openSocket();
    }
  };

  private attachVisibilityListener(): void {
    if (this.visibilityListenerAttached || typeof document === 'undefined') return;
    document.addEventListener('visibilitychange', this.onVisibilityChange);
    this.visibilityListenerAttached = true;
  }

  private detachVisibilityListener(): void {
    if (!this.visibilityListenerAttached || typeof document === 'undefined') return;
    document.removeEventListener('visibilitychange', this.onVisibilityChange);
    this.visibilityListenerAttached = false;
  }

  public connect(customEndpoint?: string): void {
    this.intentionalClose = false;
    this.reconnectAttempts = 0;
    this.deferredReconnect = false;
    if (customEndpoint && customEndpoint.trim()) {
      this.url = customEndpoint.trim();
    } else {
      const proto = location.protocol === 'https:' ? 'wss:' : 'ws:';
      this.url = `${proto}//${location.host}/ws`;
    }
    this.attachVisibilityListener();
    this.openSocket();
    if (this.bwTimer === null) {
      this.bwTimer = window.setInterval(() => {
        this.bytesInLastSec = this.bytesInWindow;
        this.bytesInWindow = 0;
      }, 1000);
    }
  }

  public disconnect(): void {
    this.intentionalClose = true;
    this.deferredReconnect = false;
    this.reconnectAttempts = 0;
    this.missedPings = 0;
    this.connGen += 1;
    this.clearTimers();
    this.detachVisibilityListener();
    this.rejectAllPending(this.errText('连接已断开', 'Connection closed'));
    this.detachAndCloseSocket(1000, 'client disconnect');
    this.binaryChannelQueue.clear();
    this.emitStatus('closed');
  }

  public onText(fn: TextListener): () => void {
    this.textListeners.add(fn);
    return () => this.textListeners.delete(fn);
  }

  public onBinaryChannel(channel: number, fn: BinaryListener): () => void {
    const gen = (this.binaryChannelGen.get(channel) || 0) + 1;
    this.binaryChannelGen.set(channel, gen);
    let set = this.binaryListeners.get(channel);
    if (!set) {
      set = new Set();
      this.binaryListeners.set(channel, set);
    }
    const entry = { gen, fn };
    set.add(entry);
    return () => {
      set?.delete(entry);
      if (set && set.size === 0) {
        this.binaryListeners.delete(channel);
        this.binaryChannelQueue.delete(channel);
        this.binaryChannelGen.set(channel, (this.binaryChannelGen.get(channel) || 0) + 1);
      }
    };
  }

  public onStatus(fn: StatusListener): () => void {
    this.statusListeners.add(fn);
    return () => this.statusListeners.delete(fn);
  }

  /**
   * Reference-counted topic subscription with automatic re-subscription on reconnect.
   * Sends `subscribe` on 0 -> 1 transition and `unsubscribe` only when refcount drops to 0.
   */
  public subscribeTopic(topic: string, opts?: { wantBinary?: boolean }): () => void {
    const cleanTopic = topic.trim();
    if (!cleanTopic) {
      return () => {};
    }
    let disposed = false;
    const wantBinary = Boolean(opts?.wantBinary);
    const existing = this.topicSubs.get(cleanTopic);

    if (!existing) {
      this.topicSubs.set(cleanTopic, { count: 1, wantBinary });
      if (this.isOpen) {
        this.request('subscribe', { topic: cleanTopic, wantBinary }).catch(() => {});
      }
    } else {
      existing.count += 1;
      if (wantBinary && !existing.wantBinary) {
        existing.wantBinary = true;
        if (this.isOpen) {
          this.request('subscribe', { topic: cleanTopic, wantBinary: true }).catch(() => {});
        }
      }
    }

    return () => {
      if (disposed) return;
      disposed = true;
      const cur = this.topicSubs.get(cleanTopic);
      if (!cur) return;
      cur.count -= 1;
      if (cur.count <= 0) {
        this.topicSubs.delete(cleanTopic);
        if (this.isOpen) {
          this.request('unsubscribe', { topic: cleanTopic }).catch(() => {});
        }
      }
    };
  }

  public request(type: string, extra: Record<string, unknown> = {}, timeoutMs = 5000): Promise<Record<string, unknown>> {
    if (!this.isOpen || !this.ws) {
      return Promise.reject(new Error(this.errText('WebSocket 未连接', 'WebSocket is not connected')));
    }
    const reqId = `r${++this.reqCounter}`;
    const body = { type, reqId, ...extra };
    return new Promise((resolve, reject) => {
      const timer = window.setTimeout(() => {
        this.pending.delete(reqId);
        reject(
          new Error(
            this.errText(
              `请求 ${type} 超时 (${timeoutMs}ms)`,
              `Request ${type} timed out (${timeoutMs}ms)`
            )
          )
        );
      }, timeoutMs);
      this.pending.set(reqId, { resolve, reject, timer });
      try {
        this.ws!.send(JSON.stringify(body));
      } catch (err) {
        window.clearTimeout(timer);
        this.pending.delete(reqId);
        reject(err instanceof Error ? err : new Error(String(err)));
      }
    });
  }

  public sendBinary(channel: number, op: number, seq: number, payload: Uint8Array, lastChunk = true): void {
    if (!this.isOpen || !this.ws) {
      throw new Error(this.errText('WebSocket 未连接', 'WebSocket is not connected'));
    }
    const buf = new ArrayBuffer(HEADER_SIZE + payload.byteLength);
    const view = new DataView(buf);
    view.setUint8(0, 0x01);
    view.setUint8(1, op & 0xff);
    view.setUint16(2, channel & 0xffff, false);
    view.setUint32(4, seq >>> 0, false);
    view.setUint32(8, lastChunk ? FLAG_LAST_CHUNK : 0, false);
    new Uint8Array(buf, HEADER_SIZE).set(payload);
    this.ws.send(buf);
  }

  private detachAndCloseSocket(code = 1000, reason = ''): void {
    const prev = this.ws;
    this.ws = null;
    if (!prev) return;
    prev.onopen = null;
    prev.onmessage = null;
    prev.onclose = null;
    prev.onerror = null;
    try {
      if (prev.readyState === WebSocket.OPEN || prev.readyState === WebSocket.CONNECTING) {
        prev.close(code, reason);
      }
    } catch {
      // ignore close errors on stale socket
    }
  }

  private rejectAllPending(message: string): void {
    if (this.pending.size === 0) return;
    const entries = Array.from(this.pending.values());
    this.pending.clear();
    for (const p of entries) {
      window.clearTimeout(p.timer);
      p.reject(new Error(message));
    }
  }

  private resubscribeAllTopics(): void {
    if (!this.isOpen || this.topicSubs.size === 0) return;
    this.topicSubs.forEach((entry, topic) => {
      if (entry.count > 0) {
        this.request('subscribe', { topic, wantBinary: entry.wantBinary }).catch(() => {});
      }
    });
  }

  private scheduleReconnect(): void {
    if (this.intentionalClose || this.reconnectTimer !== null) return;
    if (typeof document !== 'undefined' && document.hidden) {
      this.deferredReconnect = true;
      return;
    }
    const exp = Math.min(RECONNECT_MAX_MS, RECONNECT_BASE_MS * Math.pow(2, this.reconnectAttempts));
    const jitter = Math.floor(Math.random() * Math.min(250, Math.round(exp * 0.2)));
    const delay = Math.min(RECONNECT_MAX_MS, exp + jitter);
    this.reconnectAttempts += 1;
    this.reconnectTimer = window.setTimeout(() => {
      this.reconnectTimer = null;
      if (!this.intentionalClose) {
        this.openSocket();
      }
    }, delay);
  }

  private openSocket(): void {
    if (this.reconnectTimer !== null) {
      window.clearTimeout(this.reconnectTimer);
      this.reconnectTimer = null;
    }
    this.stopHeartbeat();
    const myConnGen = ++this.connGen;
    this.detachAndCloseSocket(1000, 'reconnecting');
    this.binaryChannelQueue.clear();
    this.missedPings = 0;
    this.emitStatus('connecting');

    const ws = new WebSocket(this.url);
    ws.binaryType = 'arraybuffer';
    this.ws = ws;

    ws.onopen = () => {
      if (myConnGen !== this.connGen) return;
      this.reconnectAttempts = 0;
      this.deferredReconnect = false;
      this.missedPings = 0;
      this.startHeartbeat(myConnGen);
      this.resubscribeAllTopics();
      this.emitStatus('open');
    };

    ws.onmessage = (ev) => {
      if (myConnGen !== this.connGen) return;
      if (typeof ev.data === 'string') {
        this.bytesInWindow += ev.data.length;
        try {
          const msg = JSON.parse(ev.data) as Record<string, unknown>;
          const reqId = typeof msg.reqId === 'string' ? msg.reqId : null;
          if (reqId && this.pending.has(reqId)) {
            const p = this.pending.get(reqId)!;
            this.pending.delete(reqId);
            window.clearTimeout(p.timer);
            if (msg.type === 'error') {
              p.reject(new Error(`[${String(msg.code ?? 'error')}] ${String(msg.message ?? '')}`));
            } else {
              p.resolve(msg);
            }
          }
          this.textListeners.forEach((fn) => fn(msg));
        } catch {
          // ignore malformed JSON
        }
      } else if (ev.data instanceof ArrayBuffer) {
        this.bytesInWindow += ev.data.byteLength;
        this.enqueueBinary(myConnGen, ev.data);
      }
    };

    ws.onclose = () => {
      if (myConnGen !== this.connGen) return;
      this.ws = null;
      this.stopHeartbeat();
      this.rejectAllPending(this.errText('连接已断开', 'Connection closed'));
      this.emitStatus('closed');
      if (!this.intentionalClose) {
        this.scheduleReconnect();
      }
    };
  }

  private enqueueBinary(myConnGen: number, raw: ArrayBuffer): void {
    if (raw.byteLength < HEADER_SIZE) return;
    const view = new DataView(raw);
    const channel = view.getUint16(2, false);
    const capturedGen = this.binaryChannelGen.get(channel) || 0;
    const prev = this.binaryChannelQueue.get(channel) || Promise.resolve();
    const next = prev
      .then(() => this.handleBinaryOrdered(myConnGen, channel, capturedGen, raw))
      .catch(() => {
        // Isolate malformed/corrupt binary frames so the channel queue stays alive
      });
    this.binaryChannelQueue.set(channel, next);
  }

  private async handleBinaryOrdered(
    myConnGen: number,
    channel: number,
    capturedGen: number,
    raw: ArrayBuffer
  ): Promise<void> {
    if (myConnGen !== this.connGen) return;
    const view = new DataView(raw);
    const version = view.getUint8(0);
    const op = view.getUint8(1);
    const seq = view.getUint32(4, false);
    const flags = view.getUint32(8, false);
    const deflated = (flags & FLAG_DEFLATED) !== 0;
    const lastChunk = (flags & FLAG_LAST_CHUNK) !== 0;
    let payload: Uint8Array = new Uint8Array(raw, HEADER_SIZE);
    if (deflated && payload.byteLength > 0) {
      payload = await inflateZlib(payload, resolveUiLang(this.langOverride));
    }
    if (myConnGen !== this.connGen) return;
    const currentGen = this.binaryChannelGen.get(channel) || 0;
    if (currentGen !== capturedGen) {
      // Listener was rebound / channel recycled while inflate was in-flight; drop stale frame
      return;
    }
    const frame: BinaryFrame = { version, op, channel, seq, flags, deflated, lastChunk, payload };
    const listeners = this.binaryListeners.get(channel);
    if (listeners) {
      listeners.forEach((entry) => {
        if (entry.gen <= capturedGen) {
          entry.fn(frame);
        }
      });
    }
  }

  private startHeartbeat(myConnGen: number): void {
    this.stopHeartbeat();
    this.pingTimer = window.setInterval(async () => {
      if (myConnGen !== this.connGen || !this.isOpen) return;
      const t0 = performance.now();
      try {
        const res = await this.request('ping', {}, HEARTBEAT_TIMEOUT_MS);
        if (myConnGen !== this.connGen) return;
        this.missedPings = 0;
        this.lastRttMs = Math.round(performance.now() - t0);
        if (typeof res.tickMs === 'number') {
          this.lastServerTickMs = res.tickMs;
        }
      } catch {
        if (myConnGen !== this.connGen) return;
        this.missedPings += 1;
        if (this.missedPings >= MAX_MISSED_PINGS) {
          this.stopHeartbeat();
          try {
            this.ws?.close(4000, 'heartbeat timeout');
          } catch {
            // ignore close error on zombie socket
          }
        }
      }
    }, HEARTBEAT_INTERVAL_MS);
  }

  private stopHeartbeat(): void {
    if (this.pingTimer !== null) {
      window.clearInterval(this.pingTimer);
      this.pingTimer = null;
    }
  }

  private clearTimers(): void {
    this.stopHeartbeat();
    if (this.reconnectTimer !== null) {
      window.clearTimeout(this.reconnectTimer);
      this.reconnectTimer = null;
    }
    if (this.bwTimer !== null) {
      window.clearInterval(this.bwTimer);
      this.bwTimer = null;
    }
  }

  private emitStatus(s: 'connecting' | 'open' | 'closed'): void {
    this.statusListeners.forEach((fn) => fn(s));
  }
}

export const socket = new GridDeckSocket();
