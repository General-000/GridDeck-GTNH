import { useState } from 'preact/hooks';
import { HelloExtension, ParamDescriptor, ServerLimits, TierPreset } from '../core/protocol';
import { UiLang } from '../core/panelRegistry';
import { labelExtName, labelTier, labelTierEnumOption } from '../core/i18n';

interface Props {
  lang?: UiLang;
  extensions: HelloExtension[];
  serverLimits: ServerLimits;
  currentPreset: TierPreset;
  effectiveParams: Record<string, Record<string, unknown>>;
  onApply: (preset: TierPreset, overrides?: Record<string, Record<string, unknown>>) => Promise<void>;
  onClose: () => void;
}

export function CustomTierDrawer({
  lang = 'zh',
  extensions,
  serverLimits,
  currentPreset,
  effectiveParams,
  onApply,
  onClose
}: Props) {
  const isEn = lang === 'en';
  const [draft, setDraft] = useState<Record<string, Record<string, unknown>>>(() => {
    const copy: Record<string, Record<string, unknown>> = {};
    for (const ext of extensions) {
      copy[ext.id] = { ...(effectiveParams[ext.id] || {}) };
    }
    return copy;
  });
  const [saving, setSaving] = useState(false);

  function setVal(extId: string, key: string, value: unknown) {
    setDraft((prev) => ({
      ...prev,
      [extId]: { ...(prev[extId] || {}), [key]: value }
    }));
  }

  function renderControl(extId: string, p: ParamDescriptor) {
    const val = draft[extId]?.[p.key] ?? p.l2Value;
    if (p.type === 'BOOL') {
      return (
        <label class="rts-check">
          <input
            type="checkbox"
            checked={Boolean(val)}
            onChange={(e) => setVal(extId, p.key, (e.target as HTMLInputElement).checked)}
          />
          <span>{p.label}</span>
        </label>
      );
    }
    if (p.type === 'INT' || p.type === 'FLOAT') {
      const step = p.type === 'FLOAT' ? (p.step ?? 0.1) : (p.step ?? 1);
      return (
        <div class="field">
          <label class="muted">
            {p.label}：<code>{String(val)}</code>
          </label>
          <input
            type="number"
            min={p.min}
            max={p.max}
            step={step}
            value={String(val)}
            onInput={(e) => {
              const raw = (e.target as HTMLInputElement).value;
              setVal(extId, p.key, p.type === 'INT' ? parseInt(raw, 10) : parseFloat(raw));
            }}
          />
        </div>
      );
    }
    if (p.type === 'STRING') {
      return (
        <div class="field">
          <label class="muted">{p.label}</label>
          <input
            type="text"
            maxLength={p.maxLength}
            value={String(val ?? '')}
            onInput={(e) => setVal(extId, p.key, (e.target as HTMLInputElement).value)}
          />
        </div>
      );
    }
    if (p.type === 'ENUM') {
      return (
        <div class="field">
          <label class="muted">{p.label}</label>
          <select value={String(val ?? '')} onChange={(e) => setVal(extId, p.key, (e.target as HTMLSelectElement).value)}>
            {(p.options || []).map((opt) => (
              <option key={opt} value={opt}>
                {labelTierEnumOption(lang, opt)}
              </option>
            ))}
          </select>
        </div>
      );
    }
    const selected = Array.isArray(val) ? (val as string[]) : [];
    return (
      <div class="field">
        <label class="muted">{p.label}</label>
        <div class="row">
          {(p.options || []).map((opt) => {
            const on = selected.includes(opt);
            return (
              <button
                key={opt}
                type="button"
                class={`btn btn-xs ${on ? 'active' : ''}`}
                onClick={() => {
                  const next = on ? selected.filter((x) => x !== opt) : [...selected, opt];
                  setVal(extId, p.key, next);
                }}
              >
                {labelTierEnumOption(lang, opt)}
              </button>
            );
          })}
        </div>
      </div>
    );
  }

  const withParams = extensions.filter((e) => e.tierParams && e.tierParams.length > 0);

  return (
    <div class="drawer">
      <div class="row" style="justify-content:space-between;margin-bottom:12px">
        <h3 style="margin:0;color:var(--accent)">
          {isEn ? 'Custom Display & Bandwidth Tier' : '自定义显示与传输档位'}
        </h3>
        <button type="button" class="btn btn-xs" onClick={onClose}>
          {isEn ? 'Close' : '关闭'}
        </button>
      </div>
      <p class="muted" style="margin-top:0">
        {isEn ? 'Current Tier' : '当前档位'}：<code>{labelTier(lang, currentPreset)}</code> ·{' '}
        {isEn ? 'Server Cap' : '服主上限'}：<code>{labelTier(lang, serverLimits.maxTier)}</code> ·{' '}
        {isEn ? 'Max Subs' : '每会话订阅上限'} <code>{serverLimits.maxSubscriptionsPerSession}</code>
      </p>

      {withParams.length === 0 ? (
        <p class="muted">
          {isEn
            ? 'No active extension exposes custom tier parameters; running on default L2.'
            : '当前没有已启用的扩展注册自定义参数，系统按默认 L2 均衡档位运行。'}
        </p>
      ) : (
        withParams.map((ext) => (
          <div class="card" key={ext.id}>
            <div style="font-weight:700;margin-bottom:10px;display:flex;align-items:center;justify-content:space-between;gap:8px">
              <span>{labelExtName(lang, ext.id, ext.name)}</span>
              <code style="font-size:0.85rem">ext.{ext.id}</code>
            </div>
            {ext.tierParams.map((p) => (
              <div key={p.key} style="margin-bottom:10px">
                {renderControl(ext.id, p)}
              </div>
            ))}
          </div>
        ))
      )}

      <div class="row">
        <button
          type="button"
          class="btn accent"
          style="width:100%"
          disabled={saving || withParams.length === 0}
          onClick={async () => {
            setSaving(true);
            try {
              await onApply('CUSTOM', draft);
              onClose();
            } finally {
              setSaving(false);
            }
          }}
        >
          {saving ? (isEn ? 'Applying…' : '正在应用…') : isEn ? 'Apply Custom Tier' : '应用自定义档位配置'}
        </button>
      </div>
    </div>
  );
}
