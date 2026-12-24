import { useEffect, useState } from 'preact/hooks';
import { socket } from '../../core/GridDeckSocket';
import { labelRole, labelTier, t, tr } from '../../core/i18n';
import { PanelProps } from '../../core/panelRegistry';
import { asBool, asRec, asStr } from '../../core/parse';
import { TierPreset } from '../../core/protocol';
import {
  CustomThemeColors,
  DEFAULT_CUSTOM_COLORS,
  defaultUiPrefs,
  DensityId,
  FONT_PRESETS,
  FontPresetId,
  MONO_PRESETS,
  MonoPresetId,
  sanitizeUiPrefs,
  SurfaceStyleId,
  THEME_PRESETS,
  ThemePresetId,
  UiPrefs
} from '../../core/uiPrefs';
import { Icon } from '../../shell/icons';

interface SettingsProps extends PanelProps {
  prefs: UiPrefs;
  onUpdatePrefs: (next: UiPrefs) => void;
  onApplyTier?: (preset: TierPreset) => void;
  onToggleFullscreen?: () => void;
  maxRank?: number;
}

interface TokenInfo {
  id: string;
  preview: string;
  role: string;
  username: string;
  ownerName: string;
  label: string;
  createdAt: number;
  expiresAt: number;
  expired: boolean;
}

const TIER_ORDER: TierPreset[] = ['L1', 'L2', 'L3'];

const COLOR_FIELDS: Array<{ key: keyof Omit<CustomThemeColors, 'isLight'>; zh: string; en: string }> = [
  { key: 'bg', zh: '画布背景', en: 'Canvas BG' },
  { key: 'panel', zh: '卡片面板', en: 'Card Panel' },
  { key: 'panelAlt', zh: '侧栏 / 顶栏', en: 'Sidebar / Bar' },
  { key: 'slotBg', zh: '槽位 / 输入框', en: 'Slot / Input' },
  { key: 'border', zh: '边框线', en: 'Border' },
  { key: 'text', zh: '主文字', en: 'Primary Text' },
  { key: 'muted', zh: '次要文字', en: 'Muted Text' },
  { key: 'accent', zh: '主强调色', en: 'Accent Color' },
  { key: 'cyan', zh: '辅助高亮色', en: 'Secondary Cyan' }
];

export default function SettingsPanel({
  hello,
  tierPreset,
  lang,
  prefs,
  onUpdatePrefs,
  onOpenTierDrawer,
  onApplyTier,
  onToggleFullscreen,
  maxRank = 3
}: SettingsProps) {
  const isEn = lang === 'en';
  const isGuest = hello.user.role === 'GUEST';
  const [importText, setImportText] = useState('');
  const [statusMsg, setStatusMsg] = useState('');
  const [tokens, setTokens] = useState<TokenInfo[]>([]);
  const [newRole, setNewRole] = useState<'OWNER' | 'GUEST'>('GUEST');
  const [guestName, setGuestName] = useState('');
  const [label, setLabel] = useState('');
  const [ttlHours, setTtlHours] = useState(0);
  const [issuedPlaintext, setIssuedPlaintext] = useState('');
  const [copySourceTheme, setCopySourceTheme] = useState<string>('gtnh-soft-slate');
  const [newPassword, setNewPassword] = useState('');
  const [confirmPassword, setConfirmPassword] = useState('');
  const [pwdBusy, setPwdBusy] = useState(false);
  const [pwdFeedback, setPwdFeedback] = useState<{ ok: boolean; text: string } | null>(null);

  async function loadTokens() {
    if (isGuest) return;
    try {
      const res = await socket.request('platform.tokens.list');
      const p = (res.payload || {}) as { tokens?: TokenInfo[] };
      setTokens(p.tokens || []);
    } catch {
      // ignore
    }
  }

  useEffect(() => {
    loadTokens();
  }, []);

  async function issueToken() {
    setIssuedPlaintext('');
    setStatusMsg('');
    try {
      const res = await socket.request('platform.tokens.issue', {
        payload: { role: newRole, guestName, label, ttlHours }
      });
      const p = (res.payload || {}) as { issued?: { token?: string }; tokens?: TokenInfo[] };
      if (p.issued?.token) setIssuedPlaintext(p.issued.token);
      if (p.tokens) setTokens(p.tokens);
      setGuestName('');
      setLabel('');
    } catch (e) {
      setStatusMsg((e as Error).message);
    }
  }

  async function revokeToken(id: string) {
    try {
      const res = await socket.request('platform.tokens.revoke', { payload: { id } });
      const p = (res.payload || {}) as { tokens?: TokenInfo[] };
      if (p.tokens) setTokens(p.tokens);
    } catch (e) {
      setStatusMsg((e as Error).message);
    }
  }

  function updateCustomColor<K extends keyof CustomThemeColors>(key: K, value: CustomThemeColors[K]) {
    onUpdatePrefs({
      ...prefs,
      theme: 'custom',
      customColors: {
        ...prefs.customColors,
        [key]: value
      }
    });
  }

  function copyPresetIntoCustom(presetId: string) {
    const found = THEME_PRESETS.find((p) => p.id === presetId);
    if (!found) return;
    onUpdatePrefs({
      ...prefs,
      theme: 'custom',
      customColors: { ...found.palette }
    });
    setStatusMsg(
      isEn
        ? `Copied "${found.labelEn}" palette into Custom Theme.`
        : `已将「${found.labelZh}」的配色复制到自定义主题，可继续微调。`
    );
  }

  function exportJson() {
    const blob = new Blob([JSON.stringify(prefs, null, 2)], { type: 'application/json' });
    const url = URL.createObjectURL(blob);
    const a = document.createElement('a');
    a.href = url;
    a.download = `griddeck-ui-backup-${new Date().toISOString().slice(0, 10)}.json`;
    a.click();
    URL.revokeObjectURL(url);
    setStatusMsg(isEn ? 'Exported UI preferences JSON.' : '已导出界面主题、字体与仪表盘布局 JSON 备份。');
  }

  async function updatePassword(e: Event) {
    e.preventDefault();
    setPwdFeedback(null);
    const pwd = newPassword;
    if (!pwd || pwd.length < 4) {
      setPwdFeedback({
        ok: false,
        text: tr(lang, '新密码长度至少需要 4 位字符。', 'New password must be at least 4 characters.')
      });
      return;
    }
    if (pwd !== confirmPassword) {
      setPwdFeedback({
        ok: false,
        text: tr(lang, '两次输入的密码不一致，请重新核对。', 'Passwords do not match. Please verify and retry.')
      });
      return;
    }
    setPwdBusy(true);
    try {
      const resp = await fetch('/api/auth/password', {
        method: 'POST',
        credentials: 'same-origin',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ newPassword: pwd })
      });
      let data: Record<string, unknown> = {};
      try {
        data = asRec(await resp.json());
      } catch {
        data = {};
      }
      if (!resp.ok || (data.ok !== undefined && !asBool(data.ok))) {
        const errMsg = asStr(
          data.message ?? data.error,
          tr(lang, `修改密码失败 (HTTP ${resp.status})`, `Password update failed (HTTP ${resp.status})`)
        );
        setPwdFeedback({ ok: false, text: errMsg });
      } else {
        setNewPassword('');
        setConfirmPassword('');
        setPwdFeedback({
          ok: true,
          text: asStr(
            data.message,
            tr(
              lang,
              '登录密码已更新（PBKDF2 哈希安全落盘），下次登录即可使用新密码。',
              'Password updated (stored with PBKDF2 hashing). Use your new password on next sign-in.'
            )
          )
        });
      }
    } catch (err) {
      setPwdFeedback({
        ok: false,
        text:
          err instanceof Error
            ? err.message
            : tr(lang, '无法连接服务端修改密码。', 'Unable to reach server to update password.')
      });
    } finally {
      setPwdBusy(false);
    }
  }

  function importJson() {
    try {
      const parsed: unknown = JSON.parse(importText);
      if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) {
        setStatusMsg(t(lang, 'set.importInvalid'));
        return;
      }
      const sanitized = sanitizeUiPrefs(parsed);
      onUpdatePrefs(sanitized);
      setImportText('');
      setStatusMsg(t(lang, 'set.importSuccess'));
    } catch {
      setStatusMsg(t(lang, 'set.importInvalid'));
    }
  }

  const themeGroups: Array<{ cat: 'light' | 'soft' | 'dark'; zh: string; en: string }> = [
    { cat: 'light', zh: '浅色清爽系（明亮通透、低视觉负担）', en: 'Light & Airy Themes' },
    { cat: 'soft', zh: '柔灰轻暗系（柔和均衡、护眼推荐）', en: 'Soft Dark Themes' },
    { cat: 'dark', zh: '经典 GTNH 工业深色系', en: 'Classic GTNH Industrial Dark' }
  ];

  return (
    <div>
      <div class="gd-page-banner">
        <div>
          <div class="gd-page-title">
            <Icon name="settings" size={17} />
            <span>{t(lang, 'set.title')}</span>
          </div>
          <div class="muted">{t(lang, 'set.subtitle')}</div>
        </div>
        <div class="row" style="gap:6px">
          <span class="badge b-info">v{hello.modVersion}</span>
          <span class="badge">{isEn ? `Core API v${hello.coreApiVersion}` : `核心协议 v${hello.coreApiVersion}`}</span>
          <span class="badge b-ok">
            {hello.user.name}（{labelRole(lang, hello.user.role, hello.user.op)}）
          </span>
        </div>
      </div>

      {statusMsg && (
        <div
          class="card"
          style="border-color:var(--accent);border-left:3px solid var(--accent);padding:9px 13px;display:flex;justify-content:space-between;align-items:center"
        >
          <span>{statusMsg}</span>
          <button type="button" class="btn btn-xs" onClick={() => setStatusMsg('')}>✕</button>
        </div>
      )}

      {/* ---- Full-Width Theme Gallery & Custom Theme Studio ---- */}
      <div class="card">
        <div class="row" style="justify-content:space-between;margin-bottom:6px">
          <h3 style="margin:0">{isEn ? 'Theme Gallery & Custom Color Studio' : '主题画廊与自定义配色工坊'}</h3>
          <button
            type="button"
            class={`btn btn-xs ${prefs.theme === 'custom' ? 'accent' : ''}`}
            onClick={() => onUpdatePrefs({ ...prefs, theme: 'custom' })}
          >
            {isEn ? 'Customize Colors' : '启用自定义配色'}
          </button>
        </div>
        <div class="muted" style="margin-bottom:6px">
          {isEn
            ? '10 built-in presets across Light, Soft Dark, and GTNH Industrial Dark — plus full custom color pickers.'
            : '提供 10 套精选预设（涵盖浅色清爽、柔灰轻暗与经典工业深色），并支持自由调色定制专属主题。'}
        </div>

        {themeGroups.map((grp) => (
          <div key={grp.cat}>
            <div class="gd-theme-group-title">{isEn ? grp.en : grp.zh}</div>
            <div class="gd-theme-grid">
              {THEME_PRESETS.filter((tp) => tp.category === grp.cat).map((tp) => (
                <button
                  key={tp.id}
                  type="button"
                  class={`gd-theme-card ${prefs.theme === tp.id ? 'active' : ''}`}
                  onClick={() => onUpdatePrefs({ ...prefs, theme: tp.id as ThemePresetId })}
                >
                  <div class="row" style="justify-content:space-between;width:100%">
                    <strong style="font-size:0.93rem">{isEn ? tp.labelEn : tp.labelZh}</strong>
                    <span class="row" style="gap:3px">
                      {tp.swatches.map((hex) => (
                        <span key={hex} class="gd-swatch" style={`background:${hex}`} />
                      ))}
                    </span>
                  </div>
                  <span class="muted" style="font-size:0.82rem">{isEn ? tp.descEn : tp.descZh}</span>
                </button>
              ))}
            </div>
          </div>
        ))}

        {/* Custom Theme Selector Card */}
        <div class="gd-theme-group-title">{isEn ? 'Personal Custom Theme' : '个性化自定义主题'}</div>
        <div class="gd-theme-grid">
          <button
            type="button"
            class={`gd-theme-card ${prefs.theme === 'custom' ? 'active' : ''}`}
            onClick={() => onUpdatePrefs({ ...prefs, theme: 'custom' })}
          >
            <div class="row" style="justify-content:space-between;width:100%">
              <strong style="font-size:0.93rem">{isEn ? 'Custom Theme' : '自定义主题'}</strong>
              <span class="row" style="gap:3px">
                <span class="gd-swatch" style={`background:${prefs.customColors.bg}`} />
                <span class="gd-swatch" style={`background:${prefs.customColors.panel}`} />
                <span class="gd-swatch" style={`background:${prefs.customColors.accent}`} />
              </span>
            </div>
            <span class="muted" style="font-size:0.82rem">
              {isEn
                ? 'Edit all 9 theme colors & light/dark contrast mode'
                : '自由定制 9 项界面颜色与浅色/深色对比度模式'}
            </span>
          </button>
        </div>

        {prefs.theme === 'custom' && (
          <div class="gd-color-studio">
            <div class="row" style="justify-content:space-between;margin-bottom:8px">
              <div class="row" style="gap:8px">
                <strong style="color:var(--accent)">{isEn ? 'Custom Palette Editor' : '自定义调色盘'}</strong>
                <div class="gd-seg">
                  <button
                    type="button"
                    class={`gd-seg-btn ${prefs.customColors.isLight ? 'active' : ''}`}
                    onClick={() => updateCustomColor('isLight', true)}
                  >
                    {isEn ? 'Light Mode' : '浅色对比'}
                  </button>
                  <button
                    type="button"
                    class={`gd-seg-btn ${!prefs.customColors.isLight ? 'active' : ''}`}
                    onClick={() => updateCustomColor('isLight', false)}
                  >
                    {isEn ? 'Dark Mode' : '深色对比'}
                  </button>
                </div>
              </div>

              <div class="row" style="gap:6px">
                <select
                  style="padding:3px 7px;font-size:0.84rem"
                  value={copySourceTheme}
                  onChange={(e) => setCopySourceTheme((e.target as HTMLSelectElement).value)}
                >
                  {THEME_PRESETS.map((tp) => (
                    <option key={tp.id} value={tp.id}>
                      {isEn ? tp.labelEn : tp.labelZh}
                    </option>
                  ))}
                </select>
                <button type="button" class="btn btn-xs" onClick={() => copyPresetIntoCustom(copySourceTheme)}>
                  {isEn ? 'Copy Preset' : '以此预设为基底'}
                </button>
                <button
                  type="button"
                  class="btn btn-xs"
                  onClick={() =>
                    onUpdatePrefs({ ...prefs, theme: 'custom', customColors: { ...DEFAULT_CUSTOM_COLORS } })
                  }
                >
                  {isEn ? 'Reset Colors' : '重置配色'}
                </button>
              </div>
            </div>

            <div class="gd-color-grid">
              {COLOR_FIELDS.map((cf) => (
                <label key={cf.key} class="gd-color-field">
                  <input
                    type="color"
                    value={prefs.customColors[cf.key]}
                    onInput={(e) => updateCustomColor(cf.key, (e.target as HTMLInputElement).value)}
                  />
                  <div style="min-width:0">
                    <div style="font-size:0.86rem;font-weight:600">{isEn ? cf.en : cf.zh}</div>
                    <div class="muted mono-sm" style="font-size:0.78rem">{prefs.customColors[cf.key]}</div>
                  </div>
                </label>
              ))}
            </div>
          </div>
        )}
      </div>

      {/* ---- Two-Column Studio: Visual Weight & Typography | Bandwidth & Backup ---- */}
      <div class="gd-settings-grid">
        <div class="card">
          <h3>{isEn ? 'Surface Weight, Shape & Typography' : '质感轻重、圆角与字体字号'}</h3>

          {/* Surface Style */}
          <div class="field">
            <label class="muted" style="font-weight:600">
              {isEn ? 'Surface Weight (Lighten or Emphasize Casing)' : '界面视觉质感（调整沉重 / 轻盈度）'}
            </label>
            <div class="gd-seg">
              {([
                ['soft', '轻盈柔和（推荐）', 'Soft & Airy'],
                ['industrial', '像素立体机壳', '3D Industrial'],
                ['flat', '极简扁平', 'Minimal Flat']
              ] as Array<[SurfaceStyleId, string, string]>).map(([id, zh, en]) => (
                <button
                  key={id}
                  type="button"
                  class={`gd-seg-btn ${prefs.surfaceStyle === id ? 'active' : ''}`}
                  style="flex:1"
                  onClick={() => onUpdatePrefs({ ...prefs, surfaceStyle: id })}
                >
                  {isEn ? en : zh}
                </button>
              ))}
            </div>
          </div>

          {/* Corner Radius & Density */}
          <div class="row" style="justify-content:space-between;margin-bottom:12px">
            <div>
              <div style="font-weight:600;font-size:0.92rem">{isEn ? 'Corner Radius' : '卡片与按钮圆角'}</div>
              <div class="muted" style="font-size:0.82rem">{isEn ? 'From sharp MC pixel to rounded' : '从方正像素到柔和圆润'}</div>
            </div>
            <div class="gd-seg">
              {[
                { v: 2, zh: '方正', en: '2px' },
                { v: 4, zh: '标准', en: '4px' },
                { v: 6, zh: '柔和', en: '6px' },
                { v: 10, zh: '圆润', en: '10px' }
              ].map((r) => (
                <button
                  key={r.v}
                  type="button"
                  class={`gd-seg-btn ${prefs.borderRadius === r.v ? 'active' : ''}`}
                  onClick={() => onUpdatePrefs({ ...prefs, borderRadius: r.v })}
                >
                  {isEn ? r.en : r.zh}
                </button>
              ))}
            </div>
          </div>

          <div class="row" style="justify-content:space-between;margin-bottom:12px">
            <div>
              <div style="font-weight:600;font-size:0.92rem">{isEn ? 'Layout Spacing Density' : '间距与表格密度'}</div>
              <div class="muted" style="font-size:0.82rem">{isEn ? 'Adjust card & table breathing room' : '控制卡片和表格留白松紧'}</div>
            </div>
            <div class="gd-seg">
              {([
                ['compact', '紧凑', 'Compact'],
                ['normal', '标准', 'Normal'],
                ['relaxed', '舒展', 'Relaxed']
              ] as Array<[DensityId, string, string]>).map(([id, zh, en]) => (
                <button
                  key={id}
                  type="button"
                  class={`gd-seg-btn ${prefs.density === id ? 'active' : ''}`}
                  onClick={() => onUpdatePrefs({ ...prefs, density: id, compactDensity: id === 'compact' })}
                >
                  {isEn ? en : zh}
                </button>
              ))}
            </div>
          </div>

          <hr style="border:none;border-top:1px solid var(--border);margin:12px 0" />

          {/* Font Family */}
          <div class="field">
            <label class="muted" style="font-weight:600">{isEn ? 'UI Font Family' : '界面主字体'}</label>
            <div class="row" style="gap:6px">
              {FONT_PRESETS.map((fp) => (
                <button
                  key={fp.id}
                  type="button"
                  class={`btn btn-xs ${prefs.fontPreset === fp.id ? 'active' : ''}`}
                  onClick={() => onUpdatePrefs({ ...prefs, fontPreset: fp.id as FontPresetId })}
                >
                  {isEn ? fp.labelEn : fp.labelZh}
                </button>
              ))}
            </div>
            {prefs.fontPreset === 'custom' && (
              <input
                type="text"
                style="margin-top:6px"
                placeholder={
                  isEn
                    ? 'Enter installed local font name (e.g. Inter, LXGW WenKai, Minecraft)'
                    : '输入本机已安装字体名称（如：霞鹜文楷、MiSans、HarmonyOS Sans SC、楷体）'
                }
                value={prefs.customFontName}
                onInput={(e) => onUpdatePrefs({ ...prefs, customFontName: (e.target as HTMLInputElement).value })}
              />
            )}
          </div>

          {/* Monospace Font */}
          <div class="row" style="justify-content:space-between;margin-bottom:12px">
            <div>
              <div style="font-weight:600;font-size:0.92rem">{isEn ? 'Numbers & Code Font' : '数字与代码等宽字体'}</div>
              <div class="muted" style="font-size:0.82rem">{isEn ? 'Used for EU/t, TPS, coords & IDs' : '用于 EU/t、TPS、坐标与终端计数'}</div>
            </div>
            <select
              style="max-width:190px"
              value={prefs.monoPreset}
              onChange={(e) =>
                onUpdatePrefs({ ...prefs, monoPreset: (e.target as HTMLSelectElement).value as MonoPresetId })
              }
            >
              {MONO_PRESETS.map((mp) => (
                <option key={mp.id} value={mp.id}>
                  {isEn ? mp.labelEn : mp.labelZh}
                </option>
              ))}
            </select>
          </div>

          {/* Font Size Slider + Quick Presets */}
          <div class="field">
            <div class="row" style="justify-content:space-between">
              <label class="muted" style="font-weight:600">
                {isEn ? 'Global Font Size' : '全局字体大小'}：<code>{prefs.fontSize}px</code>
              </label>
              <div class="gd-seg">
                {[
                  { s: 13, zh: '小', en: 'S' },
                  { s: 14, zh: '标准', en: 'M' },
                  { s: 16, zh: '偏大', en: 'L' },
                  { s: 18, zh: '大号', en: 'XL' }
                ].map((q) => (
                  <button
                    key={q.s}
                    type="button"
                    class={`gd-seg-btn ${prefs.fontSize === q.s ? 'active' : ''}`}
                    onClick={() => onUpdatePrefs({ ...prefs, fontSize: q.s })}
                  >
                    {isEn ? q.en : q.zh}
                  </button>
                ))}
              </div>
            </div>
            <input
              type="range"
              class="gd-range"
              min={12.5}
              max={20}
              step={0.5}
              value={prefs.fontSize}
              onInput={(e) =>
                onUpdatePrefs({ ...prefs, fontSize: parseFloat((e.target as HTMLInputElement).value) || 14 })
              }
            />
          </div>

          {/* Live Typography & Surface Preview */}
          <div class="gd-typo-preview">
            <div class="row" style="justify-content:space-between;margin-bottom:4px">
              <strong>{isEn ? 'Live Typography Preview' : '实时字体与主题预览'}</strong>
              <span class="badge b-ok">{isEn ? 'TPS 20.0 · Healthy' : 'TPS 20.0 · 正常'}</span>
            </div>
            <div class="muted">
              {isEn
                ? 'GridDeck Command Console · 120,000 GTNH recipes & live AE2 autocrafting ready.'
                : '网格中枢控制台 · 已接入 AE2 存储与合成、GTNH 120,000 条配方及 49 章主线任务书。'}
            </div>
            <div class="row" style="margin-top:6px">
              <span class="mono-sm c-accent">1,280,000 EU/t</span>
              <span class="mono-sm c-cyan">{isEn ? 'Dim 0 (128, 64, -256)' : '维度 0（128, 64, -256）'}</span>
            </div>
          </div>

          {/* Misc Display Toggles */}
          <div style="display:flex;flex-direction:column;gap:8px;padding-top:10px;margin-top:10px;border-top:1px solid var(--border)">
            <div class="row" style="justify-content:space-between">
              <span style="font-weight:600;font-size:0.92rem">{isEn ? 'Interface Language' : '界面语言'}</span>
              <div class="gd-seg">
                <button
                  type="button"
                  class={`gd-seg-btn ${prefs.lang === 'zh' ? 'active' : ''}`}
                  onClick={() => onUpdatePrefs({ ...prefs, lang: 'zh' })}
                >
                  简体中文
                </button>
                <button
                  type="button"
                  class={`gd-seg-btn ${prefs.lang === 'en' ? 'active' : ''}`}
                  onClick={() => onUpdatePrefs({ ...prefs, lang: 'en' })}
                >
                  English
                </button>
              </div>
            </div>

            <label class="rts-check">
              <input
                type="checkbox"
                checked={prefs.showGrid}
                onChange={(e) => onUpdatePrefs({ ...prefs, showGrid: (e.target as HTMLInputElement).checked })}
              />
              <span>{isEn ? 'Show subtle blueprint grid background' : '显示背景工程网格暗纹（关闭更简洁纯净）'}</span>
            </label>

            <label class="rts-check">
              <input
                type="checkbox"
                checked={prefs.simpleNavMode}
                onChange={(e) => onUpdatePrefs({ ...prefs, simpleNavMode: (e.target as HTMLInputElement).checked })}
              />
              <span>
                {isEn
                  ? 'Simple Navigation Mode (keep Dashboard / Storage / Recipes / Questbook / Power / Alerts / Settings in sidebar, hiding advanced entries)'
                  : '简洁导航模式（侧栏仅保留 仪表盘 / 存储 / 配方 / 任务书 / 电力 / 告警 / 设置，隐藏其余高频进阶入口）'}
              </span>
            </label>

            <label class="rts-check">
              <input
                type="checkbox"
                checked={prefs.browsingMode}
                onChange={(e) => onUpdatePrefs({ ...prefs, browsingMode: (e.target as HTMLInputElement).checked })}
              />
              <span>{isEn ? 'Read-Only Browsing Mode (hide write & edit controls)' : '只读浏览模式（隐藏下单、改样板与布局编辑按钮）'}</span>
            </label>

            {onToggleFullscreen && (
              <div class="row" style="margin-top:2px">
                <button type="button" class="btn" onClick={onToggleFullscreen}>
                  <Icon name="expand" size={13} />
                  <span>{isEn ? 'Toggle Fullscreen' : '切换全屏指挥模式'}</span>
                </button>
              </div>
            )}
          </div>
        </div>

        <div class="card">
          <h3>{isEn ? 'Bandwidth & Tier Governor' : '带宽与分级传输治理'}</h3>
          <p class="muted" style="margin-top:0">
            {isEn
              ? `Current: ${labelTier(lang, tierPreset)} · Server Cap: ${labelTier(lang, hello.serverLimits.maxTier)} · Limit: ${Math.round(hello.serverLimits.maxBytesPerSecPerSession / 1024)} KB/s`
              : `当前档位：${labelTier(lang, tierPreset)} · 服主上限：${labelTier(lang, hello.serverLimits.maxTier)} · 单会话带宽上限：${Math.round(hello.serverLimits.maxBytesPerSecPerSession / 1024)} KB/s`}
          </p>
          <div class="row" style="margin-bottom:10px">
            <div class="gd-seg">
              {TIER_ORDER.map((tier, idx) => (
                <button
                  key={tier}
                  type="button"
                  class={`gd-seg-btn ${tierPreset === tier ? 'active' : ''}`}
                  disabled={idx + 1 > maxRank}
                  onClick={() => onApplyTier && onApplyTier(tier)}
                >
                  {labelTier(lang, tier)}
                </button>
              ))}
            </div>
            <button type="button" class="btn primary" onClick={() => onOpenTierDrawer && onOpenTierDrawer()}>
              {isEn ? 'Custom Tier Drawer' : '自定义分级参数抽屉'}
            </button>
          </div>

          <hr style="border:none;border-top:1px solid var(--border);margin:14px 0" />
          <h3>{isEn ? 'UI Preferences Backup (JSON)' : '主题、字体与布局 JSON 备份 / 恢复'}</h3>
          <p class="muted" style="margin-top:0">
            {isEn
              ? 'Exports your theme, custom palette, font settings, and dashboard layout into a portable JSON file.'
              : '一键导出当前主题、自定义调色盘、字体字号及仪表盘布局配置，方便跨浏览器或更换设备快速同步。'}
          </p>
          <div class="row" style="margin-bottom:8px">
            <button type="button" class="btn" onClick={exportJson}>
              {isEn ? 'Export JSON' : '导出配置 JSON'}
            </button>
            <button
              type="button"
              class="btn danger"
              onClick={() => {
                onUpdatePrefs(defaultUiPrefs());
                setStatusMsg(isEn ? 'Reset to defaults.' : '已恢复默认主题、字体与布局设置。');
              }}
            >
              {isEn ? 'Reset Defaults' : '恢复全部默认'}
            </button>
          </div>
          <textarea
            class="gd-note-area"
            rows={4}
            placeholder={isEn ? 'Paste exported JSON here to restore…' : '粘贴导出的 JSON 配置后点击下方恢复…'}
            value={importText}
            onInput={(e) => setImportText((e.target as HTMLTextAreaElement).value)}
          />
          <div class="row" style="margin-top:6px">
            <button type="button" class="btn" disabled={!importText.trim()} onClick={importJson}>
              {isEn ? 'Restore from JSON' : '从 JSON 恢复'}
            </button>
          </div>
        </div>
      </div>

      {!isGuest && (
        <div class="card">
          <h3>{tr(lang, '修改登录密码', 'Account Password')}</h3>
          <p class="muted" style="margin-top:0">
            {tr(
              lang,
              '通过当前已鉴权会话直接设置或更新长期登录密码（无需在游戏聊天框输入明文 /gd passwd，服务端仅以 PBKDF2 哈希安全落盘）。',
              'Set or update your persistent login password directly via this authenticated session — no plaintext /gd passwd in game chat. Stored with PBKDF2 hashing on the server.'
            )}
          </p>
          <form onSubmit={updatePassword}>
            <div class="row" style="gap:8px;flex-wrap:wrap;align-items:center">
              <input
                type="password"
                autoComplete="new-password"
                style="min-width:200px"
                placeholder={tr(lang, '输入新密码（至少 4 位）', 'New password (min 4 chars)')}
                value={newPassword}
                onInput={(e) => setNewPassword((e.target as HTMLInputElement).value)}
                disabled={pwdBusy}
              />
              <input
                type="password"
                autoComplete="new-password"
                style="min-width:200px"
                placeholder={tr(lang, '再次确认新密码', 'Confirm new password')}
                value={confirmPassword}
                onInput={(e) => setConfirmPassword((e.target as HTMLInputElement).value)}
                disabled={pwdBusy}
              />
              <button
                type="submit"
                class="btn primary"
                disabled={pwdBusy || !newPassword || !confirmPassword}
              >
                {pwdBusy ? tr(lang, '正在保存…', 'Updating…') : tr(lang, '更新登录密码', 'Update Password')}
              </button>
            </div>
          </form>
          {pwdFeedback && (
            <div
              class="card"
              style={`margin-top:10px;margin-bottom:0;padding:8px 12px;border-color:${pwdFeedback.ok ? 'var(--green)' : 'var(--red)'};border-left:3px solid ${pwdFeedback.ok ? 'var(--green)' : 'var(--red)'}`}
            >
              <span style={`color:${pwdFeedback.ok ? 'var(--green)' : 'var(--red)'}`}>{pwdFeedback.text}</span>
            </div>
          )}
        </div>
      )}

      {!isGuest && (
        <div class="card">
          <h3>{isEn ? 'Access Tokens (Owner / Guest Read-Only)' : '访问令牌管理（主人令牌 / 访客只读令牌）'}</h3>
          <p class="muted" style="margin-top:0">
            {isEn
              ? 'Guest tokens are strictly read-only and cannot craft, edit patterns, or issue commands.'
              : '访客令牌严格只读，无法下单、改样板或执行写操作；明文仅签发时展示一次，服务端仅存 SHA-256 哈希。'}
          </p>
          <div class="row" style="margin-bottom:10px">
            <select value={newRole} onChange={(e) => setNewRole((e.target as HTMLSelectElement).value as 'OWNER' | 'GUEST')}>
              <option value="GUEST">{isEn ? 'Guest (Read-Only)' : '访客只读令牌'}</option>
              <option value="OWNER">{isEn ? 'Owner (Full)' : '主人完全令牌'}</option>
            </select>
            {newRole === 'GUEST' && (
              <input
                type="text"
                placeholder={isEn ? 'Guest display name' : '访客名称（如 好友小王）'}
                value={guestName}
                onInput={(e) => setGuestName((e.target as HTMLInputElement).value)}
              />
            )}
            <input
              type="text"
              placeholder={isEn ? 'Label (optional)' : '备注（可选）'}
              value={label}
              onInput={(e) => setLabel((e.target as HTMLInputElement).value)}
            />
            <input
              type="number"
              style="width:100px"
              min={0}
              max={8760}
              value={ttlHours}
              onInput={(e) => setTtlHours(parseInt((e.target as HTMLInputElement).value, 10) || 0)}
              title={tr(lang, '有效小时数，0 为永久', 'Valid hours, 0 = never expires')}
            />
            <span class="muted">{isEn ? 'hours (0=never)' : '小时（0 为永久）'}</span>
            <button type="button" class="btn accent" onClick={issueToken}>
              {isEn ? 'Issue Token' : '签发令牌'}
            </button>
          </div>

          {issuedPlaintext && (
            <div class="card" style="border-color:var(--green);background:rgba(61,214,140,0.08)">
              <div class="row" style="justify-content:space-between">
                <strong>{isEn ? 'New Token (shown once):' : '新签发令牌（仅此一次展示，请立即复制）：'}</strong>
                <button type="button" class="btn btn-xs" onClick={() => navigator.clipboard?.writeText(issuedPlaintext)}>
                  {isEn ? 'Copy' : '复制'}
                </button>
              </div>
              <pre style="margin:6px 0 0;color:var(--green)">{issuedPlaintext}</pre>
            </div>
          )}

          {tokens.length > 0 && (
            <table>
              <thead>
                <tr>
                  <th>{isEn ? 'ID' : '编号'}</th>
                  <th>{isEn ? 'Role' : '权限类型'}</th>
                  <th>{isEn ? 'User / Owner' : '用户 / 归属'}</th>
                  <th>{isEn ? 'Preview' : '摘要'}</th>
                  <th>{isEn ? 'Action' : '操作'}</th>
                </tr>
              </thead>
              <tbody>
                {tokens.map((tk) => (
                  <tr key={tk.id}>
                    <td><code>{tk.id}</code></td>
                    <td>
                      <span class={`badge ${tk.role === 'GUEST' ? 'b-warn' : 'b-info'}`}>
                        {labelRole(lang, tk.role)}
                      </span>
                    </td>
                    <td>
                      {tk.username} <span class="muted">（{tk.ownerName}）</span>
                    </td>
                    <td>
                      <code>{tk.preview}</code> {tk.label && <span class="muted">· {tk.label}</span>}
                    </td>
                    <td>
                      <button type="button" class="btn danger btn-xs" onClick={() => revokeToken(tk.id)}>
                        {isEn ? 'Revoke' : '撤销'}
                      </button>
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>
          )}
        </div>
      )}
    </div>
  );
}
