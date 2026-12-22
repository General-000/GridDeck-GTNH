import { useState } from 'preact/hooks';

interface Props {
  allowLocalNoAuth: boolean;
  modVersion: string;
  onLoggedIn: () => void;
}

export function LoginView({ allowLocalNoAuth, modVersion, onLoggedIn }: Props) {
  const [mode, setMode] = useState<'code' | 'password' | 'token'>('code');
  const [username, setUsername] = useState('');
  const [secret, setSecret] = useState('');
  const [error, setError] = useState('');
  const [busy, setBusy] = useState(false);

  async function submit(e: Event) {
    e.preventDefault();
    setError('');
    setBusy(true);
    try {
      const payload = mode === 'token'
        ? { mode: 'token', token: secret.trim() }
        : mode === 'code'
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
        <div class="brand" style="margin-bottom:16px">
          <div class="logo">GD</div>
          <div>
            <div style="font-size:16px;color:var(--cyan)">GridDeck 网格中枢</div>
            <div class="muted">GTNH 2.9.0+ Platform v{modVersion}</div>
          </div>
        </div>

        <div class="row" style="margin-bottom:14px">
          <button type="button" class={`btn ${mode === 'code' ? 'active' : ''}`} onClick={() => { setMode('code'); setError(''); }}>
            登录码 (/gd code)
          </button>
          <button type="button" class={`btn ${mode === 'password' ? 'active' : ''}`} onClick={() => { setMode('password'); setError(''); }}>
            密码 (/gd passwd)
          </button>
          <button type="button" class={`btn ${mode === 'token' ? 'active' : ''}`} onClick={() => { setMode('token'); setError(''); }}>
            访问令牌 (Token)
          </button>
        </div>

        <form onSubmit={submit}>
          {mode !== 'token' && (
            <div class="field">
              <label class="muted">玩家名</label>
              <input
                type="text"
                value={username}
                onInput={(e) => setUsername((e.target as HTMLInputElement).value)}
                placeholder="如 Starshards456"
                required
              />
            </div>
          )}
          <div class="field">
            <label class="muted">
              {mode === 'code' ? '6 位一次性登录码' : mode === 'password' ? '密码' : '主人 / 访客访问令牌 (/gd token)'}
            </label>
            <input
              type={mode === 'code' ? 'text' : 'password'}
              value={secret}
              onInput={(e) => setSecret((e.target as HTMLInputElement).value)}
              placeholder={
                mode === 'code'
                  ? '游戏内输入 /gd code 获取'
                  : mode === 'password'
                    ? '输入设置的长期密码'
                    : '粘贴 gdo_... 或 gdg_... 令牌'
              }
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
