import { useEffect, useState } from 'preact/hooks';
import { socket } from '../../core/GridDeckSocket';
import { PanelProps } from '../../core/panelRegistry';

export function ExamplePanel({ hello }: PanelProps) {
  const [echoRes, setEchoRes] = useState<string>('');
  const [contractRes, setContractRes] = useState<string>('');
  const [binChannel, setBinChannel] = useState<number | null>(null);
  const [binLog, setBinLog] = useState<string[]>([]);
  const [crashNow, setCrashNow] = useState(false);

  if (crashNow) {
    throw new Error('模拟扩展面板 JS 渲染崩溃（测试 ErrorBoundary 隔离）');
  }

  useEffect(() => {
    return () => {
      if (binChannel !== null) {
        socket.request('unsubscribe', { topic: 'ext.example:stream:demo' }).catch(() => {});
      }
    };
  }, [binChannel]);

  async function runEcho() {
    try {
      const res = await socket.request('ext.example.echo', {
        payload: { text: 'Hello GridDeck Core', ts: Date.now() }
      });
      setEchoRes(JSON.stringify(res.payload, null, 2));
    } catch (e) {
      setEchoRes((e as Error).message);
    }
  }

  async function runContract(mode: string, timeoutMs = 500) {
    try {
      const res = await socket.request('ext.example.test_contract', {
        payload: { mode, timeoutMs }
      });
      setContractRes(JSON.stringify(res.payload, null, 2));
    } catch (e) {
      setContractRes((e as Error).message);
    }
  }

  async function toggleBinarySub() {
    if (binChannel !== null) {
      await socket.request('unsubscribe', { topic: 'ext.example:stream:demo' });
      setBinChannel(null);
      return;
    }
    const res = await socket.request('subscribe', {
      topic: 'ext.example:stream:demo',
      wantBinary: true
    });
    const ch = Number(res.binaryChannel);
    setBinChannel(ch);
    const dec = new TextDecoder();
    socket.onBinaryChannel(ch, (frame) => {
      const txt = dec.decode(frame.payload);
      setBinLog((prev) => [`[ch=${frame.channel} op=0x${frame.op.toString(16)} seq=${frame.seq} gz=${frame.deflated}] ${txt}`, ...prev].slice(0, 8));
    });
  }

  function sendBinaryPing() {
    if (binChannel === null) return;
    const bytes = new TextEncoder().encode('client-binary-' + Date.now());
    socket.sendBinary(binChannel, 0x02, 1, bytes, true);
  }

  return (
    <div>
      <div class="card">
        <h3>示例扩展面板（<code>ext.example</code>）</h3>
        <p class="muted">
          当前用户：<code>{hello.user.name}</code>（OP: <code>{String(hello.user.op)}</code> · 来源: <code>{hello.user.opSource}</code>）
        </p>
        <div class="row">
          <button class="btn primary" onClick={runEcho}>测试文本 RPC (ext.example.echo)</button>
          <button class="btn" onClick={toggleBinarySub}>
            {binChannel !== null ? `退订二进制流 (Channel ${binChannel})` : '订阅二进制压缩流'}
          </button>
          {binChannel !== null && (
            <button class="btn" onClick={sendBinaryPing}>上行发送二进制帧</button>
          )}
          <button class="btn danger" onClick={() => setCrashNow(true)}>触发面板崩溃（测隔离）</button>
        </div>
        {echoRes && <pre>{echoRes}</pre>}
        {binLog.length > 0 && <pre>{binLog.join('\n')}</pre>}
      </div>

      <div class="card">
        <h3>跨扩展契约验证（V3 线程模型与超时）</h3>
        <div class="row">
          <button class="btn" onClick={() => runContract('echo', 500)}>调用 MAIN_THREAD 契约</button>
          <button class="btn" onClick={() => runContract('slow_timeout', 100)}>调用 ASYNC 契约（250ms 延迟 / 100ms 超时）</button>
          <button class="btn" onClick={() => runContract('main_sync_async_err', 500)}>测试主线程防死锁拦截</button>
        </div>
        {contractRes && <pre>{contractRes}</pre>}
      </div>
    </div>
  );
}
