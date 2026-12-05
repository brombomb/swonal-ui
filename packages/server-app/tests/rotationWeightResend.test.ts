import { afterAll, beforeAll, beforeEach, describe, expect, it } from 'vitest';
import WebSocket, { WebSocketServer } from 'ws';
import type { AddressInfo } from 'net';
import { DEFAULT_USERS } from '../prisma/seed';
import { prisma } from '../src/server/db';
import { createSwonalServer, SwonalServerHandle } from '../src/server/index';
import { sessionCoordinator } from '../src/server/services/sessionState';

// A Work-In set logged through the server while the weight is engaged: the daemon refuses the server's flagged
// rotation weight, and the server resends it on the daemon's first frame reading the weight off, unless a
// client's own set_weight came since.
describe('a refused Work-In rotation weight, through the server', () => {
  let daemon: WebSocketServer;
  let daemonSocket: WebSocket | null = null;
  const toDaemon: Array<Record<string, unknown>> = [];
  let srv: SwonalServerHandle;
  let client: WebSocket;
  const createdSessions: string[] = [];
  let benchId = '';

  async function until(what: string, condition: () => boolean, timeoutMs = 5000) {
    const deadline = Date.now() + timeoutMs;
    while (!condition()) {
      if (Date.now() > deadline) throw new Error(`timed out waiting for ${what}`);
      await new Promise((r) => setTimeout(r, 20));
    }
  }

  const fromDaemon = (msg: Record<string, unknown>) => daemonSocket!.send(JSON.stringify(msg));
  const weights = () => toDaemon.filter((m) => m.type === 'set_weight');

  let barriers = 0;
  /**
   * Returns once the server has handled every daemon frame sent before it, and anything it sent the daemon while
   * doing so has arrived. The daemon sends a marker the server relays to the client (daemon frames are handled in
   * order); the client then sends a command the server forwards to the daemon (after anything it sent before).
   */
  async function barrier() {
    const id = `barrier-${++barriers}`;
    let relayed = false;
    const onMessage = (data: WebSocket.RawData) => {
      const msg = JSON.parse(data.toString()) as Record<string, unknown>;
      if (msg.type === 'test_barrier' && msg.id === id) relayed = true;
    };
    client.on('message', onMessage);
    try {
      fromDaemon({ type: 'test_barrier', id });
      await until('the relayed marker', () => relayed);
    } finally {
      client.off('message', onMessage);
    }
    client.send(JSON.stringify({ type: 'reset_reps', barrier: id }));
    await until('the forwarded marker', () => toDaemon.some((m) => m.barrier === id));
  }

  /** Logs a Work-In set and has the daemon refuse its rotation weight; returns that weight. */
  async function logRefusedRotation(): Promise<Record<string, unknown>> {
    const base = `http://127.0.0.1:${srv.port}`;
    const sessResp = await fetch(`${base}/api/sessions`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ userId: DEFAULT_USERS.USER_ONE_ID }),
    });
    const session = (await sessResp.json()) as { id: string };
    createdSessions.push(session.id);
    sessionCoordinator.setPartnerMode(true, [DEFAULT_USERS.USER_ONE_ID, DEFAULT_USERS.USER_TWO_ID]);
    const setResp = await fetch(`${base}/api/sessions/${session.id}/sets`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        userId: DEFAULT_USERS.USER_ONE_ID,
        exerciseId: benchId,
        setNumber: 1,
        mode: 'standard',
        weightLb: 55,
        repsCompleted: 10,
        restSeconds: 0,
      }),
    });
    expect(setResp.status).toBe(201);
    await until('the rotation weight', () => weights().length === 1);
    const rotation = weights()[0];
    expect(rotation.require_disengaged).toBe(true);
    toDaemon.length = 0;
    fromDaemon({ type: 'error', code: 'ENGAGED', command: 'set_weight', message: 'Refused: weight is engaged' });
    return rotation;
  }

  beforeAll(async () => {
    daemon = new WebSocketServer({ port: 0, host: '127.0.0.1' });
    await new Promise<void>((resolve) => daemon.on('listening', () => resolve()));
    daemon.on('connection', (socket) => {
      daemonSocket = socket;
      socket.on('message', (data) => toDaemon.push(JSON.parse(data.toString()) as Record<string, unknown>));
    });
    srv = await createSwonalServer({
      port: 0,
      daemonWsUrl: `ws://127.0.0.1:${(daemon.address() as AddressInfo).port}`,
      daemonHttpUrl: 'http://127.0.0.1:9',
    });
    await until('the daemon link', () => daemonSocket !== null);
    client = new WebSocket(`ws://127.0.0.1:${srv.port}/ws`);
    await new Promise<void>((resolve) => client.on('open', () => resolve()));
    const bench = await prisma.exercise.findFirst({ where: { name: 'Bench Press' } });
    benchId = bench!.id;
  });

  afterAll(async () => {
    sessionCoordinator.setPartnerMode(false);
    for (const id of createdSessions) {
      await prisma.workoutSession.delete({ where: { id } }).catch(() => {});
    }
    client?.close();
    await srv.close();
    await new Promise<void>((resolve) => daemon.close(() => resolve()));
    await prisma.$disconnect();
  });

  beforeEach(() => {
    fromDaemon({ type: 'telemetry', weight_enabled: true, link_lost: false, target_weight_lb: 55 });
    toDaemon.length = 0;
  });

  it('resends it on the first frame reading the weight off, not before', async () => {
    const rotation = await logRefusedRotation();
    fromDaemon({ type: 'telemetry', weight_enabled: true, link_lost: false, target_weight_lb: 55 });
    fromDaemon({ type: 'telemetry', weight_enabled: false, link_lost: true, target_weight_lb: 55 });
    await barrier();
    expect(weights()).toHaveLength(0);
    fromDaemon({ type: 'telemetry', weight_enabled: false, link_lost: false, target_weight_lb: 55 });
    await until('the resend', () => weights().length === 1);
    expect(weights()[0]).toEqual(rotation);
    fromDaemon({ type: 'telemetry', weight_enabled: false, link_lost: false, target_weight_lb: 55 });
    await barrier();
    expect(weights()).toHaveLength(1);
  });

  it("relays the refusal it claims marked as the server's, and any other one marked for a client that sent no set_weight", async () => {
    const relayed: Array<Record<string, unknown>> = [];
    const onMessage = (data: WebSocket.RawData) => {
      const msg = JSON.parse(data.toString()) as Record<string, unknown>;
      if (msg.type === 'error') relayed.push(msg);
    };
    client.on('message', onMessage);
    try {
      await logRefusedRotation();
      await until('the relayed refusal', () => relayed.length === 1);
      expect(relayed[0]).toMatchObject({ code: 'ENGAGED', command: 'set_weight', origin: 'server' });
      // Not the rotation's (it is held, not sent again), and attributed to no client: this client forwarded no
      // set_weight in the last 5 s, so it can't be its own.
      fromDaemon({ type: 'error', code: 'ENGAGED', command: 'set_weight', message: 'Refused: weight is engaged' });
      await until('the second refusal', () => relayed.length === 2);
      expect(relayed[1]).toMatchObject({ code: 'ENGAGED', command: 'set_weight', origin: 'other-client' });
    } finally {
      client.off('message', onMessage);
    }
  });

  it("drops it for a client's own set_weight sent since", async () => {
    // server-app's last frame still reads the weight off (the daemon refused the rotation weight on its live
    // state, before its frame showed the weight on), so it forwards the client's weight rather than refusing it.
    // (A rotation weight an earlier test left held may go out on this frame: not this test's.)
    fromDaemon({ type: 'telemetry', weight_enabled: false, link_lost: false, target_weight_lb: 55 });
    await barrier();
    toDaemon.length = 0;
    await logRefusedRotation();
    client.send(JSON.stringify({ type: 'set_weight', weight_lb: 60, require_disengaged: true }));
    await until('the forward', () => weights().length === 1);
    fromDaemon({ type: 'telemetry', weight_enabled: false, link_lost: false, target_weight_lb: 55 });
    await barrier();
    expect(weights()).toHaveLength(1);
    expect(weights()[0].weight_lb).toBe(60);
  });
});
