import fs from 'node:fs';
import path from 'node:path';
import { describe, expect, it } from 'vitest';
import {
  DAEMON_DECISION_INTERVAL_MS,
  DaemonDecisionRelay,
  tagDaemonFrame,
  tagKioskFrame,
  untaggedFrame,
  CommandDaemonState,
  DAEMON_STATE_FRESH_MS,
} from '../src/server/daemonDecision';
import { OWED_LOAD_MAX_FRAME_GAP_MS } from '../src/client/src/utils/owedStepLoad';

// The browser's owed step load reads only the command daemon's frames: each relayed frame says where it came from,
// and while a paired kiosk's frames are shown the daemon's decision fields go out on their own.

const DAEMON_FRAME = {
  type: 'telemetry',
  weight_enabled: false,
  link_lost: false,
  mode: 'CUSTOM',
  accessory: 'BAR',
  target_weight_lb: 60,
  profile_mode: 'standard',
  modifier_pct: 0,
  rep_count: 3,
  left_cable: { position: 1, velocity: 0, load_lb: 0 },
  timestamp: 12.5,
};

describe('tagging relayed frames', () => {
  it("marks a daemon frame as the daemon's, on its link", () => {
    expect(tagDaemonFrame(DAEMON_FRAME, 'link-1')).toEqual({
      ...DAEMON_FRAME,
      source: 'daemon',
      daemonLinkId: 'link-1',
    });
  });

  it("marks a kiosk frame as the kiosk's, even merged over a tagged daemon frame", () => {
    const merged = { ...tagDaemonFrame(DAEMON_FRAME, 'link-1'), accessory: 'HANDLES' };
    const tagged = tagKioskFrame(merged);
    expect(tagged.source).toBe('kiosk');
    expect(tagged).not.toHaveProperty('daemonLinkId');
    expect(tagged.accessory).toBe('HANDLES');
    // The frame it was made from is left as it was.
    expect(merged.source).toBe('daemon');
  });
});

describe('untaggedFrame', () => {
  it("drops the relay's tags, so the frame cache never carries them", () => {
    const tagged = tagDaemonFrame(DAEMON_FRAME, 'link-1');
    expect(untaggedFrame(tagged)).toEqual(DAEMON_FRAME);
    expect(untaggedFrame({ ...DAEMON_FRAME, source: 'daemon' })).toEqual(DAEMON_FRAME);
    expect(tagged.source).toBe('daemon');
  });
});

describe('DaemonDecisionRelay', () => {
  it("sends the daemon's decision fields, on its link, and nothing else of the frame", () => {
    const relay = new DaemonDecisionRelay();
    expect(relay.next(DAEMON_FRAME, 'link-1', 0)).toEqual({
      type: 'daemon_decision',
      daemonLinkId: 'link-1',
      weight_enabled: false,
      link_lost: false,
      mode: 'CUSTOM',
      accessory: 'BAR',
      target_weight_lb: 60,
      profile_mode: 'standard',
      modifier_pct: 0,
      timestamp: 12.5,
    });
    const { timestamp: _timestamp, ...untimed } = DAEMON_FRAME;
    expect(new DaemonDecisionRelay().next(untimed, 'link-1', 0)).not.toHaveProperty('timestamp');
    // Whether the daemon answers a flagged load with load_applied: the browser waits for that, not a frame.
    expect(new DaemonDecisionRelay().next({ ...DAEMON_FRAME, load_acks: true }, 'link-1', 0)).toMatchObject({
      load_acks: true,
    });
    expect(new DaemonDecisionRelay().next(DAEMON_FRAME, 'link-1', 0)?.load_acks).toBeUndefined();
  });

  it('sends nothing without a daemon link', () => {
    expect(new DaemonDecisionRelay().next(DAEMON_FRAME, null, 0)).toBeNull();
  });

  it(`sends the same reading again at most every ${DAEMON_DECISION_INTERVAL_MS} ms, a change at once`, () => {
    const relay = new DaemonDecisionRelay();
    expect(relay.next(DAEMON_FRAME, 'link-1', 1000)).not.toBeNull();
    expect(relay.next({ ...DAEMON_FRAME, rep_count: 4 }, 'link-1', 1033)).toBeNull();
    expect(relay.next(DAEMON_FRAME, 'link-1', 1000 + DAEMON_DECISION_INTERVAL_MS - 1)).toBeNull();
    expect(relay.next(DAEMON_FRAME, 'link-1', 1000 + DAEMON_DECISION_INTERVAL_MS)).not.toBeNull();
    // The weight coming on, a link change or a new daemon link goes out with the next frame.
    expect(relay.next({ ...DAEMON_FRAME, weight_enabled: true }, 'link-1', 1260)).toMatchObject({
      weight_enabled: true,
    });
    expect(relay.next({ ...DAEMON_FRAME, weight_enabled: true }, 'link-2', 1270)).toMatchObject({
      daemonLinkId: 'link-2',
    });
    expect(relay.next({ ...DAEMON_FRAME, weight_enabled: true, link_lost: true }, 'link-2', 1280)).toMatchObject({
      link_lost: true,
    });
  });

  it("sends the next reading at once after one of the daemon's frames went out as it came", () => {
    // The browser saw that frame (weight off, say) since: the same reading as before it goes out again at once.
    const relay = new DaemonDecisionRelay();
    expect(relay.next({ ...DAEMON_FRAME, weight_enabled: true }, 'link-1', 0)).not.toBeNull();
    relay.frameRelayed();
    expect(relay.next({ ...DAEMON_FRAME, weight_enabled: true }, 'link-1', 50)).toMatchObject({ weight_enabled: true });
    expect(relay.next({ ...DAEMON_FRAME, weight_enabled: true }, 'link-1', 100)).toBeNull();
  });

  it("keeps a healthy link's readings within the browser's gap rule", () => {
    // The daemon's frames, about 30 a second for 3 s with nothing changing: the readings sent never leave a gap the
    // browser takes for a stall.
    const relay = new DaemonDecisionRelay();
    const sentAt: number[] = [];
    for (let t = 0; t <= 3000; t += 33) if (relay.next(DAEMON_FRAME, 'link-1', t)) sentAt.push(t);
    expect(sentAt[0]).toBe(0);
    for (let i = 1; i < sentAt.length; i += 1) {
      expect(sentAt[i] - sentAt[i - 1]).toBeLessThanOrEqual(DAEMON_DECISION_INTERVAL_MS + 33);
    }
    expect(DAEMON_DECISION_INTERVAL_MS + 33).toBeLessThan(OWED_LOAD_MAX_FRAME_GAP_MS);
  });
});

describe("server-app's relay wiring", () => {
  const server = fs
    .readFileSync(path.resolve(__dirname, '../src/server/index.ts'), 'utf8')
    .replace(/\r\n/g, '\n');
  it("resets the relay as each of the daemon's frames goes out, and caches frames without tags", () => {
    const reset = server.indexOf('daemonDecisions.frameRelayed();');
    expect(reset).toBeGreaterThanOrEqual(0);
    expect(server.indexOf('broadcastToClients(tagDaemonFrame(msg, daemonLinkId));')).toBeGreaterThan(reset);
    expect(server.match(/normalizeTelemetryFrame\(untaggedFrame\(msg\), latestTelemetry\)/g)).toHaveLength(2);
    expect(server).not.toContain('normalizeTelemetryFrame(msg, latestTelemetry)');
  });
});

describe('CommandDaemonState', () => {
  it('is unknown, never off, until a frame comes, and again after a reset', () => {
    const state = new CommandDaemonState();
    expect(state.loadRefusal(0)).toEqual({ code: 'ENGAGED', reason: 'unknown' });
    state.frame({ weight_enabled: false }, 0);
    expect(state.loadRefusal(0)).toBeNull();
    state.reset();
    expect(state.loadRefusal(0)).toEqual({ code: 'ENGAGED', reason: 'unknown' });
    expect(state.boardLinkLost).toBe(false);
  });

  it('reads a fresh frame: off passes, on is ENGAGED, a missing weight_enabled is unknown', () => {
    const state = new CommandDaemonState();
    state.frame({ weight_enabled: true }, 100);
    expect(state.loadRefusal(100)).toEqual({ code: 'ENGAGED', reason: 'engaged' });
    state.frame({ weight_enabled: false }, 200);
    expect(state.loadRefusal(200)).toBeNull();
    state.frame({ accessory: 'BAR' }, 300);
    expect(state.loadRefusal(300)).toEqual({ code: 'ENGAGED', reason: 'unknown' });
    state.frame({ weight_enabled: 'false' }, 400);
    expect(state.loadRefusal(400)).toEqual({ code: 'ENGAGED', reason: 'unknown' });
  });

  it('is LINK_LOST while the board link is down, however old that frame, unless the weight reads on', () => {
    const state = new CommandDaemonState();
    state.frame({ weight_enabled: false, link_lost: true }, 0);
    expect(state.boardLinkLost).toBe(true);
    expect(state.loadRefusal(0)).toEqual({ code: 'LINK_LOST', reason: 'link_lost' });
    expect(state.loadRefusal(60_000)).toEqual({ code: 'LINK_LOST', reason: 'link_lost' });
    state.frame({ weight_enabled: true, link_lost: true }, 10);
    expect(state.loadRefusal(10)).toEqual({ code: 'ENGAGED', reason: 'engaged' });
  });

  it('is unknown once its last frame is older than the freshness bound', () => {
    const state = new CommandDaemonState();
    state.frame({ weight_enabled: false }, 1000);
    expect(state.loadRefusal(1000 + DAEMON_STATE_FRESH_MS)).toBeNull();
    expect(state.loadRefusal(1000 + DAEMON_STATE_FRESH_MS + 1)).toEqual({ code: 'ENGAGED', reason: 'unknown' });
  });
});

describe("server-app's load checks", () => {
  const server = fs
    .readFileSync(path.resolve(__dirname, '../src/server/index.ts'), 'utf8')
    .replace(/\r\n/g, '\n');
  it("read the command daemon's state, fed by every daemon frame (suppressed ones too), not the cached frame", () => {
    const fed = server.indexOf('commandDaemon.frame(msg, monoNowMs());');
    expect(fed).toBeGreaterThanOrEqual(0);
    expect(fed).toBeLessThan(server.indexOf('const decision = daemonDecisions.next(msg, daemonLinkId, monoNowMs());'));
    // set_accessory, set_weight, and getHardwareDisengageRefusal (pause/resume/discard)
    expect(server.match(/commandDaemon\.loadRefusal\(monoNowMs\(\)\)/g)).toHaveLength(3);
    expect(server.match(/commandDaemon\.reset\(\);/g)).toHaveLength(2);
    expect(server).not.toContain('latestTelemetry.weight_enabled ? ');
    expect(server).not.toContain('latestTelemetry.weight_enabled && (daemonConnected');
  });
});
