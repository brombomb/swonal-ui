import fs from 'node:fs';
import path from 'node:path';
import { afterAll, beforeAll, describe, expect, it } from 'vitest';
import { prisma } from '../src/server/db';
import { createSwonalServer, SwonalServerHandle } from '../src/server/index';
import { NEW_LIFTER_SCREEN_PREFS } from '../src/server/utils/screenPrefs';
import {
  SetRepTracker,
  canOpenRepAdjuster,
  repAdjustPresets,
} from '../src/client/src/utils/setReps';
import {
  DEFAULT_WORKOUT_SCREEN,
  WorkoutScreenPrefs,
  modeOfCard,
  withCardMode,
} from '../src/client/src/utils/workoutScreen';
import {
  armDiagramHeaderText,
  shouldShowArmNumericLabels,
} from '../src/client/src/utils/armSetupDiagram';

describe('tap-to-adjust reps (web kiosk & companion)', () => {
  it('opens the rep adjuster only while weight is off', () => {
    expect(canOpenRepAdjuster(false)).toBe(true);
    expect(canOpenRepAdjuster(true)).toBe(false);
  });

  it('SetRepTracker.adjust applies +1/-1 and direct-tap deltas cleanly within bounds', () => {
    const tracker = new SetRepTracker();
    expect(tracker.setReps).toBe(0);
    expect(tracker.adjust(-1)).toBe(false);
    expect(tracker.adjust(1)).toBe(true);
    expect(tracker.setReps).toBe(1);
    expect(tracker.adjust(9)).toBe(true);
    expect(tracker.setReps).toBe(10);
    expect(tracker.adjust(-2)).toBe(true);
    expect(tracker.setReps).toBe(8);
    expect(tracker.adjust(500)).toBe(false);
    tracker.reset();
    expect(tracker.setReps).toBe(0);
    expect(tracker.adjustment).toBe(0);
  });

  it('builds compact direct-tap presets including routine target reps', () => {
    expect(repAdjustPresets(null)).toEqual([5, 8, 10, 12, 15]);
    expect(repAdjustPresets(10)).toEqual([5, 8, 10, 12, 15]);
    expect(repAdjustPresets(20)).toEqual([5, 8, 10, 12, 20]);
    expect(repAdjustPresets(6)).toEqual([6, 8, 10, 12, 15]);
  });

  it('wires centered Complete & Log Set and tap-to-adjust reps in KioskView and CompanionView', () => {
    const kiosk = fs.readFileSync(
      path.resolve(__dirname, '../src/client/src/components/KioskView.tsx'),
      'utf8'
    );
    const companion = fs.readFileSync(
      path.resolve(__dirname, '../src/client/src/components/CompanionView.tsx'),
      'utf8'
    );
    expect(kiosk).toContain('grid-cols-[1fr_auto_1fr]');
    expect(kiosk).toContain('aria-label="Adjust completed reps"');
    expect(kiosk).toContain('<RepAdjustDialog');
    expect(kiosk).toContain('setRepAdjustOpen(false)');

    expect(companion).toContain('aria-label="Adjust completed reps"');
    expect(companion).toContain('<RepAdjustDialog');
    expect(companion).toContain('if (frame.weight_enabled) setRepAdjustOpen(false)');
  });
});

describe('clean weight dial (cable travel bars shown for legacy profiles, hidden for new lifters)', () => {
  let srv: SwonalServerHandle;
  let baseUrl: string;
  const userIds: string[] = [];

  beforeAll(async () => {
    srv = await createSwonalServer({ port: 0, connectDaemonWs: false });
    baseUrl = `http://127.0.0.1:${srv.port}`;
  });

  afterAll(async () => {
    if (userIds.length > 0) {
      await prisma.user.deleteMany({ where: { id: { in: userIds } } });
    }
    await srv.close();
    await prisma.$disconnect();
  });

  it('defaults omitted/legacy cableBars to shown and allows hiding via Workout Screen settings', () => {
    expect(modeOfCard(null, 'cableBars')).toBe('shown');
    expect(modeOfCard(undefined, 'cableBars')).toBe('shown');
    expect(modeOfCard(DEFAULT_WORKOUT_SCREEN, 'cableBars')).toBe('shown');
    const hidden = withCardMode(DEFAULT_WORKOUT_SCREEN, 'cableBars', 'hidden');
    expect(modeOfCard(hidden, 'cableBars')).toBe('hidden');
    expect(hidden).toEqual({ v: 1, cards: { cableBars: { mode: 'hidden' } } });
    expect(withCardMode(hidden, 'cableBars', 'shown')).toEqual(DEFAULT_WORKOUT_SCREEN);
  });

  it('POST /api/users persists cableBars hidden for newly created lifters while legacy profiles resolve to shown', async () => {
    const createRes = await fetch(`${baseUrl}/api/users`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ name: 'New Lifter Clean Dial' }),
    });
    expect(createRes.status).toBe(201);
    const created = (await createRes.json()) as { id: string };
    userIds.push(created.id);

    const prefsRes = await fetch(`${baseUrl}/api/users/${encodeURIComponent(created.id)}/screen-prefs`);
    expect(prefsRes.status).toBe(200);
    const prefsBody = (await prefsRes.json()) as { screenPrefs: WorkoutScreenPrefs | null };
    expect(prefsBody.screenPrefs).toEqual(NEW_LIFTER_SCREEN_PREFS);
    expect(modeOfCard(prefsBody.screenPrefs, 'cableBars')).toBe('hidden');

    const dbUser = await prisma.user.findUniqueOrThrow({ where: { id: created.id } });
    expect(dbUser.screenPrefsUpdatedAtMs).toBeGreaterThan(0);

    const legacyId = `legacy-cable-bars-${Date.now()}`;
    await prisma.user.create({ data: { id: legacyId, name: 'Legacy Lifter' } });
    userIds.push(legacyId);
    const legacyRes = await fetch(`${baseUrl}/api/users/${encodeURIComponent(legacyId)}/screen-prefs`);
    expect(legacyRes.status).toBe(200);
    const legacyBody = (await legacyRes.json()) as { screenPrefs: WorkoutScreenPrefs | null };
    expect(legacyBody.screenPrefs).toBeNull();
    expect(modeOfCard(legacyBody.screenPrefs, 'cableBars')).toBe('shown');
  });

  it('gates cable bars behind showCableBars in both KioskView and CompanionView', () => {
    const kiosk = fs.readFileSync(
      path.resolve(__dirname, '../src/client/src/components/KioskView.tsx'),
      'utf8'
    );
    const companion = fs.readFileSync(
      path.resolve(__dirname, '../src/client/src/components/CompanionView.tsx'),
      'utf8'
    );
    expect(kiosk).toContain("const showCableBars = modeOfCard(activeScreenPrefs, 'cableBars') === 'shown'");
    expect(kiosk).toContain('{showCableBars && (');
    expect(companion).toContain("const showCableBars = modeOfCard(activeScreenPrefs, 'cableBars') === 'shown'");
    expect(companion).toContain('{showCableBars && (');
  });
});

describe('arm setup diagram hides redundant H/R/A numeric labels', () => {
  it('hides H/R/A labels when the diagram is shown and falls back to text only when hidden', () => {
    expect(shouldShowArmNumericLabels(true)).toBe(false);
    expect(shouldShowArmNumericLabels(false)).toBe(true);
    expect(armDiagramHeaderText(true, 'H3–6 R4–5 A2', true)).toBe('ARMS SET');
    expect(armDiagramHeaderText(false, 'H3–6 R4–5 A2', true)).toBe('ADJUST ARMS');
    expect(armDiagramHeaderText(true, 'H3–6 R4–5 A2', false)).toBe('ARMS SET  H3–6 R4–5 A2');
    expect(armDiagramHeaderText(false, 'H3–6 R4–5 A2', false)).toBe('TARGET  H3–6 R4–5 A2');
    expect(armDiagramHeaderText(false, null, true)).toBe('NO MOVEMENT SELECTED');
  });
});
