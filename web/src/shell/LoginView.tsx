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
      const payload =
        mode === 'token'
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
        <div class="gt-voltage-strip" />
        <div class="login-rivets">
          <span class="login-bolt" />
          <span>GRIDDECK TERMINAL · GTNH 2.9.0+</span>
          <span class="login-bolt" />
        </div>

        <div class="login-body">
          <div class="row" style="gap:11px;margin-bottom:16px">
            <div class="logo" style="width:36px;height:36px">
              <svg width="22" height="22" viewBox="0 0 18 18" shape-rendering="crispEdges">
                <rect x="1" y="1" width="6" height="6" fill="var(--accent)" />
                <rect x="9" y="1" width="8" height="4" fill="var(--cyan)" />
                <rect x="1" y="9" width="8" height="8" fill="#3a4252" />
                <rect x="3" y="11" width="4" height="4" fill="var(--green)" />
                <rect x="11" y="7" width="6" height="10" fill="var(--accent)" opacity="0.82" />
                <rect x="13" y="9" width="2" height="6" fill="var(--slot-bg)" />
              </svg>
            </div>
            <div>
              <div style="font-size:17px;font-weight:800;color:var(--text);letter-spacing:0.02em">
                GridDeck 网格中枢
              </div>
              <div class="muted mono-sm" style="font-size:11.5px">
                工业基地控制终端 · v{modVersion}
              </div>
            </div>
          </div>

          <div class="login-mode-tabs">
            <button
              type="button"
              class={`login-mode-btn ${mode === 'code' ? 'active' : ''}`}
              onClick={() => {
                setMode('code');
                setError('');
              }}
            >
              登录码
            </button>
            <button
              type="button"
              class={`login-mode-btn ${mode === 'password' ? 'active' : ''}`}
              onClick={() => {
                setMode('password');
                setError('');
              }}
            >
              长期密码
            </button>
            <button
              type="button"
              class={`login-mode-btn ${mode === 'token' ? 'active' : ''}`}
              onClick={() => {
                setMode('token');
                setError('');
              }}
            >
              访问令牌
            </button>
          </div>

          <form onSubmit={submit}>
            {mode !== 'token' && (
              <div class="field">
                <label class="muted" style="font-weight:600">玩家名</label>
                <input
                  type="text"
                  value={username}
                  onInput={(e) => setUsername((e.target as HTMLInputElement).value)}
                  placeholder="例如 Starshards456"
                  required
                />
              </div>
            )}
            <div class="field">
              <label class="muted" style="font-weight:600">
                {mode === 'code' ? '6 位一次性登录码' : mode === 'password' ? '登录密码' : '主人 / 访客令牌'}
              </label>
              <input
                type={mode === 'code' ? 'text' : 'password'}
                value={secret}
                onInput={(e) => setSecret((e.target as HTMLInputElement).value)}
                placeholder={
                  mode === 'code'
                    ? '游戏内输入 /gd code 获取'
                    : mode === 'password'
                      ? '输入 /gd passwd 设置的密码'
                      : '粘贴 gdo_... 或 gdg_... 令牌'
                }
                required
              />
            </div>

            {error && (
              <div
                style="color:var(--red);background:rgba(239,100,97,0.12);border:1px solid rgba(239,100,97,0.45);border-radius:3px;padding:7px 10px;margin:6px 0 12px;font-size:12.5px"
              >
                {error}
              </div>
            )}

            <div class="row" style="margin-top:4px">
              <button type="submit" class="btn accent" style="flex:1;padding:7px 12px" disabled={busy}>
                {busy ? '正在鉴权…' : '接入中枢终端'}
              </button>
              {allowLocalNoAuth && (
                <button type="button" class="btn" disabled={busy} onClick={localDirect}>
                  单人免密直连
                </button>
              )}
            </div>
          </form>

          <div class="login-hint-box">
            {mode === 'code' ? (
              <span>
                在游戏聊天栏输入 <code>/gd code</code>（或在控制台输入 <code>gd code 玩家名</code>）即可生成 5 分钟有效登录码。
              </span>
            ) : mode === 'password' ? (
              <span>
                在游戏内执行 <code>/gd passwd 你的密码</code> 设置长期登录密码（PBKDF2 哈希落盘）。
              </span>
            ) : (
              <span>
                在游戏内执行 <code>/gd token</code> 或 <code>/gd token guest 访客名</code> 签发只读/主人令牌。
              </span>
            )}
          </div>
        </div>
      </div>
    </div>
  );
}
