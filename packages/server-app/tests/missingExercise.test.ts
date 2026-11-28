import { describe, expect, it } from 'vitest';
import { findMissingExerciseId } from '../src/client/src/utils/missingExercise';

const lib = [{ id: 'a' }, { id: 'b' }];

describe('findMissingExerciseId', () => {
  it('reports an id that is not in the loaded library', () => {
    expect(findMissingExerciseId(lib, 'gone', true)).toBe('gone');
    expect(findMissingExerciseId(lib, 'a', true)).toBeNull();
  });

  it('reports the id when the loaded library is empty (last exercise removed)', () => {
    expect(findMissingExerciseId([], 'gone', true)).toBe('gone');
  });

  it('reports nothing while the library is still loading or with no target', () => {
    expect(findMissingExerciseId([], 'gone', false)).toBeNull();
    expect(findMissingExerciseId(lib, null, true)).toBeNull();
    expect(findMissingExerciseId(lib, '', true)).toBeNull();
  });
});
