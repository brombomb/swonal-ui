import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import {
  AccessoryType,
  DynamicMode,
  Exercise,
  MusicDevice,
  MusicPlaybackState,
  MusicPlaylist,
  MusicProviderMeta,
  MusicTrack,
  OverloadSuggestion,
  PersonalRecord,
  RoutineStep,
  SafetyEvent,
  SessionPrHit,
  SharedSessionState,
  SymmetryMetrics,
  TelemetryFrame,
  UserProfile,
  VbtMetrics,
  WorkoutBlock,
  WorkoutSession,
  WorkoutSummaryData,
  WorkoutTemplate,
} from '../types';
import { resolveAccessory } from '../utils/accessories';
import { soundEngine } from '../utils/soundEngine';
import { hexToRgba, WeightUnit } from '../utils/units';
import { nextFreeLiftExercise } from '../utils/freeLiftNavigation';
import { findMissingExerciseId } from '../utils/missingExercise';
import {
  backoffAfterRefusal,
  finishFailedNotice,
  startFailedNotice,
  FrameLiveness,
  frameIsLive,
  HeldLoggedStep,
  LoadCommand,
  loggedOnHeldStep,
  NO_RESEND_BACKOFF,
  NO_REPS_WEIGHT_ON,
  owedNoticeIsNew,
  refusalNotice,
  refusedStepLoad,
  REP_PROMPT_CHECK_MS,
  ResendBackoff,
  resendBackoffPassed,
  SET_LOGGED_FINISH_HELD,
  SET_LOGGED_STEP_HELD,
  SET_NOT_LOGGED_WORKOUT_CHANGED,
  logAfterTransition,
  setAccessoryMessage,
  setWeightMessage,
  stepHeldNotice,
  StepLoads,
  stepLoadOwedNotice,
  stepLoadIsForLifter,
  stepLoadsToResend,
  SupersededStepLoad,
  supersededAfterFrame,
  supersededAfterManualSend,
  supersededLoadToRestore,
  withManualWeightSent,
  transitionPendingNotice,
  TransitionReply,
  requestTransition,
  reconcileUnansweredTransition,
  newStartToken,
  weightMayBeOn,
  WorkoutTransition,
  withLoggedOnHeldStep,
  withoutAppliedStepLoads,
  withoutOtherLiftersLoads,
} from '../utils/motorCommands';
import {
  autoLogReps,
  decideRepsToLog,
  InFlightSlot,
  isLoggedForCurrentSet,
  isRepConfirmForSet,
  isRoutineStillCurrent,
  isWorkoutEnded,
  loggedSetOutcome,
  LogSetResult,
  RepConfirmRequest,
  resetRepsIfSameSet,
  repCountGuard,
  SetRepTracker,
  setKeyOf,
  setLogGuard,
  setLogKey,
  singleFlight,
  trackSetReps,
} from '../utils/setReps';

interface SpotifySdkPlayer {
  connect: () => Promise<boolean>;
  disconnect: () => void;
  activateElement?: () => Promise<void>;
  addListener: (event: string, cb: (payload: unknown) => void) => void;
}

declare global {
  interface Window {
    Spotify?: {
      Player: new (options: {
        name: string;
        getOAuthToken: (cb: (token: string) => void) => void;
        volume?: number;
      }) => SpotifySdkPlayer;
    };
    onSpotifyWebPlaybackSDKReady?: () => void;
  }
}

const DEFAULT_TELEMETRY: TelemetryFrame = {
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

export function flattenTemplateBlocks(blocks: WorkoutBlock[]): RoutineStep[] {
  const steps: RoutineStep[] = [];
  let stepIndex = 0;

  blocks.forEach((block, blockIndex) => {
    if (!block.items || block.items.length === 0) return;

    if (block.blockType === 'SUPERSET' || block.blockType === 'CIRCUIT') {
      const maxRounds = Math.max(...block.items.map((item) => item.sets));
      for (let round = 1; round <= maxRounds; round += 1) {
        block.items.forEach((item) => {
          if (round <= item.sets) {
            steps.push({
              stepIndex: stepIndex++,
              blockIndex,
              blockType: block.blockType,
              restSeconds: block.restSeconds,
              setNumber: round,
              totalSetsInItem: item.sets,
              targetReps: item.targetReps,
              targetWeightLb: item.targetWeightLb,
              mode: item.mode,
              modifierPct: item.modifierPct,
              exerciseId: item.exerciseId,
              accessory: item.accessory ?? null,
            });
          }
        });
      }
    } else {
      block.items.forEach((item) => {
        for (let setNum = 1; setNum <= item.sets; setNum += 1) {
          steps.push({
            stepIndex: stepIndex++,
            blockIndex,
            blockType: block.blockType,
            restSeconds: block.restSeconds,
            setNumber: setNum,
            totalSetsInItem: item.sets,
            targetReps: item.targetReps,
            targetWeightLb: item.targetWeightLb,
            mode: item.mode,
            modifierPct: item.modifierPct,
            exerciseId: item.exerciseId,
            accessory: item.accessory ?? null,
          });
        }
      });
    }
  });

  return steps;
}

function buildWorkoutSummary(
  session: WorkoutSession,
  prsHit: SessionPrHit[]
): WorkoutSummaryData {
  const logs = session.setLogs ?? [];
  const startedMs = new Date(session.startedAt).getTime();
  const completedIso = session.completedAt ?? new Date().toISOString();
  const completedMs = new Date(completedIso).getTime();
  const durationSeconds = Math.max(0, Math.round((completedMs - startedMs) / 1000));

  const totalReps = logs.reduce((sum, s) => sum + (s.repsCompleted ?? 0), 0);
  const rpeLogs = logs.filter((s) => typeof s.rpe === 'number' && s.rpe !== null);
  const avgRpe =
    rpeLogs.length > 0
      ? Math.round(
          (rpeLogs.reduce((sum, s) => sum + Number(s.rpe), 0) / rpeLogs.length) * 10
        ) / 10
      : null;

  const muscleMap = new Map<string, { volumeLb: number; sets: number }>();
  for (const log of logs) {
    const mg = log.exercise?.muscleGroup || 'Full Body';
    const cur = muscleMap.get(mg) ?? { volumeLb: 0, sets: 0 };
    cur.volumeLb += log.volumeLb ?? 0;
    cur.sets += 1;
    muscleMap.set(mg, cur);
  }
  const totalVol = Math.max(1, session.totalVolume);
  const muscleBreakdown = Array.from(muscleMap.entries())
    .map(([muscleGroup, stats]) => ({
      muscleGroup,
      volumeLb: Math.round(stats.volumeLb),
      sets: stats.sets,
      pct: Math.round((stats.volumeLb / totalVol) * 100),
    }))
    .sort((a, b) => b.volumeLb - a.volumeLb);

  return {
    sessionId: session.id,
    userId: session.userId,
    sessionName: session.template?.name ?? 'Free Lift Session',
    startedAt: session.startedAt,
    completedAt: completedIso,
    durationSeconds,
    totalVolumeLb: Math.round(session.totalVolume),
    totalSets: logs.length,
    totalReps,
    avgRpe,
    prsHit,
    muscleBreakdown,
  };
}

/**
 * How a workout start ended: refused before anything was sent because the weight may be on ('held') or another
 * start or finish is out ('in_flight'), refused or unanswered ('failed'), or accepted ('started').
 */
export type WorkoutStartOutcome = 'held' | 'in_flight' | 'started' | 'failed';

export function useSwonalState() {
  const [users, setUsers] = useState<UserProfile[]>([]);
  const [exercises, setExercises] = useState<Exercise[]>([]);
  // False until the first /api/state load, so an empty list can mean "still loading" or "no exercises".
  const [exercisesLoaded, setExercisesLoaded] = useState(false);
  const [templates, setTemplates] = useState<WorkoutTemplate[]>([]);
  const [personalRecords, setPersonalRecords] = useState<PersonalRecord[]>([]);
  const [sessions, setSessions] = useState<WorkoutSession[]>([]);

  const [sessionState, setSessionState] = useState<SharedSessionState>({
    activeUserId: '',
    partnerModeEnabled: false,
    partnerUserIds: [],
    activePartnerIndex: 0,
    activeSessionId: null,
    activeExerciseId: null,
    queuedWorkout: null,
    restTimerEndsAt: null,
  });

  const [telemetry, setTelemetry] = useState<TelemetryFrame>(DEFAULT_TELEMETRY);
  const [daemonConnected, setDaemonConnected] = useState(false);
  const [wsConnected, setWsConnected] = useState(false);
  const [safetyEvent, setSafetyEvent] = useState<SafetyEvent | null>(null);
  const [lastPrBanner, setLastPrBanner] = useState<string | null>(null);
  /** A short notice about a motor change: one held (weight on, link lost), or one this client sent refused. */
  const [motorNotice, setMotorNotice] = useState<string | null>(null);
  const motorNoticeTimerRef = useRef<ReturnType<typeof setTimeout> | null>(null);
  const [soundMuted, setSoundMuted] = useState(false);
  const [demoPipMap, setDemoPipMap] = useState<Record<string, boolean>>({});
  const [overloadSuggestion, setOverloadSuggestion] = useState<OverloadSuggestion | null>(null);
  const [vbtMetrics, setVbtMetrics] = useState<VbtMetrics>({
    currentVelocity: 0,
    peakSetVelocity: 0,
    lastRepPeakVelocity: 0,
    velocityDropPct: 0,
    fatigueAlert: false,
  });
  const currentRepPeakVelRef = useRef<number>(0);
  const firstRepPeakVelRef = useRef<number>(0);
  const lastRepPeakVelRef = useRef<number>(0);
  const liveTelemetryListenersRef = useRef<Set<(frame: TelemetryFrame) => void>>(new Set());

  const subscribeLiveTelemetry = useCallback((listener: (frame: TelemetryFrame) => void) => {
    liveTelemetryListenersRef.current.add(listener);
    return () => {
      liveTelemetryListenersRef.current.delete(listener);
    };
  }, []);

  // Active routine & exercise state
  const [selectedExerciseId, setSelectedExerciseId] = useState<string>('');
  const [activeTemplateName, setActiveTemplateName] = useState<string | null>(null);
  const [routineSteps, setRoutineSteps] = useState<RoutineStep[]>([]);
  const [currentStepIdx, setCurrentStepIdx] = useState<number>(0);
  const [restSecondsRemaining, setRestSecondsRemaining] = useState<number>(0);
  const [lastCompletedWorkoutSummary, setLastCompletedWorkoutSummary] =
    useState<WorkoutSummaryData | null>(null);
  const [repConfirm, setRepConfirm] = useState<RepConfirmRequest | null>(null);
  /** Whether the "No reps counted" prompt is open, for the telemetry handler (see dismissRepPromptIfWeightMayBeOn). */
  const repConfirmOpenRef = useRef(false);
  repConfirmOpenRef.current = repConfirm !== null;
  /** The prompt shown as of the last render: a click from an older render's handler must be for this one. */
  const repConfirmShownRef = useRef<RepConfirmRequest | null>(repConfirm);
  repConfirmShownRef.current = repConfirm;
  const sessionPrsRef = useRef<SessionPrHit[]>([]);
  // Bumped whenever the routine moves on (a step change, a free lift, a workout start or finish the server
  // accepted), so a result or load of the step shown before (a set's log, a lifter switch's weight, a refusal)
  // isn't applied over what the lifter has moved on to.
  const workoutStartSeqRef = useRef(0);
  // The workout start or finish whose request is out, or null: one at a time. Nothing changes on screen and the
  // seq isn't bumped until the server accepts it, and meanwhile no other start, finish, step move or exercise pick
  // goes ahead (see transitionHeld), so there is nothing to put back if it fails. A log of the step shown waits for
  // it (see transitionSettled).
  const transitionInFlightRef = useRef<WorkoutTransition | null>(null);
  // Settles once the transition in flight ends (set and cleared with it by setTransition), for a log that waits.
  const transitionSettledRef = useRef<{ promise: Promise<void>; resolve: () => void } | null>(null);
  const [transitionPending, setTransitionPending] = useState(false);
  // The workoutStartSeqRef value a routine set was logged at while its advance is held (the weight may be on),
  // and every lifter who logged their set there: their set on that step is logged, so it isn't logged again for
  // them until something moves the routine on (which bumps the seq). Another lifter's set there (a Work-In
  // partner rotated to, or a switch) is their own set, as on the kiosk; logging it adds them (see HeldLoggedStep).
  const heldLoggedRef = useRef<HeldLoggedStep | null>(null);
  // Every set being logged now (its routine seq, lifter and step): a second log of one meanwhile logs nothing, also
  // after another lifter's set was logged in between (A, then B, then A again).
  const logsInFlightRef = useRef(new Set<string>());

  // Music state
  const [musicProviders, setMusicProviders] = useState<MusicProviderMeta[]>([]);
  const [musicState, setMusicState] = useState<MusicPlaybackState>({
    isPlaying: false,
    trackName: 'Music Service Not Connected',
    artistName: 'Connect a music service to play',
    albumName: '',
    progressMs: 0,
    durationMs: 0,
    volumePct: 72,
    isConnected: false,
  });
  const [playlists, setPlaylists] = useState<MusicPlaylist[]>([]);
  const [favoritePlaylistIds, setFavoritePlaylistIds] = useState<string[]>([]);
  const [devices, setDevices] = useState<MusicDevice[]>([]);
  const [musicError, setMusicError] = useState<string | null>(null);
  const [webPlayerEnabled, setWebPlayerEnabledState] = useState<boolean>(() => {
    if (typeof window === 'undefined') return false;
    return window.localStorage.getItem('swonal_web_player_enabled') === '1';
  });
  const [webPlayerReady, setWebPlayerReady] = useState(false);
  const [webPlayerDeviceId, setWebPlayerDeviceId] = useState<string | null>(null);
  const spotifyPlayerRef = useRef<SpotifySdkPlayer | null>(null);

  const setWebPlayerEnabled = useCallback((enabled: boolean) => {
    setWebPlayerEnabledState(enabled);
    if (typeof window !== 'undefined') {
      if (enabled) {
        window.localStorage.setItem('swonal_web_player_enabled', '1');
      } else {
        window.localStorage.removeItem('swonal_web_player_enabled');
      }
    }
  }, []);

  const wsRef = useRef<WebSocket | null>(null);
  const prevRepCountRef = useRef<number>(0);
  const prevWeightEnabledRef = useRef<boolean>(false);
  const prevCountdownTickRef = useRef<number>(0);
  const autoLogCallbackRef = useRef<(reps: number) => void>(() => {});
  const telemetryRef = useRef<TelemetryFrame>(DEFAULT_TELEMETRY);
  /** The last telemetry frame received (every one, unlike telemetryRef), or null before any. */
  const lastFrameRef = useRef<TelemetryFrame | null>(null);
  /** When the last live (non-snapshot) frame came on the socket open now, or null: none since it (re)opened. */
  const lastLiveFrameAtRef = useRef<number | null>(null);
  // When this client last asked for the weight on (see weightMayBeOn).
  const engageSentAtRef = useRef<number | null>(null);
  /** When this client last sent each motor command (set_weight, set_accessory), to match a refusal to it. */
  const lastSentAtRef = useRef<Record<string, number>>({});
  /** Whether the server last reported the daemon connected (a cached replay then may hide the weight on). */
  const daemonConnectedRef = useRef<boolean>(false);
  /**
   * Whether the server last reported frames relayed from a paired kiosk's sync stream: they speak for a real motor
   * with no daemon reported, so a cached replay or no live frame yet is not taken as the weight off.
   */
  const relayedRef = useRef<boolean>(false);
  /** The last flagged load each command carried for a step, exercise or workout change (see refusedStepLoad). */
  const lastStepLoadsRef = useRef<StepLoads>({});
  /**
   * A change's loads that couldn't go out (the weight may have been on, or the daemon refused them): sent on the
   * first live weight-off frame while that change is still shown (see stepLoadsToResend).
   */
  const owedStepLoadsRef = useRef<StepLoads>({});
  /**
   * The owed step weight the last manual weight send superseded, or null: owed again if the daemon refuses that
   * send (see supersededLoadToRestore), so the new step never runs at the old weight.
   */
  const supersededOwedWeightRef = useRef<SupersededStepLoad | null>(null);
  /** When an owed load may go out again after a refusal (see backoffAfterRefusal); a new change starts over. */
  const resendBackoffRef = useRef<ResendBackoff>(NO_RESEND_BACKOFF);
  /** The last owed-load notice shown, for which change: told once per change (see owedNoticeIsNew). */
  const owedNoticeShownRef = useRef<{ seq: number; notice: string } | null>(null);
  const lastTelemetryCommitMsRef = useRef<number>(0);

  const activeUser = useMemo(
    () => users.find((u) => u.id === sessionState.activeUserId) ?? users[0] ?? null,
    [users, sessionState.activeUserId]
  );
  /**
   * The active lifter: set on each render and, ahead of the render, by each session_state frame, so a telemetry
   * frame right after a lifter change never sends the old lifter's suggested weight.
   */
  const activeUserIdRef = useRef<string | undefined>(activeUser?.id);
  /** Counts this client's lifter switches: a switch's suggested weight is dropped once a newer switch starts. */
  const userSwitchSeqRef = useRef(0);

  const activeUnit: WeightUnit = activeUser?.weightUnit === 'KG' ? 'KG' : 'LB';
  const activeProviderId = activeUser?.preferredMusicProvider || 'spotify';
  const showDemoPip = activeUser ? (demoPipMap[activeUser.id] ?? true) : true;

  const currentStep: RoutineStep | null = useMemo(() => {
    if (routineSteps.length === 0) return null;
    return routineSteps[Math.min(currentStepIdx, routineSteps.length - 1)] ?? null;
  }, [routineSteps, currentStepIdx]);

  const activeExercise = useMemo(() => {
    const targetId = currentStep?.exerciseId || selectedExerciseId;
    if (targetId) {
      // Never substitute another exercise for a missing/deleted one: sets would be logged against
      // the wrong movement. Returning null blocks logging until a valid exercise is chosen.
      return exercises.find((e) => e.id === targetId) ?? null;
    }
    return exercises[0] ?? null;
  }, [exercises, currentStep, selectedExerciseId]);

  // The step's (or selection's) exercise id when it isn't in the library (deleted, or a routine from
  // another install). Null while exercises are still loading.
  const missingExerciseId = useMemo(
    () => findMissingExerciseId(exercises, currentStep?.exerciseId || selectedExerciseId, exercisesLoaded),
    [exercises, exercisesLoaded, currentStep, selectedExerciseId]
  );
  // The attachment the active exercise uses: the current routine item's pick, else the exercise's own.
  const activeAccessory: AccessoryType | null = useMemo(() => {
    if (!activeExercise) return null;
    const step = currentStep?.exerciseId === activeExercise.id ? currentStep : null;
    return resolveAccessory(activeExercise.accessory, step?.accessory);
  }, [activeExercise, currentStep]);

  const activeExercisePr = useMemo(() => {
    if (!activeExercise) return null;
    return personalRecords.find((pr) => pr.exerciseId === activeExercise.id) ?? null;
  }, [personalRecords, activeExercise]);

  // COMPLETED REPS for the current set. Unlike telemetry.rep_count it is kept after the weight
  // turns off (the V1 board zeroes its counter in that frame) until the set is logged.
  const setRepTrackerRef = useRef(new SetRepTracker());
  const setRepCountRef = useRef(0);
  const [setRepCount, setSetRepCount] = useState(0);
  const setKey = setKeyOf({
    userId: activeUser?.id,
    stepIdx: currentStepIdx,
    exerciseId: activeExercise?.id,
  });
  const setKeyRef = useRef(setKey);
  setKeyRef.current = setKey;
  // For matching `set_logged` broadcasts against the current set (the WS handler is created once).
  const loggedSetMatchRef = useRef({ sessionId: sessionState.activeSessionId, exerciseId: activeExercise?.id });
  loggedSetMatchRef.current = { sessionId: sessionState.activeSessionId, exerciseId: activeExercise?.id };
  const publishSetReps = useCallback((reps: number) => {
    if (reps === setRepCountRef.current) return;
    setRepCountRef.current = reps;
    setSetRepCount(reps);
  }, []);
  /** Start the next set's rep count at 0 (set logged, reps reset, workout ended, exercise changed). */
  const resetSetReps = useCallback(() => {
    setRepTrackerRef.current.reset();
    publishSetReps(setRepTrackerRef.current.setReps);
  }, [publishSetReps]);
  useEffect(() => {
    // New user, routine step or exercise: a new set (the tracker also notices on the next frame).
    // An open "No reps counted" prompt was about the previous set, so close it.
    resetSetReps();
    setRepConfirm(null);
  }, [setKey, resetSetReps]);
  // The shared session as last reported by the server (bootstrap or `session_state`).
  const sharedSessionIdRef = useRef<string | null>(null);
  /**
   * Apply a new shared session id. A workout completed or replaced, here or by another client, ends
   * the current set: its held reps and any open prompt belong to the old workout. A first Free Lift
   * session appearing keeps them (`isWorkoutEnded`).
   */
  const applySharedSessionId = useCallback(
    (nextSessionId: string | null | undefined) => {
      if (isWorkoutEnded(sharedSessionIdRef.current, nextSessionId)) {
        resetSetReps();
        setRepConfirm(null);
      }
      sharedSessionIdRef.current = nextSessionId ?? null;
    },
    [resetSetReps]
  );

  const symmetryMetrics: SymmetryMetrics = useMemo(() => {
    const leftPos = telemetry.left_cable.position ?? 0;
    const rightPos = telemetry.right_cable.position ?? 0;
    const positionDelta = Math.abs(leftPos - rightPos);
    const signedBalance = rightPos - leftPos;
    const leftLoad = telemetry.left_cable.load_lb ?? 0;
    const rightLoad = telemetry.right_cable.load_lb ?? 0;
    const totalLoad = leftLoad + rightLoad;
    const leftLoadPct = totalLoad > 0 ? Math.round((leftLoad / totalLoad) * 100) : 50;
    const rightLoadPct = totalLoad > 0 ? 100 - leftLoadPct : 50;
    const status =
      positionDelta > 28 ? 'critical' : positionDelta > 12 ? 'drift' : 'balanced';
    return { positionDelta, signedBalance, leftLoadPct, rightLoadPct, status };
  }, [telemetry.left_cable, telemetry.right_cable]);

  useEffect(() => {
    if (!activeUser?.id || !activeExercise?.id) {
      setOverloadSuggestion(null);
      return;
    }
    let cancelled = false;
    void fetch(`/api/overload/${activeUser.id}/${activeExercise.id}`)
      .then((r) => (r.ok ? r.json() : null))
      .then((data) => {
        if (!cancelled && data) setOverloadSuggestion(data as OverloadSuggestion);
      })
      .catch(() => {});
    return () => {
      cancelled = true;
    };
  }, [activeUser?.id, activeExercise?.id, personalRecords.length, sessions.length]);

  useEffect(() => {
    const avgVel =
      (Math.abs(telemetry.left_cable.velocity ?? 0) +
        Math.abs(telemetry.right_cable.velocity ?? 0)) /
      2;

    if (!telemetry.weight_enabled || telemetry.rep_count === 0) {
      if (!telemetry.weight_enabled) {
        currentRepPeakVelRef.current = 0;
        firstRepPeakVelRef.current = 0;
        lastRepPeakVelRef.current = 0;
      }
      if (avgVel > currentRepPeakVelRef.current) {
        currentRepPeakVelRef.current = avgVel;
      }
      setVbtMetrics((prev) => {
        const nextPeak = Math.max(telemetry.weight_enabled ? prev.peakSetVelocity : 0, avgVel);
        const nextDrop = telemetry.weight_enabled ? prev.velocityDropPct : 0;
        const nextAlert = telemetry.weight_enabled ? prev.fatigueAlert : false;
        if (
          prev.currentVelocity === avgVel &&
          prev.peakSetVelocity === nextPeak &&
          prev.velocityDropPct === nextDrop &&
          prev.fatigueAlert === nextAlert
        ) {
          return prev;
        }
        return {
          ...prev,
          currentVelocity: avgVel,
          peakSetVelocity: nextPeak,
          velocityDropPct: nextDrop,
          fatigueAlert: nextAlert,
        };
      });
      return;
    }

    if (avgVel > currentRepPeakVelRef.current) {
      currentRepPeakVelRef.current = avgVel;
    }
    setVbtMetrics((prev) => {
      const nextPeak = Math.max(prev.peakSetVelocity, avgVel);
      if (prev.currentVelocity === avgVel && prev.peakSetVelocity === nextPeak) {
        return prev;
      }
      return {
        ...prev,
        currentVelocity: avgVel,
        peakSetVelocity: nextPeak,
      };
    });
  }, [telemetry.weight_enabled, telemetry.rep_count, telemetry.left_cable.velocity, telemetry.right_cable.velocity]);

  // Apply adaptive theme + per-user dynamic accent CSS variables
  useEffect(() => {
    if (!activeUser) return;
    const root = document.documentElement;
    const resolvedTheme =
      activeUser.themeMode === 'system'
        ? window.matchMedia('(prefers-color-scheme: light)').matches
          ? 'light'
          : 'dark'
        : activeUser.themeMode;

    root.setAttribute('data-theme', resolvedTheme);
    root.style.setProperty('--accent-primary', activeUser.accentColor);
    root.style.setProperty('--accent-glow', hexToRgba(activeUser.accentColor, 0.35));
    root.style.setProperty('--accent-muted', hexToRgba(activeUser.accentColor, 0.15));
  }, [activeUser]);

  const sendWs = useCallback((payload: Record<string, unknown>): boolean => {
    if (wsRef.current && wsRef.current.readyState === WebSocket.OPEN) {
      wsRef.current.send(JSON.stringify(payload));
      if (payload.type === 'set_weight' || payload.type === 'set_accessory') {
        lastSentAtRef.current[payload.type] = Date.now();
        // A newer load of the same kind (the lifter's own +/-, mode or pick, or another change's) wins over an
        // owed one.
        delete owedStepLoadsRef.current[payload.type];
      }
      return true;
    }
    return false;
  }, []);

  const showMotorNotice = useCallback((notice: string) => {
    if (motorNoticeTimerRef.current) clearTimeout(motorNoticeTimerRef.current);
    setMotorNotice(notice);
    motorNoticeTimerRef.current = setTimeout(() => setMotorNotice(null), 5000);
  }, []);

  /**
   * Whether the weight may be on now (see weightMayBeOn): the last frame reads it on or the link lost, it is a
   * cached replay while a daemon is connected, it isn't current (the socket closed, or no live frame on it lately
   * while a daemon is connected), or this client (or a Smart Handle / Bar press) asked for it on moments ago.
   */
  const frameLiveness = useCallback(
    (): FrameLiveness => ({
      socketOpen: wsRef.current?.readyState === WebSocket.OPEN,
      lastLiveFrameAtMs: lastLiveFrameAtRef.current,
    }),
    []
  );

  /** Whether the last frame's weight state isn't current now (see frameIsLive). */
  const frameNotLiveNow = useCallback(
    (): boolean => !frameIsLive(frameLiveness(), Date.now(), daemonConnectedRef.current, relayedRef.current),
    [frameLiveness]
  );

  const weightMayBeOnNow = useCallback(
    (): boolean =>
      weightMayBeOn(
        lastFrameRef.current,
        engageSentAtRef.current,
        Date.now(),
        daemonConnectedRef.current,
        frameLiveness(),
        relayedRef.current
      ),
    [frameLiveness]
  );

  /**
   * A step, exercise or workout change must wait (the weight may be on, see weightMayBeOnNow): tells the lifter
   * why and returns true. This client never turns the weight off for a change.
   */
  const stepChangeHeld = useCallback((): boolean => {
    if (!weightMayBeOnNow()) return false;
    showMotorNotice(stepHeldNotice(lastFrameRef.current, frameNotLiveNow()));
    return true;
  }, [frameNotLiveNow, showMotorNotice, weightMayBeOnNow]);

  /**
   * A workout start or finish is out (see transitionInFlightRef): a start, finish, step move, exercise pick or log
   * of the step shown must wait for it. Tells the lifter and returns true.
   */
  const transitionHeld = useCallback((): boolean => {
    const transition = transitionInFlightRef.current;
    if (!transition) return false;
    showMotorNotice(transitionPendingNotice(transition));
    return true;
  }, [showMotorNotice]);

  const setTransition = useCallback((transition: WorkoutTransition | null): void => {
    transitionInFlightRef.current = transition;
    setTransitionPending(transition !== null);
    if (transition !== null) {
      let resolve: () => void = () => {};
      const promise = new Promise<void>((r) => {
        resolve = r;
      });
      transitionSettledRef.current = { promise, resolve };
    } else {
      // Each start and finish applies its outcome (the seq bump included) synchronously right after this, so a
      // waiter resumes only once it has.
      transitionSettledRef.current?.resolve();
      transitionSettledRef.current = null;
    }
  }, []);

  /** Resolves once no workout start or finish is in flight (each is bounded, see requestTransition). */
  const transitionSettled = useCallback(async (): Promise<void> => {
    while (transitionInFlightRef.current && transitionSettledRef.current) {
      await transitionSettledRef.current.promise;
    }
  }, []);

  /**
   * Closes an open "No reps counted" prompt once the weight may be on (see weightMayBeOnNow: a frame reads it on
   * or the link lost, the socket closed, frames stopped, or a Weight On / handle press is landing): the prompt is
   * a modal that keeps WEIGHT OFF out of reach, and this client never turns the weight off itself. A count entered
   * in it is not logged (confirmRepCount re-checks). Run on every frame, on a socket close, and on a timer while
   * the prompt is open (frames that stop come with no event).
   */
  const dismissRepPromptIfWeightMayBeOn = useCallback((): void => {
    if (!repConfirmOpenRef.current || !weightMayBeOnNow()) return;
    repConfirmOpenRef.current = false;
    setRepConfirm(null);
    showMotorNotice(NO_REPS_WEIGHT_ON);
  }, [showMotorNotice, weightMayBeOnNow]);

  /**
   * Sends the flagged loads ([msgs]: set_accessory, then set_weight) of the change [seq] the screen shows now, or
   * owes them when the weight may be on again since that change was checked (an await in between) or the socket
   * is down: owed loads go out on the first live weight-off frame while [seq] is still shown, so the motor never
   * keeps the old attachment and weight under the new step. Returns whether all of them went out now.
   */
  const sendStepLoads = useCallback(
    (seq: number, msgs: Record<string, unknown>[]): boolean => {
      owedStepLoadsRef.current = {};
      resendBackoffRef.current = NO_RESEND_BACKOFF;
      const mayBeOn = weightMayBeOnNow();
      let allSent = true;
      for (const msg of msgs) {
        const cmd = msg.type as LoadCommand;
        if (!mayBeOn && sendWs(msg)) {
          lastStepLoadsRef.current[cmd] = { seq, sentAtMs: lastSentAtRef.current[cmd], msg };
        } else {
          owedStepLoadsRef.current[cmd] = { seq, sentAtMs: Date.now(), msg };
          allSent = false;
        }
      }
      if (mayBeOn && msgs.length > 0) {
        const notice = stepLoadOwedNotice(undefined, lastFrameRef.current, frameNotLiveNow());
        owedNoticeShownRef.current = { seq, notice };
        showMotorNotice(notice);
      }
      return allSent;
    },
    [frameNotLiveNow, sendWs, showMotorNotice, weightMayBeOnNow]
  );

  /**
   * Sends a load this client makes outside a change for the lifter [userId] (a lifter switch's suggested weight)
   * for the change [seq] shown, flagged, like one of sendStepLoads' loads: owed when the weight may be on or the
   * socket is down, and owed again if the daemon refuses it, but only while [userId] is the active lifter (it is
   * dropped once another lifter is). Unlike sendStepLoads it leaves the other kind's owed load and the refusal
   * backoff alone.
   */
  const sendOwnLoad = useCallback(
    (seq: number, userId: string, msg: Record<string, unknown>): void => {
      if (activeUserIdRef.current !== userId) return;
      const cmd = msg.type as LoadCommand;
      const mayBeOn = weightMayBeOnNow();
      if (!mayBeOn && sendWs(msg)) {
        lastStepLoadsRef.current[cmd] = { seq, sentAtMs: lastSentAtRef.current[cmd], msg, userId };
        return;
      }
      owedStepLoadsRef.current[cmd] = { seq, sentAtMs: Date.now(), msg, userId };
      if (mayBeOn) {
        const notice = stepLoadOwedNotice(undefined, lastFrameRef.current, frameNotLiveNow());
        owedNoticeShownRef.current = { seq, notice };
        showMotorNotice(notice);
      }
    },
    [frameNotLiveNow, sendWs, showMotorNotice, weightMayBeOnNow]
  );

  const refreshBootstrap = useCallback(async () => {
    const resp = await fetch('/api/state');
    if (!resp.ok) return;
    const data = (await resp.json()) as {
      users: UserProfile[];
      exercises: Exercise[];
      templates: WorkoutTemplate[];
      sessionState: SharedSessionState;
      daemonConnected: boolean;
    };
    daemonConnectedRef.current = data.daemonConnected;
    setUsers(data.users);
    setExercises(data.exercises);
    setExercisesLoaded(true);
    setTemplates(data.templates);
    applySharedSessionId(data.sessionState?.activeSessionId);
    setSessionState(data.sessionState);
    setDaemonConnected(data.daemonConnected);

    if (!selectedExerciseId && data.exercises.length > 0) {
      const bench = data.exercises.find((e) => e.name === 'Bench Press') ?? data.exercises[0];
      setSelectedExerciseId(bench.id);
    }
  }, [selectedExerciseId, applySharedSessionId]);

  const refreshUserHistory = useCallback(async (userId: string) => {
    if (!userId) return;
    const [prsResp, sessResp] = await Promise.all([
      fetch(`/api/prs/${encodeURIComponent(userId)}`),
      fetch(`/api/sessions?userId=${encodeURIComponent(userId)}`),
    ]);
    if (prsResp.ok) setPersonalRecords(await prsResp.json());
    if (sessResp.ok) setSessions(await sessResp.json());
  }, []);

  const refreshMusic = useCallback(async (userId: string, providerId: string) => {
    if (!userId) return;
    const qs = `userId=${encodeURIComponent(userId)}`;
    const [provResp, stateResp, plResp, devResp, favResp] = await Promise.all([
      fetch('/api/music/providers'),
      fetch(`/api/music/${encodeURIComponent(providerId)}/state?${qs}`),
      fetch(`/api/music/${encodeURIComponent(providerId)}/playlists?${qs}`),
      fetch(`/api/music/${encodeURIComponent(providerId)}/devices?${qs}`),
      fetch(`/api/music/favorites?${qs}`),
    ]);
    if (provResp.ok) setMusicProviders(await provResp.json());
    if (stateResp.ok) setMusicState(await stateResp.json());
    if (plResp.ok) setPlaylists(await plResp.json());
    if (devResp.ok) setDevices(await devResp.json());
    if (favResp.ok) {
      const favData = (await favResp.json()) as { playlistIds?: string[] };
      setFavoritePlaylistIds(favData.playlistIds ?? []);
    }
  }, []);

  const refreshMusicNow = useCallback(async () => {
    if (!activeUser?.id) return;
    await refreshMusic(activeUser.id, activeProviderId);
  }, [activeUser?.id, activeProviderId, refreshMusic]);

  const toggleFavoritePlaylist = useCallback(
    async (playlistId: string) => {
      if (!activeUser?.id) return;
      const resp = await fetch('/api/music/favorites/toggle', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ userId: activeUser.id, playlistId }),
      });
      if (resp.ok) {
        const data = (await resp.json()) as { playlistIds?: string[] };
        setFavoritePlaylistIds(data.playlistIds ?? []);
      }
    },
    [activeUser?.id]
  );

  useEffect(() => {
    void refreshBootstrap();
  }, [refreshBootstrap]);

  useEffect(() => {
    if (activeUser?.id) {
      void refreshUserHistory(activeUser.id);
      void refreshMusic(activeUser.id, activeProviderId);
      const uid = activeUser.id;
      void fetch(`/api/users/${encodeURIComponent(uid)}/demo-pip`)
        .then((r) => (r.ok ? r.json() : null))
        .then((data: { enabled?: boolean } | null) => {
          if (typeof data?.enabled === 'boolean') {
            setDemoPipMap((prev) => ({ ...prev, [uid]: data.enabled! }));
          }
        })
        .catch(() => {});
    }
  }, [activeUser?.id, activeProviderId, refreshUserHistory, refreshMusic]);

  // Live Rest Timer ticker + 3-2-1 audio cue
  useEffect(() => {
    const updateTimer = () => {
      if (!sessionState.restTimerEndsAt) {
        setRestSecondsRemaining(0);
        prevCountdownTickRef.current = 0;
        return;
      }
      const rem = Math.max(0, Math.ceil((sessionState.restTimerEndsAt - Date.now()) / 1000));
      setRestSecondsRemaining(rem);
      if (rem > 0 && rem <= 3 && rem !== prevCountdownTickRef.current) {
        prevCountdownTickRef.current = rem;
        soundEngine.playCountdownTick(false);
      } else if (rem === 0 && prevCountdownTickRef.current > 0) {
        prevCountdownTickRef.current = 0;
        soundEngine.playCountdownTick(true);
        sendWs({ type: 'skip_rest_timer' });
      }
    };
    updateTimer();
    const timer = setInterval(updateTimer, 250);
    return () => clearInterval(timer);
  }, [sessionState.restTimerEndsAt, sendWs]);

  const refreshPlaybackState = useCallback(async (userId: string, providerId: string) => {
    if (!userId) return;
    const qs = `userId=${encodeURIComponent(userId)}`;
    try {
      const resp = await fetch(`/api/music/${encodeURIComponent(providerId)}/state?${qs}`);
      if (resp.ok) {
        setMusicState(await resp.json());
      }
    } catch {
      // Ignore transient network errors during periodic state polling
    }
  }, []);

  // Periodic music progress refresh when playing (only poll playback state, not playlists/devices)
  useEffect(() => {
    if (!musicState.isPlaying || !activeUser?.id) return;
    const iv = setInterval(() => {
      void refreshPlaybackState(activeUser.id, activeProviderId);
    }, 2000);
    return () => clearInterval(iv);
  }, [musicState.isPlaying, activeUser?.id, activeProviderId, refreshPlaybackState]);

  // Keep latest callbacks/IDs in refs so WebSocket stays connected without tearing down on user switch
  const activeProviderIdRef = useRef<string>(activeProviderId);
  const refreshBootstrapRef = useRef(refreshBootstrap);
  const refreshMusicRef = useRef(refreshMusic);
  const refreshUserHistoryRef = useRef(refreshUserHistory);
  activeUserIdRef.current = activeUser?.id;
  activeProviderIdRef.current = activeProviderId;
  refreshBootstrapRef.current = refreshBootstrap;
  refreshMusicRef.current = refreshMusic;
  refreshUserHistoryRef.current = refreshUserHistory;

  // WebSocket hub connection (connects once on mount)
  useEffect(() => {
    let closed = false;
    let reconnectTimer: ReturnType<typeof setTimeout> | null = null;
    let pingTimer: ReturnType<typeof setInterval> | null = null;

    const connect = () => {
      if (closed) return;
      const proto = window.location.protocol === 'https:' ? 'wss:' : 'ws:';
      const ws = new WebSocket(`${proto}//${window.location.host}/ws`);
      wsRef.current = ws;

      ws.onopen = () => {
        // Only a live frame on this socket makes the weight state current again (see frameIsLive).
        lastLiveFrameAtRef.current = null;
        setWsConnected(true);
        ws.send(JSON.stringify({ type: 'ping' }));
        pingTimer = setInterval(() => {
          if (ws.readyState === WebSocket.OPEN) {
            ws.send(JSON.stringify({ type: 'ping' }));
          }
        }, 2000);
      };

      ws.onmessage = (event) => {
        try {
          const msg = JSON.parse(event.data);
          if (msg.type === 'telemetry') {
            const frame = msg as TelemetryFrame;
            // A live frame showing a manual weight sent over a dropped step weight: that send was accepted, so
            // the step weight is not owed again if a later manual send is refused. Checked against the frame
            // before this one, as the send was (see withManualWeightSent).
            supersededOwedWeightRef.current = supersededAfterFrame(supersededOwedWeightRef.current, frame);
            lastFrameRef.current = frame;
            if (!frame.snapshot) lastLiveFrameAtRef.current = Date.now();
            // A frame reading the weight on or the link lost closes an open "No reps counted" prompt.
            dismissRepPromptIfWeightMayBeOn();
            // A change's owed loads go out on the first live frame that reads the weight off (link up, no engage
            // pending), while that change is still shown; a lifter's suggested weight only while that lifter is
            // the active one (it is dropped once another lifter is).
            owedStepLoadsRef.current = withoutOtherLiftersLoads(owedStepLoadsRef.current, activeUserIdRef.current);
            // One a live frame already shows applied is owed no more: a refusal is matched to a send by timing
            // alone, so it may have been another send's, and this one must not go out later over a newer change.
            owedStepLoadsRef.current = withoutAppliedStepLoads(owedStepLoadsRef.current, frame);
            const resend = stepLoadsToResend(
              owedStepLoadsRef.current,
              workoutStartSeqRef.current,
              frame,
              engageSentAtRef.current,
              Date.now(),
              resendBackoffRef.current,
              activeUserIdRef.current
            );
            if (resend.length > 0) {
              owedStepLoadsRef.current = {};
              for (const load of resend) {
                const cmd = load.msg.type as LoadCommand;
                if (sendWs(load.msg)) {
                  lastStepLoadsRef.current[cmd] = { ...load, sentAtMs: lastSentAtRef.current[cmd] };
                } else {
                  owedStepLoadsRef.current[cmd] = load;
                }
              }
            }
            // A frame the server replays from its cache (snapshot) is shown, but never counts reps,
            // plays cues or triggers the weight-off auto-log: it can be the startup default or out
            // of date (the kiosk treats it the same way).
            const setReps = trackSetReps(setRepTrackerRef.current, frame, setKeyRef.current);
            publishSetReps(setReps);
            if (!frame.snapshot) {
              if (frame.weight_enabled && !prevWeightEnabledRef.current) {
                soundEngine.playWeightEngage();
              } else if (!frame.weight_enabled && prevWeightEnabledRef.current) {
                soundEngine.playWeightDisengage();
                // The V1 board already reads 0 in this disengage frame: use the held set count.
                if (setReps > 0) {
                  autoLogCallbackRef.current(setReps);
                }
              }
              if (frame.rep_count > prevRepCountRef.current) {
                soundEngine.playRepComplete();
                const repPeak = Math.max(
                  currentRepPeakVelRef.current,
                  (Math.abs(frame.left_cable.velocity ?? 0) +
                    Math.abs(frame.right_cable.velocity ?? 0)) /
                    2
                );
                if (firstRepPeakVelRef.current === 0 && repPeak > 0.1) {
                  firstRepPeakVelRef.current = repPeak;
                }
                lastRepPeakVelRef.current = repPeak;
                currentRepPeakVelRef.current = 0;
                const dropPct =
                  firstRepPeakVelRef.current > 0
                    ? Math.max(
                        0,
                        ((firstRepPeakVelRef.current - repPeak) / firstRepPeakVelRef.current) * 100
                      )
                    : 0;
                setVbtMetrics((prev) => ({
                  ...prev,
                  lastRepPeakVelocity: repPeak,
                  velocityDropPct: dropPct,
                  fatigueAlert: dropPct >= 25 && frame.rep_count >= 2,
                }));
              }
              prevWeightEnabledRef.current = frame.weight_enabled;
              prevRepCountRef.current = frame.rep_count;
            }

            const prev = telemetryRef.current;
            const discreteChanged =
              prev.weight_enabled !== frame.weight_enabled ||
              prev.link_lost !== frame.link_lost ||
              prev.target_weight_lb !== frame.target_weight_lb ||
              prev.applied_resistance_lb !== frame.applied_resistance_lb ||
              prev.profile_mode !== frame.profile_mode ||
              prev.modifier_pct !== frame.modifier_pct ||
              prev.rep_count !== frame.rep_count ||
              prev.accessory !== frame.accessory ||
              prev.arm_positions.height.left !== frame.arm_positions.height.left ||
              prev.arm_positions.height.right !== frame.arm_positions.height.right ||
              prev.arm_positions.rotation.left !== frame.arm_positions.rotation.left ||
              prev.arm_positions.rotation.right !== frame.arm_positions.rotation.right ||
              prev.arm_positions.angle.left !== frame.arm_positions.angle.left ||
              prev.arm_positions.angle.right !== frame.arm_positions.angle.right;

            const cableChanged =
              Math.abs(prev.left_cable.position - frame.left_cable.position) >= 0.5 ||
              Math.abs(prev.right_cable.position - frame.right_cable.position) >= 0.5 ||
              Math.abs(prev.left_cable.load_lb - frame.left_cable.load_lb) >= 0.5 ||
              Math.abs(prev.right_cable.load_lb - frame.right_cable.load_lb) >= 0.5 ||
              Math.abs(prev.left_cable.velocity - frame.left_cable.velocity) >= 0.2 ||
              Math.abs(prev.right_cable.velocity - frame.right_cable.velocity) >= 0.2;

            const now = Date.now();
            liveTelemetryListenersRef.current.forEach((cb) => cb(frame));
            if (discreteChanged || (cableChanged && now - lastTelemetryCommitMsRef.current >= 250)) {
              telemetryRef.current = frame;
              lastTelemetryCommitMsRef.current = now;
              setTelemetry(frame);
            }
          } else if (msg.type === 'error') {
            // Only an answer to a command this client sent: the server relays daemon errors to every client.
            const refused = refusedStepLoad(msg, lastStepLoadsRef.current, lastSentAtRef.current, Date.now());
            if (refused) {
              // A change's own load: the screen already shows the change, so the load is owed (resent on the
              // first live weight-off frame) rather than dropped; one of an older change is just dropped.
              const cmd = refused.msg.type as LoadCommand;
              delete lastStepLoadsRef.current[cmd];
              if (refused.seq === workoutStartSeqRef.current && stepLoadIsForLifter(refused, activeUserIdRef.current)) {
                // A load of the same kind owed now is newer than the refused one (every send drops the owed load
                // of its kind), e.g. a lifter switch's suggested weight owed since: it stays owed, never replaced.
                if (!owedStepLoadsRef.current[cmd]) owedStepLoadsRef.current[cmd] = refused;
              }
              // Resent after a backoff, not on every live weight-off frame: a refusal can come right back (the
              // kiosk's embedded server refuses on the spot during its own refusal backoff). Both loads of one
              // send refused count once.
              const now = Date.now();
              if (refused.seq === workoutStartSeqRef.current && resendBackoffPassed(resendBackoffRef.current, now)) {
                resendBackoffRef.current = backoffAfterRefusal(resendBackoffRef.current, now);
              }
              const notice = stepLoadOwedNotice(msg.code, lastFrameRef.current);
              if (owedNoticeIsNew(owedNoticeShownRef.current, refused.seq, notice)) {
                owedNoticeShownRef.current = { seq: refused.seq, notice };
                showMotorNotice(notice);
              }
            } else {
              // A refused manual weight that superseded an owed step weight: that weight is owed again (sent once
              // the weight is off), unless a newer change or load came since.
              const restored = supersededLoadToRestore(
                msg,
                supersededOwedWeightRef.current,
                lastSentAtRef.current,
                Date.now(),
                workoutStartSeqRef.current,
                owedStepLoadsRef.current,
                activeUserIdRef.current
              );
              if (restored) {
                supersededOwedWeightRef.current = null;
                owedStepLoadsRef.current.set_weight = restored;
              }
              const notice = refusalNotice(msg, lastSentAtRef.current, Date.now());
              if (notice) showMotorNotice(notice);
            }
          } else if (msg.type === 'handle_event') {
            // A Smart Handle / Bar press: the daemon toggled the motor already, but no frame may show it yet.
            // With the weight reading off it was an engage, pending like one of this client's own.
            if (msg.action === 'toggle_weight' && !lastFrameRef.current?.weight_enabled) {
              engageSentAtRef.current = Date.now();
            }
          } else if (msg.type === 'daemon_status') {
            daemonConnectedRef.current = Boolean(msg.connected);
            relayedRef.current = msg.relayed === true;
            setDaemonConnected(Boolean(msg.connected));
          } else if (msg.type === 'session_state') {
            // Another lifter now (this client's switch, the kiosk, a Companion or a Work-In rotation): the old
            // lifter's owed suggested weight is dropped, never sent as the new lifter's load.
            if (typeof msg.state?.activeUserId === 'string') {
              activeUserIdRef.current = msg.state.activeUserId;
              owedStepLoadsRef.current = withoutOtherLiftersLoads(owedStepLoadsRef.current, msg.state.activeUserId);
            }
            applySharedSessionId((msg.state as SharedSessionState | undefined)?.activeSessionId);
            setSessionState(msg.state);
          } else if (msg.type === 'workout_queued') {
            setSessionState((prev) => ({ ...prev, queuedWorkout: msg.workout }));
          } else if (msg.type === 'safety_event') {
            setSafetyEvent({
              reason: String(msg.reason || 'SAFETY_CUTOUT'),
              delta: typeof msg.delta === 'number' ? msg.delta : undefined,
              timestamp: Date.now(),
            });
            soundEngine.playSafetyCutout(activeProviderIdRef.current, activeUserIdRef.current);
          } else if (
            msg.type === 'users_updated' ||
            msg.type === 'user_updated' ||
            msg.type === 'templates_updated' ||
            msg.type === 'exercises_updated'
          ) {
            void refreshBootstrapRef.current();
          } else if (msg.type === 'music_updated') {
            if (activeUserIdRef.current) {
              void refreshMusicRef.current(activeUserIdRef.current, activeProviderIdRef.current);
            }
          } else if (msg.type === 'demo_pip_updated' && typeof msg.userId === 'string') {
            setDemoPipMap((prev) => ({
              ...prev,
              [msg.userId as string]: Boolean(msg.enabled),
            }));
          } else if (msg.type === 'set_logged' || msg.type === 'partner_rotated') {
            const current = loggedSetMatchRef.current;
            if (
              msg.type === 'set_logged' &&
              isLoggedForCurrentSet(msg.setLog, current.sessionId, current.exerciseId)
            ) {
              // Another client (or this one) logged the current set: its held reps are used up,
              // and an open "No reps counted" prompt for it would log it a second time.
              resetSetReps();
              setRepConfirm(null);
            }
            if (activeUserIdRef.current) {
              void refreshUserHistoryRef.current(activeUserIdRef.current);
            }
          }
        } catch {
          // Ignore malformed WS message
        }
      };

      ws.onclose = () => {
        lastLiveFrameAtRef.current = null;
        // The motor's state is no longer known: an open "No reps counted" prompt closes.
        dismissRepPromptIfWeightMayBeOn();
        setWsConnected(false);
        if (pingTimer) clearInterval(pingTimer);
        if (!closed) {
          reconnectTimer = setTimeout(connect, 2000);
        }
      };
    };

    connect();
    return () => {
      closed = true;
      if (reconnectTimer) clearTimeout(reconnectTimer);
      if (pingTimer) clearInterval(pingTimer);
      wsRef.current?.close();
    };
  }, []);

  // While the "No reps counted" prompt is open, a stream that stops (no frame, no event) closes it too.
  useEffect(() => {
    if (!repConfirm) return;
    dismissRepPromptIfWeightMayBeOn();
    const timer = setInterval(dismissRepPromptIfWeightMayBeOn, REP_PROMPT_CHECK_MS);
    return () => clearInterval(timer);
  }, [repConfirm, dismissRepPromptIfWeightMayBeOn]);

  // Motor Actions
  const setWeight = useCallback(
    (
      weightLb: number,
      profile: DynamicMode = telemetry.profile_mode,
      modifierPct = telemetry.modifier_pct,
      requireDisengaged = false
    ) => {
      // requireDisengaged for a load this client makes by itself (see setWeightMessage)
      const owed = owedStepLoadsRef.current.set_weight;
      const msg = setWeightMessage(weightLb, profile, modifierPct, requireDisengaged);
      if (sendWs(msg)) {
        // The send dropped an owed step weight (or follows one that did): kept, to owe it again if the daemon
        // refuses this send.
        supersededOwedWeightRef.current = supersededAfterManualSend(
          owed,
          supersededOwedWeightRef.current,
          lastSentAtRef.current.set_weight
        );
        // Noted until a frame shows its whole load, weight, mode and modifier (that send accepted: the step weight
        // stays dropped), so a mode-only or modifier-only change counts too.
        supersededOwedWeightRef.current = withManualWeightSent(supersededOwedWeightRef.current, msg, lastFrameRef.current);
      }
    },
    [sendWs, telemetry.profile_mode, telemetry.modifier_pct]
  );

  const toggleWeight = useCallback(() => {
    setSafetyEvent(null);
    if (!lastFrameRef.current?.weight_enabled) engageSentAtRef.current = Date.now();
    sendWs({ type: 'toggle_weight' });
  }, [sendWs]);

  const setWeightEnabled = useCallback(
    (enabled: boolean) => {
      setSafetyEvent(null);
      if (enabled) engageSentAtRef.current = Date.now();
      sendWs({ type: enabled ? 'enable_weight' : 'disable_weight' });
    },
    [sendWs]
  );

  const setWeightMode = useCallback(
    (mode: DynamicMode, modifierPct?: number) => {
      const defaultPct = mode === 'eccentric' || mode === 'chains' ? 25 : 0;
      setWeight(telemetry.target_weight_lb, mode, modifierPct ?? defaultPct);
    },
    [setWeight, telemetry.target_weight_lb]
  );

  const setAccessory = useCallback(
    (accessory: AccessoryType) => {
      sendWs({ type: 'set_accessory', accessory });
    },
    [sendWs]
  );

  const alignMockArmsToExercise = useCallback(
    async (exercise: Exercise) => {
      // Keep the routine item's accessory pick rather than resetting it to the catalog one.
      const step = currentStep?.exerciseId === exercise.id ? currentStep : null;
      await fetch('/api/daemon/mock/arm-positions', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
          accessory: resolveAccessory(exercise.accessory, step?.accessory),
          height_left: exercise.recommendedHeight,
          height_right: exercise.recommendedHeight,
          rot_left: exercise.recommendedRotation,
          rot_right: exercise.recommendedRotation,
          angle_left: exercise.recommendedAngle,
          angle_right: exercise.recommendedAngle,
        }),
      });
    },
    [currentStep]
  );

  // User, Theme, Accent, Units, & Partner Actions
  const switchUser = useCallback(
    async (userId: string) => {
      // The change shown as the switch starts: the suggested weight is dropped if the routine moves on (a step,
      // exercise or workout change), another switch starts or another lifter is active by the time it is ready.
      const seq = workoutStartSeqRef.current;
      const switchSeq = ++userSwitchSeqRef.current;
      // An owed suggested weight of the lifter switched from is dropped, even before the server confirms the switch.
      owedStepLoadsRef.current = withoutOtherLiftersLoads(owedStepLoadsRef.current, userId);
      sendWs({ type: 'set_active_user', userId });
      await refreshUserHistory(userId);
      const target = users.find((u) => u.id === userId);
      if (target && activeExercise) {
        const prsResp = await fetch(`/api/prs/${encodeURIComponent(userId)}`);
        if (prsResp.ok) {
          const prs = (await prsResp.json()) as PersonalRecord[];
          const matchedPr = prs.find((p) => p.exerciseId === activeExercise.id);
          if (matchedPr) {
            const suggested = Math.max(5, Math.min(200, Math.round((matchedPr.maxWeightLb * 0.85) / 5) * 5));
            // Owed (sent once the weight is off) rather than lost if the weight may be on or the daemon refuses it.
            if (
              workoutStartSeqRef.current === seq &&
              userSwitchSeqRef.current === switchSeq &&
              activeUserIdRef.current === userId
            ) {
              sendOwnLoad(seq, userId, setWeightMessage(suggested, telemetry.profile_mode, telemetry.modifier_pct, true));
            }
          }
        }
      }
    },
    [sendWs, refreshUserHistory, users, activeExercise, sendOwnLoad, telemetry.profile_mode, telemetry.modifier_pct]
  );

  const updateUserPreferences = useCallback(
    async (userId: string, updates: Partial<Pick<UserProfile, 'themeMode' | 'accentColor' | 'avatarColor' | 'weightUnit' | 'preferredMusicProvider' | 'name'>>) => {
      const resp = await fetch(`/api/users/${encodeURIComponent(userId)}`, {
        method: 'PATCH',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify(updates),
      });
      if (resp.ok) {
        const updated = (await resp.json()) as UserProfile;
        setUsers((prev) => prev.map((u) => (u.id === updated.id ? updated : u)));
      }
    },
    []
  );

  const createUser = useCallback(
    async (name: string, accentColor: string, weightUnit: WeightUnit = 'LB') => {
      const resp = await fetch('/api/users', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
          name,
          accentColor,
          avatarColor: accentColor,
          themeMode: activeUser?.themeMode ?? 'dark',
          weightUnit,
        }),
      });
      if (resp.ok) {
        const created = (await resp.json()) as UserProfile;
        setUsers((prev) => [...prev, created]);
        await switchUser(created.id);
      }
    },
    [activeUser?.themeMode, switchUser]
  );

  const togglePartnerMode = useCallback(
    (enabled: boolean, partnerIds?: string[]) => {
      const ids =
        partnerIds ??
        (users.length >= 2 ? [users[0].id, users[1].id] : users.map((u) => u.id));
      sendWs({ type: 'set_partner_mode', enabled, partnerUserIds: ids });
    },
    [sendWs, users]
  );

  // Workout Routine & Logging
  const selectFreeExercise = useCallback(
    (exercise: Exercise) => {
      if (transitionHeld()) return;
      if (stepChangeHeld()) return;
      workoutStartSeqRef.current += 1;
      setActiveTemplateName(null);
      setRoutineSteps([]);
      setCurrentStepIdx(0);
      setSelectedExerciseId(exercise.id);
      const loads = [setAccessoryMessage(exercise.accessory, true)];
      const pr = personalRecords.find((p) => p.exerciseId === exercise.id);
      if (pr) {
        const suggested = Math.max(5, Math.min(200, Math.round((pr.maxWeightLb * 0.85) / 5) * 5));
        loads.push(setWeightMessage(suggested, 'standard', 0, true));
      }
      sendStepLoads(workoutStartSeqRef.current, loads);
    },
    [personalRecords, sendStepLoads, stepChangeHeld, transitionHeld]
  );

  const startWorkoutTemplate = useCallback(
    async (
      template: Pick<WorkoutTemplate, 'id' | 'name' | 'blocks'> & { userId?: string }
    ): Promise<WorkoutStartOutcome> => {
      const targetUserId = template.userId || activeUser?.id;
      if (!targetUserId) return 'failed';
      // One start or finish at a time, and a workout switch waits for the weight off like Next/Prev: nothing
      // changes (no new session, steps, reps reset or cleared queue) and the lift in hand keeps its load.
      if (transitionHeld()) return 'in_flight';
      if (stepChangeHeld()) return 'held';

      // Nothing changes on screen and the seq isn't bumped until the server accepts the start: the step shown
      // stays current meanwhile (its owed loads and refusals stay its own), and a refused start puts nothing back.
      setTransition('start');
      let resp: TransitionReply;
      // This request's own token: the server keeps it with the session the start makes.
      const startToken = newStartToken();
      try {
        // Bounded: one with no answer in time (a hung request included) is a failed start, unless the server says
        // it started it after all (the session active is the one this request made: it carries this start's token,
        // and it is the lifter's, unfinished and of this template); then it is applied as accepted.
        resp = await requestTransition('/api/sessions', {
          method: 'POST',
          headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify({ userId: targetUserId, templateId: template.id, startToken }),
        });
        if (resp.status === 0) {
          resp = await reconcileUnansweredTransition('start', sessionState.activeSessionId ?? null, {
            userId: targetUserId,
            templateId: template.id,
            startToken,
          });
        }
      } finally {
        setTransition(null);
      }
      const body = resp.body;
      if (!resp.ok) {
        // Not started (the kiosk refuses while the weight may be on, or no answer): tell the lifter why.
        showMotorNotice(startFailedNotice(resp.status, body));
        return 'failed';
      }

      const startSeq = ++workoutStartSeqRef.current;
      const steps = flattenTemplateBlocks(template.blocks);
      // Only a start that went ahead clears a phone-queued workout: the kiosk applies the clear at once, so one
      // sent before a start it refuses would drop the queued workout it keeps queued.
      sendWs({ type: 'clear_queued_workout' });
      const session = body as WorkoutSession | null;
      if (session?.id) setSessionState((prev) => ({ ...prev, activeSessionId: session.id }));
      setActiveTemplateName(template.name);
      setRoutineSteps(steps);
      setCurrentStepIdx(0);
      if (steps[0]) {
        setSelectedExerciseId(steps[0].exerciseId);
        const startLoads: Record<string, unknown>[] = [];
        const ex = exercises.find((e) => e.id === steps[0].exerciseId);
        if (ex) startLoads.push(setAccessoryMessage(resolveAccessory(ex.accessory, steps[0].accessory), true));
        startLoads.push(setWeightMessage(steps[0].targetWeightLb, steps[0].mode, steps[0].modifierPct, true));
        // The weight may have come on during the await above: then the loads are owed (sent once it is off) and
        // the board's rep counter is left alone, as the kiosk resets reps only for a start it applied.
        if (sendStepLoads(startSeq, startLoads)) sendWs({ type: 'reset_reps' });
        resetSetReps();
      }
      return 'started';
    },
    [
      activeUser?.id,
      exercises,
      sessionState.activeSessionId,
      sendWs,
      sendStepLoads,
      resetSetReps,
      setTransition,
      showMotorNotice,
      stepChangeHeld,
      transitionHeld,
    ]
  );

  const logCompletedSet = useCallback(
    async (
      repsOverride?: number,
      rpe?: number | null,
      /** From the "No reps counted" prompt: the set that opened it; only logged while it is current. */
      expected?: { generation: number; workoutSeq: number }
    ): Promise<LogSetResult> => {
      if (!activeUser || !activeExercise) return 'not_logged';
      // The set this log is for: the prompt's, or the current one now (taken before any await, and in
      // the same tick as completeSet's single-flight key). If it ends while a request runs (another
      // client logs it, a routine starts, the exercise changes), this log applies nothing.
      const isSameSet = setLogGuard(setRepTrackerRef.current, workoutStartSeqRef, expected);
      // The count this log takes: cleared once it's stored unless the tracker was reset meanwhile.
      const isSameCount = repCountGuard(setRepTrackerRef.current, expected);
      // A workout start or finish is out: wait for it (a tap's or the release's auto-log's counted reps stay as
      // they are meanwhile). If it failed, the step shown is still current and its set is logged as usual; if it
      // went ahead, the set isn't logged against the new workout and the lifter is told.
      if (transitionInFlightRef.current) {
        // A second log of a set whose own log is in flight (its last set's finish included) logs nothing, as below.
        if (logsInFlightRef.current.has(`${workoutStartSeqRef.current}:${activeUser.id}:${currentStepIdx}`)) {
          return 'not_logged';
        }
        const seqBefore = workoutStartSeqRef.current;
        await transitionSettled();
        if (logAfterTransition(seqBefore, workoutStartSeqRef.current) === 'workout_changed') {
          showMotorNotice(SET_NOT_LOGGED_WORKOUT_CHANGED);
          return 'not_logged';
        }
        // The set itself ended meanwhile (another client logged it): this log applies nothing.
        if (!isSameSet()) return 'set_changed';
      }
      // The routine this set belongs to: if another starts (or this one moves on) while the set is
      // logged, its result mustn't advance or set the attachment and weight over the newer one.
      const routineSeq = workoutStartSeqRef.current;
      if (routineSteps.length > 0 && loggedOnHeldStep(heldLoggedRef.current, routineSeq, activeUser.id)) {
        // This lifter's set on this step is already logged and waits for the weight off to advance: never log
        // it again (whoever else logged there since, e.g. A, then a Work-In partner B, then A again).
        showMotorNotice(currentStepIdx + 1 < routineSteps.length ? SET_LOGGED_STEP_HELD : SET_LOGGED_FINISH_HELD);
        return 'not_logged';
      }

      // One log of a set at a time: a double tap, or a tap racing the release's auto-log, while this lifter's
      // log of this step is still in flight would POST the same set twice.
      const logKey = `${routineSeq}:${activeUser.id}:${currentStepIdx}`;
      if (logsInFlightRef.current.has(logKey)) return 'not_logged';
      logsInFlightRef.current.add(logKey);
      try {
        // The held set count, not telemetry.rep_count: the V1 board zeroes that when the weight turns off.
        const countedReps = setRepTrackerRef.current.setReps;
        const decision = decideRepsToLog(repsOverride, countedReps, currentStep?.targetReps);
        if (decision.kind === 'confirm') {
          // Nothing counted and no explicit count: never log a guessed rep count; ask instead.
          // The prompt is a modal <dialog> that makes WEIGHT OFF unreachable, and the weight can
          // still be on here (no rep counted yet, or a set already logged with the weight on). This
          // client never turns the weight off for a log: while it may be on, nothing is logged and
          // the lifter is told to log once it is off.
          if (weightMayBeOnNow()) {
            showMotorNotice(NO_REPS_WEIGHT_ON);
            return 'not_logged';
          }
          repConfirmOpenRef.current = true;
          setRepConfirm({
            suggestedReps: decision.suggestedReps,
            rpe: rpe ?? null,
            setKey,
            sessionId: sessionState.activeSessionId ?? null,
            generation: setRepTrackerRef.current.generation,
            workoutSeq: workoutStartSeqRef.current,
          });
          return 'needs_reps';
        }
        const repsCompleted = decision.reps;
        let sessionId = sessionState.activeSessionId;

        if (!sessionId) {
          const sResp = await fetch('/api/sessions', {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ userId: activeUser.id }),
          });
          if (sResp.ok) {
            const sess = (await sResp.json()) as WorkoutSession;
            // The set ended while the session was created (another client logged it, a routine
            // started): log nothing, and don't put this Free Lift session over the newer workout's on
            // this client. The server's session_state broadcast stays the source of truth.
            if (!isSameSet()) {
              return 'set_changed';
            }
            sessionId = sess.id;
            setSessionState((prev) => ({ ...prev, activeSessionId: sess.id }));
          }
        }
        if (!sessionId) return 'not_logged';
        // Once more right before the write (after any Free Lift session request): narrows the window in
        // which the set can be logged elsewhere. Closing it fully needs the server to reject a duplicate.
        if (!isSameSet()) {
          return 'set_changed';
        }

        const resp = await fetch(`/api/sessions/${encodeURIComponent(sessionId)}/sets`, {
          method: 'POST',
          headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify({
            userId: activeUser.id,
            exerciseId: activeExercise.id,
            setNumber: currentStep?.setNumber ?? 1,
            mode: telemetry.profile_mode,
            modifierPct: telemetry.modifier_pct,
            weightLb: telemetry.target_weight_lb,
            repsCompleted,
            rpe: rpe ?? null,
            restSeconds: currentStep?.restSeconds ?? 60,
          }),
        });

        if (!resp.ok) return 'not_logged';
        // Logged (counted, entered or auto-logged): the next set starts at 0, unless it already did (the server's
        // set_logged broadcast came first, or the step, exercise or lifter changed): the count is then the next set's.
        resetRepsIfSameSet(isSameCount, resetSetReps);
        // The set is stored: a body that can't be read must not report it as not logged (that invites
        // a duplicate retry). It is then treated as no PR and a possible partner rotation.
        const result = loggedSetOutcome(await resp.json().catch(() => null));

        if (result.newPr) {
          soundEngine.playPersonalRecord(activeProviderId, activeUser.id);
          setLastPrBanner(`NEW PR! ${activeExercise.name}`);
          setTimeout(() => setLastPrBanner(null), 5000);
          const prIdx = sessionPrsRef.current.findIndex(
            (p) => p.exerciseId === activeExercise.id
          );
          const est1Rm =
            repsCompleted <= 1
              ? telemetry.target_weight_lb
              : Math.round(telemetry.target_weight_lb * (1 + repsCompleted / 30) * 10) / 10;
          const prHit: SessionPrHit = {
            exerciseId: activeExercise.id,
            exerciseName: activeExercise.name,
            oneRepMaxEstLb: est1Rm,
            maxWeightLb: telemetry.target_weight_lb,
          };
          if (prIdx >= 0) {
            sessionPrsRef.current[prIdx] = prHit;
          } else {
            sessionPrsRef.current.push(prHit);
          }
        } else {
          soundEngine.playSetComplete(activeProviderId, activeUser.id);
        }

        // Advance routine step if running a structured workout, unless another workout took over
        // while the set was logged (here, or the shared session replaced by another client).
        if (
          routineSteps.length > 0 &&
          isRoutineStillCurrent(routineSeq, workoutStartSeqRef.current, sessionId, sharedSessionIdRef.current)
        ) {
          const nextIdx = currentStepIdx + 1;
          // A start or Finish went out while this set was being logged: the step stays for it to move on (or not).
          const transition = transitionInFlightRef.current;
          if (transition || weightMayBeOnNow()) {
            // The weight is on (or the motor link lost): stay on the logged step, the last one too (finishing
            // leaves the routine). This client never turns the weight off for a change; the lifter does, then
            // taps Next or Finish Workout.
            heldLoggedRef.current = withLoggedOnHeldStep(heldLoggedRef.current, routineSeq, activeUser.id);
            if (transition) showMotorNotice(transitionPendingNotice(transition));
            else showMotorNotice(nextIdx < routineSteps.length ? SET_LOGGED_STEP_HELD : SET_LOGGED_FINISH_HELD);
            // The outcome is applied (the held mark now refuses a second log here): free the set before the
            // history refresh, which has no timeout.
            logsInFlightRef.current.delete(logKey);
            await refreshUserHistory(activeUser.id).catch(() => undefined);
            return 'logged';
          }
          if (nextIdx < routineSteps.length) {
            const stepSeq = ++workoutStartSeqRef.current;
            setCurrentStepIdx(nextIdx);
            const nextStep = routineSteps[nextIdx];
            setSelectedExerciseId(nextStep.exerciseId);
            // On a partner rotation nothing is sent, as on main: resistance may already be back on for
            // the next lifter, and telemetry can't show that in time. Changing the attachment safely
            // there needs the web-runtime gate (follow-up). The server already set the weight. Also
            // when the response body was unreadable: a rotation can't be ruled out then.
            if (!result.partnerRotation) {
              const ex = exercises.find((e) => e.id === nextStep.exerciseId);
              const loads: Record<string, unknown>[] = [];
              if (ex) loads.push(setAccessoryMessage(resolveAccessory(ex.accessory, nextStep.accessory), true));
              loads.push(setWeightMessage(nextStep.targetWeightLb, nextStep.mode, nextStep.modifierPct, true));
              sendStepLoads(stepSeq, loads);
            }
          } else {
            // Workout finished (the last frame read the weight off, above): complete the session and show
            // the Post-Workout Summary. A finish like Finish Workout's: one at a time, nothing changes and the
            // seq isn't bumped until the server accepts it.
            sendWs({ type: 'skip_rest_timer' });
            setTransition('finish');
            let completeResp: TransitionReply;
            try {
              // A request that fails outright or gets no answer in time counts as a failed finish too: the set
              // is already saved.
              completeResp = await requestTransition(
                `/api/sessions/${encodeURIComponent(sessionId)}/complete`,
                { method: 'POST' }
              );
              // Unless the server says it finished it after all (that session itself completed).
              if (completeResp.status === 0) completeResp = await reconcileUnansweredTransition('finish', sessionId);
            } finally {
              setTransition(null);
            }
            const completeBody = completeResp.body;
            if (!completeResp.ok) {
              // Not finished (the kiosk refuses while the weight may be on): the last step stays shown, and the
              // lifter is told why. The set just saved counts as logged there for this lifter: a second tap
              // would log it again (the lifter taps Finish Workout instead).
              heldLoggedRef.current = withLoggedOnHeldStep(heldLoggedRef.current, routineSeq, activeUser.id);
              showMotorNotice(finishFailedNotice(completeResp.status, completeBody));
            } else {
              const sessionPrs = [...sessionPrsRef.current];
              sessionPrsRef.current = [];
              // Back to a free lift: drop the last routine item's pick for the exercise's own attachment. Not on
              // a partner rotation, as on main: the next lifter may already have resistance back on.
              if (routineSeq === workoutStartSeqRef.current) {
                const finishSeq = ++workoutStartSeqRef.current;
                if (activeExercise && !result.partnerRotation) {
                  // Owed instead if the weight came on during /complete.
                  sendStepLoads(finishSeq, [setAccessoryMessage(activeExercise.accessory, true)]);
                }
                setActiveTemplateName(null);
                setRoutineSteps([]);
                setCurrentStepIdx(0);
              }
              if (completeBody) {
                setLastCompletedWorkoutSummary(buildWorkoutSummary(completeBody as WorkoutSession, sessionPrs));
              }
            }
          }
        }

        // The outcome is applied (reps reset, the step advanced or held, the finish settled): free the set
        // before the history refresh, which has no timeout. In Free Lift the next set has the same key (the
        // seq and step don't change), so holding it here would refuse that set's log until the refresh ends.
        logsInFlightRef.current.delete(logKey);
        // The set is stored: a failure from here on must not report it as not logged.
        await refreshUserHistory(activeUser.id).catch(() => undefined);
        return 'logged';
      } finally {
        // However the log ends early (refused, failed, the set changed, an error).
        logsInFlightRef.current.delete(logKey);
      }
    },
    [
      activeUser,
      activeExercise,
      sessionState.activeSessionId,
      telemetry.profile_mode,
      telemetry.modifier_pct,
      telemetry.target_weight_lb,
      currentStep,
      activeProviderId,
      routineSteps,
      currentStepIdx,
      exercises,
      sendWs,
      sendStepLoads,
      refreshUserHistory,
      resetSetReps,
      setKey,
      setTransition,
      showMotorNotice,
      transitionSettled,
      weightMayBeOnNow,
    ]
  );

  // Every "complete set" except the prompt's confirmation (the Log Set buttons, voice and coach
  // actions, the routine auto-log) goes through one single-flight slot per set: a second request for
  // a set that is still being logged (a double tap, Send then Enter, a tap during the auto-log) gets
  // that log's result instead of posting the set again, since the held count is only reset once the
  // POST returns. Keyed like the log's guard (set, generation, workout sequence when asked): once
  // the first log reset the count, a request for the next set logs that set, even while the first
  // log is still finishing.
  const completeSetInFlightRef = useRef<InFlightSlot<LogSetResult>['current']>(null);
  const logSetOnce = useCallback(
    (log: () => Promise<LogSetResult>) =>
      singleFlight(
        completeSetInFlightRef,
        setLogKey(setKey, setRepTrackerRef.current.generation, workoutStartSeqRef.current),
        log
      ),
    [setKey]
  );
  /** Log the current set (`rpe` from the companion), or open the rep prompt when nothing was counted. */
  const completeSet = useCallback(
    (rpe?: number | null) => logSetOnce(() => logCompletedSet(undefined, rpe)),
    [logSetOnce, logCompletedSet]
  );

  /**
   * "No reps counted" prompt: log the entered count (with any RPE from the original tap), only for
   * the set that opened the prompt. Another client may have changed the user or exercise meanwhile.
   */
  const confirmRepCount = useCallback(
    async (reps: number): Promise<LogSetResult> => {
      const request = repConfirm;
      // Only for the prompt still open: one dismissed meanwhile (the weight may have come on, or another tap
      // already answered it) or replaced by another logs nothing, even from a click on a render not yet updated.
      const stillOpen = repConfirmOpenRef.current && request !== null && repConfirmShownRef.current === request;
      repConfirmOpenRef.current = false;
      setRepConfirm(null);
      if (!request || !stillOpen) return 'not_logged';
      // The generation comes from the tracker, not React state: a matching `set_logged` broadcast
      // resets it synchronously, before the closed prompt is rendered, so this can't log the set twice.
      const generation = setRepTrackerRef.current.generation;
      if (!isRepConfirmForSet(request, setKey, sessionState.activeSessionId, generation)) {
        return 'set_changed';
      }
      // The weight may have come on since the prompt opened (a frame closing it may not have rendered yet): a
      // count entered in it is not logged, as the kiosk does.
      if (weightMayBeOnNow()) {
        showMotorNotice(NO_REPS_WEIGHT_ON);
        return 'not_logged';
      }
      return logCompletedSet(reps, request.rpe, request);
    },
    [repConfirm, setKey, sessionState.activeSessionId, logCompletedSet, showMotorNotice, weightMayBeOnNow]
  );
  const cancelRepConfirm = useCallback(() => {
    repConfirmOpenRef.current = false;
    setRepConfirm(null);
  }, []);

  const finishActiveWorkout = useCallback(async () => {
    // One start or finish at a time. Finishing leaves the routine (and its attachment), so it waits for the
    // weight off like Next/Prev: this client never turns the weight off for it.
    if (transitionHeld()) return;
    if (stepChangeHeld()) return;
    // Nothing changes and the seq isn't bumped until /complete succeeds: the step shown keeps its held logs and
    // owed loads meanwhile, and a failed finish puts nothing back.
    const shownSeq = workoutStartSeqRef.current;
    const sessionId = sessionState.activeSessionId;
    const wasInRoutine = routineSteps.length > 0;
    sendWs({ type: 'skip_rest_timer' });
    let completed: WorkoutSession | null = null;
    if (sessionId) {
      setTransition('finish');
      let resp: TransitionReply;
      try {
        // A request that fails outright or gets no answer in time (a hung one included) is a failed finish too.
        resp = await requestTransition(`/api/sessions/${encodeURIComponent(sessionId)}/complete`, {
          method: 'POST',
        });
        // Unless the server says it finished it after all (that session itself completed).
        if (resp.status === 0) resp = await reconcileUnansweredTransition('finish', sessionId);
      } finally {
        setTransition(null);
      }
      const body = resp.body;
      if (!resp.ok) {
        // Not finished (the kiosk refuses while the weight may be on): the workout stays, and the lifter is told why.
        showMotorNotice(finishFailedNotice(resp.status, body));
        return;
      }
      completed = body as WorkoutSession | null;
    }
    const sessionPrs = [...sessionPrsRef.current];
    sessionPrsRef.current = [];
    // Back to a free lift, as on natural completion: drop the routine item's pick for the exercise's own
    // attachment. A free-lift session keeps whatever attachment the lifter chose.
    if (shownSeq === workoutStartSeqRef.current) {
      const finishSeq = ++workoutStartSeqRef.current;
      if (wasInRoutine && activeExercise) {
        // Owed instead if the weight came on during /complete.
        sendStepLoads(finishSeq, [setAccessoryMessage(activeExercise.accessory, true)]);
      }
      setActiveTemplateName(null);
      setRoutineSteps([]);
      setCurrentStepIdx(0);
      resetSetReps();
    }
    if (completed) setLastCompletedWorkoutSummary(buildWorkoutSummary(completed, sessionPrs));
    if (activeUser) {
      await refreshUserHistory(activeUser.id);
    }
  }, [
    sessionState.activeSessionId,
    routineSteps,
    activeUser,
    activeExercise,
    sendWs,
    sendStepLoads,
    refreshUserHistory,
    resetSetReps,
    setTransition,
    showMotorNotice,
    stepChangeHeld,
    transitionHeld,
  ]);

  /** Reset the board's rep counter and start the current set's count at 0. */
  const resetReps = useCallback(() => {
    sendWs({ type: 'reset_reps' });
    resetSetReps();
  }, [sendWs, resetSetReps]);

  // Music Controls
  const handleMusicResponse = useCallback(async (resp: Response): Promise<boolean> => {
    if (resp.ok) {
      setMusicError(null);
      setMusicState(await resp.json());
      return true;
    }
    let message = `Music playback failed (${resp.status})`;
    try {
      const errJson = (await resp.json()) as { error?: string };
      if (errJson?.error) message = errJson.error;
    } catch {
      // ignore non-JSON error
    }
    setMusicError(message);
    return false;
  }, []);

  const toggleMusicPlay = useCallback(async () => {
    if (!activeUser) return;
    void spotifyPlayerRef.current?.activateElement?.().catch(() => {});
    const action = musicState.isPlaying ? 'pause' : 'play';
    const resp = await fetch(
      `/api/music/${encodeURIComponent(activeProviderId)}/${action}`,
      {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
          userId: activeUser.id,
          ...(action === 'play' && webPlayerDeviceId
            ? { fallbackDeviceId: webPlayerDeviceId }
            : {}),
        }),
      }
    );
    await handleMusicResponse(resp);
  }, [activeUser, activeProviderId, musicState.isPlaying, webPlayerDeviceId, handleMusicResponse]);

  const nextTrack = useCallback(async () => {
    if (!activeUser) return;
    void spotifyPlayerRef.current?.activateElement?.().catch(() => {});
    const resp = await fetch(`/api/music/${encodeURIComponent(activeProviderId)}/next`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ userId: activeUser.id }),
    });
    await handleMusicResponse(resp);
  }, [activeUser, activeProviderId, handleMusicResponse]);

  const previousTrack = useCallback(async () => {
    if (!activeUser) return;
    void spotifyPlayerRef.current?.activateElement?.().catch(() => {});
    const resp = await fetch(
      `/api/music/${encodeURIComponent(activeProviderId)}/previous`,
      {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ userId: activeUser.id }),
      }
    );
    await handleMusicResponse(resp);
  }, [activeUser, activeProviderId, handleMusicResponse]);

  const setMusicVolume = useCallback(
    async (volumePct: number) => {
      if (!activeUser) return;
      const resp = await fetch(
        `/api/music/${encodeURIComponent(activeProviderId)}/volume`,
        {
          method: 'POST',
          headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify({ userId: activeUser.id, volumePct }),
        }
      );
      await handleMusicResponse(resp);
    },
    [activeUser, activeProviderId, handleMusicResponse]
  );

  const playPlaylist = useCallback(
    async (contextUri: string) => {
      if (!activeUser) return;
      void spotifyPlayerRef.current?.activateElement?.().catch(() => {});
      const resp = await fetch(
        `/api/music/${encodeURIComponent(activeProviderId)}/play`,
        {
          method: 'POST',
          headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify({
            userId: activeUser.id,
            contextUri,
            ...(webPlayerDeviceId ? { fallbackDeviceId: webPlayerDeviceId } : {}),
          }),
        }
      );
      await handleMusicResponse(resp);
    },
    [activeUser, activeProviderId, webPlayerDeviceId, handleMusicResponse]
  );

  const fetchPlaylistTracks = useCallback(
    async (playlistId: string): Promise<MusicTrack[]> => {
      if (!activeUser) return [];
      const resp = await fetch(
        `/api/music/${encodeURIComponent(activeProviderId)}/playlists/${encodeURIComponent(
          playlistId
        )}/tracks?userId=${encodeURIComponent(activeUser.id)}`
      );
      if (!resp.ok) {
        let message = `Unable to load playlist tracks (${resp.status})`;
        try {
          const errJson = (await resp.json()) as { error?: string };
          if (errJson?.error) message = errJson.error;
        } catch {
          // ignore
        }
        setMusicError(message);
        return [];
      }
      return (await resp.json()) as MusicTrack[];
    },
    [activeUser, activeProviderId]
  );

  const transferMusicDevice = useCallback(
    async (deviceId: string) => {
      if (!activeUser) return;
      const resp = await fetch(
        `/api/music/${encodeURIComponent(activeProviderId)}/transfer`,
        {
          method: 'POST',
          headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify({ userId: activeUser.id, deviceId }),
        }
      );
      if (await handleMusicResponse(resp)) {
        await refreshMusic(activeUser.id, activeProviderId);
      }
    },
    [activeUser, activeProviderId, refreshMusic, handleMusicResponse]
  );

  const stepRoutine = useCallback(
    (delta: number) => {
      if (routineSteps.length > 0) {
        const nextIdx = Math.max(0, Math.min(routineSteps.length - 1, currentStepIdx + delta));
        // A press at either end changes nothing.
        if (nextIdx === currentStepIdx) return;
        if (transitionHeld()) return;
        if (stepChangeHeld()) return;
        workoutStartSeqRef.current += 1;
        setCurrentStepIdx(nextIdx);
        const step = routineSteps[nextIdx];
        setSelectedExerciseId(step.exerciseId);
        const ex = exercises.find((e) => e.id === step.exerciseId);
        const loads: Record<string, unknown>[] = [];
        if (ex) loads.push(setAccessoryMessage(resolveAccessory(ex.accessory, step.accessory), true));
        loads.push(setWeightMessage(step.targetWeightLb, step.mode, step.modifierPct, true));
        sendStepLoads(workoutStartSeqRef.current, loads);
        return;
      }
      // Also works when the selected exercise is gone: it then picks one from the library.
      const nextEx = nextFreeLiftExercise(exercises, activeExercise?.id ?? null, delta);
      if (nextEx) {
        if (transitionHeld()) return;
        if (stepChangeHeld()) return;
        workoutStartSeqRef.current += 1;
        setSelectedExerciseId(nextEx.id);
        sendStepLoads(workoutStartSeqRef.current, [setAccessoryMessage(nextEx.accessory, true)]);
      }
    },
    [routineSteps, currentStepIdx, exercises, activeExercise, sendStepLoads, stepChangeHeld, transitionHeld]
  );

  const toggleSoundMuted = useCallback(() => {
    const next = !soundMuted;
    soundEngine.setMuted(next);
    setSoundMuted(next);
  }, [soundMuted]);

  const setShowDemoPip = useCallback(
    (enabled: boolean) => {
      if (!activeUser?.id) return;
      const uid = activeUser.id;
      setDemoPipMap((prev) => ({ ...prev, [uid]: enabled }));
      void fetch(`/api/users/${encodeURIComponent(uid)}/demo-pip`, {
        method: 'PATCH',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ enabled }),
      }).catch(() => {});
    },
    [activeUser?.id]
  );

  const deleteUser = useCallback(
    async (userId: string): Promise<{ ok: boolean; error?: string }> => {
      const resp = await fetch(`/api/users/${encodeURIComponent(userId)}`, {
        method: 'DELETE',
      });
      if (!resp.ok) {
        const err = (await resp.json().catch(() => ({}))) as { error?: string };
        return { ok: false, error: err.error || 'Failed to delete user' };
      }
      await refreshBootstrap();
      return { ok: true };
    },
    [refreshBootstrap]
  );

  const switchMusicProvider = useCallback(
    async (providerId: string) => {
      if (!activeUser) return;
      await fetch(`/api/users/${activeUser.id}`, {
        method: 'PATCH',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ preferredMusicProvider: providerId }),
      });
      setUsers((prev) =>
        prev.map((u) => (u.id === activeUser.id ? { ...u, preferredMusicProvider: providerId } : u))
      );
      await refreshMusic(activeUser.id, providerId);
    },
    [activeUser, refreshMusic]
  );

  useEffect(() => {
    autoLogCallbackRef.current = (setReps: number) => {
      if (!activeTemplateName || !currentStep) return;
      const reps = autoLogReps(setReps, currentStep.targetReps);
      if (reps != null) void logSetOnce(() => logCompletedSet(reps));
    };
  }, [activeTemplateName, currentStep, logSetOnce, logCompletedSet]);

  // Spotify Web Playback SDK (opt-in) — registers this browser as "Swonal Web Player"
  // when enabled. librespot ("Tonal Gym") remains the default without loading third-party DRM.
  useEffect(() => {
    if (
      typeof window === 'undefined' ||
      !webPlayerEnabled ||
      activeProviderId !== 'spotify' ||
      !musicState.isConnected ||
      !activeUser?.id
    ) {
      setWebPlayerReady(false);
      setWebPlayerDeviceId(null);
      return;
    }

    let cancelled = false;
    let player: SpotifySdkPlayer | null = null;
    const userId = activeUser.id;

    const initPlayer = () => {
      if (cancelled || !window.Spotify) return;
      player = new window.Spotify.Player({
        name: 'Swonal Web Player',
        getOAuthToken: (cb) => {
          void fetch(`/api/spotify/token?userId=${encodeURIComponent(userId)}`)
            .then((r) => (r.ok ? r.json() : null))
            .then((data: { accessToken?: string } | null) => {
              if (data?.accessToken) cb(data.accessToken);
            })
            .catch(() => {});
        },
        volume: 0.72,
      });
      spotifyPlayerRef.current = player;

      player.addListener('ready', (payload) => {
        if (cancelled) return;
        const { device_id } = (payload as { device_id?: string }) ?? {};
        setWebPlayerReady(true);
        if (device_id) setWebPlayerDeviceId(device_id);
        void refreshMusic(userId, 'spotify');
      });

      player.addListener('not_ready', () => {
        if (!cancelled) setWebPlayerReady(false);
      });

      player.addListener('player_state_changed', (payload) => {
        if (cancelled || !payload) return;
        const state = payload as {
          paused?: boolean;
          position?: number;
          duration?: number;
          track_window?: {
            current_track?: {
              name?: string;
              artists?: Array<{ name: string }>;
              album?: { name?: string; images?: Array<{ url: string }> };
            };
          };
        };
        const track = state.track_window?.current_track;
        if (!track?.name) return;
        setMusicState((prev) => ({
          ...prev,
          isConnected: true,
          isPlaying: !state.paused,
          trackName: track.name || prev.trackName,
          artistName: (track.artists ?? []).map((a) => a.name).join(', ') || prev.artistName,
          albumName: track.album?.name ?? prev.albumName,
          artworkUrl: track.album?.images?.[0]?.url ?? prev.artworkUrl,
          progressMs: state.position ?? prev.progressMs,
          durationMs: state.duration ?? prev.durationMs,
        }));
      });

      const handleSdkError = (payload: unknown) => {
        if (cancelled) return;
        const msg = (payload as { message?: string })?.message;
        if (msg) setMusicError(`Web Player: ${msg}`);
      };
      player.addListener('initialization_error', handleSdkError);
      player.addListener('authentication_error', (payload) => {
        if (cancelled) return;
        setWebPlayerReady(false);
        setWebPlayerEnabled(false);
        const msg = (payload as { message?: string })?.message || 'Authentication failed';
        setMusicError(
          `Web Player: ${msg}. Your browser is likely blocking Spotify DRM or third-party requests (sdk.scdn.co / dealer.g2.spotify.com) — disable tracking protection & enable DRM for this site, or use Tonal Speakers / the Spotify app.`
        );
      });
      player.addListener('account_error', handleSdkError);
      player.addListener('playback_error', handleSdkError);

      void player.connect();
    };

    if (window.Spotify) {
      initPlayer();
    } else {
      window.onSpotifyWebPlaybackSDKReady = initPlayer;
      if (!document.getElementById('spotify-web-playback-sdk')) {
        const script = document.createElement('script');
        script.id = 'spotify-web-playback-sdk';
        script.src = 'https://sdk.scdn.co/spotify-player.js';
        script.async = true;
        document.body.appendChild(script);
      }
    }

    return () => {
      cancelled = true;
      if (player) {
        player.disconnect();
      }
      if (spotifyPlayerRef.current === player) {
        spotifyPlayerRef.current = null;
      }
    };
  }, [webPlayerEnabled, activeProviderId, musicState.isConnected, activeUser?.id, refreshMusic]);

  return {
    users,
    activeUser,
    activeUnit,
    activeProviderId,
    exercises,
    templates,
    personalRecords,
    sessions,
    sessionState,
    telemetry,
    daemonConnected,
    wsConnected,
    safetyEvent,
    clearSafetyEvent: () => setSafetyEvent(null),
    lastPrBanner,
    motorNotice,
    soundMuted,
    toggleSoundMuted,
    showDemoPip,
    setShowDemoPip,
    activeExercise,
    missingExerciseId,
    activeExercisePr,
    overloadSuggestion,
    vbtMetrics,
    symmetryMetrics,
    activeTemplateName,
    routineSteps,
    currentStep,
    currentStepIdx,
    restSecondsRemaining,
    musicProviders,
    musicConfigured:
      musicProviders.some((p) => p.configured) || Boolean(musicState.isConnected),
    musicState,
    musicError,
    clearMusicError: () => setMusicError(null),
    webPlayerEnabled,
    setWebPlayerEnabled,
    webPlayerReady,
    webPlayerDeviceId,
    playlists,
    favoritePlaylistIds,
    devices,
    sendWs,
    setWeight,
    setTargetWeight: setWeight,
    toggleWeight,
    setWeightEnabled,
    setWeightMode,
    setAccessory,
    activeAccessory,
    alignMockArmsToExercise,
    switchUser,
    updateUserPreferences,
    createUser,
    deleteUser,
    togglePartnerMode,
    selectFreeExercise,
    selectExercise: selectFreeExercise,
    startWorkoutTemplate,
    stepRoutine,
    logCompletedSet,
    completeSet,
    setRepCount,
    resetReps,
    repConfirm,
    confirmRepCount,
    cancelRepConfirm,
    finishActiveWorkout,
    transitionPending,
    lastCompletedWorkoutSummary,
    dismissWorkoutSummary: () => setLastCompletedWorkoutSummary(null),
    skipRestTimer: () => sendWs({ type: 'skip_rest_timer' }),
    skipRest: () => sendWs({ type: 'skip_rest_timer' }),
    extendRestTimer: (sec = 15) =>
      sendWs({ type: 'start_rest_timer', seconds: restSecondsRemaining + sec }),
    toggleMusicPlay,
    nextTrack,
    previousTrack,
    setMusicVolume,
    playPlaylist,
    fetchPlaylistTracks,
    transferMusicDevice,
    toggleFavoritePlaylist,
    refreshMusicNow,
    switchMusicProvider,
    refreshBootstrap,
    refreshUserHistory,
    subscribeLiveTelemetry,
  };
}
