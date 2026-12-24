import { GameIcon } from '../../components/GameIcon';
import { tr } from '../../core/i18n';
import { UiLang } from '../../core/panelRegistry';

export interface AeTerminalInfo {
  type: string;
  label: string;
  total: number;
  online: number;
  iconKey?: string;
}

interface Props {
  terminals: AeTerminalInfo[];
  lang?: UiLang;
}

export function AeTerminalBar({ terminals, lang }: Props) {
  const barStyle =
    'background:var(--slot-bg);border-top:2px solid var(--slot-lo);border-left:2px solid var(--slot-lo);border-right:1px solid var(--slot-hi);border-bottom:1px solid var(--slot-hi);border-radius:3px;padding:5px 9px;min-width:0;flex:1 1 260px';

  if (!terminals || terminals.length === 0) {
    return (
      <div class="ae-term-bar muted" style={`${barStyle};font-size:0.88rem`}>
        <span
          style="display:inline-block;width:6px;height:6px;border-radius:1px;background:var(--amber);flex-shrink:0"
          aria-hidden="true"
        />
        <span>
          {tr(
            lang,
            '已装终端：当前网络未检测到在线 ME 终端（仅接入中枢仍可只读查看存储）',
            'Terminals: No online ME terminals detected (read-only storage browsing still available)'
          )}
        </span>
      </div>
    );
  }
  return (
    <div class="ae-term-bar" style={barStyle}>
      <span class="muted mono-sm" style="margin-right:2px;font-size:0.85rem;white-space:nowrap">
        {tr(lang, 'ME 终端总线：', 'ME Terminals:')}
      </span>
      {terminals.map((t) => {
        const isOnline = t.online > 0;
        return (
          <span
            key={t.type}
            class={`badge ${isOnline ? 'b-ok' : 'b-warn'}`}
            style="gap:5px;padding:2px 7px"
            title={tr(
              lang,
              `${t.label}：在线 ${t.online} / 总计 ${t.total}`,
              `${t.label}: ${t.online} online / ${t.total} total`
            )}
          >
            <span
              style={`display:inline-block;width:6px;height:6px;border-radius:1px;background:${isOnline ? 'var(--green)' : 'var(--amber)'};box-shadow:0 0 4px ${isOnline ? 'var(--green)' : 'var(--amber)'};flex-shrink:0`}
              aria-hidden="true"
            />
            {t.iconKey && <GameIcon iconKey={t.iconKey} label={t.label} size={14} />}
            <span>{t.label}</span>
            <span style="opacity:0.9">
              {t.online}/{t.total}
            </span>
          </span>
        );
      })}
    </div>
  );
}
