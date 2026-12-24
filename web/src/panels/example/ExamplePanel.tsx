import { useEffect, useRef, useState } from 'preact/hooks';
import { socket } from '../../core/GridDeckSocket';
import { tr } from '../../core/i18n';
import { PanelProps } from '../../core/panelRegistry';
import { asNum } from '../../core/parse';

export function ExamplePanel({ hello, lang }: PanelProps) {
  const [echoRes, setEchoRes] = useState<string>('');
  const [contractRes, setContractRes] = useState<string>('');
  const [binChannel, setBinChannel] = useState<number | null>(null);
  const [binLog, setBinLog] = useState<string[]>([]);
  const [crashNow, setCrashNow] = useState(false);

  const offBinaryRef = useRef<(() => void) | null>(null);
  const binChannelRef = useRef<number | null>(null);
  binChannelRef.current = binChannel;

  if (crashNow) {
    throw new Error(
      tr(
        lang,
        '模拟扩展面板 JS 渲染崩溃（测试 ErrorBoundary 隔离）',
        'Simulated extension panel JS render crash (testing ErrorBoundary isolation)'
      )
    );
  }

  useEffect(() => {
    return () => {
      if (offBinaryRef.current) {
        offBinaryRef.current();
        offBinaryRef.current = null;
      }
      if (binChannelRef.current !== null) {
        socket.request('unsubscribe', { topic: 'ext.example:stream:demo' }).catch(() => {});
      }
    };
  }, []);

  async function runEcho() {
    try {
      const res = await socket.request('ext.example.echo', {
        payload: { text: 'Hello GridDeck Core', ts: Date.now() }
      });
      setEchoRes(JSON.stringify(res.payload, null, 2));
    } catch (e) {
      setEchoRes(e instanceof Error ? e.message : String(e));
    }
  }

  async function runContract(mode: string, timeoutMs = 500) {
    try {
      const res = await socket.request('ext.example.test_contract', {
        payload: { mode, timeoutMs }
      });
      setContractRes(JSON.stringify(res.payload, null, 2));
    } catch (e) {
      setContractRes(e instanceof Error ? e.message : String(e));
    }
  }

  async function toggleBinarySub() {
    if (binChannel !== null) {
      if (offBinaryRef.current) {
        offBinaryRef.current();
        offBinaryRef.current = null;
      }
      await socket.request('unsubscribe', { topic: 'ext.example:stream:demo' }).catch(() => {});
      setBinChannel(null);
      return;
    }
    try {
      const res = await socket.request('subscribe', {
        topic: 'ext.example:stream:demo',
        wantBinary: true
      });
      const ch = asNum(res.binaryChannel, -1);
      if (ch < 0) return;
      setBinChannel(ch);
      const dec = new TextDecoder();
      if (offBinaryRef.current) offBinaryRef.current();
      offBinaryRef.current = socket.onBinaryChannel(ch, (frame) => {
        const txt = dec.decode(frame.payload);
        setBinLog((prev) =>
          [`[ch=${frame.channel} op=0x${frame.op.toString(16)} seq=${frame.seq} gz=${frame.deflated}] ${txt}`, ...prev].slice(
            0,
            8
          )
        );
      });
    } catch (e) {
      setEchoRes(e instanceof Error ? e.message : String(e));
    }
  }

  function sendBinaryPing() {
    if (binChannel === null) return;
    const bytes = new TextEncoder().encode('client-binary-' + Date.now());
    socket.sendBinary(binChannel, 0x02, 1, bytes, true);
  }

  return (
    <div>
      <div class="card">
        <h3>
          {tr(lang, '示例扩展面板', 'Example Extension Panel')} (<code>ext.example</code>)
        </h3>
        <p class="muted">
          {tr(lang, '当前用户：', 'Current user: ')}
          <code>{hello.user.name}</code>
          {tr(lang, '（管理员: ', ' (OP: ')}
          <code>{hello.user.op ? tr(lang, '是', 'Yes') : tr(lang, '否', 'No')}</code>
          {tr(lang, ' · 来源: ', ' · Source: ')}
          <code>{hello.user.opSource}</code>
          {tr(lang, '）', ')')}
        </p>
        <div class="row">
          <button type="button" class="btn primary" onClick={runEcho}>
            {tr(lang, '测试文本 RPC (ext.example.echo)', 'Test Text RPC (ext.example.echo)')}
          </button>
          <button type="button" class="btn" onClick={toggleBinarySub}>
            {binChannel !== null
              ? tr(lang, `退订二进制流 (通道 ${binChannel})`, `Unsubscribe Binary Stream (ch ${binChannel})`)
              : tr(lang, '订阅二进制压缩流', 'Subscribe Binary Compressed Stream')}
          </button>
          {binChannel !== null && (
            <button type="button" class="btn" onClick={sendBinaryPing}>
              {tr(lang, '上行发送二进制帧', 'Send Uplink Binary Frame')}
            </button>
          )}
          <button type="button" class="btn danger" onClick={() => setCrashNow(true)}>
            {tr(lang, '触发面板崩溃（测隔离）', 'Trigger Panel Crash (Test Boundary)')}
          </button>
        </div>
        {echoRes && <pre>{echoRes}</pre>}
        {binLog.length > 0 && <pre>{binLog.join('\n')}</pre>}
      </div>

      <div class="card">
        <h3>{tr(lang, '跨扩展契约验证（V3 线程模型与超时）', 'Cross-Extension Contract Test (V3 Threading & Timeout)')}</h3>
        <div class="row">
          <button type="button" class="btn" onClick={() => runContract('echo', 500)}>
            {tr(lang, '调用 MAIN_THREAD 契约', 'Call MAIN_THREAD Contract')}
          </button>
          <button type="button" class="btn" onClick={() => runContract('slow_timeout', 100)}>
            {tr(lang, '调用 ASYNC 契约（250ms 延迟 / 100ms 超时）', 'Call ASYNC Contract (250ms delay / 100ms timeout)')}
          </button>
          <button type="button" class="btn" onClick={() => runContract('main_sync_async_err', 500)}>
            {tr(lang, '测试主线程防死锁拦截', 'Test Main-Thread Deadlock Guard')}
          </button>
        </div>
        {contractRes && <pre>{contractRes}</pre>}
      </div>
    </div>
  );
}
