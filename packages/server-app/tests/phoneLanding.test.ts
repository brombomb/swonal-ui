import { afterEach, describe, expect, it, vi } from 'vitest';
import fs from 'node:fs';
import path from 'node:path';
import { landingPath, openingPathname } from '../src/client/src/utils/phoneLanding';

const phone = { screenWidth: 412, screenHeight: 915, maxTouchPoints: 5 };

describe('where the bare address lands', () => {
  it('sends a phone to the Companion, held either way up', () => {
    expect(landingPath('/', phone)).toBe('/companion');
    expect(landingPath('/', { ...phone, screenWidth: 915, screenHeight: 412 })).toBe('/companion');
    expect(landingPath('/', { ...phone, screenWidth: 320, screenHeight: 568 })).toBe('/companion');
  });

  it('keeps the kiosk view for every other screen', () => {
    // The Tonal's own screen: 1080x1920 at 213 dpi
    expect(landingPath('/', { screenWidth: 812, screenHeight: 1443, maxTouchPoints: 10 })).toBe('/');
    expect(landingPath('/', { screenWidth: 600, screenHeight: 960, maxTouchPoints: 5 })).toBe('/');
    expect(landingPath('/', { screenWidth: 1920, screenHeight: 1080, maxTouchPoints: 0 })).toBe('/');
    // no touch: a small or zoomed-in desktop screen
    expect(landingPath('/', { screenWidth: 960, screenHeight: 540, maxTouchPoints: 0 })).toBe('/');
    // a web view that doesn't know its screen size yet
    expect(landingPath('/', { screenWidth: 0, screenHeight: 0, maxTouchPoints: 10 })).toBe('/');
  });

  it('leaves every path that was asked for', () => {
    for (const asked of ['/kiosk', '/companion', '/settings', '/history', '/admin']) {
      expect(landingPath(asked, phone)).toBe(asked);
    }
  });
});

describe('opening the page', () => {
  afterEach(() => vi.unstubAllGlobals());

  const open = (pathname: string, maxTouchPoints: number) => {
    const replaceState = vi.fn();
    vi.stubGlobal('window', {
      location: { pathname, search: '?session=1', hash: '#top' },
      screen: { width: 412, height: 915 },
      history: { state: null, replaceState },
    });
    vi.stubGlobal('navigator', { maxTouchPoints });
    return { shown: openingPathname(), replaceState };
  };

  it('replaces the address on a phone, keeping the query', () => {
    const { shown, replaceState } = open('/', 5);
    expect(shown).toBe('/companion');
    expect(replaceState).toHaveBeenCalledWith(null, '', '/companion?session=1#top');
  });

  it('leaves the address alone otherwise', () => {
    expect(open('/', 0).replaceState).not.toHaveBeenCalled();
    expect(open('/kiosk', 5).replaceState).not.toHaveBeenCalled();
  });
});

// No React test harness: pin the wiring from the source.
const source = (file: string) => fs.readFileSync(path.resolve(__dirname, '../src/client/src', file), 'utf8');

describe('the web app', () => {
  it('decides once, when it loads', () => {
    expect(source('App.tsx')).toMatch(/const \[pathname\] = useState\(\(\) => [^\n]*openingPathname\(\)/);
  });

  it.each(['SettingsView', 'HistoryView', 'AdminView'])('%s links to the kiosk view by its own address', (view) => {
    const links = source(`components/${view}.tsx`)
      .split('</a>')
      .filter((part) => /(<span>Kiosk<\/span>|>\s*Kiosk)\s*$/.test(part));
    expect(links).toHaveLength(1);
    expect(links[0]).toContain('href="/kiosk"');
  });
});
