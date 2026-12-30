import { createHash } from 'node:crypto';
import { createWriteStream, existsSync } from 'node:fs';
import { link, mkdir, mkdtemp, readFile, rename, rm, readdir, appendFile } from 'node:fs/promises';
import { join } from 'node:path';
import { pipeline } from 'node:stream/promises';
import { crc32 } from 'node:zlib';
import type { Request, Response } from 'express';
import { openPromise } from 'yauzl';
import { prisma } from '../db';
import { isRequestAuthenticated } from './authService';
import { CATALOG_EXERCISES } from './exerciseCatalog';

export const MAX_VIDEO_PACK_BYTES = 128 * 1024 * 1024;
const MAX_CLIPS = 256;
const MAX_CLIP_BYTES = 4 * 1024 * 1024;
const clipPath = /^animations\/([a-z0-9]+(?:-[a-z0-9]+)*)\.mp4$/;

export function isVideoPackMedia(url: string | null | undefined): boolean {
  return !!url && /^\/media\/form-demo-[a-z0-9]+(?:-[a-z0-9]+)*-[a-f0-9]{64}\.mp4$/.test(url);
}

export function canImportVideo(key: string, current: string | null, stock?: string): boolean {
  return !current?.trim() || (stock !== undefined && current === stock && stock.endsWith('.svg')) ||
    current === `/media/program-${key}.mp4` ||
    (current.startsWith(`/media/form-demo-${key}-`) && /^[a-f0-9]{64}\.mp4$/.test(current.slice(`/media/form-demo-${key}-`.length)));
}

async function unpackVideos(archive: string, staging: string): Promise<Map<string, string>> {
  const zip = await openPromise(archive, { autoClose: false, strictFileNames: true });
  const clips = new Map<string, string>();
  try {
    if (zip.entryCount < 1 || zip.entryCount > MAX_CLIPS) throw new Error('Invalid clip count');
    let total = 0;
    for await (const entry of zip.eachEntry()) {
      const key = clipPath.exec(entry.fileName)?.[1];
      total += entry.uncompressedSize;
      if (!key || key.length > 128 || clips.has(key) || entry.isEncrypted() || total > MAX_VIDEO_PACK_BYTES ||
          entry.uncompressedSize < 32 || entry.uncompressedSize > MAX_CLIP_BYTES) throw new Error('Invalid animation entry');
      const file = join(staging, `clip-${clips.size}`);
      let count = 0;
      let checksum = 0;
      await pipeline(await zip.openReadStreamPromise(entry), async function* (chunks) {
        for await (const chunk of chunks) {
          count += chunk.length;
          if (count > entry.uncompressedSize) throw new Error('Invalid size');
          checksum = crc32(chunk, checksum);
          yield chunk;
        }
      }, createWriteStream(file, { flags: 'wx', mode: 0o600 }));
      if (count !== entry.uncompressedSize || checksum !== entry.crc32 ||
          (await readFile(file)).readUInt32BE(4) !== 0x66747970) throw new Error('Invalid MP4');
      clips.set(key, file);
    }
    return clips;
  } finally {
    zip.close();
  }
}

export async function recoverExerciseVideoImports(mediaDir: string) {
  const directories = await readdir(mediaDir, { withFileTypes: true });
  for (const directory of directories) {
    if (!directory.isDirectory() || !directory.name.startsWith('.video-import-')) continue;
    const staging = join(mediaDir, directory.name);
    const names = await readFile(join(staging, 'published'), 'utf8').catch(error => {
      if (error.code === 'ENOENT') return '';
      throw error;
    });
    for (const name of names.split('\n').filter(name => isVideoPackMedia('/media/' + name))) {
      const url = '/media/' + name;
      if (!await prisma.exercise.findFirst({ where: { OR: [{ videoPackMediaUrl: url }, { mediaUrl: url }] }, select: { id: true } })) {
        await rm(join(mediaDir, name), { force: true });
      }
    }
    await rm(staging, { recursive: true, force: true });
  }
}

export async function installExerciseVideos(archive: string, mediaDir: string, staging: string, authorized: () => boolean, overwriteExistingMedia = false) {
  const clips = await unpackVideos(archive, staging);
  const stock = new Map(CATALOG_EXERCISES.map(exercise => [exercise.key, exercise.mediaUrl]));
  const created: string[] = [];
  try {
    return await prisma.$transaction(async tx => {
      if (!authorized()) throw new Error('Authentication required');
      const rows = await tx.exercise.findMany({ where: { catalogKey: { in: [...clips.keys()] }, deletedAt: null },
        select: { id: true, catalogKey: true, mediaUrl: true, videoPackMediaUrl: true, updatedAt: true } });
      const skipped: string[] = [];
      let imported = 0;
      for (const [key, clip] of clips) {
        const matches = rows.filter(row => row.catalogKey === key);
        const match = matches.length === 1 ? matches[0] : undefined;
        if (!match || (!overwriteExistingMedia && !canImportVideo(key, match.videoPackMediaUrl ?? match.mediaUrl, stock.get(key)))) {
          skipped.push(key);
          continue;
        }
        const bytes = await readFile(clip);
        const filename = `form-demo-${key}-${createHash('sha256').update(bytes).digest('hex')}.mp4`;
        const dest = join(mediaDir, filename);
        try {
          // The validated staged file is complete. Link it atomically without exposing a partial write.
          if (!existsSync(dest)) await appendFile(join(staging, "published"), filename + "\n", { flush: true });
          await link(clip, dest);
          created.push(dest);
        } catch (err) {
          if ((err as NodeJS.ErrnoException).code !== 'EEXIST') throw err;
          // Recover a truncated file left by an earlier importer. Same digest means the staged bytes
          // are the intended content; an atomic rename also preserves any existing open reader.
          if (!(await readFile(dest)).equals(bytes)) await rename(clip, dest);
        }
        const url = `/media/${filename}`;
        // Keep the shared URL and its revision intact. A video pack is installed on this
        // server only, so neither an older nor a newer sync peer receives its assignment.
        if (match.videoPackMediaUrl !== url) await tx.exercise.update({
          where: { id: match.id }, data: { videoPackMediaUrl: url, updatedAt: match.updatedAt },
        });
        imported++;
      }
      if (!authorized()) throw new Error('Authentication required');
      return { imported, skipped };
    }, { timeout: 60_000 });
  } catch (err) {
    await Promise.all(created.map(file => rm(file, { force: true })));
    throw err;
  }
}

let importing = false;
export async function importExerciseVideos(req: Request, res: Response, mediaDir: string, onImported: () => void) {
  const size = Number(req.headers['content-length']);
  if (req.headers['content-type'] !== 'application/octet-stream' || !Number.isSafeInteger(size) || size <= 0 ||
      req.headers['content-encoding'] || req.headers['transfer-encoding']) {
    res.status(400).json({ error: 'Choose an exercise video ZIP.' });
    return;
  }
  if (size > MAX_VIDEO_PACK_BYTES) { res.status(413).json({ error: 'Video pack exceeds 128 MiB.' }); return; }
  if (importing) { res.status(409).json({ error: 'Another video pack is importing.' }); return; }
  importing = true;
  let staging: string | undefined;
  let result: Awaited<ReturnType<typeof installExerciseVideos>> | undefined;
  try {
    await mkdir(mediaDir, { recursive: true });
    // Keep staged files on the media filesystem even when media is a separate mounted volume.
    staging = await mkdtemp(join(mediaDir, '.video-import-'));
    const archive = join(staging, 'pack.zip');
    let count = 0;
    await pipeline(req, async function* (chunks) {
      for await (const chunk of chunks) {
        count += chunk.length;
        if (count > size) throw new Error('Invalid upload size');
        yield chunk;
      }
    }, createWriteStream(archive, { flags: 'wx', mode: 0o600 }));
    if (count !== size) throw new Error('Incomplete upload');
    result = await installExerciseVideos(archive, mediaDir, staging, () => isRequestAuthenticated(req), req.query.overwrite === 'true');
  } catch {
    // Validation failures leave the previous media intact. Reply after releasing the import lock.
  } finally {
    try { if (staging) await rm(staging, { force: true, recursive: true }); }
    catch (error) { console.warn('Could not remove video import staging files', error); }
    finally { importing = false; }
  }
  if (result) {
    onImported();
    if (!res.destroyed) res.json(result);
  } else if (!res.headersSent && !res.destroyed) {
    res.status(400).json({ error: 'Invalid video pack or import unavailable.' });
  }
}
