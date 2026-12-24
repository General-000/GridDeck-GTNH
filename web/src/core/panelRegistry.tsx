import { Component, ComponentChildren, VNode } from 'preact';
import { HelloMessage, NetworkDirectoryItem, TierPreset } from './protocol';

export type UiLang = 'zh' | 'en';

export interface RouteHint {
  subTab?: string;
  stackFilter?: string;
  craftableOnly?: boolean;
  adminTab?: string;
}

export interface RtsFocusTarget {
  dim: number;
  x: number;
  y: number;
  z: number;
  label?: string;
}

export interface PanelProps {
  hello: HelloMessage;
  tierPreset: TierPreset;
  effectiveParams: Record<string, Record<string, unknown>>;
  lang?: UiLang;
  browsingMode?: boolean;
  selectedNetworkId?: string;
  networks?: NetworkDirectoryItem[];
  routeHint?: RouteHint;
  rtsFocusTarget?: RtsFocusTarget | null;
  onNavigate?: (navId: string, hint?: RouteHint) => void;
  onFocusInRts?: (target: RtsFocusTarget) => void;
  onSelectNetwork?: (networkId: string) => void;
  onOpenTierDrawer?: () => void;
}

export interface PanelDefinition {
  key: string;
  title: string;
  extId: string;
  render: (props: PanelProps) => VNode;
}

const registry = new Map<string, PanelDefinition>();

export function registerPanel(def: PanelDefinition): void {
  registry.set(def.key, def);
}

export function getPanel(key: string): PanelDefinition | undefined {
  return registry.get(key);
}

interface BoundaryProps {
  panelKey: string;
  lang?: UiLang;
  children: ComponentChildren;
}

interface BoundaryState {
  error: Error | null;
}

export class PanelErrorBoundary extends Component<BoundaryProps, BoundaryState> {
  state: BoundaryState = { error: null };

  static getDerivedStateFromError(error: Error): BoundaryState {
    return { error };
  }

  componentDidUpdate(prevProps: BoundaryProps): void {
    if (prevProps.panelKey !== this.props.panelKey && this.state.error) {
      this.setState({ error: null });
    }
  }

  render() {
    if (this.state.error) {
      const isEn = this.props.lang === 'en';
      return (
        <div class="card error-boundary">
          <h3>
            {isEn
              ? 'Panel Runtime Error (Isolated by Error Boundary)'
              : '面板运行异常（已被主体错误边界隔离）'}
          </h3>
          <p class="muted">
            {isEn ? (
              <>
                Panel <code>{this.props.panelKey}</code> threw an uncaught error. The GridDeck shell and other panels remain unaffected.
              </>
            ) : (
              <>
                面板 <code>{this.props.panelKey}</code> 抛出未捕获错误，GridDeck 外壳与其他面板不受影响。
              </>
            )}
          </p>
          <pre>{this.state.error.message}</pre>
          <button type="button" class="btn" onClick={() => this.setState({ error: null })}>
            {isEn ? 'Remount Panel' : '重新挂载面板'}
          </button>
        </div>
      );
    }
    return this.props.children;
  }
}
