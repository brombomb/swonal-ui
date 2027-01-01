import { describe, expect, it } from 'vitest';
import { evaluatePrAchievements } from '../src/server/services/prAchievements';
import {
  buildFallbackPrAchievement,
  clearPrNotifications,
  createPrNotificationQueue,
  DEFAULT_PR_NOTIFICATION_DURATION_MS,
  dismissCurrentPrNotification,
  enqueuePrNotification,
  formatPrNotification,
  hasExplicitPrAchievements,
  parsePrAchievements,
} from '../src/client/src/utils/prNotifications';

describe('evaluatePrAchievements (server)', () => {
  it('returns empty for zero-rep sets', () => {
    expect(
      evaluatePrAchievements({
        weightLb: 100,
        repsCompleted: 0,
        priorSets: [],
      })
    ).toEqual([]);
  });

  it('marks first-time weighted set as firstTime with null previousBest and delta', () => {
    const res = evaluatePrAchievements({
      weightLb: 50,
      repsCompleted: 8,
      priorSets: [],
    });
    expect(res).toHaveLength(1);
    expect(res[0]).toMatchObject({
      type: 'one_rep_max',
      previousBest: null,
      delta: null,
      unit: 'lb',
      firstTime: true,
    });
    expect(res[0].value).toBeGreaterThan(50);
  });

  it('marks first-time bodyweight set as max_reps firstTime', () => {
    const res = evaluatePrAchievements({
      weightLb: 0,
      repsCompleted: 15,
      bodyweight: true,
      priorSets: [],
    });
    expect(res).toEqual([
      {
        type: 'max_reps',
        value: 15,
        previousBest: null,
        delta: null,
        unit: 'reps',
        firstTime: true,
      },
    ]);
  });

  it('detects 1RM, max weight, rep, and set volume PRs simultaneously in priority order', () => {
    const res = evaluatePrAchievements({
      weightLb: 60,
      repsCompleted: 10,
      priorSets: [{ weightLb: 50, repsCompleted: 8, volumeLb: 400 }],
    });
    expect(res.map((a) => a.type)).toEqual(['one_rep_max', 'max_weight', 'max_reps', 'set_volume']);
    const maxWeight = res.find((a) => a.type === 'max_weight')!;
    expect(maxWeight.value).toBe(60);
    expect(maxWeight.previousBest).toBe(50);
    expect(maxWeight.delta).toBe(10);
    expect(maxWeight.firstTime).toBe(false);

    const volume = res.find((a) => a.type === 'set_volume')!;
    expect(volume.value).toBe(600);
    expect(volume.previousBest).toBe(400);
    expect(volume.delta).toBe(200);
  });

  it('detects rep PR at the same or heavier weight', () => {
    const res = evaluatePrAchievements({
      weightLb: 50,
      repsCompleted: 12,
      priorSets: [{ weightLb: 50, repsCompleted: 10, volumeLb: 500 }],
    });
    expect(res.map((a) => a.type)).toEqual(['one_rep_max', 'max_reps', 'set_volume']);
    const repPr = res.find((a) => a.type === 'max_reps')!;
    expect(repPr).toEqual({
      type: 'max_reps',
      value: 12,
      previousBest: 10,
      delta: 2,
      unit: 'reps',
      firstTime: false,
    });
  });

  it('uses weight-aware comparison for weighted rep PRs while keeping bodyweight rep-only', () => {
    const sameWeightMoreReps = evaluatePrAchievements({
      weightLb: 100,
      repsCompleted: 6,
      priorSets: [{ weightLb: 100, repsCompleted: 5, volumeLb: 500 }],
    });
    expect(sameWeightMoreReps.map((a) => a.type)).toContain('max_reps');
    expect(sameWeightMoreReps.find((a) => a.type === 'max_reps')).toEqual({
      type: 'max_reps',
      value: 6,
      previousBest: 5,
      delta: 1,
      unit: 'reps',
      firstTime: false,
    });

    const lighterWeightMoreReps = evaluatePrAchievements({
      weightLb: 50,
      repsCompleted: 6,
      priorSets: [{ weightLb: 100, repsCompleted: 5, volumeLb: 500 }],
    });
    expect(lighterWeightMoreReps.map((a) => a.type)).not.toContain('max_reps');
    expect(lighterWeightMoreReps).toEqual([]);

    const bodyweightMoreReps = evaluatePrAchievements({
      weightLb: 0,
      repsCompleted: 16,
      bodyweight: true,
      priorSets: [{ weightLb: 0, repsCompleted: 15, volumeLb: 0 }],
    });
    expect(bodyweightMoreReps).toEqual([
      {
        type: 'max_reps',
        value: 16,
        previousBest: 15,
        delta: 1,
        unit: 'reps',
        firstTime: false,
      },
    ]);
  });

  it('detects standalone set volume PR when 1RM, max weight, and max reps are not beaten', () => {
    const res = evaluatePrAchievements({
      weightLb: 65,
      repsCompleted: 10, // e1rm = 86.7, vol = 650
      priorSets: [
        { weightLb: 80, repsCompleted: 5, volumeLb: 400 }, // e1rm = 93.3, maxWeight = 80
        { weightLb: 40, repsCompleted: 15, volumeLb: 600 }, // maxReps = 15, maxVol = 600
      ],
    });
    expect(res.map((a) => a.type)).toEqual(['set_volume']);
    expect(res[0].value).toBe(650);
    expect(res[0].previousBest).toBe(600);
    expect(res[0].delta).toBe(50);
  });

  it('uses storedFallback when no prior sets exist', () => {
    const res = evaluatePrAchievements({
      weightLb: 55,
      repsCompleted: 1,
      priorSets: [],
      storedFallback: { maxWeightLb: 50, oneRepMaxEst: 50 },
    });
    expect(res.map((a) => a.type)).toEqual(['one_rep_max', 'max_weight']);
    expect(res[0].firstTime).toBe(false);
    expect(res[0].delta).toBe(5);
  });

  it('returns empty when no records are beaten', () => {
    const res = evaluatePrAchievements({
      weightLb: 45,
      repsCompleted: 6,
      priorSets: [{ weightLb: 60, repsCompleted: 10, volumeLb: 600 }],
    });
    expect(res).toEqual([]);
  });
});

describe('formatPrNotification (client)', () => {
  it('formats a new PR with delta and previous best in LB', () => {
    const item = formatPrNotification({
      id: 'set-1',
      exerciseName: 'Bench Press',
      achievements: [
        {
          type: 'max_weight',
          value: 140,
          previousBest: 135,
          delta: 5,
          unit: 'lb',
          firstTime: false,
        },
      ],
      unit: 'LB',
    });
    expect(item).not.toBeNull();
    expect(item!.badgeText).toBe('MAX WEIGHT PR');
    expect(item!.exerciseName).toBe('Bench Press');
    expect(item!.valueText).toBe('140 lb');
    expect(item!.deltaText).toBe('NEW PR · +5 lb');
    expect(item!.previousBestText).toBe('Prev 135 lb');
    expect(item!.secondaryBadges).toEqual([]);
    expect(item!.durationMs).toBe(DEFAULT_PR_NOTIFICATION_DURATION_MS);
  });

  it('formats a first-time record without a misleading delta', () => {
    const item = formatPrNotification({
      id: 'set-first',
      exerciseName: 'Bicep Curl',
      achievements: [
        {
          type: 'one_rep_max',
          value: 45,
          previousBest: null,
          delta: null,
          unit: 'lb',
          firstTime: true,
        },
      ],
      unit: 'LB',
    });
    expect(item).not.toBeNull();
    expect(item!.badgeText).toBe('1RM PR');
    expect(item!.valueText).toBe('45 lb');
    expect(item!.deltaText).toBe('FIRST RECORD');
    expect(item!.previousBestText).toBeNull();
    expect(item!.firstTime).toBe(true);
  });

  it('prioritizes multiple PR types and surfaces secondary badges', () => {
    const item = formatPrNotification({
      id: 'set-multi',
      exerciseName: 'Barbell Squat',
      achievements: [
        { type: 'set_volume', value: 1200, previousBest: 1000, delta: 200, unit: 'lb', firstTime: false },
        { type: 'max_weight', value: 120, previousBest: 110, delta: 10, unit: 'lb', firstTime: false },
        { type: 'one_rep_max', value: 160, previousBest: 146.5, delta: 13.5, unit: 'lb', firstTime: false },
      ],
      unit: 'LB',
      barMove: true,
      lifterName: 'Sam',
    });
    expect(item).not.toBeNull();
    expect(item!.type).toBe('one_rep_max');
    expect(item!.badgeText).toBe('1RM PR');
    expect(item!.secondaryBadges).toEqual(['WEIGHT', 'VOLUME']);
    expect(item!.valueText).toBe('320 lb total');
    expect(item!.deltaText).toBe('NEW PR · +27 lb total');
    expect(item!.previousBestText).toBe('Prev 293 lb total');
    expect(item!.lifterName).toBe('Sam');
  });

  it('formats rep PRs cleanly', () => {
    const item = formatPrNotification({
      id: 'set-reps',
      exerciseName: 'Pull-Up',
      achievements: [
        { type: 'max_reps', value: 14, previousBest: 11, delta: 3, unit: 'reps', firstTime: false },
      ],
      unit: 'KG',
    });
    expect(item).not.toBeNull();
    expect(item!.badgeText).toBe('REP PR');
    expect(item!.valueText).toBe('14 reps');
    expect(item!.deltaText).toBe('NEW PR · +3 reps');
    expect(item!.previousBestText).toBe('Prev 11 reps');
  });

  it('converts weights to KG when user prefers metric', () => {
    const item = formatPrNotification({
      id: 'set-kg',
      exerciseName: 'Overhead Press',
      achievements: [
        { type: 'max_weight', value: 100, previousBest: 90, delta: 10, unit: 'lb', firstTime: false },
      ],
      unit: 'KG',
    });
    expect(item).not.toBeNull();
    expect(item!.valueText).toBe('45.5 kg');
    expect(item!.deltaText).toBe('NEW PR · +4.5 kg');
    expect(item!.previousBestText).toBe('Prev 41 kg');
  });

  it('parses prAchievements defensively and distinguishes explicit empty arrays from omitted legacy fields', () => {
    expect(parsePrAchievements(null)).toEqual([]);
    expect(parsePrAchievements({ prAchievements: [{ type: 'invalid', value: 10, unit: 'lb' }] })).toEqual([]);
    expect(hasExplicitPrAchievements({ prAchievements: [] })).toBe(true);
    expect(hasExplicitPrAchievements({ newPr: true })).toBe(false);
    expect(hasExplicitPrAchievements({ prAchievements: null })).toBe(false);
    expect(hasExplicitPrAchievements(null)).toBe(false);

    const parsed = parsePrAchievements({
      prAchievements: [
        { type: 'set_volume', value: 800, previousBest: 700, delta: 100, unit: 'lb', firstTime: false },
      ],
    });
    expect(parsed).toHaveLength(1);
    expect(parsed[0].type).toBe('set_volume');

    const fallback = buildFallbackPrAchievement(55, 8, 50, 60);
    expect(fallback.map((a) => a.type)).toEqual(['one_rep_max', 'max_weight']);
  });

  it('does not treat unavailable legacy history as a first record', () => {
    // Omitted priors (e.g. legacy WS broadcast without prior history) -> neutral NEW PR, not FIRST RECORD
    const unknownHistory = buildFallbackPrAchievement(80, 2);
    expect(unknownHistory).toHaveLength(1);
    expect(unknownHistory[0].firstTime).toBe(false);
    expect(unknownHistory[0].previousBest).toBeNull();
    const formattedUnknown = formatPrNotification({
      id: 'set-unknown',
      exerciseName: 'Bench Press',
      achievements: unknownHistory,
      unit: 'LB',
    });
    expect(formattedUnknown!.deltaText).toBe('NEW PR');
    expect(formattedUnknown!.previousBestText).toBeNull();

    // With priors (75 lb × 20 -> 125 1RM), 80 lb × 2 breaks only max_weight
    const withPriors = buildFallbackPrAchievement(80, 2, 75, 125);
    expect(withPriors.map((a) => a.type)).toEqual(['max_weight']);
    expect(withPriors[0].firstTime).toBe(false);
    expect(withPriors[0].previousBest).toBe(75);
    expect(withPriors[0].delta).toBe(5);

    // Explicit null priors (confirmed no prior record) -> FIRST RECORD
    const confirmedFirst = buildFallbackPrAchievement(50, 8, null, null);
    expect(confirmedFirst[0].firstTime).toBe(true);
    const formattedFirst = formatPrNotification({
      id: 'set-confirmed-first',
      exerciseName: 'Bench Press',
      achievements: confirmedFirst,
      unit: 'LB',
    });
    expect(formattedFirst!.deltaText).toBe('FIRST RECORD');
  });
});

describe('PrNotificationQueue (auto-dismiss & queueing)', () => {
  const makeItem = (id: string, exerciseName: string) =>
    formatPrNotification({
      id,
      exerciseName,
      achievements: [
        { type: 'max_weight', value: 100, previousBest: 95, delta: 5, unit: 'lb', firstTime: false },
      ],
      unit: 'LB',
    })!;

  it('activates first item immediately, queues subsequent items FIFO, and deduplicates by id', () => {
    const first = makeItem('set-1', 'Bench Press');
    const second = makeItem('set-2', 'Lat Pulldown');

    let q = createPrNotificationQueue();
    q = enqueuePrNotification(q, first);
    expect(q.active?.id).toBe('set-1');
    expect(q.queued).toHaveLength(0);

    // Duplicate from WS broadcast after local HTTP log is ignored.
    q = enqueuePrNotification(q, first);
    expect(q.active?.id).toBe('set-1');
    expect(q.queued).toHaveLength(0);

    // Second PR queues behind the active one.
    q = enqueuePrNotification(q, second);
    expect(q.active?.id).toBe('set-1');
    expect(q.queued.map((i) => i.id)).toEqual(['set-2']);

    // Dismissing active promotes the queued item.
    q = dismissCurrentPrNotification(q);
    expect(q.active?.id).toBe('set-2');
    expect(q.queued).toHaveLength(0);

    // Dismissing last clears active to null.
    q = dismissCurrentPrNotification(q);
    expect(q.active).toBeNull();
    expect(q.queued).toHaveLength(0);
  });

  it('clears active and queued items while keeping seenIds deduplication', () => {
    const first = makeItem('set-a', 'Row');
    const second = makeItem('set-b', 'Curl');

    let q = createPrNotificationQueue();
    q = enqueuePrNotification(q, first);
    q = enqueuePrNotification(q, second);
    q = clearPrNotifications(q);
    expect(q.active).toBeNull();
    expect(q.queued).toHaveLength(0);

    // Late WS echo for already-seen set-a is still ignored.
    q = enqueuePrNotification(q, first);
    expect(q.active).toBeNull();
  });
});
