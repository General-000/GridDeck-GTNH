import { render } from 'preact';
import { act } from 'preact/test-utils';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { socket } from '../core/GridDeckSocket';
import { AiCopilotDrawer } from './AiCopilotDrawer';

const root = document.createElement('div');
const baseVitals = {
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

async function renderCopilotWithBriefing(payload: Record<string, unknown>) {
  vi.spyOn(socket, 'request').mockResolvedValue({ payload });
  await act(async () => {
    render(
      <AiCopilotDrawer
        socket={socket}
        aiEnabled
        lang="zh"
        activeBridgeId="n1"
        onClose={() => {}}
        onOpenFullAi={() => {}}
      />,
      root
    );
  });
}

it.each([50, 90])('GD-06: reflects JVM briefing alert array (heap = %i%%)', async (heapPct) => {
  const alerts = heapPct >= 85 ? ['JVM 堆内存占用较高: 90.0%'] : [];
  await renderCopilotWithBriefing({
    ok: true,
    generatedAt: Date.now(),
    summaryMarkdown: alerts.join(' '),
    metrics: {
      vitals: { ...baseVitals, heapUsedMb: heapPct * 2, heapPct },
      gt: { issueCount: 0, abnormalMachineCount: 0 },
      alerts
    }
  });

  const statEl = () =>
    Array.from(root.querySelectorAll('[data-copilot-stat="briefing-alerts"]'))[0] as HTMLElement | undefined;
  await vi.waitFor(() => expect(statEl()?.textContent?.trim()).toBe(String(alerts.length)));
  const gaugeAria = root.querySelector('svg[aria-label^="健康评分"]')?.getAttribute('aria-label') || '';
  if (heapPct >= 85) {
    expect(gaugeAria).not.toContain('100%');
    expect(root.textContent).toContain('JVM 堆内存占用较高: 90.0%');
  } else {
    expect(gaugeAria).toContain('100%');
  }
});

it('GD-06: shows unknown instead of 0 when metrics.alerts is missing and does not give 100% when vitals are missing', async () => {
  await renderCopilotWithBriefing({
    ok: true,
    generatedAt: Date.now(),
    summaryMarkdown: '',
    metrics: {
      gt: { issueCount: 0 }
    }
  });

  const statEl = () =>
    Array.from(root.querySelectorAll('[data-copilot-stat="briefing-alerts"]'))[0] as HTMLElement | undefined;
  await vi.waitFor(() => expect(statEl()?.textContent?.trim()).toBe('未知'));
  const gaugeAria = root.querySelector('svg[aria-label^="健康评分"]')?.getAttribute('aria-label') || '';
  expect(gaugeAria).not.toContain('100%');
});

it('GD-06: avoids double-penalizing the same GT fault across gt.issueCount and metrics.alerts', async () => {
  await renderCopilotWithBriefing({
    ok: true,
    generatedAt: Date.now(),
    summaryMarkdown: '',
    metrics: {
      vitals: { ...baseVitals, tps: 20, mspt: 20, heapPct: 40 },
      gt: { issueCount: 1, abnormalMachineCount: 1 },
      alerts: ['检测到异常/维护中 GT 机器或设施: 1 台']
    }
  });

  const statEl = () =>
    Array.from(root.querySelectorAll('[data-copilot-stat="briefing-alerts"]'))[0] as HTMLElement | undefined;
  await vi.waitFor(() => expect(statEl()?.textContent?.trim()).toBe('1'));
  // 100 - 4 (1 GT issue) = 96%, NOT 100 - 4 - 10 = 86%
  const gaugeAria = root.querySelector('svg[aria-label^="健康评分"]')?.getAttribute('aria-label') || '';
  expect(gaugeAria).toContain('96%');
});
