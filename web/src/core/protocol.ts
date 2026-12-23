export type TierPreset = 'L1' | 'L2' | 'L3' | 'CUSTOM';

export type ParamType = 'INT' | 'FLOAT' | 'BOOL' | 'STRING' | 'ENUM' | 'MULTI_SELECT';

export interface ParamDescriptor {
  key: string;
  label: string;
  type: ParamType;
  l1Value: unknown;
  l2Value: unknown;
  l3Value: unknown;
  min?: number;
  max?: number;
  step?: number;
  options?: string[];
  maxLength?: number;
}

export interface HelloExtension {
  id: string;
  name: string;
  version: string;
  state: string;
  reason?: string;
  requiredMods?: string[];
  missingMods?: string[];
  panels: string[];
  tierParams: ParamDescriptor[];
}

export interface ServerLimits {
  maxTier: TierPreset;
  maxBytesPerSecPerSession: number;
  maxTickBudgetMs: number;
  maxSubscriptionsPerSession: number;
}

export interface NetworkDirectoryItem {
  networkId: string;
  sourceExt: string;
  name: string;
  owner: string;
  status: 'healthy' | 'degraded' | 'failed' | 'unknown' | string;
  stale: boolean;
  lastCheckedAt: number;
  sampleAgeMs: number;
  allowedGuests: string[];
  evidence?: Record<string, unknown>;
}

export interface HelloMessage {
  type: 'hello';
  protocolVersion: string;
  coreApiVersion: number;
  modVersion: string;
  gtnhCompat: string;
  user: {
    name: string;
    op: boolean;
    opSource: string;
    role?: 'OP' | 'OWNER' | 'GUEST' | string;
    guestOwner?: string;
  };
  serverLimits: ServerLimits;
  extensions: HelloExtension[];
  capabilities: string[];
  effectiveParams: Record<string, Record<string, unknown>>;
  networks?: NetworkDirectoryItem[];
}

export interface ScaleReportMessage {
  type: 'scale.report';
  ext: string;
  target: string;
  level: string;
  recommendedTier: TierPreset;
  metrics: Record<string, unknown>;
}

export interface BinaryFrame {
  version: number;
  op: number;
  channel: number;
  seq: number;
  flags: number;
  deflated: boolean;
  lastChunk: boolean;
  payload: Uint8Array;
}

export const EXPECTED_PROTOCOL_MAJOR = 1;

export function isProtocolCompatible(version: string): boolean {
  const major = parseInt((version || '').split('.')[0], 10);
  return major === EXPECTED_PROTOCOL_MAJOR;
}
