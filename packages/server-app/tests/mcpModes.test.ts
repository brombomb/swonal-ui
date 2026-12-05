import { afterAll, beforeAll, describe, expect, it } from 'vitest';
import { Client } from '@modelcontextprotocol/sdk/client/index.js';
import { SSEClientTransport } from '@modelcontextprotocol/sdk/client/sse.js';
import { prisma } from '../src/server/db';
import { createSwonalServer, SwonalServerHandle } from '../src/server/index';
import { WorkoutItemSchema } from '../src/server/mcp/mcpServer';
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
    expect(Object.keys(doc.fields).sort()).toEqual(['accessory', 'mode', 'modifierPct', 'targetWeightLb']);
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
    }
  });
});
