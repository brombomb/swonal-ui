/**
 * The household theme library: theme pack files stored here and synced one way to every kiosk
 * (`GET /api/themes`). The rules, messages and response shapes are the same as the kiosk's
 * `ThemeLibrary.kt` (its embedded server answers the same endpoints in standalone mode), and the
 * shared contract cases in `packages/theme-packs/contract/` run against both.
 *
 * - PUT a new id: stored (201). Same id and a higher version: replaces it (200). Same id, same
 *   version and the same content in canonical JSON: no change (200, changed false). Same or lower
 *   version with other content: 409 asking to raise `version`.
 * - DELETE leaves a tombstone that keeps the id and version, so an older copy can't bring the theme
 *   back; a PUT with a higher version does. Tombstones beyond LIBRARY.maxTombstones are forgotten,
 *   oldest first.
 * - Built-in ids are reserved (400); at most LIBRARY.maxThemes live themes (409); each pack is
 *   checked by the codec port (64 KiB cap, format, contrast) before it's stored (400).
 *
 * The stored text is the uploaded text as is (the kiosk re-validates it with its own codec); the
 * canonical form is only for comparing.
 */
import { HouseholdTheme, PrismaClient } from '@prisma/client';
import { canonicalJson, parseStrictJson } from './strictJson';
import { BUILT_IN_ID_SET, LIBRARY } from './themePackConstants';
import { parseThemePack, rejectionReasons } from './themePackCodec';

export const BODY_ERROR = 'body must be a JSON object with the theme pack\'s JSON text in "json"';
export const LIBRARY_FULL = `the theme library is full (${LIBRARY.maxThemes} themes): delete one first`;
export const reservedMessage = (id: string) => `id "${id}" belongs to a built-in pack`;
export const idMismatchMessage = (packId: string, urlId: string) =>
  `the pack's id "${packId}" doesn't match the address's "${urlId}"`;
export const notFoundMessage = (id: string) => `no theme "${id}" in the library`;
export const conflictMessage = (id: string, stored: number) =>
  `theme "${id}" is already at version ${stored}: raise "version" above ${stored} to replace it`;
export const deletedConflictMessage = (id: string, stored: number) =>
  `theme "${id}" was deleted at version ${stored}: raise "version" above ${stored} to add it again`;

export interface ThemeRecord {
  id: string;
  version: number;
  name: string;
  author: string;
  updatedAt: string;
  deleted: boolean;
  revision: number;
  /** The pack file's text; null for a deleted theme. */
  json: string | null;
}

export interface ThemeApiResponse {
  status: number;
  body: Record<string, unknown>;
}

export type PutDecision =
  | { kind: 'create' }
  | { kind: 'replace' }
  | { kind: 'unchanged' }
  | { kind: 'conflict'; message: string }
  | { kind: 'full' };

/** [json] in canonical form, or null when it isn't strict JSON. */
export function canonicalOf(json: string): string | null {
  const value = parseStrictJson(json);
  return value === null ? null : canonicalJson(value);
}

/** What a PUT of [version] with [canonical] content does, given the stored entry and the live count. */
export function decidePut(
  existing: Pick<ThemeRecord, 'id' | 'version' | 'deleted' | 'json'> | null,
  version: number,
  canonical: string,
  liveCount: number
): PutDecision {
  if (existing === null) return liveCount >= LIBRARY.maxThemes ? { kind: 'full' } : { kind: 'create' };
  if (existing.deleted) {
    if (version <= existing.version) return { kind: 'conflict', message: deletedConflictMessage(existing.id, existing.version) };
    return liveCount >= LIBRARY.maxThemes ? { kind: 'full' } : { kind: 'replace' };
  }
  if (version > existing.version) return { kind: 'replace' };
  if (version === existing.version && existing.json !== null && canonicalOf(existing.json) === canonical) {
    return { kind: 'unchanged' };
  }
  return { kind: 'conflict', message: conflictMessage(existing.id, existing.version) };
}

export function toRecord(row: HouseholdTheme): ThemeRecord {
  return {
    id: row.id,
    version: row.version,
    name: row.name,
    author: row.author,
    updatedAt: row.updatedAt.toISOString(),
    deleted: row.deleted,
    revision: row.revision,
    json: row.deleted ? null : row.json,
  };
}

export function errorResponse(status: number, code: string, message: string, reasons: string[] = [message]): ThemeApiResponse {
  return { status, body: { error: message, code, reasons, warnings: [] } };
}

/** The `json` text of a `{"json": "..."}` body, or null for any other body. */
export function bodyJson(body: unknown): string | null {
  if (typeof body !== 'object' || body === null || Array.isArray(body)) return null;
  const json = (body as { json?: unknown }).json;
  return typeof json === 'string' ? json : null;
}

type Tx = Omit<PrismaClient, '$connect' | '$disconnect' | '$on' | '$transaction' | '$use' | '$extends'>;

async function libraryRevision(db: Tx): Promise<number> {
  const agg = await db.householdTheme.aggregate({ _max: { revision: true } });
  return agg._max.revision ?? 0;
}

/**
 * The library on [prisma]. Writes run one at a time (and each in a transaction), so two uploads at
 * once can't both pass the checks.
 */
export class ThemeLibrary {
  private queue: Promise<unknown> = Promise.resolve();

  constructor(
    private readonly prisma: PrismaClient,
    /** Called with the new revision after every change (the server broadcasts `themes_updated`). */
    private readonly onChanged: (revision: number) => void = () => {}
  ) {}

  private serial<T>(work: () => Promise<T>): Promise<T> {
    const next = this.queue.then(work, work);
    this.queue = next.catch(() => undefined);
    return next;
  }

  async revision(): Promise<number> {
    return libraryRevision(this.prisma);
  }

  async list(): Promise<ThemeApiResponse> {
    const rows = await this.prisma.householdTheme.findMany({ orderBy: { id: 'asc' } });
    // The revision is the highest of the rows read (one query), so the list and its ETag always agree.
    const revision = rows.reduce((max, r) => Math.max(max, r.revision), 0);
    // Sorted by UTF-16 code units, as the kiosk sorts (SQLite's ORDER BY is byte order).
    const themes = rows.map(toRecord).sort((a, b) => (a.id < b.id ? -1 : a.id > b.id ? 1 : 0));
    return { status: 200, body: { revision, maxThemes: LIBRARY.maxThemes, themes } };
  }

  async get(id: string): Promise<ThemeApiResponse> {
    const row = await this.prisma.householdTheme.findUnique({ where: { id } });
    if (!row) return errorResponse(404, 'not_found', notFoundMessage(id));
    return { status: 200, body: { theme: toRecord(row) } };
  }

  async put(urlId: string, body: unknown): Promise<ThemeApiResponse> {
    const json = bodyJson(body);
    if (json === null) return errorResponse(400, 'bad_request', BODY_ERROR);
    if (BUILT_IN_ID_SET.has(urlId)) return errorResponse(400, 'reserved', reservedMessage(urlId));
    const parsed = parseThemePack(json);
    if (!parsed.ok) return errorResponse(400, 'invalid', parsed.reason, rejectionReasons(parsed));
    const pack = parsed.pack;
    if (pack.id !== urlId) return errorResponse(400, 'id_mismatch', idMismatchMessage(pack.id, urlId));
    // A pack the codec accepted is strict JSON.
    const canonical = canonicalOf(json)!;

    const outcome = await this.serial(() =>
      this.prisma.$transaction(async (tx) => {
        const existing = await tx.householdTheme.findUnique({ where: { id: urlId } });
        const live = await tx.householdTheme.count({ where: { deleted: false } });
        const decision = decidePut(existing ? toRecord(existing) : null, pack.version, canonical, live);
        if (decision.kind !== 'create' && decision.kind !== 'replace') return { decision, row: existing };
        const revision = (await libraryRevision(tx)) + 1;
        const data = { version: pack.version, name: pack.name, author: pack.author, json, deleted: false, revision };
        const row = await tx.householdTheme.upsert({
          where: { id: urlId },
          create: { id: urlId, ...data },
          update: data,
        });
        return { decision, row };
      })
    );
    const { decision, row } = outcome;
    if (decision.kind === 'conflict') return errorResponse(409, 'version_conflict', decision.message);
    if (decision.kind === 'full') return errorResponse(409, 'library_full', LIBRARY_FULL);
    const changed = decision.kind !== 'unchanged';
    if (changed) this.onChanged(row!.revision);
    return {
      status: decision.kind === 'create' ? 201 : 200,
      body: { theme: toRecord(row!), changed, warnings: parsed.warnings },
    };
  }

  async delete(id: string): Promise<ThemeApiResponse> {
    if (BUILT_IN_ID_SET.has(id)) return errorResponse(400, 'reserved', reservedMessage(id));
    const outcome = await this.serial(() =>
      this.prisma.$transaction(async (tx) => {
        const existing = await tx.householdTheme.findUnique({ where: { id } });
        if (!existing) return null;
        if (existing.deleted) return { changed: false, row: existing };
        const revision = (await libraryRevision(tx)) + 1;
        const row = await tx.householdTheme.update({ where: { id }, data: { deleted: true, json: null, revision } });
        // Forget the oldest tombstones beyond the cap.
        const stale = await tx.householdTheme.findMany({
          where: { deleted: true },
          orderBy: { revision: 'desc' },
          skip: LIBRARY.maxTombstones,
          select: { id: true },
        });
        if (stale.length > 0) await tx.householdTheme.deleteMany({ where: { id: { in: stale.map((s) => s.id) } } });
        return { changed: true, row };
      })
    );
    if (outcome === null) return errorResponse(404, 'not_found', notFoundMessage(id));
    if (outcome.changed) this.onChanged(outcome.row.revision);
    return { status: 200, body: { theme: toRecord(outcome.row), changed: outcome.changed } };
  }

  /** Checks a pack without storing it. */
  validate(body: unknown): ThemeApiResponse {
    const json = bodyJson(body);
    if (json === null) return errorResponse(400, 'bad_request', BODY_ERROR);
    const parsed = parseThemePack(json);
    if (!parsed.ok) {
      return { status: 200, body: { ok: false, error: parsed.reason, reasons: rejectionReasons(parsed), warnings: [] } };
    }
    const { id, version, name, author } = parsed.pack;
    return { status: 200, body: { ok: true, reasons: [], warnings: parsed.warnings, theme: { id, version, name, author } } };
  }
}
