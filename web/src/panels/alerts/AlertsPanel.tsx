import { useEffect, useMemo, useRef, useState } from 'preact/hooks';
import { socket } from '../../core/GridDeckSocket';
import { PanelProps } from '../../core/panelRegistry';
import { Icon } from '../../shell/icons';

type AlertsTab = 'history' | 'rules' | 'channels';
type AlertSeverity = 'info' | 'warn' | 'error';
type SeverityFilter = 'all' | AlertSeverity;
type AlertOperator = 'lt' | 'lte' | 'gt' | 'gte' | 'eq';
type WebhookTemplate = 'generic' | 'discord' | 'feishu' | 'dingtalk';

interface MetricCatalogItem {
  metric: string;
  labelZh: string;
  labelEn: string;
  unit: string;
  defaultOperator: AlertOperator;
  defaultThreshold: number;
  source?: string;
  available?: boolean;
}

interface AlertRule {
  id: string;
  name: string;
  metric: string;
  operator: AlertOperator;
  threshold: number;
  severity: AlertSeverity;
  cooldownSec: number;
  enabled: boolean;
  triggerCount: number;
  lastTriggeredAt: number;
}

interface AlertRecord {
  id: string;
  ts: number;
  ruleId: string;
  ruleName: string;
  metric: string;
  severity: AlertSeverity;
  title: string;
  message: string;
  value?: number | string;
  threshold?: number | string;
  operator?: string;
  unit?: string;
  acked: boolean;
  ackedBy?: string;
  ackedAt?: number;
  channels: string[];
}

interface ChannelsConfig {
  webPushEnabled: boolean;
  browserNotifyHint: boolean;
  inGameChatEnabled: boolean;
  webhookEnabled: boolean;
  webhookTemplate: WebhookTemplate;
  webhookConfigured: boolean;
  webhookMasked: string;
  minWebhookSeverity: AlertSeverity;
}

const ALERTS_TOPIC = 'ext.alerts:live';
const BROWSER_NOTIFY_KEY = 'griddeck_browser_notify';
const MAX_HISTORY_CLIENT = 500;

const OPERATOR_OPTIONS: Array<{ value: AlertOperator; symbol: string; zh: string; en: string }> = [
  { value: 'lt', symbol: '<', zh: '< 小于', en: '< Less than' },
  { value: 'lte', symbol: '<=', zh: '<= 小于等于', en: '<= Less or equal' },
  { value: 'gt', symbol: '>', zh: '> 大于', en: '> Greater than' },
  { value: 'gte', symbol: '>=', zh: '>= 大于等于', en: '>= Greater or equal' },
  { value: 'eq', symbol: '==', zh: '== 等于', en: '== Equal' }
];

const FALLBACK_METRICS_CATALOG: MetricCatalogItem[] = [
  {
    metric: 'server_tps',
    labelZh: '服务器 TPS',
    labelEn: 'Server TPS',
    unit: 'TPS',
    defaultOperator: 'lt',
    defaultThreshold: 16.0,
    source: 'core',
    available: true
  },
  {
    metric: 'server_mspt',
    labelZh: '主线程 MSPT',
    labelEn: 'Server MSPT',
    unit: 'ms',
    defaultOperator: 'gt',
    defaultThreshold: 45.0,
    source: 'core',
    available: true
  },
  {
    metric: 'gt_lsc_pct',
    labelZh: 'GT5U LSC 储电百分比',
    labelEn: 'GT5U LSC Fill %',
    unit: '%',
    defaultOperator: 'lt',
    defaultThreshold: 20,
    source: 'gt.power.query.v1'
  },
  {
    metric: 'gt_machine_issues',
    labelZh: 'GT5U 故障机器数',
    labelEn: 'GT5U Machine Issues',
    unit: '台',
    defaultOperator: 'gt',
    defaultThreshold: 0,
    source: 'gt.power.query.v1'
  },
  {
    metric: 'ae_power_usage',
    labelZh: 'AE2 电网功耗',
    labelEn: 'AE2 Power Usage',
    unit: 'AE/t',
    defaultOperator: 'gt',
    defaultThreshold: 10000,
    source: 'ae.power.query.v1'
  },
  {
    metric: 'vehicle_min_battery_pct',
    labelZh: '在线载具最低电量',
    labelEn: 'Vehicle Min Battery %',
    unit: '%',
    defaultOperator: 'lt',
    defaultThreshold: 20,
    source: 'vehicle.fleet.v1'
  }
];

function asRec(v: unknown): Record<string, unknown> {
  return v && typeof v === 'object' ? (v as Record<string, unknown>) : {};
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

function asBool(v: unknown, def = false): boolean {
  return typeof v === 'boolean' ? v : def;
}

function normalizeSeverity(raw: unknown): AlertSeverity {
  const s = asStr(raw, 'warn').toLowerCase().trim();
  if (s === 'error' || s === 'critical' || s === 'crit' || s === 'high') return 'error';
  if (s === 'info' || s === 'low' || s === 'notice') return 'info';
  return 'warn';
}

function normalizeOperator(raw: unknown): AlertOperator {
  const s = asStr(raw, 'lt').trim().toLowerCase();
  if (s === 'lt' || s === '<') return 'lt';
  if (s === 'lte' || s === 'le' || s === '<=') return 'lte';
  if (s === 'gt' || s === '>') return 'gt';
  if (s === 'gte' || s === 'ge' || s === '>=') return 'gte';
  if (s === 'eq' || s === '=' || s === '==') return 'eq';
  return 'lt';
}

function operatorSymbol(op: AlertOperator | string | undefined): string {
  const norm = normalizeOperator(op);
  const found = OPERATOR_OPTIONS.find((x) => x.value === norm);
  return found ? found.symbol : '<';
}

function normalizeTemplate(raw: unknown): WebhookTemplate {
  const s = asStr(raw, 'generic').toLowerCase().trim();
  if (s === 'discord' || s === 'feishu' || s === 'dingtalk') return s;
  return 'generic';
}

function parseMetricsCatalog(raw: unknown): MetricCatalogItem[] {
  const arr = asArr(raw);
  if (arr.length === 0) return FALLBACK_METRICS_CATALOG;
  const parsed: MetricCatalogItem[] = [];
  for (const item of arr) {
    const r = asRec(item);
    const metric = asStr(r.metric ?? r.key ?? r.id, '').trim();
    if (!metric) continue;
    const fb = FALLBACK_METRICS_CATALOG.find((x) => x.metric === metric);
    const label = asStr(r.label ?? r.name, '');
    parsed.push({
      metric,
      labelZh: asStr(r.labelZh ?? r.label, fb?.labelZh || label || metric),
      labelEn: asStr(r.labelEn ?? r.enName, fb?.labelEn || label || metric),
      unit: asStr(r.unit, fb?.unit || ''),
      defaultOperator: normalizeOperator(r.defaultOperator ?? r.operator ?? fb?.defaultOperator ?? 'lt'),
      defaultThreshold: asNum(r.defaultThreshold ?? r.threshold, fb?.defaultThreshold ?? 0),
      source: asStr(r.source ?? r.description ?? r.desc, fb?.source || '') || undefined,
      available: typeof r.available === 'boolean' ? r.available : fb?.available
    });
  }
  return parsed.length > 0 ? parsed : FALLBACK_METRICS_CATALOG;
}

function parseRules(raw: unknown): AlertRule[] {
  return asArr(raw)
    .map((item, idx) => {
      const r = asRec(item);
      const id = asStr(r.id ?? r.ruleId, `rule-${idx}`);
      const metric = asStr(r.metric ?? r.metricKey, 'server_tps');
      return {
        id,
        name: asStr(r.name ?? r.title, metric),
        metric,
        operator: normalizeOperator(r.operator ?? r.op),
        threshold: asNum(r.threshold, 0),
        severity: normalizeSeverity(r.severity),
        cooldownSec: Math.max(0, Math.round(asNum(r.cooldownSec ?? r.cooldown, 180))),
        enabled: asBool(r.enabled, true),
        triggerCount: Math.max(0, Math.round(asNum(r.triggerCount ?? r.firedCount ?? r.hits, 0))),
        lastTriggeredAt: asNum(r.lastTriggeredAt ?? r.lastFiredAt, 0)
      };
    });
}

function parseChannelsDelivered(raw: unknown): string[] {
  if (Array.isArray(raw)) {
    return raw.map((x) => asStr(x, '').trim()).filter(Boolean);
  }
  if (raw && typeof raw === 'object') {
    const r = asRec(raw);
    return Object.entries(r)
      .filter(([, v]) => Boolean(v) && v !== 'skipped' && v !== 'disabled')
      .map(([k]) => k);
  }
  return [];
}

function parseAlertRecord(raw: unknown, fallbackIdx = 0): AlertRecord | null {
  const r = asRec(raw);
  if (Object.keys(r).length === 0) return null;
  const ts = asNum(r.ts ?? r.timestamp ?? r.createdAt ?? r.firedAt, Date.now());
  const id = asStr(r.id ?? r.alertId, `alert-${ts}-${fallbackIdx}`);
  const rawVal = r.value !== undefined ? r.value : r.currentValue !== undefined ? r.currentValue : r.observed;
  const rawThr = r.threshold;
  const value =
    typeof rawVal === 'number' && Number.isFinite(rawVal)
      ? rawVal
      : typeof rawVal === 'string' && rawVal.trim() !== ''
        ? rawVal
        : undefined;
  const threshold =
    typeof rawThr === 'number' && Number.isFinite(rawThr)
      ? rawThr
      : typeof rawThr === 'string' && rawThr.trim() !== ''
        ? rawThr
        : undefined;

  return {
    id,
    ts,
    ruleId: asStr(r.ruleId, ''),
    ruleName: asStr(r.ruleName ?? r.rule ?? r.source, ''),
    metric: asStr(r.metric, ''),
    severity: normalizeSeverity(r.severity),
    title: asStr(r.title ?? r.ruleName, 'Alert'),
    message: asStr(r.message ?? r.detail ?? r.text, ''),
    value,
    threshold,
    operator: asStr(r.operator, '') || undefined,
    unit: asStr(r.unit, '') || undefined,
    acked: asBool(r.acknowledged ?? r.acked, false),
    ackedBy: asStr(r.ackBy ?? r.ackedBy, '') || undefined,
    ackedAt: asNum(r.ackAt ?? r.ackedAt, 0) || undefined,
    channels: parseChannelsDelivered(r.deliveredChannels ?? r.channels ?? r.delivered)
  };
}

function parseChannelsConfig(raw: unknown): ChannelsConfig {
  const p = asRec(raw);
  const src = p.channels && typeof p.channels === 'object' ? asRec(p.channels) : p;
  return {
    webPushEnabled: asBool(src.webPushEnabled, true),
    browserNotifyHint: asBool(src.browserNotifyHint, true),
    inGameChatEnabled: asBool(src.inGameChatEnabled, true),
    webhookEnabled: asBool(src.webhookEnabled, false),
    webhookTemplate: normalizeTemplate(src.webhookTemplate),
    webhookConfigured: asBool(src.webhookConfigured, false),
    webhookMasked: asStr(src.webhookMasked, ''),
    minWebhookSeverity: normalizeSeverity(src.minWebhookSeverity ?? 'warn')
  };
}

function formatDateTime(ts: number): string {
  if (!ts) return '—';
  try {
    const d = new Date(ts);
    const pad = (n: number) => String(n).padStart(2, '0');
    return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())} ${pad(d.getHours())}:${pad(d.getMinutes())}:${pad(d.getSeconds())}`;
  } catch {
    return '—';
  }
}

function formatMetricVal(v: number | string | undefined): string {
  if (v === undefined || v === null) return '—';
  if (typeof v === 'number') {
    if (!Number.isFinite(v)) return '—';
    return Number.isInteger(v) ? String(v) : v.toFixed(2).replace(/\.?0+$/, '');
  }
  return String(v);
}

function severityMeta(sev: AlertSeverity, isEn: boolean): { label: string; badgeCls: string; accent: string } {
  switch (sev) {
    case 'error':
      return { label: isEn ? 'ERROR' : '严重', badgeCls: 'b-err', accent: 'var(--red)' };
    case 'warn':
      return { label: isEn ? 'WARN' : '警告', badgeCls: 'b-warn', accent: 'var(--amber)' };
    default:
      return { label: isEn ? 'INFO' : '提示', badgeCls: 'b-info', accent: 'var(--cyan)' };
  }
}

function channelBadgeLabel(ch: string, isEn: boolean): string {
  const k = ch.toLowerCase().trim();
  if (k === 'web' || k === 'webpush' || k === 'web_push') return isEn ? 'Web Push' : '网页推送';
  if (k === 'chat' || k === 'ingame' || k === 'in_game_chat' || k === 'social') return isEn ? 'In-Game Chat' : '游戏内聊天';
  if (k === 'webhook') return 'Webhook';
  return ch;
}

function webhookTemplateLabel(tpl: WebhookTemplate, isEn: boolean): string {
  switch (tpl) {
    case 'discord':
      return isEn ? 'Discord Webhook' : 'Discord 机器人';
    case 'feishu':
      return isEn ? 'Feishu / Lark Bot' : '飞书机器人';
    case 'dingtalk':
      return isEn ? 'DingTalk Bot' : '钉钉机器人';
    default:
      return isEn ? 'Generic JSON' : '通用 JSON';
  }
}

function formatWebhookResult(res: unknown, isEn: boolean): string {
  if (res === null || res === undefined) return '';
  if (typeof res === 'string') return res;
  if (typeof res === 'boolean') {
    return res ? (isEn ? 'Webhook delivered' : 'Webhook 投递成功') : isEn ? 'Webhook skipped' : 'Webhook 未触发';
  }
  const r = asRec(res);
  const status = asStr(r.status ?? r.state ?? r.message ?? r.error, '');
  if (r.skipped === true) return isEn ? `Webhook skipped${status ? ` (${status})` : ''}` : `Webhook 已跳过${status ? `（${status}）` : ''}`;
  if (r.ok === true || r.delivered === true) return isEn ? 'Webhook delivered' : 'Webhook 投递成功';
  if (r.ok === false) return isEn ? `Webhook failed: ${status || 'error'}` : `Webhook 投递失败：${status || '错误'}`;
  return status;
}

function readBrowserNotifyOptIn(): boolean {
  try {
    const v = localStorage.getItem(BROWSER_NOTIFY_KEY);
    return v === 'true' || v === '1';
  } catch {
    return false;
  }
}

function getNotificationApi(): typeof Notification | null {
  if (typeof window === 'undefined' || !('Notification' in window)) return null;
  return window.Notification;
}

function isValidWebhookUrl(raw: string): boolean {
  const s = raw.trim();
  if (!s) return true;
  if (/^https:\/\/[^\s/$.?#].[^\s]*$/i.test(s)) return true;
  if (/^http:\/\/(127\.0\.0\.1|localhost|\[::1\])(:\d+)?(\/.*)?$/i.test(s)) return true;
  return false;
}

function ShieldIcon({ size = 14 }: { size?: number }) {
  return (
    <svg
      width={size}
      height={size}
      viewBox="0 0 24 24"
      fill="none"
      stroke="currentColor"
      stroke-width="1.8"
      stroke-linecap="round"
      stroke-linejoin="round"
      style="flex-shrink:0"
    >
      <path d="M12 22s8-4 8-10V5l-8-3-8 3v7c0 6 8 10 8 10z" />
    </svg>
  );
}

export default function AlertsPanel({ hello, lang, browsingMode, onNavigate }: PanelProps) {
  const isEn = lang === 'en';
  const isGuest = hello?.user?.role === 'GUEST';
  const isOp = Boolean(hello?.user?.op || hello?.user?.role === 'OP');
  const canEdit = !isGuest && !browsingMode;
  const canOpEdit = isOp && !browsingMode;

  const [tab, setTab] = useState<AlertsTab>('history');
  const [liveSubscribed, setLiveSubscribed] = useState(false);

  // Rules & metrics catalog
  const [rules, setRules] = useState<AlertRule[]>([]);
  const [metricsCatalog, setMetricsCatalog] = useState<MetricCatalogItem[]>(FALLBACK_METRICS_CATALOG);
  const [loadingRules, setLoadingRules] = useState(false);

  // Alert history & filters
  const [history, setHistory] = useState<AlertRecord[]>([]);
  const [historyTotal, setHistoryTotal] = useState(0);
  const [unackedCount, setUnackedCount] = useState(0);
  const [sevFilter, setSevFilter] = useState<SeverityFilter>('all');
  const [onlyUnacked, setOnlyUnacked] = useState(false);
  const [searchQuery, setSearchQuery] = useState('');
  const [loadingHistory, setLoadingHistory] = useState(false);
  const [confirmClearHistory, setConfirmClearHistory] = useState(false);

  // Rule Editor form state
  const [editingRuleId, setEditingRuleId] = useState<string>('');
  const [formName, setFormName] = useState('');
  const [formMetric, setFormMetric] = useState<string>(FALLBACK_METRICS_CATALOG[0].metric);
  const [formOperator, setFormOperator] = useState<AlertOperator>('lt');
  const [formThreshold, setFormThreshold] = useState<string>('16');
  const [formSeverity, setFormSeverity] = useState<AlertSeverity>('warn');
  const [formCooldown, setFormCooldown] = useState<string>('180');
  const [formEnabled, setFormEnabled] = useState(true);
  const [savingRule, setSavingRule] = useState(false);
  const [confirmDeleteRuleId, setConfirmDeleteRuleId] = useState<string | null>(null);

  // Channels config state
  const [channels, setChannels] = useState<ChannelsConfig>({
    webPushEnabled: true,
    browserNotifyHint: true,
    inGameChatEnabled: true,
    webhookEnabled: false,
    webhookTemplate: 'generic',
    webhookConfigured: false,
    webhookMasked: '',
    minWebhookSeverity: 'warn'
  });
  const [webhookUrlInput, setWebhookUrlInput] = useState('');
  const [savingChannels, setSavingChannels] = useState(false);
  const [browserOptIn, setBrowserOptIn] = useState<boolean>(() => readBrowserNotifyOptIn());
  const [browserPerm, setBrowserPerm] = useState<string>(() => {
    const api = getNotificationApi();
    return api ? api.permission : 'unsupported';
  });

  // Action busy states & notices
  const [testingAlert, setTestingAlert] = useState(false);
  const [notice, setNotice] = useState('');
  const [err, setErr] = useState('');

  const filterRef = useRef({ sevFilter, onlyUnacked, searchQuery });
  filterRef.current = { sevFilter, onlyUnacked, searchQuery };

  const disabledReason = isGuest
    ? isEn
      ? 'Guest accounts are read-only.'
      : '访客账号仅可浏览，无法修改规则或触发测试告警。'
    : browsingMode
      ? isEn
        ? 'Browsing Mode is active (read-only).'
        : '当前处于只读浏览模式，关闭顶栏浏览模式后可编辑。'
      : '';

  async function loadRules() {
    setLoadingRules(true);
    try {
      const res = await socket.request('ext.alerts.rules.list', { payload: {} }, 8000);
      const p = asRec(res.payload);
      const parsedCatalog = parseMetricsCatalog(p.metricsCatalog);
      setMetricsCatalog(parsedCatalog);
      setRules(parseRules(p.rules));
      if (p.unackedCount !== undefined) {
        setUnackedCount(Math.max(0, Math.round(asNum(p.unackedCount, 0))));
      }
      setErr('');
    } catch (e) {
      setErr((e as Error).message);
    } finally {
      setLoadingRules(false);
    }
  }

  async function loadHistory(
    sev: SeverityFilter = filterRef.current.sevFilter,
    unacked: boolean = filterRef.current.onlyUnacked,
    q: string = filterRef.current.searchQuery
  ) {
    setLoadingHistory(true);
    try {
      const res = await socket.request(
        'ext.alerts.history.list',
        {
          payload: {
            severity: sev,
            onlyUnacked: unacked,
            query: q.trim(),
            limit: 200
          }
        },
        8000
      );
      const p = asRec(res.payload);
      const items = asArr(p.items ?? p.history ?? p.alerts)
        .map((it, i) => parseAlertRecord(it, i))
        .filter((it): it is AlertRecord => it !== null);
      setHistory(items);
      setHistoryTotal(Math.max(items.length, Math.round(asNum(p.total, items.length))));
      if (p.unackedCount !== undefined) {
        setUnackedCount(Math.max(0, Math.round(asNum(p.unackedCount, 0))));
      }
      setErr('');
    } catch (e) {
      setErr((e as Error).message);
    } finally {
      setLoadingHistory(false);
    }
  }

  async function loadChannels() {
    try {
      const res = await socket.request('ext.alerts.channels.get', { payload: {} }, 8000);
      setChannels(parseChannelsConfig(res.payload));
    } catch (e) {
      setErr((e as Error).message);
    }
  }

  async function refreshAll() {
    await Promise.all([loadRules(), loadHistory(), loadChannels()]);
  }

  function prependAlertRecord(rec: AlertRecord, serverUnacked?: number) {
    let insertedNew = false;
    setHistory((prev) => {
      const idx = prev.findIndex((x) => x.id === rec.id);
      if (idx >= 0) {
        const next = [...prev];
        next[idx] = { ...next[idx], ...rec };
        return next;
      }
      insertedNew = true;
      const next = [rec, ...prev];
      return next.length > MAX_HISTORY_CLIENT ? next.slice(0, MAX_HISTORY_CLIENT) : next;
    });
    if (typeof serverUnacked === 'number' && Number.isFinite(serverUnacked)) {
      setUnackedCount(Math.max(0, Math.round(serverUnacked)));
    } else if (insertedNew && !rec.acked) {
      setUnackedCount((c) => c + 1);
    }
    if (insertedNew) {
      setHistoryTotal((t) => t + 1);
      if (rec.ruleId) {
        setRules((prev) =>
          prev.map((r) =>
            r.id === rec.ruleId
              ? { ...r, triggerCount: r.triggerCount + 1, lastTriggeredAt: rec.ts || Date.now() }
              : r
          )
        );
      }
    }
  }

  // Subscribe to ext.alerts:live while mounted
  useEffect(() => {
    let active = true;
    let subscribed = false;

    const doSubscribe = () => {
      socket
        .request('subscribe', { topic: ALERTS_TOPIC }, 4000)
        .then(() => {
          if (active) {
            subscribed = true;
            setLiveSubscribed(true);
          }
        })
        .catch(() => {
          if (active) setLiveSubscribed(false);
        });
    };

    doSubscribe();
    void refreshAll();

    const offStatus = socket.onStatus((st) => {
      if (st === 'open' && active) {
        doSubscribe();
        void refreshAll();
      } else if (st === 'closed' && active) {
        setLiveSubscribed(false);
      }
    });

    const offText = socket.onText((msg) => {
      if (!active) return;
      if (msg.type === 'ext.alerts.alert.fired') {
        const p = asRec(msg.payload);
        const rawAlert = p.alert && typeof p.alert === 'object' ? p.alert : p;
        const parsed = parseAlertRecord(rawAlert);
        if (parsed) {
          const srvUnacked = typeof p.unackedCount === 'number' ? p.unackedCount : undefined;
          prependAlertRecord(parsed, srvUnacked);
        }
      }
    });

    return () => {
      active = false;
      offStatus();
      offText();
      if (subscribed) {
        void socket.request('unsubscribe', { topic: ALERTS_TOPIC }, 2000).catch(() => {});
      }
    };
  }, []);

  // Reload history when filter controls change (debounced for search input)
  const mountedRef = useRef(false);
  useEffect(() => {
    if (!mountedRef.current) {
      mountedRef.current = true;
      return;
    }
    const timer = window.setTimeout(() => {
      void loadHistory(sevFilter, onlyUnacked, searchQuery);
    }, 200);
    return () => window.clearTimeout(timer);
  }, [sevFilter, onlyUnacked, searchQuery]);

  // Client-side filter ensures live-pushed alerts respect active filter pills immediately
  const visibleHistory = useMemo(() => {
    const q = searchQuery.trim().toLowerCase();
    return history.filter((item) => {
      if (sevFilter !== 'all' && item.severity !== sevFilter) return false;
      if (onlyUnacked && item.acked) return false;
      if (q) {
        const hay = `${item.title} ${item.message} ${item.ruleName} ${item.metric}`.toLowerCase();
        if (!hay.includes(q)) return false;
      }
      return true;
    });
  }, [history, sevFilter, onlyUnacked, searchQuery]);

  const enabledRulesCount = useMemo(() => rules.filter((r) => r.enabled).length, [rules]);

  const metricById = useMemo(() => {
    const map = new Map<string, MetricCatalogItem>();
    for (const m of metricsCatalog) map.set(m.metric, m);
    return map;
  }, [metricsCatalog]);

  function resetRuleForm() {
    const first = metricsCatalog[0] || FALLBACK_METRICS_CATALOG[0];
    setEditingRuleId('');
    setFormName('');
    setFormMetric(first.metric);
    setFormOperator(first.defaultOperator);
    setFormThreshold(String(first.defaultThreshold));
    setFormSeverity('warn');
    setFormCooldown('180');
    setFormEnabled(true);
  }

  function startEditRule(rule: AlertRule) {
    setEditingRuleId(rule.id);
    setFormName(rule.name);
    setFormMetric(rule.metric);
    setFormOperator(rule.operator);
    setFormThreshold(String(rule.threshold));
    setFormSeverity(rule.severity);
    setFormCooldown(String(rule.cooldownSec));
    setFormEnabled(rule.enabled);
  }

  function handleSelectMetric(metricKey: string) {
    setFormMetric(metricKey);
    const meta = metricById.get(metricKey);
    if (meta && !editingRuleId) {
      setFormOperator(meta.defaultOperator);
      setFormThreshold(String(meta.defaultThreshold));
      if (!formName.trim()) {
        setFormName(isEn ? meta.labelEn : meta.labelZh);
      }
    }
  }

  async function handleSaveRule(e: Event) {
    e.preventDefault();
    if (!canEdit || savingRule) return;
    const meta = metricById.get(formMetric);
    const name = formName.trim() || (meta ? (isEn ? meta.labelEn : meta.labelZh) : formMetric);
    const threshold = Number(formThreshold);
    if (!Number.isFinite(threshold)) {
      setErr(isEn ? 'Threshold must be a valid number.' : '触发阈值必须为有效数字。');
      return;
    }
    const rawCooldown = Number(formCooldown);
    const cooldownSec = Number.isFinite(rawCooldown) ? Math.max(0, Math.min(86400, Math.round(rawCooldown))) : 180;

    setSavingRule(true);
    setErr('');
    try {
      const res = await socket.request(
        'ext.alerts.rules.save',
        {
          payload: {
            id: editingRuleId || undefined,
            name,
            metric: formMetric,
            operator: formOperator,
            threshold,
            severity: formSeverity,
            cooldownSec,
            enabled: formEnabled
          }
        },
        8000
      );
      const p = asRec(res.payload);
      if (Array.isArray(p.rules)) {
        setRules(parseRules(p.rules));
      } else {
        await loadRules();
      }
      setNotice(
        editingRuleId
          ? isEn
            ? `Updated rule "${name}".`
            : `已更新告警规则「${name}」。`
          : isEn
            ? `Created rule "${name}".`
            : `已创建告警规则「${name}」。`
      );
      resetRuleForm();
    } catch (ex) {
      setErr((ex as Error).message);
    } finally {
      setSavingRule(false);
    }
  }

  async function handleToggleRuleEnabled(rule: AlertRule) {
    if (!canEdit) return;
    setErr('');
    try {
      const res = await socket.request(
        'ext.alerts.rules.save',
        {
          payload: {
            id: rule.id,
            name: rule.name,
            metric: rule.metric,
            operator: rule.operator,
            threshold: rule.threshold,
            severity: rule.severity,
            cooldownSec: rule.cooldownSec,
            enabled: !rule.enabled
          }
        },
        8000
      );
      const p = asRec(res.payload);
      if (Array.isArray(p.rules)) {
        setRules(parseRules(p.rules));
      } else {
        setRules((prev) => prev.map((r) => (r.id === rule.id ? { ...r, enabled: !rule.enabled } : r)));
      }
    } catch (ex) {
      setErr((ex as Error).message);
    }
  }

  async function handleDeleteRule(rule: AlertRule) {
    if (!canEdit) return;
    setErr('');
    try {
      const res = await socket.request('ext.alerts.rules.delete', { payload: { id: rule.id } }, 8000);
      const p = asRec(res.payload);
      if (Array.isArray(p.rules)) {
        setRules(parseRules(p.rules));
      } else {
        setRules((prev) => prev.filter((r) => r.id !== rule.id));
      }
      if (editingRuleId === rule.id) resetRuleForm();
      setConfirmDeleteRuleId(null);
      setNotice(isEn ? `Deleted rule "${rule.name}".` : `已删除规则「${rule.name}」。`);
    } catch (ex) {
      setErr((ex as Error).message);
    }
  }

  async function handleTestAlert(rule?: AlertRule) {
    if (!canEdit || testingAlert) return;
    setTestingAlert(true);
    setErr('');
    try {
      const payload: Record<string, unknown> = rule
        ? {
            id: rule.id,
            severity: rule.severity,
            title: isEn ? `[Test] ${rule.name}` : `[测试] ${rule.name}`,
            message: isEn
              ? `Manual test alert for rule "${rule.name}" (${rule.metric} ${operatorSymbol(rule.operator)} ${rule.threshold}).`
              : `手动试触发规则「${rule.name}」（条件：${rule.metric} ${operatorSymbol(rule.operator)} ${rule.threshold}）。`
          }
        : {
            severity: 'warn',
            title: isEn ? '[Test] GridDeck Alert Pipeline Check' : '[测试] GridDeck 多通道告警链路验证',
            message: isEn
              ? 'Manual test alert fired from Alerts Panel to verify live push, history persistence, and configured channels.'
              : '来自告警中心的手动测试告警，用于验证实时推送、历史落盘及已启用通知通道闭环。'
          };

      const res = await socket.request('ext.alerts.rules.test', { payload }, 10000);
      const p = asRec(res.payload);
      const srvUnacked = typeof p.unackedCount === 'number' ? p.unackedCount : undefined;
      if (p.alert && typeof p.alert === 'object') {
        const parsed = parseAlertRecord(p.alert);
        if (parsed) prependAlertRecord(parsed, srvUnacked);
      } else if (srvUnacked !== undefined) {
        setUnackedCount(Math.max(0, Math.round(srvUnacked)));
      }
      const whSummary = formatWebhookResult(p.webhookResult, isEn);
      setNotice(
        (isEn ? 'Test alert fired successfully.' : '测试告警已触发并写入历史。') + (whSummary ? ` · ${whSummary}` : '')
      );
    } catch (ex) {
      setErr((ex as Error).message);
    } finally {
      setTestingAlert(false);
    }
  }

  async function handleAckSingle(id: string) {
    if (!canEdit) return;
    setErr('');
    try {
      const res = await socket.request('ext.alerts.history.ack', { payload: { id } }, 8000);
      const p = asRec(res.payload);
      setHistory((prev) =>
        prev.map((a) => (a.id === id ? { ...a, acked: true, ackedBy: hello?.user?.name || a.ackedBy } : a))
      );
      if (p.unackedCount !== undefined) {
        setUnackedCount(Math.max(0, Math.round(asNum(p.unackedCount, 0))));
      } else {
        setUnackedCount((c) => Math.max(0, c - 1));
      }
    } catch (ex) {
      setErr((ex as Error).message);
    }
  }

  async function handleAckAll() {
    if (!canEdit || unackedCount === 0) return;
    setErr('');
    try {
      const res = await socket.request('ext.alerts.history.ack', { payload: { all: true } }, 8000);
      const p = asRec(res.payload);
      setHistory((prev) => prev.map((a) => ({ ...a, acked: true, ackedBy: a.ackedBy || hello?.user?.name })));
      setUnackedCount(Math.max(0, Math.round(asNum(p.unackedCount, 0))));
      setNotice(isEn ? 'All alerts acknowledged.' : '已确认全部未确认告警。');
    } catch (ex) {
      setErr((ex as Error).message);
    }
  }

  async function handleClearHistory() {
    if (!canOpEdit) return;
    setErr('');
    try {
      const res = await socket.request('ext.alerts.history.clear', { payload: {} }, 8000);
      const p = asRec(res.payload);
      setHistory([]);
      setHistoryTotal(0);
      setUnackedCount(Math.max(0, Math.round(asNum(p.unackedCount, 0))));
      setConfirmClearHistory(false);
      setNotice(isEn ? 'Alert history cleared.' : '已清空告警历史记录。');
    } catch (ex) {
      setErr((ex as Error).message);
    }
  }

  function handleToggleBrowserOptIn(next: boolean) {
    setBrowserOptIn(next);
    try {
      localStorage.setItem(BROWSER_NOTIFY_KEY, next ? 'true' : 'false');
    } catch {
      // ignore storage quota errors
    }
  }

  async function handleRequestBrowserPermission() {
    const api = getNotificationApi();
    if (!api) {
      setBrowserPerm('unsupported');
      setErr(
        isEn
          ? 'Browser Desktop Notification API is unavailable in this browser or insecure HTTP context.'
          : '当前浏览器环境（或非 HTTPS/localhost 上下文）不支持桌面通知 API。'
      );
      return;
    }
    try {
      const perm = await api.requestPermission();
      setBrowserPerm(perm);
      if (perm === 'granted') {
        handleToggleBrowserOptIn(true);
        setNotice(isEn ? 'Browser notification permission granted.' : '已获得浏览器桌面通知授权。');
      } else if (perm === 'denied') {
        setErr(
          isEn
            ? 'Browser notification permission was denied. Please unblock notifications in browser site settings.'
            : '浏览器通知权限已被拒绝，请在浏览器地址栏站点权限中手动允许。'
        );
      }
    } catch (ex) {
      setErr((ex as Error).message);
    }
  }

  function handleLocalTestPopup() {
    const api = getNotificationApi();
    if (!api) {
      setErr(
        isEn
          ? 'Browser Desktop Notification API is not supported here.'
          : '当前浏览器不支持原生桌面通知弹窗。'
      );
      return;
    }
    setBrowserPerm(api.permission);
    if (api.permission !== 'granted') {
      setNotice(
        isEn
          ? 'Please click "Request Notification Permission" first.'
          : '请先点击「申请浏览器通知权限」并允许通知。'
      );
      return;
    }
    try {
      new api(isEn ? 'GridDeck Local Alert Test' : 'GridDeck 本地告警弹窗测试', {
        body: isEn
          ? 'Desktop notifications are working on this browser.'
          : '浏览器桌面通知通道正常！后续触发实时告警时将自动弹窗提示。'
      });
      setNotice(isEn ? 'Local test notification displayed.' : '已触发本地浏览器测试弹窗。');
    } catch (ex) {
      setErr((ex as Error).message);
    }
  }

  async function handleSaveChannels() {
    if (!canEdit || savingChannels) return;
    const trimmedUrl = webhookUrlInput.trim();
    if (isOp && trimmedUrl && !isValidWebhookUrl(trimmedUrl)) {
      setErr(
        isEn
          ? 'Webhook URL must use https:// or local loopback http://127.0.0.1 / http://localhost.'
          : 'Webhook 地址仅允许使用 https:// 或本机回环地址（http://127.0.0.1 / http://localhost）。'
      );
      return;
    }

    setSavingChannels(true);
    setErr('');
    try {
      const payload: Record<string, unknown> = {
        webPushEnabled: channels.webPushEnabled,
        browserNotifyHint: channels.browserNotifyHint,
        inGameChatEnabled: channels.inGameChatEnabled,
        webhookEnabled: channels.webhookEnabled,
        webhookTemplate: channels.webhookTemplate,
        minWebhookSeverity: channels.minWebhookSeverity
      };
      if (isOp && trimmedUrl) {
        payload.webhookUrl = trimmedUrl;
      }
      const res = await socket.request('ext.alerts.channels.save', { payload }, 8000);
      setChannels(parseChannelsConfig(res.payload));
      setWebhookUrlInput('');
      setNotice(isEn ? 'Notification channel settings saved.' : '通知通道配置已保存。');
    } catch (ex) {
      setErr((ex as Error).message);
    } finally {
      setSavingChannels(false);
    }
  }

  async function handleClearWebhookSecret() {
    if (!canOpEdit || savingChannels) return;
    setSavingChannels(true);
    setErr('');
    try {
      const res = await socket.request(
        'ext.alerts.channels.save',
        {
          payload: {
            webPushEnabled: channels.webPushEnabled,
            browserNotifyHint: channels.browserNotifyHint,
            inGameChatEnabled: channels.inGameChatEnabled,
            webhookEnabled: false,
            webhookTemplate: channels.webhookTemplate,
            minWebhookSeverity: channels.minWebhookSeverity,
            clearWebhookUrl: true
          }
        },
        8000
      );
      setChannels(parseChannelsConfig(res.payload));
      setWebhookUrlInput('');
      setNotice(isEn ? 'Encrypted Webhook URL secret cleared from SecretVault.' : '已从加密密钥库清除 Webhook 密钥。');
    } catch (ex) {
      setErr((ex as Error).message);
    } finally {
      setSavingChannels(false);
    }
  }

  const activeChannelCount =
    (channels.webPushEnabled ? 1 : 0) +
    (channels.inGameChatEnabled ? 1 : 0) +
    (channels.webhookEnabled && channels.webhookConfigured ? 1 : 0);

  const selectedFormMetricMeta = metricById.get(formMetric);

  return (
    <div>
      {/* Top Page Banner */}
      <div class="gd-page-banner">
        <div>
          <div class="gd-page-title">
            <span
              class="gd-live-dot"
              style={liveSubscribed ? '' : 'background:var(--amber);box-shadow:0 0 8px var(--amber)'}
            />
            <Icon name="alerts" size={18} />
            <span>{isEn ? 'Real-Time Alert Engine' : '实时多通道告警中心'}</span>
          </div>
          <div class="muted" style="font-size:0.92rem">
            {isEn
              ? 'Multi-source vanilla GTNH telemetry rules (TPS/MSPT, GT5U LSC/Machines, AE2 Power, Vehicles), persistent history, and encrypted Webhook delivery.'
              : '多源指标规则评估（TPS/MSPT、GT5U LSC/故障机器、AE2 功耗、载具电量）、持久化告警历史与 AES-256-GCM 加密 Webhook 投递。'}
          </div>
        </div>
        <div class="row" style="gap:8px">
          <span class={`badge ${liveSubscribed ? 'b-ok' : 'b-warn'}`}>
            {liveSubscribed ? (isEn ? 'LIVE' : '实时监听') : isEn ? 'SYNCING' : '等待订阅'}
          </span>
          <button
            class="btn primary"
            disabled={!canEdit || testingAlert}
            title={!canEdit ? disabledReason : isEn ? 'Fire a synthetic alert across active channels' : '立即试触发一条测试告警验证全链路'}
            onClick={() => void handleTestAlert()}
          >
            {testingAlert
              ? isEn
                ? 'Firing…'
                : '触发中…'
              : isEn
                ? 'Fire Test Alert'
                : '试触发测试告警'}
          </button>
          <button class="btn" disabled={loadingHistory || loadingRules} onClick={() => void refreshAll()}>
            <span class="row" style="gap:5px">
              <Icon name="refresh" size={14} />
              <span>{isEn ? 'Refresh' : '刷新'}</span>
            </span>
          </button>
        </div>
      </div>

      {/* 4 KPI Cards */}
      <div class="gd-kpi-grid gd-kpi-4" style="margin-bottom:14px">
        <div class="gd-kpi-card">
          <div class="gd-kpi-label">{isEn ? 'Unacked Alerts' : '未确认告警'}</div>
          <div class={`gd-kpi-big ${unackedCount > 0 ? 'c-err' : 'c-ok'}`}>{unackedCount}</div>
        </div>
        <div class="gd-kpi-card">
          <div class="gd-kpi-label">{isEn ? 'Total History' : '总历史记录'}</div>
          <div class="gd-kpi-big c-cyan">{historyTotal}</div>
        </div>
        <div class="gd-kpi-card">
          <div class="gd-kpi-label">{isEn ? 'Enabled Rules' : '启用规则数'}</div>
          <div class="gd-kpi-big c-ok">
            {enabledRulesCount}
            <span class="gd-kpi-unit">/ {rules.length}</span>
          </div>
        </div>
        <div class="gd-kpi-card">
          <div class="gd-kpi-label">{isEn ? 'Webhook Status' : 'Webhook 状态'}</div>
          <div
            class={`gd-kpi-val ${
              channels.webhookEnabled && channels.webhookConfigured
                ? 'c-ok'
                : channels.webhookConfigured
                  ? 'c-warn'
                  : ''
            }`}
            style="margin-top:4px"
          >
            {channels.webhookEnabled && channels.webhookConfigured
              ? isEn
                ? 'ACTIVE'
                : '已启用'
              : channels.webhookConfigured
                ? isEn
                  ? 'PAUSED'
                  : '已配置(停用)'
                : isEn
                  ? 'NOT SET'
                  : '未配置'}
          </div>
          <div class="muted mono-sm" style="font-size:0.85rem;margin-top:2px">
            {webhookTemplateLabel(channels.webhookTemplate, isEn)} · ≥ {severityMeta(channels.minWebhookSeverity, isEn).label}
          </div>
        </div>
      </div>

      {notice && (
        <div class="card" style="border-color:var(--cyan);padding:9px 14px;display:flex;justify-content:space-between;align-items:center">
          <span>{notice}</span>
          <button class="btn btn-xs" onClick={() => setNotice('')}>✕</button>
        </div>
      )}
      {err && (
        <div class="card" style="border-color:var(--red);color:var(--red);padding:9px 14px;display:flex;justify-content:space-between;align-items:center">
          <span>{err}</span>
          <button class="btn btn-xs" onClick={() => setErr('')}>✕</button>
        </div>
      )}

      {/* 3 Primary Tabs */}
      <div class="gd-tabbar">
        <button class={`gd-tab ${tab === 'history' ? 'active' : ''}`} onClick={() => setTab('history')}>
          <Icon name="activity" size={14} />
          <span>{isEn ? 'Alert History' : '告警历史'}</span>
          {unackedCount > 0 ? (
            <span class="badge b-err" style="font-size:0.85rem;padding:1px 6px">{unackedCount}</span>
          ) : (
            <span class="badge" style="font-size:0.85rem;padding:1px 6px">{historyTotal}</span>
          )}
        </button>

        <button class={`gd-tab ${tab === 'rules' ? 'active' : ''}`} onClick={() => setTab('rules')}>
          <Icon name="settings" size={14} />
          <span>{isEn ? 'Rule Editor' : '规则编辑器'}</span>
          <span class="badge" style="font-size:0.85rem;padding:1px 6px">{rules.length}</span>
        </button>

        <button class={`gd-tab ${tab === 'channels' ? 'active' : ''}`} onClick={() => setTab('channels')}>
          <Icon name="alerts" size={14} />
          <span>{isEn ? 'Notification Channels' : '通知通道'}</span>
          <span class="badge b-info" style="font-size:0.85rem;padding:1px 6px">{activeChannelCount}</span>
        </button>
      </div>

      {/* TAB 1: ALERT HISTORY */}
      {tab === 'history' && (
        <div>
          <div class="card" style="padding:12px 14px">
            <div class="row" style="justify-content:space-between;gap:10px;margin-bottom:10px">
              {/* Severity Filter Pills */}
              <div class="row" style="gap:6px">
                {(
                  [
                    { id: 'all', zh: '全部', en: 'All', cls: '' },
                    { id: 'error', zh: '严重', en: 'Error', cls: 'b-err' },
                    { id: 'warn', zh: '警告', en: 'Warn', cls: 'b-warn' },
                    { id: 'info', zh: '提示', en: 'Info', cls: 'b-info' }
                  ] as Array<{ id: SeverityFilter; zh: string; en: string; cls: string }>
                ).map((pill) => (
                  <button
                    key={pill.id}
                    class={`btn btn-xs ${sevFilter === pill.id ? 'active' : ''}`}
                    onClick={() => setSevFilter(pill.id)}
                  >
                    {isEn ? pill.en : pill.zh}
                  </button>
                ))}
              </div>

              {/* Bulk Actions */}
              <div class="row" style="gap:6px">
                <button
                  class="btn btn-xs primary"
                  disabled={!canEdit || unackedCount === 0}
                  title={!canEdit ? disabledReason : undefined}
                  onClick={() => void handleAckAll()}
                >
                  {isEn ? `Ack All (${unackedCount})` : `全部确认 (${unackedCount})`}
                </button>

                {isOp && !confirmClearHistory && (
                  <button
                    class="btn btn-xs danger"
                    disabled={!canOpEdit || historyTotal === 0}
                    title={!canOpEdit ? disabledReason : undefined}
                    onClick={() => setConfirmClearHistory(true)}
                  >
                    {isEn ? 'Clear History' : '清空历史'}
                  </button>
                )}

                {isOp && confirmClearHistory && (
                  <div class="row" style="gap:4px">
                    <span style="font-size:0.88rem;color:var(--red)">
                      {isEn ? 'Clear all?' : '确认清空？'}
                    </span>
                    <button class="btn btn-xs danger" onClick={() => void handleClearHistory()}>
                      {isEn ? 'Confirm' : '确认清空'}
                    </button>
                    <button class="btn btn-xs" onClick={() => setConfirmClearHistory(false)}>
                      {isEn ? 'Cancel' : '取消'}
                    </button>
                  </div>
                )}
              </div>
            </div>

            <div class="row" style="gap:10px">
              <input
                type="text"
                style="flex:1;min-width:200px"
                placeholder={isEn ? 'Search title, message, rule, or metric…' : '搜索告警标题、内容、规则名或指标…'}
                value={searchQuery}
                onInput={(e) => setSearchQuery((e.target as HTMLInputElement).value)}
              />
              <label class="row" style="gap:6px;cursor:pointer;user-select:none;font-size:0.95rem">
                <input
                  type="checkbox"
                  checked={onlyUnacked}
                  onChange={(e) => setOnlyUnacked((e.target as HTMLInputElement).checked)}
                />
                <span>{isEn ? 'Only unacked' : '仅看未确认'}</span>
              </label>
            </div>
          </div>

          {visibleHistory.length === 0 ? (
            <div class="card muted" style="text-align:center;padding:38px 16px">
              {history.length === 0
                ? isEn
                  ? 'No alert records yet. Click "Fire Test Alert" above to verify the complete alert pipeline.'
                  : '暂无告警历史记录。可点击右上角「试触发测试告警」验证实时推送与通道闭环。'
                : isEn
                  ? 'No alerts match current filter criteria.'
                  : '当前筛选条件下暂无匹配告警记录。'}
            </div>
          ) : (
            <div style="display:flex;flex-direction:column;gap:8px">
              {visibleHistory.map((item) => {
                const sm = severityMeta(item.severity, isEn);
                const hasComparison = item.value !== undefined || item.threshold !== undefined;
                const displayUnit = item.unit || metricById.get(item.metric)?.unit || '';

                return (
                  <div
                    key={item.id}
                    class="card"
                    style={`margin-bottom:0;padding:12px 14px;border-left:3px solid ${sm.accent};${item.acked ? 'opacity:0.74' : ''}`}
                  >
                    <div class="row" style="justify-content:space-between;gap:8px;margin-bottom:6px">
                      <div class="row" style="gap:7px">
                        <span class={`badge ${sm.badgeCls}`}>{sm.label}</span>
                        <span style="font-weight:700;font-size:1rem">{item.title}</span>
                        {item.ruleName && (
                          <span class="badge" style="font-size:0.85rem">
                            {item.ruleName}
                          </span>
                        )}
                      </div>

                      <div class="row" style="gap:8px">
                        <span class="muted mono-sm" style="font-size:0.85rem">
                          {formatDateTime(item.ts)}
                        </span>
                        {item.acked ? (
                          <span class="badge b-ok" title={item.ackedAt ? formatDateTime(item.ackedAt) : undefined}>
                            {isEn ? 'Acked' : '已确认'}
                            {item.ackedBy ? ` · ${item.ackedBy}` : ''}
                          </span>
                        ) : (
                          <>
                            <span class="badge b-warn">{isEn ? 'Unacked' : '未确认'}</span>
                            <button
                              class="btn btn-xs primary"
                              disabled={!canEdit}
                              title={!canEdit ? disabledReason : undefined}
                              onClick={() => void handleAckSingle(item.id)}
                            >
                              {isEn ? 'Ack' : '确认'}
                            </button>
                          </>
                        )}
                      </div>
                    </div>

                    {item.message && (
                      <div style="font-size:1rem;line-height:1.45;margin-bottom:7px;white-space:pre-wrap;word-break:break-word">
                        {item.message}
                      </div>
                    )}

                    <div class="row" style="justify-content:space-between;gap:8px">
                      <div class="row" style="gap:6px">
                        {hasComparison && (
                          <span class="gd-pill pill-warn" style="font-size:0.85rem">
                            {isEn ? 'Value' : '观测值'}: {formatMetricVal(item.value)}
                            {displayUnit ? ` ${displayUnit}` : ''}
                            {item.threshold !== undefined && (
                              <>
                                {' '}
                                {isEn ? 'vs Threshold' : '对比阈值'}{' '}
                                {item.operator ? `${operatorSymbol(item.operator)} ` : ''}
                                {formatMetricVal(item.threshold)}
                                {displayUnit ? ` ${displayUnit}` : ''}
                              </>
                            )}
                          </span>
                        )}
                        {item.metric && (
                          <span class="muted mono-sm" style="font-size:0.85rem" title={item.metric}>
                            {(() => {
                              const m = metricById.get(item.metric);
                              return m ? (isEn ? m.labelEn : m.labelZh) : item.metric;
                            })()}
                          </span>
                        )}
                      </div>

                      {item.channels.length > 0 && (
                        <div class="row" style="gap:5px">
                          <span class="muted" style="font-size:0.85rem">
                            {isEn ? 'Delivered:' : '已投递:'}
                          </span>
                          {item.channels.map((ch) => (
                            <span key={ch} class="badge b-info" style="font-size:0.85rem">
                              {channelBadgeLabel(ch, isEn)}
                            </span>
                          ))}
                        </div>
                      )}
                    </div>
                  </div>
                );
              })}
            </div>
          )}
        </div>
      )}

      {/* TAB 2: RULE EDITOR */}
      {tab === 'rules' && (
        <div style="display:flex;flex-wrap:wrap;gap:14px;align-items:flex-start">
          {/* Rules List */}
          <div class="card" style="flex:6 1 460px;min-width:0;margin-bottom:0">
            <div class="row" style="justify-content:space-between;margin-bottom:12px">
              <h3 style="margin:0">
                {isEn ? `Alert Rules (${rules.length})` : `已配置告警规则 (${rules.length})`}
              </h3>
              {canEdit && (
                <button class="btn btn-xs primary" onClick={resetRuleForm}>
                  {isEn ? '+ New Rule' : '+ 新建规则'}
                </button>
              )}
            </div>

            {rules.length === 0 ? (
              <div class="muted" style="text-align:center;padding:32px 12px">
                {isEn
                  ? 'No alert rules configured yet. Use the editor to add your first telemetry rule.'
                  : '暂无告警规则，请在右侧表单创建第一条监控规则。'}
              </div>
            ) : (
              <div style="display:flex;flex-direction:column;gap:8px">
                {rules.map((rule) => {
                  const sm = severityMeta(rule.severity, isEn);
                  const meta = metricById.get(rule.metric);
                  const isEditing = editingRuleId === rule.id;
                  const unit = meta?.unit || '';

                  return (
                    <div
                      key={rule.id}
                      class={`gd-list-row ${isEditing ? 'selected' : ''}`}
                      style={`flex-direction:column;align-items:stretch;gap:7px;padding:10px 12px;${rule.enabled ? '' : 'opacity:0.65'}`}
                    >
                      <div class="row" style="justify-content:space-between;gap:8px">
                        <div class="row" style="gap:7px;min-width:0">
                          <button
                            type="button"
                            class={`btn btn-xs ${rule.enabled ? 'active' : ''}`}
                            disabled={!canEdit}
                            title={!canEdit ? disabledReason : isEn ? 'Toggle enabled state' : '点击启停此规则'}
                            onClick={() => void handleToggleRuleEnabled(rule)}
                          >
                            {rule.enabled ? (isEn ? 'ON' : '启用') : isEn ? 'OFF' : '停用'}
                          </button>
                          <span class={`badge ${sm.badgeCls}`}>{sm.label}</span>
                          <span style="font-weight:700;font-size:1rem">{rule.name}</span>
                        </div>

                        <div class="row" style="gap:5px">
                          <button
                            type="button"
                            class="btn btn-xs"
                            disabled={!canEdit || testingAlert}
                            title={!canEdit ? disabledReason : undefined}
                            onClick={() => void handleTestAlert(rule)}
                          >
                            {isEn ? 'Test' : '测试'}
                          </button>
                          <button
                            type="button"
                            class="btn btn-xs"
                            disabled={!canEdit}
                            title={!canEdit ? disabledReason : undefined}
                            onClick={() => startEditRule(rule)}
                          >
                            {isEn ? 'Edit' : '编辑'}
                          </button>
                          {confirmDeleteRuleId === rule.id ? (
                            <>
                              <button
                                type="button"
                                class="btn btn-xs danger"
                                onClick={() => void handleDeleteRule(rule)}
                              >
                                {isEn ? 'Confirm' : '确认删'}
                              </button>
                              <button
                                type="button"
                                class="btn btn-xs"
                                onClick={() => setConfirmDeleteRuleId(null)}
                              >
                                {isEn ? 'Cancel' : '取消'}
                              </button>
                            </>
                          ) : (
                            <button
                              type="button"
                              class="btn btn-xs danger"
                              disabled={!canEdit}
                              title={!canEdit ? disabledReason : undefined}
                              onClick={() => setConfirmDeleteRuleId(rule.id)}
                            >
                              {isEn ? 'Delete' : '删除'}
                            </button>
                          )}
                        </div>
                      </div>

                      <div class="row" style="justify-content:space-between;gap:8px">
                        <div class="row" style="gap:6px">
                          <span class="gd-pill pill-ok" style="font-size:0.85rem" title={rule.metric}>
                            {meta ? (isEn ? meta.labelEn : meta.labelZh) : rule.metric} {operatorSymbol(rule.operator)} {rule.threshold}
                            {unit ? ` ${unit}` : ''}
                          </span>
                        </div>
                        <div class="muted mono-sm" style="font-size:0.85rem">
                          {isEn ? `Cooldown ${rule.cooldownSec}s` : `冷却 ${rule.cooldownSec} 秒`} ·{' '}
                          {isEn ? `Fired ${rule.triggerCount}x` : `累计触发 ${rule.triggerCount} 次`}
                          {rule.lastTriggeredAt > 0 && ` · ${formatDateTime(rule.lastTriggeredAt).slice(11)}`}
                        </div>
                      </div>
                    </div>
                  );
                })}
              </div>
            )}
          </div>

          {/* Inline Create / Edit Rule Form */}
          <form
            class="card"
            style="flex:4 1 340px;min-width:290px;margin-bottom:0;border-color:rgba(24,224,232,0.4)"
            onSubmit={handleSaveRule}
          >
            <div class="row" style="justify-content:space-between;margin-bottom:10px">
              <h3 style="margin:0">
                {editingRuleId
                  ? isEn
                    ? 'Edit Alert Rule'
                    : '编辑告警规则'
                  : isEn
                    ? 'Create Alert Rule'
                    : '新建告警规则'}
              </h3>
              {editingRuleId && (
                <button type="button" class="btn btn-xs" onClick={resetRuleForm}>
                  {isEn ? 'Cancel Edit' : '取消编辑'}
                </button>
              )}
            </div>

            {!canEdit && (
              <div
                class="muted"
                style="font-size:0.88rem;margin-bottom:10px;padding:7px 10px;border-radius:7px;background:rgba(245,185,66,0.08);border:1px solid rgba(245,185,66,0.3);color:var(--amber)"
              >
                {disabledReason}
              </div>
            )}

            <div class="field">
              <label class="muted" style="font-size:0.88rem">{isEn ? 'Rule Name *' : '规则名称 *'}</label>
              <input
                type="text"
                disabled={!canEdit}
                placeholder={isEn ? 'e.g. Low TPS Warning' : '例如：服务端 TPS 偏低告警'}
                value={formName}
                onInput={(e) => setFormName((e.target as HTMLInputElement).value)}
              />
            </div>

            <div class="field">
              <label class="muted" style="font-size:0.88rem">{isEn ? 'Telemetry Metric' : '监控指标数据源'}</label>
              <select
                disabled={!canEdit}
                value={formMetric}
                onChange={(e) => handleSelectMetric((e.target as HTMLSelectElement).value)}
              >
                {metricsCatalog.map((m) => (
                  <option key={m.metric} value={m.metric}>
                    {isEn ? m.labelEn : m.labelZh}
                  </option>
                ))}
              </select>
              {selectedFormMetricMeta?.source && (
                <div class="row" style="gap:6px;margin-top:2px">
                  <span class="muted mono-sm" style="font-size:0.85rem">
                    {isEn ? 'Source' : '数据源'}: {selectedFormMetricMeta.source}
                  </span>
                  {selectedFormMetricMeta.available !== undefined && (
                    <span
                      class={`badge ${selectedFormMetricMeta.available ? 'b-ok' : 'b-warn'}`}
                      style="font-size:0.85rem;padding:0px 5px"
                    >
                      {selectedFormMetricMeta.available
                        ? isEn
                          ? 'ONLINE'
                          : '已就绪'
                        : isEn
                          ? 'STANDBY'
                          : '待上线'}
                    </span>
                  )}
                </div>
              )}
            </div>

            <div style="display:grid;grid-template-columns:138px 1fr;gap:8px;margin-bottom:12px">
              <div class="field" style="margin-bottom:0">
                <label class="muted" style="font-size:0.88rem">{isEn ? 'Operator' : '比较符'}</label>
                <select
                  disabled={!canEdit}
                  value={formOperator}
                  onChange={(e) => setFormOperator((e.target as HTMLSelectElement).value as AlertOperator)}
                >
                  {OPERATOR_OPTIONS.map((op) => (
                    <option key={op.value} value={op.value}>
                      {isEn ? op.en : op.zh}
                    </option>
                  ))}
                </select>
              </div>
              <div class="field" style="margin-bottom:0">
                <label class="muted" style="font-size:0.88rem">
                  {isEn ? 'Threshold' : '触发阈值'}
                  {selectedFormMetricMeta?.unit ? ` (${selectedFormMetricMeta.unit})` : ''}
                </label>
                <input
                  type="number"
                  step="any"
                  disabled={!canEdit}
                  value={formThreshold}
                  onInput={(e) => setFormThreshold((e.target as HTMLInputElement).value)}
                />
              </div>
            </div>

            <div style="display:grid;grid-template-columns:1fr 1fr;gap:8px;margin-bottom:12px">
              <div class="field" style="margin-bottom:0">
                <label class="muted" style="font-size:0.88rem">{isEn ? 'Severity' : '严重级别'}</label>
                <select
                  disabled={!canEdit}
                  value={formSeverity}
                  onChange={(e) => setFormSeverity((e.target as HTMLSelectElement).value as AlertSeverity)}
                >
                  <option value="info">{isEn ? 'Info' : '提示'}</option>
                  <option value="warn">{isEn ? 'Warning' : '警告'}</option>
                  <option value="error">{isEn ? 'Error' : '严重'}</option>
                </select>
              </div>
              <div class="field" style="margin-bottom:0">
                <label class="muted" style="font-size:0.88rem">{isEn ? 'Cooldown (sec)' : '冷却防抖 (秒)'}</label>
                <input
                  type="number"
                  min={0}
                  max={86400}
                  disabled={!canEdit}
                  value={formCooldown}
                  onInput={(e) => setFormCooldown((e.target as HTMLInputElement).value)}
                />
              </div>
            </div>

            <label class="row" style="gap:7px;cursor:pointer;margin-bottom:14px;font-size:0.95rem">
              <input
                type="checkbox"
                disabled={!canEdit}
                checked={formEnabled}
                onChange={(e) => setFormEnabled((e.target as HTMLInputElement).checked)}
              />
              <span>{isEn ? 'Rule enabled' : '保存后立即启用此规则'}</span>
            </label>

            <div class="row" style="justify-content:flex-end">
              {editingRuleId && (
                <button type="button" class="btn" onClick={resetRuleForm}>
                  {isEn ? 'Reset' : '重置'}
                </button>
              )}
              <button type="submit" class="btn primary" disabled={!canEdit || savingRule}>
                {savingRule
                  ? isEn
                    ? 'Saving…'
                    : '保存中…'
                  : editingRuleId
                    ? isEn
                      ? 'Save Changes'
                      : '保存规则修改'
                    : isEn
                      ? 'Create Rule'
                      : '创建告警规则'}
              </button>
            </div>
          </form>
        </div>
      )}

      {/* TAB 3: NOTIFICATION CHANNELS */}
      {tab === 'channels' && (
        <div style="display:flex;flex-direction:column;gap:14px">
          {!canEdit && (
            <div
              class="card"
              style="margin-bottom:0;border-color:rgba(245,185,66,0.4);color:var(--amber);padding:10px 14px;font-size:0.95rem"
            >
              {disabledReason}
            </div>
          )}

          {/* Card 1: Web Push & Browser Desktop Notification */}
          <div class="card" style="margin-bottom:0">
            <div class="row" style="justify-content:space-between;margin-bottom:10px">
              <h3 style="margin:0">
                {isEn ? 'Web Push & Browser Desktop Notification' : '网页实时推送与浏览器桌面通知'}
              </h3>
              <span class={`badge ${channels.webPushEnabled ? 'b-ok' : ''}`}>
                {channels.webPushEnabled ? (isEn ? 'Server Push ON' : '服务端推送已开') : isEn ? 'Server Push OFF' : '服务端推送已关'}
              </span>
            </div>

            <label class="row" style="gap:8px;cursor:pointer;margin-bottom:10px;font-size:1rem">
              <input
                type="checkbox"
                disabled={!canEdit}
                checked={channels.webPushEnabled}
                onChange={(e) =>
                  setChannels((c) => ({ ...c, webPushEnabled: (e.target as HTMLInputElement).checked }))
                }
              />
              <span>
                {isEn
                  ? 'Publish real-time alerts to connected GridDeck Web sessions (ext.alerts:live)'
                  : '向已连接的 GridDeck 网页会话实时推送告警（主题 ext.alerts:live）'}
              </span>
            </label>

            <label class="row" style="gap:8px;cursor:pointer;margin-bottom:10px;font-size:0.95rem">
              <input
                type="checkbox"
                disabled={!canEdit}
                checked={channels.browserNotifyHint}
                onChange={(e) =>
                  setChannels((c) => ({ ...c, browserNotifyHint: (e.target as HTMLInputElement).checked }))
                }
              />
              <span class="muted">
                {isEn
                  ? 'Recommend browser desktop notifications for connected operators (server hint flag)'
                  : '向已连接网页端建议开启浏览器桌面弹窗通知（服务端提示开关）'}
              </span>
            </label>

            <div
              style="background:#0a1220;border:1px solid var(--border);border-radius:9px;padding:12px 14px"
            >
              <div class="row" style="justify-content:space-between;margin-bottom:8px">
                <div style="font-weight:600;font-size:0.95rem">
                  {isEn ? 'This Browser Desktop Popup (Local Preference)' : '本机浏览器桌面弹窗偏好（本地存储）'}
                </div>
                <span
                  class={`badge ${
                    browserPerm === 'granted' ? 'b-ok' : browserPerm === 'denied' ? 'b-err' : 'b-warn'
                  }`}
                >
                  {browserPerm === 'granted'
                    ? isEn
                      ? 'Permission: Granted'
                      : '浏览器权限：已授权'
                    : browserPerm === 'denied'
                      ? isEn
                        ? 'Permission: Denied'
                        : '浏览器权限：已拦截'
                      : browserPerm === 'unsupported'
                        ? isEn
                          ? 'Notification API Unavailable'
                          : '当前环境不支持弹窗 API'
                        : isEn
                          ? 'Permission: Not Requested'
                          : '浏览器权限：未申请'}
                </span>
              </div>

              <div class="row" style="justify-content:space-between;gap:10px">
                <label class="row" style="gap:7px;cursor:pointer;font-size:0.95rem">
                  <input
                    type="checkbox"
                    checked={browserOptIn}
                    onChange={(e) => handleToggleBrowserOptIn((e.target as HTMLInputElement).checked)}
                  />
                  <span>
                    {isEn
                      ? 'Enable native desktop popups in this browser (stored locally)'
                      : '在本浏览器开启原生桌面告警弹窗（仅保存在本机浏览器）'}
                  </span>
                </label>

                <div class="row" style="gap:6px">
                  <button
                    type="button"
                    class="btn btn-xs"
                    disabled={browserPerm === 'unsupported'}
                    onClick={() => void handleRequestBrowserPermission()}
                  >
                    {isEn ? 'Request Permission' : '申请浏览器通知权限'}
                  </button>
                  <button
                    type="button"
                    class="btn btn-xs primary"
                    disabled={browserPerm === 'unsupported'}
                    onClick={handleLocalTestPopup}
                  >
                    {isEn ? 'Local Test Popup' : '本地测试弹窗'}
                  </button>
                </div>
              </div>
            </div>
          </div>

          {/* Card 2: In-Game Chat Broadcast */}
          <div class="card" style="margin-bottom:0">
            <div class="row" style="justify-content:space-between;margin-bottom:8px">
              <h3 style="margin:0">{isEn ? 'In-Game Chat Broadcast' : '游戏内聊天广播通知'}</h3>
              <span class={`badge ${channels.inGameChatEnabled ? 'b-ok' : ''}`}>
                {channels.inGameChatEnabled ? (isEn ? 'ENABLED' : '已启用') : isEn ? 'DISABLED' : '未启用'}
              </span>
            </div>

            <label class="row" style="gap:8px;cursor:pointer;margin-bottom:8px;font-size:1rem">
              <input
                type="checkbox"
                disabled={!canEdit}
                checked={channels.inGameChatEnabled}
                onChange={(e) =>
                  setChannels((c) => ({ ...c, inGameChatEnabled: (e.target as HTMLInputElement).checked }))
                }
              />
              <span>
                {isEn
                  ? 'Broadcast triggered alerts to online Minecraft players'
                  : '告警触发时同步广播至游戏内聊天栏与网页聊天频道'}
              </span>
            </label>
            <div class="muted" style="font-size:0.92rem">
              {isEn
                ? 'Routes through Core ContractBus contract social.broadcast.v1 (integrating with ext.social without cross-extension coupling), with safe server-thread chat fallback.'
                : '通过 Core ContractBus 公开契约 social.broadcast.v1 与 ext.social 联动（零跨扩展直接耦合），若未启用社交扩展则安全回退主线程游戏内广播。'}
            </div>
          </div>

          {/* Card 3: Encrypted HTTP Webhook */}
          <div class="card" style="margin-bottom:0">
            <div class="row" style="justify-content:space-between;margin-bottom:10px">
              <div class="row" style="gap:8px">
                <h3 style="margin:0">{isEn ? 'Generic HTTP Webhook' : '通用 HTTP Webhook 通道'}</h3>
                <span class="badge b-info" style="display:inline-flex;align-items:center;gap:4px">
                  <ShieldIcon size={12} />
                  <span>{isEn ? 'AES-256-GCM SecretVault' : 'AES-256-GCM 加密存储'}</span>
                </span>
              </div>
              <span class={`gd-pill ${channels.webhookConfigured ? 'pill-ok' : 'pill-warn'}`}>
                {channels.webhookConfigured
                  ? isEn
                    ? 'URL Encrypted'
                    : '已配置加密密钥'
                  : isEn
                    ? 'Not Configured'
                    : '未配置地址'}
              </span>
            </div>

            <div style="display:grid;grid-template-columns:repeat(auto-fit,minmax(220px,1fr));gap:12px;margin-bottom:12px">
              <div class="field" style="margin-bottom:0">
                <label class="muted" style="font-size:0.88rem">{isEn ? 'Webhook Delivery' : '通道开关'}</label>
                <label
                  class="row"
                  style="gap:7px;cursor:pointer;padding:7px 10px;border:1px solid var(--border);border-radius:7px;background:#0b1220"
                >
                  <input
                    type="checkbox"
                    disabled={!canEdit}
                    checked={channels.webhookEnabled}
                    onChange={(e) =>
                      setChannels((c) => ({ ...c, webhookEnabled: (e.target as HTMLInputElement).checked }))
                    }
                  />
                  <span>{isEn ? 'Enable async HTTP POST' : '启用异步 Webhook 投递'}</span>
                </label>
              </div>

              <div class="field" style="margin-bottom:0">
                <label class="muted" style="font-size:0.88rem">{isEn ? 'Payload Template' : '请求体模板'}</label>
                <select
                  disabled={!canEdit}
                  value={channels.webhookTemplate}
                  onChange={(e) =>
                    setChannels((c) => ({
                      ...c,
                      webhookTemplate: (e.target as HTMLSelectElement).value as WebhookTemplate
                    }))
                  }
                >
                  <option value="generic">{isEn ? 'Generic JSON' : '通用 JSON'}</option>
                  <option value="discord">{isEn ? 'Discord Webhook' : 'Discord 机器人'}</option>
                  <option value="feishu">{isEn ? 'Feishu / Lark Bot' : '飞书机器人'}</option>
                  <option value="dingtalk">{isEn ? 'DingTalk Bot' : '钉钉机器人'}</option>
                </select>
              </div>

              <div class="field" style="margin-bottom:0">
                <label class="muted" style="font-size:0.88rem">{isEn ? 'Minimum Severity' : '最低推送级别'}</label>
                <select
                  disabled={!canEdit}
                  value={channels.minWebhookSeverity}
                  onChange={(e) =>
                    setChannels((c) => ({
                      ...c,
                      minWebhookSeverity: (e.target as HTMLSelectElement).value as AlertSeverity
                    }))
                  }
                >
                  <option value="info">{isEn ? 'Info & above' : '提示及以上'}</option>
                  <option value="warn">{isEn ? 'Warn & Error' : '警告及严重'}</option>
                  <option value="error">{isEn ? 'Error only' : '仅严重告警'}</option>
                </select>
              </div>
            </div>

            {channels.webhookConfigured && (
              <div class="gd-list-row" style="margin-bottom:12px">
                <div style="min-width:0">
                  <div class="muted" style="font-size:0.85rem">
                    {isEn
                      ? 'Stored Masked Webhook (plaintext is never returned to browser):'
                      : '当前已加密保存的脱敏地址（服务端永不回传明文）：'}
                  </div>
                  <div class="mono-sm c-cyan" style="margin-top:2px;word-break:break-all">
                    {channels.webhookMasked || '********'}
                  </div>
                </div>
                {isOp && (
                  <button
                    type="button"
                    class="btn btn-xs danger"
                    disabled={!canOpEdit || savingChannels}
                    onClick={() => void handleClearWebhookSecret()}
                  >
                    {isEn ? 'Clear Secret' : '清除密钥'}
                  </button>
                )}
              </div>
            )}

            <div class="field" style="margin-bottom:12px">
              <div class="row" style="justify-content:space-between">
                <label class="muted" style="font-size:0.88rem">
                  {isEn
                    ? 'Set / Replace Webhook URL (Admin Only)'
                    : '设置 / 更新 Webhook URL（仅管理员可编辑）'}
                </label>
                {!isOp && (
                  <span class="badge b-warn" style="font-size:0.85rem">
                    {isEn ? 'Admin Required' : '需要管理员权限'}
                  </span>
                )}
              </div>
              <input
                type="password"
                autocomplete="off"
                disabled={!canOpEdit}
                placeholder={
                  !isOp
                    ? isEn
                      ? 'Only server operators (OP) can set or replace the encrypted Webhook URL'
                      : '仅服务器管理员可写入或替换加密 Webhook 地址'
                    : channels.webhookConfigured
                      ? isEn
                        ? 'Leave blank to keep existing encrypted URL, or enter https://… / http://127.0.0.1:…'
                        : '留空则保留现有加密密钥；输入新地址（https://… 或 http://127.0.0.1:…）即可覆盖'
                      : 'https://... 或 http://127.0.0.1:...'
                }
                value={webhookUrlInput}
                onInput={(e) => setWebhookUrlInput((e.target as HTMLInputElement).value)}
              />
              <span class="muted" style="font-size:0.85rem">
                {isEn
                  ? 'Enforces https:// or loopback http://127.0.0.1 / localhost; dispatched asynchronously with a 5s timeout (never blocks MC server tick).'
                  : '强制校验 https:// 或本机回环地址，纯 Java 异步 POST 且 5 秒超时保护，绝不阻塞 MC 主线程。'}
              </span>
            </div>

            <div class="row" style="justify-content:flex-end;gap:8px">
              <button
                type="button"
                class="btn primary"
                disabled={!canEdit || savingChannels}
                title={!canEdit ? disabledReason : undefined}
                onClick={() => void handleSaveChannels()}
              >
                {savingChannels
                  ? isEn
                    ? 'Saving…'
                    : '保存中…'
                  : isEn
                    ? 'Save Channel Settings'
                    : '保存通道设置'}
              </button>
            </div>
          </div>

          {/* Card 4: QQ Group Bot Reserved SPI Slot Callout */}
          <div
            class="card"
            style="margin-bottom:0;border-style:dashed;border-color:rgba(96,165,250,0.45);background:rgba(96,165,250,0.05)"
          >
            <div class="row" style="justify-content:space-between;gap:10px;margin-bottom:6px">
              <div class="row" style="gap:8px">
                <span class="badge b-info">{isEn ? 'CORE SPI RESERVED' : '核心 SPI 预留位'}</span>
                <strong style="font-size:1rem">
                  {isEn ? 'QQ Group Bot Integration' : 'QQ 群机器人通道说明'}
                </strong>
              </div>
              {isOp && onNavigate && (
                <button
                  type="button"
                  class="btn btn-xs"
                  onClick={() => onNavigate('admin', { adminTab: 'qq' })}
                >
                  {isEn ? 'Open Admin Console QQ Slot →' : '查看管理控制台 QQ 预留位 →'}
                </button>
              )}
            </div>
            <div class="muted" style="font-size:0.92rem;line-height:1.5">
              {isEn
                ? 'QQ Group Bot remains strictly in the Core Admin Console reserved SPI slot and is never silently faked inside ext.alerts. To route alerts to external messaging services today, configure the encrypted HTTP Webhook channel above.'
                : 'QQ 群机器人严格保留在 Core 管理控制台的专属 SPI 扩展槽位中，本告警引擎绝不伪造未接入的 QQ 通道。如需推送至外部 IM，请使用上方 AES-256-GCM 加密的通用 HTTP Webhook（支持 Discord / 飞书 / 钉钉 / 通用 JSON）。'}
            </div>
          </div>
        </div>
      )}
    </div>
  );
}
