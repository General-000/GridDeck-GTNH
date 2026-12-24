import { render } from 'preact';
import { act } from 'preact/test-utils';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { socket } from '../../core/GridDeckSocket';
import type { HelloMessage } from '../../core/protocol';
import { defaultUiPrefs } from '../../core/uiPrefs';
import DashboardPanel from './DashboardPanel';

const root = document.createElement('div');
const hello: HelloMessage = {
  type: 'hello', protocolVersion: '1.3', coreApiVersion: 4, modVersion: '2.7.0', gtnhCompat: '2.9.0',
  user: { name: 'Alice', op: false, role: 'OWNER', opSource: '' },
  serverLimits: { maxTier: 'L3', maxBytesPerSecPerSession: 524288, maxTickBudgetMs: 1, maxSubscriptionsPerSession: 64 },
  extensions: [], capabilities: [], effectiveParams: {}
};
const vitals = {
  tps: 20, mspt: 25, heapUsedMb: 100, heapMaxMb: 200, lastTickUsedMs: 0.5,
  uptimeSeconds: 100, activeSessions: 1, totalSubscriptions: 0, queueDepth: 0, tasksThisTick: 1
};

beforeEach(() => {
  document.body.appendChild(root);
  vi.spyOn(socket, 'isOpen', 'get').mockReturnValue(true);
});

afterEach(() => {
  render(null, root);
  root.remove();
  vi.restoreAllMocks();
});

async function renderDashboard(enableAe: boolean) {
  const extensions = enableAe
    ? [{ id: 'ae', name: 'AE', version: '2.7.0', state: 'ENABLED', panels: [], tierParams: [] }]
    : [];
  await act(async () => {
    render(
      <DashboardPanel
        hello={{ ...hello, extensions }}
        lang="zh"
        tierPreset="L3"
        effectiveParams={{}}
        prefs={{ ...defaultUiPrefs(), dashboardStyle: 'bento' }}
        widgets={[]}
        onChangeWidgets={() => {}}
      />,
      root
    );
  });
}

it.each([true, false])('GD-05: counts one visible AE network once (active = %s)', async (active) => {
  const network = {
    networkId: 'n1',
    sourceExt: 'ae',
    name: 'Net',
    stale: false,
    status: active ? 'healthy' : 'failed'
  };
  const request = vi.spyOn(socket, 'request').mockImplementation(async (type) => {
    switch (type) {
      case 'platform.vitals':
        return { payload: { ...vitals, networks: [network] } };
      case 'ext.ae.networks.list':
        return { payload: { networks: [{ bridgeId: 'n1', active, powered: active, entryCount: 0 }] } };
      case 'ext.ae.cpu.status':
        return { payload: { cpus: [] } };
      default:
        throw new Error(type);
    }
  });
  await renderDashboard(true);
  await vi.waitFor(() => expect(request.mock.calls.map((c) => c[0])).toContain('ext.ae.cpu.status'));
  function count(label: string) {
    const el = Array.from(root.querySelectorAll('span')).find((e) => e.textContent === label && !e.children.length);
    return el?.parentElement?.parentElement?.querySelector('strong')?.textContent;
  }
  await vi.waitFor(() => expect(count('离线网络')).toBe(active ? '0' : '1'));
  expect([count('在线网络'), count('离线网络')]).toEqual(active ? ['1', '0'] : ['0', '1']);
});

it('GD-05: classifies a stale AE network separately without double counting as online or offline', async () => {
  const network = {
    networkId: 'n1',
    sourceExt: 'ae',
    name: 'StaleNet',
    stale: true,
    status: 'healthy'
  };
  const request = vi.spyOn(socket, 'request').mockImplementation(async (type) => {
    switch (type) {
      case 'platform.vitals':
        return { payload: { ...vitals, networks: [network] } };
      case 'ext.ae.networks.list':
        return { payload: { networks: [{ bridgeId: 'n1', active: true, powered: true, entryCount: 12 }] } };
      case 'ext.ae.cpu.status':
        return { payload: { cpus: [] } };
      default:
        throw new Error(type);
    }
  });
  await renderDashboard(true);
  await vi.waitFor(() => expect(request.mock.calls.map((c) => c[0])).toContain('ext.ae.cpu.status'));
  function count(label: string) {
    const el = Array.from(root.querySelectorAll('span')).find((e) => e.textContent === label && !e.children.length);
    return el?.parentElement?.parentElement?.querySelector('strong')?.textContent;
  }
  await vi.waitFor(() => expect(count('过期网络')).toBe('1'));
  expect([count('在线网络'), count('离线网络'), count('过期网络')]).toEqual(['0', '0', '1']);
});

it.each([true, false])('GD-04: shows a healthy loop only with valid vitals (available = %s)', async (available) => {
  const request = vi.spyOn(socket, 'request').mockImplementation(async (type) => {
    if (type !== 'platform.vitals') throw new Error(type);
    if (!available) throw new Error('Simulated vitals timeout');
    return { payload: { ...vitals, networks: [] } };
  });
  vi.spyOn(console, 'warn').mockImplementation(() => {});
  await renderDashboard(false);
  await vi.waitFor(() => expect(root.textContent).toContain(available ? '100 / 200 MB' : '降级 1'));
  expect(request.mock.calls[0][0]).toBe('platform.vitals');
  const text = root.textContent || '';
  expect(text.includes('服务端主循环运行平稳')).toBe(available);
  if (!available) {
    expect(text).not.toContain('20.0TPS');
    expect(text).not.toContain('20.0 TPS');
    expect(text).toContain('暂无数据');
    expect(root.querySelector('svg[aria-label^="健康度"]')?.getAttribute('aria-label')).not.toContain('100%');
  }
});

it('GD-04: marks cached vitals stale on subsequent failure without appending duplicate history, then recovers', async () => {
  let failVitals = false;
  vi.spyOn(socket, 'request').mockImplementation(async (type) => {
    if (type !== 'platform.vitals') throw new Error(type);
    if (failVitals) throw new Error('Simulated follow-up failure');
    return { payload: { ...vitals, networks: [] } };
  });
  vi.spyOn(console, 'warn').mockImplementation(() => {});
  await renderDashboard(false);
  await vi.waitFor(() => expect(root.textContent).toContain('100 / 200 MB'));
  await vi.waitFor(() => expect(root.textContent).toContain('1/16'));

  // Subsequent refresh fails -> MUST NOT append 2/16, MUST mark stale
  failVitals = true;
  const refreshBtn = Array.from(root.querySelectorAll('button')).find((b) => b.textContent?.includes('刷新'));
  expect(refreshBtn).toBeTruthy();
  await act(async () => { refreshBtn!.click(); });
  await vi.waitFor(() => expect(root.textContent).toContain('降级 1'));
  expect(root.textContent).toContain('1/16');
  expect(root.textContent).not.toContain('2/16');
  expect(root.textContent).toContain('已过期');

  // Next refresh recovers -> appends 2/16 and clears stale marker
  failVitals = false;
  await act(async () => { refreshBtn!.click(); });
  await vi.waitFor(() => expect(root.textContent).toContain('2/16'));
  expect(root.textContent).not.toContain('已过期');
});

it.each([false, true])('GD-04: GT and alert status needs fresh data (unavailable = %s)', async (unavailable) => {
  const extensions = ['gt', 'alerts'].map((id) => ({
    id,
    name: id,
    version: '2.7.1',
    state: 'ENABLED',
    panels: [],
    tierParams: []
  }));
  vi.spyOn(console, 'warn').mockImplementation(() => {});
  const request = vi.spyOn(socket, 'request').mockImplementation(async (type) => {
    if (type === 'platform.vitals') return { payload: { ...vitals, networks: [] } };
    if (unavailable) throw new Error('Missing sample ' + type);
    if (type === 'ext.gt.power.snapshot') return { payload: { wirelessAvailable: false, lscCount: 0 } };
    if (type === 'ext.gt.machines.list') return { payload: { machines: [], total: 0 } };
    if (type === 'ext.alerts.history.list') return { payload: { items: [], total: 0, unackedCount: 0 } };
    throw new Error(type);
  });
  await act(async () => {
    render(
      <DashboardPanel
        hello={{ ...hello, extensions }}
        lang="zh"
        tierPreset="L3"
        effectiveParams={{}}
        prefs={{ ...defaultUiPrefs(), dashboardStyle: 'bento' }}
        widgets={[]}
        onChangeWidgets={() => {}}
      />,
      root
    );
  });
  await vi.waitFor(() => expect(root.textContent).toContain(unavailable ? '降级 3' : '100 / 200 MB'));
  expect(request.mock.calls.map(([type]) => type)).toEqual(
    expect.arrayContaining(['ext.gt.power.snapshot', 'ext.gt.machines.list', 'ext.alerts.history.list'])
  );
  const labels = ['GT5U 产线与电网状态正常', '暂无活跃告警事件', '全部正常'];
  const visible = labels.filter((label) => root.textContent?.includes(label));
  expect(visible).toEqual(unavailable ? [] : labels);
});

it('GD-04: partial GT failure (power ok, machines fail) does not claim GT machinery healthy', async () => {
  const extensions = ['gt', 'alerts'].map((id) => ({
    id,
    name: id,
    version: '2.7.1',
    state: 'ENABLED',
    panels: [],
    tierParams: []
  }));
  vi.spyOn(console, 'warn').mockImplementation(() => {});
  vi.spyOn(socket, 'request').mockImplementation(async (type) => {
    if (type === 'platform.vitals') return { payload: { ...vitals, networks: [] } };
    if (type === 'ext.gt.power.snapshot') return { payload: { wirelessAvailable: false, lscCount: 1, lscFillPct: 80 } };
    if (type === 'ext.gt.machines.list') throw new Error('Machines poll timeout');
    if (type === 'ext.alerts.history.list') return { payload: { items: [], total: 0, unackedCount: 0 } };
    throw new Error(type);
  });
  await act(async () => {
    render(
      <DashboardPanel
        hello={{ ...hello, extensions }}
        lang="zh"
        tierPreset="L3"
        effectiveParams={{}}
        prefs={{ ...defaultUiPrefs(), dashboardStyle: 'bento' }}
        widgets={[]}
        onChangeWidgets={() => {}}
      />,
      root
    );
  });
  await vi.waitFor(() => expect(root.textContent).toContain('降级 1'));
  expect(root.textContent).not.toContain('GT5U 产线与电网状态正常');
  expect(root.textContent).toContain('暂无活跃告警事件');
  expect(root.textContent).toContain('全部正常');
});

it('GD-04: marks GT and alerts stale after subsequent poll failure without claiming all clear', async () => {
  const extensions = ['gt', 'alerts'].map((id) => ({
    id,
    name: id,
    version: '2.7.1',
    state: 'ENABLED',
    panels: [],
    tierParams: []
  }));
  let failDownstream = false;
  vi.spyOn(console, 'warn').mockImplementation(() => {});
  vi.spyOn(socket, 'request').mockImplementation(async (type) => {
    if (type === 'platform.vitals') return { payload: { ...vitals, networks: [] } };
    if (failDownstream) throw new Error('Transient downstream error ' + type);
    if (type === 'ext.gt.power.snapshot') return { payload: { wirelessAvailable: false, lscCount: 0 } };
    if (type === 'ext.gt.machines.list') return { payload: { machines: [], total: 0 } };
    if (type === 'ext.alerts.history.list') return { payload: { items: [], total: 0, unackedCount: 0 } };
    throw new Error(type);
  });
  await act(async () => {
    render(
      <DashboardPanel
        hello={{ ...hello, extensions }}
        lang="zh"
        tierPreset="L3"
        effectiveParams={{}}
        prefs={{ ...defaultUiPrefs(), dashboardStyle: 'bento' }}
        widgets={[]}
        onChangeWidgets={() => {}}
      />,
      root
    );
  });
  await vi.waitFor(() => expect(root.textContent).toContain('GT5U 产线与电网状态正常'));
  expect(root.textContent).toContain('暂无活跃告警事件');
  expect(root.textContent).toContain('全部正常');

  failDownstream = true;
  const refreshBtn = Array.from(root.querySelectorAll('button')).find((b) => b.textContent?.includes('刷新'));
  expect(refreshBtn).toBeTruthy();
  await act(async () => { refreshBtn!.click(); });
  await vi.waitFor(() => expect(root.textContent).toContain('降级 3'));
  expect(root.textContent).not.toContain('GT5U 产线与电网状态正常');
  expect(root.textContent).not.toContain('暂无活跃告警事件');
  expect(root.textContent).not.toContain('全部正常');
  expect(root.textContent).toContain('已过期');

  failDownstream = false;
  await act(async () => { refreshBtn!.click(); });
  await vi.waitFor(() => expect(root.textContent).toContain('GT5U 产线与电网状态正常'));
  expect(root.textContent).toContain('全部正常');
  expect(root.textContent).not.toContain('已过期');
});
