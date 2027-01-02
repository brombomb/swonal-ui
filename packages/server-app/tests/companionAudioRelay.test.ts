import { afterEach, describe, expect, it, vi } from 'vitest';
import {
  AUDIO_CUE_DEDUP_WINDOW_MS,
  AudioCueDeduplicator,
  playRelayedAudioCue,
  type AudioCuePlayer,
} from '../src/client/src/utils/audioCueRelay';
import { soundEngine } from '../src/client/src/utils/soundEngine';

function createMockPlayer() {
  return {
    playSetComplete: vi.fn(),
    playPersonalRecord: vi.fn(),
    playArmAligned: vi.fn(),
    playCountdownTick: vi.fn(),
    playSafetyCutout: vi.fn(),
  } satisfies AudioCuePlayer;
}

describe('companion audio cue relay & deduplication', () => {
  it('relays all 6 supported workout cues and passes provider/user for duckable cues', () => {
    const dedup = new AudioCueDeduplicator(1500);
    const player = createMockPlayer();

    expect(
      playRelayedAudioCue('SET_COMPLETE', {
        muted: false,
        deduplicator: dedup,
        player,
        providerId: 'spotify',
        userId: 'u1',
        nowMs: 1000,
      })
    ).toBe(true);
    expect(player.playSetComplete).toHaveBeenCalledWith('spotify', 'u1');

    expect(
      playRelayedAudioCue('PERSONAL_RECORD', {
        muted: false,
        deduplicator: dedup,
        player,
        providerId: 'spotify',
        userId: 'u1',
        nowMs: 1000,
      })
    ).toBe(true);
    expect(player.playPersonalRecord).toHaveBeenCalledWith('spotify', 'u1');

    expect(
      playRelayedAudioCue('ARM_ALIGNED', {
        muted: false,
        deduplicator: dedup,
        player,
        nowMs: 1000,
      })
    ).toBe(true);
    expect(player.playArmAligned).toHaveBeenCalledTimes(1);

    expect(
      playRelayedAudioCue('COUNTDOWN_TICK', {
        muted: false,
        deduplicator: dedup,
        player,
        nowMs: 1000,
      })
    ).toBe(true);
    expect(player.playCountdownTick).toHaveBeenCalledWith(false);

    expect(
      playRelayedAudioCue('COUNTDOWN_FINAL', {
        muted: false,
        deduplicator: dedup,
        player,
        nowMs: 1000,
      })
    ).toBe(true);
    expect(player.playCountdownTick).toHaveBeenCalledWith(true);

    expect(
      playRelayedAudioCue('SAFETY_CUTOUT', {
        muted: false,
        deduplicator: dedup,
        player,
        providerId: 'spotify',
        userId: 'u1',
        nowMs: 1000,
      })
    ).toBe(true);
    expect(player.playSafetyCutout).toHaveBeenCalledWith('spotify', 'u1');
  });

  it('deduplicates repeated cues within the 1500ms window and allows replay after the window', () => {
    const dedup = new AudioCueDeduplicator(AUDIO_CUE_DEDUP_WINDOW_MS);
    const player = createMockPlayer();

    // Local Companion play marks the cue first
    dedup.markPlayed('SET_COMPLETE', 10_000);

    // Kiosk WebSocket relay arrives 200ms later -> deduplicated
    expect(
      playRelayedAudioCue('SET_COMPLETE', {
        muted: false,
        deduplicator: dedup,
        player,
        nowMs: 10_200,
      })
    ).toBe(false);
    expect(player.playSetComplete).not.toHaveBeenCalled();

    // Still inside window at +1499ms
    expect(
      playRelayedAudioCue('SET_COMPLETE', {
        muted: false,
        deduplicator: dedup,
        player,
        nowMs: 11_499,
      })
    ).toBe(false);

    // At +1500ms it is allowed again
    expect(
      playRelayedAudioCue('SET_COMPLETE', {
        muted: false,
        deduplicator: dedup,
        player,
        nowMs: 11_500,
      })
    ).toBe(true);
    expect(player.playSetComplete).toHaveBeenCalledTimes(1);
  });

  it('suppresses relayed cues when local phone sound is muted and ignores unknown cues', () => {
    const dedup = new AudioCueDeduplicator();
    const player = createMockPlayer();

    expect(
      playRelayedAudioCue('ARM_ALIGNED', {
        muted: true,
        deduplicator: dedup,
        player,
        nowMs: 5000,
      })
    ).toBe(false);
    expect(player.playArmAligned).not.toHaveBeenCalled();

    expect(
      playRelayedAudioCue('TAP', {
        muted: false,
        deduplicator: dedup,
        player,
        nowMs: 5000,
      })
    ).toBe(false);
    expect(
      playRelayedAudioCue(null, {
        muted: false,
        deduplicator: dedup,
        player,
        nowMs: 5000,
      })
    ).toBe(false);
  });
});

describe('soundEngine.unlock and soundEngine.playArmAligned', () => {
  const originalWindow = globalThis.window;

  afterEach(() => {
    soundEngine.setMuted(false);
    (soundEngine as unknown as { ctx: AudioContext | null }).ctx = null;
    if (originalWindow === undefined) {
      delete (globalThis as unknown as { window?: Window }).window;
    } else {
      (globalThis as unknown as { window: Window }).window = originalWindow;
    }
  });

  it('unlock() creates and resumes a suspended AudioContext and playArmAligned() schedules two triangle tones', () => {
    const oscCalls: Array<{ type: OscillatorType; freq: number }> = [];
    const resume = vi.fn().mockResolvedValue(undefined);
    const mockCtx = {
      state: 'suspended',
      currentTime: 1.0,
      destination: {},
      resume,
      createOscillator: vi.fn(() => {
        const entry = { type: 'sine' as OscillatorType, freq: 0 };
        oscCalls.push(entry);
        return {
          set type(v: OscillatorType) {
            entry.type = v;
          },
          get type() {
            return entry.type;
          },
          frequency: {
            setValueAtTime: vi.fn((f: number) => {
              entry.freq = f;
            }),
          },
          connect: vi.fn(),
          start: vi.fn(),
          stop: vi.fn(),
        };
      }),
      createGain: vi.fn(() => ({
        gain: {
          setValueAtTime: vi.fn(),
          exponentialRampToValueAtTime: vi.fn(),
        },
        connect: vi.fn(),
      })),
    };

    function MockAudioContext() {
      return mockCtx;
    }

    (globalThis as unknown as { window: unknown }).window = {
      AudioContext: MockAudioContext,
    };

    expect(soundEngine.unlock()).toBe(true);
    expect(resume).toHaveBeenCalledTimes(1);

    soundEngine.setMuted(false);
    soundEngine.playArmAligned();
    expect(oscCalls).toEqual([
      { type: 'triangle', freq: 659.25 },
      { type: 'triangle', freq: 880 },
    ]);
  });
});
