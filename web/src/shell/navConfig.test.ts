import { describe, expect, it } from 'vitest';
import { buildVisibleNavSections } from './navConfig';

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
});
