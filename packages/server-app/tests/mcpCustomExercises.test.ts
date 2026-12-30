import fs from 'fs';
import http from 'http';
import os from 'os';
import path from 'path';
import { afterAll, beforeAll, beforeEach, describe, expect, it } from 'vitest';
import WebSocket from 'ws';
import { Client } from '@modelcontextprotocol/sdk/client/index.js';
import { SSEClientTransport } from '@modelcontextprotocol/sdk/client/sse.js';
import { StdioClientTransport } from '@modelcontextprotocol/sdk/client/stdio.js';
import { InMemoryTransport } from '@modelcontextprotocol/sdk/inMemory.js';
import { prisma } from '../src/server/db';
import { createSwonalServer, SwonalServerHandle } from '../src/server/index';
import { createSwonalMcpServer } from '../src/server/mcp/mcpServer';
import { hashPasscode } from '../src/server/services/authService';
import { invalidateRuntimeSettingsCache, updateRuntimeSettings } from '../src/server/services/runtimeSettings';

// Custom exercises over MCP, including ones done away from the Tonal (place off-tonal) and timed ones (tracking
// time): create_exercise / update_exercise share REST's validation (services/exerciseWrites.ts).

type JsonSchema = { description?: string; enum?: string[]; properties?: Record<string, JsonSchema> };
type ApiExercise = {
  id: string;
  name: string;
  muscleGroup: string;
  accessory: string;
  place: string;
  tracking: string;
  sides: string;
  catalogKey: string | null;
  recommendedHeight: number;
  allowedHeights: number[];
};

const PREFIX = 'MCP Custom Ex ';

describe('custom exercises over MCP', () => {
  let srv: SwonalServerHandle;
  let baseUrl: string;
  let client: Client;
  let browser: WebSocket;
  const received: Array<Record<string, unknown>> = [];

  beforeAll(async () => {
    srv = await createSwonalServer({ port: 0, connectDaemonWs: false });
    baseUrl = `http://127.0.0.1:${srv.port}`;
    client = new Client({ name: 'custom-exercise-test', version: '1.0.0' });
    await client.connect(new SSEClientTransport(new URL(`${baseUrl}/mcp/sse`)));
    browser = new WebSocket(`ws://127.0.0.1:${srv.port}/ws`);
    browser.on('message', (data) => received.push(JSON.parse(data.toString()) as Record<string, unknown>));
    await new Promise<void>((resolve) => browser.on('open', () => resolve()));
  });

  afterAll(async () => {
    browser.close();
    await prisma.exercise.deleteMany({ where: { name: { startsWith: PREFIX } } });
    await client.close();
    await srv.close();
    await prisma.$disconnect();
  });

  async function callTool(name: string, args: Record<string, unknown>) {
    const res = await client.callTool({ name, arguments: args });
    const text = (res.content as Array<{ text: string }>)[0].text;
    return { isError: Boolean(res.isError), text };
  }

  async function until(what: string, condition: () => boolean, timeoutMs = 3000) {
    const deadline = Date.now() + timeoutMs;
    while (!condition()) {
      if (Date.now() > deadline) throw new Error(`timed out waiting for ${what}`);
      await new Promise((r) => setTimeout(r, 20));
    }
  }

  const updatesSeen = () => received.filter((m) => m.type === 'exercises_updated').length;

  it('offers create_exercise and update_exercise with place and tracking explained', async () => {
    const { tools } = await client.listTools();
    const create = tools.find((t) => t.name === 'create_exercise')!;
    const update = tools.find((t) => t.name === 'update_exercise')!;
    expect(create).toBeDefined();
    expect(update).toBeDefined();
    const props = (create.inputSchema as JsonSchema).properties!;
    expect(props.place.enum).toEqual(['tonal', 'off-tonal']);
    expect(props.tracking.enum).toEqual(['reps', 'time']);
    // An agent is told to program an off-Tonal step at the weight to pick up (as TARGET_WEIGHT_DESCRIPTION says),
    // the 5 lb minimum only when there is none, and that changing place changes what saved weights mean.
    for (const tool of [create, update]) {
      const place = (tool.inputSchema as JsonSchema).properties!.place.description;
      expect(place).toMatch(/motor stays at its lowest weight/);
      expect(place).toMatch(/program off-tonal items at the weight to pick up, as it is/);
      expect(place).toMatch(/only a move with no weight to pick up at the 5 lb minimum/);
      expect(place).toMatch(/set accessory to HANDLES \(dumbbells, kettlebells\) or BAR \(a barbell\)/);
      expect(place).toMatch(/changes how their saved weights are read/);
      expect(place).not.toMatch(/still set on the motor/);
    }
    expect(props.tracking.description).toMatch(/no set timer yet/);
    expect((update.inputSchema as JsonSchema).properties!.exerciseId).toBeDefined();

    const list = tools.find((t) => t.name === 'list_exercises')!;
    const listProps = (list.inputSchema as JsonSchema).properties!;
    expect(listProps.place.enum).toEqual(['tonal', 'off-tonal']);
    expect(listProps.tracking.enum).toEqual(['reps', 'time']);
  });

  it('create_exercise stores an off-Tonal move as bodyweight, syncs it out, and lists it by place', async () => {
    const before = updatesSeen();
    const res = await callTool('create_exercise', {
      name: `${PREFIX}dumbbell row`,
      muscleGroup: 'Back',
      place: 'off-tonal',
      sides: 'one-side',
      notes: '  Flat back.  ',
    });
    expect(res.isError).toBe(false);
    const { status, exercise } = JSON.parse(res.text) as { status: string; exercise: ApiExercise };
    expect(status).toBe('created');
    expect(exercise).toMatchObject({
      name: `${PREFIX}dumbbell row`,
      muscleGroup: 'Back',
      accessory: 'BODYWEIGHT',
      place: 'off-tonal',
      tracking: 'reps',
      sides: 'one-side',
      catalogKey: null,
    });
    const stored = await prisma.exercise.findUniqueOrThrow({ where: { id: exercise.id } });
    expect(stored).toMatchObject({ place: 'off-tonal', tracking: 'reps', unilateral: true, notes: 'Flat back.' });
    // Web clients refresh, and the Tonal is poked to sync, as after a REST create.
    await until('exercises_updated', () => updatesSeen() > before);

    const offTonal = JSON.parse((await callTool('list_exercises', { place: 'off-tonal' })).text) as ApiExercise[];
    expect(offTonal.every((e) => e.place === 'off-tonal')).toBe(true);
    expect(offTonal.map((e) => e.name)).toEqual(expect.arrayContaining(['Push-Up', `${PREFIX}dumbbell row`]));
    const plank = await callTool('create_exercise', {
      name: `${PREFIX}plank`,
      muscleGroup: 'Core',
      place: 'off-tonal',
      tracking: 'time',
    });
    expect(plank.isError).toBe(false);
    const timed = JSON.parse((await callTool('list_exercises', { tracking: 'time' })).text) as ApiExercise[];
    expect(timed.every((e) => e.tracking === 'time')).toBe(true);
    expect(timed.map((e) => e.name)).toContain(`${PREFIX}plank`);
    expect(timed.map((e) => e.name)).not.toContain(`${PREFIX}dumbbell row`);
  });

  it('create_exercise keeps a named attachment and stores a Tonal move with its arm positions', async () => {
    const res = await callTool('create_exercise', {
      name: `${PREFIX}cable crunch`,
      muscleGroups: ['Core', 'Full Body'],
      accessory: 'ROPE',
      recommendedHeight: 9,
      allowedHeights: [8, 9],
    });
    expect(res.isError).toBe(false);
    const { exercise } = JSON.parse(res.text) as { exercise: ApiExercise };
    expect(exercise).toMatchObject({ accessory: 'ROPE', place: 'tonal', muscleGroup: 'Core', recommendedHeight: 9 });
    expect(exercise.allowedHeights).toEqual([8, 9]);
  });

  it('create_exercise refuses a name in use instead of overwriting that exercise', async () => {
    const bench = await prisma.exercise.findUniqueOrThrow({ where: { name: 'Bench Press' } });
    const res = await callTool('create_exercise', { name: 'Bench Press', muscleGroup: 'Legs', place: 'off-tonal' });
    expect(res.isError).toBe(true);
    expect(res.text).toContain('already exists');
    expect(res.text).toContain(bench.id);
    const after = await prisma.exercise.findUniqueOrThrow({ where: { id: bench.id } });
    expect(after).toMatchObject({ muscleGroup: bench.muscleGroup, place: bench.place, accessory: bench.accessory });
  });

  it('create_exercise restores a deleted exercise with that name instead of failing on it', async () => {
    const old = await prisma.exercise.create({
      data: { name: `${PREFIX}farmer carry`, muscleGroup: 'Full Body', deletedAt: new Date() },
    });
    const res = await callTool('create_exercise', {
      name: `${PREFIX}farmer carry`,
      muscleGroup: 'Full Body',
      place: 'off-tonal',
      tracking: 'time',
    });
    expect(res.isError).toBe(false);
    const { exercise } = JSON.parse(res.text) as { exercise: ApiExercise };
    expect(exercise.id).toBe(old.id);
    expect(exercise).toMatchObject({ place: 'off-tonal', tracking: 'time', accessory: 'BODYWEIGHT' });
    expect((await prisma.exercise.findUniqueOrThrow({ where: { id: old.id } })).deletedAt).toBeNull();
  });

  it('create_exercise checks its input as REST does', async () => {
    const noGroup = await callTool('create_exercise', { name: `${PREFIX}no group` });
    expect(noGroup.isError).toBe(true);
    expect(noGroup.text).toContain('muscleGroup or muscleGroups is required');

    const outside = await callTool('create_exercise', {
      name: `${PREFIX}bad set`,
      muscleGroup: 'Arms',
      recommendedHeight: 3,
      allowedHeights: [5, 6],
    });
    expect(outside.isError).toBe(true);
    expect(outside.text).toContain('recommendedHeight 3 must be one of allowedHeights');

    const badMedia = await callTool('create_exercise', {
      name: `${PREFIX}bad media`,
      muscleGroup: 'Arms',
      mediaUrl: 'javascript:alert(1)',
    });
    expect(badMedia.isError).toBe(true);
    expect(badMedia.text).toContain('mediaUrl');

    const stored = await prisma.exercise.count({
      where: { name: { in: [`${PREFIX}no group`, `${PREFIX}bad set`, `${PREFIX}bad media`] } },
    });
    expect(stored).toBe(0);
  });

  it('update_exercise changes only the fields given', async () => {
    const created = await prisma.exercise.findUniqueOrThrow({ where: { name: `${PREFIX}dumbbell row` } });
    const before = updatesSeen();
    const res = await callTool('update_exercise', { exerciseId: created.id, tracking: 'time', notes: null });
    expect(res.isError).toBe(false);
    const { status, exercise } = JSON.parse(res.text) as { status: string; exercise: ApiExercise };
    expect(status).toBe('updated');
    expect(exercise).toMatchObject({
      tracking: 'time',
      place: 'off-tonal',
      accessory: 'BODYWEIGHT',
      sides: 'one-side',
    });
    expect((await prisma.exercise.findUniqueOrThrow({ where: { id: created.id } })).notes).toBeNull();
    await until('exercises_updated', () => updatesSeen() > before);

    const back = await callTool('update_exercise', { exerciseId: created.id, place: 'tonal', accessory: 'HANDLES' });
    expect(JSON.parse(back.text).exercise).toMatchObject({ place: 'tonal', accessory: 'HANDLES', tracking: 'time' });
  });

  it('update_exercise refuses an unknown exercise and a name in use', async () => {
    const missing = await callTool('update_exercise', {
      exerciseId: '00000000-0000-4000-8000-000000000000',
      tracking: 'time',
    });
    expect(missing.isError).toBe(true);
    expect(missing.text).toContain('Exercise not found');

    const created = await prisma.exercise.findUniqueOrThrow({ where: { name: `${PREFIX}cable crunch` } });
    const taken = await callTool('update_exercise', { exerciseId: created.id, name: 'Bench Press' });
    expect(taken.isError).toBe(true);
    expect(taken.text).toContain('An exercise named "Bench Press" already exists');
    expect((await prisma.exercise.findUniqueOrThrow({ where: { id: created.id } })).name).toBe(`${PREFIX}cable crunch`);
  });
});

describe('stdio MCP exercise refresh notification', () => {
  const STDIO_PREFIX = 'MCP Stdio Ex ';
  const received: Array<Record<string, unknown>> = [];
  const syncReceived: Array<Record<string, unknown>> = [];
  let srv: SwonalServerHandle;
  let baseUrl: string;
  let browser: WebSocket;
  let syncClient: WebSocket;
  let tmpDir: string;
  let settingsFile: string;
  let prevSettingsFile: string | undefined;
  let prevServerUrl: string | undefined;
  let prevPort: string | undefined;

  async function until(what: string, condition: () => boolean, timeoutMs = 4000) {
    const deadline = Date.now() + timeoutMs;
    while (!condition()) {
      if (Date.now() > deadline) throw new Error(`timed out waiting for ${what}`);
      await new Promise((r) => setTimeout(r, 20));
    }
  }

  const updatesSeen = () => received.filter((m) => m.type === 'exercises_updated').length;
  const syncPokesSeen = () => syncReceived.filter((m) => m.type === 'sync_poke').length;

  beforeAll(async () => {
    prevSettingsFile = process.env.SWONAL_SETTINGS_FILE;
    prevServerUrl = process.env.SWONAL_SERVER_URL;
    prevPort = process.env.PORT;

    tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'swonal-mcp-stdio-'));
    settingsFile = path.join(tmpDir, 'swonal-settings.json');
    process.env.SWONAL_SETTINGS_FILE = settingsFile;
    invalidateRuntimeSettingsCache();

    srv = await createSwonalServer({ port: 0, connectDaemonWs: false });
    baseUrl = `http://127.0.0.1:${srv.port}`;

    browser = new WebSocket(`ws://127.0.0.1:${srv.port}/ws`);
    browser.on('message', (data) => received.push(JSON.parse(data.toString()) as Record<string, unknown>));
    await new Promise<void>((resolve) => browser.on('open', () => resolve()));

    syncClient = new WebSocket(`ws://127.0.0.1:${srv.port}/ws/sync`);
    syncClient.on('message', (data) => syncReceived.push(JSON.parse(data.toString()) as Record<string, unknown>));
    await new Promise<void>((resolve) => syncClient.on('open', () => resolve()));
  });

  beforeEach(() => {
    // Reset runtime settings to unauthenticated defaults before each test.
    fs.writeFileSync(settingsFile, JSON.stringify({}), 'utf8');
    invalidateRuntimeSettingsCache();
    delete process.env.SWONAL_SERVER_URL;
    delete process.env.PORT;
  });

  afterAll(async () => {
    syncClient.close();
    browser.close();
    await prisma.exercise.deleteMany({ where: { name: { startsWith: STDIO_PREFIX } } });
    await srv.close();
    await prisma.$disconnect();

    if (prevSettingsFile === undefined) delete process.env.SWONAL_SETTINGS_FILE;
    else process.env.SWONAL_SETTINGS_FILE = prevSettingsFile;
    if (prevServerUrl === undefined) delete process.env.SWONAL_SERVER_URL;
    else process.env.SWONAL_SERVER_URL = prevServerUrl;
    if (prevPort === undefined) delete process.env.PORT;
    else process.env.PORT = prevPort;
    invalidateRuntimeSettingsCache();
    fs.rmSync(tmpDir, { recursive: true, force: true });
  });

  it('notifies the running server from the stdio entrypoint on create_exercise and update_exercise', async () => {
    const tsxCli = path.resolve(__dirname, '../node_modules/tsx/dist/cli.mjs');
    const stdioEntry = path.resolve(__dirname, '../src/server/mcp/stdio.ts');
    const childEnv: Record<string, string> = {};
    for (const [k, v] of Object.entries(process.env)) {
      if (v !== undefined) childEnv[k] = v;
    }
    childEnv.SWONAL_SKIP_DOTENV = '1';
    childEnv.SWONAL_SERVER_URL = baseUrl;
    childEnv.SWONAL_SETTINGS_FILE = settingsFile;

    const client = new Client({ name: 'mcp-stdio-e2e-test', version: '1.0.0' });
    const transport = new StdioClientTransport({
      command: process.execPath,
      args: [tsxCli, stdioEntry],
      cwd: path.resolve(__dirname, '..'),
      env: childEnv,
      stderr: 'pipe',
    });
    await client.connect(transport);
    try {
      const beforeCreate = updatesSeen();
      const beforePoke = syncPokesSeen();
      const createdRes = await client.callTool({
        name: 'create_exercise',
        arguments: {
          name: `${STDIO_PREFIX}band pull-apart`,
          muscleGroup: 'Back',
          place: 'off-tonal',
        },
      });
      expect(createdRes.isError).toBeFalsy();
      const created = JSON.parse((createdRes.content as Array<{ text: string }>)[0].text) as {
        status: string;
        exercise: ApiExercise;
      };
      expect(created.status).toBe('created');
      await until('exercises_updated after stdio create', () => updatesSeen() > beforeCreate);
      await until('sync_poke after stdio create', () => syncPokesSeen() > beforePoke);

      const beforeUpdate = updatesSeen();
      const updatedRes = await client.callTool({
        name: 'update_exercise',
        arguments: {
          exerciseId: created.exercise.id,
          tracking: 'time',
        },
      });
      expect(updatedRes.isError).toBeFalsy();
      await until('exercises_updated after stdio update', () => updatesSeen() > beforeUpdate);

      const user = await prisma.user.create({ data: { name: 'Stdio program lifter' } });
      try {
        const template = await prisma.workoutTemplate.create({
          data: { userId: user.id, name: 'Stdio workout', blocksJson: '[]' },
        });
        const beforeProgram = received.length;
        const previousPokes = syncPokesSeen();
        const program = await client.callTool({
          name: 'create_training_program',
          arguments: { userId: user.id, name: 'Stdio plan', weeks: [[template.id]] },
        });
        expect(program.isError).toBeFalsy();
        await until('stdio templates_updated', () => received.slice(beforeProgram).some(m => m.type === 'templates_updated'));
        await until('stdio program sync poke', () => syncPokesSeen() > previousPokes);
      } finally {
        await prisma.user.delete({ where: { id: user.id } });
      }
    } finally {
      await client.close();
    }
  });

  it('notifies via PORT fallback and authenticates with apiToken when localhost trust is disabled', async () => {
    process.env.PORT = String(srv.port);

    const [clientTransport, serverTransport] = InMemoryTransport.createLinkedPair();
    const mcp = createSwonalMcpServer();
    const client = new Client({ name: 'mcp-no-options-test', version: '1.0.0' });
    await Promise.all([mcp.connect(serverTransport), client.connect(clientTransport)]);

    try {
      const beforePortFallback = updatesSeen();
      const createdRes = await client.callTool({
        name: 'create_exercise',
        arguments: {
          name: `${STDIO_PREFIX}port fallback`,
          muscleGroup: 'Core',
          place: 'off-tonal',
        },
      });
      expect(createdRes.isError).toBeFalsy();
      const created = JSON.parse((createdRes.content as Array<{ text: string }>)[0].text) as {
        exercise: ApiExercise;
      };
      await until('exercises_updated via PORT fallback', () => updatesSeen() > beforePortFallback);

      // Lock the server with passcode + disable localhost trust so only Bearer apiToken works.
      updateRuntimeSettings({
        authPasscodeHash: hashPasscode('2468'),
        authTrustLocalhost: false,
        householdApiToken: 'stdio-notify-secret',
      });
      const unauthRes = await fetch(`${baseUrl}/api/exercises/notify-updated`, { method: 'POST' });
      expect(unauthRes.status).toBe(401);
      expect((await fetch(`${baseUrl}/api/programs/notify-updated`, { method: 'POST' })).status).toBe(401);

      const beforeAuthedUpdate = updatesSeen();
      const updatedRes = await client.callTool({
        name: 'update_exercise',
        arguments: {
          exerciseId: created.exercise.id,
          notes: 'Hold 2s',
        },
      });
      expect(updatedRes.isError).toBeFalsy();
      await until('exercises_updated with apiToken', () => updatesSeen() > beforeAuthedUpdate);
    } finally {
      await client.close();
      await mcp.close();
    }
  });

  it('still persists exercise writes when no HTTP server is reachable', async () => {
    const unusedServer = http.createServer();
    await new Promise<void>((resolve) => unusedServer.listen(0, '127.0.0.1', () => resolve()));
    const closedPort = (unusedServer.address() as { port: number }).port;
    await new Promise<void>((resolve) => unusedServer.close(() => resolve()));

    process.env.SWONAL_SERVER_URL = `http://127.0.0.1:${closedPort}`;

    const [clientTransport, serverTransport] = InMemoryTransport.createLinkedPair();
    const mcp = createSwonalMcpServer();
    const client = new Client({ name: 'mcp-offline-stdio-test', version: '1.0.0' });
    await Promise.all([mcp.connect(serverTransport), client.connect(clientTransport)]);

    try {
      const createdRes = await client.callTool({
        name: 'create_exercise',
        arguments: {
          name: `${STDIO_PREFIX}offline write`,
          muscleGroup: 'Legs',
          place: 'off-tonal',
        },
      });
      expect(createdRes.isError).toBeFalsy();
      const created = JSON.parse((createdRes.content as Array<{ text: string }>)[0].text) as {
        exercise: ApiExercise;
      };

      const updatedRes = await client.callTool({
        name: 'update_exercise',
        arguments: {
          exerciseId: created.exercise.id,
          tracking: 'time',
        },
      });
      expect(updatedRes.isError).toBeFalsy();
      const stored = await prisma.exercise.findUniqueOrThrow({ where: { id: created.exercise.id } });
      expect(stored.tracking).toBe('time');
    } finally {
      await client.close();
      await mcp.close();
    }
  });
});
