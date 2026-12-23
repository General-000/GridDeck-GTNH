import { ComponentChildren, VNode } from 'preact';
import { useEffect, useMemo, useRef, useState } from 'preact/hooks';
import { socket } from '../../core/GridDeckSocket';
import { PanelProps } from '../../core/panelRegistry';
import { Icon } from '../../shell/icons';

type AiMode = 'server' | 'personal' | 'local';
type AiTab = 'chat' | 'briefing' | 'config';
type LlmProtocol = 'openai' | 'gemini' | 'anthropic';

interface FocusTarget {
  label: string;
  dim: number;
  x: number;
  y: number;
  z: number;
}

interface ConfirmationPayload {
  confirmToken: string;
  actionType: string;
  title: string;
  summary: string;
  items: string[];
  expiresAt: number;
}

interface ConfirmationResolution {
  status: 'executing' | 'confirmed' | 'cancelled' | 'error';
  resultMessage?: string;
  details?: Record<string, unknown>;
  focusTargets?: FocusTarget[];
}

interface BriefingData {
  summaryMarkdown: string;
  metrics: Record<string, unknown>;
  focusTargets: FocusTarget[];
  generatedAt: number;
}

interface ChatMessageItem {
  id: string;
  role: 'user' | 'assistant' | 'briefing';
  content: string;
  ts: number;
  providerUsed?: string;
  modelUsed?: string;
  usedFallback?: boolean;
  toolTrace?: string[];
  focusTargets?: FocusTarget[];
  confirmation?: ConfirmationPayload;
  briefing?: BriefingData;
  isError?: boolean;
  corsHint?: boolean;
}

interface AiProfile {
  id: string;
  name: string;
  protocol: LlmProtocol;
  baseUrl: string;
  model: string;
  enabled: boolean;
  priority: number;
  timeoutSec: number;
  apiKeyConfigured: boolean;
  apiKeyMasked: string;
}

interface EditableAiProfile extends AiProfile {
  localKey: string;
  apiKeyInput: string;
  clearApiKey: boolean;
  isNew?: boolean;
}

interface AiServerConfig {
  sharedEnabled: boolean;
  allowBrowserDirect: boolean;
  maxHistoryTurns: number;
  systemPromptExtra: string;
  canEditShared: boolean;
  sharedConfiguredCount: number;
  profiles: AiProfile[];
}

interface PersonalLlmConfig {
  protocol: LlmProtocol;
  baseUrl: string;
  model: string;
  apiKey: string;
}

interface ProfileTestResult {
  ok: boolean;
  profileId: string;
  protocol: string;
  model: string;
  latencyMs: number;
  message: string;
}

interface AeNetOption {
  bridgeId: string;
  name: string;
}

interface BriefingKpiItem {
  key: string;
  label: string;
  value: string;
  unit?: string;
  tone: 'ok' | 'warn' | 'err' | 'cyan' | 'neutral';
  sub?: string;
}

const SESSION_PROMPT_KEY = 'griddeck_ai_prompt';
const PERSONAL_CFG_KEY = 'griddeck_ai_personal_cfg';
const MODE_PREF_KEY = 'griddeck_ai_mode_pref';
const MAX_SERVER_PROFILES = 8;

const PROTOCOL_DEFAULTS: Record<LlmProtocol, { baseUrl: string; model: string; labelZh: string; labelEn: string; shortName: string }> = {
  openai: {
    baseUrl: 'https://api.openai.com/v1',
    model: 'gpt-4o-mini',
    labelZh: 'OpenAI 兼容接口',
    labelEn: 'OpenAI Compatible (/chat/completions)',
    shortName: 'OpenAI'
  },
  gemini: {
    baseUrl: 'https://generativelanguage.googleapis.com',
    model: 'gemini-2.5-flash',
    labelZh: 'Google Gemini 接口',
    labelEn: 'Google Gemini (:generateContent)',
    shortName: 'Gemini'
  },
  anthropic: {
    baseUrl: 'https://api.anthropic.com',
    model: 'claude-3-5-sonnet-latest',
    labelZh: 'Anthropic Claude 接口',
    labelEn: 'Anthropic (/v1/messages)',
    shortName: 'Anthropic'
  }
};

function asRec(v: unknown): Record<string, unknown> {
  return v && typeof v === 'object' && !Array.isArray(v) ? (v as Record<string, unknown>) : {};
}

function asArr(v: unknown): unknown[] {
  return Array.isArray(v) ? v : [];
}

function asStr(v: unknown, def = ''): string {
  return v === null || v === undefined ? def : String(v);
}

function asNum(v: unknown, def = 0): number {
  if (typeof v === 'number' && Number.isFinite(v)) return v;
  if (typeof v === 'string' && v.trim() !== '') {
    const n = Number(v);
    if (Number.isFinite(n)) return n;
  }
  return def;
}

function asOptionalNum(v: unknown): number | undefined {
  if (typeof v === 'number' && Number.isFinite(v)) return v;
  if (typeof v === 'string' && v.trim() !== '') {
    const n = Number(v);
    if (Number.isFinite(n)) return n;
  }
  return undefined;
}

function asBool(v: unknown, def = false): boolean {
  return typeof v === 'boolean' ? v : def;
}

function normalizeProtocol(raw: unknown): LlmProtocol {
  const s = asStr(raw, 'openai').toLowerCase().trim();
  if (s === 'gemini' || s === 'google') return 'gemini';
  if (s === 'anthropic' || s === 'claude') return 'anthropic';
  return 'openai';
}

function makeUid(prefix: string): string {
  return `${prefix}-${Date.now()}-${Math.random().toString(36).slice(2, 8)}`;
}

function formatClock(ts: number): string {
  if (!ts) return '';
  try {
    const d = new Date(ts);
    const pad = (n: number) => String(n).padStart(2, '0');
    return `${pad(d.getHours())}:${pad(d.getMinutes())}:${pad(d.getSeconds())}`;
  } catch {
    return '';
  }
}

function formatCountdown(ms: number): string {
  const totalSec = Math.max(0, Math.ceil(ms / 1000));
  const m = Math.floor(totalSec / 60);
  const s = totalSec % 60;
  return `${String(m).padStart(2, '0')}:${String(s).padStart(2, '0')}`;
}

function formatCompactNumber(n: number): string {
  const abs = Math.abs(n);
  if (abs >= 1e15) return `${(n / 1e15).toFixed(2)}P`;
  if (abs >= 1e12) return `${(n / 1e12).toFixed(2)}T`;
  if (abs >= 1e9) return `${(n / 1e9).toFixed(2)}G`;
  if (abs >= 1e6) return `${(n / 1e6).toFixed(2)}M`;
  if (abs >= 1e3) return `${(n / 1e3).toFixed(1)}K`;
  return Number.isInteger(n) ? String(n) : n.toFixed(1);
}

function isLoopbackHost(hostname: string): boolean {
  const h = hostname.toLowerCase();
  return h === '127.0.0.1' || h === 'localhost' || h === '::1' || h === '[::1]';
}

function validateLlmEndpointUrl(raw: string): { ok: boolean; loopback: boolean; reasonZh: string; reasonEn: string } {
  const s = raw.trim();
  if (!s) {
    return {
      ok: false,
      loopback: false,
      reasonZh: '请填写 API Endpoint 地址。',
      reasonEn: 'Please provide an API endpoint URL.'
    };
  }
  try {
    const u = new URL(s);
    if (u.protocol === 'https:') {
      return { ok: true, loopback: isLoopbackHost(u.hostname), reasonZh: '', reasonEn: '' };
    }
    if (u.protocol === 'http:' && isLoopbackHost(u.hostname)) {
      return { ok: true, loopback: true, reasonZh: '', reasonEn: '' };
    }
    return {
      ok: false,
      loopback: false,
      reasonZh: '安全策略仅允许 https:// 或本机回环 http://127.0.0.1 / http://localhost 地址。',
      reasonEn: 'Security policy only allows https:// or loopback http://127.0.0.1 / http://localhost URLs.'
    };
  } catch {
    return {
      ok: false,
      loopback: false,
      reasonZh: 'Endpoint URL 格式无效，请输入完整地址（例如 https://api.openai.com/v1）。',
      reasonEn: 'Invalid URL format. Enter a full URL such as https://api.openai.com/v1.'
    };
  }
}

function parseFocusTargets(raw: unknown): FocusTarget[] {
  const out: FocusTarget[] = [];
  const seen = new Set<string>();
  for (const item of asArr(raw)) {
    const r = asRec(item);
    const x = asOptionalNum(r.x);
    const y = asOptionalNum(r.y);
    const z = asOptionalNum(r.z);
    if (x === undefined || y === undefined || z === undefined) continue;
    const dim = Math.round(asNum(r.dim ?? r.dimension, 0));
    const rx = Math.round(x);
    const ry = Math.round(y);
    const rz = Math.round(z);
    const label = asStr(r.label ?? r.name ?? r.title, `(${rx}, ${ry}, ${rz})`).trim() || `(${rx}, ${ry}, ${rz})`;
    const key = `${dim}:${rx}:${ry}:${rz}:${label}`;
    if (seen.has(key)) continue;
    seen.add(key);
    out.push({ label, dim, x: rx, y: ry, z: rz });
  }
  return out;
}

function formatConfirmationItem(raw: unknown): string {
  if (typeof raw === 'string') return raw;
  if (typeof raw === 'number' || typeof raw === 'boolean') return String(raw);
  const r = asRec(raw);
  if (Object.keys(r).length === 0) return '';
  if (typeof r.text === 'string' && r.text.trim()) return r.text.trim();
  if (typeof r.label === 'string' && r.amount !== undefined) {
    return `${r.label} × ${r.amount}${r.unit ? ` ${r.unit}` : ''}`;
  }
  const name = asStr(r.displayName ?? r.name ?? r.title ?? r.key ?? r.vehicleId ?? r.planTitle, '').trim();
  const amt = asOptionalNum(r.amount ?? r.count ?? r.qty ?? r.quantity);
  const unit = asStr(r.unit, '').trim();
  const x = asOptionalNum(r.x);
  const y = asOptionalNum(r.y);
  const z = asOptionalNum(r.z);
  const dim = asOptionalNum(r.dim);
  const parts: string[] = [];
  if (name) parts.push(name);
  if (amt !== undefined) parts.push(`× ${formatCompactNumber(amt)}${unit ? ` ${unit}` : ''}`);
  if (x !== undefined && y !== undefined && z !== undefined) {
    parts.push(`(${Math.round(x)}, ${Math.round(y)}, ${Math.round(z)}${dim !== undefined ? `, DIM ${Math.round(dim)}` : ''})`);
  }
  const note = asStr(r.note ?? r.summary ?? r.action ?? r.status, '').trim();
  if (note && !parts.includes(note)) parts.push(note);
  if (parts.length > 0) return parts.join(' · ');
  try {
    return JSON.stringify(r);
  } catch {
    return String(raw);
  }
}

function parseConfirmation(raw: unknown): ConfirmationPayload | undefined {
  const r = asRec(raw);
  const confirmToken = asStr(r.confirmToken ?? r.token, '').trim();
  if (!confirmToken) return undefined;
  const items = asArr(r.items ?? r.entries ?? r.targets)
    .map(formatConfirmationItem)
    .filter(Boolean);
  const rawExpires = asNum(r.expiresAt, 0);
  const expiresAt = rawExpires > 0 ? rawExpires : Date.now() + 5 * 60 * 1000;
  return {
    confirmToken,
    actionType: asStr(r.actionType ?? r.action, 'action'),
    title: asStr(r.title, asStr(r.actionType, 'Action Confirmation')),
    summary: asStr(r.summary ?? r.description, ''),
    items,
    expiresAt
  };
}

function parseAiConfig(raw: unknown): AiServerConfig {
  const r = asRec(raw);
  const profiles: AiProfile[] = asArr(r.profiles)
    .map((item, idx) => {
      const p = asRec(item);
      const protocol = normalizeProtocol(p.protocol);
      return {
        id: asStr(p.id, `profile-${idx + 1}`),
        name: asStr(p.name, `Profile #${idx + 1}`),
        protocol,
        baseUrl: asStr(p.baseUrl, PROTOCOL_DEFAULTS[protocol].baseUrl),
        model: asStr(p.model, PROTOCOL_DEFAULTS[protocol].model),
        enabled: asBool(p.enabled, true),
        priority: Math.max(1, Math.round(asNum(p.priority, idx + 1))),
        timeoutSec: Math.max(5, Math.min(120, Math.round(asNum(p.timeoutSec, 35)))),
        apiKeyConfigured: asBool(p.apiKeyConfigured, false),
        apiKeyMasked: asStr(p.apiKeyMasked, '')
      };
    })
    .sort((a, b) => a.priority - b.priority);

  const configuredCount =
    r.sharedConfiguredCount !== undefined
      ? Math.max(0, Math.round(asNum(r.sharedConfiguredCount, 0)))
      : profiles.filter((p) => p.enabled && (p.apiKeyConfigured || validateLlmEndpointUrl(p.baseUrl).loopback)).length;

  return {
    sharedEnabled: asBool(r.sharedEnabled, false),
    allowBrowserDirect: asBool(r.allowBrowserDirect, true),
    maxHistoryTurns: Math.max(2, Math.min(100, Math.round(asNum(r.maxHistoryTurns, 20)))),
    systemPromptExtra: asStr(r.systemPromptExtra, ''),
    canEditShared: asBool(r.canEditShared, false),
    sharedConfiguredCount: configuredCount,
    profiles
  };
}

function toEditableProfiles(profiles: AiProfile[]): EditableAiProfile[] {
  return profiles.map((p) => ({
    ...p,
    localKey: p.id || makeUid('prof'),
    apiKeyInput: '',
    clearApiKey: false,
    isNew: false
  }));
}

function parseBriefing(raw: unknown): BriefingData {
  const r = asRec(raw);
  return {
    summaryMarkdown: asStr(r.summaryMarkdown ?? r.summary ?? r.markdown, ''),
    metrics: asRec(r.metrics),
    focusTargets: parseFocusTargets(r.focusTargets),
    generatedAt: asNum(r.generatedAt, Date.now())
  };
}

function parseHistoryEntries(rawHistory: unknown): ChatMessageItem[] {
  const list: ChatMessageItem[] = [];
  for (const [idx, item] of asArr(rawHistory).entries()) {
    const r = asRec(item);
    const rawRole = asStr(r.role ?? r.sender, 'assistant').toLowerCase();
    const role: 'user' | 'assistant' = rawRole === 'user' || rawRole === 'player' ? 'user' : 'assistant';
    const content = asStr(r.content ?? r.text ?? r.message ?? r.reply, '').trim();
    const confirmation = parseConfirmation(r.confirmation);
    if (!content && !confirmation) continue;
    const toolTrace = asArr(r.toolTrace ?? r.tools)
      .map((x) => asStr(x, '').trim())
      .filter(Boolean);
    list.push({
      id: asStr(r.id, `hist-${idx}-${asNum(r.ts ?? r.timestamp, Date.now())}`),
      role,
      content,
      ts: asNum(r.ts ?? r.timestamp ?? r.createdAt, Date.now()),
      providerUsed: asStr(r.providerUsed ?? r.provider, '') || undefined,
      modelUsed: asStr(r.modelUsed ?? r.model, '') || undefined,
      usedFallback: asBool(r.usedFallback, false),
      toolTrace: toolTrace.length > 0 ? toolTrace : undefined,
      focusTargets: parseFocusTargets(r.focusTargets),
      confirmation
    });
  }
  return list;
}

function loadPersonalConfig(): PersonalLlmConfig {
  try {
    const raw = localStorage.getItem(PERSONAL_CFG_KEY);
    if (raw) {
      const r = asRec(JSON.parse(raw));
      const protocol = normalizeProtocol(r.protocol);
      return {
        protocol,
        baseUrl: asStr(r.baseUrl, PROTOCOL_DEFAULTS[protocol].baseUrl),
        model: asStr(r.model, PROTOCOL_DEFAULTS[protocol].model),
        apiKey: asStr(r.apiKey, '')
      };
    }
  } catch {
    // ignore storage errors
  }
  return {
    protocol: 'openai',
    baseUrl: PROTOCOL_DEFAULTS.openai.baseUrl,
    model: PROTOCOL_DEFAULTS.openai.model,
    apiKey: ''
  };
}

function savePersonalConfig(cfg: PersonalLlmConfig): void {
  try {
    localStorage.setItem(PERSONAL_CFG_KEY, JSON.stringify(cfg));
  } catch {
    // ignore storage quota errors
  }
}

function loadPreferredMode(): AiMode | null {
  try {
    const v = localStorage.getItem(MODE_PREF_KEY);
    if (v === 'server' || v === 'personal' || v === 'local') return v;
  } catch {
    // ignore
  }
  return null;
}

function savePreferredMode(mode: AiMode): void {
  try {
    localStorage.setItem(MODE_PREF_KEY, mode);
  } catch {
    // ignore
  }
}

function actionTypeLabel(actionType: string, isEn: boolean): string {
  const k = actionType.toLowerCase().trim();
  switch (k) {
    case 'ae_craft':
      return isEn ? 'AE2 Auto-Craft Order' : 'AE2 合成下单';
    case 'ae_withdraw':
      return isEn ? 'AE2 Withdraw to Inventory' : 'AE2 取货至背包';
    case 'plan_create':
      return isEn ? 'Create Production Plan' : '新建生产计划';
    case 'plan_complete':
      return isEn ? 'Complete Production Plan' : '标记计划完成';
    case 'vehicle_dispatch':
      return isEn ? 'Vehicle Fleet Dispatch' : '载具巡检 / 召回';
    default:
      return actionType || (isEn ? 'Pending Action' : '待确认操作');
  }
}

function extractBriefingKpis(metrics: Record<string, unknown>, isEn: boolean): BriefingKpiItem[] {
  const perf = asRec(metrics.perf ?? metrics.vitals ?? metrics.server);
  const gt = asRec(metrics.gt ?? metrics.power ?? metrics.gtPower);
  const ae = asRec(metrics.ae ?? metrics.storage ?? metrics.aePower);
  const planner = asRec(metrics.planner ?? metrics.plans);
  const vehicle = asRec(metrics.vehicle ?? metrics.vehicles ?? metrics.fleet);

  const items: BriefingKpiItem[] = [];

  const tps = asOptionalNum(metrics.tps ?? perf.tps ?? metrics.serverTps);
  const mspt = asOptionalNum(metrics.mspt ?? perf.mspt ?? metrics.serverMspt);
  if (tps !== undefined) {
    items.push({
      key: 'tps',
      label: isEn ? 'Server TPS' : '服务器 TPS',
      value: tps.toFixed(1),
      unit: '/ 20',
      tone: tps >= 19 ? 'ok' : tps >= 16 ? 'warn' : 'err',
      sub: mspt !== undefined ? `MSPT ${mspt.toFixed(1)} ms` : undefined
    });
  } else if (mspt !== undefined) {
    items.push({
      key: 'mspt',
      label: isEn ? 'Main Thread MSPT' : '主线程 MSPT',
      value: mspt.toFixed(1),
      unit: 'ms',
      tone: mspt <= 35 ? 'ok' : mspt <= 50 ? 'warn' : 'err'
    });
  }

  const heapUsed = asOptionalNum(metrics.heapUsedMb ?? perf.heapUsedMb);
  const heapMax = asOptionalNum(metrics.heapMaxMb ?? perf.heapMaxMb);
  const heapPct = asOptionalNum(metrics.heapPct ?? perf.heapPct) ?? (heapUsed !== undefined && heapMax && heapMax > 0 ? (heapUsed / heapMax) * 100 : undefined);
  if (heapUsed !== undefined || heapPct !== undefined) {
    const pct = heapPct ?? 0;
    items.push({
      key: 'heap',
      label: isEn ? 'JVM Heap' : 'JVM 堆内存',
      value: heapPct !== undefined ? `${Math.round(pct)}` : `${Math.round(heapUsed ?? 0)}`,
      unit: heapPct !== undefined ? '%' : 'MB',
      tone: pct >= 88 ? 'err' : pct >= 75 ? 'warn' : 'cyan',
      sub: heapUsed !== undefined && heapMax !== undefined ? `${Math.round(heapUsed)} / ${Math.round(heapMax)} MB` : undefined
    });
  }

  const lscPct = asOptionalNum(metrics.lscFillPct ?? metrics.gtLscPct ?? metrics.lscPct ?? gt.lscFillPct ?? gt.lscPct ?? gt.fillPct);
  const wirelessEu = metrics.gtWirelessEu ?? metrics.wirelessEu ?? metrics.wirelessEuFormatted ?? gt.wirelessEu ?? gt.wirelessEU;
  if (lscPct !== undefined) {
    items.push({
      key: 'lsc',
      label: isEn ? 'GT5U LSC Fill' : 'GT5U LSC 储电',
      value: lscPct.toFixed(1),
      unit: '%',
      tone: lscPct < 15 ? 'err' : lscPct < 35 ? 'warn' : 'ok',
      sub: wirelessEu !== undefined && String(wirelessEu) !== '' ? `${isEn ? 'Wireless' : '无线电网'}: ${String(wirelessEu)}` : undefined
    });
  } else if (wirelessEu !== undefined && String(wirelessEu) !== '') {
    items.push({
      key: 'wirelessEu',
      label: isEn ? 'Wireless EU' : '无线 EU 储量',
      value: typeof wirelessEu === 'number' ? formatCompactNumber(wirelessEu) : String(wirelessEu),
      unit: 'EU',
      tone: 'cyan'
    });
  }

  const gtIssues = asOptionalNum(
    metrics.gtIssueCount ??
      metrics.gtIssues ??
      metrics.gtMachineIssues ??
      metrics.machineIssues ??
      metrics.faultyMachines ??
      gt.issueCount ??
      gt.issuesCount ??
      gt.faultyMachines ??
      gt.issues
  );
  if (gtIssues !== undefined) {
    items.push({
      key: 'gtIssues',
      label: isEn ? 'GT Machine Issues' : 'GT 故障机器',
      value: String(Math.round(gtIssues)),
      unit: isEn ? '' : '台',
      tone: gtIssues > 0 ? 'err' : 'ok'
    });
  }

  const aePower = asOptionalNum(metrics.aePowerUsage ?? metrics.aeDrainPerTick ?? ae.powerUsage ?? ae.energyUsage ?? ae.drainPerTick);
  const aeTypes = asOptionalNum(
    metrics.aeItemTypes ??
      metrics.aeStoredTypes ??
      metrics.aeItemCount ??
      metrics.aeTotalItems ??
      ae.itemTypes ??
      ae.totalTypes ??
      ae.itemCount
  );
  if (aePower !== undefined || aeTypes !== undefined) {
    items.push({
      key: 'ae',
      label: aePower !== undefined ? (isEn ? 'AE2 Power Usage' : 'AE2 电网功耗') : isEn ? 'AE2 Stored Types' : 'AE2 库存种数',
      value: formatCompactNumber(aePower !== undefined ? aePower : (aeTypes ?? 0)),
      unit: aePower !== undefined ? 'AE/t' : '',
      tone: 'cyan',
      sub: aePower !== undefined && aeTypes !== undefined ? `${formatCompactNumber(aeTypes)} ${isEn ? 'types' : '种物资'}` : undefined
    });
  }

  const activePlans = asOptionalNum(metrics.activePlans ?? metrics.openPlans ?? planner.active ?? planner.openCount ?? planner.total);
  const shortages = asOptionalNum(metrics.planShortages ?? planner.shortageTargets ?? planner.shortages);
  if (activePlans !== undefined) {
    items.push({
      key: 'plans',
      label: isEn ? 'Active Plans' : '进行中计划',
      value: String(Math.round(activePlans)),
      tone: shortages && shortages > 0 ? 'warn' : 'cyan',
      sub: shortages !== undefined ? `${Math.round(shortages)} ${isEn ? 'shortages' : '项缺口'}` : undefined
    });
  }

  const vehiclesOnline = asOptionalNum(metrics.vehiclesOnline ?? metrics.vehicleCount ?? vehicle.online ?? vehicle.total ?? vehicle.count);
  const vehiclesTotal = asOptionalNum(metrics.vehiclesTotal ?? vehicle.total);
  if (vehiclesOnline !== undefined) {
    items.push({
      key: 'vehicles',
      label: isEn ? 'Fleet Vehicles' : '载具编队',
      value: String(Math.round(vehiclesOnline)),
      unit: vehiclesTotal !== undefined && vehiclesTotal !== vehiclesOnline ? `/ ${Math.round(vehiclesTotal)}` : '',
      tone: 'ok'
    });
  }

  const sessions = asOptionalNum(metrics.onlineSessions ?? metrics.onlinePlayers ?? perf.onlineSessions ?? perf.onlinePlayers);
  if (sessions !== undefined && items.length < 8) {
    items.push({
      key: 'sessions',
      label: isEn ? 'Online Sessions' : '在线会话',
      value: String(Math.round(sessions)),
      tone: 'neutral'
    });
  }

  // Fallback generic scalar metrics if backend returned custom flat keys
  if (items.length === 0) {
    for (const [k, v] of Object.entries(metrics)) {
      if (items.length >= 6) break;
      if (typeof v === 'number' && Number.isFinite(v)) {
        items.push({ key: k, label: k, value: formatCompactNumber(v), tone: 'cyan' });
      } else if (typeof v === 'string' && v.trim() && v.length <= 24) {
        items.push({ key: k, label: k, value: v, tone: 'neutral' });
      }
    }
  }

  return items;
}

function renderInlineMarkdown(text: string): ComponentChildren[] {
  const tokens: ComponentChildren[] = [];
  const regex = /(`[^`]+`|\*\*[^*]+\*\*)/g;
  let lastIndex = 0;
  let match: RegExpExecArray | null;
  let keyIdx = 0;

  while ((match = regex.exec(text)) !== null) {
    if (match.index > lastIndex) {
      tokens.push(text.slice(lastIndex, match.index));
    }
    const seg = match[0];
    if (seg.startsWith('`') && seg.endsWith('`')) {
      tokens.push(
        <code
          key={`ic-${keyIdx++}`}
          style="background:#08101e;border:1px solid var(--border);border-radius:4px;padding:1px 5px;font-size:0.88rem;color:var(--cyan)"
        >
          {seg.slice(1, -1)}
        </code>
      );
    } else if (seg.startsWith('**') && seg.endsWith('**')) {
      tokens.push(
        <strong key={`ib-${keyIdx++}`} style="color:var(--text);font-weight:700">
          {seg.slice(2, -2)}
        </strong>
      );
    }
    lastIndex = regex.lastIndex;
  }
  if (lastIndex < text.length) {
    tokens.push(text.slice(lastIndex));
  }
  return tokens;
}

function MarkdownView({ text }: { text: string }): VNode {
  const lines = (text || '').replace(/\r\n/g, '\n').split('\n');
  const blocks: VNode[] = [];
  let i = 0;
  let bk = 0;

  while (i < lines.length) {
    const line = lines[i];

    // Fenced code block
    if (line.trim().startsWith('```')) {
      const codeLines: string[] = [];
      i++;
      while (i < lines.length && !lines[i].trim().startsWith('```')) {
        codeLines.push(lines[i]);
        i++;
      }
      if (i < lines.length) i++;
      blocks.push(
        <pre key={`b-${bk++}`} style="margin:6px 0;white-space:pre-wrap;word-break:break-word">
          {codeLines.join('\n')}
        </pre>
      );
      continue;
    }

    // Blank line
    if (!line.trim()) {
      i++;
      continue;
    }

    // Horizontal rule
    if (/^\s*[-*_]{3,}\s*$/.test(line)) {
      blocks.push(<hr key={`b-${bk++}`} style="border:none;border-top:1px solid var(--border);margin:8px 0" />);
      i++;
      continue;
    }

    // Headings
    const headingMatch = line.match(/^(#{1,3})\s+(.+)$/);
    if (headingMatch) {
      const level = headingMatch[1].length;
      const size = level === 1 ? '15.5px' : level === 2 ? '14.5px' : '13.5px';
      blocks.push(
        <div
          key={`b-${bk++}`}
          style={`font-size:${size};font-weight:700;color:var(--cyan);margin:8px 0 4px;line-height:1.4`}
        >
          {renderInlineMarkdown(headingMatch[2])}
        </div>
      );
      i++;
      continue;
    }

    // Unordered list
    if (/^\s*[-*•]\s+/.test(line)) {
      const listItems: string[] = [];
      while (i < lines.length && /^\s*[-*•]\s+/.test(lines[i])) {
        listItems.push(lines[i].replace(/^\s*[-*•]\s+/, ''));
        i++;
      }
      blocks.push(
        <ul key={`b-${bk++}`} style="margin:4px 0 6px;padding-left:18px;display:flex;flex-direction:column;gap:3px">
          {listItems.map((it, idx) => (
            <li key={idx} style="line-height:1.5">
              {renderInlineMarkdown(it)}
            </li>
          ))}
        </ul>
      );
      continue;
    }

    // Ordered list
    if (/^\s*\d+[.)]\s+/.test(line)) {
      const listItems: string[] = [];
      while (i < lines.length && /^\s*\d+[.)]\s+/.test(lines[i])) {
        listItems.push(lines[i].replace(/^\s*\d+[.)]\s+/, ''));
        i++;
      }
      blocks.push(
        <ol key={`b-${bk++}`} style="margin:4px 0 6px;padding-left:20px;display:flex;flex-direction:column;gap:3px">
          {listItems.map((it, idx) => (
            <li key={idx} style="line-height:1.5">
              {renderInlineMarkdown(it)}
            </li>
          ))}
        </ol>
      );
      continue;
    }

    // Blockquote
    if (line.trim().startsWith('>')) {
      const qLines: string[] = [];
      while (i < lines.length && lines[i].trim().startsWith('>')) {
        qLines.push(lines[i].replace(/^\s*>\s?/, ''));
        i++;
      }
      blocks.push(
        <div
          key={`b-${bk++}`}
          style="border-left:3px solid var(--cyan);padding:4px 10px;margin:5px 0;background:rgba(24,224,232,0.06);border-radius:0 6px 6px 0;color:var(--muted)"
        >
          {qLines.map((ql, qi) => (
            <div key={qi}>{renderInlineMarkdown(ql)}</div>
          ))}
        </div>
      );
      continue;
    }

    // Regular paragraph (group contiguous plain lines)
    const pLines: string[] = [];
    while (
      i < lines.length &&
      lines[i].trim() !== '' &&
      !lines[i].trim().startsWith('```') &&
      !lines[i].trim().startsWith('>') &&
      !/^(#{1,3})\s+/.test(lines[i]) &&
      !/^\s*[-*•]\s+/.test(lines[i]) &&
      !/^\s*\d+[.)]\s+/.test(lines[i]) &&
      !/^\s*[-*_]{3,}\s*$/.test(lines[i])
    ) {
      pLines.push(lines[i]);
      i++;
    }
    blocks.push(
      <div key={`b-${bk++}`} style="margin:4px 0;line-height:1.58;white-space:pre-wrap;word-break:break-word">
        {pLines.map((pl, pi) => (
          <div key={pi}>{renderInlineMarkdown(pl)}</div>
        ))}
      </div>
    );
  }

  return <div style="font-size:1rem">{blocks}</div>;
}

function TpsHealthGauge({ tps, mspt, isEn }: { tps: number; mspt?: number; isEn: boolean }) {
  const clamped = Math.max(0, Math.min(20, tps));
  const ratio = clamped / 20;
  const r = 34;
  const cx = 46;
  const cy = 44;
  const arcLen = Math.PI * r;
  const dashOffset = arcLen * (1 - ratio);
  const strokeColor = clamped >= 19 ? 'var(--green)' : clamped >= 16 ? 'var(--amber)' : 'var(--red)';

  return (
    <div style="display:flex;align-items:center;gap:12px;padding:8px 12px;background:#0a1220;border:1px solid var(--border);border-radius:9px">
      <svg width="92" height="54" viewBox="0 0 92 54" style="flex-shrink:0">
        <path
          d={`M ${cx - r} ${cy} A ${r} ${r} 0 0 1 ${cx + r} ${cy}`}
          fill="none"
          stroke="#193047"
          stroke-width="7"
          stroke-linecap="round"
        />
        <path
          d={`M ${cx - r} ${cy} A ${r} ${r} 0 0 1 ${cx + r} ${cy}`}
          fill="none"
          stroke={strokeColor}
          stroke-width="7"
          stroke-linecap="round"
          stroke-dasharray={`${arcLen}`}
          stroke-dashoffset={`${dashOffset}`}
        />
        <text
          x={cx}
          y={cy - 6}
          text-anchor="middle"
          fill="var(--text)"
          font-family="var(--mono)"
          font-size="14"
          font-weight="700"
        >
          {clamped.toFixed(1)}
        </text>
        <text x={cx} y={cy + 7} text-anchor="middle" fill="var(--muted)" font-size="9">
          TPS
        </text>
      </svg>
      <div>
        <div style="font-size:0.88rem;font-weight:700;color:var(--text)">
          {clamped >= 19
            ? isEn
              ? 'Server Tick Nominal'
              : '主线程运行平稳'
            : clamped >= 16
              ? isEn
                ? 'Moderate Tick Load'
                : '主线程存在轻微负载'
              : isEn
                ? 'Severe Tick Bottleneck'
                : '主线程出现明显卡顿'}
        </div>
        <div class="muted" style="font-size:0.85rem;margin-top:2px;font-family:var(--mono)">
          {mspt !== undefined ? `MSPT ${mspt.toFixed(2)} ms / 50.0 ms` : `${(ratio * 100).toFixed(0)}% tick budget`}
        </div>
      </div>
    </div>
  );
}

class PersonalLlmError extends Error {
  public readonly corsOrNetwork: boolean;
  constructor(message: string, corsOrNetwork = false) {
    super(message);
    this.name = 'PersonalLlmError';
    this.corsOrNetwork = corsOrNetwork;
  }
}

async function invokeBrowserDirectLlm(
  cfg: PersonalLlmConfig,
  systemPrompt: string,
  turns: Array<{ role: 'user' | 'assistant'; content: string }>,
  isEn: boolean
): Promise<{ reply: string; modelUsed: string }> {
  const urlCheck = validateLlmEndpointUrl(cfg.baseUrl);
  if (!urlCheck.ok) {
    throw new PersonalLlmError(isEn ? urlCheck.reasonEn : urlCheck.reasonZh, false);
  }
  const model = cfg.model.trim();
  if (!model) {
    throw new PersonalLlmError(isEn ? 'Please specify a model name.' : '请填写模型名称（Model）。', false);
  }
  const apiKey = cfg.apiKey.trim();
  if (!apiKey && !urlCheck.loopback) {
    throw new PersonalLlmError(
      isEn
        ? 'API Key is required for remote HTTPS endpoints (loopback Ollama/vLLM may omit it).'
        : '远程 HTTPS 接口需填写个人 API Key（仅本机回环地址可留空）。',
      false
    );
  }

  const base = cfg.baseUrl.trim().replace(/\/+$/, '');
  const controller = new AbortController();
  const timer = window.setTimeout(() => controller.abort(), 35000);

  let endpoint = base;
  let headers: Record<string, string> = { 'Content-Type': 'application/json' };
  let bodyObj: Record<string, unknown> = {};

  if (cfg.protocol === 'openai') {
    endpoint = base.endsWith('/chat/completions') ? base : `${base}/chat/completions`;
    if (apiKey) headers.Authorization = `Bearer ${apiKey}`;
    bodyObj = {
      model,
      temperature: 0.3,
      messages: [
        { role: 'system', content: systemPrompt },
        ...turns.map((t) => ({ role: t.role, content: t.content }))
      ]
    };
  } else if (cfg.protocol === 'gemini') {
    if (base.includes(':generateContent')) {
      endpoint = base;
    } else if (/\/v1(beta)?$/i.test(base)) {
      endpoint = `${base}/models/${encodeURIComponent(model)}:generateContent`;
    } else {
      endpoint = `${base}/v1beta/models/${encodeURIComponent(model)}:generateContent`;
    }
    if (apiKey) headers['x-goog-api-key'] = apiKey;
    bodyObj = {
      system_instruction: { parts: [{ text: systemPrompt }] },
      contents: turns.map((t) => ({
        role: t.role === 'assistant' ? 'model' : 'user',
        parts: [{ text: t.content }]
      })),
      generationConfig: { temperature: 0.3 }
    };
  } else {
    if (base.endsWith('/messages')) {
      endpoint = base;
    } else if (base.endsWith('/v1')) {
      endpoint = `${base}/messages`;
    } else {
      endpoint = `${base}/v1/messages`;
    }
    if (apiKey) headers['x-api-key'] = apiKey;
    headers['anthropic-version'] = '2023-06-01';
    headers['anthropic-dangerous-direct-browser-access'] = 'true';
    bodyObj = {
      model,
      max_tokens: 1536,
      system: systemPrompt,
      messages: turns.map((t) => ({ role: t.role, content: t.content }))
    };
  }

  let resp: Response;
  try {
    resp = await fetch(endpoint, {
      method: 'POST',
      headers,
      body: JSON.stringify(bodyObj),
      signal: controller.signal
    });
  } catch (err) {
    window.clearTimeout(timer);
    if ((err as Error).name === 'AbortError') {
      throw new PersonalLlmError(
        isEn ? 'Browser direct LLM request timed out (35s).' : '浏览器直连模型请求超时（35 秒）。',
        true
      );
    }
    throw new PersonalLlmError(
      isEn
        ? `Browser direct fetch failed (likely CORS blocked by provider or unreachable local endpoint): ${(err as Error).message}`
        : `浏览器直连请求失败（常见原因：模型商未开放浏览器 CORS 跨域，或本机端口不可达）：${(err as Error).message}`,
      true
    );
  } finally {
    window.clearTimeout(timer);
  }

  let data: Record<string, unknown> = {};
  let rawText = '';
  try {
    rawText = await resp.text();
    data = rawText ? asRec(JSON.parse(rawText)) : {};
  } catch {
    data = {};
  }

  if (!resp.ok) {
    const errRec = asRec(data.error);
    const detail = asStr(errRec.message ?? data.message ?? rawText.slice(0, 240), `HTTP ${resp.status}`);
    throw new PersonalLlmError(
      isEn ? `Provider returned HTTP ${resp.status}: ${detail}` : `上游模型返回 HTTP ${resp.status}：${detail}`,
      resp.status === 0
    );
  }

  let reply = '';
  if (cfg.protocol === 'openai') {
    const first = asRec(asArr(data.choices)[0]);
    const msg = asRec(first.message);
    if (typeof msg.content === 'string') {
      reply = msg.content;
    } else if (Array.isArray(msg.content)) {
      reply = msg.content
        .map((p) => asStr(asRec(p).text, ''))
        .filter(Boolean)
        .join('\n');
    }
  } else if (cfg.protocol === 'gemini') {
    const first = asRec(asArr(data.candidates)[0]);
    const content = asRec(first.content);
    reply = asArr(content.parts)
      .map((p) => asStr(asRec(p).text, ''))
      .filter(Boolean)
      .join('');
  } else {
    reply = asArr(data.content)
      .map((b) => {
        const br = asRec(b);
        return br.type === 'text' ? asStr(br.text, '') : '';
      })
      .filter(Boolean)
      .join('\n');
  }

  if (!reply.trim()) {
    throw new PersonalLlmError(
      isEn ? 'Provider returned an empty response body.' : '上游模型返回了空内容，请检查模型名称与接口协议。',
      false
    );
  }

  return { reply: reply.trim(), modelUsed: asStr(data.model, model) || model };
}

export default function AiAssistantPanel({
  hello,
  lang,
  browsingMode,
  selectedNetworkId,
  networks: propNetworks,
  onFocusInRts,
  onNavigate,
  onSelectNetwork
}: PanelProps) {
  const isEn = lang === 'en';
  const isGuest = hello?.user?.role === 'GUEST';
  const isOp = Boolean(hello?.user?.op || hello?.user?.role === 'OP');
  const canExecuteWrites = !isGuest && !browsingMode;

  const [activeTab, setActiveTab] = useState<AiTab>('chat');
  const [mode, setMode] = useState<AiMode>(() => loadPreferredMode() || 'server');

  // Network selector
  const [aeNetworks, setAeNetworks] = useState<AeNetOption[]>([]);
  const [bridgeId, setBridgeId] = useState<string>(selectedNetworkId || '');

  // Server config & OP editor state
  const [serverConfig, setServerConfig] = useState<AiServerConfig>({
    sharedEnabled: false,
    allowBrowserDirect: true,
    maxHistoryTurns: 20,
    systemPromptExtra: '',
    canEditShared: false,
    sharedConfiguredCount: 0,
    profiles: []
  });
  const [loadingConfig, setLoadingConfig] = useState(false);

  // OP Config form draft
  const [cfgSharedEnabled, setCfgSharedEnabled] = useState(false);
  const [cfgAllowBrowserDirect, setCfgAllowBrowserDirect] = useState(true);
  const [cfgMaxHistoryTurns, setCfgMaxHistoryTurns] = useState('20');
  const [cfgSystemPromptExtra, setCfgSystemPromptExtra] = useState('');
  const [cfgProfiles, setCfgProfiles] = useState<EditableAiProfile[]>([]);
  const [savingConfig, setSavingConfig] = useState(false);
  const [testingProfileId, setTestingProfileId] = useState<string | null>(null);
  const [profileTestResults, setProfileTestResults] = useState<Record<string, ProfileTestResult>>({});

  // Personal Browser Direct config
  const [personalCfg, setPersonalCfg] = useState<PersonalLlmConfig>(() => loadPersonalConfig());
  const [personalCfgOpen, setPersonalCfgOpen] = useState(false);
  const [showPersonalKey, setShowPersonalKey] = useState(false);

  // Chat workspace state
  const [messages, setMessages] = useState<ChatMessageItem[]>([]);
  const [orphanConfirmations, setOrphanConfirmations] = useState<ConfirmationPayload[]>([]);
  const [confirmStates, setConfirmStates] = useState<Record<string, ConfirmationResolution>>({});
  const [expandedTraceIds, setExpandedTraceIds] = useState<Record<string, boolean>>({});
  const [inputText, setInputText] = useState('');
  const [contextNote, setContextNote] = useState('');
  const [showContextNote, setShowContextNote] = useState(false);
  const [sending, setSending] = useState(false);
  const [clearingHistory, setClearingHistory] = useState(false);

  // Briefing tab state
  const [briefing, setBriefing] = useState<BriefingData | null>(null);
  const [loadingBriefing, setLoadingBriefing] = useState(false);

  // Notifications & errors
  const [notice, setNotice] = useState('');
  const [err, setErr] = useState('');
  const [nowMs, setNowMs] = useState(() => Date.now());

  const chatScrollRef = useRef<HTMLDivElement | null>(null);
  const inputRef = useRef<HTMLTextAreaElement | null>(null);
  const messagesRef = useRef<ChatMessageItem[]>(messages);
  messagesRef.current = messages;
  const bridgeIdRef = useRef(bridgeId);
  bridgeIdRef.current = bridgeId;
  const pendingDeepLinkRef = useRef<string | null>(null);
  const modeManualRef = useRef<boolean>(loadPreferredMode() !== null);

  const canSeeOpConfig = isOp || serverConfig.canEditShared;
  const canSaveOpConfig = canSeeOpConfig && !browsingMode;

  const writeDisabledReason = isGuest
    ? isEn
      ? 'Guest accounts are read-only and cannot execute write actions.'
      : '访客账号仅可只读浏览，无法确认执行写操作。'
    : browsingMode
      ? isEn
        ? 'Browsing Mode is active (read-only). Disable it in the top bar to execute actions.'
        : '当前处于只读浏览模式，请在顶栏关闭浏览模式后再确认执行。'
      : '';

  // Effective networks dropdown merging propNetworks and ext.ae.networks.list
  const networkOptions = useMemo(() => {
    const map = new Map<string, string>();
    for (const n of aeNetworks) {
      if (n.bridgeId) map.set(n.bridgeId, n.name || n.bridgeId);
    }
    for (const n of propNetworks || []) {
      if (n.networkId && !map.has(n.networkId)) {
        map.set(n.networkId, n.name || n.networkId);
      }
    }
    return Array.from(map.entries()).map(([id, name]) => ({ bridgeId: id, name }));
  }, [aeNetworks, propNetworks]);

  useEffect(() => {
    if (selectedNetworkId && selectedNetworkId !== bridgeId) {
      setBridgeId(selectedNetworkId);
    }
  }, [selectedNetworkId]);

  useEffect(() => {
    if (!bridgeId && networkOptions.length > 0) {
      setBridgeId(networkOptions[0].bridgeId);
    }
  }, [networkOptions, bridgeId]);

  // Countdown tick only when there is at least one pending confirmation
  const hasPendingConfirmation = useMemo(() => {
    const all: ConfirmationPayload[] = [...orphanConfirmations];
    for (const m of messages) {
      if (m.confirmation) all.push(m.confirmation);
    }
    return all.some((c) => {
      const st = confirmStates[c.confirmToken];
      if (st && (st.status === 'confirmed' || st.status === 'cancelled')) return false;
      return c.expiresAt > nowMs;
    });
  }, [messages, orphanConfirmations, confirmStates, nowMs]);

  useEffect(() => {
    if (!hasPendingConfirmation) return;
    const id = window.setInterval(() => setNowMs(Date.now()), 1000);
    return () => window.clearInterval(id);
  }, [hasPendingConfirmation]);

  // Auto-scroll chat feed when messages update
  useEffect(() => {
    if (activeTab !== 'chat') return;
    const el = chatScrollRef.current;
    if (el) {
      el.scrollTop = el.scrollHeight;
    }
  }, [messages.length, sending, activeTab]);

  function applyConfigToDraft(cfg: AiServerConfig) {
    setCfgSharedEnabled(cfg.sharedEnabled);
    setCfgAllowBrowserDirect(cfg.allowBrowserDirect);
    setCfgMaxHistoryTurns(String(cfg.maxHistoryTurns));
    setCfgSystemPromptExtra(cfg.systemPromptExtra);
    setCfgProfiles(toEditableProfiles(cfg.profiles));
  }

  async function loadNetworks(): Promise<string> {
    try {
      const res = await socket.request('ext.ae.networks.list', {}, 6000);
      const p = asRec(res.payload);
      const list: AeNetOption[] = asArr(p.networks)
        .map((n) => {
          const r = asRec(n);
          return { bridgeId: asStr(r.bridgeId), name: asStr(r.name, asStr(r.bridgeId)) };
        })
        .filter((n) => n.bridgeId);
      setAeNetworks(list);
      if (list.length > 0) {
        const picked =
          selectedNetworkId && list.some((n) => n.bridgeId === selectedNetworkId)
            ? selectedNetworkId
            : bridgeIdRef.current && list.some((n) => n.bridgeId === bridgeIdRef.current)
              ? bridgeIdRef.current
              : list[0].bridgeId;
        bridgeIdRef.current = picked;
        setBridgeId(picked);
        return picked;
      }
    } catch {
      // AE extension optional
    }
    return bridgeIdRef.current;
  }

  async function loadConfig(): Promise<AiServerConfig | null> {
    setLoadingConfig(true);
    try {
      const res = await socket.request('ext.ai.config.get', { payload: {} }, 8000);
      const parsed = parseAiConfig(res.payload);
      setServerConfig(parsed);
      applyConfigToDraft(parsed);

      setMode((cur) => {
        if (!modeManualRef.current) {
          return parsed.sharedEnabled && parsed.sharedConfiguredCount > 0 ? 'server' : 'local';
        }
        if (cur === 'personal' && !parsed.allowBrowserDirect) {
          return parsed.sharedEnabled && parsed.sharedConfiguredCount > 0 ? 'server' : 'local';
        }
        return cur;
      });
      return parsed;
    } catch (e) {
      setErr((e as Error).message);
      return null;
    } finally {
      setLoadingConfig(false);
    }
  }

  async function loadHistory() {
    try {
      const res = await socket.request('ext.ai.history.list', { payload: {} }, 8000);
      const p = asRec(res.payload);
      const parsedHist = parseHistoryEntries(p.history ?? p.messages);
      const attachedTokens = new Set<string>();
      for (const m of parsedHist) {
        if (m.confirmation) attachedTokens.add(m.confirmation.confirmToken);
      }
      const orphans = asArr(p.pendingConfirmations)
        .map((c) => parseConfirmation(c))
        .filter((c): c is ConfirmationPayload => Boolean(c && !attachedTokens.has(c.confirmToken)));

      if (parsedHist.length > 0) {
        setMessages((prev) => (prev.length === 0 ? parsedHist : prev));
      }
      setOrphanConfirmations(orphans);
    } catch {
      // history optional on startup
    }
  }

  async function fetchBriefing(insertIntoChat = false): Promise<BriefingData | null> {
    setLoadingBriefing(true);
    setErr('');
    try {
      const res = await socket.request(
        'ext.ai.briefing',
        {
          payload: {
            lang: isEn ? 'en' : 'zh',
            bridgeId: bridgeIdRef.current || ''
          }
        },
        15000
      );
      const data = parseBriefing(res.payload);
      setBriefing(data);
      if (insertIntoChat) {
        setMessages((prev) => [
          ...prev,
          {
            id: makeUid('brief'),
            role: 'briefing',
            content: data.summaryMarkdown || (isEn ? 'Base operational briefing generated.' : '已生成基地实时运维简报。'),
            ts: data.generatedAt || Date.now(),
            providerUsed: 'griddeck-telemetry',
            modelUsed: 'ext.ai.briefing',
            toolTrace: ['perfVitals', 'gt.power.query.v1', 'ae.power.query.v1', 'ae.storage.query.v1', 'planner.manage.v1', 'vehicle.fleet.v1'],
            focusTargets: data.focusTargets,
            briefing: data
          }
        ]);
      }
      return data;
    } catch (e) {
      setErr((e as Error).message);
      return null;
    } finally {
      setLoadingBriefing(false);
    }
  }

  async function submitChatPrompt(rawText: string, overrideMode?: AiMode) {
    const trimmed = rawText.trim();
    if (!trimmed || sending) return;

    const targetMode = overrideMode ?? mode;
    setActiveTab('chat');
    setErr('');
    setNotice('');
    setInputText('');

    const userMsg: ChatMessageItem = {
      id: makeUid('u'),
      role: 'user',
      content: trimmed,
      ts: Date.now()
    };
    const priorMessages = messagesRef.current;
    setMessages((prev) => [...prev, userMsg]);
    setSending(true);

    if (targetMode === 'personal') {
      try {
        if (!serverConfig.allowBrowserDirect) {
          throw new PersonalLlmError(
            isEn
              ? 'Server OP has disabled Browser Personal Direct mode. Switch to Server Shared AI or Offline Lexicon.'
              : '服务器管理员已关闭「浏览器个人直连」模式，请切换至服务端共享 AI 或离线工业词典。',
            false
          );
        }

        const trace: string[] = [];
        let liveBriefing: BriefingData | null = null;
        try {
          const bRes = await socket.request(
            'ext.ai.briefing',
            { payload: { lang: isEn ? 'en' : 'zh', bridgeId: bridgeIdRef.current || '' } },
            12000
          );
          liveBriefing = parseBriefing(bRes.payload);
          setBriefing(liveBriefing);
          trace.push('ext.ai.briefing (live telemetry)');
        } catch {
          trace.push('ext.ai.briefing (unavailable)');
        }

        const briefingSnippet = liveBriefing
          ? `\n\n[Live GTNH 2.9.0 Base Briefing]\n${liveBriefing.summaryMarkdown.slice(0, 2600)}\nMetrics: ${JSON.stringify(liveBriefing.metrics).slice(0, 1200)}`
          : '';
        const extraSys = serverConfig.systemPromptExtra.trim() ? `\n\n[Server Instructions]\n${serverConfig.systemPromptExtra.trim()}` : '';
        const noteSnippet = contextNote.trim() ? `\n\n[User Context Note]\n${contextNote.trim()}` : '';

        const systemPrompt =
          (isEn
            ? 'You are GridDeck AI Base Commander for strictly vanilla GTNH 2.9.0 (GregTech 5 Unofficial, AE2, LSC, EBF, Vehicles, Production Planner). Respond concisely and accurately using the live base telemetry below. Never mention non-vanilla extra mods. Note: Write actions (AE crafting/withdrawal, planner edits, vehicle dispatch) require Server Shared or Offline Lexicon mode confirmation.'
            : '你是 GridDeck AI 工业指挥官，服务于纯原版 GTNH 2.9.0 基地（GT5U、AE2、LSC、EBF、载具编队、生产计划器）。请结合下方基地实时简报给出简洁、精准的中文工程建议，不要提及非 GTNH 原版模组。注意：涉及 AE 下单、取货、修改计划或载具调度等写操作时，可提醒用户切换至「服务端共享 AI」或「离线工业词典」走服务端二次确认执行。') +
          extraSys +
          briefingSnippet +
          noteSnippet;

        const recentTurns: Array<{ role: 'user' | 'assistant'; content: string }> = priorMessages
          .filter((m) => (m.role === 'user' || m.role === 'assistant') && !m.isError && m.content.trim())
          .slice(-8)
          .map((m) => ({
            role: m.role === 'user' ? 'user' : 'assistant',
            content: m.content.slice(0, 1600)
          }));
        recentTurns.push({ role: 'user', content: trimmed });

        trace.push(`browser-direct:${personalCfg.protocol}`);
        const llmRes = await invokeBrowserDirectLlm(personalCfg, systemPrompt, recentTurns, isEn);

        setMessages((prev) => [
          ...prev,
          {
            id: makeUid('a'),
            role: 'assistant',
            content: llmRes.reply,
            ts: Date.now(),
            providerUsed: `browser-direct (${personalCfg.protocol})`,
            modelUsed: llmRes.modelUsed,
            usedFallback: false,
            toolTrace: trace,
            focusTargets: liveBriefing?.focusTargets?.length ? liveBriefing.focusTargets : undefined
          }
        ]);
      } catch (ex) {
        const isCors = ex instanceof PersonalLlmError ? ex.corsOrNetwork : false;
        setMessages((prev) => [
          ...prev,
          {
            id: makeUid('err'),
            role: 'assistant',
            content: (ex as Error).message,
            ts: Date.now(),
            providerUsed: 'browser-direct',
            modelUsed: personalCfg.model || personalCfg.protocol,
            isError: true,
            corsHint: isCors
          }
        ]);
      } finally {
        setSending(false);
      }
      return;
    }

    // Server Shared or Local Offline Lexicon -> ext.ai.chat
    try {
      const payload: Record<string, unknown> = {
        message: trimmed,
        mode: targetMode === 'local' ? 'local' : 'server',
        lang: isEn ? 'en' : 'zh',
        bridgeId: bridgeIdRef.current || ''
      };
      if (contextNote.trim()) {
        payload.contextNote = contextNote.trim();
      }
      const res = await socket.request('ext.ai.chat', { payload }, 45000);
      const p = asRec(res.payload);
      const replyRaw = p.reply ?? p.text ?? (typeof p.message === 'string' ? p.message : asRec(p.message).text);
      const reply = asStr(replyRaw, '').trim() || (isEn ? '(Empty reply)' : '（服务端返回空内容）');
      const providerUsed = asStr(p.providerUsed, targetMode === 'local' ? 'local-lexicon' : 'server');
      const modelUsed = asStr(p.modelUsed, '');
      const usedFallback = asBool(p.usedFallback, false);
      const toolTrace = asArr(p.toolTrace)
        .map((x) => asStr(x, '').trim())
        .filter(Boolean);
      const focusTargets = parseFocusTargets(p.focusTargets);
      const confirmation = parseConfirmation(p.confirmation);

      setMessages((prev) => [
        ...prev,
        {
          id: makeUid('a'),
          role: 'assistant',
          content: reply,
          ts: Date.now(),
          providerUsed,
          modelUsed: modelUsed || undefined,
          usedFallback,
          toolTrace: toolTrace.length > 0 ? toolTrace : undefined,
          focusTargets: focusTargets.length > 0 ? focusTargets : undefined,
          confirmation
        }
      ]);
    } catch (ex) {
      setMessages((prev) => [
        ...prev,
        {
          id: makeUid('err'),
          role: 'assistant',
          content: (ex as Error).message,
          ts: Date.now(),
          providerUsed: targetMode,
          isError: true
        }
      ]);
    } finally {
      setSending(false);
    }
  }

  // Initial mount: read sessionStorage deep-link, load config + history + networks
  useEffect(() => {
    let alive = true;
    try {
      const queued = sessionStorage.getItem(SESSION_PROMPT_KEY);
      if (queued && queued.trim()) {
        sessionStorage.removeItem(SESSION_PROMPT_KEY);
        pendingDeepLinkRef.current = queued.trim();
      }
    } catch {
      // ignore storage errors
    }

    (async () => {
      const [cfg] = await Promise.all([loadConfig(), loadHistory(), loadNetworks()]);
      if (!alive) return;
      if (pendingDeepLinkRef.current) {
        const prompt = pendingDeepLinkRef.current;
        pendingDeepLinkRef.current = null;
        const autoMode: AiMode = cfg && cfg.sharedEnabled && cfg.sharedConfiguredCount > 0 ? 'server' : 'local';
        void submitChatPrompt(prompt, autoMode);
      }
    })();

    const offStatus = socket.onStatus((st) => {
      if (st === 'open' && alive) {
        void loadConfig();
        void loadNetworks();
      }
    });

    return () => {
      alive = false;
      offStatus();
    };
  }, []);

  async function handleConfirmAction(conf: ConfirmationPayload) {
    if (!canExecuteWrites) return;
    if (conf.expiresAt <= Date.now()) {
      setErr(isEn ? 'Confirmation token has expired. Please re-issue the command.' : '确认令牌已过期，请重新向 AI 发起该指令。');
      return;
    }
    setConfirmStates((prev) => ({
      ...prev,
      [conf.confirmToken]: { status: 'executing' }
    }));
    setErr('');
    try {
      const res = await socket.request('ext.ai.confirm', { payload: { confirmToken: conf.confirmToken } }, 15000);
      const p = asRec(res.payload);
      const ok = asBool(p.ok, true);
      const resultMessage = asStr(
        p.resultMessage ?? p.message,
        ok ? (isEn ? 'Action executed successfully.' : '操作已确认并执行成功。') : isEn ? 'Action failed.' : '操作执行失败。'
      );
      const details = asRec(p.details);
      const detailTargets = parseFocusTargets(details.focusTargets ?? p.focusTargets);
      setConfirmStates((prev) => ({
        ...prev,
        [conf.confirmToken]: {
          status: ok ? 'confirmed' : 'error',
          resultMessage,
          details: Object.keys(details).length > 0 ? details : undefined,
          focusTargets: detailTargets.length > 0 ? detailTargets : undefined
        }
      }));
      setOrphanConfirmations((prev) => prev.filter((x) => x.confirmToken !== conf.confirmToken));
    } catch (ex) {
      setConfirmStates((prev) => ({
        ...prev,
        [conf.confirmToken]: {
          status: 'error',
          resultMessage: (ex as Error).message
        }
      }));
    }
  }

  async function handleCancelAction(conf: ConfirmationPayload) {
    setConfirmStates((prev) => ({
      ...prev,
      [conf.confirmToken]: { status: 'executing' }
    }));
    setErr('');
    try {
      await socket.request('ext.ai.cancel', { payload: { confirmToken: conf.confirmToken } }, 8000);
      setConfirmStates((prev) => ({
        ...prev,
        [conf.confirmToken]: {
          status: 'cancelled',
          resultMessage: isEn ? 'Action cancelled by user.' : '已取消该操作，未对基地执行任何写入。'
        }
      }));
      setOrphanConfirmations((prev) => prev.filter((x) => x.confirmToken !== conf.confirmToken));
    } catch (ex) {
      setConfirmStates((prev) => ({
        ...prev,
        [conf.confirmToken]: {
          status: 'error',
          resultMessage: (ex as Error).message
        }
      }));
    }
  }

  async function handleClearHistory() {
    if (clearingHistory) return;
    setClearingHistory(true);
    setErr('');
    try {
      await socket.request('ext.ai.history.clear', { payload: {} }, 8000);
      setMessages([]);
      setOrphanConfirmations([]);
      setConfirmStates({});
      setNotice(isEn ? 'Conversation history cleared.' : '已清空 AI 对话历史与待确认队列。');
    } catch (ex) {
      setErr((ex as Error).message);
    } finally {
      setClearingHistory(false);
    }
  }

  function handleSwitchMode(next: AiMode) {
    if (next === 'personal' && !serverConfig.allowBrowserDirect) {
      setErr(
        isEn
          ? 'Browser Personal Direct mode is currently disabled by server OP.'
          : '服务器管理员当前未启用「浏览器个人直连」模式。'
      );
      return;
    }
    modeManualRef.current = true;
    setMode(next);
    savePreferredMode(next);
    setErr('');
    if (next === 'personal') {
      const check = validateLlmEndpointUrl(personalCfg.baseUrl);
      if (!check.ok || (!personalCfg.apiKey.trim() && !check.loopback)) {
        setPersonalCfgOpen(true);
      }
    }
  }

  function updatePersonalCfg(patch: Partial<PersonalLlmConfig>) {
    setPersonalCfg((prev) => {
      const next = { ...prev, ...patch };
      savePersonalConfig(next);
      return next;
    });
  }

  function handlePersonalProtocolChange(nextProto: LlmProtocol) {
    const def = PROTOCOL_DEFAULTS[nextProto];
    const oldDef = PROTOCOL_DEFAULTS[personalCfg.protocol];
    const nextBase = !personalCfg.baseUrl.trim() || personalCfg.baseUrl.trim() === oldDef.baseUrl ? def.baseUrl : personalCfg.baseUrl;
    const nextModel = !personalCfg.model.trim() || personalCfg.model.trim() === oldDef.model ? def.model : personalCfg.model;
    updatePersonalCfg({ protocol: nextProto, baseUrl: nextBase, model: nextModel });
  }

  // OP Profile Editor actions
  function handleAddProfile() {
    if (cfgProfiles.length >= MAX_SERVER_PROFILES) return;
    const nextPriority = cfgProfiles.reduce((max, p) => Math.max(max, p.priority), 0) + 1;
    setCfgProfiles((prev) => [
      ...prev,
      {
        localKey: makeUid('newprof'),
        id: '',
        name: isEn ? `Provider #${prev.length + 1}` : `模型节点 #${prev.length + 1}`,
        protocol: 'openai',
        baseUrl: PROTOCOL_DEFAULTS.openai.baseUrl,
        model: PROTOCOL_DEFAULTS.openai.model,
        enabled: true,
        priority: nextPriority,
        timeoutSec: 35,
        apiKeyConfigured: false,
        apiKeyMasked: '',
        apiKeyInput: '',
        clearApiKey: false,
        isNew: true
      }
    ]);
  }

  function updateDraftProfile(localKey: string, patch: Partial<EditableAiProfile>) {
    setCfgProfiles((prev) => prev.map((p) => (p.localKey === localKey ? { ...p, ...patch } : p)));
  }

  function handleProfileProtocolChange(prof: EditableAiProfile, nextProto: LlmProtocol) {
    const oldDef = PROTOCOL_DEFAULTS[prof.protocol];
    const newDef = PROTOCOL_DEFAULTS[nextProto];
    updateDraftProfile(prof.localKey, {
      protocol: nextProto,
      baseUrl: !prof.baseUrl.trim() || prof.baseUrl.trim() === oldDef.baseUrl ? newDef.baseUrl : prof.baseUrl,
      model: !prof.model.trim() || prof.model.trim() === oldDef.model ? newDef.model : prof.model
    });
  }

  function handleRemoveProfile(localKey: string) {
    setCfgProfiles((prev) => prev.filter((p) => p.localKey !== localKey));
  }

  function handleMoveProfile(index: number, delta: -1 | 1) {
    setCfgProfiles((prev) => {
      const target = index + delta;
      if (target < 0 || target >= prev.length) return prev;
      const copy = [...prev];
      const [moved] = copy.splice(index, 1);
      copy.splice(target, 0, moved);
      return copy.map((p, idx) => ({ ...p, priority: idx + 1 }));
    });
  }

  async function handleSaveServerConfig(e: Event) {
    e.preventDefault();
    if (!canSaveOpConfig || savingConfig) return;

    // Validate profile URLs before sending
    for (const p of cfgProfiles) {
      if (!p.name.trim()) {
        setErr(isEn ? 'Every model profile must have a name.' : '每个模型配置项都必须填写名称。');
        return;
      }
      if (!p.model.trim()) {
        setErr(isEn ? `Profile "${p.name}" is missing a model name.` : `配置「${p.name}」缺少模型名称。`);
        return;
      }
      if (p.baseUrl.trim()) {
        const check = validateLlmEndpointUrl(p.baseUrl);
        if (!check.ok) {
          setErr(`${p.name}: ${isEn ? check.reasonEn : check.reasonZh}`);
          return;
        }
      }
    }

    const turns = Math.max(2, Math.min(100, Math.round(Number(cfgMaxHistoryTurns) || 20)));
    setSavingConfig(true);
    setErr('');
    setNotice('');
    try {
      const res = await socket.request(
        'ext.ai.config.save',
        {
          payload: {
            sharedEnabled: cfgSharedEnabled,
            allowBrowserDirect: cfgAllowBrowserDirect,
            maxHistoryTurns: turns,
            systemPromptExtra: cfgSystemPromptExtra.trim(),
            profiles: cfgProfiles.slice(0, MAX_SERVER_PROFILES).map((p, idx) => {
              const entry: Record<string, unknown> = {
                name: p.name.trim(),
                protocol: p.protocol,
                baseUrl: p.baseUrl.trim() || PROTOCOL_DEFAULTS[p.protocol].baseUrl,
                model: p.model.trim(),
                enabled: p.enabled,
                priority: Math.max(1, Math.round(p.priority || idx + 1)),
                timeoutSec: Math.max(5, Math.min(120, Math.round(p.timeoutSec || 35)))
              };
              if (p.id && !p.isNew) entry.id = p.id;
              if (p.clearApiKey) {
                entry.clearApiKey = true;
              } else if (p.apiKeyInput.trim()) {
                entry.apiKey = p.apiKeyInput.trim();
              }
              return entry;
            })
          }
        },
        12000
      );
      const updated = parseAiConfig(res.payload);
      setServerConfig(updated);
      applyConfigToDraft(updated);
      setNotice(
        isEn
          ? 'Shared AI configuration saved (API keys encrypted in AES-256-GCM SecretVault).'
          : '服务端共享 AI 配置已保存（密钥已加密写入 AES-256-GCM SecretVault）。'
      );
    } catch (ex) {
      setErr((ex as Error).message);
    } finally {
      setSavingConfig(false);
    }
  }

  async function handleTestProfile(prof: EditableAiProfile) {
    if (!canSaveOpConfig || testingProfileId || !prof.id || prof.isNew) return;
    setTestingProfileId(prof.id);
    setErr('');
    try {
      const res = await socket.request('ext.ai.profile.test', { payload: { profileId: prof.id } }, 45000);
      const p = asRec(res.payload);
      const result: ProfileTestResult = {
        ok: asBool(p.ok, false),
        profileId: asStr(p.profileId, prof.id),
        protocol: asStr(p.protocol, prof.protocol),
        model: asStr(p.model, prof.model),
        latencyMs: Math.max(0, Math.round(asNum(p.latencyMs, 0))),
        message: asStr(p.message, '')
      };
      setProfileTestResults((prev) => ({ ...prev, [prof.id]: result }));
    } catch (ex) {
      setProfileTestResults((prev) => ({
        ...prev,
        [prof.id]: {
          ok: false,
          profileId: prof.id,
          protocol: prof.protocol,
          model: prof.model,
          latencyMs: 0,
          message: (ex as Error).message
        }
      }));
    } finally {
      setTestingProfileId(null);
    }
  }

  function handleFocusTarget(t: FocusTarget) {
    if (onFocusInRts) {
      onFocusInRts({ dim: t.dim, x: t.x, y: t.y, z: t.z, label: t.label });
    } else {
      onNavigate?.('rts');
    }
  }

  function handlePrefillPlanPrompt() {
    setActiveTab('chat');
    setInputText(
      isEn
        ? 'Create a production plan: Build IV chemical processing line, priority high, notes: check EBF and AE stock'
        : '新建生产计划：搭建 IV 阶段化工与装配产线，高优先级，备注：检查 EBF 功耗与 AE 库存缺口'
    );
    window.setTimeout(() => inputRef.current?.focus(), 20);
  }

  function handleComposerKeyDown(e: KeyboardEvent) {
    if (e.key === 'Enter' && !e.shiftKey && !e.isComposing) {
      e.preventDefault();
      void submitChatPrompt(inputText);
    }
  }

  const activeModeMeta = useMemo(() => {
    if (mode === 'server') {
      const ready = serverConfig.sharedEnabled && serverConfig.sharedConfiguredCount > 0;
      return {
        label: isEn ? 'Server Shared AI' : '服务端共享 AI',
        pillCls: ready ? 'pill-ok' : 'pill-warn',
        sub: ready
          ? isEn
            ? `${serverConfig.sharedConfiguredCount} failover profile(s) active`
            : `已就绪 ${serverConfig.sharedConfiguredCount} 个共享模型节点`
          : isEn
            ? 'No shared cloud key — auto local lexicon fallback'
            : '未配置共享云端密钥，将自动无缝回退离线工业词典'
      };
    }
    if (mode === 'personal') {
      const check = validateLlmEndpointUrl(personalCfg.baseUrl);
      const ready = check.ok && (Boolean(personalCfg.apiKey.trim()) || check.loopback) && Boolean(personalCfg.model.trim());
      return {
        label: isEn ? 'Browser Personal Direct' : '浏览器个人直连',
        pillCls: ready ? 'pill-ok' : 'pill-warn',
        sub: ready
          ? `${personalCfg.protocol} · ${personalCfg.model}`
          : isEn
            ? 'Configure personal endpoint & key in browser localStorage'
            : '请先在浏览器本地配置个人 Endpoint 与密钥'
      };
    }
    return {
      label: isEn ? 'Offline Industrial Lexicon' : '离线工业词典',
      pillCls: 'pill-ok',
      sub: isEn ? 'Zero-key deterministic GTNH 2.9.0 tools' : '零密钥本地 GTNH 2.9.0 工业词典与工具编排'
    };
  }, [mode, serverConfig, personalCfg, isEn]);

  function renderFocusTargets(targets?: FocusTarget[]) {
    if (!targets || targets.length === 0) return null;
    return (
      <div class="row" style="gap:6px;margin-top:8px;flex-wrap:wrap">
        {targets.map((t, idx) => (
          <button
            key={`${t.dim}-${t.x}-${t.y}-${t.z}-${idx}`}
            type="button"
            class="btn btn-xs"
            style="border-color:rgba(24,224,232,0.5);color:var(--cyan);background:rgba(24,224,232,0.09);font-family:var(--mono)"
            title={isEn ? 'Focus this coordinate in 3D RTS Sandbox' : '在 3D 指挥沙盘中定位此坐标'}
            onClick={() => handleFocusTarget(t)}
          >
            🎯 {isEn ? '3D Focus' : '3D 定位'} · {t.label} ({t.x}, {t.y}, {t.z}
            {t.dim !== 0 ? (isEn ? `, Dim ${t.dim}` : `, 维度 ${t.dim}`) : ''})
          </button>
        ))}
      </div>
    );
  }

  function renderConfirmationCard(conf: ConfirmationPayload) {
    const res = confirmStates[conf.confirmToken];
    const remainingMs = conf.expiresAt - nowMs;
    const isExpired = (!res || res.status === 'error') && remainingMs <= 0;
    const isExecuting = res?.status === 'executing';
    const isResolved = res?.status === 'confirmed' || res?.status === 'cancelled';

    const borderColor =
      res?.status === 'confirmed'
        ? 'rgba(34,211,155,0.55)'
        : res?.status === 'cancelled'
          ? 'var(--border)'
          : res?.status === 'error' || isExpired
            ? 'rgba(248,113,113,0.55)'
            : 'rgba(245,185,66,0.68)';

    const bgColor =
      res?.status === 'confirmed'
        ? 'rgba(34,211,155,0.08)'
        : res?.status === 'cancelled'
          ? 'rgba(15,23,42,0.6)'
          : 'linear-gradient(135deg, rgba(245,185,66,0.11), rgba(24,224,232,0.07))';

    return (
      <div
        key={conf.confirmToken}
        style={`margin-top:10px;border:1px solid ${borderColor};background:${bgColor};border-radius:10px;padding:12px 14px`}
      >
        <div class="row" style="justify-content:space-between;gap:8px;margin-bottom:6px">
          <div class="row" style="gap:6px">
            <span class={`badge ${res?.status === 'confirmed' ? 'b-ok' : res?.status === 'cancelled' ? '' : 'b-warn'}`}>
              {actionTypeLabel(conf.actionType, isEn)}
            </span>
            <strong style="font-size:1rem;color:var(--text)">{conf.title}</strong>
          </div>
          <div>
            {res?.status === 'confirmed' ? (
              <span class="gd-pill pill-ok">{isEn ? 'EXECUTED' : '已执行'}</span>
            ) : res?.status === 'cancelled' ? (
              <span class="badge">{isEn ? 'CANCELLED' : '已取消'}</span>
            ) : isExpired ? (
              <span class="gd-pill pill-err">{isEn ? 'EXPIRED' : '已过期'}</span>
            ) : (
              <span class="gd-pill pill-warn">
                {isEn ? `Expires ${formatCountdown(remainingMs)}` : `剩余 ${formatCountdown(remainingMs)}`}
              </span>
            )}
          </div>
        </div>

        {conf.summary && <div style="font-size:0.95rem;color:var(--text);margin-bottom:6px;line-height:1.5">{conf.summary}</div>}

        {conf.items.length > 0 && (
          <ul style="margin:4px 0 8px;padding-left:18px;font-size:0.92rem;color:var(--text);display:flex;flex-direction:column;gap:3px">
            {conf.items.map((it, idx) => (
              <li key={idx} style="font-family:var(--mono)">
                {isEn ? it : it.replace(/, DIM (-?\d+)/g, ', 维度 $1')}
              </li>
            ))}
          </ul>
        )}

        {res?.resultMessage && (
          <div
            style={`margin-top:8px;padding:7px 10px;border-radius:7px;font-size:0.92rem;border:1px solid ${
              res.status === 'confirmed'
                ? 'rgba(34,211,155,0.4)'
                : res.status === 'error'
                  ? 'rgba(248,113,113,0.45)'
                  : 'var(--border)'
            };background:#09111d;color:${
              res.status === 'confirmed' ? 'var(--green)' : res.status === 'error' ? 'var(--red)' : 'var(--muted)'
            }`}
          >
            {res.resultMessage}
            {renderFocusTargets(res.focusTargets)}
          </div>
        )}

        {!isResolved && (
          <div class="row" style="justify-content:space-between;margin-top:10px;gap:8px">
            <span class="muted" style="font-size:0.85rem">
              {!canExecuteWrites
                ? writeDisabledReason
                : isExpired
                  ? isEn
                    ? 'Token expired — ask AI to generate a new confirmation.'
                    : '该确认卡已超过 5 分钟有效期，请重新发起指令。'
                  : isEn
                    ? 'Server-enforced 2-step confirmation: nothing writes until confirmed.'
                    : '服务端强制二次确认机制：点击确认前不会对 AE / 计划 / 载具执行写入。'}
            </span>
            <div class="row" style="gap:6px">
              <button
                type="button"
                class="btn btn-xs"
                disabled={!canExecuteWrites || isExecuting || isExpired}
                title={!canExecuteWrites ? writeDisabledReason : undefined}
                onClick={() => void handleCancelAction(conf)}
              >
                ✕ {isEn ? 'Cancel' : '取消'}
              </button>
              <button
                type="button"
                class="btn btn-xs primary"
                disabled={!canExecuteWrites || isExecuting || isExpired}
                title={!canExecuteWrites ? writeDisabledReason : undefined}
                onClick={() => void handleConfirmAction(conf)}
              >
                {isExecuting
                  ? isEn
                    ? 'Executing…'
                    : '执行中…'
                  : isEn
                    ? '✅ Confirm & Execute'
                    : '✅ 确认执行'}
              </button>
            </div>
          </div>
        )}
      </div>
    );
  }

  function renderBriefingMetricsCard(b: BriefingData) {
    const kpis = extractBriefingKpis(b.metrics, isEn);
    const perf = asRec(b.metrics.perf ?? b.metrics.vitals ?? b.metrics.server);
    const tps = asOptionalNum(b.metrics.tps ?? perf.tps ?? b.metrics.serverTps);
    const mspt = asOptionalNum(b.metrics.mspt ?? perf.mspt ?? b.metrics.serverMspt);

    return (
      <div style="display:flex;flex-direction:column;gap:10px;margin-bottom:8px">
        {tps !== undefined && <TpsHealthGauge tps={tps} mspt={mspt} isEn={isEn} />}
        {kpis.length > 0 && (
          <div class="gd-kpi-grid gd-kpi-4">
            {kpis.map((k) => (
              <div key={k.key} class="gd-kpi-mini">
                <div class="gd-kpi-label">{k.label}</div>
                <div
                  class={`gd-kpi-val ${
                    k.tone === 'ok' ? 'c-ok' : k.tone === 'warn' ? 'c-warn' : k.tone === 'err' ? 'c-err' : k.tone === 'cyan' ? 'c-cyan' : ''
                  }`}
                >
                  {k.value}
                  {k.unit && <span class="gd-kpi-unit">{k.unit}</span>}
                </div>
                {k.sub && (
                  <div class="muted" style="font-size:0.85rem;margin-top:2px;font-family:var(--mono)">
                    {k.sub}
                  </div>
                )}
              </div>
            ))}
          </div>
        )}
      </div>
    );
  }

  const personalUrlValidation = useMemo(() => validateLlmEndpointUrl(personalCfg.baseUrl), [personalCfg.baseUrl]);

  return (
    <div>
      {/* Top Banner */}
      <div class="gd-page-banner">
        <div>
          <div class="gd-page-title">
            <span class="gd-live-dot" />
            <Icon name="ai" size={18} />
            <span>{isEn ? 'GridDeck AI Base Commander' : 'GridDeck AI 工业指挥官'}</span>
            <span class={`gd-pill ${activeModeMeta.pillCls}`} style="font-size:0.85rem">
              {activeModeMeta.label}
            </span>
          </div>
          <div class="muted" style="font-size:0.92rem">
            {activeModeMeta.sub}
            {' · '}
            {isEn
              ? 'Vanilla GTNH 2.9.0 live telemetry, 3D RTS focus & confirmed industrial tool execution.'
              : '纯原版 GTNH 2.9.0 实时态势简报、3D 沙盘定位与服务端确认制全栈指令编排。'}
          </div>
        </div>

        <div class="row" style="gap:6px">
          {networkOptions.length > 0 && (
            <select
              class="gd-net-select"
              value={bridgeId}
              title={isEn ? 'Target AE2 Network for AI queries & crafting' : 'AI 查询与操作绑定的目标 AE2 网络'}
              onChange={(e) => {
                const v = (e.target as HTMLSelectElement).value;
                setBridgeId(v);
                onSelectNetwork?.(v);
              }}
            >
              {networkOptions.map((n) => (
                <option key={n.bridgeId} value={n.bridgeId}>
                  {n.name}
                </option>
              ))}
            </select>
          )}

          {/* Mode Selector Segmented Control */}
          <div class="gd-seg" role="group" aria-label="AI Mode">
            <button
              type="button"
              class={`gd-seg-btn ${mode === 'server' ? 'active' : ''}`}
              onClick={() => handleSwitchMode('server')}
              title={isEn ? 'Use OP-configured server shared LLM with local fallback' : '使用服务端共享多模型故障切换（未配置时自动回退离线词典）'}
            >
              {isEn ? 'Server' : '服务端共享'}
            </button>
            <button
              type="button"
              class={`gd-seg-btn ${mode === 'personal' ? 'active' : ''}`}
              disabled={!serverConfig.allowBrowserDirect}
              onClick={() => handleSwitchMode('personal')}
              title={
                serverConfig.allowBrowserDirect
                  ? isEn
                    ? 'Call your own LLM endpoint directly from browser localStorage'
                    : '由浏览器直连个人模型 API（密钥仅存本机浏览器，不经服务端）'
                  : isEn
                    ? 'Disabled by server Admin'
                    : '已被服务器管理员禁用'
              }
            >
              {isEn ? 'Personal' : '个人直连'}
            </button>
            <button
              type="button"
              class={`gd-seg-btn ${mode === 'local' ? 'active' : ''}`}
              onClick={() => handleSwitchMode('local')}
              title={isEn ? 'Zero-key deterministic GTNH industrial lexicon & tool router' : '零密钥离线工业词典与本地工具引擎'}
            >
              {isEn ? 'Local' : '离线词典'}
            </button>
          </div>

          <button
            type="button"
            class="btn btn-xs"
            disabled={clearingHistory || (messages.length === 0 && orphanConfirmations.length === 0)}
            onClick={() => void handleClearHistory()}
          >
            {clearingHistory ? (isEn ? 'Clearing…' : '清空中…') : isEn ? 'Clear Chat' : '清空对话'}
          </button>

          {canSeeOpConfig && (
            <button
              type="button"
              class={`btn btn-xs ${activeTab === 'config' ? 'active' : ''}`}
              onClick={() => setActiveTab((cur) => (cur === 'config' ? 'chat' : 'config'))}
            >
              ⚙ {isEn ? 'Model Config' : '模型配置'}
            </button>
          )}
        </div>
      </div>

      {/* Sub-Navigation Tabs */}
      <div class="gd-tabbar">
        <button
          type="button"
          class={`gd-tab ${activeTab === 'chat' ? 'active' : ''}`}
          onClick={() => setActiveTab('chat')}
        >
          <Icon name="chat" size={14} />
          <span>{isEn ? 'Chat & Commands' : '对话与指令'}</span>
          {messages.length > 0 && <span class="badge" style="font-size:0.85rem">{messages.length}</span>}
        </button>
        <button
          type="button"
          class={`gd-tab ${activeTab === 'briefing' ? 'active' : ''}`}
          onClick={() => {
            setActiveTab('briefing');
            if (!briefing && !loadingBriefing) void fetchBriefing(false);
          }}
        >
          <Icon name="activity" size={14} />
          <span>{isEn ? 'Base Ops Briefing' : '基地运维简报'}</span>
          {briefing?.focusTargets?.length ? (
            <span class="badge b-info" style="font-size:0.85rem">
              {briefing.focusTargets.length}
            </span>
          ) : null}
        </button>
        {canSeeOpConfig && (
          <button
            type="button"
            class={`gd-tab ${activeTab === 'config' ? 'active' : ''}`}
            onClick={() => setActiveTab('config')}
          >
            <Icon name="settings" size={14} />
            <span>{isEn ? 'Shared Model Config (Admin)' : '共享模型配置（管理员）'}</span>
            <span class={`badge ${serverConfig.sharedEnabled && serverConfig.sharedConfiguredCount > 0 ? 'b-ok' : ''}`} style="font-size:0.85rem">
              {serverConfig.profiles.length}/{MAX_SERVER_PROFILES}
            </span>
          </button>
        )}
      </div>

      {/* Notices & Errors */}
      {notice && (
        <div
          class="card"
          style="border-color:var(--cyan);padding:9px 14px;display:flex;justify-content:space-between;align-items:center;gap:10px"
        >
          <span style="font-size:0.95rem">{notice}</span>
          <button type="button" class="btn btn-xs" onClick={() => setNotice('')}>
            ✕
          </button>
        </div>
      )}
      {err && (
        <div
          class="card"
          style="border-color:var(--red);color:var(--red);padding:9px 14px;display:flex;justify-content:space-between;align-items:center;gap:10px"
        >
          <span style="font-size:0.95rem">{err}</span>
          <button type="button" class="btn btn-xs" onClick={() => setErr('')}>
            ✕
          </button>
        </div>
      )}

      {/* ==================== TAB 1: CHAT & COMMANDS ==================== */}
      {activeTab === 'chat' && (
        <div style="display:flex;flex-direction:column;gap:12px">
          {/* Quick Action Chips Strip */}
          <div class="card" style="margin-bottom:0;padding:10px 14px">
            <div class="row" style="gap:7px">
              <span class="muted" style="font-size:0.88rem;font-weight:600">
                {isEn ? 'Quick Actions:' : '快捷指挥：'}
              </span>
              <button
                type="button"
                class="btn btn-xs primary"
                disabled={loadingBriefing}
                onClick={() => void fetchBriefing(true)}
              >
                {loadingBriefing
                  ? isEn
                    ? '📋 Loading Briefing…'
                    : '📋 正在汇总简报…'
                  : isEn
                    ? '📋 Base Ops Briefing'
                    : '📋 基地运维简报'}
              </button>
              <button
                type="button"
                class="btn btn-xs"
                disabled={sending}
                onClick={() =>
                  void submitChatPrompt(
                    isEn
                      ? 'Check GT5U power grid, LSC fill level, wireless EU, and any faulty GT machines with coordinates.'
                      : '检查当前电力、LSC 储电、无线 EU 以及全部 GT 故障机器与坐标'
                  )
                }
              >
                ⚡ {isEn ? 'Check Power & GT Issues' : '检查电力与机器故障'}
              </button>
              <button
                type="button"
                class="btn btn-xs"
                disabled={sending}
                onClick={() =>
                  void submitChatPrompt(
                    isEn ? 'Query current AE2 storage overview and major stocked items.' : '查询 AE 库存概况与主要物资储量'
                  )
                }
              >
                📦 {isEn ? 'Query AE Inventory' : '查询 AE 库存'}
              </button>
              <button
                type="button"
                class="btn btn-xs"
                disabled={sending}
                onClick={() =>
                  void submitChatPrompt(
                    isEn
                      ? 'Inspect vehicle fleet status and prepare a patrol dispatch for any fault area or base perimeter.'
                      : '检查载具编队状态，并规划调度载具前往故障机器或基地外围巡检'
                  )
                }
              >
                🛸 {isEn ? 'Dispatch Vehicle Patrol' : '调度载具巡检'}
              </button>
              <button type="button" class="btn btn-xs" onClick={handlePrefillPlanPrompt}>
                🧭 {isEn ? 'New Production Plan' : '新建产线计划'}
              </button>
            </div>
          </div>

          {/* Browser Personal Direct Collapsible Config Card */}
          {mode === 'personal' && (
            <div
              class="card"
              style="margin-bottom:0;border-color:rgba(96,165,250,0.48);background:linear-gradient(180deg, rgba(96,165,250,0.08), rgba(13,22,36,0.95));padding:12px 14px"
            >
              <div class="row" style="justify-content:space-between">
                <div class="row" style="gap:8px">
                  <span class="badge b-info">{isEn ? 'BROWSER LOCAL ONLY' : '仅存浏览器本地'}</span>
                  <strong style="font-size:1rem">
                    {isEn ? 'Browser Personal Direct LLM Config' : '浏览器个人直连模型配置'}
                  </strong>
                  <span class="muted mono-sm">
                    {PROTOCOL_DEFAULTS[personalCfg.protocol].shortName} · {personalCfg.model || '—'}
                  </span>
                </div>
                <button
                  type="button"
                  class="btn btn-xs"
                  onClick={() => setPersonalCfgOpen((v) => !v)}
                >
                  {personalCfgOpen ? (isEn ? 'Collapse ▲' : '收起 ▲') : isEn ? 'Configure ▼' : '展开配置 ▼'}
                </button>
              </div>

              {personalCfgOpen && (
                <div style="margin-top:12px;display:flex;flex-direction:column;gap:10px">
                  <div style="display:grid;grid-template-columns:repeat(auto-fit,minmax(190px,1fr));gap:10px">
                    <div class="field" style="margin-bottom:0">
                      <label class="muted" style="font-size:0.88rem">
                        {isEn ? 'Protocol' : '接口协议'}
                      </label>
                      <select
                        value={personalCfg.protocol}
                        onChange={(e) => handlePersonalProtocolChange((e.target as HTMLSelectElement).value as LlmProtocol)}
                      >
                        <option value="openai">{isEn ? PROTOCOL_DEFAULTS.openai.labelEn : PROTOCOL_DEFAULTS.openai.labelZh}</option>
                        <option value="gemini">{isEn ? PROTOCOL_DEFAULTS.gemini.labelEn : PROTOCOL_DEFAULTS.gemini.labelZh}</option>
                        <option value="anthropic">{isEn ? PROTOCOL_DEFAULTS.anthropic.labelEn : PROTOCOL_DEFAULTS.anthropic.labelZh}</option>
                      </select>
                    </div>

                    <div class="field" style="margin-bottom:0">
                      <label class="muted" style="font-size:0.88rem">
                        {isEn ? 'Endpoint Base URL (HTTPS or localhost)' : 'API Base URL（仅 HTTPS 或本机回环）'}
                      </label>
                      <input
                        type="text"
                        placeholder={PROTOCOL_DEFAULTS[personalCfg.protocol].baseUrl}
                        value={personalCfg.baseUrl}
                        onInput={(e) => updatePersonalCfg({ baseUrl: (e.target as HTMLInputElement).value })}
                      />
                    </div>

                    <div class="field" style="margin-bottom:0">
                      <label class="muted" style="font-size:0.88rem">
                        {isEn ? 'Model ID' : '模型名称'}
                      </label>
                      <input
                        type="text"
                        placeholder={PROTOCOL_DEFAULTS[personalCfg.protocol].model}
                        value={personalCfg.model}
                        onInput={(e) => updatePersonalCfg({ model: (e.target as HTMLInputElement).value })}
                      />
                    </div>

                    <div class="field" style="margin-bottom:0">
                      <label class="muted" style="font-size:0.88rem">
                        {isEn ? 'Personal API Key (localStorage only)' : '个人 API Key（仅存本机，不上传服务端）'}
                      </label>
                      <div class="row" style="gap:4px;flex-wrap:nowrap">
                        <input
                          type={showPersonalKey ? 'text' : 'password'}
                          style="flex:1;min-width:0"
                          autocomplete="off"
                          placeholder={
                            personalUrlValidation.loopback
                              ? isEn
                                ? 'Optional for localhost'
                                : '本机回环可留空'
                              : 'sk-...'
                          }
                          value={personalCfg.apiKey}
                          onInput={(e) => updatePersonalCfg({ apiKey: (e.target as HTMLInputElement).value })}
                        />
                        <button
                          type="button"
                          class="btn btn-xs"
                          onClick={() => setShowPersonalKey((v) => !v)}
                        >
                          {showPersonalKey ? (isEn ? 'Hide' : '隐藏') : isEn ? 'Show' : '显示'}
                        </button>
                      </div>
                    </div>
                  </div>

                  {!personalUrlValidation.ok && (
                    <div style="font-size:0.88rem;color:var(--red)">
                      ⚠ {isEn ? personalUrlValidation.reasonEn : personalUrlValidation.reasonZh}
                    </div>
                  )}

                  <div class="row" style="justify-content:space-between">
                    <span class="muted" style="font-size:0.85rem">
                      {isEn
                        ? 'Auto-saved to browser localStorage. Each prompt first fetches read-only live base context via ext.ai.briefing, then queries your endpoint directly.'
                        : '修改已自动保存在当前浏览器本地存储。每次提问前会自动获取只读基地实时简报作为上下文，随后由浏览器直接请求你填写的端点。'}
                    </span>
                    <button
                      type="button"
                      class="btn btn-xs danger"
                      onClick={() => {
                        updatePersonalCfg({ apiKey: '' });
                        setNotice(isEn ? 'Cleared browser personal API key.' : '已清除浏览器本地保存的个人 API Key。');
                      }}
                    >
                      {isEn ? 'Clear Local Key' : '清除本地密钥'}
                    </button>
                  </div>
                </div>
              )}
            </div>
          )}

          {/* Conversation Thread */}
          <div
            class="card"
            style="margin-bottom:0;padding:14px;display:flex;flex-direction:column;gap:12px;min-height:420px;max-height:62vh"
          >
            <div
              ref={chatScrollRef}
              style="flex:1;overflow-y:auto;display:flex;flex-direction:column;gap:12px;padding-right:4px"
            >
              {messages.length === 0 ? (
                <div style="margin:auto;text-align:center;max-width:620px;padding:24px 12px">
                  <div style="display:inline-flex;align-items:center;justify-content:center;width:46px;height:46px;border-radius:12px;background:rgba(24,224,232,0.12);border:1px solid rgba(24,224,232,0.4);color:var(--cyan);margin-bottom:10px">
                    <Icon name="ai" size={24} />
                  </div>
                  <div style="font-size:1.11rem;font-weight:700;margin-bottom:6px">
                    {isEn ? 'Ready for GTNH 2.9.0 Base Command' : 'GridDeck AI 工业指挥官已就绪'}
                  </div>
                  <div class="muted" style="line-height:1.6;margin-bottom:14px">
                    {isEn
                      ? 'Ask about TPS/MSPT bottlenecks, GT5U power & faulty machines, AE2 stock & auto-crafting, production plans, or vehicle patrols. Every write action requires explicit confirmation before execution.'
                      : '支持查询服务器 TPS/MSPT 瓶颈、GT5U 电力与故障机器坐标、AE2 库存与下单合成、背包取货、生产计划编排及载具巡检。所有写操作均需经你确认后才会执行。'}
                  </div>
                  <div style="display:grid;grid-template-columns:repeat(auto-fit,minmax(220px,1fr));gap:8px;text-align:left">
                    {[
                      {
                        zh: '检查当前 LSC 储电与异常 GT 机器',
                        en: 'Check LSC fill and faulty GT machines'
                      },
                      {
                        zh: '查询 AE 中聚乙烯或电路板库存',
                        en: 'Query AE stock for Polyethylene or circuits'
                      },
                      {
                        zh: '合成 64 个 HV 电路板并生成确认单',
                        en: 'Order AE auto-craft for 64 HV circuits'
                      },
                      {
                        zh: '解读当前服务器主线程 MSPT 与堆内存状态',
                        en: 'Analyze current server MSPT and JVM heap'
                      }
                    ].map((ex, idx) => (
                      <button
                        key={idx}
                        type="button"
                        class="gd-list-row"
                        style="cursor:pointer;text-align:left;color:var(--text);font-size:0.92rem"
                        onClick={() => void submitChatPrompt(isEn ? ex.en : ex.zh)}
                      >
                        <span>💬 {isEn ? ex.en : ex.zh}</span>
                      </button>
                    ))}
                  </div>
                </div>
              ) : (
                messages.map((msg) => {
                  const isUser = msg.role === 'user';
                  const isBrief = msg.role === 'briefing';
                  const traceOpen = Boolean(expandedTraceIds[msg.id]);

                  return (
                    <div
                      key={msg.id}
                      style={`display:flex;flex-direction:column;align-items:${isUser ? 'flex-end' : 'flex-start'}`}
                    >
                      <div
                        style={`max-width:${isUser ? '78%' : '94%'};width:${isBrief ? '100%' : 'auto'};border-radius:11px;padding:11px 14px;border:1px solid ${
                          msg.isError
                            ? 'rgba(248,113,113,0.55)'
                            : isUser
                              ? 'rgba(24,224,232,0.45)'
                              : isBrief
                                ? 'rgba(34,211,155,0.42)'
                                : 'var(--border)'
                        };background:${
                          msg.isError
                            ? 'rgba(248,113,113,0.08)'
                            : isUser
                              ? 'rgba(24,224,232,0.12)'
                              : isBrief
                                ? 'linear-gradient(180deg, rgba(34,211,155,0.07), #0a1220)'
                                : '#0a1220'
                        }`}
                      >
                        {/* Message Meta Header */}
                        <div class="row" style="justify-content:space-between;gap:8px;margin-bottom:6px">
                          <div class="row" style="gap:6px">
                            <span style={`font-size:0.88rem;font-weight:700;color:${isUser ? 'var(--cyan)' : isBrief ? 'var(--green)' : 'var(--indigo)'}`}>
                              {isUser
                                ? hello?.user?.name || (isEn ? 'You' : '指挥官')
                                : isBrief
                                  ? isEn
                                    ? 'Base Ops Briefing'
                                    : '基地实时运维简报'
                                  : isEn
                                    ? 'AI Commander'
                                    : 'AI 工业指挥官'}
                            </span>
                            {!isUser && msg.providerUsed && (
                              <span class="badge" style="font-size:0.85rem;font-family:var(--mono)">
                                {msg.providerUsed}
                                {msg.modelUsed && msg.modelUsed !== msg.providerUsed ? ` / ${msg.modelUsed}` : ''}
                              </span>
                            )}
                            {msg.usedFallback && (
                              <span
                                class="badge b-warn"
                                style="font-size:0.85rem"
                                title={isEn ? 'Upstream LLM unavailable — seamlessly fell back to local industrial lexicon' : '云端模型不可用，已自动无缝回退本地工业词典'}
                              >
                                {isEn ? 'Fallback' : '已回退本地'}
                              </span>
                            )}
                          </div>
                          <span class="muted" style="font-size:0.85rem;font-family:var(--mono)">
                            {formatClock(msg.ts)}
                          </span>
                        </div>

                        {/* Expandable Tool Trace */}
                        {msg.toolTrace && msg.toolTrace.length > 0 && (
                          <div style="margin-bottom:8px">
                            <button
                              type="button"
                              class="btn btn-xs"
                              style="font-size:0.85rem;padding:2px 7px;color:var(--muted)"
                              onClick={() =>
                                setExpandedTraceIds((prev) => ({
                                  ...prev,
                                  [msg.id]: !prev[msg.id]
                                }))
                              }
                            >
                              🔧 {isEn ? `Tool Trace (${msg.toolTrace.length})` : `调用工具 (${msg.toolTrace.length})`}{' '}
                              {traceOpen ? '▲' : '▼'}
                            </button>
                            {traceOpen && (
                              <div class="row" style="gap:5px;margin-top:6px;flex-wrap:wrap">
                                {msg.toolTrace.map((tr, ti) => (
                                  <span
                                    key={ti}
                                    class="badge b-info"
                                    style="font-size:0.85rem;font-family:var(--mono);font-weight:500"
                                  >
                                    {tr}
                                  </span>
                                ))}
                              </div>
                            )}
                          </div>
                        )}

                        {/* Briefing KPI strip if briefing message */}
                        {msg.briefing && renderBriefingMetricsCard(msg.briefing)}

                        {/* Message Body */}
                        {isUser ? (
                          <div style="font-size:1rem;white-space:pre-wrap;word-break:break-word;line-height:1.55">
                            {msg.content}
                          </div>
                        ) : (
                          <MarkdownView text={msg.content} />
                        )}

                        {/* CORS / Network recovery helper for Personal Direct Mode */}
                        {msg.corsHint && (
                          <div class="row" style="gap:6px;margin-top:9px;padding-top:8px;border-top:1px dashed var(--border)">
                            <span class="muted" style="font-size:0.88rem">
                              {isEn ? 'Quick Recovery:' : '快速切换：'}
                            </span>
                            <button
                              type="button"
                              class="btn btn-xs primary"
                              onClick={() => handleSwitchMode('server')}
                            >
                              {isEn ? 'Switch to Server Shared' : '切换服务端共享 AI'}
                            </button>
                            <button
                              type="button"
                              class="btn btn-xs"
                              onClick={() => handleSwitchMode('local')}
                            >
                              {isEn ? 'Switch to Offline Lexicon' : '切换离线工业词典'}
                            </button>
                          </div>
                        )}

                        {/* Inline 3D RTS Focus Buttons */}
                        {renderFocusTargets(msg.focusTargets)}

                        {/* Structured Confirmation Card */}
                        {msg.confirmation && renderConfirmationCard(msg.confirmation)}
                      </div>
                    </div>
                  );
                })
              )}

              {/* Orphan Pending Confirmations hydrated from history.list */}
              {orphanConfirmations.length > 0 && (
                <div style="margin-top:4px">
                  <div class="gd-section-sub" style="color:var(--amber)">
                    ⏳ {isEn ? 'Pending Confirmations from Current Session' : '当前会话待确认操作'}
                  </div>
                  {orphanConfirmations.map((c) => renderConfirmationCard(c))}
                </div>
              )}

              {sending && (
                <div style="display:flex;align-items:center;gap:8px;padding:8px 12px;border-radius:9px;background:#0a1220;border:1px solid var(--border);width:fit-content">
                  <span class="gd-live-dot" style="background:var(--cyan);box-shadow:0 0 8px var(--cyan)" />
                  <span class="muted" style="font-size:0.92rem">
                    {mode === 'personal'
                      ? isEn
                        ? 'Fetching live briefing & calling browser direct LLM…'
                        : '正在汇总基地态势并直连个人模型…'
                      : isEn
                        ? 'AI Commander is querying base telemetry & reasoning…'
                        : 'AI 指挥官正在检索基地数据并生成响应…'}
                  </span>
                </div>
              )}
            </div>

            {/* Composer */}
            <div style="border-top:1px solid var(--border);padding-top:10px;display:flex;flex-direction:column;gap:8px">
              {showContextNote && (
                <div class="row" style="gap:6px">
                  <input
                    type="text"
                    style="flex:1"
                    placeholder={
                      isEn
                        ? 'Optional context note (e.g. current GT tier EV/IV, target machine name)…'
                        : '可选附加上下文备注（例如：当前电压等级 IV、目标产线名称）…'
                    }
                    value={contextNote}
                    onInput={(e) => setContextNote((e.target as HTMLInputElement).value)}
                  />
                  {contextNote && (
                    <button type="button" class="btn btn-xs" onClick={() => setContextNote('')}>
                      ✕
                    </button>
                  )}
                </div>
              )}

              <div style="display:flex;gap:8px;align-items:flex-end">
                <textarea
                  ref={inputRef}
                  class="gd-note-area"
                  rows={2}
                  style="flex:1;min-height:52px;max-height:140px"
                  placeholder={
                    isEn
                      ? 'Enter a question or command (Enter to send, Shift+Enter for newline)…'
                      : '输入问题或基地指令（Enter 发送，Shift+Enter 换行，例如：查询聚乙烯库存 / 合成 64 个回路 / 调度无人机巡检）…'
                  }
                  value={inputText}
                  disabled={sending}
                  onInput={(e) => setInputText((e.target as HTMLTextAreaElement).value)}
                  onKeyDown={handleComposerKeyDown}
                />
                <div style="display:flex;flex-direction:column;gap:5px">
                  <button
                    type="button"
                    class="btn primary"
                    style="min-width:86px"
                    disabled={sending || !inputText.trim()}
                    onClick={() => void submitChatPrompt(inputText)}
                  >
                    {sending ? (isEn ? 'Sending…' : '执行中…') : isEn ? 'Send ↵' : '发送 ↵'}
                  </button>
                  <button
                    type="button"
                    class={`btn btn-xs ${showContextNote || contextNote ? 'active' : ''}`}
                    onClick={() => setShowContextNote((v) => !v)}
                  >
                    {isEn ? '+ Note' : '+ 备注'}
                  </button>
                </div>
              </div>
            </div>
          </div>
        </div>
      )}

      {/* ==================== TAB 2: BASE OPS BRIEFING ==================== */}
      {activeTab === 'briefing' && (
        <div style="display:flex;flex-direction:column;gap:12px">
          <div class="card" style="margin-bottom:0">
            <div class="row" style="justify-content:space-between;margin-bottom:12px">
              <div>
                <h3 style="margin:0 0 3px">
                  {isEn ? 'Live Base Operational Briefing' : '基地实时运维简报'}
                </h3>
                <div class="muted" style="font-size:0.88rem;font-family:var(--mono)">
                  {briefing?.generatedAt
                    ? `${isEn ? 'Generated at' : '生成时间'} ${new Date(briefing.generatedAt).toLocaleString()}`
                    : isEn
                      ? 'Click Refresh to aggregate live TPS, GT5U power, AE2 stock, plans & fleet status.'
                      : '点击刷新以聚合当前服务器 TPS/MSPT、GT5U 电力故障、AE2 库存、计划与载具状态。'}
                </div>
              </div>
              <div class="row" style="gap:6px">
                <button
                  type="button"
                  class="btn primary"
                  disabled={loadingBriefing}
                  onClick={() => void fetchBriefing(false)}
                >
                  {loadingBriefing ? (isEn ? 'Generating…' : '汇总中…') : isEn ? 'Refresh Briefing' : '刷新简报'}
                </button>
                <button
                  type="button"
                  class="btn"
                  disabled={!briefing || sending}
                  onClick={() => {
                    setActiveTab('chat');
                    void submitChatPrompt(
                      isEn
                        ? 'Based on the latest base ops briefing, prioritize the top 3 maintenance or bottleneck actions.'
                        : '结合最新基地运维简报，给出最优先处理的 3 项瓶颈排查或扩产建议。'
                    );
                  }}
                >
                  🤖 {isEn ? 'Analyze in Chat' : '发送至 AI 深度解读'}
                </button>
              </div>
            </div>

            {!briefing ? (
              <div class="muted" style="text-align:center;padding:36px 12px">
                {loadingBriefing
                  ? isEn
                    ? 'Collecting read-only telemetry across Core, GT5U, AE2, Planner & Fleet…'
                    : '正在经由 ContractBus 只读汇总主线程、GT5U、AE2、计划器与载具数据…'
                  : isEn
                    ? 'No briefing loaded yet.'
                    : '尚未加载运维简报，请点击右上角「刷新简报」。'}
              </div>
            ) : (
              <div style="display:flex;flex-direction:column;gap:12px">
                {renderBriefingMetricsCard(briefing)}

                {briefing.focusTargets.length > 0 && (
                  <div style="background:#0a1220;border:1px solid rgba(24,224,232,0.35);border-radius:9px;padding:10px 12px">
                    <div class="gd-section-sub" style="margin-bottom:4px;color:var(--cyan)">
                      🎯 {isEn ? '3D RTS Quick Focus Targets' : '异常与关键节点 · 一键 3D 沙盘定位'}
                    </div>
                    {renderFocusTargets(briefing.focusTargets)}
                  </div>
                )}

                <div style="background:#09111d;border:1px solid var(--border);border-radius:10px;padding:14px 16px">
                  <MarkdownView
                    text={
                      briefing.summaryMarkdown ||
                      (isEn ? 'No markdown summary returned by server.' : '服务端未返回简报正文。')
                    }
                  />
                </div>
              </div>
            )}
          </div>
        </div>
      )}

      {/* ==================== TAB 3: OP SHARED MODEL CONFIG ==================== */}
      {activeTab === 'config' && canSeeOpConfig && (
        <form onSubmit={handleSaveServerConfig} style="display:flex;flex-direction:column;gap:12px">
          {/* Global Shared Settings */}
          <div class="card" style="margin-bottom:0">
            <div class="row" style="justify-content:space-between;margin-bottom:10px">
              <div>
                <h3 style="margin:0 0 3px">
                  {isEn ? 'Server-Shared AI & Security Policy (Admin)' : '服务端共享 AI 与密钥安全策略（管理员专属）'}
                </h3>
                <div class="muted" style="font-size:0.88rem">
                  {isEn
                    ? 'API keys are encrypted in AES-256-GCM SecretVault and never echoed back in plaintext.'
                    : '所有云端 API Key 均经 Core SecretVault (AES-256-GCM) 加密落盘，前端永不回传明文，仅展示末位脱敏掩码。'}
                </div>
              </div>
              <button
                type="button"
                class="btn btn-xs"
                disabled={loadingConfig}
                onClick={() => void loadConfig()}
              >
                {loadingConfig ? '…' : isEn ? 'Reload' : '重新读取'}
              </button>
            </div>

            {browsingMode && (
              <div
                style="margin-bottom:10px;padding:8px 12px;border-radius:8px;border:1px solid rgba(245,185,66,0.45);background:rgba(245,185,66,0.1);color:var(--amber);font-size:0.92rem"
              >
                {isEn
                  ? 'Browsing Mode is active — disable it in the top bar before saving or testing shared AI profiles.'
                  : '当前处于只读浏览模式，请先在顶栏关闭浏览模式后再保存配置或测试连通性。'}
              </div>
            )}

            <div style="display:grid;grid-template-columns:repeat(auto-fit,minmax(230px,1fr));gap:12px;margin-bottom:12px">
              <label
                class="gd-list-row"
                style="cursor:pointer;justify-content:flex-start;gap:10px"
              >
                <input
                  type="checkbox"
                  checked={cfgSharedEnabled}
                  disabled={!canSaveOpConfig}
                  onChange={(e) => setCfgSharedEnabled((e.target as HTMLInputElement).checked)}
                />
                <div>
                  <div style="font-size:0.95rem;font-weight:600">
                    {isEn ? 'Enable Server-Shared AI' : '启用服务端共享 AI'}
                  </div>
                  <div class="muted" style="font-size:0.85rem">
                    {isEn ? 'Allow players to use ordered failover profiles' : '允许在线玩家共享下方的多模型故障切换通道'}
                  </div>
                </div>
              </label>

              <label
                class="gd-list-row"
                style="cursor:pointer;justify-content:flex-start;gap:10px"
              >
                <input
                  type="checkbox"
                  checked={cfgAllowBrowserDirect}
                  disabled={!canSaveOpConfig}
                  onChange={(e) => setCfgAllowBrowserDirect((e.target as HTMLInputElement).checked)}
                />
                <div>
                  <div style="font-size:0.95rem;font-weight:600">
                    {isEn ? 'Allow Browser Personal Direct' : '允许玩家浏览器个人直连'}
                  </div>
                  <div class="muted" style="font-size:0.85rem">
                    {isEn ? 'Keys remain strictly in player browser localStorage' : '玩家自带 Key 仅存浏览器本地，不经过 MC 服务端'}
                  </div>
                </div>
              </label>

              <div class="field" style="margin-bottom:0">
                <label class="muted" style="font-size:0.88rem">
                  {isEn ? 'Max Conversation History Turns' : '会话保留最大轮次'}
                </label>
                <input
                  type="number"
                  min={2}
                  max={100}
                  disabled={!canSaveOpConfig}
                  value={cfgMaxHistoryTurns}
                  onInput={(e) => setCfgMaxHistoryTurns((e.target as HTMLInputElement).value)}
                />
              </div>
            </div>

            <div class="field" style="margin-bottom:0">
              <label class="muted" style="font-size:0.88rem">
                {isEn ? 'Additional System Prompt (Optional)' : '全局附加系统提示词（可选）'}
              </label>
              <textarea
                class="gd-note-area"
                rows={2}
                disabled={!canSaveOpConfig}
                placeholder={
                  isEn
                    ? 'e.g. Base progression is currently at IV/LuV tier; prioritize Platline and LSC stability…'
                    : '例如：本服当前处于 IV/LuV 阶段，回答时优先关注铂系产线、LSC 电力稳定与 AE 合成队列…'
                }
                value={cfgSystemPromptExtra}
                onInput={(e) => setCfgSystemPromptExtra((e.target as HTMLTextAreaElement).value)}
              />
            </div>
          </div>

          {/* Ordered Failover Profiles */}
          <div class="card" style="margin-bottom:0">
            <div class="row" style="justify-content:space-between;margin-bottom:10px">
              <div>
                <h3 style="margin:0 0 2px">
                  {isEn ? 'Ordered Failover Model Profiles' : '多模型故障切换列表（按优先级从高到低依次尝试）'}
                </h3>
                <div class="muted" style="font-size:0.88rem">
                  {isEn
                    ? `Up to ${MAX_SERVER_PROFILES} profiles. Supports OpenAI-compatible, Gemini & Anthropic (HTTPS or loopback only).`
                    : `最多配置 ${MAX_SERVER_PROFILES} 个节点；支持 OpenAI 兼容 / Gemini / Anthropic，仅允许 HTTPS 或本机回环。`}
                </div>
              </div>
              <button
                type="button"
                class="btn btn-xs"
                disabled={!canSaveOpConfig || cfgProfiles.length >= MAX_SERVER_PROFILES}
                onClick={handleAddProfile}
              >
                + {isEn ? 'Add Profile' : '新增模型节点'}
              </button>
            </div>

            {cfgProfiles.length === 0 ? (
              <div class="muted" style="text-align:center;padding:24px;border:1px dashed var(--border);border-radius:9px">
                {isEn
                  ? 'No shared LLM profiles configured yet. GridDeck AI will seamlessly run in zero-key Offline Industrial Lexicon mode.'
                  : '尚未配置任何服务端共享模型节点；未配置时系统将自动以零密钥离线工业词典模式稳定运行。'}
              </div>
            ) : (
              <div style="display:flex;flex-direction:column;gap:10px">
                {cfgProfiles.map((prof, idx) => {
                  const testRes = prof.id ? profileTestResults[prof.id] : undefined;
                  const isTesting = Boolean(prof.id && testingProfileId === prof.id);
                  const urlCheck = prof.baseUrl.trim() ? validateLlmEndpointUrl(prof.baseUrl) : { ok: true, loopback: false, reasonZh: '', reasonEn: '' };

                  return (
                    <div
                      key={prof.localKey}
                      style={`background:#0a1220;border:1px solid ${prof.enabled ? 'var(--border)' : 'rgba(127,155,184,0.22)'};border-radius:10px;padding:12px 14px;opacity:${prof.enabled ? 1 : 0.72}`}
                    >
                      <div class="row" style="justify-content:space-between;margin-bottom:10px">
                        <div class="row" style="gap:7px">
                          <span class="badge b-info" style="font-family:var(--mono)">
                            P{prof.priority}
                          </span>
                          <strong style="font-size:1rem">{prof.name || `#${idx + 1}`}</strong>
                          {prof.apiKeyConfigured && !prof.clearApiKey ? (
                            <span class="badge b-ok" style="font-family:var(--mono)">
                              🔐 {prof.apiKeyMasked || '****'}
                            </span>
                          ) : (
                            <span class="badge b-warn">
                              {prof.clearApiKey
                                ? isEn
                                  ? 'Key will be cleared'
                                  : '保存后清除密钥'
                                : isEn
                                  ? 'No Key Stored'
                                  : '未存密钥'}
                            </span>
                          )}
                          {prof.isNew && (
                            <span class="badge" style="font-size:0.85rem">
                              {isEn ? 'Unsaved' : '未保存'}
                            </span>
                          )}
                        </div>

                        <div class="row" style="gap:5px">
                          <button
                            type="button"
                            class="btn btn-xs"
                            disabled={!canSaveOpConfig || idx === 0}
                            title={isEn ? 'Move higher priority' : '提高优先级'}
                            onClick={() => handleMoveProfile(idx, -1)}
                          >
                            ↑
                          </button>
                          <button
                            type="button"
                            class="btn btn-xs"
                            disabled={!canSaveOpConfig || idx === cfgProfiles.length - 1}
                            title={isEn ? 'Move lower priority' : '降低优先级'}
                            onClick={() => handleMoveProfile(idx, 1)}
                          >
                            ↓
                          </button>
                          <button
                            type="button"
                            class="btn btn-xs"
                            disabled={!canSaveOpConfig || isTesting || !prof.id || Boolean(prof.isNew)}
                            title={
                              prof.isNew || !prof.id
                                ? isEn
                                  ? 'Save config first before testing connectivity'
                                  : '请先保存共享配置后再测试连通性'
                                : prof.apiKeyInput.trim() || prof.clearApiKey
                                  ? isEn
                                    ? 'Note: tests currently saved key — click Save Shared Config to apply pending key edits first'
                                    : '提示：测试将使用已保存的密钥，若有新密钥变更请先点击「保存共享配置」'
                                  : undefined
                            }
                            onClick={() => void handleTestProfile(prof)}
                          >
                            {isTesting ? (isEn ? 'Testing…' : '测试中…') : isEn ? 'Test Connectivity' : '测试连通性'}
                          </button>
                          <button
                            type="button"
                            class="btn btn-xs danger"
                            disabled={!canSaveOpConfig}
                            onClick={() => handleRemoveProfile(prof.localKey)}
                          >
                            {isEn ? 'Delete' : '删除'}
                          </button>
                        </div>
                      </div>

                      <div style="display:grid;grid-template-columns:repeat(auto-fit,minmax(175px,1fr));gap:9px">
                        <div class="field" style="margin-bottom:0">
                          <label class="muted" style="font-size:0.85rem">
                            {isEn ? 'Profile Name *' : '节点名称 *'}
                          </label>
                          <input
                            type="text"
                            disabled={!canSaveOpConfig}
                            value={prof.name}
                            onInput={(e) => updateDraftProfile(prof.localKey, { name: (e.target as HTMLInputElement).value })}
                          />
                        </div>

                        <div class="field" style="margin-bottom:0">
                          <label class="muted" style="font-size:0.85rem">
                            {isEn ? 'Protocol' : '接口协议'}
                          </label>
                          <select
                            disabled={!canSaveOpConfig}
                            value={prof.protocol}
                            onChange={(e) =>
                              handleProfileProtocolChange(prof, (e.target as HTMLSelectElement).value as LlmProtocol)
                            }
                          >
                            <option value="openai">{isEn ? PROTOCOL_DEFAULTS.openai.labelEn : PROTOCOL_DEFAULTS.openai.labelZh}</option>
                            <option value="gemini">{isEn ? PROTOCOL_DEFAULTS.gemini.labelEn : PROTOCOL_DEFAULTS.gemini.labelZh}</option>
                            <option value="anthropic">{isEn ? PROTOCOL_DEFAULTS.anthropic.labelEn : PROTOCOL_DEFAULTS.anthropic.labelZh}</option>
                          </select>
                        </div>

                        <div class="field" style="margin-bottom:0">
                          <label class="muted" style="font-size:0.85rem">
                            {isEn ? 'Base URL' : 'API 接口地址'}
                          </label>
                          <input
                            type="text"
                            disabled={!canSaveOpConfig}
                            placeholder={PROTOCOL_DEFAULTS[prof.protocol].baseUrl}
                            value={prof.baseUrl}
                            onInput={(e) =>
                              updateDraftProfile(prof.localKey, { baseUrl: (e.target as HTMLInputElement).value })
                            }
                          />
                        </div>

                        <div class="field" style="margin-bottom:0">
                          <label class="muted" style="font-size:0.85rem">
                            {isEn ? 'Model ID *' : '模型名称 *'}
                          </label>
                          <input
                            type="text"
                            disabled={!canSaveOpConfig}
                            placeholder={PROTOCOL_DEFAULTS[prof.protocol].model}
                            value={prof.model}
                            onInput={(e) => updateDraftProfile(prof.localKey, { model: (e.target as HTMLInputElement).value })}
                          />
                        </div>

                        <div class="field" style="margin-bottom:0">
                          <label class="muted" style="font-size:0.85rem">
                            {isEn ? 'Priority / Timeout (s)' : '优先级 / 超时(秒)'}
                          </label>
                          <div class="row" style="gap:6px;flex-wrap:nowrap">
                            <input
                              type="number"
                              min={1}
                              max={99}
                              style="width:72px"
                              disabled={!canSaveOpConfig}
                              value={String(prof.priority)}
                              onInput={(e) =>
                                updateDraftProfile(prof.localKey, {
                                  priority: Math.max(1, Math.round(Number((e.target as HTMLInputElement).value) || 1))
                                })
                              }
                            />
                            <input
                              type="number"
                              min={5}
                              max={120}
                              style="flex:1;min-width:0"
                              disabled={!canSaveOpConfig}
                              value={String(prof.timeoutSec)}
                              onInput={(e) =>
                                updateDraftProfile(prof.localKey, {
                                  timeoutSec: Math.max(5, Math.min(120, Math.round(Number((e.target as HTMLInputElement).value) || 35)))
                                })
                              }
                            />
                          </div>
                        </div>

                        <div class="field" style="margin-bottom:0">
                          <label class="muted" style="font-size:0.85rem">
                            {isEn ? 'Update API Key (write-only)' : '更新 API Key（仅写入，不回显）'}
                          </label>
                          <input
                            type="password"
                            autocomplete="new-password"
                            disabled={!canSaveOpConfig || prof.clearApiKey}
                            placeholder={
                              prof.apiKeyConfigured
                                ? isEn
                                  ? `Stored (${prof.apiKeyMasked || '****'}) — leave blank to keep`
                                  : `已加密存储 (${prof.apiKeyMasked || '****'})，留空保持不变`
                                : 'sk-...'
                            }
                            value={prof.apiKeyInput}
                            onInput={(e) =>
                              updateDraftProfile(prof.localKey, {
                                apiKeyInput: (e.target as HTMLInputElement).value,
                                clearApiKey: false
                              })
                            }
                          />
                        </div>
                      </div>

                      {!urlCheck.ok && (
                        <div style="margin-top:6px;font-size:0.88rem;color:var(--red)">
                          ⚠ {isEn ? urlCheck.reasonEn : urlCheck.reasonZh}
                        </div>
                      )}

                      <div class="row" style="justify-content:space-between;margin-top:9px">
                        <div class="row" style="gap:14px">
                          <label class="row" style="gap:6px;cursor:pointer;font-size:0.92rem">
                            <input
                              type="checkbox"
                              checked={prof.enabled}
                              disabled={!canSaveOpConfig}
                              onChange={(e) =>
                                updateDraftProfile(prof.localKey, { enabled: (e.target as HTMLInputElement).checked })
                              }
                            />
                            <span>{isEn ? 'Enabled' : '启用该节点'}</span>
                          </label>

                          {prof.apiKeyConfigured && (
                            <label class="row" style="gap:6px;cursor:pointer;font-size:0.92rem;color:var(--amber)">
                              <input
                                type="checkbox"
                                checked={prof.clearApiKey}
                                disabled={!canSaveOpConfig}
                                onChange={(e) => {
                                  const checked = (e.target as HTMLInputElement).checked;
                                  updateDraftProfile(prof.localKey, {
                                    clearApiKey: checked,
                                    apiKeyInput: checked ? '' : prof.apiKeyInput
                                  });
                                }}
                              />
                              <span>{isEn ? 'Clear stored key' : '清除密钥'}</span>
                            </label>
                          )}
                        </div>

                        {testRes && (
                          <span class={`gd-pill ${testRes.ok ? 'pill-ok' : 'pill-err'}`} style="font-size:0.85rem">
                            {testRes.ok ? (isEn ? '✅ OK' : '✅ 连通正常') : isEn ? '✕ FAIL' : '✕ 连接失败'}
                            {testRes.latencyMs > 0 ? ` · ${testRes.latencyMs}ms` : ''}
                            {testRes.message ? ` · ${testRes.message}` : ''}
                          </span>
                        )}
                      </div>
                    </div>
                  );
                })}
              </div>
            )}

            <div class="row" style="justify-content:flex-end;margin-top:14px;gap:8px">
              <button
                type="button"
                class="btn"
                disabled={savingConfig}
                onClick={() => applyConfigToDraft(serverConfig)}
              >
                {isEn ? 'Reset Changes' : '撤销未保存修改'}
              </button>
              <button type="submit" class="btn primary" disabled={!canSaveOpConfig || savingConfig}>
                {savingConfig ? (isEn ? 'Saving…' : '保存中…') : isEn ? 'Save Shared Config' : '保存共享配置'}
              </button>
            </div>
          </div>
        </form>
      )}
    </div>
  );
}
