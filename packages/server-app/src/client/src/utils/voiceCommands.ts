import { CoachSuggestedAction, DynamicMode, Exercise } from '../types';
import { assistPart, label } from './modeCombos';
import { isWeightMode, liveModeLabel, type ModePick } from './modePicks';
import {
  dynamicModeDefaultPct,
  formatDisplayWeight,
  KG_TO_LB,
  MIN_WEIGHT_LB,
  motorTopLb,
  safeBaseWeightLb,
  WeightUnit,
} from './units';
import { barPerArmLimits, perArmFromShown, shownLb, totalSuffix } from './barWeight';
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
 * [weightLb] (per arm) as a voice button shows it, in [unit]: a step ([exact]) in kg to the tenth, so a half-pound
 * step never reads as 0 kg; a weight as the dial rounds it. On a bar move ([bar]) the bar total, "80 lb total".
 */
function labelWeight(weightLb: number, unit: WeightUnit, exact: boolean, bar = false): string {
  return `${formatDisplayWeight(shownLb(weightLb, bar), unit, exact)} ${unit === 'KG' ? 'kg' : 'lb'}${totalSuffix(bar)}`;
}

/**
 * The per-cable top a voice weight goes up to: the machine's (motorTopLb: 100 on a Tonal 1), or on a bar move the
 * bar's ([barPerArmLimits] of the machine's range: the same per-cable top, so 200 lb total on a Tonal 1, 250 on a
 * Tonal 2).
 */
function voiceTopLb(bar: boolean): number {
  return bar ? barPerArmLimits().maxLb : motorTopLb();
}

/**
 * [action] labeled with what a tap sends, in [unit]: a step capped at 20 lb either way, a weight inside 5 lb and the
 * machine's per-cable top (machineMaxLb, on the motor's 0.1 lb grid: motorTopLb). On a bar move ([bar]) the numbers
 * are bar totals ("Add +10 lb total" for +5 lb per arm), the weight within the bar's per-arm top ([voiceTopLb]).
 * Other actions keep their label.
 */
export function voiceActionLabel(action: CoachSuggestedAction, unit: WeightUnit, bar = false): string {
  if (action.type === 'set_weight_delta' && action.deltaLb !== undefined) {
    const deltaLb = Math.max(-20, Math.min(20, action.deltaLb));
    return deltaLb >= 0
      ? `Add +${labelWeight(deltaLb, unit, true, bar)}`
      : `Drop -${labelWeight(-deltaLb, unit, true, bar)}`;
  }
  if (action.type === 'set_weight_target' && action.targetLb !== undefined) {
    return `Set Weight to ${labelWeight(Math.max(MIN_WEIGHT_LB, Math.min(voiceTopLb(bar), action.targetLb)), unit, false, bar)}`;
  }
  return action.label;
}

/**
 * Whether [action]'s numbers were offered for a bar move ([CoachSuggestedAction.bar]) and the move now differs
 * ([barNow]): a total offered on a bar move must not go out as a per-arm weight, nor a per-arm one as half a total.
 * Only actions that carry a weight (a step, a weight, a mode change naming one) count.
 */
export function voiceActionBarChanged(action: CoachSuggestedAction, barNow: boolean): boolean {
  const carriesWeight =
    action.type === 'set_weight_delta' ||
    action.type === 'set_weight_target' ||
    (action.type === 'set_mode' && action.offeredLb !== undefined);
  return carriesWeight && (action.bar ?? false) !== barNow;
}

/** Shown instead of a weight offered for another move (a bar move then, not now, or the other way). */
export const VOICE_BAR_CHANGED_REPLY = 'The exercise changed since. Ask the Coach again.';

/** A voice mode as heard, at its default % ([dynamicModeDefaultPct]): loads as the tap's pick (an assist adds none). */
function voiceMode(voiceModeName: string | undefined): { mode: DynamicMode; modifierPct: number } {
  const mode = (voiceModeName ?? 'STANDARD').toLowerCase() as DynamicMode;
  return { mode, modifierPct: dynamicModeDefaultPct(mode) };
}

/** A mode change's [voiceMode]; null for any other action. */
function voiceModeChange(action: CoachSuggestedAction): { mode: DynamicMode; modifierPct: number } | null {
  return action.type === 'set_mode' ? voiceMode(action.mode) : null;
}

/**
 * [action] as the Companion offers it, so a tap sends what its button shows: a weight as the dial sends it
 * ([safeBaseWeightLb]: 5 lb to the machine's per-cable top; a mode that adds load keeps it and trims its % instead,
 * setWeightCommand), labeled with it ([voiceActionLabel]); a mode change that changes the current weight
 * ([currentLb]) to fit the dial (to 5 lb at least, the machine's top at most), labeled with the weight it sends
 * ([CoachSuggestedAction.offeredLb]).
 */
export function offeredVoiceAction(
  action: CoachSuggestedAction,
  unit: WeightUnit,
  profile: string,
  modifierPct: number,
  currentLb: number,
  bar = false
): CoachSuggestedAction {
  const modeChange = voiceModeChange(action);
  if (modeChange) {
    const sendsLb = safeBaseWeightLb(currentLb, modeChange.mode, modeChange.modifierPct, voiceTopLb(bar));
    return sendsLb === Math.round(currentLb * 2) / 2
      ? { ...action, offeredLb: undefined }
      : {
          ...action,
          offeredLb: sendsLb,
          bar,
          label: `${action.label}, ${labelWeight(sendsLb, unit, false, bar)}`,
        };
  }
  const shown =
    action.type === 'set_weight_target' && action.targetLb !== undefined
      ? { ...action, targetLb: safeBaseWeightLb(action.targetLb, profile, modifierPct, voiceTopLb(bar)) }
      : action;
  return { ...shown, label: voiceActionLabel(shown, unit, bar) };
}

/**
 * Whether the dial still sends [action]'s load as its button showed it, from [currentLb] in [profile] at
 * [modifierPct]: a weight, or the current one plus a step (at most 20 lb), on the dial's half pounds and within its
 * range ([safeBaseWeightLb]; a mode's extra trims its %, not the weight); for a mode change, the weight its button
 * named ([CoachSuggestedAction.offeredLb]), or, if it named none, the current weight, kept by the new mode.
 * On a bar move ([bar]) the range's top is the bar's per-arm top ([voiceTopLb]: 200 lb total on a Tonal 1).
 * Anything else always is.
 */
export function voiceActionFitsDial(
  action: CoachSuggestedAction,
  currentLb: number,
  profile: string,
  modifierPct: number,
  bar = false
): boolean {
  const modeChange = voiceModeChange(action);
  if (modeChange) {
    const sendsLb = safeBaseWeightLb(currentLb, modeChange.mode, modeChange.modifierPct, voiceTopLb(bar));
    return sendsLb === (action.offeredLb ?? Math.round(currentLb * 2) / 2);
  }
  let loadLb: number;
  if (action.type === 'set_weight_delta' && action.deltaLb !== undefined) {
    loadLb = currentLb + Math.max(-20, Math.min(20, action.deltaLb));
  } else if (action.type === 'set_weight_target' && action.targetLb !== undefined) {
    loadLb = action.targetLb;
  } else {
    return true;
  }
  // Over the top (the machine's, or on a bar move the bar's; offered before it fell): never as is. The top itself (a
  // 60.3 grid top under a 60.36 max) is offered as itself; anything else on the dial's half pounds.
  const top = voiceTopLb(bar);
  if (loadLb > top + 1e-9) return false;
  const onDial = Math.abs(loadLb - top) < 1e-9 ? top : Math.round(loadLb * 2) / 2;
  return safeBaseWeightLb(onDial, profile, modifierPct, top) === onDial;
}

/**
 * What a tap says when the dial can no longer send its load as shown ([voiceActionFitsDial]): the dial's range,
 * 5 lb to the machine's per-cable top in every mode (a mode's extra trims its %, not the weight); nothing is sent.
 * [profile] and [modifierPct] are kept for callers that pass them. With [modeName], the reply names that mode.
 */
export function voiceDialRangeReply(
  unit: WeightUnit,
  _profile: string,
  _modifierPct: number,
  modeName?: string,
  bar = false
): string {
  // On a bar move the bar's per-arm top ([voiceTopLb]: 200 lb total on a Tonal 1), shown as bar totals.
  const top = voiceTopLb(bar);
  const range = `${formatDisplayWeight(shownLb(MIN_WEIGHT_LB, bar), unit)}–${formatDisplayWeight(shownLb(top, bar), unit)} ${
    unit === 'KG' ? 'kg' : 'lb'
  }${totalSuffix(bar)}`;
  return `${modeName ? `In ${modeName} the dial` : 'The dial'} allows ${range} now. Ask the Coach again.`;
}

/** What a tap of a mode change says when the weight it named no longer applies, though the new mode keeps it. */
export const VOICE_WEIGHT_CHANGED_REPLY = 'The weight changed since. Ask the Coach again.';

/**
 * What a tap of [action] says when the dial can no longer send it as shown ([voiceActionFitsDial]): the dial's range
 * ([voiceDialRangeReply]); for a mode change, that range named for the new mode, or, when the new mode keeps the
 * current weight ([currentLb]) and only the weight its button named changed, [VOICE_WEIGHT_CHANGED_REPLY]. On a bar
 * move ([bar]) the range is in bar totals.
 */
export function voiceActionRangeReply(
  action: CoachSuggestedAction,
  unit: WeightUnit,
  profile: string,
  modifierPct: number,
  currentLb: number,
  bar = false
): string {
  const modeChange = voiceModeChange(action);
  if (!modeChange) return voiceDialRangeReply(unit, profile, modifierPct, undefined, bar);
  if (safeBaseWeightLb(currentLb, modeChange.mode, modeChange.modifierPct, voiceTopLb(bar)) === Math.round(currentLb * 2) / 2) {
    return VOICE_WEIGHT_CHANGED_REPLY;
  }
  const modeName = modeChange.mode.charAt(0).toUpperCase() + modeChange.mode.slice(1);
  return voiceDialRangeReply(unit, modeChange.mode, modeChange.modifierPct, modeName, bar);
}

/** The weight off a heard weight-off phrase runs. */
export const VOICE_WEIGHT_OFF_ACTION: CoachSuggestedAction = {
  type: 'set_weight_enabled',
  enabled: false,
  label: 'Turn Weight Off',
};

/**
 * A spoken step ([spokenLb], already in lb) as the per-arm step it sends: at most 20 lb either way. On a bar move
 * ([bar]) the spoken number is the bar total: capped at 20 lb, then halved and rounded down to the 0.5 lb grid (at
 * least 0.5 lb per arm, a 1 lb total), so at most 10 lb per arm.
 */
function spokenStepLb(spokenLb: number, bar: boolean): number {
  if (!bar) return Math.max(0.5, Math.min(20, Math.round(spokenLb * 2) / 2));
  return Math.max(0.5, Math.floor(Math.min(20, spokenLb) + 1e-9) / 2);
}

/**
 * Fast client-side voice command matcher for zero-latency execution from AirPods / Bluetooth mics. On a bar move
 * ([bar]) a spoken weight is the bar total: the action holds the per-arm number (see [spokenStepLb] and
 * [perArmFromShown]), its label the total, and it is marked [CoachSuggestedAction.bar].
 */
export function matchClientVoiceCommand(
  prompt: string,
  activeUnit: WeightUnit = 'LB',
  bar = false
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
      const deltaLb = spokenStepLb(unit === 'KG' ? rawNum * KG_TO_LB : rawNum, bar);
      return {
        type: 'set_weight_delta',
        deltaLb,
        label: voiceActionLabel({ type: 'set_weight_delta', deltaLb, label: '' }, activeUnit, bar),
        ...(bar ? { bar } : {}),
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
      const deltaLb = -spokenStepLb(unit === 'KG' ? rawNum * KG_TO_LB : rawNum, bar);
      return {
        type: 'set_weight_delta',
        deltaLb,
        label: voiceActionLabel({ type: 'set_weight_delta', deltaLb, label: '' }, activeUnit, bar),
        ...(bar ? { bar } : {}),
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
      const targetLb = bar
        ? perArmFromShown(rawNum, unit, true)
        : Math.max(MIN_WEIGHT_LB, Math.min(motorTopLb(), roundHalfLb(unit === 'KG' ? rawNum * KG_TO_LB : rawNum)));
      return {
        type: 'set_weight_target',
        targetLb,
        label: voiceActionLabel({ type: 'set_weight_target', targetLb, label: '' }, activeUnit, bar),
        ...(bar ? { bar } : {}),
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

/**
 * What to act on when a recognizer ends with words still [pending] (interim and confirmed) of which the browser
 * confirmed [confirmed]: a weight-off phrase anywhere in them (a weight off is always allowed, confirmed or not);
 * otherwise the words only if the browser confirmed all of them, so a half-confirmed "set weight to" never goes
 * out without its number; else nothing.
 */
export function voiceQueryOnRecognizerEnd(pending: string, confirmed: string): string {
  const all = pending.trim();
  if (isDisengageVoiceCommand(all)) return all;
  return all && confirmed.trim() === all ? all : '';
}

/**
 * Where an utterance was heard: the workout position ([voiceWorkoutPosition]), rest timer and active lifter when
 * its first words came, not when the pause after it ends, and whether the Companion's own speech may be what was
 * heard ([heardOverOwnSpeech]).
 */
export type VoiceHeardAt = {
  workoutAt: string;
  restAt: number | null;
  lifterId: string | null;
  overOwnSpeech: boolean;
  /**
   * Whether a Smart Bar move showed as the first words were heard: a weight in them is a bar total then, even if the
   * move changes during the pause after them (the action keeps it, so its bar check refuses it on the other move).
   */
  bar?: boolean;
};

/** Shown (not spoken) for a command heard while the Companion's own speech may be playing ([heardOverOwnSpeech]). */
export const VOICE_OVER_OWN_SPEECH_REPLY = 'Not acted on while the Companion was speaking. Say it again.';

/** How long after the Companion stops speaking the microphone may still deliver its words. */
export const OWN_SPEECH_TAIL_MS = 1000;

/**
 * The longest the Companion's speech of [text] is taken to last: a slow pace for its length, plus a margin. A
 * browser can cut speech off without an end event (Chrome stops a long utterance) and leave `speaking` set; past
 * this, that flag no longer counts as its own speech.
 */
export function ownSpeechLimitMs(text: string): number {
  return 3000 + text.length * 100;
}

/** The Companion's own speech as [heardOverOwnSpeech] reads it, all times on one monotonic clock. */
export type OwnSpeech = {
  /** The browser reports speech playing or queued. */
  speaking: boolean;
  /** When the Companion last started speaking, and how long that may last ([ownSpeechLimitMs]); null before any. */
  startedAtMs: number | null;
  limitMs: number;
  /** When its last speech ended or was cut off; null before any. */
  endedAtMs: number | null;
};

/**
 * Whether what the microphone hears at [nowMs] may be the Companion's own speech: the browser reports speech
 * playing or queued within [OwnSpeech.limitMs] of the Companion's last start, or its speech ended less than
 * [OWN_SPEECH_TAIL_MS] before. An utterance heard then (at any of its results) runs only as a weight off (the
 * Companion never says one: [spokenVoiceText]); anything else in it is ignored, so a reply such as "switch to
 * Spotter mode" offers nothing.
 */
export function heardOverOwnSpeech(own: OwnSpeech, nowMs: number): boolean {
  const playing = own.speaking && own.startedAtMs !== null && nowMs - own.startedAtMs < own.limitMs;
  return playing || (own.endedAtMs !== null && nowMs - own.endedAtMs < OWN_SPEECH_TAIL_MS);
}

/** Shown when a tapped coach weight change meets the weight on (the kiosk's own message). */
export const COACH_LOAD_WHILE_ENGAGED_REPLY = 'Disengage weight before applying Coach load change';

/** Shown when a heard command is offered as a button to tap. */
export const VOICE_SUGGESTION_REPLY = 'Tap the suggestion to apply it.';

export interface VoiceActionHandlers {
  currentWeightLb: number;
  activeUnit: WeightUnit;
  /**
   * Whether the active move is a bar move now (barWeight.isBarMove): replies speak bar totals, and a weight offered
   * for the other kind of move ([voiceActionBarChanged]) is not sent. Absent: not a bar move.
   */
  bar?: boolean;
  exercises: Exercise[];
  /**
   * The senders below return false when nothing was sent (the connection to the Tonal is down); anything else
   * (true, or nothing, for a handler that can't tell) is taken as sent.
   */
  setTargetWeight: (weightLb: number, mode?: DynamicMode, modifierPct?: number) => boolean | void;
  setWeightEnabled: (enabled: boolean) => boolean | void;
  toggleWeight: () => boolean | void;
  // The coach pick from the shown mode (coachModePick): where modes combine, a weight mode (Standard included) keeps
  // Spotter or Burnout and either turns on beside it. Returns the pick it sent, or false when nothing was sent.
  setWeightMode: (mode: DynamicMode) => ModePick | false;
  stepRoutine: (delta: number) => StepRoutineResult | void;
  selectExercise: (exercise: Exercise) => boolean | void;
  skipRest: () => boolean | void;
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
 * What a command says when nothing was sent because the connection to the Tonal is down. Shared with the web
 * kiosk view, where there is no button to tap again: a Companion tap adds that ([VOICE_NOT_SENT_TAP_AGAIN_REPLY]).
 */
export const VOICE_NOT_SENT_REPLY = 'Not connected to the Tonal, so nothing was sent.';

/** A tapped Companion offer that sent nothing: the button stays. */
export const VOICE_NOT_SENT_TAP_AGAIN_REPLY = `${VOICE_NOT_SENT_REPLY} Tap again once it reconnects.`;

/**
 * What a weight off says when nothing was sent because the connection to the Tonal is down. The weight's state is
 * unknown then, so it names only the power switch, which stops the motor either way: a handle or Tonal button
 * toggles the weight, and would engage one already off. Holds no weight phrase, also as written: the web kiosk
 * view speaks its replies as they are, and a microphone hearing one would act on it.
 */
export const VOICE_WEIGHT_OFF_NOT_SENT_REPLY =
  "Not connected to the Tonal, so nothing was sent. If the motor is still pulling, use the power switch on the back of the Tonal.";

/** What an engage that was sent says (the web kiosk view runs a heard engage): only that it was requested. */
export const VOICE_ENGAGE_SENT_REPLY = 'Engage requested.';

/** What a weight off that was sent says. */
export const VOICE_WEIGHT_OFF_REPLY = 'Weight release requested.';

/**
 * Whether [reply] answers a weight off, sent or not. A weight off is about the machine, not the lifter: its
 * reply (such as where the power switch is) stays on screen and keeps being read when another lifter is active.
 */
export function isWeightOffVoiceReply(reply: string): boolean {
  return reply === VOICE_WEIGHT_OFF_REPLY || reply === VOICE_WEIGHT_OFF_NOT_SENT_REPLY;
}

/**
 * Whether [reply] says nothing was sent (the connection to the Tonal is down, or a weight was offered for another
 * move: [VOICE_BAR_CHANGED_REPLY]): no "done" chime for it.
 */
export function voiceReplySentNothing(reply: string): boolean {
  return (
    reply === VOICE_NOT_SENT_REPLY || reply === VOICE_WEIGHT_OFF_NOT_SENT_REPLY || reply === VOICE_BAR_CHANGED_REPLY
  );
}

/** What the Companion says when Voice stops listening before the browser confirmed what was said. */
export const VOICE_UNCONFIRMED_REPLY = "Didn't catch all of that. Say it again.";

/** What Next or Prev says when there is no step or exercise to move to (or a workout finish or start is out). */
export const VOICE_STEP_UNCHANGED_REPLY = 'Nothing to move to right now, so nothing changed.';

/** What Next or Prev did ([VoiceActionHandlers.stepRoutine]): moved, sent nothing (not connected), or stayed. */
export type StepRoutineResult = 'moved' | 'not_connected' | 'unchanged';

function stepReply(result: StepRoutineResult | void, moved: string): string {
  if (result === 'not_connected') return VOICE_NOT_SENT_REPLY;
  if (result === 'unchanged') return VOICE_STEP_UNCHANGED_REPLY;
  return moved;
}

/**
 * Executes a CoachSuggestedAction immediately against UI state and returns a crisp spoken confirmation string,
 * worded so a microphone hearing it doesn't read it as a command again.
 */
export function executeCoachSuggestedAction(
  action: CoachSuggestedAction,
  handlers: VoiceActionHandlers
): string | Promise<string> {
  const bar = handlers.bar ?? false;
  const unitLabel = `${handlers.activeUnit === 'KG' ? 'kilograms' : 'pounds'}${totalSuffix(bar)}`;
  // A weight offered for a bar move (a total) must not go out on another move, nor the other way round.
  if (voiceActionBarChanged(action, bar)) return VOICE_BAR_CHANGED_REPLY;

  switch (action.type) {
    case 'set_weight_delta': {
      // deltaLb is ALWAYS canonical pounds per arm from matchClientVoiceCommand / AI coach endpoints
      const deltaLbCanonical = Math.max(-20, Math.min(20, action.deltaLb ?? 0));
      // Never past the machine's top, or on a bar move the bar's ([voiceTopLb]).
      const nextLb = Math.max(MIN_WEIGHT_LB, Math.min(voiceTopLb(bar), handlers.currentWeightLb + deltaLbCanonical));
      if (handlers.setTargetWeight(nextLb) === false) return VOICE_NOT_SENT_REPLY;
      // To the tenth, as the button showed it ("Add +2.3 kg"); bar totals on a bar move.
      const dispDelta = formatDisplayWeight(shownLb(Math.abs(deltaLbCanonical), bar), handlers.activeUnit, true);
      const dispTarget = formatDisplayWeight(shownLb(nextLb, bar), handlers.activeUnit);
      const verb = deltaLbCanonical >= 0 ? 'Adding' : 'Dropping';
      return `${verb} ${dispDelta} ${unitLabel}. Target is now ${dispTarget} ${unitLabel}.`;
    }
    case 'set_weight_target': {
      // targetLb is ALWAYS canonical pounds per arm
      const targetLbCanonical = action.targetLb ?? handlers.currentWeightLb;
      const clampedLb = Math.max(MIN_WEIGHT_LB, Math.min(voiceTopLb(bar), targetLbCanonical));
      if (handlers.setTargetWeight(clampedLb) === false) return VOICE_NOT_SENT_REPLY;
      const dispTarget = formatDisplayWeight(shownLb(clampedLb, bar), handlers.activeUnit);
      return `Target set to ${dispTarget} ${unitLabel}.`;
    }
    case 'set_mode': {
      const rawMode = voiceMode(action.mode).mode;
      const pick = handlers.setWeightMode(rawMode);
      if (pick === false) return VOICE_NOT_SENT_REPLY;
      // A weight mode that kept Spotter or Burnout on (where combining is available): say how to turn it off.
      const kept = isWeightMode(rawMode) ? assistPart(pick.mode) : null;
      if (kept) return `Now in ${label(pick.mode)}; tap the ${label(kept)} button to turn ${label(kept)} off.`;
      return `Now in ${liveModeLabel(pick.mode)}.`;
    }
    case 'next_exercise': {
      return stepReply(handlers.stepRoutine(1), 'Moving on.');
    }
    case 'prev_exercise': {
      return stepReply(handlers.stepRoutine(-1), 'Going back one.');
    }
    case 'select_exercise': {
      const query = action.exerciseQuery ?? '';
      const matched = findMatchingExercise(handlers.exercises, query);
      if (matched) {
        if (handlers.selectExercise(matched) === false) return VOICE_NOT_SENT_REPLY;
        return `Switching to ${matched.name}.`;
      }
      // Not the lifter's words: a microphone hearing them back could read a command in them.
      return 'Could not find that exercise.';
    }
    case 'skip_rest': {
      if (handlers.skipRest() === false) return VOICE_NOT_SENT_REPLY;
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
      if (handlers.setWeightEnabled(enable) === false) {
        return enable ? VOICE_NOT_SENT_REPLY : VOICE_WEIGHT_OFF_NOT_SENT_REPLY;
      }
      // Only the request went out: the dial shows whether the board engaged. Not "weight on", which is itself the
      // engage command: the web kiosk view speaks this reply as written and runs a heard engage at once.
      return enable ? VOICE_ENGAGE_SENT_REPLY : VOICE_WEIGHT_OFF_REPLY;
    }
    case 'toggle_weight': {
      // Not the weight-off wording: with the weight off, a toggle engages, and "release it with the Tonal's own
      // controls" could send the lifter to a control that engages it.
      if (handlers.toggleWeight() === false) return VOICE_NOT_SENT_REPLY;
      return 'Toggling weight.';
    }
    default:
      return action.label;
  }
}

/** A clock that never steps back, for [ownSpeechEndedAtMs]. */
function monotonicNowMs(): number {
  return typeof performance !== 'undefined' ? performance.now() : Date.now();
}

/** When the Companion's last speech ([speakCoachAudio]) started, and may last until ([ownSpeechLimitMs]). */
let ownSpeechStartedAtMs: number | null = null;
let ownSpeechLimit = 0;
/** When the Companion's last speech ([speakCoachAudio]) ended or was cut off ([monotonicNowMs]); null before any. */
let ownSpeechEndedAtMs: number | null = null;
/** The utterance being spoken, kept so the browser can't collect it before its end event (a Chrome bug). */
let ownUtterance: SpeechSynthesisUtterance | null = null;

/** Whether the microphone may now be hearing the Companion's own speech ([heardOverOwnSpeech]). */
export function companionSpeechMayBeHeard(): boolean {
  const synth = typeof window !== 'undefined' && 'speechSynthesis' in window ? window.speechSynthesis : null;
  return heardOverOwnSpeech(
    {
      speaking: Boolean(synth && (synth.speaking || synth.pending)),
      startedAtMs: ownSpeechStartedAtMs,
      limitMs: ownSpeechLimit,
      endedAtMs: ownSpeechEndedAtMs,
    },
    monotonicNowMs()
  );
}

/**
 * Stops what the Companion is saying, such as a reply for a lifter who is no longer active, unless it is a weight
 * off's reply ([isWeightOffVoiceReply]), which is read to the end. Cut off, it counts as ended now, so the
 * microphone still ignores the echo just after it ([heardOverOwnSpeech]).
 */
export function stopCoachAudio() {
  if (typeof window === 'undefined' || !('speechSynthesis' in window)) return;
  if (ownUtterance && isWeightOffVoiceReply(ownUtterance.text)) return;
  try {
    window.speechSynthesis.cancel();
  } catch {
    // Ignore speech synthesis errors in headless environments
  }
  if (ownUtterance) {
    ownUtterance = null;
    ownSpeechEndedAtMs = monotonicNowMs();
  }
}

export function speakCoachAudio(text: string, soundMuted = false) {
  if (soundMuted || typeof window === 'undefined' || !('speechSynthesis' in window)) return;
  try {
    window.speechSynthesis.cancel();
    const utter = new SpeechSynthesisUtterance(text);
    utter.rate = 1.05;
    utter.pitch = 1.0;
    utter.onend = utter.onerror = () => {
      ownSpeechEndedAtMs = monotonicNowMs();
      if (ownUtterance === utter) ownUtterance = null;
    };
    ownUtterance = utter;
    ownSpeechStartedAtMs = monotonicNowMs();
    ownSpeechLimit = ownSpeechLimitMs(text);
    window.speechSynthesis.speak(utter);
  } catch {
    // Ignore speech synthesis errors in headless environments
  }
}
