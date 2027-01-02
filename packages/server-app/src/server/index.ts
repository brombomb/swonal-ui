import { addInstalledProgramMovements, mediaDirectory } from './services/programImport';
import { upgradeLibrarySlots } from './services/libraryEnrollment';
import crypto from 'crypto';
import dotenv from 'dotenv';
import cors from 'cors';
import express, { NextFunction, Request, Response } from 'express';
import rateLimit from 'express-rate-limit';
import fs from 'fs';
import http from 'http';
import path from 'path';

// Load package-local .env first, then monorepo root .env, filling any missing or empty values
// Set SWONAL_SKIP_DOTENV=1 in clean-room CI runs to avoid loading developer .env files
if (process.env.SWONAL_SKIP_DOTENV !== '1') {
  for (const envPath of [
    path.resolve(process.cwd(), '.env'),
    path.resolve(__dirname, '../../../.env'),
    path.resolve(__dirname, '../../../../.env'),
  ]) {
    if (!fs.existsSync(envPath)) continue;
    const parsed = dotenv.parse(fs.readFileSync(envPath));
    for (const [k, v] of Object.entries(parsed)) {
      if (!process.env[k]?.trim() && v.trim()) {
        process.env[k] = v;
      }
    }
  }
}
import WebSocket, { WebSocketServer } from 'ws';
import { ZodError } from 'zod';
import { SSEServerTransport } from '@modelcontextprotocol/sdk/server/sse.js';
import { StreamableHTTPServerTransport } from '@modelcontextprotocol/sdk/server/streamableHttp.js';
import { prisma } from './db';
import { requiresProgramTargets } from '../routineCompatibility';
import { CORE_CATALOG_EXERCISES, reconcileExerciseCatalog } from './services/exerciseCatalog';
import { runStartupSchemaUpgrades } from './services/schemaUpgrade';
import { LiveHeartRateStore } from './services/heartRate';
import { createSwonalMcpServer, clearPendingQueuedWorkout, getPendingQueuedWorkout } from './mcp/mcpServer';
import { UnknownExerciseError, unknownExerciseErrorBody } from './services/exerciseValidation';
import { SqliteBackupImportError } from './services/sqliteBackupImport';
import { musicRegistry } from './music/Registry';
import { createApiRouter } from './routes/apiRoutes';
import { importExerciseVideos, recoverExerciseVideoImports } from './services/exerciseVideoImport';
import { createDaemonRouter } from './routes/daemonRoutes';
import { createMusicRouter } from './routes/musicRoutes';
import { createSpotifyRouter } from './routes/spotify';
import { createAuthRouter } from './routes/authRoutes';
import { createFriendsRouter } from './routes/friendsRoutes';
import { createSyncRouter } from './routes/syncRoutes';
import { createThemeRouter, themeBodyErrorHandler } from './routes/themeRoutes';
import { ThemeLibrary } from './themes/themeLibrary';
import { startScheduledBackupLoop } from './services/backupService';
import { createRejectionRecorder, recordKioskPushFailed, recordKioskSessionEvent } from './services/healthService';
import { getServerConfig } from './config';
import { isDirectLocalhost, isRequestAuthenticated } from './services/authService';
import {
  getEffectivePublicBaseUrl,
  getExperimentalModesEnabled,
  setExperimentalModesEnabled,
} from './services/runtimeSettings';
import { sweepOrphanedLifterRows } from './services/lifterRows';
import { sessionCoordinator } from './services/sessionState';
import { ACCESSORIES, declarationOwnerOf, declarationRequestOf, expectedAccessoryOf } from './accessories';
import { ROTATION_REFUSAL_MATCH_MS, rotationWeightHold } from './services/rotationWeight';
import { COMPOSITE_MODES } from './modeCombos';
import { homeAssistantBus } from './integrations/homeAssistantBus';
import {
  CommandDaemonState,
  DaemonDecisionRelay,
  tagDaemonFrame,
  tagKioskFrame,
  untaggedFrame,
  type DaemonLoadRefusal,
} from './daemonDecision';

export interface SwonalServerOptions {
  port?: number;
  daemonHttpUrl?: string;
  daemonWsUrl?: string;
  connectDaemonWs?: boolean;
}

export interface SwonalServerHandle {
  app: express.Express;
  server: http.Server;
  port: number;
  close: () => Promise<void>;
  /** For tests: how many /ws clients the server still counts as connected (a closed one is dropped on its close). */
  browserClientCount: () => number;
}

/**
 * How long after a /ws client's set_weight was forwarded a refusal attributed to no one still goes to that client as
 * it came (relayUnattributedRefusal). As long as the kiosk's own window for matching a refusal to its last load
 * (MotorAccessoryGate.REFUSAL_MATCH_MS): a refusal the daemon sends late (it waited on its command lock through a
 * board-link reconnect) must still reach its sender unmarked, or the kiosk owes nothing for it.
 */
export const CLIENT_REFUSAL_MATCH_MS = 10_000;

/**
 * How long a forwarded load's request id is kept to route the daemon's load_applied to its sender: well past the
 * client's own wait (OWED_LOAD_REFUSAL_MATCH_MS), so a slow write's answer still finds it, and bounded so ids the
 * daemon never answers don't pile up.
 */
export const LOAD_ACK_ROUTE_MS = 60_000;

/**
 * safety_event reasons for a Smart Handle / Bar engage the daemon held instead of a cutout: ACCESSORY_PENDING (an
 * app's declared attachment isn't active, `expect_accessory`), STEP_LOAD_PENDING (a kiosk holds button engages
 * while a step load waits), OFF_TONAL_STEP (a kiosk shows a move done off the Tonal, `off_tonal_step`) and
 * MODE_SWITCH_IN_PROGRESS (a switch to Custom or Stock holds every engage until it finishes). The engage is held, not
 * cut. A held press whose weight off the daemon couldn't confirm comes as HELD_PRESS_NOT_CONFIRMED_OFF instead, which
 * is not listed here: a cutout.
 */
const HELD_BUTTON_ENGAGE_REASONS = new Set([
  'ACCESSORY_PENDING',
  'STEP_LOAD_PENDING',
  'OFF_TONAL_STEP',
  'MODE_SWITCH_IN_PROGRESS',
]);

const DAEMON_FORWARD_TYPES = new Set([
  'set_weight',
  'toggle_weight',
  'enable_weight',
  'disable_weight',
  'set_accessory',
  'set_arm_positions',
  'reset_reps',
  'simulate_ble',
  'simulate_bar_tilt',
]);

export async function createSwonalServer(
  options: SwonalServerOptions = {}
): Promise<SwonalServerHandle> {
  const serverConfig = getServerConfig();

  // Existing installs that skipped `prisma db push`: add the newer columns first. A failed SetLog or
  // User upgrade throws, so the server doesn't start serving set writes or user reads that would fail.
  await runStartupSchemaUpgrades(prisma);

  // Bring built-in exercises up to date with packages/catalog on every start (idempotent).
  // A failure is logged, not fatal: the server still runs on the exercises it already has.
  try {
    await reconcileExerciseCatalog(prisma, { entries: CORE_CATALOG_EXERCISES });
  } catch (err) {
    console.error('[catalog] exercise catalog reconcile failed:', err);
  }

  try {
    await addInstalledProgramMovements();
  } catch {
    console.warn('[programs] Could not restore installed program movements.');
  }

  try {
    await upgradeLibrarySlots();
  } catch {
    console.warn('[programs] Could not refresh legacy library workouts. Keeping saved templates.');
  }

  // Routines and friends a removed lifter left live (before removal flagged them). A failure is
  // logged, not fatal: the lists already skip them.
  try {
    const swept = await sweepOrphanedLifterRows(prisma);
    if (swept.templates + swept.friends > 0) {
      console.log(`[users] removed ${swept.templates} routine(s) and ${swept.friends} friend(s) of deleted lifters`);
    }
  } catch (err) {
    console.error('[users] orphaned routine sweep failed:', err);
  }

  // Never auto-seed dummy profiles (Alex & Taylor) on startup. Built-in exercises are already
  // reconciled above via reconcileExerciseCatalog(); tests/dev can invoke prisma/seed.ts explicitly.

  await sessionCoordinator.selectFallbackIfMissing(prisma);

  const daemonHttpUrl =
    options.daemonHttpUrl ?? serverConfig.TONAL_DAEMON_URL;
  const daemonWsUrl =
    options.daemonWsUrl ?? serverConfig.TONAL_DAEMON_WS_URL;
  const connectDaemonWs = options.connectDaemonWs ?? true;

  const isAllowedOrigin = (origin: string): boolean => {
    try {
      const parsed = new URL(origin);
      if (parsed.protocol !== 'http:' && parsed.protocol !== 'https:') {
        return false;
      }
      const host = parsed.hostname.toLowerCase().replace(/^\[|\]$/g, '');
      const isLocalOrLan =
        host === 'localhost' ||
        host === '127.0.0.1' ||
        host === '::1' ||
        host.endsWith('.local') ||
        /^10\.\d+\.\d+\.\d+$/.test(host) ||
        /^192\.168\.\d+\.\d+$/.test(host) ||
        /^172\.(1[6-9]|2\d|3[0-1])\.\d+\.\d+$/.test(host);

      const publicBase = getEffectivePublicBaseUrl();
      let isPublicOrigin = false;
      if (publicBase) {
        try {
          isPublicOrigin = new URL(publicBase).origin === parsed.origin;
        } catch {
          isPublicOrigin = false;
        }
      }
      return isLocalOrLan || isPublicOrigin;
    } catch {
      return false;
    }
  };

  const app = express();
  app.set('trust proxy', 'loopback');
  app.use(
    cors({
      origin: (origin, callback) => {
        if (!origin || isAllowedOrigin(origin)) {
          callback(null, true);
          return;
        }
        callback(new Error('CORS origin not allowed'));
      },
    })
  );
  const jsonParserDefault = express.json({ limit: '2mb' });
  app.use((req, res, next) => {
    // /api/admin/restore/* and /api/media/upload use route-specific larger body parsers mounted after /api auth.
    const routePath = req.path.replace(/\/+$/, '').toLowerCase();
    if (
      routePath === '/api/admin/restore/json' ||
      routePath === '/api/admin/restore/db' ||
      routePath === '/api/media/upload'
    ) {
      next();
      return;
    }
    jsonParserDefault(req, res, next);
  });
  // A push whose body can't be read never reaches its route.
  app.use('/api/sync/push', (err: { status?: number }, req: Request, _res: Response, next: NextFunction) => {
    if (isRequestAuthenticated(req)) {
      const reason = err.status === 413 ? 'The upload is too large for this server.' : 'The upload could not be read.';
      void recordKioskPushFailed(req.headers, new Error(reason));
    }
    next(err);
  });

  homeAssistantBus.init();

  // Self-hosted exercise form demo media (/data/media or local data/media)
  const resolvedMediaDir = mediaDirectory();
  if (!fs.existsSync(resolvedMediaDir)) {
    fs.mkdirSync(resolvedMediaDir, { recursive: true });
  }
  await recoverExerciseVideoImports(resolvedMediaDir);
  app.use('/media', (req, res, next) => {
    // Match the decoded filename served by express.static, including escaped names and range requests.
    let name: string;
    try { name = path.basename(path.posix.normalize(decodeURIComponent(req.path))); }
    catch { res.status(400).end(); return; }
    if (path.extname(name).toLowerCase() === '.svg') {
      res.set('Content-Security-Policy', "default-src 'none'; sandbox");
      res.set('X-Content-Type-Options', 'nosniff');
    }
    if (/^program-.*\.mp4$/i.test(name)) {
      res.set('Cache-Control', 'private, no-store');
      if (!isRequestAuthenticated(req)) {
        res.status(401).end();
        return;
      }
    }
    next();
  }, express.static(resolvedMediaDir));

  const httpServer = http.createServer(app);
  const wss = new WebSocketServer({ noServer: true, maxPayload: 64 * 1024 });
  const syncWss = new WebSocketServer({ noServer: true });
  const browserClients = new Set<WebSocket>();
  const tonalSyncClients = new Set<WebSocket>();
  const programTargetSyncClients = new WeakSet<WebSocket>();

  httpServer.on('upgrade', (req, socket, head) => {
    const origin = req.headers.origin;
    if (origin && !isAllowedOrigin(origin)) {
      socket.write('HTTP/1.1 403 Forbidden\r\nConnection: close\r\n\r\n');
      socket.destroy();
      return;
    }
    const pathname = (req.url || '/').split('?')[0];
    if (pathname === '/ws') {
      wss.handleUpgrade(req, socket, head, (ws) => {
        wss.emit('connection', ws, req);
      });
    } else if (pathname === '/ws/sync') {
      syncWss.handleUpgrade(req, socket, head, (ws) => {
        syncWss.emit('connection', ws, req);
      });
    } else {
      socket.destroy();
    }
  });

  const stopBackupLoop = startScheduledBackupLoop(prisma);
  const recordSyncRejected = createRejectionRecorder();

  let daemonWs: WebSocket | null = null;
  let daemonConnected = false;
  // A new id for each daemon link (null while down), sent with every daemon_status: a client that reconnects sees
  // from it whether the daemon link dropped while it was away (such as a daemon restart it missed). A restart of this
  // server starts a new link too, so it reads as one.
  let daemonLinkId: string | null = null;
  // The daemon's own state on its current socket (weight on or off, its motor-board link, how fresh): read from its
  // own frames, also while sync telemetry replaces them in latestTelemetry, for the load checks below.
  const commandDaemon = new CommandDaemonState();
  // While a paired kiosk's frames are shown in place of the daemon's, the daemon's decision fields go out on their own.
  const daemonDecisions = new DaemonDecisionRelay();
  let reconnectTimer: ReturnType<typeof setTimeout> | null = null;
  let heartbeatTimer: ReturnType<typeof setInterval> | null = null;
  let closing = false;
  let lastSyncTelemetryAt = 0;
  let latestTelemetry: Record<string, unknown> = {
    type: 'telemetry',
    mode: 'CUSTOM',
    weight_enabled: false,
    target_weight_lb: 45,
    applied_resistance_lb: 0,
    profile_mode: 'standard',
    modifier_pct: 0,
    rep_count: 0,
    accessory: 'HANDLES',
    left_cable: { position: 0, velocity: 0, load_lb: 0 },
    right_cable: { position: 0, velocity: 0, load_lb: 0 },
    arm_positions: {
      height: { left: 4, right: 4 },
      rotation: { left: 2, right: 2, left_unlocked: false, right_unlocked: false },
      angle: { left: 1, right: 1 },
    },
  };

  let prevConfirmedWeightEngaged: boolean | null = null;
  let lastTelemetrySource: 'daemon' | 'kiosk_sync' | null = null;

  const cancelRestIfWeightEngaged = (
    source: 'daemon' | 'kiosk_sync',
    frame: Record<string, unknown>
  ): void => {
    const engaged =
      typeof frame.weight_enabled === 'boolean' ? frame.weight_enabled : frame.device_enabled === true;
    const confirmedEngaged = engaged && frame.held_press_confirming !== true;
    const wasConfirmedEngaged = prevConfirmedWeightEngaged;
    prevConfirmedWeightEngaged = confirmedEngaged;
    lastTelemetrySource = source;
    if (wasConfirmedEngaged === false && confirmedEngaged) {
      sessionCoordinator.clearRestTimerIfActive();
    }
  };

  const normalizeTelemetryFrame = (
    incoming: Record<string, unknown>,
    fallback: Record<string, unknown>
  ): Record<string, unknown> => {
    const isObj = (v: unknown): v is Record<string, unknown> =>
      typeof v === 'object' && v !== null && !Array.isArray(v);
    const fbLeft = isObj(fallback.left_cable)
      ? fallback.left_cable
      : { position: 0, velocity: 0, load_lb: 0 };
    const fbRight = isObj(fallback.right_cable)
      ? fallback.right_cable
      : { position: 0, velocity: 0, load_lb: 0 };
    const fbArms = isObj(fallback.arm_positions)
      ? fallback.arm_positions
      : {
          height: { left: 4, right: 4 },
          rotation: { left: 2, right: 2, left_unlocked: false, right_unlocked: false },
          angle: { left: 1, right: 1 },
        };
    const inLeft = isObj(incoming.left_cable) ? incoming.left_cable : {};
    const inRight = isObj(incoming.right_cable) ? incoming.right_cable : {};
    const inArms = isObj(incoming.arm_positions) ? incoming.arm_positions : {};
    return {
      ...fallback,
      ...incoming,
      type: 'telemetry',
      left_cable: { ...fbLeft, ...inLeft },
      right_cable: { ...fbRight, ...inRight },
      arm_positions: {
        height: {
          ...(isObj(fbArms.height) ? fbArms.height : { left: 4, right: 4 }),
          ...(isObj(inArms.height) ? inArms.height : {}),
        },
        rotation: {
          ...(isObj(fbArms.rotation)
            ? fbArms.rotation
            : { left: 2, right: 2, left_unlocked: false, right_unlocked: false }),
          ...(isObj(inArms.rotation) ? inArms.rotation : {}),
        },
        angle: {
          ...(isObj(fbArms.angle) ? fbArms.angle : { left: 1, right: 1 }),
          ...(isObj(inArms.angle) ? inArms.angle : {}),
        },
      },
    };
  };

  const broadcastToSyncClients = (payload: Record<string, unknown>) => {
    const serialized = JSON.stringify(payload);
    const workout = payload.workout as { blocks?: unknown } | undefined;
    const nativeTargets = payload.type === 'workout_queued' && requiresProgramTargets(workout?.blocks);
    for (const client of tonalSyncClients) {
      if (client.readyState === WebSocket.OPEN && (!nativeTargets || programTargetSyncClients.has(client))) {
        client.send(serialized);
      }
    }
  };

  const broadcastToClients = (payload: Record<string, unknown>) => {
    const serialized = JSON.stringify(payload);
    for (const client of browserClients) {
      if (client.readyState === WebSocket.OPEN) {
        client.send(serialized);
      }
    }
    if (
      payload.type === 'program_shelf_updated' ||
      payload.type === 'users_updated' ||
      payload.type === 'user_updated' ||
      // A Workout Screen layout changed (Companion): stored with a new profile revision, which a pull brings in.
      payload.type === 'screen_prefs_updated' ||
      payload.type === 'templates_updated' ||
      payload.type === 'exercises_updated'
    ) {
      broadcastToSyncClients({ type: 'sync_poke' });
    }
  };

  // The /ws client whose set_weight the server last forwarded to the daemon, and when. The daemon's refusal names
  // no request: the first set_weight refusal after it that isn't the rotation weight's consumes it (sets it to
  // null), and answers it if within ROTATION_REFUSAL_MATCH_MS. A later refusal, before another client's set_weight
  // is forwarded, is attributed to no one (see relayUnattributedRefusal).
  let lastSetWeightSender: { client: WebSocket; atMs: number } | null = null;
  // When the server last forwarded each /ws client's set_weight to the daemon (see relayUnattributedRefusal).
  const lastSetWeightForwardAt = new Map<WebSocket, number>();
  // The /ws client whose set_accessory the server last forwarded, and when. A browser flags every one, so the
  // daemon refuses one under load; its refusal names no request and goes to this client as its own if it comes within
  // ROTATION_REFUSAL_MATCH_MS (see the error handler).
  let lastSetAccessorySender: { client: WebSocket; atMs: number } | null = null;
  // When the server last forwarded each /ws client's set_accessory to the daemon (see relayUnattributedRefusal).
  const lastSetAccessoryForwardAt = new Map<WebSocket, number>();
  // Each flagged set_weight / set_accessory a /ws client sent naming a request id goes to the daemon under an id of
  // the server's own (keyed here), never the client's: two clients may name the same id, and each must still get only
  // its own answer. The daemon's load_applied names the server's id and goes to that client only, naming the
  // client's own id again. Kept LOAD_ACK_ROUTE_MS, and dropped with the daemon link.
  const loadAckRoutes = new Map<string, { client: WebSocket; request: string; atMs: number }>();
  const loadAckPrefix = `srv-${crypto.randomUUID().slice(0, 8)}`;
  let loadAckCount = 0;
  // The clock these are read on: monotonic, so an NTP sync or a manual clock set between a forward and
  // its refusal can't move the refusal out of its window and send it to its own sender marked as another client's.
  const monoNowMs = () => performance.now();

  /**
   * Relays a daemon refusal of a client's set_weight: as it came to [sender], and marked `"origin": "other-client"`
   * to every other /ws client, so none takes it for a refusal of its own load (a kiosk would back off and owe a
   * weight it never sent). Only one refusal per forwarded set_weight is relayed this way. With two set_weights in
   * flight within one round trip the first refusal goes to the later sender as its own (and to the earlier one
   * marked), and the second as it came to every client whose set_weight went out within CLIENT_REFUSAL_MATCH_MS
   * (relayUnattributedRefusal), so the earlier sender still gets one unmarked. With only
   * one of them refused, that refusal can be attributed to the wrong sender, but harmlessly: a refusal goes to the
   * newest forward, so a misattributed one is always the earlier forward's, and the daemon applies commands in
   * arrival order, so the later, accepted weight is the one on the motor, the newest pick. The earlier sender owing
   * nothing is then right: owing its weight would put the older weight back at the next weight-off. Matching each
   * refusal to its send exactly would need a request id echoed by the daemon.
   */
  const relayClientRefusal = (msg: Record<string, unknown>, sender: WebSocket) => {
    const own = JSON.stringify(msg);
    const others = JSON.stringify({ ...msg, origin: 'other-client' });
    for (const client of browserClients) {
      if (client.readyState === WebSocket.OPEN) client.send(client === sender ? own : others);
    }
  };

  /**
   * Relays a set_weight (or set_accessory) refusal attributed to no client (a second one after a forward, or one
   * that came over ROTATION_REFUSAL_MATCH_MS after it): as it came to each /ws client whose own command of that type
   * was forwarded within CLIENT_REFUSAL_MATCH_MS ([forwardAt]; it may be theirs, the late sender's included), and
   * marked `"origin": "other-client"` to the rest. A client with no recent forward (an idle kiosk whose last load
   * went in long ago) then never takes it for its own.
   */
  const relayUnattributedRefusal = (msg: Record<string, unknown>, forwardAt = lastSetWeightForwardAt) => {
    const own = JSON.stringify(msg);
    const others = JSON.stringify({ ...msg, origin: 'other-client' });
    const now = monoNowMs();
    for (const client of browserClients) {
      if (client.readyState !== WebSocket.OPEN) continue;
      const at = forwardAt.get(client);
      const recent = at !== undefined && now - at >= 0 && now - at <= CLIENT_REFUSAL_MATCH_MS;
      client.send(recent ? own : others);
    }
  };

  // server-app's own refusal of a load (CommandDaemonState.loadRefusal), coded as the daemon's.
  const daemonLoadRefusalMessage = (
    command: 'set_weight' | 'set_accessory',
    refusal: DaemonLoadRefusal
  ): Record<string, unknown> => {
    // The engaged texts as before (a kiosk test quotes the set_weight one).
    const what = command === 'set_weight' ? 'weight' : 'the attachment';
    const message =
      refusal.reason === 'engaged'
        ? `Cannot change ${what} from remote WebSocket while resistance is engaged`
        : refusal.reason === 'link_lost'
          ? 'Refused: motor board link lost (reconnecting)'
          : `Cannot change ${what} from remote WebSocket: the daemon hasn't reported the weight off just now`;
    return { type: 'error', code: refusal.code, command, message };
  };

  const sendToDaemon = (msg: Record<string, unknown>): boolean => {
    if (daemonWs && daemonWs.readyState === WebSocket.OPEN) {
      daemonWs.send(JSON.stringify(msg));
      return true;
    }
    return false;
  };

  // Fail-safe WEIGHT OFF: over the daemon socket and its loopback HTTP endpoint, whether or not
  // either is up and whatever the last telemetry said (never trust it to mean "off"). Neither path
  // confirms the motor disengaged (no daemon ack protocol); the daemon's heartbeat watchdog and
  // disconnect/inactivity cutoffs stay the backstop. Resolves true when the HTTP endpoint accepted
  // it; a refused or failed request is logged loudly instead of passing silently.
  const disableResistance = async (): Promise<boolean> => {
    const viaSocket = sendToDaemon({ type: 'disable_weight' });
    const socketNote = viaSocket ? 'the socket command was sent' : 'the daemon socket is down too';
    try {
      const res = await fetch(`${daemonHttpUrl}/api/motor/disable`, { method: 'POST' });
      if (res.ok) return true;
      console.error(`[SwonalServer] WEIGHT OFF: daemon HTTP disable answered ${res.status}; ${socketNote}.`);
    } catch (err) {
      console.error(`[SwonalServer] WEIGHT OFF: daemon HTTP disable failed (${String(err)}); ${socketNote}.`);
    }
    return false;
  };

  let activeUserCache: { id: string; name: string; accentColor: string; themeMode: string; weightUnit: string } | null = null;
  const syncActiveUserCache = async (userId: string) => {
    const u = await prisma.user.findUnique({ where: { id: userId } });
    if (u) {
      activeUserCache = {
        id: u.id,
        name: u.name,
        accentColor: u.accentColor,
        themeMode: u.themeMode,
        weightUnit: u.weightUnit,
      };
    }
  };
  void syncActiveUserCache(sessionCoordinator.getState().activeUserId);

  const publishHaState = (safetyFault?: string | null) => {
    const st = sessionCoordinator.getState();
    if (!activeUserCache || activeUserCache.id !== st.activeUserId) {
      void syncActiveUserCache(st.activeUserId);
    }
    homeAssistantBus.publishStateIfChanged({
      userId: st.activeUserId,
      userName: activeUserCache?.name,
      accentColor: activeUserCache?.accentColor,
      themeMode: activeUserCache?.themeMode,
      weightUnit: activeUserCache?.weightUnit,
      partnerModeEnabled: st.partnerModeEnabled,
      weightEnabled: Boolean(latestTelemetry.weight_enabled),
      targetWeightLb: Number(latestTelemetry.target_weight_lb ?? 45),
      mode: String(latestTelemetry.profile_mode ?? 'standard'),
      accessory: String(latestTelemetry.accessory ?? 'HANDLES'),
      repCount: Number(latestTelemetry.rep_count ?? 0),
      safetyFault: safetyFault ?? null,
    });
  };

  const onStateChanged = (state: ReturnType<typeof sessionCoordinator.getState>) => {
    broadcastToClients({ type: 'session_state', state });
    void syncActiveUserCache(state.activeUserId).then(() => publishHaState());
  };
  const onWorkoutQueued = (payload: unknown) => {
    broadcastToClients({ type: 'workout_queued', workout: payload });
    broadcastToSyncClients({ type: 'workout_queued', workout: payload });
    void homeAssistantBus.publishSessionEvent('workout_queued', {
      userId: sessionCoordinator.getState().activeUserId,
      workout: payload,
    });
  };

  const resetOutgoingReps = () => sendToDaemon({ type: 'reset_reps' });
  sessionCoordinator.on('work_in_lifter_changing', resetOutgoingReps);
  sessionCoordinator.on('state_changed', onStateChanged);
  sessionCoordinator.on('workout_queued', onWorkoutQueued);

  let experimentalModesQueue: Promise<unknown> = Promise.resolve();

  const canSendDaemonBearerToken = (urlStr: string): boolean => {
    try {
      const u = new URL(urlStr);
      if (u.protocol === 'https:') return true;
      const host = u.hostname.replace(/^\[|\]$/g, '').toLowerCase();
      return host === '127.0.0.1' || host === 'localhost' || host === '::1';
    } catch {
      return false;
    }
  };

  const postExperimentalModesToDaemon = async (enabled: boolean): Promise<boolean> => {
    try {
      const headers: Record<string, string> = { 'Content-Type': 'application/json' };
      const daemonToken = (process.env.DAEMON_API_TOKEN ?? '').trim();
      if (daemonToken && canSendDaemonBearerToken(daemonHttpUrl)) {
        headers.Authorization = `Bearer ${daemonToken}`;
      }
      const resp = await fetch(`${daemonHttpUrl}/api/motor/experimental-modes`, {
        method: 'POST',
        headers,
        body: JSON.stringify({ enabled }),
        signal: AbortSignal.timeout(2000),
      });
      if (!resp.ok) {
        console.warn(`[daemon] experimental-modes sync failed with HTTP ${resp.status}`);
        return false;
      }
      return true;
    } catch (err) {
      console.warn('[daemon] experimental-modes sync failed:', err instanceof Error ? err.message : err);
      return false;
    }
  };

  const enqueueExperimentalModesOp = <T>(fn: () => Promise<T>): Promise<T> => {
    const next = experimentalModesQueue.then(fn, fn);
    experimentalModesQueue = next.then(
      () => undefined,
      () => undefined
    );
    return next;
  };

  const updateExperimentalModes = (enabled: boolean): Promise<{ ok: boolean; enabled: boolean }> =>
    enqueueExperimentalModesOp(async () => {
      if (!enabled) {
        // Persist opt-out immediately so a failed daemon revert can never replay a stale opt-in on reconnect.
        const saved = setExperimentalModesEnabled(false);
        broadcastToClients({ type: 'experimental_modes_updated', enabled: saved });
        if (daemonConnected) {
          const synced = await postExperimentalModesToDaemon(false);
          if (!synced) {
            return { ok: false, enabled: saved };
          }
        }
        return { ok: true, enabled: saved };
      }
      if (daemonConnected) {
        const synced = await postExperimentalModesToDaemon(true);
        if (!synced) {
          return { ok: false, enabled: getExperimentalModesEnabled() };
        }
      }
      const saved = setExperimentalModesEnabled(true);
      broadcastToClients({ type: 'experimental_modes_updated', enabled: saved });
      return { ok: true, enabled: saved };
    });

  const syncPersistedExperimentalModesOnReconnect = (): void => {
    void enqueueExperimentalModesOp(async () => {
      if (!daemonConnected) return;
      await postExperimentalModesToDaemon(getExperimentalModesEnabled());
    });
  };

  const connectToDaemon = () => {
    if (closing || !connectDaemonWs) return;
    try {
      const ws = new WebSocket(daemonWsUrl);
      daemonWs = ws;

      ws.on('open', () => {
        daemonConnected = true;
        daemonLinkId = crypto.randomUUID();
        commandDaemon.reset();
        broadcastToClients({ type: 'daemon_status', connected: true, daemonLinkId });
        ws.send(JSON.stringify({ type: 'ping' }));
        syncPersistedExperimentalModesOnReconnect();
      });

      ws.on('message', (raw) => {
        try {
          const msg = JSON.parse(raw.toString()) as Record<string, unknown>;
          if (msg.type === 'telemetry') {
            // A Work-In rotation weight the daemon refused goes out on its first frame reading the weight off.
            rotationWeightHold.onDaemonTelemetry(msg, Date.now(), sendToDaemon);
            commandDaemon.frame(msg, monoNowMs());
            // Suppress direct/mock daemon telemetry while a paired tablet is streaming live sync telemetry
            if (tonalSyncClients.size > 0 && Date.now() - lastSyncTelemetryAt < 10_000) {
              // What a browser decides an owed step load from must still be this daemon's (daemonDecision.ts).
              const decision = daemonDecisions.next(msg, daemonLinkId, monoNowMs());
              if (decision) broadcastToClients(decision);
              return;
            }
            latestTelemetry = normalizeTelemetryFrame(untaggedFrame(msg), latestTelemetry);
            cancelRestIfWeightEngaged('daemon', msg);
            publishHaState();
          } else if (msg.type === 'error') {
            // A refusal of the server's own Work-In rotation weight holds it for a resend (see RotationWeightHold).
            // The daemon's refusal names no request: the one the server claims as its rotation weight's is relayed
            // marked `"origin": "server"`, so no client takes it for a refusal of its own load. The first other
            // set_weight refusal since a client's set_weight was forwarded answers that client, if within
            // ROTATION_REFUSAL_MATCH_MS: it goes to that client as it came and to the others marked
            // `"origin": "other-client"` (relayClientRefusal). It clears lastSetWeightSender either way, so a second
            // refusal before another client's set_weight is forwarded is attributed to no one: it goes as it came
            // only to clients whose set_weight was forwarded within CLIENT_REFUSAL_MATCH_MS, and marked to the
            // rest (relayUnattributedRefusal). A set_accessory refusal goes the same way, matched against
            // set_accessory forwards, so no browser shows another's refused pick as its own and a kiosk whose
            // attachment went out first still gets one unmarked. Every other error is relayed to every client as
            // it came.
            if (rotationWeightHold.onDaemonError(msg, Date.now())) {
              msg.origin = 'server';
            } else if (msg.command === 'set_weight') {
              if (lastSetWeightSender) {
                const { client: sender, atMs } = lastSetWeightSender;
                lastSetWeightSender = null;
                const age = monoNowMs() - atMs;
                if (age >= 0 && age <= ROTATION_REFUSAL_MATCH_MS) {
                  relayClientRefusal(msg, sender);
                  return;
                }
              }
              relayUnattributedRefusal(msg);
              return;
            } else if (msg.command === 'set_accessory') {
              const last = lastSetAccessorySender;
              lastSetAccessorySender = null;
              const age = last ? monoNowMs() - last.atMs : -1;
              if (last && age >= 0 && age <= ROTATION_REFUSAL_MATCH_MS) {
                relayClientRefusal(msg, last.client);
              } else {
                relayUnattributedRefusal(msg, lastSetAccessoryForwardAt);
              }
              return;
            }
          } else if (msg.type === 'load_applied') {
            // A flagged load went to the motor (the daemon's write returned): only the client whose load it named (by
            // the server's own id) is told, with that client's request id. One naming no request, or one this server
            // didn't forward (its own rotation weight, an older client's), goes to no one.
            const request = typeof msg.request === 'string' ? msg.request : '';
            const route = request ? loadAckRoutes.get(request) : undefined;
            if (route) {
              loadAckRoutes.delete(request);
              const age = monoNowMs() - route.atMs;
              if (age >= 0 && age <= LOAD_ACK_ROUTE_MS && route.client.readyState === WebSocket.OPEN) {
                route.client.send(JSON.stringify({ ...msg, request: route.request }));
              }
            }
            return;
          } else if (msg.type === 'safety_event') {
            // A Smart Handle / Bar engage the daemon held (HELD_BUTTON_ENGAGE_REASONS) is no cutout: nothing engaged
            // and nothing was cut, so no safety fault or cutout goes to Home Assistant (the kiosk reports none
            // either). The clients still get it, to say why the press did nothing.
            if (!HELD_BUTTON_ENGAGE_REASONS.has(String(msg.reason))) {
              publishHaState(String(msg.reason || 'SAFETY_CUTOUT'));
              void homeAssistantBus.publishSessionEvent('safety_cutout', {
                userId: sessionCoordinator.getState().activeUserId,
                reason: msg.reason,
                delta: msg.delta,
              });
            }
          } else if (msg.type === 'handle_event' && msg.action === 'spotify_next') {
            const activeUserId = sessionCoordinator.getState().activeUserId;
            void prisma.user
              .findUnique({ where: { id: activeUserId } })
              .then(async (user) => {
                const providerId = user?.preferredMusicProvider ?? 'spotify';
                await musicRegistry.get(providerId).nextTrack(activeUserId);
                broadcastToClients({
                  type: 'music_updated',
                  userId: activeUserId,
                  provider: providerId,
                });
              })
              .catch(() => {});
          }
          // A frame says it is this daemon's, on this link (daemonDecision.ts).
          if (msg.type === 'telemetry') {
            daemonDecisions.frameRelayed();
            broadcastToClients(tagDaemonFrame(msg, daemonLinkId));
          } else {
            broadcastToClients(msg);
          }
        } catch {
          // Ignore malformed frame
        }
      });

      ws.on('close', () => {
        daemonConnected = false;
        daemonLinkId = null;
        commandDaemon.reset();
        if (lastTelemetrySource === 'daemon') {
          prevConfirmedWeightEngaged = null;
          lastTelemetrySource = null;
        }
        daemonWs = null;
        // A load forwarded on that link is never answered on the next one.
        loadAckRoutes.clear();
        // A rotation weight held for this link never goes out on the next one (see daemonDisconnected).
        rotationWeightHold.daemonDisconnected();
        broadcastToClients({ type: 'daemon_status', connected: false, daemonLinkId: null });
        if (!closing) {
          reconnectTimer = setTimeout(connectToDaemon, 2500);
        }
      });

      ws.on('error', () => {
        // Error is followed by close event
      });
    } catch {
      if (!closing) {
        reconnectTimer = setTimeout(connectToDaemon, 2500);
      }
    }
  };

  let lastClientPingAt = 0;

  if (connectDaemonWs) {
    connectToDaemon();
    heartbeatTimer = setInterval(() => {
      if (daemonWs && daemonWs.readyState === WebSocket.OPEN) {
        // Only forward liveness heartbeat if an active UI client pinged within the last 5s
        if (browserClients.size > 0 && Date.now() - lastClientPingAt < 5000) {
          daemonWs.send(JSON.stringify({ type: 'ping' }));
        }
      }
    }, 2000);
  }

  wss.on('connection', (client, req) => {
    client.on('error', () => client.terminate());
    if (!isRequestAuthenticated(req)) {
      if (!isDirectLocalhost(req)) {
        client.close(1008, 'Authentication required');
        return;
      }
      // Emergency only. Never register as a browser, send state, relay a
      // heartbeat, or forward a caller-controlled payload to the motor.
      client.on('message', (raw, binary) => {
        if (binary) return;
        try {
          const text = raw.toString();
          if (text.length <= 128 && JSON.parse(text)?.type === 'disable_weight') {
            void disableResistance();
          }
        } catch {
          // Malformed frames carry no authority.
        }
      });
      return;
    }
    browserClients.add(client);
    lastClientPingAt = Date.now();
    client.send(JSON.stringify({ type: 'daemon_status', connected: daemonConnected, daemonLinkId }));
    client.send(JSON.stringify({ type: 'tonal_sync_status', connected: tonalSyncClients.size > 0 }));
    client.send(
      JSON.stringify({ type: 'session_state', state: sessionCoordinator.getState() })
    );
    // Replayed from the cache, not a frame the daemon just sent: clients show it but must not take
    // it as the motor's current state (it can be the startup default or predate a daemon restart).
    client.send(JSON.stringify({ ...latestTelemetry, snapshot: true }));

    client.on('message', async (raw) => {
      try {
        const msg = JSON.parse(raw.toString()) as Record<string, unknown>;
        const type = String(msg.type || '');

        if (type === 'ping') {
          lastClientPingAt = Date.now();
          sendToDaemon({ type: 'ping' });
          client.send(JSON.stringify({ type: 'pong' }));
          return;
        }

        if (type === 'expect_accessory') {
          // A client's declaration of the attachment its step owes (null clears it), relayed to the daemon, which
          // holds Smart Handle / Bar engages while it differs from the active attachment (DECISIONS section 8). It
          // changes no weight, mode or attachment, so it is never refused for an engaged weight or a lost board link.
          // Checked in this order: the message (INVALID: no known attachment or null, or a clear naming no owner),
          // then the daemon link (LINK_LOST: the client sends it again once there is one). Anything else goes out,
          // normalized, with the owner it names (and a clear's request id). Whose declaration a clear may remove is
          // the daemon's call alone (NOT_OWNER in its reply): it holds the declaration, also one restored from its
          // file after a restart or made by the kiosk on its direct link, which this server can't see. The daemon's
          // accessory_expectation reply is relayed to every client like its other messages, as it came: each names
          // the request id of the clear it answers (a NOT_OWNER one the clear's owner too), so a client settles only
          // its own clear.
          const accessory = expectedAccessoryOf(msg);
          const owner = declarationOwnerOf(msg);
          const request = accessory === null ? declarationRequestOf(msg) : '';
          if (accessory === undefined) {
            client.send(
              JSON.stringify({
                type: 'error',
                code: 'INVALID',
                command: 'expect_accessory',
                message: `Invalid accessory: expected one of ${ACCESSORIES.join(', ')} or null`,
              })
            );
            return;
          }
          if (accessory === null && !owner) {
            // Every web clear names the owner of the declaration it clears, which the daemon checks: one naming
            // none would clear any declaration, the kiosk's included.
            client.send(
              JSON.stringify({
                type: 'error',
                code: 'INVALID',
                command: 'expect_accessory',
                message: 'Not cleared: a clear must name its owner',
              })
            );
            return;
          }
          const forwarded: Record<string, unknown> = { type: 'expect_accessory', accessory };
          if (owner) forwarded.owner = owner;
          if (request) forwarded.request = request;
          if (!sendToDaemon(forwarded)) {
            client.send(
              JSON.stringify({
                type: 'error',
                code: 'LINK_LOST',
                command: 'expect_accessory',
                message: 'Not declared: daemon not connected',
              })
            );
          }
          return;
        }

        if (DAEMON_FORWARD_TYPES.has(type)) {
          // A load the client flagged itself: an app-made load (which a kiosk owes when it is refused), or any
          // browser attachment pick (the web client flags every one, so a remote pick never turns the weight
          // off to switch it).
          const clientFlagged =
            (type === 'set_weight' || type === 'set_accessory') && msg.require_disengaged === true;
          // A flagged set_accessory gets the same check against the daemon's own state as any set_weight
          // (below), so a daemon older than the flag (v2.10.0) never switches the attachment under load or with
          // its board link down. An unflagged one is the kiosk touchscreen's own pick or engage handoff, sent here
          // while the kiosk's local daemon link is down: the daemon turns the weight off first and runs the enable
          // behind it on the attachment shown, as it does over the kiosk's local link.
          // A flagged weight names what it is for, as this server commits it: the lifter and the workout (null: Free
          // Lift). Checked on receipt: refused if either isn't the current one here (a switch or another workout
          // committed while it was on its way), never forwarded, and its request never routed, so no load_applied can
          // report it loaded. A weight forwarded before such a change isn't undone by it. Not passed on to the daemon.
          const forUserId = msg.forUserId;
          const forSessionId = msg.forSessionId;
          delete msg.forUserId;
          delete msg.forSessionId;
          const current = sessionCoordinator.getState();
          if (
            type === 'set_weight' &&
            clientFlagged &&
            ((typeof forUserId === 'string' && forUserId !== current.activeUserId) ||
              ((typeof forSessionId === 'string' || forSessionId === null) && forSessionId !== current.activeSessionId))
          ) {
            console.warn('[ws] refused a step weight for a lifter or workout no longer current');
            client.send(
              JSON.stringify({
                type: 'error',
                code: 'NOT_CURRENT',
                command: 'set_weight',
                message: 'Refused: another lifter or workout is current',
              })
            );
            return;
          }
          if (type === 'set_accessory' && clientFlagged && daemonConnected) {
            const refusal = commandDaemon.loadRefusal(monoNowMs());
            if (refusal) {
              client.send(JSON.stringify(daemonLoadRefusalMessage('set_accessory', refusal)));
              return;
            }
          }
          if (type === 'set_weight') {
            // A remote set_weight never changes the resistance while the weight is engaged. Any one, flagged
            // or not, is refused here at once while telemetry shows the weight engaged, coded like the
            // daemon's refusal so a client can tell which of its commands it answers (a kiosk owes a flagged
            // load it made and sends it again on a later frame reading the weight off). Flagged ones too: a
            // daemon older than the flag (v2.10.0) would apply them, and server-app can't tell its version.
            // That frame can be stale (a kiosk Weight On the daemon ran a moment ago), so every set_weight
            // goes to the daemon flagged require_disengaged (below): the daemon checks weight_enabled when it
            // runs and refuses it (code ENGAGED, or LINK_LOST); the first refusal after this forward goes to
            // this client as it came, and to the others marked "origin": "other-client" (see
            // relayClientRefusal); a later one, before another set_weight is forwarded, goes as it came to
            // every client with a set_weight forwarded in the last 10 s, and marked to the rest (see
            // relayUnattributedRefusal). With no daemon socket a flagged load is answered LINK_LOST below
            // instead (nothing reached the motor), whatever the last cached frame read.
            // With a daemon socket, the check reads the daemon's own frames (commandDaemon), not latestTelemetry,
            // which a paired kiosk's frames replace: refused while its last frame reads the weight on, while its
            // motor-board link is down (the daemon would refuse it LINK_LOST anyway, and one older than the flag
            // would queue it behind the reconnect; answering here keeps it from dropping a held rotation weight it
            // never replaces), and while its state is unknown (no frame on this link yet, or none for
            // DAEMON_STATE_FRESH_MS), as unknown is never taken for off.
            if (daemonConnected) {
              const refusal = commandDaemon.loadRefusal(monoNowMs());
              if (refusal) {
                client.send(JSON.stringify(daemonLoadRefusalMessage('set_weight', refusal)));
                return;
              }
            } else if (latestTelemetry.weight_enabled && !clientFlagged) {
              client.send(
                JSON.stringify({
                  type: 'error',
                  code: 'ENGAGED',
                  command: 'set_weight',
                  message: 'Cannot change weight from remote WebSocket while resistance is engaged',
                })
              );
              return;
            }
            const w = Number(msg.weight_lb);
            if (!Number.isFinite(w) || w < 5 || w > 200) {
              client.send(
                JSON.stringify({ type: 'error', command: 'set_weight', message: `Invalid weight_lb: ${msg.weight_lb}` })
              );
              return;
            }
            if (msg.profile !== undefined) {
              const p = String(msg.profile).trim().toUpperCase();
              // Combined modes: only the six listed strings (any case, e.g. "chains+burnout"), nothing looser.
              const standardProfiles = [
                'STANDARD',
                'ECCENTRIC',
                'CHAINS',
                'SPOTTER',
                'BURNOUT',
                'SMART_FLEX',
                ...COMPOSITE_MODES.map((m) => m.toUpperCase()),
              ];
              const experimentalProfiles = [
                'BELL_ECCENTRIC',
                'REVERSE_CHAINS_ECCENTRIC',
                'CHAINS_ECCENTRIC',
                'QUADRATIC_ECCENTRIC',
                'PERTURBATION',
                'REVERSE_CHAINS',
                'ECCENTRIC_REDUCTION',
              ];
              if (!standardProfiles.includes(p) && !experimentalProfiles.includes(p)) {
                client.send(
                  JSON.stringify({
                    type: 'error',
                    command: 'set_weight',
                    message: `Invalid weight profile: ${msg.profile}`,
                  })
                );
                return;
              }
              if (experimentalProfiles.includes(p) && !getExperimentalModesEnabled()) {
                client.send(
                  JSON.stringify({
                    type: 'error',
                    command: 'set_weight',
                    message: 'Experimental resistance modes are disabled; opt in from Admin settings first',
                  })
                );
                return;
              }
              msg.profile = p.toLowerCase();
            }
            if (msg.modifier_pct !== undefined) {
              const mod = Number(msg.modifier_pct);
              msg.modifier_pct = Number.isFinite(mod) ? Math.max(0, Math.min(100, Math.round(mod))) : 0;
            }
            msg.require_disengaged = true;
          }
          if (
            (type === 'enable_weight' || (type === 'toggle_weight' && !latestTelemetry.weight_enabled)) &&
            latestTelemetry.safety_event
          ) {
            // Named by its command, so a client never takes it for a load's terminal error (one naming no command).
            client.send(
              JSON.stringify({
                type: 'error',
                command: type,
                message: `Cannot engage weight during active safety event: ${latestTelemetry.safety_event}`,
              })
            );
            return;
          }
          // The daemon answers a flagged load that went to the motor with load_applied, naming its request: it goes
          // out under an id of the server's own, so only the client that sent it is told (see the daemon message
          // handler), whatever id another client names.
          const loadRequest = clientFlagged ? declarationRequestOf(msg) : '';
          const ackRequest = loadRequest ? `${loadAckPrefix}-${++loadAckCount}` : '';
          if (ackRequest) msg.request = ackRequest;
          // Any other load goes with no request at all: the daemon answers every set_weight (the server flags each
          // one) naming the request it came with, and a client's own id there could match another client's route.
          else if (type === 'set_weight' || type === 'set_accessory') delete msg.request;
          const sent = sendToDaemon(msg);
          if (!sent && clientFlagged) {
            // No daemon link, so nothing reached the motor: answered like the daemon's LINK_LOST refusal, to the
            // sender only, so a kiosk owes the load until the link is back. No snapshot shows it as applied.
            client.send(
              JSON.stringify({
                type: 'error',
                code: 'LINK_LOST',
                command: type,
                message: 'Refused: daemon not connected',
              })
            );
            return;
          }
          // A client's weight wins over a held Work-In rotation weight.
          // Only a flagged pick can be refused with a code (an unflagged one turns the weight off first), so an
          // unflagged one never takes a flagged sender's refusal.
          if (sent && type === 'set_accessory' && clientFlagged) {
            lastSetAccessorySender = { client, atMs: monoNowMs() };
            lastSetAccessoryForwardAt.set(client, lastSetAccessorySender.atMs);
          }
          if (sent && ackRequest) {
            const nowMs = monoNowMs();
            for (const [request, route] of loadAckRoutes) {
              if (nowMs - route.atMs > LOAD_ACK_ROUTE_MS) loadAckRoutes.delete(request);
            }
            loadAckRoutes.set(ackRequest, { client, request: loadRequest, atMs: nowMs });
          }
          if (sent && type === 'set_weight') {
            rotationWeightHold.otherSetWeightSent();
            lastSetWeightSender = { client, atMs: monoNowMs() };
            lastSetWeightForwardAt.set(client, lastSetWeightSender.atMs);
          }
          if (!sent && type === 'set_weight') {
            latestTelemetry = {
              ...latestTelemetry,
              target_weight_lb: Number(msg.weight_lb ?? latestTelemetry.target_weight_lb),
              profile_mode: String(msg.profile ?? latestTelemetry.profile_mode),
              modifier_pct: Number(msg.modifier_pct ?? 0),
            };
            broadcastToClients({ ...latestTelemetry, snapshot: true });
          } else if (!sent && type === 'set_accessory') {
            latestTelemetry = {
              ...latestTelemetry,
              accessory: String(msg.accessory ?? latestTelemetry.accessory),
            };
            broadcastToClients({ ...latestTelemetry, snapshot: true });
          } else if (!sent && (type === 'toggle_weight' || type === 'enable_weight' || type === 'disable_weight')) {
            const wasEnabled = Boolean(latestTelemetry.weight_enabled);
            const nextEnabled =
              type === 'enable_weight'
                ? true
                : type === 'disable_weight'
                  ? false
                  : !wasEnabled;
            latestTelemetry = {
              ...latestTelemetry,
              weight_enabled: nextEnabled,
              applied_resistance_lb: nextEnabled ? Number(latestTelemetry.target_weight_lb ?? 45) : 0,
            };
            if (nextEnabled && !wasEnabled) {
              sessionCoordinator.clearRestTimerIfActive();
            }
            broadcastToClients({ ...latestTelemetry, snapshot: true });
          }
          return;
        }

        if (type === 'set_active_user' && typeof msg.userId === 'string') {
          sessionCoordinator.setActiveUser(msg.userId);
        } else if (type === 'set_partner_mode') {
          const applied = await sessionCoordinator.setPartnerModeFromClient(
            prisma,
            Boolean(msg.enabled),
            Array.isArray(msg.partnerUserIds) ? (msg.partnerUserIds as string[]) : undefined,
            typeof msg.expectedActiveUserId === 'string' ? msg.expectedActiveUserId : undefined
          );
          if (!applied) client.send(JSON.stringify({ type: 'session_state', state: sessionCoordinator.getState() }));
        } else if (type === 'skip_rest_timer') {
          sessionCoordinator.setRestTimer(null);
        } else if (type === 'start_rest_timer') {
          const sec = Number(msg.seconds ?? 60);
          sessionCoordinator.setRestTimer(Date.now() + sec * 1000);
        } else if (type === 'clear_queued_workout') {
          // A kiosk clearing the workout it just started names it, so a workout queued since stays
          // queued. With no queuedAt (a user's dismiss, an older client) whatever is queued is cleared.
          const queuedAt = typeof msg.queuedAt === 'string' && msg.queuedAt ? msg.queuedAt : undefined;
          void clearPendingQueuedWorkout(queuedAt);
        } else if (type === 'music_updated') {
          broadcastToClients(msg);
        }
      } catch {
        // Ignore invalid WS messages
      }
    });

    client.on('close', () => {
      browserClients.delete(client);
      lastSetWeightForwardAt.delete(client);
      lastSetAccessoryForwardAt.delete(client);
      // lastSetWeightSender may still name this client: a refusal of its set_weight then goes to every client
      // still here marked as another client's.
      if (
        process.env.SWONAL_LEGACY_WS_WATCHDOG === '1' &&
        browserClients.size === 0 &&
        tonalSyncClients.size === 0 &&
        latestTelemetry.weight_enabled
      ) {
        console.warn('[SwonalServer] Legacy WS watchdog: last client disconnected while weight engaged — disabling resistance.');
        void disableResistance();
      }
    });
  });

  syncWss.on('connection', (client, req) => {
    if (!isRequestAuthenticated(req)) {
      void recordSyncRejected(req.headers);
      client.close(4401, 'Unauthorized');
      return;
    }
    tonalSyncClients.add(client);
    if (req.headers['x-swonal-program-targets'] === '1') programTargetSyncClients.add(client);
    broadcastToClients({ type: 'tonal_sync_status', connected: tonalSyncClients.size > 0 });
    client.send(JSON.stringify({ type: 'sync_hello', serverTimeMs: Date.now() }));
    void getPendingQueuedWorkout()
      .then((pending) => {
        if (pending && client.readyState === WebSocket.OPEN &&
            (programTargetSyncClients.has(client) || !requiresProgramTargets(pending.blocks))) {
          client.send(JSON.stringify({ type: 'workout_queued', workout: pending }));
        }
      })
      .catch(() => {});

    client.on('message', (raw) => {
      try {
        const msg = JSON.parse(raw.toString()) as Record<string, unknown>;
        const type = String(msg.type || '');
        if (type === 'ping') {
          client.send(JSON.stringify({ type: 'pong', serverTimeMs: Date.now() }));
        } else if (type === 'telemetry') {
          lastSyncTelemetryAt = Date.now();
          latestTelemetry = normalizeTelemetryFrame(untaggedFrame(msg), latestTelemetry);
          cancelRestIfWeightEngaged('kiosk_sync', msg);
          // The kiosk's frame, not the daemon's, though merged over its last one (daemonDecision.ts).
          broadcastToClients(tagKioskFrame(latestTelemetry));
          publishHaState();
        } else if (type === 'session_event' && typeof msg.eventType === 'string') {
          void recordKioskSessionEvent(msg.eventType);
          void homeAssistantBus.publishSessionEvent(
            msg.eventType,
            (typeof msg.payload === 'object' && msg.payload !== null ? msg.payload : {}) as Record<string, unknown>
          );
        } else if (type === 'ack_queued_workout') {
          const queuedAt = typeof msg.queuedAt === 'string' ? msg.queuedAt : undefined;
          void clearPendingQueuedWorkout(queuedAt);
        } else if (type === 'heart_rate') {
          if (msg.heartRate === null) {
            liveHeartRate.clear();
            broadcastToClients({ type: 'heart_rate', heartRate: null });
          } else if (typeof msg.heartRate === 'object' && msg.heartRate !== null) {
            const hr = msg.heartRate as Record<string, unknown>;
            if (typeof hr.bpm === 'number' && Number.isFinite(hr.bpm) && hr.bpm >= 25 && hr.bpm <= 250) {
              const rawBounds = (hr.zones as { lowerBounds?: unknown } | undefined)?.lowerBounds;
              const validZones =
                Array.isArray(rawBounds) &&
                rawBounds.length === 4 &&
                rawBounds.every((n) => typeof n === 'number' && Number.isInteger(n) && n >= 40 && n <= 240) &&
                rawBounds[0] < rawBounds[1] &&
                rawBounds[1] < rawBounds[2] &&
                rawBounds[2] < rawBounds[3]
                  ? { lowerBounds: rawBounds as [number, number, number, number] }
                  : undefined;
              const snap = liveHeartRate.record(hr.bpm, {
                source: typeof hr.source === 'string' ? hr.source.slice(0, 32) : 'ble',
                sensorName: typeof hr.sensorName === 'string' ? hr.sensorName.slice(0, 80) : null,
                userId: typeof hr.userId === 'string' ? hr.userId.slice(0, 120) : null,
                zones: validZones,
                zone: typeof hr.zone === 'number' ? hr.zone : undefined,
                zoneName: typeof hr.zoneName === 'string' ? hr.zoneName.slice(0, 32) : undefined,
                expiresInMs: typeof hr.expiresInMs === 'number' ? hr.expiresInMs : undefined,
              });
              if (snap) {
                broadcastToClients({ type: 'heart_rate', heartRate: snap });
              }
            }
          }
        }
      } catch {
        // Ignore invalid /ws/sync messages
      }
    });

    client.on('close', () => {
      tonalSyncClients.delete(client);
      if (tonalSyncClients.size === 0 && lastTelemetrySource === 'kiosk_sync') {
        prevConfirmedWeightEngaged = null;
        lastTelemetrySource = null;
      }
      broadcastToClients({ type: 'tonal_sync_status', connected: tonalSyncClients.size > 0 });
    });
  });

  const liveHeartRate = new LiveHeartRateStore();

  // REST Routes
  app.use('/api/auth', createAuthRouter());

  // The locked browser has no session. Match the standalone trainer's fixed, write-only action.
  app.post('/api/emergency/weight-off', (req, res) => {
    if (!isDirectLocalhost(req) && !isRequestAuthenticated(req)) {
      res.status(401).end();
      return;
    }
    if (req.get('X-Swonal-Emergency') !== 'disable_weight') {
      res.status(400).end();
      return;
    }
    void disableResistance();
    res.status(202).end();
  });

  // Require household access for remote API callers (except health and OAuth callback).
  app.use('/api', (req, res, next) => {
    if (req.path === '/health' || req.path === '/spotify/callback') {
      next();
      return;
    }
    if (!isRequestAuthenticated(req)) {
      if (req.path.startsWith('/sync/')) void recordSyncRejected(req.headers);
      res.status(401).json({ error: 'Authentication required' });
      return;
    }
    next();
  });

  app.post('/api/exercises/videos/import', (req, res) => {
    void importExerciseVideos(req, res, resolvedMediaDir, () => broadcastToClients({ type: 'exercises_updated' }));
  });

  // The household theme library: every change tells browsers (the Companion) and kiosks, which
  // fetch GET /api/themes when the revision differs from theirs.
  // One library for REST and the MCP theme tools, so their writes queue together.
  const themeLibrary = new ThemeLibrary(prisma, (revision) => {
    broadcastToClients({ type: 'themes_updated', revision });
    broadcastToSyncClients({ type: 'themes_updated', revision });
  });
  app.use('/api/themes', createThemeRouter(themeLibrary));
  app.use('/api/themes', themeBodyErrorHandler);
  app.use(
    '/api/sync',
    createSyncRouter({
      broadcastToClients,
      notifyTonalSyncPoke: () => broadcastToSyncClients({ type: 'sync_poke' }),
      isTonalSyncConnected: () => tonalSyncClients.size > 0,
      disableResistance,
    })
  );

  // Exercise form media manifest & upload for Server -> Kiosk offline media sync
  // Exclude .svg from uploads to prevent stored same-origin XSS if opened directly under /media/.
  const ALLOWED_MEDIA_EXTS = new Set(['.mp4', '.webm', '.gif', '.png', '.jpg', '.jpeg', '.webp']);
  const RESERVED_MEDIA_UPLOAD_RE = /^(?:program-|form-demo-).*\.mp4$/i;
  const MAX_MEDIA_FILE_BYTES = 50 * 1024 * 1024;
  const SAFE_MEDIA_FILENAME = /^[A-Za-z0-9._-]{1,128}$/;
  const mediaHashCache = new Map<string, { sizeBytes: number; mtimeMs: number; sha256: string }>();
  const mediaHashGeneration = new Map<string, number>();

  async function hashFileSha256(fullPath: string): Promise<string> {
    return new Promise((resolve, reject) => {
      const hash = crypto.createHash('sha256');
      const stream = fs.createReadStream(fullPath);
      stream.on('data', (chunk) => hash.update(chunk));
      stream.on('error', reject);
      stream.on('end', () => resolve(hash.digest('hex')));
    });
  }

  const mediaManifestLimiter = rateLimit({
    windowMs: 60 * 1000,
    max: 60,
    standardHeaders: true,
    legacyHeaders: false,
  });

  const mediaUploadLimiter = rateLimit({
    windowMs: 60 * 1000,
    max: 20,
    standardHeaders: true,
    legacyHeaders: false,
  });

  app.get('/api/media/manifest', mediaManifestLimiter, async (_req, res) => {
    try {
      const entries = fs.existsSync(resolvedMediaDir)
        ? await fs.promises.readdir(resolvedMediaDir)
        : [];
      const seen = new Set<string>();
      const files: Array<{ path: string; sha256: string; sizeBytes: number; updatedAtMs: number }> = [];
      for (const name of entries) {
        if (!SAFE_MEDIA_FILENAME.test(name) || name.startsWith('.')) continue;
        const ext = path.extname(name).toLowerCase();
        if (!ALLOWED_MEDIA_EXTS.has(ext)) continue;
        const full = path.join(resolvedMediaDir, name);
        let stat: fs.Stats;
        try {
          stat = await fs.promises.lstat(full);
        } catch {
          continue;
        }
        if (!stat.isFile() || stat.isSymbolicLink() || stat.size <= 0 || stat.size > MAX_MEDIA_FILE_BYTES) continue;
        seen.add(name);
        const mtimeMs = Math.floor(stat.mtimeMs);
        const cached = mediaHashCache.get(name);
        let sha256: string;
        if (cached && cached.sizeBytes === stat.size && cached.mtimeMs === mtimeMs) {
          sha256 = cached.sha256;
        } else {
          const gen = mediaHashGeneration.get(name) ?? 0;
          sha256 = await hashFileSha256(full);
          if ((mediaHashGeneration.get(name) ?? 0) === gen) {
            mediaHashCache.set(name, { sizeBytes: stat.size, mtimeMs, sha256 });
          }
        }
        files.push({
          path: `media/${name}`,
          sha256,
          sizeBytes: stat.size,
          updatedAtMs: mtimeMs,
        });
      }
      for (const cachedName of mediaHashCache.keys()) {
        if (!seen.has(cachedName)) mediaHashCache.delete(cachedName);
      }
      res.json({ files });
    } catch (err) {
      res.status(500).json({ error: err instanceof Error ? err.message : 'Failed to list media manifest' });
    }
  });

  app.post('/api/media/upload', mediaUploadLimiter, express.json({ limit: '25mb' }), (req, res) => {
    try {
      const rawName = typeof req.body?.filename === 'string' ? path.basename(req.body.filename.trim()) : '';
      const rawB64 = typeof req.body?.contentBase64 === 'string' ? req.body.contentBase64.trim() : '';
      if (
        !rawName ||
        !SAFE_MEDIA_FILENAME.test(rawName) ||
        rawName.startsWith('.') ||
        rawName.includes('..') ||
        RESERVED_MEDIA_UPLOAD_RE.test(rawName)
      ) {
        res.status(400).json({ error: 'Invalid media filename' });
        return;
      }
      const ext = path.extname(rawName).toLowerCase();
      if (!ALLOWED_MEDIA_EXTS.has(ext)) {
        res.status(400).json({ error: `Unsupported media type (${ext || 'none'})` });
        return;
      }
      if (!rawB64) {
        res.status(400).json({ error: 'Missing contentBase64' });
        return;
      }
      const data = Buffer.from(rawB64, 'base64');
      if (data.length === 0 || data.length > 20 * 1024 * 1024) {
        res.status(400).json({ error: 'Media payload must be between 1 byte and 20 MB' });
        return;
      }
      const dest = path.join(resolvedMediaDir, rawName);
      const tmp = path.join(resolvedMediaDir, `.upload-${crypto.randomUUID()}-${rawName}.tmp`);
      fs.writeFileSync(tmp, data);
      fs.renameSync(tmp, dest);
      mediaHashCache.delete(rawName);
      mediaHashGeneration.set(rawName, (mediaHashGeneration.get(rawName) ?? 0) + 1);
      broadcastToSyncClients({ type: 'sync_poke' });
      res.status(201).json({ ok: true, mediaUrl: `/media/${rawName}`, sizeBytes: data.length });
    } catch (err) {
      res.status(500).json({ error: err instanceof Error ? err.message : 'Media upload failed' });
    }
  });
  app.use(
    '/api',
    createApiRouter(
      {
        sendToDaemon,
        broadcastToClients,
        notifyTonalSyncPoke: () => broadcastToSyncClients({ type: 'sync_poke' }),
        isDaemonConnected: () => daemonConnected,
        isTonalSyncConnected: () => tonalSyncClients.size > 0,
        disableResistance,
        updateExperimentalModes,
      },
      liveHeartRate
    )
  );
  app.use('/api/music', createMusicRouter(broadcastToClients));
  app.use('/api/spotify', createSpotifyRouter(broadcastToClients));
  app.use('/api/daemon', createDaemonRouter(daemonHttpUrl));
  app.use('/api/friends', createFriendsRouter());

  // A tool that adds or changes an exercise refreshes web clients and pokes the Tonal to sync, as REST does.
  // MCP theme tools save through the same library as /api/themes, so a save broadcasts themes_updated.
  const mcpOptions = {
    onExercisesChanged: () => broadcastToClients({ type: 'exercises_updated' }),
    onProgramsChanged: () => broadcastToClients({ type: 'templates_updated' }),
    themeLibrary,
  };

  // Built-in MCP SSE Transport
  const mcpLimiter = rateLimit({
    windowMs: 60 * 1000,
    max: 300,
    standardHeaders: true,
    legacyHeaders: false,
  });

  const sseTransports = new Map<
    string,
    { transport: SSEServerTransport; server: ReturnType<typeof createSwonalMcpServer> }
  >();

  app.get('/mcp/sse', mcpLimiter, async (req, res, next) => {
    try {
      if (!isRequestAuthenticated(req, { allowQueryToken: true })) {
        res.status(401).json({ error: 'Authentication required' });
        return;
      }
      // Disable reverse-proxy (Nginx/Cloudflare/Caddy) buffering and Nagle delay so large
      // SSE JSON-RPC payloads (e.g. unfiltered 50-exercise catalog) flush immediately.
      res.setHeader('X-Accel-Buffering', 'no');
      res.setHeader('Cache-Control', 'no-cache, no-transform');
      req.socket.setNoDelay(true);

      const transport = new SSEServerTransport('/mcp/messages', res);
      const mcp = createSwonalMcpServer(mcpOptions);
      sseTransports.set(transport.sessionId, { transport, server: mcp });

      res.on('close', () => {
        sseTransports.delete(transport.sessionId);
        void mcp.close().catch(() => {});
      });

      await mcp.connect(transport);
    } catch (err) {
      if (!res.headersSent) next(err);
    }
  });

  app.post('/mcp/messages', mcpLimiter, async (req, res, next) => {
    try {
      if (!isRequestAuthenticated(req, { allowQueryToken: true })) {
        res.status(401).json({ error: 'Authentication required' });
        return;
      }
      const sessionId = String(req.query.sessionId || '');
      const entry = sseTransports.get(sessionId);
      if (!entry) {
        res.status(404).json({ error: `Unknown MCP SSE sessionId: ${sessionId}` });
        return;
      }
      await entry.transport.handlePostMessage(req, res, req.body);
    } catch (err) {
      if (!res.headersSent) next(err);
    }
  });

  // Modern MCP Streamable HTTP Transport (2025-03-26 spec) at /mcp
  const MAX_STREAMABLE_MCP_SESSIONS = 64;
  const STREAMABLE_MCP_IDLE_TTL_MS = 60 * 60 * 1000;
  const streamableTransports = new Map<
    string,
    {
      transport: StreamableHTTPServerTransport;
      server: ReturnType<typeof createSwonalMcpServer>;
      lastSeenMs: number;
    }
  >();

  const pruneStreamableSessions = (nowMs: number) => {
    for (const [sid, entry] of streamableTransports) {
      if (nowMs - entry.lastSeenMs > STREAMABLE_MCP_IDLE_TTL_MS) {
        streamableTransports.delete(sid);
        void entry.transport.close().catch(() => {});
        void entry.server.close().catch(() => {});
      }
    }
    while (streamableTransports.size >= MAX_STREAMABLE_MCP_SESSIONS) {
      let oldestSid: string | null = null;
      let oldestMs = Infinity;
      for (const [sid, entry] of streamableTransports) {
        if (entry.lastSeenMs < oldestMs) {
          oldestMs = entry.lastSeenMs;
          oldestSid = sid;
        }
      }
      if (!oldestSid) break;
      const evicted = streamableTransports.get(oldestSid);
      streamableTransports.delete(oldestSid);
      if (evicted) {
        void evicted.transport.close().catch(() => {});
        void evicted.server.close().catch(() => {});
      }
    }
  };

  app.all('/mcp', mcpLimiter, async (req, res, next) => {
    try {
      if (!isRequestAuthenticated(req, { allowQueryToken: true })) {
        res.status(401).json({ error: 'Authentication required' });
        return;
      }
      res.setHeader('X-Accel-Buffering', 'no');
      res.setHeader('Cache-Control', 'no-cache, no-transform');
      req.socket.setNoDelay(true);

      const rawSessionId = req.headers['mcp-session-id'];
      const sessionId = Array.isArray(rawSessionId) ? rawSessionId[0] : rawSessionId;

      if (sessionId) {
        const existing = streamableTransports.get(sessionId);
        if (!existing) {
          res.status(404).json({
            jsonrpc: '2.0',
            error: { code: -32001, message: `Unknown MCP session: ${sessionId}` },
            id: null,
          });
          return;
        }
        existing.lastSeenMs = Date.now();
        await existing.transport.handleRequest(req, res, req.body);
        return;
      }

      if (req.method !== 'POST') {
        res.status(400).json({
          jsonrpc: '2.0',
          error: { code: -32000, message: 'Bad Request: Missing mcp-session-id header' },
          id: null,
        });
        return;
      }

      const mcp = createSwonalMcpServer(mcpOptions);
      const transport = new StreamableHTTPServerTransport({
        sessionIdGenerator: () => crypto.randomUUID(),
        onsessioninitialized: (sid) => {
          pruneStreamableSessions(Date.now());
          streamableTransports.set(sid, { transport, server: mcp, lastSeenMs: Date.now() });
        },
      });
      transport.onclose = () => {
        if (transport.sessionId) {
          streamableTransports.delete(transport.sessionId);
        }
        void mcp.close().catch(() => {});
      };

      await mcp.connect(transport);
      await transport.handleRequest(req, res, req.body);
    } catch (err) {
      if (!res.headersSent) next(err);
    }
  });

  // Serve built Vite portrait kiosk & companion UI when present
  const clientDistDir = path.resolve(__dirname, '../../dist/client');
  if (fs.existsSync(clientDistDir)) {
    app.use(express.static(clientDistDir));
    app.get(
      [
        '/',
        '/kiosk',
        '/kiosk/*',
        '/companion',
        '/companion/*',
        '/settings',
        '/settings/*',
        '/admin',
        '/admin/*',
        '/history',
        '/history/*',
      ],
      (_req, res) => {
        res.sendFile(path.join(clientDistDir, 'index.html'));
      }
    );
  } else {
    app.get(['/', '/kiosk', '/companion'], (_req, res) => {
      res
        .status(200)
        .send(
          '<h1>swonal-ui API Server Running</h1><p>Frontend not built yet. Run <code>npm run build:client</code> or Vite dev server.</p>'
        );
    });
  }

  // Error handler
  app.use((err: unknown, _req: Request, res: Response, _next: NextFunction) => {
    if (err instanceof ZodError) {
      res.status(400).json({ error: 'Validation error', details: err.flatten() });
      return;
    }
    if (err instanceof UnknownExerciseError) {
      res.status(400).json(unknownExerciseErrorBody(err));
      return;
    }
    if (err instanceof SqliteBackupImportError) {
      res.status(err.statusCode).json({ error: err.message });
      return;
    }
    if (err instanceof SyntaxError && 'status' in err && typeof err.status === 'number') {
      res.status(err.status).json({ error: err.message });
      return;
    }
    if (typeof err === 'object' && err !== null && 'status' in err && (err as { status?: unknown }).status === 413) {
      res.status(413).json({ error: 'Payload too large' });
      return;
    }
    const message = err instanceof Error ? err.message : 'Internal server error';
    res.status(500).json({ error: message });
  });

  const targetPort =
    options.port !== undefined ? options.port : Number(process.env.PORT || 3000);

  await new Promise<void>((resolve) => {
    httpServer.listen(targetPort, '0.0.0.0', () => resolve());
  });

  const addr = httpServer.address();
  const boundPort = typeof addr === 'object' && addr ? addr.port : targetPort;

  return {
    app,
    server: httpServer,
    port: boundPort,
    browserClientCount: () => browserClients.size,
    close: async () => {
      closing = true;
      sessionCoordinator.off('work_in_lifter_changing', resetOutgoingReps);
      sessionCoordinator.off('state_changed', onStateChanged);
      sessionCoordinator.off('workout_queued', onWorkoutQueued);
      if (reconnectTimer) clearTimeout(reconnectTimer);
      if (heartbeatTimer) clearInterval(heartbeatTimer);
      if (daemonWs) {
        daemonWs.terminate();
        daemonWs = null;
      }
      for (const { transport } of sseTransports.values()) {
        await transport.close().catch(() => {});
      }
      sseTransports.clear();
      for (const { transport, server: mcpServer } of streamableTransports.values()) {
        await transport.close().catch(() => {});
        await mcpServer.close().catch(() => {});
      }
      streamableTransports.clear();
      for (const client of wss.clients) {
        client.terminate();
      }
      browserClients.clear();
      for (const client of tonalSyncClients) {
        client.terminate();
      }
      tonalSyncClients.clear();
      stopBackupLoop();
      await new Promise<void>((resolve) => syncWss.close(() => resolve()));
      await new Promise<void>((resolve) => wss.close(() => resolve()));
      await new Promise<void>((resolve) => httpServer.close(() => resolve()));
      await homeAssistantBus.close();
    },
  };
}

if (require.main === module) {
  createSwonalServer()
    .then(({ port }) => {
      console.log(`swonal-ui server-app listening on http://0.0.0.0:${port}`);
    })
    .catch((err) => {
      console.error('Failed to start swonal-ui server:', err);
      process.exit(1);
    });
}
