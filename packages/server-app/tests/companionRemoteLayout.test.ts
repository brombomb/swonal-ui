import { describe, expect, it } from 'vitest';
import fs from 'node:fs';
import path from 'node:path';

// No React test harness: pin the remote's order and its WEIGHT OFF from the source.
const view = fs
  .readFileSync(path.resolve(__dirname, '../src/client/src/components/CompanionView.tsx'), 'utf8')
  .replace(/\r\n/g, '\n');
const remote = view.slice(view.indexOf('<div className="flex flex-col gap-4 lg:gap-6">'));
const at = (text: string): number => {
  const i = remote.indexOf(text);
  expect(i, text).toBeGreaterThanOrEqual(0);
  return i;
};

describe('the Companion remote is grouped like the kiosk', () => {
  it('goes exercise, mode, assist, set, symmetry, velocity, weight', () => {
    const order = [
      'Active Movement',
      'upNextLabel(',
      'WEIGHT_MODES.map(modePill)',
      'ASSISTS.map(modePill)',
      'REPS</p>',
      'Log Set & Start Rest',
      'symmetryMetrics.leftLoadPct',
      'vbtMetrics.currentVelocity',
      'Target Resistance',
      'LEFT CABLE',
    ].map(at);
    expect(order).toEqual([...order].sort((a, b) => a - b));
  });
});

describe('SAFETY the Companion WEIGHT OFF stays on screen while the weight is on', () => {
  it('sticks to both edges, above every card and popover in the column', () => {
    const handler = remote.indexOf('setWeightEnabled(false)');
    const wrapper = remote.slice(remote.lastIndexOf('<div', handler), handler);
    expect(wrapper).toContain("telemetry.weight_enabled ? 'sticky top-0 bottom-0 z-30' : ''");
    for (const z of remote.matchAll(/<section className=[^>]*\bz-(\d+)/g)) expect(Number(z[1])).toBeLessThan(30);
  });

  it('is a direct child of the column, since a card would stop it from sticking', () => {
    const wrapper = remote.lastIndexOf('<div', remote.indexOf('setWeightEnabled(false)'));
    const before = remote.slice(0, wrapper);
    expect((before.match(/<section[\s>]/g) ?? []).length).toBe((before.match(/<\/section>/g) ?? []).length);
  });
});
