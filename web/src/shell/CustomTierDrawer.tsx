import { useState } from 'preact/hooks';
import { HelloExtension, ParamDescriptor, ServerLimits, TierPreset } from '../core/protocol';

interface Props {
  extensions: HelloExtension[];
  serverLimits: ServerLimits;
  currentPreset: TierPreset;
  effectiveParams: Record<string, Record<string, unknown>>;
  onApply: (preset: TierPreset, overrides?: Record<string, Record<string, unknown>>) => Promise<void>;
  onClose: () => void;
}

export function CustomTierDrawer({ extensions, serverLimits, currentPreset, effectiveParams, onApply, onClose }: Props) {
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
        <label class="row">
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
              <option key={opt} value={opt}>{opt}</option>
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
                class={`btn ${on ? 'active' : ''}`}
                onClick={() => {
                  const next = on ? selected.filter((x) => x !== opt) : [...selected, opt];
                  setVal(extId, p.key, next);
                }}
              >
                {opt}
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
        <h3 style="margin:0;color:var(--cyan)">自定义显示与传输档位</h3>
        <button class="btn" onClick={onClose}>关闭</button>
      </div>
      <p class="muted">
        当前档位：<code>{currentPreset}</code> · 服主硬上限：<code>{serverLimits.maxTier}</code> ·
        每会话订阅上限 <code>{serverLimits.maxSubscriptionsPerSession}</code>
      </p>

      {withParams.length === 0 ? (
        <p class="muted">当前没有已启用的扩展注册自定义参数，系统按默认 <code>L2</code> 运行。</p>
      ) : (
        withParams.map((ext) => (
          <div class="card" key={ext.id}>
            <div style="font-weight:600;margin-bottom:8px">{ext.name} (<code>ext.{ext.id}</code>)</div>
            {ext.tierParams.map((p) => (
              <div key={p.key} style="margin-bottom:10px">{renderControl(ext.id, p)}</div>
            ))}
          </div>
        ))
      )}

      <div class="row">
        <button
          class="btn primary"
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
          应用 Custom 配置
        </button>
      </div>
    </div>
  );
}
