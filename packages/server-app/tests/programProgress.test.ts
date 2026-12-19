import { expect, it } from 'vitest';
import { prisma } from '../src/server/db';
import { changeProgram, createProgram, listPrograms } from '../src/server/services/programs';

it('credits the next routine early while unrelated sessions and calendar extras stay separate', async () => {
  const { id: userId } = await prisma.user.create({ data: { name: 'Lifter' } });
  const { id: exerciseId } = await prisma.exercise.findFirstOrThrow({ where: { deletedAt: null } });
  async function routine(name: string) {
    const template = await prisma.workoutTemplate.create({ data: { userId, name, blocksJson: '[]' } });
    return template.id;
  }
  const next = await routine('Upper');
  const second = await routine('Lower');
  const later = await routine('Core');
  const unrelated = await routine('Upper');
  const plan = await createProgram({ userId, name: 'Build', weeks: [[next, second, later]] });
  const now = new Date();
  const today = Date.UTC(now.getFullYear(), now.getMonth(), now.getDate()) / 86_400_000;
  await changeProgram({ userId, programId: plan.id, action: 'move', index: 0, day: today + 7 });
  const scheduled = await changeProgram({
    userId, programId: plan.id, action: 'extra', templateId: next, day: today,
  });
  expect(scheduled.run.moves[0]).toBe(today + 7);

  async function finish(templateId: string | null) {
    await prisma.workoutSession.create({
      data: {
        userId, templateId, startedAt: new Date(), completedAt: new Date(),
        setLogs: { create: [{ exerciseId, setNumber: 1, weightLb: 20, repsCompleted: 10, volumeLb: 200 }] },
      },
    });
    return (await listPrograms(userId))[0];
  }
  for (const id of [null, unrelated, later, scheduled.run.extraTemplates[0]]) {
    expect(await finish(id)).toMatchObject({ completed: 0, run: { status: 'active' } });
  }
  expect(await finish(next)).toMatchObject({ completed: 1, history: [{ exercises: [expect.any(String)] }] });
  expect(await prisma.workoutSession.count({ where: { userId } })).toBe(5);
});
