import { afterAll, beforeAll, describe, expect, it } from 'vitest';
import { Client } from '@modelcontextprotocol/sdk/client/index.js';
import { SSEClientTransport } from '@modelcontextprotocol/sdk/client/sse.js';
import { prisma } from '../src/server/db';
import { createSwonalServer, SwonalServerHandle } from '../src/server/index';
import { createCustomWorkoutTemplate } from '../src/server/mcp/mcpServer';

type Item = { targetWeightLb: number };
type Block = { items: Item[] };
type ListedTemplate = { templateId: string; unit?: string; blocks?: Block[] };

const textOf = (res: unknown) => JSON.parse((res as { content: Array<{ text: string }> }).content[0].text);
const weightsOf = (blocks: Block[]) => blocks.flatMap((b) => b.items.map((i) => i.targetWeightLb));

// Routines store targetWeightLb in pounds whatever the lifter's unit, but update_workout_template reads
// a left-out unit as the lifter's own. The outputs must say "LB" so an AI's list -> update round trip
// doesn't turn a KG lifter's 45 lb into 45 kg (99 lb).
describe('MCP routine weights carry their unit (pounds)', () => {
  let srv: SwonalServerHandle;
  let client: Client;
  let userId: string;
  let templateId: string;

  beforeAll(async () => {
    srv = await createSwonalServer({ port: 0, connectDaemonWs: false });
    client = new Client({ name: 'mcp-routine-weight-unit-test', version: '1.0.0' });
    await client.connect(new SSEClientTransport(new URL(`http://127.0.0.1:${srv.port}/mcp/sse`)));

    const [first, second] = await prisma.exercise.findMany({ where: { deletedAt: null }, orderBy: { name: 'asc' }, take: 2 });
    const user = await prisma.user.create({ data: { name: 'KG lifter', weightUnit: 'KG' } });
    userId = user.id;
    const template = await createCustomWorkoutTemplate({
      userId,
      name: 'Pounds routine',
      unit: 'LB',
      blocks: [
        {
          blockType: 'STRAIGHT_SET',
          restSeconds: 60,
          items: [
            { exerciseId: first.id, sets: 3, targetReps: 10, mode: 'standard', modifierPct: 0, targetWeightLb: 45 },
            { exerciseId: second.id, sets: 2, targetReps: 8, mode: 'eccentric', modifierPct: 20, targetWeightLb: 62.5 },
          ],
        },
      ],
    });
    templateId = template.id;
  });

  afterAll(async () => {
    await client.close();
    await srv.close();
    await prisma.$disconnect();
  });

  const listed = async (): Promise<ListedTemplate> => {
    const body = textOf(
      await client.callTool({ name: 'list_workout_templates', arguments: { userId, includeBlocks: true } })
    ) as { templates: ListedTemplate[] };
    const row = body.templates.find((t) => t.templateId === templateId);
    expect(row).toBeDefined();
    return row!;
  };

  const storedWeights = async () =>
    weightsOf(JSON.parse((await prisma.workoutTemplate.findUniqueOrThrow({ where: { id: templateId } })).blocksJson));

  it('list_workout_templates marks the blocks it returns as pounds', async () => {
    const row = await listed();
    expect(row.unit).toBe('LB');
    expect(weightsOf(row.blocks!)).toEqual([45, 62.5]);

    // Without blocks there are no weights, so no unit either.
    const body = textOf(await client.callTool({ name: 'list_workout_templates', arguments: { userId } })) as {
      templates: ListedTemplate[];
    };
    const bare = body.templates.find((t) => t.templateId === templateId)!;
    expect(bare.blocks).toBeUndefined();
    expect(bare.unit).toBeUndefined();
  });

  it('a KG lifter\'s list -> update round trip with the listed unit keeps the weights', async () => {
    const row = await listed();
    const updated = textOf(
      await client.callTool({
        name: 'update_workout_template',
        arguments: { templateId, name: 'Pounds routine (edited)', unit: row.unit, blocks: row.blocks },
      })
    ) as { status: string };
    expect(updated.status).toBe('updated');
    expect(await storedWeights()).toEqual([45, 62.5]);
    expect(weightsOf((await listed()).blocks!)).toEqual([45, 62.5]);
  });

  it('queue_workout_for_session and the workouts resource mark their blocks as pounds', async () => {
    const queued = textOf(
      await client.callTool({ name: 'queue_workout_for_session', arguments: { userId, templateId } })
    ) as { status: string; unit?: string; blocks: Block[] };
    expect(queued.status).toBe('queued');
    expect(queued.unit).toBe('LB');
    expect(weightsOf(queued.blocks)).toEqual([45, 62.5]);

    const read = await client.readResource({ uri: `swonal://users/${userId}/workouts` });
    const doc = JSON.parse((read.contents[0] as { text: string }).text) as {
      templates: Array<{ id: string; unit?: string; blocks: Block[] }>;
    };
    const fromResource = doc.templates.find((t) => t.id === templateId)!;
    expect(fromResource.unit).toBe('LB');
    expect(weightsOf(fromResource.blocks)).toEqual([45, 62.5]);
  });

  it('the descriptions say returned weights are pounds and to send unit "LB" back', async () => {
    const { tools } = await client.listTools();
    const description = (name: string) => tools.find((t) => t.name === name)?.description ?? '';
    for (const name of ['list_workout_templates', 'queue_workout_for_session']) {
      expect(description(name), name).toMatch(/targetWeightLb in the returned blocks is in pounds \(unit "LB"\)/);
      expect(description(name), name).toMatch(/send unit "LB" with them to update_workout_template/);
    }
    expect(description('update_workout_template')).toMatch(
      /Blocks read back from list_workout_templates, queue_workout_for_session or swonal:\/\/users\/\{userId\}\/workouts are in pounds: send unit "LB"/
    );
    // Its unit is the display* fields' unit; the raw weights next to it are pounds.
    expect(description('get_user_strength_history')).toMatch(/unit .* is the unit of the display\* fields only/);
    expect(description('get_user_strength_history')).toMatch(/weightLb, targetWeightLb and volumeLb.* are always pounds/);

    for (const name of ['create_custom_workout', 'update_workout_template']) {
      const unit = (tools.find((t) => t.name === name)!.inputSchema as {
        properties: Record<string, { description?: string }>;
      }).properties.unit;
      expect(unit.description, name).toMatch(/blocks read back from list_workout_templates/);
    }

    const { resourceTemplates } = await client.listResourceTemplates();
    const workouts = resourceTemplates.find((r) => r.uriTemplate === 'swonal://users/{userId}/workouts');
    expect(workouts?.description).toMatch(/targetWeightLb in the returned blocks is in pounds/);
    expect(workouts?.description).toMatch(/set logs' weightLb, targetWeightLb and volumeLb are pounds too/);
  });
});
