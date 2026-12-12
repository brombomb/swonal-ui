import { NextFunction, Request, Response, Router } from 'express';
import { PrismaClient } from '@prisma/client';
import { isRequestAuthenticated } from '../services/authService';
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

  // Any other path or method under /api/themes: a JSON 404, as the kiosk's embedded server answers.
  router.all('*', (req, res) => {
    res.status(404).json({ error: `Unknown API route: ${req.baseUrl}${req.path}` });
  });

  return router;
}

/**
 * Errors under /api/themes. A request body that isn't JSON (express.json fails before the router runs)
 * answers like any other body without the pack text: 400 `bad_request`, as the kiosk's embedded
 * server does, not the server's generic 500 (after the passcode check: 401 first). Any other error is
 * a plain 500 that doesn't echo internals. Mount after the theme router, on the same path.
 */
export function themeBodyErrorHandler(err: unknown, req: Request, res: Response, _next: NextFunction) {
  // The body is parsed before the passcode check runs: an unauthenticated request gets the 401 first.
  if (!isRequestAuthenticated(req)) {
    res.status(401).json({ error: 'Authentication required' });
    return;
  }
  const type = (err as { type?: unknown } | null)?.type;
  if (type === 'entity.parse.failed') {
    const r = errorResponse(400, 'bad_request', BODY_ERROR);
    res.status(r.status).json(r.body);
    return;
  }
  if (type === 'entity.too.large') {
    const r = errorResponse(413, 'too_large', 'Body exceeds max limit');
    res.status(r.status).json(r.body);
    return;
  }
  // Other request errors body-parser reports with a 4xx (an unsupported charset, a bad encoding):
  // that status, as a bad request.
  const status = Number((err as { status?: unknown; statusCode?: unknown } | null)?.status ?? (err as { statusCode?: unknown } | null)?.statusCode);
  if (Number.isInteger(status) && status >= 400 && status < 500) {
    const r = errorResponse(status, 'bad_request', BODY_ERROR);
    res.status(r.status).json(r.body);
    return;
  }
  // Anything else: logged here, and a plain 500 that doesn't echo internals (paths, SQL) to the client.
  console.error('[themes]', err);
  res.status(500).json({ error: 'Internal server error', code: 'internal', reasons: ['Internal server error'], warnings: [] });
}
