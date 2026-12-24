import { render } from 'preact';
import { act } from 'preact/test-utils';
import { afterEach, expect, it, vi } from 'vitest';
import { App } from './App';
import { socket } from './core/GridDeckSocket';
import type { HelloMessage } from './core/protocol';

const root = document.createElement('div');
const hello: HelloMessage = {
  type: 'hello', protocolVersion: '1.3', coreApiVersion: 4, modVersion: '2.7.0', gtnhCompat: '2.9.0',
  user: { name: 'Alice', op: false, role: 'OWNER', opSource: '' },
  serverLimits: { maxTier: 'L3', maxBytesPerSecPerSession: 524288, maxTickBudgetMs: 1, maxSubscriptionsPerSession: 64 },
  networks: [], extensions: [], capabilities: [], effectiveParams: {}
};

afterEach(() => {
  render(null, root);
  root.remove();
  vi.unstubAllGlobals();
  vi.restoreAllMocks();
  localStorage.clear();
});

it.each([
  ['floating_dock', '空间悬浮胶囊 Dock'],
  ['topnav', '顶部 6 分组导航']
])('GD-07: keeps pending JSON and DOM element identity when switching to %s in Settings', async (layout, label) => {
  document.body.appendChild(root);
  vi.stubGlobal('fetch', vi.fn(async () => new Response(JSON.stringify({ authenticated: true }))));
  vi.spyOn(socket, 'connect').mockImplementation(() => {});
  vi.spyOn(socket, 'disconnect').mockImplementation(() => {});
  vi.spyOn(socket, 'request').mockResolvedValue({ payload: { networks: [] } });
  vi.spyOn(socket, 'onText').mockImplementationOnce((listener) => {
    listener({ ...hello });
    return () => {};
  });
  await act(async () => {
    render(<App />, root);
  });
  const settings = await vi.waitFor(() => {
    const el = Array.from(root.querySelectorAll<HTMLButtonElement>('.gd-nav-item'))
      .find((e) => e.textContent?.includes('设置'));
    if (!el) throw new Error('No Settings link: ' + root.textContent?.slice(0, 150));
    return el;
  });
  await act(async () => { settings.click(); });
  const editor = () => root.querySelector<HTMLTextAreaElement>('textarea.gd-note-area');
  await vi.waitFor(() => expect(editor()).toBeTruthy());
  const before = editor()!;
  const draft = '{"lang":"en"}';
  await act(async () => {
    before.value = draft;
    before.dispatchEvent(new Event('input', { bubbles: true }));
  });
  expect(editor()?.value).toBe(draft);
  const button = Array.from(root.querySelectorAll('button')).find((e) => e.textContent === label);
  expect(button).toBeTruthy();
  await act(async () => { button!.click(); });
  await vi.waitFor(() => expect(document.documentElement.getAttribute('data-nav-layout')).toBe(layout));
  await vi.waitFor(() => expect(editor()).toBeTruthy());
  expect(editor()).toBe(before);
  expect(editor()?.value).toBe(draft);
});

it('GD-07: preserves pending JSON across classic -> topnav -> floating_dock -> classic full cycle', async () => {
  document.body.appendChild(root);
  vi.stubGlobal('fetch', vi.fn(async () => new Response(JSON.stringify({ authenticated: true }))));
  vi.spyOn(socket, 'connect').mockImplementation(() => {});
  vi.spyOn(socket, 'disconnect').mockImplementation(() => {});
  vi.spyOn(socket, 'request').mockResolvedValue({ payload: { networks: [] } });
  vi.spyOn(socket, 'onText').mockImplementationOnce((listener) => {
    listener({ ...hello });
    return () => {};
  });
  await act(async () => {
    render(<App />, root);
  });
  const settings = await vi.waitFor(() => {
    const el = Array.from(root.querySelectorAll<HTMLButtonElement>('.gd-nav-item'))
      .find((e) => e.textContent?.includes('设置'));
    if (!el) throw new Error('No Settings link');
    return el;
  });
  await act(async () => { settings.click(); });
  const editor = () => root.querySelector<HTMLTextAreaElement>('textarea.gd-note-area');
  await vi.waitFor(() => expect(editor()).toBeTruthy());
  const originalEl = editor()!;
  const draft = '{"theme":"studio-obsidian","fontSize":15}';
  await act(async () => {
    originalEl.value = draft;
    originalEl.dispatchEvent(new Event('input', { bubbles: true }));
  });

  const hops: Array<[string, string]> = [
    ['topnav', '顶部 6 分组导航'],
    ['floating_dock', '空间悬浮胶囊 Dock'],
    ['classic', '经典侧栏']
  ];
  for (const [layout, label] of hops) {
    const btn = Array.from(root.querySelectorAll('button')).find((e) => e.textContent === label);
    expect(btn).toBeTruthy();
    await act(async () => { btn!.click(); });
    await vi.waitFor(() => expect(document.documentElement.getAttribute('data-nav-layout')).toBe(layout));
    expect(editor()).toBe(originalEl);
    expect(editor()?.value).toBe(draft);
  }
});
