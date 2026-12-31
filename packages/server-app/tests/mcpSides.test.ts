import { afterAll, beforeAll, describe, expect, it } from 'vitest';
import { Client } from '@modelcontextprotocol/sdk/client/index.js';
import { SSEClientTransport } from '@modelcontextprotocol/sdk/client/sse.js';
import { prisma } from '../src/server/db';
import { createSwonalServer, SwonalServerHandle } from '../src/server/index';
import { getExercisesCatalog } from '../src/server/mcp/mcpServer';
import { getWorkoutHistory, likelyBothSides } from '../src/server/services/workoutHistory';
import { SIDES } from '../src/server/utils/exerciseFields';

type JsonSchema = {
  description?: string;
  enum?: string[];
  properties?: Record<string, JsonSchema>;
  items?: JsonSchema;
};
type Row = { id: string; name: string; sides: string; unilateral: boolean };

const PREFIX = 'Sides Test ';

describe('MCP guidance for exercise sides (together, alternating, one-side)', () => {
  let srv: SwonalServerHandle;
  let client: Client;
  let userId: string;

  beforeAll(async () => {
    srv = await createSwonalServer({ port: 0, connectDaemonWs: false });
    client = new Client({ name: 'mcp-sides-test', version: '1.0.0' });
    await client.connect(new SSEClientTransport(new URL(`http://127.0.0.1:${srv.port}/mcp/sse`)));
    userId = (await prisma.user.create({ data: { name: 'Sides Lifter' } })).id;
  });

  afterAll(async () => {
    await prisma.setLog.deleteMany({ where: { session: { userId } } });
    await prisma.workoutSession.deleteMany({ where: { userId } });
    await prisma.user.delete({ where: { id: userId } });
    await prisma.exercise.deleteMany({ where: { name: { startsWith: PREFIX } } });
    await client.close();
    await srv.close();
    await prisma.$disconnect();
  });

  async function listExercises(args: Record<string, unknown>): Promise<Row[]> {
    const res = await client.callTool({ name: 'list_exercises', arguments: args });
    expect(res.isError).toBeFalsy();
    return JSON.parse((res.content as Array<{ text: string }>)[0].text) as Row[];
  }

  it('list_exercises explains every sides value and offers a sides filter', async () => {
    const { tools } = await client.listTools();
    const tool = tools.find((t) => t.name === 'list_exercises')!;
    for (const s of SIDES) expect(tool.description, s).toContain(`${s} = `);
    expect(tool.description).toMatch(/alternating = .*total for both sides/);
    expect(tool.description).toMatch(/one-side = .*each set runs Side 1, then Side 2.*targetReps is the reps for each side/);
    const sides = (tool.inputSchema as JsonSchema).properties!.sides;
    expect(sides.enum).toEqual([...SIDES]);
    expect(sides.description).toMatch(/sides value/);
  });

  it('filters by the effective sides, so a row with no stored sides follows unilateral', async () => {
    const oldOneArm = await prisma.exercise.create({
      data: { name: `${PREFIX}old one-arm row`, muscleGroup: 'Back', unilateral: true },
    });
    const oldTwoArm = await prisma.exercise.create({
      data: { name: `${PREFIX}old two-arm row`, muscleGroup: 'Back', unilateral: false },
    });

    const oneSide = await listExercises({ sides: 'one-side' });
    expect(oneSide.length).toBeGreaterThan(0);
    expect(oneSide.every((e) => e.sides === 'one-side' && e.unilateral)).toBe(true);
    expect(oneSide.map((e) => e.name)).toEqual(expect.arrayContaining(['Pallof Press', oldOneArm.name]));

    const alternating = await listExercises({ sides: 'alternating' });
    expect(alternating.every((e) => e.sides === 'alternating')).toBe(true);
    expect(alternating.map((e) => e.name)).toContain('Resisted Dead Bug');
    expect(alternating.map((e) => e.name)).not.toContain('Pallof Press');

    const together = await getExercisesCatalog({ sides: 'together' });
    expect(together.every((e) => e.sides === 'together' && !e.unilateral)).toBe(true);
    expect(together.map((e) => e.name)).toContain(oldTwoArm.name);

    // Combines with the other filters; no filter still lists everything.
    const backOneSide = await listExercises({ sides: 'one-side', muscleGroup: 'Back' });
    expect(backOneSide.every((e) => e.sides === 'one-side')).toBe(true);
    expect(backOneSide.map((e) => e.name)).toContain(oldOneArm.name);
    const all = await getExercisesCatalog();
    expect(all.length).toBe(oneSide.length + alternating.length + together.length);

    const bad = await client.callTool({ name: 'list_exercises', arguments: { sides: 'both' } });
    expect(bad.isError).toBe(true);
  });

  it('the routine tools say a one-side item runs both sides per set and how to opt out', async () => {
    const { tools } = await client.listTools();
    for (const name of ['create_custom_workout', 'update_workout_template']) {
      const tool = tools.find((t) => t.name === name);
      expect(tool, name).toBeDefined();
      expect(tool!.description).toMatch(/alternating targetReps counts both sides/);
      // Per-side steps: a one-side move is listed once and runs both sides; the old "add it twice" advice is gone.
      expect(tool!.description).toMatch(/List a one-side move .* once: each of its sets runs both sides automatically/);
      expect(tool!.description).toMatch(/Don't add it twice for the two sides/);
      expect(tool!.description).toMatch(/perSide: false on the item to train one side only/);
      expect(tool!.description).not.toMatch(/SUPERSET or CIRCUIT block/);

      const blocks = (tool!.inputSchema as JsonSchema).properties!.blocks;
      const item = blocks.items!.properties!.items.items!.properties!;
      expect(item.targetReps.description).toMatch(/alternating = total for both sides/);
      expect(item.targetReps.description).toMatch(/one-side = the reps for EACH side: every set runs Side 1, then Side 2/);
      expect(item.perSide.description).toMatch(/false = one side only/);
    }
    const catalog = (await client.listResources()).resources.find((r) => r.uri === 'swonal://exercises/catalog');
    expect(catalog?.description).toMatch(/sides: together, alternating/);
  });

  it('get_workout_history marks alternating and one-side exercises and explains their reps', async () => {
    const ex = async (name: string) => (await prisma.exercise.findFirstOrThrow({ where: { name, deletedAt: null } })).id;
    const deadBug = await ex('Resisted Dead Bug');
    const pallof = await ex('Pallof Press');
    const bench = await ex('Bench Press');
    const t0 = Date.UTC(2026, 11, 6, 17, 0, 0);
    await prisma.workoutSession.create({
      data: {
        userId,
        startedAt: new Date(t0),
        completedAt: new Date(t0 + 20 * 60_000),
        totalVolume: 0,
        setLogs: {
          create: [
            [bench, 1, 10],
            [deadBug, 1, 12],
            [pallof, 1, 10],
            [pallof, 1, 10],
          ].map(([exerciseId, setNumber, reps], i) => ({
            exerciseId: exerciseId as string,
            setNumber: setNumber as number,
            weightLb: 20,
            repsCompleted: reps as number,
            volumeLb: 20 * (reps as number),
            mode: 'standard',
            timestamp: new Date(t0 + (3 + i * 2) * 60_000),
          })),
        },
      },
    });

    const history = await getWorkoutHistory({ userId });
    const exercises = history.sessions[0].exercises as Array<{ name: string; sides?: string; setsDone: number }>;
    const byName = new Map(exercises.map((e) => [e.name, e]));
    expect(byName.get('Resisted Dead Bug')?.sides).toBe('alternating');
    expect(byName.get('Pallof Press')).toMatchObject({ sides: 'one-side', setsDone: 2 });
    expect(byName.get('Bench Press')).not.toHaveProperty('sides');
    expect(history.notes.sides).toMatch(/Alternating reps are the total for both sides/);
    expect(history.notes.sides).toMatch(/about twice its\s+target \(1\.8x or more\) likely covers both sides in one step/);
    expect(history.notes.sides).toMatch(/likelyBothSides: true.*left out of the too-easy signals/);
  });

  it('likelyBothSides flags only one-side sets at 1.8x their target or more', () => {
    expect(likelyBothSides('one-side', 20, 10)).toBe(true);
    expect(likelyBothSides('one-side', 18, 10)).toBe(true);
    expect(likelyBothSides('one-side', 17, 10)).toBe(false);
    expect(likelyBothSides('one-side', 9, 5)).toBe(true);
    expect(likelyBothSides('one-side', 20, null)).toBe(false);
    expect(likelyBothSides('alternating', 24, 12)).toBe(false);
    expect(likelyBothSides('together', 20, 10)).toBe(false);
    expect(likelyBothSides(undefined, 20, 10)).toBe(false);
    // A set with a side is one side of a per-side step by definition: never flagged.
    expect(likelyBothSides('one-side', 20, 10, 1)).toBe(false);
    expect(likelyBothSides('one-side', 20, 10, 2)).toBe(false);
    expect(likelyBothSides('one-side', 20, 10, null)).toBe(true);
  });

  it('get_workout_history does not read a one-side set at about twice its target as too easy', async () => {
    const ex = async (name: string) => (await prisma.exercise.findFirstOrThrow({ where: { name, deletedAt: null } })).id;
    const pallof = await ex('Pallof Press');
    const bench = await ex('Bench Press');
    const logSession = async (t0: number, rows: Array<[string, number, number, number]>) =>
      (
        await prisma.workoutSession.create({
          data: {
            userId,
            startedAt: new Date(t0),
            completedAt: new Date(t0 + 20 * 60_000),
            totalVolume: 0,
            setLogs: {
              create: rows.map(([exerciseId, setNumber, reps, targetReps], i) => ({
                exerciseId,
                setNumber,
                weightLb: 20,
                repsCompleted: reps,
                targetReps,
                volumeLb: 20 * reps,
                mode: 'standard',
                timestamp: new Date(t0 + (3 + i * 2) * 60_000),
              })),
            },
          },
        })
      ).id;
    // Older: the doubled one-side set is the last Pallof set.
    const lastDoubled = await logSession(Date.UTC(2026, 10, 1, 17), [
      [pallof, 1, 10, 10],
      [pallof, 2, 20, 10],
    ]);
    // Newer: a doubled set first, then a one-side set with 5 extra reps (below 1.8x), and a together control.
    const mixed = await logSession(Date.UTC(2026, 10, 2, 17), [
      [bench, 1, 12, 10],
      [pallof, 1, 20, 10],
      [pallof, 2, 15, 10],
    ]);

    type Ex = {
      name: string;
      sets: Array<{ reps: number; likelyBothSides?: true }>;
      extraReps?: { sets: number; total: number };
      lastSetSignal: { reading: string; extraReps: number; likelyBothSides?: true } | null;
    };
    type Session = {
      id: string;
      exercises: Ex[];
      effortSummary: string;
      effort: { repsVsTarget: Record<string, number> };
    };
    const history = await getWorkoutHistory({ userId, limit: 20 });
    const byId = new Map((history.sessions as unknown as Session[]).map((s) => [s.id, s]));
    const pallofIn = (s: Session) => s.exercises.find((e) => e.name === 'Pallof Press')!;

    const a = byId.get(lastDoubled)!;
    expect(pallofIn(a).sets).toEqual([
      expect.not.objectContaining({ likelyBothSides: true }),
      expect.objectContaining({ reps: 20, likelyBothSides: true }),
    ]);
    expect(pallofIn(a).lastSetSignal).toMatchObject({ extraReps: 10, likelyBothSides: true });
    expect(pallofIn(a).lastSetSignal!.reading).toMatch(/both sides in one step.*not too easy/);
    expect(pallofIn(a)).not.toHaveProperty('extraReps');
    expect(a.effort.repsVsTarget).toMatchObject({ compared: 2, hit: 2, over: 0, likelyBothSides: 1 });
    expect(a.effortSummary).not.toMatch(/too easy;|extra rep|went past target/);
    expect(a.effortSummary).toContain(
      '1 one-side set logged at about twice target, likely both sides in one step, not too easy (Pallof Press set 2: 20/10)'
    );

    const b = byId.get(mixed)!;
    expect(pallofIn(b).sets.map((s) => s.likelyBothSides ?? false)).toEqual([true, false]);
    expect(pallofIn(b).lastSetSignal).toMatchObject({ extraReps: 5, reading: 'likely too easy' });
    expect(pallofIn(b).lastSetSignal).not.toHaveProperty('likelyBothSides');
    expect(pallofIn(b).extraReps).toEqual({ sets: 1, total: 5 });
    expect(b.effort.repsVsTarget).toMatchObject({ compared: 3, over: 2, likelyBothSides: 1 });
    expect(b.effortSummary).toContain('2 sets went past target (+7 reps)');
    expect(b.effortSummary).toContain('(Pallof Press set 1: 20/10)');
    expect(b.effortSummary).toContain('Pallof Press last set 15/10: 5 extra reps, likely too easy');
  });
});
