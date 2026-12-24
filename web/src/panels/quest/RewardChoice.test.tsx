import { render } from 'preact';
import { act } from 'preact/test-utils';
import { afterEach, expect, it, vi } from 'vitest';
import { socket } from '../../core/GridDeckSocket';
import type { HelloMessage } from '../../core/protocol';
import QuestbookPanel from './QuestbookPanel';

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

it.each([
  { change: false, failRefresh: false },
  { change: true, failRefresh: false },
  { change: true, failRefresh: true }
])('reward selection (switch = $change, refresh failed = $failRefresh)', async ({ change, failRefresh }) => {
  document.body.appendChild(root);
  const quest = { questId: 'q1', title: 'Delivery', state: 'UNCLAIMED', x: 24, y: 24 };
  const rewards = [{ rewardIndex: 0, type: 'choice', choices: [
    { key: 'iron', displayName: 'Iron' }, { key: 'gold', displayName: 'Gold' }
  ] }];
  let detailCalls = 0;
  const request = vi.spyOn(socket, 'request').mockImplementation(async (type) => {
    switch (type) {
      case 'ext.ae.networks.list': return { payload: { networks: [{ bridgeId: 'A' }, { bridgeId: 'B' }] } };
      case 'ext.quest.lines.list': return { payload: { lines: [{ lineId: 'line1', title: 'Test' }] } };
      case 'ext.quest.line.graph': return { payload: { nodes: [quest] } };
      case 'ext.quest.detail':
        detailCalls++;
        if (failRefresh && detailCalls === 2) throw new Error('B detail unavailable');
        return { payload: { ...quest, rewards, canClaimToAe: true } };
      case 'ext.quest.claim': return { payload: { ok: true } };
      default: throw new Error('Unexpected request ' + type);
    }
  });
  await act(async () => {
    render(<QuestbookPanel hello={hello} lang="en" tierPreset="L3" effectiveParams={{}} selectedNetworkId="A" />, root);
  });
  const node = await vi.waitFor(() => {
    const el = root.querySelector('svg g[transform="translate(24, 24)"]');
    if (!el) throw new Error('Missing quest node');
    return el;
  });
  await act(async () => { node.dispatchEvent(new MouseEvent('click', { bubbles: true })); });
  const radios = () => root.querySelectorAll<HTMLInputElement>('input[type=radio]');
  await vi.waitFor(() => expect(radios().length).toBe(2));
  await act(async () => { radios()[1].click(); });
  expect(radios()[1].closest('label')?.classList.contains('selected')).toBe(true);
  if (change) {
    const menu = root.querySelector<HTMLSelectElement>('select.gd-net-select')!;
    await act(async () => {
      menu.value = 'B';
      menu.dispatchEvent(new Event('change', { bubbles: true }));
    });
    await vi.waitFor(() => expect(request.mock.calls.filter(([type]) => type === 'ext.quest.detail')).toHaveLength(2));
  }
  if (failRefresh) {
    await vi.waitFor(() => expect(root.textContent).toContain('B detail unavailable'));
    const oldButton = Array.from(root.querySelectorAll('button')).find((b) => b.textContent === 'Claim to AE Network');
    if (oldButton && !oldButton.disabled) {
      await act(async () => {
        oldButton.click();
      });
    }
    const claims = request.mock.calls.filter(([type]) => type === 'ext.quest.claim');
    expect(claims, 'Stale details from A cannot authorize a claim on B').toEqual([]);
    return;
  }
  const claim = Array.from(root.querySelectorAll('button')).find((b) => b.textContent === 'Claim to AE Network');
  expect(claim?.disabled).toBe(false);
  await act(async () => { claim!.click(); });
  const payload = request.mock.calls.find(([type]) => type === 'ext.quest.claim')?.[1]?.payload;
  expect(payload).toMatchObject({ questId: 'q1', bridgeId: change ? 'B' : 'A', choiceSelections: { '0': 1 } });
});

it('follows selected option across reorder and localized label update', async () => {
  document.body.appendChild(root);
  const quest = { questId: 'q1', title: 'Delivery', state: 'UNCLAIMED', x: 24, y: 24 };
  let detailCalls = 0;
  const request = vi.spyOn(socket, 'request').mockImplementation(async (type) => {
    switch (type) {
      case 'ext.ae.networks.list': return { payload: { networks: [{ bridgeId: 'A' }, { bridgeId: 'B' }] } };
      case 'ext.quest.lines.list': return { payload: { lines: [{ lineId: 'line1', title: 'Test' }] } };
      case 'ext.quest.line.graph': return { payload: { nodes: [quest] } };
      case 'ext.quest.detail': {
        detailCalls++;
        // Second fetch reorders Gold to index 0 and localizes displayName -> selection MUST follow key='gold'
        const choices = detailCalls === 1
          ? [{ key: 'iron', displayName: 'Iron' }, { key: 'gold', displayName: 'Gold' }]
          : [{ key: 'gold', displayName: '金锭' }, { key: 'iron', displayName: '铁锭' }];
        return { payload: { ...quest, rewards: [{ rewardIndex: 0, type: 'choice', choices }], canClaimToAe: true } };
      }
      case 'ext.quest.claim': return { payload: { ok: true } };
      default: throw new Error('Unexpected request ' + type);
    }
  });
  await act(async () => {
    render(<QuestbookPanel hello={hello} lang="en" tierPreset="L3" effectiveParams={{}} selectedNetworkId="A" />, root);
  });
  const node = await vi.waitFor(() => {
    const el = root.querySelector('svg g[transform="translate(24, 24)"]');
    if (!el) throw new Error('Missing quest node');
    return el;
  });
  await act(async () => { node.dispatchEvent(new MouseEvent('click', { bubbles: true })); });
  const radios = () => root.querySelectorAll<HTMLInputElement>('input[type=radio]');
  await vi.waitFor(() => expect(radios().length).toBe(2));
  await act(async () => { radios()[1].click(); }); // Pick Gold

  const menu = root.querySelector<HTMLSelectElement>('select.gd-net-select')!;
  await act(async () => {
    menu.value = 'B';
    menu.dispatchEvent(new Event('change', { bubbles: true }));
  });
  await vi.waitFor(() => expect(detailCalls).toBe(2));
  // Gold moved to index 0 -> index 0 MUST now be selected!
  expect(radios()[0].checked).toBe(true);
  expect(radios()[1].checked).toBe(false);

  const claim = Array.from(root.querySelectorAll('button')).find((b) => b.textContent === 'Claim to AE Network');
  await act(async () => { claim!.click(); });
  const payload = request.mock.calls.find(([type]) => type === 'ext.quest.claim')?.[1]?.payload;
  expect(payload).toMatchObject({ questId: 'q1', bridgeId: 'B', choiceSelections: { '0': 0 } });
});

it('requires reselection if chosen option disappears, blocks claim during refresh, and isolates across quests', async () => {
  document.body.appendChild(root);
  const q1 = { questId: 'q1', title: 'Delivery 1', state: 'UNCLAIMED', x: 24, y: 24 };
  const q2 = { questId: 'q2', title: 'Delivery 2', state: 'UNCLAIMED', x: 96, y: 24 };
  let q1Calls = 0;
  let releasePendingRefresh: (() => void) | null = null;

  const request = vi.spyOn(socket, 'request').mockImplementation(async (type, params) => {
    switch (type) {
      case 'ext.ae.networks.list': return { payload: { networks: [{ bridgeId: 'A' }, { bridgeId: 'B' }] } };
      case 'ext.quest.lines.list': return { payload: { lines: [{ lineId: 'line1', title: 'Test' }] } };
      case 'ext.quest.line.graph': return { payload: { nodes: [q1, q2] } };
      case 'ext.quest.detail': {
        const qid = (params as { payload?: { questId?: string } })?.payload?.questId;
        if (qid === 'q2') {
          return {
            payload: {
              ...q2,
              rewards: [{ rewardIndex: 0, type: 'choice', choices: [{ key: 'tin', displayName: 'Tin' }, { key: 'lead', displayName: 'Lead' }] }],
              canClaimToAe: true
            }
          };
        }
        q1Calls++;
        if (q1Calls === 1) {
          return {
            payload: {
              ...q1,
              rewards: [{ rewardIndex: 0, type: 'choice', choices: [{ key: 'iron', displayName: 'Iron' }, { key: 'gold', displayName: 'Gold' }] }],
              canClaimToAe: true
            }
          };
        }
        await new Promise<void>((resolve) => { releasePendingRefresh = resolve; });
        return {
          payload: {
            ...q1,
            rewards: [{ rewardIndex: 0, type: 'choice', choices: [{ key: 'iron', displayName: 'Iron' }, { key: 'copper', displayName: 'Copper' }] }],
            canClaimToAe: true
          }
        };
      }
      case 'ext.quest.claim': return { payload: { ok: true } };
      default: throw new Error('Unexpected request ' + type);
    }
  });

  await act(async () => {
    render(<QuestbookPanel hello={hello} lang="en" tierPreset="L3" effectiveParams={{}} selectedNetworkId="A" />, root);
  });
  const node1 = await vi.waitFor(() => {
    const el = root.querySelector('svg g[transform="translate(24, 24)"]');
    if (!el) throw new Error('Missing q1 node');
    return el;
  });
  await act(async () => { node1.dispatchEvent(new MouseEvent('click', { bubbles: true })); });
  const radios = () => root.querySelectorAll<HTMLInputElement>('input[type=radio]');
  await vi.waitFor(() => expect(radios().length).toBe(2));
  await act(async () => { radios()[1].click(); }); // Pick Gold

  // Trigger network switch; while detail refresh is in flight, Claim MUST be disabled!
  const menu = root.querySelector<HTMLSelectElement>('select.gd-net-select')!;
  await act(async () => {
    menu.value = 'B';
    menu.dispatchEvent(new Event('change', { bubbles: true }));
  });
  const claimBtn = () => Array.from(root.querySelectorAll('button')).find((b) => b.textContent === 'Claim to AE Network');
  await vi.waitFor(() => expect(claimBtn()?.disabled).toBe(true));

  // Complete refresh where Gold disappeared (replaced by Copper) -> MUST NOT auto-pick index 0; Claim stays disabled!
  await act(async () => { releasePendingRefresh?.(); });
  await vi.waitFor(() => expect(root.textContent).toContain('Copper'));
  expect(radios()[0].checked).toBe(false);
  expect(radios()[1].checked).toBe(false);
  expect(claimBtn()?.disabled).toBe(true);

  // User explicitly re-selects Copper (index 1) -> Claim re-enables!
  await act(async () => { radios()[1].click(); });
  expect(claimBtn()?.disabled).toBe(false);

  // Switching to q2 MUST NOT inherit q1's index 1 selection (starts cleanly at q2's index 0 = Tin)!
  const node2 = root.querySelector('svg g[transform="translate(96, 24)"]')!;
  await act(async () => { node2.dispatchEvent(new MouseEvent('click', { bubbles: true })); });
  await vi.waitFor(() => expect(root.textContent).toContain('Tin'));
  expect(radios()[0].checked).toBe(true);
  expect(radios()[1].checked).toBe(false);
  expect(request.mock.calls.filter(([type]) => type === 'ext.quest.claim')).toHaveLength(0);
});
