import fs from 'fs';
import path from 'path';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { parseThemePack } from '../src/server/themes/themePackCodec';
import * as C from '../src/server/themes/themePackConstants';
import {
  bumpVersionText,
  defaultCopyName,
  deleteTheme,
  duplicateAsNew,
  idFromName,
  isKnownCheck,
  FetchLike,
  listThemes,
  MAX_VERSION,
  nextVersion,
  promptForCopy,
  readableFailures,
  saveOutcomeMessage,
  saveThemeText,
  setTopLevelNumber,
  stripCodeFence,
  ThemeRecord,
  truncateUnits,
  validateThemeText,
} from '../src/client/src/utils/themeLibraryApi';
import { builtInEntries, libraryEntries, takenIds } from '../src/client/src/utils/themeEntries';
import { CORNER_RULES, cornerRadius, previewColors, previewPackFromText, WARNING_BORDER } from '../src/client/src/utils/themePreview';
import { copyToClipboard, createLiveValidator, MAX_UPLOAD_BYTES, readUpload } from '../src/client/src/utils/themeUi';
import { AI_PROMPT, BUILT_IN_TEXTS, COLOR_KEY_DESCRIPTIONS } from '../src/client/src/utils/themeAssets';

// No React test harness: the Themes page's flows live in plain functions over a fetch
// (utils/themeLibraryApi.ts), run here against a mocked fetch that answers like /api/themes; the
// component's wiring is pinned from its source at the end.
const SHARED = path.resolve(__dirname, '../../theme-packs');
const read = (p: string) => fs.readFileSync(p, 'utf8');
const src = (rel: string) => read(path.resolve(__dirname, '../src/client/src', rel)).replace(/\r\n/g, '\n');

const SUNRISE = `{
    "format": "swonal-theme",
    "schemaVersion": 1,
    "id": "sunrise",
    "name": "Sunrise",
    "version": 3,
    "author": "Sam",
    "dark": {
        "canvas": "#0B0A08",
        "textMuted": "#A8A29E"
    },
    "notes": { "version": 99 },
    "shape": { "corners": "round" }
}`;

function record(over: Partial<ThemeRecord> = {}): ThemeRecord {
  return {
    id: 'sunrise',
    version: 3,
    name: 'Sunrise',
    author: 'Sam',
    updatedAt: '2026-12-12T00:00:00.000Z',
    deleted: false,
    revision: 1,
    json: SUNRISE,
    ...over,
  };
}

interface Call {
  url: string;
  method: string;
  body: unknown;
}

/** A fetch that answers from [routes] (`"METHOD url"` -> status and body, or a function of the call), recording every call. */
function mockFetch(routes: Record<string, [number, unknown] | ((call: Call) => [number, unknown])>) {
  const calls: Call[] = [];
  const fetchImpl: FetchLike = async (url, init) => {
    const call: Call = { url, method: init?.method ?? 'GET', body: init?.body ? JSON.parse(String(init.body)) : undefined };
    calls.push(call);
    const route = routes[`${call.method} ${url}`];
    if (!route) throw new TypeError('Failed to fetch');
    const [status, body] = typeof route === 'function' ? route(call) : route;
    return new Response(body === undefined ? null : JSON.stringify(body), { status, headers: { 'Content-Type': 'application/json' } });
  };
  return { fetchImpl, calls };
}

describe('validate', () => {
  it('posts the text as is and returns the reasons and warnings', async () => {
    const reasons = ['dark: textMuted on canvas is 1.56:1, needs 4.50:1'];
    const { fetchImpl, calls } = mockFetch({
      'POST /api/themes/validate': [200, { ok: false, error: `contrast check failed: ${reasons[0]}`, reasons, warnings: [] }],
    });
    const r = await validateThemeText(SUNRISE, fetchImpl);
    expect(calls).toEqual([{ url: '/api/themes/validate', method: 'POST', body: { json: SUNRISE } }]);
    expect(r).toMatchObject({ ok: false, reasons, warnings: [] });
    expect(r.unreachable).toBeUndefined();
  });

  it('a passing theme carries its warnings', async () => {
    const warnings = [C.UNKNOWN_FONT_WARNING];
    const { fetchImpl } = mockFetch({
      'POST /api/themes/validate': [200, { ok: true, reasons: [], warnings, theme: { id: 'sunrise', version: 3, name: 'Sunrise', author: 'Sam' } }],
    });
    expect(await validateThemeText(SUNRISE, fetchImpl)).toMatchObject({ ok: true, warnings, theme: { name: 'Sunrise' } });
  });

  it('a network failure or an older server (404) is "unreachable", not a rejection', async () => {
    const down = await validateThemeText(SUNRISE, mockFetch({}).fetchImpl);
    expect(down).toMatchObject({ ok: false, unreachable: true });
    expect(down.error).toMatch(/Couldn't reach the server/);
    const old = await validateThemeText(SUNRISE, mockFetch({ 'POST /api/themes/validate': [404, { error: 'Not found' }] }).fetchImpl);
    expect(old).toMatchObject({ ok: false, unreachable: true });
    expect(old.error).toMatch(/no theme library/);
  });
});

describe('save', () => {
  it('PUTs the exact text to its own id', async () => {
    const headers: unknown[] = [];
    const { fetchImpl: inner, calls } = mockFetch({
      'PUT /api/themes/sunrise': [201, { theme: record(), changed: true, warnings: [] }],
    });
    const fetchImpl: FetchLike = (url, init) => {
      headers.push(init?.headers);
      return inner(url, init);
    };
    const r = await saveThemeText(SUNRISE, fetchImpl);
    // The kiosk reads a body only when it's sent as JSON.
    expect(headers).toEqual([{ 'Content-Type': 'application/json' }]);
    expect(r).toMatchObject({ kind: 'saved', created: true, changed: true });
    expect(calls).toHaveLength(1);
    expect(calls[0]).toEqual({ url: '/api/themes/sunrise', method: 'PUT', body: { json: SUNRISE } });
    expect((calls[0].body as { json: string }).json).toBe(SUNRISE);
  });

  it('the same version and content again is a no-op save', async () => {
    const { fetchImpl } = mockFetch({ 'PUT /api/themes/sunrise': [200, { theme: record(), changed: false, warnings: [] }] });
    expect(await saveThemeText(SUNRISE, fetchImpl)).toMatchObject({ kind: 'saved', created: false, changed: false });
  });

  it('a version conflict reads the stored version, and "Save as version N+1" bumps only the top-level version', async () => {
    const message = 'theme "sunrise" is already at version 3: raise "version" above 3 to replace it';
    let stored = record();
    const { fetchImpl, calls } = mockFetch({
      'PUT /api/themes/sunrise': (call) => {
        const text = (call.body as { json: string }).json;
        const version = JSON.parse(text).version as number;
        if (version <= stored.version) return [409, { error: message, code: 'version_conflict', reasons: [message], warnings: [] }];
        stored = record({ version, json: text, revision: 2 });
        return [200, { theme: stored, changed: true, warnings: [] }];
      },
      'GET /api/themes/sunrise': () => [200, { theme: stored }],
    });
    const edited = SUNRISE.replace('#A8A29E', '#B8B2AE');
    const first = await saveThemeText(edited, fetchImpl);
    expect(first).toEqual({ kind: 'conflict', id: 'sunrise', message, storedVersion: 3, deleted: false });
    // Leads with the version, not the id (Kevin, 12-17: the old wording read like an id clash).
    expect(saveOutcomeMessage(first as Exclude<typeof first, { kind: 'saved' }>)).toMatch(
      /^This theme is already saved at version 3\. To replace it with your changes, save it as version 4/
    );

    const bumped = bumpVersionText(edited, 3 + 1);
    expect(bumped).toBe(edited.replace('"version": 3,', '"version": 4,'));
    expect(bumped).toContain('"schemaVersion": 1');
    expect(bumped).toContain('"notes": { "version": 99 }');
    const second = await saveThemeText(bumped, fetchImpl);
    expect(second).toMatchObject({ kind: 'saved', theme: { version: 4 } });
    expect(stored.json).toBe(bumped);
    expect(calls.map((c) => `${c.method} ${c.url}`)).toEqual([
      'PUT /api/themes/sunrise',
      'GET /api/themes/sunrise',
      'PUT /api/themes/sunrise',
    ]);
  });

  it('a conflict with a deleted theme says so', async () => {
    const message = 'theme "sunrise" was deleted at version 3: raise "version" above 3 to add it again';
    const { fetchImpl } = mockFetch({
      'PUT /api/themes/sunrise': [409, { error: message, code: 'version_conflict', reasons: [message], warnings: [] }],
      'GET /api/themes/sunrise': [200, { theme: record({ deleted: true, json: null }) }],
    });
    const r = await saveThemeText(SUNRISE, fetchImpl);
    expect(r).toMatchObject({ kind: 'conflict', storedVersion: 3, deleted: true });
    expect(saveOutcomeMessage(r as Exclude<typeof r, { kind: 'saved' }>)).toMatch(/deleted at version 3/);
  });

  it('without the GET, the stored version comes from the message', async () => {
    const message = 'theme "sunrise" is already at version 7: raise "version" above 7 to replace it';
    const { fetchImpl } = mockFetch({ 'PUT /api/themes/sunrise': [409, { error: message, code: 'version_conflict', reasons: [message], warnings: [] }] });
    expect(await saveThemeText(SUNRISE, fetchImpl)).toMatchObject({ kind: 'conflict', storedVersion: 7 });
  });

  it('the conflict wording fits the maximum version and an unknown version', () => {
    const conflict = (storedVersion: number | null, deleted: boolean) =>
      saveOutcomeMessage({ kind: 'conflict', id: 'sunrise', message: '', storedVersion, deleted });
    // At the maximum, deleted or not, only a new id works.
    for (const deleted of [false, true]) {
      expect(conflict(MAX_VERSION, deleted)).toMatch(/highest version there is \(2147483647\)\. Change its id/);
      expect(conflict(MAX_VERSION, deleted)).not.toMatch(/higher version|button below/);
    }
    // Version unknown: no "?" and no button to point at.
    for (const deleted of [false, true]) {
      expect(conflict(null, deleted)).not.toMatch(/\?|button below/);
    }
    expect(conflict(null, false)).toBe(
      'This theme is already in the library. To replace it with your changes, raise its version; to keep both instead, give this one a new id.'
    );
    expect(conflict(null, true)).toBe('This theme was deleted. To add it back, save it with a higher version.');
    expect(conflict(3, true)).toBe('This theme was deleted at version 3. To add it back, save it with a higher version.');
    expect(conflict(3, false)).toMatch(/save it as version 4 \(the button below\)/);
  });

  it('a full library, a kiosk following a home server and a rejected pack each get their own outcome', async () => {
    const full = await saveThemeText(
      SUNRISE,
      mockFetch({ 'PUT /api/themes/sunrise': [409, { error: 'the theme library is full (24 themes): delete one first', code: 'library_full', reasons: [], warnings: [] }] }).fetchImpl
    );
    expect(full.kind).toBe('full');
    expect(saveOutcomeMessage(full as Exclude<typeof full, { kind: 'saved' }>)).toMatch(/library is full/);

    const managed = await saveThemeText(
      SUNRISE,
      mockFetch({ 'PUT /api/themes/sunrise': [409, { error: 'this kiosk gets its themes from the home server: add or delete them there', code: 'server_managed', reasons: [], warnings: [] }] }).fetchImpl
    );
    expect(managed.kind).toBe('server_managed');
    expect(saveOutcomeMessage(managed as Exclude<typeof managed, { kind: 'saved' }>)).toMatch(/home server/);

    const reasons = ['dark: textMuted on canvas is 1.56:1, needs 4.50:1', 'dark: textMuted on dialog is 1.50:1, needs 4.50:1'];
    const invalid = await saveThemeText(
      SUNRISE,
      mockFetch({ 'PUT /api/themes/sunrise': [400, { error: 'contrast check failed: ...', code: 'invalid', reasons, warnings: [] }] }).fetchImpl
    );
    expect(invalid).toMatchObject({ kind: 'invalid', code: 'invalid', reasons });

    expect(await saveThemeText(SUNRISE, mockFetch({}).fetchImpl)).toMatchObject({ kind: 'failed' });
    const big = await saveThemeText(SUNRISE, mockFetch({ 'PUT /api/themes/sunrise': [413, { error: 'Body exceeds max limit', code: 'too_large', reasons: [], warnings: [] }] }).fetchImpl);
    expect(big).toMatchObject({ kind: 'failed', message: expect.stringMatching(/too large/) });
    const internal = await saveThemeText(SUNRISE, mockFetch({ 'PUT /api/themes/sunrise': [500, { error: 'Internal server error', code: 'internal', reasons: [], warnings: [] }] }).fetchImpl);
    expect(internal).toEqual({ kind: 'failed', message: 'Internal server error' });
    const body = 'body must be a JSON object with the theme pack\'s JSON text in "json"';
    const unsupported = await saveThemeText(SUNRISE, mockFetch({ 'PUT /api/themes/sunrise': [415, { error: body, code: 'bad_request', reasons: [body], warnings: [] }] }).fetchImpl);
    expect(unsupported).toEqual({ kind: 'invalid', code: 'bad_request', message: body, reasons: [body] });
    expect(await saveThemeText('{"no": "id"}', mockFetch({}).fetchImpl)).toMatchObject({ kind: 'invalid' });
  });
});

describe('delete and list', () => {
  it('DELETE by id; a kiosk following a home server refuses', async () => {
    const ok = mockFetch({ 'DELETE /api/themes/sunrise': [200, { theme: record({ deleted: true, json: null }), changed: true }] });
    expect(await deleteTheme('sunrise', ok.fetchImpl)).toEqual({ kind: 'deleted', changed: true });
    expect(ok.calls).toEqual([{ url: '/api/themes/sunrise', method: 'DELETE', body: undefined }]);
    const managed = mockFetch({ 'DELETE /api/themes/sunrise': [409, { error: 'x', code: 'server_managed', reasons: [], warnings: [] }] });
    expect(await deleteTheme('sunrise', managed.fetchImpl)).toMatchObject({ kind: 'server_managed' });
    const gone = mockFetch({ 'DELETE /api/themes/sunrise': [404, { error: 'no theme "sunrise" in the library', code: 'not_found', reasons: [], warnings: [] }] });
    expect(await deleteTheme('sunrise', gone.fetchImpl)).toMatchObject({ kind: 'missing' });
  });

  it('the list hides tombstones, but their ids stay taken', async () => {
    const { fetchImpl } = mockFetch({
      'GET /api/themes': [200, { revision: 4, maxThemes: 24, themes: [record(), record({ id: 'old', name: 'Old', deleted: true, json: null })] }],
    });
    const listing = await listThemes(fetchImpl);
    expect(libraryEntries(listing).map((e) => e.id)).toEqual(['sunrise']);
    expect(takenIds(listing)).toEqual(['sunrise', 'old']);
    await expect(listThemes(mockFetch({ 'GET /api/themes': [404, {}] }).fetchImpl)).rejects.toThrow(/no theme library/);
  });
});

describe('export and duplicate', () => {
  it('a library theme exports its stored text byte for byte, a built-in its generated file', () => {
    const odd = '{"format":"swonal-theme","schemaVersion":1,"id":"odd","name":"Odd  ","version":1,"dark":{},\r\n"zz":"é"}';
    const [entry] = libraryEntries({ revision: 1, maxThemes: 24, themes: [record({ id: 'odd', name: 'Odd', json: odd })] });
    expect(entry.text).toBe(odd);
    for (const b of builtInEntries(BUILT_IN_TEXTS)) {
      expect(b.text).toBe(read(path.join(SHARED, 'builtins', `${b.id}.json`)));
      expect(b.builtIn).toBe(true);
    }
  });

  it('the built-ins are every file in builtins/, in the kiosk\'s order', () => {
    expect(BUILT_IN_TEXTS.map((b) => b.id)).toEqual([...C.BUILT_IN_IDS]);
    expect(fs.readdirSync(path.join(SHARED, 'builtins')).sort()).toEqual(C.BUILT_IN_IDS.map((id) => `${id}.json`).sort());
  });

  it.each([...C.BUILT_IN_IDS])('duplicating %s gives a new id, version 1, no author, and a valid theme', (id) => {
    const text = read(path.join(SHARED, 'builtins', `${id}.json`));
    const copy = JSON.parse(duplicateAsNew(text, []));
    const source = JSON.parse(text);
    expect(copy.id).toBe(`${id}-copy`);
    expect(copy.version).toBe(1);
    expect(copy.author).toBe('');
    expect(copy.name).toBe(`${source.name} copy`);
    expect(copy.dark).toEqual(source.dark);
    expect(copy.light).toEqual(source.light);
    expect(copy.typography).toEqual(source.typography);
    expect(copy.shape).toEqual(source.shape);
    expect(parseThemePack(duplicateAsNew(text, [])).ok).toBe(true);
  });

  it('a duplicate with a chosen name takes that name, an id made from it and the author', () => {
    const copy = JSON.parse(duplicateAsNew(SUNRISE, [], { name: '  Kevin Test ', author: ' Kevin ' }));
    expect(copy.name).toBe('Kevin Test');
    expect(copy.id).toBe('kevin-test');
    expect(copy.author).toBe('Kevin');
    expect(copy.version).toBe(1);
    expect(parseThemePack(JSON.stringify(copy)).ok).toBe(true);
    // A taken id (or a built-in's) gets a number; a blank name falls back to "<name> copy".
    expect(JSON.parse(duplicateAsNew(SUNRISE, ['kevin-test'], { name: 'Kevin Test' })).id).toBe('kevin-test-2');
    expect(JSON.parse(duplicateAsNew(SUNRISE, [], { name: 'Midnight' })).id).toBe('midnight-2');
    const blank = JSON.parse(duplicateAsNew(SUNRISE, [], { name: '   ' }));
    expect(blank.id).toBe('sunrise-copy');
    expect(blank.name).toBe('Sunrise copy');
    expect(blank.author).toBe('');
  });

  it('idFromName makes a valid, unused id from any name', () => {
    expect(idFromName('Forest Night', [])).toBe('forest-night');
    expect(idFromName('Café  Crème!!', [])).toBe('cafe-creme');
    expect(idFromName('🔥🔥', [])).toBe('my-theme');
    expect(idFromName('Classic', [])).toBe('classic-2');
    expect(idFromName('x', ['x', 'x-2'])).toBe('x-3');
    const long = idFromName('A'.repeat(60), ['a'.repeat(40)]);
    expect(long).toBe(`${'a'.repeat(38)}-2`);
    for (const id of [long, idFromName('-- weird -- name --', [])]) expect(id).toMatch(/^[a-z0-9][a-z0-9-]{0,39}$/);
    expect(idFromName('-- weird -- name --', [])).toBe('weird-name');
  });

  it('shortening a name or author never leaves half an emoji', () => {
    const loneSurrogate = /[\uD800-\uDBFF](?![\uDC00-\uDFFF])|(?<![\uD800-\uDBFF])[\uDC00-\uDFFF]/;
    expect(truncateUnits('ab🔥', 3)).toBe('ab');
    expect(truncateUnits('ab🔥', 4)).toBe('ab🔥');
    expect(truncateUnits('abc', 5)).toBe('abc');
    // 36 UTF-16 units, a valid name; the emoji straddles the cut for " copy".
    const name = `${'A'.repeat(34)}🔥`;
    const copyName = defaultCopyName(name);
    expect(copyName).toBe(`${'A'.repeat(34)} copy`);
    expect(copyName).not.toMatch(loneSurrogate);
    expect(copyName.length).toBeLessThanOrEqual(C.MAX_NAME_LENGTH);
    const named = SUNRISE.replace('"Sunrise"', JSON.stringify(name));
    expect(parseThemePack(named).ok).toBe(true);
    expect(parseThemePack(duplicateAsNew(named, [])).ok).toBe(true);
    // A chosen name and author cut at their limits (40 and 60 units) too.
    const chosen = JSON.parse(duplicateAsNew(SUNRISE, [], { name: `${'N'.repeat(39)}🔥`, author: `${'W'.repeat(59)}🔥` }));
    expect(chosen.name).toBe('N'.repeat(39));
    expect(chosen.author).toBe('W'.repeat(59));
    expect(parseThemePack(duplicateAsNew(SUNRISE, [], { name: `${'N'.repeat(39)}🔥`, author: `${'W'.repeat(59)}🔥` })).ok).toBe(true);
  });

  it('a duplicate avoids taken ids (tombstones included) and keeps the name within 40 characters', () => {
    expect(JSON.parse(duplicateAsNew(SUNRISE, ['sunrise-copy'])).id).toBe('sunrise-copy-2');
    const long = JSON.parse(duplicateAsNew(SUNRISE.replace('"Sunrise"', `"${'N'.repeat(40)}"`).replace('"sunrise"', `"${'a'.repeat(40)}"`), []));
    expect(long.id).toHaveLength(40);
    expect(long.id.endsWith('-copy')).toBe(true);
    expect(long.name.length).toBeLessThanOrEqual(C.MAX_NAME_LENGTH);
  });
});

describe('editing helpers', () => {
  it('setTopLevelNumber changes only the top level, and only numbers', () => {
    const t = '{"dark":{"version":5},"name":"version","version" :  2 }';
    expect(setTopLevelNumber(t, 'version', 3)).toBe('{"dark":{"version":5},"name":"version","version" :  3 }');
    expect(setTopLevelNumber('{"version":"2"}', 'version', 3)).toBeNull();
    expect(setTopLevelNumber('{"a":1}', 'version', 3)).toBeNull();
    expect(setTopLevelNumber('{"a\\"version":1,"version":1}', 'version', 2)).toBe('{"a\\"version":1,"version":2}');
    // Not a number at the top level: the text is rewritten rather than left wrong.
    expect(JSON.parse(bumpVersionText('{"version":"1"}', 2)).version).toBe(2);
  });

  it('with "version" twice at the top level, the bump edits the last one (the codec reads the last)', () => {
    const dup = '{"format":"swonal-theme","schemaVersion":1,"id":"dup","name":"Dup","version":1,"dark":{},"version":5}';
    const bumped = bumpVersionText(dup, 6);
    expect(bumped).toBe(dup.replace('"version":5', '"version":6'));
    const parsed = parseThemePack(bumped);
    expect(parsed.ok && parsed.pack.version).toBe(6);
    // The shared fixture with duplicate keys: the codec's version after the bump is the new one.
    const fixture = read(path.join(SHARED, 'fixtures/duplicate-keys-last-wins.json'));
    const before = parseThemePack(fixture);
    const after = parseThemePack(bumpVersionText(fixture, 99));
    expect(before.ok && after.ok && after.pack.version).toBe(99);
  });

  it('the version stops at 2147483647', () => {
    expect(MAX_VERSION).toBe(2147483647);
    expect(nextVersion(3)).toBe(4);
    expect(nextVersion(MAX_VERSION - 1)).toBe(MAX_VERSION);
    expect(nextVersion(MAX_VERSION)).toBeNull();
    expect(nextVersion(null)).toBeNull();
    expect(() => bumpVersionText(SUNRISE, MAX_VERSION + 1)).toThrow(RangeError);
    expect(JSON.parse(bumpVersionText(SUNRISE, MAX_VERSION)).version).toBe(MAX_VERSION);
    const atMax = { kind: 'conflict' as const, id: 'sunrise', message: '', storedVersion: MAX_VERSION, deleted: false };
    expect(saveOutcomeMessage(atMax)).toMatch(/highest version there is .*Change its id/);
  });

  it('a pasted code fence (as AI chats reply) is removed, chatter around one block too', () => {
    expect(stripCodeFence('```json\n{"a": 1}\n```')).toBe('{"a": 1}');
    expect(stripCodeFence('  ```\n{"a": 1}\n```  \n')).toBe('{"a": 1}');
    expect(stripCodeFence('{"a": 1}')).toBeNull();
    expect(stripCodeFence('Here you go:\n```json\n{"a": 1}\n```\nEnjoy your theme!')).toBe('{"a": 1}');
    // Two blocks: which one is meant isn't clear, so nothing is taken out.
    expect(stripCodeFence('```json\n{"a": 1}\n```\nor\n```json\n{"b": 2}\n```')).toBeNull();
    expect(stripCodeFence('no fence, not JSON')).toBeNull();
  });
});

describe('plain-language reasons', () => {
  it('lists each failed pair, one sentence per check, swatches grouped', () => {
    const lines = [
      'dark: textMuted on surface top is 3.90:1, needs 4.50:1',
      'dark, Hyper Pink: accent ink on canvas is 2.10:1, needs 3.00:1',
      'dark, Dark Blue: accent ink on canvas is 1.80:1, needs 3.00:1',
      'light: canvas is too dark for a light variant',
      'dark: canvas must be opaque',
      'something new',
    ];
    const out = readableFailures(lines);
    expect(out.map((o) => o.text)).toEqual([
      'Dark mode: secondary text (textMuted) on the top of cards (surfaceTop) is 3.90:1; it needs at least 4.50:1.',
      'Dark mode: accent-colored text on the background (canvas) needs at least 3.00:1, and is lower with the accents Hyper Pink (2.10:1), Dark Blue (1.80:1).',
      'Light mode: the background (canvas) is too dark for light mode; make it lighter.',
      'Dark mode: the background (canvas) must be fully opaque: use #RRGGBB, or an alpha of FF.',
      'something new',
    ]);
    expect(out.flatMap((o) => o.lines).sort()).toEqual([...lines].sort());
  });

  it('every contrast line the kiosk gives for the fixtures reads as a sentence', () => {
    const results: Array<{ ok: boolean; failures?: string[] }> = JSON.parse(read(path.join(SHARED, 'fixtures/results.json')));
    const lines = [...new Set(results.flatMap((r) => r.failures ?? []))];
    expect(lines.length).toBeGreaterThan(10);
    for (const f of readableFailures(lines)) {
      // Recognised: rewritten, and no raw validator wording left.
      expect(f.text, f.lines[0]).toMatch(/^(Dark|Light) mode: /);
      expect(f.text).not.toMatch(
        / on (surface top|surface bottom|surface solid|canvas center|secondary bar(?!s)|elevated on|a dialog|the idle disk|the engaged disk|a selected chip on surface)|over the canvas center/
      );
    }
  });

  it('knows every check the validator can name, on every surface', () => {
    // A pack that fails nearly everything (grey text on grey see-through surfaces, a see-through
    // dial), so every surface name the validator uses comes up, plus every line the fixtures give.
    const grey = '#80808080';
    const keys = ['canvasCenter', 'surfaceTop', 'surfaceBottom', 'surfaceSolid', 'elevated', 'secondaryBar', 'dialog', 'dialIdleCenter', 'dialIdleMid', 'dialIdleEdge'];
    const dark: Record<string, string> = { textPrimary: '#606060', textMuted: '#585858' };
    for (const k of keys) dark[k] = grey;
    const result = parseThemePack(JSON.stringify({ format: 'swonal-theme', schemaVersion: 1, id: 'grey', name: 'Grey', version: 1, dark }));
    expect(result.ok).toBe(false);
    const failures = result.ok ? [] : result.failures;
    const results: Array<{ failures?: string[] }> = JSON.parse(read(path.join(SHARED, 'fixtures/results.json')));
    const whats = new Set(
      [...failures, ...results.flatMap((r) => r.failures ?? [])]
        .map((line) => /^(?:dark|light)(?:, .+?)?: (.+) is [\d.]+:1, needs [\d.]+:1$/.exec(line)?.[1])
        .filter((w): w is string => w !== undefined)
    );
    // The surfaces added for the centre glow, the card gradient and selected chips all come up.
    for (const w of [
      'accent ink on a selected chip on surface top over the canvas center',
      'accent ink on dialog over the canvas center',
      'textMuted on elevated on a card bottom over the canvas center',
      'idle tick ring on canvas center',
      // And those between gradient stops: the backdrop, the card gradient, the idle and engaged disks.
      'idle tick ring on canvas between center and edge',
      'textMuted on elevated on a card between top and bottom over the canvas between center and edge',
      'accent ink on a selected chip on surface between top and bottom over the canvas center',
      'dial weight on the idle disk between center and mid',
      'dial unit label on the idle disk between mid and edge',
      'dial weight on the engaged disk between center and edge',
    ]) {
      expect(whats.has(w), w).toBe(true);
    }
    expect([...whats].filter((w) => !isKnownCheck(w))).toEqual([]);
  });
});

describe('the preview', () => {
  it('uses Classic for colors a pack leaves out, and never a pack\'s own WEIGHT OFF colors', () => {
    const pack = previewPackFromText(SUNRISE)!;
    expect(pack.corners).toBe('round');
    const dark = previewColors(pack, true, C.ACCENT_SWATCHES[0].hex);
    expect(dark.keys.canvas).toBe('rgba(11, 10, 8, 1)');
    expect(dark.keys.dialog).toBe('rgba(10, 15, 25, 0.961)'); // Classic dark dialog #F50A0F19
    // Light mode with no light variant: Classic light.
    expect(previewColors(pack, false, C.ACCENT_SWATCHES[0].hex).keys.canvas).toBe('rgba(233, 238, 245, 1)');
    // A pack that tries to set the pill or the accent changes nothing.
    const sneaky = previewPackFromText(SUNRISE.replace('"canvas": "#0B0A08",', '"canvas": "#0B0A08", "dialPillIdleBg": "#FF0000", "accentPrimary": "#FF0000",'))!;
    const s = previewColors(sneaky, true, C.ACCENT_SWATCHES[0].hex);
    expect(s.weightOffBg).toBe(dark.weightOffBg);
    expect(s.accent).toBe('rgba(0, 240, 255, 1)');
    expect(s.weightOffBg).toBe('rgba(26, 36, 56, 0.722)'); // fixed dialPillIdleBg #B81A2438
  });

  it('reads a broken pack leniently, so a rejected theme still previews', () => {
    const p = previewPackFromText('{"dark": {"canvas": "red", "textPrimary": "#FFFFFF"}, "typography": {"family": "comic-sans"}}')!;
    expect([...p.dark.keys()]).toEqual(['textPrimary']);
    expect(p.fontFamily).toBe(C.DEFAULT_FONT_FAMILY);
    expect(previewPackFromText('not json')).toBeNull();
  });

  it('corner rules match the kiosk\'s ThemeCorners', () => {
    const kotlin = read(path.resolve(__dirname, '../../android-kiosk/app/src/main/java/com/swonal/kiosk/theme/ThemeFontFamily.kt'));
    const constant = (name: string) => Number(new RegExp(`const val ${name} = ([\\d.]+)f`).exec(kotlin)![1]);
    expect(CORNER_RULES).toEqual({
      sharpFactor: constant('SHARP_FACTOR'),
      sharpMinDp: constant('SHARP_MIN_DP'),
      roundFactor: constant('ROUND_FACTOR'),
      roundMaxDp: constant('ROUND_MAX_DP'),
    });
    expect(cornerRadius(12, 'standard')).toBe(12);
    expect(cornerRadius(12, 'sharp')).toBeCloseTo(4.2);
    expect(cornerRadius(4, 'sharp')).toBe(2);
    expect(cornerRadius(12, 'round')).toBe(18);
    expect(cornerRadius(24, 'round')).toBe(28);
    expect(cornerRadius(999, 'round')).toBe(999);
  });

  it('describes every color key', () => {
    expect(Object.keys(COLOR_KEY_DESCRIPTIONS)).toEqual([...C.COLOR_KEYS]);
  });

  it('draws every color key (the guide\'s checklist for a new key)', () => {
    const preview = src('components/ThemePreview.tsx');
    const missing = C.COLOR_KEYS.filter((key) => !new RegExp(`\\bk\\.${key}\\b`).test(preview));
    expect(missing).toEqual([]);
    expect(preview).toContain('background: k.surfaceSolid');
  });
});

describe('the page\'s browser helpers', () => {
  afterEach(() => {
    vi.useRealTimers();
  });

  it('checks once the typing stops, and drops a slow reply for text that has changed since', async () => {
    vi.useFakeTimers();
    const pending: Array<{ text: string; resolve: (r: { ok: boolean; reasons: string[]; warnings: string[] }) => void }> = [];
    const results: string[] = [];
    const live = createLiveValidator(
      (text) => new Promise((resolve) => pending.push({ text, resolve })),
      (text, r) => results.push(`${text}:${r.ok}`),
      450
    );
    live.schedule('a');
    vi.advanceTimersByTime(300);
    live.schedule('ab');
    vi.advanceTimersByTime(449);
    expect(pending).toHaveLength(0); // debounced: nothing sent while typing
    vi.advanceTimersByTime(1);
    expect(pending.map((p) => p.text)).toEqual(['ab']);
    live.schedule('abc'); // typed again while 'ab' is being checked
    vi.advanceTimersByTime(450);
    pending[1].resolve({ ok: true, reasons: [], warnings: [] });
    pending[0].resolve({ ok: false, reasons: ['x'], warnings: [] }); // the stale reply arrives last
    await vi.runAllTimersAsync();
    expect(results).toEqual(['abc:true']);
    live.schedule('abcd');
    live.cancel();
    await vi.runAllTimersAsync();
    expect(pending).toHaveLength(2);
  });

  it('an upload far bigger than a theme is not read', async () => {
    let read = 0;
    const file = (size: number) => ({ name: 'theme.json', size, text: async () => { read++; return '{}'; } });
    expect(await readUpload(file(MAX_UPLOAD_BYTES + 1))).toEqual({ ok: false, message: expect.stringMatching(/too big to be a theme/) });
    expect(read).toBe(0);
    expect(await readUpload(file(2000))).toEqual({ ok: true, text: '{}' });
  });

  it('copying falls back from the Clipboard API to execCommand, then reports failure', async () => {
    const written: string[] = [];
    const clipboard = { writeText: async (t: string) => { written.push(t); } };
    const fakeDocument = (ok: boolean | 'throws') => {
      const children: unknown[] = [];
      const body = {
        children,
        appendChild: (c: unknown) => { children.push(c); return c; },
        removeChild: (c: unknown) => { children.splice(children.indexOf(c), 1); return c; },
      };
      const area = {
        value: '',
        style: {} as Record<string, string>,
        range: null as null | [number, number],
        setAttribute() {},
        select() {},
        setSelectionRange(a: number, b: number) { area.range = [a, b]; },
        get parentNode() { return children.includes(area) ? body : null; },
      };
      return {
        area,
        body,
        doc: {
          createElement: () => area,
          execCommand: (cmd: string) => {
            if (ok === 'throws') throw new Error('no copy');
            return cmd === 'copy' && ok;
          },
          body,
        } as unknown as NonNullable<Parameters<typeof copyToClipboard>[1]>['document'],
      };
    };
    expect(await copyToClipboard('secure', { isSecureContext: true, clipboard })).toBe(true);
    expect(written).toEqual(['secure']);
    // Plain HTTP on the LAN: no Clipboard API, the text box route.
    const lan = fakeDocument(true);
    expect(await copyToClipboard('lan', { isSecureContext: false, clipboard, document: lan.doc })).toBe(true);
    expect(lan.area.value).toBe('lan');
    expect(lan.area.range).toEqual([0, 3]); // iOS needs the explicit range
    expect(lan.body.children).toEqual([]); // the hidden box is removed
    expect(written).toEqual(['secure']);
    // A Clipboard API that throws also falls back.
    const refused = { writeText: async () => { throw new Error('denied'); } };
    expect(await copyToClipboard('x', { isSecureContext: true, clipboard: refused, document: fakeDocument(true).doc })).toBe(true);
    expect(await copyToClipboard('x', { isSecureContext: false, document: fakeDocument(false).doc })).toBe(false);
    expect(await copyToClipboard('x', { isSecureContext: false })).toBe(false);
    // A copy that throws reports failure and still removes the hidden box.
    const throwing = fakeDocument('throws');
    expect(await copyToClipboard('x', { isSecureContext: false, document: throwing.doc })).toBe(false);
    expect(throwing.body.children).toEqual([]);
  });
});

describe('the AI prompt the Copy button copies', () => {
  it('is the source file without its comments and markers, and mentions every key', () => {
    expect(AI_PROMPT).toBe(promptForCopy(read(path.join(SHARED, 'ai-prompt.md'))));
    expect(AI_PROMPT.length).toBeGreaterThan(2000);
    expect(AI_PROMPT).not.toContain('<!--');
    expect(AI_PROMPT).not.toContain('GENERATED');
    for (const key of C.COLOR_KEYS) expect(AI_PROMPT).toContain(`\`${key}\``);
    for (const f of C.FONT_FAMILIES) expect(AI_PROMPT).toContain(`\`${f.id}\``);
    for (const c of C.CORNERS) expect(AI_PROMPT).toContain(`\`${c.id}\``);
  });
});

describe('the page\'s wiring (from source)', () => {
  it('Settings → Profiles has the theme library, loaded lazily once opened', () => {
    const view = src('components/SettingsView.tsx');
    // The tabs mirror the kiosk's App Settings 1:1; themes live under Profiles like its theme picker.
    expect(view).not.toContain("id: 'themes'");
    expect(view).toContain("if (raw === 'users' || raw === 'profiles' || raw === 'themes') return 'profiles';");
    expect(view).toContain("const ThemesPanel = lazy(() => import('./ThemesPanel')");
    const profiles = view.slice(view.indexOf("{activeTab === 'profiles' && ("), view.indexOf('{/* SWOCIAL TAB */}'));
    expect(profiles).toMatch(/<div id="themes"[^>]*>\s*\{themesOpen \? \(\s*<Suspense/);
    expect(profiles).toContain('themesRevision={swonal.themesRevision}');
    expect(view).toContain("() => new URLSearchParams(window.location.search).get('tab') === 'themes'");
  });

  it('a themes_updated broadcast refreshes the list', () => {
    const hook = src('hooks/useSwonalState.ts');
    expect(hook).toMatch(/msg\.type === 'themes_updated'\) \{\s*setThemesRevision\(/);
    expect(hook).toMatch(/\n    themesRevision,\n/);
    expect(src('components/ThemesPanel.tsx')).toContain('}, [refresh, themesRevision]);');
  });

  it('the editor is described by a one-line summary, and nothing inside the polite region is an alert', () => {
    const panel = src('components/ThemesPanel.tsx');
    expect(panel).toContain('<label htmlFor="theme-json"');
    expect(panel).toContain('aria-describedby="theme-check-summary"');
    expect(panel).toMatch(/<p id="theme-check-summary" className="sr-only" aria-live="polite">/);
    const check = panel.slice(panel.indexOf('<div id="theme-check"'), panel.indexOf('{/* The preview */}'));
    expect(check).not.toContain('role="alert"');
    expect(check).not.toMatch(/<div id="theme-check"[^>]*aria-live/);
    expect(panel).toContain('window.confirm(');
    expect(panel).toContain('Classic until a theme with the id');
  });

  it('while a save is in flight, nothing can replace the editor\'s text', () => {
    const panel = src('components/ThemesPanel.tsx');
    const editor = panel.slice(panel.indexOf('<textarea\n                id="theme-json"'), panel.indexOf('{fenceNote &&'));
    expect(editor).toContain('readOnly={saving}');
    expect(panel).toContain("onClick={() => openEditor('')} disabled={saving}>");
    expect(panel).toContain('onClick={() => fileRef.current?.click()} disabled={saving}>');
    expect(panel).toContain('onClick={closeEditor} disabled={saving}>');
    expect(panel).toContain('disabled={!dupName.trim() || saving}');
    expect(panel.match(/busy=\{saving\}/g)).toHaveLength(2); // built-in and library rows
    expect(panel).toMatch(/onClick=\{onDuplicate\} disabled=\{busy\}/);
    expect(panel).toMatch(/onClick=\{onEdit\} disabled=\{busy\}/);
  });

  it('a list reply that a later refresh has superseded is dropped', () => {
    const panel = src('components/ThemesPanel.tsx');
    const refresh = panel.slice(panel.indexOf('const refresh = useCallback('), panel.indexOf('}, []);', panel.indexOf('const refresh = useCallback(')));
    expect(refresh).toContain('const seq = ++refreshSeqRef.current;');
    expect(refresh.match(/if \(seq !== refreshSeqRef\.current\) return;/g)).toHaveLength(2);
    expect(refresh).toContain('if (seq === refreshSeqRef.current) setLoading(false);');
  });

  it('the preview draws the locked parts from constants, not from the pack', () => {
    const preview = src('components/ThemePreview.tsx');
    expect(preview).toContain('fill={c.weightOffBg}');
    expect(preview).toContain('fill={c.weightOffText}');
    expect(preview).not.toMatch(/k\.dialPill|k\.warning|keys\.accent/);
    const helpers = src('utils/themePreview.ts');
    expect(helpers).toContain('weightOffBg: cssColor(hex(fixed.dialPillIdleBg))');
    expect(helpers).toContain('warningText: cssColor(hex(fixed.warningText))');
    // The banner border is the kiosk's own value (not a shared constant).
    const tokens = read(path.resolve(__dirname, '../../android-kiosk/app/src/main/java/com/swonal/kiosk/theme/SwonalThemeTokens.kt'));
    const m = /warningBorder = if \(isDark\) (0x[0-9A-F]{8}) else (0x[0-9A-F]{8})/.exec(tokens)!;
    expect([WARNING_BORDER.dark, WARNING_BORDER.light]).toEqual([Number(m[1]), Number(m[2])]);
  });
});
