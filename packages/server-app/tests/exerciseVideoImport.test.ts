import { mkdirSync, mkdtempSync, readFileSync, readdirSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { zipSync } from 'fflate';
import { expect, it, vi } from 'vitest';
import { prisma } from '../src/server/db';
import { createSwonalServer } from '../src/server/index';
import { installExerciseVideos, recoverExerciseVideoImports } from '../src/server/services/exerciseVideoImport';
import { CATALOG_EXERCISES } from '../src/server/services/exerciseCatalog';

it('imports video ZIPs by catalog key, updates imported media and preserves custom URLs', async () => {
  const dir = mkdtempSync(join(tmpdir(), 'exercise-video-'));
  const media = join(dir, 'media');
  vi.stubEnv('MEDIA_DIR', media);
  const entry = CATALOG_EXERCISES.find(e => e.key === 'barbell-bicep-curl')!;
  const custom = CATALOG_EXERCISES.find(e => e.key === 'bench-press')!;
  const server = await createSwonalServer({ port: 0, connectDaemonWs: false });
  const url = `http://127.0.0.1:${server.port}`;
  const exercise = async (key: string) => prisma.exercise.findFirstOrThrow({ where: { catalogKey: key, deletedAt: null } });
  const stock = await exercise(entry.key);
  const other = await exercise(custom.key);
  const clip = (marker: number) => Buffer.concat([Buffer.from([0, 0, 0, 32]), Buffer.from('ftypisom'), Buffer.alloc(32, marker)]);
  const upload = (files: Record<string, Uint8Array>, overwrite = false) => fetch(`${url}/api/exercises/videos/import${overwrite ? '?overwrite=true' : ''}`, {
    method: 'POST', headers: { 'Content-Type': 'application/octet-stream' }, body: Buffer.from(zipSync(files)),
  });
  try {
    await prisma.exercise.update({ where: { id: stock.id }, data: { mediaUrl: entry.mediaUrl } });
    await prisma.exercise.update({ where: { id: other.id }, data: { mediaUrl: '/media/custom.mp4' } });
    expect((await upload({ [`animations/${entry.key}.mp4`]: clip(1), 'bad.mp4': clip(1) })).status).toBe(400);
    expect((await exercise(entry.key)).mediaUrl).toBe(entry.mediaUrl);
    expect(readdirSync(media)).toEqual([]);
    const files = { [`animations/${entry.key}.mp4`]: clip(1), [`animations/${custom.key}.mp4`]: clip(1), 'animations/unknown.mp4': clip(1) };
    expect(await (await upload(files)).json()).toEqual({ imported: 1, skipped: [custom.key, 'unknown'] });
    const rejectedArchive = join(dir, 'rejected.zip');
    const staging = mkdtempSync(join(dir, 'staged-'));
    writeFileSync(rejectedArchive, zipSync({ [`animations/${entry.key}.mp4`]: clip(9) }));
    const beforeRejectedImport = readdirSync(media);
    let checks = 0;
    await expect(installExerciseVideos(rejectedArchive, media, staging, () => ++checks === 1)).rejects.toThrow('Authentication required');
    expect(readdirSync(media)).toEqual(beforeRejectedImport);
    const first = (await exercise(entry.key)).videoPackMediaUrl!;
    expect((await exercise(entry.key)).mediaUrl).toBe(entry.mediaUrl);
    const publicExercises = await (await fetch(url + '/api/exercises')).json();
    expect(publicExercises.find((e: { id: string }) => e.id === stock.id).mediaUrl).toBe(first);
    const pulled = await (await fetch(url + '/api/sync/pull?since=0')).json();
    const shared = pulled.exercises.find((e: { id: string }) => e.id === stock.id);
    expect(shared.mediaUrl).toBe(entry.mediaUrl);
    expect(shared.videoPackMediaUrl).toBeUndefined();
    const preserved = pulled.exercises.find((e: { id: string }) => e.id === other.id);
    const push = await fetch(url + '/api/sync/push', { method: 'POST', headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ deviceId: 'legacy-preview', exercises: [{ ...preserved, mediaUrl: `/media/form-demo-${custom.key}-${'a'.repeat(64)}.mp4`, updatedAtMs: Date.now() + 5000 }] }) });
    expect(push.status).toBe(200);
    expect((await exercise(custom.key)).mediaUrl).toBe('/media/custom.mp4');
    expect(readFileSync(join(media, first.split('/').at(-1)!))).toEqual(clip(1));
    expect((await fetch(url + first)).status).toBe(200);
    expect((await exercise(custom.key)).mediaUrl).toBe('/media/custom.mp4');
    expect(await (await upload(files)).json()).toEqual({ imported: 1, skipped: [custom.key, 'unknown'] });
    expect(readdirSync(media)).toHaveLength(1);
    // Simulate process exit before and after COMMIT with the same durable journal.
    const orphan = `form-demo-${entry.key}-${'a'.repeat(64)}.mp4`;
    const interrupted = join(media, '.video-import-interrupted');
    mkdirSync(interrupted);
    writeFileSync(join(interrupted, 'published'), orphan + '\n' + first.split('/').at(-1) + '\n');
    writeFileSync(join(media, orphan), clip(9));
    await recoverExerciseVideoImports(media);
    expect(readdirSync(media)).toEqual([first.split('/').at(-1)]);
    await recoverExerciseVideoImports(media);
    // An interrupted former importer may have left the digest filename truncated.
    writeFileSync(join(media, first.split('/').at(-1)!), clip(1).subarray(0, 12));
    expect(await (await upload(files)).json()).toEqual({ imported: 1, skipped: [custom.key, 'unknown'] });
    expect(readFileSync(join(media, first.split('/').at(-1)!))).toEqual(clip(1));
    expect(readdirSync(media)).toHaveLength(1);
    expect(await (await upload({ [`animations/${entry.key}.mp4`]: clip(2) })).json()).toEqual({ imported: 1, skipped: [] });
    expect((await exercise(entry.key)).videoPackMediaUrl).not.toBe(first);
    expect(readdirSync(media)).toHaveLength(2);
    expect(await (await upload(files, true)).json()).toEqual({ imported: 2, skipped: ['unknown'] });
    const overwritten = (await exercise(custom.key)).videoPackMediaUrl!;
    expect((await exercise(custom.key)).mediaUrl).toBe('/media/custom.mp4');
    expect(overwritten).not.toBe('/media/custom.mp4');
    const roundTrip = await fetch(url + `/api/exercises/${other.id}/media`, { method: 'PATCH',
      headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ mediaUrl: overwritten }) });
    expect(roundTrip.status).toBe(200);
    expect((await exercise(custom.key)).mediaUrl).toBe('/media/custom.mp4');
    expect((await exercise(custom.key)).videoPackMediaUrl).toBe(overwritten);
    expect(readFileSync(join(media, overwritten.split('/').at(-1)!))).toEqual(clip(1));
    expect(readdirSync(media)).toHaveLength(3);
    const saved = await fetch(url + `/api/exercises/${other.id}/media`, { method: 'PATCH',
      headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ mediaUrl: '/media/manual.mp4' }) });
    expect(saved.status).toBe(200);
    expect((await exercise(custom.key)).videoPackMediaUrl).toBeNull();
    expect((await exercise(custom.key)).mediaUrl).toBe('/media/manual.mp4');
  } finally {
    await prisma.exercise.update({ where: { id: stock.id }, data: { mediaUrl: stock.mediaUrl, videoPackMediaUrl: stock.videoPackMediaUrl } });
    await prisma.exercise.update({ where: { id: other.id }, data: { mediaUrl: other.mediaUrl, videoPackMediaUrl: other.videoPackMediaUrl } });
    await server.close();
    vi.unstubAllEnvs();
    rmSync(dir, { recursive: true, force: true });
  }
});
