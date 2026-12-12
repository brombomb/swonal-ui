import { NextFunction, Request, Response, Router } from 'express';
import { PrismaClient } from '@prisma/client';
import { BODY_ERROR, errorResponse, ThemeApiResponse, ThemeLibrary } from '../themes/themeLibrary';

/**
 * The household theme library under /api/themes (see themes/themeLibrary.ts for the rules):
 *
 * - `GET /` -> `{revision, maxThemes, themes: [record...]}` with deleted themes (tombstones) included,
 *   by id. Sent with `ETag: "themes-<revision>"`, so a kiosk polling with If-None-Match gets a 304
 *   until something changes.
 * - `GET /:id` -> `{theme: record}`, 404 when there is none.
 * - `PUT /:id` with `{"json": "<theme pack JSON text>"}` -> 201 (new) / 200 `{theme, changed, warnings}`,
 *   or 400 / 409 `{error, code, reasons, warnings}`.
 * - `DELETE /:id` -> 200 `{theme, changed}`, 404, or 400 for a built-in id.
 * - `POST /validate` with `{"json": ...}` -> 200 `{ok, error?, reasons, warnings, theme?}`; stores nothing.
 *
 * A record is `{id, version, name, author, updatedAt, deleted, revision, json}` (`json` null when
 * deleted). Every change calls [onChanged] with the new revision; the server broadcasts
 * `{"type": "themes_updated", "revision": n}` to browsers and kiosks.
 */
export function createThemeRouter(prisma: PrismaClient, onChanged: (revision: number) => void): Router {
  const router = Router();
  const library = new ThemeLibrary(prisma, onChanged);
  const send = (res: import('express').Response, r: ThemeApiResponse) => res.status(r.status).json(r.body);

  router.get('/', async (req, res, next) => {
    try {
      const r = await library.list();
      const etag = `"themes-${r.body.revision}"`;
      res.setHeader('ETag', etag);
      res.setHeader('Cache-Control', 'no-cache');
      const ifNoneMatch = req.headers['if-none-match'];
      if (ifNoneMatch !== undefined && ifNoneMatch.split(',').some((t) => t.trim() === etag)) {
        res.status(304).end();
        return;
      }
      send(res, r);
    } catch (err) {
      next(err);
    }
  });

  router.post('/validate', (req, res) => {
    send(res, library.validate(req.body));
  });

  router.get('/:id', async (req, res, next) => {
    try {
      send(res, await library.get(req.params.id));
    } catch (err) {
      next(err);
    }
  });

  router.put('/:id', async (req, res, next) => {
    try {
      send(res, await library.put(req.params.id, req.body));
    } catch (err) {
      next(err);
    }
  });

  router.delete('/:id', async (req, res, next) => {
    try {
      send(res, await library.delete(req.params.id));
    } catch (err) {
      next(err);
    }
  });

  return router;
}

/**
 * A request body that isn't JSON (express.json fails before the router runs) answers like any other
 * body without the pack text: 400 `bad_request`, as the kiosk's embedded server does, not the
 * server's generic 500. Mount after the theme router, on the same path.
 */
export function themeBodyErrorHandler(err: unknown, _req: Request, res: Response, next: NextFunction) {
  const type = (err as { type?: unknown } | null)?.type;
  if (type === 'entity.parse.failed') {
    const r = errorResponse(400, 'bad_request', BODY_ERROR);
    res.status(r.status).json(r.body);
    return;
  }
  next(err);
}
