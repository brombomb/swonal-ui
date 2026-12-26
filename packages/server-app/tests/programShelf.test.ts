import { it, expect } from 'vitest';
import { prisma } from '../src/server/db';
import { createSwonalServer } from '../src/server/index';

it('keeps library edits per profile and exchanges them with the trainer', async () => {
  const server = await createSwonalServer({ port: 0, connectDaemonWs: false });
  const base = 'http://127.0.0.1:' + server.port + '/api';
  const url = base + '/program-library/shelf?userId=';
  const a = await prisma.user.create({ data: { name: 'Shelf A' } });
  const b = await prisma.user.create({ data: { name: 'Shelf B' } });
  const post = (path: string, body: unknown) =>
    fetch(path, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(body),
    });
  try {
    const edit = async (body: unknown) => (await post(url + a.id, body)).json();
    const first = await edit({ action: 'merge', stars: ['p'], recent: ['q'], filters: { Length: '4' } });
    expect(first.stars).toEqual(['p']);
    await edit({ action: 'filter', filters: { 'Days/week': '3' } });
    await edit({ action: 'favorite', id: 'p', enabled: false });
    const saved = await edit({ action: 'view', id: 'p' });
    expect(saved).toMatchObject({
      stars: [],
      recent: ['p', 'q'],
      filters: { Length: '4', 'Days/week': '3' },
    });
    expect(await (await fetch(url + b.id)).json()).toMatchObject({ stars: [], recent: [], filters: {} });
    const push = async (shelf: unknown) =>
      post(base + '/sync/push', { deviceId: 'test', programShelves: [shelf] });
    expect((await (await push(first)).json()).acceptedCounts.programShelves).toBe(1);
    expect((await (await fetch(base + '/sync/pull')).json()).programShelves).toContainEqual(saved);
    const next = { ...saved, updatedAtMs: saved.updatedAtMs + 1, stars: ['q'] };
    expect((await push(next)).ok).toBe(true);
    expect(await (await fetch(url + a.id)).json()).toEqual(next);
    expect((await edit({ action: 'reset' })).filters).toEqual({});
    expect((await post(url + a.id, { action: 'filter', filters: { bad: 'x' } })).ok).toBe(false);
  } finally {
    await prisma.user.deleteMany({ where: { id: { in: [a.id, b.id] } } });
    await server.close();
  }
});
