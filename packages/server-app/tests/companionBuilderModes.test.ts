import fs from 'node:fs';
import path from 'node:path';
import { afterAll, beforeAll, describe, expect, it } from 'vitest';
import { DEFAULT_USERS } from '../prisma/seed';
import { prisma } from '../src/server/db';
import { createSwonalServer, SwonalServerHandle } from '../src/server/index';
import { RESISTANCE_MODES } from '../src/server/mcp/resistanceModes';
import { COMPOSITE_MODES } from '../src/server/modeCombos';
import { EXPERIMENTAL_DYNAMIC_MODES } from '../src/client/src/types';
import { experimentalRoutineModeOptions, parseRoutineModes } from '../src/client/src/utils/routineModes';

// The Companion routine builder offers an experimental mode only where the server serving it saves one in a
// routine: the kiosk lists them in /api/state routineModes, server-app (whose routine validation refuses them)
// doesn't.
const EXPERIMENTAL_IDS = EXPERIMENTAL_DYNAMIC_MODES.map((m) => m.id);
// What the kiosk's /api/state sends (Units.ROUTINE_MODES).
const KIOSK_ROUTINE_MODES = ['standard', 'eccentric', 'chains', 'spotter', 'burnout', 'smart_flex', ...EXPERIMENTAL_IDS];

describe('server-app /api/state routineModes', () => {
  let srv: SwonalServerHandle;
  let baseUrl: string;
  let exerciseId: string;
  const createdTemplateIds: string[] = [];

  beforeAll(async () => {
    srv = await createSwonalServer({ port: 0, connectDaemonWs: false });
    baseUrl = `http://127.0.0.1:${srv.port}`;
    exerciseId = (await prisma.exercise.findFirstOrThrow({ where: { deletedAt: null } })).id;
  });

  afterAll(async () => {
    if (createdTemplateIds.length > 0) {
      await prisma.workoutTemplate.deleteMany({ where: { id: { in: createdTemplateIds } } });
    }
    await srv.close();
    await prisma.$disconnect();
  });

  async function stateRoutineModes(): Promise<unknown> {
    const res = await fetch(`${baseUrl}/api/state`);
    expect(res.status).toBe(200);
    return ((await res.json()) as { routineModes?: unknown }).routineModes;
  }

  function saveRoutine(name: string, modes: readonly string[]): Promise<Response> {
    return fetch(`${baseUrl}/api/templates`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        userId: DEFAULT_USERS.USER_ONE_ID,
        name,
        unit: 'LB',
        blocks: [
          {
            blockType: 'CIRCUIT',
            restSeconds: 60,
            items: modes.map((mode) => ({
              exerciseId,
              sets: 3,
              targetReps: 10,
              mode,
              modifierPct: 25,
              targetWeightLb: 40,
            })),
          },
        ],
      }),
    });
  }

  it('lists the modes its routine validation accepts, the combined ones included, none experimental', async () => {
    const routineModes = await stateRoutineModes();
    expect(routineModes).toEqual([...RESISTANCE_MODES, ...COMPOSITE_MODES]);
    for (const id of EXPERIMENTAL_IDS) expect(routineModes, id).not.toContain(id);
  });

  it('saves a routine with a step in every listed mode', async () => {
    const routineModes = parseListedModes(await stateRoutineModes());
    expect(routineModes.length).toBeGreaterThan(0);
    const res = await saveRoutine('Every listed mode', routineModes);
    expect(res.status).toBe(201);
    const saved = (await res.json()) as { id: string; blocks: Array<{ items: Array<{ mode: string }> }> };
    createdTemplateIds.push(saved.id);
    expect(saved.blocks[0].items.map((item) => item.mode)).toEqual(routineModes);
  });

  it('refuses a routine with a step in any mode it does not list (why the builder must not offer one here)', async () => {
    const routineModes = parseListedModes(await stateRoutineModes());
    const notCombined = ['standard+spotter', 'spotter+burnout', 'chains+eccentric', 'bell_eccentric+spotter', 'CHAINS+BURNOUT'];
    const unlisted = [...EXPERIMENTAL_IDS, 'not_a_mode', ...notCombined].filter((mode) => !routineModes.includes(mode));
    expect(unlisted).toEqual([...EXPERIMENTAL_IDS, 'not_a_mode', ...notCombined]);
    const before = await prisma.workoutTemplate.count();
    for (const mode of unlisted) {
      const res = await saveRoutine(`Unlisted ${mode}`, ['standard', mode]);
      expect(res.status, mode).toBe(400);
    }
    expect(await prisma.workoutTemplate.count()).toBe(before);
  });
});

/** The listed modes as strings (independent of the client's parser, so these server tests stand on their own). */
function parseListedModes(raw: unknown): string[] {
  expect(Array.isArray(raw)).toBe(true);
  return (raw as unknown[]).filter((mode): mode is string => typeof mode === 'string');
}

describe('Companion builder: experimental mode choices', () => {
  it('reads routineModes from /api/state, ignoring anything but strings', () => {
    expect(parseRoutineModes(KIOSK_ROUTINE_MODES)).toEqual(KIOSK_ROUTINE_MODES);
    expect(parseRoutineModes(['standard', 7, null, 'chains'])).toEqual(['standard', 'chains']);
    expect(parseRoutineModes(undefined)).toEqual([]);
    expect(parseRoutineModes('standard')).toEqual([]);
  });

  it('offers every experimental mode on a kiosk with experimental modes on', () => {
    expect(experimentalRoutineModeOptions(true, KIOSK_ROUTINE_MODES, 'standard').map((m) => m.id)).toEqual(EXPERIMENTAL_IDS);
  });

  it('offers none on server-app, on an older kiosk that sends no list, or with experimental modes off', () => {
    expect(experimentalRoutineModeOptions(true, [...RESISTANCE_MODES, ...COMPOSITE_MODES], 'eccentric')).toEqual([]);
    expect(experimentalRoutineModeOptions(true, [], 'eccentric')).toEqual([]);
    expect(experimentalRoutineModeOptions(false, KIOSK_ROUTINE_MODES, 'eccentric')).toEqual([]);
  });

  it('still lists a step\'s own experimental mode so the Mode list shows what it holds', () => {
    expect(experimentalRoutineModeOptions(true, [...RESISTANCE_MODES], 'perturbation').map((m) => m.id)).toEqual(['perturbation']);
    expect(experimentalRoutineModeOptions(false, KIOSK_ROUTINE_MODES, 'reverse_chains').map((m) => m.id)).toEqual(['reverse_chains']);
  });
});

describe('Companion builder wiring: modes', () => {
  // No React test harness: pin the wiring from the source.
  const read = (rel: string) =>
    fs.readFileSync(path.resolve(__dirname, rel), 'utf8').replace(/\r\n/g, '\n');
  const view = read('../src/client/src/components/CompanionView.tsx');
  const hook = read('../src/client/src/hooks/useSwonalState.ts');

  it('lists only the experimental modes the serving server saves', () => {
    expect(view).toMatch(
      /const experimentalOptions = experimentalRoutineModeOptions\(\s*experimentalModesEnabled,\s*routineModes,\s*item\.mode\s*\);/
    );
    expect(view).toMatch(/\{experimentalOptions\.map\(\(m\) => \(\s*<option key=\{m\.id\} value=\{m\.id\}>/);
    // The routine builder's select no longer lists every experimental mode whenever they are turned on.
    expect(view).not.toMatch(
      /\{experimentalModesEnabled && \(\s*<optgroup label="Experimental \(Firmware ROM\)">\s*\{EXPERIMENTAL_DYNAMIC_MODES\.map\(\(m\) => \(\s*<option/
    );
  });

  it("marks a step's own experimental mode the server doesn't list", () => {
    expect(view).toContain(
      "{`[EXP] ${m.label}${routineModes.includes(m.id) ? '' : \" (can't save here)\"}`}"
    );
  });

  it('takes routineModes from the /api/state load', () => {
    expect(hook).toContain('setRoutineModes(parseRoutineModes(data.routineModes));');
    // ...and returns it from the hook (its last top-level return).
    const returned = hook.slice(hook.lastIndexOf('\n  return {'));
    expect(returned).toMatch(/\n {4}routineModes,\n/);
  });
});
