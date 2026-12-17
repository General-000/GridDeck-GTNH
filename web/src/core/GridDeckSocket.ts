import { BinaryFrame } from './protocol';

type TextListener = (msg: Record<string, unknown>) => void;
type BinaryListener = (frame: BinaryFrame) => void;
type StatusListener = (status: 'connecting' | 'open' | 'closed') => void;

const HEADER_SIZE = 12;
const FLAG_DEFLATED = 1;
const FLAG_LAST_CHUNK = 1 << 1;

async function inflateZlib(data: Uint8Array): Promise<Uint8Array> {
  if (typeof DecompressionStream !== 'undefined') {
    const ds = new DecompressionStream('deflate');
    const writer = ds.writable.getWriter();
    writer.write(data as unknown as BufferSource);
    writer.close();
    const out = await new Response(ds.readable).arrayBuffer();
    return new Uint8Array(out);
  }
  throw new Error('Browser lacks DecompressionStream("deflate") for compressed binary frames');
}

export class GridDeckSocket {
  private ws: WebSocket | null = null;
  private url = '';
  private reqCounter = 0;
  private reconnectTimer: number | null = null;
  private pingTimer: number | null = null;
  private intentionalClose = false;

  private pending = new Map<string, { resolve: (v: Record<string, unknown>) => void; reject: (e: Error) => void; timer: number }>();
  private textListeners = new Set<TextListener>();
  private binaryListeners = new Map<number, Set<{ gen: number; fn: BinaryListener }>>();
  private binaryChannelGen = new Map<number, number>();
  private binaryChannelQueue = new Map<number, Promise<void>>();
  private connGen = 0;
  private statusListeners = new Set<StatusListener>();

  public bytesInLastSec = 0;
  private bytesInWindow = 0;
  private bwTimer: number | null = null;
  public lastRttMs = 0;
  public lastServerTickMs = 0;

  public connect(customEndpoint?: string): void {
    this.intentionalClose = false;
    if (customEndpoint && customEndpoint.trim()) {
      this.url = customEndpoint.trim();
    } else {
      const proto = location.protocol === 'https:' ? 'wss:' : 'ws:';
      this.url = `${proto}//${location.host}/ws`;
    }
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
    this.clearTimers();
    if (this.ws) {
      this.ws.close();
      this.ws = null;
    }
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

  public request(type: string, extra: Record<string, unknown> = {}, timeoutMs = 5000): Promise<Record<string, unknown>> {
    if (!this.ws || this.ws.readyState !== WebSocket.OPEN) {
      return Promise.reject(new Error('WebSocket 未连接'));
    }
    const reqId = `r${++this.reqCounter}`;
    const body = { type, reqId, ...extra };
    return new Promise((resolve, reject) => {
      const timer = window.setTimeout(() => {
        this.pending.delete(reqId);
        reject(new Error(`请求 ${type} 超时 (${timeoutMs}ms)`));
      }, timeoutMs);
      this.pending.set(reqId, { resolve, reject, timer });
      this.ws!.send(JSON.stringify(body));
    });
  }

  public sendBinary(channel: number, op: number, seq: number, payload: Uint8Array, lastChunk = true): void {
    if (!this.ws || this.ws.readyState !== WebSocket.OPEN) {
      throw new Error('WebSocket 未连接');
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

  private openSocket(): void {
    this.emitStatus('connecting');
    const myConnGen = ++this.connGen;
    this.binaryChannelQueue.clear();
    const ws = new WebSocket(this.url);
    ws.binaryType = 'arraybuffer';
    this.ws = ws;

    ws.onopen = () => {
      if (myConnGen !== this.connGen) return;
      this.emitStatus('open');
      this.startHeartbeat();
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
              p.reject(new Error(`[${msg.code}] ${msg.message}`));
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
      this.emitStatus('closed');
      this.stopHeartbeat();
      this.pending.forEach((p) => {
        window.clearTimeout(p.timer);
        p.reject(new Error('连接已断开'));
      });
      this.pending.clear();
      if (!this.intentionalClose && this.reconnectTimer === null) {
        this.reconnectTimer = window.setTimeout(() => {
          this.reconnectTimer = null;
          this.openSocket();
        }, 2000);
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

  private async handleBinaryOrdered(myConnGen: number, channel: number, capturedGen: number, raw: ArrayBuffer): Promise<void> {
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
      payload = await inflateZlib(payload);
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

  private startHeartbeat(): void {
    this.stopHeartbeat();
    this.pingTimer = window.setInterval(async () => {
      const t0 = performance.now();
      try {
        const res = await this.request('ping', {}, 4000);
        this.lastRttMs = Math.round(performance.now() - t0);
        if (typeof res.tickMs === 'number') {
          this.lastServerTickMs = res.tickMs;
        }
      } catch {
        // heartbeat timeout handled by reconnect
      }
    }, 10000);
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
