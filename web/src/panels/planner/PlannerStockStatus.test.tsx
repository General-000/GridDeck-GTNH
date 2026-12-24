import { render } from 'preact';
import { act } from 'preact/test-utils';
import { afterEach, expect, it, vi } from 'vitest';
import { socket } from '../../core/GridDeckSocket';
import type { HelloMessage } from '../../core/protocol';
import PlannerPanel from './PlannerPanel';

const hello: HelloMessage = {
  type: 'hello', protocolVersion: '1.3', coreApiVersion: 4, modVersion: '2.7.0', gtnhCompat: '2.9.0',
  user: { name: 'Alice', op: false, role: 'OWNER', opSource: '' },
  serverLimits: { maxTier: 'L3', maxBytesPerSecPerSession: 524288, maxTickBudgetMs: 1, maxSubscriptionsPerSession: 64 },
  extensions: [], capabilities: [], effectiveParams: {}
};

const root = document.createElement('div');
afterEach(() => {
  render(null, root);
  root.remove();
  vi.restoreAllMocks();
});

it('distinguishes confirmed zero stock shortage from unknown stock when a batch fails', async () => {
  document.body.appendChild(root);
  vi.spyOn(socket, 'request').mockImplementation(async (type) => {
    switch (type) {
      case 'ext.ae.networks.list':
        return { payload: { networks: [{ bridgeId: 'net1', name: 'Main' }] } };
      case 'ext.planner.list':
        return {
          payload: {
            ok: true,
            aeAvailable: true,
            plans: [
              {
                id: 'p1',
                title: 'Batch Plan',
                group: '默认',
                priority: 'normal',
                done: false,
                targets: [
                  {
                    id: 't-zero',
                    key: 'item:minecraft:iron_ingot@0',
                    name: 'Confirmed Zero Iron',
                    targetAmount: 64,
                    have: 0,
                    deficit: 64,
                    aeAvailable: true,
                    stockStatus: 'known'
                  },
                  {
                    id: 't-unknown',
                    key: 'item:minecraft:gold_ingot@0',
                    name: 'Unknown Batch Gold',
                    targetAmount: 64,
                    have: 0,
                    deficit: 64,
                    aeAvailable: false,
                    stockStatus: 'unknown'
                  }
                ]
              }
            ]
          }
        };
      default:
        throw new Error('Unexpected request: ' + type);
    }
  });

  await act(async () => {
    render(<PlannerPanel hello={hello} lang="zh" tierPreset="L3" effectiveParams={{}} selectedNetworkId="net1" />, root);
  });

  await vi.waitFor(() => expect(root.textContent).toContain('Confirmed Zero Iron'));
  expect(root.textContent).toContain('Unknown Batch Gold');
  // Confirmed zero shows shortage 64; unavailable item shows 库存未知 and is NOT counted in shortage KPI (1 / 2, not 2 / 2)
  expect(root.textContent).toContain('缺口 64');
  expect(root.textContent).toContain('库存未知');

  const kpiCards = Array.from(root.querySelectorAll('.gd-kpi-card'));
  const shortageCard = kpiCards.find((c) => c.textContent?.includes('缺口材料项'));
  expect(shortageCard?.textContent).toContain('1');
  expect(shortageCard?.textContent).not.toContain('2/ 2');
  expect(shortageCard?.textContent).not.toContain('2 / 2');
});
