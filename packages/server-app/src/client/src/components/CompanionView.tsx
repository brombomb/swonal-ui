import { TrainingProfiles } from './TrainingProfiles';
import { createPortal } from 'react-dom';
import { createEngageHold } from '../utils/companionEngageHold';
import { CompanionHome, type HomeDestination } from './CompanionHome';
import { isTimedOnly } from '../utils/setPlan';
import { shouldQueueAfterStart } from '../utils/workoutStart';
import { requiresProgramTargets, PROGRAM_TARGETS_TRAINER_NOTICE } from '../../../routineCompatibility';
import { ProgramInterval } from './ProgramInterval';
import { WorkInControl } from './WorkInControl';
import { ProfileSwitcher } from './ProfileSwitcher';
import React, { lazy, Suspense, useCallback, useEffect, useLayoutEffect, useMemo, useRef, useState } from 'react';
import QRCode from 'qrcode';
import {
  AlertTriangle,
  Archive,
  ArchiveRestore,
  ArrowDown,
  ArrowUp,
  Check,
  CalendarDays,
  ChevronDown,
  ChevronLeft,
  ChevronRight,
  Copy,
  Dumbbell,
  FastForward,
  Heart,
  History,
  Info,
  ListPlus,
  Mic,
  MicOff,
  Moon,
  Music,
  Pause,
  Play,
  Plus,
  QrCode,
  Radio,
  RefreshCw,
  Rewind,
  Send,
  Settings,
  Share2,
  SkipForward,
  Sliders,
  Sparkles,
  Sun,
  Trash2,
  Trophy,
  Users,
  Volume2,
  X,
} from 'lucide-react';
import { flattenTemplateBlocks, hasCompleteProgramTargets, useSwonalState } from '../hooks/useSwonalState';
import { LiveRepAnalysis } from './LiveRepAnalysis';
import { tracksLegs } from '../utils/poseOverlay';
import { MusicPickerDialog } from './MusicPickerDialog';
import { HealthBanner } from './HealthBanner';
import { ProgressionAnalytics } from './ProgressionAnalytics';
import { RepCountDialog } from './RepCountDialog';
import { TrainingPrograms, useWorkoutSelection } from './TrainingPrograms';
import { RoutineListControls, useRoutineSort } from './RoutineListControls';
import { shouldShowBootstrapScreen } from '../utils/bootstrapState';
import { isArchived, setRoutineArchived, visibleRoutines } from '../utils/routineList';
import { ASSISTS, assistPart, isComposite, label as modeLabel, WEIGHT_MODES } from '../utils/modeCombos';
import { isPillLit, liveModeLabel, MODE_PILLS } from '../utils/modePicks';
import {
  experimentalRoutineModeOptions,
  savesCombinedModes,
  stepModeForAssistPick,
  stepModeForModePick,
  stepTakesAssist,
  stepWeightModeShown,
} from '../utils/routineModes';
import {
  BlockType,
  CoachSuggestedAction,
  DynamicMode,
  EXPERIMENTAL_DYNAMIC_MODES,
  modeSupportsModifier,
  WorkoutBlock,
  WorkoutTemplate,
} from '../types';
import { normalizeAccessory, SELECTABLE_ACCESSORIES } from '../utils/accessories';
import {
  isOneSideMove,
  itemIsPerSide,
  offersSidesPick,
  oneSideLookup,
  perSideToStore,
  routineSetLine,
  switchSidesHint,
} from '../utils/perSide';
import { soundEngine } from '../utils/soundEngine';
import { sidesOf, sidesTag } from '../utils/sidesLabel';
import { acceptedPositions, armsMatchExercise, formatArmTarget } from '../utils/armPositions';
import {
  formatDisplayWeight,
  getContrastTextColor,
  liveModifierPctStep,
  lowerRoutineModifierPct,
  raiseRoutineModifierPct,
  routineModifierPctForModeChange,
  routineModifierPctShown,
  routineStepWeightLb,
} from '../utils/units';
import {
  isBarExerciseId,
  isBarMove,
  routineStepBarPerArmFromEntry,
  shownWeight,
  stepPerArm,
  storedBarInputRange,
  totalSuffix,
  unitLabel,
} from '../utils/barWeight';
import {
  COACH_LOAD_WHILE_ENGAGED_REPLY,
  companionSpeechMayBeHeard,
  executeCoachSuggestedAction,
  isDisengageVoiceCommand,
  matchClientVoiceCommand,
  speakCoachAudio,
  spokenVoiceText,
  stopCoachAudio,
  isWeightOffVoiceReply,
  VOICE_ENGAGE_REPLY,
  VOICE_SUGGESTION_REPLY,
  offeredVoiceAction,
  VOICE_WEIGHT_OFF_ACTION,
  voiceActionFitsDial,
  voiceActionNeedsEngageControl,
  voiceActionRunsAtOnce,
  voiceActionWaitsForWeightOff,
  voiceActionFollowsWorkout,
  voiceOfferMovedOn,
  voiceWorkoutPosition,
  VOICE_WORKOUT_CHANGED_REPLY,
  voiceActionRangeReply,
  voiceActionBarChanged,
  VOICE_BAR_CHANGED_REPLY,
  VOICE_NOT_SENT_REPLY,
  VOICE_NOT_SENT_TAP_AGAIN_REPLY,
  VOICE_UNCONFIRMED_REPLY,
  voiceQueryOnRecognizerEnd,
  voiceReplySentNothing,
  VOICE_OVER_OWN_SPEECH_REPLY,
  type VoiceHeardAt,
} from '../utils/voiceCommands';

const MuscleRecoveryMap = lazy(() =>
  import('./MuscleRecoveryMap').then(({ MuscleRecoveryMap }) => ({ default: MuscleRecoveryMap }))
);

type SwonalHookReturn = ReturnType<typeof useSwonalState>;
type CompanionTab = 'profiles' | 'home' | 'remote' | 'builder' | 'history' | 'friends';

const BLOCK_TYPES: BlockType[] = ['WARMUP', 'STRAIGHT_SET', 'SUPERSET', 'CIRCUIT'];
/** The Voice reply line before anything is heard, and again once another lifter is active. */
const VOICE_IDLE_REPLY = 'Tap the mic icon to toggle hands-free voice control.';

/**
 * A routine step's modifier % in the builder: the step's saved % (0 included, as the kiosk builder shows it), and
 * buttons that step through the mode's choices (5-60 by 5, Chains on to 100 by 10) within the kiosk's per-mode range.
 */
const RoutineModifierPctRow: React.FC<{
  mode: DynamicMode;
  modifierPct: number;
  onChange: (modifierPct: number) => void;
}> = ({ mode, modifierPct, onChange }) => {
  const lowerPct = lowerRoutineModifierPct(mode, modifierPct);
  const raisePct = raiseRoutineModifierPct(mode, modifierPct);
  return (
    <div className="mt-2 flex items-center justify-between text-[11px] elevated-pill px-2.5 py-1.5 rounded-lg">
      <span className="opacity-75 font-bold uppercase">Modifier %</span>
      <div className="flex items-center gap-2 font-mono font-bold">
        <button
          type="button"
          disabled={lowerPct === null}
          aria-label={lowerPct === null ? 'Lower modifier %' : `Lower modifier to ${lowerPct}%`}
          onClick={() => {
            if (lowerPct !== null) onChange(lowerPct);
          }}
          className="surface-card px-2 py-0.5 rounded disabled:opacity-40"
        >
          -
        </button>
        <span style={{ color: 'var(--accent-ink)' }}>+{routineModifierPctShown(modifierPct)}%</span>
        <button
          type="button"
          disabled={raisePct === null}
          aria-label={raisePct === null ? 'Raise modifier %' : `Raise modifier to ${raisePct}%`}
          onClick={() => {
            if (raisePct !== null) onChange(raisePct);
          }}
          className="surface-card px-2 py-0.5 rounded disabled:opacity-40"
        >
          +
        </button>
      </div>
    </div>
  );
};

export const CompanionView: React.FC<{ swonal: SwonalHookReturn }> = ({ swonal }) => {
  const {
    bootstrapState,
    users,
    activeUser,
    activeUnit,
    exercises,
    templates,
    personalRecords,
    sessions,
    sessionState,
    telemetry,
    heartRate,
    daemonConnected,
    wsConnected,
    experimentalModesEnabled,
    routineModes,
    activeExercise,
    activeAccessory,
    currentStep, currentStepIdx,
    restSecondsRemaining,
    freeLiftSide,
    toggleFreeLiftSide,
    vbtMetrics,
    symmetryMetrics,
    soundMuted,
    musicConfigured,
    musicState,
    musicError,
    clearMusicError,
    webPlayerEnabled,
    setWebPlayerEnabled,
    webPlayerReady,
    musicProviders,
    activeProviderId,
    devices,
    playlists,
    favoritePlaylistIds,
    setWeight,
    setCoachWeight,
    toggleWeight,
    setWeightEnabled: sendWeightEnabled,
    setWeightMode,
    tapModePill,
    applyDaemonHealth,
    switchUser,
    updateUserPreferences,
    togglePartnerMode,
    selectFreeExercise,
    selectExercise,
    startWorkoutTemplate,
    stepRoutine,
    completeSet,
    finishActiveWorkout,
    repConfirm,
    confirmRepCount,
    cancelRepConfirm,
    setRepCount,
    subscribeLiveTelemetry,
    setGeneration,
    skipRestTimer,
    skipRest,
    extendRestTimer, pausedRest, toggleRestPause,
    toggleMusicPlay,
    nextTrack,
    previousTrack,
    setMusicVolume,
    playPlaylist,
    fetchPlaylistTracks,
    transferMusicDevice,
    toggleFavoritePlaylist,
    refreshMusicNow,
    refreshBootstrap,
    isSyncHub,
    tonalSyncConnected,
  } = swonal;
  // Smart Bar move (accessory BAR, both sides together): weights show and are spoken as the bar total, sent per arm.
  const activeBar = isBarMove(activeExercise);
  // Stable, so the memoized progression charts don't re-render for it.
  const isBarExercise = useCallback((exerciseId: string) => isBarExerciseId(exercises, exerciseId), [exercises]);

  const [tab, setTab] = useState<CompanionTab>(() => {
    const requestedTab = new URLSearchParams(window.location.search).get('tab');
    return isSyncHub || requestedTab === 'history' ? 'history' : 'profiles';
  });
  const [showSyncHubMenu, setShowSyncHubMenu] = useState(false);
  const syncHubMenuRef = useRef<HTMLDivElement>(null);

  useEffect(() => {
    if (!showSyncHubMenu) return;
    const onPointerDown = (e: PointerEvent) => {
      if (!syncHubMenuRef.current?.contains(e.target as Node)) {
        setShowSyncHubMenu(false);
      }
    };
    const onKeyDown = (e: KeyboardEvent) => {
      if (e.key === 'Escape') setShowSyncHubMenu(false);
    };
    document.addEventListener('pointerdown', onPointerDown);
    document.addEventListener('keydown', onKeyDown);
    return () => {
      document.removeEventListener('pointerdown', onPointerDown);
      document.removeEventListener('keydown', onKeyDown);
    };
  }, [showSyncHubMenu]);

  useEffect(() => {
    if (isSyncHub && (tab === 'remote' || tab === 'profiles')) {
      setTab('history');
    }
  }, [isSyncHub, tab]);
  const [selectedRpe, setSelectedRpe] = useState<number>(8);
  const [toast, setToast] = useState<string | null>(null);
  const [holdingEngage, setHoldingEngage] = useState(false);
  const [cameraOwner, setCameraOwner] = useState<string | null>(null);
  const [isMockMode, setIsMockMode] = useState(false);
  const [showArmInfo, setShowArmInfo] = useState(false);
  const [showRpeInfo, setShowRpeInfo] = useState(false);
  const [routineUserFilter, setRoutineUserFilter] = useState<string>('ACTIVE');
  const [routineSort, setRoutineSort] = useRoutineSort();
  const [showArchivedRoutines, setShowArchivedRoutines] = useState(false);
  // The lifter filter's routines, then the shown ones: main list or Archived view, sorted.
  const lifterTemplates = useMemo(() => {
    if (routineUserFilter === 'ALL') return templates;
    const targetUserId = routineUserFilter === 'ACTIVE' ? activeUser?.id : routineUserFilter;
    return templates.filter((t) => t.userId === targetUserId);
  }, [templates, routineUserFilter, activeUser?.id]);
  const archivedRoutineCount = lifterTemplates.filter(isArchived).length;
  const listedTemplates = useMemo(
    () => visibleRoutines(lifterTemplates, { archivedView: showArchivedRoutines, sort: routineSort }),
    [lifterTemplates, showArchivedRoutines, routineSort]
  );
  const { begin, cancel: cancelHoldEngage } = useMemo(() => createEngageHold(setHoldingEngage), []);
  const setWeightEnabled = useCallback((enabled: boolean) => {
    cancelHoldEngage();
    if (enabled && swonal.safetyEvent) return false;
    return sendWeightEnabled(enabled, 'preserve');
  }, [cancelHoldEngage, sendWeightEnabled, swonal.safetyEvent]);
  const scrollContainerRef = useRef<HTMLDivElement>(null);
  const musicDialogRef = useRef<HTMLDialogElement>(null);
  const workoutPickerDialogRef = useRef<HTMLDialogElement>(null);

  const [homeRoute, setHomeRoute] = useState<{ owner: string; destination: HomeDestination }>();
  const destination = homeRoute?.owner === activeUser?.id ? homeRoute?.destination : undefined;
  const beginSelection = useWorkoutSelection(activeUser?.id, destination ?? tab);
  const selectTab = useCallback((nextTab: CompanionTab) => {
    cancelHoldEngage();
    setHomeRoute(undefined);
    setTab(nextTab);
    if (nextTab !== 'remote') setCameraOwner(null);
    scrollContainerRef.current?.scrollTo({ top: 0 });
  }, [cancelHoldEngage]);

  function openHomeDestination(target: HomeDestination) {
    if (!activeUser || (!isSyncHub && telemetry.weight_enabled)) return;
    if (target === 'remote') { if (!isSyncHub) selectTab('remote'); return; }
    selectTab(target === 'history' ? 'history' : 'builder');
    setHomeRoute({ owner: activeUser.id, destination: target });
  }

  const engaged = useRef(telemetry.weight_enabled);
  function openPicker(dialog: HTMLDialogElement | null) {
    if (engaged.current || telemetry.weight_enabled || swonal.safetyEvent) return;
    cancelHoldEngage();
    dialog?.showModal();
  }

  useLayoutEffect(() => {
    if (homeRoute && !destination) selectTab(isSyncHub ? 'history' : 'remote');
    if (isSyncHub) return;
    const update = (enabled: boolean) => {
      engaged.current = enabled;
      if (!enabled && !swonal.safetyEvent) return;
      let returnToRemote = tab === 'profiles' || tab === 'home' || !!destination;
      for (const dialog of [musicDialogRef.current, workoutPickerDialogRef.current]) {
        if (dialog?.hasAttribute('open')) {
          dialog.close();
          returnToRemote = true;
        }
      }
      if (returnToRemote) selectTab('remote');
    };
    update(telemetry.weight_enabled);
    return subscribeLiveTelemetry(frame => update(frame.weight_enabled));
  }, [homeRoute, destination, tab, isSyncHub, telemetry.weight_enabled, swonal.safetyEvent, subscribeLiveTelemetry, selectTab]);

  const showInitialBootstrapState = shouldShowBootstrapScreen(bootstrapState);
  const training = !!sessionState.activeSessionId || !!swonal.routineSteps.length ||
    sessionState.partnerModeEnabled || !!sessionState.queuedWorkout;
  useLayoutEffect(() => {
    if (tab === 'profiles' && !showInitialBootstrapState && (training || !activeUser || !users.length || isSyncHub)) {
      selectTab(isSyncHub ? 'history' : 'remote');
    }
  }, [tab, showInitialBootstrapState, training, activeUser, users.length, isSyncHub, selectTab]);
  const cameraProfile = activeUser?.id ?? '';
  const cameraEnabled = cameraOwner === cameraProfile && tab === 'remote' && !isSyncHub && !showInitialBootstrapState;
  const cameraUsesTonalReps = !!activeExercise && activeExercise.place !== 'off-tonal' &&
    activeExercise.tracking !== 'time' && !isTimedOnly(currentStep);
  const setCameraEnabled = useCallback((enabled: boolean) => {
    setCameraOwner(enabled ? cameraProfile : null);
  }, [cameraProfile]);

  useLayoutEffect(() => {
    setCameraOwner(null);
  }, [cameraProfile, isSyncHub, showInitialBootstrapState]);

  const accentTextColor = getContrastTextColor(activeUser?.accentColor ?? '#00F0FF');

  interface FriendFeedReaction {
    id: string;
    authorPubkey: string;
    authorName: string;
    emoji: string;
    createdAt: string;
  }

  interface FriendFeedItem {
    id: string;
    kind: number;
    authorPubkey: string;
    authorName: string;
    createdAt: string;
    payload: any;
    reactions: FriendFeedReaction[];
  }

  const [friendsFeed, setFriendsFeed] = useState<FriendFeedItem[]>([]);
  const [friendsFeedLoading, setFriendsFeedLoading] = useState(false);
  const [friendsFeedSyncing, setFriendsFeedSyncing] = useState(false);
  const [importingRoutineId, setImportingRoutineId] = useState<string | null>(null);

  // Friend Identity & Nostr P2P
  const [nostrIdentity, setNostrIdentity] = useState<{
    npub: string;
    pubkeyHex: string;
    shareWorkouts: boolean;
    relays: string[];
  } | null>(null);
  const [companionFriendQrUrl, setCompanionFriendQrUrl] = useState<string>('');
  const [showFriendQr, setShowFriendQr] = useState(false);
  const [copiedFriendNpub, setCopiedFriendNpub] = useState(false);
  const [companionFriendsList, setCompanionFriendsList] = useState<
    Array<{ id: string; friendNpub: string; nickname?: string | null }>
  >([]);
  const [newFriendCode, setNewFriendCode] = useState('');
  const [newFriendNick, setNewFriendNick] = useState('');
  const [addFriendStatus, setAddFriendStatus] = useState<{ ok: boolean; text: string } | null>(null);
  const [addingFriend, setAddingFriend] = useState(false);
  const [showAddFriendForm, setShowAddFriendForm] = useState(false);

  const loadFriendsData = async (userId: string) => {
    if (!userId) return;
    setFriendsFeedLoading(true);
    try {
      const [identRes, friendsRes, feedRes] = await Promise.all([
        fetch(`/api/friends/identity/${encodeURIComponent(userId)}`),
        fetch(`/api/friends/${encodeURIComponent(userId)}`),
        fetch(`/api/friends/feed/${encodeURIComponent(userId)}?limit=50`),
      ]);
      if (identRes.ok) {
        const ident = await identRes.json();
        setNostrIdentity(ident);
        if (ident.npub) {
          const qr = await QRCode.toDataURL(ident.npub, {
            width: 256,
            margin: 2,
            color: { dark: '#07090E', light: '#FFFFFF' },
          });
          setCompanionFriendQrUrl(qr);
        }
      }
      if (friendsRes.ok) {
        setCompanionFriendsList(await friendsRes.json());
      }
      if (feedRes.ok) {
        setFriendsFeed(await feedRes.json());
      }
    } catch (err) {
      console.warn('Failed to load friends data:', err);
    } finally {
      setFriendsFeedLoading(false);
    }
  };

  const handleCompanionAddFriend = async () => {
    if (!activeUser?.id || !newFriendCode.trim()) return;
    setAddingFriend(true);
    try {
      const res = await fetch(`/api/friends/${encodeURIComponent(activeUser.id)}`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
          npubOrHex: newFriendCode.trim(),
          displayName: newFriendNick.trim() || undefined,
        }),
      });
      const data = await res.json();
      if (!res.ok) {
        setAddFriendStatus({ ok: false, text: data.error || 'Failed to add friend' });
      } else {
        setAddFriendStatus({ ok: true, text: 'Friend added! Syncing workouts...' });
        setNewFriendCode('');
        setNewFriendNick('');
        setShowAddFriendForm(false);
        await syncFriendsFeed(activeUser.id);
      }
    } catch {
      setAddFriendStatus({ ok: false, text: 'Network error adding friend' });
    } finally {
      setAddingFriend(false);
    }
  };

  const loadFriendsFeed = async (userId: string) => {
    return loadFriendsData(userId);
  };

  const syncFriendsFeed = async (userId: string) => {
    if (!userId) return;
    setFriendsFeedSyncing(true);
    try {
      await fetch(`/api/friends/sync/${encodeURIComponent(userId)}`, { method: 'POST' });
      await loadFriendsData(userId);
      setToast('Feed synchronized with Nostr relays');
      setTimeout(() => setToast(null), 3000);
    } catch {
      setToast('Relay sync timed out');
      setTimeout(() => setToast(null), 3000);
    } finally {
      setFriendsFeedSyncing(false);
    }
  };

  const handleReactToPost = async (
    targetEventId: string,
    targetPubkey: string,
    emoji: string
  ) => {
    if (!activeUser?.id) return;
    // Optimistic UI update
    setFriendsFeed((prev) =>
      prev.map((item) => {
        if (item.id === targetEventId) {
          return {
            ...item,
            reactions: [
              ...item.reactions,
              {
                id: `opt-${Date.now()}`,
                authorPubkey: 'self',
                authorName: activeUser.name,
                emoji,
                createdAt: new Date().toISOString(),
              },
            ],
          };
        }
        return item;
      })
    );

    try {
      await fetch(`/api/friends/react/${encodeURIComponent(activeUser.id)}`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
          targetEventId,
          targetPubkey,
          emoji,
        }),
      });
    } catch {
      // ignore
    }
  };

  const handleImportSharedRoutine = async (eventId: string) => {
    if (!activeUser?.id) return;
    setImportingRoutineId(eventId);
    try {
      const res = await fetch(
        `/api/friends/import-routine/${encodeURIComponent(activeUser.id)}/${encodeURIComponent(eventId)}`,
        { method: 'POST' }
      );
      if (res.ok) {
        await refreshBootstrap();
        setToast('Routine successfully imported to your library!');
        setTimeout(() => setToast(null), 3500);
      } else {
        const data = await res.json().catch(() => null);
        setToast(data?.error || 'Failed to import routine');
        setTimeout(() => setToast(null), 3500);
      }
    } catch {
      setToast('Failed to import routine');
      setTimeout(() => setToast(null), 3500);
    } finally {
      setImportingRoutineId(null);
    }
  };

  useEffect(() => {
    if (activeUser?.id && tab === 'friends') {
      void loadFriendsFeed(activeUser.id);
    }
  }, [activeUser?.id, tab]);

  useEffect(() => {
    const checkHealth = () => {
      void fetch('/api/daemon/health')
        .then((r) => (r.ok ? r.json() : null))
        .then((d: { mock_mode?: boolean; mock?: boolean; composite_modes?: unknown } | null) => {
          if (d && (d.mock_mode !== undefined || d.mock !== undefined)) {
            setIsMockMode(Boolean(d.mock_mode ?? d.mock));
          }
          // The weight top per cable and composite_modes (useSwonalState).
          applyDaemonHealth(d);
        })
        .catch(() => {});
    };
    checkHealth();
    const interval = setInterval(checkHealth, 5000);
    return () => clearInterval(interval);
  }, [applyDaemonHealth]);

  useLayoutEffect(() => cancelHoldEngage, [
    cancelHoldEngage, tab, activeUser?.id, activeExercise?.id, isSyncHub,
    showInitialBootstrapState, telemetry.weight_enabled, swonal.safetyEvent,
  ]);

  const canEngage = !telemetry.weight_enabled && !swonal.safetyEvent;
  const beginHoldEngage = () => {
    if (canEngage) begin(toggleWeight);
  };

  // Workout Builder state
  const [editingTemplateId, setEditingTemplateId] = useState<string | null>(null);
  const [routineName, setRoutineName] = useState('');
  const [routineDesc, setRoutineDesc] = useState('');
  const [blocks, setBlocks] = useState<WorkoutBlock[]>([
    {
      blockType: 'STRAIGHT_SET',
      restSeconds: 60,
      items: [],
    },
  ]);
  const [exerciseSearch, setExerciseSearch] = useState('');
  // Which block's "add exercise" box the search text belongs to; other blocks show the full list.
  const [searchBlockIdx, setSearchBlockIdx] = useState<number | null>(null);
  const [dragBlockIdx, setDragBlockIdx] = useState<number | null>(null);

  const showToast = (msg: string) => {
    setToast(msg);
    setTimeout(() => setToast(null), 3500);
  };

  // Hands-Free Voice Control on Companion Remote
  const [isVoiceListening, setIsVoiceListening] = useState(false);
  const [voiceCoachReply, setVoiceCoachReply] = useState<string>(VOICE_IDLE_REPLY);
  const [lastVoiceHeard, setLastVoiceHeard] = useState<string | null>(null);
  // A heard command waiting for the lifter's tap (voiceActionRunsAtOnce: all but a weight off).
  const [pendingVoiceAction, setPendingVoiceAction] = useState<CoachSuggestedAction | null>(null);
  // Bumped by each heard utterance, and when Voice stops or the lifter changes, so a slow coach answer doesn't
  // replace a newer suggestion or bring one back.
  const voiceAskSeqRef = useRef(0);
  // Bumped only by a heard utterance and by Voice stopping: what makes a tap's result no longer the latest. A
  // lifter change doesn't (a Work-In set the tap logs rotates the lifter itself).
  const voiceHeardSeqRef = useRef(0);
  // Where the pending offer was heard ([voiceWorkoutPosition], the rest timer): checked again as it is tapped.
  const pendingVoiceHeardAtRef = useRef<{ workoutAt: string; restAt: number | null }>({ workoutAt: '', restAt: null });
  // The lifter the Voice reply line was last reset for: the first render's, so mounting stops no speech (the web
  // kiosk view's, say, as this view replaces it).
  const voiceLifterIdRef = useRef(activeUser?.id ?? null);
  // An offer was heard for the lifter who was active then (and is labeled in their unit). What the previous lifter
  // was told isn't left for the next one, on screen or still being read: it can be an instruction to engage ("Hold
  // or double-tap the weight button to engage.", or the kiosk coach's dial one). A weight off's reply stays, and
  // keeps being read: it is about the machine, such as where its power switch is ([isWeightOffVoiceReply]).
  useEffect(() => {
    voiceAskSeqRef.current++;
    setPendingVoiceAction(null);
    const lifterId = activeUser?.id ?? null;
    if (voiceLifterIdRef.current === lifterId) return;
    voiceLifterIdRef.current = lifterId;
    stopCoachAudio();
    if (isWeightOffVoiceReply(voiceLatestRef.current.reply)) return;
    setVoiceCoachReply(VOICE_IDLE_REPLY);
    setLastVoiceHeard(null);
    voiceShownHeardRef.current = null;
  }, [activeUser?.id]);
  // A workout offer (a set, a step, a rest) was heard for the workout as it stood: another control moving it on,
  // or a set logged (here or by another client), drops it.
  const voiceWorkoutAt = voiceWorkoutPosition(
    sessionState.activeSessionId,
    activeExercise?.id,
    currentStep,
    setGeneration
  );
  // A Skip Rest offer was also heard for the rest timer as it stood: a new rest, or time added on another device,
  // drops it. Compared with where the offer was heard, not just on a change: an offer made from the new position
  // before this effect runs stays.
  const voiceRestAt = sessionState.restTimerEndsAt ?? null;
  useEffect(() => {
    setPendingVoiceAction((current) => {
      const heard = pendingVoiceHeardAtRef.current;
      return current && voiceOfferMovedOn(current, heard.workoutAt, heard.restAt, voiceWorkoutAt, voiceRestAt)
        ? null
        : current;
    });
  }, [voiceWorkoutAt, voiceRestAt]);
  const voiceMicActiveRef = useRef(false);
  const voicePauseTimerRef = useRef<ReturnType<typeof setTimeout> | null>(null);
  const voicePendingRef = useRef('');
  // Where the pending utterance's first words were heard ([VoiceHeardAt]), kept until the pause after it ends.
  const voicePendingHeardAtRef = useRef<VoiceHeardAt | null>(null);
  // The part of the pending utterance the browser has confirmed (final results), as against its interim guess.
  const voicePendingConfirmedRef = useRef('');
  // The heard text shown with the current reply: put back when an utterance is dropped unheard.
  const voiceShownHeardRef = useRef<string | null>(null);
  const voiceRecognitionRef = useRef<{ stop: () => void } | null>(null);
  // The restart of a recognizer that ended while Voice is on, cleared when Voice stops or starts again.
  const voiceRelaunchTimerRef = useRef<ReturnType<typeof setTimeout> | null>(null);

  useEffect(() => {
    return () => {
      voiceMicActiveRef.current = false;
      if (voicePauseTimerRef.current) clearTimeout(voicePauseTimerRef.current);
      if (voiceRelaunchTimerRef.current) clearTimeout(voiceRelaunchTimerRef.current);
      // A weight off heard just before leaving the view is still sent.
      if (isDisengageVoiceCommand(voicePendingRef.current)) {
        void executeCompanionVoiceActionRef.current(VOICE_WEIGHT_OFF_ACTION);
      }
      try {
        voiceRecognitionRef.current?.stop();
      } catch {
        // ignore
      }
    };
  }, []);

  const executeCompanionVoiceAction = useCallback(
    (action: CoachSuggestedAction): string | Promise<string> => {
      const reply = executeCoachSuggestedAction(action, {
        currentWeightLb: telemetry.target_weight_lb,
        activeUnit,
        bar: activeBar,
        exercises,
        // Coach loads are flagged require_disengaged: refused under load even if this phone's telemetry is stale.
        setTargetWeight: setCoachWeight,
        setWeightEnabled,
        toggleWeight,
        setWeightMode: (mode) => setWeightMode(mode, setCoachWeight),
        stepRoutine,
        selectExercise,
        skipRest,
        completeSet,
      });
      // No "done" chime for a command that sent nothing.
      if (typeof reply !== 'string' || !voiceReplySentNothing(reply)) soundEngine.playVoiceCommandExecuted();
      return reply;
    },
    [
      telemetry.target_weight_lb,
      activeUnit,
      activeBar,
      exercises,
      setCoachWeight,
      setWeightEnabled,
      setWeightMode,
      toggleWeight,
      stepRoutine,
      selectExercise,
      skipRest,
      completeSet,
    ]
  );

  const executeCompanionVoiceActionRef = useRef(executeCompanionVoiceAction);
  // What a coach answer that arrives later must read: the latest, not the render that asked.
  const voiceLatestRef = useRef({
    soundMuted,
    activeUnit,
    bar: activeBar,
    profileMode: telemetry.profile_mode as string,
    modifierPct: telemetry.modifier_pct,
    targetWeightLb: telemetry.target_weight_lb,
    lifterId: activeUser?.id ?? null,
    workoutAt: voiceWorkoutAt,
    restAt: voiceRestAt,
    reply: voiceCoachReply,
  });
  useLayoutEffect(() => {
    executeCompanionVoiceActionRef.current = executeCompanionVoiceAction;
    voiceLatestRef.current = {
      soundMuted,
      activeUnit,
      bar: activeBar,
      profileMode: telemetry.profile_mode,
      modifierPct: telemetry.modifier_pct,
      targetWeightLb: telemetry.target_weight_lb,
      lifterId: activeUser?.id ?? null,
      workoutAt: voiceWorkoutAt,
      restAt: voiceRestAt,
      reply: voiceCoachReply,
    };
  });

  /** Shows [words] as what the current reply answers, and keeps them to put back when later words are dropped. */
  const showHeardVoice = (words: string | null) => {
    setLastVoiceHeard(words);
    voiceShownHeardRef.current = words;
  };

  /**
   * Runs [action] (the latest handler: state may have changed since it was heard) and says what it did. If its
   * reply is no longer the latest when it is done, what it did stands, but the reply isn't spoken and the reply line
   * keeps the newer one: for a heard command ([ask]), Voice stopped, a newer utterance or a lifter change came while
   * it ran, and it shows nothing; for a tap, Voice stopped or a newer utterance came (a lifter change, such as the
   * Work-In rotation its own set log makes, doesn't count), and its result still shows as a toast, so "Could not
   * log the set." reaches the lifter (a lifter change after its reply is shown resets the reply line, unless it
   * answers a weight off; the toast stays). A [tapped] offer that sent nothing says to tap again. Returns what the
   * command replied.
   */
  const runVoiceAction = async (action: CoachSuggestedAction, ask?: number, tapped = false) => {
    const tappedAt = voiceHeardSeqRef.current;
    // A "complete set" reply waits for the log and says what it did.
    const confirmText = await executeCompanionVoiceActionRef.current(action);
    const said = tapped && confirmText === VOICE_NOT_SENT_REPLY ? VOICE_NOT_SENT_TAP_AGAIN_REPLY : confirmText;
    const stale = ask !== undefined ? ask !== voiceAskSeqRef.current : tappedAt !== voiceHeardSeqRef.current;
    if (stale) {
      if (ask === undefined) showToast(`${action.label}: ${said}`);
      return confirmText;
    }
    setVoiceCoachReply(said);
    showToast(`${action.label}: ${said}`);
    speakCoachAudio(spokenVoiceText(said), voiceLatestRef.current.soundMuted);
    return confirmText;
  };

  /**
   * A heard command: a weight off runs at once; an engage is not offered (one tap must not engage the motor), and
   * the reply names the weight button; anything else is offered as a button and changes nothing until tapped.
   * Nothing happens if a newer utterance, Voice stopping or a lifter change ([ask] is stale) came since. The offer
   * is shown, not spoken: the microphone would hear it, and a new utterance replaces the offer. A workout offer
   * isn't made once the workout moved on since it was heard ([workoutAt]), nor a Skip Rest once the rest timer
   * changed ([restAt]).
   */
  const takeHeardVoiceAction = async (
    action: CoachSuggestedAction,
    ask: number,
    workoutAt: string,
    restAt: number | null
  ) => {
    if (ask !== voiceAskSeqRef.current) return;
    if (voiceActionRunsAtOnce(action)) {
      setPendingVoiceAction(null);
      await runVoiceAction(action, ask);
      return;
    }
    if (voiceActionNeedsEngageControl(action)) {
      setVoiceCoachReply(VOICE_ENGAGE_REPLY);
      return;
    }
    const {
      activeUnit: unit,
      bar,
      profileMode,
      modifierPct,
      targetWeightLb,
      workoutAt: workoutNow,
      restAt: restNow,
    } = voiceLatestRef.current;
    if (voiceOfferMovedOn(action, workoutAt, restAt, workoutNow, restNow)) {
      setVoiceCoachReply(VOICE_WORKOUT_CHANGED_REPLY);
      return;
    }
    // A weight heard as a bar total (or not) while the move has changed that since: not offered.
    if (voiceActionBarChanged(action, bar)) {
      setVoiceCoachReply(VOICE_BAR_CHANGED_REPLY);
      return;
    }
    pendingVoiceHeardAtRef.current = { workoutAt, restAt };
    setPendingVoiceAction(offeredVoiceAction(action, unit, profileMode, modifierPct, targetWeightLb, bar));
    setVoiceCoachReply(VOICE_SUGGESTION_REPLY);
  };

  const applyPendingVoiceAction = async () => {
    const action = pendingVoiceAction;
    if (!action) return;
    if (telemetry.weight_enabled && voiceActionWaitsForWeightOff(action)) {
      // As on the kiosk: a coach load change waits for the weight off, and the offer stays.
      setVoiceCoachReply(COACH_LOAD_WHILE_ENGAGED_REPLY);
      showToast(COACH_LOAD_WHILE_ENGAGED_REPLY);
      return;
    }
    // The workout (or the rest timer, for a Skip Rest) moved on since it was heard, and the render that showed it
    // hasn't dropped it yet: nothing is sent.
    const heard = pendingVoiceHeardAtRef.current;
    const { workoutAt: workoutNow, restAt: restNow } = voiceLatestRef.current;
    if (voiceOfferMovedOn(action, heard.workoutAt, heard.restAt, workoutNow, restNow)) {
      setPendingVoiceAction((current) => (current === action ? null : current));
      setVoiceCoachReply(VOICE_WORKOUT_CHANGED_REPLY);
      showToast(VOICE_WORKOUT_CHANGED_REPLY);
      return;
    }
    // A weight offered as a bar total (or not) for a move that has changed that since: nothing is sent.
    if (voiceActionBarChanged(action, activeBar)) {
      setPendingVoiceAction((current) => (current === action ? null : current));
      setVoiceCoachReply(VOICE_BAR_CHANGED_REPLY);
      showToast(VOICE_BAR_CHANGED_REPLY);
      return;
    }
    // A load the dial no longer sends as its button shows (the mode or its percentage changed since, a step would
    // pass the range, or a mode change would now send another weight than the one it named, or lower one it named
    // none for) sends nothing, and the offer goes.
    if (!voiceActionFitsDial(action, telemetry.target_weight_lb, telemetry.profile_mode, telemetry.modifier_pct, activeBar)) {
      const reply = voiceActionRangeReply(
        action,
        activeUnit,
        telemetry.profile_mode,
        telemetry.modifier_pct,
        telemetry.target_weight_lb,
        activeBar
      );
      setPendingVoiceAction((current) => (current === action ? null : current));
      setVoiceCoachReply(reply);
      showToast(reply);
      return;
    }
    setPendingVoiceAction((current) => (current === action ? null : current));
    // Nothing was sent (the connection to the Tonal is down): the offer comes back, to tap again once it is.
    if ((await runVoiceAction(action, undefined, true)) === VOICE_NOT_SENT_REPLY) {
      setPendingVoiceAction((current) => current ?? action);
    }
  };

  /**
   * An utterance ([promptText]) heard at [heardAt]: its workout offer is checked against where its first words
   * came, not where the workout is after the pause; heard while the Companion's own speech may be playing, only a
   * weight off in it runs, and nothing else changes.
   */
  const askCompanionCoach = async (promptText: string, heardAt: VoiceHeardAt) => {
    const trimmed = promptText.trim();
    if (!trimmed) return;
    const weightOff = isDisengageVoiceCommand(trimmed);
    // Words heard for another lifter (the active one changed since they began) are that lifter's: only a weight
    // off in them runs.
    const otherLifter = heardAt.lifterId !== (activeUser?.id ?? null);
    // With no lifter active, only a weight off is acted on: nothing else is left on the heard line either.
    if ((heardAt.overOwnSpeech || otherLifter || !activeUser) && !weightOff) {
      // The heard line goes back to what its reply answered.
      setLastVoiceHeard(voiceShownHeardRef.current);
      // Its own words are what it most likely heard: with a lifter active, a command in them is noted in a toast,
      // so the reply they came from stays on screen; plain speech heard back changes nothing.
      if (heardAt.overOwnSpeech && !otherLifter && activeUser && matchClientVoiceCommand(trimmed, activeUnit)) {
        showToast(VOICE_OVER_OWN_SPEECH_REPLY);
      }
      return;
    }
    // What the line showed before, put back if no reply comes for these words (the coach can't be reached).
    const shownBefore = voiceShownHeardRef.current;
    showHeardVoice(trimmed);
    const ask = ++voiceAskSeqRef.current;
    voiceHeardSeqRef.current++;
    const { workoutAt, restAt } = heardAt;
    setPendingVoiceAction(null);
    // A weight-off phrase anywhere ("next set, rack it") runs at once, also with no lifter active.
    if (weightOff) {
      await runVoiceAction(VOICE_WEIGHT_OFF_ACTION, ask);
      return;
    }
    if (!activeUser) return;

    // On a bar move spoken weights are bar totals; the coach is told so (barTotal) and its actions are marked with it.
    // The move as the first words were heard: one changed during the pause after them doesn't reinterpret them.
    const askedBar = heardAt.bar ?? activeBar;
    const fastAction = matchClientVoiceCommand(trimmed, activeUnit, askedBar);
    const handledClientSide = fastAction !== null;
    if (fastAction) {
      await takeHeardVoiceAction(fastAction, ask, workoutAt, restAt);
    }

    try {
      const res = await fetch('/api/coach/ask', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
          userId: activeUser.id,
          prompt: trimmed,
          exerciseName: activeExercise?.name,
          currentWeightLb: telemetry.target_weight_lb,
          repCount: telemetry.rep_count,
          meanVelocity: vbtMetrics.currentVelocity,
          velocityDropPct: vbtMetrics.velocityDropPct,
          ...(askedBar ? { barTotal: true } : {}),
        }),
      });
      if (res.ok) {
        const data = (await res.json()) as {
          reply: string;
          suggestedAction?: CoachSuggestedAction | null;
          barTotal?: boolean;
        };
        const serverAction = data.suggestedAction ?? null;
        // A server that didn't read spoken weights as bar totals (no barTotal echo) would send the total per arm:
        // drop its weight action. Otherwise mark the action with the move it was heard for.
        const serverWeightUnconfirmed =
          askedBar &&
          data.barTotal !== true &&
          (serverAction?.type === 'set_weight_delta' || serverAction?.type === 'set_weight_target');
        const rawServerAction =
          serverAction && !serverWeightUnconfirmed ? { ...serverAction, bar: askedBar } : null;
        const safeServerAction =
          rawServerAction &&
          rawServerAction.type !== 'toggle_weight' &&
          !(rawServerAction.type === 'set_weight_enabled' && rawServerAction.enabled)
            ? rawServerAction.type === 'set_weight_delta' && rawServerAction.deltaLb !== undefined
              ? { ...rawServerAction, deltaLb: Math.max(-20, Math.min(20, rawServerAction.deltaLb)) }
              : rawServerAction
            : null;
        if (safeServerAction && !handledClientSide) {
          await takeHeardVoiceAction(safeServerAction, ask, workoutAt, restAt);
        } else if (!handledClientSide && ask === voiceAskSeqRef.current) {
          setVoiceCoachReply(data.reply);
          speakCoachAudio(spokenVoiceText(data.reply), voiceLatestRef.current.soundMuted);
        }
      } else if (!handledClientSide && ask === voiceAskSeqRef.current) {
        showHeardVoice(shownBefore);
      }
    } catch {
      // An unreachable coach shows no reply: the heard line goes back to what the current reply answers (a
      // command handled here already has its own reply).
      if (!handledClientSide && ask === voiceAskSeqRef.current) showHeardVoice(shownBefore);
    }
  };

  // The speech recognizer keeps the onresult handler from the render that started it. Call the
  // latest askCompanionCoach through a ref so voice commands see current state (rep count, weight, exercise).
  // Set in a layout effect, not during render, so only a committed render's handler reaches the timer.
  const askCompanionCoachRef = useRef(askCompanionCoach);
  useLayoutEffect(() => {
    askCompanionCoachRef.current = askCompanionCoach;
  });

  const stopCompanionVoice = () => {
    voiceMicActiveRef.current = false;
    voiceAskSeqRef.current++;
    voiceHeardSeqRef.current++;
    setPendingVoiceAction(null);
    if (voicePauseTimerRef.current) {
      clearTimeout(voicePauseTimerRef.current);
      voicePauseTimerRef.current = null;
    }
    if (voiceRelaunchTimerRef.current) {
      clearTimeout(voiceRelaunchTimerRef.current);
      voiceRelaunchTimerRef.current = null;
    }
    // A weight off said just before Voice went off is still sent; anything else it was hearing is dropped, and the
    // heard line goes back to what its reply answered.
    if (isDisengageVoiceCommand(voicePendingRef.current)) {
      showHeardVoice(voicePendingRef.current.trim());
      void runVoiceAction(VOICE_WEIGHT_OFF_ACTION);
    } else if (voicePendingRef.current) {
      setLastVoiceHeard(voiceShownHeardRef.current);
    }
    voicePendingRef.current = '';
    voicePendingConfirmedRef.current = '';
    voicePendingHeardAtRef.current = null;
    try {
      voiceRecognitionRef.current?.stop();
    } catch {
      // ignore
    }
    voiceRecognitionRef.current = null;
    setIsVoiceListening(false);
  };

  const toggleCompanionVoice = () => {
    if (isVoiceListening || voiceMicActiveRef.current) {
      stopCompanionVoice();
      return;
    }
    const SpeechRec =
      (window as unknown as Record<string, unknown>).SpeechRecognition ||
      (window as unknown as Record<string, unknown>).webkitSpeechRecognition;
    if (!SpeechRec || typeof SpeechRec !== 'function') {
      setVoiceCoachReply('Voice recognition is not supported in this browser.');
      return;
    }

    type SpeechRecInstance = {
      lang: string;
      continuous: boolean;
      interimResults: boolean;
      maxAlternatives: number;
      onresult: (e: {
        results: ArrayLike<ArrayLike<{ transcript: string }> & { isFinal?: boolean }>;
      }) => void;
      onerror: (e?: { error?: string }) => void;
      onend: () => void;
      start: () => void;
      stop: () => void;
    };

    const launchRecognition = () => {
      if (!voiceMicActiveRef.current) return;
      const recognition = new (SpeechRec as new () => SpeechRecInstance)();
      recognition.lang = 'en-US';
      recognition.continuous = true;
      recognition.interimResults = true;
      recognition.maxAlternatives = 1;
      if (voiceRelaunchTimerRef.current) {
        clearTimeout(voiceRelaunchTimerRef.current);
        voiceRelaunchTimerRef.current = null;
      }
      // This recognizer's results already handed over; its own, so a late result from an older one never reads
      // a sentence that was acted on already.
      let submittedIdx = 0;
      voicePendingRef.current = '';
      voicePendingConfirmedRef.current = '';
      voicePendingHeardAtRef.current = null;
      voiceRecognitionRef.current = recognition;

      recognition.onresult = (event) => {
        let segment = '';
        let confirmed = '';
        for (let i = submittedIdx; i < event.results.length; i += 1) {
          const words = event.results[i]?.[0]?.transcript ?? '';
          segment += words;
          if (event.results[i]?.isFinal) confirmed += words;
        }
        const trimmed = segment.trim();
        // stop() can still deliver a result, as can a recognizer since replaced: Voice is off for it, so only a
        // weight off in it is still sent (always allowed; said just before Voice went off).
        if (!voiceMicActiveRef.current || voiceRecognitionRef.current !== recognition) {
          if (isDisengageVoiceCommand(trimmed)) {
            showHeardVoice(trimmed);
            void runVoiceAction(VOICE_WEIGHT_OFF_ACTION);
          }
          return;
        }
        if (trimmed) {
          const pendingHeardAt = voicePendingHeardAtRef.current;
          if (!voicePendingRef.current || !pendingHeardAt) {
            const { workoutAt, restAt, lifterId, bar } = voiceLatestRef.current;
            voicePendingHeardAtRef.current = {
              workoutAt,
              restAt,
              lifterId,
              overOwnSpeech: companionSpeechMayBeHeard(),
              bar,
            };
          } else if (!pendingHeardAt.overOwnSpeech && companionSpeechMayBeHeard()) {
            // The Companion started speaking during the utterance: its words may be in it too.
            voicePendingHeardAtRef.current = { ...pendingHeardAt, overOwnSpeech: true };
          }
          voicePendingRef.current = trimmed;
          voicePendingConfirmedRef.current = confirmed.trim();
          // What may be its own speech isn't shown as heard.
          if (!voicePendingHeardAtRef.current?.overOwnSpeech) setLastVoiceHeard(trimmed);
        }
        if (voicePauseTimerRef.current) clearTimeout(voicePauseTimerRef.current);
        voicePauseTimerRef.current = setTimeout(() => {
          const query = voicePendingRef.current.trim();
          const heardAt = voicePendingHeardAtRef.current;
          if (query && heardAt) {
            submittedIdx = event.results.length;
            voicePendingRef.current = '';
            voicePendingConfirmedRef.current = '';
            voicePendingHeardAtRef.current = null;
            void askCompanionCoachRef.current(query, heardAt);
          }
        }, 1200);
      };

      recognition.onerror = (err) => {
        if (err?.error === 'not-allowed' || err?.error === 'service-not-allowed') {
          stopCompanionVoice();
          setVoiceCoachReply('Microphone permission denied.');
        }
      };

      recognition.onend = () => {
        if (!voiceMicActiveRef.current) {
          setIsVoiceListening(false);
          return;
        }
        // Only the current recognizer restarts Voice: one already replaced has nothing left to do.
        if (voiceRecognitionRef.current !== recognition) return;
        // The relaunch starts with nothing pending: what this recognizer heard is acted on now, not dropped.
        if (voicePauseTimerRef.current) {
          clearTimeout(voicePauseTimerRef.current);
          voicePauseTimerRef.current = null;
        }
        const pending = voicePendingRef.current.trim();
        const confirmed = voicePendingConfirmedRef.current.trim();
        const heardAt = voicePendingHeardAtRef.current;
        voicePendingRef.current = '';
        voicePendingConfirmedRef.current = '';
        voicePendingHeardAtRef.current = null;
        const query = voiceQueryOnRecognizerEnd(pending, confirmed);
        if (query && heardAt) void askCompanionCoachRef.current(query, heardAt);
        else if (pending) {
          // Words never confirmed aren't left on the heard line; with a lifter active, a notice asks for them again.
          setLastVoiceHeard(voiceShownHeardRef.current);
          if (voiceLatestRef.current.lifterId && !heardAt?.overOwnSpeech) showToast(VOICE_UNCONFIRMED_REPLY);
        }
        voiceRelaunchTimerRef.current = setTimeout(launchRecognition, 150);
      };

      recognition.start();
    };

    voiceMicActiveRef.current = true;
    setIsVoiceListening(true);
    soundEngine.playVoiceListeningStart();
    launchRecognition();
  };

  const isLightTheme =
    activeUser?.themeMode === 'light' ||
    (activeUser?.themeMode === 'system' &&
      typeof window !== 'undefined' &&
      window.matchMedia('(prefers-color-scheme: light)').matches);


  const stepSmall = activeUnit === 'KG' ? 0.5 : 1;
  const stepLarge = activeUnit === 'KG' ? 2.5 : 5;
  const displayCurrentWeight = shownWeight(
    telemetry.weight_enabled ? telemetry.applied_resistance_lb : telemetry.target_weight_lb,
    activeUnit,
    activeBar,
    telemetry.weight_enabled
  );
  const displayTargetWeight = formatDisplayWeight(telemetry.target_weight_lb, activeUnit);

  const groupByBodyArea = (list: typeof exercises) => {
    const groups = new Map<string, typeof exercises>();
    for (const ex of list) {
      const group = ex.muscleGroup || 'Other';
      const arr = groups.get(group) ?? [];
      arr.push(ex);
      groups.set(group, arr);
    }
    return Array.from(groups.entries()).sort((a, b) => a[0].localeCompare(b[0]));
  };

  const allGroupedExercises = useMemo(() => groupByBodyArea(exercises), [exercises]);
  // A server that saves combined modes: the builder's Mode select holds the weight part, beside an Assist select.
  const combinedModes = savesCombinedModes(routineModes);

  const searchedGroupedExercises = useMemo(() => {
    const q = exerciseSearch.trim().toLowerCase();
    if (!q) return allGroupedExercises;
    return groupByBodyArea(
      exercises.filter(
        (e) =>
          e.name.toLowerCase().includes(q) ||
          e.muscleGroup.toLowerCase().includes(q) ||
          e.accessory.toLowerCase().includes(q)
      )
    );
  }, [exercises, exerciseSearch, allGroupedExercises]);

  // What is being typed in a step's weight field, keyed by `${blockIdx}-${itemIdx}`. Committed on blur or
  // Enter, so a partial value (the "1" of "120") is never clamped while typing. The unit is the one active
  // at the first keystroke, so a lifter / unit change before the commit can't reinterpret the number.
  // Also whether the step's move was a bar move at the first keystroke ([bar]): a bar total typed must not be read
  // as a per-arm weight, so a change of that before the commit sends nothing.
  const [weightDraft, setWeightDraft] = useState<
    Record<string, { text: string; unit: 'LB' | 'KG'; bar?: boolean }>
  >({});

  // Called whenever blocks or steps shift position or a different routine loads, so search text and
  // uncommitted weight drafts never end up attached to the wrong block or step. (A field removed while
  // focused, e.g. its routine deleted, gets no blur, so its draft would otherwise carry over.)
  const clearBlockSearch = useCallback(() => {
    setExerciseSearch('');
    setSearchBlockIdx(null);
    setWeightDraft({});
  }, []);

  // A save belongs to one editor instance, even when the same routine is reopened.
  const editor = useRef({ saving: false });
  const [savingRoutine, setSavingRoutine] = useState(false);

  const loadTemplateIntoBuilder = (tpl: WorkoutTemplate) => {
    if (requiresProgramTargets(tpl.blocks)) {
      showToast(PROGRAM_TARGETS_TRAINER_NOTICE);
      return;
    }
    editor.current = { saving: false };
    setSavingRoutine(false);
    setEditingTemplateId(tpl.id);
    setRoutineName(tpl.name);
    setRoutineDesc(tpl.description ?? '');
    setBlocks(
      tpl.blocks.map((b) => ({
        ...b,
        items: b.items.map((item) => ({ ...item })),
      }))
    );
    clearBlockSearch();
    showToast(`Editing "${tpl.name}"`);
  };

  const resetBuilder = useCallback(() => {
    editor.current = { saving: false };
    setSavingRoutine(false);
    setEditingTemplateId(null);
    setRoutineName('');
    setRoutineDesc('');
    setBlocks([{ blockType: 'STRAIGHT_SET', restSeconds: 60, items: [] }]);
    clearBlockSearch();
  }, [clearBlockSearch]);

  useLayoutEffect(() => {
    resetBuilder();
    return () => { editor.current = { saving: false }; };
  }, [activeUser?.id, resetBuilder]);

  const addBlock = () => {
    setBlocks((prev) => [
      ...prev,
      { blockType: 'SUPERSET', restSeconds: 60, items: [] },
    ]);
  };

  const moveBlock = (fromIdx: number, toIdx: number) => {
    if (toIdx < 0 || toIdx >= blocks.length || fromIdx === toIdx) return;
    clearBlockSearch();
    setBlocks((prev) => {
      const next = [...prev];
      const [moved] = next.splice(fromIdx, 1);
      next.splice(toIdx, 0, moved);
      return next;
    });
  };

  // Inserts a deep copy of the block directly below the original, so it can be tweaked in place.
  const duplicateBlock = (idx: number) => {
    setBlocks((prev) => {
      const src = prev[idx];
      if (!src) return prev;
      const next = [...prev];
      next.splice(idx + 1, 0, { ...src, items: src.items.map((item) => ({ ...item })) });
      return next;
    });
    clearBlockSearch();
    showToast('Block copied below');
  };

  const removeBlock = (idx: number) => {
    clearBlockSearch();
    setBlocks((prev) => prev.filter((_, i) => i !== idx));
  };

  const addExerciseToBlock = (blockIdx: number, exerciseId: string) => {
    setBlocks((prev) =>
      prev.map((b, i) =>
        i === blockIdx
          ? {
              ...b,
              items: [
                ...b.items,
                {
                  exerciseId,
                  sets: 3,
                  targetReps: 10,
                  mode: 'standard',
                  modifierPct: 0,
                  targetWeightLb: 45,
                },
              ],
            }
          : b
      )
    );
  };

  const updateBlockItem = (
    blockIdx: number,
    itemIdx: number,
    patch: Partial<WorkoutBlock['items'][number]>
  ) => {
    setBlocks((prev) =>
      prev.map((b, bi) =>
        bi === blockIdx
          ? {
              ...b,
              items: b.items.map((it, ii) => (ii === itemIdx ? { ...it, ...patch } : it)),
            }
          : b
      )
    );
  };

  const commitWeightDraft = (blockIdx: number, itemIdx: number) => {
    const key = `${blockIdx}-${itemIdx}`;
    const draft = weightDraft[key];
    if (draft === undefined) return;
    setWeightDraft((prev) => {
      const next = { ...prev };
      delete next[key];
      return next;
    });
    const val = Number(draft.text);
    // Empty or not a number: change nothing (an AUTO step stays AUTO)
    if (draft.text.trim() === '' || !Number.isFinite(val)) return;
    const bar = isBarExerciseId(exercises, blocks[blockIdx]?.items[itemIdx]?.exerciseId);
    if ((draft.bar ?? false) !== bar) {
      showToast('The exercise changed since that weight was typed. Enter it again.');
      return;
    }
    // Stored as entered, 5-200 lb: the machine's top applies only to what is sent to the motor. A bar move's total
    // is halved (rounded down) to the per-arm weight the step stores, within the bar's stored range: the machine's
    // bar total (storedBarPerArmLimits: 200 lb on a Tonal 1, 250 on a Tonal 2). The number the field showed, typed
    // again, keeps the step's weight exactly (20 lb per arm shows as 18 KG TOTAL; 18 again stays 20, not 19.5).
    const item = blocks[blockIdx]?.items[itemIdx];
    const lb = bar
      ? routineStepBarPerArmFromEntry(val, draft.unit, item && !item.autoWeight ? item.targetWeightLb : null)
      : routineStepWeightLb(val, draft.unit);
    updateBlockItem(blockIdx, itemIdx, { targetWeightLb: lb, autoWeight: false, programLoadPct: undefined });
  };

  const removeBlockItem = (blockIdx: number, itemIdx: number) => {
    // Later steps shift up a position: their drafts would land on the wrong step
    setWeightDraft({});
    setBlocks((prev) =>
      prev.map((b, bi) =>
        bi === blockIdx
          ? { ...b, items: b.items.filter((_, ii) => ii !== itemIdx) }
          : b
      )
    );
  };

  const saveRoutine = async (andQueue: boolean) => {
    const source = editor.current;
    if (source.saving) return;
    source.saving = true;
    setSavingRoutine(true);
    try {
      await persistRoutine(andQueue, () => editor.current === source);
    } catch {
      if (editor.current === source) showToast('Could not confirm the request. Check saved routines before retrying.');
    } finally {
      source.saving = false;
      if (editor.current === source) setSavingRoutine(false);
    }
  };

  const persistRoutine = async (andQueue: boolean, sameEditor: () => boolean) => {
    if (!activeUser) return;
    const currentTemplate = templates.find(template => template.id === editingTemplateId);
    if (requiresProgramTargets(currentTemplate?.blocks) || requiresProgramTargets(blocks)) {
      showToast(PROGRAM_TARGETS_TRAINER_NOTICE);
      return;
    }
    const validBlocks = blocks.filter((b) => b.items.length > 0);
    if (!routineName.trim() || validBlocks.length === 0) {
      showToast('Enter a routine name and add at least one exercise.');
      return;
    }

    const payload = {
      userId: activeUser.id,
      name: routineName.trim(),
      description: routineDesc.trim() || undefined,
      unit: 'LB' as const, // items hold canonical targetWeightLb
      blocks: validBlocks,
    };

    const current = andQueue ? beginSelection(undefined, true) : undefined;
    let savedId = editingTemplateId;
    if (editingTemplateId) {
      const resp = await fetch(`/api/templates/${encodeURIComponent(editingTemplateId)}`, {
        method: 'PUT',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify(payload),
      });
      if (!resp.ok) {
        if (sameEditor()) showToast('Failed to update routine');
        return;
      }
      const updated = (await resp.json()) as { id: string };
      savedId = updated.id;
    } else {
      const resp = await fetch('/api/templates', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify(payload),
      });
      if (!resp.ok) {
        if (sameEditor()) showToast('Failed to save routine');
        return;
      }
      const created = (await resp.json()) as { id: string };
      savedId = created.id;
      if (sameEditor()) setEditingTemplateId(created.id);
    }

    await refreshBootstrap();

    if (!sameEditor()) return;
    if (current?.() && savedId) {
      await queueTemplateToTonal(savedId, routineName.trim());
    } else {
      showToast(`Saved "${routineName.trim()}"`);
    }
  };

  const queueTemplateToTonal = async (templateId: string, name: string, userId = activeUser?.id) => {
    beginSelection();
    if (!swonal.programsAvailable && requiresProgramTargets(templates.find(t => t.id === templateId)?.blocks)) {
      showToast(PROGRAM_TARGETS_TRAINER_NOTICE);
      return;
    }
    const resp = await fetch(`/api/templates/${encodeURIComponent(templateId)}/queue`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ userId }),
    });
    if (resp.ok) {
      showToast(`Sent "${name}" to Tonal Kiosk!`);
    } else {
      const err = await resp.json().catch(() => null);
      showToast(err?.error || 'Failed to send routine to Tonal');
    }
  };

  const deleteTemplate = async (templateId: string) => {
    const source = editor.current;
    const resp = await fetch(`/api/templates/${encodeURIComponent(templateId)}`, {
      method: 'DELETE',
    });
    if (resp.ok) {
      await refreshBootstrap();
      if (editor.current === source && editingTemplateId === templateId) resetBuilder();
      showToast('Deleted routine');
    }
  };

  const toggleTemplateArchived = async (tpl: WorkoutTemplate) => {
    const archive = !isArchived(tpl);
    if (await setRoutineArchived(tpl.id, archive)) {
      await refreshBootstrap();
      showToast(archive ? `Archived "${tpl.name}"` : `Restored "${tpl.name}"`);
    } else {
      showToast(archive ? 'Failed to archive routine' : 'Failed to restore routine');
    }
  };

  const triggerMockBle = async (action: 'toggle_weight' | 'spotify_next' | 'emergency_stop') => {
    await fetch('/api/daemon/mock/ble-event', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ action }),
    });
    showToast(`Triggered BLE ${action}`);
  };

  const pickerExit = !isSyncHub && (
    <button type="button" onClick={() => setWeightEnabled(false)}
      className="sticky top-0 z-10 mb-3 w-full py-3 rounded-xl bg-rose-600 text-white font-black">
      WEIGHT OFF
    </button>
  );

  const workoutControls = tab === 'remote' && !showInitialBootstrapState && !isSyncHub && (
    <div className="flex items-center justify-between gap-2 flex-wrap">
      <div className="flex items-center gap-2 min-w-0">
        <button
          type="button"
          onClick={() => openPicker(workoutPickerDialogRef.current)}
          className="h-8 px-2.5 rounded-lg elevated-pill inline-flex items-center gap-1.5 text-xs font-sans font-bold hover:opacity-90 shrink-0"
        >
          <Dumbbell size={13} style={{ color: 'var(--accent-ink)' }} />
          <span>Saved Workouts</span>
        </button>
        {activeExercise && (() => {
          const arms = telemetry.arm_positions;
          const okH = acceptedPositions(activeExercise.allowedHeights, activeExercise.recommendedHeight);
          const okR = acceptedPositions(activeExercise.allowedRotations, activeExercise.recommendedRotation);
          const okA = acceptedPositions(activeExercise.allowedAngles, activeExercise.recommendedAngle);
          const target = formatArmTarget(activeExercise);
          const lH = Math.round(arms?.height?.left ?? 0);
          const rH = Math.round(arms?.height?.right ?? 0);
          const lR = Math.round(arms?.rotation?.left ?? 0);
          const rR = Math.round(arms?.rotation?.right ?? 0);
          const lA = Math.round(arms?.angle?.left ?? 0);
          const rA = Math.round(arms?.angle?.right ?? 0);
          const armsSynced = daemonConnected && armsMatchExercise(activeExercise, arms);
          return (
            <div className="relative inline-block">
              <button
                type="button"
                onClick={() => setShowArmInfo((v) => !v)}
                className={`h-8 px-2.5 rounded-lg inline-flex items-center gap-1.5 text-[11px] font-mono font-bold whitespace-nowrap border ${
                  armsSynced
                    ? 'bg-emerald-500/15 border-emerald-500/40 text-emerald-400'
                    : daemonConnected
                      ? 'bg-amber-500/15 border-amber-500/40 text-amber-300'
                      : 'elevated-pill opacity-85'
                }`}
              >
                <span>
                  {activeAccessory ?? activeExercise.accessory} • {target}
                </span>
                <Info size={12} />
              </button>
              {showArmInfo && (
                <div className="absolute left-0 top-9 w-64 surface-card rounded-xl p-3 shadow-xl border text-[11px] font-mono space-y-1.5 z-30">
                  <div className="flex items-center justify-between font-sans">
                    <span className="font-bold">Live Arm Sync</span>
                    <span className={armsSynced ? 'text-emerald-400 font-bold' : 'text-amber-300 font-bold'}>
                      {armsSynced ? 'SYNCED' : daemonConnected ? 'ADJUST ARMS' : 'OFFLINE'}
                    </span>
                  </div>
                  <div className="space-y-0.5 text-[11px]">
                    <p className="opacity-75">Target  {target}</p>
                    <p>
                      Left    <span className={okH.includes(lH) ? 'text-emerald-400' : 'text-rose-400'}>H{lH}</span>  <span className={okR.includes(lR) ? 'text-emerald-400' : 'text-rose-400'}>R{lR}</span>  <span className={okA.includes(lA) ? 'text-emerald-400' : 'text-rose-400'}>A{lA}</span>
                    </p>
                    <p>
                      Right   <span className={okH.includes(rH) ? 'text-emerald-400' : 'text-rose-400'}>H{rH}</span>  <span className={okR.includes(rR) ? 'text-emerald-400' : 'text-rose-400'}>R{rR}</span>  <span className={okA.includes(rA) ? 'text-emerald-400' : 'text-rose-400'}>A{rA}</span>
                    </p>
                  </div>
                  <p className="font-sans text-[10px] opacity-65 pt-1 border-t border-[var(--border-subtle)]">
                    H: Height 1 bottom–9 top • R: Rotation 2–6 latches (1 stowed) • A: Angle 1 down–5 up (0 folded)
                  </p>
                </div>
              )}
            </div>
          );
        })()}
      </div>

      <div className="flex items-center gap-1.5 shrink-0">
        <button
          type="button"
          onClick={() => stepRoutine(-1)}
          disabled={swonal.busy !== null}
          className="h-8 px-2.5 rounded-lg elevated-pill inline-flex items-center gap-0.5 text-xs font-sans font-bold hover:opacity-90 disabled:opacity-40"
        >
          <ChevronLeft size={14} />
          <span>Prev</span>
        </button>
        <button
          type="button"
          onClick={() => stepRoutine(1)}
          disabled={swonal.busy !== null}
          className="h-8 px-2.5 rounded-lg elevated-pill inline-flex items-center gap-0.5 text-xs font-sans font-bold hover:opacity-90 disabled:opacity-40"
        >
          <span>Next</span>
          <ChevronRight size={14} />
        </button>
        {sessionState.activeSessionId && (
          // The kiosk has Finish Workout beside its step buttons; without one here a Companion lifter
          // could end a workout only by logging its last set, and could not retry a refused finish.
          <button
            type="button"
            onClick={() => void finishActiveWorkout()}
            disabled={swonal.busy !== null}
            className="h-8 px-2.5 rounded-lg elevated-pill inline-flex items-center gap-0.5 text-xs font-sans font-bold hover:opacity-90 disabled:opacity-40"
          >
            <Check size={14} />
            <span>Finish Workout</span>
          </button>
        )}
      </div>
    </div>
  );

  return (
    <div
      className="companion-shell relative swonal-canvas flex flex-col transition-colors duration-300"
      style={{ color: 'var(--text-primary)' }}
    >
      {/* Subtle Architectural Crosshair / Blueprint Grid & Anodized Grain */}
      <div
        aria-hidden="true"
        className="swonal-dot-grid absolute inset-0 pointer-events-none z-0"
      />
      <div
        aria-hidden="true"
        className="swonal-noise-grain absolute inset-0 pointer-events-none z-0"
      />
      {/* Dynamic Ambient Profile Bloom */}
      <div
        aria-hidden="true"
        className="absolute -top-24 -right-24 w-[420px] h-[420px] rounded-full blur-[140px] opacity-80 pointer-events-none z-0 transition-colors duration-500"
        style={{ backgroundColor: 'var(--accent-muted)' }}
      />

      {/* Responsive Header (Mobile compact + Desktop full-width with inline nav) */}
      <header
        className="relative z-20 shrink-0 border-b px-4 lg:px-6 py-3"
        style={{ borderColor: 'var(--border-subtle)', background: 'var(--bg-surface)' }}
      >
        <div className="relative max-w-lg lg:max-w-6xl mx-auto w-full flex items-center justify-between gap-2 lg:gap-4">
          {showInitialBootstrapState && users.length === 0 ? (
            <span className="elevated-pill inline-flex items-center gap-1.5 px-3 py-1.5 rounded-full text-xs font-bold opacity-80 shrink-0">
              {bootstrapState.status === 'error' ? (
                <>
                  <AlertTriangle size={12} className="text-amber-400" />
                  <span>Offline</span>
                </>
              ) : (
                <>
                  <RefreshCw size={12} className="animate-spin" style={{ color: 'var(--accent-ink)' }} />
                  <span>Loading...</span>
                </>
              )}
            </span>
          ) : users.length === 0 && isSyncHub ? (
            <span className="elevated-pill inline-flex items-center gap-1.5 px-3 py-1.5 rounded-full text-xs font-bold opacity-85 shrink-0">
              <span className="w-2 h-2 rounded-full bg-cyan-400" />
              <span>Swonal Sync Hub</span>
            </span>
          ) : (
            <ProfileSwitcher
              users={users}
              activeUserId={activeUser?.id}
              onSelect={switchUser}
              weightEnabled={telemetry.weight_enabled}
              compact
            />
          )}

          {activeUser && swonal.programsAvailable && <button type="button" aria-label="Training calendar" title="Training calendar"
            className="elevated-pill shrink-0 rounded-full p-2" onClick={() => openHomeDestination('calendar')}>
            <CalendarDays size={16}/>
          </button>}
          {/* Desktop Navigation Tabs (replaces bottom bar on >= 1024px screens) */}
          <nav aria-label="Desktop navigation" className="hidden lg:flex items-center gap-1 p-1 rounded-2xl elevated-pill">
            {!isSyncHub && (
              <button
                type="button"
                onClick={() => selectTab('remote')}
                aria-current={tab === 'remote' ? 'page' : undefined}
                className="px-3.5 py-1.5 rounded-xl text-xs font-bold flex items-center gap-1.5 transition"
                style={
                  tab === 'remote'
                    ? { backgroundColor: 'var(--accent-primary)', color: accentTextColor }
                    : { color: 'var(--text-muted)' }
                }
              >
                <Radio size={15} />
                <span>Remote</span>
              </button>
            )}
            <button
              type="button"
              onClick={() => selectTab('history')}
              aria-current={tab === 'history' ? 'page' : undefined}
              className="px-3.5 py-1.5 rounded-xl text-xs font-bold flex items-center gap-1.5 transition"
              style={
                tab === 'history'
                  ? { backgroundColor: 'var(--accent-primary)', color: accentTextColor }
                  : { color: 'var(--text-muted)' }
              }
            >
              <Sliders size={15} />
              <span>History</span>
            </button>
            <button
              type="button"
              onClick={() => selectTab('friends')}
              aria-current={tab === 'friends' ? 'page' : undefined}
              className="px-3.5 py-1.5 rounded-xl text-xs font-bold flex items-center gap-1.5 transition"
              style={
                tab === 'friends'
                  ? { backgroundColor: 'var(--accent-primary)', color: accentTextColor }
                  : { color: 'var(--text-muted)' }
              }
            >
              <Users size={15} />
              <span>Swocial</span>
            </button>
            <button
              type="button"
              onClick={() => selectTab('builder')}
              aria-current={tab === 'builder' ? 'page' : undefined}
              className="px-3.5 py-1.5 rounded-xl text-xs font-bold flex items-center gap-1.5 transition"
              style={
                tab === 'builder'
                  ? { backgroundColor: 'var(--accent-primary)', color: accentTextColor }
                  : { color: 'var(--text-muted)' }
              }
            >
              <Dumbbell size={15} />
              <span>{isSyncHub ? 'Workouts' : 'Builder'}</span>
            </button>
          </nav>

          <div className="flex items-center gap-1.5 shrink-0">
            {!isSyncHub && (
              <>
                <WorkInControl
                  users={users}
                  activeUser={activeUser}
                  sessionState={sessionState}
                  weightEnabled={telemetry.weight_enabled}
                  accentTextColor={accentTextColor}
                  onChange={togglePartnerMode}
                  compact
                />
                <button
                  type="button"
                  onClick={() => {
                    void refreshMusicNow();
                    openPicker(musicDialogRef.current);
                  }}
                  title="Spotify Playlists & Tonal Speakers"
                  aria-label="Open Music & Speakers"
                  className="elevated-pill px-2.5 py-1.5 rounded-xl text-xs font-bold flex items-center gap-1"
                >
                  <Music size={14} style={{ color: 'var(--accent-ink)' }} />
                  <span>Music</span>
                </button>
              </>
            )}
            <a
              href="/settings"
              title={isSyncHub ? 'Server Settings' : 'Application Settings'}
              aria-label={isSyncHub ? 'Server Settings' : 'Application Settings'}
              className="elevated-pill p-1.5 rounded-xl flex items-center justify-center hover:opacity-90"
            >
              <Settings size={15} style={{ color: 'var(--accent-ink)' }} />
            </a>
            <button
              type="button"
              onClick={() => {
                if (!activeUser) return;
                void updateUserPreferences(activeUser.id, {
                  themeMode: isLightTheme ? 'dark' : 'light',
                });
              }}
              className="elevated-pill p-1.5 rounded-xl"
            >
              {isLightTheme ? <Moon size={15} /> : <Sun size={15} />}
            </button>
            {heartRate && (
              <span
                className="elevated-pill px-2.5 py-1 rounded-xl text-xs font-mono font-black tabular-nums flex items-center gap-1.5 border"
                title={
                  heartRate.sensorName
                    ? `${heartRate.sensorName} · Zone ${heartRate.zone} (${heartRate.zoneName})`
                    : `Zone ${heartRate.zone} (${heartRate.zoneName})`
                }
                style={{
                  borderColor:
                    heartRate.zone === 5
                      ? '#EF4444'
                      : heartRate.zone === 4
                        ? '#F59E0B'
                        : heartRate.zone === 3
                          ? '#10B981'
                          : heartRate.zone === 2
                            ? '#3B82F6'
                            : '#64748B',
                }}
              >
                <Heart
                  size={12}
                  className="fill-current"
                  style={{
                    color:
                      heartRate.zone === 5
                        ? '#EF4444'
                        : heartRate.zone === 4
                          ? '#D97706'
                          : heartRate.zone === 3
                            ? '#059669'
                            : heartRate.zone === 2
                              ? '#2563EB'
                              : '#64748B',
                  }}
                />
                <span>{heartRate.bpm}</span>
                <span className="opacity-75">Z{heartRate.zone}</span>
              </span>
            )}
            {isSyncHub ? (
              <div ref={syncHubMenuRef} className="relative">
                <button
                  type="button"
                  onClick={() => setShowSyncHubMenu((prev) => !prev)}
                  aria-expanded={showSyncHubMenu}
                  aria-haspopup="dialog"
                  className="elevated-pill px-2.5 py-1.5 rounded-xl flex items-center justify-center gap-1.5 text-[11px] font-bold hover:opacity-90 transition cursor-pointer"
                  title={
                    !wsConnected
                      ? 'Reconnecting to Sync Hub...'
                      : tonalSyncConnected
                        ? 'Tonal tablet connected and syncing'
                        : 'Sync Hub online — waiting for Tonal tablet to connect'
                  }
                >
                  <span
                    className={`w-2 h-2 rounded-full ${
                      !wsConnected
                        ? 'bg-amber-400 animate-pulse'
                        : tonalSyncConnected
                          ? 'bg-emerald-400'
                          : 'bg-amber-400'
                    }`}
                  />
                  <span className="hidden sm:inline opacity-90">
                    {!wsConnected
                      ? 'Hub Offline'
                      : tonalSyncConnected
                        ? 'Tonal Synced'
                        : 'Tonal Offline'}
                  </span>
                </button>
                {showSyncHubMenu && (
                  <div
                    role="dialog"
                    aria-label="Sync Hub status"
                    className="absolute right-0 top-full mt-2 w-72 sm:w-80 rounded-2xl p-4 border shadow-2xl z-40 space-y-3"
                    style={{
                      backgroundColor: 'var(--bg-surface-solid)',
                      borderColor: 'var(--border-subtle)',
                    }}
                  >
                    <div className="flex items-center justify-between">
                      <span className="text-xs font-black uppercase tracking-wider opacity-75">
                        Sync Hub Status
                      </span>
                      <button
                        type="button"
                        onClick={() => void refreshBootstrap()}
                        className="elevated-pill px-2 py-1 rounded-lg text-[11px] font-bold inline-flex items-center gap-1"
                      >
                        <RefreshCw size={11} />
                        <span>Refresh</span>
                      </button>
                    </div>
                    <div className="space-y-2 text-xs">
                      <div className="flex items-center justify-between">
                        <span className="opacity-75">Browser ↔ Sync Hub</span>
                        <span className="inline-flex items-center gap-1.5 font-bold">
                          <span className={`w-2 h-2 rounded-full ${wsConnected ? 'bg-emerald-400' : 'bg-amber-400'}`} />
                          <span>{wsConnected ? 'Online' : 'Reconnecting'}</span>
                        </span>
                      </div>
                      <div className="flex items-center justify-between">
                        <span className="opacity-75">Tonal Tablet Sync</span>
                        <span className="inline-flex items-center gap-1.5 font-bold">
                          <span
                            className={`w-2 h-2 rounded-full ${
                              tonalSyncConnected ? 'bg-emerald-400' : 'bg-amber-400'
                            }`}
                          />
                          <span>{tonalSyncConnected ? 'Connected' : 'Not connected'}</span>
                        </span>
                      </div>
                    </div>
                    {!tonalSyncConnected && (
                      <p className="text-[11px] opacity-70 leading-relaxed border-t pt-2.5" style={{ borderColor: 'var(--border-subtle)' }}>
                        On your Tonal, open <strong>Settings → Cloud &amp; Home Server Sync</strong> and enter{' '}
                        <code className="font-mono text-[10px] px-1 py-0.5 rounded bg-black/20">
                          {typeof window !== 'undefined' ? window.location.origin : 'http://<server-ip>:3000'}
                        </code>
                        .
                      </p>
                    )}
                    <div className="flex items-center gap-2 pt-1">
                      <a
                        href="/settings"
                        className="flex-1 text-center py-2 rounded-xl text-xs font-black"
                        style={{ backgroundColor: 'var(--accent-primary)', color: accentTextColor }}
                      >
                        Server Settings
                      </a>
                    </div>
                  </div>
                )}
              </div>
            ) : (
              <span
                className="px-2 py-1.5 rounded-xl flex items-center justify-center gap-1.5 text-[10px] font-bold opacity-80"
                title={daemonConnected ? 'Connected to Tonal' : 'Daemon waiting'}
              >
                <span
                  className={`w-2 h-2 rounded-full ${
                    wsConnected && daemonConnected ? 'bg-emerald-400' : 'bg-amber-400'
                  }`}
                />
              </span>
            )}
          </div>
        </div>
      </header>

      {/* Scrollable Main Region (keeps header & bottom nav pinned with zero scroll jank) */}
      <div ref={scrollContainerRef} className="companion-scroll-area relative z-10">
        {/* Toast Feedback: a motor change owed or refused (or a start or finish that failed), and the generic toast,
            each on its own line with its own timer (neither hides the other). Each has its own live region, kept
            mounted (the notice's visually hidden with no notice), so its first message is announced too. The notice's
            dismissal (a load that couldn't be confirmed) sits beside its text, outside the live region, as on the
            kiosk. */}
        <div className="max-w-lg lg:max-w-6xl mx-auto w-full px-4 lg:px-6">
          <div className={swonal.motorNotice ? 'pt-3' : undefined}>
            <div
              className={
                swonal.motorNotice
                  ? 'surface-card rounded-2xl px-4 py-2.5 text-sm font-bold flex items-center gap-2 border'
                  : undefined
              }
              style={swonal.motorNotice ? { borderColor: 'var(--accent-primary)', color: 'var(--accent-ink)' } : undefined}
            >
              {swonal.motorNotice && <AlertTriangle size={16} />}
              <span role="status" aria-live="polite" className={swonal.motorNotice ? undefined : 'sr-only'}>
                {swonal.motorNotice}
              </span>
              {swonal.motorNoticeDismissable && (
                <button
                  type="button"
                  onClick={swonal.dismissUnconfirmedLoad}
                  className="ml-auto shrink-0 min-w-[48px] min-h-[48px] inline-flex items-center justify-center rounded-xl hover:opacity-80"
                  aria-label="Dismiss load notice"
                >
                  <X size={16} />
                </button>
              )}
            </div>
          </div>
          <div role="status" aria-live="polite">
            {toast && (
              <div className="pt-3">
                <div
                  className="surface-card rounded-2xl px-4 py-2.5 text-sm font-bold flex items-center gap-2 border"
                  style={{ borderColor: 'var(--accent-primary)', color: 'var(--accent-ink)' }}
                >
                  <Sparkles size={16} />
                  <span>{toast}</span>
                </div>
              </div>
            )}
          </div>
        </div>

        {/* Non-blocking sync error banner after initial load */}
        {!showInitialBootstrapState && bootstrapState.error && (
          <div className="max-w-lg lg:max-w-6xl mx-auto w-full px-4 lg:px-6 pt-3">
            <div className="surface-card rounded-2xl px-4 py-2.5 text-xs font-bold flex items-center justify-between gap-3 border border-amber-500/40 text-amber-300">
              <span className="flex items-center gap-2 min-w-0">
                <AlertTriangle size={15} className="shrink-0" />
                <span className="truncate">{bootstrapState.error}</span>
              </span>
              <button
                type="button"
                onClick={() => void refreshBootstrap()}
                disabled={bootstrapState.isRefreshing}
                className="elevated-pill px-2.5 py-1 rounded-lg text-xs font-bold shrink-0 inline-flex items-center gap-1"
              >
                <RefreshCw size={12} className={bootstrapState.isRefreshing ? 'animate-spin' : ''} />
                <span>Retry</span>
              </button>
            </div>
          </div>
        )}

        <HealthBanner className="max-w-lg lg:max-w-6xl mx-auto w-full px-4 lg:px-6 pt-3" />

        {/* Main Content */}
        <main className="max-w-lg lg:max-w-6xl mx-auto w-full px-4 lg:px-6 py-4 lg:py-6 pb-6 space-y-4 lg:space-y-6">
          {!showInitialBootstrapState && isSyncHub && users.length === 0 && (
            <section className="surface-card rounded-3xl p-6 border space-y-3" style={{ borderColor: 'var(--border-subtle)' }}>
              <div className="flex items-center gap-2.5">
                <span className="w-2.5 h-2.5 rounded-full bg-cyan-400" />
                <h2 className="text-base font-black tracking-tight">Ready for Your Tonal</h2>
              </div>
              <p className="text-xs sm:text-sm opacity-80 leading-relaxed">
                This Sync Hub started with the built-in exercise catalog and no demo profiles so your Tonal&apos;s real
                lifter profiles are never overwritten. On your Tonal, go to{' '}
                <strong>Application Settings → Cloud &amp; Home Server Sync</strong> and enter{' '}
                <code className="font-mono text-xs px-1.5 py-0.5 rounded bg-black/20">
                  {typeof window !== 'undefined' ? window.location.origin : 'http://<server-ip>:3000'}
                </code>{' '}
                to sync your profiles, workouts, and history automatically.
              </p>
              <div className="flex flex-wrap gap-2 pt-1">
                <a
                  href="/settings"
                  className="px-4 py-2 rounded-xl text-xs font-black"
                  style={{ backgroundColor: 'var(--accent-primary)', color: accentTextColor }}
                >
                  Open Server Settings
                </a>
                <button
                  type="button"
                  onClick={() => void refreshBootstrap()}
                  className="elevated-pill px-4 py-2 rounded-xl text-xs font-bold inline-flex items-center gap-1.5"
                >
                  <RefreshCw size={13} />
                  <span>Check Sync</span>
                </button>
              </div>
            </section>
          )}
          {showInitialBootstrapState ? (
            <section
              role="status"
              aria-live="polite"
              className="surface-card rounded-3xl p-6 text-center space-y-4 mt-4"
            >
              {!isSyncHub && telemetry.weight_enabled ? (
                <button
                  type="button"
                  onClick={() => setWeightEnabled(false)}
                  className="w-full py-3.5 rounded-2xl font-black text-sm tracking-wider uppercase bg-rose-500 text-white shadow-lg"
                >
                  WEIGHT OFF
                </button>
              ) : null}
              {bootstrapState.status === 'error' ? (
                <>
                  <div className="w-12 h-12 rounded-2xl mx-auto flex items-center justify-center bg-amber-500/15 border border-amber-500/35 text-amber-400">
                    <AlertTriangle size={24} />
                  </div>
                  <div className="space-y-1">
                    <h2 className="text-lg font-black tracking-tight">Couldn&apos;t Load Gym State</h2>
                    <p className="text-xs opacity-75">
                      {bootstrapState.error ?? 'Unable to connect to the Swonal server.'}
                    </p>
                  </div>
                  <button
                    type="button"
                    onClick={() => void refreshBootstrap()}
                    disabled={bootstrapState.isRefreshing}
                    className="w-full py-3 rounded-xl font-black text-sm inline-flex items-center justify-center gap-2 disabled:opacity-50"
                    style={{
                      backgroundColor: 'var(--accent-primary)',
                      color: accentTextColor,
                    }}
                  >
                    <RefreshCw size={15} className={bootstrapState.isRefreshing ? 'animate-spin' : ''} />
                    <span>{bootstrapState.isRefreshing ? 'Retrying...' : 'Retry Connection'}</span>
                  </button>
                </>
              ) : (
                <>
                  <div
                    className="w-9 h-9 rounded-full mx-auto border-2 border-cyan-500/20 border-t-cyan-400 animate-spin"
                    style={{ borderTopColor: 'var(--accent-primary)' }}
                  />
                  <div className="space-y-1">
                    <h2 className="text-base font-black tracking-tight">Loading Swonal Companion...</h2>
                    <p className="text-xs opacity-70">
                      {bootstrapState.isSlow
                        ? 'Still connecting to the Swonal server. This is taking longer than usual.'
                        : 'Fetching profiles, exercises, routines, and live gym status.'}
                    </p>
                  </div>
                  {bootstrapState.isSlow ? (
                    <button
                      type="button"
                      onClick={() => void refreshBootstrap()}
                      className="elevated-pill px-4 py-2 rounded-xl text-xs font-bold inline-flex items-center gap-1.5"
                    >
                      <RefreshCw size={13} />
                      <span>Retry Now</span>
                    </button>
                  ) : null}
                </>
              )}
            </section>
          ) : null}

          {!showInitialBootstrapState && activeUser && (isSyncHub || (!telemetry.weight_enabled && !swonal.safetyEvent)) && (
            <div className="space-y-3">
              {swonal.programsAvailable && (destination === 'programs' || destination === 'workouts' || destination === 'calendar') ? null :
                tab === 'profiles' ? <TrainingProfiles users={users} active={activeUser.id} connected={wsConnected}
                  choose={id => { if (!engaged.current && !training) void switchUser(id); }} home={() => selectTab('home')}/> :
                tab === 'home' ? <CompanionHome name={activeUser.name} syncHub={isSyncHub} programs={swonal.programsAvailable}
                ongoing={!!training}
                open={openHomeDestination}/> :
                <button type="button" className="elevated-pill px-4 py-2 rounded-xl text-xs font-bold inline-flex items-center gap-1.5"
                  onClick={() => selectTab('home')}>{destination ? '‹ Home' : 'Home'}</button>}

            </div>
          )}

          {!showInitialBootstrapState && !isSyncHub && tab === 'remote' && (
          <>
            <section className={`surface-card rounded-3xl ${cameraEnabled ? 'p-3 space-y-3' : 'p-5 space-y-5'}`}>
              <div>
                <div className="flex items-start justify-between gap-3">
                  <div className="min-w-0 flex-1">
                    <p className="text-[11px] uppercase tracking-widest font-bold flex flex-wrap items-center gap-x-2 gap-y-1 min-w-0">
                      <span className="opacity-65">Active Movement</span>
                      {sidesTag(sidesOf(activeExercise)) && (
                        <span
                          className="px-2 py-px rounded-full border text-[10px] font-extrabold tracking-wider truncate min-w-0 max-w-full"
                          style={{ borderColor: 'var(--accent-primary)', color: 'var(--accent-ink)' }}
                        >
                          {sidesTag(sidesOf(activeExercise))}
                        </span>
                      )}
                    </p>
                    {!currentStep && exercises.length > 0 ? (
                      <div className="relative inline-flex max-w-full min-h-11 items-center gap-1.5 rounded-lg focus-within:ring-2 focus-within:ring-[var(--accent-primary)]">
                        <h2 className="text-[22px] leading-tight font-black truncate">
                          {activeExercise?.name ?? 'Free Lift'}
                        </h2>
                        {!telemetry.weight_enabled && <ChevronDown size={16} className="shrink-0" aria-hidden="true" />}
                        <select
                          aria-label="Active movement"
                          className="absolute inset-0 w-full cursor-pointer opacity-0 disabled:cursor-default"
                          value={activeExercise?.id ?? ''}
                          disabled={telemetry.weight_enabled || swonal.busy !== null}
                          onChange={(event) => {
                            const exercise = exercises.find(candidate => candidate.id === event.target.value);
                            if (exercise) selectFreeExercise(exercise);
                          }}
                        >
                          {!activeExercise && <option value="" disabled>Select a movement</option>}
                          {exercises.map(exercise => (
                            <option key={exercise.id} value={exercise.id}>
                              {exercise.name}
                            </option>
                          ))}
                        </select>
                      </div>
                    ) : (
                      <h2 className="text-[22px] leading-tight font-black truncate mt-0.5">
                        {activeExercise?.name ?? 'Free Lift'}
                      </h2>
                    )}
                    {(currentStep || !cameraEnabled) && (
                      <p className="text-xs font-semibold opacity-80 mt-0.5">
                        {currentStep
                          ? routineSetLine(currentStep, sidesOf(activeExercise))
                          : 'Free Lift Mode'}
                      </p>
                    )}
                    {(() => {
                      const hint = switchSidesHint(currentStep, restSecondsRemaining, telemetry.weight_enabled);
                      return hint ? (
                        <p className="text-xs font-black mt-0.5" style={{ color: 'var(--accent-ink)' }} role="status">
                          {hint}
                        </p>
                      ) : null;
                    })()}
                    {freeLiftSide !== null && (
                      <button
                        type="button"
                        onClick={toggleFreeLiftSide}
                        className="mt-1 h-8 px-2.5 rounded-lg elevated-pill inline-flex items-center text-xs font-bold hover:opacity-90"
                        aria-label={`Logging side ${freeLiftSide} of a one-side move. Tap to switch sides.`}
                      >
                        Side {freeLiftSide} ⇄
                      </button>
                    )}
                    {currentStep?.sourceSet && <div className="text-xs opacity-80">{currentStep.sourceSet}</div>}
                    {currentStep?.note && <div className="text-sm break-words max-h-16 overflow-auto">{currentStep.note}</div>}
                    {!!currentStep?.targetSeconds && <ProgramInterval interval={swonal.interval} resting={restSecondsRemaining > 0} />}
                  </div>
                  {!isTimedOnly(currentStep) && (!cameraEnabled || !cameraUsesTonalReps) && (
                    <div className="text-right font-mono tabular-nums shrink-0">
                      <p className="text-xs font-bold tracking-wider opacity-65">REPS</p>
                      <p className="text-4xl font-black leading-none mt-0.5">
                        {setRepCount}
                        {currentStep ? (
                          <span className="text-lg opacity-55"> / {currentStep.targetReps}</span>
                        ) : null}
                      </p>
                    </div>
                  )}
                </div>

                {!cameraEnabled && <div className="mt-3">{workoutControls}</div>}
              </div>

              <div className={`flex items-center justify-between gap-4 ${
                telemetry.weight_enabled ? 'sticky top-0 z-10' : ''
              }`}>
                <button
                  type="button"
                  onClick={() => {
                    if (telemetry.weight_enabled) {
                      setWeightEnabled(false);
                    }
                  }}
                  disabled={!telemetry.weight_enabled && !!swonal.safetyEvent}
                  onDoubleClick={() => {
                    if (canEngage) {
                      cancelHoldEngage();
                      toggleWeight();
                    }
                  }}
                  onPointerDown={beginHoldEngage}
                  onPointerUp={cancelHoldEngage}
                  onPointerLeave={cancelHoldEngage}
                  onPointerCancel={cancelHoldEngage}
                  className={`flex-1 border-2 transition select-none flex items-center ${
                    cameraEnabled ? 'min-h-14 justify-between gap-3 rounded-2xl px-4 py-2'
                      : 'flex-col justify-center rounded-3xl py-6'
                  } ${telemetry.weight_enabled ? '' : 'elevated-pill swonal-carbon-pad'} ${
                    holdingEngage ? 'scale-[0.98] opacity-90' : ''
                  }`}
                  style={
                    telemetry.weight_enabled
                      ? {
                          backgroundColor: 'var(--accent-primary)',
                          color: accentTextColor,
                          borderColor: 'var(--accent-primary)',
                          boxShadow: '0 0 28px var(--accent-glow)',
                        }
                      : undefined
                  }
                >
                  <span className="inline-flex items-baseline gap-1.5 font-mono tabular-nums leading-none">
                    <span className={`font-black ${cameraEnabled ? 'text-2xl' : 'text-5xl'}`}>{displayCurrentWeight}</span>
                    <span className={`font-bold opacity-75 ${cameraEnabled ? 'text-xs' : 'text-2xl'}`}>
                      {unitLabel(activeUnit, activeBar)}
                    </span>
                  </span>
                  <span className={`text-xs uppercase tracking-widest font-extrabold ${cameraEnabled ? 'text-right' : 'mt-2'}`}>
                    {telemetry.weight_enabled
                      ? cameraEnabled ? 'Weight off' : 'WEIGHT ON • TAP TO STOP'
                      : swonal.safetyEvent ? 'Safety cutout • Acknowledge below'
                      : holdingEngage
                        ? 'HOLDING TO ENGAGE...'
                        : cameraEnabled ? 'Hold or double-tap to start' : 'WEIGHT OFF • HOLD OR DOUBLE-TAP TO ENGAGE'}
                  </span>
                </button>
              </div>

              {swonal.safetyEvent && (
                <div role="alert" className="rounded-2xl border border-red-400 p-4 space-y-3">
                  <p className="font-bold break-words">Safety cutout · {swonal.safetyEvent.reason}</p>
                  {telemetry.weight_enabled ? <p>Turn the weight off.</p> : (
                    <>
                      <p>Check your setup before engaging again. Acknowledging leaves the weight off.</p>
                      <button type="button" className="elevated-pill rounded-full px-5 py-3 font-bold"
                        onClick={swonal.clearSafetyEvent}>Acknowledge</button>
                    </>
                  )}
                </div>
              )}

              <LiveRepAnalysis
                key={activeUser?.id}
                enabled={cameraEnabled}
                profileId={activeUser?.id}
                onEnabledChange={setCameraEnabled}
                targetReps={currentStep?.targetSeconds ? undefined : currentStep?.targetReps}
                lowerBody={tracksLegs(activeExercise)}
                movementKey={`${activeExercise?.id}:${currentStep?.stepIndex ?? ''}`}
                trackedByTrainer={cameraUsesTonalReps}
                repCount={setRepCount}
                subscribeLiveTelemetry={subscribeLiveTelemetry}
                weightEngaged={telemetry.weight_enabled}
                trainerConnected={wsConnected && daemonConnected}
              />

              {cameraEnabled && workoutControls}

              {/* Left / Right Cable ROM Mini Bars */}
              <div className="grid grid-cols-2 gap-3 font-mono tabular-nums text-xs">
                <div className="elevated-pill rounded-2xl p-3">
                  <div className="flex justify-between mb-1.5">
                    <span>LEFT CABLE</span>
                    <span>{telemetry.left_cable.position.toFixed(0)}</span>
                  </div>
                  <div className="h-2 rounded-full bg-black/25 overflow-hidden">
                    <div
                      className="h-full transition-all duration-75"
                      style={{
                        width: `${Math.min((telemetry.left_cable.position / 200) * 100, 100)}%`,
                        backgroundColor: 'var(--accent-primary)',
                      }}
                    />
                  </div>
                </div>
                <div className="elevated-pill rounded-2xl p-3">
                  <div className="flex justify-between mb-1.5">
                    <span>RIGHT CABLE</span>
                    <span>{telemetry.right_cable.position.toFixed(0)}</span>
                  </div>
                  <div className="h-2 rounded-full bg-black/25 overflow-hidden">
                    <div
                      className="h-full transition-all duration-75"
                      style={{
                        width: `${Math.min((telemetry.right_cable.position / 200) * 100, 100)}%`,
                        backgroundColor: 'var(--accent-primary)',
                      }}
                    />
                  </div>
                </div>
              </div>

              {/* Weight Adjustment Stepper */}
              <div>
                <div className="flex items-center justify-between text-xs uppercase tracking-widest font-bold opacity-65 mb-2">
                  <span>Target Resistance{activeBar ? ' (bar total)' : ''}</span>
                </div>
                <div className="grid grid-cols-4 gap-2">
                  <button
                    type="button"
                    onClick={() =>
                      setWeight(stepPerArm(telemetry.target_weight_lb, -stepLarge, activeUnit, activeBar))
                    }
                    className="elevated-pill py-3 rounded-2xl font-mono font-bold"
                  >
                    -{stepLarge}
                  </button>
                  <button
                    type="button"
                    onClick={() =>
                      setWeight(stepPerArm(telemetry.target_weight_lb, -stepSmall, activeUnit, activeBar))
                    }
                    className="elevated-pill py-3 rounded-2xl font-mono font-bold"
                  >
                    -{stepSmall}
                  </button>
                  <button
                    type="button"
                    onClick={() =>
                      setWeight(stepPerArm(telemetry.target_weight_lb, stepSmall, activeUnit, activeBar))
                    }
                    className="elevated-pill py-3 rounded-2xl font-mono font-bold"
                  >
                    +{stepSmall}
                  </button>
                  <button
                    type="button"
                    onClick={() =>
                      setWeight(stepPerArm(telemetry.target_weight_lb, stepLarge, activeUnit, activeBar))
                    }
                    className="elevated-pill py-3 rounded-2xl font-mono font-bold"
                  >
                    +{stepLarge}
                  </button>
                </div>
              </div>

              {/* Dynamic Mode Pills: a weight mode, then Spotter or Burnout beside it where combining is available. */}
              <div className="flex flex-wrap gap-2">
                {MODE_PILLS.map((id) => {
                  const active = isPillLit(telemetry.profile_mode, id);
                  return (
                    <button
                      key={id}
                      type="button"
                      aria-pressed={active}
                      onClick={() => tapModePill(id)}
                      className={`px-3.5 py-2 rounded-xl text-xs font-bold ${
                        active ? '' : 'elevated-pill opacity-80'
                      }${id === 'spotter' ? ' ml-2' : ''}`}
                      style={
                        active
                          ? { backgroundColor: 'var(--accent-primary)', color: accentTextColor }
                          : undefined
                      }
                    >
                      {modeLabel(id)}
                    </button>
                  );
                })}
              </div>

              {/* Experimental Firmware ROM Modes (only shown when opted in from Admin) */}
              {experimentalModesEnabled && (
                <div className="space-y-1.5 pt-1">
                  <div className="flex items-center gap-1.5 text-[10px] font-black uppercase tracking-wider text-amber-400">
                    <span className="px-1.5 py-0.5 rounded bg-amber-500/20 border border-amber-500/40">
                      EXP
                    </span>
                    <span>Experimental Firmware Modes</span>
                  </div>
                  <div className="flex flex-wrap gap-1.5">
                    {EXPERIMENTAL_DYNAMIC_MODES.map((m) => {
                      const active = telemetry.profile_mode === m.id;
                      return (
                        <button
                          key={m.id}
                          type="button"
                          title={m.description}
                          onClick={() => setWeight(telemetry.target_weight_lb, m.id, m.defaultPct)}
                          className={`px-3 py-1.5 rounded-xl text-xs font-bold ${
                            active ? '' : 'elevated-pill opacity-80 border border-amber-500/30'
                          }`}
                          style={
                            active
                              ? { backgroundColor: 'var(--accent-primary)', color: accentTextColor }
                              : undefined
                          }
                        >
                          {m.label}
                        </button>
                      );
                    })}
                  </div>
                </div>
              )}

              {modeSupportsModifier(telemetry.profile_mode) && (
                <div className="elevated-pill rounded-xl px-3 py-2 flex items-center justify-between text-xs">
                  <span className="font-bold uppercase tracking-wider opacity-75">
                    {liveModeLabel(telemetry.profile_mode)} Extra Load
                  </span>
                  <div className="flex items-center gap-2 font-mono font-bold">
                    <button
                      type="button"
                      onClick={() => {
                        const nextPct = liveModifierPctStep(telemetry.profile_mode, telemetry.modifier_pct, -5);
                        if (nextPct === null) return;
                        setWeight(telemetry.target_weight_lb, telemetry.profile_mode, nextPct);
                      }}
                      className="surface-card px-2.5 py-1 rounded-lg"
                    >
                      -5%
                    </button>
                    <span style={{ color: 'var(--accent-ink)' }}>+{telemetry.modifier_pct}%</span>
                    <button
                      type="button"
                      onClick={() => {
                        const nextPct = liveModifierPctStep(telemetry.profile_mode, telemetry.modifier_pct, 5);
                        if (nextPct === null) return;
                        setWeight(telemetry.target_weight_lb, telemetry.profile_mode, nextPct);
                      }}
                      className="surface-card px-2.5 py-1 rounded-lg"
                    >
                      +5%
                    </button>
                  </div>
                </div>
              )}

              {/* Rest Timer & Set Logging */}
              <div className="border-t pt-4 space-y-3" style={{ borderColor: 'var(--border-subtle)' }}>
                {restSecondsRemaining > 0 && (
                  <div className="elevated-pill rounded-2xl p-3 flex items-center justify-between">
                    <div>
                      <p className="text-[11px] uppercase font-bold opacity-65">Rest Countdown</p>
                      <p
                        className="font-mono tabular-nums text-2xl font-black"
                        style={{ color: 'var(--accent-ink)' }}
                      >
                        {Math.floor(restSecondsRemaining / 60)}:
                        {String(restSecondsRemaining % 60).padStart(2, '0')}
                      </p>
                    </div>
                    <div className="flex gap-2">
                      <button type="button" className="elevated-pill min-h-12 px-3 rounded-xl" onClick={toggleRestPause}>{pausedRest?'Resume':'Pause'}</button>
                    <button
                        type="button"
                        onClick={() => extendRestTimer(15)}
                        className="surface-card px-3 py-2 rounded-xl text-xs font-bold"
                      >
                        +15s
                      </button>
                      <button
                        type="button"
                        onClick={skipRestTimer}
                        className="px-3 py-2 rounded-xl text-xs font-bold text-slate-950 flex items-center gap-1"
                        style={{ backgroundColor: 'var(--accent-primary)' }}
                      >
                        <SkipForward size={14} />
                        <span>Skip Rest</span>
                      </button>
                    </div>
                  </div>
                )}

                <div className="relative flex items-center gap-2">
                  <div className="elevated-pill px-3 py-2.5 rounded-xl text-xs font-bold flex items-center gap-1.5">
                    <button
                      type="button"
                      onClick={() => setShowRpeInfo((v) => !v)}
                      aria-label="Explain RPE Scale"
                      className="opacity-75 hover:opacity-100"
                    >
                      <Info size={13} />
                    </button>
                    <label className="flex items-center gap-1.5">
                      <span>RPE</span>
                      <select
                        value={selectedRpe}
                        onChange={(e) => setSelectedRpe(Number(e.target.value))}
                        className="bg-transparent font-mono outline-none"
                      >
                        {[6, 7, 7.5, 8, 8.5, 9, 9.5, 10].map((v) => (
                          <option key={v} value={v}>
                            {v}
                          </option>
                        ))}
                      </select>
                    </label>
                  </div>
                  {showRpeInfo && (
                    <div className="absolute left-0 bottom-14 w-72 surface-card rounded-xl p-3 shadow-xl border text-[11px] space-y-1 z-30">
                      <p className="font-bold">RPE (Rate of Perceived Exertion, 6–10)</p>
                      <p><strong>7:</strong> ~3 reps left in reserve</p>
                      <p><strong>8:</strong> ~2 reps left (ideal working set)</p>
                      <p><strong>9:</strong> ~1 rep left • <strong>10:</strong> Max effort</p>
                    </div>
                  )}
                  <button
                    type="button"
                    onClick={() => {
                      void completeSet(selectedRpe).then((result) => {
                        if (result === 'logged') showToast('Logged set!');
                      });
                    }}
                    disabled={swonal.busy !== null}
                    className="flex-1 py-3 rounded-2xl font-extrabold text-sm disabled:opacity-40"
                    style={{ backgroundColor: 'var(--accent-primary)', color: accentTextColor }}
                  >
                    Log Set & Start Rest
                  </button>
                </div>
              </div>
            </section>

            {/* Live VBT & Symmetry Strip */}
            <section className="surface-card rounded-3xl p-4 grid grid-cols-2 gap-3">
              <div className="elevated-pill rounded-2xl p-3 space-y-1">
                <div className="flex items-center justify-between gap-1">
                  <span className="text-[10px] font-mono font-extrabold uppercase tracking-wider opacity-70">
                    VBT Velocity
                  </span>
                  <span
                    className={`text-[10px] font-mono font-black ${
                      vbtMetrics.fatigueAlert ? 'text-amber-400' : 'text-emerald-400'
                    }`}
                  >
                    -{Math.round(vbtMetrics.velocityDropPct)}% Drop
                  </span>
                </div>
                <p className="text-lg font-mono font-black tabular-nums">
                  {activeUnit === 'LB'
                    ? (vbtMetrics.currentVelocity / 2.54).toFixed(1)
                    : vbtMetrics.currentVelocity.toFixed(1)}{' '}
                  <span className="text-[11px] opacity-70">
                    {activeUnit === 'LB' ? 'in/s' : 'cm/s'}
                  </span>
                </p>
                <p className="text-[10px] font-mono opacity-65">
                  Peak{' '}
                  {activeUnit === 'LB'
                    ? (vbtMetrics.peakSetVelocity / 2.54).toFixed(1)
                    : vbtMetrics.peakSetVelocity.toFixed(1)}{' '}
                  {activeUnit === 'LB' ? 'in/s' : 'cm/s'}
                </p>
              </div>

              <div className="elevated-pill rounded-2xl p-3 space-y-1">
                <div className="flex items-center justify-between gap-1">
                  <span className="text-[10px] font-mono font-extrabold uppercase tracking-wider opacity-70">
                    Symmetry
                  </span>
                  <span
                    className={`text-[10px] font-mono font-black uppercase ${
                      symmetryMetrics.status === 'critical'
                        ? 'text-rose-400'
                        : symmetryMetrics.status === 'drift'
                          ? 'text-amber-400'
                          : 'text-emerald-400'
                    }`}
                  >
                    {symmetryMetrics.status}
                  </span>
                </div>
                <p className="text-lg font-mono font-black tabular-nums">
                  L {Math.round(symmetryMetrics.leftLoadPct)}%{' '}
                  <span className="opacity-40">/</span> R {Math.round(symmetryMetrics.rightLoadPct)}%
                </p>
                <p className="text-[10px] font-mono opacity-65">
                  Δ {symmetryMetrics.positionDelta.toFixed(1)} ROM
                </p>
              </div>
            </section>

            {/* Hands-Free Voice Control Card (Toggle-Only) */}
            <section className="surface-card rounded-3xl p-4">
              <div className="flex items-center gap-3 min-w-0">
                <button
                  type="button"
                  onClick={toggleCompanionVoice}
                  aria-pressed={isVoiceListening}
                  aria-label={isVoiceListening ? 'Turn Voice Control Off' : 'Turn Voice Control On'}
                  className={`w-11 h-11 rounded-2xl flex items-center justify-center shrink-0 transition ${
                    isVoiceListening
                      ? 'bg-red-500 text-white animate-pulse shadow-md'
                      : 'elevated-pill hover:opacity-90'
                  }`}
                >
                  {isVoiceListening ? (
                    <Mic size={20} />
                  ) : (
                    <MicOff size={20} style={{ color: 'var(--accent-ink)' }} />
                  )}
                </button>
                <div className="min-w-0 flex-1">
                  <div className="flex items-center gap-2">
                    <h3 className="text-sm font-black">Voice Control</h3>
                    <span
                      className={`px-2 py-0.5 rounded-full text-[10px] font-mono font-black uppercase ${
                        isVoiceListening
                          ? 'bg-red-500/20 text-red-400'
                          : 'elevated-pill opacity-70'
                      }`}
                    >
                      {isVoiceListening ? 'On' : 'Off'}
                    </span>
                  </div>
                  <p className="text-xs opacity-75 truncate">
                    {lastVoiceHeard ? `"${lastVoiceHeard}" → ${voiceCoachReply}` : voiceCoachReply}
                  </p>
                </div>
              </div>
              {pendingVoiceAction && (
                <button
                  type="button"
                  onClick={() => void applyPendingVoiceAction()}
                  className="mt-3 w-full min-h-12 px-4 rounded-2xl text-sm font-black"
                  style={{ backgroundColor: 'var(--accent-primary)', color: accentTextColor }}
                >
                  Apply: {pendingVoiceAction.label}
                </button>
              )}
            </section>



            {createPortal(<dialog
              ref={workoutPickerDialogRef}
              closedby="any"
              aria-labelledby="companion-workout-picker-title"
              className="rounded-3xl p-6 max-w-lg w-full max-h-[82vh] overflow-y-auto"
            >
              {pickerExit}
              <div className="flex items-center justify-between mb-4">
                <div className="flex items-center gap-2">
                  <Dumbbell size={20} style={{ color: 'var(--accent-ink)' }} />
                  <h2 id="companion-workout-picker-title" className="text-xl font-black">
                    {showArchivedRoutines ? 'Archived Workouts' : 'Saved Workouts'}
                  </h2>
                </div>
                <select
                  aria-label="Filter saved workouts by lifter"
                  value={routineUserFilter}
                  onChange={(e) => setRoutineUserFilter(e.target.value)}
                  className="elevated-pill px-2.5 py-1.5 rounded-xl text-xs font-bold outline-none"
                >
                  <option value="ACTIVE">
                    {activeUser ? `${activeUser.name} Only` : 'Active Lifter'}
                  </option>
                  <option value="ALL">All Lifters</option>
                  {users
                    .filter((u) => u.id !== activeUser?.id)
                    .map((u) => (
                      <option key={u.id} value={u.id}>
                        {u.name}
                      </option>
                    ))}
                </select>
              </div>
              <div className="flex flex-wrap items-center justify-end gap-2 mb-3">
                <RoutineListControls
                  sort={routineSort}
                  onSortChange={setRoutineSort}
                  archivedView={showArchivedRoutines}
                  onArchivedViewChange={setShowArchivedRoutines}
                  archivedCount={archivedRoutineCount}
                />
              </div>
              <div className="space-y-2.5">
                {(() => {
                  const visibleTemplates = listedTemplates;
                  if (visibleTemplates.length === 0) {
                    return (
                      <p className="text-xs opacity-70 elevated-pill rounded-2xl p-4">
                        {showArchivedRoutines
                          ? 'No archived workouts for this lifter.'
                          : 'No saved workouts for this lifter yet. Create one in the Builder tab.'}
                      </p>
                    );
                  }
                  return visibleTemplates.map((tpl) => {
                    const owner = users.find((u) => u.id === tpl.userId);
                    return (
                      <div
                        key={tpl.id}
                        className="elevated-pill rounded-2xl p-3.5 flex items-center justify-between gap-3"
                      >
                        <div className="min-w-0">
                          <div className="flex items-center gap-2">
                            <span
                              className="w-2.5 h-2.5 rounded-full shrink-0"
                              style={{
                                backgroundColor: owner?.accentColor ?? 'var(--accent-primary)',
                              }}
                            />
                            <p className="font-extrabold text-sm truncate">{tpl.name}</p>
                          </div>
                          <p className="text-xs opacity-70 truncate mt-0.5">
                            {owner?.name} • {tpl.blocks.length} blocks
                          </p>
                        </div>
                        <button
                          type="button"
                          onClick={() => {
                            workoutPickerDialogRef.current?.close();
                            if (!hasCompleteProgramTargets(tpl.blocks)) {
                              showToast('This workout has incomplete per-set targets. Refresh the program before starting.');
                              return;
                            }
                            const current = beginSelection(tpl.userId, true);
                            void startWorkoutTemplate(tpl, isSyncHub).then(result => {
                              if (current() && shouldQueueAfterStart(result, requiresProgramTargets(tpl.blocks))) {
                                return queueTemplateToTonal(tpl.id, tpl.name, tpl.userId);
                              }
                            });
                          }}
                          disabled={swonal.busy !== null}
                          className="px-3.5 py-2 rounded-xl text-xs font-extrabold text-slate-950 shrink-0 disabled:opacity-40"
                          style={{ backgroundColor: 'var(--accent-primary)' }}
                        >
                          Start
                        </button>
                      </div>
                    );
                  });
                })()}
              </div>
              <div className="mt-4 flex justify-end">
                <button
                  type="button"
                  onClick={() => workoutPickerDialogRef.current?.close()}
                  className="elevated-pill px-4 py-2 rounded-xl text-xs font-bold"
                >
                  Close
                </button>
              </div>
            </dialog>, document.body)}

            {/* Collapsible Mock Hardware Handle Shortcuts (shown only in --mock mode) */}
            {isMockMode && (
              <details className="surface-card rounded-3xl p-4">
                <summary className="text-[11px] uppercase tracking-widest font-bold opacity-75 cursor-pointer select-none">
                  Mock Hardware Handle Shortcuts
                </summary>
                <div className="grid grid-cols-3 gap-2 mt-3">
                  <button
                    type="button"
                    onClick={() => void triggerMockBle('toggle_weight')}
                    className="elevated-pill py-2.5 rounded-xl text-xs font-bold"
                  >
                    Handle 1x
                  </button>
                  <button
                    type="button"
                    onClick={() => void triggerMockBle('spotify_next')}
                    className="elevated-pill py-2.5 rounded-xl text-xs font-bold"
                  >
                    Handle 2x (Skip)
                  </button>
                  <button
                    type="button"
                    onClick={() => void triggerMockBle('emergency_stop')}
                    className="bg-red-500/15 border border-red-500/35 text-red-400 py-2.5 rounded-xl text-xs font-bold"
                  >
                    E-Stop Hold
                  </button>
                </div>
              </details>
            )}
          </>
        )}

        {!showInitialBootstrapState && tab === 'builder' && (
          <div className="space-y-4">
            {activeUser && destination !== 'routines' && swonal.programsAvailable && <TrainingPrograms calendar={destination === 'calendar'} action={isSyncHub ? 'Queue next' : 'Start next'} home={destination === 'programs' || destination === 'workouts' || destination === 'calendar' ? ()=>selectTab('home') : undefined} initialWorkouts={destination === 'workouts'} beginSelection={beginSelection} sessions={swonal.sessions} companion={!isSyncHub && telemetry.weight_enabled ? 'locked' : 'available'} server={isSyncHub} userName={activeUser.name} exercises={exercises} key={activeUser.id+(destination ?? '')} userId={activeUser.id} templates={templates}
              busy={swonal.busy !== null} onStart={tpl => {
                const current = beginSelection();
                void startWorkoutTemplate(tpl, isSyncHub).then(result => {
                  if (result !== 'started' || !current()) return;
                  if (!isSyncHub) selectTab('remote');
                  return queueTemplateToTonal(tpl.id, tpl.name);
                });
              }}/>}
            {(!destination || destination === 'routines' || !swonal.programsAvailable) && <>
            {/* Existing Routines + One-Tap Send to Tonal */}
            <section className="surface-card rounded-3xl p-5 space-y-3">
              <div className="flex flex-wrap items-center justify-between gap-2">
                <h2 className="text-lg font-black">
                  {showArchivedRoutines ? 'Archived Routines' : 'Saved Routines'}
                </h2>
                <div className="flex flex-wrap items-center gap-2">
                  <select
                    aria-label="Filter routines by lifter"
                    value={routineUserFilter}
                    onChange={(e) => setRoutineUserFilter(e.target.value)}
                    className="elevated-pill px-2.5 py-1.5 rounded-xl text-xs font-bold outline-none"
                  >
                    <option value="ACTIVE">
                      {activeUser ? `${activeUser.name} Only` : 'Active Lifter'}
                    </option>
                    <option value="ALL">All Lifters</option>
                    {users
                      .filter((u) => u.id !== activeUser?.id)
                      .map((u) => (
                        <option key={u.id} value={u.id}>
                          {u.name}
                        </option>
                      ))}
                  </select>
                  <button
                    type="button"
                    onClick={resetBuilder}
                    className="elevated-pill px-3 py-1.5 rounded-xl text-xs font-bold flex items-center gap-1"
                  >
                    <Plus size={14} />
                    <span>New Routine</span>
                  </button>
                  <RoutineListControls
                    sort={routineSort}
                    onSortChange={setRoutineSort}
                    archivedView={showArchivedRoutines}
                    onArchivedViewChange={setShowArchivedRoutines}
                    archivedCount={archivedRoutineCount}
                  />
                </div>
              </div>

              <div className="space-y-2.5">
                {(() => {
                  const visibleTemplates = listedTemplates;
                  if (visibleTemplates.length === 0) {
                    return (
                      <p className="text-xs opacity-70 elevated-pill rounded-2xl p-4">
                        {showArchivedRoutines
                          ? 'No archived routines for this lifter. Archive one-off workouts you have done to keep this list short.'
                          : 'No saved routines for this lifter yet. Build one below and save it!'}
                      </p>
                    );
                  }
                  return visibleTemplates.map((tpl) => {
                  const owner = users.find((u) => u.id === tpl.userId);
                  const nativeTargets = requiresProgramTargets(tpl.blocks);
                  const targetsComplete = hasCompleteProgramTargets(tpl.blocks);
                  return (
                    <div
                      key={tpl.id}
                      className="elevated-pill rounded-2xl p-3 sm:p-3.5 flex flex-col sm:flex-row sm:items-center sm:justify-between gap-2.5 sm:gap-3"
                    >
                      <div className="min-w-0">
                        <div className="flex items-center gap-2">
                          <span
                            className="w-2.5 h-2.5 rounded-full shrink-0"
                            style={{ backgroundColor: owner?.accentColor ?? 'var(--accent-primary)' }}
                          />
                          <p className="min-w-0 font-extrabold text-sm break-words sm:truncate">{tpl.name}</p>
                        </div>
                        <p className="text-xs opacity-70 truncate mt-0.5">
                          {owner?.name} • {tpl.blocks.length} blocks
                        </p>
                        {nativeTargets && (
                          <details className="mt-2 text-xs break-words">
                            <summary className="cursor-pointer font-bold">View set targets</summary>
                            {targetsComplete ? flattenTemplateBlocks(tpl.blocks, oneSideLookup(exercises)).map(step => (
                              <p key={step.stepIndex} className="mt-1">
                                {exercises.find(ex => ex.id === step.exerciseId)?.name ?? 'Exercise'} · Set {step.setNumber}{step.side ? ` · Side ${step.side}` : ''} · {[
                                  step.targetSeconds && `${step.targetSeconds} sec`,
                                  (!step.targetSeconds || step.targetReps > 1) && `${step.targetReps} reps`,
                                  step.programLoadPct != null && `${step.programLoadPct}%`,
                                  step.mode,
                                  `${step.restSeconds} sec rest`,
                                  step.note,
                                ].filter(Boolean).join(' · ')}
                              </p>
                            )) : <p>Incomplete set targets. Refresh the program.</p>}
                          </details>
                        )}
                      </div>
                      <div className="flex flex-wrap items-center gap-1.5 shrink-0">
                        {!nativeTargets && <button
                          type="button"
                          onClick={() => loadTemplateIntoBuilder(tpl)}
                          className="surface-card px-3 py-2 rounded-xl text-xs font-bold"
                        >
                          Edit
                        </button>}
                        <button
                          type="button"
                          disabled={!targetsComplete || (nativeTargets && !swonal.programsAvailable)}
                          onClick={() => void queueTemplateToTonal(tpl.id, tpl.name)}
                          className="px-3 py-2 rounded-xl text-xs font-extrabold text-slate-950 flex items-center gap-1"
                          style={{ backgroundColor: 'var(--accent-primary)' }}
                        >
                          <Send size={13} />
                          <span>{isSyncHub ? 'Queue for Kiosk' : 'Send to Tonal'}</span>
                        </button>
                        <button
                          type="button"
                          onClick={() => void toggleTemplateArchived(tpl)}
                          className="p-2 rounded-xl hover:bg-[var(--accent-primary)]/15"
                          title={isArchived(tpl) ? 'Restore Routine' : 'Archive Routine'}
                          aria-label={isArchived(tpl) ? `Restore ${tpl.name}` : `Archive ${tpl.name}`}
                        >
                          {isArchived(tpl) ? <ArchiveRestore size={15} /> : <Archive size={15} />}
                        </button>
                        <button
                          type="button"
                          onClick={() => void deleteTemplate(tpl.id)}
                          className="p-2 rounded-xl text-red-400 hover:bg-red-500/15"
                          title="Delete Routine"
                        >
                          <Trash2 size={15} />
                        </button>
                      </div>
                    </div>
                  );
                });
                })()}
              </div>
            </section>

            {/* Workout Builder Composer */}
            <fieldset disabled={savingRoutine} className="surface-card min-w-0 rounded-3xl p-3.5 sm:p-5 space-y-4">
              <h2 className="text-lg font-black">
                {editingTemplateId ? 'Edit Routine' : 'Workout Builder'}
              </h2>

              <div className="space-y-2.5">
                <input
                  type="text"
                  value={routineName}
                  onChange={(e) => setRoutineName(e.target.value)}
                  placeholder="Routine Name (e.g., Sunday Hypertrophy)"
                  className="w-full elevated-pill px-4 py-3 rounded-2xl text-sm font-semibold outline-none"
                />
                <input
                  type="text"
                  value={routineDesc}
                  onChange={(e) => setRoutineDesc(e.target.value)}
                  placeholder="Optional description or focus notes..."
                  className="w-full elevated-pill px-4 py-2.5 rounded-2xl text-xs outline-none"
                />
              </div>

              <div className="space-y-3">
                {blocks.map((block, bIdx) => (
                  <div
                    key={bIdx}
                    draggable
                    onDragStart={() => setDragBlockIdx(bIdx)}
                    onDragOver={(e) => e.preventDefault()}
                    onDrop={() => {
                      if (dragBlockIdx !== null) {
                        moveBlock(dragBlockIdx, bIdx);
                        setDragBlockIdx(null);
                      }
                    }}
                    className="elevated-pill rounded-2xl p-4 space-y-3 border"
                    style={{ borderColor: 'var(--border-subtle)' }}
                  >
                    <div className="flex flex-wrap items-center justify-between gap-2">
                      <div className="flex flex-wrap items-center gap-2">
                        <select
                          value={block.blockType}
                          onChange={(e) =>
                            setBlocks((prev) =>
                              prev.map((b, i) =>
                                i === bIdx
                                  ? { ...b, blockType: e.target.value as BlockType }
                                  : b
                              )
                            )
                          }
                          className="surface-card px-3 py-1.5 rounded-xl text-xs font-extrabold"
                        >
                          {BLOCK_TYPES.map((bt) => (
                            <option key={bt} value={bt}>
                              {bt}
                            </option>
                          ))}
                        </select>
                        <label className="text-xs font-bold flex items-center gap-1">
                          <span>Rest:</span>
                          <input
                            type="number"
                            min={0}
                            max={300}
                            value={block.restSeconds}
                            onChange={(e) =>
                              setBlocks((prev) =>
                                prev.map((b, i) =>
                                  i === bIdx
                                    ? { ...b, restSeconds: Number(e.target.value) }
                                    : b
                                )
                              )
                            }
                            className="w-14 surface-card px-2 py-1 rounded-lg font-mono text-xs text-center"
                          />
                          <span>s</span>
                        </label>
                      </div>

                      <div className="flex items-center gap-1">
                        <button
                          type="button"
                          onClick={() => moveBlock(bIdx, bIdx - 1)}
                          className="surface-card p-1.5 rounded-lg"
                          title="Move Block Up"
                        >
                          <ArrowUp size={14} />
                        </button>
                        <button
                          type="button"
                          onClick={() => moveBlock(bIdx, bIdx + 1)}
                          className="surface-card p-1.5 rounded-lg"
                          title="Move Block Down"
                        >
                          <ArrowDown size={14} />
                        </button>
                        <button
                          type="button"
                          onClick={() => duplicateBlock(bIdx)}
                          className="surface-card p-1.5 rounded-lg"
                          title="Copy Block"
                          aria-label="Copy Block"
                        >
                          <Copy size={14} />
                        </button>
                        {blocks.length > 1 && (
                          <button
                            type="button"
                            onClick={() => removeBlock(bIdx)}
                            className="p-1.5 rounded-lg text-red-400"
                            title="Remove Block"
                          >
                            <Trash2 size={14} />
                          </button>
                        )}
                      </div>
                    </div>

                    {/* Items inside block */}
                    <div className="space-y-2">
                      {block.items.map((item, iIdx) => {
                        const ex = exercises.find((e) => e.id === item.exerciseId);
                        // Smart Bar move: the field shows and takes the bar total (stored per arm).
                        const itemBar = isBarMove(ex);
                        const shownItemWeight = shownWeight(item.targetWeightLb, activeUnit, itemBar);
                        const draft = weightDraft[`${bIdx}-${iIdx}`];
                        const fieldUnit = draft?.unit ?? activeUnit;
                        const experimentalOptions = experimentalRoutineModeOptions(
                          experimentalModesEnabled,
                          routineModes,
                          item.mode
                        );
                        return (
                          <div
                            key={iIdx}
                            className="surface-card rounded-xl p-2.5 sm:p-3 space-y-2.5"
                          >
                            <div className="flex flex-wrap items-center justify-between gap-2">
                              <span className="font-bold text-sm leading-snug min-w-0 flex-1">
                                {ex?.name ?? 'Exercise'}
                              </span>
                              <div className="flex items-center gap-1.5 shrink-0">
                                {/* One-side moves run each set on both sides (Side 1, then Side 2) unless set to one side. */}
                                {ex && offersSidesPick(item, ex) && (() => {
                                  const bothSides = itemIsPerSide(item, () => isOneSideMove(ex));
                                  return (
                                    <button
                                      type="button"
                                      onClick={() =>
                                        updateBlockItem(bIdx, iIdx, { perSide: perSideToStore(!bothSides, ex, item) })
                                      }
                                      className="elevated-pill px-1.5 py-1 rounded-lg text-xs font-bold"
                                      aria-label={`${ex.name}: ${bothSides ? 'both sides, each set as Side 1 then Side 2' : 'one side per set'}. Tap to change.`}
                                    >
                                      {bothSides ? 'Both sides' : 'One side'}
                                    </button>
                                  );
                                })()}
                                {/* Bodyweight moves take no attachment (keep a pick that was already saved). */}
                                {ex && (ex.accessory.toUpperCase() !== 'BODYWEIGHT' || item.accessory) && (
                                  <select
                                    aria-label={`Accessory for ${ex.name}`}
                                    title={`Default uses the lifter's default accessory on the Kiosk, else this exercise's (${ex.accessory.toUpperCase()})`}
                                    value={item.accessory ?? ''}
                                    onChange={(e) =>
                                      updateBlockItem(bIdx, iIdx, {
                                        accessory: normalizeAccessory(e.target.value),
                                      })
                                    }
                                    className="elevated-pill px-1.5 py-1 rounded-lg text-xs font-mono"
                                  >
                                    {/* Shown in the label, not only the tooltip, so touch screens see it too. */}
                                    <option value="">Default ({ex.accessory.toUpperCase()})</option>
                                    {SELECTABLE_ACCESSORIES.map((acc) => (
                                      <option key={acc} value={acc}>
                                        {acc}
                                      </option>
                                    ))}
                                  </select>
                                )}
                                <button
                                  type="button"
                                  onClick={() => removeBlockItem(bIdx, iIdx)}
                                  className="text-red-400 p-1"
                                >
                                  <Trash2 size={14} />
                                </button>
                              </div>
                            </div>
                            <div className="grid grid-cols-2 sm:grid-cols-4 gap-2 text-xs">
                              <label className="flex flex-col gap-1">
                                <span className="opacity-65">Sets</span>
                                <input
                                  type="number"
                                  min={1}
                                  max={15}
                                  value={item.sets}
                                  onChange={(e) =>
                                    updateBlockItem(bIdx, iIdx, {
                                      sets: Math.max(1, Number(e.target.value)),
                                    })
                                  }
                                  className="elevated-pill px-2 py-1.5 rounded-lg font-mono"
                                />
                              </label>
                              <label className="flex flex-col gap-1">
                                <span className="opacity-65">Reps</span>
                                <input
                                  type="number"
                                  min={1}
                                  max={50}
                                  value={item.targetReps}
                                  onChange={(e) =>
                                    updateBlockItem(bIdx, iIdx, {
                                      targetReps: Math.max(1, Number(e.target.value)),
                                    })
                                  }
                                  className="elevated-pill px-2 py-1.5 rounded-lg font-mono"
                                />
                              </label>
                              <label className="flex flex-col gap-1">
                                <span className="opacity-65">{unitLabel(fieldUnit, itemBar)}</span>
                                <input
                                  type="number"
                                  // A bar move: the bar total the machine can save ([storedBarInputRange]: 200 lb on
                                  // a Tonal 1, 250 on a Tonal 2), as the commit holds it; any other move 5-200 lb.
                                  min={itemBar ? storedBarInputRange(fieldUnit).min : fieldUnit === 'KG' ? 2.5 : 5}
                                  max={itemBar ? storedBarInputRange(fieldUnit).max : fieldUnit === 'KG' ? 91 : 200}
                                  step={fieldUnit === 'KG' ? 0.5 : 5}
                                  // AUTO steps (kiosk Auto-Adjust Weights) have no fixed weight: show AUTO, and
                                  // entering a weight turns the step into a fixed weight
                                  value={
                                    draft?.text ?? (item.autoWeight ? '' : shownItemWeight)
                                  }
                                  placeholder={item.autoWeight ? 'AUTO' : undefined}
                                  title={
                                    item.autoWeight
                                      ? `AUTO: lifters with Auto-Adjust Weights turned on in kiosk Settings (off by default) get their own weight, adjusted after each set. Everyone else gets the routine's stored weight (${shownItemWeight} ${activeUnit === 'KG' ? 'kg' : 'lb'}${totalSuffix(itemBar)}). Enter a weight to make it fixed.`
                                      : undefined
                                  }
                                  onChange={(e) => {
                                    const text = e.target.value;
                                    const key = `${bIdx}-${iIdx}`;
                                    setWeightDraft((prev) => ({
                                      ...prev,
                                      [key]: {
                                        text,
                                        unit: prev[key]?.unit ?? activeUnit,
                                        bar: prev[key] ? prev[key].bar : itemBar,
                                      },
                                    }));
                                  }}
                                  onBlur={() => commitWeightDraft(bIdx, iIdx)}
                                  onKeyDown={(e) => {
                                    if (e.key === 'Enter') commitWeightDraft(bIdx, iIdx);
                                  }}
                                  className="elevated-pill px-2 py-1.5 rounded-lg font-mono"
                                />
                              </label>
                              <label className="flex flex-col gap-1">
                                <span className="opacity-65">Mode</span>
                                <select
                                  value={stepWeightModeShown(item.mode, combinedModes)}
                                  onChange={(e) => {
                                    const m = stepModeForModePick(item.mode, e.target.value, combinedModes) as DynamicMode;
                                    updateBlockItem(bIdx, iIdx, {
                                      mode: m,
                                      modifierPct: routineModifierPctForModeChange(m, item.modifierPct),
                                    });
                                  }}
                                  className="elevated-pill px-1.5 py-1.5 rounded-lg"
                                >
                                  {(combinedModes ? WEIGHT_MODES : MODE_PILLS).map((id) => (
                                    <option key={id} value={id}>
                                      {modeLabel(id)}
                                    </option>
                                  ))}
                                  {/* A combined step made elsewhere shows its own mode (no Assist select on this server). */}
                                  {!combinedModes && isComposite(item.mode) && (
                                    <option value={item.mode}>{modeLabel(item.mode)}</option>
                                  )}
                                  {experimentalOptions.length > 0 && (
                                    <optgroup label="Experimental (Firmware ROM)">
                                      {experimentalOptions.map((m) => (
                                        <option key={m.id} value={m.id}>
                                          {/* A step's own mode this server doesn't list: shown, but a save is refused. */}
                                          {`[EXP] ${m.label}${routineModes.includes(m.id) ? '' : " (can't save here)"}`}
                                        </option>
                                      ))}
                                    </optgroup>
                                  )}
                                </select>
                              </label>
                            </div>
                            {combinedModes && (
                              <label className="flex items-center justify-between gap-2 text-xs">
                                <span className="opacity-65">Assist</span>
                                <select
                                  value={assistPart(item.mode) ?? ''}
                                  disabled={!stepTakesAssist(item.mode)}
                                  onChange={(e) =>
                                    updateBlockItem(bIdx, iIdx, {
                                      mode: stepModeForAssistPick(item.mode, e.target.value) as DynamicMode,
                                    })
                                  }
                                  className="elevated-pill px-1.5 py-1.5 rounded-lg disabled:opacity-50"
                                >
                                  <option value="">Off</option>
                                  {ASSISTS.map((id) => (
                                    <option key={id} value={id}>
                                      {modeLabel(id)}
                                    </option>
                                  ))}
                                </select>
                              </label>
                            )}
                            {modeSupportsModifier(item.mode) && (
                              <RoutineModifierPctRow
                                mode={item.mode}
                                modifierPct={item.modifierPct}
                                onChange={(modifierPct) => updateBlockItem(bIdx, iIdx, { modifierPct })}
                              />
                            )}
                          </div>
                        );
                      })}
                    </div>

                    {/* Quick Exercise Adder for Block (Grouped by Body Area) */}
                    <div className="pt-1 space-y-2">
                      <input
                        type="search"
                        value={searchBlockIdx === bIdx ? exerciseSearch : ''}
                        onChange={(e) => {
                          setSearchBlockIdx(bIdx);
                          setExerciseSearch(e.target.value);
                        }}
                        placeholder="Search exercise to add to this block..."
                        className="w-full surface-card px-3 py-2 rounded-xl text-xs outline-none"
                      />
                      <div className="space-y-1.5 max-h-64 overflow-y-auto pr-0.5">
                        {(searchBlockIdx === bIdx ? searchedGroupedExercises : allGroupedExercises)
                          .length === 0 ? (
                          <p className="text-xs opacity-65 px-2 py-1">No matching exercises.</p>
                        ) : (
                          (searchBlockIdx === bIdx
                            ? searchedGroupedExercises
                            : allGroupedExercises
                          ).map(([bodyArea, list]) => (
                            <details
                              key={bodyArea}
                              open={searchBlockIdx === bIdx && Boolean(exerciseSearch.trim())}
                              className="surface-card rounded-xl overflow-hidden"
                            >
                              <summary className="px-3 py-2 text-xs font-extrabold uppercase tracking-wider cursor-pointer select-none flex items-center justify-between">
                                <span>{bodyArea}</span>
                                <span className="opacity-60 font-mono">{list.length}</span>
                              </summary>
                              <div className="px-2 pb-2 space-y-1">
                                {list.map((ex) => (
                                  <button
                                    key={ex.id}
                                    type="button"
                                    onClick={() => addExerciseToBlock(bIdx, ex.id)}
                                    className="w-full elevated-pill px-3 py-2 rounded-lg text-xs font-bold hover:opacity-85 flex items-center justify-between gap-2 text-left"
                                  >
                                    <span className="truncate">{ex.name}</span>
                                    <span className="flex items-center gap-1 shrink-0 text-[10px] opacity-65">
                                      <span>{ex.accessory}</span>
                                      <Plus size={12} style={{ color: 'var(--accent-ink)' }} />
                                    </span>
                                  </button>
                                ))}
                              </div>
                            </details>
                          ))
                        )}
                      </div>
                    </div>
                  </div>
                ))}
              </div>

              <button
                type="button"
                onClick={addBlock}
                className="w-full elevated-pill py-2.5 rounded-2xl text-xs font-bold flex items-center justify-center gap-1.5"
              >
                <ListPlus size={16} />
                <span>Add Block (Warmup / Superset / Circuit)</span>
              </button>

              <div className="grid grid-cols-1 sm:grid-cols-2 gap-2.5 sm:gap-3 pt-2">
                <button
                  type="button"
                  onClick={() => void saveRoutine(false)}
                  className="elevated-pill py-3 rounded-2xl font-extrabold text-sm"
                >
                  {savingRoutine ? <span role="status">Saving…</span> : 'Save Routine'}
                </button>
                <button
                  type="button"
                  onClick={() => void saveRoutine(true)}
                  className="py-3 rounded-2xl font-extrabold text-sm text-slate-950 flex items-center justify-center gap-1.5"
                  style={{ backgroundColor: 'var(--accent-primary)' }}
                >
                  <Send size={15} />
                  <span>{isSyncHub ? 'Save & Queue for Kiosk' : 'Save & Send to Tonal'}</span>
                </button>
              </div>
            </fieldset>
            </>}
          </div>
        )}

        {!showInitialBootstrapState && tab === 'history' && (
          <div className="space-y-4">
            {activeUser && (
              <Suspense fallback={<p role="status">Loading muscle recovery…</p>}>
                <MuscleRecoveryMap
                  key={activeUser.id}
                  userId={activeUser.id}
                  history={sessions}
                  unit={activeUnit}
                />
              </Suspense>
            )}
            <ProgressionAnalytics
              sessions={sessions}
              personalRecords={personalRecords}
              unit={activeUnit}
              isBarExercise={isBarExercise}
            />

            <section className="surface-card rounded-3xl p-5 space-y-3">
              <div className="flex items-center gap-2">
                <Trophy size={20} style={{ color: 'var(--accent-ink)' }} />
                <h2 className="text-lg font-black">
                  {activeUser?.name} Personal Records ({activeUnit})
                </h2>
              </div>
              <div className="grid grid-cols-1 sm:grid-cols-2 gap-2.5">
                {personalRecords.map((pr) => {
                  // Smart Bar moves show the bar total (per arm x 2): the catalog's move first (another client may
                  // have made it a bar move since the records were read), else the one the record kept.
                  const bar = isBarExerciseId(exercises, pr.exerciseId, pr.exercise);
                  return (
                  <div
                    key={pr.id}
                    className="elevated-pill rounded-2xl p-3.5 flex items-center justify-between"
                  >
                    <div>
                      <p className="font-extrabold text-sm">
                        {pr.exercise?.name ?? 'Exercise'}
                      </p>
                      <p className="text-xs opacity-65">{pr.exercise?.muscleGroup}</p>
                    </div>
                    <div className="text-right font-mono tabular-nums">
                      <p
                        className="text-base font-black"
                        style={{ color: 'var(--accent-ink)' }}
                      >
                        {shownWeight(pr.oneRepMaxEst, activeUnit, bar)} {activeUnit}
                        {totalSuffix(bar)} 1RM
                      </p>
                      <p className="text-xs opacity-65">
                        Max {shownWeight(pr.maxWeightLb, activeUnit, bar)} {activeUnit}
                        {totalSuffix(bar)}
                      </p>
                    </div>
                  </div>
                  );
                })}
              </div>
            </section>

            <section className="surface-card rounded-3xl p-5 space-y-3">
              <div className="flex flex-wrap items-center justify-between gap-2">
                <div className="flex items-center gap-2">
                  <History size={20} style={{ color: 'var(--accent-ink)' }} />
                  <h2 className="text-lg font-black">Recent Sessions</h2>
                </div>
                <div className="flex items-center gap-2">
                  <a
                    href={`/api/export/sessions.csv?userId=${encodeURIComponent(activeUser?.id ?? '')}`}
                    className="elevated-pill px-3 py-1.5 rounded-xl text-xs font-bold"
                  >
                    Export CSV
                  </a>
                  <a
                    href={`/api/export/sessions.json?userId=${encodeURIComponent(activeUser?.id ?? '')}`}
                    className="elevated-pill px-3 py-1.5 rounded-xl text-xs font-bold"
                  >
                    Export JSON
                  </a>
                  <a
                    href="/api/admin/backup/db"
                    className="elevated-pill px-3 py-1.5 rounded-xl text-xs font-bold"
                  >
                    Backup DB
                  </a>
                </div>
              </div>
              <div className="space-y-2.5">
                {sessions.map((s) => (
                  <div key={s.id} className="elevated-pill rounded-2xl p-4 space-y-2">
                    <div className="flex items-center justify-between">
                      <span className="font-extrabold text-sm">
                        {s.template?.name ?? 'Free Lift Session'}
                      </span>
                      <span
                        className="font-mono tabular-nums text-sm font-black"
                        style={{ color: 'var(--accent-ink)' }}
                      >
                        {formatDisplayWeight(s.totalVolume, activeUnit, true)} {activeUnit} vol
                      </span>
                    </div>
                    <p className="text-xs opacity-65">
                      {new Date(s.startedAt).toLocaleString()} • {s.setLogs?.length ?? 0} sets logged
                    </p>
                  </div>
                ))}
              </div>
            </section>
          </div>
        )}

        {!showInitialBootstrapState && tab === 'friends' && (
          <div className="space-y-4">
            {/* My Swocial Code & QR Card */}
            <div className="surface-card rounded-3xl p-5 space-y-3.5 border border-white/10">
              <div className="flex items-center justify-between gap-2">
                <div className="flex items-center gap-2">
                  <Users size={18} style={{ color: 'var(--accent-primary)' }} />
                  <span className="font-black text-sm uppercase tracking-wide">My Swocial Code</span>
                </div>
                <div className="flex items-center gap-1.5">
                  <button
                    type="button"
                    onClick={() => setShowFriendQr(!showFriendQr)}
                    className="px-2.5 py-1.5 rounded-xl text-xs font-bold elevated-pill flex items-center gap-1 hover:opacity-90"
                  >
                    <QrCode size={13} />
                    <span>{showFriendQr ? 'Hide QR' : 'Show QR'}</span>
                  </button>
                  <button
                    type="button"
                    disabled={!nostrIdentity?.npub}
                    onClick={() => {
                      if (nostrIdentity?.npub) {
                        void navigator.clipboard.writeText(nostrIdentity.npub);
                        setCopiedFriendNpub(true);
                        setTimeout(() => setCopiedFriendNpub(false), 2000);
                      }
                    }}
                    className="px-3 py-1.5 rounded-xl text-xs font-bold flex items-center gap-1 hover:opacity-90 transition"
                    style={{
                      backgroundColor: 'var(--accent-primary)',
                      color: accentTextColor,
                    }}
                  >
                    {copiedFriendNpub ? <Check size={13} /> : <Copy size={13} />}
                    <span>{copiedFriendNpub ? 'Copied!' : 'Copy Code'}</span>
                  </button>
                </div>
              </div>

              {nostrIdentity ? (
                <div className="space-y-3">
                  <div className="bg-black/30 p-2.5 rounded-xl border border-white/5 font-mono text-xs break-all opacity-85 select-all">
                    {nostrIdentity.npub}
                  </div>
                  {showFriendQr && companionFriendQrUrl && (
                    <div className="flex flex-col items-center justify-center p-4 bg-white rounded-2xl">
                      <img src={companionFriendQrUrl} alt="My Swocial QR Code" className="w-52 h-52" />
                      <p className="text-slate-900 text-[11px] font-bold mt-2">Scan to connect on Swocial</p>
                    </div>
                  )}
                  <div className="flex items-center justify-between text-[11px] opacity-60">
                    <span>Relays: {nostrIdentity.relays?.length ?? 4} connected</span>
                    <button
                      type="button"
                      onClick={() => setShowAddFriendForm(!showAddFriendForm)}
                      className="font-bold underline hover:opacity-100"
                    >
                      {showAddFriendForm ? 'Hide Add Friend' : '+ Add Friend via Code'}
                    </button>
                  </div>
                </div>
              ) : (
                <div className="text-xs opacity-50 py-2">Loading identity...</div>
              )}

              {/* Inline Add Friend Form */}
              {showAddFriendForm && (
                <div className="pt-2 border-t border-white/5 space-y-2.5">
                  <input
                    type="text"
                    placeholder="Friend's Swocial code or hex"
                    value={newFriendCode}
                    onChange={(e) => setNewFriendCode(e.target.value)}
                    className="w-full elevated-pill px-3 py-2 rounded-xl font-mono text-xs focus:outline-none"
                  />
                  <div className="flex gap-2">
                    <input
                      type="text"
                      placeholder="Nickname (optional)"
                      value={newFriendNick}
                      onChange={(e) => setNewFriendNick(e.target.value)}
                      className="flex-1 elevated-pill px-3 py-2 rounded-xl text-xs focus:outline-none"
                    />
                    <button
                      type="button"
                      disabled={!newFriendCode.trim() || addingFriend}
                      onClick={() => void handleCompanionAddFriend()}
                      className="px-4 py-2 rounded-xl text-xs font-bold hover:opacity-90 disabled:opacity-40"
                      style={{ backgroundColor: 'var(--accent-primary)', color: accentTextColor }}
                    >
                      {addingFriend ? 'Adding...' : 'Add'}
                    </button>
                  </div>
                  {addFriendStatus && (
                    <p
                      className={`text-xs font-bold ${
                        addFriendStatus.ok ? 'text-emerald-400' : 'text-rose-400'
                      }`}
                    >
                      {addFriendStatus.text}
                    </p>
                  )}
                </div>
              )}
            </div>

            {/* Header & Sync */}
            <div className="surface-card rounded-3xl p-5 flex items-center justify-between gap-3">
              <div>
                <h2 className="text-lg font-black flex items-center gap-2">
                  <Users size={20} style={{ color: 'var(--accent-primary)' }} />
                  <span>Swocial</span>
                </h2>
                <p className="text-xs opacity-70">
                  Live workout activity and high-fives from your gym buddies.
                </p>
              </div>
              <button
                type="button"
                disabled={friendsFeedSyncing}
                onClick={() => {
                  if (activeUser?.id) void syncFriendsFeed(activeUser.id);
                }}
                className="px-3.5 py-2 rounded-xl text-xs font-bold flex items-center gap-1.5 elevated-pill hover:opacity-90 disabled:opacity-50"
              >
                <RefreshCw size={14} className={friendsFeedSyncing ? 'animate-spin' : ''} />
                <span>{friendsFeedSyncing ? 'Syncing...' : 'Sync'}</span>
              </button>
            </div>

            {/* Feed Items */}
            {friendsFeedLoading ? (
              <div className="surface-card rounded-3xl p-8 text-center text-xs opacity-60">
                Fetching peer workout feed...
              </div>
            ) : friendsFeed.length === 0 ? (
              <div className="surface-card rounded-3xl p-8 text-center space-y-3">
                <Users size={32} className="mx-auto opacity-40" />
                <p className="text-sm font-extrabold">No friend activity yet</p>
                <p className="text-xs opacity-70 max-w-xs mx-auto">
                  Add friends with their Nostr npub key in Settings to view their workouts, celebrate PRs, and share routine templates.
                </p>
                <div className="pt-2">
                  <a
                    href="/settings?tab=friends"
                    className="inline-flex items-center gap-1.5 px-4 py-2 rounded-xl text-xs font-bold"
                    style={{ backgroundColor: 'var(--accent-primary)', color: accentTextColor }}
                  >
                    <Plus size={14} />
                    <span>Manage Friends in Settings</span>
                  </a>
                </div>
              </div>
            ) : (
              <div className="space-y-3">
                {friendsFeed.map((post) => {
                  const isWorkout = post.kind === 30101;
                  const isRoutine = post.kind === 30102;
                  const p = post.payload;
                  const dateStr = new Date(post.createdAt).toLocaleTimeString([], {
                    hour: 'numeric',
                    minute: '2-digit',
                    month: 'short',
                    day: 'numeric',
                  });

                  // Reaction counts
                  const flexCount = post.reactions.filter((r) => r.emoji === '💪').length;
                  const fireCount = post.reactions.filter((r) => r.emoji === '🔥').length;
                  const trophyCount = post.reactions.filter((r) => r.emoji === '🏆').length;

                  return (
                    <article
                      key={post.id}
                      className="surface-card rounded-3xl p-5 space-y-3.5 border border-white/5"
                    >
                      {/* Author Header */}
                      <div className="flex items-center justify-between gap-2">
                        <div className="flex items-center gap-2.5 min-w-0">
                          <div
                            className="w-8 h-8 rounded-xl flex items-center justify-center font-black text-xs shrink-0"
                            style={{
                              backgroundColor: 'var(--accent-primary)',
                              color: accentTextColor,
                            }}
                          >
                            {post.authorName.slice(0, 2).toUpperCase()}
                          </div>
                          <div className="min-w-0">
                            <p className="font-extrabold text-sm truncate">{post.authorName}</p>
                            <p className="text-[11px] opacity-60 font-mono">{dateStr}</p>
                          </div>
                        </div>

                        <span className="px-2.5 py-0.5 rounded-full text-[10px] font-bold uppercase elevated-pill opacity-75">
                          {isWorkout ? 'Workout Completed' : isRoutine ? 'Routine Shared' : 'Activity'}
                        </span>
                      </div>

                      {/* Content Body: Workout */}
                      {isWorkout && (
                        <div className="space-y-3">
                          <div className="flex items-baseline justify-between gap-2">
                            <h3 className="font-black text-base">{p.routineName || 'Free Lift'}</h3>
                            <span
                              className="font-mono tabular-nums text-base font-black shrink-0"
                              style={{ color: 'var(--accent-ink)' }}
                            >
                              {formatDisplayWeight(p.totalVolumeLb || 0, activeUnit, true)} {activeUnit}
                            </span>
                          </div>

                          <div className="grid grid-cols-3 gap-2 text-center text-xs">
                            <div className="elevated-pill rounded-xl p-2">
                              <p className="opacity-60 text-[10px] uppercase font-bold">Sets</p>
                              <p className="font-mono font-black text-sm">{p.setsCount || 0}</p>
                            </div>
                            <div className="elevated-pill rounded-xl p-2">
                              <p className="opacity-60 text-[10px] uppercase font-bold">Reps</p>
                              <p className="font-mono font-black text-sm">{p.repsCount || 0}</p>
                            </div>
                            <div className="elevated-pill rounded-xl p-2">
                              <p className="opacity-60 text-[10px] uppercase font-bold">Duration</p>
                              <p className="font-mono font-black text-sm">
                                {p.durationSec ? `${Math.round(p.durationSec / 60)}m` : '—'}
                              </p>
                            </div>
                          </div>

                          {Array.isArray(p.prs) && p.prs.length > 0 && (
                            <div className="flex flex-wrap items-center gap-1.5 pt-0.5">
                              {p.prs.map((pr: string) => (
                                <span
                                  key={pr}
                                  className="px-2.5 py-1 rounded-xl text-xs font-bold bg-amber-500/15 text-amber-300 border border-amber-500/35 flex items-center gap-1"
                                >
                                  <Trophy size={12} />
                                  <span>PR: {pr}</span>
                                </span>
                              ))}
                            </div>
                          )}
                        </div>
                      )}

                      {/* Content Body: Routine Template */}
                      {isRoutine && (
                        <div className="space-y-3">
                          <div>
                            <h3 className="font-black text-base">{p.name || 'Custom Routine'}</h3>
                            {p.description && (
                              <p className="text-xs opacity-75 mt-1">{p.description}</p>
                            )}
                          </div>
                          <div className="flex items-center justify-between gap-2 pt-1">
                            <span className="text-xs font-mono opacity-65">
                              {Array.isArray(p.blocks) ? `${p.blocks.length} blocks` : 'Structured Routine'}
                            </span>
                            <button
                              type="button"
                              disabled={importingRoutineId === post.id}
                              onClick={() => void handleImportSharedRoutine(post.id)}
                              className="px-3.5 py-2 rounded-xl text-xs font-bold flex items-center gap-1.5 hover:opacity-90 disabled:opacity-50"
                              style={{
                                backgroundColor: 'var(--accent-primary)',
                                color: accentTextColor,
                              }}
                            >
                              {importingRoutineId === post.id ? (
                                <>
                                  <RefreshCw size={13} className="animate-spin" />
                                  <span>Importing...</span>
                                </>
                              ) : (
                                <>
                                  <ListPlus size={14} />
                                  <span>Import Routine</span>
                                </>
                              )}
                            </button>
                          </div>
                        </div>
                      )}

                      {/* Social Reaction Bar */}
                      <div className="flex items-center gap-2 pt-2 border-t border-white/5">
                        <button
                          type="button"
                          onClick={() => void handleReactToPost(post.id, post.authorPubkey, '💪')}
                          className="elevated-pill px-3 py-1.5 rounded-xl text-xs font-bold flex items-center gap-1.5 hover:bg-white/10 active:scale-95 transition"
                        >
                          <span>💪</span>
                          {flexCount > 0 && <span className="font-mono">{flexCount}</span>}
                        </button>
                        <button
                          type="button"
                          onClick={() => void handleReactToPost(post.id, post.authorPubkey, '🔥')}
                          className="elevated-pill px-3 py-1.5 rounded-xl text-xs font-bold flex items-center gap-1.5 hover:bg-white/10 active:scale-95 transition"
                        >
                          <span>🔥</span>
                          {fireCount > 0 && <span className="font-mono">{fireCount}</span>}
                        </button>
                        <button
                          type="button"
                          onClick={() => void handleReactToPost(post.id, post.authorPubkey, '🏆')}
                          className="elevated-pill px-3 py-1.5 rounded-xl text-xs font-bold flex items-center gap-1.5 hover:bg-white/10 active:scale-95 transition"
                        >
                          <span>🏆</span>
                          {trophyCount > 0 && <span className="font-mono">{trophyCount}</span>}
                        </button>
                      </div>
                    </article>
                  );
                })}
              </div>
            )}
          </div>
        )}
        </main>
      </div>

      {!showInitialBootstrapState && activeUser && !isSyncHub && (tab === 'profiles' || tab === 'home' || destination) && (
        <footer className="relative shrink-0 z-10 px-4 py-2 border-t border-[var(--border-subtle)]">
          <div className="max-w-lg lg:max-w-6xl mx-auto flex justify-end">
            <button type="button" className="min-h-12 px-6 rounded-xl border border-rose-500 bg-rose-600/15 text-[var(--text-primary)] font-bold"
              onClick={() => setWeightEnabled(false)}>WEIGHT OFF</button>
          </div>
        </footer>
      )}

      {/* Bottom Mobile Navigation Bar (hidden on desktop >= 1024px where top header nav is used) */}
      <nav
        aria-label="Companion navigation"
        className="companion-bottom-nav lg:hidden relative z-20 shrink-0 border-t"
        style={{ borderColor: 'var(--border-subtle)', backgroundColor: 'var(--bg-surface-solid)' }}
      >
        <div className={`max-w-lg mx-auto grid ${isSyncHub ? 'grid-cols-3' : 'grid-cols-4'} h-[3.25rem]`}>
          {!isSyncHub && (
            <button
              type="button"
              onClick={() => selectTab('remote')}
              aria-current={tab === 'remote' ? 'page' : undefined}
              className="flex flex-col items-center justify-center gap-0.5 text-[11px] font-bold leading-tight"
              style={{ color: tab === 'remote' ? 'var(--accent-primary)' : 'var(--text-muted)' }}
            >
              <Radio size={18} />
              <span>Remote</span>
            </button>
          )}
          <button
            type="button"
            onClick={() => selectTab('history')}
            aria-current={tab === 'history' ? 'page' : undefined}
            className="flex flex-col items-center justify-center gap-0.5 text-[11px] font-bold leading-tight"
            style={{ color: tab === 'history' ? 'var(--accent-primary)' : 'var(--text-muted)' }}
          >
            <Sliders size={18} />
            <span>History</span>
          </button>
          <button
            type="button"
            onClick={() => selectTab('friends')}
            aria-current={tab === 'friends' ? 'page' : undefined}
            className="flex flex-col items-center justify-center gap-0.5 text-[11px] font-bold leading-tight"
            style={{ color: tab === 'friends' ? 'var(--accent-primary)' : 'var(--text-muted)' }}
          >
            <Users size={18} />
            <span>Swocial</span>
          </button>
          <button
            type="button"
            onClick={() => selectTab('builder')}
            aria-current={tab === 'builder' ? 'page' : undefined}
            className="flex flex-col items-center justify-center gap-0.5 text-[11px] font-bold leading-tight"
            style={{ color: tab === 'builder' ? 'var(--accent-primary)' : 'var(--text-muted)' }}
          >
            <Dumbbell size={18} />
            <span>{isSyncHub ? 'Workouts' : 'Builder'}</span>
          </button>
        </div>
      </nav>

      <RepCountDialog
        request={repConfirm}
        accentTextColor={accentTextColor}
        onConfirm={(reps) => {
          void confirmRepCount(reps).then((result) => {
            if (result === 'logged') showToast('Logged set!');
            else if (result === 'set_changed') showToast('The set changed. Nothing was logged.');
          });
        }}
        onCancel={cancelRepConfirm}
        onWeightOff={() => setWeightEnabled(false)}
      />

      <MusicPickerDialog
        dialogRef={musicDialogRef}
        emergencyAction={pickerExit}
        activeUser={activeUser}
        activeProviderId={activeProviderId}
        musicProviders={musicProviders}
        musicState={musicState}
        musicError={musicError}
        clearMusicError={clearMusicError}
        webPlayerEnabled={webPlayerEnabled}
        setWebPlayerEnabled={setWebPlayerEnabled}
        webPlayerReady={webPlayerReady}
        devices={devices}
        playlists={playlists}
        favoritePlaylistIds={favoritePlaylistIds}
        toggleFavoritePlaylist={toggleFavoritePlaylist}
        onRefreshDevices={refreshMusicNow}
        updateUserPreferences={updateUserPreferences}
        transferMusicDevice={transferMusicDevice}
        playPlaylist={playPlaylist}
        fetchPlaylistTracks={fetchPlaylistTracks}
        onPlayPause={toggleMusicPlay}
        onNextTrack={nextTrack}
        onPrevTrack={previousTrack}
        onSetVolume={setMusicVolume}
      />
    </div>
  );
};
