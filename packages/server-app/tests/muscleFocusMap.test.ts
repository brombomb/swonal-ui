import { describe, expect, it } from 'vitest';
import {
  CANONICAL_MUSCLES,
  describeMuscleFocus,
  normalizeFatigueExposure,
  normalizeMuscleGroup,
  resolveExerciseFocus,
  resolveMuscleRegionStates,
} from '../src/client/src/utils/muscleFocusMap';

describe('muscleFocusMap', () => {
  it('normalizes canonical anatomical names and broad aliases', () => {
    expect(normalizeMuscleGroup('  pecs ')).toEqual(['Pecs']);
    expect(normalizeMuscleGroup('Chest')).toEqual(['Pecs']);
    expect(normalizeMuscleGroup('Shoulders')).toEqual(['Front delts', 'Side delts', 'Rear delts']);
    expect(normalizeMuscleGroup('Core')).toEqual(['Abs', 'Obliques']);
    expect(normalizeMuscleGroup('Back')).toEqual(['Lats', 'Mid back', 'Upper traps']);
    expect(normalizeMuscleGroup('Legs')).toEqual(['Quads', 'Glutes', 'Hamstrings', 'Calves']);
    expect(normalizeMuscleGroup('Legs / Posterior')).toEqual(['Glutes', 'Hamstrings', 'Calves']);
    expect(normalizeMuscleGroup('')).toEqual([]);
    expect(normalizeMuscleGroup('   ')).toEqual([]);
    expect(normalizeMuscleGroup('Unknown Cardio Tag')).toEqual([]);
    expect(normalizeMuscleGroup(null)).toEqual([]);
    expect(normalizeMuscleGroup(undefined)).toEqual([]);
  });

  it('prefers muscleProfile and excludes primary muscles from secondary', () => {
    const focus = resolveExerciseFocus({
      muscleGroup: 'Chest',
      muscleGroups: ['Chest'],
      muscleProfile: {
        primary: ['Pecs', 'Front delts'],
        secondary: ['Triceps', 'Pecs'],
      },
    });
    expect(Array.from(focus.primary)).toEqual(['Pecs', 'Front delts']);
    expect(Array.from(focus.secondary)).toEqual(['Triceps']);
  });

  it('falls back to muscleGroups and muscleGroup for custom exercises', () => {
    const focus = resolveExerciseFocus({
      muscleGroup: 'Chest',
      muscleGroups: ['Chest', 'Arms'],
      muscleProfile: null,
    });
    expect(Array.from(focus.primary)).toEqual(['Pecs']);
    expect(Array.from(focus.secondary)).toEqual(['Biceps', 'Triceps', 'Forearms']);

    const legacy = resolveExerciseFocus({
      muscleGroup: 'Core',
    });
    expect(Array.from(legacy.primary)).toEqual(['Abs', 'Obliques']);
    expect(legacy.secondary.size).toBe(0);
  });

  it('applies primary > secondary > fatigue tiers > neutral precedence', () => {
    const states = resolveMuscleRegionStates(
      {
        muscleGroup: 'Chest',
        muscleProfile: { primary: ['Pecs'], secondary: ['Triceps'] },
      },
      [
        { group: 'Pecs', recentExposure: 4.5 },
        { group: 'Triceps', recentExposure: 3.5 },
        { group: 'Quads', recentExposure: 3.2 },
        { group: 'Lats', recentExposure: 1.5 },
        { group: 'Calves', recentExposure: 0.4 },
        { group: 'Biceps', recentExposure: 0 },
      ]
    );

    expect(states.size).toBe(CANONICAL_MUSCLES.length);
    expect(states.get('Pecs')).toBe('primary');
    expect(states.get('Triceps')).toBe('secondary');
    expect(states.get('Quads')).toBe('fatigue-high');
    expect(states.get('Lats')).toBe('fatigue-mid');
    expect(states.get('Calves')).toBe('fatigue-low');
    expect(states.get('Biceps')).toBe('neutral');
  });

  it('takes maximum exposure when broad and specific fatigue entries overlap', () => {
    const fatigue = normalizeFatigueExposure([
      { group: 'Chest', recentExposure: 1.2 },
      { group: 'Pecs', recentExposure: 3.4 },
      { group: 'Unknown', recentExposure: 5.0 },
    ]);
    expect(fatigue.get('Pecs')).toBe(3.4);
    expect(fatigue.size).toBe(1);
  });

  it('handles null or unknown exercises safely', () => {
    const states = resolveMuscleRegionStates(null, null);
    expect(states.size).toBe(CANONICAL_MUSCLES.length);
    for (const state of states.values()) {
      expect(state).toBe('neutral');
    }
    expect(describeMuscleFocus(null, null)).toBe('Muscle focus map');

    const unknownStates = resolveMuscleRegionStates(
      { muscleGroup: 'Mystery Tag', muscleGroups: ['Mystery Tag'] },
      [{ group: 'Glutes', recentExposure: 2.0 }]
    );
    expect(unknownStates.get('Glutes')).toBe('fatigue-mid');
    expect(unknownStates.get('Pecs')).toBe('neutral');
  });

  it('ignores inherited Object.prototype property names like constructor and __proto__', () => {
    expect(normalizeMuscleGroup('constructor')).toEqual([]);
    expect(normalizeMuscleGroup('__proto__')).toEqual([]);
    expect(normalizeMuscleGroup('toString')).toEqual([]);

    const ctorStates = resolveMuscleRegionStates({ muscleGroup: 'constructor' }, null);
    expect(ctorStates.size).toBe(CANONICAL_MUSCLES.length);
    for (const state of ctorStates.values()) {
      expect(state).toBe('neutral');
    }

    const protoStates = resolveMuscleRegionStates({ muscleGroup: '__proto__' }, null);
    expect(protoStates.size).toBe(CANONICAL_MUSCLES.length);
    for (const state of protoStates.values()) {
      expect(state).toBe('neutral');
    }
  });
});
