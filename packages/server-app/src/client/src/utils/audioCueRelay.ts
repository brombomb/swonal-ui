export type RelayedAudioCue =
  | 'SET_COMPLETE'
  | 'PERSONAL_RECORD'
  | 'ARM_ALIGNED'
  | 'COUNTDOWN_TICK'
  | 'COUNTDOWN_FINAL'
  | 'SAFETY_CUTOUT';

export interface AudioCuePlayer {
  playSetComplete(provider?: string, userId?: string): void;
  playPersonalRecord(provider?: string, userId?: string): void;
  playArmAligned(): void;
  playCountdownTick(finalTick?: boolean): void;
  playSafetyCutout(provider?: string, userId?: string): void;
}

export const AUDIO_CUE_DEDUP_WINDOW_MS = 1500;

const RELAYED_CUE_SET: ReadonlySet<string> = new Set<RelayedAudioCue>([
  'SET_COMPLETE',
  'PERSONAL_RECORD',
  'ARM_ALIGNED',
  'COUNTDOWN_TICK',
  'COUNTDOWN_FINAL',
  'SAFETY_CUTOUT',
]);

export function isRelayedAudioCue(cue: unknown): cue is RelayedAudioCue {
  return typeof cue === 'string' && RELAYED_CUE_SET.has(cue);
}

/**
 * Tracks recently played workout cues per cue name so a cue triggered locally on Companion
 * does not double-play when the corresponding WebSocket `audio_cue` relay arrives from the kiosk.
 */
export class AudioCueDeduplicator {
  private readonly lastPlayedAt = new Map<string, number>();

  constructor(private readonly windowMs: number = AUDIO_CUE_DEDUP_WINDOW_MS) {}

  markPlayed(cue: RelayedAudioCue, nowMs: number = Date.now()): void {
    this.lastPlayedAt.set(cue, nowMs);
  }

  shouldPlay(cue: RelayedAudioCue, nowMs: number = Date.now()): boolean {
    const prev = this.lastPlayedAt.get(cue);
    if (prev !== undefined && nowMs - prev < this.windowMs) {
      return false;
    }
    this.lastPlayedAt.set(cue, nowMs);
    return true;
  }

  clear(): void {
    this.lastPlayedAt.clear();
  }
}

export function playRelayedAudioCue(
  cue: unknown,
  options: {
    muted: boolean;
    deduplicator: AudioCueDeduplicator;
    player: AudioCuePlayer;
    providerId?: string;
    userId?: string;
    nowMs?: number;
  }
): boolean {
  if (options.muted || !isRelayedAudioCue(cue)) return false;
  if (!options.deduplicator.shouldPlay(cue, options.nowMs ?? Date.now())) return false;

  switch (cue) {
    case 'SET_COMPLETE':
      options.player.playSetComplete(options.providerId, options.userId);
      return true;
    case 'PERSONAL_RECORD':
      options.player.playPersonalRecord(options.providerId, options.userId);
      return true;
    case 'ARM_ALIGNED':
      options.player.playArmAligned();
      return true;
    case 'COUNTDOWN_TICK':
      options.player.playCountdownTick(false);
      return true;
    case 'COUNTDOWN_FINAL':
      options.player.playCountdownTick(true);
      return true;
    case 'SAFETY_CUTOUT':
      options.player.playSafetyCutout(options.providerId, options.userId);
      return true;
  }
}
