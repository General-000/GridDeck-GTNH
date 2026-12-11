export interface AeTerminalInfo {
  type: string;
  label: string;
  total: number;
  online: number;
  iconKey?: string;
}

interface Props {
  terminals: AeTerminalInfo[];
}

export function AeTerminalBar({ terminals }: Props) {
  if (!terminals || terminals.length === 0) {
    return (
      <div class="ae-term-bar muted">
        已装终端：当前网络未检测到在线 ME 终端（仅接入中枢仍可只读查看存储）
      </div>
    );
  }
  return (
    <div class="ae-term-bar">
      <span class="muted" style="margin-right:4px">已装终端：</span>
      {terminals.map((t) => (
        <span
          key={t.type}
          class={`badge ${t.online > 0 ? 'b-ok' : 'b-warn'}`}
          title={`${t.label}：在线 ${t.online} / 总计 ${t.total}`}
        >
          {t.label} {t.online}/{t.total}
        </span>
      ))}
    </div>
  );
}
