import { ComponentChildren, VNode } from 'preact';
import { formatCompact } from '../../core/format';
import { asRec } from '../../core/parse';

export interface BriefingKpiItem {
  key: string;
  label: string;
  value: string;
  unit?: string;
  tone: 'ok' | 'warn' | 'err' | 'cyan' | 'neutral';
  sub?: string;
}

export function asOptionalNum(v: unknown): number | undefined {
  if (typeof v === 'number' && Number.isFinite(v)) return v;
  if (typeof v === 'string' && v.trim() !== '') {
    const n = Number(v);
    if (Number.isFinite(n)) return n;
  }
  return undefined;
}

export function formatCountdown(ms: number): string {
  const totalSec = Math.max(0, Math.ceil(ms / 1000));
  const m = Math.floor(totalSec / 60);
  const s = totalSec % 60;
  return `${String(m).padStart(2, '0')}:${String(s).padStart(2, '0')}`;
}

export function extractBriefingKpis(metrics: Record<string, unknown>, isEn: boolean): BriefingKpiItem[] {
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
  const heapPct =
    asOptionalNum(metrics.heapPct ?? perf.heapPct) ??
    (heapUsed !== undefined && heapMax && heapMax > 0 ? (heapUsed / heapMax) * 100 : undefined);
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

  const lscPct = asOptionalNum(
    metrics.lscFillPct ?? metrics.gtLscPct ?? metrics.lscPct ?? gt.lscFillPct ?? gt.lscPct ?? gt.fillPct
  );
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
      value: typeof wirelessEu === 'number' ? formatCompact(wirelessEu) : String(wirelessEu),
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
      value: formatCompact(aePower !== undefined ? aePower : (aeTypes ?? 0)),
      unit: aePower !== undefined ? 'AE/t' : '',
      tone: 'cyan',
      sub: aePower !== undefined && aeTypes !== undefined ? `${formatCompact(aeTypes)} ${isEn ? 'types' : '种物资'}` : undefined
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

  if (items.length === 0) {
    for (const [k, v] of Object.entries(metrics)) {
      if (items.length >= 6) break;
      if (typeof v === 'number' && Number.isFinite(v)) {
        items.push({ key: k, label: k, value: formatCompact(v), tone: 'cyan' });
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
          style="background:var(--slot-bg);border:1px solid var(--border);border-radius:4px;padding:1px 5px;font-size:0.88rem;color:var(--cyan)"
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

export function MarkdownView({ text }: { text: string }): VNode {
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

    // Headings (rem-scaled)
    const headingMatch = line.match(/^(#{1,3})\s+(.+)$/);
    if (headingMatch) {
      const level = headingMatch[1].length;
      const size = level === 1 ? '1.11rem' : level === 2 ? '1.04rem' : '0.96rem';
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
          style="border-left:3px solid var(--cyan);padding:4px 10px;margin:5px 0;background:var(--accent-dim);border-radius:0 6px 6px 0;color:var(--muted)"
        >
          {qLines.map((ql, qi) => (
            <div key={qi}>{renderInlineMarkdown(ql)}</div>
          ))}
        </div>
      );
      continue;
    }

    // Regular paragraph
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

export function TpsHealthGauge({ tps, mspt, isEn }: { tps: number; mspt?: number; isEn: boolean }): VNode {
  const clamped = Math.max(0, Math.min(20, tps));
  const ratio = clamped / 20;
  const r = 34;
  const cx = 46;
  const cy = 44;
  const arcLen = Math.PI * r;
  const dashOffset = arcLen * (1 - ratio);
  const strokeColor = clamped >= 19 ? 'var(--green)' : clamped >= 16 ? 'var(--amber)' : 'var(--red)';

  return (
    <div style="display:flex;align-items:center;gap:12px;padding:8px 12px;background:var(--panel-alt);border:1px solid var(--border);border-radius:9px">
      <svg width="92" height="54" viewBox="0 0 92 54" style="flex-shrink:0">
        <path
          d={`M ${cx - r} ${cy} A ${r} ${r} 0 0 1 ${cx + r} ${cy}`}
          fill="none"
          stroke="var(--border)"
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
