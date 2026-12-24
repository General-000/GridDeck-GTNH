import { labelTier, t, tr } from '../core/i18n';
import { TierPreset } from '../core/protocol';
import {
  applyThemeWithStylePack,
  DashboardStyleId,
  NavLayoutId,
  SurfaceStyleId,
  THEME_PRESETS,
  UiPrefs
} from '../core/uiPrefs';
import { Icon } from './icons';
import { TIER_ORDER } from './navConfig';

export interface QuickPrefsPopoverProps {
  prefs: UiPrefs;
  bwText: string;
  navLayout: NavLayoutId;
  tierPreset: TierPreset;
  maxRank: number;
  visibleFullNavCount: number;
  onUpdatePrefs: (updater: (prev: UiPrefs) => UiPrefs) => void;
  onApplyTier: (tier: TierPreset) => void;
  onOpenCustomTier: () => void;
  onToggleFullscreen: () => void;
  onOpenSettings: () => void;
}

export function QuickPrefsPopover({
  prefs,
  bwText,
  navLayout,
  tierPreset,
  maxRank,
  visibleFullNavCount,
  onUpdatePrefs,
  onApplyTier,
  onOpenCustomTier,
  onToggleFullscreen,
  onOpenSettings
}: QuickPrefsPopoverProps) {
  const isEn = prefs.lang === 'en';
  const studioThemes = THEME_PRESETS.filter((tp) => tp.category === 'studio');
  const classicThemes = THEME_PRESETS.filter((tp) => tp.category !== 'studio');
  const activeThemeMeta = THEME_PRESETS.find((tp) => tp.id === prefs.theme);
  const activeThemeLabel =
    prefs.theme === 'custom'
      ? t(prefs.lang, 'shell.themeCustom')
      : activeThemeMeta
        ? isEn
          ? activeThemeMeta.labelEn
          : activeThemeMeta.labelZh
        : prefs.theme;

  return (
    <div
      class="gd-quick-popover"
      style="width:342px;max-height:calc(100vh - 64px);overflow-y:auto"
    >
      <div class="gd-quick-row">
        <strong style="color:var(--accent)">{t(prefs.lang, 'shell.quickHeader')}</strong>
        <span class="muted mono-sm" style="font-size:0.82rem">{bwText}</span>
      </div>

      <div class="gd-quick-divider" />

      {/* Studio Style Packs (6) */}
      <div style="display:flex;flex-direction:column;gap:6px">
        <div class="gd-quick-row">
          <span style="font-size:0.82rem;font-weight:700;color:var(--text)">
            {tr(prefs.lang, `全新视觉风格 (${studioThemes.length} 套)`, `Studio Style Packs (${studioThemes.length})`)}
          </span>
          <span class="muted" style="font-size:0.75rem">
            {tr(prefs.lang, '含推荐布局', 'With layout')}
          </span>
        </div>
        <div style="display:grid;grid-template-columns:repeat(2, minmax(0, 1fr));gap:6px">
          {studioThemes.map((tp) => {
            const active = prefs.theme === tp.id;
            return (
              <button
                key={tp.id}
                type="button"
                title={isEn ? tp.descEn : tp.descZh}
                onClick={() => onUpdatePrefs((p) => applyThemeWithStylePack(p, tp.id, true))}
                style={`display:flex;flex-direction:column;gap:4px;padding:6px 8px;border-radius:var(--radius-sm, 6px);border:1px solid ${active ? 'var(--accent)' : 'var(--border)'};background:${active ? 'var(--accent-dim)' : 'var(--slot-bg)'};color:var(--text);cursor:pointer;text-align:left;transition:border-color 0.12s`}
              >
                <div style="display:flex;align-items:center;justify-content:space-between;gap:4px">
                  <span style="display:inline-flex;gap:3px;align-items:center">
                    {tp.swatches.map((hex, i) => (
                      <span
                        key={i}
                        class="gd-swatch"
                        style={`background:${hex};width:10px;height:10px;border-radius:50%`}
                      />
                    ))}
                  </span>
                  {(tp.badgeZh || tp.badgeEn) && (
                    <span class="mono-sm" style="font-size:0.68rem;color:var(--accent);white-space:nowrap">
                      {isEn ? tp.badgeEn : tp.badgeZh}
                    </span>
                  )}
                </div>
                <span style="font-size:0.78rem;font-weight:600;white-space:nowrap;overflow:hidden;text-overflow:ellipsis;width:100%">
                  {isEn ? tp.labelEn : tp.labelZh}
                </span>
              </button>
            );
          })}
        </div>
      </div>

      {/* Classic Preserved Themes Compact Swatches */}
      <div style="display:flex;flex-direction:column;gap:5px">
        <div class="gd-quick-row">
          <span class="muted" style="font-size:0.8rem;font-weight:600">
            {tr(prefs.lang, '经典保留主题', 'Classic Themes')}
          </span>
          <span class="muted" style="font-size:0.75rem;max-width:168px;overflow:hidden;text-overflow:ellipsis;white-space:nowrap">
            {activeThemeLabel}
          </span>
        </div>
        <div style="display:grid;grid-template-columns:repeat(5, minmax(0, 1fr));gap:5px">
          {classicThemes.map((tp) => {
            const active = prefs.theme === tp.id;
            return (
              <button
                key={tp.id}
                type="button"
                title={isEn ? `${tp.labelEn} — ${tp.descEn}` : `${tp.labelZh} — ${tp.descZh}`}
                aria-label={isEn ? tp.labelEn : tp.labelZh}
                onClick={() => onUpdatePrefs((p) => applyThemeWithStylePack(p, tp.id, false))}
                style={`display:flex;align-items:center;justify-content:center;gap:2px;padding:5px 4px;border-radius:var(--radius-sm, 5px);border:1px solid ${active ? 'var(--accent)' : 'var(--border)'};background:${tp.swatches[0]};cursor:pointer;box-shadow:${active ? '0 0 0 1px var(--accent)' : 'none'}`}
              >
                <span style={`width:9px;height:9px;border-radius:2px;background:${tp.swatches[1]};border:1px solid rgba(128,128,128,0.35)`} />
                <span style={`width:9px;height:9px;border-radius:50%;background:${tp.swatches[2]}`} />
              </button>
            );
          })}
        </div>
      </div>

      <div class="gd-quick-divider" />

      {/* 1-Click Navigation Layout Toggle */}
      <div class="gd-quick-row">
        <span class="muted">{tr(prefs.lang, '导航布局', 'Nav Layout')}</span>
        <div class="gd-seg">
          {([
            ['classic', '经典侧栏', 'Classic'],
            ['topnav', '顶部导航', 'TopNav'],
            ['floating_dock', '悬浮 Dock', 'Dock']
          ] as Array<[NavLayoutId, string, string]>).map(([id, zh, en]) => (
            <button
              key={id}
              type="button"
              class={`gd-seg-btn ${navLayout === id ? 'active' : ''}`}
              onClick={() => onUpdatePrefs((p) => ({ ...p, navLayout: id }))}
            >
              {isEn ? en : zh}
            </button>
          ))}
        </div>
      </div>

      {/* 1-Click Dashboard Style Toggle */}
      <div class="gd-quick-row">
        <span class="muted">{tr(prefs.lang, '仪表盘风格', 'Dashboard')}</span>
        <div class="gd-seg">
          {([
            ['bento', 'Bento 驾驶舱', 'Bento'],
            ['classic', '经典卡片', 'Classic']
          ] as Array<[DashboardStyleId, string, string]>).map(([id, zh, en]) => (
            <button
              key={id}
              type="button"
              class={`gd-seg-btn ${(prefs.dashboardStyle || 'classic') === id ? 'active' : ''}`}
              onClick={() => onUpdatePrefs((p) => ({ ...p, dashboardStyle: id }))}
            >
              {isEn ? en : zh}
            </button>
          ))}
        </div>
      </div>

      <div class="gd-quick-row">
        <span class="muted">{t(prefs.lang, 'shell.surface')}</span>
        <div class="gd-seg">
          {([
            ['soft', '轻盈', 'Soft'],
            ['industrial', '立体', '3D'],
            ['flat', '扁平', 'Flat'],
            ['glass', '玻璃', 'Glass']
          ] as Array<[SurfaceStyleId, string, string]>).map(([id, zh, en]) => (
            <button
              key={id}
              type="button"
              class={`gd-seg-btn ${prefs.surfaceStyle === id ? 'active' : ''}`}
              onClick={() => onUpdatePrefs((p) => ({ ...p, surfaceStyle: id }))}
            >
              {isEn ? en : zh}
            </button>
          ))}
        </div>
      </div>

      <div class="gd-quick-row">
        <span class="muted">{t(prefs.lang, 'shell.fontSize')}</span>
        <div class="gd-seg">
          <button
            type="button"
            class="gd-seg-btn"
            disabled={prefs.fontSize <= 12.5}
            onClick={() =>
              onUpdatePrefs((p) => ({ ...p, fontSize: Math.max(12.5, Math.round((p.fontSize - 0.5) * 2) / 2) }))
            }
          >
            A-
          </button>
          <span class="gd-seg-btn" style="cursor:default;color:var(--text)">
            {prefs.fontSize}px
          </span>
          <button
            type="button"
            class="gd-seg-btn"
            disabled={prefs.fontSize >= 20}
            onClick={() =>
              onUpdatePrefs((p) => ({ ...p, fontSize: Math.min(20, Math.round((p.fontSize + 0.5) * 2) / 2) }))
            }
          >
            A+
          </button>
        </div>
      </div>

      <div class="gd-quick-row">
        <span class="muted">{t(prefs.lang, 'shell.language')}</span>
        <div class="gd-seg">
          <button
            type="button"
            class={`gd-seg-btn ${prefs.lang === 'zh' ? 'active' : ''}`}
            onClick={() => onUpdatePrefs((p) => ({ ...p, lang: 'zh' }))}
          >
            中
          </button>
          <button
            type="button"
            class={`gd-seg-btn ${prefs.lang === 'en' ? 'active' : ''}`}
            onClick={() => onUpdatePrefs((p) => ({ ...p, lang: 'en' }))}
          >
            EN
          </button>
        </div>
      </div>

      <div class="gd-quick-row">
        <span class="muted">{t(prefs.lang, 'shell.bandwidthTier')}</span>
        <div class="gd-seg">
          {TIER_ORDER.map((tier, idx) => (
            <button
              key={tier}
              type="button"
              class={`gd-seg-btn ${tierPreset === tier ? 'active' : ''}`}
              disabled={idx + 1 > maxRank}
              title={labelTier(prefs.lang, tier)}
              onClick={() => onApplyTier(tier)}
            >
              {tier}
            </button>
          ))}
          <button
            type="button"
            class={`gd-seg-btn ${tierPreset === 'CUSTOM' ? 'active' : ''}`}
            title={t(prefs.lang, 'shell.customTierTitle')}
            onClick={onOpenCustomTier}
          >
            {isEn ? 'C' : '自'}
          </button>
        </div>
      </div>

      <div class="gd-quick-row">
        <label class="rts-check" style="font-size:0.86rem">
          <input
            type="checkbox"
            checked={prefs.simpleNavMode}
            onChange={(e) =>
              onUpdatePrefs((p) => ({ ...p, simpleNavMode: (e.target as HTMLInputElement).checked }))
            }
          />
          <span>{t(prefs.lang, 'shell.simpleNavMode')}</span>
        </label>
        <span class="muted mono-sm" style="font-size:0.84rem">
          {prefs.simpleNavMode
            ? isEn
              ? 'Core'
              : '精简'
            : isEn
              ? `All ${visibleFullNavCount}`
              : `全部 ${visibleFullNavCount}`}
        </span>
      </div>

      <div class="gd-quick-row">
        <label class="rts-check" style="font-size:0.86rem">
          <input
            type="checkbox"
            checked={prefs.browsingMode}
            onChange={(e) =>
              onUpdatePrefs((p) => ({ ...p, browsingMode: (e.target as HTMLInputElement).checked }))
            }
          />
          <span>{t(prefs.lang, 'shell.readOnlyBrowsing')}</span>
        </label>
        <button type="button" class="btn btn-xs" onClick={onToggleFullscreen}>
          <Icon name="expand" size={12} />
          <span>{t(prefs.lang, 'fullscreen')}</span>
        </button>
      </div>

      <div class="gd-quick-divider" />

      <div class="gd-quick-row" style="gap:6px">
        <button
          type="button"
          class="btn btn-xs"
          style="white-space:nowrap"
          title={tr(prefs.lang, '一键恢复经典柔雾石板主题 + 经典侧栏 + 经典卡片仪表盘', 'Reset to Classic Soft Slate theme, sidebar & dashboard')}
          onClick={() => onUpdatePrefs((p) => applyThemeWithStylePack(p, 'gtnh-soft-slate', true))}
        >
          {tr(prefs.lang, '恢复经典外观', 'Restore Classic')}
        </button>
        <button
          type="button"
          class="btn btn-xs"
          style="flex:1;justify-content:center"
          onClick={onOpenSettings}
        >
          {tr(prefs.lang, '完整设置 →', 'All Settings →')}
        </button>
      </div>
    </div>
  );
}
