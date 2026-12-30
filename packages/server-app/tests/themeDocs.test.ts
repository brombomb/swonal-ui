import fs from 'fs';
import path from 'path';
import Ajv2020 from 'ajv/dist/2020';
import { describe, expect, it } from 'vitest';
import { parseThemePack } from '../src/server/themes/themePackCodec';
import * as C from '../src/server/themes/themePackConstants';
import {
  BODY_ERROR,
  conflictMessage,
  deletedConflictMessage,
  idMismatchMessage,
  LIBRARY_FULL,
  notFoundMessage,
} from '../src/server/themes/themeLibrary';
// The generator is plain Node (no dependencies) so it runs without server-app installed.
// @ts-expect-error: an .mjs file without type declarations
import * as gen from '../../theme-packs/generate-docs.mjs';

// packages/theme-packs: the JSON Schema, the AI prompt and docs/THEMES.md's tables are generated
// from constants.json (itself generated from the Kotlin codec) and descriptions.json, so a key added
// in Kotlin fails here until it's described and the docs are regenerated.
const SHARED = path.resolve(__dirname, '../../theme-packs');
const FIXTURES = path.join(SHARED, 'fixtures');
const REPO = path.resolve(__dirname, '../../..');
const read = (p: string) => fs.readFileSync(p, 'utf8');
const constants = JSON.parse(read(path.join(SHARED, 'constants.json')));
const schema = JSON.parse(read(path.join(SHARED, 'theme-pack.schema.json')));
const prompt = read(path.join(SHARED, 'ai-prompt.md'));
const themesMd = read(path.join(REPO, 'docs/THEMES.md'));

interface Expectation {
  file: string;
  ok: boolean;
  reason?: string;
}
const expectations: Expectation[] = JSON.parse(read(path.join(FIXTURES, 'expectations.json'))).fixtures;

const ajv = new Ajv2020({ allErrors: true, strict: true });
const validateSchema = ajv.compile(schema);

/** Whether [text] passes the JSON Schema (text that isn't JSON at all can't). */
function passesSchema(text: string): boolean {
  let value: unknown;
  try {
    value = JSON.parse(text);
  } catch {
    return false;
  }
  return validateSchema(value) as boolean;
}

describe('generated theme docs are up to date', () => {
  it('generate-docs.mjs runs when started through a symlinked path too', () => {
    const real = path.resolve(__dirname, '../../theme-packs/generate-docs.mjs');
    const dir = fs.mkdtempSync(path.join(fs.realpathSync(require('os').tmpdir()), 'gen-docs-'));
    const link = path.join(dir, 'linked');
    fs.symlinkSync(path.dirname(real), link);
    try {
      const selfUrl = require('url').pathToFileURL(real).href;
      expect(gen.isMainModule(path.join(link, 'generate-docs.mjs'), selfUrl)).toBe(true);
      expect(gen.isMainModule(real, selfUrl)).toBe(true);
      expect(gen.isMainModule(path.join(link, 'nope.mjs'), selfUrl)).toBe(false);
      expect(gen.isMainModule(undefined, selfUrl)).toBe(false);
    } finally {
      fs.rmSync(dir, { recursive: true, force: true });
    }
  });

  it('the schema, the AI prompt and docs/THEMES.md match what generate-docs.mjs writes', () => {
    const expected: Record<string, string> = gen.generateAll(SHARED);
    expect(Object.keys(expected)).toHaveLength(4);
    expect(Object.keys(expected).some((f) => f.endsWith('server-app/src/client/src/generated/themeAssets.ts'))).toBe(true);
    for (const [file, text] of Object.entries(expected)) {
      expect(read(file), `${path.relative(REPO, file)} is stale: run node packages/theme-packs/generate-docs.mjs`).toBe(text);
    }
  });

  it('descriptions.json describes exactly the color keys the kiosk has', () => {
    const inputs = gen.loadInputs(SHARED);
    expect(Object.keys(inputs.descriptions.colorKeys).sort()).toEqual([...constants.colorKeys].sort());
    // A key the kiosk adds that isn't described stops the generator.
    const added = { ...inputs, constants: { ...inputs.constants, colorKeys: [...inputs.constants.colorKeys, 'newKey'] } };
    expect(() => gen.buildSchema(added)).toThrow(/describe newKey/);
  });

  it('a missing GENERATED region is an error, not a silent skip', () => {
    expect(() => gen.fillRegions('no markers here', { fields: 'x' }, 'test')).toThrow(/missing/);
    expect(() => gen.fillRegions('<!-- BEGIN GENERATED nope -->\n<!-- END GENERATED nope -->', {}, 'test')).toThrow(/unknown/);
    const twice = '<!-- BEGIN GENERATED fields -->\n<!-- END GENERATED fields -->\n<!-- BEGIN GENERATED fields -->\n<!-- END GENERATED fields -->';
    expect(() => gen.fillRegions(twice, { fields: 'x' }, 'test')).toThrow(/appears 2 times/);
  });
});

describe('every color key is documented', () => {
  const keyTable = themesMd.slice(themesMd.indexOf('<!-- BEGIN GENERATED color-keys -->'), themesMd.indexOf('<!-- END GENERATED color-keys -->'));

  it.each(constants.colorKeys as string[])('%s: in the schema, the AI prompt, the guide\'s table and the diagram', (key) => {
    expect(schema.$defs.variant.properties[key]?.description, 'schema').toBeTruthy();
    expect(prompt, 'ai-prompt.md').toContain(`- \`${key}\`: `);
    expect(keyTable, 'docs/THEMES.md color key table').toMatch(new RegExp(`^\\| \`${key}\` \\| .+ \\| \`#[0-9A-F]+\` \\| \`#[0-9A-F]+\` \\|$`, 'm'));
    expect(read(path.join(REPO, 'docs/themes-screen-map.svg')), 'docs/themes-screen-map.svg').toContain(`>${key}<`);
  });

  it('the schema, prompt and guide list the fonts, corners and swatches from constants.json', () => {
    for (const f of C.FONT_FAMILIES) {
      expect(prompt).toContain(`\`${f.id}\` (${f.displayName})`);
      expect(themesMd).toMatch(new RegExp(`\\| \`${f.id}\`( \\(default\\))? \\| ${f.displayName} \\|`));
    }
    expect(schema.properties.typography.properties.family.anyOf[0].enum).toEqual(C.FONT_FAMILIES.map((f) => f.id));
    for (const c of C.CORNERS) {
      expect(prompt).toContain(`\`${c.id}\``);
      expect(themesMd).toMatch(new RegExp(`\\| \`${c.id}\`( \\(default\\))? \\| ${c.displayName} \\|`));
    }
    expect(schema.properties.shape.properties.corners.anyOf[0].enum).toEqual(C.CORNERS.map((c) => c.id));
    for (const s of C.ACCENT_SWATCHES) {
      expect(prompt).toContain(`${s.name} ${s.hex}`);
      expect(themesMd).toContain(`| ${s.name} | \`${s.hex}\` |`);
    }
    expect(schema.properties.id.not.enum).toEqual([...C.BUILT_IN_IDS]);
    // Lengths count after trimming, which a schema can't do: the validator checks them.
    expect(schema.properties.name.maxLength).toBeUndefined();
    expect(schema.properties.author.maxLength).toBeUndefined();
    for (const field of ['name', 'author']) expect(schema.properties[field].description).toMatch(/after trimming.*UTF-16 units \(an emoji counts as 2\)/);
    expect(prompt).toContain('an emoji counts as 2');
    expect(themesMd).toContain('lengths are UTF-16 units');
  });
});

describe('the JSON Schema', () => {
  it('says the contrast rules are the validator\'s, not the schema\'s', () => {
    expect(schema.$schema).toBe('https://json-schema.org/draft/2020-12/schema');
    expect(schema.description).toMatch(/contrast\) rules.*checked by the validator/);
  });

  it('describes every property (that is what an AI reads)', () => {
    const missing: string[] = [];
    const walk = (node: unknown, at: string) => {
      if (!node || typeof node !== 'object') return;
      const n = node as Record<string, unknown>;
      if (n.properties) {
        for (const [k, v] of Object.entries(n.properties as Record<string, Record<string, unknown>>)) {
          if (!v.description) missing.push(`${at}.${k}`);
          walk(v, `${at}.${k}`);
        }
      }
      for (const key of ['$defs', 'anyOf'] as const) {
        if (n[key]) for (const [k, v] of Object.entries(n[key] as object)) walk(v, `${at}.${key}.${k}`);
      }
    };
    walk(schema, '#');
    expect(missing).toEqual([]);
  });

  it('lengths: a padded name the codec accepts passes; an emoji counts as 2 in the codec', () => {
    const fixture = JSON.parse(read(path.join(FIXTURES, 'minimal.json')));
    const withName = (name: string, author = '') => JSON.stringify({ ...fixture, name, author });
    const padded = withName(`  ${'N'.repeat(C.MAX_NAME_LENGTH)}  `, `  ${'A'.repeat(C.MAX_AUTHOR_LENGTH)}  `);
    expect(parseThemePack(padded).ok).toBe(true);
    expect(passesSchema(padded)).toBe(true);
    expect(parseThemePack(withName('💪'.repeat(20))).ok).toBe(true); // 40 UTF-16 units
    const tooLong = parseThemePack(withName('💪'.repeat(25))); // 50 units
    expect(tooLong.ok).toBe(false);
    expect(tooLong.ok ? '' : tooLong.reason).toBe(`name must be 1-${C.MAX_NAME_LENGTH} characters`);
  });

  it.each(expectations.filter((e) => e.ok).map((e) => e.file))('accepts %s, which the codec accepts', (file) => {
    const text = read(path.join(FIXTURES, file));
    expect(parseThemePack(text).ok).toBe(true);
    expect(passesSchema(text), JSON.stringify(validateSchema.errors)).toBe(true);
  });

  // Rejections the schema can see: the structure (types, patterns, required fields, the reserved ids).
  // Not these: the contrast check, the size cap, trimming and hidden characters, duplicate keys and
  // strict JSON syntax, and numbers JSON treats as integers (2.0, 1e0): the validator's job.
  const STRUCTURAL = [
    /^not a JSON object$/,
    /^format must be/,
    /^schemaVersion must be/,
    /^version must be/,
    /^id must be/,
    /^id ".*" belongs to a built-in pack$/,
    /^name must be 1-/,
    /^author must be text$/,
    /^dark is required$/,
    /^(dark|light) must be an object of colors$/,
    /^(dark|light)\.\w+ must be/,
    /^(typography|shape) must be an object$/,
    /^(typography\.family|shape\.corners) must be text$/,
  ];
  const VALIDATOR_ONLY = new Set([
    'too-deep.json', // valid JSON to a browser; the codec caps nesting at 32
    'deep-32-too-deep.json', // 33 levels: the same cap, one past it
    'schema-version-float.json', // 1.0
    'version-float.json', // 2.0
    'version-exponent.json', // 1e0
    'name-41-chars.json', // lengths count after trimming: the validator's
    'author-61-chars.json',
  ]);
  const structural = expectations.filter(
    (e) => !e.ok && !VALIDATOR_ONLY.has(e.file) && STRUCTURAL.some((re) => re.test(e.reason ?? ''))
  );

  it('covers the structural rejections', () => {
    expect(structural.length).toBeGreaterThan(50);
  });

  it.each(structural.map((e) => [e.file, e.reason]))('rejects %s (%s)', (file) => {
    const text = read(path.join(FIXTURES, file));
    expect(parseThemePack(text).ok).toBe(false);
    expect(passesSchema(text)).toBe(false);
  });

  it.each([...C.BUILT_IN_IDS])('the built-in %s passes except for its reserved id', (id) => {
    const pack = JSON.parse(read(path.join(SHARED, 'builtins', `${id}.json`)));
    expect(validateSchema(pack)).toBe(false);
    expect(validateSchema({ ...pack, id: `${id}-copy` }), JSON.stringify(validateSchema.errors)).toBe(true);
  });
});

describe('the AI prompt', () => {
  it('is compact, asks for JSON only and its example is a valid theme', () => {
    expect(prompt.length).toBeGreaterThan(2000);
    expect(prompt.length).toBeLessThan(12000);
    expect(prompt).toMatch(/one JSON object in a single code block and nothing else/);
    const example = /```json\n([\s\S]*?)\n```/.exec(prompt)![1];
    const parsed = parseThemePack(example);
    expect(parsed.ok, parsed.ok ? '' : parsed.reason).toBe(true);
    expect(passesSchema(example)).toBe(true);
  });

  it('states the alpha-first color format, the limits and the fixed parts', () => {
    expect(prompt).toContain('#AARRGGBB');
    expect(prompt).toContain('alpha FIRST');
    expect(prompt).toContain(`${C.MAX_BYTES / 1024} KiB`);
    expect(prompt).toContain(`${C.CONTRAST.minText.toFixed(1)}:1`);
    expect(prompt).toContain(`${C.CONTRAST.minLarge.toFixed(1)}:1`);
    expect(prompt).toMatch(/WEIGHT ON \/ WEIGHT OFF pill/);
    for (const id of C.BUILT_IN_IDS) expect(prompt).toContain(`\`${id}\``);
  });
});

describe('docs/THEMES.md', () => {
  it('is linked from the README', () => {
    expect(read(path.join(REPO, 'README.md'))).toContain('(docs/THEMES.md)');
  });

  it('its examples are valid themes', () => {
    const blocks = [...themesMd.matchAll(/```json\n([\s\S]*?)\n```/g)].map((m) => m[1]);
    expect(blocks.length).toBeGreaterThanOrEqual(2);
    for (const block of blocks) {
      const parsed = parseThemePack(block);
      expect(parsed.ok, parsed.ok ? '' : `${parsed.reason}\n${block}`).toBe(true);
    }
  });

  /** A rejection reason with its specifics replaced by the placeholders the troubleshooting table uses. */
  function template(reason: string): string {
    if (reason.startsWith('contrast check failed')) return 'contrast check failed';
    return reason
      .replace(/^id "[^"]*" belongs/, 'id "<id>" belongs')
      .replace(/^(dark|light) must be an object/, '<variant> must be an object')
      .replace(/^(dark|light)\.\w+ must be/, '<variant>.<key> must be');
  }

  it('the troubleshooting table explains every rejection the codec gives', () => {
    const results: Array<{ ok: boolean; reason?: string }> = JSON.parse(read(path.join(FIXTURES, 'results.json')));
    const templates = new Set(results.filter((r) => !r.ok).map((r) => template(r.reason!)));
    expect(templates.size).toBeGreaterThan(15);
    const table = themesMd.slice(themesMd.indexOf('## Troubleshooting'), themesMd.indexOf('## For contributors'));
    for (const t of templates) expect(table, t).toContain(`\`${t}\``);
    for (const w of [C.UNKNOWN_FONT_WARNING, C.UNKNOWN_CORNERS_WARNING]) expect(table).toContain(`\`${w}\``);
  });

  it('and every message of the library API, on both servers', () => {
    const table = themesMd.slice(themesMd.indexOf('## Troubleshooting'), themesMd.indexOf('## For contributors'));
    const kioskLibrary = read(path.resolve(REPO, 'packages/android-kiosk/app/src/main/java/com/swonal/kiosk/theme/ThemeLibrary.kt'));
    const serverManaged = /const val SERVER_MANAGED = "([^"]+)"/.exec(kioskLibrary)![1];
    const messages = [
      BODY_ERROR,
      'Body exceeds max limit',
      LIBRARY_FULL,
      idMismatchMessage('<pack>', '<url>'),
      notFoundMessage('<id>'),
      conflictMessage('<id>', '<n>' as unknown as number),
      deletedConflictMessage('<id>', '<n>' as unknown as number),
      serverManaged,
    ];
    for (const m of messages) expect(table, m).toContain(`\`${m}\``);
  });
});
