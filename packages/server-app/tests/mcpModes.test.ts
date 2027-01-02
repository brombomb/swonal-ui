import { afterAll, beforeAll, describe, expect, it } from 'vitest';
import { Client } from '@modelcontextprotocol/sdk/client/index.js';
import { SSEClientTransport } from '@modelcontextprotocol/sdk/client/sse.js';
import { prisma } from '../src/server/db';
import { createSwonalServer, SwonalServerHandle } from '../src/server/index';
import { createCustomWorkoutTemplate, WorkoutItemSchema } from '../src/server/mcp/mcpServer';
import { MODE_PROGRAMMING_RULES, RESISTANCE_MODE_GUIDE, RESISTANCE_MODES } from '../src/server/mcp/resistanceModes';
import { COMPOSITE_MODES } from '../src/server/modeCombos';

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

  it('the guide covers exactly the single modes the workout item accepts, besides the combined ones', () => {
    expect([...WorkoutItemSchema.shape.mode.removeDefault().options]).toEqual([...RESISTANCE_MODES, ...COMPOSITE_MODES]);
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
      expect(item.mode.enum).toEqual([...RESISTANCE_MODES, ...COMPOSITE_MODES]);
      for (const m of RESISTANCE_MODES) {
        expect(item.mode.description, `${name} mode description names ${m}`).toContain(`${m}:`);
      }
      for (const m of COMPOSITE_MODES) {
        expect(item.mode.description, `${name} mode description names ${m}`).toContain(m);
      }
      expect(item.modifierPct.description).toContain('chains+burnout: as chains');
      expect(item.modifierPct.description).toMatch(/percentage of targetWeightLb/);
      // Per arm, as the motor takes it; Smart Bar moves only display it doubled.
      expect(item.targetWeightLb.description).toMatch(/per arm: the weight each cable \(arm\) pulls/);
      expect(item.targetWeightLb.description).toMatch(/always send the per-arm number/);
      expect(item.targetWeightLb.description).not.toMatch(/not per arm/);
      expect(item.accessory.description).toMatch(/ANKLE_STRAPS/);
      expect(item.accessory.description).toMatch(/PILATES_LOOPS/);
      // An item override wins even for ankle-strap, pilates-loop and bodyweight moves (both engines' resolvers).
      expect(item.accessory.description).toMatch(/ankle-strap, pilates-loop and bodyweight moves included/);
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

describe('MCP workout items: combined modes', () => {
  const item = (mode: string) => ({
    exerciseId: '00000000-0000-4000-8000-000000000001',
    sets: 3,
    targetReps: 10,
    mode,
    modifierPct: 25,
    targetWeightLb: 40,
  });

  it('accepts each of the six combined modes as it is', () => {
    for (const mode of COMPOSITE_MODES) {
      const parsed = WorkoutItemSchema.safeParse(item(mode));
      expect(parsed.success, mode).toBe(true);
      expect(parsed.data?.mode, mode).toBe(mode);
    }
  });

  it('refuses other combinations and spellings', () => {
    for (const mode of ['standard+spotter', 'spotter+burnout', 'chains+eccentric', 'bell_eccentric+spotter', 'CHAINS+BURNOUT', 'chains + burnout']) {
      expect(WorkoutItemSchema.safeParse(item(mode)).success, mode).toBe(false);
    }
  });

  it('tells agents how to combine modes instead of that they cannot be', () => {
    const rules = MODE_PROGRAMMING_RULES.join('\n');
    expect(rules).not.toMatch(/Modes cannot be combined/);
    expect(rules).toContain('"chains+burnout"');
    expect(rules).toMatch(/Standard with an assistive mode is written as the assistive mode alone/);
    expect(rules).toMatch(/not been checked on a Tonal/);
  });
});
