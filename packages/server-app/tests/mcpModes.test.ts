import { afterAll, beforeAll, describe, expect, it } from 'vitest';
import { Client } from '@modelcontextprotocol/sdk/client/index.js';
import { SSEClientTransport } from '@modelcontextprotocol/sdk/client/sse.js';
import { prisma } from '../src/server/db';
import { createSwonalServer, SwonalServerHandle } from '../src/server/index';
import { createCustomWorkoutTemplate, WorkoutItemSchema } from '../src/server/mcp/mcpServer';
import { RESISTANCE_MODE_GUIDE, RESISTANCE_MODES } from '../src/server/mcp/resistanceModes';

type JsonSchema = {
  description?: string;
  enum?: string[];
  properties?: Record<string, JsonSchema>;
  items?: JsonSchema;
};

describe('MCP resistance mode guidance', () => {
  let srv: SwonalServerHandle;
  let client: Client;

  beforeAll(async () => {
    srv = await createSwonalServer({ port: 0, connectDaemonWs: false });
    client = new Client({ name: 'mcp-modes-test', version: '1.0.0' });
    await client.connect(new SSEClientTransport(new URL(`http://127.0.0.1:${srv.port}/mcp/sse`)));
  });

  afterAll(async () => {
    await client.close();
    await srv.close();
    await prisma.$disconnect();
  });

  it('the guide covers exactly the modes the workout item accepts', () => {
    expect([...WorkoutItemSchema.shape.mode.removeDefault().options]).toEqual([...RESISTANCE_MODES]);
    expect(Object.keys(RESISTANCE_MODE_GUIDE).sort()).toEqual([...RESISTANCE_MODES].sort());
    for (const m of RESISTANCE_MODES) {
      const g = RESISTANCE_MODE_GUIDE[m];
      expect(g.id).toBe(m);
      expect(g.whatItDoes.length).toBeGreaterThan(20);
      expect(g.modifierPct.meaning.length).toBeGreaterThan(5);
      // Only the modes whose percentage reaches the motor use it (daemon multiplier, kiosk effectiveModifierPct).
      expect(g.modifierPct.used).toBe(['eccentric', 'chains', 'smart_flex'].includes(m));
    }
    expect(RESISTANCE_MODE_GUIDE.eccentric.modifierPct.effectiveMax).toBe(60);
    expect(RESISTANCE_MODE_GUIDE.smart_flex.modifierPct.effectiveMax).toBe(60);
    expect(RESISTANCE_MODE_GUIDE.chains.modifierPct.effectiveMax).toBe(100);
  });

  it('serves swonal://modes listing every mode with its modifierPct rules', async () => {
    const listed = await client.listResources();
    expect(listed.resources.map((r) => r.uri)).toContain('swonal://modes');

    const read = await client.readResource({ uri: 'swonal://modes' });
    const doc = JSON.parse((read.contents[0] as { text: string }).text) as {
      modes: Array<{ id: string; modifierPct: { used: boolean; effectiveMax: number }; whatItDoes: string }>;
      programmingRules: string[];
      fields: Record<string, string>;
    };
    expect(doc.modes.map((m) => m.id)).toEqual([...RESISTANCE_MODES]);
    expect(doc.programmingRules.length).toBeGreaterThan(3);
    expect(Object.keys(doc.fields).sort()).toEqual(['accessory', 'mode', 'modifierPct', 'targetWeightLb', 'unit']);
    // The drop size is only swolectl's reading of the profile words, so it is not stated as a fact.
    const burnout = doc.modes.find((m) => m.id === 'burnout')!;
    expect(burnout.whatItDoes).toMatch(/drop size is not verified/);
    expect(burnout.whatItDoes).not.toMatch(/set to about 8%/);
  });

  it('describes mode, modifierPct, targetWeightLb and accessory in the workout tools', async () => {
    const { tools } = await client.listTools();
    for (const name of ['create_custom_workout', 'update_workout_template']) {
      const tool = tools.find((t) => t.name === name);
      expect(tool, name).toBeDefined();
      expect(tool!.description).toContain('swonal://modes');

      const blocks = (tool!.inputSchema as JsonSchema).properties!.blocks;
      const item = blocks.items!.properties!.items.items!.properties!;
      expect(item.mode.enum).toEqual([...RESISTANCE_MODES]);
      for (const m of RESISTANCE_MODES) {
        expect(item.mode.description, `${name} mode description names ${m}`).toContain(`${m}:`);
      }
      expect(item.modifierPct.description).toMatch(/percentage of targetWeightLb/);
      expect(item.targetWeightLb.description).toMatch(/not per arm/);
      expect(item.accessory.description).toMatch(/ANKLE_STRAPS/);
      // An item override wins even for ankle-strap and bodyweight moves (both engines' resolvers).
      expect(item.accessory.description).toMatch(/ankle-strap and bodyweight moves included/);
      expect(item.accessory.description).not.toMatch(/those exercises keep their own/);
      // A left-out unit is the lifter's setting, not LB.
      const unit = (tool!.inputSchema as JsonSchema).properties!.unit;
      expect(unit.description).toMatch(/lifter's own weight unit setting/);
      expect(item.targetWeightLb.description).toMatch(/unit is left out/);
      expect(item.targetWeightLb.description).not.toMatch(/In LB unless/);
    }
  });

  it('reads targetWeightLb in a KG lifter\'s unit when unit is left out, as the descriptions say', async () => {
    const exercise = await prisma.exercise.findFirstOrThrow({ where: { deletedAt: null } });
    const user = await prisma.user.create({ data: { name: 'Unit check', weightUnit: 'KG' } });
    const blocks = [
      {
        blockType: 'STRAIGHT_SET' as const,
        restSeconds: 60,
        items: [{ exerciseId: exercise.id, sets: 1, targetReps: 5, mode: 'standard' as const, modifierPct: 0, targetWeightLb: 40 }],
      },
    ];
    const implicit = await createCustomWorkoutTemplate({ userId: user.id, name: 'implicit', blocks });
    const explicit = await createCustomWorkoutTemplate({ userId: user.id, name: 'explicit', unit: 'LB', blocks });
    const weightOf = (t: { blocksJson: string }) => JSON.parse(t.blocksJson)[0].items[0].targetWeightLb as number;
    expect(weightOf(implicit)).toBe(88); // 40 kg, on the half-pound grid
    expect(weightOf(explicit)).toBe(40);
  });
});
