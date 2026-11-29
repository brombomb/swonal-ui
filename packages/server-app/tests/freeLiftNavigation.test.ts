import { describe, expect, it } from 'vitest';
import { nextFreeLiftExercise } from '../src/client/src/utils/freeLiftNavigation';

const lib = [{ id: 'a' }, { id: 'b' }, { id: 'c' }];

describe('nextFreeLiftExercise', () => {
  it('steps through the library and wraps around', () => {
    expect(nextFreeLiftExercise(lib, 'a', 1)?.id).toBe('b');
    expect(nextFreeLiftExercise(lib, 'c', 1)?.id).toBe('a');
    expect(nextFreeLiftExercise(lib, 'a', -1)?.id).toBe('c');
  });

  it('picks an available exercise when the current one is gone (deleted, or a missing routine step)', () => {
    expect(nextFreeLiftExercise(lib, null, 1)?.id).toBe('a');
    expect(nextFreeLiftExercise(lib, null, -1)?.id).toBe('c');
    expect(nextFreeLiftExercise(lib, 'deleted', 1)?.id).toBe('a');
  });

  it('returns null with an empty library', () => {
    expect(nextFreeLiftExercise([], null, 1)).toBeNull();
  });
});
