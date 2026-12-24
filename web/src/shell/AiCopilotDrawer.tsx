import { useEffect, useRef, useState } from 'preact/hooks';
import { SemiGauge } from '../components/BentoCharts';
import { GridDeckSocket } from '../core/GridDeckSocket';
import { tr } from '../core/i18n';
import { loadPersonalAiKey } from '../core/notify';
import { UiLang } from '../core/panelRegistry';
import { asArr, asBool, asRec, asStr } from '../core/parse';
import { asOptionalNum, MarkdownView } from '../panels/ai/AiMarkdownView';
import { Icon } from './icons';

export interface AiCopilotDrawerProps {
  socket: GridDeckSocket;
  lang: UiLang;
  activeBridgeId: string;
  aiEnabled: boolean;
  isGuest?: boolean;
  browsingMode?: boolean;
  onClose: () => void;
  onOpenFullAi: () => void;
}

type LlmProtocol = 'openai' | 'gemini' | 'anthropic';

interface PersonalEndpointMeta {
  protocol: LlmProtocol;
  baseUrl: string;
  model: string;
}

interface BriefingSnapshot {
  tps?: number;
  mspt?: number;
  briefingAlerts?: string[];
  briefingAlertCount?: number;
  gtIssues?: number;
  summaryText: string;
  generatedAt: number;
}

interface CopilotTurn {
  id: string;
  role: 'user' | 'assistant';
  content: string;
  ts: number;
  provider?: string;
  model?: string;
  toolCount?: number;
  isError?: boolean;
}

interface QuickChipDef {
  id: string;
  labelZh: string;
  labelEn: string;
  promptZh: string;
  promptEn: string;
  icon: string;
}

const PERSONAL_CFG_KEY = 'griddeck_ai_personal_cfg';

const PROTOCOL_DEFAULTS: Record<LlmProtocol, { baseUrl: string; model: string }> = {
  openai: { baseUrl: 'https://api.openai.com/v1', model: 'gpt-4o-mini' },
  gemini: { baseUrl: 'https://generativelanguage.googleapis.com', model: 'gemini-2.5-flash' },
  anthropic: { baseUrl: 'https://api.anthropic.com', model: 'claude-3-5-sonnet-latest' }
};

const QUICK_CHIPS: QuickChipDef[] = [
  {
    id: 'health',
    labelZh: '全服健康体检',
    labelEn: 'Base Health Check',
    promptZh: '请对当前服务器 TPS、MSPT、电力与产线做一次全服健康体检，并指出优先排查项。',
    promptEn: 'Run a full base health check on server TPS, MSPT, power grid, and production lines, and list top priorities.',
    icon: 'activity'
  },
  {
    id: 'gt-abnormal',
    labelZh: '查异常 GT 机器',
    labelEn: 'Check Abnormal GT',
    promptZh: '请检查当前所有异常、停机或存在维护问题的 GT 机器，并按严重程度给出排查建议。',
    promptEn: 'Check all abnormal, stalled, or maintenance-needed GregTech machines and prioritize troubleshooting steps.',
    icon: 'gt'
  },
  {
    id: 'ae-bottleneck',
    labelZh: '查 AE 合成堵塞',
    labelEn: 'Check AE Bottlenecks',
    promptZh: '请排查当前 AE2 合成 CPU 队列与卡住的合成任务，分析缺少的原料或瓶颈节点。',
    promptEn: 'Inspect current AE2 crafting CPUs and stuck crafting jobs, and identify missing materials or bottlenecks.',
    icon: 'cpus'
  },
  {
    id: 'power-balance',
    labelZh: '分析电网供需',
    labelEn: 'Analyze Power Grid',
    promptZh: '请分析当前无线电网与 LSC 储电的输入输出供需趋势，评估潜在断电风险。',
    promptEn: 'Analyze current wireless EU and LSC power input/output balance and flag any blackout risks.',
    icon: 'power'
  }
];

function normalizeProtocol(raw: unknown): LlmProtocol {
  const s = asStr(raw, 'openai').toLowerCase().trim();
  if (s === 'gemini' || s === 'google') return 'gemini';
  if (s === 'anthropic' || s === 'claude') return 'anthropic';
  return 'openai';
}

function loadPersonalEndpointMeta(): PersonalEndpointMeta {
  try {
    const raw = localStorage.getItem(PERSONAL_CFG_KEY);
    if (raw) {
      const r = asRec(JSON.parse(raw));
      const protocol = normalizeProtocol(r.protocol);
      const defaults = PROTOCOL_DEFAULTS[protocol];
      return {
        protocol,
        baseUrl: asStr(r.baseUrl, defaults.baseUrl).trim() || defaults.baseUrl,
        model: asStr(r.model, defaults.model).trim() || defaults.model
      };
    }
  } catch {
    // ignore storage errors
  }
  return {
    protocol: 'openai',
    baseUrl: PROTOCOL_DEFAULTS.openai.baseUrl,
    model: PROTOCOL_DEFAULTS.openai.model
  };
}

function parseBriefingSnapshot(rawPayload: unknown): BriefingSnapshot {
  const p = asRec(rawPayload);
  const metrics = asRec(p.metrics);
  const perf = asRec(metrics.perf ?? metrics.vitals ?? metrics.server);
  const gt = asRec(metrics.gt ?? metrics.power ?? metrics.gtPower);

  const tps = asOptionalNum(metrics.tps ?? perf.tps ?? metrics.serverTps);
  const mspt = asOptionalNum(metrics.mspt ?? perf.mspt ?? metrics.serverMspt);

  // AiToolOrchestrator.buildBaseBriefing emits `metrics.alerts` as List<String> (D4/D5).
  let briefingAlerts: string[] | undefined;
  let briefingAlertCount: number | undefined;
  if (Array.isArray(metrics.alerts)) {
    briefingAlerts = metrics.alerts
      .map((item) => (typeof item === 'string' ? item.trim() : asStr(asRec(item).message ?? asRec(item).title, '').trim()))
      .filter(Boolean);
    briefingAlertCount = briefingAlerts.length;
  } else if (metrics.alerts && typeof metrics.alerts === 'object') {
    const alertObj = asRec(metrics.alerts);
    const cnt = asOptionalNum(alertObj.unackedCount ?? alertObj.activeCount ?? alertObj.unacked ?? alertObj.count);
    if (cnt !== undefined) {
      briefingAlertCount = Math.max(0, Math.round(cnt));
    }
  } else {
    const explicit = asOptionalNum(metrics.briefingAlertCount ?? metrics.alertCount ?? metrics.alertsCount);
    if (explicit !== undefined) {
      briefingAlertCount = Math.max(0, Math.round(explicit));
    }
  }

  const gtIssues = asOptionalNum(
    metrics.gtIssueCount ??
      metrics.gtIssues ??
      metrics.gtMachineIssues ??
      metrics.machineIssues ??
      metrics.faultyMachines ??
      gt.issueCount ??
      gt.abnormalMachineCount ??
      gt.issuesCount ??
      gt.faultyMachines ??
      gt.issues
  );

  return {
    tps,
    mspt,
    briefingAlerts,
    briefingAlertCount,
    gtIssues: gtIssues !== undefined ? Math.max(0, Math.round(gtIssues)) : undefined,
    summaryText: asStr(p.summaryMarkdown ?? p.summary ?? p.markdown, '').trim(),
    generatedAt: asOptionalNum(p.generatedAt) ?? Date.now()
  };
}

/**
 * Computes deduplicated base health score from briefing telemetry (D5):
 * - Returns `score: null` when critical vitals (`tps` and `mspt`) are missing (never returns 100% on missing inputs).
 * - Deduplicates `briefingAlerts` entries already reflected in TPS or GT issue penalties so one fault is never penalized twice.
 */
function computeBaseHealth(snap: BriefingSnapshot | null): {
  score: number | null;
  color: string;
  statusZh: string;
  statusEn: string;
} {
  if (!snap) {
    return { score: null, color: 'var(--muted)', statusZh: '待检测', statusEn: 'Pending' };
  }
  if (snap.tps === undefined && snap.mspt === undefined) {
    return { score: null, color: 'var(--muted)', statusZh: '数据不足', statusEn: 'Unknown' };
  }
  let score = 100;
  const hasTpsPenalty = snap.tps !== undefined && snap.tps < 20;
  if (hasTpsPenalty && snap.tps !== undefined) {
    score -= Math.min(55, (20 - snap.tps) * 4.5);
  }
  if (snap.mspt !== undefined && snap.mspt > 35) {
    score -= Math.min(30, (snap.mspt - 35) * 0.85);
  }
  const hasGtPenalty = snap.gtIssues !== undefined && snap.gtIssues > 0;
  if (hasGtPenalty && snap.gtIssues !== undefined) {
    score -= Math.min(25, snap.gtIssues * 4);
  }
  if (snap.briefingAlerts !== undefined) {
    let extraAlerts = 0;
    for (const msg of snap.briefingAlerts) {
      const coveredByTps = hasTpsPenalty && /\bTPS\b/i.test(msg);
      const coveredByGt = hasGtPenalty && /(GT\s*机器|GT\s*machines|异常\/维护中\s*GT)/i.test(msg);
      if (!coveredByTps && !coveredByGt) {
        extraAlerts++;
      }
    }
    if (extraAlerts > 0) {
      score -= Math.min(30, extraAlerts * 10);
    }
  } else if (snap.briefingAlertCount !== undefined && snap.briefingAlertCount > 0) {
    score -= Math.min(25, snap.briefingAlertCount * 5);
  }

  const clamped = Math.max(0, Math.min(100, Math.round(score)));
  if (clamped >= 85) {
    return { score: clamped, color: 'var(--green)', statusZh: '运行良好', statusEn: 'Optimal' };
  }
  if (clamped >= 60) {
    return { score: clamped, color: 'var(--amber)', statusZh: '需要关注', statusEn: 'Degraded' };
  }
  return { score: clamped, color: 'var(--red)', statusZh: '异常预警', statusEn: 'Critical' };
}

function makeTurnId(prefix: string): string {
  return `${prefix}-${Date.now()}-${Math.random().toString(36).slice(2, 7)}`;
}

function formatClock(ts: number): string {
  try {
    const d = new Date(ts);
    const hh = String(d.getHours()).padStart(2, '0');
    const mm = String(d.getMinutes()).padStart(2, '0');
    return `${hh}:${mm}`;
  } catch {
    return '';
  }
}

export function AiCopilotDrawer({
  socket,
  lang,
  activeBridgeId,
  aiEnabled,
  isGuest = false,
  browsingMode = false,
  onClose,
  onOpenFullAi
}: AiCopilotDrawerProps) {
  const [briefing, setBriefing] = useState<BriefingSnapshot | null>(null);
  const [briefingLoading, setBriefingLoading] = useState(false);
  const [briefingErr, setBriefingErr] = useState('');

  const [turns, setTurns] = useState<CopilotTurn[]>([]);
  const [input, setInput] = useState('');
  const [sending, setSending] = useState(false);

  const feedRef = useRef<HTMLDivElement | null>(null);
  const turnsRef = useRef<CopilotTurn[]>(turns);
  turnsRef.current = turns;
  const bridgeIdRef = useRef(activeBridgeId);
  bridgeIdRef.current = activeBridgeId;
  const langRef = useRef(lang);
  langRef.current = lang;
  const fetchedOnceRef = useRef(false);
  const aliveRef = useRef(true);

  const hasPersonalKey = Boolean(loadPersonalAiKey());

  async function fetchBriefing() {
    if (!aiEnabled) return;
    const curLang = langRef.current;
    if (!socket.isOpen) {
      setBriefingErr(tr(curLang, 'WebSocket 尚未就绪', 'WebSocket not connected yet'));
      return;
    }
    setBriefingLoading(true);
    setBriefingErr('');
    try {
      const res = await socket.request(
        'ext.ai.briefing',
        {
          payload: {
            lang: curLang === 'en' ? 'en' : 'zh',
            bridgeId: bridgeIdRef.current || ''
          }
        },
        15000
      );
      if (!aliveRef.current) return;
      setBriefing(parseBriefingSnapshot(res.payload));
    } catch (e) {
      if (!aliveRef.current) return;
      setBriefingErr(e instanceof Error ? e.message : String(e));
    } finally {
      if (aliveRef.current) {
        setBriefingLoading(false);
      }
    }
  }

  // Fetch ext.ai.briefing ONCE on mount (or once socket connects) — zero aggressive polling
  useEffect(() => {
    aliveRef.current = true;
    fetchedOnceRef.current = false;

    if (aiEnabled && socket.isOpen) {
      fetchedOnceRef.current = true;
      void fetchBriefing();
    }

    const offStatus = socket.onStatus((st) => {
      if (st === 'open' && aiEnabled && !fetchedOnceRef.current && aliveRef.current) {
        fetchedOnceRef.current = true;
        void fetchBriefing();
      }
    });

    return () => {
      aliveRef.current = false;
      offStatus();
    };
  }, [aiEnabled]);

  useEffect(() => {
    const el = feedRef.current;
    if (el) {
      el.scrollTop = el.scrollHeight;
    }
  }, [turns.length, sending]);

  async function sendPrompt(rawText: string) {
    const trimmed = rawText.trim();
    if (!trimmed || sending) return;

    if (!aiEnabled) {
      setTurns((prev) => [
        ...prev,
        {
          id: makeTurnId('sys'),
          role: 'assistant',
          content: tr(
            lang,
            'AI 扩展（`ext.ai`）当前未启用，无法执行在线推理。请联系 OP 在管理控制台启用。',
            'The AI extension (`ext.ai`) is currently disabled. Ask an OP to enable it in the Admin Console.'
          ),
          ts: Date.now(),
          isError: true
        }
      ]);
      return;
    }

    if (!socket.isOpen) {
      setTurns((prev) => [
        ...prev,
        {
          id: makeTurnId('err'),
          role: 'assistant',
          content: tr(lang, '当前 WebSocket 连接未建立，请稍后重试。', 'WebSocket is disconnected. Please retry once connected.'),
          ts: Date.now(),
          isError: true
        }
      ]);
      return;
    }

    const userTurn: CopilotTurn = {
      id: makeTurnId('u'),
      role: 'user',
      content: trimmed,
      ts: Date.now()
    };
    const prior = turnsRef.current;
    setTurns((prev) => [...prev, userTurn]);
    setInput('');
    setSending(true);

    try {
      const personalKey = loadPersonalAiKey();
      let res: Record<string, unknown>;

      if (personalKey) {
        const meta = loadPersonalEndpointMeta();
        const historyTurns = prior
          .filter((item) => !item.isError && item.content.trim())
          .slice(-6)
          .map((item) => ({
            role: item.role,
            content: item.content.slice(0, 1200)
          }));
        res = await socket.request(
          'ext.ai.chat',
          {
            payload: {
              mode: 'personal_proxy',
              message: trimmed,
              history: historyTurns,
              lang: lang === 'en' ? 'en' : 'zh',
              bridgeId: activeBridgeId || '',
              ephemeralConfig: {
                protocol: meta.protocol,
                baseUrl: meta.baseUrl,
                model: meta.model,
                apiKey: personalKey
              }
            }
          },
          70000
        );
      } else {
        res = await socket.request(
          'ext.ai.chat',
          {
            payload: {
              mode: 'server',
              message: trimmed,
              lang: lang === 'en' ? 'en' : 'zh',
              bridgeId: activeBridgeId || ''
            }
          },
          45000
        );
      }

      if (!aliveRef.current) return;
      const p = asRec(res.payload);
      const replyRaw = p.reply ?? p.text ?? (typeof p.message === 'string' ? p.message : asRec(p.message).text);
      const reply = asStr(replyRaw, '').trim() || tr(lang, '（AI 未返回文本内容）', '(Empty AI response)');
      const provider = asStr(p.providerUsed, personalKey ? 'personal-proxy' : 'server');
      const model = asStr(p.modelUsed, '') || undefined;
      const usedFallback = asBool(p.usedFallback, false);
      const toolTrace = asArr(p.toolTrace).map((x) => asStr(x, '').trim()).filter(Boolean);

      setTurns((prev) => [
        ...prev,
        {
          id: makeTurnId('a'),
          role: 'assistant',
          content: reply,
          ts: Date.now(),
          provider: usedFallback ? `${provider} (fallback)` : provider,
          model,
          toolCount: toolTrace.length > 0 ? toolTrace.length : undefined
        }
      ]);
    } catch (e) {
      if (!aliveRef.current) return;
      const errMsg = e instanceof Error ? e.message : String(e);
      setTurns((prev) => [
        ...prev,
        {
          id: makeTurnId('err'),
          role: 'assistant',
          content: errMsg,
          ts: Date.now(),
          isError: true
        }
      ]);
    } finally {
      if (aliveRef.current) {
        setSending(false);
      }
    }
  }

  function handleKeyDown(e: KeyboardEvent) {
    if (e.key === 'Enter' && !e.shiftKey && !e.isComposing) {
      e.preventDefault();
      void sendPrompt(input);
    }
  }

  const health = computeBaseHealth(briefing);
  const tpsVal = briefing?.tps;
  const msptVal = briefing?.mspt;
  const briefingAlertCount = briefing?.briefingAlertCount;
  const briefingAlertItems = briefing?.briefingAlerts || [];
  const tpsColor =
    tpsVal === undefined ? 'var(--muted)' : tpsVal >= 19 ? 'var(--green)' : tpsVal >= 16 ? 'var(--amber)' : 'var(--red)';
  const msptColor =
    msptVal === undefined ? 'var(--muted)' : msptVal <= 35 ? 'var(--green)' : msptVal <= 50 ? 'var(--amber)' : 'var(--red)';
  const alertsColor =
    briefingAlertCount === undefined
      ? 'var(--muted)'
      : briefingAlertCount === 0
        ? 'var(--green)'
        : briefingAlertCount <= 2
          ? 'var(--amber)'
          : 'var(--red)';

  const subLabel = !aiEnabled
    ? tr(lang, 'AI 扩展未启用', 'ext.ai disabled')
    : briefingLoading
      ? tr(lang, '正在采样遥测…', 'Sampling telemetry…')
      : briefing
        ? tr(lang, health.statusZh, health.statusEn)
        : tr(lang, '点击刷新采样', 'Click refresh');

  return (
    <>
      <div class="gd-copilot-backdrop" onClick={onClose} aria-hidden="true" />
      <aside
        class="gd-copilot-drawer"
        aria-label={tr(lang, 'GridDeck AI 工业副驾驶', 'GridDeck AI Industrial Copilot')}
      >
      {/* Top Header */}
      <div class="gd-copilot-header">
        <div style="display:flex;align-items:center;gap:9px;min-width:0;flex:1">
          <span
            aria-hidden="true"
            style="width:30px;height:30px;border-radius:10px;display:inline-flex;align-items:center;justify-content:center;flex-shrink:0;background:radial-gradient(circle at 30% 25%, var(--accent-dim), transparent 72%), var(--slot-bg);border:1px solid var(--accent);color:var(--accent);box-shadow:0 0 12px var(--accent-dim)"
          >
            <Icon name="spark" size={15} />
          </span>
          <div style="min-width:0;line-height:1.2">
            <div style="font-weight:700;font-size:0.96rem;color:var(--text);white-space:nowrap;overflow:hidden;text-overflow:ellipsis">
              {tr(lang, 'GridDeck AI 副驾驶', 'AI Copilot')}
            </div>
            <div style="display:flex;align-items:center;gap:5px;margin-top:2px">
              <span
                style={`width:6px;height:6px;border-radius:50%;background:${aiEnabled ? 'var(--green)' : 'var(--muted)'};box-shadow:${aiEnabled ? '0 0 6px var(--green)' : 'none'}`}
              />
              <span class="muted" style="font-size:0.76rem;white-space:nowrap;overflow:hidden;text-overflow:ellipsis">
                {!aiEnabled
                  ? tr(lang, '扩展未启用', 'Extension Offline')
                  : hasPersonalKey
                    ? tr(lang, '个人临时密钥模式', 'Personal Key Proxy')
                    : tr(lang, '服务端共享中枢', 'Server Shared AI')}
              </span>
            </div>
          </div>
        </div>

        <div style="display:flex;align-items:center;gap:4px;flex-shrink:0">
          <button
            type="button"
            class="btn btn-xs"
            title={tr(lang, '跳转完整 AI 助手工作台', 'Open Full AI Assistant')}
            onClick={onOpenFullAi}
          >
            <Icon name="externalLink" size={12} />
            <span>{tr(lang, '完整版', 'Full')}</span>
          </button>
          <button
            type="button"
            class="btn btn-icon"
            aria-label={tr(lang, '关闭 AI 副驾驶', 'Close AI Copilot')}
            title={tr(lang, '关闭 AI 副驾驶', 'Close AI Copilot')}
            onClick={onClose}
          >
            <Icon name="close" size={14} />
          </button>
        </div>
      </div>

      {/* Scrollable Body */}
      <div class="gd-copilot-body" ref={feedRef}>
        {/* Status Notices for Disabled AI or Guest / Read-only */}
        {!aiEnabled && (
          <div
            style="padding:9px 11px;border-radius:var(--radius-md, 8px);border:1px solid var(--border-strong);border-left:3px solid var(--amber);background:var(--slot-bg);font-size:0.84rem;color:var(--text)"
          >
            <div style="font-weight:700;color:var(--amber);margin-bottom:3px">
              {tr(lang, 'AI 扩展未启用', 'AI Extension Unavailable')}
            </div>
            <div class="muted" style="font-size:0.82rem;line-height:1.45">
              {tr(
                lang,
                '当前服务端未启用 ext.ai 扩展，副驾驶遥测与对话已自动静默停用。OP 可前往「管理控制台」开启。',
                'The ext.ai extension is disabled on this server. Ask an OP to enable it in the Admin Console.'
              )}
            </div>
          </div>
        )}

        {aiEnabled && (isGuest || browsingMode) && (
          <div
            style="padding:7px 10px;border-radius:var(--radius-md, 8px);border:1px solid var(--border);border-left:3px solid var(--cyan);background:var(--slot-bg);font-size:0.8rem;color:var(--muted)"
          >
            {isGuest
              ? tr(
                  lang,
                  '当前为访客只读身份：可查看简报与诊断问答，基地写入指令已被安全限制。',
                  'Guest read-only role: telemetry Q&A available; write commands are restricted.'
                )
              : tr(
                  lang,
                  '只读浏览模式已开启：可随时诊断分析，写操作将在完整版确认前被拦截。',
                  'Read-only browsing mode active: diagnostics work normally; write commands are blocked.'
                )}
          </div>
        )}

        {/* Base Health Card */}
        <section
          style="background:var(--panel-alt);border:1px solid var(--border);border-radius:var(--radius-md, 10px);padding:10px 11px;display:flex;flex-direction:column;gap:8px"
        >
          <div style="display:flex;align-items:center;justify-content:space-between;gap:6px">
            <span style="font-size:0.82rem;font-weight:700;color:var(--text);display:inline-flex;align-items:center;gap:5px">
              <Icon name="activity" size={13} />
              <span>{tr(lang, '基地综合健康度', 'Base Health Score')}</span>
            </span>
            <div style="display:flex;align-items:center;gap:6px">
              {briefing && (
                <span class="muted mono-sm" style="font-size:0.74rem">
                  {formatClock(briefing.generatedAt)}
                </span>
              )}
              <button
                type="button"
                class="btn btn-icon"
                style="min-width:24px;min-height:24px;padding:3px"
                disabled={!aiEnabled || briefingLoading}
                title={tr(lang, '手动刷新基地健康简报', 'Refresh base health briefing')}
                aria-label={tr(lang, '手动刷新基地健康简报', 'Refresh base health briefing')}
                onClick={() => void fetchBriefing()}
              >
                <Icon name="refresh" size={12} />
              </button>
            </div>
          </div>

          <div style="display:flex;justify-content:center;padding:2px 0">
            <SemiGauge
              percent={health.score !== null ? health.score : 0}
              valueText={health.score !== null ? `${health.score}%` : '--'}
              label={tr(lang, '健康评分', 'Health')}
              subLabel={subLabel}
              color={health.color}
              size={146}
            />
          </div>

          {/* 3-Stat Strip: TPS / MSPT / Briefing Alerts (D5: separated from GT faults and Alert Center) */}
          <div style="display:grid;grid-template-columns:repeat(3, minmax(0, 1fr));gap:6px">
            <div style="background:var(--slot-bg);border:1px solid var(--border);border-radius:var(--radius-sm, 6px);padding:6px 7px;text-align:center">
              <div class="muted" style="font-size:0.72rem;line-height:1.1">TPS</div>
              <div class="mono-sm" style={`font-weight:800;font-size:0.92rem;margin-top:2px;color:${tpsColor}`}>
                {tpsVal !== undefined ? tpsVal.toFixed(1) : '--'}
              </div>
            </div>
            <div style="background:var(--slot-bg);border:1px solid var(--border);border-radius:var(--radius-sm, 6px);padding:6px 7px;text-align:center">
              <div class="muted" style="font-size:0.72rem;line-height:1.1">MSPT</div>
              <div class="mono-sm" style={`font-weight:800;font-size:0.92rem;margin-top:2px;color:${msptColor}`}>
                {msptVal !== undefined ? `${msptVal.toFixed(1)}ms` : '--'}
              </div>
            </div>
            <div style="background:var(--slot-bg);border:1px solid var(--border);border-radius:var(--radius-sm, 6px);padding:6px 7px;text-align:center">
              <div class="muted" style="font-size:0.72rem;line-height:1.1">
                {tr(lang, '简报告警', 'Briefing Alerts')}
              </div>
              <div
                data-copilot-stat="briefing-alerts"
                class="mono-sm"
                style={`font-weight:800;font-size:0.92rem;margin-top:2px;color:${alertsColor}`}
              >
                {briefingAlertCount !== undefined
                  ? String(briefingAlertCount)
                  : briefing
                    ? tr(lang, '未知', 'Unknown')
                    : '--'}
              </div>
            </div>
          </div>

          {briefingAlertItems.length > 0 && (
            <div style="display:flex;flex-direction:column;gap:4px">
              {briefingAlertItems.slice(0, 4).map((msg, idx) => (
                <div
                  key={`${idx}-${msg}`}
                  style="font-size:0.76rem;padding:4px 8px;border-radius:var(--radius-sm, 6px);background:rgba(240, 173, 56, 0.12);border:1px solid rgba(240, 173, 56, 0.36);color:var(--amber);line-height:1.35;word-break:break-word"
                >
                  {msg}
                </div>
              ))}
            </div>
          )}

          {briefing?.gtIssues !== undefined && briefing.gtIssues > 0 && (
            <div
              style="display:flex;align-items:center;justify-content:space-between;font-size:0.78rem;padding:4px 8px;border-radius:var(--radius-sm, 6px);background:rgba(239, 100, 97, 0.12);border:1px solid rgba(239, 100, 97, 0.38);color:var(--red)"
            >
              <span>{tr(lang, '异常 GT 机器', 'Abnormal GT Machines')}</span>
              <strong class="mono-sm">{briefing.gtIssues}</strong>
            </div>
          )}

          {briefingErr && (
            <div class="muted" style="font-size:0.78rem;color:var(--amber);line-height:1.35">
              {briefingErr}
            </div>
          )}
        </section>

        {/* Quick Diagnostic Chips */}
        <section style="display:flex;flex-direction:column;gap:6px">
          <div style="display:flex;align-items:center;justify-content:space-between">
            <span class="muted" style="font-size:0.78rem;font-weight:700;letter-spacing:0.03em">
              {tr(lang, '一键工业诊断', 'Quick Diagnostics')}
            </span>
            {turns.length > 0 && (
              <button
                type="button"
                class="btn btn-xs"
                style="padding:1px 6px;font-size:0.74rem"
                onClick={() => setTurns([])}
              >
                {tr(lang, '清屏', 'Clear')}
              </button>
            )}
          </div>
          <div style="display:grid;grid-template-columns:repeat(2, minmax(0, 1fr));gap:6px">
            {QUICK_CHIPS.map((chip) => (
              <button
                key={chip.id}
                type="button"
                class="btn btn-xs"
                disabled={!aiEnabled || sending}
                style="justify-content:flex-start;padding:6px 8px;font-size:0.8rem;text-align:left;white-space:nowrap;overflow:hidden;text-overflow:ellipsis"
                title={tr(lang, chip.promptZh, chip.promptEn)}
                onClick={() => void sendPrompt(tr(lang, chip.promptZh, chip.promptEn))}
              >
                <Icon name={chip.icon} size={12} />
                <span style="overflow:hidden;text-overflow:ellipsis">
                  {tr(lang, chip.labelZh, chip.labelEn)}
                </span>
              </button>
            ))}
          </div>
        </section>

        {/* Compact Chat Feed */}
        <section style="display:flex;flex-direction:column;gap:8px;flex:1;min-height:120px">
          {turns.length === 0 && !sending ? (
            <div
              style="padding:14px 12px;border-radius:var(--radius-md, 10px);border:1px dashed var(--border);background:var(--panel-alt);text-align:center;color:var(--muted);font-size:0.83rem;line-height:1.5"
            >
              <div style="color:var(--accent);margin-bottom:5px;display:inline-flex">
                <Icon name="spark" size={18} />
              </div>
              <div>
                {tr(
                  lang,
                  '点击上方诊断芯片，或直接提问产线故障、AE 合成堵塞、电网波动。',
                  'Tap a diagnostic chip above or ask about machine faults, AE bottlenecks, or power balance.'
                )}
              </div>
            </div>
          ) : (
            turns.map((turn) => {
              const isUser = turn.role === 'user';
              return (
                <div
                  key={turn.id}
                  style={`display:flex;flex-direction:column;gap:4px;align-items:${isUser ? 'flex-end' : 'flex-start'}`}
                >
                  <div
                    style={
                      isUser
                        ? 'max-width:90%;padding:8px 10px;border-radius:10px 10px 3px 10px;background:var(--accent-dim);border:1px solid var(--accent);color:var(--text);font-size:0.86rem;line-height:1.45;white-space:pre-wrap;word-break:break-word'
                        : turn.isError
                          ? 'width:100%;padding:8px 10px;border-radius:10px 10px 10px 3px;background:rgba(239, 100, 97, 0.1);border:1px solid rgba(239, 100, 97, 0.45);color:var(--text);font-size:0.85rem;line-height:1.48;word-break:break-word'
                          : 'width:100%;padding:9px 11px;border-radius:10px 10px 10px 3px;background:var(--panel-alt);border:1px solid var(--border);color:var(--text);font-size:0.85rem;line-height:1.48;word-break:break-word'
                    }
                  >
                    {isUser ? (
                      <span>{turn.content}</span>
                    ) : (
                      <MarkdownView text={turn.content} />
                    )}
                  </div>
                  <div style="display:flex;align-items:center;gap:6px;padding:0 2px;font-size:0.72rem;color:var(--muted)">
                    <span>{formatClock(turn.ts)}</span>
                    {turn.model && <span class="mono-sm">{turn.model}</span>}
                    {!turn.model && turn.provider && <span class="mono-sm">{turn.provider}</span>}
                    {turn.toolCount !== undefined && (
                      <span class="badge" style="font-size:0.68rem;padding:0 4px">
                        {tr(lang, `${turn.toolCount} 工具`, `${turn.toolCount} tools`)}
                      </span>
                    )}
                  </div>
                </div>
              );
            })
          )}

          {sending && (
            <div
              style="padding:8px 11px;border-radius:10px;background:var(--panel-alt);border:1px solid var(--border);font-size:0.83rem;color:var(--muted);display:flex;align-items:center;gap:7px"
            >
              <Icon name="spark" size={13} />
              <span>{tr(lang, 'AI 副驾驶正在分析基地遥测…', 'AI Copilot is analyzing telemetry…')}</span>
            </div>
          )}
        </section>
      </div>

      {/* Inline Prompt Input Bar */}
      <form
        class="gd-copilot-input-bar"
        onSubmit={(e) => {
          e.preventDefault();
          void sendPrompt(input);
        }}
      >
        <textarea
          rows={2}
          value={input}
          disabled={!aiEnabled || sending}
          placeholder={
            aiEnabled
              ? tr(lang, '向副驾驶提问… (Enter 发送)', 'Ask AI Copilot… (Enter to send)')
              : tr(lang, 'AI 扩展未启用', 'AI extension disabled')
          }
          style="flex:1;min-width:0;resize:none;background:var(--slot-bg);border:1px solid var(--border);border-radius:var(--radius-sm, 8px);color:var(--text);padding:7px 9px;font-size:0.86rem;line-height:1.4;outline:none"
          onInput={(e) => setInput((e.target as HTMLTextAreaElement).value)}
          onKeyDown={handleKeyDown}
        />
        <button
          type="submit"
          class="btn primary"
          disabled={!aiEnabled || sending || !input.trim()}
          title={tr(lang, '发送诊断请求', 'Send prompt')}
          aria-label={tr(lang, '发送诊断请求', 'Send prompt')}
          style="height:36px;padding:0 11px;flex-shrink:0;align-self:flex-end"
        >
          <Icon name="send" size={14} />
        </button>
      </form>
    </aside>
    </>
  );
}

export default AiCopilotDrawer;
