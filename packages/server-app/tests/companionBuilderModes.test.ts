import fs from 'node:fs';
import path from 'node:path';
import { afterAll, beforeAll, describe, expect, it } from 'vitest';
import { DEFAULT_USERS } from '../prisma/seed';
import { prisma } from '../src/server/db';
import { createSwonalServer, SwonalServerHandle } from '../src/server/index';
import { RESISTANCE_MODES } from '../src/server/mcp/resistanceModes';
import { EXPERIMENTAL_DYNAMIC_MODES } from '../src/client/src/types';

// The Companion routine builder offers an experimental mode only where the server serving it saves one in a
// routine: the kiosk lists them in /api/state routineModes, server-app (whose routine validation refuses them)
// doesn't. Helpers are looked up by name (and the module loaded lazily) so a missing one fails its test rather
// than the whole file.
const routineModesModule: Record<string, unknown> = await import('../src/client/src/utils/routineModes').catch(
  () => ({})
);
type OptionsFn = (enabled: boolean, routineModes: readonly string[], stepMode: string) => Array<{ id: string }>;
function routineModesHelper<T>(name: string): T {
  const fn = routineModesModule[name];
  expect(typeof fn, `routineModes.${name}`).toBe('function');
  return fn as T;
}

const EXPERIMENTAL_IDS = EXPERIMENTAL_DYNAMIC_MODES.map((m) => m.id);
// What the kiosk's /api/state sends (Units.ROUTINE_MODES).
const KIOSK_ROUTINE_MODES = ['standard', 'eccentric', 'chains', 'spotter', 'burnout', 'smart_flex', ...EXPERIMENTAL_IDS];

describe('server-app /api/state routineModes', () => {
  let srv: SwonalServerHandle;
  let baseUrl: string;
  let exerciseId: string;

  beforeAll(async () => {
    srv = await createSwonalServer({ port: 0, connectDaemonWs: false });
    baseUrl = `http://127.0.0.1:${srv.port}`;
    exerciseId = (await prisma.exercise.findFirstOrThrow({ where: { deletedAt: null } })).id;
  });

  afterAll(async () => {
    await srv.close();
    await prisma.$disconnect();
  });

  it('lists the modes its routine validation accepts, none experimental', async () => {
    const res = await fetch(`${baseUrl}/api/state`);
    expect(res.status).toBe(200);
    const body = (await res.json()) as { routineModes?: unknown };
    expect(body.routineModes).toEqual([...RESISTANCE_MODES]);
    for (const id of EXPERIMENTAL_IDS) expect(body.routineModes, id).not.toContain(id);
  });

  it('refuses a routine with an experimental step (why the builder must not offer one here)', async () => {
    const before = await prisma.workoutTemplate.count();
    const res = await fetch(`${baseUrl}/api/templates`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        userId: DEFAULT_USERS.USER_ONE_ID,
        name: 'Experimental step',
        unit: 'LB',
        blocks: [
          {
            blockType: 'STRAIGHT_SET',
            restSeconds: 60,
            items: [
              { exerciseId, sets: 3, targetReps: 10, mode: 'bell_eccentric', modifierPct: 25, targetWeightLb: 40 },
            ],
          },
        ],
      }),
    });
    expect(res.status).toBe(400);
    expect(await prisma.workoutTemplate.count()).toBe(before);
  });
});

describe('Companion builder: experimental mode choices', () => {
  it('reads routineModes from /api/state, ignoring anything but strings', () => {
    const parse = routineModesHelper<(raw: unknown) => string[]>('parseRoutineModes');
    expect(parse(KIOSK_ROUTINE_MODES)).toEqual(KIOSK_ROUTINE_MODES);
    expect(parse(['standard', 7, null, 'chains'])).toEqual(['standard', 'chains']);
    expect(parse(undefined)).toEqual([]);
    expect(parse('standard')).toEqual([]);
  });

  it('offers every experimental mode on a kiosk with experimental modes on', () => {
    const options = routineModesHelper<OptionsFn>('experimentalRoutineModeOptions');
    expect(options(true, KIOSK_ROUTINE_MODES, 'standard').map((m) => m.id)).toEqual(EXPERIMENTAL_IDS);
  });

  it('offers none on server-app, on an older kiosk that sends no list, or with experimental modes off', () => {
    const options = routineModesHelper<OptionsFn>('experimentalRoutineModeOptions');
    expect(options(true, [...RESISTANCE_MODES], 'eccentric')).toEqual([]);
    expect(options(true, [], 'eccentric')).toEqual([]);
    expect(options(false, KIOSK_ROUTINE_MODES, 'eccentric')).toEqual([]);
  });

  it('still lists a step\'s own experimental mode so the Mode list shows what it holds', () => {
    const options = routineModesHelper<OptionsFn>('experimentalRoutineModeOptions');
    expect(options(true, [...RESISTANCE_MODES], 'perturbation').map((m) => m.id)).toEqual(['perturbation']);
    expect(options(false, KIOSK_ROUTINE_MODES, 'reverse_chains').map((m) => m.id)).toEqual(['reverse_chains']);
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

  it('takes routineModes from the /api/state load', () => {
    expect(hook).toContain('setRoutineModes(parseRoutineModes(data.routineModes));');
    expect(hook).toMatch(/\n {4}routineModes,\n {2}\};\n\}/);
  });
});
