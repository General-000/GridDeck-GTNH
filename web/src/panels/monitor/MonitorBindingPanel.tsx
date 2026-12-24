import { useEffect, useMemo, useRef, useState } from 'preact/hooks';
import { formatCompact, formatTime } from '../../core/format';
import { socket } from '../../core/GridDeckSocket';
import { PanelProps } from '../../core/panelRegistry';
import { asArr, asNum, asRec, asStr } from '../../core/parse';
import { usePolling } from '../../core/usePolling';
import { Icon } from '../../shell/icons';
import { formatCompactCount } from '../ae/format';

type SourceType =
  | 'ae_item'
  | 'ae_fluid'
  | 'gt_wireless_eu'
  | 'gt_lsc_fill'
  | 'gt_lsc_net'
  | 'ae_power_usage';

type ChartType = 'value' | 'progress' | 'line' | 'bar' | 'pie' | 'table';

interface AeNetOption {
  bridgeId: string;
  name: string;
}

interface CatalogPickItem {
  key: string;
  displayName: string;
  iconKey: string;
  stackType: string;
  unit: string;
  inStock: number;
}

interface MonitorBinding {
  id: string;
  name: string;
  sourceType: SourceType;
  targetKey: string;
  targetLabel: string;
  chartType: ChartType;
  unit: string;
  targetValue: number;
  owner: string;
  updatedAt: number;
  lastValue?: number;
  lastFormatted?: string;
}

interface TelemetryPoint {
  ts: number;
  value: number;
  delta?: number;
  label?: string;
}

interface PieSlice {
  label: string;
  value: number;
  color: string;
}

interface PreviewData {
  bindingId: string;
  name: string;
  sourceType: SourceType;
  chartType: ChartType;
  unit: string;
  targetValue: number;
  currentValue: number;
  formattedValue: string;
  delta: number;
  deltaPct: number;
  points: TelemetryPoint[];
  slices: PieSlice[];
  updatedAt: number;
  note: string;
}

const MAX_PREVIEW_POINTS = 240;

const SOURCE_OPTIONS: Array<{
  value: SourceType;
  zh: string;
  en: string;
  defaultUnit: string;
  defaultTarget: number;
  needsKey: boolean;
}> = [
  { value: 'ae_item', zh: 'AE 物品库存', en: 'AE Item Stock', defaultUnit: '个', defaultTarget: 10000, needsKey: true },
  { value: 'ae_fluid', zh: 'AE 流体库存', en: 'AE Fluid Stock', defaultUnit: 'mB', defaultTarget: 1000000, needsKey: true },
  { value: 'gt_wireless_eu', zh: 'GT5U 无线电网 EU', en: 'GT5U Wireless EU', defaultUnit: 'EU', defaultTarget: 1e12, needsKey: false },
  { value: 'gt_lsc_fill', zh: 'GT5U LSC 储电率', en: 'GT5U LSC Fill %', defaultUnit: '%', defaultTarget: 100, needsKey: false },
  { value: 'gt_lsc_net', zh: 'GT5U LSC 净功率', en: 'GT5U LSC Net EU/t', defaultUnit: 'EU/t', defaultTarget: 100000, needsKey: false },
  { value: 'ae_power_usage', zh: 'AE2 平均功耗', en: 'AE2 Power Usage', defaultUnit: 'AE/t', defaultTarget: 10000, needsKey: false }
];

const CHART_OPTIONS: Array<{ value: ChartType; zh: string; en: string }> = [
  { value: 'value', zh: '数值 KPI', en: 'Value KPI' },
  { value: 'progress', zh: '进度仪表', en: 'Progress' },
  { value: 'line', zh: '折线图', en: 'Line' },
  { value: 'bar', zh: '柱状图', en: 'Bar' },
  { value: 'pie', zh: '饼图/环形', en: 'Pie / Donut' },
  { value: 'table', zh: '时序表格', en: 'Table' }
];

const PIE_PALETTE = ['#18e0e8', '#22d39b', '#f5b942', '#60a5fa', '#c084fc', '#fb7185', '#34d399', '#fb923c'];

function normalizeSourceType(raw: unknown): SourceType {
  const s = asStr(raw, 'ae_item').toLowerCase().trim();
  const match = SOURCE_OPTIONS.find((o) => o.value === s);
  return match ? match.value : 'ae_item';
}

function normalizeChartType(raw: unknown): ChartType {
  const s = asStr(raw, 'line').toLowerCase().trim();
  const match = CHART_OPTIONS.find((o) => o.value === s);
  return match ? match.value : 'line';
}

function sourceLabel(src: SourceType, isEn: boolean): string {
  const o = SOURCE_OPTIONS.find((x) => x.value === src);
  return o ? (isEn ? o.en : o.zh) : src;
}

function chartLabel(ct: ChartType, isEn: boolean): string {
  const o = CHART_OPTIONS.find((x) => x.value === ct);
  return o ? (isEn ? o.en : o.zh) : ct;
}

function formatMetric(val: number, unit = '', signed = false): string {
  if (!Number.isFinite(val)) return `0${unit ? ` ${unit}` : ''}`;
  const sign = signed && val > 0 ? '+' : val < 0 ? '-' : '';
  const abs = Math.abs(val);
  if (unit === '%') {
    return `${sign}${abs.toFixed(1)}%`;
  }
  if (abs === 0) return `0${unit ? ` ${unit}` : ''}`;
  const compact = formatCompact(abs);
  return `${sign}${compact}${unit ? ` ${unit}` : ''}`;
}

function parseBindings(payload: unknown): MonitorBinding[] {
  const p = asRec(payload);
  const arr = asArr(p.bindings ?? p.monitors ?? p.slots ?? p.items ?? payload);
  return arr.map((it, idx) => {
    const r = asRec(it);
    const sourceType = normalizeSourceType(r.sourceType ?? r.source);
    const defMeta = SOURCE_OPTIONS.find((o) => o.value === sourceType)!;
    const unit = asStr(r.unit, defMeta.defaultUnit);
    const rawLatest = r.latestValue !== undefined ? r.latestValue : r.lastValue;
    const lastValue = rawLatest !== undefined ? asNum(rawLatest, 0) : undefined;
    return {
      id: asStr(r.id ?? r.bindingId ?? r.slotId, `mon-${idx}`),
      name: asStr(r.name ?? r.title ?? r.label, `Monitor #${idx + 1}`),
      sourceType,
      targetKey: asStr(r.targetKey ?? r.key, ''),
      targetLabel: asStr(r.targetLabel ?? r.displayName, ''),
      chartType: normalizeChartType(r.chartType ?? r.chart ?? r.displayMode),
      unit,
      targetValue: Math.max(0, asNum(r.targetValue ?? r.target ?? r.goal, defMeta.defaultTarget)),
      owner: asStr(r.owner, ''),
      updatedAt: asNum(r.updatedAt ?? r.lastSampledAt, 0),
      lastValue,
      lastFormatted:
        asStr(r.lastFormatted ?? r.formattedValue, '') ||
        (lastValue !== undefined && asNum(r.pointCount, 0) > 0 ? formatMetric(lastValue, unit) : undefined)
    };
  });
}

function parsePreview(payload: unknown, fallback: Partial<MonitorBinding>): PreviewData {
  const p = asRec(payload);
  const bRec = asRec(p.binding);
  const sourceType = normalizeSourceType(p.sourceType ?? bRec.sourceType ?? fallback.sourceType);
  const chartType = normalizeChartType(p.chartType ?? bRec.chartType ?? fallback.chartType);
  const defMeta = SOURCE_OPTIONS.find((o) => o.value === sourceType)!;
  const unit = asStr(p.unit ?? bRec.unit, fallback.unit || defMeta.defaultUnit);
  const targetValue = Math.max(0, asNum(p.targetValue ?? bRec.targetValue ?? p.target, fallback.targetValue ?? defMeta.defaultTarget));

  const rawPoints = asArr(p.rows ?? p.points ?? p.samples ?? p.history ?? p.series);
  const normalizedPoints: TelemetryPoint[] = rawPoints
    .slice(-MAX_PREVIEW_POINTS)
    .map((pt, i) => {
      const r = asRec(pt);
      return {
        ts: asNum(r.ts ?? r.timestamp ?? r.time, Date.now() - (rawPoints.length - i) * 3000),
        value: asNum(r.value ?? r.val ?? r.v ?? r.y, 0),
        delta: r.delta !== undefined ? asNum(r.delta, 0) : undefined,
        label: asStr(r.label, '') || undefined
      };
    });

  // Compute per-point delta if missing
  for (let i = 0; i < normalizedPoints.length; i++) {
    if (normalizedPoints[i].delta === undefined) {
      normalizedPoints[i].delta = i > 0 ? normalizedPoints[i].value - normalizedPoints[i - 1].value : 0;
    }
  }

  const lastPt = normalizedPoints.length > 0 ? normalizedPoints[normalizedPoints.length - 1] : null;
  const firstPt = normalizedPoints.length > 0 ? normalizedPoints[0] : null;
  const currentValue = asNum(p.latestValue ?? p.currentValue ?? p.current ?? p.value, lastPt ? lastPt.value : 0);
  const delta = asNum(
    p.delta,
    lastPt && firstPt && normalizedPoints.length > 1 ? lastPt.value - firstPt.value : lastPt?.delta || 0
  );
  const baseForPct = firstPt && Math.abs(firstPt.value) > 1e-9 ? Math.abs(firstPt.value) : 0;
  const deltaPct = asNum(p.deltaPct, baseForPct > 0 ? (delta / baseForPct) * 100 : 0);

  // Only treat backend `categories` as pie slices when binding's chartType is `pie` (otherwise categories are min/avg/cur/max summary stats)
  const rawSlices = asArr(p.slices ?? p.segments ?? p.breakdown ?? (chartType === 'pie' ? p.categories : []));
  const slices: PieSlice[] = rawSlices
    .map((s, i) => {
      const r = asRec(s);
      return {
        label: asStr(r.label ?? r.name, `Slice ${i + 1}`),
        value: Math.max(0, asNum(r.value ?? r.amount, 0)),
        color: asStr(r.color, PIE_PALETTE[i % PIE_PALETTE.length])
      };
    })
    .filter((s) => s.value > 0);

  return {
    bindingId: asStr(p.bindingId ?? p.id ?? bRec.id, fallback.id || ''),
    name: asStr(p.name ?? bRec.name, fallback.name || sourceLabel(sourceType, false)),
    sourceType,
    chartType,
    unit,
    targetValue,
    currentValue,
    formattedValue: asStr(p.formattedValue ?? p.displayValue, ''),
    delta,
    deltaPct,
    points: normalizedPoints,
    slices,
    updatedAt: asNum(p.sampledAt ?? p.updatedAt ?? p.ts, Date.now()),
    note: asStr(p.note ?? p.message, p.available === false ? '数据源暂不可用（等待采集或网络上线）' : '')
  };
}

function buildPolarArcPath(cx: number, cy: number, rOuter: number, rInner: number, startAngle: number, endAngle: number): string {
  const clampedSweep = Math.min(Math.PI * 1.9999, Math.max(0.0001, endAngle - startAngle));
  const end = startAngle + clampedSweep;
  const largeArc = clampedSweep > Math.PI ? 1 : 0;
  const x1 = cx + rOuter * Math.cos(startAngle);
  const y1 = cy + rOuter * Math.sin(startAngle);
  const x2 = cx + rOuter * Math.cos(end);
  const y2 = cy + rOuter * Math.sin(end);
  const x3 = cx + rInner * Math.cos(end);
  const y3 = cy + rInner * Math.sin(end);
  const x4 = cx + rInner * Math.cos(startAngle);
  const y4 = cy + rInner * Math.sin(startAngle);
  return `M ${x1.toFixed(2)} ${y1.toFixed(2)} A ${rOuter} ${rOuter} 0 ${largeArc} 1 ${x2.toFixed(2)} ${y2.toFixed(2)} L ${x3.toFixed(2)} ${y3.toFixed(2)} A ${rInner} ${rInner} 0 ${largeArc} 0 ${x4.toFixed(2)} ${y4.toFixed(2)} Z`;
}

export default function MonitorBindingPanel({
  hello,
  lang,
  browsingMode,
  selectedNetworkId,
  onSelectNetwork
}: PanelProps) {
  const isEn = lang === 'en';
  const isGuest = hello?.user?.role === 'GUEST';
  const canEdit = !isGuest && !browsingMode;

  const [networks, setNetworks] = useState<AeNetOption[]>([]);
  const [bridgeId, setBridgeId] = useState(selectedNetworkId || '');

  // Bindings list & selected
  const [bindings, setBindings] = useState<MonitorBinding[]>([]);
  const [selectedId, setSelectedId] = useState<string>('');
  const [loadingList, setLoadingList] = useState(false);

  // Create / Edit form state
  const [editingId, setEditingId] = useState<string>('');
  const [formName, setFormName] = useState('');
  const [formSourceType, setFormSourceType] = useState<SourceType>('ae_item');
  const [formTargetKey, setFormTargetKey] = useState('');
  const [formTargetLabel, setFormTargetLabel] = useState('');
  const [formChartType, setFormChartType] = useState<ChartType>('line');
  const [formUnit, setFormUnit] = useState('个');
  const [formTargetValue, setFormTargetValue] = useState<number>(10000);
  const [saving, setSaving] = useState(false);

  // Inline AE catalog search for ae_item / ae_fluid targetKey
  const [catQuery, setCatQuery] = useState('');
  const [catResults, setCatResults] = useState<CatalogPickItem[]>([]);
  const [searchingCat, setSearchingCat] = useState(false);

  // Preview state (strictly read-only, capped at 240 points)
  const [preview, setPreview] = useState<PreviewData | null>(null);
  const [previewChartOverride, setPreviewChartOverride] = useState<ChartType | null>(null);
  const [loadingPreview, setLoadingPreview] = useState(false);
  const [autoRefresh, setAutoRefresh] = useState(true);
  const [hoverIdx, setHoverIdx] = useState<number | null>(null);
  const svgRef = useRef<SVGSVGElement | null>(null);
  const previewReqSeqRef = useRef(0);
  const catReqSeqRef = useRef(0);

  const [notice, setNotice] = useState('');
  const [err, setErr] = useState('');

  async function loadNetworks() {
    try {
      const res = await socket.request('ext.ae.networks.list', {}, 6000);
      const p = asRec(res.payload);
      const list: AeNetOption[] = asArr(p.networks)
        .map((n) => {
          const r = asRec(n);
          return { bridgeId: asStr(r.bridgeId), name: asStr(r.name, asStr(r.bridgeId)) };
        })
        .filter((n) => n.bridgeId);
      setNetworks(list);
      if (list.length > 0) {
        setBridgeId((cur) => {
          if (selectedNetworkId && list.some((n) => n.bridgeId === selectedNetworkId)) return selectedNetworkId;
          if (cur && list.some((n) => n.bridgeId === cur)) return cur;
          return list[0].bridgeId;
        });
      }
    } catch {
      // AE optional for GT-only monitors
    }
  }

  async function loadBindings(targetBridge = bridgeId) {
    setLoadingList(true);
    try {
      const res = await socket.request(
        'ext.monitor.list',
        { payload: targetBridge ? { bridgeId: targetBridge } : {} },
        8000
      );
      const list = parseBindings(res.payload);
      setBindings(list);
      setErr('');
      if (list.length > 0) {
        setSelectedId((cur) => (cur && list.some((b) => b.id === cur) ? cur : list[0].id));
      } else {
        setSelectedId('');
      }
    } catch (e) {
      setErr((e as Error).message);
    } finally {
      setLoadingList(false);
    }
  }

  async function loadPreviewFor(binding: Partial<MonitorBinding>, targetBridge = bridgeId, forceRefresh = false) {
    if (!binding.id) return;
    const seq = ++previewReqSeqRef.current;
    setLoadingPreview(true);
    try {
      const res = await socket.request(
        'ext.monitor.preview',
        {
          payload: {
            id: binding.id,
            bindingId: binding.id,
            refresh: forceRefresh,
            maxPoints: MAX_PREVIEW_POINTS,
            limit: MAX_PREVIEW_POINTS,
            bridgeId: targetBridge || undefined
          }
        },
        8000
      );
      if (seq !== previewReqSeqRef.current) return;
      setPreview(parsePreview(res.payload, binding));
      setErr('');
    } catch (e) {
      if (seq === previewReqSeqRef.current) {
        setErr((e as Error).message);
      }
    } finally {
      if (seq === previewReqSeqRef.current) {
        setLoadingPreview(false);
      }
    }
  }

  useEffect(() => {
    void loadNetworks();
    void loadBindings();
  }, []);

  useEffect(() => {
    if (selectedNetworkId && networks.some((n) => n.bridgeId === selectedNetworkId)) {
      setBridgeId(selectedNetworkId);
    }
  }, [selectedNetworkId, networks]);

  const selectedBinding = useMemo(() => bindings.find((b) => b.id === selectedId) || null, [bindings, selectedId]);

  useEffect(() => {
    if (!selectedBinding) return;
    setPreviewChartOverride(null);
    setHoverIdx(null);
    void loadPreviewFor(selectedBinding, bridgeId);
  }, [selectedBinding?.id, bridgeId]);

  // Visibility-aware, socket-aware auto-refresh active preview every 5s
  usePolling(
    () => {
      if (selectedBinding) {
        return loadPreviewFor(selectedBinding, bridgeId);
      }
    },
    5000,
    {
      enabled: autoRefresh && Boolean(selectedBinding),
      immediate: false,
      socket
    }
  );

  // Inline AE catalog search for ae_item / ae_fluid (with sequence guard)
  const formSourceMeta = SOURCE_OPTIONS.find((s) => s.value === formSourceType) || SOURCE_OPTIONS[0];
  useEffect(() => {
    if (!formSourceMeta.needsKey || !bridgeId || !catQuery.trim()) {
      catReqSeqRef.current++;
      setCatResults([]);
      return;
    }
    const stackType = formSourceType === 'ae_fluid' ? 'fluid' : 'item';
    const timer = window.setTimeout(async () => {
      const seq = ++catReqSeqRef.current;
      setSearchingCat(true);
      try {
        const res = await socket.request(
          'ext.ae.catalog.search',
          { payload: { bridgeId, query: catQuery.trim(), stackType, limit: 14 } },
          6000
        );
        if (seq !== catReqSeqRef.current) return;
        const p = asRec(res.payload);
        setCatResults(
          asArr(p.entries).map((it) => {
            const r = asRec(it);
            return {
              key: asStr(r.key),
              displayName: asStr(r.displayName, asStr(r.key)),
              iconKey: asStr(r.iconKey),
              stackType: asStr(r.stackType, stackType),
              unit: asStr(r.unit, stackType === 'fluid' ? 'mB' : ''),
              inStock: asNum(r.inStock, 0)
            };
          })
        );
      } catch {
        if (seq === catReqSeqRef.current) {
          setCatResults([]);
        }
      } finally {
        if (seq === catReqSeqRef.current) {
          setSearchingCat(false);
        }
      }
    }, 220);
    return () => window.clearTimeout(timer);
  }, [formSourceType, formSourceMeta.needsKey, bridgeId, catQuery]);

  function resetForm() {
    setEditingId('');
    setFormName('');
    setFormSourceType('ae_item');
    setFormTargetKey('');
    setFormTargetLabel('');
    setFormChartType('line');
    setFormUnit('个');
    setFormTargetValue(10000);
    setCatQuery('');
    setCatResults([]);
  }

  function loadIntoForm(b: MonitorBinding) {
    setEditingId(b.id);
    setFormName(b.name);
    setFormSourceType(b.sourceType);
    setFormTargetKey(b.targetKey);
    setFormTargetLabel(b.targetLabel);
    setFormChartType(b.chartType);
    setFormUnit(b.unit);
    setFormTargetValue(b.targetValue);
    setCatQuery('');
    setCatResults([]);
  }

  function handleSourceChange(next: SourceType) {
    setFormSourceType(next);
    const meta = SOURCE_OPTIONS.find((s) => s.value === next);
    if (meta) {
      setFormUnit(meta.defaultUnit);
      setFormTargetValue(meta.defaultTarget);
      if (!meta.needsKey) {
        setFormTargetKey('');
        setFormTargetLabel('');
      }
    }
  }

  async function handleSaveBinding(e: Event) {
    e.preventDefault();
    if (!canEdit || saving) return;
    const name = formName.trim() || formTargetLabel.trim() || sourceLabel(formSourceType, isEn);
    if (formSourceMeta.needsKey && !formTargetKey.trim()) {
      setNotice(isEn ? 'Target key is required for AE Item/Fluid monitors.' : 'AE 物品/流体监控必须指定目标 Key。');
      return;
    }
    setSaving(true);
    setErr('');
    try {
      const res = await socket.request(
        'ext.monitor.save',
        {
          payload: {
            id: editingId || undefined,
            name,
            sourceType: formSourceType,
            targetKey: formTargetKey.trim(),
            targetLabel: formTargetLabel.trim() || name,
            chartType: formChartType,
            unit: formUnit.trim() || formSourceMeta.defaultUnit,
            targetValue: Math.max(0, Number(formTargetValue) || 0),
            bridgeId: bridgeId || undefined
          }
        },
        8000
      );
      const p = asRec(res.payload);
      const savedId = asStr(p.id ?? asRec(p.binding).id, editingId);
      setNotice(isEn ? `Saved monitor binding "${name}".` : `已保存监视器槽位绑定「${name}」。`);
      await loadBindings(bridgeId);
      if (savedId) {
        setSelectedId(savedId);
      }
      resetForm();
    } catch (ex) {
      setErr((ex as Error).message);
    } finally {
      setSaving(false);
    }
  }

  async function handleDeleteBinding(b: MonitorBinding) {
    if (!canEdit) return;
    try {
      await socket.request('ext.monitor.delete', { payload: { id: b.id, bindingId: b.id } }, 8000);
      setNotice(isEn ? `Deleted monitor "${b.name}".` : `已删除监视器绑定「${b.name}」。`);
      if (editingId === b.id) resetForm();
      await loadBindings(bridgeId);
    } catch (ex) {
      setErr((ex as Error).message);
    }
  }

  function handlePreviewDraft() {
    if (editingId) {
      setPreviewChartOverride(formChartType);
      loadPreviewFor(
        {
          id: editingId,
          name: formName.trim() || formTargetLabel.trim() || sourceLabel(formSourceType, isEn),
          sourceType: formSourceType,
          targetKey: formTargetKey.trim(),
          chartType: formChartType,
          unit: formUnit.trim() || formSourceMeta.defaultUnit,
          targetValue: Math.max(0, Number(formTargetValue) || 0)
        },
        bridgeId,
        true
      );
      return;
    }
    setNotice(
      isEn
        ? 'Save the new binding first to start telemetry sampling & live preview.'
        : '请先点击「保存绑定」创建槽位，即可立即启动实时采样与多图表预览。'
    );
  }

  const activeChartType: ChartType = previewChartOverride || preview?.chartType || 'line';
  const cappedPoints = useMemo(() => (preview?.points || []).slice(-MAX_PREVIEW_POINTS), [preview]);

  // Shared SVG geometry for line & bar charts
  const W = 720;
  const H = 248;
  const PAD = { l: 64, r: 18, t: 18, b: 30 };
  const plotW = W - PAD.l - PAD.r;
  const plotH = H - PAD.t - PAD.b;

  const seriesStats = useMemo(() => {
    const vals = cappedPoints.map((p) => p.value);
    if (vals.length === 0) {
      return { min: 0, max: 1, avg: 0 };
    }
    let min = vals[0];
    let max = vals[0];
    let sum = 0;
    for (const v of vals) {
      if (v < min) min = v;
      if (v > max) max = v;
      sum += v;
    }
    return { min, max, avg: sum / vals.length };
  }, [cappedPoints]);

  const lineGeom = useMemo(() => {
    const n = cappedPoints.length;
    if (n === 0) return null;
    const vals = cappedPoints.map((p) => p.value);
    const targetV = preview?.targetValue || 0;
    let minV = Math.min(0, ...vals);
    let maxV = Math.max(1, ...vals);
    if (targetV > 0 && targetV <= maxV * 4) {
      maxV = Math.max(maxV, targetV);
    }
    if (minV === maxV) maxV = minV + 10;
    const span = maxV - minV;
    const xAt = (i: number) => (n === 1 ? PAD.l + plotW / 2 : PAD.l + (i / (n - 1)) * plotW);
    const yAt = (v: number) => PAD.t + (1 - (v - minV) / span) * plotH;
    const ptsStr = cappedPoints.map((p, i) => `${xAt(i).toFixed(1)},${yAt(p.value).toFixed(1)}`).join(' ');
    const baseY = yAt(Math.max(minV, 0));
    const areaStr =
      n >= 2
        ? `${xAt(0).toFixed(1)},${baseY.toFixed(1)} ${ptsStr} ${xAt(n - 1).toFixed(1)},${baseY.toFixed(1)}`
        : '';
    const yTicks = [0, 0.25, 0.5, 0.75, 1].map((f) => {
      const val = minV + span * f;
      return { val, y: yAt(val) };
    });
    const xTickIndices = Array.from(
      new Set([0, Math.floor((n - 1) * 0.25), Math.floor((n - 1) * 0.5), Math.floor((n - 1) * 0.75), n - 1])
    );
    const targetLineY = targetV > 0 && targetV >= minV && targetV <= maxV ? yAt(targetV) : null;
    return { n, minV, maxV, xAt, yAt, ptsStr, areaStr, baseY, yTicks, xTickIndices, targetLineY };
  }, [cappedPoints, preview?.targetValue]);

  // Pie slices: prefer server slices -> target filled vs remaining -> distribution bands
  const pieSlices = useMemo<PieSlice[]>(() => {
    if (!preview) return [];
    if (preview.slices.length > 0) return preview.slices;
    if (preview.targetValue > 0) {
      const cur = Math.max(0, preview.currentValue);
      const rem = Math.max(0, preview.targetValue - cur);
      if (rem > 0) {
        return [
          { label: isEn ? 'Current' : '当前值', value: cur, color: '#18e0e8' },
          { label: isEn ? 'Remaining to Target' : '距目标差额', value: rem, color: 'var(--border-strong)' }
        ];
      }
      return [
        { label: isEn ? 'Target Met' : '已达目标', value: preview.targetValue, color: '#22d39b' },
        ...(cur > preview.targetValue
          ? [{ label: isEn ? 'Surplus' : '超额结余', value: cur - preview.targetValue, color: '#18e0e8' }]
          : [])
      ];
    }
    if (cappedPoints.length > 0) {
      const lo = seriesStats.min;
      const hi = seriesStats.max;
      const step = Math.max(1e-9, (hi - lo) / 3);
      let b1 = 0;
      let b2 = 0;
      let b3 = 0;
      for (const pt of cappedPoints) {
        if (pt.value <= lo + step) b1++;
        else if (pt.value <= lo + step * 2) b2++;
        else b3++;
      }
      return [
        { label: isEn ? 'Low Range' : '低位区间', value: b1, color: '#60a5fa' },
        { label: isEn ? 'Mid Range' : '中位区间', value: b2, color: '#18e0e8' },
        { label: isEn ? 'High Range' : '高位区间', value: b3, color: '#22d39b' }
      ].filter((s) => s.value > 0);
    }
    return [];
  }, [preview, cappedPoints, seriesStats, isEn]);

  function handleChartHover(e: MouseEvent) {
    if (!svgRef.current || !lineGeom || lineGeom.n === 0) return;
    const rect = svgRef.current.getBoundingClientRect();
    const relX = ((e.clientX - rect.left) / Math.max(1, rect.width)) * W;
    const clamped = Math.max(PAD.l, Math.min(PAD.l + plotW, relX));
    const idx = lineGeom.n === 1 ? 0 : Math.round(((clamped - PAD.l) / plotW) * (lineGeom.n - 1));
    setHoverIdx(Math.max(0, Math.min(lineGeom.n - 1, idx)));
  }

  return (
    <div>
      {/* Banner */}
      <div class="gd-page-banner">
        <div>
          <div class="gd-page-title">
            <span class="gd-live-dot" />
            <Icon name="monitors" size={18} />
            <span>{isEn ? 'Telemetry Monitor Bindings' : '遥测监视器绑定中心'}</span>
          </div>
          <div class="muted" style="font-size:0.92rem">
            {isEn
              ? 'Bind AE2 inventory/power and GT5U Wireless EU / LSC telemetry slots with read-only 6-chart SVG previews (strictly capped at 240 points).'
              : '纯网页遥测槽位绑定：接入 AE2 物品/流体/功耗与 GT5U 无线 EU/LSC 指标，提供数值/进度/折线/柱状/饼图/表格 6 种只读预览（严格上限 240 点）。'}
          </div>
        </div>
        <div class="row" style="gap:6px">
          <select
            class="gd-net-select"
            value={bridgeId}
            onChange={(e) => {
              const v = (e.target as HTMLSelectElement).value;
              setBridgeId(v);
              onSelectNetwork?.(v);
            }}
          >
            {networks.length === 0 && <option value="">{isEn ? 'Default Network' : '默认网络视角'}</option>}
            {networks.map((n) => (
              <option key={n.bridgeId} value={n.bridgeId}>
                {n.name}
              </option>
            ))}
          </select>
          <button
            class={`btn ${autoRefresh ? 'active' : ''}`}
            onClick={() => setAutoRefresh((v) => !v)}
          >
            {autoRefresh ? (isEn ? 'Auto 5s: ON' : '5 秒自动刷新：开') : isEn ? 'Auto 5s: OFF' : '5 秒自动刷新：关'}
          </button>
          <button
            class="btn primary"
            disabled={loadingList || loadingPreview}
            onClick={() => {
              loadBindings(bridgeId);
              if (selectedBinding) loadPreviewFor(selectedBinding, bridgeId, true);
            }}
          >
            {loadingList || loadingPreview ? (isEn ? 'Refreshing…' : '刷新中…') : isEn ? 'Refresh' : '刷新'}
          </button>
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

      {/* Main Split: Left (Bindings + Form) | Right (Read-Only Multi-Chart Preview) */}
      <div style="display:grid;grid-template-columns:minmax(330px, 420px) minmax(0, 1fr);gap:14px;align-items:start">
        {/* LEFT COLUMN: Saved Bindings + Create/Edit Form */}
        <div style="display:flex;flex-direction:column;gap:12px">
          {/* Monitor Slot Bindings List */}
          <div class="card" style="margin-bottom:0">
            <div class="row" style="justify-content:space-between;margin-bottom:10px">
              <h3 style="margin:0">{isEn ? `Monitor Slots (${bindings.length})` : `已绑定监视器槽位 (${bindings.length})`}</h3>
              {canEdit && (
                <button class="btn btn-xs primary" onClick={resetForm}>
                  {isEn ? '+ New Slot' : '+ 新建槽位'}
                </button>
              )}
            </div>

            {bindings.length === 0 ? (
              <div class="muted" style="text-align:center;padding:24px 10px">
                {isEn ? 'No monitor bindings yet. Create one below.' : '暂无监视器槽位绑定，请在下方创建。'}
              </div>
            ) : (
              <div style="display:flex;flex-direction:column;gap:6px;max-height:300px;overflow-y:auto">
                {bindings.map((b) => {
                  const selected = b.id === selectedId;
                  return (
                    <div
                      key={b.id}
                      role="button"
                      tabIndex={0}
                      class={`gd-list-row ${selected ? 'selected' : ''}`}
                      style="cursor:pointer;align-items:flex-start"
                      onClick={() => setSelectedId(b.id)}
                      onKeyDown={(e) => {
                        if (e.key === 'Enter' || e.key === ' ') {
                          e.preventDefault();
                          setSelectedId(b.id);
                        }
                      }}
                    >
                      <div style="min-width:0;flex:1">
                        <div style="font-weight:700;font-size:0.95rem;overflow:hidden;text-overflow:ellipsis;white-space:nowrap">
                          {b.name}
                        </div>
                        <div class="row" style="gap:5px;margin-top:4px">
                          <span class="badge b-info" style="font-size:0.85rem">{sourceLabel(b.sourceType, isEn)}</span>
                          <span class="badge" style="font-size:0.85rem">{chartLabel(b.chartType, isEn)}</span>
                          {b.lastFormatted && (
                            <span class="mono-sm c-cyan" style="font-size:0.85rem">{b.lastFormatted}</span>
                          )}
                        </div>
                        {b.targetKey && (
                          <div class="muted mono-sm" style="font-size:0.85rem;margin-top:3px;overflow:hidden;text-overflow:ellipsis;white-space:nowrap">
                            {b.targetKey}
                          </div>
                        )}
                      </div>

                      {canEdit && (
                        <div class="row" style="gap:4px;flex-shrink:0" onClick={(e) => e.stopPropagation()}>
                          <button class="btn btn-xs" onClick={() => loadIntoForm(b)}>
                            {isEn ? 'Edit' : '编辑'}
                          </button>
                          <button class="btn btn-xs danger" onClick={() => handleDeleteBinding(b)}>
                            ✕
                          </button>
                        </div>
                      )}
                    </div>
                  );
                })}
              </div>
            )}
          </div>

          {/* Create / Edit Binding Form */}
          <form class="card" style="margin-bottom:0" onSubmit={handleSaveBinding}>
            <div class="row" style="justify-content:space-between;margin-bottom:10px">
              <h3 style="margin:0">
                {editingId
                  ? isEn
                    ? 'Edit Monitor Binding'
                    : '编辑监视器绑定'
                  : isEn
                    ? 'Create Monitor Binding'
                    : '新建监视器绑定'}
              </h3>
              {editingId && (
                <button type="button" class="btn btn-xs" onClick={resetForm}>
                  {isEn ? 'Switch to New' : '切回新建'}
                </button>
              )}
            </div>

            <div class="field">
              <label class="muted" style="font-size:0.88rem">{isEn ? 'Slot Name' : '监视器名称'}</label>
              <input
                type="text"
                disabled={!canEdit}
                placeholder={isEn ? 'e.g. Polybenzimidazole Stock / LSC Net EU' : '例如：聚乙烯库存 / LSC 净功率监视'}
                value={formName}
                onInput={(e) => setFormName((e.target as HTMLInputElement).value)}
              />
            </div>

            <div style="display:grid;grid-template-columns:1fr 1fr;gap:8px">
              <div class="field">
                <label class="muted" style="font-size:0.88rem">{isEn ? 'Telemetry Source' : '数据源类型'}</label>
                <select
                  disabled={!canEdit}
                  value={formSourceType}
                  onChange={(e) => handleSourceChange((e.target as HTMLSelectElement).value as SourceType)}
                >
                  {SOURCE_OPTIONS.map((opt) => (
                    <option key={opt.value} value={opt.value}>
                      {isEn ? opt.en : opt.zh}
                    </option>
                  ))}
                </select>
              </div>

              <div class="field">
                <label class="muted" style="font-size:0.88rem">{isEn ? 'Chart Style' : '图表类型'}</label>
                <select
                  disabled={!canEdit}
                  value={formChartType}
                  onChange={(e) => setFormChartType((e.target as HTMLSelectElement).value as ChartType)}
                >
                  {CHART_OPTIONS.map((opt) => (
                    <option key={opt.value} value={opt.value}>
                      {isEn ? opt.en : opt.zh}
                    </option>
                  ))}
                </select>
              </div>
            </div>

            {/* Target Key + Inline AE Catalog Search */}
            <div class="field">
              <label class="muted" style="font-size:0.88rem">
                {formSourceMeta.needsKey
                  ? isEn
                    ? 'Target Item / Fluid Key *'
                    : '目标物品/流体 Key *'
                  : isEn
                    ? 'Target Key (Optional Filter)'
                    : '目标 Key（可选过滤标识）'}
              </label>
              {formSourceMeta.needsKey && bridgeId && canEdit && (
                <div style="margin-bottom:5px">
                  <input
                    type="text"
                    style="width:100%;font-size:0.88rem;padding:5px 8px"
                    placeholder={isEn ? 'Search AE2 catalog to pick key…' : '搜索 AE2 目录自动填入 Key…'}
                    value={catQuery}
                    onInput={(e) => setCatQuery((e.target as HTMLInputElement).value)}
                    onCompositionEnd={(e) => setCatQuery((e.target as HTMLInputElement).value)}
                  />
                  {searchingCat && <div class="muted" style="font-size:0.85rem;margin-top:3px">{isEn ? 'Searching…' : '检索中…'}</div>}
                  {catResults.length > 0 && (
                    <div class="row" style="gap:4px;margin-top:5px;max-height:110px;overflow-y:auto">
                      {catResults.map((it) => (
                        <button
                          key={it.key}
                          type="button"
                          class="btn btn-xs"
                          onClick={() => {
                            setFormTargetKey(it.key);
                            setFormTargetLabel(it.displayName);
                            if (!formName.trim()) setFormName(it.displayName);
                            setCatResults([]);
                          }}
                        >
                          {it.displayName} ({formatCompactCount(it.inStock, it.unit)})
                        </button>
                      ))}
                    </div>
                  )}
                </div>
              )}
              <input
                type="text"
                disabled={!canEdit}
                placeholder={
                  formSourceMeta.needsKey
                    ? 'minecraft:iron_ingot@0 / fluid:oxygen'
                    : isEn
                      ? 'Leave blank for global/default metric'
                      : '留空默认采集全局/当前网络汇总指标'
                }
                value={formTargetKey}
                onInput={(e) => setFormTargetKey((e.target as HTMLInputElement).value)}
              />
            </div>

            <div style="display:grid;grid-template-columns:1fr 1fr;gap:8px">
              <div class="field">
                <label class="muted" style="font-size:0.88rem">{isEn ? 'Unit' : '显示单位'}</label>
                <input
                  type="text"
                  disabled={!canEdit}
                  value={formUnit}
                  onInput={(e) => setFormUnit((e.target as HTMLInputElement).value)}
                />
              </div>
              <div class="field">
                <label class="muted" style="font-size:0.88rem">{isEn ? 'Target Value' : '目标参考值'}</label>
                <input
                  type="number"
                  min={0}
                  step="any"
                  disabled={!canEdit}
                  value={formTargetValue}
                  onInput={(e) => setFormTargetValue(Math.max(0, Number((e.target as HTMLInputElement).value) || 0))}
                />
              </div>
            </div>

            <div class="row" style="justify-content:flex-end;margin-top:6px">
              <button type="button" class="btn" onClick={handlePreviewDraft}>
                {isEn ? 'Preview Draft' : '预览草稿'}
              </button>
              {canEdit && (
                <button type="submit" class="btn primary" disabled={saving}>
                  {saving ? (isEn ? 'Saving…' : '保存中…') : editingId ? (isEn ? 'Update Binding' : '更新绑定') : isEn ? 'Save Binding' : '保存绑定'}
                </button>
              )}
            </div>
          </form>
        </div>

        {/* RIGHT COLUMN: Read-Only Multi-Chart Preview Panel (strictly capped at 240 points) */}
        <div class="card" style="margin-bottom:0">
          <div class="row" style="justify-content:space-between;margin-bottom:10px">
            <div>
              <div class="row" style="gap:8px">
                <h3 style="margin:0">
                  {preview?.name || (isEn ? 'Read-Only Telemetry Preview' : '只读多图表遥测预览')}
                </h3>
                <span class="badge b-ok">{isEn ? 'READ-ONLY' : '只读预览'}</span>
                <span class="badge b-info mono-sm">
                  {cappedPoints.length} / {MAX_PREVIEW_POINTS} {isEn ? 'pts' : '点'}
                </span>
              </div>
              {preview && (
                <div class="muted" style="font-size:0.88rem;margin-top:3px">
                  {sourceLabel(preview.sourceType, isEn)}
                  {selectedBinding?.targetKey ? ` · ${selectedBinding.targetKey}` : ''}
                  {` · ${isEn ? 'Updated' : '更新于'} ${formatTime(preview.updatedAt)}`}
                </div>
              )}
            </div>

            {/* Quick 6-Chart Style Preview Switcher */}
            <div class="gd-seg">
              {CHART_OPTIONS.map((opt) => (
                <button
                  key={opt.value}
                  class={`gd-seg-btn ${activeChartType === opt.value ? 'active' : ''}`}
                  onClick={() => setPreviewChartOverride(opt.value)}
                >
                  {isEn ? opt.en.split(' ')[0] : opt.zh.slice(0, 2)}
                </button>
              ))}
            </div>
          </div>

          {!preview ? (
            <div
              class="muted"
              style="text-align:center;padding:72px 18px;background:var(--slot-bg);border:1px solid var(--border);border-radius:10px"
            >
              {loadingPreview
                ? isEn
                  ? 'Loading telemetry preview…'
                  : '正在拉取遥测预览数据…'
                : isEn
                  ? 'Select a monitor binding on the left or click "Preview Draft" to render live charts.'
                  : '请在左侧点击一个已绑定的监视器槽位，或点击「预览草稿」查看实时遥测图表。'}
            </div>
          ) : (
            <div>
              {preview.note && (
                <div class="muted" style="font-size:0.88rem;margin-bottom:8px">
                  {preview.note}
                </div>
              )}

              {/* 1. VALUE KPI CHART */}
              {activeChartType === 'value' && (
                <div
                  style="background:var(--slot-bg);border:1px solid var(--border);border-radius:10px;padding:22px 20px;display:flex;flex-direction:column;gap:14px"
                >
                  <div class="row" style="justify-content:space-between;align-items:baseline">
                    <div>
                      <div class="muted" style="font-size:0.92rem;margin-bottom:6px">
                        {sourceLabel(preview.sourceType, isEn)}
                      </div>
                      <div class="gd-kpi-big c-cyan" style="font-size:2.71rem;line-height:1.1">
                        {preview.formattedValue || formatMetric(preview.currentValue, preview.unit)}
                      </div>
                    </div>
                    <div style="text-align:right">
                      <span
                        class={`gd-pill ${preview.delta > 0 ? 'pill-ok' : preview.delta < 0 ? 'pill-err' : 'pill-warn'}`}
                        style="font-size:1rem;padding:4px 10px"
                      >
                        Δ {formatMetric(preview.delta, preview.unit, true)}
                        {Math.abs(preview.deltaPct) >= 0.05 ? ` (${preview.deltaPct > 0 ? '+' : ''}${preview.deltaPct.toFixed(1)}%)` : ''}
                      </span>
                      {preview.targetValue > 0 && (
                        <div class="muted mono-sm" style="font-size:0.88rem;margin-top:6px">
                          {isEn ? 'Target: ' : '目标值：'}{formatMetric(preview.targetValue, preview.unit)}
                        </div>
                      )}
                    </div>
                  </div>

                  {/* Mini KPI Stats + Sparkline */}
                  <div class="gd-kpi-grid gd-kpi-4" style="grid-template-columns:repeat(3,minmax(0,1fr))">
                    <div class="gd-kpi-mini">
                      <div class="gd-kpi-label">{isEn ? 'Window Min' : '窗口最小'}</div>
                      <div class="mono-sm" style="font-weight:700">{formatMetric(seriesStats.min, preview.unit)}</div>
                    </div>
                    <div class="gd-kpi-mini">
                      <div class="gd-kpi-label">{isEn ? 'Window Avg' : '窗口均值'}</div>
                      <div class="mono-sm c-cyan" style="font-weight:700">{formatMetric(seriesStats.avg, preview.unit)}</div>
                    </div>
                    <div class="gd-kpi-mini">
                      <div class="gd-kpi-label">{isEn ? 'Window Max' : '窗口最大'}</div>
                      <div class="mono-sm c-ok" style="font-weight:700">{formatMetric(seriesStats.max, preview.unit)}</div>
                    </div>
                  </div>

                  {lineGeom && lineGeom.n >= 2 && (
                    <svg viewBox={`0 0 ${W} 76`} style="width:100%;height:76px;display:block">
                      <polyline
                        fill="none"
                        stroke="#18e0e8"
                        stroke-width="2"
                        stroke-linejoin="round"
                        points={cappedPoints
                          .map((pt, i) => {
                            const x = (i / (lineGeom.n - 1)) * W;
                            const span = Math.max(1e-9, seriesStats.max - seriesStats.min);
                            const y = 68 - ((pt.value - seriesStats.min) / span) * 60;
                            return `${x.toFixed(1)},${y.toFixed(1)}`;
                          })
                          .join(' ')}
                      />
                    </svg>
                  )}
                </div>
              )}

              {/* 2. PROGRESS GAUGE + BAR CHART */}
              {activeChartType === 'progress' && (() => {
                const denom = preview.targetValue > 0 ? preview.targetValue : preview.unit === '%' ? 100 : Math.max(1, preview.currentValue);
                const rawPct = denom > 0 ? (preview.currentValue / denom) * 100 : 0;
                const clampedPct = Math.max(0, Math.min(100, rawPct));
                const color = clampedPct >= 100 ? '#22d39b' : clampedPct >= 50 ? '#18e0e8' : clampedPct >= 20 ? '#f5b942' : '#f87171';
                const radius = 64;
                const circ = 2 * Math.PI * radius;
                const dashOffset = circ * (1 - clampedPct / 100);
                const remaining = Math.max(0, denom - preview.currentValue);

                return (
                  <div
                    style="background:var(--slot-bg);border:1px solid var(--border);border-radius:10px;padding:20px;display:grid;grid-template-columns:180px minmax(0,1fr);gap:18px;align-items:center"
                  >
                    <svg viewBox="0 0 160 160" style="width:160px;height:160px;margin:0 auto;display:block">
                      <circle cx="80" cy="80" r={radius} fill="none" stroke="var(--border)" stroke-width="13" />
                      <circle
                        cx="80"
                        cy="80"
                        r={radius}
                        fill="none"
                        stroke={color}
                        stroke-width="13"
                        stroke-linecap="round"
                        stroke-dasharray={circ.toFixed(2)}
                        stroke-dashoffset={dashOffset.toFixed(2)}
                        transform="rotate(-90 80 80)"
                      />
                      <text x="80" y="76" text-anchor="middle" fill={color} font-size="24" font-weight="800" font-family="ui-monospace, Consolas, monospace">
                        {rawPct.toFixed(1)}%
                      </text>
                      <text x="80" y="96" text-anchor="middle" fill="var(--muted)" font-size="11">
                        {isEn ? 'Target Fill' : '目标达成率'}
                      </text>
                    </svg>

                    <div style="display:flex;flex-direction:column;gap:10px">
                      <div class="row" style="justify-content:space-between">
                        <span class="muted">{isEn ? 'Current Value' : '当前读数'}</span>
                        <strong class="mono-sm c-cyan" style="font-size:1.21rem">
                          {preview.formattedValue || formatMetric(preview.currentValue, preview.unit)}
                        </strong>
                      </div>
                      <div class="row" style="justify-content:space-between">
                        <span class="muted">{isEn ? 'Target Value' : '目标设定'}</span>
                        <strong class="mono-sm">{formatMetric(denom, preview.unit)}</strong>
                      </div>
                      <div class="row" style="justify-content:space-between">
                        <span class="muted">{isEn ? 'Remaining' : '剩余差额'}</span>
                        <strong class="mono-sm" style={`color:${remaining === 0 ? 'var(--green)' : 'var(--amber)'}`}>
                          {remaining === 0 ? (isEn ? 'Target Reached' : '已达标') : formatMetric(remaining, preview.unit)}
                        </strong>
                      </div>
                      <div class="ae-progress-track" style="height:12px">
                        <div class="ae-progress-fill" style={`width:${clampedPct}%;background:${color}`} />
                      </div>
                    </div>
                  </div>
                );
              })()}

              {/* 3. LINE TREND CHART */}
              {activeChartType === 'line' && (
                <div>
                  <div class="row" style="justify-content:space-between;margin-bottom:6px;font-size:0.88rem">
                    <span class="mono-sm c-cyan">
                      {isEn ? 'Latest: ' : '最新：'}
                      {preview.formattedValue || formatMetric(preview.currentValue, preview.unit)}
                    </span>
                    {hoverIdx !== null && cappedPoints[hoverIdx] ? (
                      <span class="mono-sm">
                        <span class="muted">{formatTime(cappedPoints[hoverIdx].ts)} · </span>
                        <strong class="c-cyan">{formatMetric(cappedPoints[hoverIdx].value, preview.unit)}</strong>
                        <span
                          style={`margin-left:6px;color:${(cappedPoints[hoverIdx].delta || 0) >= 0 ? 'var(--green)' : 'var(--red)'}`}
                        >
                          ({formatMetric(cappedPoints[hoverIdx].delta || 0, preview.unit, true)})
                        </span>
                      </span>
                    ) : (
                      <span class="muted">{isEn ? 'Hover line to inspect sample' : '悬停曲线查看采样点明细'}</span>
                    )}
                  </div>

                  {!lineGeom || lineGeom.n < 2 ? (
                    <div class="muted" style="text-align:center;padding:56px 0;background:var(--slot-bg);border:1px solid var(--border);border-radius:8px">
                      {isEn ? 'Waiting for ≥ 2 telemetry samples…' : '正在采集历史样本（至少需要 2 个点绘制折线）…'}
                    </div>
                  ) : (
                    <svg
                      ref={svgRef}
                      viewBox={`0 0 ${W} ${H}`}
                      style="width:100%;height:auto;max-height:270px;display:block;background:var(--slot-bg);border:1px solid var(--border);border-radius:8px;cursor:crosshair"
                      onMouseMove={handleChartHover}
                      onMouseLeave={() => setHoverIdx(null)}
                    >
                      <defs>
                        <linearGradient id="gdMonLineGrad" x1="0" y1="0" x2="0" y2="1">
                          <stop offset="0%" stop-color="#18e0e8" stop-opacity="0.3" />
                          <stop offset="100%" stop-color="#18e0e8" stop-opacity="0.02" />
                        </linearGradient>
                      </defs>

                      {lineGeom.yTicks.map((tk, i) => (
                        <g key={i}>
                          <line
                            x1={PAD.l}
                            y1={tk.y}
                            x2={W - PAD.r}
                            y2={tk.y}
                            stroke="var(--border)"
                            stroke-dasharray={i === 0 ? undefined : '3 3'}
                            stroke-width="1"
                          />
                          <text
                            x={PAD.l - 6}
                            y={tk.y + 4}
                            text-anchor="end"
                            fill="var(--muted)"
                            font-size="10.5"
                            font-family="ui-monospace, Consolas, monospace"
                          >
                            {formatMetric(tk.val, '', false).trim()}
                          </text>
                        </g>
                      ))}

                      {lineGeom.xTickIndices.map((idx) => (
                        <text
                          key={idx}
                          x={lineGeom.xAt(idx)}
                          y={H - 8}
                          text-anchor="middle"
                          fill="var(--muted)"
                          font-size="10"
                          font-family="ui-monospace, Consolas, monospace"
                        >
                          {formatTime(cappedPoints[idx]?.ts || 0)}
                        </text>
                      ))}

                      {lineGeom.targetLineY !== null && (
                        <g>
                          <line
                            x1={PAD.l}
                            y1={lineGeom.targetLineY}
                            x2={W - PAD.r}
                            y2={lineGeom.targetLineY}
                            stroke="#f5b942"
                            stroke-dasharray="5 4"
                            stroke-width="1.3"
                          />
                          <text
                            x={W - PAD.r - 4}
                            y={lineGeom.targetLineY - 4}
                            text-anchor="end"
                            fill="#f5b942"
                            font-size="10"
                            font-family="ui-monospace, Consolas, monospace"
                          >
                            {isEn ? 'Target' : '目标'} {formatMetric(preview.targetValue, '')}
                          </text>
                        </g>
                      )}

                      {lineGeom.areaStr && <polygon points={lineGeom.areaStr} fill="url(#gdMonLineGrad)" />}
                      <polyline
                        fill="none"
                        stroke="#18e0e8"
                        stroke-width="2.1"
                        stroke-linejoin="round"
                        points={lineGeom.ptsStr}
                      />

                      {hoverIdx !== null && cappedPoints[hoverIdx] && (
                        <g>
                          <line
                            x1={lineGeom.xAt(hoverIdx)}
                            y1={PAD.t}
                            x2={lineGeom.xAt(hoverIdx)}
                            y2={PAD.t + plotH}
                            stroke="#60a5fa"
                            stroke-dasharray="4 3"
                            stroke-width="1.2"
                          />
                          <circle
                            cx={lineGeom.xAt(hoverIdx)}
                            cy={lineGeom.yAt(cappedPoints[hoverIdx].value)}
                            r="4.2"
                            fill="#18e0e8"
                            stroke="var(--panel)"
                            stroke-width="1.5"
                          />
                        </g>
                      )}
                    </svg>
                  )}
                </div>
              )}

              {/* 4. VERTICAL BAR CHART */}
              {activeChartType === 'bar' && (
                <div>
                  <div class="row" style="justify-content:space-between;margin-bottom:6px;font-size:0.88rem">
                    <span class="mono-sm c-cyan">
                      {isEn ? 'Latest: ' : '最新：'}
                      {preview.formattedValue || formatMetric(preview.currentValue, preview.unit)}
                    </span>
                    {hoverIdx !== null && cappedPoints[hoverIdx] ? (
                      <span class="mono-sm">
                        <span class="muted">{formatTime(cappedPoints[hoverIdx].ts)} · </span>
                        <strong class="c-cyan">{formatMetric(cappedPoints[hoverIdx].value, preview.unit)}</strong>
                      </span>
                    ) : (
                      <span class="muted">{isEn ? 'Hover bars to inspect' : '悬停柱条查看明细'}</span>
                    )}
                  </div>

                  {!lineGeom || lineGeom.n === 0 ? (
                    <div class="muted" style="text-align:center;padding:56px 0;background:var(--slot-bg);border:1px solid var(--border);border-radius:8px">
                      {isEn ? 'No samples collected yet.' : '暂无采样数据。'}
                    </div>
                  ) : (
                    <svg
                      ref={svgRef}
                      viewBox={`0 0 ${W} ${H}`}
                      style="width:100%;height:auto;max-height:270px;display:block;background:var(--slot-bg);border:1px solid var(--border);border-radius:8px;cursor:crosshair"
                      onMouseMove={handleChartHover}
                      onMouseLeave={() => setHoverIdx(null)}
                    >
                      {lineGeom.yTicks.map((tk, i) => (
                        <g key={i}>
                          <line
                            x1={PAD.l}
                            y1={tk.y}
                            x2={W - PAD.r}
                            y2={tk.y}
                            stroke="var(--border)"
                            stroke-dasharray={i === 0 ? undefined : '3 3'}
                            stroke-width="1"
                          />
                          <text
                            x={PAD.l - 6}
                            y={tk.y + 4}
                            text-anchor="end"
                            fill="var(--muted)"
                            font-size="10.5"
                            font-family="ui-monospace, Consolas, monospace"
                          >
                            {formatMetric(tk.val, '', false).trim()}
                          </text>
                        </g>
                      ))}

                      {cappedPoints.map((pt, i) => {
                        const slotW = plotW / Math.max(1, lineGeom.n);
                        const barW = Math.max(1.5, Math.min(28, slotW * 0.76));
                        const cx = PAD.l + (i + 0.5) * slotW;
                        const yVal = lineGeom.yAt(pt.value);
                        const yTop = Math.min(yVal, lineGeom.baseY);
                        const hBar = Math.max(1.5, Math.abs(lineGeom.baseY - yVal));
                        const isHi = hoverIdx === i;
                        const fill = pt.value < 0 ? (isHi ? '#fca5a5' : '#f87171') : isHi ? '#38bdf8' : '#18e0e8';
                        return (
                          <rect
                            key={i}
                            x={(cx - barW / 2).toFixed(2)}
                            y={yTop.toFixed(2)}
                            width={barW.toFixed(2)}
                            height={hBar.toFixed(2)}
                            rx={barW > 5 ? '2' : '0'}
                            fill={fill}
                            opacity={isHi ? 1 : 0.85}
                          />
                        );
                      })}

                      {lineGeom.targetLineY !== null && (
                        <line
                          x1={PAD.l}
                          y1={lineGeom.targetLineY}
                          x2={W - PAD.r}
                          y2={lineGeom.targetLineY}
                          stroke="#f5b942"
                          stroke-dasharray="5 4"
                          stroke-width="1.3"
                        />
                      )}

                      {lineGeom.xTickIndices.map((idx) => (
                        <text
                          key={idx}
                          x={PAD.l + ((idx + 0.5) / Math.max(1, lineGeom.n)) * plotW}
                          y={H - 8}
                          text-anchor="middle"
                          fill="var(--muted)"
                          font-size="10"
                          font-family="ui-monospace, Consolas, monospace"
                        >
                          {formatTime(cappedPoints[idx]?.ts || 0)}
                        </text>
                      ))}
                    </svg>
                  )}
                </div>
              )}

              {/* 5. PIE / DONUT CHART */}
              {activeChartType === 'pie' && (() => {
                const total = pieSlices.reduce((acc, s) => acc + s.value, 0);
                if (pieSlices.length === 0 || total <= 0) {
                  return (
                    <div class="muted" style="text-align:center;padding:56px 0;background:var(--slot-bg);border:1px solid var(--border);border-radius:8px">
                      {isEn ? 'No distribution data available for Pie chart.' : '暂无可用于饼图分布的数据。'}
                    </div>
                  );
                }
                let angle = -Math.PI / 2;
                const arcs = pieSlices.map((sl) => {
                  const sweep = (sl.value / total) * Math.PI * 2;
                  const path = buildPolarArcPath(95, 95, 76, 46, angle, angle + sweep);
                  angle += sweep;
                  return { ...sl, path, pct: (sl.value / total) * 100 };
                });
                const lead = arcs[0];

                return (
                  <div
                    style="background:var(--slot-bg);border:1px solid var(--border);border-radius:10px;padding:18px;display:grid;grid-template-columns:200px minmax(0,1fr);gap:18px;align-items:center"
                  >
                    <svg viewBox="0 0 190 190" style="width:190px;height:190px;margin:0 auto;display:block">
                      {arcs.map((a, idx) => (
                        <path key={idx} d={a.path} fill={a.color} stroke="var(--slot-bg)" stroke-width="2" />
                      ))}
                      <text x="95" y="92" text-anchor="middle" fill="var(--text)" font-size="20" font-weight="800" font-family="ui-monospace, Consolas, monospace">
                        {lead.pct.toFixed(1)}%
                      </text>
                      <text x="95" y="110" text-anchor="middle" fill="var(--muted)" font-size="10.5">
                        {lead.label.length > 12 ? `${lead.label.slice(0, 11)}…` : lead.label}
                      </text>
                    </svg>

                    <div style="display:flex;flex-direction:column;gap:8px">
                      {arcs.map((a, idx) => (
                        <div key={idx} class="gd-list-row" style="padding:7px 10px">
                          <div class="row" style="gap:8px">
                            <span style={`width:11px;height:11px;border-radius:3px;background:${a.color};display:inline-block`} />
                            <span style="font-size:0.95rem;font-weight:600">{a.label}</span>
                          </div>
                          <div class="row" style="gap:10px">
                            <span class="mono-sm">
                              {preview.slices.length > 0 || preview.targetValue > 0
                                ? formatMetric(a.value, preview.unit)
                                : `${a.value} ${isEn ? 'pts' : '点'}`}
                            </span>
                            <span class="badge b-info mono-sm">{a.pct.toFixed(1)}%</span>
                          </div>
                        </div>
                      ))}
                    </div>
                  </div>
                );
              })()}

              {/* 6. TIMESTAMP / VALUE / DELTA TABLE */}
              {activeChartType === 'table' && (
                <div style="max-height:320px;overflow-y:auto;border:1px solid var(--border);border-radius:8px">
                  <table>
                    <thead>
                      <tr>
                        <th style="width:48px">#</th>
                        <th>{isEn ? 'Timestamp' : '时间戳'}</th>
                        <th>{isEn ? 'Value' : '采样值'}</th>
                        <th>{isEn ? 'Delta' : '变化量 (Δ)'}</th>
                      </tr>
                    </thead>
                    <tbody>
                      {cappedPoints.length === 0 ? (
                        <tr>
                          <td colSpan={4} class="muted" style="text-align:center;padding:24px">
                            {isEn ? 'No samples collected yet.' : '暂无历史采样记录。'}
                          </td>
                        </tr>
                      ) : (
                        cappedPoints
                          .slice()
                          .reverse()
                          .map((pt, idx) => {
                            const d = pt.delta || 0;
                            return (
                              <tr key={`${pt.ts}:${idx}`}>
                                <td class="muted mono-sm">{cappedPoints.length - idx}</td>
                                <td class="mono-sm">{formatTime(pt.ts)}</td>
                                <td class="mono-sm c-cyan">{formatMetric(pt.value, preview.unit)}</td>
                                <td
                                  class="mono-sm"
                                  style={`color:${d > 0 ? 'var(--green)' : d < 0 ? 'var(--red)' : 'var(--muted)'}`}
                                >
                                  {d === 0 ? '0' : formatMetric(d, preview.unit, true)}
                                </td>
                              </tr>
                            );
                          })
                      )}
                    </tbody>
                  </table>
                </div>
              )}
            </div>
          )}
        </div>
      </div>
    </div>
  );
}
