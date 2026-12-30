import WebSocket from 'ws';
import { once } from 'node:events';
import { Client } from '@modelcontextprotocol/sdk/client/index.js';
import { SSEClientTransport } from '@modelcontextprotocol/sdk/client/sse.js';
import { mkdtempSync, readFileSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { expect, it, vi } from 'vitest';
import { upgradeLibrarySlots } from '../src/server/services/libraryEnrollment';
import { prisma } from '../src/server/db';
import { createSwonalServer } from '../src/server/index';

it('publishes through MCP, syncs and only enrolls when separately requested', async () => {
  const dir = mkdtempSync(join(tmpdir(), 'mcp-program-'));
  const path = join(dir, 'library.db');
  vi.stubEnv('SWONAL_PROGRAM_LIBRARY_DB', path);
  const server = await createSwonalServer({ port: 0, connectDaemonWs: false });
  const base = 'http://127.0.0.1:' + server.port;
  const client = new Client({ name: 'library-test', version: '1' });
  const call = async (name: string, args: Record<string, unknown>) => {
    const response = await client.callTool({ name, arguments: args });
    const text = (response.content as { text: string }[])[0].text;
    if (response.isError) throw Error(text);
    return JSON.parse(text);
  };
  const create = (input: Record<string, unknown>) => call('create_library_program', input);
  const browse = (input: Record<string, unknown>) => call('browse_program_library', input);
  try {
    await client.connect(new SSEClientTransport(new URL(base + '/mcp/sse')));
    const user = await prisma.user.create({ data: { name: 'Test lifter' } });
    const bench = await prisma.exercise.findFirstOrThrow({
      where: { catalogKey: 'bench-press', deletedAt: null },
    });
    await prisma.exercise.deleteMany({ where: { catalogKey: 'push-up' } });
    const workouts = [
      {
        key: 'A',
        title: 'Press',
        area: 'UPPER BODY',
        durationSeconds: 1200,
        steps: [
          {
            exerciseId: bench.id,
            reps: 8,
            sets: 2,
            setTargets: [{ reps: 8 }, { reps: 6, programLoadPct: 95, note: 'Pause', mode: 'chains' }],
            mode: 'eccentric+spotter',
            weightPercentage: 80,
            restSeconds: 45,
          },
          { catalogKey: 'push-up', seconds: 30 },
        ],
      },
    ];
    const input = {
      name: 'Shared strength',
      goals: ['Build Muscle'],
      weekdays: [1, 4],
      workouts,
      weeks: [
        ['A', 'A'],
        ['A', 'A'],
      ],
    };
    const before = await prisma.trainingProgram.count();
    const templates = await prisma.workoutTemplate.count();
    const result = await create(input);
    expect(result).toMatchObject({
      created: true,
      movementsAdded: 1,
      weeks: 2,
      workouts: 4,
      workoutsPerWeek: 2,
    });
    const libraryId = result.libraryId;
    expect(await create(input)).toMatchObject({ created: false, libraryId });
    expect(await prisma.trainingProgram.count()).toBe(before);
    expect(await prisma.workoutTemplate.count()).toBe(templates);
    expect(await browse({ goal: 'Build Muscle', bodyArea: 'UPPER BODY', maxMinutes: 20 })).toMatchObject({
      total: 1,
    });
    const days = (await browse({ id: libraryId })).results;
    expect(days.map((d: { number: number }) => d.number)).toEqual([1, 2, 3, 4]);
    const workoutId = days[0].workoutId;
    const rows = (await browse({ workoutId })).results;
    expect(rows).toHaveLength(5);
    expect(rows[0]).toMatchObject({ exerciseId: bench.id, reps: 8, weightPercentage: 80 });
    expect(rows[1]).toMatchObject({ matchMethod: 'rest', seconds: 45 });
    expect(rows[4]).toMatchObject({ catalogKey: 'push-up', seconds: 30 });
    const saved = readFileSync(path);
    for (const invalid of [
      { ...input, weeks: [['A'], ['A', 'A']] },
      { ...input, weekdays: [3, 3] },
      { name: 'Unavailable', weeks: [['missing']] },
      ...[
        { catalogKey: 'unknown', reps: 2 },
        { catalogKey: 'bench-press', sets: 2, setTargets: [{ reps: 10 }] },
        { catalogKey: 'bench-press', reps: 1, seconds: 3 },
        { catalogKey: 'push-up', mode: 'chains', reps: 2 },
        { catalogKey: 'bench-press', reps: 10, targetWeightLb: 85 },
      ].map((step) => ({ ...input, workouts: [{ ...workouts[0], steps: [step] }] })),
    ])
      await expect(create(invalid)).rejects.toThrow();
    expect(readFileSync(path).equals(saved)).toBe(true);
    const reuse = await create({ name: 'Short version', weeks: [[workoutId]] });
    expect(reuse.created).toBe(true);
    expect((await browse({})).total).toBe(2);
    const download = await fetch(base + '/api/sync/program-catalog/export', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify([libraryId]),
    });
    expect(download.status).toBe(200);
    vi.stubEnv('SWONAL_PROGRAM_LIBRARY_DB', join(dir, 'peer.db'));
    const upload = await fetch(base + '/api/program-library/import', {
      method: 'POST',
      headers: { 'Content-Type': 'application/octet-stream' },
      body: Buffer.from(await download.arrayBuffer()),
    });
    expect(await upload.json()).toMatchObject({ programs: 1, workouts: 1 });
    const browser = new WebSocket(base.replace('http:', 'ws:') + '/ws');
    const trainer = new WebSocket(base.replace('http:', 'ws:') + '/ws/sync');
    const events: string[] = [];
    const pokes: string[] = [];
    browser.on('message', data => events.push(JSON.parse(data.toString()).type));
    trainer.on('message', data => pokes.push(JSON.parse(data.toString()).type));
    try {
      await Promise.all([once(browser, 'open'), once(trainer, 'open')]);
      const prepared = await fetch(base + '/api/program-library/workouts', {
        method: 'POST', headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ userId: user.id, workoutId }),
      });
      expect(prepared.status).toBe(200);
      await vi.waitFor(() => {
        expect(events).toContain('templates_updated');
        expect(pokes).toContain('sync_poke');
      });
    } finally {
      browser.close();
      trainer.close();
    }
    const plan = await call('enroll_library_program', { userId: user.id, libraryId });
    expect(plan.weeks).toHaveLength(2);
    const template = await prisma.workoutTemplate.findUniqueOrThrow({ where: { id: plan.weeks[0][0] } });
    expect(JSON.parse(template.blocksJson)[0]).toMatchObject({
      restSeconds: 45,
      items: [
        {
          sets: 2,
          mode: 'eccentric+spotter',
          autoWeight: true,
          programLoadPct: 80,
          setTargets: [
            { reps: 8, programLoadPct: 80, restSeconds: 45 },
            { reps: 6, programLoadPct: 95, mode: 'chains', note: 'Pause' },
          ],
        },
      ],
    });
    // Recreate two pre-grouping slots, including a user-edited copy.
    const [block, ...tail] = JSON.parse(template.blocksJson);
    const { setTargets, ...baseItem } = block.items[0];
    const original = [
      { ...block, items: [{ ...baseItem, sets: 1 }] },
      {
        ...block,
        items: [
          {
            ...baseItem,
            sets: 1,
            targetReps: 6,
            programLoadPct: 95,
            note: 'Pause',
            mode: 'chains',
            sourceSet: setTargets[1].sourceSet,
          },
        ],
      },
      ...tail,
    ];
    const [first, edited] = plan.weeks[0];
    const save = (id: string) =>
      prisma.workoutTemplate.update({
        where: { id },
        data: { blocksJson: JSON.stringify(original) },
      });
    await save(first);
    original[0].items[0].targetReps = 15;
    await save(edited);
    await upgradeLibrarySlots();
    await upgradeLibrarySlots();
    const read = async (id: string) =>
      JSON.parse((await prisma.workoutTemplate.findUniqueOrThrow({ where: { id } })).blocksJson);
    expect(await read(first)).toEqual(JSON.parse(template.blocksJson));
    expect(await read(edited)).toEqual(original);
  } finally {
    await client.close();
    await server.close();
    vi.unstubAllEnvs();
    rmSync(dir, { recursive: true, force: true });
  }
});
