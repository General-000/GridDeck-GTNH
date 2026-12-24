import { useEffect, useState } from 'preact/hooks';
import { socket } from '../../core/GridDeckSocket';
import { labelRole, labelTier, t, tr } from '../../core/i18n';
import { PanelProps } from '../../core/panelRegistry';
import { asBool, asRec, asStr } from '../../core/parse';
import { TierPreset } from '../../core/protocol';
import {
  applyThemeWithStylePack,
  CustomThemeColors,
  DashboardStyleId,
  DEFAULT_CUSTOM_COLORS,
  defaultUiPrefs,
  DensityId,
  FONT_PRESETS,
  FontPresetId,
  GlassBackdropId,
  MONO_PRESETS,
  MonoPresetId,
  NavLayoutId,
  sanitizeUiPrefs,
  SurfaceStyleId,
  THEME_PRESETS,
  ThemePresetId,
  ThemePresetMeta,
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

const NAV_LAYOUT_OPTIONS: Array<{ id: NavLayoutId; zh: string; en: string }> = [
  { id: 'classic', zh: '经典侧栏', en: 'Classic Sidebar' },
  { id: 'topnav', zh: '顶部 6 分组导航', en: 'Top Bar (6 Groups)' },
  { id: 'floating_dock', zh: '空间悬浮胶囊 Dock', en: 'Floating Dock' }
];

const DASHBOARD_STYLE_OPTIONS: Array<{ id: DashboardStyleId; zh: string; en: string }> = [
  { id: 'bento', zh: 'Bento 图表驾驶舱', en: 'Bento Cockpit' },
  { id: 'classic', zh: '经典信息卡片', en: 'Classic Cards' }
];

const SURFACE_STYLE_OPTIONS: Array<{ id: SurfaceStyleId; zh: string; en: string }> = [
  { id: 'soft', zh: '柔和现代', en: 'Soft' },
  { id: 'glass', zh: '空间毛玻璃', en: 'Glass' },
  { id: 'industrial', zh: 'GTNH 像素工业', en: 'Industrial' },
  { id: 'flat', zh: '极简扁平', en: 'Flat' }
];

const BACKDROP_OPTIONS: Array<{ id: GlassBackdropId; zh: string; en: string }> = [
  { id: 'auto', zh: '跟随主题', en: 'Auto' },
  { id: 'ambient-dark', zh: '暗夜星云光晕', en: 'Ambient Dark' },
  { id: 'studio-warm', zh: '暖色建筑光影', en: 'Studio Warm' },
  { id: 'aurora-grid', zh: '紫白极光渐变', en: 'Aurora Grid' },
  { id: 'clean', zh: '纯净无干扰', en: 'Clean' }
];

const RADIUS_OPTIONS: Array<{ v: number; zh: string; en: string }> = [
  { v: 2, zh: '2px 方正', en: '2px' },
  { v: 4, zh: '4px 标准', en: '4px' },
  { v: 6, zh: '6px 柔和', en: '6px' },
  { v: 10, zh: '10px 圆润', en: '10px' },
  { v: 12, zh: '12px 大圆角', en: '12px' },
  { v: 16, zh: '16px 胶囊', en: '16px' }
];

function labelLayoutTag(layout: NavLayoutId | undefined, isEn: boolean): string {
  if (layout === 'topnav') return isEn ? 'Top Bar' : '顶部导航';
  if (layout === 'floating_dock') return isEn ? 'Floating Dock' : '悬浮 Dock';
  return isEn ? 'Classic Sidebar' : '经典侧栏';
}

function labelSurfaceTag(surface: SurfaceStyleId | undefined, isEn: boolean): string {
  if (surface === 'glass') return isEn ? 'Glass' : '空间毛玻璃';
  if (surface === 'flat') return isEn ? 'Flat Matte' : '极简哑光';
  if (surface === 'industrial') return isEn ? 'Industrial' : '像素工业';
  return isEn ? 'Soft' : '柔和现代';
}

function previewCanvasBackground(tp: ThemePresetMeta): string {
  const { bg, accent, cyan } = tp.palette;
  if (tp.recommendedBackdrop === 'studio-warm') {
    return `radial-gradient(circle at 20% 25%, rgba(255,107,61,0.34), transparent 55%), radial-gradient(circle at 82% 78%, rgba(245,158,11,0.28), transparent 58%), ${bg}`;
  }
  if (tp.recommendedBackdrop === 'aurora-grid') {
    return `radial-gradient(circle at 18% 20%, rgba(124,58,237,0.18), transparent 52%), radial-gradient(circle at 85% 25%, rgba(99,102,241,0.15), transparent 50%), ${bg}`;
  }
  if (tp.recommendedBackdrop === 'ambient-dark') {
    return `radial-gradient(ellipse at 50% -10%, ${accent}44, transparent 62%), radial-gradient(circle at 85% 90%, ${cyan}28, transparent 52%), ${bg}`;
  }
  return `linear-gradient(135deg, ${bg}, ${tp.palette.panelAlt})`;
}

function StudioMiniPreview({ tp }: { tp: ThemePresetMeta }) {
  const p = tp.palette;
  const layout = tp.recommendedLayout ?? 'classic';
  const isGlass = tp.recommendedSurface === 'glass';
  const hasCopilot = Boolean(tp.recommendedCopilot);
  const cardRadius = Math.max(3, Math.min(8, Math.round((tp.recommendedRadius ?? 10) * 0.55)));
  const cardBg = isGlass
    ? p.isLight
      ? 'rgba(255,255,255,0.72)'
      : 'rgba(255,255,255,0.09)'
    : p.panel;
  const cardBorder = isGlass
    ? p.isLight
      ? 'rgba(15,23,42,0.14)'
      : 'rgba(255,255,255,0.22)'
    : p.border;
  const barHeights = [34, 56, 44, 78, 62, 88];

  return (
    <div
      class="gd-style-pack-preview"
      aria-hidden="true"
      style={`height:102px;border-radius:${cardRadius}px;border-color:${p.border};background:${previewCanvasBackground(tp)};box-sizing:border-box`}
    >
      {/* Mini Top Navigation Bar (when topnav) */}
      {layout === 'topnav' && (
        <div
          style={`height:14px;border-radius:${Math.min(5, cardRadius)}px;background:${cardBg};border:1px solid ${cardBorder};display:flex;align-items:center;justify-content:space-between;padding:0 6px;flex-shrink:0`}
        >
          <div style="display:flex;align-items:center;gap:4px">
            <span style={`width:7px;height:7px;border-radius:2px;background:${p.accent};display:inline-block`} />
            <span style={`width:20px;height:3px;border-radius:2px;background:${p.text};opacity:0.75;display:inline-block`} />
            <span style={`width:14px;height:3px;border-radius:2px;background:${p.muted};opacity:0.55;display:inline-block`} />
            <span style={`width:14px;height:3px;border-radius:2px;background:${p.muted};opacity:0.45;display:inline-block`} />
          </div>
          <span style={`width:18px;height:5px;border-radius:99px;background:${p.accent};opacity:0.85;display:inline-block`} />
        </div>
      )}

      {/* Main Preview Body */}
      <div style="flex:1;min-height:0;display:flex;gap:5px;align-items:stretch">
        {/* Classic Sidebar */}
        {layout === 'classic' && (
          <div
            style={`width:28px;border-radius:${Math.min(5, cardRadius)}px;background:${p.panelAlt};border:1px solid ${cardBorder};padding:5px 4px;display:flex;flex-direction:column;gap:4px;flex-shrink:0`}
          >
            <span style={`width:100%;height:5px;border-radius:2px;background:${p.accent};display:block`} />
            <span style={`width:80%;height:3px;border-radius:2px;background:${p.muted};opacity:0.55;display:block`} />
            <span style={`width:90%;height:3px;border-radius:2px;background:${p.muted};opacity:0.45;display:block`} />
            <span style={`width:70%;height:3px;border-radius:2px;background:${p.muted};opacity:0.35;display:block`} />
          </div>
        )}

        {/* Spatial Floating Pill Dock */}
        {layout === 'floating_dock' && (
          <div
            style={`width:16px;align-self:center;height:78%;border-radius:99px;background:${cardBg};border:1px solid ${cardBorder};padding:4px 3px;display:flex;flex-direction:column;align-items:center;justify-content:space-around;flex-shrink:0`}
          >
            <span style={`width:7px;height:7px;border-radius:99px;background:${p.accent};display:block`} />
            <span style={`width:6px;height:6px;border-radius:99px;background:${p.muted};opacity:0.6;display:block`} />
            <span style={`width:6px;height:6px;border-radius:99px;background:${p.muted};opacity:0.5;display:block`} />
            <span style={`width:6px;height:6px;border-radius:99px;background:${p.cyan};opacity:0.75;display:block`} />
          </div>
        )}

        {/* Bento Cards Area */}
        <div style="flex:1;min-width:0;display:grid;grid-template-columns:1.15fr 1fr;grid-template-rows:1fr 1fr;gap:5px">
          {/* Card 1: Mini Sparkline KPI */}
          <div
            style={`border-radius:${cardRadius}px;background:${cardBg};border:1px solid ${cardBorder};padding:4px 6px;display:flex;flex-direction:column;justify-content:space-between;overflow:hidden`}
          >
            <div style="display:flex;align-items:center;justify-content:space-between">
              <span style={`width:24px;height:3px;border-radius:2px;background:${p.text};opacity:0.8;display:inline-block`} />
              <span style={`width:10px;height:4px;border-radius:99px;background:${p.cyan};display:inline-block`} />
            </div>
            <svg viewBox="0 0 80 22" style="width:100%;height:18px;display:block">
              <polyline
                fill="none"
                stroke={p.accent}
                stroke-width="2.2"
                stroke-linecap="round"
                stroke-linejoin="round"
                points="2,17 16,13 30,15 44,7 58,10 78,4"
              />
            </svg>
          </div>

          {/* Card 2: Mini Capsule Bars */}
          <div
            style={`border-radius:${cardRadius}px;background:${cardBg};border:1px solid ${cardBorder};padding:4px 6px;display:flex;align-items:flex-end;justify-content:space-between;gap:3px`}
          >
            {barHeights.map((h, i) => (
              <span
                key={i}
                style={`flex:1;height:${h}%;border-radius:99px;background:${i === 3 || i === 5 ? p.accent : p.cyan};opacity:${i === 3 || i === 5 ? 0.95 : 0.45};display:block`}
              />
            ))}
          </div>

          {/* Card 3: Wide Bottom Telemetry Strip */}
          <div
            style={`grid-column:1 / -1;border-radius:${cardRadius}px;background:${cardBg};border:1px solid ${cardBorder};padding:4px 6px;display:flex;align-items:center;justify-content:space-between;gap:6px`}
          >
            <div style="display:flex;flex-direction:column;gap:3px;flex:1">
              <span style={`width:58%;height:3px;border-radius:2px;background:${p.text};opacity:0.72;display:block`} />
              <div style={`width:100%;height:4px;border-radius:99px;background:${p.slotBg};overflow:hidden`}>
                <span style={`display:block;width:68%;height:100%;border-radius:99px;background:linear-gradient(90deg, ${p.accent}, ${p.cyan})`} />
              </div>
            </div>
            <svg viewBox="0 0 24 24" style="width:18px;height:18px;flex-shrink:0">
              <circle cx="12" cy="12" r="8" fill="none" stroke={p.slotBg} stroke-width="3" />
              <circle
                cx="12"
                cy="12"
                r="8"
                fill="none"
                stroke={p.accent}
                stroke-width="3"
                stroke-dasharray="35 50"
                stroke-linecap="round"
                transform="rotate(-90 12 12)"
              />
            </svg>
          </div>
        </div>

        {/* Right AI Copilot Rail (when recommended) */}
        {hasCopilot && (
          <div
            style={`width:26px;border-radius:${Math.min(5, cardRadius)}px;background:${cardBg};border:1px solid ${p.accent}66;padding:4px 3px;display:flex;flex-direction:column;justify-content:space-between;flex-shrink:0`}
          >
            <span style={`width:100%;height:4px;border-radius:2px;background:${p.accent};opacity:0.9;display:block`} />
            <div style="display:flex;flex-direction:column;gap:3px">
              <span style={`width:100%;height:7px;border-radius:3px;background:${p.slotBg};display:block`} />
              <span style={`width:85%;height:7px;border-radius:3px;background:${p.accent}33;align-self:flex-end;display:block`} />
            </div>
            <span style={`width:100%;height:5px;border-radius:99px;background:${p.cyan}55;display:block`} />
          </div>
        )}
      </div>
    </div>
  );
}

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
    void loadTokens();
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

  function restoreClassicGridDeck() {
    onUpdatePrefs(applyThemeWithStylePack(prefs, 'gtnh-soft-slate', true));
    setStatusMsg(
      tr(
        lang,
        '已一键恢复经典 GridDeck 外观（柔雾石板 + 经典侧栏 + 经典信息卡片）。',
        'Restored classic GridDeck look (Soft Mist Slate + Classic Sidebar + Classic Dashboard).'
      )
    );
  }

  function applyStudioPack(tp: ThemePresetMeta, withLayout: boolean) {
    onUpdatePrefs(applyThemeWithStylePack(prefs, tp.id, withLayout));
    setStatusMsg(
      withLayout
        ? tr(
            lang,
            `已应用整套视觉风格「${tp.labelZh}」（含推荐导航布局、材质圆角与仪表盘视图）。`,
            `Applied full style pack "${tp.labelEn}" with recommended layout, material & dashboard view.`
          )
        : tr(
            lang,
            `已切换至「${tp.labelZh}」配色方案（保留当前导航布局与材质设置）。`,
            `Switched colors to "${tp.labelEn}" while keeping your current layout & surface.`
          )
    );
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
      tr(
        lang,
        `已将「${found.labelZh}」的配色复制到自定义主题，可继续微调。`,
        `Copied "${found.labelEn}" palette into Custom Theme.`
      )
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
    setStatusMsg(
      tr(
        lang,
        '已导出界面主题、布局、字体与仪表盘 JSON 备份。',
        'Exported UI preferences JSON.'
      )
    );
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

  const studioPresets = THEME_PRESETS.filter((tp) => tp.category === 'studio');
  const classicThemeGroups: Array<{ cat: 'light' | 'soft' | 'dark'; zh: string; en: string }> = [
    { cat: 'light', zh: '浅色清爽系（明亮通透、低视觉负担）', en: 'Light & Airy Themes' },
    { cat: 'soft', zh: '柔灰轻暗系（柔和均衡、护眼推荐）', en: 'Soft Dark Themes' },
    { cat: 'dark', zh: '经典 GTNH 工业深色系', en: 'Classic GTNH Industrial Dark' }
  ];

  const isClassicDefault =
    prefs.theme === 'gtnh-soft-slate' &&
    prefs.navLayout === 'classic' &&
    prefs.dashboardStyle === 'classic';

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
          <button
            type="button"
            class={`btn btn-xs ${isClassicDefault ? '' : 'primary'}`}
            onClick={restoreClassicGridDeck}
            title={tr(
              lang,
              '一键恢复柔雾石板主题 + 经典左侧栏 + 经典信息卡片仪表盘',
              'One-click restore to Soft Mist Slate + Classic Sidebar + Classic Dashboard'
            )}
          >
            <Icon name="refresh" size={12} />
            <span>{tr(lang, '恢复经典 GridDeck 外观', 'Restore Classic GridDeck')}</span>
          </button>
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
          <button type="button" class="btn btn-xs" onClick={() => setStatusMsg('')}>
            ✕
          </button>
        </div>
      )}

      {/* ---- Featured Top Section: Studio Style Gallery (6 Reference Designs) ---- */}
      <div class="card">
        <div class="row" style="justify-content:space-between;align-items:flex-start;margin-bottom:6px;gap:10px">
          <div>
            <h3 style="margin:0 0 3px">
              {tr(lang, '全新视觉风格工作室（6 套参考设计）', 'Visual Style Studio (6 Reference Designs)')}
            </h3>
            <div class="muted">
              {tr(
                lang,
                '每套风格均支持「一键应用整套风格（含推荐导航、毛玻璃/柔和材质、圆角与 Bento 驾驶舱）」或「仅换配色」，所有经典主题均完整保留。',
                'Apply a full curated style pack (layout, glass/soft material, radius & Bento cockpit) in one click, or switch colors only.'
              )}
            </div>
          </div>
          <span class="badge b-info">
            {tr(lang, `${studioPresets.length} 套设计方案`, `${studioPresets.length} Style Packs`)}
          </span>
        </div>

        <div class="gd-style-pack-grid">
          {studioPresets.map((tp) => {
            const isActive = prefs.theme === tp.id;
            return (
              <div
                key={tp.id}
                class={`gd-style-pack-card ${isActive ? 'active' : ''}`}
                style="min-width:0;cursor:default"
              >
                <StudioMiniPreview tp={tp} />

                <div class="gd-style-pack-meta" style="min-width:0">
                  <div class="row" style="gap:6px;min-width:0;flex:1">
                    <strong style="font-size:0.96rem;white-space:nowrap;overflow:hidden;text-overflow:ellipsis">
                      {isEn ? tp.labelEn : tp.labelZh}
                    </strong>
                    {(tp.badgeZh || tp.badgeEn) && (
                      <span class="gd-style-pack-badge">
                        {isEn ? tp.badgeEn : tp.badgeZh}
                      </span>
                    )}
                  </div>
                  <span class="row" style="gap:3px;flex-shrink:0">
                    {tp.swatches.map((hex, idx) => (
                      <span key={`${tp.id}-${idx}`} class="gd-swatch" style={`background:${hex}`} />
                    ))}
                  </span>
                </div>

                <div class="muted" style="font-size:0.83rem;line-height:1.4;min-height:2.35em">
                  {isEn ? tp.descEn : tp.descZh}
                </div>

                <div class="row" style="gap:4px">
                  <span class="badge" style="font-size:0.76rem">
                    {labelLayoutTag(tp.recommendedLayout, isEn)}
                  </span>
                  <span class="badge" style="font-size:0.76rem">
                    {labelSurfaceTag(tp.recommendedSurface, isEn)}
                  </span>
                  {tp.recommendedDashboard === 'bento' && (
                    <span class="badge b-info" style="font-size:0.76rem">
                      {tr(lang, 'Bento 驾驶舱', 'Bento')}
                    </span>
                  )}
                  {tp.recommendedCopilot && (
                    <span class="badge b-ok" style="font-size:0.76rem">
                      {tr(lang, '+ AI 副驾驶', '+ AI Copilot')}
                    </span>
                  )}
                  {isActive && (
                    <span class="badge b-warn" style="font-size:0.76rem;margin-left:auto">
                      {tr(lang, '当前使用', 'Active')}
                    </span>
                  )}
                </div>

                <div class="row" style="gap:6px;margin-top:auto;padding-top:2px">
                  <button
                    type="button"
                    class={`btn btn-xs ${isActive ? 'accent' : 'primary'}`}
                    style="flex:1"
                    onClick={() => applyStudioPack(tp, true)}
                  >
                    {tr(lang, '一键应用整套风格', 'Apply Style Pack')}
                  </button>
                  <button
                    type="button"
                    class="btn btn-xs"
                    onClick={() => applyStudioPack(tp, false)}
                  >
                    {tr(lang, '仅换配色', 'Colors Only')}
                  </button>
                </div>
              </div>
            );
          })}
        </div>
      </div>

      {/* ---- Dedicated Layout, Material & Backdrop Controls Card ---- */}
      <div class="card">
        <div class="row" style="justify-content:space-between;margin-bottom:10px">
          <div>
            <h3 style="margin:0 0 2px">
              {tr(lang, '导航布局、驾驶舱视图与空间材质控制', 'Layout, Dashboard View & Material Controls')}
            </h3>
            <div class="muted" style="font-size:0.86rem">
              {tr(
                lang,
                '任意主题均可自由混搭导航栏形态、毛玻璃氛围背景、圆角尺度与右侧 AI 副驾驶侧栏。',
                'Mix and match navigation shell, Bento cockpit, frosted glass backdrop, corner radius, and AI Copilot rail with any theme.'
              )}
            </div>
          </div>
        </div>

        <div class="gd-settings-grid">
          {/* Left column: Nav Layout, Dashboard Style, AI Copilot */}
          <div style="display:flex;flex-direction:column;gap:12px">
            <div class="field" style="margin-bottom:0">
              <label class="muted" style="font-weight:600">
                {tr(lang, '导航布局 (Nav Layout)', 'Navigation Layout')}
              </label>
              <div class="gd-seg" style="width:100%">
                {NAV_LAYOUT_OPTIONS.map((opt) => (
                  <button
                    key={opt.id}
                    type="button"
                    class={`gd-seg-btn ${prefs.navLayout === opt.id ? 'active' : ''}`}
                    style="flex:1"
                    onClick={() => onUpdatePrefs({ ...prefs, navLayout: opt.id })}
                  >
                    {isEn ? opt.en : opt.zh}
                  </button>
                ))}
              </div>
            </div>

            <div class="field" style="margin-bottom:0">
              <label class="muted" style="font-weight:600">
                {tr(lang, '仪表盘视图 (Dashboard View)', 'Dashboard View Mode')}
              </label>
              <div class="gd-seg" style="width:100%">
                {DASHBOARD_STYLE_OPTIONS.map((opt) => (
                  <button
                    key={opt.id}
                    type="button"
                    class={`gd-seg-btn ${prefs.dashboardStyle === opt.id ? 'active' : ''}`}
                    style="flex:1"
                    onClick={() => onUpdatePrefs({ ...prefs, dashboardStyle: opt.id })}
                  >
                    {isEn ? opt.en : opt.zh}
                  </button>
                ))}
              </div>
            </div>

            <div
              class="row"
              style="justify-content:space-between;padding:8px 10px;border-radius:var(--radius-sm,4px);border:1px solid var(--border);background:var(--slot-bg)"
            >
              <div style="min-width:0">
                <div style="font-weight:600;font-size:0.92rem">
                  {tr(lang, '右侧 AI 副驾驶侧栏', 'Right AI Copilot Sidebar')}
                </div>
                <div class="muted" style="font-size:0.81rem">
                  {tr(
                    lang,
                    '在页面右侧常驻可折叠 AI 助手，随时分析产线与配方',
                    'Dock a collapsible AI Copilot rail on the right edge across all panels'
                  )}
                </div>
              </div>
              <div class="gd-seg" style="flex-shrink:0">
                <button
                  type="button"
                  class={`gd-seg-btn ${prefs.aiCopilotOpen ? 'active' : ''}`}
                  onClick={() => onUpdatePrefs({ ...prefs, aiCopilotOpen: true })}
                >
                  {tr(lang, '开启', 'On')}
                </button>
                <button
                  type="button"
                  class={`gd-seg-btn ${!prefs.aiCopilotOpen ? 'active' : ''}`}
                  onClick={() => onUpdatePrefs({ ...prefs, aiCopilotOpen: false })}
                >
                  {tr(lang, '关闭', 'Off')}
                </button>
              </div>
            </div>
          </div>

          {/* Right column: Surface Material, Glass Backdrop, Corner Radius */}
          <div style="display:flex;flex-direction:column;gap:12px">
            <div class="field" style="margin-bottom:0">
              <label class="muted" style="font-weight:600">
                {tr(lang, '界面材质 (Surface Material)', 'Surface Material')}
              </label>
              <div class="gd-seg" style="width:100%">
                {SURFACE_STYLE_OPTIONS.map((opt) => (
                  <button
                    key={opt.id}
                    type="button"
                    class={`gd-seg-btn ${prefs.surfaceStyle === opt.id ? 'active' : ''}`}
                    style="flex:1"
                    onClick={() => onUpdatePrefs({ ...prefs, surfaceStyle: opt.id })}
                  >
                    {isEn ? opt.en : opt.zh}
                  </button>
                ))}
              </div>
            </div>

            <div class="field" style="margin-bottom:0">
              <label class="muted" style="font-weight:600">
                {tr(lang, '背景氛围 (Ambient Backdrop)', 'Ambient Backdrop')}
              </label>
              <div class="row" style="gap:5px">
                {BACKDROP_OPTIONS.map((opt) => (
                  <button
                    key={opt.id}
                    type="button"
                    class={`btn btn-xs ${prefs.glassBackdrop === opt.id ? 'active' : ''}`}
                    onClick={() => onUpdatePrefs({ ...prefs, glassBackdrop: opt.id })}
                  >
                    {isEn ? opt.en : opt.zh}
                  </button>
                ))}
              </div>
            </div>

            <div class="field" style="margin-bottom:0">
              <label class="muted" style="font-weight:600">
                {tr(lang, '圆角大小 (Corner Radius)', 'Corner Radius')}：<code>{prefs.borderRadius}px</code>
              </label>
              <div class="row" style="gap:5px">
                {RADIUS_OPTIONS.map((r) => (
                  <button
                    key={r.v}
                    type="button"
                    class={`btn btn-xs ${prefs.borderRadius === r.v ? 'active' : ''}`}
                    onClick={() => onUpdatePrefs({ ...prefs, borderRadius: r.v })}
                  >
                    {isEn ? r.en : r.zh}
                  </button>
                ))}
              </div>
            </div>
          </div>
        </div>
      </div>

      {/* ---- Classic Preserved Themes (10 Original Presets) + Custom Palette Studio ---- */}
      <div class="card">
        <div class="row" style="justify-content:space-between;margin-bottom:6px">
          <h3 style="margin:0">
            {tr(
              lang,
              '经典保留主题（浅色 / 柔暗 / 经典暗色）与自定义调色盘',
              'Classic Preserved Themes (Light / Soft Dark / Industrial Dark) & Custom Palette'
            )}
          </h3>
          <button
            type="button"
            class={`btn btn-xs ${prefs.theme === 'custom' ? 'accent' : ''}`}
            onClick={() => onUpdatePrefs({ ...prefs, theme: 'custom' })}
          >
            {isEn ? 'Customize Colors' : '启用自定义配色'}
          </button>
        </div>
        <div class="muted" style="margin-bottom:6px">
          {tr(
            lang,
            '完整保留全部 10 套经典 GridDeck 预设主题，并支持 9 项自定义调色盘精调。',
            'All 10 classic GridDeck presets preserved intact — plus full 9-color custom palette studio.'
          )}
        </div>

        {classicThemeGroups.map((grp) => (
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
                      {tp.swatches.map((hex, idx) => (
                        <span key={`${tp.id}-${idx}`} class="gd-swatch" style={`background:${hex}`} />
                      ))}
                    </span>
                  </div>
                  <span class="muted" style="font-size:0.82rem">
                    {isEn ? tp.descEn : tp.descZh}
                  </span>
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
                    <div class="muted mono-sm" style="font-size:0.78rem">
                      {prefs.customColors[cf.key]}
                    </div>
                  </div>
                </label>
              ))}
            </div>
          </div>
        )}
      </div>

      {/* ---- Two-Column Studio: Typography & Display | Bandwidth & Backup ---- */}
      <div class="gd-settings-grid">
        <div class="card">
          <h3>{tr(lang, '字体字号、间距密度与界面偏好', 'Typography, Spacing Density & Display')}</h3>

          <div class="row" style="justify-content:space-between;margin-bottom:12px">
            <div>
              <div style="font-weight:600;font-size:0.92rem">{isEn ? 'Layout Spacing Density' : '间距与表格密度'}</div>
              <div class="muted" style="font-size:0.82rem">
                {isEn ? 'Adjust card & table breathing room' : '控制卡片和表格留白松紧'}
              </div>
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
            <label class="muted" style="font-weight:600">
              {isEn ? 'UI Font Family' : '界面主字体'}
            </label>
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
              <div style="font-weight:600;font-size:0.92rem">
                {isEn ? 'Numbers & Code Font' : '数字与代码等宽字体'}
              </div>
              <div class="muted" style="font-size:0.82rem">
                {isEn ? 'Used for EU/t, TPS, coords & IDs' : '用于 EU/t、TPS、坐标与终端计数'}
              </div>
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
              <span>
                {isEn ? 'Read-Only Browsing Mode (hide write & edit controls)' : '只读浏览模式（隐藏下单、改样板与布局编辑按钮）'}
              </span>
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
          <h3>{isEn ? 'UI Preferences Backup (JSON)' : '主题、布局、字体与仪表盘 JSON 备份 / 恢复'}</h3>
          <p class="muted" style="margin-top:0">
            {isEn
              ? 'Exports your theme, style pack layout, custom palette, font settings, and dashboard widgets into a portable JSON file.'
              : '一键导出当前主题、导航布局、自定义调色盘、字体字号及仪表盘布局配置，方便跨浏览器或更换设备快速同步。'}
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
            <select
              value={newRole}
              onChange={(e) => setNewRole((e.target as HTMLSelectElement).value as 'OWNER' | 'GUEST')}
            >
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
                <button
                  type="button"
                  class="btn btn-xs"
                  onClick={() => navigator.clipboard?.writeText(issuedPlaintext)}
                >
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
                    <td>
                      <code>{tk.id}</code>
                    </td>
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
