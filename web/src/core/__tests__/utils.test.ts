import { beforeEach, describe, expect, it } from 'vitest';
import { formatBytes, formatCompact, formatCompactBig, formatDateTime, formatDuration, formatTime } from '../format';
import {
  BROWSER_NOTIFY_KEY,
  clearPersonalAiKey,
  hasSessionPersonalAiKey,
  isBrowserNotifyEnabled,
  LEGACY_PERSONAL_AI_CFG_KEY,
  loadPersonalAiKey,
  PERSONAL_AI_KEY_SESSION_STORAGE,
  savePersonalAiKey,
  setBrowserNotifyEnabled
} from '../notify';
import { asArr, asBool, asNum, asRec, asStr, safeId } from '../parse';
import {
  applyThemeToDocument,
  applyThemeWithStylePack,
  DEFAULT_CUSTOM_COLORS,
  defaultUiPrefs,
  sanitizeUiPrefs,
  THEME_PRESETS,
  ThemePresetId
} from '../uiPrefs';

describe('parse.ts utilities', () => {
  it('narrows objects and arrays safely', () => {
    expect(asRec({ a: 1 })).toEqual({ a: 1 });
    expect(asRec(null)).toEqual({});
    expect(asRec([1, 2])).toEqual({});
    expect(asRec('text')).toEqual({});

    expect(asArr([1, 'a'])).toEqual([1, 'a']);
    expect(asArr({ length: 2 })).toEqual([]);
    expect(asArr(undefined)).toEqual([]);
  });

  it('coerces strings, numbers, booleans, and sanitizes IDs', () => {
    expect(asStr('hello')).toBe('hello');
    expect(asStr('', 'fallback')).toBe('');
    expect(asStr(42)).toBe('42');
    expect(asStr(NaN, 'fb')).toBe('fb');
    expect(asStr(null, 'fb')).toBe('fb');
    expect(asStr({}, 'fb')).toBe('fb');

    expect(asNum(12.5)).toBe(12.5);
    expect(asNum(' 42.25 ')).toBe(42.25);
    expect(asNum('', 7)).toBe(7);
    expect(asNum('abc', 9)).toBe(9);
    expect(asNum(Infinity, 3)).toBe(3);

    expect(asBool(true)).toBe(true);
    expect(asBool(false, true)).toBe(false);
    expect(asBool('true')).toBe(true);
    expect(asBool('0', true)).toBe(false);
    expect(asBool('invalid', true)).toBe(true);

    expect(safeId('net_01:main-base.v2')).toBe('net_01:main-base.v2');
    expect(safeId('../../../etc/passwd')).not.toContain('..');
    expect(safeId('../../../etc/passwd')).not.toContain('/');
    expect(safeId('<script>alert(1)</script>')).not.toContain('<');
    expect(safeId('a'.repeat(300)).length).toBe(128);
    expect(safeId(null)).toBe('');
  });
});

describe('format.ts utilities', () => {
  it('formats byte sizes across B/KB/MB/GB/TB', () => {
    expect(formatBytes(0)).toBe('0 B');
    expect(formatBytes(-50)).toBe('0 B');
    expect(formatBytes(512)).toBe('512 B');
    expect(formatBytes(1536)).toBe('1.5 KB');
    expect(formatBytes(2 * 1024 * 1024)).toBe('2.00 MB');
    expect(formatBytes(3.5 * 1024 * 1024 * 1024)).toBe('3.50 GB');
    expect(formatBytes(2 * 1024 * 1024 * 1024 * 1024)).toBe('2.00 TB');
  });

  it('formats compact JS numbers and arbitrary-precision BigInteger strings', () => {
    expect(formatCompact(0)).toBe('0');
    expect(formatCompact(999)).toBe('999');
    expect(formatCompact(1500)).toBe('1.5K');
    expect(formatCompact(999999)).toBe('1M');
    expect(formatCompact(-2500000)).toBe('-2.5M');
    expect(formatCompact(NaN)).toBe('0');

    expect(formatCompactBig('0')).toBe('0');
    expect(formatCompactBig('950')).toBe('950');
    expect(formatCompactBig('1250000')).toBe('1.25M');
    expect(formatCompactBig('-987654321000000000000')).toBe('-987E');
    // Beyond Yotta (10^24) falls back to clean scientific notation without IEEE-754 loss
    expect(formatCompactBig('123456789012345678901234567890123')).toBe('1.23e32');
    expect(formatCompactBig('not-a-number')).toBe('0');
  });

  it('formats timestamps and durations', () => {
    expect(formatTime(0)).toBe('—');
    expect(formatDateTime(-1)).toBe('—');
    const ts = new Date(2026, 4, 9, 8, 5, 3).getTime();
    expect(formatTime(ts)).toBe('08:05:03');
    expect(formatDateTime(ts)).toBe('2026-05-09 08:05:03');

    expect(formatDuration(0)).toBe('0s');
    expect(formatDuration(0.25)).toBe('0.25s');
    expect(formatDuration(45)).toBe('45s');
    expect(formatDuration(60)).toBe('1m');
    expect(formatDuration(95)).toBe('1m 35s');
    expect(formatDuration(3600)).toBe('1h');
    expect(formatDuration(3720)).toBe('1h 2m');
    expect(formatDuration(90000)).toBe('1d 1h');
  });
});

describe('uiPrefs.ts sanitization and document syncing', () => {
  it('sanitizes untrusted preference JSON and rejects CSS/prototype injection', () => {
    const def = defaultUiPrefs();
    expect(sanitizeUiPrefs(null)).toEqual(def);
    expect(sanitizeUiPrefs(['bad'])).toEqual(def);

    const malicious = JSON.parse(
      '{"lang":"en","theme":"evil-theme","surfaceStyle":"industrial","borderRadius":99,"fontSize":4,"fontPreset":"serif","customFontName":"Fira; } body { display:none","customColors":{"isLight":true,"bg":"#ffffff","accent":"red; background:url(x)"},"collapsedSections":{"ae":true,"__proto__":true,"bad":"nope"},"dashboardWidgets":[{"id":"w1","type":"vitals","span":2},{"id":"w1","type":"vitals","span":3},{"id":"w2","type":"nonexistent","span":1}]}'
    ) as unknown;

    const clean = sanitizeUiPrefs(malicious);
    expect(clean.lang).toBe('en');
    expect(clean.theme).toBe(def.theme);
    expect(clean.surfaceStyle).toBe('industrial');
    expect(clean.borderRadius).toBe(20);
    expect(clean.fontSize).toBe(12.5);
    expect(clean.customFontName).not.toContain(';');
    expect(clean.customFontName).not.toContain('{');
    expect(clean.customColors.bg).toBe('#ffffff');
    expect(clean.customColors.accent).toBe(DEFAULT_CUSTOM_COLORS.accent);
    expect(clean.collapsedSections).toEqual({ ae: true });
    expect(Object.prototype.hasOwnProperty.call(clean.collapsedSections, '__proto__')).toBe(false);
    expect(clean.dashboardWidgets).toEqual([{ id: 'w1', type: 'vitals', span: 2 }]);
  });

  it('accepts all 16 built-in themes (10 classic + 6 studio) and custom in sanitizeUiPrefs', () => {
    expect(THEME_PRESETS.length).toBe(16);
    expect(THEME_PRESETS.filter((p) => p.category === 'studio').length).toBe(6);

    const allThemeIds: ThemePresetId[] = [...THEME_PRESETS.map((p) => p.id), 'custom'];
    for (const id of allThemeIds) {
      const sanitized = sanitizeUiPrefs({ theme: id });
      expect(sanitized.theme).toBe(id);
    }
  });

  it('validates new layout/dashboard/backdrop/glass fields and safely falls back on invalid values', () => {
    const def = defaultUiPrefs();
    expect(def.navLayout).toBe('classic');
    expect(def.dashboardStyle).toBe('classic');
    expect(def.aiCopilotOpen).toBe(false);
    expect(def.glassBackdrop).toBe('auto');

    const invalid = sanitizeUiPrefs({
      navLayout: 'sidebar-evil',
      dashboardStyle: 'masonry',
      glassBackdrop: 'url(https://evil.invalid)',
      surfaceStyle: 'chrome',
      aiCopilotOpen: 'yes',
      borderRadius: -5
    });
    expect(invalid.navLayout).toBe('classic');
    expect(invalid.dashboardStyle).toBe('classic');
    expect(invalid.glassBackdrop).toBe('auto');
    expect(invalid.surfaceStyle).toBe('soft');
    expect(invalid.aiCopilotOpen).toBe(true);
    expect(invalid.borderRadius).toBe(0);

    const valid = sanitizeUiPrefs({
      theme: 'studio-glass-cobalt',
      navLayout: 'floating_dock',
      dashboardStyle: 'bento',
      glassBackdrop: 'studio-warm',
      surfaceStyle: 'glass',
      aiCopilotOpen: true,
      borderRadius: 16
    });
    expect(valid.theme).toBe('studio-glass-cobalt');
    expect(valid.navLayout).toBe('floating_dock');
    expect(valid.dashboardStyle).toBe('bento');
    expect(valid.glassBackdrop).toBe('studio-warm');
    expect(valid.surfaceStyle).toBe('glass');
    expect(valid.aiCopilotOpen).toBe(true);
    expect(valid.borderRadius).toBe(16);
  });

  it('applies Studio style pack defaults when applyLayoutDefaults=true, preserves layout when false, and restores classic cleanly', () => {
    const base = defaultUiPrefs();

    // Industrial Smart Hub enables topnav, soft, radius 12, bento, copilot true, clean backdrop
    const hub = applyThemeWithStylePack(base, 'studio-industrial-light', true);
    expect(hub.theme).toBe('studio-industrial-light');
    expect(hub.navLayout).toBe('topnav');
    expect(hub.surfaceStyle).toBe('soft');
    expect(hub.borderRadius).toBe(12);
    expect(hub.dashboardStyle).toBe('bento');
    expect(hub.aiCopilotOpen).toBe(true);
    expect(hub.glassBackdrop).toBe('clean');

    // Cobalt Dock enables floating_dock, glass, radius 16, bento, ambient-dark
    const cobalt = applyThemeWithStylePack(hub, 'studio-glass-cobalt', true);
    expect(cobalt.theme).toBe('studio-glass-cobalt');
    expect(cobalt.navLayout).toBe('floating_dock');
    expect(cobalt.surfaceStyle).toBe('glass');
    expect(cobalt.borderRadius).toBe(16);
    expect(cobalt.dashboardStyle).toBe('bento');
    expect(cobalt.aiCopilotOpen).toBe(false);
    expect(cobalt.glassBackdrop).toBe('ambient-dark');

    // applyLayoutDefaults=false only swaps theme and keeps existing layout/surface/radius/dashboard/copilot/backdrop
    const keepLayout = applyThemeWithStylePack(cobalt, 'studio-aurora-ai', false);
    expect(keepLayout.theme).toBe('studio-aurora-ai');
    expect(keepLayout.navLayout).toBe('floating_dock');
    expect(keepLayout.surfaceStyle).toBe('glass');
    expect(keepLayout.borderRadius).toBe(16);
    expect(keepLayout.dashboardStyle).toBe('bento');
    expect(keepLayout.glassBackdrop).toBe('ambient-dark');

    // Switching back to a classic GTNH preset with applyLayoutDefaults=true cleanly restores classic defaults
    const restoredClassic = applyThemeWithStylePack(hub, 'gtnh-soft-slate', true);
    expect(restoredClassic.theme).toBe('gtnh-soft-slate');
    expect(restoredClassic.navLayout).toBe('classic');
    expect(restoredClassic.surfaceStyle).toBe('soft');
    expect(restoredClassic.borderRadius).toBe(4);
    expect(restoredClassic.dashboardStyle).toBe('classic');
    expect(restoredClassic.aiCopilotOpen).toBe(false);
    expect(restoredClassic.glassBackdrop).toBe('auto');
  });

  it('syncs document lang, title, data-nav-layout, data-studio, data-scheme, and resolved data-backdrop in applyThemeToDocument', () => {
    const enPrefs = sanitizeUiPrefs({ lang: 'en', theme: 'gtnh-daylight' });
    applyThemeToDocument(enPrefs);
    expect(document.documentElement.lang).toBe('en');
    expect(document.title).toBe('GridDeck — GTNH 2.9.0 Command Platform');
    expect(document.documentElement.getAttribute('data-scheme')).toBe('light');
    expect(document.documentElement.getAttribute('data-studio')).toBe('0');
    expect(document.documentElement.getAttribute('data-nav-layout')).toBe('classic');
    expect(document.documentElement.getAttribute('data-backdrop')).toBe('none');

    const zhPrefs = sanitizeUiPrefs({ lang: 'zh', theme: 'gtnh-soft-slate' });
    applyThemeToDocument(zhPrefs);
    expect(document.documentElement.lang).toBe('zh-CN');
    expect(document.title).toBe('GridDeck 网格中枢 — GTNH 2.9.0 指挥平台');
    expect(document.documentElement.getAttribute('data-scheme')).toBe('dark');
    expect(document.documentElement.getAttribute('data-studio')).toBe('0');

    // Studio Light theme resolves data-scheme="light", data-studio="1", data-backdrop="aurora-grid"
    const aurora = applyThemeWithStylePack(defaultUiPrefs(), 'studio-aurora-ai', true);
    applyThemeToDocument(aurora);
    expect(document.documentElement.getAttribute('data-scheme')).toBe('light');
    expect(document.documentElement.getAttribute('data-studio')).toBe('1');
    expect(document.documentElement.getAttribute('data-nav-layout')).toBe('topnav');
    expect(document.documentElement.getAttribute('data-backdrop')).toBe('aurora-grid');
    expect(document.documentElement.style.getPropertyValue('--radius-md')).toBe('14px');

    // Studio Warm Glass resolves data-scheme="dark", data-surface="glass", data-backdrop="studio-warm"
    const warmGlass = applyThemeWithStylePack(defaultUiPrefs(), 'studio-glass-warm', true);
    applyThemeToDocument(warmGlass);
    expect(document.documentElement.getAttribute('data-scheme')).toBe('dark');
    expect(document.documentElement.getAttribute('data-studio')).toBe('1');
    expect(document.documentElement.getAttribute('data-surface')).toBe('glass');
    expect(document.documentElement.getAttribute('data-backdrop')).toBe('studio-warm');
    expect(document.documentElement.style.getPropertyValue('--radius-md')).toBe('16px');
  });
});

describe('notify.ts browser notifications & ephemeral AI key storage', () => {
  beforeEach(() => {
    localStorage.clear();
    sessionStorage.clear();
    clearPersonalAiKey();
  });

  it('handles both canonical "1"/"0" and legacy "true" browser notification flags', () => {
    expect(isBrowserNotifyEnabled()).toBe(false);

    localStorage.setItem(BROWSER_NOTIFY_KEY, 'true');
    expect(isBrowserNotifyEnabled()).toBe(true);

    setBrowserNotifyEnabled(true);
    expect(localStorage.getItem(BROWSER_NOTIFY_KEY)).toBe('1');
    expect(isBrowserNotifyEnabled()).toBe(true);

    setBrowserNotifyEnabled(false);
    expect(localStorage.getItem(BROWSER_NOTIFY_KEY)).toBe('0');
    expect(isBrowserNotifyEnabled()).toBe(false);
  });

  it('stores personal AI key ephemerally, never in localStorage, and scrubs legacy localStorage apiKey', () => {
    // Seed legacy localStorage entry containing an apiKey
    localStorage.setItem(
      LEGACY_PERSONAL_AI_CFG_KEY,
      JSON.stringify({
        protocol: 'openai',
        baseUrl: 'https://api.example.com/v1',
        model: 'gpt-4o-mini',
        apiKey: 'sk-legacy-secret-123'
      })
    );

    // Loading migrates key into memory AND scrubs it from localStorage immediately
    expect(loadPersonalAiKey()).toBe('sk-legacy-secret-123');
    const scrubbed = JSON.parse(localStorage.getItem(LEGACY_PERSONAL_AI_CFG_KEY) || '{}') as Record<string, unknown>;
    expect(scrubbed.apiKey).toBeUndefined();
    expect(scrubbed.model).toBe('gpt-4o-mini');
    expect(sessionStorage.getItem(PERSONAL_AI_KEY_SESSION_STORAGE)).toBeNull();

    // Save memory-only -> not written to sessionStorage or localStorage
    savePersonalAiKey('sk-memory-only', false);
    expect(loadPersonalAiKey()).toBe('sk-memory-only');
    expect(hasSessionPersonalAiKey()).toBe(false);
    expect(sessionStorage.getItem(PERSONAL_AI_KEY_SESSION_STORAGE)).toBeNull();

    // Save with rememberInSession -> written to sessionStorage only
    savePersonalAiKey('sk-session-key', true);
    expect(loadPersonalAiKey()).toBe('sk-session-key');
    expect(hasSessionPersonalAiKey()).toBe(true);
    expect(sessionStorage.getItem(PERSONAL_AI_KEY_SESSION_STORAGE)).toBe('sk-session-key');

    // Clear on logout wipes both memory and sessionStorage
    clearPersonalAiKey();
    expect(loadPersonalAiKey()).toBe('');
    expect(hasSessionPersonalAiKey()).toBe(false);
    expect(sessionStorage.getItem(PERSONAL_AI_KEY_SESSION_STORAGE)).toBeNull();
  });
});
