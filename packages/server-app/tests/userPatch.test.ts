import { afterAll, beforeAll, describe, expect, it } from 'vitest';
import { prisma } from '../src/server/db';
import { createSwonalServer, SwonalServerHandle } from '../src/server/index';

type UserRow = {
  id: string;
  name: string;
  avatarColor: string;
  accentColor: string;
  themeMode: string;
  weightUnit: string;
  preferredMusicProvider: string;
};

describe('User partial updates preserve non-default fields', () => {
  let srv: SwonalServerHandle;
  let baseUrl: string;
  const userIds: string[] = [];

  beforeAll(async () => {
    srv = await createSwonalServer({ port: 0, connectDaemonWs: false });
    baseUrl = `http://127.0.0.1:${srv.port}`;
  });

  afterAll(async () => {
    await prisma.user.deleteMany({ where: { id: { in: userIds } } });
    await srv.close();
    await prisma.$disconnect();
  });

  it('PATCH /api/users/:id does not overwrite omitted fields with schema defaults', async () => {
    const createRes = await fetch(`${baseUrl}/api/users`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        name: 'Patch Preserve User',
        avatarColor: '#EF4444',
        accentColor: '#22C55E',
        themeMode: 'light',
        weightUnit: 'KG',
        preferredMusicProvider: 'plexamp',
      }),
    });
    expect(createRes.status).toBe(201);
    const created = (await createRes.json()) as UserRow;
    userIds.push(created.id);

    const patchRes = await fetch(`${baseUrl}/api/users/${created.id}`, {
      method: 'PATCH',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ name: 'Patch Preserve Renamed' }),
    });
    expect(patchRes.status).toBe(200);
    const updated = (await patchRes.json()) as UserRow;

    expect(updated.name).toBe('Patch Preserve Renamed');
    expect(updated.avatarColor).toBe('#EF4444');
    expect(updated.accentColor).toBe('#22C55E');
    expect(updated.themeMode).toBe('light');
    expect(updated.weightUnit).toBe('KG');
    expect(updated.preferredMusicProvider).toBe('plexamp');
  });
});
