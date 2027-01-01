import { canLogRoutineSet, invalidateWorkoutData, startOwnerMatches, verifyWorkoutRevision, canLoadExercise, sessionMatchesStart, workoutRevision } from '../utils/workoutStart';
import { useProgramInterval } from './useProgramInterval';
import { requiresProgramTargets } from '../../../routineCompatibility';
import { programWeight } from '../../../programModes';
import { useCallback, useEffect, useLayoutEffect, useMemo, useRef, useState } from 'react';
import {
  AccessoryType,
  DynamicMode,
  Exercise,
  HeartRateLive,
  modeSupportsModifier,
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
  StepLoadStatus,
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
import { isWorkoutScreenPrefs, WorkoutScreenPrefs, WorkoutScreenSaver } from '../utils/workoutScreen';
import {
  AccessoryDeclaration,
  heldButtonEngageNotice,
  missedDaemonLinkDrop,
  sessionEndClearsDeclaration,
} from '../utils/accessoryDeclaration';
import {
  answerOwnerProbes,
  DECLARATION_OWNER_CHANNEL,
  leftBehindDeclaration,
  noteOwnerClosed,
  noteOwnerOpen,
  storeDeclaration,
  takeOverIfLeftBehind,
} from '../utils/declarationOwner';
import { soundEngine } from '../utils/soundEngine';
import {
  askedPctForShown,
  hexToRgba,
  machineMaxLb as currentMachineMaxLb,
  machineModelFromHealth,
  MIN_WEIGHT_LB,
  nextWeightClampNotice,
  sentWeightLoad,
  setMachineMaxFromHealth,
  rememberSentLoad,
  type SentWeightLoad,
  WeightUnit,
} from '../utils/units';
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
import { endOfSetCueDelayMs, type LoggedSetMark, repCueFor, repCueTarget } from '../utils/repCues';
import { applyCompletedSession } from '../utils/routineList';
import { assistAddsToMode, canCombineModes, coachModePick, freeLiftMode, type ModePick, pillModePick } from '../utils/modePicks';
import { parseRoutineModes } from '../utils/routineModes';
import { autoStepFieldForLog, nextStepFieldForLog, restFieldForStep, isTimedOnly, setPlanForStep } from '../utils/setPlan';
import {
  freeLiftSetSide,
  IsOneSide,
  isSideSwitch,
  itemIsPerSide,
  loggedSetCount,
  oneSideLookup,
  otherSide,
  SWITCH_SIDES_REST_SECONDS,
} from '../utils/perSide';
import {
  finishFailedNotice,
  FINISH_UNREACHABLE,
  LastLoadWasApp,
  LOAD_NOT_SENT,
  NEXT_LOAD_NOT_SENT,
  NOT_CONNECTED,
  refusalNotice,
  isOffTonal,
  loadForExercise,
  loggedWeightLb,
  OFF_TONAL_MOTOR_LOWEST,
  OFF_TONAL_WEIGHT_LB,
  OFF_TONAL_WEIGHT_ON_REFUSED,
  routineStepLoad,
  SentStepLoad,
  setAccessoryMessage,
  setWeightMessage,
  START_UNREACHABLE,
  startFailedNotice,
  isStepLoadRefusal,
  STEP_LOAD_NOT_LOADED,
  STEP_LOAD_UNCONFIRMED,
  STEP_LOAD_UNCONFIRMED_REFUSED,
  isUnconfirmedLoadNotice,
  STEP_LOAD_OWED_WEIGHT_ON,
  STEP_LOAD_REFUSED_LINK_LOST,
  STEP_LOAD_REFUSED_WEIGHT_ON,
  stepChangeClearsStepLoadRefusal,
  stepLoadMessage,
  stepLoadAnswerEffect,
  stepLoadsWithSwitchLoad,
  switchWeightStillDue,
  ActiveLifterReport,
  nextActiveLifterReport,
  WeightLoad,
} from '../utils/motorCommands';
import type { StepRoutineResult } from '../utils/voiceCommands';
import {
  flaggedStepLoadMessages,
  noteOwnSession,
  OwedLoadSession,
  OwedStepLoad,
  isCommandDaemonReading,
  weightForChosenLifter,
  type OwedEmptied,
  type OwedFrameResult,
  type OwedLoadFrame,
  type OwnSessionChanges,
  type StepLoadParts,
  type StepLoadRequests,
} from '../utils/owedStepLoad';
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
  repCountGuard,
  recordSessionPr,
  resetRepsIfSameSet,
  SessionPrEntry,
  SetRepTracker,
  setKeyOf,
  setLogGuard,
  setLogKey,
  singleFlight,
  takeSessionPrs,
  totalRepsOf,
  trackSetReps,
  continueBelowOf,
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

/** Imported set arrays must describe every set before a browser may start the routine. */
export function hasCompleteProgramTargets(blocks: WorkoutBlock[]): boolean {
  return blocks.every(block => block.items.every(item => item.setTargets == null ||
    (Array.isArray(item.setTargets) && item.setTargets.length === item.sets &&
      item.setTargets.every(target => target != null && typeof target === 'object' && !Array.isArray(target)))));
}

/**
 * A routine's steps, in the order the kiosk runs them (Units.flattenTemplateBlocks) and the server
 * plans them (workoutHistory.flattenPlanSteps): straight sets item by item, supersets and circuits
 * by round. Each set of a per-side item ([itemIsPerSide]: its perSide, else a one-side move by
 * [isOneSide]) is two steps back to back, Side 1 then Side 2, with the same target; side 1's rest
 * is the switch (at most SWITCH_SIDES_REST_SECONDS), side 2's the set's own.
 */
export function flattenTemplateBlocks(blocks: WorkoutBlock[], isOneSide: IsOneSide = () => false): RoutineStep[] {
  const steps: RoutineStep[] = [];
  let stepIndex = 0;

  blocks.forEach((block, blockIndex) => {
    if (!block.items || block.items.length === 0) return;
    const append = (item: WorkoutBlock['items'][number], setNumber: number) => {
      const target = item.setTargets?.length === item.sets ? item.setTargets[setNumber - 1] : undefined;
      const mode = target?.mode ?? item.mode;
      const restSeconds = target?.restSeconds ?? block.restSeconds;
      const sides: Array<1 | 2 | null> = itemIsPerSide(item, isOneSide) ? [1, 2] : [null];
      for (const side of sides) {
        steps.push({
          stepIndex: stepIndex++,
          blockIndex,
          blockType: block.blockType,
          restSeconds: side === 1 ? Math.min(restSeconds, SWITCH_SIDES_REST_SECONDS) : restSeconds,
          setNumber,
          totalSetsInItem: item.sets,
          sourceSet: target?.sourceSet ?? item.sourceSet,
          note: target?.note ?? item.note,
          programLoadPct: target?.programLoadPct ?? item.programLoadPct,
          targetSeconds: target?.seconds ?? (target?.reps != null ? null : item.targetSeconds),
          targetReps: target?.reps ?? (target?.seconds != null ? 1 : item.targetReps),
          targetWeightLb: item.targetWeightLb,
          mode,
          modifierPct: target?.modifierPct ?? (mode === item.mode ? item.modifierPct : modeSupportsModifier(mode) ? 25 : 0),
          exerciseId: item.exerciseId,
          accessory: item.accessory ?? null,
          autoWeight: item.autoWeight === true,
          side,
        });
      }
    };
    if (block.blockType === 'SUPERSET' || block.blockType === 'CIRCUIT') {
      const maxRounds = Math.max(...block.items.map((item) => item.sets));
      for (let round = 1; round <= maxRounds; round += 1) {
        for (const item of block.items) if (round <= item.sets) append(item, round);
      }
    } else {
      for (const item of block.items) {
        for (let set = 1; set <= item.sets; set += 1) append(item, set);
      }
    }
  });

  return steps;
}

export function resolveResumedWorkoutPlan(
  template: Pick<WorkoutTemplate, 'name' | 'blocks'> | null,
  stepIndex: number | null | undefined,
  exerciseId: string | null | undefined,
  exercises: ReadonlyArray<Exercise>
): {
  templateName: string | null;
  steps: RoutineStep[];
  clampedIdx: number;
  step: RoutineStep | null;
  resumeExerciseId: string | null;
} {
  const steps = template ? flattenTemplateBlocks(template.blocks ?? [], oneSideLookup(exercises)) : [];
  const clampedIdx =
    steps.length > 0 ? Math.max(0, Math.min(stepIndex ?? 0, steps.length - 1)) : 0;
  const step = steps.length > 0 ? steps[clampedIdx] : null;
  const resumeExerciseId = step?.exerciseId ?? exerciseId ?? null;
  return {
    templateName: steps.length > 0 ? template?.name ?? null : null,
    steps,
    clampedIdx,
    step,
    resumeExerciseId,
  };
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

  const totalReps = totalRepsOf(logs);
  const rpeLogs = logs.filter((s) => typeof s.rpe === 'number' && s.rpe !== null);
  const avgRpe =
    rpeLogs.length > 0
      ? Math.round(
          (rpeLogs.reduce((sum, s) => sum + Number(s.rpe), 0) / rpeLogs.length) * 10
        ) / 10
      : null;

  const muscleMap = new Map<string, { volumeLb: number; sets: number }>();
  const muscleLogs = new Map<string, typeof logs>();
  for (const log of logs) {
    const mg = log.exercise?.muscleGroup || 'Full Body';
    const cur = muscleMap.get(mg) ?? { volumeLb: 0, sets: 0 };
    cur.volumeLb += log.volumeLb ?? 0;
    const mine = [...(muscleLogs.get(mg) ?? []), log];
    muscleLogs.set(mg, mine);
    cur.sets = loggedSetCount(mine);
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
    totalSets: loggedSetCount(logs),
    totalReps,
    avgRpe,
    prsHit,
    muscleBreakdown,
  };
}

/** How a workout start ended: the server started it, or it didn't (refused or unanswered; the lifter is told). */
export type WorkoutStartOutcome = 'started' | 'failed' | 'superseded';

/** A random tag for this page's step_load ids, so two browsers' ids never collide (the counter keeps them apart here). */
const STEP_LOAD_ID_PREFIX = Math.random().toString(36).slice(2, 10);

/** This tab's sessionStorage, or null where reading it throws (a sandboxed frame, storage disabled). */
function tabSessionStorage(): Storage | null {
  try {
    return window.sessionStorage;
  } catch {
    return null;
  }
}

/** An [AccessoryDeclaration] and the id it is stored under: one per mount of the hook, so a remount gets a new one. */
type DeclarationTracker = { declaration: AccessoryDeclaration; ownerId: string };

/**
 * This mount's [AccessoryDeclaration], kept in sessionStorage (this tab's own, which a reload keeps) with its own id as
 * it changes, and removed only once a reply settles its clear or the daemon refuses that clear (a clear the daemon
 * couldn't save stays, as owed after a daemon link drop). What an earlier mount left there (a reload's, or this page's
 * before a remount such as Lock Now) is checked on mount: see the effect using [takeOverIfLeftBehind]. Storage that
 * can't be read or written only loses that clean-up.
 */
function createAccessoryDeclaration(daemonLinkId: () => string | null): DeclarationTracker {
  const ownerId = Math.random().toString(36).slice(2, 10);
  const declaration = new AccessoryDeclaration((declared, unsavedClearOwners) => {
    try {
      storeDeclaration(window.sessionStorage, declared, ownerId, daemonLinkId(), unsavedClearOwners);
    } catch {
      // Storage unavailable (private mode, quota): only the clean-up after a reload is lost.
    }
  }, ownerId);
  return { declaration, ownerId };
}

export function useSwonalState() {
  const [users, setUsers] = useState<UserProfile[]>([]);
  const [serverMode, setServerMode] = useState<'sync-hub' | 'kiosk'>('kiosk');
  const [exercises, setExercises] = useState<Exercise[]>([]);
  // False until the first /api/state load, so an empty list can mean "still loading" or "no exercises".
  const [exercisesLoaded, setExercisesLoaded] = useState(false);
  const currentExercises = useRef<Exercise[] | null>(null);
  const [bootstrapState, setBootstrapState] = useState<BootstrapState>(INITIAL_BOOTSTRAP_STATE);
  const bootstrapStateRef = useRef<BootstrapState>(INITIAL_BOOTSTRAP_STATE);
  bootstrapStateRef.current = bootstrapState;
  const bootstrapSeqRef = useRef(0);
  const bootstrapAbortRef = useRef<AbortController | null>(null);
  const bootstrapSlowTimerRef = useRef<ReturnType<typeof setTimeout> | null>(null);
  const bootstrapTimeoutTimerRef = useRef<ReturnType<typeof setTimeout> | null>(null);
  const [templates, setTemplates] = useState<WorkoutTemplate[]>([]);
  const [personalRecords, setPersonalRecords] = useState<PersonalRecord[]>([]);
  const recordsRef = useRef(personalRecords);
  recordsRef.current = personalRecords;
  const [sessions, setSessions] = useState<WorkoutSession[]>([]);

  const [sessionState, setSessionState] = useState<SharedSessionState>({
    activeUserId: '',
    partnerModeEnabled: false,
    partnerUserIds: [],
    activePartnerIndex: 0,
    activeSessionId: null,
    activeExerciseId: null,
    queuedWorkout: null,
    pausedWorkout: null,
    restTimerEndsAt: null,
  });

  const [telemetry, setTelemetry] = useState<TelemetryFrame>(DEFAULT_TELEMETRY);
  const [daemonConnected, setDaemonConnected] = useState(false);
  const [tonalSyncConnected, setTonalSyncConnected] = useState(false);
  const tonalSyncWsSeqRef = useRef(0);
  /**
   * session_state messages received: a bootstrap reply older than one of them doesn't apply its session (an older
   * snapshot's session would undo the newer one, its end could clear a live declaration, and it can't move the
   * owed step load's session, sessionSeenForOwedLoad).
   */
  const sessionStateWsSeqRef = useRef(0);
  const serverModeRef = useRef<'kiosk' | 'sync-hub'>('kiosk');
  const [heartRate, setHeartRate] = useState<HeartRateLive | null>(null);
  const heartRateStaleTimerRef = useRef<number | null>(null);
  const heartRateWsSeqRef = useRef(0);

  const applyHeartRate = useCallback((next: HeartRateLive | null, fromWs = false) => {
    if (fromWs) {
      heartRateWsSeqRef.current += 1;
    }
    if (heartRateStaleTimerRef.current !== null) {
      window.clearTimeout(heartRateStaleTimerRef.current);
      heartRateStaleTimerRef.current = null;
    }
    setHeartRate(next);
    if (next) {
      const ttl =
        typeof next.expiresInMs === 'number' && Number.isFinite(next.expiresInMs)
          ? Math.min(8_000, Math.max(250, Math.round(next.expiresInMs)))
          : 8_000;
      heartRateStaleTimerRef.current = window.setTimeout(() => {
        setHeartRate(null);
        heartRateStaleTimerRef.current = null;
      }, ttl);
    }
  }, []);

  useEffect(() => {
    return () => {
      if (heartRateStaleTimerRef.current !== null) {
        window.clearTimeout(heartRateStaleTimerRef.current);
      }
    };
  }, []);
  const [experimentalModesEnabled, setExperimentalModesEnabledState] = useState(false);
  const experimentalModesSeqRef = useRef(0);
  // The modes the server that served this page saves in a routine (its /api/state routineModes); empty until
  // loaded or from a server that doesn't say, so the routine builder then offers only the standard modes.
  const [routineModes, setRoutineModes] = useState<string[]>([]);
  // Whether /api/daemon/health, as the page's server passes it on, says `composite_modes: true` (the daemon takes
  // Spotter or Burnout with a weight mode). The views poll it every 5 s and set this from each reply: true only when
  // that reply says so (an error status or an offline reply sets false); a poll that throws keeps the last value.
  const [daemonCompositeModes, setDaemonCompositeModes] = useState(false);
  // The per-cable top the motor takes (units.ts machineMaxLb, 100 lb until a reply says otherwise), from the same
  // /api/daemon/health poll: the views pass each reply to applyDaemonHealth. Kept here too so the views re-render
  // their range label and inputs when it changes.
  const [machineMaxLb, setMachineMaxLbState] = useState(currentMachineMaxLb);
  // The daemon's machine_model from the same poll, for the keypad's quick weights (quickWeights); null: none reported.
  const [machineModel, setMachineModel] = useState<string | null>(null);
  /**
   * Reads a /api/daemon/health reply (null: an error status) for the weight top (setMachineMaxFromHealth), the
   * machine model and `composite_modes`. A poll that throws doesn't call it, so all keep their last value.
   */
  const applyDaemonHealth = useCallback((health: unknown) => {
    setMachineMaxLbState(setMachineMaxFromHealth(health));
    setMachineModel(machineModelFromHealth(health));
    const h = health && typeof health === 'object' ? (health as { composite_modes?: unknown }) : null;
    setDaemonCompositeModes(h?.composite_modes === true);
  }, []);
  // The asked/sent load the lifter was last told was cut down (nextWeightClampNotice), so the same cut isn't told on
  // every tap.
  const weightClampNoticeKeyRef = useRef<string | null>(null);
  // The last weight load this client set the dial to, with the % asked before the trim (sentWeightLoad), so a
  // weight change of the lifter's own on that load starts from the asked % (askedPctForShown), as stock does.
  // The last few distinct loads sent, newest first (rememberSentLoad: SENT_LOADS_KEPT), for askedPctForShown.
  const lastSentLoadRef = useRef<SentWeightLoad[]>([]);
  const [wsConnected, setWsConnected] = useState(false);
  const [safetyEvent, setSafetyEvent] = useState<SafetyEvent | null>(null);
  const [lastPrBanner, setLastPrBanner] = useState<string | null>(null);
  const [soundMuted, setSoundMuted] = useState(false);
  const [demoPipMap, setDemoPipMap] = useState<Record<string, boolean>>({});
  // Bumped on every `themes_updated` broadcast, so the Themes page refetches the household theme library.
  const [themesRevision, setThemesRevision] = useState(0);
  // Each lifter's Workout Screen layout as the server has it: null = never set (today's screen), absent = not loaded.
  const [screenPrefsMap, setScreenPrefsMap] = useState<Record<string, WorkoutScreenPrefs | null>>({});
  const screenPrefsSaversRef = useRef<Record<string, WorkoutScreenSaver>>({});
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
  const freeLiftExerciseOwnedRef = useRef<boolean>(false);
  const [installedName, setActiveTemplateName] = useState<string | null>(null);
  const [installedSteps, setRoutineSteps] = useState<RoutineStep[]>([]);
  const [installedIndex, setCurrentStepIdx] = useState<number>(0);
  // The socket can lag a Start reply or replay a provisional end after a failed
  // Finish. Hide the prescription on a mismatch, keeping exactly one plan so
  // the matching session can resume at the same step without issuing a load.
  const [routineSessionId, setRoutineSessionId] = useState<string | null>(null);
  const showingRoutine = sessionMatchesStart(routineSessionId ?? undefined, sessionState.activeSessionId);
  const activeTemplateName = showingRoutine ? installedName : null;
  const routineSteps = useMemo(() => showingRoutine ? installedSteps : [], [showingRoutine, installedSteps]);
  const currentStepIdx = showingRoutine ? installedIndex : 0;
  const [restSecondsRemaining, setRestSecondsRemaining] = useState<number>(0);
  // Free Lift side tag for a one-side move: the side the next set is for (stored as the set's side).
  const [freeLiftSide, setFreeLiftSide] = useState<1 | 2>(1);
  const [lastCompletedWorkoutSummary, setLastCompletedWorkoutSummary] =
    useState<WorkoutSummaryData | null>(null);
  const [repConfirm, setRepConfirm] = useState<RepConfirmRequest | null>(null);
  // A workout start or finish whose request is out. It only greys the buttons that would start, finish, move the
  // step or log a set meanwhile; the server decides what the request does.
  const [busy, setBusy] = useState<'start' | 'finish' | null>(null);
  // Finishes waiting on /complete: the routine is still shown, but a set logged or a step taken meanwhile must not
  // move it on and ask for the next step's load (the seq the finish bumped would let it).
  const finishesInFlightRef = useRef(0);
  // Starts waiting on POST /api/sessions: the old routine is still shown, but a set logged (the weight-off auto-log,
  // a voice "complete set") or a step taken meanwhile must not move it on, or the start's reply would find the seq
  // moved and leave the old routine shown over the new workout's session.
  const startsInFlightRef = useRef(0);
  /** The sessions this client started or finished itself: another client's session change drops the owed load. */
  const ownSessionChangesRef = useRef<OwnSessionChanges>({ started: [], finished: [] });
  /** The shared session the owed step load was last checked against (sessionSeenForOwedLoad). */
  const [owedLoadSession] = useState(() => new OwedLoadSession());
  // What the lifter is told about a motor change the kiosk owes or the server refused, or a start or finish that
  // failed.
  const [motorNotice, setMotorNotice] = useState<string | null>(null);
  const motorNoticeTimerRef = useRef<ReturnType<typeof setTimeout> | null>(null);
  // The step_load id a shown notice is about, so the step load going out later clears that notice and no other.
  const motorNoticeStepLoadIdRef = useRef<string | null>(null);
  // The step loads sent for the step shown, newest first: each step load starts it again, a lifter switch's weight
  // (same step) adds the ones it followed, and a step change drops those sent before it. An AUTO_UNKNOWN refusal of
  // any of them is shown, whatever order the answers come in: a newer weight-only load doesn't load the attachment
  // the refused one didn't.
  const stepLoadsForStepRef = useRef<readonly SentStepLoad[]>([]);
  // The notice kept until the step changes (a step's load that was refused, or is owed until the weight is off), or
  // null. A passing notice shown over it gives way to it again when it clears.
  const motorNoticeStickyRef = useRef<string | null>(null);
  // App loads sent so far, flagged or as step loads (appLoadSeqRef), when the kept notice was shown and when the last
  // step change was handled: a step change clears only a kept notice about loads sent before it
  // (stepChangeClearsStepLoadRefusal).
  const appLoadSeqRef = useRef(0);
  const motorNoticeStickySeqRef = useRef(0);
  const appLoadSeqAtStepChangeRef = useRef(0);
  // Where step loads go out flagged (server-app): a step's attachment or weight refused because the weight was on,
  // owed until live frames received after the refusal have read the weight off for a moment (see OwedStepLoad). Made
  // once, like the declaration below.
  const owedStepLoadRef = useRef<OwedStepLoad | null>(null);
  if (owedStepLoadRef.current === null) owedStepLoadRef.current = new OwedStepLoad();
  const owedStepLoad = owedStepLoadRef.current;
  // Messages received on the socket so far: a frame owes its delivery only to a refusal received before it.
  const wsMessageSeqRef = useRef(0);
  /**
   * The owed step load was dropped before it went out ([dropped]: something was owed): its kept notice now says
   * it won't load, [linkLost] after a link loss. Only replaces the owed notice, keeping when it was shown.
   */
  const owedLoadDropped = useCallback((dropped: boolean, linkLost: boolean) => {
    if (!dropped || motorNoticeStickyRef.current !== STEP_LOAD_OWED_WEIGHT_ON) return;
    const notice = linkLost ? STEP_LOAD_REFUSED_LINK_LOST : STEP_LOAD_REFUSED_WEIGHT_ON;
    motorNoticeStickyRef.current = notice;
    // A passing notice shown over it gives way to it on its own timer.
    if (!motorNoticeTimerRef.current) setMotorNotice(notice);
  }, []);
  /**
   * An owed load's delivery the motor didn't take for another reason than the weight being on (OwedStepLoad
   * deliveryFailed): its kept notice now says it didn't load and to set it by hand. Only replaces the owed notice.
   */
  const owedLoadFailed = useCallback(() => {
    if (motorNoticeStickyRef.current !== STEP_LOAD_OWED_WEIGHT_ON) return;
    motorNoticeStickyRef.current = STEP_LOAD_NOT_LOADED;
    // A passing notice shown over it (the refusal's own, say) gives way to it on its own timer.
    if (!motorNoticeTimerRef.current) setMotorNotice(STEP_LOAD_NOT_LOADED);
  }, []);
  /**
   * Nothing is owed any more and nothing is wrong (it loaded, the lifter set it, or a newer step replaced it):
   * the kept notice that it loads once the weight is off no longer holds.
   */
  const clearOwedNotice = useCallback(() => {
    if (motorNoticeStickyRef.current !== STEP_LOAD_OWED_WEIGHT_ON) return;
    motorNoticeStickyRef.current = null;
    // A passing notice shown over it is left to its own timer.
    if (!motorNoticeTimerRef.current) setMotorNotice(null);
  }, []);
  /**
   * Only frames showed the owed load on the motor (OwedStepLoad: unconfirmed): a value someone else set after this
   * client's was refused, or (only should a daemon's frames stop saying load_acks once something is owed: nothing is
   * owed with a daemon that doesn't say it) a delivery that named no request: whether it is on the motor isn't known,
   * so its kept notice says so and to check the weight.
   * It stays until the lifter dismisses it or a later delivery is confirmed, the step change included. Only replaces
   * the owed notice.
   */
  const owedLoadUnconfirmed = useCallback(() => {
    if (motorNoticeStickyRef.current !== STEP_LOAD_OWED_WEIGHT_ON) return;
    // From a daemon that answers loads, only a value someone else set after this client's was refused leaves one
    // unconfirmed (a refusal while a frame showed it, or a frame settling what was owed).
    const notice = owedStepLoad.answersLoads ? STEP_LOAD_UNCONFIRMED_REFUSED : STEP_LOAD_UNCONFIRMED;
    motorNoticeStickyRef.current = notice;
    if (!motorNoticeTimerRef.current) setMotorNotice(notice);
  }, [owedStepLoad]);
  /**
   * The daemon confirmed a delivery loaded (its load_applied): the owed notice goes, and so does one saying an earlier
   * delivery couldn't be confirmed.
   */
  const owedLoadConfirmed = useCallback(() => {
    const sticky = motorNoticeStickyRef.current;
    if (sticky !== STEP_LOAD_OWED_WEIGHT_ON && !isUnconfirmedLoadNotice(sticky)) return;
    motorNoticeStickyRef.current = null;
    if (!motorNoticeTimerRef.current) setMotorNotice(null);
  }, []);
  /** The lifter dismissed the notice that a delivery couldn't be confirmed (nothing else dismisses a notice). */
  const dismissUnconfirmedLoad = useCallback(() => {
    if (!isUnconfirmedLoadNotice(motorNoticeStickyRef.current)) return;
    motorNoticeStickyRef.current = null;
    if (!motorNoticeTimerRef.current) setMotorNotice(null);
  }, []);
  /**
   * Nothing is owed any more ([how]): all of it went, was replaced or was set by the lifter ('clean': its notice
   * goes), a part of it had been dropped first ('partial': the lifter is told it wasn't all loaded), or only frames
   * showed a delivered part ('unconfirmed': the lifter is told it couldn't be confirmed).
   */
  const owedLoadEmptied = useCallback(
    (how: OwedEmptied) => {
      if (how === 'partial') owedLoadDropped(true, false);
      else if (how === 'unconfirmed') owedLoadUnconfirmed();
      else if (how === 'clean') clearOwedNotice();
    },
    [owedLoadDropped, owedLoadUnconfirmed, clearOwedNotice]
  );
  /**
   * The shared session is now [next] (a session_state, or a bootstrap reply no session_state came after, whichever
   * comes first). When another client ended the one seen before (finished it, or started another in its place), a
   * step load owed here was for that workout, so it is dropped (sessionChangeDropsOwedLoad).
   */
  const sessionSeenForOwedLoad = useCallback(
    (next: string | null) => {
      if (owedLoadSession.seen(next, ownSessionChangesRef.current)) {
        owedLoadDropped(owedStepLoad.clear(), false);
      }
    },
    [owedLoadSession, owedStepLoad, owedLoadDropped]
  );
  // Whether the server that served this page holds step loads (its daemon_status says stepLoads): a kiosk does.
  // server-app (and an older kiosk) doesn't: the app's loads then go to it as flagged set_accessory and set_weight,
  // refused while the weight is on; a refused part is owed until the weight is off ([owedStepLoad]).
  const stepLoadsSupportedRef = useRef(false);
  // Whether the last set_weight and the last set_accessory this client sent were each an app-made one sent flagged
  // (not the lifter's own pick), so a refusal of it says the step's load was not loaded rather than "turn the weight
  // off first". Kept per command: a tap of one kind doesn't take the refusal of the step's load of the other.
  const lastLoadWasAppRef = useRef<LastLoadWasApp>({ set_weight: false, set_accessory: false });
  // Where step loads go out flagged (server-app): the attachment a refused step owes, declared to the daemon so a
  // Smart Handle / Bar press can't engage on the old one (see AccessoryDeclaration). Its methods return the
  // expect_accessory to send. Made once: the socket effect below, which runs once, uses the same instance.
  // The id of the server's daemon link this client last saw up (daemon_status), or null: one that differs on a
  // reconnect means the daemon link dropped while this client's socket was down.
  const daemonLinkIdRef = useRef<string | null>(null);
  const accessoryDeclarationRef = useRef<DeclarationTracker | null>(null);
  if (accessoryDeclarationRef.current === null) {
    accessoryDeclarationRef.current = createAccessoryDeclaration(() => daemonLinkIdRef.current);
  }
  const { declaration: accessoryDeclaration, ownerId: declarationOwnerId } = accessoryDeclarationRef.current;
  // Whether the last daemon_status read connected, to a page that declares (not a kiosk's): a declaration sent now
  // reaches the daemon.
  const declarationLinkUpRef = useRef(false);
  // The id of this client's newest step_load: only its answers are shown (an older one's are out of date).
  const lastStepLoadIdRef = useRef<string | null>(null);
  const stepLoadCounterRef = useRef(0);
  const sessionPrsRef = useRef<SessionPrEntry[]>([]);
  // Bumped by each startWorkoutTemplate, and whenever the routine moves on (a step change, a free
  // lift, the end), so a start whose session request is still running doesn't apply its first
  // step's attachment and weight over what the lifter has moved on to.
  const workoutStartSeqRef = useRef(0);
  // Bumped by each lifter switch, so a switch whose records are still loading doesn't load its lifter's
  // weight after a newer switch to another lifter.
  const switchUserSeqRef = useRef(0);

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
  /**
   * Sends an expect_accessory from [accessoryDeclaration], if it gave one. With the socket closed it is noted as not
   * sent, so the declaration (or its clear) goes out once the server's daemon link reads connected again.
   */
  const sendDeclaration = useCallback(
    (payload: Record<string, unknown> | null) => {
      if (!payload) return;
      const ws = wsRef.current;
      if (ws && ws.readyState === WebSocket.OPEN) {
        ws.send(JSON.stringify(payload));
      } else {
        accessoryDeclaration.notSent();
      }
    },
    [accessoryDeclaration]
  );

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
  const activeUnitRef = useRef<WeightUnit>(activeUnit);
  activeUnitRef.current = activeUnit;
  const activeProviderId = activeUser?.preferredMusicProvider || 'spotify';
  const showDemoPip = activeUser ? (demoPipMap[activeUser.id] ?? true) : true;
  /** The lifter's Workout Screen saver (WorkoutScreenSaver): saves, echoes and stale fetches. */
  const screenPrefsSaverFor = useCallback((uid: string): WorkoutScreenSaver => {
    const savers = screenPrefsSaversRef.current;
    savers[uid] ??= new WorkoutScreenSaver(
      (next, signal) =>
        fetch(`/api/users/${encodeURIComponent(uid)}/screen-prefs`, {
          method: 'PATCH',
          headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify({ screenPrefs: next }),
          signal,
        })
          .then((r) => r.ok)
          .catch(() => false),
      () => loadScreenPrefsRef.current(uid)
    );
    return savers[uid];
  }, []);
  /** Reads a lifter's stored Workout Screen layout (null = never set); a choice made meanwhile wins. */
  const loadScreenPrefs = useCallback(
    (uid: string) => {
      const stillCurrent = screenPrefsSaverFor(uid).beginLoad();
      void fetch(`/api/users/${encodeURIComponent(uid)}/screen-prefs`)
        .then((r) => (r.ok ? r.json() : null))
        .then((data: { screenPrefs?: unknown } | null) => {
          if (!data || !stillCurrent()) return;
          const prefs = isWorkoutScreenPrefs(data.screenPrefs) ? data.screenPrefs : null;
          setScreenPrefsMap((prev) => ({ ...prev, [uid]: prefs }));
        })
        .catch(() => {});
    },
    [screenPrefsSaverFor]
  );
  const loadScreenPrefsRef = useRef(loadScreenPrefs);
  loadScreenPrefsRef.current = loadScreenPrefs;
  const activeScreenPrefs: WorkoutScreenPrefs | null | undefined = activeUser ? screenPrefsMap[activeUser.id] : undefined;

  const currentStep: RoutineStep | null = useMemo(() => {
    if (routineSteps.length === 0) return null;
    return routineSteps[Math.min(currentStepIdx, routineSteps.length - 1)] ?? null;
  }, [routineSteps, currentStepIdx]);

  const [programUser, setProgramUser] = useState<string>();
  const programsAvailable = wsConnected && !!activeUser && programUser === activeUser.id;
  useEffect(() => {
    setProgramUser(undefined);
    if (!wsConnected || !activeUser?.id) return;
    const user = activeUser.id;
    const controller = new AbortController();
    let retry: number | undefined;
    async function checkPrograms() {
      try {
        const response = await fetch('/api/programs?userId=' + encodeURIComponent(user), { signal: controller.signal });
        if (response.ok && Array.isArray(await response.json())) {
          if (!controller.signal.aborted) setProgramUser(user);
          return;
        }
        if (response.status === 404) return;
      } catch { /* retry a temporary connection failure */ }
      if (!controller.signal.aborted) retry = window.setTimeout(checkPrograms, 15000);
    }
    void checkPrograms();
    return () => { controller.abort(); window.clearTimeout(retry); };
  }, [wsConnected, activeUser?.id]);

  const activeExercise = useMemo(() => {
    const targetId = currentStep?.exerciseId || selectedExerciseId;
    if (targetId) {
      // Never substitute another exercise for a missing/deleted one: sets would be logged against
      // the wrong movement. Returning null blocks logging until a valid exercise is chosen.
      return exercises.find((e) => e.id === targetId) ?? null;
    }
    return exercises[0] ?? null;
  }, [exercises, currentStep, selectedExerciseId]);
  const interval = useProgramInterval(
    JSON.stringify([sessionState.activeSessionId, activeUser?.id, currentStepIdx, currentStep?.exerciseId]),
    currentStep?.targetSeconds ?? 0,
    !!activeExercise && activeExercise.accessory !== 'BODYWEIGHT' && !restSecondsRemaining && wsConnected,
  );
  const intervalFrame = useRef(interval.frame);
  intervalFrame.current = interval.frame;


  // The Free Lift side tag starts at Side 1 for each exercise picked (and when a routine ends), and for each lifter.
  const freeLiftExerciseId = currentStep ? null : (activeExercise?.id ?? null);
  useEffect(() => {
    setFreeLiftSide(1);
  }, [freeLiftExerciseId, activeUser?.id]);
  const toggleFreeLiftSide = useCallback(() => setFreeLiftSide((s) => otherSide(s)), []);
  const freeLiftExerciseRef = useRef(freeLiftExerciseId);
  freeLiftExerciseRef.current = freeLiftExerciseId;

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
  // The tracker's generation as of its last reset: changes at each set boundary this client sees (a set logged
  // here or by another client, reps reset, workout started or ended, a new set key), also in Free Lift.
  const [setGeneration, setSetGeneration] = useState(0);
  const setKey = setKeyOf({
    userId: activeUser?.id,
    stepIdx: currentStepIdx,
    exerciseId: activeExercise?.id,
  });
  const setKeyRef = useRef(setKey);
  setKeyRef.current = setKey;
  // The target the rep cues count toward (repCues.ts): the routine step's, as for the weight-off
  // auto-log; none in Free Lift.
  const repCueTargetRef = useRef<number | null>(null);
  repCueTargetRef.current = activeTemplateName && currentStep && !isTimedOnly(currentStep) ? currentStep.targetReps : null;
  // Whether a paused set goes on (continueBelowOf). In a routine: one is installed, not just shown.
  const pausedSetRef = useRef<{ exercise: typeof activeExercise; inRoutine: boolean }>({ exercise: activeExercise, inRoutine: false });
  pausedSetRef.current = { exercise: activeExercise, inRoutine: installedSteps.length > 0 };
  // The set a log just used up (this client's, or a matching `set_logged`): until the step advances,
  // reps counted on it get no countdown cues (repCueTarget).
  const loggedSetMarkRef = useRef<LoggedSetMark | null>(null);
  // When (performance.now()) the weight-off cue last played: a set-complete or PR chime right after
  // it waits for it to end (endOfSetCueDelayMs).
  const weightOffCueAtRef = useRef<number | null>(null);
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
    setSetGeneration(setRepTrackerRef.current.generation);
  }, [publishSetReps]);
  useEffect(() => {
    // New user, routine step or exercise: a new set (the tracker also notices on the next frame).
    // An open "No reps counted" prompt was about the previous set, so close it.
    resetSetReps();
    setRepConfirm(null);
  }, [setKey, resetSetReps]);
  // A provisional session change hides the step without retiring its load.
  // Preserve both pending replies and sticky refusals until the actual step changes.
  /** The step a side switch just moved to, until its commit ([isSideSwitch]). */
  const sideSwitchToRef = useRef<number | null>(null);
  const stepKey = `${installedIndex}:${installedSteps[installedIndex]?.exerciseId ?? activeExercise?.id ?? 'none'}`;
  // A layout effect, so it runs in the commit that shows the step: a Next pressed after that commit, whose load goes
  // out before a passive effect would have run, can't have its load counted as this step change's
  // (appLoadSeqAtStepChangeRef), which would drop that load from the next step's list and lose its AUTO_UNKNOWN notice.
  useLayoutEffect(() => {
    // Side 1 -> side 2 of a set keeps the load, so also what is known about it: a refusal's notice and its records.
    const sideOnly = sideSwitchToRef.current === installedIndex;
    sideSwitchToRef.current = null;
    if (sideOnly) return;
    // New routine step or exercise, or a workout started or ended (new routineSteps, even on the same step index and
    // exercise): a notice that the previous step's load was refused no longer holds (not one about this step's own
    // loads, refused before this effect ran).
    // One saying a delivery couldn't be confirmed stays: whether that load is on the motor still isn't known, and the
    // lifter dismisses it.
    if (
      motorNoticeStickyRef.current &&
      !isUnconfirmedLoadNotice(motorNoticeStickyRef.current) &&
      stepChangeClearsStepLoadRefusal(motorNoticeStickySeqRef.current, appLoadSeqAtStepChangeRef.current)
    ) {
      motorNoticeStickyRef.current = null;
      // A passing notice shown over it clears on its own timer.
      if (!motorNoticeTimerRef.current) setMotorNotice(null);
    }
    // Step loads sent before the step change before this one were for a step no longer shown. A step change that sends
    // none (a partner rotation's) keeps only those sent since that one, none of them for the step it left: a lifter
    // switch's load counts as sent when its step was handled (stepLoadsWithSwitchLoad).
    stepLoadsForStepRef.current = stepLoadsForStepRef.current.filter(
      (load) => load.seq > appLoadSeqAtStepChangeRef.current
    );
    appLoadSeqAtStepChangeRef.current = appLoadSeqRef.current;
  }, [stepKey, installedSteps]);
  // Another lifter is active: a step weight owed since the weight was on was the previous lifter's, so it is
  // dropped (server-app would refuse it too, as its weight names that lifter). The step's owed attachment stays. The lifter the server
  // last named: wherever a new one comes in (a session_state, the bootstrap's snapshot) it is dropped there, before
  // the render (sessionLifterSeen); this effect covers the rest.
  const sessionLifterRef = useRef(sessionState.activeUserId);
  /**
   * The lifter last chosen, by this client's own switch (before the server reports it) or named by the server, and
   * how many times that changed. A set log takes both before it is posted: a step load it records after another
   * lifter was chosen meanwhile is not that lifter's to owe ([sendStepIntent]'s lifterSeq).
   */
  const chosenLifterRef = useRef<string | null>(
    typeof sessionState.activeUserId === 'string' && sessionState.activeUserId !== '' ? sessionState.activeUserId : null
  );
  const lifterChangeSeqRef = useRef(0);
  const lifterChosen = useCallback(
    (next: string) => {
      // None named yet ('' until the bootstrap): nothing chosen.
      if (next === '' || chosenLifterRef.current === next) return;
      chosenLifterRef.current = next;
      lifterChangeSeqRef.current += 1;
      // The owed step weight was the previous lifter's: dropped here, in the same call, before anything is awaited or
      // rendered, so a weight-off reading already on its way can't send it for this lifter (the server checks only
      // that the weight is off, not whose load it is). The owed attachment stays; a switch's own suggested weight
      // for this lifter goes out after this.
      owedLoadEmptied(owedStepLoad.lifterChanged());
    },
    [owedStepLoad, owedLoadEmptied]
  );
  const sessionLifter = sessionState.activeUserId;
  useEffect(() => {
    if (sessionLifterRef.current === sessionLifter) return;
    sessionLifterRef.current = sessionLifter;
    if (typeof sessionLifter === 'string') lifterChosen(sessionLifter);
    owedLoadEmptied(owedStepLoad.lifterChanged());
  }, [sessionLifter, owedStepLoad, owedLoadEmptied, lifterChosen]);
  /**
   * The server named [next] as the active lifter (a session_state, or the bootstrap's snapshot applied): another one
   * than it last named drops the owed step weight at once, before a weight-off frame handled ahead of the render (and
   * the effect above) could send the previous lifter's weight for the new one.
   */
  const sessionLifterSeen = useCallback(
    (next: unknown) => {
      if (typeof next !== 'string') return;
      // Chosen again even when the server names the lifter it last named: a switch made here that never reached it
      // (the socket dropped, say) leaves this lifter the chosen one, so their own set logs' weights still load.
      lifterChosen(next);
      if (next === sessionLifterRef.current) return;
      sessionLifterRef.current = next;
      owedLoadEmptied(owedStepLoad.lifterChanged());
    },
    [owedStepLoad, owedLoadEmptied, lifterChosen]
  );
  // The shared session as last reported by the server (bootstrap or `session_state`).
  const unverifiedSession = useRef<string | null>(null);
  const installedSession = useRef<string | null>(null);
  const sharedSessionIdRef = useRef<string | null>(null);
  // The session this client's own finish ends, noted before that finish goes out (and restored if it fails): its
  // session update, which can come before or after the finish's reply, then clears no declaration
  // ([sessionEndClearsDeclaration]). The finish clears it itself, unless the lifter moved on meanwhile, when what is
  // declared is the attachment of what is shown.
  const finishedHereRef = useRef<string | null>(null);
  // A session end skipped above while this client's own finish of that session was still out: if the finish then
  // fails (its reply lost, say), the server had still ended that session, so its declaration is cleared then.
  const skippedEndRef = useRef<string | null>(null);
  /**
   * Apply a new shared session id. A workout completed or replaced, here or by another client, ends
   * the current set: its held reps and any open prompt belong to the old workout. A first Free Lift
   * session appearing keeps them (`isWorkoutEnded`). One ended with no workout after it (finished on the kiosk or in
   * another tab, say) also clears this client's declaration: no step here owes it any more. Not one replaced by
   * another workout, which can be this client's own start, whose first refused step may be declared already, nor
   * one this client's own finish ended (`finishedHereRef`), whose reply may have come first.
   */
  const applySharedSessionId = useCallback(
    (nextSessionId: string | null | undefined) => {
      if ((nextSessionId ?? null) !== sharedSessionIdRef.current) sharedSessionChangesRef.current += 1;
      if ((nextSessionId ?? null) !== sharedSessionIdRef.current) freeLiftExerciseOwnedRef.current = false;
      if (isWorkoutEnded(sharedSessionIdRef.current, nextSessionId)) {
        resetSetReps();
        setRepConfirm(null);
        if (sessionEndClearsDeclaration(sharedSessionIdRef.current, nextSessionId, finishedHereRef.current)) {
          sendDeclaration(accessoryDeclaration.workoutEnded());
        } else if (!nextSessionId && finishesInFlightRef.current > 0) {
          skippedEndRef.current = sharedSessionIdRef.current;
        }
      }
      sharedSessionIdRef.current = nextSessionId ?? null;
    },
    [resetSetReps, sendDeclaration, accessoryDeclaration]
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

  /** Sends [payload] on the socket if it is open; whether it did (nothing is queued while it isn't). */

  const sendWs = useCallback((payload: Record<string, unknown>): boolean => {
    if (wsRef.current && wsRef.current.readyState === WebSocket.OPEN) {
      wsRef.current.send(JSON.stringify(payload));

      // The lifter's own weight (setWeight, or a coach weight they tapped, setCoachWeight: the only set_weights sent
      // here): a lifter switch's pending load gives way.
      if (payload.type === 'set_weight') manualWeightSeqRef.current += 1;
      return true;
    }
    return false;
  }, []);

  // A declaration this tab's storage holds from an earlier mount: a reload's, or this page's before a remount (both
  // gone, each having noted itself closed here as it went), or, in a tab duplicated from an open one, a copy of that
  // tab's own. Cleared only on that proof its owner is gone: the step that owed it isn't shown any more. An open
  // tab's copy is dropped and left to that tab once it answers; with no answer it is left alone, never cleared
  // ([takeOverIfLeftBehind]). This mount notes itself closed as it goes: on unmount, and when the page unloads for good
  // (not when it is kept for going back, as it may come back).
  useEffect(() => {
    const channel = typeof BroadcastChannel === 'function' ? new BroadcastChannel(DECLARATION_OWNER_CHANNEL) : null;
    if (channel) answerOwnerProbes(channel, declarationOwnerId);
    let cancelled = false;
    const storage = tabSessionStorage();
    const onPageHide = (event: PageTransitionEvent) => {
      if (storage && !event.persisted) noteOwnerClosed(storage, declarationOwnerId);
    };
    window.addEventListener('pagehide', onPageHide);
    if (storage) {
      noteOwnerOpen(storage, declarationOwnerId);
      void takeOverIfLeftBehind(storage, channel, declarationOwnerId, () => cancelled).then((leftBehind) => {
        if (!leftBehind || cancelled) return;
        const { owner, held, unsavedClearLink, unsavedClearOwners, unsavedClearPending } =
          leftBehindDeclaration(storage);
        // One whose clear went out with no reply yet (unsavedClearPending) is sent again once the link is up, the
        // same one included: it may never have reached the daemon.
        accessoryDeclaration.leftBehind(owner, unsavedClearOwners, held, unsavedClearPending);
        // A clear the daemon couldn't save is sent again only once a daemon link other than the one it failed on is
        // seen: now, if one is up already, or else on the next daemon_status (see missedDaemonLinkDrop).
        if (unsavedClearLink) {
          if (daemonLinkIdRef.current === null) daemonLinkIdRef.current = unsavedClearLink;
          else if (missedDaemonLinkDrop(unsavedClearLink, daemonLinkIdRef.current)) {
            accessoryDeclaration.linkDropped(true);
          }
        }
        if (declarationLinkUpRef.current) sendDeclaration(accessoryDeclaration.reconnected());
      });
    }
    return () => {
      cancelled = true;
      channel?.close();
      window.removeEventListener('pagehide', onPageHide);
      if (storage) noteOwnerClosed(storage, declarationOwnerId);
    };
  }, [accessoryDeclaration, declarationOwnerId, sendDeclaration]);

  /**
   * Shows [notice] for a few seconds; [stepLoadId] when it is about that step load (see stepLoadStatusNotice).
   * [untilStepChanges]: kept until the step changes (or another kept notice replaces it) instead; a passing
   * notice shown meanwhile gives way to it again after its few seconds. [stickySeq]: appLoadSeqRef when the load it
   * is about was sent (stepChangeClearsStepLoadRefusal); defaults to now.
   */
  const showMotorNotice = useCallback(
    (notice: string, stepLoadId: string | null = null, untilStepChanges = false, stickySeq?: number) => {
      if (motorNoticeTimerRef.current) clearTimeout(motorNoticeTimerRef.current);
      motorNoticeTimerRef.current = null;
      motorNoticeStepLoadIdRef.current = stepLoadId;
      setMotorNotice(notice);
      if (untilStepChanges) {
        motorNoticeStickyRef.current = notice;
        // appLoadSeqRef when the load it is about was sent ([stickySeq]), else now.
        motorNoticeStickySeqRef.current = stickySeq ?? appLoadSeqRef.current;
        return;
      }
      motorNoticeTimerRef.current = setTimeout(() => {
        motorNoticeTimerRef.current = null;
        motorNoticeStepLoadIdRef.current = null;
        setMotorNotice(motorNoticeStickyRef.current);
      }, 5000);
    },
    []
  );
  useEffect(
    () => () => {
      if (motorNoticeTimerRef.current) clearTimeout(motorNoticeTimerRef.current);
    },
    []
  );

  /**
   * Tells the lifter, once per asked/sent load (nextWeightClampNotice), when the load about to go out for
   * [weightLb] in [profile] at [modifierPct] is less than asked: a weight over the per-cable limit, or the mode's
   * extra % trimmed so the peak stays within it (setWeightCommand). A load that goes out as asked forgets the last.
   * Also notes it as the last load sent, with its asked % (lastSentLoadRef).
   */
  const noteWeightClamp = useCallback(
    (weightLb: number, profile: string, modifierPct: number) => {
      lastSentLoadRef.current = rememberSentLoad(lastSentLoadRef.current, sentWeightLoad(weightLb, profile, modifierPct));
      const { key, notice } = nextWeightClampNotice(
        weightClampNoticeKeyRef.current,
        weightLb,
        profile,
        modifierPct,
        activeUnitRef.current
      );
      weightClampNoticeKeyRef.current = key;
      if (notice) showMotorNotice(notice);
    },
    [showMotorNotice]
  );

  /**
   * Sends a step's attachment and weight (either may be null) flagged require_disengaged on [ws], as server-app
   * (or an older kiosk) gets them: a step load, or the delivery of an owed one. Refused while the weight is on. A
   * delivery isn't counted as a new app load (appLoadSeqRef): a refusal of it keeps its step load's notice seq, so
   * the next step change clears that notice.
   */
  const sendFlaggedStepLoad = useCallback(
    (ws: WebSocket, { accessory, load }: StepLoadParts, requests?: StepLoadRequests) => {
      if (accessory) lastLoadWasAppRef.current.set_accessory = true;
      if (load) lastLoadWasAppRef.current.set_weight = true;
      if (accessory) {
        // A declaration this client holds moves to this step's attachment before the attachment goes out.
        const declaration = accessoryDeclaration.stepAttachmentSent(accessory);
        if (declaration) ws.send(JSON.stringify(declaration));
      }
      // The attachment, then the weight, each flagged: never an enable (flaggedStepLoadMessages).
      for (const message of flaggedStepLoadMessages({ accessory, load }, requests)) ws.send(JSON.stringify(message));
      // An owed load's delivery too: the last load sent, with its asked % (askedPctForShown).
      if (load) lastSentLoadRef.current = rememberSentLoad(lastSentLoadRef.current, sentWeightLoad(load.weightLb, load.mode, load.modifierPct));
    },
    [accessoryDeclaration]
  );

  /**
   * Asks for a step's attachment and weight (either may be null): the app's own loads all go out this way, and
   * this client never turns the weight off for one. A kiosk sends it while the weight is off and owes it while the
   * weight is on; [userId]: the lifter it is for, so the kiosk drops it if another lifter is active by then.
   * server-app gets the two loads flagged and refuses them while the weight is on: a refused part is owed
   * ([owedStepLoad]) and sent once live frames have read the weight off for a moment (the lifter is told it loads
   * then), and a refused attachment is declared to the daemon ([accessoryDeclaration]) so a button press can't
   * engage on the old one meanwhile. Nothing owed survives a step change, a finish or a link loss, and a reconnect
   * re-sends only a held attachment declaration. [sessionId]: the workout it is for (null: Free Lift), when the caller
   * knows it ahead of the server's report (a workout start's reply, a set log's own); server-app refuses a weight for a
   * lifter or workout no longer current when it receives it. False when the socket is closed (nothing was sent).
   */
  const sendStepIntent = useCallback(
    (
      accessory: AccessoryType | null,
      load: WeightLoad | null,
      userId?: string,
      lifterSeq?: number,
      sessionId?: string | null,
      records = recordsRef.current
    ): boolean => {
      const ws = wsRef.current;
      if (!ws || ws.readyState !== WebSocket.OPEN) return false;
      // A Docker Sync Hub has no local motor daemon; workouts are queued for the Tonal kiosk instead,
      // so treat app-made motor loads as an accepted no-op when the socket is open (never LINK_LOST
      // or LOAD_NOT_SENT).
      if (serverModeRef.current === 'sync-hub') return true;
      if (!accessory && !load) return true;
      if (stepLoadsSupportedRef.current) {
        // An AUTO step's kiosk loads the lifter's own AUTO weight, not this one, so only a set weight is checked.
        if (load && !load.auto) noteWeightClamp(load.weightLb, load.mode, load.modifierPct);
        stepLoadCounterRef.current += 1;
        const id = `${STEP_LOAD_ID_PREFIX}-${stepLoadCounterRef.current}`;
        lastStepLoadIdRef.current = id;
        // Counted as a flagged load is: a refusal kept until the step changes (AUTO_UNKNOWN) can come back before
        // the step change that sent it is handled, and must outlast it.
        appLoadSeqRef.current += 1;
        stepLoadsForStepRef.current = [
          { id, seq: appLoadSeqRef.current, ...(load?.auto?.oneStepRoutine ? { oneStepRoutine: true as const } : {}) },
        ];
        // Omitted inherits the current routine. Explicit null means Finish is returning to Free Lift.
        const installed = installedSession.current;
        const binding = sessionId === undefined
          ? installed && installed === sharedSessionIdRef.current ? installed : undefined
          : sessionId;
        ws.send(JSON.stringify(stepLoadMessage(id, userId, accessory, load, binding)));
        return true;
      }
      // server-app or an older kiosk: flagged, so it refuses them under load instead of turning the weight off.
      lastStepLoadIdRef.current = null;
      // For the step shown (workoutStartSeqRef, bumped before a step change sends its load): a part refused because
      // the weight is on is owed for it. It replaces what this step owed of those parts, or all another step owed.
      // What it replaced was owed and isn't now: its "loads once the weight is off" notice goes with it.
      // A weight asked for across an await (a set log's next step, a workout start's first, a switch's suggested
      // weight: lifterSeq) with another lifter chosen since is left out: never sent, nor owed, for a lifter who
      // didn't choose it. The step's attachment still goes.
      const forLifter = weightForChosenLifter(load, userId, lifterSeq, lifterChangeSeqRef.current, chosenLifterRef.current);
      // Named for what it is for, owed or not: its lifter (the one asked for, else the one chosen here) and workout
      // (the one asked for, else the one the server last reported; null: Free Lift). server-app refuses it on receipt
      // (NOT_CURRENT) if either isn't the current one there by then, so a delivery that reaches it after a switch or
      // another workout is committed never loads; one it forwarded before that isn't undone (known limit).
      const lifter = userId || chosenLifterRef.current;
      const forSessionId = sessionId !== undefined ? sessionId : sharedSessionIdRef.current;
      const sentLoad = forLifter && lifter ? { ...forLifter, forUserId: lifter, forSessionId } : forLifter;
      const pct = sentLoad?.auto?.programLoadPct;
      if (lifter && sentLoad?.auto && pct != null) {
        const { exerciseId, targetReps } = sentLoad.auto;
        const pr = records.find(r => r.userId === lifter && r.exerciseId === exerciseId);
        sentLoad.weightLb = programWeight(pct, targetReps, pr?.maxWeightLb, pr?.oneRepMaxEst);
      }
      owedLoadEmptied(owedStepLoad.sent(accessory, sentLoad, workoutStartSeqRef.current, performance.now()));
      if (!accessory && !sentLoad) return true;
      appLoadSeqRef.current += 1;
      sendFlaggedStepLoad(ws, { accessory, load: sentLoad });
      if (sentLoad) noteWeightClamp(sentLoad.weightLb, sentLoad.mode, sentLoad.modifierPct);
      return true;
    },
    [owedStepLoad, sendFlaggedStepLoad, owedLoadEmptied, noteWeightClamp]
  );

  const refreshBootstrap = useCallback(async () => {
    const seq = ++bootstrapSeqRef.current;
    // A lifter a session_state reports while this loads is newer than the snapshot's.
    const reportedLifterAtStart = reportedLifterRef.current;
    const wsSeqAtStart = heartRateWsSeqRef.current;
    const tonalSyncSeqAtStart = tonalSyncWsSeqRef.current;
    const sessionStateSeqAtStart = sessionStateWsSeqRef.current;
    const expSeqBefore = experimentalModesSeqRef.current;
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
        serverMode?: 'sync-hub' | 'kiosk';
        users: UserProfile[];
        exercises: Exercise[];
        templates: WorkoutTemplate[];
        sessionState: SharedSessionState;
        daemonConnected: boolean;
        tonalSyncConnected?: boolean;
        heartRate?: HeartRateLive | null;
        experimentalModesEnabled?: boolean;
        routineModes?: unknown;
      };
      if (bootstrapSeqRef.current !== seq) return;
      const nextServerMode = data.serverMode === 'sync-hub' ? 'sync-hub' : 'kiosk';
      serverModeRef.current = nextServerMode;
      setServerMode(nextServerMode);
      setUsers(data.users);
      currentExercises.current = data.exercises;
      setExercises(data.exercises);
      setExercisesLoaded(true);
      setTemplates(data.templates);
      // A session_state since this was asked for may be newer, and was applied as it came: this snapshot's session
      // (its workout and lifter) would undo it, its older lifter would drop the newer one's owed weight, and an older
      // snapshot's end (none yet) would clear a declaration made since for that session.
      if (sessionStateWsSeqRef.current === sessionStateSeqAtStart) {
        // Its lifter, if another, drops the owed step weight before it is committed (sessionLifterSeen).
        sessionLifterSeen(data.sessionState?.activeUserId);
        sessionSeenForOwedLoad(data.sessionState?.activeSessionId ?? null);
        applySharedSessionId(data.sessionState?.activeSessionId);
        setSessionState(data.sessionState);
        if (reportedLifterRef.current === reportedLifterAtStart) {
          reportedLifterRef.current = nextActiveLifterReport(reportedLifterRef.current, data.sessionState?.activeUserId);
        }
      }
      setDaemonConnected(data.daemonConnected);
      if (typeof data.tonalSyncConnected === 'boolean' && tonalSyncWsSeqRef.current === tonalSyncSeqAtStart) {
        setTonalSyncConnected(data.tonalSyncConnected);
      }
      if (data.heartRate !== undefined && heartRateWsSeqRef.current === wsSeqAtStart) {
        applyHeartRate(data.heartRate ?? null, false);
      }
      if (experimentalModesSeqRef.current === expSeqBefore) {
        setExperimentalModesEnabledState(Boolean(data.experimentalModesEnabled));
      }
      setRoutineModes(parseRoutineModes(data.routineModes));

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
  }, [applySharedSessionId, applyHeartRate, sessionSeenForOwedLoad, sessionLifterSeen]);

  const refreshUserHistory = useCallback(async (userId: string) => {
    if (!userId) return;
    const [prsResp, sessResp] = await Promise.all([
      fetch(`/api/prs/${encodeURIComponent(userId)}`),
      fetch(`/api/sessions?userId=${encodeURIComponent(userId)}`),
    ]);
    const records = prsResp.ok ? (await prsResp.json()) as PersonalRecord[] : undefined;
    if (records) setPersonalRecords(records);
    if (sessResp.ok) setSessions(await sessResp.json());
    return records;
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
    if (wsConnected && !exercisesLoaded) {
      void refreshBootstrap();
    }
  }, [wsConnected, exercisesLoaded, refreshBootstrap]);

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
      loadScreenPrefs(uid);
    }
  }, [activeUser?.id, activeProviderId, refreshUserHistory, refreshMusic, loadScreenPrefs]);

  // Both hosts send session and telemetry snapshots separately on connection.
  // Until both arrive, the previous socket's timer and weight are stale.
  const [restSnapshotReady, setRestSnapshotReady] = useState(false);
  const pauseKey = JSON.stringify(['swonal-rest', sessionState.activeSessionId, activeUser?.id]);
  const [pause, setPause] = useState<{ key: string; seconds: number }>();
  const pausedRest = pause?.key === pauseKey && !sessionState.restTimerEndsAt && !telemetry.weight_enabled
    ? pause.seconds : 0;
  useEffect(() => {
    if (!wsConnected || !restSnapshotReady) return;
    if (sessionState.restTimerEndsAt || telemetry.weight_enabled) {
      setPause(undefined);
      try { sessionStorage.removeItem(pauseKey); } catch { /* memory only */ }
      return;
    }
    try {
      const seconds = Number(sessionStorage.getItem(pauseKey));
      if (seconds > 0 && seconds <= 3600) setPause({ key: pauseKey, seconds });
    } catch { /* memory only */ }
  }, [pauseKey, wsConnected, restSnapshotReady, sessionState.restTimerEndsAt, telemetry.weight_enabled]);
  function rememberRest(seconds: number) {
    setPause(seconds ? { key: pauseKey, seconds } : undefined);
    try {
      if (seconds) sessionStorage.setItem(pauseKey, String(seconds));
      else sessionStorage.removeItem(pauseKey);
    } catch { /* memory only */ }
  }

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
  // The active lifter the server last reported, noted as each report comes in (before it renders), and how many
  // times it changed, so switchWeightStillDue can tell another client's pick, even one changed back.
  const reportedLifterRef = useRef<ActiveLifterReport>({ userId: null, changes: 0 });
  // The lifter's own weights sent (sendWs): one sent while a switch reads the records is newer than its load.
  const manualWeightSeqRef = useRef(0);
  // Changes of the shared session applied (applySharedSessionId): a workout started and ended, or a session changed
  // and back, while a switch reads the records still counts as a change.
  const sharedSessionChangesRef = useRef(0);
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
    let reconnecting = false;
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
        if (reconnecting) {
          // We may have missed attachment changes while disconnected.
          currentExercises.current = null;
          invalidateWorkoutData();
        }
        if (reconnecting || bootstrapStateRef.current.status === 'error') {
          void refreshBootstrapRef.current();
        }
        pingTimer = setInterval(() => {
          if (ws.readyState === WebSocket.OPEN) {
            ws.send(JSON.stringify({ type: 'ping' }));
          }
        }, 2000);
      };

      /**
       * A live reading of the command daemon (isCommandDaemonReading: its relayed frame, or a daemon_decision while a
       * paired kiosk's frames are shown) at message [messageSeq]: what it does to the step load owed here.
       */
      const owedLoadReading = (reading: OwedLoadFrame, messageSeq: number) => {
        // A step load owed since the weight was on goes out once live frames received after the refusal have
        // read the weight off with the board link up for a moment, while this socket and the server's daemon
        // link are up (OwedStepLoad). Flagged again: the daemon still refuses it if the weight came on since.
        const owed = owedStepLoad.frame(
          reading,
          workoutStartSeqRef.current,
          declarationLinkUpRef.current && ws.readyState === WebSocket.OPEN,
          performance.now(),
          messageSeq
        );
        if (owed && 'deliver' in owed) {
          // Each part names the request the daemon's load_applied for it echoes, if it sends one (load_acks).
          sendFlaggedStepLoad(ws, owed.deliver, owed.requests);
          // Part of it was dropped since (a lifter change, or someone set it): not all of it loads. Otherwise its
          // notice stays until it loaded (delivered below): the daemon may still refuse it.
          if (owed.partial) owedLoadDropped(true, false);
          return;
        }
        owedLoadEnded(owed);
      };

      /**
       * What a reading, a load_applied ([confirmed]) or a refusal did to a delivery's wait ([result]): it loaded (its
       * notice goes), only frames showed it, or it was dropped.
       */
      const owedLoadEnded = (owed: OwedFrameResult, confirmed = false) => {
        if (owed && 'delivered' in owed) {
          // It loaded, so its notice goes. Only the daemon's load_applied confirms it: that also clears a notice
          // saying an earlier delivery couldn't be confirmed.
          if (confirmed) owedLoadConfirmed();
          else clearOwedNotice();
        } else if (owed && 'unconfirmed' in owed) {
          // Only frames showed it (an older daemon's, or someone else's value after this client's was refused): not
          // known to be on the motor, and the lifter is told to check the weight. A frame never clears the notice.
          owedLoadUnconfirmed();
        } else if (owed && 'satisfied' in owed) {
          // Someone else set the owed attachment, which a frame shows for sure: nothing left to load, nothing wrong.
          clearOwedNotice();
        } else if (owed && 'dropped' in owed) {
          // Dropped. Also on a tapped Start or Finish (it moves the step on before its request goes out): if
          // that fails and the step stays, the lifter is told it won't load. A real step change clears it.
          owedLoadDropped(true, owed.dropped === 'link');
        }
      };

      let receivedSession = false;
      let receivedTelemetry = false;
      ws.onmessage = (event) => {
        if (closed || wsRef.current !== ws) return;
        const messageSeq = ++wsMessageSeqRef.current;
        try {
          const msg = JSON.parse(event.data);
          if (msg.type === 'telemetry') {
            const frame = msg as TelemetryFrame;
            // A frame the server replays from its cache (snapshot) is shown, but never counts reps,
            // plays cues or triggers the weight-off auto-log: it can be the startup default or out
            // of date (the kiosk treats it the same way).
            const repsBefore = setRepTrackerRef.current.setReps;
            const generationBefore = setRepTrackerRef.current.generation;
            // A paused set goes on from its held count (SetRepTracker).
            const continueBelow = continueBelowOf(
              pausedSetRef.current.exercise,
              pausedSetRef.current.inRoutine,
              repCueTarget(repCueTargetRef.current, loggedSetMarkRef.current, setKeyRef.current, generationBefore)
            );
            const setReps = trackSetReps(setRepTrackerRef.current, frame, setKeyRef.current, continueBelow);
            publishSetReps(setReps);
            intervalFrame.current(frame);
            if (!frame.snapshot) {
              // A frame's attachment never clears this client's declaration (see AccessoryDeclaration): with a
              // paired kiosk streaming, it can be the kiosk's view rather than the daemon's.
              // Only the command daemon's own frame counts for the owed step load (a paired kiosk's doesn't).
              if (isCommandDaemonReading(frame, daemonLinkIdRef.current)) owedLoadReading(frame, messageSeq);
              if (frame.weight_enabled && !prevWeightEnabledRef.current) {
                soundEngine.playWeightEngage();
              } else if (!frame.weight_enabled && prevWeightEnabledRef.current) {
                soundEngine.playWeightDisengage();
                weightOffCueAtRef.current = performance.now();
                // The V1 board already reads 0 in this disengage frame: use the held set count.
                if (setReps > 0) {
                  autoLogCallbackRef.current(setReps);
                }
              }
              if (frame.rep_count > prevRepCountRef.current) {
                // This frame may have started a new set: then it counts from 0.
                const previousReps =
                  setRepTrackerRef.current.generation === generationBefore ? repsBefore : 0;
                const target = repCueTarget(
                  repCueTargetRef.current,
                  loggedSetMarkRef.current,
                  setKeyRef.current,
                  setRepTrackerRef.current.generation
                );
                const cue = repCueFor(previousReps, setReps, target);
                if (cue === 'target_reached') {
                  soundEngine.playRepTargetReached();
                } else if (cue === 'closing_in') {
                  soundEngine.playRepClosingIn();
                } else {
                  soundEngine.playRepComplete();
                }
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
            if (!receivedTelemetry) {
              receivedTelemetry = true;
              if (receivedSession) setRestSnapshotReady(true);
            }
          } else if (msg.type === 'load_applied') {
            // The daemon's write of this client's flagged load returned (server-app sends it to its sender only):
            // a delivery's part it names loaded. A frame showing it first doesn't say so (OwedStepLoad.applied).
            owedLoadEnded(owedStepLoad.applied(msg.command, msg.request), true);
          } else if (msg.type === 'daemon_decision') {
            // The command daemon's own reading while a paired kiosk's frames are shown (server-app's daemonDecision).
            if (isCommandDaemonReading(msg, daemonLinkIdRef.current)) owedLoadReading(msg, messageSeq);
          } else if (msg.type === 'daemon_status') {
            setDaemonConnected(Boolean(msg.connected));
            stepLoadsSupportedRef.current = msg.stepLoads === true;
            if (msg.connected && msg.stepLoads !== true) {
              // Sent on this client's connect and whenever the server's daemon link comes back: a declaration
              // still held (or a clear that couldn't go out) goes out again. Not to a kiosk (stepLoads), which
              // declares the attachments it owes itself.
              declarationLinkUpRef.current = true;
              // Another daemon link than the one last seen up: it dropped while this client's socket was down, so
              // that drop is noted now, as if seen ([missedDaemonLinkDrop]).
              if (missedDaemonLinkDrop(daemonLinkIdRef.current, msg.daemonLinkId)) {
                accessoryDeclaration.linkDropped(true);
                // Nothing owed survives a link drop: the daemon that came back may have restarted.
                owedLoadDropped(owedStepLoad.clear(), true);
              }
              daemonLinkIdRef.current = typeof msg.daemonLinkId === 'string' ? msg.daemonLinkId : null;
              const declaration = accessoryDeclaration.reconnected();
              if (declaration) ws.send(JSON.stringify(declaration));
            } else {
              declarationLinkUpRef.current = false;
              daemonLinkIdRef.current = null;
              accessoryDeclaration.linkDropped(true);
              // The server's daemon link is down (or a kiosk holds step loads itself): nothing stays owed.
              owedLoadDropped(owedStepLoad.clear(), true);
            }
          } else if (msg.type === 'accessory_expectation') {
            // The daemon's reply to a declaration (any client's: the server relays it to all). NOT_OWNER: it
            // refused a clear naming an owner other than the declaration's, so that clear (if it is this client's
            // last clear, the one it names) is dropped, never sent again, unless the declaration it was refused for
            // wasn't saved (persisted false: then owed as an unsaved clear); nothing changed on the daemon.
            // A refusal with the declaration held saved may leave another owner's unsaved clear to send at once.
            if (msg.code === 'NOT_OWNER') {
              const retry = accessoryDeclaration.clearRefused(msg.owner, msg.request, msg.persisted);
              if (retry) ws.send(JSON.stringify(retry));
            } else accessoryDeclaration.replied(msg.expected_accessory, msg.persisted, msg.superseded, msg.request);
          } else if (msg.type === 'tonal_sync_status') {
            tonalSyncWsSeqRef.current += 1;
            setTonalSyncConnected(Boolean(msg.connected));
          } else if (msg.type === 'heart_rate') {
            applyHeartRate((msg.heartRate as HeartRateLive | null | undefined) ?? null, true);
          } else if (msg.type === 'step_load_status') {
            // Only the answer to this client's newest step load: an older one was replaced by it here. Except an
            // AUTO_UNKNOWN refusal of one sent for the step shown (stepLoadsForStepRef), which still holds.
            const status = msg as StepLoadStatus;
            const effect = stepLoadAnswerEffect(
              status,
              lastStepLoadIdRef.current,
              motorNoticeStepLoadIdRef.current,
              stepLoadsForStepRef.current
            );
            if (effect === 'clear') {
              // The newest load went out: a "loads when you turn the weight off" for it, or for one it replaced,
              // no longer holds. A refusal kept until the step changes (AUTO_UNKNOWN) stays: a newer load for the
              // same step (a lifter switch's, a weight alone) doesn't load all the refused one didn't.
              if (motorNoticeTimerRef.current) clearTimeout(motorNoticeTimerRef.current);
              motorNoticeTimerRef.current = null;
              motorNoticeStepLoadIdRef.current = null;
              setMotorNotice(motorNoticeStickyRef.current);
            } else if (effect) {
              showMotorNotice(effect.show, status.id, effect.untilStepChanges === true, effect.sentAtSeq);
            }
          } else if (msg.type === 'error') {
            if (msg.command === 'expect_accessory') {
              // The server had no daemon link to forward this client's declaration on: sent again once it has. (Whose
              // declaration a clear may remove is the daemon's call: its NOT_OWNER comes as an accessory_expectation.)
              if (msg.code === 'LINK_LOST') accessoryDeclaration.notSent();
              return;
            }
            // Any load refused because the motor link is down (this client's or not): nothing owed survives it.
            if (msg.code === 'LINK_LOST' && (msg.command === 'set_weight' || msg.command === 'set_accessory')) {
              owedLoadDropped(owedStepLoad.clear(), true);
            }
            // An owed load's delivery the motor didn't take for another reason than the weight being on (an error
            // naming no command, as for a weight outside the daemon's bounds, or another code): not loaded, never
            // sent again, and the lifter is told to set it.
            const otherError = msg.code !== 'ENGAGED' && msg.code !== 'LINK_LOST';
            if (otherError && msg.origin === undefined) {
              const part = msg.command === 'set_weight' || msg.command === 'set_accessory' ? msg.command : null;
              if (
                (part !== null || msg.command === undefined) &&
                owedStepLoad.deliveryFailed(part, workoutStartSeqRef.current, performance.now())
              ) {
                owedLoadFailed();
              }
            }
            let notice = refusalNotice(msg, lastLoadWasAppRef.current);
            // A step's load refused because the weight is on is owed for the step shown: it goes out once the
            // weight is off (OwedStepLoad), and the lifter is told so. A part a live frame already shows on the
            // motor (a step that keeps the weight, refused anyway under load, or someone else's write) has nothing
            // to load: an attachment it shows is set, but for a weight only that frame shows it, so the lifter is told
            // to check the weight. Only with
            // a daemon link id (server-app's daemon_status): an older kiosk serving this page sends none, and its
            // readings never count (isCommandDaemonReading), so the lifter is told to set it instead. And only with
            // a daemon that answers loads (load_acks, added after require_disengaged, so one that sends it honours
            // the flag): a delivery is a send of its own, and a daemon older than the flag would run it even if the
            // weight came on just before it, so with one that doesn't say so nothing is owed and the lifter sets it.
            if (
              notice === STEP_LOAD_REFUSED_WEIGHT_ON &&
              daemonLinkIdRef.current !== null &&
              owedStepLoad.answersLoads
            ) {
              const owed = owedStepLoad.refused(
                msg.command,
                msg.code,
                workoutStartSeqRef.current,
                performance.now(),
                messageSeq
              );
              // Unconfirmed: kept as a delivery's unconfirmed notice is, until dismissed or a delivery is confirmed.
              if (owed === 'owed') notice = STEP_LOAD_OWED_WEIGHT_ON;
              else if (owed === 'unconfirmed') notice = STEP_LOAD_UNCONFIRMED_REFUSED;
              else if (owed === 'applied') {
                notice = null;
                // It ended a delivery's wait for a part that waited for its load_applied (someone else set it first):
                // unconfirmed, as this one's own write never ran.
                owedLoadEnded(owedStepLoad.takeRefusalEnd());
              }
            }
            // A step's load refused (under load, or the link down): the lifter is told until the step changes, or
            // (owed) until it goes out; one only a frame shows, until it is dismissed or a delivery confirmed.
            if (notice) showMotorNotice(notice, null, isStepLoadRefusal(notice) || isUnconfirmedLoadNotice(notice));
            // A step's attachment refused: declared (until the step changes, the lifter picks one, or the workout
            // ends), so a Smart Handle / Bar press can't start the step on the old one.
            if (notice && isStepLoadRefusal(notice) && msg.command === 'set_accessory') {
              const declaration = accessoryDeclaration.stepAttachmentRefused();
              if (declaration) ws.send(JSON.stringify(declaration));
            }
          } else if (msg.type === 'session_state') {
            // Another lifter: an owed step weight was the previous one's. Dropped now, before a weight-off frame
            // handled ahead of the render could send it (the effect on the shown lifter covers other changes).
            // Compared with the lifter the server last named, not the one shown (that falls back to the first).
            sessionLifterSeen((msg.state as SharedSessionState | undefined)?.activeUserId);
            const nextSessionId = (msg.state as SharedSessionState | undefined)?.activeSessionId ?? null;
            sessionStateWsSeqRef.current += 1;
            sessionSeenForOwedLoad(nextSessionId);
            applySharedSessionId(nextSessionId);
            setSessionState(msg.state);
            if (!receivedSession) {
              receivedSession = true;
              if (receivedTelemetry) setRestSnapshotReady(true);
            }
            reportedLifterRef.current = nextActiveLifterReport(
              reportedLifterRef.current,
              (msg.state as SharedSessionState | undefined)?.activeUserId
            );
          } else if (msg.type === 'workout_queued') {
            setSessionState((prev) => ({ ...prev, queuedWorkout: msg.workout }));
          } else if (msg.type === 'safety_event') {
            // A Smart Handle / Bar engage the daemon held (ACCESSORY_PENDING, STEP_LOAD_PENDING, OFF_TONAL_STEP,
            // MODE_SWITCH_IN_PROGRESS): held, not cut, so no banner or cutout cue, as on the kiosk; the lifter is told
            // why. (A held press whose weight off the daemon couldn't confirm comes as HELD_PRESS_NOT_CONFIRMED_OFF,
            // a cutout.)
            const held = heldButtonEngageNotice(msg, accessoryDeclaration.current);
            if (held) {
              showMotorNotice(held);
              return;
            }
            setSafetyEvent({
              reason: String(msg.reason || 'SAFETY_CUTOUT'),
              delta: typeof msg.delta === 'number' ? msg.delta : undefined,
              timestamp: Date.now(),
            });
            soundEngine.playSafetyCutout(activeProviderIdRef.current, activeUserIdRef.current);
          } else if (msg.type === 'experimental_modes_updated') {
            if (typeof msg.enabled === 'boolean') {
              experimentalModesSeqRef.current += 1;
              setExperimentalModesEnabledState(msg.enabled);
            } else {
              void refreshBootstrapRef.current();
            }
          } else if (
            msg.type === 'users_updated' ||
            msg.type === 'user_updated' ||
            msg.type === 'templates_updated' ||
            msg.type === 'exercises_updated'
          ) {
            if (msg.type === 'templates_updated' || msg.type === 'exercises_updated') invalidateWorkoutData();
            void refreshBootstrapRef.current();
          } else if (msg.type === 'themes_updated') {
            setThemesRevision((n) => n + 1);
          } else if (msg.type === 'music_updated') {
            if (activeUserIdRef.current) {
              void refreshMusicRef.current(activeUserIdRef.current, activeProviderIdRef.current);
            }
          } else if (msg.type === 'demo_pip_updated' && typeof msg.userId === 'string') {
            setDemoPipMap((prev) => ({
              ...prev,
              [msg.userId as string]: Boolean(msg.enabled),
            }));
          } else if (
            msg.type === 'screen_prefs_updated' &&
            typeof msg.userId === 'string' &&
            isWorkoutScreenPrefs(msg.screenPrefs)
          ) {
            const prefs = msg.screenPrefs;
            const uid = msg.userId as string;
            // An echo of this Companion's own save in progress would jump the buttons back: skipped.
            if (screenPrefsSaversRef.current[uid]?.onRemote(prefs) ?? true) {
              setScreenPrefsMap((prev) => ({ ...prev, [uid]: prefs }));
            }
          } else if (msg.type === 'set_logged' || msg.type === 'partner_rotated') {
            const current = loggedSetMatchRef.current;
            if (
              msg.type === 'set_logged' &&
              isLoggedForCurrentSet(msg.setLog, current.sessionId, current.exerciseId)
            ) {
              // Another client (or this one) logged the current set: its held reps are used up,
              // and an open "No reps counted" prompt for it would log it a second time.
              resetSetReps();
              loggedSetMarkRef.current = {
                setKey: setKeyRef.current,
                generation: setRepTrackerRef.current.generation,
              };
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
        if (wsRef.current !== ws) return;
        reconnecting = true;
        setRestSnapshotReady(false);
        setWsConnected(false);
        declarationLinkUpRef.current = false;
        accessoryDeclaration.linkDropped();
        // This client's link is gone: nothing stays owed (a reconnect would need fresh telemetry anyway).
        owedLoadDropped(owedStepLoad.clear(), false);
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

  /**
   * The % a weight change in [profile] starts from when its caller names none: in the shown mode, the % asked for the
   * shown load if this client set it (askedPctForShown: a trimmed extra comes back as the base goes down); else the
   * % shown. Callers that name a % (the modifier buttons, a mode change) start from what they show.
   */
  const weightChangePct = useCallback(
    (profile: DynamicMode, modifierPct: number | undefined): number =>
      modifierPct ??
      (profile === telemetry.profile_mode
        ? askedPctForShown(lastSentLoadRef.current, telemetry)
        : telemetry.modifier_pct),
    [telemetry]
  );

  // Motor Actions: the lifter's own changes. The server refuses them while the weight is on (the lifter is told).
  const setWeight = useCallback(
    (weightLb: number, profile: DynamicMode = telemetry.profile_mode, pct?: number): boolean => {
      // A move done off the Tonal: only the motor's lowest weight, in standard, flagged. A step weight owed since the
      // weight was on is that lowest weight too, so it stays owed (it goes out once the weight is off): cancelling it
      // here, with this send refused under load, would leave the previous step's weight as the motor's. For the same
      // reason the last load stays the app's: a step load still waiting for its answer (the lowest weight too) is
      // owed if refused under load, as it would be without this tap.
      if (isOffTonal(activeExercise)) {
        showMotorNotice(OFF_TONAL_MOTOR_LOWEST);
        return sendWs(setWeightMessage(OFF_TONAL_WEIGHT_LB, 'standard', 0, true));
      }
      const modifierPct = weightChangePct(profile, pct);
      lastLoadWasAppRef.current.set_weight = false;
      // The lifter's own weight cancels a step weight owed since the weight was on.
      owedLoadEmptied(owedStepLoad.lifterPicked('set_weight'));
      const sent = sendWs(setWeightMessage(weightLb, profile, modifierPct));
      if (sent) noteWeightClamp(weightLb, profile, modifierPct);
      return sent;
    },
    [
      sendWs,
      owedStepLoad,
      owedLoadEmptied,
      noteWeightClamp,
      weightChangePct,
      telemetry.profile_mode,
      activeExercise,
      showMotorNotice,
    ]
  );

  // A coach suggestion the lifter tapped: flagged, so the motor refuses it under load even when this client's
  // telemetry still reads the weight off.
  const setCoachWeight = useCallback(
    (weightLb: number, profile: DynamicMode = telemetry.profile_mode, pct?: number): boolean => {
      // A move done off the Tonal: a coach load is refused, nothing sent (the motor stays at its lowest weight), so the
      // last load sent stays what it was (a step load still waiting for its answer keeps its classification).
      if (isOffTonal(activeExercise)) {
        showMotorNotice(OFF_TONAL_MOTOR_LOWEST);
        return false;
      }
      const modifierPct = weightChangePct(profile, pct);
      lastLoadWasAppRef.current.set_weight = false;
      const sent = sendWs(setWeightMessage(weightLb, profile, modifierPct, true));
      if (sent) noteWeightClamp(weightLb, profile, modifierPct);
      return sent;
    },
    [sendWs, noteWeightClamp, weightChangePct, telemetry.profile_mode, activeExercise, showMotorNotice]
  );

  // A safety notice is cleared only once the request went out: one that couldn't be sent leaves it showing, and
  // says the connection is down.
  const toggleWeight = useCallback((): boolean => {
    // A move done off the Tonal: never a toggle, which turns the weight on when it reads off. A WEIGHT OFF goes out
    // instead (never refused, and it still turns the weight off if this client's telemetry is stale while the
    // motor is on), and with the weight reading off the lifter is told why nothing engaged.
    if (isOffTonal(activeExercise)) {
      const off = sendWs({ type: 'disable_weight' });
      if (!off) showMotorNotice(NOT_CONNECTED);
      else if (!telemetry.weight_enabled) showMotorNotice(OFF_TONAL_WEIGHT_ON_REFUSED);
      else setSafetyEvent(null);
      return off;
    }
    const sent = sendWs({ type: 'toggle_weight' });
    if (sent) setSafetyEvent(null);
    else showMotorNotice(NOT_CONNECTED);
    return sent;
  }, [sendWs, showMotorNotice, activeExercise, telemetry.weight_enabled]);

  const setWeightEnabled = useCallback(
    (enabled: boolean): boolean => {
      if (enabled && isOffTonal(activeExercise)) {
        showMotorNotice(OFF_TONAL_WEIGHT_ON_REFUSED);
        return false;
      }
      const sent = sendWs({ type: enabled ? 'enable_weight' : 'disable_weight' });
      if (sent) setSafetyEvent(null);
      else showMotorNotice(NOT_CONNECTED);
      return sent;
    },
    [sendWs, showMotorNotice, activeExercise]
  );

  // Sends ([send], else setWeight) the change [pickFor] makes to the shown mode; returns the pick, or false if unsent.
  const changeMode = useCallback(
    (pickFor: (current: string, currentPct: number, canCombine: boolean) => ModePick, send = setWeight): ModePick | false => {
      const canCombine = canCombineModes(daemonCompositeModes, telemetry.profile_mode);
      const pick = pickFor(telemetry.profile_mode, telemetry.modifier_pct, canCombine);
      return send(telemetry.target_weight_lb, pick.mode, pick.modifierPct) === false ? false : pick;
    },
    [daemonCompositeModes, setWeight, telemetry.modifier_pct, telemetry.profile_mode, telemetry.target_weight_lb]
  );

  /** The coach's, voice's and "Enable Spotter"'s mode change (coachModePick): an assist turns on, never off. */
  const setWeightMode = useCallback(
    (mode: DynamicMode, send?: typeof setWeight) =>
      changeMode((current, pct, canCombine) => coachModePick(current, pct, mode, canCombine), send),
    [changeMode]
  );

  /** A mode pill tapped (pillModePick): with combining, a weight mode keeps the assist and a lit one turns off. */
  const tapModePill = useCallback(
    (pill: string) => changeMode((current, pct, canCombine) => pillModePick(current, pct, pill, canCombine)),
    [changeMode]
  );

  const setAccessory = useCallback(
    (accessory: AccessoryType) => {
      lastLoadWasAppRef.current.set_accessory = false;
      // The lifter's choice: a declaration this client holds moves to the pick, before the pick goes out.
      sendDeclaration(accessoryDeclaration.lifterPicked(accessory));
      // It cancels a step attachment owed since the weight was on.
      owedLoadEmptied(owedStepLoad.lifterPicked('set_accessory'));
      // Flagged: a remote pick changes the attachment only while the weight is off, and is refused under load
      // instead of turning the weight off (only the kiosk touchscreen's own pick does that).
      sendWs(setAccessoryMessage(accessory, true));
    },
    [sendWs, sendDeclaration, accessoryDeclaration, owedStepLoad, owedLoadEmptied]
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
      // With the socket closed the switch itself can't be sent: change nothing, and say so.
      if (wsRef.current?.readyState !== WebSocket.OPEN) {
        showMotorNotice(NOT_CONNECTED);
        return;
      }
      // Chosen here before the server says so: a set log still out for the previous lifter owes nothing for this one.
      lifterChosen(userId);
      // Taken after that, so only a later change drops this lifter's suggested weight: another lifter chosen while the
      // records load, or a stale report of the previous one that the server's confirmation hasn't followed yet.
      const lifterSeq = lifterChangeSeqRef.current;
      // The lifter the server reports active as the switch goes out: one it reports later, other than this one,
      // another client picked, and the weight is theirs (switchWeightStillDue).
      const activeAtSwitch = reportedLifterRef.current;
      sendWs({ type: 'set_active_user', userId });
      // A step, exercise or workout change made while the records load moves this on: its weight is for an
      // exercise no longer shown, and as a step load it would replace that change's newer one.
      const seq = workoutStartSeqRef.current;
      const switchSeq = ++switchUserSeqRef.current;
      const manualWeightSeq = manualWeightSeqRef.current;
      // A workout another client starts or ends meanwhile (the shared session changes) is newer too.
      const sessionChangesAtSwitch = sharedSessionChangesRef.current;
      // A records read that fails doesn't stop the switch's weight: a routine step's load needs none of it.
      // A legacy host computes AUTO here, before React necessarily renders the new records.
      const records = await refreshUserHistory(userId).catch(() => undefined);
      const target = users.find((u) => u.id === userId);
      // Never substitute a Free Lift suggestion while the installed routine is hidden.
      if (installedSession.current && (!currentStep || installedSession.current !== sharedSessionIdRef.current)) return;
      if (target && activeExercise) {
        // In a routine, the step's own load for this lifter, as Next and Prev load it (its weight, mode and %, or
        // their AUTO weight on a kiosk); in a free lift, 85% of their best on the exercise, in the mode shown.
        let load: WeightLoad | null = null;
        if (currentStep && !canLoadExercise(activeExercise, currentStep.accessory)) {
          showMotorNotice(LOAD_NOT_SENT);
          return;
        }
        if (currentStep) {
          load = routineStepLoad(currentStep);
        } else {
          const prsResp = await fetch(`/api/prs/${encodeURIComponent(userId)}`);
          const prs = prsResp.ok ? ((await prsResp.json()) as PersonalRecord[]) : [];
          const matchedPr = prs.find((p) => p.exerciseId === activeExercise.id);
          if (matchedPr) {
            const suggested = Math.max(
              MIN_WEIGHT_LB,
              Math.min(currentMachineMaxLb(), Math.round((matchedPr.maxWeightLb * 0.85) / 5) * 5)
            );
            // In the mode shown, from the % asked for the shown load (askedPctForShown), as a weight change is.
            load = {
              weightLb: suggested,
              mode: telemetry.profile_mode,
              modifierPct: askedPctForShown(lastSentLoadRef.current, {
                target_weight_lb: telemetry.target_weight_lb,
                profile_mode: telemetry.profile_mode,
                modifier_pct: telemetry.modifier_pct,
              }),
            };
          }
        }
        // A move done off the Tonal: only the motor's lowest weight, whatever the step or the records say.
        load = loadForExercise(activeExercise, load);
        if (
          load &&
          seq === workoutStartSeqRef.current &&
          switchSeq === switchUserSeqRef.current &&
          manualWeightSeq === manualWeightSeqRef.current &&
          sessionChangesAtSwitch === sharedSessionChangesRef.current &&
          switchWeightStillDue(userId, activeAtSwitch, reportedLifterRef.current)
        ) {
          const sameStepLoads = stepLoadsForStepRef.current;
          // For this lifter only: a kiosk drops it if another lifter is active by the time it arrives.
          const asked = sendStepIntent(null, load, userId, lifterSeq, undefined, records);
          // The same step: a refusal of a load it followed still speaks for this step, and so does one of the switch's
          // own (an AUTO step's, for this lifter), counted as the step's loads are so it clears with the next step
          // change. Only when a step load went out (it started the list again): a flagged load or a Sync Hub's no-op
          // leaves the list as it was.
          if (asked && stepLoadsForStepRef.current !== sameStepLoads) {
            stepLoadsForStepRef.current = stepLoadsWithSwitchLoad(
              stepLoadsForStepRef.current,
              sameStepLoads,
              appLoadSeqAtStepChangeRef.current
            );
          }
          // The socket closed while the lifter's records were fetched: the switch went, its weight didn't.
          if (!asked) showMotorNotice(LOAD_NOT_SENT);
        }
      }
    },
    [
      sendWs,
      refreshUserHistory,
      users,
      activeExercise,
      currentStep,
      sendStepIntent,
      showMotorNotice,
      telemetry.profile_mode,
      telemetry.modifier_pct,
      telemetry.target_weight_lb,
      lifterChosen,
    ]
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
      sendWs({ type: 'set_partner_mode', enabled, partnerUserIds: partnerIds,
        expectedActiveUserId: enabled ? partnerIds?.[0] : undefined });
    },
    [sendWs]
  );

  // Workout Routine & Logging
  const selectFreeExercise = useCallback(
    // Whether it was asked for (false: the socket is closed, and a notice says so).
    (exercise: Exercise): boolean => {
      // With the socket closed the exercise's load can't be asked for: change nothing rather than show an
      // exercise whose attachment and weight never come.
      if (wsRef.current?.readyState !== WebSocket.OPEN) {
        showMotorNotice(NOT_CONNECTED);
        return false;
      }
      workoutStartSeqRef.current += 1;
      unverifiedSession.current = null;
      installedSession.current = null;
      setRoutineSessionId(null);
      setActiveTemplateName(null);
      setRoutineSteps([]);
      setCurrentStepIdx(0);
      setSelectedExerciseId(exercise.id);
      freeLiftExerciseOwnedRef.current = true;
      const pr = personalRecords.find((p) => p.exerciseId === exercise.id);
      const suggested = pr
        ? Math.max(MIN_WEIGHT_LB, Math.min(currentMachineMaxLb(), Math.round((pr.maxWeightLb * 0.85) / 5) * 5))
        : null;
      // A suggested load keeps Spotter or Burnout on (freeLiftMode); with none, no load or mode is sent (the
      // attachment still is).
      const mode = freeLiftMode(telemetry.profile_mode);
      // For the lifter shown (whose records these are): the kiosk drops it if another lifter is active by then.
      sendStepIntent(
        exercise.accessory,
        loadForExercise(exercise, suggested !== null ? { weightLb: suggested, mode, modifierPct: 0 } : null),
        activeUser?.id
      );
      return true;
    },
    [activeUser?.id, personalRecords, sendStepIntent, showMotorNotice, telemetry.profile_mode]
  );

  const startWorkoutTemplate = useCallback(
    async (
      template: Pick<WorkoutTemplate, 'id' | 'name' | 'blocks'> & { userId?: string },
      replaceQueueOnHub = false
    ): Promise<WorkoutStartOutcome> => {
      if (requiresProgramTargets(template.blocks) && !programsAvailable) {
        showMotorNotice('Connect to a trainer or server with program support to start this workout.');
        return 'failed';
      }
      if (requiresProgramTargets(template.blocks) && !hasCompleteProgramTargets(template.blocks)) {
        showMotorNotice('This workout has incomplete per-set targets. Refresh the program before starting.');
        return 'failed';
      }
      if (currentExercises.current !== exercises || template.blocks.some(block => block.items.some(item =>
        !canLoadExercise(exercises.find(ex => ex.id === item.exerciseId), item.accessory)))) {
        showMotorNotice('A movement or attachment is unavailable. Refresh before starting this workout.');
        return 'superseded';
      }
      const targetUserId = template.userId || activeUser?.id;
      if (!targetUserId) return 'failed';
      // With the socket closed the first step's load can't be asked for (nothing resends it): start nothing
      // rather than show a workout whose attachment and weight never come.
      if (wsRef.current?.readyState !== WebSocket.OPEN) {
        showMotorNotice(NOT_CONNECTED);
        return 'failed';
      }

      // Moved on before anything is awaited, as main did: a pick made while the start is out (the exercise library,
      // a voice change) is newer, and the start then leaves it alone; a set log already waiting doesn't advance.
      const seq = ++workoutStartSeqRef.current;
      const switchSeq = switchUserSeqRef.current;
      const templateSeq = workoutRevision();
      // Lifter changes counted before the start is out: another lifter chosen while it is (not the one it starts for,
      // which the server makes active) means its first step's weight is never loaded or owed for them.
      const lifterSeq = lifterChangeSeqRef.current;
      // Count identity changes, not repeated reports of the pre-start session.
      const sessionChangesAtStart = sharedSessionChangesRef.current;
      // The queued workout shown when the start was tapped: cleared once the start is accepted, by its queuedAt, so a
      // workout queued while the start was out (by another client or the coach) stays queued.
      const queuedWhenTapped = sessionState.queuedWorkout;
      // The server starts the workout or refuses it (a kiosk refuses while the weight may be on): nothing changes
      // here until it has said yes, and a refusal is shown as the server worded it.
      setBusy('start');
      startsInFlightRef.current += 1;
      let resp: Response | null = null;
      let verifiedRevision: number | null = templateSeq;
      let body: unknown = null;
      try {
        resp = await fetch('/api/sessions', {
          method: 'POST',
          headers: { 'Content-Type': 'application/json', 'X-Swonal-Program-Targets': '1' },
          body: JSON.stringify({ userId: targetUserId, templateId: template.id }),
        });
        body = await resp.json().catch(() => null);
      } catch {
        resp = null;
      }
      try {
        if (templateSeq !== workoutRevision() && seq === workoutStartSeqRef.current) {
          verifiedRevision = await verifyWorkoutRevision(targetUserId, template, exercises, () =>
            seq === workoutStartSeqRef.current && switchSeq === switchUserSeqRef.current &&
            wsRef.current?.readyState === WebSocket.OPEN &&
            startOwnerMatches(targetUserId, chosenLifterRef.current, lifterChangeSeqRef.current - lifterSeq, false));
        }
      } finally {
        startsInFlightRef.current -= 1;
        setBusy(null);
      }
      const ownerMatches = startOwnerMatches(targetUserId, chosenLifterRef.current,
        lifterChangeSeqRef.current - lifterSeq, switchUserSeqRef.current !== switchSeq);
      if ((!resp || !resp.ok) && (seq !== workoutStartSeqRef.current || !ownerMatches ||
          verifiedRevision !== workoutRevision())) return 'superseded';
      if (!resp) {
        // No answer: the server may have started it anyway, and its session_state then brings the workout in.
        showMotorNotice(START_UNREACHABLE);
        return 'failed';
      }
      if (!resp.ok) {
        showMotorNotice(startFailedNotice(resp.status, body));
        return 'failed';
      }
      const session = body as WorkoutSession | null;
      if (session?.id) noteOwnSession(ownSessionChangesRef.current, 'started', session.id);
      // A real replacement (including a start followed by an end) supersedes
      // this response. A repeated snapshot of the prior session does not.
      if (session?.id && sharedSessionChangesRef.current === sessionChangesAtStart) {
        // A bootstrap requested before acceptance must not roll the start back.
        sessionStateWsSeqRef.current += 1;
        applySharedSessionId(session.id);
      }
      // The lifter moved on while it was out: the server started it (its session_state brings the session in), but
      // this client keeps the newer pick and asks for no load.
      if (seq !== workoutStartSeqRef.current || !ownerMatches) return 'superseded';
      if (!sessionMatchesStart(session?.id, sharedSessionIdRef.current)) return 'superseded';
      if (verifiedRevision !== workoutRevision()) {
        unverifiedSession.current = session?.id ?? null;
        if (session?.id) setSessionState(prev => ({ ...prev, activeSessionId: session.id }));
        showMotorNotice('Workout details changed during start. Check the trainer before lifting.');
        return 'superseded';
      }
      // Moved on again as the new routine goes in: a set logged on the old routine while the start was out, whose
      // reply comes after this, then doesn't advance the new routine with the old one's step or ask for its load.
      // Sets logged on the new routine read the seq when they start, so they still advance.
      workoutStartSeqRef.current += 1;

      // The Home Server replaces the queue when it accepts the Companion's separate
      // queue request. Clearing it here loses the old workout if that request fails.
      if (queuedWhenTapped && !replaceQueueOnHub) {
        sendWs(
          queuedWhenTapped.queuedAt
            ? { type: 'clear_queued_workout', queuedAt: queuedWhenTapped.queuedAt }
            : { type: 'clear_queued_workout' }
        );
      }
      const steps = flattenTemplateBlocks(template.blocks, oneSideLookup(exercises));
      unverifiedSession.current = null;
      installedSession.current = session?.id ?? null;
      setRoutineSessionId(installedSession.current);
      setActiveTemplateName(template.name);
      setRoutineSteps(steps);
      setCurrentStepIdx(0);
      freeLiftExerciseOwnedRef.current = false;
      if (session?.id) setSessionState((prev) => ({ ...prev, activeSessionId: session.id }));
      if (steps[0]) {
        const firstStep = steps[0];
        setSelectedExerciseId(firstStep.exerciseId);
        const ex = exercises.find((e) => e.id === firstStep.exerciseId);
        // For the lifter the workout was started for: dropped if another lifter is active by the time it arrives.
        const asked = sendStepIntent(
          ex ? resolveAccessory(ex.accessory, firstStep.accessory) : null,
          loadForExercise(ex, routineStepLoad(firstStep, steps.length)),
          targetUserId,
          lifterSeq,
          // The workout this reply started: its session_state may not be here yet.
          session?.id ?? null
        );
        // The socket closed while the server started it: the workout stands, its first load wasn't asked for.
        if (!asked) showMotorNotice(LOAD_NOT_SENT);
        sendWs({ type: 'reset_reps' });
        resetSetReps();
      }
      return 'started';
    },
    [
      activeUser?.id,
      programsAvailable,
      exercises,
      sessionState.queuedWorkout,
      sendWs,
      sendStepIntent,
      showMotorNotice,
      resetSetReps,
      applySharedSessionId,
    ]
  );

  /**
   * Finishes the workout: the server marks [sessionId] completed (finishing one already finished is a no-op
   * there, so a retry is safe), and only then does this client leave the routine and show the summary. A finish
   * that fails keeps the workout, so the lifter can try again. [loadAccessory]: ask for the exercise's own
   * attachment back after a routine (not on a partner rotation, where the next lifter may already be lifting).
   * Nothing here turns the weight off. True when the workout was finished.
   */
  const completeWorkout = useCallback(
    async (sessionId: string | null, loadAccessory: boolean): Promise<boolean> => {
      // Moved on before anything is awaited: a set log already waiting on its reply then doesn't advance the
      // routine and ask for the next step's load after this finish (which would leave this client on that step
      // with no summary). If the finish fails, the workout stays on the step that set was logged at.
      const seq = ++workoutStartSeqRef.current;
      const wasInRoutine = routineSteps.length > 0;
      // The lifter finishing: the kiosk drops the attachment asked for below if another lifter is active by then.
      const lifterId = activeUser?.id;
      // With a session, the server ends its rest timer itself, and only if it takes the finish and that session is
      // still the active one: the skip names no session, so sent here it would clear the timer of a workout that a
      // refused or stale finish leaves running.
      if (!sessionId) sendWs({ type: 'skip_rest_timer' });
      let completed: WorkoutSession | null = null;
      if (sessionId) {
        setBusy('finish');
        finishesInFlightRef.current += 1;
        const finishedBefore = finishedHereRef.current;
        finishedHereRef.current = sessionId;
        let resp: Response | null = null;
        // Read before the guards drop: a Next or a set log in between would move the routine on, and the finish
        // the server took would then leave this client on a finished workout with no summary.
        let body: unknown = null;
        try {
          resp = await fetch(`/api/sessions/${encodeURIComponent(sessionId)}/complete`, { method: 'POST' });
          body = await resp.json().catch(() => null);
        } catch {
          resp = null;
        } finally {
          finishesInFlightRef.current -= 1;
          setBusy(null);
        }
        if ((!resp || !resp.ok) && finishedHereRef.current === sessionId) {
          // Not taken (or not known to be): a session update ending it later is another client's finish.
          finishedHereRef.current = finishedBefore;
          // One that came while it was out already ended it: cleared as that update would have, unless this client
          // moved on meanwhile (another workout or exercise, whose own declaration stands).
          if (skippedEndRef.current === sessionId && seq === workoutStartSeqRef.current) {
            sendDeclaration(accessoryDeclaration.workoutEnded());
            // A lost response may also mean the finish committed. Reconcile the
            // provisional end even if no further session broadcast arrives.
            if (sharedSessionIdRef.current === null) void refreshBootstrapRef.current();
          }
        }
        if (skippedEndRef.current === sessionId) skippedEndRef.current = null;
        if (!resp) {
          showMotorNotice(FINISH_UNREACHABLE);
          return false;
        }
        if (!resp.ok) {
          showMotorNotice(finishFailedNotice(resp.status, body));
          return false;
        }
        completed = body as WorkoutSession | null;
        noteOwnSession(ownSessionChangesRef.current, 'finished', sessionId);
      }
      // Settled for every finish the server took, also one this client moved on from: its PRs never show in a
      // later workout's summary, and the routine list gets its last-done date. Only this session's PRs: one logged
      // into another session (a set logged while this finish was out, or a workout started after a failed finish)
      // stays for that session's own summary. A failed finish returned above and keeps its PRs for a retry.
      const { prs: sessionPrs, rest: otherSessionsPrs } = takeSessionPrs(sessionPrsRef.current, sessionId);
      sessionPrsRef.current = otherSessionsPrs;
      if (completed) setTemplates((prev) => applyCompletedSession(prev, completed));
      // Finished, but this client moved on meanwhile (another workout or exercise): leave what it shows alone.
      if (seq !== workoutStartSeqRef.current) return true;
      workoutStartSeqRef.current += 1;
      // The workout is left: an attachment one of its steps owed is no longer shown, so its declaration is cleared
      // (the exercise's own attachment asked for below is declared again only if it is refused).
      sendDeclaration(accessoryDeclaration.workoutEnded());
      // Nor is a step load the workout owed sent once the weight is off (the step change drops it too).
      owedStepLoad.clear();
      // Back to a free lift: the exercise's own attachment instead of the routine item's pick. A free-lift
      // session keeps whatever attachment the lifter chose. Not once another client started a newer workout while
      // this finish was out (its session_state came first): that workout's first step's load stands.
      const replacedElsewhere =
        sessionId !== null && sharedSessionIdRef.current !== null && sharedSessionIdRef.current !== sessionId;
      if (
        loadAccessory && wasInRoutine && activeExercise && !replacedElsewhere &&
        !sendStepIntent(activeExercise.accessory, null, lifterId, undefined, null)
      ) {
        showMotorNotice(LOAD_NOT_SENT);
      }
      unverifiedSession.current = null;
      installedSession.current = null;
      setRoutineSessionId(null);
      setActiveTemplateName(null);
      setRoutineSteps([]);
      setCurrentStepIdx(0);
      resetSetReps();
      if (completed) setLastCompletedWorkoutSummary(buildWorkoutSummary(completed, sessionPrs));
      return true;
    },
    [
      routineSteps,
      activeExercise,
      activeUser?.id,
      sendWs,
      sendStepIntent,
      sendDeclaration,
      accessoryDeclaration,
      owedStepLoad,
      showMotorNotice,
      resetSetReps,
    ]
  );

  const logCompletedSet = useCallback(
    async (
      repsOverride?: number,
      rpe?: number | null,
      /** From the "No reps counted" prompt: the set that opened it; only logged while it is current. */
      expected?: { generation: number; workoutSeq: number }
    ): Promise<LogSetResult> => {
      if (unverifiedSession.current && unverifiedSession.current === sharedSessionIdRef.current) {
        showMotorNotice('Select the current workout or a Free Lift exercise before logging.');
        return 'not_logged';
      }
      if (!activeUser || !activeExercise) return 'not_logged';
      // A pending start blocks advancing, not saving reps for the still-active set.
      // Never open a competing Free Lift session or log under a replacement.
      if (currentStep
        ? !canLogRoutineSet(installedSession.current, sessionState.activeSessionId, sharedSessionIdRef.current)
        : installedSession.current !== null || startsInFlightRef.current > 0) return 'not_logged';
      // A finish is out (the routine is still shown, so a weight-off auto-log or a voice "complete set" can get
      // here): a set posted now could be stored after the server took the finish, in the finished workout but not
      // in its summary. Not logged; its reps stay held, so it can still be logged on this step if the finish fails.
      if (finishesInFlightRef.current > 0) return 'not_logged';
      // Who lifted it, taken before any await: the next step's load is for them only.
      const lifterId = activeUser.id;
      // Lifter changes counted so far: one before the next step's load is recorded means it isn't owed for whoever
      // is chosen then. Already one if another lifter was chosen than the one this set is logged for (a switch
      // here, or one the server named, not rendered yet).
      const chosen = chosenLifterRef.current;
      const lifterSeq = chosen === null || chosen === lifterId ? lifterChangeSeqRef.current : -1;
      // The set this log is for: the prompt's, or the current one now (taken before any await, and in
      // the same tick as completeSet's single-flight key). If it ends while a request runs (another
      // client logs it, a routine starts, the exercise changes), this log applies nothing.
      const isSameSet = setLogGuard(setRepTrackerRef.current, workoutStartSeqRef, expected);
      // The count this log takes: cleared once it's stored unless the tracker was reset meanwhile.
      const isSameCount = repCountGuard(setRepTrackerRef.current, expected);
      // The routine this set belongs to: if another starts (or this one moves on) while the set is
      // logged, its result mustn't advance or set the attachment and weight over the newer one.
      const routineSeq = workoutStartSeqRef.current;

      // The held set count, not telemetry.rep_count: the V1 board zeroes that when the weight turns off.
      const countedReps = setRepTrackerRef.current.setReps;
      // Read with it: how many of them came before a pause.
      const pausedReps = setRepTrackerRef.current.pausedReps;
      const decision = decideRepsToLog(repsOverride, countedReps, currentStep?.targetReps, isTimedOnly(currentStep));
      if (decision.kind === 'confirm') {
        // Nothing counted and no explicit count: never log a guessed rep count; ask instead. The
        // weight stays as it is: the prompt has its own Weight Off button, since it is a modal
        // <dialog> that makes the page's one unreachable.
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
      // The Free Lift side tag's side for this set (null in a routine, or on a move that isn't one-side).
      const loggedFreeLiftSide = currentStep ? null : freeLiftSetSide(activeExercise, freeLiftSide);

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

      // Off the Tonal: the step's own weight (the one picked up); the motor only had its lowest. Worked out once, for
      // the log and the workout summary's PR alike.
      const loggedWeight = loggedWeightLb(activeExercise, currentStep, telemetry.target_weight_lb);
      const resp = await fetch(`/api/sessions/${encodeURIComponent(sessionId)}/sets`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
          userId: activeUser.id,
          exerciseId: activeExercise.id,
          setNumber: currentStep?.setNumber ?? 1,
          // Off the Tonal: in standard (see loggedWeight).
          mode: isOffTonal(activeExercise) ? 'standard' : telemetry.profile_mode,
          modifierPct: isOffTonal(activeExercise) ? 0 : telemetry.modifier_pct,
          weightLb: loggedWeight,
          repsCompleted,
          rpe: rpe ?? null,
          // The step's rest; left out in a free lift (the kiosk then uses the lifter's Default Rest).
          ...restFieldForStep(currentStep),
          // The routine's plan for this set (in a free lift only the side tag, on a one-side move).
          ...setPlanForStep(currentStep, activeExercise.id, loggedFreeLiftSide),
          // The step this set is followed by, for a Work-In partner's load (none on the last step or in a free lift).
          ...nextStepFieldForLog(currentStep ? routineSteps[currentStepIdx + 1] : null),
          // The AUTO step it was lifted on, for a kiosk's memory of the lifter's AUTO weight (none on a fixed step).
          ...autoStepFieldForLog(currentStep, activeExercise.id, pausedReps),
        }),
      });

      if (!resp.ok) return 'not_logged';
      // Logged (counted, entered or auto-logged): the next set starts at 0, unless it already did (the server's
      // set_logged broadcast came first, or the step, exercise or lifter changed): the count is then the next set's.
      // Also record the logged set key so the logged step's target no longer applies to reps counted before advance.
      // Not when the count is already another set's (Next, then back, while this saved): that one isn't logged, and
      // the server's own broadcast marks the set it resets.
      if (resetRepsIfSameSet(isSameCount, resetSetReps)) {
        loggedSetMarkRef.current = { setKey, generation: setRepTrackerRef.current.generation };
      }
      // Free Lift on a one-side move: the next set is for the other side. Not once another move shows, nor, after a
      // Side 1, another lifter: the tag is theirs. (After a Side 2 it goes back to Side 1, a rotation or not.)
      if (
        loggedFreeLiftSide !== null &&
        freeLiftExerciseRef.current === activeExercise.id &&
        (loggedFreeLiftSide === 2 || lifterSeq === lifterChangeSeqRef.current)
      ) {
        setFreeLiftSide(otherSide(loggedFreeLiftSide));
      }

      // The set is stored: a body that can't be read must not report it as not logged (that invites
      // a duplicate retry). It is then treated as no PR and a possible partner rotation.
      const result = loggedSetOutcome(await resp.json().catch(() => null));

      // The end-of-set sound. A log right after the weight turned off (the release auto-log, mostly)
      // would otherwise play it on top of the weight-off cue, where the two blur into one.
      const playEndOfSetCue = (play: () => void) => {
        const wait = endOfSetCueDelayMs(performance.now(), weightOffCueAtRef.current);
        if (wait > 0) setTimeout(play, wait);
        else play();
      };
      if (result.newPr) {
        playEndOfSetCue(() => soundEngine.playPersonalRecord(activeProviderId, activeUser.id));
        setLastPrBanner(`NEW PR! ${activeExercise.name}`);
        setTimeout(() => setLastPrBanner(null), 5000);
        const est1Rm =
          repsCompleted <= 1
            ? loggedWeight
            : Math.round(loggedWeight * (1 + repsCompleted / 30) * 10) / 10;
        const prHit: SessionPrHit = {
          exerciseId: activeExercise.id,
          exerciseName: activeExercise.name,
          oneRepMaxEstLb: est1Rm,
          maxWeightLb: loggedWeight,
        };
        // Kept per session: a workout whose finish failed keeps its PRs out of the next one's summary.
        sessionPrsRef.current = recordSessionPr(sessionPrsRef.current, sessionId, prHit);
      } else {
        playEndOfSetCue(() => soundEngine.playSetComplete(activeProviderId, activeUser.id));
      }

      // Advance routine step if running a structured workout, unless another workout took over
      // while the set was logged (here, or the shared session replaced by another client).
      // Nor while a finish or a start is out: if it fails, the workout stays on the step this set was logged at.
      if (
        routineSteps.length > 0 &&
        finishesInFlightRef.current === 0 &&
        startsInFlightRef.current === 0 &&
        isRoutineStillCurrent(routineSeq, workoutStartSeqRef.current, sessionId, sharedSessionIdRef.current)
      ) {
        const nextIdx = currentStepIdx + 1;
        if (nextIdx < routineSteps.length) {
          workoutStartSeqRef.current += 1;
          setCurrentStepIdx(nextIdx);
          const nextStep = routineSteps[nextIdx];
          setSelectedExerciseId(nextStep.exerciseId);
          // The next step's load is asked for even with the weight on: a kiosk owes it until the weight is off,
          // server-app refuses it and this client owes it until then. On a partner rotation nothing is asked for,
          // as on main: the server already set the next lifter's weight. Also when the response body was unreadable:
          // a rotation can't be ruled out then.
          // Nor on a side switch (side 1 -> side 2 of the same set): nothing changes but the side, and the
          // lifter swaps sides with the weight off. What is still owed for side 1 is owed for side 2.
          if (isSideSwitch(currentStep, nextStep)) {
            sideSwitchToRef.current = nextIdx;
            owedStepLoad.stepKept(workoutStartSeqRef.current - 1, workoutStartSeqRef.current);
          } else if (!result.partnerRotation) {
            const ex = exercises.find((e) => e.id === nextStep.exerciseId);
            // For the lifter who logged the set: if another lifter became active while it was logged (a switch
            // keeps the session), a kiosk drops it instead of loading this lifter's next step for them. On
            // server-app the flagged weight names this lifter and workout and is refused on receipt if either isn't
            // the current one there by then; a kiosk without step loads doesn't check it (known limit 19). With another lifter
            // chosen since this log began (lifterSeq), the weight is left out, never sent or owed for them.
            const asked = canLoadExercise(ex, nextStep.accessory) && sendStepIntent(
              ex ? resolveAccessory(ex.accessory, nextStep.accessory) : null,
              loadForExercise(ex, routineStepLoad(nextStep, routineSteps.length)),
              lifterId,
              lifterSeq,
              sessionId
            );
            if (!asked) showMotorNotice(NEXT_LOAD_NOT_SENT);
          }
        } else {
          // Workout finished: the same finish as the Finish Workout button. The set is stored, so a finish that
          // fails (and keeps the workout for a retry) still reports it logged.
          await completeWorkout(sessionId, !result.partnerRotation);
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
      sendStepIntent,
      showMotorNotice,
      completeWorkout,
      refreshUserHistory,
      resetSetReps,
      setKey,
      freeLiftSide,
      owedStepLoad,
    ]
  );

  // Every "complete set" (the Log Set buttons, voice and coach actions, the routine auto-log, the
  // prompt's confirmation) goes through one single-flight slot per set: a second request for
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
      // The weight stays on while the prompt is open, so reps can be counted meanwhile and the routine auto-log
      // can log them as the weight goes off: a Log tapped while that log is still in flight gets its result.
      return logSetOnce(() => logCompletedSet(reps, request.rpe, request));
    },
    [repConfirm, setKey, sessionState.activeSessionId, logSetOnce, logCompletedSet]
  );
  const cancelRepConfirm = useCallback(() => setRepConfirm(null), []);

  const finishActiveWorkout = useCallback(async () => {
    if (installedSession.current && !canLogRoutineSet(installedSession.current, sessionState.activeSessionId, sharedSessionIdRef.current)) {
      if (!motorNoticeStickyRef.current) showMotorNotice('The workout session changed. Check the active session on the trainer before finishing.');
      return;
    }
    if (!(await completeWorkout(sessionState.activeSessionId, true))) return;
    if (activeUser) {
      await refreshUserHistory(activeUser.id);
    }
  }, [sessionState.activeSessionId, activeUser, completeWorkout, refreshUserHistory, showMotorNotice]);

  const pauseActiveWorkout = useCallback(async (): Promise<boolean> => {
    const sessionId = sessionState.activeSessionId;
    if (!sessionId) return false;
    if (telemetry.weight_enabled) {
      showMotorNotice('Turn weight off before pausing workout.');
      return false;
    }
    setBusy('finish');
    const opSeq = workoutStartSeqRef.current;
    type PauseResponse = { error?: string; pausedWorkout?: SharedSessionState['pausedWorkout'] };
    let resp: Response | null = null;
    let body: PauseResponse | null = null;
    try {
      const pausePayload: { stepIndex?: number; exerciseId?: string | null } =
        routineSteps.length > 0
          ? {
              stepIndex: currentStepIdx,
              exerciseId: activeExercise?.id ?? null,
            }
          : freeLiftExerciseOwnedRef.current && activeExercise?.id
            ? { exerciseId: activeExercise.id }
            : {};
      resp = await fetch(`/api/sessions/${encodeURIComponent(sessionId)}/pause`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify(pausePayload),
      });
      body = (await resp.json().catch(() => null)) as PauseResponse | null;
    } catch {
      resp = null;
    } finally {
      setBusy(null);
    }
    const pauseData = body as PauseResponse | null;
    if (!resp || !resp.ok) {
      showMotorNotice(pauseData?.error || 'Could not pause workout. Try again once the trainer is ready.');
      return false;
    }
    const stillOwnsActive =
      opSeq === workoutStartSeqRef.current &&
      (sharedSessionIdRef.current === null || sharedSessionIdRef.current === sessionId);
    if (stillOwnsActive) {
      workoutStartSeqRef.current += 1;
      freeLiftExerciseOwnedRef.current = false;
      sendDeclaration(accessoryDeclaration.workoutEnded());
      owedStepLoad.clear();
      unverifiedSession.current = null;
      installedSession.current = null;
      setRoutineSessionId(null);
      setActiveTemplateName(null);
      setRoutineSteps([]);
      setCurrentStepIdx(0);
      resetSetReps();
      sessionStateWsSeqRef.current += 1;
      applySharedSessionId(null);
    }
    setSessionState((prev) => ({
      ...prev,
      activeSessionId: stillOwnsActive && prev.activeSessionId === sessionId ? null : prev.activeSessionId,
      restTimerEndsAt: stillOwnsActive && prev.activeSessionId === sessionId ? null : prev.restTimerEndsAt,
      pausedWorkout: pauseData?.pausedWorkout ?? prev.pausedWorkout ?? null,
    }));
    return true;
  }, [
    sessionState.activeSessionId,
    telemetry.weight_enabled,
    routineSteps.length,
    currentStepIdx,
    activeExercise,
    showMotorNotice,
    sendDeclaration,
    accessoryDeclaration,
    owedStepLoad,
    resetSetReps,
    applySharedSessionId,
  ]);

  const resumePausedWorkout = useCallback(
    async (explicitSessionId?: string | null): Promise<boolean> => {
      const targetId = explicitSessionId ?? sessionState.pausedWorkout?.sessionId ?? null;
      if (!targetId) return false;
      if (telemetry.weight_enabled) {
        showMotorNotice('Turn weight off before resuming workout.');
        return false;
      }
      setBusy('start');
      const opSeq = ++workoutStartSeqRef.current;
      const sessionChangesAtResume = sharedSessionChangesRef.current;
      type ResumeResponse = {
        error?: string;
        session?: WorkoutSession;
        stepIndex?: number | null;
        exerciseId?: string | null;
        template?: WorkoutTemplate | null;
      };
      let resp: Response | null = null;
      let body: ResumeResponse | null = null;
      try {
        resp = await fetch(`/api/sessions/${encodeURIComponent(targetId)}/resume`, {
          method: 'POST',
        });
        body = (await resp.json().catch(() => null)) as ResumeResponse | null;
      } catch {
        resp = null;
      } finally {
        setBusy(null);
      }
      const resumeData = body as ResumeResponse | null;
      if (!resp || !resp.ok || !resumeData?.session) {
        showMotorNotice(resumeData?.error || 'Could not resume paused workout.');
        return false;
      }
      const resumed = resumeData.session;
      if (sharedSessionChangesRef.current === sessionChangesAtResume) {
        sessionStateWsSeqRef.current += 1;
        applySharedSessionId(resumed.id);
      }
      if (opSeq !== workoutStartSeqRef.current) return false;
      if (!sessionMatchesStart(resumed.id, sharedSessionIdRef.current)) return false;

      const tpl =
        resumeData.template ??
        (resumed.templateId ? templates.find((t) => t.id === resumed.templateId) ?? null : null);
      const { templateName, steps, clampedIdx, step, resumeExerciseId } = resolveResumedWorkoutPlan(
        tpl,
        resumeData.stepIndex,
        resumeData.exerciseId,
        exercises
      );

      workoutStartSeqRef.current += 1;
      unverifiedSession.current = null;
      installedSession.current = steps.length > 0 ? resumed.id : null;
      setRoutineSessionId(steps.length > 0 ? resumed.id : null);
      setActiveTemplateName(templateName);
      setRoutineSteps(steps);
      setCurrentStepIdx(clampedIdx);
      if (resumeExerciseId) {
        setSelectedExerciseId(resumeExerciseId);
      }
      freeLiftExerciseOwnedRef.current = steps.length === 0 && Boolean(resumeExerciseId);
      resetSetReps();
      setSessionState((prev) => ({
        ...prev,
        activeSessionId: resumed.id,
        activeExerciseId: resumeExerciseId ?? prev.activeExerciseId,
        pausedWorkout: prev.pausedWorkout?.sessionId === resumed.id ? null : prev.pausedWorkout ?? null,
        restTimerEndsAt: null,
      }));
      if (step && resumeExerciseId) {
        const ex = exercises.find((e) => e.id === resumeExerciseId);
        if (ex && canLoadExercise(ex, step.accessory)) {
          const asked = sendStepIntent(
            resolveAccessory(ex.accessory, step.accessory),
            loadForExercise(ex, routineStepLoad(step, steps.length)),
            activeUser?.id,
            undefined,
            resumed.id
          );
          if (!asked) showMotorNotice(LOAD_NOT_SENT);
        }
      } else if (!step && resumeExerciseId) {
        const ex = exercises.find((e) => e.id === resumeExerciseId);
        if (ex && canLoadExercise(ex, null)) {
          const pr = personalRecords.find((p) => p.exerciseId === ex.id);
          const suggested = pr
            ? Math.max(MIN_WEIGHT_LB, Math.min(currentMachineMaxLb(), Math.round((pr.maxWeightLb * 0.85) / 5) * 5))
            : null;
          const mode = freeLiftMode(telemetry.profile_mode);
          const asked = sendStepIntent(
            ex.accessory,
            loadForExercise(ex, suggested !== null ? { weightLb: suggested, mode, modifierPct: 0 } : null),
            activeUser?.id,
            undefined,
            resumed.id
          );
          if (!asked) showMotorNotice(LOAD_NOT_SENT);
        }
      }
      return true;
    },
    [
      sessionState.pausedWorkout?.sessionId,
      telemetry.weight_enabled,
      telemetry.profile_mode,
      showMotorNotice,
      templates,
      exercises,
      personalRecords,
      activeUser?.id,
      resetSetReps,
      sendStepIntent,
      applySharedSessionId,
    ]
  );

  const discardActiveWorkout = useCallback(
    async (explicitSessionId?: string | null): Promise<boolean> => {
      const targetId = explicitSessionId ?? sessionState.activeSessionId ?? null;
      if (!targetId) return false;
      const wasActiveTarget = targetId === sessionState.activeSessionId;
      if (wasActiveTarget && telemetry.weight_enabled) {
        showMotorNotice('Turn weight off before discarding workout.');
        return false;
      }
      setBusy('finish');
      const opSeq = workoutStartSeqRef.current;
      type DiscardResponse = { error?: string };
      let resp: Response | null = null;
      let body: DiscardResponse | null = null;
      try {
        resp = await fetch(`/api/sessions/${encodeURIComponent(targetId)}/discard`, {
          method: 'POST',
        });
        body = (await resp.json().catch(() => null)) as DiscardResponse | null;
      } catch {
        resp = null;
      } finally {
        setBusy(null);
      }
      const discardData = body as DiscardResponse | null;
      if (!resp || !resp.ok) {
        showMotorNotice(discardData?.error || 'Could not discard workout.');
        return false;
      }
      const { rest: otherSessionsPrs } = takeSessionPrs(sessionPrsRef.current, targetId);
      sessionPrsRef.current = otherSessionsPrs;
      const stillOwnsActive =
        wasActiveTarget &&
        opSeq === workoutStartSeqRef.current &&
        (sharedSessionIdRef.current === null || sharedSessionIdRef.current === targetId);
      if (stillOwnsActive) {
        workoutStartSeqRef.current += 1;
        freeLiftExerciseOwnedRef.current = false;
        sendDeclaration(accessoryDeclaration.workoutEnded());
        owedStepLoad.clear();
        unverifiedSession.current = null;
        installedSession.current = null;
        setRoutineSessionId(null);
        setActiveTemplateName(null);
        setRoutineSteps([]);
        setCurrentStepIdx(0);
        resetSetReps();
        sessionStateWsSeqRef.current += 1;
        applySharedSessionId(null);
      }
      setSessionState((prev) => ({
        ...prev,
        activeSessionId: stillOwnsActive && prev.activeSessionId === targetId ? null : prev.activeSessionId,
        pausedWorkout: prev.pausedWorkout?.sessionId === targetId ? null : prev.pausedWorkout ?? null,
        restTimerEndsAt: stillOwnsActive && prev.activeSessionId === targetId ? null : prev.restTimerEndsAt,
      }));
      if (activeUser) {
        await refreshUserHistory(activeUser.id);
      }
      return true;
    },
    [
      sessionState.activeSessionId,
      telemetry.weight_enabled,
      showMotorNotice,
      sendDeclaration,
      accessoryDeclaration,
      owedStepLoad,
      resetSetReps,
      applySharedSessionId,
      activeUser,
      refreshUserHistory,
    ]
  );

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
    // Whether it moved: 'not_connected' when the socket is closed (a notice says so), 'unchanged' when there is
    // no step or exercise to move to, or a workout finish or start is still out.
    (delta: number): StepRoutineResult => {
      // With the socket closed the step's load can't be asked for: keep the step rather than show one whose
      // attachment and weight never come.
      const socketOpen = wsRef.current?.readyState === WebSocket.OPEN;
      if (installedSession.current || routineSteps.length > 0) {
        // A finish or start is out (a voice "next" during it): stay put, or the finish would leave this client on
        // that step, and the start would leave the old routine shown over the new workout's session.
        if (finishesInFlightRef.current > 0 || startsInFlightRef.current > 0) return 'unchanged';
        if (!routineSteps.length || !sessionMatchesStart(installedSession.current ?? undefined, sharedSessionIdRef.current)) {
          if (!motorNoticeStickyRef.current) showMotorNotice('The workout session changed. Wait for it to reconnect or select an exercise for Free Lift.');
          return 'unchanged';
        }
        const nextIdx = Math.max(0, Math.min(routineSteps.length - 1, currentStepIdx + delta));
        // A press at either end changes nothing, so it leaves a pending start alone.
        const step = routineSteps[nextIdx];
        const ex = exercises.find((e) => e.id === step.exerciseId);
        if (nextIdx === currentStepIdx || !canLoadExercise(ex, step.accessory)) {
          if (nextIdx !== currentStepIdx) showMotorNotice(LOAD_NOT_SENT);
          return 'unchanged';
        }
        if (!socketOpen) {
          showMotorNotice(NOT_CONNECTED);
          return 'not_connected';
        }
        workoutStartSeqRef.current += 1;
        setCurrentStepIdx(nextIdx);
        setSelectedExerciseId(step.exerciseId);
        // Side 1 -> side 2 of the same set changes nothing on the motor: nothing is sent, and what is still owed
        // for side 1 is owed for side 2.
        if (isSideSwitch(routineSteps[currentStepIdx], step)) {
          sideSwitchToRef.current = nextIdx;
          owedStepLoad.stepKept(workoutStartSeqRef.current - 1, workoutStartSeqRef.current);
          return 'moved';
        }
        // Asked for even with the weight on: a kiosk owes it until the weight is off, server-app refuses it (this
        // client then owes it until the weight is off, and the lifter is told). For the lifter shown, so
        // a lifter switch this client hasn't heard of yet drops it rather than loading this step for another.
        sendStepIntent(
          ex ? resolveAccessory(ex.accessory, step.accessory) : null,
          loadForExercise(ex, routineStepLoad(step, routineSteps.length)),
          activeUser?.id
        );
        return 'moved';
      }
      // Also works when the selected exercise is gone: it then picks one from the library.
      const nextEx = nextFreeLiftExercise(exercises, activeExercise?.id ?? null, delta);
      if (!nextEx) return 'unchanged';
      if (!socketOpen) {
        showMotorNotice(NOT_CONNECTED);
        return 'not_connected';
      }
      workoutStartSeqRef.current += 1;
      setSelectedExerciseId(nextEx.id);
      freeLiftExerciseOwnedRef.current = true;
      sendStepIntent(nextEx.accessory, loadForExercise(nextEx, null), activeUser?.id);
      return 'moved';
    },
    [routineSteps, currentStepIdx, exercises, activeExercise, activeUser?.id, sendStepIntent, showMotorNotice, owedStepLoad]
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

  /**
   * Saves the active lifter's Workout Screen layout. Shown here at once; saves run one at a time and the
   * latest choice wins (WorkoutScreenSaver). The kiosk applies it once the weight is off. A failed save
   * shows the stored layout again.
   */
  const setActiveScreenPrefs = useCallback(
    (prefs: WorkoutScreenPrefs): Promise<boolean> => {
      if (!activeUser?.id) return Promise.resolve(false);
      const uid = activeUser.id;
      setScreenPrefsMap((prev) => ({ ...prev, [uid]: prefs }));
      return screenPrefsSaverFor(uid).save(prefs);
    },
    [activeUser?.id, screenPrefsSaverFor]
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
      // Off the Tonal, a weight-off frame never logs a set: reps on the cables say nothing about it (an engage
      // another client made), and the set's weight is the dumbbell's. The reps stay held; the lifter logs with Log.
      if (!activeTemplateName || !currentStep || isTimedOnly(currentStep) || isOffTonal(activeExercise)) return;
      const reps = autoLogReps(setReps, currentStep.targetReps);
      if (reps != null) void logSetOnce(() => logCompletedSet(reps));
    };
  }, [activeTemplateName, currentStep, activeExercise, logSetOnce, logCompletedSet]);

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

  const setExperimentalModesEnabled = useCallback(async (enabled: boolean) => {
    const reqSeq = ++experimentalModesSeqRef.current;
    try {
      const resp = await fetch('/api/admin/experimental-modes', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ enabled }),
      });
      if (!resp.ok) {
        void refreshBootstrap();
        throw new Error('Failed to update experimental modes setting');
      }
      if (experimentalModesSeqRef.current === reqSeq) {
        setExperimentalModesEnabledState(enabled);
      }
    } catch (err) {
      void refreshBootstrap();
      throw err;
    }
  }, [refreshBootstrap]);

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
    heartRate:
      heartRate && (!heartRate.userId || !activeUser?.id || heartRate.userId === activeUser.id)
        ? heartRate
        : null,
    daemonConnected,
    wsConnected,
    programsAvailable,
    interval,
    safetyEvent,
    clearSafetyEvent: () => setSafetyEvent(null),
    lastPrBanner,
    soundMuted,
    toggleSoundMuted,
    showDemoPip,
    setShowDemoPip,
    activeScreenPrefs,
    setActiveScreenPrefs,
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
    restSecondsRemaining: pausedRest || restSecondsRemaining,
    pausedRest,
    toggleRestPause: () => {
      if (pausedRest) {
        if (sendWs({ type: 'start_rest_timer', seconds: pausedRest })) rememberRest(0);
      } else if (restSecondsRemaining && sendWs({ type: 'skip_rest_timer' })) rememberRest(restSecondsRemaining);
    },
    /** Free Lift on a one-side move: the side the next set is for (1 or 2); null otherwise. */
    freeLiftSide: currentStep ? null : freeLiftSetSide(activeExercise, freeLiftSide),
    toggleFreeLiftSide,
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
    setCoachWeight,
    toggleWeight,
    setWeightEnabled,
    setWeightMode,
    tapModePill,
    assistAdds: assistAddsToMode(telemetry.profile_mode, canCombineModes(daemonCompositeModes, telemetry.profile_mode)),
    setDaemonCompositeModes,
    machineMaxLb,
    machineModel,
    applyDaemonHealth,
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
    setGeneration,
    resetReps,
    repConfirm,
    confirmRepCount,
    cancelRepConfirm,
    finishActiveWorkout,
    pauseActiveWorkout,
    resumePausedWorkout,
    discardActiveWorkout,
    lastCompletedWorkoutSummary,
    motorNotice,
    // The notice shown says a delivery couldn't be confirmed (isUnconfirmedLoadNotice): the lifter dismisses it.
    motorNoticeDismissable: isUnconfirmedLoadNotice(motorNotice),
    dismissUnconfirmedLoad,
    busy,
    dismissWorkoutSummary: () => setLastCompletedWorkoutSummary(null),
    skipRestTimer: () => { rememberRest(0); return sendWs({ type: 'skip_rest_timer' }); },
    skipRest: () => { rememberRest(0); return sendWs({ type: 'skip_rest_timer' }); },
    extendRestTimer: (sec = 15) =>
      pausedRest ? rememberRest(Math.min(3600, pausedRest + sec)) : sendWs({ type: 'start_rest_timer', seconds: restSecondsRemaining + sec }),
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
    exercisesLoaded,
    serverMode,
    isSyncHub: serverMode === 'sync-hub',
    themesRevision,
    tonalSyncConnected,
    experimentalModesEnabled,
    setExperimentalModesEnabled,
    routineModes,
  };
}
