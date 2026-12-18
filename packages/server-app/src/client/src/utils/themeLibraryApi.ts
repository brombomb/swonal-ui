/**
 * The Companion's side of the household theme library (`/api/themes`, see the server's
 * routes/themeRoutes.ts). The same endpoints answer on the home server and on a kiosk's embedded
 * server; a kiosk in server-sync mode refuses PUT and DELETE with 409 `server_managed`.
 *
 * Everything here is plain functions over a fetch, so tests can run the page's flows (validate,
 * save, version conflict and bump, delete) against a mocked fetch without a browser.
 */
import { BUILT_IN_IDS, CORNERS, FONT_FAMILIES, MAX_AUTHOR_LENGTH, MAX_NAME_LENGTH } from '../../../server/themes/themePackConstants';

export type FetchLike = (input: string, init?: RequestInit) => Promise<Response>;

export interface ThemeRecord {
  id: string;
  version: number;
  name: string;
  author: string;
  updatedAt: string;
  deleted: boolean;
  revision: number;
  /** The pack file exactly as uploaded; null for a deleted theme. */
  json: string | null;
}

export interface ThemeLibraryListing {
  revision: number;
  maxThemes: number;
  themes: ThemeRecord[];
}

export interface ValidateResult {
  ok: boolean;
  /** One line; set when ok is false. */
  error?: string;
  /** Every reason (each failed contrast check) when ok is false. */
  reasons: string[];
  warnings: string[];
  theme?: { id: string; version: number; name: string; author: string };
  /** The request itself failed (network, server error): nothing was checked. */
  unreachable?: boolean;
}

export type SaveOutcome =
  | { kind: 'saved'; created: boolean; changed: boolean; theme: ThemeRecord; warnings: string[] }
  | { kind: 'conflict'; id: string; message: string; storedVersion: number | null; deleted: boolean }
  | { kind: 'full'; message: string }
  | { kind: 'server_managed'; message: string }
  | { kind: 'invalid'; code: string; message: string; reasons: string[] }
  | { kind: 'failed'; message: string };

export type DeleteOutcome =
  | { kind: 'deleted'; changed: boolean }
  | { kind: 'missing'; message: string }
  | { kind: 'server_managed'; message: string }
  | { kind: 'failed'; message: string };

interface ErrorBody {
  error?: string;
  code?: string;
  reasons?: string[];
  warnings?: string[];
}

// Always JSON: the kiosk's embedded server reads a body only when it's sent as application/json.
const JSON_HEADERS = { 'Content-Type': 'application/json' };
const TOO_LARGE = 'This text is too large to be a theme (a theme is at most 64 KiB).';
const themeUrl = (id: string) => `/api/themes/${encodeURIComponent(id)}`;

async function readJson<T>(resp: Response): Promise<T | null> {
  try {
    return (await resp.json()) as T;
  } catch {
    return null;
  }
}

function networkMessage(err: unknown): string {
  const detail = err instanceof Error && err.message ? ` (${err.message})` : '';
  return `Couldn't reach the server${detail}. Check the connection and try again.`;
}

/** The library: every theme, deleted ones (tombstones) included. Throws with a readable message. */
export async function listThemes(fetchImpl: FetchLike = fetch): Promise<ThemeLibraryListing> {
  let resp: Response;
  try {
    resp = await fetchImpl('/api/themes', { cache: 'no-store' });
  } catch (err) {
    throw new Error(networkMessage(err));
  }
  if (resp.status === 404) {
    throw new Error('This server has no theme library yet. Update it to a version with themes.');
  }
  const body = await readJson<ThemeLibraryListing>(resp);
  if (!resp.ok || !body || !Array.isArray(body.themes)) {
    throw new Error(`Couldn't load the theme library (HTTP ${resp.status}).`);
  }
  return body;
}

/** Checks [text] with the server's validator (the kiosk's codec on a kiosk); stores nothing. */
export async function validateThemeText(text: string, fetchImpl: FetchLike = fetch): Promise<ValidateResult> {
  let resp: Response;
  try {
    resp = await fetchImpl('/api/themes/validate', {
      method: 'POST',
      headers: JSON_HEADERS,
      body: JSON.stringify({ json: text }),
    });
  } catch (err) {
    return { ok: false, error: networkMessage(err), reasons: [], warnings: [], unreachable: true };
  }
  const body = await readJson<ValidateResult & ErrorBody>(resp);
  if (resp.status === 200 && body && typeof body.ok === 'boolean') {
    return {
      ok: body.ok,
      error: body.error,
      reasons: Array.isArray(body.reasons) ? body.reasons : [],
      warnings: Array.isArray(body.warnings) ? body.warnings : [],
      theme: body.theme,
    };
  }
  const error =
    resp.status === 404
      ? 'This server has no theme library yet. Update it to a version with themes.'
      : resp.status === 413
        ? TOO_LARGE
        : body?.error ?? `The check didn't run (HTTP ${resp.status}).`;
  return { ok: false, error, reasons: [], warnings: [], unreachable: true };
}

/** The top-level "id" of a pack text, or null when the text isn't a JSON object with a string id. */
export function packIdOf(text: string): string | null {
  try {
    const value: unknown = JSON.parse(text);
    if (value && typeof value === 'object' && !Array.isArray(value)) {
      const id = (value as Record<string, unknown>).id;
      return typeof id === 'string' && id.length > 0 ? id : null;
    }
  } catch {
    // not JSON
  }
  return null;
}

/** The version the library holds for [id] (a tombstone's too), for "Save as version N+1". */
async function storedVersion(id: string, message: string, fetchImpl: FetchLike): Promise<{ version: number | null; deleted: boolean }> {
  try {
    const resp = await fetchImpl(themeUrl(id), { cache: 'no-store' });
    if (resp.ok) {
      const body = await readJson<{ theme?: ThemeRecord }>(resp);
      if (body?.theme && Number.isInteger(body.theme.version)) {
        return { version: body.theme.version, deleted: Boolean(body.theme.deleted) };
      }
    }
  } catch {
    // fall back to the message
  }
  const m = /at version (\d+)/.exec(message);
  return { version: m ? Number(m[1]) : null, deleted: /was deleted/.test(message) };
}

/** Stores [text] under its own id (`PUT /api/themes/:id` with the text as is). */
export async function saveThemeText(text: string, fetchImpl: FetchLike = fetch): Promise<SaveOutcome> {
  const id = packIdOf(text);
  if (id === null) {
    return { kind: 'invalid', code: 'invalid', message: 'The theme needs an "id" before it can be saved.', reasons: [] };
  }
  let resp: Response;
  try {
    resp = await fetchImpl(themeUrl(id), { method: 'PUT', headers: JSON_HEADERS, body: JSON.stringify({ json: text }) });
  } catch (err) {
    return { kind: 'failed', message: networkMessage(err) };
  }
  const body = await readJson<{ theme?: ThemeRecord; changed?: boolean; warnings?: string[] } & ErrorBody>(resp);
  if ((resp.status === 200 || resp.status === 201) && body?.theme) {
    return {
      kind: 'saved',
      created: resp.status === 201,
      changed: body.changed !== false,
      theme: body.theme,
      warnings: Array.isArray(body.warnings) ? body.warnings : [],
    };
  }
  const message = body?.error ?? `Saving failed (HTTP ${resp.status}).`;
  if (resp.status === 409 && body?.code === 'version_conflict') {
    const stored = await storedVersion(id, message, fetchImpl);
    return { kind: 'conflict', id, message, storedVersion: stored.version, deleted: stored.deleted };
  }
  if (resp.status === 409 && body?.code === 'library_full') return { kind: 'full', message };
  if (resp.status === 409 && body?.code === 'server_managed') return { kind: 'server_managed', message };
  // 400 for the pack itself; any other 4xx the server reports as bad_request (a 415, say) is the request's.
  if (body?.code && (resp.status === 400 || (resp.status > 400 && resp.status < 500 && body.code === 'bad_request'))) {
    return { kind: 'invalid', code: body.code, message, reasons: Array.isArray(body.reasons) ? body.reasons : [message] };
  }
  if (resp.status === 404) return { kind: 'failed', message: 'This server has no theme library yet. Update it to a version with themes.' };
  if (resp.status === 413) return { kind: 'failed', message: TOO_LARGE };
  return { kind: 'failed', message };
}

/** Deletes a library theme (it leaves a tombstone: re-adding it takes a higher version). */
export async function deleteTheme(id: string, fetchImpl: FetchLike = fetch): Promise<DeleteOutcome> {
  let resp: Response;
  try {
    resp = await fetchImpl(themeUrl(id), { method: 'DELETE' });
  } catch (err) {
    return { kind: 'failed', message: networkMessage(err) };
  }
  const body = await readJson<{ changed?: boolean } & ErrorBody>(resp);
  if (resp.status === 200) return { kind: 'deleted', changed: body?.changed !== false };
  const message = body?.error ?? `Deleting failed (HTTP ${resp.status}).`;
  if (resp.status === 404) return { kind: 'missing', message };
  if (resp.status === 409 && body?.code === 'server_managed') return { kind: 'server_managed', message };
  return { kind: 'failed', message };
}

// --- Editing the text ------------------------------------------------------------------------

/** The highest version a pack can have (the kiosk reads it as a Kotlin Int). */
export const MAX_VERSION = 2147483647;

/**
 * [text] with the top-level [key]'s number replaced by [value], everything else (formatting, key
 * order, other keys called the same inside nested objects) left as it was; null when the text has no
 * top-level number under that key. With the key more than once at the top level it edits the last
 * one, the one the codec reads (duplicate keys: last wins).
 */
export function setTopLevelNumber(text: string, key: string, value: number): string | null {
  let depth = 0;
  let i = 0;
  const n = text.length;
  const skipWs = (from: number) => {
    let j = from;
    while (j < n && /\s/.test(text[j])) j++;
    return j;
  };
  let last: { start: number; end: number } | null = null;
  while (i < n) {
    const ch = text[i];
    if (ch === '"') {
      const start = i;
      i++;
      while (i < n && text[i] !== '"') i += text[i] === '\\' ? 2 : 1;
      const end = i; // the closing quote
      i++;
      if (depth !== 1) continue;
      const colon = skipWs(i);
      if (text[colon] !== ':') continue;
      let name: string;
      try {
        name = JSON.parse(text.slice(start, end + 1)) as string;
      } catch {
        continue;
      }
      if (name !== key) continue;
      const valueStart = skipWs(colon + 1);
      const m = /^-?\d+(?:\.\d+)?(?:[eE][+-]?\d+)?/.exec(text.slice(valueStart));
      // The last occurrence wins; one that isn't a number leaves nothing to edit in place.
      last = m ? { start: valueStart, end: valueStart + m[0].length } : null;
      i = colon + 1;
      continue;
    }
    if (ch === '{' || ch === '[') depth++;
    else if (ch === '}' || ch === ']') depth--;
    i++;
  }
  return last ? text.slice(0, last.start) + String(value) + text.slice(last.end) : null;
}

/**
 * [text] with its "version" set to [version], keeping the author's formatting when it can. Throws a
 * RangeError above [MAX_VERSION]: such a theme can only be saved under a new id.
 */
export function bumpVersionText(text: string, version: number): string {
  if (!Number.isInteger(version) || version < 1 || version > MAX_VERSION) {
    throw new RangeError(`version can't go above ${MAX_VERSION}: save it under a new id instead`);
  }
  const edited = setTopLevelNumber(text, 'version', version);
  if (edited !== null) return edited;
  const value = JSON.parse(text) as Record<string, unknown>;
  value.version = version;
  return JSON.stringify(value, null, 4);
}

/** The version "Save as version N+1" offers after a conflict, or null when the stored one is the maximum. */
export function nextVersion(stored: number | null): number | null {
  if (stored === null || !Number.isInteger(stored)) return null;
  return stored < MAX_VERSION ? Math.max(1, stored + 1) : null;
}

const ID_PATTERN = /^[a-z0-9][a-z0-9-]{0,39}$/;

/**
 * A theme id made from a [name] the person typed: lowercase letters and digits joined by "-", at most 40
 * characters, not a built-in's and not in [takenIds] (a "-2", "-3"… is added when it is). "my-theme" when the
 * name has no letters or digits.
 */
export function idFromName(name: string, takenIds: Iterable<string>): string {
  const taken = new Set<string>([...BUILT_IN_IDS, ...takenIds]);
  const slug =
    name
      .normalize('NFKD')
      .replace(/[\u0300-\u036f]/g, '')
      .toLowerCase()
      .replace(/[^a-z0-9]+/g, '-')
      .replace(/^-+|-+$/g, '')
      .slice(0, 40)
      .replace(/-+$/g, '') || 'my-theme';
  if (!taken.has(slug)) return slug;
  for (let n = 2; ; n++) {
    const suffix = `-${n}`;
    const id = slug.slice(0, 40 - suffix.length).replace(/-+$/g, '') + suffix;
    if (!taken.has(id)) return id;
  }
}

/**
 * [s] cut to at most [max] UTF-16 units (the codec counts lengths in units), without leaving half an
 * emoji: a high surrogate left at the end is dropped too, since the codec rejects a lone surrogate.
 */
export function truncateUnits(s: string, max: number): string {
  const cut = s.slice(0, max);
  const last = cut.charCodeAt(cut.length - 1);
  return last >= 0xd800 && last <= 0xdbff ? cut.slice(0, -1) : cut;
}

/** The name a duplicate of [source] starts with: its name plus " copy", within the length limit. */
export function defaultCopyName(sourceName: string): string {
  const baseName = sourceName.trim() || 'Theme';
  return `${truncateUnits(baseName, MAX_NAME_LENGTH - ' copy'.length).trim()} copy`;
}

/**
 * A copy of the pack [text] to start a new theme from, version 1; colors, font and corners kept. With
 * [options].name (what the person typed when duplicating) the copy takes that name, an id made from it
 * ([idFromName]) and [options].author; without it, the source's id and name with "copy" and no author. The
 * id is never a built-in's or one in [takenIds].
 */
export function duplicateAsNew(
  text: string,
  takenIds: Iterable<string>,
  options?: { name?: string; author?: string }
): string {
  const source = JSON.parse(text) as Record<string, unknown>;
  if (!source || typeof source !== 'object' || Array.isArray(source)) throw new Error('not a JSON object');
  const takenList = [...takenIds];
  const taken = new Set<string>([...BUILT_IN_IDS, ...takenList]);
  const sourceName = typeof source.name === 'string' ? source.name : '';
  const chosenName = options?.name ? truncateUnits(options.name.trim(), MAX_NAME_LENGTH).trim() : '';
  let id = '';
  let name: string;
  if (chosenName) {
    name = chosenName;
    id = idFromName(chosenName, takenList);
  } else {
    const baseId = typeof source.id === 'string' && ID_PATTERN.test(source.id) ? source.id : 'my-theme';
    for (let n = 1; ; n++) {
      const suffix = n === 1 ? '-copy' : `-copy-${n}`;
      id = baseId.slice(0, 40 - suffix.length) + suffix;
      if (!taken.has(id)) break;
    }
    name = defaultCopyName(sourceName);
  }
  const author = options?.author ? truncateUnits(options.author.trim(), MAX_AUTHOR_LENGTH).trim() : '';
  const { id: _id, name: _name, version: _version, author: _author, format, schemaVersion, ...rest } = source;
  const copy = { format: format ?? 'swonal-theme', schemaVersion: schemaVersion ?? 1, id, name, version: 1, author, ...rest };
  return JSON.stringify(copy, null, 4);
}

/**
 * The JSON inside a Markdown code fence (as AI chats reply), or null when there's nothing to take
 * out: the text is already JSON, or it doesn't hold exactly one fenced block. Chatter around a single
 * block ("Here you go: ```json ... ``` Enjoy!") is dropped with the fence.
 */
export function stripCodeFence(text: string): string | null {
  try {
    JSON.parse(text);
    return null;
  } catch {
    // not JSON as it is
  }
  const blocks = [...text.matchAll(/(?:^|\n)[^\S\n]*```[A-Za-z0-9_-]*[^\S\n]*\n([\s\S]*?)\n[^\S\n]*```/g)];
  return blocks.length === 1 ? blocks[0][1] : null;
}

/** The AI prompt as copied: the source file without its HTML comments (the GENERATED markers too). */
export function promptForCopy(source: string): string {
  return source
    .replace(/<!--[\s\S]*?-->/g, '')
    .replace(/\n{3,}/g, '\n\n')
    .trim() + '\n';
}

/** A download file name for a theme id. */
export function themeFileName(id: string): string {
  return ID_PATTERN.test(id) ? `${id}.json` : 'theme.json';
}

export function fontLabel(id: string): string {
  return FONT_FAMILIES.find((f) => f.id === id)?.displayName ?? 'Inter';
}

export function cornersLabel(id: string): string {
  return CORNERS.find((c) => c.id === id)?.displayName ?? 'Standard corners';
}

// --- Messages in plain language --------------------------------------------------------------

const SURFACES: Record<string, string> = {
  canvas: 'the background (canvas)',
  'canvas center': 'the background glow (canvasCenter)',
  'grid line on canvas': 'a line of the background grid (gridLine over canvas)',
  'grid line on canvas center': 'a line of the background grid over its glow (gridLine over canvasCenter)',
  'grid line on canvas between center and edge':
    'a line of the background grid where the glow fades out (gridLine over the canvasCenter to canvas gradient)',
  'surface top': 'the top of cards (surfaceTop)',
  'surface bottom': 'the bottom of cards (surfaceBottom)',
  'surface solid': 'solid panels (surfaceSolid)',
  elevated: 'raised buttons (elevated)',
  'elevated on a card': 'raised buttons on a panel (elevated over surfaceSolid)',
  'elevated on a card top': 'raised buttons on the top of cards (elevated over surfaceTop)',
  'elevated on a card bottom': 'raised buttons on the bottom of cards (elevated over surfaceBottom)',
  'secondary bar': 'secondary bars (secondaryBar)',
  dialog: 'dialogs (dialog)',
  'a dialog': 'dialogs (dialog)',
  'surface top over the canvas center': 'the top of cards over the background glow (surfaceTop over canvasCenter)',
  'surface bottom over the canvas center': 'the bottom of cards over the background glow (surfaceBottom over canvasCenter)',
  'surface solid over the canvas center': 'solid panels over the background glow (surfaceSolid over canvasCenter)',
  'elevated over the canvas center': 'raised buttons over the background glow (elevated over canvasCenter)',
  'elevated on a card over the canvas center':
    'raised buttons on a panel over the background glow (elevated over surfaceSolid over canvasCenter)',
  'elevated on a card top over the canvas center':
    'raised buttons on the top of cards over the background glow (elevated over surfaceTop over canvasCenter)',
  'elevated on a card bottom over the canvas center':
    'raised buttons on the bottom of cards over the background glow (elevated over surfaceBottom over canvasCenter)',
  'secondary bar over the canvas center': 'secondary bars over the background glow (secondaryBar over canvasCenter)',
  'dialog over the canvas center': 'dialogs over the background glow (dialog over canvasCenter)',
  // The check also measures each gradient between its ends: the background between its glow and its
  // edge, the card between its top and bottom, the dial's disks between their stops. Everything
  // see-through over the background is also measured with a line of its gridLine grid under it.
  'canvas between center and edge': 'the background where its glow fades out (between canvasCenter and canvas)',
  'surface between top and bottom': 'the middle of cards (between surfaceTop and surfaceBottom)',
  'elevated on a card between top and bottom':
    'raised buttons on the middle of cards (elevated over the surfaceTop to surfaceBottom gradient)',
  'surface between top and bottom over the canvas center':
    'the middle of cards over the background glow (between surfaceTop and surfaceBottom, over canvasCenter)',
  'elevated on a card between top and bottom over the canvas center':
    'raised buttons on the middle of cards over the background glow (elevated over the card gradient over canvasCenter)',
  'surface top over the canvas between center and edge':
    'the top of cards where the background glow fades out (surfaceTop over the canvasCenter to canvas gradient)',
  'surface bottom over the canvas between center and edge':
    'the bottom of cards where the background glow fades out (surfaceBottom over the canvasCenter to canvas gradient)',
  'surface solid over the canvas between center and edge':
    'solid panels where the background glow fades out (surfaceSolid over the canvasCenter to canvas gradient)',
  'elevated over the canvas between center and edge':
    'raised buttons where the background glow fades out (elevated over the canvasCenter to canvas gradient)',
  'elevated on a card over the canvas between center and edge':
    'raised buttons on a panel where the background glow fades out (elevated over surfaceSolid over the canvasCenter to canvas gradient)',
  'elevated on a card top over the canvas between center and edge':
    'raised buttons on the top of cards where the background glow fades out (elevated over surfaceTop over the canvasCenter to canvas gradient)',
  'elevated on a card bottom over the canvas between center and edge':
    'raised buttons on the bottom of cards where the background glow fades out (elevated over surfaceBottom over the canvasCenter to canvas gradient)',
  'secondary bar over the canvas between center and edge':
    'secondary bars where the background glow fades out (secondaryBar over the canvasCenter to canvas gradient)',
  'dialog over the canvas between center and edge':
    'dialogs where the background glow fades out (dialog over the canvasCenter to canvas gradient)',
  'surface between top and bottom over the canvas between center and edge':
    'the middle of cards where the background glow fades out (the card gradient over the canvasCenter to canvas gradient)',
  'elevated on a card between top and bottom over the canvas between center and edge':
    'raised buttons on the middle of cards where the background glow fades out (elevated over the card gradient over the canvasCenter to canvas gradient)',
  'the idle disk center':
    "the idle dial's center (dialIdleCenter over the background (canvas, canvasCenter and between them, and the gridLine grid on it), with and without each accent's faint glow behind it, and with its full glow fading out as the weight goes off)",
  'the idle disk mid':
    "the idle dial's middle (dialIdleMid over the background (canvas, canvasCenter and between them, and the gridLine grid on it), with and without each accent's faint glow behind it, and with its full glow fading out as the weight goes off)",
  'the idle disk edge':
    "the idle dial's edge (dialIdleEdge over the background (canvas, canvasCenter and between them, and the gridLine grid on it), with and without each accent's faint glow behind it, and with its full glow fading out as the weight goes off)",
  'the idle disk between center and mid':
    "the idle dial between its center and middle (dialIdleCenter blending into dialIdleMid, over the background (canvas, canvasCenter and between them, and the gridLine grid on it), with and without each accent's faint glow behind it, and with its full glow fading out as the weight goes off)",
  'the idle disk between mid and edge':
    "the idle dial between its middle and edge (dialIdleMid blending into dialIdleEdge, over the background (canvas, canvasCenter and between them, and the gridLine grid on it), with and without each accent's faint glow behind it, and with its full glow fading out as the weight goes off)",
  'the engaged disk':
    'the accent-tinted dial before its glow comes up (the accent tint blending into surfaceSolid, over the background: canvas, canvasCenter and between them, and the gridLine grid on it)',
  'the engaged disk center':
    "the accent-tinted dial's center (accent tint over the background (canvas, canvasCenter and between them, and the gridLine grid on it), with and without the accent's glow behind it)",
  'the engaged disk edge':
    "the accent-tinted dial's edge (surfaceSolid over the background (canvas, canvasCenter and between them, and the gridLine grid on it), with and without the accent's glow behind it)",
  'the engaged disk between center and edge':
    "the accent-tinted dial between its center and edge (the accent tint blending into surfaceSolid, over the background (canvas, canvasCenter and between them, and the gridLine grid on it), with and without the accent's glow behind it)",
  'a selected chip': 'a selected chip (accent tint over surfaceSolid)',
  'a selected chip on surface top': 'a selected chip on the top of cards (accent tint over surfaceTop)',
  'a selected chip on surface bottom': 'a selected chip on the bottom of cards (accent tint over surfaceBottom)',
  'a selected chip on surface top over the canvas center':
    'a selected chip on the top of cards over the background glow (accent tint over surfaceTop over canvasCenter)',
  'a selected chip on surface bottom over the canvas center':
    'a selected chip on the bottom of cards over the background glow (accent tint over surfaceBottom over canvasCenter)',
  'a selected chip on surface solid over the canvas center':
    'a selected chip on a panel over the background glow (accent tint over surfaceSolid over canvasCenter)',
  'a selected chip on surface between top and bottom':
    'a selected chip on the middle of cards (accent tint over the surfaceTop to surfaceBottom gradient)',
  'a selected chip on surface between top and bottom over the canvas center':
    'a selected chip on the middle of cards over the background glow (accent tint over the card gradient over canvasCenter)',
  'a selected chip on surface top over the canvas between center and edge':
    'a selected chip on the top of cards where the background glow fades out (accent tint over surfaceTop over the canvasCenter to canvas gradient)',
  'a selected chip on surface bottom over the canvas between center and edge':
    'a selected chip on the bottom of cards where the background glow fades out (accent tint over surfaceBottom over the canvasCenter to canvas gradient)',
  'a selected chip on surface solid over the canvas between center and edge':
    'a selected chip on a panel where the background glow fades out (accent tint over surfaceSolid over the canvasCenter to canvas gradient)',
  'a selected chip on surface between top and bottom over the canvas between center and edge':
    'a selected chip on the middle of cards where the background glow fades out (accent tint over the card gradient over the canvasCenter to canvas gradient)',
};

const SUBJECTS: Array<[string, string]> = [
  ['textPrimary', 'Main text (textPrimary)'],
  ['textMuted', 'Secondary text (textMuted)'],
  ['dial weight', "The dial's weight number (textPrimary)"],
  ['dial unit label', "The dial's unit label (textPrimary at 80%)"],
  ['WEIGHT OFF pill label', 'The fixed WEIGHT OFF pill'],
  ['WEIGHT ON pill label', 'The WEIGHT ON pill label'],
  ['WEIGHT ON pill label across its pulse', 'The WEIGHT ON pill label as it pulses'],
  ['motor status pill', 'The fixed amber motor-status pill'],
  ['warning text', 'The fixed amber warning text'],
  ['critical text', 'The fixed red error text'],
  ['success text', 'The fixed green success text'],
  ['award gold', 'The fixed award gold'],
  ['accent ink', 'Accent-colored text'],
  ['idle tick ring', "The dial's tick ring (textMuted at 34%)"],
];

/**
 * Whether the plain-language mapping knows both halves of a validator check name (`<subject> on
 * <surface>`), so its sentence has no raw validator wording left.
 */
export function isKnownCheck(what: string): boolean {
  const m = /^(.*?) on (.*)$/.exec(what);
  return m !== null && SUBJECTS.some(([k]) => k === m[1]) && m[2] in SURFACES;
}

function plainWhat(what: string): string {
  const m = /^(.*?) on (.*)$/.exec(what);
  if (!m) return what;
  const subject = SUBJECTS.find(([k]) => k === m[1])?.[1] ?? m[1];
  const surface = SURFACES[m[2]] ?? m[2];
  return `${subject} on ${surface}`;
}

export interface ReadableFailure {
  /** The plain-language sentence. */
  text: string;
  /** The validator's own lines it stands for. */
  lines: string[];
}

const RATIO_LINE = /^(dark|light)(?:, (.+?))?: (.+) is ([\d.]+):1, needs ([\d.]+):1$/;

/**
 * The validator's reasons as plain sentences. A contrast check that fails with several accent
 * swatches is one sentence listing each swatch and its ratio; anything not recognised is kept as is.
 */
export function readableFailures(lines: string[]): ReadableFailure[] {
  const out: ReadableFailure[] = [];
  const grouped = new Map<string, { mode: string; what: string; needs: string; items: Array<{ accent: string | null; ratio: string; line: string }> }>();
  for (const line of lines) {
    const m = RATIO_LINE.exec(line);
    if (m) {
      const [, mode, accent, what, ratioText, needs] = m;
      const key = `${mode}|${what}|${needs}`;
      let g = grouped.get(key);
      if (!g) {
        g = { mode, what, needs, items: [] };
        grouped.set(key, g);
        out.push({ text: key, lines: [] }); // placeholder, keeps the order
      }
      g.items.push({ accent: accent ?? null, ratio: ratioText, line });
      continue;
    }
    const opaque = /^(dark|light): canvas must be opaque$/.exec(line);
    if (opaque) {
      out.push({ text: `${cap(opaque[1])} mode: the background (canvas) must be fully opaque: use #RRGGBB, or an alpha of FF.`, lines: [line] });
      continue;
    }
    const tone = /^(dark|light): canvas is too (light|dark) for a (?:dark|light) variant$/.exec(line);
    if (tone) {
      const fix = tone[2] === 'light' ? 'darker' : 'lighter';
      out.push({ text: `${cap(tone[1])} mode: the background (canvas) is too ${tone[2]} for ${tone[1]} mode; make it ${fix}.`, lines: [line] });
      continue;
    }
    out.push({ text: line, lines: [line] });
  }
  return out.map((entry) => {
    const g = grouped.get(entry.text);
    if (!g || entry.lines.length > 0) return entry;
    const subject = plainWhat(g.what);
    const withAccent = g.items.filter((i) => i.accent !== null);
    if (withAccent.length === 0) {
      return {
        text: `${cap(g.mode)} mode: ${lowerFirst(subject)} is ${g.items[0].ratio}:1; it needs at least ${g.needs}:1.`,
        lines: g.items.map((i) => i.line),
      };
    }
    const accents = withAccent.map((i) => `${i.accent} (${i.ratio}:1)`).join(', ');
    return {
      text: `${cap(g.mode)} mode: ${lowerFirst(subject)} needs at least ${g.needs}:1, and is lower with ${withAccent.length === 1 ? 'the accent' : 'the accents'} ${accents}.`,
      lines: g.items.map((i) => i.line),
    };
  });
}

function cap(s: string): string {
  return s.charAt(0).toUpperCase() + s.slice(1);
}

function lowerFirst(s: string): string {
  // Keep names like "WEIGHT OFF" as they are.
  return /^[A-Z][a-z]/.test(s) ? s.charAt(0).toLowerCase() + s.slice(1) : s;
}

/** A hint for the validator's one-line error (the first reason), in plain language. */
export function errorHint(error: string): string | null {
  if (error === 'not a JSON object') {
    return 'This isn\'t valid JSON yet. Paste only from the first { to the last }, without comments, trailing commas or "smart" quotes.';
  }
  if (error === 'larger than 64 KiB') return 'A theme is a few KB; this text has something else in it.';
  if (/lone surrogate/.test(error)) return 'A character is broken (half of an emoji written as a \\u escape). Retype the name or author.';
  if (/^id ".*" belongs to a built-in pack$/.test(error)) return 'Built-in ids are taken: change "id" to a name of your own.';
  if (/^id must be/.test(error)) return 'Use lowercase letters, digits and dashes, like "forest-night".';
  if (/^(dark|light)\.\w+ must be a #RRGGBB or #AARRGGBB color$/.test(error)) {
    return 'Colors are "#RRGGBB", or "#AARRGGBB" with the alpha first ("#80FFFFFF" is white at 50%).';
  }
  if (error === 'dark is required') return 'Add a "dark": { ... } object; it can be {} to keep the default dark colors.';
  if (/^contrast check failed/.test(error)) return 'Some colors are too close together to read. Each failed check is listed below.';
  return null;
}

/** What the page says for an outcome that isn't a plain success. */
export function saveOutcomeMessage(outcome: Exclude<SaveOutcome, { kind: 'saved' }>): string {
  switch (outcome.kind) {
    case 'conflict':
      // At the maximum version (deleted or not) only a new id works; with the version unknown there's no button.
      if (outcome.storedVersion !== null && nextVersion(outcome.storedVersion) === null) {
        return `The library already has "${outcome.id}" at the highest version there is (${MAX_VERSION}). Change its id to save it as a new theme.`;
      }
      if (outcome.deleted) {
        return outcome.storedVersion === null
          ? 'This theme was deleted. To add it back, save it with a higher version.'
          : `This theme was deleted at version ${outcome.storedVersion}. To add it back, save it with a higher version.`;
      }
      return outcome.storedVersion === null
        ? 'This theme is already in the library. To replace it with your changes, raise its version; to keep both instead, give this one a new id.'
        : `This theme is already saved at version ${outcome.storedVersion}. To replace it with your changes, save it as version ${nextVersion(outcome.storedVersion)} (the button below). To keep both instead, give this one a new id.`;
    case 'full':
      return 'The theme library is full. Delete a theme you don\'t use, then save again.';
    case 'server_managed':
      return 'This Tonal gets its themes from your home server, so they can\'t be changed here. Open the Companion on your home server (its Settings → Profiles → Themes) and make the change there.';
    case 'invalid':
      return outcome.message;
    case 'failed':
      return outcome.message;
  }
}
