import { useState } from 'preact/hooks';

interface Props {
  allowLocalNoAuth: boolean;
  modVersion: string;
  onLoggedIn: () => void;
}

export function LoginView({ allowLocalNoAuth, modVersion, onLoggedIn }: Props) {
  const [mode, setMode] = useState<'code' | 'password'>('code');
  const [username, setUsername] = useState('');
  const [secret, setSecret] = useState('');
  const [error, setError] = useState('');
  const [busy, setBusy] = useState(false);

  async function submit(e: Event) {
    e.preventDefault();
    setError('');
    setBusy(true);
    try {
      const payload = mode === 'code'
        ? { mode: 'code', username, code: secret }
        : { mode: 'password', username, password: secret };
      const resp = await fetch('/api/auth/login', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify(payload)
      });
      const data = await resp.json();
      if (!resp.ok || !data.ok) {
        setError(data.message || '登录失败');
      } else {
        onLoggedIn();
      }
    } catch {
      setError('无法连接 GridDeck 服务端');
    } finally {
      setBusy(false);
    }
  }

  async function localDirect() {
    setError('');
    setBusy(true);
    try {
      const resp = await fetch('/api/auth/login', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ mode: 'local' })
      });
      const data = await resp.json();
      if (!resp.ok || !data.ok) {
        setError(data.message || '本地免密登录不可用');
      } else {
        onLoggedIn();
      }
    } finally {
      setBusy(false);
    }
  }

  return (
    <div class="login-wrap">
      <div class="card login-card">
        <div class="brand" style="margin-bottom:14px">
          <div class="logo">GD</div>
          <div>
            <div>GridDeck 网格中枢</div>
            <div class="muted">Core Platform v{modVersion}</div>
          </div>
        </div>

        <div class="row" style="margin-bottom:14px">
          <button type="button" class={`btn ${mode === 'code' ? 'active' : ''}`} onClick={() => setMode('code')}>
            一次性登录码 (/gd code)
          </button>
          <button type="button" class={`btn ${mode === 'password' ? 'active' : ''}`} onClick={() => setMode('password')}>
            长期密码 (/gd passwd)
          </button>
        </div>

        <form onSubmit={submit}>
          <div class="field">
            <label class="muted">玩家名</label>
            <input type="text" value={username} onInput={(e) => setUsername((e.target as HTMLInputElement).value)} placeholder="如 Starshards456" required />
          </div>
          <div class="field">
            <label class="muted">{mode === 'code' ? '6 位登录码' : '密码'}</label>
            <input
              type={mode === 'code' ? 'text' : 'password'}
              value={secret}
              onInput={(e) => setSecret((e.target as HTMLInputElement).value)}
              placeholder={mode === 'code' ? '游戏内输入 /gd code 获取' : '输入设置的密码'}
              required
            />
          </div>
          {error && <p style="color:var(--red);margin:6px 0 10px">{error}</p>}
          <div class="row">
            <button type="submit" class="btn primary" disabled={busy}>
              {busy ? '登录中…' : '登录中枢'}
            </button>
            {allowLocalNoAuth && (
              <button type="button" class="btn" disabled={busy} onClick={localDirect}>
                单人本地免密直连
              </button>
            )}
          </div>
        </form>
      </div>
    </div>
  );
}
