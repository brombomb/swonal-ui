import { describe, expect, it } from 'vitest';
import fs from 'node:fs';
import path from 'node:path';

// No layout engine in the tests: pin the classes that keep these rows inside a phone screen.
const view = (name: string) =>
  fs.readFileSync(path.resolve(__dirname, `../src/client/src/components/${name}.tsx`), 'utf8').replace(/\r\n/g, '\n');

const settings = view('SettingsView');
const card = settings.slice(settings.indexOf('filtered.map((tmpl)'), settings.indexOf('{/* Expanded Details'));
const actions = card.slice(card.indexOf('{/* Actions */}'));

describe('saved routine cards on a phone', () => {
  it('lets the buttons wrap: a row that may not shrink is as wide as all of them', () => {
    const row = actions.match(/<div className="([^"]*)"/)?.[1];
    expect(row).toContain('flex-wrap');
    expect(row).not.toContain('shrink-0');
  });

  it('gives every button a 44 px touch target', () => {
    const buttons = actions.split('<button').slice(1);
    expect(buttons).toHaveLength(5);
    for (const button of buttons) expect(button).toMatch(/className="[^"]*min-h-\[44px\]/);
    expect(buttons[4]).toMatch(/className="[^"]*min-w-\[44px\]/); // only an icon
  });

  it('breaks a name with no spaces instead of pushing past the card', () => {
    expect(card).toMatch(/<h3 className="[^"]*min-w-0 break-words/);
    expect(view('CompanionView')).toMatch(/<p className="min-w-0 [^"]*break-words[^"]*">\{tpl\.name\}<\/p>/);
  });

  it("keeps a long lifter name's badge inside the card", () => {
    const badge = card.slice(card.indexOf('{owner && ('), card.indexOf('{owner.name}'));
    const pill = badge.match(/<span\s+className="([^"]*)"/)?.[1];
    expect(pill).toContain('min-w-0 max-w-full');
    expect(pill?.split(' ')).not.toContain('shrink-0');
    expect(badge).toMatch(/<span className="min-w-0 break-words">$/);
  });
});

describe('page headers on a phone', () => {
  it.each(['SettingsView', 'HistoryView'])('%s wraps its links and title', (name) => {
    const header = view(name).split('<header')[1].split('</header>')[0];
    expect(header.match(/<div className="([^"]*)"/g)?.[1]).toContain('flex-wrap');
  });

  it('AdminView moves its links under the title when they do not fit', () => {
    const header = view('AdminView').split('<header')[1].split('</header>')[0];
    expect(header.match(/<div className="([^"]*)"/)?.[1]).toContain('flex-wrap');
  });
});
