import { useEffect, useState } from 'preact/hooks';
import { socket } from '../../core/GridDeckSocket';
import { PanelProps } from '../../core/panelRegistry';
import { TierPreset } from '../../core/protocol';
import { t } from '../../core/i18n';
import { defaultUiPrefs, THEME_PRESETS, ThemePresetId, UiPrefs } from '../../core/uiPrefs';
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

  function exportJson() {
    const blob = new Blob([JSON.stringify(prefs, null, 2)], { type: 'application/json' });
    const url = URL.createObjectURL(blob);
    const a = document.createElement('a');
    a.href = url;
    a.download = `griddeck-ui-backup-${new Date().toISOString().slice(0, 10)}.json`;
    a.click();
    URL.revokeObjectURL(url);
    setStatusMsg(isEn ? 'Exported UI preferences JSON.' : '已导出界面与仪表盘布局 JSON 备份。');
  }

  function importJson() {
    try {
      const parsed = JSON.parse(importText) as Partial<UiPrefs>;
      const merged: UiPrefs = {
        ...defaultUiPrefs(),
        ...parsed,
        dashboardWidgets:
          Array.isArray(parsed.dashboardWidgets) && parsed.dashboardWidgets.length > 0
            ? parsed.dashboardWidgets
            : prefs.dashboardWidgets
      };
      onUpdatePrefs(merged);
      setImportText('');
      setStatusMsg(isEn ? 'Imported UI preferences successfully.' : '已成功恢复界面与布局配置。');
    } catch {
      setStatusMsg(isEn ? 'Invalid JSON format.' : 'JSON 格式无效，请检查后重试。');
    }
  }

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
          <span class="badge">Core API v{hello.coreApiVersion}</span>
          <span class="badge b-ok">
            {hello.user.name} ({hello.user.role || (hello.user.op ? 'OP' : 'OWNER')})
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

      <div class="gd-settings-grid">
        <div class="card">
          <h3>{isEn ? 'GTNH Industrial Theme & Display' : 'GTNH 工业外观与显示偏好'}</h3>
          <div class="field">
            <label class="muted" style="font-weight:600">{isEn ? 'Theme Casing Preset' : '工业机壳配色预设'}</label>
            <div style="display:flex;flex-wrap:wrap;gap:8px">
              {THEME_PRESETS.map((tp) => (
                <button
                  key={tp.id}
                  type="button"
                  class={`gd-theme-card ${prefs.theme === tp.id ? 'active' : ''}`}
                  onClick={() => onUpdatePrefs({ ...prefs, theme: tp.id as ThemePresetId })}
                >
                  <div class="row" style="justify-content:space-between;width:100%">
                    <strong style="font-size:12.5px">{isEn ? tp.labelEn : tp.labelZh}</strong>
                    <span class="row" style="gap:3px">
                      {tp.swatches.map((hex) => (
                        <span key={hex} class="gd-swatch" style={`background:${hex}`} />
                      ))}
                    </span>
                  </div>
                  <span class="muted" style="font-size:11px">{isEn ? tp.descEn : tp.descZh}</span>
                </button>
              ))}
            </div>
          </div>

          <div class="row" style="justify-content:space-between;margin:10px 0">
            <div>
              <div style="font-weight:600;font-size:12.5px">{isEn ? 'Interface Language' : '界面语言'}</div>
              <div class="muted" style="font-size:11.5px">{isEn ? 'Switch between Chinese and English' : '切换中英文控制界面'}</div>
            </div>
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

          <div style="display:flex;flex-direction:column;gap:8px;padding-top:8px;border-top:1px solid var(--border)">
            <label class="rts-check">
              <input
                type="checkbox"
                checked={prefs.browsingMode}
                onChange={(e) => onUpdatePrefs({ ...prefs, browsingMode: (e.target as HTMLInputElement).checked })}
              />
              <span>{isEn ? 'Read-Only Browsing Mode (hide write & edit controls)' : '只读浏览模式（隐藏下单、改样板与布局编辑按钮）'}</span>
            </label>
            <label class="rts-check">
              <input
                type="checkbox"
                checked={prefs.compactDensity}
                onChange={(e) => onUpdatePrefs({ ...prefs, compactDensity: (e.target as HTMLInputElement).checked })}
              />
              <span>{isEn ? 'Compact Industrial Table Density' : '高密度紧凑表格与卡片间距'}</span>
            </label>
            {onToggleFullscreen && (
              <div class="row" style="margin-top:4px">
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
              ? `Current: ${tierPreset} · Server Cap: ${hello.serverLimits.maxTier} · Limit: ${Math.round(hello.serverLimits.maxBytesPerSecPerSession / 1024)} KB/s`
              : `当前档位：${tierPreset} · 服主上限：${hello.serverLimits.maxTier} · 单会话带宽上限：${Math.round(hello.serverLimits.maxBytesPerSecPerSession / 1024)} KB/s`}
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
                  {tier}
                </button>
              ))}
            </div>
            <button type="button" class="btn primary" onClick={() => onOpenTierDrawer && onOpenTierDrawer()}>
              {isEn ? 'Custom Tier Drawer' : '自定义分级参数抽屉'}
            </button>
          </div>

          <hr style="border:none;border-top:1px solid var(--border);margin:14px 0" />
          <h3>{isEn ? 'UI Preferences Backup (JSON)' : '布局与偏好 JSON 备份 / 恢复'}</h3>
          <div class="row" style="margin-bottom:8px">
            <button type="button" class="btn" onClick={exportJson}>
              {isEn ? 'Export JSON' : '导出 JSON'}
            </button>
            <button
              type="button"
              class="btn danger"
              onClick={() => {
                onUpdatePrefs(defaultUiPrefs());
                setStatusMsg(isEn ? 'Reset to defaults.' : '已重置默认偏好与布局。');
              }}
            >
              {isEn ? 'Reset Defaults' : '恢复默认'}
            </button>
          </div>
          <textarea
            class="gd-note-area"
            rows={3}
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
          <h3>{isEn ? 'Access Tokens (Owner / Guest Read-Only)' : '访问令牌管理（主人令牌 / 访客只读令牌）'}</h3>
          <p class="muted" style="margin-top:0">
            {isEn
              ? 'Guest tokens are strictly read-only and cannot craft, edit patterns, or issue commands.'
              : '访客令牌严格只读，无法下单、改样板或执行写操作；明文仅签发时展示一次，服务端仅存 SHA-256 哈希。'}
          </p>
          <div class="row" style="margin-bottom:10px">
            <select value={newRole} onChange={(e) => setNewRole((e.target as HTMLSelectElement).value as 'OWNER' | 'GUEST')}>
              <option value="GUEST">{isEn ? 'Guest (Read-Only)' : '访客只读令牌 (GUEST)'}</option>
              <option value="OWNER">{isEn ? 'Owner (Full)' : '主人令牌 (OWNER)'}</option>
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
              title="有效小时数，0 为永久"
            />
            <span class="muted">{isEn ? 'hours (0=never)' : '小时 (0=永久)'}</span>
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
                  <th>ID</th>
                  <th>{isEn ? 'Role' : '类型'}</th>
                  <th>{isEn ? 'User / Owner' : '用户 / 归属'}</th>
                  <th>{isEn ? 'Preview' : '摘要'}</th>
                  <th>{isEn ? 'Action' : '操作'}</th>
                </tr>
              </thead>
              <tbody>
                {tokens.map((tk) => (
                  <tr key={tk.id}>
                    <td><code>{tk.id}</code></td>
                    <td><span class={`badge ${tk.role === 'GUEST' ? 'b-warn' : 'b-info'}`}>{tk.role}</span></td>
                    <td>
                      {tk.username} <span class="muted">({tk.ownerName})</span>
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
