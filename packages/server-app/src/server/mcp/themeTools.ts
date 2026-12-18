/**
 * MCP tools for the household theme library, so an agent can make a theme the way a person does on
 * the Companion's Themes page: read the guide, draft, validate, fix, save.
 *
 * - They call the same ThemeLibrary instance as /api/themes (writes run one at a time across both,
 *   and every change sends the same `themes_updated` broadcast to browsers and kiosks).
 * - Problems are worded with the Companion's own helpers (readableFailures, errorHint), and the
 *   guide is the Companion's AI prompt (generated from packages/theme-packs), so an agent reads the
 *   same rules a person copies with "Copy AI prompt".
 * - One difference from a Companion save, on purpose: a pack with no author is stored with the MCP
 *   client's name as its author, so the picker shows who made it.
 *
 * Nothing here can change the fixed colors (accent, warning/error/success, the WEIGHT ON / OFF pill):
 * the pack format has no keys for them, the codec ignores unknown keys, and the kiosk draws them
 * from its own constants. The tools say which keys were ignored.
 */
import type { McpServer } from '@modelcontextprotocol/sdk/server/mcp.js';
import { z } from 'zod';
import { AI_PROMPT_SOURCE, BUILT_IN_TEXTS } from '../../client/src/generated/themeAssets';
import {
  errorHint,
  MAX_VERSION,
  packIdOf,
  promptForCopy,
  readableFailures,
  stripCodeFence,
} from '../../client/src/utils/themeLibraryApi';
import { asThemePack, previewPackFromText } from '../../client/src/utils/themePreview';
import { canonicalOf, decidePut, LIBRARY_FULL, notFoundMessage, ThemeLibrary, ThemeRecord } from '../themes/themeLibrary';
import {
  accentColors,
  BETWEEN_STOPS,
  Color,
  colorsFor,
  composite,
  formatHexColor,
  javaFixed2,
  javaUtf8Length,
  mixPremultiplied,
  mixUnpremultiplied,
  parseThemePack,
  relativeLuminance,
  textRatio,
  validatorFailures,
  withAlpha,
} from '../themes/themePackCodec';
import {
  ACCENT_SWATCHES,
  BUILT_IN_ID_SET,
  COLOR_KEY_SET,
  COLOR_KEYS,
  ColorKey,
  CONTRAST,
  CORNERS,
  DIAL,
  FIXED,
  FONT_FAMILIES,
  LIBRARY,
  MAX_AUTHOR_LENGTH,
  MAX_BYTES,
} from '../themes/themePackConstants';

export type ThemeToolResult = { content: Array<{ type: 'text'; text: string }>; isError?: boolean };

/** mcpServer.ts's registerZodTool, passed in so this file doesn't import mcpServer.ts. */
export type RegisterTool = <S extends z.ZodObject<z.ZodRawShape>>(
  server: McpServer,
  name: string,
  config: { title: string; description: string; schema: S },
  handler: (args: z.infer<S>) => Promise<ThemeToolResult>
) => void;

/** Room for a 64 KiB pack wrapped in a code fence and some chatter; the codec checks the real limit. */
const MAX_INPUT_CHARS = 4 * MAX_BYTES;

const ThemeInput = z
  .union([z.string().max(MAX_INPUT_CHARS), z.record(z.string(), z.unknown())])
  .describe(
    'The whole theme pack: its JSON text, or the JSON object itself. A Markdown code fence around the text is removed.'
  );

const ThemeId = z.string().min(1).max(100).describe('The theme\'s id, e.g. "forest-night" (see list_themes).');

const PICK_ON_TONAL =
  'On the Tonal, each lifter picks it in Settings → Profiles, under the built-in themes. Tonals synced to this server get the change within a few seconds. ' +
  'Colors change at once; a new font or corner style waits until the weight is off.';

/** The same for the stdio server, which has no live connection to the Tonals: they find it at their next sync. */
const PICK_ON_TONAL_AT_NEXT_SYNC =
  'On the Tonal, each lifter picks it in Settings → Profiles, under the built-in themes. Tonals synced to this server find the change at their next sync (about a minute). ' +
  'Colors change at once; a new font or corner style waits until the weight is off.';

const FIXED_COLORS_NOTE =
  'A theme can\'t change the accent color (each lifter picks their own), the warning, error and success colors, the load dial\'s WEIGHT ON / WEIGHT OFF pill, ' +
  'or the fonts of the dial and the safety banners. There are no keys for them, unknown keys are ignored, and the Tonal draws them from fixed colors.';

export const GET_THEME_GUIDE_DESCRIPTION =
  'Start here before making or changing a swonal theme (a color theme for the Tonal\'s touchscreen). Returns the format, every field and color key with what it paints, ' +
  'the allowed fonts and corner styles, the readability (contrast) rules, what a theme can\'t change, a complete example, and how to work with these tools: ' +
  'get_theme_guide → draft the JSON → validate_theme → fix → validate again → save_theme → tell the user how to pick it on the Tonal.';

export const LIST_THEMES_DESCRIPTION =
  'List the themes: the four built-ins (read-only) and the household library (up to 24, shared by every Tonal synced to this server), ' +
  'each with id, name, version and author, plus deleted ids (re-adding one needs a version above the deleted one). ' +
  'Check it before choosing an id, so a new theme doesn\'t take the id of someone else\'s.';

export const GET_THEME_DESCRIPTION =
  'Get one theme\'s full JSON (built-in or library). A built-in is a good starting point: copy it under your own id, name and version 1. ' +
  'For a library theme this is the exact stored text: edit it, raise "version", validate and save to update it.';

export const VALIDATE_THEME_DESCRIPTION =
  'Check a theme pack without saving it: the same check the Companion\'s Themes page and the Tonal run. Returns ok, every problem in plain words ' +
  '(each failed contrast check, with the ratio it got and needs), a hint, warnings (which don\'t block saving), keys that were ignored, and what saving would do ' +
  '(create, replace, unchanged, or a version conflict). Fix every problem and validate again before save_theme. ' +
  'Contrast fixes: in dark mode make text lighter or surfaces darker, in light mode the opposite; a line naming an accent fails only with that accent swatch. ' +
  FIXED_COLORS_NOTE;

export const SAVE_THEME_DESCRIPTION =
  'Save a theme pack to the household library (created, or replaced when "version" is higher than the stored one). Tonals synced to this server pick it up shortly. ' +
  'The pack is checked first (call validate_theme before), and refused if it fails. Built-in ids (classic, graphite, midnight, high-contrast) can\'t be used. ' +
  'Same id with the same or a lower version is refused (version_conflict) so an old copy never overwrites a newer one: to update, raise "version". ' +
  'Before replacing a theme you didn\'t make in this conversation, ask the user; to keep both, use a new id. ' +
  'Set "author" to your name; if it\'s empty, the MCP client\'s name is recorded. ' +
  'After saving, tell the user how to pick it: Settings → Profiles on the Tonal.';

export const DELETE_THEME_DESCRIPTION =
  'Delete a household library theme (built-ins can\'t be deleted). Only when the user asks: other lifters may be using it; they see Classic until a theme with that id comes back. ' +
  'The id stays reserved at its version: re-adding it needs a higher version.';

export const PREVIEW_THEME_DESCRIPTION =
  'A text preview of a theme pack (there is no picture): per mode, the colors as drawn on screen (translucent ones over the background), which keys stay Classic, ' +
  'the lowest text contrast and where, the fixed colors drawn around it, and the checks that fail. Works on a draft that doesn\'t pass yet. ' +
  'Use it to judge the look and the margins; validate_theme is the authority on whether it can be saved.';

const isObject = (v: unknown): v is Record<string, unknown> => typeof v === 'object' && v !== null && !Array.isArray(v);

const json = (value: unknown): ThemeToolResult => ({ content: [{ type: 'text', text: JSON.stringify(value, null, 2) }] });
const failure = (value: unknown): ThemeToolResult => ({ ...json(value), isError: true });

/** The pack text from a tool's `theme` argument, and a note when a code fence was taken off. */
export function themeTextOf(input: string | Record<string, unknown>): { text: string; notes: string[] } {
  if (typeof input !== 'string') {
    try {
      // Pretty when it fits under the cap (it's exported as is), else compact, as REST would take it.
      const pretty = JSON.stringify(input, null, 2);
      return { text: javaUtf8Length(pretty) <= MAX_BYTES ? pretty : JSON.stringify(input), notes: [] };
    } catch {
      // Nested too deep to write out: answered as "not a JSON object".
      return { text: '', notes: [] };
    }
  }
  const inner = stripCodeFence(input);
  if (inner !== null) return { text: inner, notes: ['Removed the Markdown code fence around the JSON.'] };
  return { text: input, notes: [] };
}

const TOP_LEVEL_KEYS = new Set(['format', 'schemaVersion', 'id', 'name', 'version', 'author', 'dark', 'light', 'typography', 'shape']);

/** Keys the codec doesn't read (so they change nothing), e.g. `dark.warningText`. */
export function ignoredKeys(text: string): string[] {
  let value: unknown;
  try {
    value = JSON.parse(text);
  } catch {
    return [];
  }
  if (!isObject(value)) return [];
  const out: string[] = [];
  for (const key of Object.keys(value)) if (!TOP_LEVEL_KEYS.has(key)) out.push(key);
  for (const variant of ['dark', 'light']) {
    const colors = value[variant];
    if (isObject(colors)) for (const key of Object.keys(colors)) if (!COLOR_KEY_SET.has(key)) out.push(`${variant}.${key}`);
  }
  for (const [section, field] of [
    ['typography', 'family'],
    ['shape', 'corners'],
  ]) {
    const s = value[section];
    if (isObject(s)) for (const key of Object.keys(s)) if (key !== field) out.push(`${section}.${key}`);
  }
  return out.slice(0, 50);
}

function ignoredNote(keys: string[]): string[] {
  if (keys.length === 0) return [];
  return [
    `Ignored (no such key, so they change nothing): ${keys.join(', ')}. Only the color keys in get_theme_guide exist; the accent, safety colors and WEIGHT ON / OFF pill can't be changed.`,
  ];
}

const GENERIC_CLIENT_NAMES = new Set(['mcp', 'client', 'mcp-client', 'unknown', 'test', 'python', 'node']);
export const DEFAULT_AGENT_AUTHOR = 'AI agent';

/** The author recorded for a pack saved with none: the MCP client's name, cleaned, or "AI agent". */
export function authorForCaller(clientName: string | undefined): string {
  const cleaned = Array.from(
    (clientName ?? '')
      .normalize('NFKC')
      .replace(/[^\p{L}\p{N} ._()-]/gu, ' ')
      .replace(/\s+/g, ' ')
      .trim()
  )
    .slice(0, Math.min(40, MAX_AUTHOR_LENGTH))
    .join('')
    .trim();
  if (cleaned.length === 0 || GENERIC_CLIENT_NAMES.has(cleaned.toLowerCase())) return DEFAULT_AGENT_AUTHOR;
  return cleaned;
}

/**
 * [text] with its top-level "author" set to [author] (pretty when that fits under the cap, else
 * compact, as themeTextOf writes), for a pack the codec accepts with an empty author; null otherwise.
 * Only an accepted pack is rewritten, so JSON.parse's leniency (1e0 as 1, say) can't turn a pack the
 * codec refuses into one it accepts.
 */
export function withAuthor(text: string, author: string): string | null {
  const parsed = parseThemePack(text);
  if (!parsed.ok || parsed.pack.author !== '') return null;
  const value = JSON.parse(text) as Record<string, unknown>;
  value.author = author;
  const pretty = JSON.stringify(value, null, 2);
  const out = javaUtf8Length(pretty) <= MAX_BYTES ? pretty : JSON.stringify(value);
  const again = parseThemePack(out);
  return again.ok && again.pack.author === author ? out : null;
}

function plainProblems(reasons: string[]): string[] {
  return readableFailures(reasons).map((f) => f.text);
}

function summary(r: ThemeRecord) {
  return { id: r.id, name: r.name, version: r.version, author: r.author, updatedAt: r.updatedAt };
}

/** The built-in packs as the Companion bundles them (id, name, version, author, text). */
function builtIns() {
  return BUILT_IN_TEXTS.map(({ id, text }) => {
    const v = JSON.parse(text) as Record<string, unknown>;
    return { id, name: String(v.name), version: Number(v.version), author: String(v.author ?? ''), text };
  });
}

async function libraryThemes(library: ThemeLibrary): Promise<ThemeRecord[]> {
  return ((await library.list()).body.themes as ThemeRecord[]) ?? [];
}

// --- The guide -------------------------------------------------------------------------------

const GUIDE_INTRO = `# Making a swonal theme with these tools

A theme pack is a small JSON file that recolors swonal, the software on a Tonal home gym's touchscreen: backgrounds, cards, buttons, dialogs, text, borders and the load dial's idle disk, separately for dark and light mode, plus one of three fonts and a corner style. It holds no code or images. The household library on this server holds up to ${LIBRARY.maxThemes} themes and every Tonal synced to it gets them; each lifter picks their own theme on the Tonal.

## How to work

1. Read this guide. Call list_themes to see the ids in use (and deleted ids, which need a higher version to come back). get_theme gives any theme's JSON: a built-in is a good starting point under your own id, name and version 1.
2. Draft the whole pack as one JSON object (format below).
3. Call validate_theme. Fix every problem it lists and validate again until ok is true. Warnings don't block saving. Generous contrast saves rounds: aim well above the minimums.
4. Optionally call preview_theme for a text summary of the colors as drawn and the contrast margins (there is no picture).
5. Call save_theme with the same JSON. To change a saved theme later, edit it, raise "version" by one and save again.
6. Tell the user how to use it: on the Tonal, Settings → Profiles, pick the theme by name under the built-ins (each lifter picks their own). Tonals synced to this server get it within a few seconds; colors change at once, a new font or corner style once the weight is off. The Companion's Settings → Profiles → Themes page shows it too, with a visual preview.

## Rules for agents

- Use your own id. Don't replace a library theme you didn't make in this conversation unless the user asked; to keep both, pick a new id. Built-in ids (${[...BUILT_IN_ID_SET].join(', ')}) can't be used.
- Delete only when the user asks (delete_theme); others in the household may be using the theme.
- Set "author" to your name. Left empty, save_theme records the MCP client's name.
- ${FIXED_COLORS_NOTE} Design around them: the safety colors must stay readable on your surfaces (the contrast check enforces it).
- validate_theme runs the same check as the Tonal; a JSON Schema validator alone misses the contrast rules.

`;

/** The guide get_theme_guide returns: the steps above, then the Companion's AI prompt from its "## Format" section on. */
export function themeGuide(): string {
  const prompt = promptForCopy(AI_PROMPT_SOURCE);
  const start = prompt.indexOf('## Format');
  return GUIDE_INTRO + (start >= 0 ? prompt.slice(start) : prompt);
}

// --- The text preview ------------------------------------------------------------------------

const ratio = (r: number) => `${javaFixed2(r)}:1`;
const hexOf = (c: Color) => formatHexColor(c);

function variantPreview(text: string, isDark: boolean): string[] {
  const p = previewPackFromText(text)!;
  const pack = asThemePack(p);
  const own = isDark ? p.dark : p.light;
  const c = colorsFor(pack, isDark);
  const get = (k: ColorKey) => c.get(k)!;
  const canvas = get('canvas');
  const opaqueCanvas = composite(canvas, 0xff000000);
  const drawn = (k: ColorKey) => composite(get(k), opaqueCanvas);
  const mode = isDark ? 'Dark' : 'Light';
  const lines: string[] = [];
  if (!isDark && p.light === null) {
    return [`${mode} mode: the pack has no "light" variant, so light mode shows Classic's light colors.`];
  }
  const lum = relativeLuminance(opaqueCanvas);
  lines.push(
    `${mode} mode: canvas ${hexOf(canvas)} (luminance ${lum.toFixed(3)}; a ${isDark ? 'dark variant needs at most' : 'light variant needs at least'} ${CONTRAST.canvasLuminanceSplit}).`
  );
  const surfaces: Array<[string, Color]> = [
    ['canvas', opaqueCanvas],
    ['canvasCenter', drawn('canvasCenter')],
    ['surfaceTop', drawn('surfaceTop')],
    ['surfaceBottom', drawn('surfaceBottom')],
    ['surfaceSolid', drawn('surfaceSolid')],
    ['elevated', drawn('elevated')],
    ['elevated over surfaceSolid', composite(get('elevated'), drawn('surfaceSolid'))],
    ['secondaryBar', drawn('secondaryBar')],
    ['dialog', drawn('dialog')],
  ];
  lines.push(`  Surfaces as drawn: ${surfaces.slice(1).map(([n, col]) => `${n} ${hexOf(col)}`).join(', ')}.`);
  // The check also measures raised buttons on the card gradient, and the translucent cards, buttons,
  // bar and dialogs over the background's center glow and where it fades out. The background and the
  // card are gradients, measured between their ends too (as the check does, blended as the Tonal
  // draws them); each point between is its own entry under the same name, so the lowest names it.
  // The gridLine grid is drawn over the whole background: text on a grid line is its own entry, and
  // everything see-through over the background is measured with a grid line under it too.
  const center = drawn('canvasCenter');
  const fade = BETWEEN_STOPS.map((t) => composite(mixUnpremultiplied(get('canvasCenter'), opaqueCanvas, t), opaqueCanvas));
  const gridOver = (cols: Color[]) => cols.map((col) => composite(get('gridLine'), col));
  const alsoChecked: Array<[string, Color]> = [
    ...fade.map((col): [string, Color] => ['the canvasCenter to canvas gradient', col]),
    ...gridOver([opaqueCanvas]).map((col): [string, Color] => ['a gridLine line on canvas', col]),
    ...gridOver([center]).map((col): [string, Color] => ['a gridLine line on canvasCenter', col]),
    ...gridOver(fade).map((col): [string, Color] => ['a gridLine line on the canvasCenter to canvas gradient', col]),
  ];
  // Each with a grid line under it too, named so (after the plain ones, so a transparent grid's tie
  // keeps the plain name).
  const backdrops: Array<[string, Color[]]> = [
    ['', [opaqueCanvas]],
    [' over canvasCenter', [center]],
    [' over the canvasCenter to canvas gradient', fade],
    [' over a gridLine line on canvas', gridOver([opaqueCanvas])],
    [' over a gridLine line on canvasCenter', gridOver([center])],
    [' over a gridLine line on the canvasCenter to canvas gradient', gridOver(fade)],
  ];
  for (const [where, unders] of backdrops) {
    for (const under of unders) {
      const top = composite(get('surfaceTop'), under);
      const bottom = composite(get('surfaceBottom'), under);
      const solid = composite(get('surfaceSolid'), under);
      const onUnder: Array<[string, Color]> = [
        ['surfaceTop', top],
        ['surfaceBottom', bottom],
        ['surfaceSolid', solid],
        ['elevated', composite(get('elevated'), under)],
        ['elevated over surfaceSolid', composite(get('elevated'), solid)],
        ['elevated over surfaceTop', composite(get('elevated'), top)],
        ['elevated over surfaceBottom', composite(get('elevated'), bottom)],
        ['secondaryBar', composite(get('secondaryBar'), under)],
        ['dialog', composite(get('dialog'), under)],
      ];
      for (const t of BETWEEN_STOPS) {
        const card = composite(mixPremultiplied(get('surfaceTop'), get('surfaceBottom'), t), under);
        onUnder.push(['the surfaceTop to surfaceBottom gradient', card]);
        onUnder.push(['elevated over the surfaceTop to surfaceBottom gradient', composite(get('elevated'), card)]);
      }
      for (const [n, col] of onUnder) alsoChecked.push([`${n}${where}`, col]);
    }
  }
  for (const key of ['textPrimary', 'textMuted'] as const) {
    let low = Infinity;
    let where = '';
    for (const [n, col] of [...surfaces, ...alsoChecked]) {
      const r = textRatio(get(key), col);
      if (r < low) {
        low = r;
        where = n;
      }
    }
    lines.push(`  ${key} ${hexOf(get(key))}: lowest ${ratio(low)} (on ${where}); needs ${CONTRAST.minText.toFixed(1)}:1 everywhere.`);
  }
  const diskKeys = ['dialIdleCenter', 'dialIdleMid', 'dialIdleEdge'] as const;
  const disk = diskKeys.map((k) => drawn(k));
  // As the check measures it: each stop and the points between them (the disk is one gradient,
  // blended unpremultiplied) over the background (the canvas, the center glow and between them, a
  // grid line or not), alone, with each swatch's idle spotlight (accentGlow at the dial's idle paint
  // alpha) under it, and with that swatch's engaged spotlight and disk glow at full strength (the
  // start of their fade as the weight goes off).
  const spotlightAlpha = Math.trunc(Math.fround(Math.fround(DIAL.spotlightIdleAlpha) * 255));
  const engagedSpotlightAlpha = Math.trunc(
    Math.fround(Math.min(1, Math.max(0, Math.fround(Math.fround(DIAL.spotlightIdleAlpha) + Math.fround(DIAL.spotlightEngagedGain)))) * 255)
  );
  const diskGlowAlpha = Math.trunc(Math.fround(DIAL.diskGlowMaxAlpha));
  const atPaintAlpha = (glow: Color, paintAlpha: number): Color => {
    const a = Math.min(255, Math.max(0, Math.round((((glow >>> 24) & 0xff) * paintAlpha) / 255)));
    return ((a << 24) | (glow & 0xffffff)) >>> 0;
  };
  const gradientBackdrop = [center, ...fade, opaqueCanvas];
  const underDisk = [...gradientBackdrop, ...gridOver(gradientBackdrop)].flatMap((backdrop) => [
    backdrop,
    ...ACCENT_SWATCHES.flatMap(({ hex }) => {
      const glow = accentColors(isDark, hex).accentGlow;
      const engaged = composite(atPaintAlpha(glow, diskGlowAlpha), composite(atPaintAlpha(glow, engagedSpotlightAlpha), backdrop));
      return [composite(atPaintAlpha(glow, spotlightAlpha), backdrop), engaged];
    }),
  ]);
  const [diskCenter, diskMid, diskEdge] = diskKeys.map((k) => get(k));
  const diskColors = [
    diskCenter,
    ...BETWEEN_STOPS.map((t) => mixUnpremultiplied(diskCenter, diskMid, t)),
    diskMid,
    ...BETWEEN_STOPS.map((t) => mixUnpremultiplied(diskMid, diskEdge, t)),
    diskEdge,
  ];
  const onDisk = diskColors.flatMap((color) => underDisk.map((under) => composite(color, under)));
  const diskLow = Math.min(...onDisk.map((d) => textRatio(get('textPrimary'), d)));
  const unitLow = Math.min(...onDisk.map((d) => textRatio(withAlpha(get('textPrimary'), DIAL.unitLabelAlpha), d)));
  lines.push(
    `  Idle dial disk (center, mid, edge as drawn over canvas): ${disk.map(hexOf).join(', ')}; weight number lowest ${ratio(diskLow)}, unit label ${ratio(unitLow)}, at and between the stops, over canvas, canvasCenter or between them (a gridLine line or not), alone, over an accent's idle glow, or over its full glow as the weight goes off (both need ${CONTRAST.minText.toFixed(1)}:1).`
  );
  const unset = COLOR_KEYS.filter((k) => !own?.has(k));
  lines.push(unset.length === 0 ? '  Every color key is set.' : `  Left at Classic: ${unset.join(', ')}.`);
  const fixed = isDark ? FIXED.dark : FIXED.light;
  lines.push(
    `  Fixed, drawn over your surfaces: WEIGHT OFF pill ${fixed.dialPillIdleText} on ${fixed.dialPillIdleBg}, warning text ${fixed.warningText}, error text ${fixed.criticalText}, success text ${fixed.successText}, award gold ${fixed.awardGoldInk}; the accent is each lifter's own.`
  );
  return lines;
}

/** preview_theme's text for [text], or null when it isn't a JSON object at all. */
export function themePreviewText(text: string): string | null {
  const p = previewPackFromText(text);
  if (p === null) return null;
  const pack = asThemePack(p);
  const font = FONT_FAMILIES.find((f) => f.id === p.fontFamily)?.displayName ?? p.fontFamily;
  const corners = CORNERS.find((c) => c.id === p.corners)?.displayName ?? p.corners;
  const lines = [
    `"${p.name || '(no name)'}" (id ${p.id || '(none)'}, version ${p.version ?? '(none)'}${p.author ? `, by ${p.author}` : ''}). Font ${font}, ${corners}.`,
    '',
    ...variantPreview(text, true),
    '',
    ...variantPreview(text, false),
    '',
  ];
  const parsed = parseThemePack(text);
  if (parsed.ok) {
    lines.push('Checks: all pass; it can be saved.');
    if (parsed.warnings.length > 0) lines.push(`Warnings: ${parsed.warnings.join('; ')}.`);
  } else {
    // A draft that fails on a field first: its contrast problems too, from the lenient read.
    const problems = plainProblems(
      parsed.failures.length > 0 ? parsed.failures : [parsed.reason, ...validatorFailures(pack)]
    );
    lines.push(`Checks: it can't be saved yet (${problems.length} problem${problems.length === 1 ? '' : 's'}):`);
    for (const line of problems) lines.push(`- ${line}`);
  }
  lines.push(...ignoredNote(ignoredKeys(text)));
  return lines.join('\n');
}

// --- What a save stores ---------------------------------------------------------------------

interface SaveText {
  text: string;
  notes: string[];
  /** The library entry for the pack's id, if any (read before the save; the save checks again). */
  existing: ThemeRecord | null;
  live: number;
}

/**
 * The text save_theme stores for [text]: with the caller's name as author when the pack has none,
 * except when the library already holds exactly [text] at this version (then the plain text, so a
 * re-save of a Companion-made pack stays a no-op). validate_theme predicts from the same text.
 */
async function textToSave(library: ThemeLibrary, text: string, author: string): Promise<SaveText> {
  const rows = await libraryThemes(library);
  const parsed = parseThemePack(text);
  const existing = parsed.ok ? rows.find((r) => r.id === parsed.pack.id) ?? null : null;
  const live = rows.filter((r) => !r.deleted).length;
  const notes: string[] = [];
  if (parsed.ok && parsed.pack.author === '') {
    const storedAsIs =
      existing !== null &&
      !existing.deleted &&
      existing.version === parsed.pack.version &&
      existing.json !== null &&
      canonicalOf(existing.json) === canonicalOf(text);
    const filled = storedAsIs ? null : withAuthor(text, author);
    if (filled !== null) {
      notes.push(`"author" is empty, so it is recorded as "${author}".`);
      return { text: filled, notes, existing, live };
    }
    if (!storedAsIs) notes.push('"author" is empty and stays empty: adding one would take the pack over 64 KiB.');
  }
  return { text, notes, existing, live };
}

// --- Registration ----------------------------------------------------------------------------

/**
 * Registers the theme tools on [server]. [live]: the library broadcasts its changes to browsers and
 * Tonals (the HTTP server's instance); false for the stdio server's own instance.
 */
export function registerThemeTools(server: McpServer, register: RegisterTool, library: ThemeLibrary, live: boolean): void {
  const caller = () => authorForCaller(server.server.getClientVersion()?.name);
  const howToPick = live ? PICK_ON_TONAL : PICK_ON_TONAL_AT_NEXT_SYNC;

  register(
    server,
    'get_theme_guide',
    { title: 'Get Theme Guide', description: GET_THEME_GUIDE_DESCRIPTION, schema: z.object({}) },
    async () => ({ content: [{ type: 'text', text: themeGuide() }] })
  );

  register(
    server,
    'list_themes',
    { title: 'List Themes', description: LIST_THEMES_DESCRIPTION, schema: z.object({}) },
    async () => {
      const rows = await libraryThemes(library);
      const live = rows.filter((r) => !r.deleted);
      return json({
        builtIns: builtIns().map(({ id, name, version, author }) => ({ id, name, version, author, builtIn: true })),
        library: live.map((r) => {
          // As the Companion's list badges: the kiosk's own check, run again on the stored text.
          const parsed = parseThemePack(r.json ?? '');
          return {
            ...summary(r),
            ...(parsed.ok
              ? parsed.warnings.length > 0
                ? { warnings: parsed.warnings }
                : {}
              : { usable: false, problem: `Couldn't load: ${parsed.reason}` }),
          };
        }),
        deleted: rows.filter((r) => r.deleted).map((r) => ({ id: r.id, version: r.version, deletedAt: r.updatedAt })),
        maxThemes: LIBRARY.maxThemes,
        free: Math.max(0, LIBRARY.maxThemes - live.length),
        howToPick,
      });
    }
  );

  register(
    server,
    'get_theme',
    { title: 'Get Theme', description: GET_THEME_DESCRIPTION, schema: z.object({ id: ThemeId }) },
    async ({ id }) => {
      const builtIn = builtIns().find((b) => b.id === id);
      if (builtIn) {
        return json({
          id,
          name: builtIn.name,
          version: builtIn.version,
          author: builtIn.author,
          builtIn: true,
          note: 'Built-in: read-only. To start from it, use your own id, name and version 1.',
          json: builtIn.text,
        });
      }
      const r = await library.get(id);
      if (r.status !== 200) return failure({ error: notFoundMessage(id), code: 'not_found', hint: 'list_themes shows the ids.' });
      const rec = r.body.theme as ThemeRecord;
      if (rec.deleted) {
        return json({
          ...summary(rec),
          deleted: true,
          note: `Deleted. To add it again, save it with "version" above ${rec.version}.`,
        });
      }
      return json({ ...summary(rec), builtIn: false, json: rec.json });
    }
  );

  register(
    server,
    'validate_theme',
    { title: 'Validate Theme', description: VALIDATE_THEME_DESCRIPTION, schema: z.object({ theme: ThemeInput }) },
    async ({ theme }) => {
      const { text, notes } = themeTextOf(theme);
      const body = library.validate({ json: text }).body as {
        ok: boolean;
        error?: string;
        reasons: string[];
        warnings: string[];
        theme?: { id: string; version: number; name: string; author: string };
      };
      notes.push(...ignoredNote(ignoredKeys(text)));
      if (!body.ok) {
        const hint = errorHint(body.error ?? '');
        return json({
          ok: false,
          error: body.error,
          problems: plainProblems(body.reasons.length > 0 ? body.reasons : [body.error ?? '']),
          ...(hint ? { hint } : {}),
          reasons: body.reasons,
          warnings: body.warnings,
          notes,
          next: 'Fix every problem and call validate_theme again.',
        });
      }
      const t = body.theme!;
      // What a save would do now, with the text it would store (the library can change before the save).
      const save = await textToSave(library, text, caller());
      notes.push(...save.notes.map((n) => n.replace('so it is recorded as', 'so save_theme will record it as')));
      const { existing } = save;
      const decision = decidePut(existing, t.version, canonicalOf(save.text)!, save.live);
      const saveWould =
        decision.kind === 'conflict'
          ? { result: 'version_conflict', message: decision.message }
          : decision.kind === 'full'
            ? { result: 'library_full', message: LIBRARY_FULL }
            : { result: decision.kind === 'replace' && existing?.deleted ? 'restore' : decision.kind };
      return json({
        ok: true,
        theme: t,
        warnings: body.warnings,
        notes,
        saveWould,
        ...(existing ? { existing: { ...summary(existing), deleted: existing.deleted } } : {}),
        next:
          decision.kind === 'conflict'
            ? existing!.version >= MAX_VERSION
              ? 'This id is at the highest version there is: save it under a new id.'
              : existing!.deleted
                ? `It was deleted at version ${existing!.version}: raise "version" above that to add it back.`
                : `Raise "version" above ${existing!.version} if you mean to replace "${existing!.name}", or use a new id.`
            : decision.kind === 'full'
              ? 'The library is full: ask the user which theme to delete (delete_theme), then save.'
              : 'Call save_theme with the same JSON.',
      });
    }
  );

  register(
    server,
    'save_theme',
    { title: 'Save Theme', description: SAVE_THEME_DESCRIPTION, schema: z.object({ theme: ThemeInput }) },
    async ({ theme }) => {
      const source = themeTextOf(theme);
      const save = await textToSave(library, source.text, caller());
      const text = save.text;
      // The author note only on a save that went through: a refused save records nothing.
      const failureNotes = [...source.notes, ...ignoredNote(ignoredKeys(text))];
      const notes = [...source.notes, ...save.notes, ...ignoredNote(ignoredKeys(text))];
      const parsed = parseThemePack(text);
      const id = parsed.ok ? parsed.pack.id : packIdOf(text) ?? '';
      const r = await library.put(id, { json: text });
      const body = r.body as {
        theme?: ThemeRecord;
        changed?: boolean;
        warnings?: string[];
        error?: string;
        code?: string;
        reasons?: string[];
      };
      if ((r.status === 200 || r.status === 201) && body.theme) {
        const status =
          r.status === 201 ? 'created' : !body.changed ? 'unchanged' : save.existing?.deleted ? 'restored' : 'updated';
        return json({
          status,
          theme: summary(body.theme),
          warnings: body.warnings ?? [],
          notes,
          ...(status === 'unchanged' ? { note: 'The library already had exactly this theme at this version; nothing changed.' } : {}),
          howToPick,
        });
      }
      const error = body.error ?? `saving failed (${r.status})`;
      if (body.code === 'version_conflict') {
        const stored = await library.get(id);
        const rec = stored.status === 200 ? (stored.body.theme as ThemeRecord) : null;
        const next = rec && rec.version < MAX_VERSION ? rec.version + 1 : null;
        return failure({
          error,
          code: body.code,
          ...(rec ? { stored: { ...summary(rec), deleted: rec.deleted } } : {}),
          hint:
            rec === null
              ? 'The stored theme changed while saving; call list_themes and try again.'
              : next === null
              ? 'This id is at the highest version there is: save it under a new id.'
              : !rec.deleted
                ? `The library already has "${rec.name}" by ${rec.author || 'no author'} at version ${rec.version}. If you mean to replace it (and the user agreed when it isn't yours), set "version" to ${next} and save again; otherwise use a new id.`
                : `It was deleted at version ${rec.version}. To add it back, set "version" to ${next} and save again.`,
          notes: failureNotes,
        });
      }
      if (body.code === 'library_full') {
        return failure({
          error,
          code: body.code,
          hint: 'Ask the user which theme to delete (list_themes, then delete_theme), then save again.',
          notes: failureNotes,
        });
      }
      const reasons = body.reasons ?? [error];
      const hint = errorHint(error);
      return failure({
        error,
        code: body.code,
        problems: plainProblems(reasons),
        ...(hint ? { hint } : {}),
        reasons,
        notes: failureNotes,
        next: 'Nothing was saved. Fix the problems (validate_theme) and save again.',
      });
    }
  );

  register(
    server,
    'delete_theme',
    { title: 'Delete Theme', description: DELETE_THEME_DESCRIPTION, schema: z.object({ id: ThemeId }) },
    async ({ id }) => {
      const r = await library.delete(id);
      const body = r.body as { theme?: ThemeRecord; changed?: boolean; error?: string; code?: string };
      if (r.status === 200 && body.theme) {
        return json({
          status: body.changed ? 'deleted' : 'already deleted',
          id,
          version: body.theme.version,
          note: `Lifters who picked it see Classic until a theme with id "${id}" is saved again with "version" above ${body.theme.version}.`,
        });
      }
      return failure({
        error: body.error,
        code: body.code,
        ...(body.code === 'reserved' ? { hint: 'Built-in themes can\'t be deleted.' } : { hint: 'list_themes shows the ids.' }),
      });
    }
  );

  register(
    server,
    'preview_theme',
    { title: 'Preview Theme', description: PREVIEW_THEME_DESCRIPTION, schema: z.object({ theme: ThemeInput }) },
    async ({ theme }) => {
      const { text, notes } = themeTextOf(theme);
      const preview = themePreviewText(text);
      if (preview === null) {
        return failure({
          error: 'not a JSON object',
          hint: errorHint('not a JSON object'),
        });
      }
      return { content: [{ type: 'text', text: [...notes, preview].join('\n') }] };
    }
  );
}
