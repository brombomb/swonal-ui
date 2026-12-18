import { afterAll, beforeAll, describe, expect, it } from 'vitest';
import { prisma } from '../src/server/db';
import { createSwonalServer, SwonalServerHandle } from '../src/server/index';
import {
  accessoryForPlace,
  customExerciseBody,
  CustomExerciseForm,
  exerciseTags,
} from '../src/client/src/utils/customExercise';

// Settings > Admin "Add Custom Exercise": where the move is done (place) and how it is measured (tracking).

type ApiExercise = {
  id: string;
  name: string;
  muscleGroup: string;
  accessory: string;
  place: string;
  tracking: string;
  sides: string;
  catalogKey: string | null;
  recommendedHeight: number;
  allowedHeights: number[];
};

const PREFIX = 'Form Custom Ex ';

const form = (over: Partial<CustomExerciseForm> = {}): CustomExerciseForm => ({
  name: `  ${PREFIX}form  `,
  muscleGroup: 'Core',
  accessory: 'HANDLES',
  unilateral: false,
  place: 'tonal',
  tracking: 'reps',
  height: 5,
  rotation: 3,
  angle: 2,
  allowedHeights: [6],
  allowedRotations: [],
  allowedAngles: [],
  mediaUrl: ' ',
  ...over,
});

describe('Admin "Add Custom Exercise" form request', () => {
  it('sends place and tracking, and the arm positions only for a move on the Tonal', () => {
    const onTonal = customExerciseBody(form());
    expect(onTonal).toMatchObject({
      name: `${PREFIX}form`,
      place: 'tonal',
      tracking: 'reps',
      recommendedHeight: 5,
      recommendedRotation: 3,
      recommendedAngle: 2,
      allowedHeights: [5, 6],
      mediaUrl: null,
    });

    const offTonal = customExerciseBody(form({ place: 'off-tonal', tracking: 'time', accessory: 'BODYWEIGHT' }));
    expect(offTonal).toMatchObject({ place: 'off-tonal', tracking: 'time', accessory: 'BODYWEIGHT' });
    for (const key of [
      'recommendedHeight',
      'recommendedRotation',
      'recommendedAngle',
      'allowedHeights',
      'allowedRotations',
      'allowedAngles',
    ]) {
      expect(offTonal, key).not.toHaveProperty(key);
    }
  });

  it('starts an off-Tonal move as bodyweight and moves one back onto the Tonal to handles', () => {
    expect(accessoryForPlace('off-tonal', 'HANDLES')).toBe('BODYWEIGHT');
    expect(accessoryForPlace('tonal', 'BODYWEIGHT')).toBe('HANDLES');
    // Any other pick is the lifter's own: kept either way.
    expect(accessoryForPlace('off-tonal', 'BAR')).toBe('BAR');
    expect(accessoryForPlace('tonal', 'ROPE')).toBe('ROPE');
  });

  it('tags off-Tonal and timed moves in the exercise list', () => {
    expect(exerciseTags({ place: 'tonal', tracking: 'reps' })).toEqual([]);
    expect(exerciseTags({})).toEqual([]);
    expect(exerciseTags({ place: 'off-tonal', tracking: 'time' })).toEqual(['Off-Tonal', 'Timed']);
  });
});

describe('the Admin form request over REST', () => {
  let srv: SwonalServerHandle;
  let baseUrl: string;

  beforeAll(async () => {
    srv = await createSwonalServer({ port: 0, connectDaemonWs: false });
    baseUrl = `http://127.0.0.1:${srv.port}`;
  });

  afterAll(async () => {
    await prisma.exercise.deleteMany({ where: { name: { startsWith: PREFIX } } });
    await srv.close();
    await prisma.$disconnect();
  });

  it('stores the Admin form request for an off-Tonal timed move', async () => {
    const res = await fetch(`${baseUrl}/api/exercises`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(
        customExerciseBody(
          form({ name: `${PREFIX}plank`, place: 'off-tonal', tracking: 'time', accessory: 'BODYWEIGHT' })
        )
      ),
    });
    expect(res.status).toBe(201);
    const ex = (await res.json()) as ApiExercise;
    expect(ex).toMatchObject({ place: 'off-tonal', tracking: 'time', accessory: 'BODYWEIGHT', catalogKey: null });
    // Positions left out: the server's defaults.
    expect(ex.recommendedHeight).toBe(4);
    expect(ex.allowedHeights).toEqual([]);
  });
});
