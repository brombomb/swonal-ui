import { afterAll, beforeAll, describe, expect, it } from 'vitest';
import WebSocket from 'ws';
import { Client } from '@modelcontextprotocol/sdk/client/index.js';
import { SSEClientTransport } from '@modelcontextprotocol/sdk/client/sse.js';
import { prisma } from '../src/server/db';
import { createSwonalServer, SwonalServerHandle } from '../src/server/index';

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
    // An agent is told what an off-Tonal step still does on the Tonal, and to program it light.
    expect(props.place.description).toMatch(/targetWeightLb is still set on the motor/);
    expect(props.place.description).toMatch(/5 lb minimum/);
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
