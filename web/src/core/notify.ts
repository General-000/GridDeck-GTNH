/**
 * Browser notification preference helper and ephemeral personal AI API key storage.
 *
 * Security policy (Option A): personal AI API keys are NEVER persisted in localStorage.
 * They live in process memory by default, or optionally in tab-scoped sessionStorage,
 * and are wiped on logout. Any legacy `apiKey` previously stored in localStorage is
 * scrubbed immediately on load/save/clear.
 */

export const BROWSER_NOTIFY_KEY = 'griddeck_browser_notify';
export const PERSONAL_AI_KEY_SESSION_STORAGE = 'griddeck_ai_personal_key_session';
export const LEGACY_PERSONAL_AI_CFG_KEY = 'griddeck_ai_personal_cfg';

let memoryPersonalAiKey = '';

export function isBrowserNotifyEnabled(): boolean {
  try {
    const raw = localStorage.getItem(BROWSER_NOTIFY_KEY);
    if (raw === null) return false;
    const normalized = raw.trim().toLowerCase();
    return normalized === '1' || normalized === 'true';
  } catch {
    return false;
  }
}

export function setBrowserNotifyEnabled(enabled: boolean): void {
  try {
    localStorage.setItem(BROWSER_NOTIFY_KEY, enabled ? '1' : '0');
  } catch {
    // ignore storage restrictions
  }
}

function scrubLegacyLocalStorageAiKey(): string {
  try {
    const raw = localStorage.getItem(LEGACY_PERSONAL_AI_CFG_KEY);
    if (!raw) return '';
    const parsed: unknown = JSON.parse(raw);
    if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) return '';
    const rec = parsed as Record<string, unknown>;
    if (!Object.prototype.hasOwnProperty.call(rec, 'apiKey')) return '';
    const legacyKey = typeof rec.apiKey === 'string' ? rec.apiKey.trim() : '';
    const cleaned: Record<string, unknown> = {};
    for (const [k, v] of Object.entries(rec)) {
      if (k !== 'apiKey') {
        cleaned[k] = v;
      }
    }
    localStorage.setItem(LEGACY_PERSONAL_AI_CFG_KEY, JSON.stringify(cleaned));
    return legacyKey;
  } catch {
    return '';
  }
}

export function loadPersonalAiKey(): string {
  const migrated = scrubLegacyLocalStorageAiKey();
  if (memoryPersonalAiKey) {
    return memoryPersonalAiKey;
  }
  try {
    const sessionKey = sessionStorage.getItem(PERSONAL_AI_KEY_SESSION_STORAGE);
    if (sessionKey && sessionKey.trim()) {
      memoryPersonalAiKey = sessionKey.trim();
      return memoryPersonalAiKey;
    }
  } catch {
    // ignore sessionStorage restrictions
  }
  if (migrated) {
    memoryPersonalAiKey = migrated;
    return memoryPersonalAiKey;
  }
  return '';
}

export function savePersonalAiKey(key: string, rememberInSession = false): void {
  const trimmed = (key || '').trim();
  memoryPersonalAiKey = trimmed;
  scrubLegacyLocalStorageAiKey();
  try {
    if (rememberInSession && trimmed) {
      sessionStorage.setItem(PERSONAL_AI_KEY_SESSION_STORAGE, trimmed);
    } else {
      sessionStorage.removeItem(PERSONAL_AI_KEY_SESSION_STORAGE);
    }
  } catch {
    // ignore sessionStorage restrictions
  }
}

export function hasSessionPersonalAiKey(): boolean {
  try {
    const v = sessionStorage.getItem(PERSONAL_AI_KEY_SESSION_STORAGE);
    return Boolean(v && v.trim());
  } catch {
    return false;
  }
}

export function clearPersonalAiKey(): void {
  memoryPersonalAiKey = '';
  try {
    sessionStorage.removeItem(PERSONAL_AI_KEY_SESSION_STORAGE);
  } catch {
    // ignore sessionStorage restrictions
  }
  scrubLegacyLocalStorageAiKey();
}
