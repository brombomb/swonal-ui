import fs from 'node:fs';
import path from 'node:path';
import { describe, expect, it } from 'vitest';
import { nextKeypadDraft } from '../src/client/src/utils/keypadDraft';

const kioskView = () =>
  fs
    .readFileSync(path.resolve(__dirname, '../src/client/src/components/KioskView.tsx'), 'utf8')
    .replace(/\r\n/g, '\n');

/** Presses `keys` in order the way the kiosk weight keypad does: only the first key replaces. */
function press(opened: string, keys: string[], maxDigits = 4): string {
  let draft = opened;
  let replaceNext = true;
  for (const key of keys) {
    draft = nextKeypadDraft(draft, key, replaceNext, maxDigits);
    replaceNext = false;
  }
  return draft;
}

describe('nextKeypadDraft', () => {
  it('replaces the shown weight with the first digit', () => {
    expect(nextKeypadDraft('45', '5', true, 4)).toBe('5');
    expect(press('45', ['5'])).toBe('5');
  });

  it('adds later digits after the first one', () => {
    expect(press('45', ['5', '0'])).toBe('50');
    expect(press('135', ['2', '2', '5'])).toBe('225');
  });

  it('adds to the draft when replaceNext is false (the old keypad behaviour)', () => {
    expect(nextKeypadDraft('45', '5', false, 4)).toBe('455');
  });

  it('replaces a lone 0 even after the first key', () => {
    expect(nextKeypadDraft('0', '7', false, 4)).toBe('7');
    expect(press('45', ['0', '8'])).toBe('8');
  });

  it('Clear empties the draft; the next digits add', () => {
    expect(nextKeypadDraft('45', 'Clear', true, 4)).toBe('');
    expect(press('45', ['Clear', '6', '0'])).toBe('60');
  });

  it('⌫ edits the shown weight; the next digit adds to it', () => {
    expect(nextKeypadDraft('45', '⌫', true, 4)).toBe('4');
    expect(press('45', ['⌫', '0'])).toBe('40');
    expect(nextKeypadDraft('', '⌫', true, 4)).toBe('');
  });

  it('caps the draft at maxDigits', () => {
    expect(press('45', ['1', '2', '3', '4', '5'])).toBe('1234');
    expect(nextKeypadDraft('1234', '5', false, 4)).toBe('1234');
    expect(nextKeypadDraft('1234', '5', true, 4)).toBe('5');
  });

  it('replaces a kilogram decimal shown on open', () => {
    expect(press('20.4', ['3', '0'])).toBe('30');
  });
});

// No React test harness: pins the kiosk view's weight keypad wiring from source.
describe('kiosk view weight keypad wiring', () => {
  it('every way of opening the keypad makes the next key replace the shown weight', () => {
    const src = kioskView();
    const opens: number[] = [];
    for (let at = src.indexOf('weightDialogRef.current?.showModal()'); at >= 0; ) {
      opens.push(at);
      at = src.indexOf('weightDialogRef.current?.showModal()', at + 1);
    }
    // The weight number by tap and by key, and the new look.
    expect(opens).toHaveLength(3);
    opens.forEach((open, i) => {
      // This open path's own seed: after the previous showModal, so one path can't vouch for another.
      const seed = src.lastIndexOf('setWeightInputDraft(currentShown);', open);
      expect(seed).toBeGreaterThan(i === 0 ? -1 : opens[i - 1]);
      expect(src.slice(seed, open)).toContain('setWeightReplaceNext(true);');
    });
  });

  it('each key goes through nextKeypadDraft and then stops replacing', () => {
    const src = kioskView();
    const keys = src.indexOf("['1', '2', '3', '4', '5', '6', '7', '8', '9', 'Clear', '0', '⌫'].map(");
    expect(keys).toBeGreaterThanOrEqual(0);
    const onClick = src.indexOf('onClick={() => {', keys);
    const handler = src.slice(onClick, src.indexOf('}}', onClick));
    const draft = handler.indexOf('nextKeypadDraft(prev, key, weightReplaceNext, 4)');
    expect(draft).toBeGreaterThanOrEqual(0);
    expect(handler.indexOf('setWeightReplaceNext(false);')).toBeGreaterThan(draft);
    // Unconditional: Clear and ⌫ also end the replace.
    expect(handler).not.toMatch(/\bif\s*\(|\s\?\s|&&/);
  });
});
