import { afterAll, beforeAll, describe, expect, it } from 'vitest';
import { Client } from '@modelcontextprotocol/sdk/client/index.js';
import { SSEClientTransport } from '@modelcontextprotocol/sdk/client/sse.js';
import { prisma } from '../src/server/db';
import { createSwonalServer, SwonalServerHandle } from '../src/server/index';
import { getExercisesCatalog } from '../src/server/mcp/mcpServer';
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
    expect(tool.description).toMatch(/one-side = .*targetReps is per side/);
    const sides = (tool.inputSchema as JsonSchema).properties!.sides;
    expect(sides.enum).toEqual([...SIDES]);
    expect(sides.description).toMatch(/counts both sides/);
    expect(sides.description).toMatch(/per side/);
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

  it('the routine tools say how targetReps counts for alternating and one-side moves', async () => {
    const { tools } = await client.listTools();
    for (const name of ['create_custom_workout', 'update_workout_template']) {
      const tool = tools.find((t) => t.name === name);
      expect(tool, name).toBeDefined();
      expect(tool!.description).toMatch(/alternating targetReps is the total for both sides/);
      expect(tool!.description).toMatch(/one-side targetReps is per side/);
      // How to get both sides today: two items in a row in a SUPERSET or CIRCUIT block.
      expect(tool!.description).toMatch(/list it twice in a row as two items/);
      expect(tool!.description).toMatch(/SUPERSET or CIRCUIT/);

      const blocks = (tool!.inputSchema as JsonSchema).properties!.blocks;
      const item = blocks.items!.properties!.items.items!.properties!;
      expect(item.targetReps.description).toMatch(/alternating = total for both sides/);
      expect(item.targetReps.description).toMatch(/one-side = per side/);
    }
    const catalog = (await client.listResources()).resources.find((r) => r.uri === 'swonal://exercises/catalog');
    expect(catalog?.description).toMatch(/sides: together, alternating/);
  });

});
