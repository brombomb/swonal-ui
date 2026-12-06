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
import { dynamicModeDefaultPct, hexToRgba, setWeightCommand, WeightUnit } from '../utils/units';
import {
  BOOTSTRAP_SLOW_THRESHOLD_MS,
  BOOTSTRAP_TIMEOUT_MS,
  BootstrapState,
  completeBootstrapLoad,
  failBootstrapLoad,
  formatBootstrapError,
  INITIAL_BOOTSTRAP_STATE,
  markBootstrapSlow,
  pickInitialExerciseId,
  startBootstrapLoad,
} from '../utils/bootstrapState';
import { nextFreeLiftExercise } from '../utils/freeLiftNavigation';
import { findMissingExerciseId } from '../utils/missingExercise';
import { applyCompletedSession } from '../utils/routineList';
import { setPlanForStep } from '../utils/setPlan';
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
              autoWeight: item.autoWeight === true,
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
            autoWeight: item.autoWeight === true,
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

export function useSwonalState() {
  const [users, setUsers] = useState<UserProfile[]>([]);
  const [exercises, setExercises] = useState<Exercise[]>([]);
  // False until the first /api/state load, so an empty list can mean "still loading" or "no exercises".
  const [exercisesLoaded, setExercisesLoaded] = useState(false);
  const [bootstrapState, setBootstrapState] = useState<BootstrapState>(INITIAL_BOOTSTRAP_STATE);
  const bootstrapStateRef = useRef<BootstrapState>(INITIAL_BOOTSTRAP_STATE);
  bootstrapStateRef.current = bootstrapState;
  const bootstrapSeqRef = useRef(0);
  const bootstrapAbortRef = useRef<AbortController | null>(null);
  const bootstrapSlowTimerRef = useRef<ReturnType<typeof setTimeout> | null>(null);
  const bootstrapTimeoutTimerRef = useRef<ReturnType<typeof setTimeout> | null>(null);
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
  const sessionPrsRef = useRef<SessionPrHit[]>([]);
  // Bumped by each startWorkoutTemplate, and whenever the routine moves on (a step change, a free
  // lift, the end), so a start whose session request is still running doesn't apply its first
  // step's attachment and weight over what the lifter has moved on to.
  const workoutStartSeqRef = useRef(0);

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
  const lastTelemetryCommitMsRef = useRef<number>(0);

  const activeUser = useMemo(
    () => users.find((u) => u.id === sessionState.activeUserId) ?? users[0] ?? null,
    [users, sessionState.activeUserId]
  );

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

  const sendWs = useCallback((payload: Record<string, unknown>) => {
    if (wsRef.current && wsRef.current.readyState === WebSocket.OPEN) {
      wsRef.current.send(JSON.stringify(payload));
    }
  }, []);

  const refreshBootstrap = useCallback(async () => {
    const seq = ++bootstrapSeqRef.current;
    bootstrapAbortRef.current?.abort();
    if (bootstrapSlowTimerRef.current) {
      clearTimeout(bootstrapSlowTimerRef.current);
      bootstrapSlowTimerRef.current = null;
    }
    if (bootstrapTimeoutTimerRef.current) {
      clearTimeout(bootstrapTimeoutTimerRef.current);
      bootstrapTimeoutTimerRef.current = null;
    }

    const controller = new AbortController();
    bootstrapAbortRef.current = controller;
    setBootstrapState((prev) => startBootstrapLoad(prev));

    bootstrapSlowTimerRef.current = setTimeout(() => {
      if (bootstrapSeqRef.current === seq) {
        setBootstrapState((prev) => markBootstrapSlow(prev));
      }
    }, BOOTSTRAP_SLOW_THRESHOLD_MS);

    bootstrapTimeoutTimerRef.current = setTimeout(() => {
      if (bootstrapSeqRef.current === seq) {
        controller.abort();
      }
    }, BOOTSTRAP_TIMEOUT_MS);

    try {
      const resp = await fetch('/api/state', { signal: controller.signal });
      if (bootstrapSeqRef.current !== seq) return;
      if (!resp.ok) {
        setBootstrapState((prev) => failBootstrapLoad(prev, formatBootstrapError(null, resp.status)));
        return;
      }
      const data = (await resp.json()) as {
        users: UserProfile[];
        exercises: Exercise[];
        templates: WorkoutTemplate[];
        sessionState: SharedSessionState;
        daemonConnected: boolean;
      };
      if (bootstrapSeqRef.current !== seq) return;
      setUsers(data.users);
      setExercises(data.exercises);
      setExercisesLoaded(true);
      setTemplates(data.templates);
      applySharedSessionId(data.sessionState?.activeSessionId);
      setSessionState(data.sessionState);
      setDaemonConnected(data.daemonConnected);

      if (data.exercises.length > 0) {
        setSelectedExerciseId((prev) => pickInitialExerciseId(prev, data.exercises));
      }
      setBootstrapState((prev) => completeBootstrapLoad(prev));
    } catch (err) {
      if (bootstrapSeqRef.current !== seq) return;
      setBootstrapState((prev) => failBootstrapLoad(prev, formatBootstrapError(err)));
    } finally {
      if (bootstrapSeqRef.current === seq) {
        if (bootstrapSlowTimerRef.current) {
          clearTimeout(bootstrapSlowTimerRef.current);
          bootstrapSlowTimerRef.current = null;
        }
        if (bootstrapTimeoutTimerRef.current) {
          clearTimeout(bootstrapTimeoutTimerRef.current);
          bootstrapTimeoutTimerRef.current = null;
        }
        if (bootstrapAbortRef.current === controller) {
          bootstrapAbortRef.current = null;
        }
      }
    }
  }, [applySharedSessionId]);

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
    return () => {
      bootstrapSeqRef.current += 1;
      bootstrapAbortRef.current?.abort();
      bootstrapAbortRef.current = null;
      if (bootstrapSlowTimerRef.current) {
        clearTimeout(bootstrapSlowTimerRef.current);
        bootstrapSlowTimerRef.current = null;
      }
      if (bootstrapTimeoutTimerRef.current) {
        clearTimeout(bootstrapTimeoutTimerRef.current);
        bootstrapTimeoutTimerRef.current = null;
      }
    };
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
  const activeUserIdRef = useRef<string | undefined>(activeUser?.id);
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
        setWsConnected(true);
        ws.send(JSON.stringify({ type: 'ping' }));
        if (bootstrapStateRef.current.status === 'error') {
          void refreshBootstrapRef.current();
        }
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
          } else if (msg.type === 'daemon_status') {
            setDaemonConnected(Boolean(msg.connected));
          } else if (msg.type === 'session_state') {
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

  // Motor Actions
  const setWeight = useCallback(
    (weightLb: number, profile: DynamicMode = telemetry.profile_mode, modifierPct = telemetry.modifier_pct) => {
      const { weight_lb, modifier_pct } = setWeightCommand(weightLb, profile, modifierPct);

      sendWs({
        type: 'set_weight',
        weight_lb,
        profile,
        modifier_pct,
      });
    },
    [sendWs, telemetry.profile_mode, telemetry.modifier_pct]
  );

  const toggleWeight = useCallback(() => {
    setSafetyEvent(null);
    sendWs({ type: 'toggle_weight' });
  }, [sendWs]);

  const setWeightEnabled = useCallback(
    (enabled: boolean) => {
      setSafetyEvent(null);
      sendWs({ type: enabled ? 'enable_weight' : 'disable_weight' });
    },
    [sendWs]
  );

  const setWeightMode = useCallback(
    (mode: DynamicMode, modifierPct?: number) => {
      setWeight(telemetry.target_weight_lb, mode, modifierPct ?? dynamicModeDefaultPct(mode));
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
            setWeight(suggested);
          }
        }
      }
    },
    [sendWs, refreshUserHistory, users, activeExercise, setWeight]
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
      workoutStartSeqRef.current += 1;
      setActiveTemplateName(null);
      setRoutineSteps([]);
      setCurrentStepIdx(0);
      setSelectedExerciseId(exercise.id);
      sendWs({ type: 'set_accessory', accessory: exercise.accessory });
      const pr = personalRecords.find((p) => p.exerciseId === exercise.id);
      if (pr) {
        const suggested = Math.max(5, Math.min(200, Math.round((pr.maxWeightLb * 0.85) / 5) * 5));
        setWeight(suggested, 'standard', 0);
      }
    },
    [personalRecords, sendWs, setWeight]
  );

  const startWorkoutTemplate = useCallback(
    async (template: Pick<WorkoutTemplate, 'id' | 'name' | 'blocks'> & { userId?: string }) => {
      const targetUserId = template.userId || activeUser?.id;
      if (!targetUserId) return;

      const startSeq = ++workoutStartSeqRef.current;
      const steps = flattenTemplateBlocks(template.blocks);
      setActiveTemplateName(template.name);
      setRoutineSteps(steps);
      setCurrentStepIdx(0);
      sendWs({ type: 'clear_queued_workout' });

      const resp = await fetch('/api/sessions', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ userId: targetUserId, templateId: template.id }),
      });
      if (resp.ok) {
        const session = (await resp.json()) as WorkoutSession;
        // Overtaken by a newer start: leave its session and attachment alone.
        if (startSeq !== workoutStartSeqRef.current) return;
        setSessionState((prev) => ({ ...prev, activeSessionId: session.id }));
      }

      if (startSeq !== workoutStartSeqRef.current) return;
      if (steps[0]) {
        const firstStep = steps[0];
        setSelectedExerciseId(firstStep.exerciseId);
        const ex = exercises.find((e) => e.id === firstStep.exerciseId);
        if (ex) {
          sendWs({ type: 'set_accessory', accessory: resolveAccessory(ex.accessory, firstStep.accessory) });
        }
        setWeight(firstStep.targetWeightLb, firstStep.mode, firstStep.modifierPct);
        sendWs({ type: 'reset_reps' });
        resetSetReps();
      }
    },
    [activeUser?.id, exercises, sendWs, setWeight, resetSetReps]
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
      // The routine this set belongs to: if another starts (or this one moves on) while the set is
      // logged, its result mustn't advance or set the attachment and weight over the newer one.
      const routineSeq = workoutStartSeqRef.current;

      // The held set count, not telemetry.rep_count: the V1 board zeroes that when the weight turns off.
      const countedReps = setRepTrackerRef.current.setReps;
      const decision = decideRepsToLog(repsOverride, countedReps, currentStep?.targetReps);
      if (decision.kind === 'confirm') {
        // Nothing counted and no explicit count: never log a guessed rep count; ask instead.
        // The prompt is a modal <dialog> that makes WEIGHT OFF unreachable, and the weight can
        // still be on here (no rep counted yet, or a set already logged with the weight on), so
        // release it first, like finishing a workout does.
        sendWs({ type: 'disable_weight' });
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
          // The routine's plan for this set (all null in a free lift).
          ...setPlanForStep(currentStep, activeExercise.id),
        }),
      });

      if (!resp.ok) return 'not_logged';
      // Logged (counted, entered or auto-logged): the next set starts at 0.
      resetSetReps();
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
        workoutStartSeqRef.current += 1;
        const nextIdx = currentStepIdx + 1;
        if (nextIdx < routineSteps.length) {
          setCurrentStepIdx(nextIdx);
          const nextStep = routineSteps[nextIdx];
          setSelectedExerciseId(nextStep.exerciseId);
          // On a partner rotation nothing is sent, as on main: resistance may already be back on for
          // the next lifter, and telemetry can't show that in time. Changing the attachment safely
          // there needs the web-runtime gate (follow-up). The server already set the weight. Also
          // when the response body was unreadable: a rotation can't be ruled out then.
          if (!result.partnerRotation) {
            const ex = exercises.find((e) => e.id === nextStep.exerciseId);
            if (ex) sendWs({ type: 'set_accessory', accessory: resolveAccessory(ex.accessory, nextStep.accessory) });
            setWeight(nextStep.targetWeightLb, nextStep.mode, nextStep.modifierPct);
          }
        } else {
          // Workout finished — complete session and show Post-Workout Summary
          sendWs({ type: 'disable_weight' });
          sendWs({ type: 'skip_rest_timer' });
          // Back to a free lift: drop the last routine item's pick for the exercise's own attachment.
          // Sent before the awaited /complete (as in finishActiveWorkout), so an exercise picked
          // while it runs sends its own attachment after this one rather than being overwritten.
          // Not on a partner rotation, as on main: the next lifter may already have resistance back
          // on (the web-runtime gate follow-up handles that).
          if (activeExercise && !result.partnerRotation) {
            sendWs({ type: 'set_accessory', accessory: activeExercise.accessory });
          }
          // Leave the routine now too, so activeAccessory reports the exercise's own attachment
          // (what was just sent) while /complete runs. The summary uses the PRs captured here; if
          // the request fails the routine stays finished, as it did when /complete returned an error.
          const sessionPrs = [...sessionPrsRef.current];
          sessionPrsRef.current = [];
          setActiveTemplateName(null);
          setRoutineSteps([]);
          setCurrentStepIdx(0);
          // The set is stored: a failure from here on must not report it as not logged.
          const completeResp = await fetch(
            `/api/sessions/${encodeURIComponent(sessionId)}/complete`,
            { method: 'POST' }
          ).catch(() => null);
          const completed = completeResp?.ok
            ? ((await completeResp.json().catch(() => null)) as WorkoutSession | null)
            : null;
          if (completed) {
            setLastCompletedWorkoutSummary(buildWorkoutSummary(completed, sessionPrs));
            setTemplates((prev) => applyCompletedSession(prev, completed));
          }
        }
      }

      await refreshUserHistory(activeUser.id).catch(() => undefined);
      return 'logged';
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
      setWeight,
      refreshUserHistory,
      resetSetReps,
      setKey,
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
      setRepConfirm(null);
      if (!request) return 'not_logged';
      // The generation comes from the tracker, not React state: a matching `set_logged` broadcast
      // resets it synchronously, before the closed prompt is rendered, so this can't log the set twice.
      const generation = setRepTrackerRef.current.generation;
      if (!isRepConfirmForSet(request, setKey, sessionState.activeSessionId, generation)) {
        return 'set_changed';
      }
      return logCompletedSet(reps, request.rpe, request);
    },
    [repConfirm, setKey, sessionState.activeSessionId, logCompletedSet]
  );
  const cancelRepConfirm = useCallback(() => setRepConfirm(null), []);

  const finishActiveWorkout = useCallback(async () => {
    workoutStartSeqRef.current += 1;
    const sessionId = sessionState.activeSessionId;
    const wasInRoutine = routineSteps.length > 0;
    sendWs({ type: 'disable_weight' });
    sendWs({ type: 'skip_rest_timer' });
    // Back to a free lift, as on natural completion: drop the routine item's pick for the
    // exercise's own attachment. Sent before the awaited /complete, so an exercise picked while it
    // runs sends its own attachment after this one, not before. The Node server and the
    // Kiosk-embedded server normally deliver the disable_weight above to the daemon first, but not
    // if the daemon link reconnects in between; a follow-up holds automatic changes until telemetry
    // shows resistance off. A free-lift session keeps whatever attachment the lifter chose.
    if (wasInRoutine && activeExercise) {
      sendWs({ type: 'set_accessory', accessory: activeExercise.accessory });
    }
    // Leave the routine now too, so activeAccessory reports the exercise's own attachment while
    // /complete runs. The summary uses the PRs captured here; if the request fails the workout
    // stays finished, as it did when /complete returned an error.
    const sessionPrs = [...sessionPrsRef.current];
    sessionPrsRef.current = [];
    setActiveTemplateName(null);
    setRoutineSteps([]);
    setCurrentStepIdx(0);
    if (sessionId) {
      const resp = await fetch(`/api/sessions/${encodeURIComponent(sessionId)}/complete`, {
        method: 'POST',
      });
      if (resp.ok) {
        const completed = (await resp.json()) as WorkoutSession;
        setLastCompletedWorkoutSummary(buildWorkoutSummary(completed, sessionPrs));
        setTemplates((prev) => applyCompletedSession(prev, completed));
      }
    }
    resetSetReps();
    if (activeUser) {
      await refreshUserHistory(activeUser.id);
    }
  }, [sessionState.activeSessionId, routineSteps, activeUser, activeExercise, sendWs, refreshUserHistory, resetSetReps]);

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
        // A press at either end changes nothing, so it leaves a pending start alone.
        if (nextIdx === currentStepIdx) return;
        workoutStartSeqRef.current += 1;
        setCurrentStepIdx(nextIdx);
        const step = routineSteps[nextIdx];
        setSelectedExerciseId(step.exerciseId);
        const ex = exercises.find((e) => e.id === step.exerciseId);
        if (ex) sendWs({ type: 'set_accessory', accessory: resolveAccessory(ex.accessory, step.accessory) });
        setWeight(step.targetWeightLb, step.mode, step.modifierPct);
        return;
      }
      // Also works when the selected exercise is gone: it then picks one from the library.
      const nextEx = nextFreeLiftExercise(exercises, activeExercise?.id ?? null, delta);
      if (nextEx) {
        workoutStartSeqRef.current += 1;
        setSelectedExerciseId(nextEx.id);
        sendWs({ type: 'set_accessory', accessory: nextEx.accessory });
      }
    },
    [routineSteps, currentStepIdx, exercises, activeExercise, sendWs, setWeight]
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
    bootstrapState,
    bootstrapLoading: bootstrapState.status === 'loading',
    bootstrapReady: bootstrapState.hasLoadedOnce,
    bootstrapSlow: bootstrapState.isSlow,
    bootstrapError: bootstrapState.error,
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
