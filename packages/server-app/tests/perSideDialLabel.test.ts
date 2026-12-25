import fs from 'node:fs';
import path from 'node:path';
import { describe, expect, it } from 'vitest';
import { dialUnitLabel } from '../src/client/src/utils/units';

// The board's weight is what each cable pulls, and it reports no force per cable: the kiosk dial says "per side",
// and the LEFT/RIGHT cable bars show no weight (they showed half of it as each side's load).
function source(name: string): string {
  return fs.readFileSync(path.resolve(__dirname, `../src/client/src/components/${name}`), 'utf8').replace(/\r\n/g, '\n');
}

describe('per-side dial label', () => {
  it('says per side for the target and the applied weight', () => {
    expect(dialUnitLabel(false, 'LB')).toBe('Target LB per side');
    expect(dialUnitLabel(true, 'LB')).toBe('Applied LB per side');
    expect(dialUnitLabel(false, 'KG')).toBe('Target KG per side');
    expect(dialUnitLabel(true, 'KG')).toBe('Applied KG per side');
  });

  it('says total on a Smart Bar move (the dial shows the bar total)', () => {
    expect(dialUnitLabel(false, 'LB', true)).toBe('Target LB total');
    expect(dialUnitLabel(true, 'LB', true)).toBe('Applied LB total');
    expect(dialUnitLabel(false, 'KG', true)).toBe('Target KG total');
    expect(dialUnitLabel(true, 'KG', false)).toBe('Applied KG per side');
  });

  it('is the line under the kiosk dial number', () => {
    const view = source('KioskView.tsx');
    expect(view).toContain('{dialUnitLabel(telemetry.weight_enabled, activeUnit, activeBar)}');
    expect(view).not.toMatch(/`(Applied|Target) \$\{activeUnit\}`/);
  });

  it('leaves the cable bars without a weight, with velocity and ROM kept', () => {
    const bar = source('KioskCableBar.tsx');
    expect(bar).not.toMatch(/\.load_lb\b|\bload_lb:/);
    expect(bar).not.toContain('formatDisplayWeight');
    expect(bar).toContain('ref={velRef}');
    expect(bar).toContain('ref={romRef}');
  });
});
