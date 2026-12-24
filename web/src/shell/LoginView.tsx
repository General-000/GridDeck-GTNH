import { useEffect, useState } from 'preact/hooks';
import { t, tr } from '../core/i18n';
import { UiLang } from '../core/panelRegistry';
import { applyThemeToDocument, loadUiPrefs, saveUiPrefs } from '../core/uiPrefs';

interface Props {
  allowLocalNoAuth: boolean;
  modVersion: string;
  lang?: UiLang;
  onChangeLang?: (lang: UiLang) => void;
  onLoggedIn: () => void;
}

interface AuthResponse {
  ok?: boolean;
  message?: string;
}

export function LoginView({ allowLocalNoAuth, modVersion, lang, onChangeLang, onLoggedIn }: Props) {
  const [activeLang, setActiveLang] = useState<UiLang>(() => lang ?? loadUiPrefs().lang);
  const [mode, setMode] = useState<'code' | 'password' | 'token'>('code');
  const [username, setUsername] = useState('');
  const [secret, setSecret] = useState('');
  const [error, setError] = useState('');
  const [busy, setBusy] = useState(false);

  useEffect(() => {
    if (lang) {
      setActiveLang(lang);
    }
  }, [lang]);

  function switchLang(next: UiLang) {
    setActiveLang(next);
    if (onChangeLang) {
      onChangeLang(next);
    } else {
      const nextPrefs = { ...loadUiPrefs(), lang: next };
      saveUiPrefs(nextPrefs);
      applyThemeToDocument(nextPrefs);
    }
  }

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
      const data = (await resp.json()) as AuthResponse;
      if (!resp.ok || !data.ok) {
        setError(data.message || t(activeLang, 'login.errFailed'));
      } else {
        onLoggedIn();
      }
    } catch {
      setError(t(activeLang, 'login.errUnreachable'));
    } finally {
      setBusy(false);
    }
  }

  async function localDirect() {
    setError('');
    setBusy(true);
    try {
      const resp = await fetch('/api/auth/local', {
        method: 'POST',
        headers: {
          'Content-Type': 'application/json',
          'X-GridDeck-Intent': 'local'
        },
        body: JSON.stringify({ mode: 'local' })
      });
      const data = (await resp.json()) as AuthResponse;
      if (!resp.ok || !data.ok) {
        setError(data.message || t(activeLang, 'login.errLocalUnavailable'));
      } else {
        onLoggedIn();
      }
    } catch {
      setError(t(activeLang, 'login.errUnreachable'));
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
          <span>{t(activeLang, 'login.banner')}</span>
          <div class="gd-seg" role="group" aria-label={t(activeLang, 'shell.language')}>
            <button
              type="button"
              class={`gd-seg-btn ${activeLang === 'zh' ? 'active' : ''}`}
              style="padding:2px 6px"
              onClick={() => switchLang('zh')}
            >
              中
            </button>
            <button
              type="button"
              class={`gd-seg-btn ${activeLang === 'en' ? 'active' : ''}`}
              style="padding:2px 6px"
              onClick={() => switchLang('en')}
            >
              EN
            </button>
          </div>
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
              <div style="font-size:1.21rem;font-weight:800;color:var(--text);letter-spacing:0.02em">
                {t(activeLang, 'login.title')}
              </div>
              <div class="muted mono-sm" style="font-size:0.85rem">
                {t(activeLang, 'login.subtitle')} · v{modVersion}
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
              {t(activeLang, 'login.mode.code')}
            </button>
            <button
              type="button"
              class={`login-mode-btn ${mode === 'password' ? 'active' : ''}`}
              onClick={() => {
                setMode('password');
                setError('');
              }}
            >
              {t(activeLang, 'login.mode.password')}
            </button>
            <button
              type="button"
              class={`login-mode-btn ${mode === 'token' ? 'active' : ''}`}
              onClick={() => {
                setMode('token');
                setError('');
              }}
            >
              {t(activeLang, 'login.mode.token')}
            </button>
          </div>

          <form onSubmit={submit}>
            {mode !== 'token' && (
              <div class="field">
                <label class="muted" style="font-weight:600">
                  {t(activeLang, 'login.username')}
                </label>
                <input
                  type="text"
                  value={username}
                  onInput={(e) => setUsername((e.target as HTMLInputElement).value)}
                  placeholder={t(activeLang, 'login.usernamePlaceholder')}
                  required
                />
              </div>
            )}
            <div class="field">
              <label class="muted" style="font-weight:600">
                {mode === 'code'
                  ? t(activeLang, 'login.secret.code')
                  : mode === 'password'
                    ? t(activeLang, 'login.secret.password')
                    : t(activeLang, 'login.secret.token')}
              </label>
              <input
                type={mode === 'code' ? 'text' : 'password'}
                value={secret}
                onInput={(e) => setSecret((e.target as HTMLInputElement).value)}
                placeholder={
                  mode === 'code'
                    ? t(activeLang, 'login.placeholder.code')
                    : mode === 'password'
                      ? t(activeLang, 'login.placeholder.password')
                      : t(activeLang, 'login.placeholder.token')
                }
                required
              />
            </div>

            {error && (
              <div
                role="alert"
                style="color:var(--red);background:rgba(239,100,97,0.12);border:1px solid rgba(239,100,97,0.45);border-radius:3px;padding:7px 10px;margin:6px 0 12px;font-size:0.92rem"
              >
                {error}
              </div>
            )}

            <div class="row" style="margin-top:4px">
              <button type="submit" class="btn accent" style="flex:1;padding:7px 12px" disabled={busy}>
                {busy ? t(activeLang, 'login.busy') : t(activeLang, 'login.submit')}
              </button>
              {allowLocalNoAuth && (
                <button type="button" class="btn" disabled={busy} onClick={localDirect}>
                  {t(activeLang, 'login.localDirect')}
                </button>
              )}
            </div>
          </form>

          <div class="login-hint-box">
            {mode === 'code' ? (
              activeLang === 'en' ? (
                <span>
                  Run <code>/gd code</code> in-game chat (or <code>gd code &lt;player&gt;</code> in server console) to generate a 5-minute login code.
                </span>
              ) : (
                <span>
                  在游戏聊天栏输入 <code>/gd code</code>（或在控制台输入 <code>gd code 玩家名</code>）即可生成 5 分钟有效登录码。
                </span>
              )
            ) : mode === 'password' ? (
              activeLang === 'en' ? (
                <span>
                  Set a long-term password in-game via <code>/gd passwd &lt;password&gt;</code>, or manage it online in Settings after login via <code>POST /api/auth/password</code> (stored with PBKDF2 hashing).
                </span>
              ) : (
                <span>
                  在游戏内执行 <code>/gd passwd 你的密码</code> 设置长期登录密码；登录后也可在「设置」中通过 <code>POST /api/auth/password</code> 在线设置或修改密码（PBKDF2 哈希落盘）。
                </span>
              )
            ) : (
              <span>
                {tr(
                  activeLang,
                  '在游戏内执行 ',
                  'Run '
                )}
                <code>/gd token</code>
                {tr(activeLang, ' 或 ', ' or ')}
                <code>{tr(activeLang, '/gd token guest 访客名', '/gd token guest <guestName>')}</code>
                {tr(activeLang, ' 签发只读/主人令牌。', ' in-game to issue a read-only or owner token.')}
              </span>
            )}
          </div>
        </div>
      </div>
    </div>
  );
}
