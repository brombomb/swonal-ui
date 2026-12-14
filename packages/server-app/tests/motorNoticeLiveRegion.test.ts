import fs from 'node:fs';
import path from 'node:path';
import { describe, expect, it } from 'vitest';

// No React test harness: this pins the views' markup from their source. A motor change owed or refused, or a start
// or finish that failed, is told through a live region that stays mounted (a region inserted already holding its
// text is often not announced), and on the Companion the generic toast shows alongside it, never hidden by it.
function source(name: string): string {
  return fs.readFileSync(path.resolve(__dirname, `../src/client/src/components/${name}`), 'utf8').replace(/\r\n/g, '\n');
}

/** The line before the one [index] is on: a conditional opening there (`&& (`) would mount what follows only sometimes. */
function lineBefore(view: string, index: number): string {
  return view.slice(view.lastIndexOf('\n', view.lastIndexOf('\n', index) - 1), index);
}

/** The start and end of the JSX element whose opening tag holds [index] (nested elements of the same tag counted). */
function elementRange(view: string, index: number): [number, number] {
  const open = view.lastIndexOf('<', index);
  const tag = /^<(\w+)/.exec(view.slice(open))?.[1];
  expect(tag, 'no tag').toBeTruthy();
  const tags = new RegExp(`<${tag}[\\s>]|</${tag}>`, 'g');
  tags.lastIndex = open;
  let depth = 0;
  for (let match = tags.exec(view); match; match = tags.exec(view)) {
    depth += match[0].startsWith('</') ? -1 : 1;
    if (depth === 0) return [open, match.index + match[0].length];
  }
  throw new Error(`no closing </${tag}>`);
}

describe('motor notices are announced and hide no other feedback', () => {
  it('Companion: the motor notice and the toast each in a live region always mounted, each on its own line', () => {
    const view = source('CompanionView.tsx');
    // The notice's text: a live region of its own, visually hidden while empty.
    const notice = view.indexOf('<span role="status" aria-live="polite"');
    expect(notice, 'no persistent motor notice live region').toBeGreaterThanOrEqual(0);
    expect(lineBefore(view, notice)).not.toContain('&& (');
    const noticeRegion = view.slice(...elementRange(view, notice));
    expect(noticeRegion).toContain("className={swonal.motorNotice ? undefined : 'sr-only'}");
    expect(noticeRegion).toContain('{swonal.motorNotice}');
    // The toast: its own live region, after it, never hidden by it.
    const toast = view.indexOf('<div role="status" aria-live="polite">', notice);
    expect(toast, 'no persistent toast live region').toBeGreaterThan(notice);
    expect(lineBefore(view, toast)).not.toContain('&& (');
    const toastRegion = view.slice(...elementRange(view, toast));
    expect(toastRegion).toContain('{toast && (');
    expect(toastRegion).toContain('<span>{toast}</span>');
    expect(view).not.toContain('swonal.motorNotice || toast');
  });

  it('Kiosk: the motor notice live region stays mounted, hidden while empty', () => {
    const view = source('KioskView.tsx');
    const region = view.indexOf('role="status"');
    expect(region, 'no live region').toBeGreaterThanOrEqual(0);
    const open = view.lastIndexOf('<span', region);
    const lineStart = view.lastIndexOf('\n', view.lastIndexOf('\n', open) - 1);
    expect(view.slice(lineStart, open)).not.toContain('{swonal.motorNotice && (');
    const element = view.slice(open, view.indexOf('{overloadSuggestion?.ready && (', open));
    expect(element).toContain("'sr-only'");
    expect(element).toContain('{swonal.motorNotice && (');
    expect(element).toContain('<span>{swonal.motorNotice}</span>');
  });

  it("keeps the unconfirmed load's dismissal out of every live region, so its label isn't read as the notice", () => {
    for (const name of ['CompanionView.tsx', 'KioskView.tsx']) {
      const view = source(name);
      const button = view.indexOf('onClick={swonal.dismissUnconfirmedLoad}');
      expect(button, `${name}: no dismissal`).toBeGreaterThanOrEqual(0);
      let regions = 0;
      // Any live region: a status or alert role, or aria-live on its own.
      for (const match of view.matchAll(/role="(status|alert)"|aria-live=/g)) {
        const [start, end] = elementRange(view, match.index);
        expect(button < start || button > end, `${name}: dismissal inside the live region at ${start}`).toBe(true);
        regions += 1;
      }
      expect(regions, `${name}: no live region`).toBeGreaterThan(0);
    }
  });
});
