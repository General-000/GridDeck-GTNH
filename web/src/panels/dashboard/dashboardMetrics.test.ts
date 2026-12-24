import { describe, expect, it } from 'vitest';
import { HelloMessage } from '../../core/protocol';
import {
  classifyAeNetworks,
  computeVitalsHealth,
  deriveDashboardMetrics,
  parseAlertItem,
  parseGtMachineCounts,
  parseGtPowerFields
} from './dashboardMetrics';

function baseHello(): HelloMessage {
  return {
    type: 'hello',
    protocolVersion: '1.3',
    coreApiVersion: 4,
    modVersion: '2.7.0',
    gtnhCompat: '2.9.0',
    user: { name: 'Tester', role: 'PLAYER', op: false, opSource: '' },
    extensions: [
      { id: 'ae', name: 'AE2', state: 'ENABLED', version: '2.7.0', panels: [], tierParams: [] },
      { id: 'gt', name: 'GT5U', state: 'ENABLED', version: '2.7.0', panels: [], tierParams: [] }
    ],
    capabilities: [],
    effectiveParams: {},
    serverLimits: { maxTier: 'L3', maxBytesPerSecPerSession: 524288, maxTickBudgetMs: 1, maxSubscriptionsPerSession: 64 }
  };
}

describe('dashboardMetrics pure helpers (M-02a)', () => {
  it('classifies AE networks into mutually exclusive online/offline/stale/unknown buckets', () => {
    const counts = classifyAeNetworks(
      [
        { networkId: 'ae-ok', sourceExt: 'ae', name: 'OK', owner: 'p1', status: 'healthy', stale: false },
        { networkId: 'ae-fail', sourceExt: 'ae', name: 'Fail', owner: 'p1', status: 'failed', stale: false },
        { networkId: 'ae-stale', sourceExt: 'ae', name: 'Stale', owner: 'p1', status: 'healthy', stale: true },
        { networkId: 'rts-1', sourceExt: 'rts', name: 'RTS', owner: 'p1', status: 'healthy', stale: false }
      ],
      [
        { bridgeId: 'ae-ok', active: true, powered: true, entryCount: 10 },
        { bridgeId: 'ae-fail', active: false, powered: false, entryCount: 0 },
        { bridgeId: 'ae-unknown', entryCount: 5 }
      ]
    );
    expect(counts).toEqual({ online: 1, offline: 1, stale: 1, unknown: 1, total: 4 });
  });

  it('computes bounded vitals health score', () => {
    expect(computeVitalsHealth(20, 5)).toBe(100);
    expect(computeVitalsHealth(0, 60)).toBe(0);
    expect(computeVitalsHealth(15, 30)).toBeGreaterThan(50);
    expect(computeVitalsHealth(15, 30)).toBeLessThan(85);
  });

  it('parses GT power and machine counts cleanly from nested payloads', () => {
    const power = parseGtPowerFields({
      wireless: { available: true, storedEu: '5000000', deltaEuPerTick: 12000 },
      lsc: { count: 2, totalStoredEu: '1000', totalCapacityEu: '4000', totalInputEuPerTick: 500, totalOutputEuPerTick: 200 },
      ae: { available: true, avgUsageAePerTick: 320 }
    });
    expect(power.wirelessAvailable).toBe(true);
    expect(power.wirelessEu).toBe('5000000');
    expect(power.lscFillPct).toBeCloseTo(25, 1);
    expect(power.aeAvgPowerUsage).toBe(320);

    const machines = parseGtMachineCounts({
      machines: [
        { status: 'running' },
        { status: 'idle', hasIssue: true },
        { status: 'disabled' },
        { status: 'idle' }
      ]
    });
    expect(machines).toEqual({
      machinesTotal: 4,
      machinesRunning: 1,
      machinesIdle: 1,
      machinesIssue: 1,
      machinesDisabled: 1
    });
  });

  it('normalizes alert severities and derives null vitals when unavailable', () => {
    const al = parseAlertItem({ id: 'a1', severity: 'CRITICAL', title: 'Heap High', message: '92%', ts: 12345 });
    expect(al).toEqual({ id: 'a1', severity: 'error', title: 'Heap High', message: '92%', ts: 12345, acked: false });

    const m = deriveDashboardMetrics({
      vitals: null,
      vitalsFailed: true,
      aeSummary: { networks: 0, networkEntries: [], entries: 0, busyCpus: 0, totalCpus: 0, activeJobs: [] },
      gtSummary: {
        loaded: false,
        powerLoaded: false,
        powerFailed: false,
        powerLastOkAt: 0,
        machinesLoaded: false,
        machinesFailed: false,
        machinesLastOkAt: 0,
        wirelessAvailable: false,
        wirelessEu: '0',
        wirelessDeltaEut: 0,
        lscCount: 0,
        lscTotalStored: '0',
        lscTotalCapacity: '0',
        lscFillPct: 0,
        lscInputEut: 0,
        lscOutputEut: 0,
        aeAvailable: false,
        aeAvgPowerUsage: 0,
        machinesTotal: 0,
        machinesRunning: 0,
        machinesIdle: 0,
        machinesIssue: 0,
        machinesDisabled: 0
      },
      questSummary: { loaded: false, total: 0, completed: 0, unclaimed: 0, chapters: 0 },
      hello: baseHello(),
      activeExtIds: new Set(['ae', 'gt']),
      lang: 'zh'
    });
    expect(m.hasVitals).toBe(false);
    expect(m.tpsVal).toBeNull();
    expect(m.msptVal).toBeNull();
    expect(m.vitalsHealthPct).toBeNull();
    expect(m.gtMainText).toBe('—');
  });
});
