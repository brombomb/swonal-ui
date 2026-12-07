import { EventEmitter } from 'events';
import { DEFAULT_USERS } from '../../../prisma/seed';

export interface QueuedWorkoutPayload {
  userId: string;
  templateId: string;
  templateName: string;
  description?: string | null;
  blocks: Array<{
    blockType: 'WARMUP' | 'STRAIGHT_SET' | 'SUPERSET' | 'CIRCUIT';
    restSeconds: number;
    items: Array<{
      exerciseId: string;
      sets: number;
      targetReps: number;
      mode:
        | 'standard'
        | 'eccentric'
        | 'chains'
        | 'spotter'
        | 'burnout'
        | 'smart_flex'
        | 'bell_eccentric'
        | 'reverse_chains_eccentric'
        | 'chains_eccentric'
        | 'quadratic_eccentric'
        | 'perturbation'
        | 'reverse_chains'
        | 'eccentric_reduction';
      modifierPct: number;
      targetWeightLb: number;
    }>;
  }>;
  queuedAt: string;
}

export interface SharedSessionState {
  activeUserId: string;
  partnerModeEnabled: boolean;
  partnerUserIds: string[];
  activePartnerIndex: number;
  activeSessionId: string | null;
  activeExerciseId: string | null;
  queuedWorkout: QueuedWorkoutPayload | null;
  restTimerEndsAt: number | null;
}

class SessionCoordinator extends EventEmitter {
  private state: SharedSessionState = {
    activeUserId: DEFAULT_USERS.USER_ONE_ID,
    partnerModeEnabled: false,
    partnerUserIds: [DEFAULT_USERS.USER_ONE_ID, DEFAULT_USERS.USER_TWO_ID],
    activePartnerIndex: 0,
    activeSessionId: null,
    activeExerciseId: null,
    queuedWorkout: null,
    restTimerEndsAt: null,
  };

  /**
   * True while the active user was set only by queueing their next workout, not chosen (set active,
   * partner mode or rotation). Kept out of the shared state payload. A set logged without a userId
   * doesn't count as that queued lifter's in another owner's active session.
   */
  private activeUserFromQueue = false;

  /** Workouts recently ended by [clearActiveSessionIf] (deleted elsewhere); newest last, bounded. */
  private readonly endedSessionIds = new Set<string>();

  getState(): SharedSessionState {
    return { ...this.state };
  }

  isActiveUserFromQueue(): boolean {
    return this.activeUserFromQueue;
  }

  setActiveUser(userId: string): SharedSessionState {
    this.state.activeUserId = userId;
    this.activeUserFromQueue = false;
    const idx = this.state.partnerUserIds.indexOf(userId);
    if (idx >= 0) {
      this.state.activePartnerIndex = idx;
    }
    this.emit('state_changed', this.getState());
    return this.getState();
  }

  setPartnerMode(enabled: boolean, partnerUserIds?: string[]): SharedSessionState {
    this.state.partnerModeEnabled = enabled;
    if (partnerUserIds && partnerUserIds.length >= 2) {
      this.state.partnerUserIds = partnerUserIds;
      this.state.activePartnerIndex = 0;
      this.state.activeUserId = partnerUserIds[0];
      this.activeUserFromQueue = false;
    }
    this.emit('state_changed', this.getState());
    return this.getState();
  }

  rotatePartner(): SharedSessionState {
    if (!this.state.partnerModeEnabled || this.state.partnerUserIds.length < 2) {
      return this.getState();
    }
    this.state.activePartnerIndex =
      (this.state.activePartnerIndex + 1) % this.state.partnerUserIds.length;
    this.state.activeUserId = this.state.partnerUserIds[this.state.activePartnerIndex];
    this.activeUserFromQueue = false;
    this.emit('state_changed', this.getState());
    return this.getState();
  }

  setActiveSession(sessionId: string | null, exerciseId?: string | null): SharedSessionState {
    this.state.activeSessionId = sessionId;
    if (exerciseId !== undefined) {
      this.state.activeExerciseId = exerciseId;
    }
    this.emit('state_changed', this.getState());
    return this.getState();
  }

  /**
   * Clears the active workout (and its exercise and rest timer) only if it is [sessionId]: e.g. a
   * sync deleted that workout. Sends no completion event; another active workout is left alone.
   */
  clearActiveSessionIf(sessionId: string): boolean {
    if (this.state.activeSessionId !== sessionId) return false;
    this.endedSessionIds.add(sessionId);
    if (this.endedSessionIds.size > 100) {
      this.endedSessionIds.delete(this.endedSessionIds.values().next().value as string);
    }
    this.state.activeSessionId = null;
    this.state.activeExerciseId = null;
    this.state.restTimerEndsAt = null;
    this.emit('state_changed', this.getState());
    return true;
  }

  /**
   * Starts the rest timer for a set just logged in [sessionId], unless that workout was ended here
   * meanwhile because a sync deleted it: a request that logged the set before the deletion must not
   * publish a timer for a workout that no longer owns the session state.
   */
  setRestTimerFor(sessionId: string, endsAt: number): SharedSessionState {
    if (this.endedSessionIds.has(sessionId)) return this.getState();
    return this.setRestTimer(endsAt);
  }

  setRestTimer(endsAt: number | null): SharedSessionState {
    this.state.restTimerEndsAt = endsAt;
    this.emit('state_changed', this.getState());
    return this.getState();
  }

  queueWorkout(payload: QueuedWorkoutPayload): SharedSessionState {
    // Queueing for the lifter already active keeps how they were chosen (a deliberate selection
    // stays deliberate); only a switch made by the queue counts as queue-only.
    if (this.state.activeUserId !== payload.userId) {
      this.state.activeUserId = payload.userId;
      this.activeUserFromQueue = true;
    }
    this.state.queuedWorkout = payload;
    this.emit('workout_queued', payload);
    this.emit('state_changed', this.getState());
    return this.getState();
  }

  clearQueuedWorkout(): SharedSessionState {
    this.state.queuedWorkout = null;
    this.emit('state_changed', this.getState());
    return this.getState();
  }
}

export const sessionCoordinator = new SessionCoordinator();

/**
 * Ends the active workout when [sessionId] (a workout deleted by a sync or found deleted on
 * completion) is still the one advertised as active: WEIGHT OFF first, since a web client may still
 * have resistance engaged for it, then its state is cleared. No completion event. Any other active
 * workout is left alone (and so is its weight).
 */
export function endDeletedActiveSession(sessionId: string, disableResistance: () => Promise<boolean>): boolean {
  if (sessionCoordinator.getState().activeSessionId !== sessionId) return false;
  // Not awaited: the state is cleared either way (the workout is deleted, and a repeated push or
  // completion would not reach here again to retry). A failed attempt is logged by disableResistance.
  void disableResistance();
  return sessionCoordinator.clearActiveSessionIf(sessionId);
}
