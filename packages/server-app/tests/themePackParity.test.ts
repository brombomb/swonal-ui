import fs from 'fs';
import path from 'path';
import { describe, expect, it } from 'vitest';
import { canonicalJson, MAX_DEPTH, parseStrictJson, plainInt } from '../src/server/themes/strictJson';
import * as C from '../src/server/themes/themePackConstants';
import {
  accentAdvice,
  PULSE_ALPHAS,
  accentColors,
  formatHexColor,
  javaFixed2,
  javaUtf8Length,
  kotlinTrim,
  parseThemePack,
  serializeThemePack,
} from '../src/server/themes/themePackCodec';

// packages/theme-packs: shared with the kiosk's ThemePackParityTest / ThemePackSharedFilesTest, which
// generate constants.json, builtins/ and fixtures/results.json from the Kotlin codec.
const SHARED = path.resolve(__dirname, '../../theme-packs');
const FIXTURES = path.join(SHARED, 'fixtures');
const read = (p: string) => fs.readFileSync(p, 'utf8');

interface Expectation {
  file: string;
  ok: boolean;
  reason?: string;
  warnings?: string[];
}
const expectations: Expectation[] = JSON.parse(read(path.join(FIXTURES, 'expectations.json'))).fixtures;

function result(file: string, text: string) {
  const r = parseThemePack(text);
  return r.ok
    ? { file, ok: true, warnings: r.warnings, serialized: serializeThemePack(r.pack) }
    : { file, ok: false, reason: r.reason, failures: r.failures };
}

describe('theme pack constants match the kiosk', () => {
  const k = JSON.parse(read(path.join(SHARED, 'constants.json')));

  it('codec limits, warnings, keys, allow-lists and reserved ids', () => {
    expect(C.FORMAT).toBe(k.format);
    expect(C.SCHEMA_VERSION).toBe(k.schemaVersion);
    expect(C.MAX_BYTES).toBe(k.maxBytes);
    expect(C.MAX_NAME_LENGTH).toBe(k.maxNameLength);
    expect(C.MAX_AUTHOR_LENGTH).toBe(k.maxAuthorLength);
    expect(MAX_DEPTH).toBe(k.strictJsonMaxDepth);
    expect(C.LONE_SURROGATE).toBe(k.loneSurrogateReason);
    expect(C.UNKNOWN_FONT_WARNING).toBe(k.warnings.unknownFont);
    expect(C.UNKNOWN_CORNERS_WARNING).toBe(k.warnings.unknownCorners);
    expect([...C.COLOR_KEYS]).toEqual(k.colorKeys);
    expect(C.FONT_FAMILIES).toEqual(k.fontFamilies);
    expect(C.DEFAULT_FONT_FAMILY).toBe(k.defaultFontFamily);
    expect(C.CORNERS).toEqual(k.corners);
    expect(C.DEFAULT_CORNERS).toBe(k.defaultCorners);
    expect([...C.BUILT_IN_IDS]).toEqual(k.builtInIds);
    expect(C.LIBRARY).toEqual(k.library);
  });

  it('Classic, the contrast thresholds, the dial alphas and the fixed colors', () => {
    expect(C.CLASSIC).toEqual(k.classic);
    expect(C.CONTRAST).toEqual(k.contrast);
    expect(C.DIAL).toEqual(k.dial);
    expect(C.FIXED).toEqual(k.fixed);
  });

  it('the swatches, and the accent colors this port derives from each', () => {
    expect(C.ACCENT_SWATCHES.map((s) => ({ name: s.name, hex: s.hex }))).toEqual(
      k.swatches.map((s: { name: string; hex: string }) => ({ name: s.name, hex: s.hex }))
    );
    for (const s of k.swatches) {
      for (const mode of ['dark', 'light'] as const) {
        const a = accentColors(mode === 'dark', s.hex);
        expect({
          accentPrimary: formatHexColor(a.accentPrimary),
          accentGlow: formatHexColor(a.accentGlow),
          accentMuted: formatHexColor(a.accentMuted),
          accentInk: formatHexColor(a.accentInk),
          accentText: formatHexColor(a.accentText),
        }).toEqual(s[mode]);
      }
    }
  });
});

describe('shared theme pack fixtures', () => {
  it('every fixture is listed', () => {
    const onDisk = fs
      .readdirSync(FIXTURES)
      .filter((f) => f.endsWith('.json') && f !== 'expectations.json' && f !== 'results.json');
    expect(expectations.map((e) => e.file).sort()).toEqual(onDisk.sort());
    expect(expectations.length).toBeGreaterThanOrEqual(100);
  });

  for (const e of expectations) {
    it(`${e.file}: ${e.ok ? 'accepted' : 'rejected'}`, () => {
      const r = parseThemePack(read(path.join(FIXTURES, e.file)));
      if (e.ok) {
        expect(r.ok, r.ok ? '' : r.reason).toBe(true);
        if (r.ok) expect(r.warnings).toEqual(e.warnings ?? []);
      } else {
        expect(r.ok).toBe(false);
        if (!r.ok) expect(r.reason).toContain(e.reason);
      }
    });
  }

  it("gives exactly the kiosk codec's answer for every fixture (results.json)", () => {
    const expected = JSON.parse(read(path.join(FIXTURES, 'results.json')));
    const actual = expectations
      .map((e) => e.file)
      .sort()
      .map((file) => result(file, read(path.join(FIXTURES, file))));
    // One by one first, for a readable diff.
    actual.forEach((a, i) => expect(a).toEqual(expected[i]));
    expect(actual.length).toBe(expected.length);
  });

  it('each built-in under another id parses and serializes back byte for byte, as the kiosk wrote it', () => {
    const files = fs.readdirSync(path.join(SHARED, 'builtins')).sort();
    expect(files).toEqual([...C.BUILT_IN_IDS].map((id) => `${id}.json`).sort());
    for (const f of files) {
      const id = f.replace(/\.json$/, '');
      const original = read(path.join(SHARED, 'builtins', f));
      const text = original.replace(`"id": "${id}"`, `"id": "copy-of-${id}"`).replace(/\n$/, '');
      const r = parseThemePack(text);
      expect(r.ok, f).toBe(true);
      if (r.ok) expect(serializeThemePack(r.pack)).toBe(text);
      const own = parseThemePack(original);
      expect(own.ok ? '' : own.reason).toBe(`id "${id}" belongs to a built-in pack`);
    }
  });
});

describe('the WEIGHT ON pulse', () => {
  it('measures the same nine frames as the kiosk, in Kotlin Float steps from the low point to opaque', () => {
    // No pack or accent was found whose verdict turns on a frame between the ends, so the frames
    // themselves are pinned, as the kiosk's ThemeContrastTest does (0.64 + 0.36 * k / 8, each a Float).
    const f = Math.fround;
    const min = f(C.DIAL.pillPulseMinAlpha);
    const expected = [0, 1, 2, 3, 4, 5, 6, 7, 8].map((k) => f(min + f(f(1 - min) * f(k / 8))));
    expect(PULSE_ALPHAS).toEqual(expected);
    expect(PULSE_ALPHAS[0]).toBe(f(0.64));
    expect(PULSE_ALPHAS[8]).toBeCloseTo(1, 6);
  });
});

describe('custom accent advice', () => {
  it("measures the idle dial over the custom accent's idle spotlight, as the kiosk's accentFailures does", () => {
    // ThemeContrastTest's pack: passes with every swatch's spotlight and glow, not with a white accent's.
    const disk = '#78000000';
    const result = parseThemePack(
      JSON.stringify({
        format: 'swonal-theme',
        schemaVersion: 1,
        id: 't',
        name: 'T',
        version: 1,
        dark: { canvasCenter: C.CLASSIC.dark.canvas, dialIdleCenter: disk, dialIdleMid: disk, dialIdleEdge: disk },
      })
    );
    expect(result.ok).toBe(true);
    if (!result.ok) return;
    const white = accentAdvice(result.pack, true, '#FFFFFF');
    expect(white.some((l) => l.startsWith('dark, #FFFFFF: motor status pill on the idle disk center is'))).toBe(true);
    expect(accentAdvice(result.pack, true, C.ACCENT_SWATCHES[2].hex)).toEqual([]);
  });
});

describe('Kotlin and Java behaviour the port copies', () => {
  it("trims like Kotlin's String.trim", () => {
    expect(kotlinTrim('\u001c a \u3000')).toBe('a');
    expect(kotlinTrim('\ufeffa')).toBe('\ufeffa');
    expect(kotlinTrim('\u00a0a\u2029')).toBe('a');
    expect(kotlinTrim('\u0085a')).toBe('\u0085a');
  });

  it("counts UTF-8 bytes like Java's encoder", () => {
    expect(javaUtf8Length('a\u00e9\u20ac\ud83c\udf05')).toBe(1 + 2 + 3 + 4);
    expect(javaUtf8Length('\ud800')).toBe(1);
    expect(javaUtf8Length('\udc00x')).toBe(2);
  });

  it("prints ratios like Java's %.2f", () => {
    expect(javaFixed2(4.4993)).toBe('4.50');
    expect(javaFixed2(4.494999)).toBe('4.49');
    expect(javaFixed2(4.5)).toBe('4.50');
    expect(javaFixed2(1.995)).toBe('2.00');
    expect(javaFixed2(9.999)).toBe('10.00');
    expect(javaFixed2(21)).toBe('21.00');
    expect(javaFixed2(1.6551)).toBe('1.66');
    expect(javaFixed2(0)).toBe('0.00');
    expect(javaFixed2(1e-7)).toBe('0.00');
    expect(javaFixed2(0.004999)).toBe('0.00');
    expect(javaFixed2(0.005)).toBe('0.01');
  });

  it('reads only strict JSON, numbers as written, and canonicalizes', () => {
    expect(parseStrictJson('{"a": abc}')).toBeNull();
    expect(parseStrictJson('{"a": 01}')).toBeNull();
    expect(parseStrictJson('{"a": 1e}')).toBeNull();
    expect(parseStrictJson('{"a": 1,}')).toBeNull();
    expect(parseStrictJson(' {"a": 1} ')).not.toBeNull();
    expect(parseStrictJson('{"b": [1.0, true, null], "a": "\\u00e9\\n", "a": "x"}')).not.toBeNull();
    expect(canonicalJson(parseStrictJson('{"b": [1.0, true, null], "a": "y", "a": "x\\u0001"}')!)).toBe(
      '{"a":"x\\u0001","b":[1.0,true,null]}'
    );
    expect(plainInt('3')).toBe(3);
    expect(plainInt('-0')).toBe(0);
    expect(plainInt('3.0')).toBeNull();
    expect(plainInt('1e0')).toBeNull();
    expect(plainInt('2147483647')).toBe(2147483647);
    expect(plainInt('2147483648')).toBeNull();
    expect(plainInt('-2147483648')).toBe(-2147483648);
  });
});
