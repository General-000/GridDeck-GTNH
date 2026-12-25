import { describe, expect, it } from 'vitest';
import { buildVisibleNavSections, filterKnownPanels, resolveExtensionStatus } from './navConfig';

describe('navConfig pure visibility filtering (M-02b)', () => {
  it('hides admin for non-OP and hides optional addons when inactive', () => {
    const { visibleSections } = buildVisibleNavSections({
      isOp: false,
      activeExtSet: new Set(['ae', 'gt']),
      capSet: new Set(),
      simpleNavMode: false
    });
    const allIds = visibleSections.flatMap((s) => s.items.map((i) => i.id));
    expect(allIds).not.toContain('admin');
    expect(allIds).not.toContain('gtswn');
    expect(allIds).not.toContain('drawers');
    expect(visibleSections.some((s) => s.key === 'addons')).toBe(false);
  });

  it('reveals admin for OP and reveals optional drawers only when both extension and capability are active', () => {
    const withoutCap = buildVisibleNavSections({
      isOp: true,
      activeExtSet: new Set(['storage_plus', 'gtswn']),
      capSet: new Set(),
      simpleNavMode: false
    });
    const idsNoCap = withoutCap.visibleSections.flatMap((s) => s.items.map((i) => i.id));
    expect(idsNoCap).toContain('admin');
    expect(idsNoCap).toContain('gtswn');
    expect(idsNoCap).not.toContain('drawers');

    const withCap = buildVisibleNavSections({
      isOp: true,
      activeExtSet: new Set(['storage_plus']),
      capSet: new Set(['ext.storage_plus.functionalstorage']),
      simpleNavMode: false
    });
    const idsWithCap = withCap.visibleSections.flatMap((s) => s.items.map((i) => i.id));
    expect(idsWithCap).toContain('drawers');
  });

  it('respects simpleNavMode while preserving full count', () => {
    const full = buildVisibleNavSections({
      isOp: false,
      activeExtSet: new Set(['ae']),
      capSet: new Set(),
      simpleNavMode: false
    });
    const simple = buildVisibleNavSections({
      isOp: false,
      activeExtSet: new Set(['ae']),
      capSet: new Set(),
      simpleNavMode: true
    });
    expect(simple.visibleFullNavCount).toBe(full.visibleFullNavCount);
    expect(simple.visibleSections.flatMap((s) => s.items).length).toBeLessThan(full.visibleFullNavCount);
  });

  it('resolves uninstalled, disabled, waiting_dep, faulted, missing_capability, and active states distinctly', () => {
    const extensions = [
      { id: 'ae', name: 'AE2', state: 'ENABLED' },
      { id: 'vehicle', name: 'Vehicles', state: 'DISABLED' },
      { id: 'gtswn', name: 'GTSWN', state: 'WAITING_DEP' },
      { id: 'broken_ext', name: 'Broken', state: 'TRIPPED' },
      { id: 'future_ext', name: 'Future', state: 'REJECTED' },
      { id: 'storage_plus', name: 'Storage+', state: 'ENABLED' }
    ];
    const caps = new Set(['ext.ae.storage.read']);

    expect(resolveExtensionStatus('ae', extensions, caps).status).toBe('active');
    expect(resolveExtensionStatus('vehicle', extensions, caps).status).toBe('disabled');
    expect(resolveExtensionStatus('gtswn', extensions, caps).status).toBe('waiting_dep');
    expect(resolveExtensionStatus('broken_ext', extensions, caps).status).toBe('faulted');
    expect(resolveExtensionStatus('future_ext', extensions, caps).status).toBe('faulted');
    expect(resolveExtensionStatus('spi_trial', extensions, caps).status).toBe('uninstalled');
    expect(
      resolveExtensionStatus('storage_plus', extensions, caps, 'ext.storage_plus.functionalstorage').status
    ).toBe('missing_capability');
    expect(
      resolveExtensionStatus(
        'storage_plus',
        extensions,
        new Set(['ext.storage_plus.functionalstorage']),
        'ext.storage_plus.functionalstorage'
      ).status
    ).toBe('active');
  });

  it('skips unknown panel keys safely via filterKnownPanels', () => {
    const known = new Set(['ae.terminal', 'rts.sandbox']);
    expect(filterKnownPanels(['ae.terminal', 'thirdparty.custom_view', 'rts.sandbox'], known)).toEqual([
      'ae.terminal',
      'rts.sandbox'
    ]);
  });
});
