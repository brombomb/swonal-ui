import { afterAll, beforeAll, beforeEach, describe, expect, it } from 'vitest';
import WebSocket from 'ws';
import { Client } from '@modelcontextprotocol/sdk/client/index.js';
import { SSEClientTransport } from '@modelcontextprotocol/sdk/client/sse.js';
import { StreamableHTTPClientTransport } from '@modelcontextprotocol/sdk/client/streamableHttp.js';
import { prisma } from '../src/server/db';
import { createSwonalServer, SwonalServerHandle } from '../src/server/index';
import { BUILT_IN_TEXTS } from '../src/client/src/generated/themeAssets';
import { MAX_VERSION, readableFailures } from '../src/client/src/utils/themeLibraryApi';
import {
  authorForCaller,
  DEFAULT_AGENT_AUTHOR,
  ignoredKeys,
  themeGuide,
  withAuthor,
} from '../src/server/mcp/themeTools';
import { parseThemePack } from '../src/server/themes/themePackCodec';
import { COLOR_KEYS, LIBRARY } from '../src/server/themes/themePackConstants';
import { InMemoryTransport } from '@modelcontextprotocol/sdk/inMemory.js';
import { createSwonalMcpServer } from '../src/server/mcp/mcpServer';
import { themeTextOf } from '../src/server/mcp/themeTools';

// The theme tools over MCP (mcp/themeTools.ts): the same library, checks, messages and broadcasts as
// the Companion's Themes page (/api/themes), plus a guide and a text preview for agents.

type Json = Record<string, any>;

// Midnight's dark colors (a pack that passes), without a light variant.
const MIDNIGHT_DARK = JSON.parse(BUILT_IN_TEXTS.find((b) => b.id === 'midnight')!.text).dark as Json;

const pack = (over: Json = {}): Json => ({
  format: 'swonal-theme',
  schemaVersion: 1,
  id: 'mcp-forest',
  name: 'Forest',
  version: 1,
  author: 'Test agent',
  dark: { ...MIDNIGHT_DARK },
  ...over,
});

const unreadable = (over: Json = {}) => pack({ dark: { ...MIDNIGHT_DARK, textMuted: '#1A2240' }, ...over });

// Pretty-printed this is over 64 KiB; compact it fits (the codec ignores "zz").
const wide = (over: Json = {}) =>
  pack({ zz: Object.fromEntries(Array.from({ length: 2600 }, (_, i) => [`k${i}`, [1, 2, 3, 4]])), ...over });

describe('theme tools over MCP', () => {
  let srv: SwonalServerHandle;
  let baseUrl: string;
  let client: Client;
  let browser: WebSocket;
  let kiosk: WebSocket;
  const toBrowser: Json[] = [];
  const toKiosk: Json[] = [];

  const open = (path: string, sink: Json[]) =>
    new Promise<WebSocket>((resolve, reject) => {
      const ws = new WebSocket(`ws://127.0.0.1:${srv.port}${path}`);
      ws.on('message', (d) => sink.push(JSON.parse(d.toString()) as Json));
      ws.on('open', () => resolve(ws));
      ws.on('error', reject);
    });

  beforeAll(async () => {
    srv = await createSwonalServer({ port: 0, connectDaemonWs: false });
    baseUrl = `http://127.0.0.1:${srv.port}`;
    client = new Client({ name: 'Hermes', version: '1.0.0' });
    await client.connect(new SSEClientTransport(new URL(`${baseUrl}/mcp/sse`)));
    browser = await open('/ws', toBrowser);
    kiosk = await open('/ws/sync', toKiosk);
  });

  afterAll(async () => {
    browser.close();
    kiosk.close();
    await prisma.householdTheme.deleteMany({});
    await client.close();
    await srv.close();
    await prisma.$disconnect();
  });

  beforeEach(async () => {
    await prisma.householdTheme.deleteMany({});
  });

  async function call(name: string, args: Json = {}, c: Client = client) {
    const res = await c.callTool({ name, arguments: args });
    const text = (res.content as Array<{ text: string }>)[0].text;
    let body: Json = {};
    try {
      body = JSON.parse(text) as Json;
    } catch {
      // a text result (the guide, the preview, a schema error)
    }
    return { isError: Boolean(res.isError), text, body };
  }

  async function rest(method: string, path: string, body?: unknown) {
    const res = await fetch(`${baseUrl}/api/themes${path}`, {
      method,
      headers: body === undefined ? undefined : { 'Content-Type': 'application/json' },
      body: body === undefined ? undefined : JSON.stringify(body),
    });
    return { status: res.status, body: (await res.json()) as Json };
  }

  const themeEvents = (got: Json[]) => got.filter((m) => m.type === 'themes_updated');
  const settle = () => new Promise((r) => setTimeout(r, 150));

  it('offers the seven theme tools, each telling an agent how to work and what it can\'t change', async () => {
    const { tools } = await client.listTools();
    const byName = new Map(tools.map((t) => [t.name, t]));
    for (const name of ['get_theme_guide', 'list_themes', 'get_theme', 'validate_theme', 'save_theme', 'delete_theme', 'preview_theme']) {
      expect(byName.has(name), name).toBe(true);
    }
    expect(byName.get('get_theme_guide')!.description).toMatch(/Start here.*validate_theme.*save_theme/s);
    expect(byName.get('validate_theme')!.description).toMatch(/WEIGHT ON \/ WEIGHT OFF pill/);
    expect(byName.get('save_theme')!.description).toMatch(/raise "version"/);
    expect(byName.get('save_theme')!.description).toMatch(/ask the user/);
    expect(byName.get('delete_theme')!.description).toMatch(/Only when the user asks/);
    const props = (byName.get('save_theme')!.inputSchema as Json).properties;
    expect(props.theme).toBeDefined();
    // The workout tools are still there.
    expect(byName.has('create_custom_workout')).toBe(true);
  });

  it('get_theme_guide holds the workflow and the Companion prompt\'s format, keys, rules and example', async () => {
    const r = await call('get_theme_guide');
    expect(r.isError).toBe(false);
    expect(r.text).toBe(themeGuide());
    expect(r.text).toMatch(/## How to work/);
    expect(r.text).toMatch(/Settings → Profiles/);
    for (const key of COLOR_KEYS) expect(r.text).toContain(`\`${key}\``);
    expect(r.text).toMatch(/4\.5:1/);
    expect(r.text).toMatch(/## What a theme can't change/);
    expect(r.text).toMatch(/"id": "my-midnight"/);
    // The browser-chat instructions ("reply with a code block", the bracketed look) aren't for an agent.
    expect(r.text).not.toMatch(/DESCRIBE THE LOOK HERE/);
    expect(r.text).not.toMatch(/<!--/);
    // Every json example in the guide is a pack the codec accepts.
    const blocks = [...r.text.matchAll(/```json\n([\s\S]*?)\n```/g)];
    expect(blocks.length).toBeGreaterThan(0);
    for (const [, block] of blocks) expect(parseThemePack(block).ok).toBe(true);
  });

  it('list_themes shows the built-ins, the library with authors and versions, and deleted ids', async () => {
    await rest('PUT', '/mcp-forest', { json: JSON.stringify(pack()) });
    await rest('PUT', '/mcp-gone', { json: JSON.stringify(pack({ id: 'mcp-gone', version: 3 })) });
    await rest('DELETE', '/mcp-gone');
    const { body, isError } = await call('list_themes');
    expect(isError).toBe(false);
    expect(body.builtIns.map((b: Json) => b.id)).toEqual(['classic', 'graphite', 'midnight', 'high-contrast']);
    expect(body.builtIns.every((b: Json) => b.builtIn === true && b.author === 'swonal' && b.version === 1)).toBe(true);
    expect(body.library).toEqual([
      expect.objectContaining({ id: 'mcp-forest', name: 'Forest', version: 1, author: 'Test agent' }),
    ]);
    expect(body.deleted).toEqual([expect.objectContaining({ id: 'mcp-gone', version: 3 })]);
    expect(body.maxThemes).toBe(LIBRARY.maxThemes);
    expect(body.free).toBe(LIBRARY.maxThemes - 1);
    expect(body.howToPick).toMatch(/Settings → Profiles/);
  });

  it('list_themes marks a stored theme the kiosk would refuse, as the Companion\'s list does', async () => {
    await prisma.householdTheme.create({
      data: { id: 'mcp-broken', version: 1, name: 'Broken', author: '', json: JSON.stringify(unreadable({ id: 'mcp-broken' })), revision: 1 },
    });
    const { body } = await call('list_themes');
    const entry = body.library.find((t: Json) => t.id === 'mcp-broken');
    expect(entry.usable).toBe(false);
    expect(entry.problem).toMatch(/^Couldn't load: contrast check failed/);
  });

  it('get_theme returns a built-in\'s file, a library theme\'s exact text, a tombstone, or not_found', async () => {
    const midnight = await call('get_theme', { id: 'midnight' });
    expect(midnight.body.builtIn).toBe(true);
    expect(midnight.body.json).toBe(BUILT_IN_TEXTS.find((b) => b.id === 'midnight')!.text);

    const text = JSON.stringify(pack(), null, 3);
    await rest('PUT', '/mcp-forest', { json: text });
    const own = await call('get_theme', { id: 'mcp-forest' });
    expect(own.body).toEqual(expect.objectContaining({ id: 'mcp-forest', version: 1, builtIn: false, json: text }));

    await rest('DELETE', '/mcp-forest');
    const gone = await call('get_theme', { id: 'mcp-forest' });
    expect(gone.body.deleted).toBe(true);
    expect(gone.body.note).toMatch(/above 1/);

    const missing = await call('get_theme', { id: 'nope' });
    expect(missing.isError).toBe(true);
    expect(missing.body.error).toBe('no theme "nope" in the library');
  });

  it('validate_theme passes a good pack and says what saving would do, storing nothing', async () => {
    const r = await call('validate_theme', { theme: JSON.stringify(pack()) });
    expect(r.body.ok).toBe(true);
    expect(r.body.theme).toEqual({ id: 'mcp-forest', version: 1, name: 'Forest', author: 'Test agent' });
    expect(r.body.saveWould).toEqual({ result: 'create' });
    expect(await prisma.householdTheme.count()).toBe(0);

    await rest('PUT', '/mcp-forest', { json: JSON.stringify(pack()) });
    expect((await call('validate_theme', { theme: pack() })).body.saveWould).toEqual({ result: 'unchanged' });
    expect((await call('validate_theme', { theme: pack({ version: 2 }) })).body.saveWould).toEqual({ result: 'replace' });
    const clash = await call('validate_theme', { theme: pack({ name: 'Other forest' }) });
    expect(clash.body.saveWould.result).toBe('version_conflict');
    expect(clash.body.existing).toEqual(expect.objectContaining({ name: 'Forest', author: 'Test agent', version: 1 }));
    expect(clash.body.next).toMatch(/Raise "version" above 1/);
  });

  it('validate_theme gives the same reasons as POST /api/themes/validate, in the Companion\'s plain words', async () => {
    const text = JSON.stringify(unreadable());
    const viaRest = await rest('POST', '/validate', { json: text });
    const r = await call('validate_theme', { theme: text });
    expect(r.isError).toBe(false);
    expect(r.body.ok).toBe(false);
    expect(r.body.error).toBe(viaRest.body.error);
    expect(r.body.reasons).toEqual(viaRest.body.reasons);
    expect(r.body.problems).toEqual(readableFailures(viaRest.body.reasons).map((f) => f.text));
    expect(r.body.problems.join('\n')).toMatch(/Dark mode: secondary text \(textMuted\) on the background \(canvas\) is [\d.]+:1; it needs at least 4\.50:1/);
    expect(r.body.hint).toMatch(/too close together/);

    const notJson = await call('validate_theme', { theme: '{"id": "x",}' });
    expect(notJson.body.error).toBe('not a JSON object');
    expect(notJson.body.hint).toMatch(/isn't valid JSON/);
  });

  it('validate_theme takes the pack as an object or as fenced text, and names ignored keys', async () => {
    const fenced = 'Here it is:\n```json\n' + JSON.stringify(pack(), null, 2) + '\n```\nEnjoy!';
    const r = await call('validate_theme', { theme: fenced });
    expect(r.body.ok).toBe(true);
    expect(r.body.notes[0]).toMatch(/Removed the Markdown code fence/);

    const sneaky = pack({ accent: '#FF0000', dark: { ...pack().dark, warningText: '#000000', weightOffPill: '#000000' } });
    const s = await call('validate_theme', { theme: sneaky });
    expect(s.body.ok).toBe(true);
    expect(s.body.notes.join(' ')).toMatch(/Ignored .*accent, dark\.warningText, dark\.weightOffPill/);
  });

  it('save_theme stores the pack like a Companion save and tells browsers and kiosks', async () => {
    const before = themeEvents(toBrowser).length;
    const text = JSON.stringify(pack(), null, 2);
    const r = await call('save_theme', { theme: text });
    expect(r.isError).toBe(false);
    expect(r.body.status).toBe('created');
    expect(r.body.theme).toEqual(expect.objectContaining({ id: 'mcp-forest', version: 1, author: 'Test agent' }));
    expect(r.body.howToPick).toMatch(/Settings → Profiles/);
    // The exact text, readable through the REST API the kiosks sync from.
    const stored = await rest('GET', '/mcp-forest');
    expect(stored.body.theme.json).toBe(text);
    await settle();
    const events = themeEvents(toBrowser).slice(before);
    expect(events).toEqual([{ type: 'themes_updated', revision: stored.body.theme.revision }]);
    expect(themeEvents(toKiosk).slice(-1)).toEqual(events);

    // The same again: no change, no broadcast.
    const again = await call('save_theme', { theme: text });
    expect(again.body.status).toBe('unchanged');
    await settle();
    expect(themeEvents(toBrowser).length).toBe(before + 1);

    // A higher version replaces it.
    const v2 = await call('save_theme', { theme: pack({ version: 2, name: 'Forest 2' }) });
    expect(v2.body.status).toBe('updated');
    expect((await rest('GET', '/mcp-forest')).body.theme.name).toBe('Forest 2');
  });

  it('save_theme records the MCP client as the author of a pack without one', async () => {
    const r = await call('save_theme', { theme: pack({ author: '' }) });
    expect(r.body.theme.author).toBe('Hermes');
    expect(r.body.notes.join(' ')).toMatch(/recorded as "Hermes"/);
    const stored = (await rest('GET', '/mcp-forest')).body.theme;
    expect(stored.author).toBe('Hermes');
    expect(JSON.parse(stored.json).author).toBe('Hermes');

    const noKey = pack({ id: 'mcp-plain' });
    delete noKey.author;
    expect((await call('save_theme', { theme: noKey })).body.theme.author).toBe('Hermes');

    // A generic client name records "AI agent" (over the streamable HTTP transport too).
    const generic = new Client({ name: 'mcp', version: '1.0.0' });
    await generic.connect(new StreamableHTTPClientTransport(new URL(`${baseUrl}/mcp`)));
    try {
      const g = await call('save_theme', { theme: pack({ id: 'mcp-generic', author: '  ' }) }, generic);
      expect(g.body.theme.author).toBe(DEFAULT_AGENT_AUTHOR);
    } finally {
      await generic.close();
    }
  });

  it('save_theme records the author of a pack that fits under 64 KiB only when compact', async () => {
    const r = await call('save_theme', { theme: wide({ author: '' }) });
    expect(r.body.status).toBe('created');
    expect(r.body.theme.author).toBe('Hermes');
    expect(r.body.notes.join(' ')).not.toMatch(/stays empty/);
    expect((await rest('GET', '/mcp-forest')).body.theme.json).toBe(JSON.stringify(wide({ author: 'Hermes' })));
  });

  it('an author-less pack re-sent unchanged stays a no-op, whoever saved it first', async () => {
    // Saved from the Companion without an author: validate and save both say unchanged, author stays empty.
    const plain = JSON.stringify(pack({ author: '' }));
    await rest('PUT', '/mcp-forest', { json: plain });
    const v = await call('validate_theme', { theme: plain });
    expect(v.body.saveWould).toEqual({ result: 'unchanged' });
    const s1 = await call('save_theme', { theme: plain });
    expect(s1.body.status).toBe('unchanged');
    expect((await rest('GET', '/mcp-forest')).body.theme.author).toBe('');

    // Saved over MCP first (author filled), then the same author-less text again: unchanged too.
    const other = pack({ id: 'mcp-other', author: '' });
    expect((await call('save_theme', { theme: other })).body.status).toBe('created');
    const v2 = await call('validate_theme', { theme: other });
    expect(v2.body.saveWould).toEqual({ result: 'unchanged' });
    expect(v2.body.notes).toContain('"author" is empty, so save_theme will record it as "Hermes".');
    expect((await call('save_theme', { theme: other })).body.status).toBe('unchanged');
  });

  it('re-adding a deleted id with a higher version is reported as restored', async () => {
    await rest('PUT', '/mcp-forest', { json: JSON.stringify(pack()) });
    await rest('DELETE', '/mcp-forest');
    expect((await call('validate_theme', { theme: pack({ version: 2 }) })).body.saveWould).toEqual({ result: 'restore' });
    const deletedConflict = await call('validate_theme', { theme: pack() });
    expect(deletedConflict.body.next).toMatch(/deleted at version 1/);
    expect((await call('save_theme', { theme: pack({ version: 2 }) })).body.status).toBe('restored');
  });

  it('validate_theme sends an id already at the highest version to a new id', async () => {
    expect((await rest('PUT', '/mcp-forest', { json: JSON.stringify(pack({ version: MAX_VERSION })) })).status).toBe(201);
    const r = await call('validate_theme', { theme: pack({ version: MAX_VERSION, name: 'Other forest' }) });
    expect(r.body.saveWould.result).toBe('version_conflict');
    expect(r.body.next).toBe('This id is at the highest version there is: save it under a new id.');
  });

  it('save_theme refuses a version conflict and says how to proceed, naming the stored theme', async () => {
    await rest('PUT', '/mcp-forest', { json: JSON.stringify(pack({ author: 'Someone else' })) });
    const r = await call('save_theme', { theme: pack({ name: 'Mine' }) });
    expect(r.isError).toBe(true);
    expect(r.body.code).toBe('version_conflict');
    expect(r.body.error).toBe('theme "mcp-forest" is already at version 1: raise "version" above 1 to replace it');
    expect(r.body.stored).toEqual(expect.objectContaining({ name: 'Forest', author: 'Someone else', version: 1, deleted: false }));
    expect(r.body.hint).toMatch(/set "version" to 2/);
    expect(r.body.hint).toMatch(/use a new id/);
    expect((await rest('GET', '/mcp-forest')).body.theme.name).toBe('Forest');

    // A refused save records no author, so the author note is left out.
    const noAuthor = await call('save_theme', { theme: pack({ name: 'Mine', author: '' }) });
    expect(noAuthor.body.code).toBe('version_conflict');
    expect(noAuthor.body.notes.join(' ')).not.toMatch(/author/);

    await rest('DELETE', '/mcp-forest');
    const back = await call('save_theme', { theme: pack() });
    expect(back.body.code).toBe('version_conflict');
    expect(back.body.hint).toMatch(/deleted at version 1.*set "version" to 2/);
  });

  it('save_theme can\'t touch a built-in, and stores nothing for an invalid pack', async () => {
    const before = themeEvents(toBrowser).length;
    for (const id of ['classic', 'midnight', 'high-contrast']) {
      const r = await call('save_theme', { theme: pack({ id, version: 99 }) });
      expect(r.isError).toBe(true);
      expect(r.body.code).toBe('reserved');
      expect(r.body.error).toBe(`id "${id}" belongs to a built-in pack`);
      expect(r.body.hint).toMatch(/Built-in ids are taken/);
    }
    const bad = await call('save_theme', { theme: unreadable() });
    expect(bad.isError).toBe(true);
    expect(bad.body.code).toBe('invalid');
    expect(bad.body.problems.length).toBeGreaterThan(0);
    expect(bad.body.next).toMatch(/Nothing was saved/);
    const badId = await call('save_theme', { theme: pack({ id: 'Bad Id' }) });
    expect(badId.body.code).toBe('invalid');
    expect(badId.body.hint).toMatch(/lowercase letters/);
    expect(await prisma.householdTheme.count()).toBe(0);
    await settle();
    expect(themeEvents(toBrowser).length).toBe(before);
  });

  it('a pack can\'t change the fixed colors: extra keys are stored but never read', async () => {
    const sneaky = pack({
      accent: '#FF0000',
      dark: { ...pack().dark, warningText: '#000000', criticalText: '#000000', dialPillIdleBg: '#000000', accentPrimary: '#000000' },
      light: { successText: '#FFFFFF' },
    });
    const r = await call('save_theme', { theme: sneaky });
    expect(r.body.status).toBe('created');
    expect(r.body.notes.join(' ')).toMatch(/Ignored .*dark\.warningText.*light\.successText/);
    // What a kiosk reads back from the stored text: only the theme's own keys.
    const stored = (await rest('GET', '/mcp-forest')).body.theme.json as string;
    const parsed = parseThemePack(stored);
    expect(parsed.ok).toBe(true);
    if (!parsed.ok) return;
    for (const variant of [parsed.pack.dark, parsed.pack.light!]) {
      for (const key of variant.keys()) expect(COLOR_KEYS as readonly string[]).toContain(key);
    }
  });

  it('save_theme stops at the library limit, as REST does', async () => {
    for (let i = 0; i < LIBRARY.maxThemes; i++) {
      const res = await rest('PUT', `/fill-${i}`, { json: JSON.stringify(pack({ id: `fill-${i}` })) });
      expect(res.status).toBe(201);
    }
    const v = await call('validate_theme', { theme: pack() });
    expect(v.body.saveWould.result).toBe('library_full');
    expect(v.body.next).toMatch(/ask the user which theme to delete/);
    const r = await call('save_theme', { theme: pack() });
    expect(r.isError).toBe(true);
    expect(r.body.code).toBe('library_full');
    expect(r.body.hint).toMatch(/Ask the user which theme to delete/);
    const noAuthor = await call('save_theme', { theme: pack({ author: '' }) });
    expect(noAuthor.body.code).toBe('library_full');
    expect(noAuthor.body.notes.join(' ')).not.toMatch(/author/);
  });

  // The limit holds here even with two library instances (SQLite serializes the transactions); that
  // MCP uses the server's own instance is shown by the broadcast tests (only that instance broadcasts).
  it('the library limit holds when MCP and REST saves race', async () => {
    for (let i = 0; i < LIBRARY.maxThemes - 3; i++) {
      await rest('PUT', `/fill-${i}`, { json: JSON.stringify(pack({ id: `fill-${i}` })) });
    }
    const attempts = await Promise.all([
      ...[0, 1, 2, 3].map((i) => call('save_theme', { theme: pack({ id: `race-mcp-${i}` }) })),
      ...[0, 1, 2, 3].map((i) => rest('PUT', `/race-rest-${i}`, { json: JSON.stringify(pack({ id: `race-rest-${i}` })) })),
    ]);
    const saved = attempts.filter((a) => ('status' in a && a.status === 201) || ('isError' in a && !a.isError)).length;
    expect(saved).toBe(3);
    expect(await prisma.householdTheme.count({ where: { deleted: false } })).toBe(LIBRARY.maxThemes);
  });

  it('delete_theme deletes household themes only, and broadcasts once', async () => {
    await rest('PUT', '/mcp-forest', { json: JSON.stringify(pack({ version: 4 })) });
    await settle();
    const before = themeEvents(toKiosk).length;
    const r = await call('delete_theme', { id: 'mcp-forest' });
    expect(r.body).toEqual(expect.objectContaining({ status: 'deleted', id: 'mcp-forest', version: 4 }));
    expect(r.body.note).toMatch(/above 4/);
    expect((await call('delete_theme', { id: 'mcp-forest' })).body.status).toBe('already deleted');
    await settle();
    expect(themeEvents(toKiosk).length).toBe(before + 1);

    const builtIn = await call('delete_theme', { id: 'graphite' });
    expect(builtIn.isError).toBe(true);
    expect(builtIn.body.code).toBe('reserved');
    const missing = await call('delete_theme', { id: 'nope' });
    expect(missing.isError).toBe(true);
    expect(missing.body.code).toBe('not_found');
  });

  it('preview_theme summarises the colors as drawn and the margins, for a passing or failing draft', async () => {
    const good = await call('preview_theme', { theme: pack() });
    expect(good.isError).toBe(false);
    expect(good.text).toMatch(/^"Forest" \(id mcp-forest, version 1, by Test agent\)\. Font Inter/);
    expect(good.text).toMatch(/Dark mode: canvas #050C22/);
    expect(good.text).toMatch(/textPrimary #F5F8FF: lowest [\d.]+:1 \(on /);
    expect(good.text).toMatch(/Every color key is set/);
    expect(good.text).toMatch(/WEIGHT OFF pill #F8FAFC/);
    expect(good.text).toMatch(/Light mode: the pack has no "light" variant/);
    expect(good.text).toMatch(/Checks: all pass/);
    expect(await prisma.householdTheme.count()).toBe(0);

    // See-through cards over a bright center glow: the lowest is where the check fails, over the glow.
    // No grid here: a line of Midnight's grid under the cards would be lower still (tested below).
    const glow = await call('preview_theme', {
      theme: pack({
        dark: { ...MIDNIGHT_DARK, canvasCenter: '#393939', surfaceTop: '#32FFFFFF', surfaceBottom: '#32FFFFFF', gridLine: '#00000000' },
      }),
    });
    expect(glow.text).toMatch(/textMuted #[0-9A-F]{6}: lowest [\d.]+:1 \(on surface(Top|Bottom) over canvasCenter\)/);
    expect(glow.text).toMatch(/secondary text \(textMuted\) on the top of cards over the background glow \(surfaceTop over canvasCenter\)/);

    // A half-see-through idle disk over a lit center glow: the preview's lowest dial ratios are the
    // check's, over the glow and the accents' idle spotlight, not over the plain canvas alone.
    const seeThroughDisk = pack({
      dark: { ...MIDNIGHT_DARK, canvasCenter: '#1E2A40', dialIdleCenter: '#80FFFFFF', dialIdleMid: '#80FFFFFF', dialIdleEdge: '#80FFFFFF' },
    });
    const checked = parseThemePack(JSON.stringify(seeThroughDisk));
    const weightLine = /^dark: dial weight on the idle disk center is ([\d.]+):1/m.exec(checked.ok ? '' : checked.failures.join('\n'));
    expect(weightLine).not.toBeNull();
    const idle = await call('preview_theme', { theme: seeThroughDisk });
    expect(idle.text).toContain(`weight number lowest ${weightLine![1]}:1`);
    const unitLine = /^dark: dial unit label on the idle disk center is ([\d.]+):1/m.exec(checked.ok ? '' : checked.failures.join('\n'));
    expect(unitLine).not.toBeNull();
    expect(idle.text).toContain(`unit label ${unitLine![1]}:1`);

    // Between gradient stops (CodeRabbit on #367): a magenta and a green background end each read,
    // the blend between them doesn't, and the preview's lowest is the check's, named as the gradient.
    // No grid here: a line of Classic's light grid over the blend would be lower still.
    const blend = pack({ light: { canvas: '#F300CD', canvasCenter: '#2D9A19', gridLine: '#00000000' } });
    const blendChecked = parseThemePack(JSON.stringify(blend));
    const blendLine = /^light: textPrimary on canvas between center and edge is ([\d.]+):1/m.exec(
      blendChecked.ok ? '' : blendChecked.failures.join('\n')
    );
    expect(blendLine).not.toBeNull();
    const blendPreview = await call('preview_theme', { theme: blend });
    expect(blendPreview.text).toContain(`textPrimary #0F172A: lowest ${blendLine![1]}:1 (on the canvasCenter to canvas gradient)`);
    // The same two colors as the card gradient's top and bottom, and as the idle disk's center and mid.
    const card = pack({ light: { surfaceTop: '#F300CD', surfaceBottom: '#2D9A19' } });
    const cardChecked = parseThemePack(JSON.stringify(card));
    const cardLine = /^light: textPrimary on surface between top and bottom is ([\d.]+):1/m.exec(
      cardChecked.ok ? '' : cardChecked.failures.join('\n')
    );
    expect(cardLine).not.toBeNull();
    const cardPreview = await call('preview_theme', { theme: card });
    expect(cardPreview.text).toContain(`textPrimary #0F172A: lowest ${cardLine![1]}:1 (on the surfaceTop to surfaceBottom gradient)`);
    const disk = pack({ light: { dialIdleCenter: '#F300CD', dialIdleMid: '#2D9A19', dialIdleEdge: '#2D9A19' } });
    const diskChecked = parseThemePack(JSON.stringify(disk));
    const diskLine = /^light: dial weight on the idle disk between center and mid is ([\d.]+):1/m.exec(
      diskChecked.ok ? '' : diskChecked.failures.join('\n')
    );
    expect(diskLine).not.toBeNull();
    const diskPreview = await call('preview_theme', { theme: disk });
    expect(diskPreview.text).toMatch(new RegExp(`Light mode:[\\s\\S]*weight number lowest ${diskLine![1].replace('.', '\\.')}:1`));
    // A see-through card top over an opaque bottom: blended premultiplied (as the Tonal draws a card),
    // the middle of the card is never the lowest; blended unpremultiplied it would be.
    const seeThroughTop = await call('preview_theme', {
      theme: pack({ dark: { ...MIDNIGHT_DARK, surfaceTop: '#00FFFFFF', surfaceBottom: '#091634' } }),
    });
    expect(seeThroughTop.text).not.toMatch(/lowest [\d.]+:1 \(on the surfaceTop to surfaceBottom gradient/);

    // The grid (CodeRabbit on #366): text on a white grid line is the lowest, named as a grid line, and
    // it is the check's ratio there.
    const whiteGrid = pack({ dark: { ...MIDNIGHT_DARK, gridLine: '#FFFFFF' } });
    const gridChecked = parseThemePack(JSON.stringify(whiteGrid));
    const gridLine = /^dark: textMuted on grid line on canvas is ([\d.]+):1/m.exec(gridChecked.ok ? '' : gridChecked.failures.join('\n'));
    expect(gridLine).not.toBeNull();
    const gridPreview = await call('preview_theme', { theme: whiteGrid });
    expect(gridPreview.text).toContain(`textMuted #A3B6DE: lowest ${gridLine![1]}:1 (on a gridLine line on`);

    // A see-through card over a faint but see-through grid (Neon): the lowest is a card over a grid
    // line, named so, at the check's lowest ratio for that text (the check folds the grid line into
    // the card's own name).
    const gridUnderCards = pack({ dark: { ...MIDNIGHT_DARK, gridLine: '#40FFFFFF', surfaceTop: '#32FFFFFF', surfaceBottom: '#32FFFFFF' } });
    const cardsChecked = parseThemePack(JSON.stringify(gridUnderCards));
    const mutedRatios = (cardsChecked.ok ? [] : cardsChecked.failures)
      .map((l) => /^dark: textMuted on .* is ([\d.]+):1/.exec(l)?.[1])
      .filter((r): r is string => r !== undefined)
      .map(Number);
    expect(mutedRatios.length).toBeGreaterThan(0);
    const cardsPreview = await call('preview_theme', { theme: gridUnderCards });
    const mutedLow = /textMuted #A3B6DE: lowest ([\d.]+):1 \(on ([^)]*)\)/.exec(cardsPreview.text);
    expect(mutedLow).not.toBeNull();
    expect(Number(mutedLow![1])).toBe(Math.min(...mutedRatios));
    expect(mutedLow![2]).toMatch(/over a gridLine line on/);

    const bad = await call('preview_theme', { theme: unreadable({ id: 'BAD' }) });
    expect(bad.text).toMatch(/Checks: it can't be saved yet/);
    expect(bad.text).toMatch(/- id must be/);
    expect(bad.text).toMatch(/- Dark mode: secondary text \(textMuted\)/);

    // A built-in's text as get_theme returns it: the codec refuses the built-in id.
    const midnight = (await call('get_theme', { id: 'midnight' })).body.json as string;
    const builtIn = await call('preview_theme', { theme: midnight });
    expect(builtIn.text).toMatch(/Checks: it can't be saved yet \(1 problem\):\n- id "midnight" belongs to a built-in pack/);

    const notJson = await call('preview_theme', { theme: 'a dark green theme' });
    expect(notJson.isError).toBe(true);
  });

  it('limits: oversized input, a pack over 64 KiB, a long id', async () => {
    const huge = await call('validate_theme', { theme: 'x'.repeat(4 * 65536 + 1) });
    expect(huge.isError).toBe(true);
    const big = JSON.stringify(pack({ zz: 'x'.repeat(65536) }));
    const r = await call('save_theme', { theme: big });
    expect(r.isError).toBe(true);
    expect(r.body.error).toBe('larger than 64 KiB');
    const longId = await call('get_theme', { id: 'a'.repeat(101) });
    expect(longId.isError).toBe(true);
    expect(await prisma.householdTheme.count()).toBe(0);
  });
});

describe('theme tools without the HTTP server (stdio)', () => {
  afterAll(async () => {
    await prisma.householdTheme.deleteMany({});
  });

  it('use their own library and say Tonals find a change at their next sync', async () => {
    const server = createSwonalMcpServer();
    const [a, b] = InMemoryTransport.createLinkedPair();
    const c = new Client({ name: 'Hermes', version: '1.0.0' });
    await Promise.all([server.connect(a), c.connect(b)]);
    try {
      const res = await c.callTool({ name: 'save_theme', arguments: { theme: pack({ id: 'mcp-stdio' }) } });
      const body = JSON.parse((res.content as Array<{ text: string }>)[0].text) as Json;
      expect(body.status).toBe('created');
      expect(body.howToPick).toMatch(/at their next sync/);
      expect(await prisma.householdTheme.count({ where: { id: 'mcp-stdio' } })).toBe(1);
    } finally {
      await c.close();
      await server.close();
    }
  });
});

describe('theme tool helpers', () => {
  it('themeTextOf writes an object pretty when it fits, compact when only that fits, and survives deep nesting', () => {
    expect(themeTextOf(pack()).text).toBe(JSON.stringify(pack(), null, 2));
    // Pretty-printing would take this one over 64 KiB; compact stays under, as REST would take it.
    const w = wide();
    expect(JSON.stringify(w).length).toBeLessThan(65536);
    expect(JSON.stringify(w, null, 2).length).toBeGreaterThan(65536);
    expect(themeTextOf(w).text).toBe(JSON.stringify(w));
    let deep: Json = {};
    for (let i = 0; i < 200000; i++) deep = { a: deep };
    expect(themeTextOf(deep).text).toBe('');
  });

  it('authorForCaller keeps a readable client name and falls back for generic or empty ones', () => {
    expect(authorForCaller('Hermes')).toBe('Hermes');
    expect(authorForCaller('  hermes-agent  ')).toBe('hermes-agent');
    expect(authorForCaller('mcp')).toBe(DEFAULT_AGENT_AUTHOR);
    expect(authorForCaller(undefined)).toBe(DEFAULT_AGENT_AUTHOR);
    expect(authorForCaller('‮evil\u0000')).toBe('evil');
    expect(authorForCaller('x'.repeat(200))).toHaveLength(40);
  });

  it('withAuthor only rewrites a pack the codec accepts, so JSON.parse leniency can\'t pass a bad one', () => {
    const ok = withAuthor(JSON.stringify(pack({ author: '' })), 'Hermes');
    expect(ok).not.toBeNull();
    expect(parseThemePack(ok!).ok).toBe(true);
    expect(ok).toBe(JSON.stringify(pack({ author: 'Hermes' }), null, 2)); // pretty when it fits
    // Compact when only that fits, as themeTextOf writes it.
    expect(withAuthor(themeTextOf(wide({ author: '' })).text, 'Hermes')).toBe(JSON.stringify(wide({ author: 'Hermes' })));
    expect(withAuthor(JSON.stringify(pack()), 'Hermes')).toBeNull(); // has an author
    expect(withAuthor(JSON.stringify(pack({ author: '' })).replace('"version":1', '"version":1e0'), 'Hermes')).toBeNull();
  });

  it('ignoredKeys lists keys the codec never reads', () => {
    expect(ignoredKeys(JSON.stringify(pack()))).toEqual([]);
    expect(ignoredKeys(JSON.stringify(pack({ x: 1, typography: { family: 'barlow', size: 2 }, dark: { canvas: '#000000', accent: '#FFF' } })))).toEqual([
      'x',
      'dark.accent',
      'typography.size',
    ]);
    expect(ignoredKeys('not json')).toEqual([]);
  });
});
