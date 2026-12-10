import { CoachSuggestedAction, DynamicMode, Exercise } from '../types';
import { dynamicModeDefaultPct, formatDisplayWeight, KG_TO_LB, safeBaseWeightLb, WeightUnit } from './units';
import type { LogSetResult } from './setReps';

const NUMBER_WORDS: Record<string, number> = {
  one: 1,
  two: 2,
  three: 3,
  four: 4,
  five: 5,
  six: 6,
  seven: 7,
  eight: 8,
  nine: 9,
  ten: 10,
  eleven: 11,
  twelve: 12,
  fifteen: 15,
  twenty: 20,
  'twenty five': 25,
  'twenty-five': 25,
  thirty: 30,
  'thirty five': 35,
  'thirty-five': 35,
  forty: 40,
  'forty five': 45,
  'forty-five': 45,
  fifty: 50,
  'fifty five': 55,
  'fifty-five': 55,
  sixty: 60,
  'sixty five': 65,
  'sixty-five': 65,
  seventy: 70,
  'seventy five': 75,
  'seventy-five': 75,
  eighty: 80,
  'eighty five': 85,
  'eighty-five': 85,
  ninety: 90,
  'ninety five': 95,
  'ninety-five': 95,
  hundred: 100,
  'one hundred': 100,
};

function parseSpokenNumber(token: string): number | null {
  const cleaned = token.trim().toLowerCase();
  if (!cleaned) return null;
  if (NUMBER_WORDS[cleaned] !== undefined) {
    return NUMBER_WORDS[cleaned];
  }
  const asNum = Number(cleaned);
  return !Number.isNaN(asNum) && asNum > 0 ? asNum : null;
}

const NUMBER_TOKEN_PATTERN =
  '(?:\\d+(?:\\.\\d+)?|twenty[-\\s]five|thirty[-\\s]five|forty[-\\s]five|fifty[-\\s]five|sixty[-\\s]five|seventy[-\\s]five|eighty[-\\s]five|ninety[-\\s]five|one\\s+hundred|one|two|three|four|five|six|seven|eight|nine|ten|eleven|twelve|fifteen|twenty|thirty|forty|fifty|sixty|seventy|eighty|ninety|hundred)';

/** Phrases asking for the weight off (the kiosk's LocalAiCoachEngine DISENGAGE_PHRASES). */
const DISENGAGE_PHRASES = [
  'weight off',
  'turn weight off',
  'turn off weight',
  'stop weight',
  'rack weight',
  'rack it',
  'kill weight',
  'drop load',
  'emergency stop',
  'disable weight',
  'load off',
];
/** [DISENGAGE_PHRASES] in lowercased command text, words split by whitespace. */
const DISENGAGE_PATTERN = new RegExp(`\\b(?:${DISENGAGE_PHRASES.map((p) => p.split(' ').join('\\s+')).join('|')})\\b`);
/**
 * Latin letters (without × and ÷), as a character-class body: Unicode property escapes aren't in the build target
 * (ES2018).
 */
const SPOKEN_LETTERS = 'A-Za-z\\u00C0-\\u00D6\\u00D8-\\u00F6\\u00F8-\\u024F';
/**
 * [DISENGAGE_PHRASES] in text to speak, as the kiosk's SPOKEN_DISENGAGE_REGEX: any case, words split by anything
 * but a letter or digit ("Weight-off", "rack. it"), and not inside a longer word. The letter before it is captured
 * ($1), not looked behind for: lookbehind is not in the build target either, and a RegExp built at runtime isn't
 * transpiled, so it would throw when this module loads on an older browser.
 */
const SPOKEN_DISENGAGE_PATTERN = new RegExp(
  `(^|[^${SPOKEN_LETTERS}])(?:${DISENGAGE_PHRASES.map((p) => p.split(' ').join(`[^${SPOKEN_LETTERS}0-9]*`)).join(
    '|'
  )})(?![${SPOKEN_LETTERS}])`,
  'gi'
);
/** Characters text-to-speech doesn't say, which could hide a phrase inside a word (the kiosk's list). */
const SILENT_CHARACTERS = /[­​‌⁠﻿]/g;

/**
 * Whether [prompt] asks for the weight off anywhere in it, also next to another command ("next set rack it"),
 * for which matchClientVoiceCommand returns the other command.
 */
export function isDisengageVoiceCommand(prompt: string): boolean {
  return DISENGAGE_PATTERN.test(prompt.trim().toLowerCase().replace(/[.!?]+$/g, ''));
}

/**
 * [text] as the Companion speaks it: each weight-off phrase reads "motor off", as the kiosk's spokenCoachText
 * speaks its replies, so the phone's own microphone hearing it doesn't send a weight off.
 */
export function spokenVoiceText(text: string): string {
  return text.replace(SILENT_CHARACTERS, '').replace(SPOKEN_DISENGAGE_PATTERN, '$1motor off');
}

/**
 * [weightLb] as a voice button shows it, in [unit]: a step ([exact]) in kg to the tenth, so a half-pound step
 * never reads as 0 kg; a weight as the dial rounds it.
 */
function labelWeight(weightLb: number, unit: WeightUnit, exact: boolean): string {
  return `${formatDisplayWeight(weightLb, unit, exact)} ${unit === 'KG' ? 'kg' : 'lb'}`;
}

/**
 * [action] labeled with what a tap sends, in [unit]: a step capped at 20 lb either way, a weight inside 5–200 lb.
 * Other actions keep their label.
 */
export function voiceActionLabel(action: CoachSuggestedAction, unit: WeightUnit): string {
  if (action.type === 'set_weight_delta' && action.deltaLb !== undefined) {
    const deltaLb = Math.max(-20, Math.min(20, action.deltaLb));
    return deltaLb >= 0 ? `Add +${labelWeight(deltaLb, unit, true)}` : `Drop -${labelWeight(-deltaLb, unit, true)}`;
  }
  if (action.type === 'set_weight_target' && action.targetLb !== undefined) {
    return `Set Weight to ${labelWeight(Math.max(5, Math.min(200, action.targetLb)), unit, false)}`;
  }
  return action.label;
}

/**
 * [action] as the Companion offers it: a weight lowered to what the dial sends in [profile] at [modifierPct]
 * ([safeBaseWeightLb]: 5–200 lb, less in a mode that adds load), labeled with it ([voiceActionLabel]), so a tap
 * sends the weight its button shows.
 */
export function offeredVoiceAction(
  action: CoachSuggestedAction,
  unit: WeightUnit,
  profile: string,
  modifierPct: number
): CoachSuggestedAction {
  const shown =
    action.type === 'set_weight_target' && action.targetLb !== undefined
      ? { ...action, targetLb: safeBaseWeightLb(action.targetLb, profile, modifierPct) }
      : action;
  return { ...shown, label: voiceActionLabel(shown, unit) };
}

/**
 * Whether the dial still sends [action]'s load as its button showed it, from [currentLb] in [profile] at
 * [modifierPct]: a weight, or the current one plus a step (at most 20 lb), on the dial's half pounds and not cut
 * down by the range or the mode ([safeBaseWeightLb]). Anything but a load always is.
 */
export function voiceActionFitsDial(
  action: CoachSuggestedAction,
  currentLb: number,
  profile: string,
  modifierPct: number
): boolean {
  let loadLb: number;
  if (action.type === 'set_weight_delta' && action.deltaLb !== undefined) {
    loadLb = currentLb + Math.max(-20, Math.min(20, action.deltaLb));
  } else if (action.type === 'set_weight_target' && action.targetLb !== undefined) {
    loadLb = action.targetLb;
  } else {
    return true;
  }
  const onDial = Math.round(loadLb * 2) / 2;
  return safeBaseWeightLb(onDial, profile, modifierPct) === onDial;
}

/** What a tap says when the dial can no longer send its load as shown ([voiceActionFitsDial]); nothing is sent. */
export function voiceDialRangeReply(unit: WeightUnit, profile: string, modifierPct: number): string {
  const top = safeBaseWeightLb(200, profile, modifierPct);
  return `The dial allows ${formatDisplayWeight(5, unit)}–${formatDisplayWeight(top, unit)} ${unit === 'KG' ? 'kg' : 'lb'} now. Ask the Coach again.`;
}

/** The weight off a heard weight-off phrase runs. */
export const VOICE_WEIGHT_OFF_ACTION: CoachSuggestedAction = {
  type: 'set_weight_enabled',
  enabled: false,
  label: 'Turn Weight Off',
};

/**
 * Fast client-side voice command matcher for zero-latency execution from AirPods / Bluetooth mics.
 */
export function matchClientVoiceCommand(
  prompt: string,
  activeUnit: WeightUnit = 'LB'
): CoachSuggestedAction | null {
  const q = prompt.trim().toLowerCase().replace(/[.!?]+$/g, '');
  if (!q) return null;

  const resolveSpokenUnit = (suffix?: string): WeightUnit => {
    const s = suffix?.toLowerCase();
    if (s === 'kg' || s === 'kilos') return 'KG';
    if (s === 'lb' || s === 'lbs' || s === 'pound' || s === 'pounds') return 'LB';
    return activeUnit === 'KG' ? 'KG' : 'LB';
  };
  const roundHalfLb = (lb: number) => Math.round(lb * 2) / 2;

  // 1. Weight adjustments (delta up / down with digits or number words)
  const addRegex = new RegExp(
    `(?:add|increase(?:\\s+weight)?(?:\\s+by)?|plus|up(?:\\s+by)?|bump(?:\\s+up)?(?:\\s+by)?|heavier(?:\\s+by)?|raise(?:\\s+weight)?(?:\\s+by)?)\\s+(${NUMBER_TOKEN_PATTERN})\\s*(lb|lbs|pound|pounds|kg|kilos)?\\b`,
    'i'
  );
  const addMatch = q.match(addRegex);
  if (addMatch) {
    const rawNum = parseSpokenNumber(addMatch[1]);
    if (rawNum !== null) {
      const unit = resolveSpokenUnit(addMatch[2]);
      const deltaLb = Math.max(0.5, Math.min(20, roundHalfLb(unit === 'KG' ? rawNum * KG_TO_LB : rawNum)));
      return {
        type: 'set_weight_delta',
        deltaLb,
        label: voiceActionLabel({ type: 'set_weight_delta', deltaLb, label: '' }, activeUnit),
      };
    }
  }

  const dropRegex = new RegExp(
    `(?:drop|decrease(?:\\s+weight)?(?:\\s+by)?|lower(?:\\s+weight)?(?:\\s+by)?|reduce(?:\\s+weight)?(?:\\s+by)?|minus|subtract|down(?:\\s+by)?|lighter(?:\\s+by)?|remove)\\s+(${NUMBER_TOKEN_PATTERN})\\s*(lb|lbs|pound|pounds|kg|kilos)?\\b`,
    'i'
  );
  const dropMatch = q.match(dropRegex);
  if (dropMatch) {
    const rawNum = parseSpokenNumber(dropMatch[1]);
    if (rawNum !== null) {
      const unit = resolveSpokenUnit(dropMatch[2]);
      const deltaLb = -Math.max(0.5, Math.min(20, roundHalfLb(unit === 'KG' ? rawNum * KG_TO_LB : rawNum)));
      return {
        type: 'set_weight_delta',
        deltaLb,
        label: voiceActionLabel({ type: 'set_weight_delta', deltaLb, label: '' }, activeUnit),
      };
    }
  }

  // 2. Absolute weight target ("set weight to 50 pounds", "make it 45 lbs", "set weight 60", "weight to 35")
  const targetRegex = new RegExp(
    `(?:set\\s+(?:the\\s+)?weight\\s+(?:to\\s+)?|change\\s+(?:the\\s+)?weight\\s+to\\s+|make\\s+(?:it|the\\s+weight)\\s+|weight\\s+to\\s+)(${NUMBER_TOKEN_PATTERN})\\s*(lb|lbs|pound|pounds|kg|kilos)?\\b`,
    'i'
  );
  const targetMatch = q.match(targetRegex);
  if (targetMatch) {
    const rawNum = parseSpokenNumber(targetMatch[1]);
    if (rawNum !== null) {
      const unit = resolveSpokenUnit(targetMatch[2]);
      const targetLb = Math.max(5, Math.min(200, roundHalfLb(unit === 'KG' ? rawNum * KG_TO_LB : rawNum)));
      return {
        type: 'set_weight_target',
        targetLb,
        label: voiceActionLabel({ type: 'set_weight_target', targetLb, label: '' }, activeUnit),
      };
    }
  }

  // 3. Workout modes
  if (/\b(?:eccentric\s+mode|switch\s+to\s+eccentric|turn\s+on\s+eccentric|enable\s+eccentric)\b/.test(q)) {
    return { type: 'set_mode', mode: 'ECCENTRIC', label: 'Switch to Eccentric Mode' };
  }
  if (/\b(?:chains?\s+mode|switch\s+to\s+chains?|turn\s+on\s+chains?|enable\s+chains?)\b/.test(q)) {
    return { type: 'set_mode', mode: 'CHAINS', label: 'Switch to Chains Mode' };
  }
  if (/\b(?:spotter\s+mode|switch\s+to\s+spotter|turn\s+on\s+spotter|enable\s+spotter)\b/.test(q)) {
    return { type: 'set_mode', mode: 'SPOTTER', label: 'Switch to Spotter Mode' };
  }
  if (/\b(?:burnout\s+mode|switch\s+to\s+burnout|turn\s+on\s+burnout|enable\s+burnout)\b/.test(q)) {
    return { type: 'set_mode', mode: 'BURNOUT', label: 'Switch to Burnout Mode' };
  }
  if (
    /\b(?:standard\s+mode|normal\s+mode|switch\s+to\s+standard|switch\s+to\s+normal|turn\s+on\s+standard)\b/.test(
      q
    )
  ) {
    return { type: 'set_mode', mode: 'STANDARD', label: 'Switch to Standard Mode' };
  }

  // 4. Workouts & Routine / Exercise control
  if (/\b(?:next\s+exercise|next\s+workout|next\s+movement|skip\s+exercise|skip\s+movement)\b/.test(q)) {
    return { type: 'next_exercise', label: 'Next Exercise' };
  }
  if (
    /\b(?:prev(?:ious)?\s+exercise|prev(?:ious)?\s+workout|prev(?:ious)?\s+movement|last\s+exercise|go\s+back\s+an?\s+exercise)\b/.test(
      q
    )
  ) {
    return { type: 'prev_exercise', label: 'Previous Exercise' };
  }

  const selectExMatch = prompt
    .trim()
    .replace(/[.!?]+$/g, '')
    .match(
      /^(?:switch\s+(?:exercise\s+|workout\s+|movement\s+)?to|change\s+(?:exercise\s+|workout\s+|movement\s+)?to|select\s+exercise|load\s+exercise|start\s+exercise|do)\s+(.+)$/i
    );
  if (selectExMatch) {
    const candidate = selectExMatch[1].trim();
    const lowerCand = candidate.toLowerCase();
    const isModeOrWeight =
      /\b(?:standard|normal|eccentric|chains?|spotter|burnout)\b/.test(lowerCand) ||
      /^\d+\s*(?:lb|lbs|pound|pounds|kg)?$/.test(lowerCand);
    if (candidate.length >= 2 && !isModeOrWeight) {
      return {
        type: 'select_exercise',
        exerciseQuery: candidate,
        label: `Switch to ${candidate}`,
      };
    }
  }

  // 5. Rest & Set completion
  if (
    q.includes('skip rest') ||
    q.includes('end rest') ||
    q.includes('start set now') ||
    q.includes('next set')
  ) {
    return { type: 'skip_rest', label: 'Skip Rest Timer' };
  }

  if (/\b(?:complete\s+set|log\s+set|finish\s+set|done\s+with\s+set|end\s+set)\b/.test(q)) {
    return { type: 'complete_set', label: 'Complete & Log Set' };
  }

  // 6. Weight Enable / Disable / Toggle
  if (/\b(?:toggle\s+weight)\b/.test(q)) {
    return { type: 'toggle_weight', label: 'Toggle Weight' };
  }
  if (DISENGAGE_PATTERN.test(q)) {
    return VOICE_WEIGHT_OFF_ACTION;
  }
  if (
    /\b(?:weight\s+on|turn\s+weight\s+on|turn\s+on\s+weight|start\s+weight|engage\s+weight|enable\s+weight|load\s+on)\b/.test(
      q
    )
  ) {
    return {
      type: 'set_weight_enabled',
      enabled: true,
      label: 'Turn Weight On',
    };
  }

  return null;
}

export function findMatchingExercise(exercises: Exercise[], query: string): Exercise | null {
  const q = query.trim().toLowerCase();
  if (!q) return null;
  const exact = exercises.find((e) => e.name.toLowerCase() === q);
  if (exact) return exact;
  const includes = exercises.find((e) => e.name.toLowerCase().includes(q));
  if (includes) return includes;
  const words = q.split(/\s+/).filter((w) => w.length >= 3);
  if (words.length > 0) {
    let best: Exercise | null = null;
    let bestScore = 0;
    for (const ex of exercises) {
      const lower = ex.name.toLowerCase();
      const score = words.reduce((acc, w) => (lower.includes(w) ? acc + 1 : acc), 0);
      if (score > bestScore) {
        bestScore = score;
        best = ex;
      }
    }
    if (bestScore > 0) return best;
  }
  return null;
}

/**
 * Whether a heard command runs as soon as it is heard: only a weight off. Every other command waits for a tap
 * (a phone near the Tonal can hear the kiosk's own speech).
 */
export function voiceActionRunsAtOnce(action: CoachSuggestedAction): boolean {
  return action.type === 'set_weight_enabled' && action.enabled === false;
}

/**
 * Whether a heard command would engage the weight ("weight on", or a toggle). It is not offered: one tap of an
 * offer must not engage the motor, so the reply names the weight button instead.
 */
export function voiceActionNeedsEngageControl(action: CoachSuggestedAction): boolean {
  return (action.type === 'set_weight_enabled' && action.enabled === true) || action.type === 'toggle_weight';
}

/** Shown instead of an offer to engage. */
export const VOICE_ENGAGE_REPLY = 'Hold or double-tap the weight button to engage.';

/** Whether a tapped offer changes the load, which waits for the weight off: a step, a weight or a mode. */
export function voiceActionWaitsForWeightOff(action: CoachSuggestedAction): boolean {
  return action.type === 'set_weight_delta' || action.type === 'set_weight_target' || action.type === 'set_mode';
}

/**
 * Whether an offer acts on the workout as it stands (the set shown, the routine step, the rest): it goes once the
 * workout moves on, so a tap never completes or skips a later set than the one it was heard for.
 */
export function voiceActionFollowsWorkout(action: CoachSuggestedAction): boolean {
  return (
    action.type === 'complete_set' ||
    action.type === 'next_exercise' ||
    action.type === 'prev_exercise' ||
    action.type === 'skip_rest'
  );
}

/**
 * Where the workout stands, for [voiceActionFollowsWorkout]: the session, the exercise, the routine step's set,
 * and the set boundaries this client has seen ([setGeneration]: a set logged here or by another client, also in
 * Free Lift, where no step changes).
 */
export function voiceWorkoutPosition(
  sessionId: string | null | undefined,
  exerciseId: string | null | undefined,
  step: { stepIndex: number; setNumber: number } | null | undefined,
  setGeneration: number
): string {
  return [sessionId ?? '', exerciseId ?? '', step?.stepIndex ?? '', step?.setNumber ?? '', setGeneration].join('|');
}

/**
 * Whether a workout offer ([voiceActionFollowsWorkout]) heard at one position ([heardWorkoutAt], and the rest timer
 * it saw, [heardRestAt]) no longer applies now: the workout moved on, or, for a Skip Rest, the rest timer changed (a
 * new rest, or time added on another device), so it would skip a rest it wasn't heard for.
 */
export function voiceOfferMovedOn(
  action: CoachSuggestedAction,
  heardWorkoutAt: string,
  heardRestAt: number | null,
  workoutAtNow: string,
  restAtNow: number | null
): boolean {
  if (!voiceActionFollowsWorkout(action)) return false;
  return heardWorkoutAt !== workoutAtNow || (action.type === 'skip_rest' && heardRestAt !== restAtNow);
}

/** Shown instead of a workout offer heard before the workout moved on. */
export const VOICE_WORKOUT_CHANGED_REPLY = 'The workout changed since. Say it again.';

/** Shown when a tapped coach weight change meets the weight on (the kiosk's own message). */
export const COACH_LOAD_WHILE_ENGAGED_REPLY = 'Disengage weight before applying Coach load change';

/** Shown when a heard command is offered as a button to tap. */
export const VOICE_SUGGESTION_REPLY = 'Tap the suggestion to apply it.';

export interface VoiceActionHandlers {
  currentWeightLb: number;
  activeUnit: WeightUnit;
  exercises: Exercise[];
  setTargetWeight: (weightLb: number, mode?: DynamicMode, modifierPct?: number) => void;
  setWeightEnabled: (enabled: boolean) => void;
  toggleWeight: () => void;
  setWeightMode: (mode: DynamicMode, modifierPct?: number) => void;
  stepRoutine: (delta: number) => void;
  selectExercise: (exercise: Exercise) => void;
  skipRest: () => void;
  /** Logs the set, or opens the rep prompt when nothing was counted; says which. */
  completeSet: () => LogSetResult | Promise<LogSetResult>;
}

/**
 * What the coach says after "complete set": taken from what the log did, not from a rep count read
 * before it (the held count can change before React re-renders it).
 */
export function completeSetReply(result: LogSetResult): string {
  switch (result) {
    case 'logged':
      return 'Set logged. Great work, take your rest!';
    case 'needs_reps':
      // Nothing counted: completeSet() asks for the rep count on screen instead of logging (issue #16).
      return 'No reps counted. Enter your reps on screen to log the set.';
    case 'set_changed':
      return 'The set changed. Nothing was logged.';
    default:
      return 'Could not log the set.';
  }
}

/**
 * What the coach says when "complete set" failed without an answer (the request threw, e.g. the
 * connection dropped): the set may have been stored before that, so a retry could log it twice.
 * A definite refusal (an HTTP error) still says "Could not log the set."
 */
export const COMPLETE_SET_UNCONFIRMED_REPLY =
  "Couldn't confirm the set was logged. Check your history before logging it again.";

/**
 * Executes a CoachSuggestedAction immediately against UI state and returns a crisp spoken confirmation string,
 * worded so a microphone hearing it doesn't read it as a command again.
 */
export function executeCoachSuggestedAction(
  action: CoachSuggestedAction,
  handlers: VoiceActionHandlers
): string | Promise<string> {
  const unitLabel = handlers.activeUnit === 'KG' ? 'kilograms' : 'pounds';

  switch (action.type) {
    case 'set_weight_delta': {
      // deltaLb is ALWAYS canonical pounds from matchClientVoiceCommand / AI coach endpoints
      const deltaLbCanonical = Math.max(-20, Math.min(20, action.deltaLb ?? 0));
      const nextLb = Math.max(5, Math.min(200, handlers.currentWeightLb + deltaLbCanonical));
      handlers.setTargetWeight(nextLb);
      // To the tenth, as the button showed it ("Add +2.3 kg").
      const dispDelta = formatDisplayWeight(Math.abs(deltaLbCanonical), handlers.activeUnit, true);
      const dispTarget = formatDisplayWeight(nextLb, handlers.activeUnit);
      const verb = deltaLbCanonical >= 0 ? 'Adding' : 'Dropping';
      return `${verb} ${dispDelta} ${unitLabel}. Target is now ${dispTarget} ${unitLabel}.`;
    }
    case 'set_weight_target': {
      // targetLb is ALWAYS canonical pounds
      const targetLbCanonical = action.targetLb ?? handlers.currentWeightLb;
      const clampedLb = Math.max(5, Math.min(200, targetLbCanonical));
      handlers.setTargetWeight(clampedLb);
      const dispTarget = formatDisplayWeight(clampedLb, handlers.activeUnit);
      return `Target set to ${dispTarget} ${unitLabel}.`;
    }
    case 'set_mode': {
      const rawMode = (action.mode ?? 'STANDARD').toLowerCase() as DynamicMode;
      handlers.setWeightMode(rawMode, dynamicModeDefaultPct(rawMode));
      const modeName = rawMode.charAt(0).toUpperCase() + rawMode.slice(1);
      return `Now in ${modeName}.`;
    }
    case 'next_exercise': {
      handlers.stepRoutine(1);
      return 'Moving on.';
    }
    case 'prev_exercise': {
      handlers.stepRoutine(-1);
      return 'Going back one.';
    }
    case 'select_exercise': {
      const query = action.exerciseQuery ?? '';
      const matched = findMatchingExercise(handlers.exercises, query);
      if (matched) {
        handlers.selectExercise(matched);
        return `Switching to ${matched.name}.`;
      }
      // Not the lifter's words: a microphone hearing them back could read a command in them.
      return 'Could not find that exercise.';
    }
    case 'skip_rest': {
      handlers.skipRest();
      return "Rest timer skipped. Let's work!";
    }
    case 'complete_set': {
      // The only action whose reply waits: it depends on whether the set was logged.
      let result: Promise<LogSetResult>;
      try {
        result = Promise.resolve(handlers.completeSet());
      } catch {
        // Thrown before any request was made: nothing was logged.
        result = Promise.resolve('not_logged');
      }
      return result.then(completeSetReply, () => COMPLETE_SET_UNCONFIRMED_REPLY);
    }
    case 'set_weight_enabled': {
      const enable = Boolean(action.enabled);
      handlers.setWeightEnabled(enable);
      return enable
        ? "Weight engaged. Let's work!"
        : 'Weight release requested.';
    }
    case 'toggle_weight': {
      handlers.toggleWeight();
      return 'Toggling weight.';
    }
    default:
      return action.label;
  }
}

export function speakCoachAudio(text: string, soundMuted = false) {
  if (soundMuted || typeof window === 'undefined' || !('speechSynthesis' in window)) return;
  try {
    window.speechSynthesis.cancel();
    const utter = new SpeechSynthesisUtterance(text);
    utter.rate = 1.05;
    utter.pitch = 1.0;
    window.speechSynthesis.speak(utter);
  } catch {
    // Ignore speech synthesis errors in headless environments
  }
}
