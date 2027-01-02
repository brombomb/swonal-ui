import { afterAll, beforeAll, describe, expect, it } from 'vitest';
import { Client } from '@modelcontextprotocol/sdk/client/index.js';
import { SSEClientTransport } from '@modelcontextprotocol/sdk/client/sse.js';
import { prisma } from '../src/server/db';
import { createSwonalServer, SwonalServerHandle } from '../src/server/index';
import { ACCESSORIES, AccessorySchema } from '../src/server/accessories';
import { ATTACHMENT_BUTTONS, accessoryLabel } from '../src/client/src/utils/accessoryLabels';

type ExerciseRow = { id: string; name: string; accessory: string };

describe('Ankle straps are a supported accessory', () => {
  let srv: SwonalServerHandle;
  let baseUrl: string;
  const exerciseIds: string[] = [];

  const send = (method: 'POST' | 'PATCH', path: string, body: unknown) =>
    fetch(`${baseUrl}${path}`, {
      method,
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(body),
    });

  async function createExercise(body: Record<string, unknown>): Promise<ExerciseRow> {
    const res = await send('POST', '/api/exercises', { muscleGroup: 'Legs', ...body });
    expect(res.status).toBe(201);
    const ex = (await res.json()) as ExerciseRow;
    exerciseIds.push(ex.id);
    return ex;
  }

  beforeAll(async () => {
    srv = await createSwonalServer({ port: 0, connectDaemonWs: false });
    baseUrl = `http://127.0.0.1:${srv.port}`;
  });

  afterAll(async () => {
    await prisma.exercise.deleteMany({ where: { id: { in: exerciseIds } } });
    await srv.close();
    await prisma.$disconnect();
  });

  it('lists ANKLE_STRAPS and PILATES_LOOPS with the other accessories the server accepts', () => {
    expect(ACCESSORIES).toEqual(['HANDLES', 'BAR', 'ROPE', 'ANKLE_STRAPS', 'PILATES_LOOPS', 'BODYWEIGHT']);
    expect(AccessorySchema.parse('ANKLE_STRAPS')).toBe('ANKLE_STRAPS');
    expect(AccessorySchema.parse('PILATES_LOOPS')).toBe('PILATES_LOOPS');
    expect(AccessorySchema.safeParse('ANKLE_STRAP').success).toBe(false);
    expect(AccessorySchema.safeParse('PILATES_LOOP').success).toBe(false);
  });

  it('POST /api/exercises accepts ANKLE_STRAPS', async () => {
    const ex = await createExercise({ name: 'Straps Test Hip Abduction', accessory: 'ANKLE_STRAPS' });
    expect(ex.accessory).toBe('ANKLE_STRAPS');
    const stored = await prisma.exercise.findUniqueOrThrow({ where: { id: ex.id } });
    expect(stored.accessory).toBe('ANKLE_STRAPS');
  });

  it('PATCH /api/exercises/:id can switch an exercise to ANKLE_STRAPS and back', async () => {
    const ex = await createExercise({ name: 'Straps Test Kickback', accessory: 'HANDLES' });
    const toStraps = await send('PATCH', `/api/exercises/${ex.id}`, { accessory: 'ANKLE_STRAPS' });
    expect(toStraps.status).toBe(200);
    expect(((await toStraps.json()) as ExerciseRow).accessory).toBe('ANKLE_STRAPS');
    const back = await send('PATCH', `/api/exercises/${ex.id}`, { accessory: 'HANDLES' });
    expect(((await back.json()) as ExerciseRow).accessory).toBe('HANDLES');
  });

  it('still rejects unknown accessories on create and update', async () => {
    const bad = await send('POST', '/api/exercises', {
      name: 'Straps Test Junk',
      muscleGroup: 'Legs',
      accessory: 'KETTLEBELL',
    });
    expect(bad.status).toBe(400);
    expect(await prisma.exercise.findUnique({ where: { name: 'Straps Test Junk' } })).toBeNull();

    const ex = await createExercise({ name: 'Straps Test Patch Junk', accessory: 'ANKLE_STRAPS' });
    const badPatch = await send('PATCH', `/api/exercises/${ex.id}`, { accessory: 'ankle straps' });
    expect(badPatch.status).toBe(400);
    const stored = await prisma.exercise.findUniqueOrThrow({ where: { id: ex.id } });
    expect(stored.accessory).toBe('ANKLE_STRAPS');
  });

  it('filters the catalog by ANKLE_STRAPS over REST and MCP', async () => {
    const ex = await createExercise({ name: 'Straps Test Donkey Kick', accessory: 'ANKLE_STRAPS' });

    const rest = await fetch(`${baseUrl}/api/exercises?accessory=ANKLE_STRAPS`);
    const restRows = (await rest.json()) as ExerciseRow[];
    expect(restRows.some((e) => e.id === ex.id)).toBe(true);
    expect(restRows.every((e) => e.accessory === 'ANKLE_STRAPS')).toBe(true);

    const client = new Client({ name: 'ankle-straps-test', version: '1.0.0' });
    await client.connect(new SSEClientTransport(new URL(`${baseUrl}/mcp/sse`)));
    try {
      const res = await client.callTool({
        name: 'list_exercises',
        arguments: { accessory: 'ANKLE_STRAPS' },
      });
      expect(res.isError).toBeFalsy();
      const rows = JSON.parse((res.content as Array<{ text: string }>)[0].text) as ExerciseRow[];
      expect(rows.some((e) => e.id === ex.id)).toBe(true);
      expect(rows.every((e) => e.accessory === 'ANKLE_STRAPS')).toBe(true);
    } finally {
      await client.close();
    }
  });

  it('labels ANKLE_STRAPS and PILATES_LOOPS for display and offers them as attachment buttons', () => {
    expect(ATTACHMENT_BUTTONS).toEqual(['BAR', 'HANDLES', 'ROPE', 'ANKLE_STRAPS', 'PILATES_LOOPS']);
    expect(accessoryLabel('ANKLE_STRAPS')).toBe('ANKLE STRAPS');
    expect(accessoryLabel('ANKLE_STRAPS', { short: true })).toBe('STRAPS');
    expect(accessoryLabel('PILATES_LOOPS')).toBe('PILATES LOOPS');
    expect(accessoryLabel('PILATES_LOOPS', { short: true })).toBe('LOOPS');
    expect(accessoryLabel('HANDLES')).toBe('HANDLES');
    expect(accessoryLabel('BODYWEIGHT', { short: true })).toBe('BODYWEIGHT');
  });

  it('POST/PATCH/filter REST and MCP accept PILATES_LOOPS', async () => {
    const ex = await createExercise({ name: 'Loops Test Leg Circles', accessory: 'PILATES_LOOPS' });
    expect(ex.accessory).toBe('PILATES_LOOPS');

    const toHandles = await send('PATCH', `/api/exercises/${ex.id}`, { accessory: 'HANDLES' });
    expect(toHandles.status).toBe(200);
    expect(((await toHandles.json()) as ExerciseRow).accessory).toBe('HANDLES');

    const toLoops = await send('PATCH', `/api/exercises/${ex.id}`, { accessory: 'PILATES_LOOPS' });
    expect(toLoops.status).toBe(200);
    expect(((await toLoops.json()) as ExerciseRow).accessory).toBe('PILATES_LOOPS');

    const rest = await fetch(`${baseUrl}/api/exercises?accessory=PILATES_LOOPS`);
    const restRows = (await rest.json()) as ExerciseRow[];
    expect(restRows.some((e) => e.id === ex.id)).toBe(true);
    expect(restRows.every((e) => e.accessory === 'PILATES_LOOPS')).toBe(true);

    const client = new Client({ name: 'pilates-loops-test', version: '1.0.0' });
    await client.connect(new SSEClientTransport(new URL(`${baseUrl}/mcp/sse`)));
    try {
      const res = await client.callTool({
        name: 'list_exercises',
        arguments: { accessory: 'PILATES_LOOPS' },
      });
      expect(res.isError).toBeFalsy();
      const rows = JSON.parse((res.content as Array<{ text: string }>)[0].text) as ExerciseRow[];
      expect(rows.some((e) => e.id === ex.id)).toBe(true);
      expect(rows.every((e) => e.accessory === 'PILATES_LOOPS')).toBe(true);
    } finally {
      await client.close();
    }
  });
});
