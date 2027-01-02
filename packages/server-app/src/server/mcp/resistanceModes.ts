/**
 * What each resistance mode does on the Tonal, for AI agents that build routines over MCP.
 * One source for the WorkoutItem field descriptions and the `swonal://modes` resource.
 *
 * Everything here is taken from the code, not from the stock Tonal app:
 * - daemon: packages/tonal-daemon/src/motor_bridge.py `_set_target_weight_unlocked` (safety
 *   check, mode -> firmware profile, 60% cap for eccentric/smart_flex);
 * - motor protocol: packages/tonal-daemon/swolectl/messages.py `ResistanceProfile.for_mode`
 *   (the drop-set words' meaning comes from swolectl's docs/protocol.md, not from swonal tests);
 * - kiosk: packages/android-kiosk `Units.effectiveModifierPct` / `clampModifierPctForMode` /
 *   `dynamicModeDefaultPct` / `clampWeightForDynamicMode` / `capModifierPct` and the mode help text in MainActivity.
 * Keep it in step with those when a mode changes.
 */

import { COMPOSITE_MODES } from '../modeCombos';
import type { WeightUnit } from '../utils/units';

export const RESISTANCE_MODES = [
  'standard',
  'eccentric',
  'chains',
  'spotter',
  'burnout',
  'smart_flex',
] as const;

export type ResistanceMode = (typeof RESISTANCE_MODES)[number];

export interface ResistanceModeGuide {
  /** The value to send as `mode`. */
  id: ResistanceMode;
  /** The name the Tonal screen shows. */
  label: string;
  /** One line, used in the `mode` field description. */
  summary: string;
  /** What the motor does, from the code. */
  whatItDoes: string;
  /** How modifierPct is read for this mode. */
  modifierPct: {
    used: boolean;
    /** Highest value that has an effect; larger values are capped to it. 0 when ignored. */
    effectiveMax: number;
    /** What the Tonal and companion apps start at when this mode is picked. */
    appDefault: number;
    meaning: string;
  };
  /** Typical coaching use. General training practice, not a claim about the code. */
  whenToUse: string;
  cautions: string[];
  /** How much of the behaviour swonal has confirmed. */
  status: string;
}

export const RESISTANCE_MODE_GUIDE: Record<ResistanceMode, ResistanceModeGuide> = {
  standard: {
    id: 'standard',
    label: 'Standard',
    summary: 'constant weight through the whole rep',
    whatItDoes:
      'The motor holds targetWeightLb through the whole rep, up and down. This is the plain weight setting.',
    modifierPct: {
      used: false,
      effectiveMax: 0,
      appDefault: 0,
      meaning: 'Ignored. Send 0.',
    },
    whenToUse:
      'Most sets: warm-ups, technique work, testing a weight, and anything you will compare against history or progress over time.',
    cautions: [],
    status: 'In daily use.',
  },
  eccentric: {
    id: 'eccentric',
    label: 'Eccentric',
    summary:
      'adds modifierPct % of the weight on the lowering half of each rep only (effective 0-60)',
    whatItDoes:
      'The motor adds extra weight while the lifter lowers the weight (the cable going back in), and uses targetWeightLb on the way up. ' +
      'The extra is modifierPct % of targetWeightLb: 40 lb at 25 means 40 lb up and 50 lb down.',
    modifierPct: {
      used: true,
      effectiveMax: 60,
      appDefault: 25,
      meaning:
        'Extra weight on the lowering half, as a percentage of targetWeightLb. 0 adds nothing (the set then lifts like standard). ' +
        'Values above 60 are capped to 60 by the kiosk and the daemon.',
    },
    whenToUse:
      'To overload the lowering phase, which people can handle more of than the lifting phase: strength and muscle-building sets, slow controlled negatives. ' +
      'Start around 20-25.',
    cautions: [
      'The lowering half is heavier than targetWeightLb: targetWeightLb x (1 + modifierPct/100) should fit under the Tonal\'s maximum weight: when it would not, the set loads targetWeightLb as programmed and trims modifierPct to fit (the stored modifierPct is not changed).',
      'Use a lighter targetWeightLb than for the same move in standard mode the first time.',
    ],
    status: 'Checked on a Tonal V1: the extra weight is felt on the way down.',
  },
  chains: {
    id: 'chains',
    label: 'Chains',
    summary:
      'adds weight as the cable is pulled out, up to +modifierPct % at full extension (effective 0-100)',
    whatItDoes:
      'Like lifting with chains: the weight rises as the cable is pulled further out, from targetWeightLb at the start of the pull to targetWeightLb x (1 + modifierPct/100) at full extension. ' +
      'The motor firmware sets the exact curve.',
    modifierPct: {
      used: true,
      effectiveMax: 100,
      appDefault: 25,
      meaning:
        'Extra weight at the end of the pull, as a percentage of targetWeightLb. 0 adds nothing. Values above 100 are rejected.',
    },
    whenToUse:
      'Presses, pulls and squats where the lifter is stronger near lockout: keeps the end of the rep challenging without making the start too heavy. ' +
      'Start around 20-30.',
    cautions: [
      'The end of each rep is heavier than targetWeightLb: targetWeightLb x (1 + modifierPct/100) should fit under the Tonal\'s maximum weight: when it would not, the set loads targetWeightLb as programmed and trims modifierPct to fit (the stored modifierPct is not changed).',
    ],
    status:
      'Sent as the firmware\'s chains profile; the curve shape has not been measured in swonal.',
  },
  spotter: {
    id: 'spotter',
    label: 'Spotter',
    summary: 'motor firmware lightens the weight if the lifter slows or stalls (modifierPct ignored)',
    whatItDoes:
      'Turns on the motor firmware\'s own spotter. The Tonal describes it as: automatically reduces weight if you slow down or stall mid-rep. ' +
      'When and how much it reduces is decided by the firmware; swonal sends no settings for it.',
    modifierPct: {
      used: false,
      effectiveMax: 0,
      appDefault: 0,
      meaning: 'Ignored. Send 0.',
    },
    whenToUse: 'Heavy sets near failure, where help finishing the last rep is wanted.',
    cautions: [
      'Not a safety device: pick a weight the lifter can control. The lifter\'s WEIGHT OFF control is the way to stop the weight.',
    ],
    status:
      'Sent as the firmware\'s spotter profile; when it triggers has not been verified in swonal.',
  },
  burnout: {
    id: 'burnout',
    label: 'Burnout',
    summary:
      'motor firmware drop set, lowering the weight in steps as the lifter slows (modifierPct ignored)',
    whatItDoes:
      'Turns on the motor firmware\'s drop-set mode (in the motor protocol it is "drop set", not "burnout"). ' +
      'The firmware lowers the weight in steps when rep speed drops. swonal does not lower the weight itself. ' +
      'The drop size is not verified: swolectl\'s protocol notes read the profile swonal sends as 8% per drop, but that has not been measured on a full set.',
    modifierPct: {
      used: false,
      effectiveMax: 0,
      appDefault: 0,
      meaning:
        'Ignored: the drop size and trigger are fixed values in the profile swonal sends. Send 0.',
    },
    whenToUse:
      'A last set taken close to failure, to get extra reps at a lower weight without stopping.',
    cautions: [
      'Program the starting weight in targetWeightLb; the reps logged are at that weight even if the firmware dropped it during the set.',
    ],
    status:
      'Sent as the firmware\'s drop-set profile; the drop size, when drops trigger, and whether there is a floor have not been verified in swonal.',
  },
  smart_flex: {
    id: 'smart_flex',
    label: 'Smart Flex',
    summary:
      'motor firmware adds up to +modifierPct % at the strongest part of the rep (effective 0-60)',
    whatItDoes:
      'Turns on the motor firmware\'s Smart Flex curve with modifierPct % of targetWeightLb as its added weight. ' +
      'The Tonal describes it as: dynamically adds up to +N% at your strongest point. The curve itself is the firmware\'s.',
    modifierPct: {
      used: true,
      effectiveMax: 60,
      appDefault: 25,
      meaning:
        'Most weight the curve adds, as a percentage of targetWeightLb. 0 adds nothing. Values above 60 are capped to 60 by the kiosk and the daemon.',
    },
    whenToUse:
      'To load the part of the movement where the lifter is strongest while keeping the weaker parts manageable. Start around 20-25.',
    cautions: [
      'Peak weight is targetWeightLb x (1 + modifierPct/100), which should fit under the Tonal\'s maximum weight: when it would not, the set loads targetWeightLb as programmed and trims modifierPct to fit (the stored modifierPct is not changed).',
    ],
    status:
      'Sent as the firmware\'s Smart Flex profile; the curve shape has not been measured in swonal.',
  },
};

/** Short rules for agents programming workouts. Only what the code supports. */
export const MODE_PROGRAMMING_RULES: string[] = [
  'Default to standard. Use another mode on purpose, for a specific set or exercise.',
  'One mode per workout item; it applies to every set of that item.',
  'A mode is one weight mode (standard, eccentric, chains or smart_flex), optionally combined with one assistive mode (spotter or burnout): the two joined by "+", weight mode first, for example "chains+burnout" or "eccentric+spotter". ' +
    'Standard with an assistive mode is written as the assistive mode alone ("spotter", "burnout"). Two weight modes (for example eccentric plus chains) or spotter plus burnout cannot be combined.',
  'Combined modes have not been checked on a Tonal yet, and a Tonal whose motor daemon predates them refuses such a step when it loads.',
  'For eccentric, chains and smart_flex always set modifierPct (for example 20-25): the default 0 adds no weight. For standard, spotter and burnout send 0; it is ignored. ' +
    'A combined mode reads modifierPct like its weight mode (chains+burnout like chains); the assistive mode adds no weight.',
  'modifierPct is a percentage of targetWeightLb, not pounds. Effective range: eccentric and smart_flex 0-60 (higher is capped to 60), chains 0-100.',
  'targetWeightLb is the base weight per arm: the weight each cable (arm) pulls, as the Tonal motor takes it. On Smart Bar moves (accessory BAR, both sides together, done on the Tonal) the kiosk and web app show twice this number as the bar total ("40 lb total" = 20 here); always send the per-arm number. A move done off the Tonal (place off-tonal) takes the weight picked up as it is, never halved. For eccentric, chains and smart_flex the heaviest point is targetWeightLb x (1 + modifierPct/100).',
  'The weight is per cable. The Tonal caps it at 100 lb per cable on a Tonal 1 (125 lb on a Tonal 2), at least 5 lb, and the owner may set a lower maximum. The server stores 5-200 lb. When the set loads, the Tonal app lowers a weight above the cap to the cap, and if the mode\'s heaviest point would pass it, keeps targetWeightLb and trims the mode\'s modifierPct (down to 0 if need be) so the peak fits, as the stock Tonal app does; the motor daemon refuses anything outside its range. So the lifter may get less than programmed.',
  'Near the cap the mode\'s extra is what gives: on a Tonal 1 (100 lb per cable) 100 lb in eccentric at 60 loads 100 lb with no extra, 80 lb loads with 25%, 70 lb with 42%. To keep the full modifierPct, program a lower targetWeightLb.',
  'Weights are read in the tool call\'s unit. When unit is left out, the lifter\'s own weight unit setting is used, so a KG lifter\'s targetWeightLb: 40 is stored as 40 kg (88 lb). Send unit "LB" whenever the weights are in pounds.',
  'When moving an exercise from standard to eccentric, chains or smart_flex, keep or lower targetWeightLb and start modifierPct around 20-25, then progress.',
  'Spotter and burnout are run by the motor firmware; swonal has not verified when they act. Do not program them as a safety net.',
  'Workout history (get_user_strength_history) logs weightLb as the base weight together with mode and modifierPct. Compare a set with sets of the same mode and modifierPct, and base progression on standard sets.',
];

/** Description of WorkoutItem.mode: every value with its one-line summary. */
export const MODE_FIELD_DESCRIPTION =
  'Resistance mode for every set of this item. ' +
  RESISTANCE_MODES.map((m) => `${m}: ${RESISTANCE_MODE_GUIDE[m].summary}`).join('; ') +
  '. Combined modes, a weight mode with spotter or burnout: ' +
  COMPOSITE_MODES.join(', ') +
  '; each works as its weight mode with that assistive mode on. Default standard. Full guide: resource swonal://modes.';

/** Description of WorkoutItem.modifierPct. */
export const MODIFIER_PCT_DESCRIPTION =
  'Extra weight for the mode, as a percentage of targetWeightLb (not pounds). ' +
  'eccentric: added on the lowering half, effective 0-60; chains: added by full extension, 0-100; ' +
  'smart_flex: most the curve adds, effective 0-60. Ignored for standard, spotter and burnout (send 0). ' +
  'A combined mode uses its weight mode\'s rule (chains+burnout: as chains). ' +
  'The default 0 adds nothing, so set it (for example 20-25) when using eccentric, chains or smart_flex.';

/** Description of WorkoutItem.targetWeightLb. */
export const TARGET_WEIGHT_DESCRIPTION =
  'Base weight per set, per arm: the weight each cable (arm) pulls, as the Tonal motor takes it. On Smart Bar moves (accessory BAR, both sides together, done on the Tonal) the kiosk and web app show twice this number as the bar total ("40 lb total" = 20 here); always send the per-arm number. A move done off the Tonal (place off-tonal) takes the weight picked up as it is, never halved. ' +
  'Despite the name, read in the tool call\'s unit: LB or KG, and when unit is left out the lifter\'s own weight unit setting (KG for a KG lifter). Send unit "LB" when giving pounds. Stored in pounds, clamped to 5-200 lb; the weight is per cable, and when the set loads the Tonal app lowers it to the Tonal\'s cap (100 lb per cable on a Tonal 1, 125 on a Tonal 2). ' +
  'eccentric, chains and smart_flex add modifierPct % on top of it.';

/** Description of WorkoutItem.accessory. */
export const ITEM_ACCESSORY_DESCRIPTION =
  'Optional attachment override for this item: HANDLES, BAR or ROPE. An override applies to any exercise, ankle-strap, pilates-loop and bodyweight moves included. ' +
  'Leave it out (or null) to use the lifter\'s default attachment (Tonal app), else the exercise\'s own accessory from the catalog; ' +
  'exercises whose own accessory is ANKLE_STRAPS, PILATES_LOOPS or BODYWEIGHT keep it when no override is given (the lifter\'s default does not replace it). ' +
  'ANKLE_STRAPS, PILATES_LOOPS and BODYWEIGHT cannot be sent as overrides. Unknown values are dropped.';

/** Description of the workout tools' unit field. */
export const WEIGHT_UNIT_DESCRIPTION =
  'Unit of every targetWeightLb in blocks. Left out: the lifter\'s own weight unit setting, so KG for a KG lifter. ' +
  'Send "LB" whenever the weights are in pounds, including blocks read back from list_workout_templates, ' +
  'queue_workout_for_session or swonal://users/{userId}/workouts (those are always pounds, marked unit "LB").';

/**
 * Unit of every targetWeightLb the MCP tools and resources return: routines store them in pounds
 * whatever the lifter's own unit (DECISIONS.md §2).
 */
export const STORED_WEIGHT_UNIT: WeightUnit = 'LB';

/**
 * Weights read back are per arm, like the ones the workout tools take. Said on every tool and resource that returns
 * weights: a lifter now quotes Smart Bar weights as the bar total the apps show, and an agent pairing that total with
 * a per-arm number read here could program the total per arm (twice the load).
 */
export const PER_ARM_READ_NOTE =
  'Every weight returned is per arm: what each cable (arm) pulls, the number the workout tools take. ' +
  'On Smart Bar moves (accessory BAR with both sides together, done on the Tonal; history and records mark them barMove: true) the kiosk and web app show twice it as the bar total ("40 lb total" = 20 here), ' +
  'so a bar weight the lifter quotes is a total: halve it before comparing it with these numbers or sending it to a workout tool. ' +
  'A move done off the Tonal (place off-tonal) is the exception: its weight is the one picked up, never halved or doubled.';

/** Appended to the tools and resources that return routine blocks, so a round trip keeps the weights. */
export const RETURNED_WEIGHTS_NOTE =
  'Every targetWeightLb in the returned blocks is in pounds (unit "LB"), whatever the lifter\'s own unit; ' +
  'send unit "LB" with them to update_workout_template or create_custom_workout, ' +
  'else a KG lifter\'s weights are read as kilograms. ' +
  PER_ARM_READ_NOTE;

/** The `swonal://modes` resource body. */
export function resistanceModesDocument() {
  return {
    modes: RESISTANCE_MODES.map((m) => RESISTANCE_MODE_GUIDE[m]),
    programmingRules: MODE_PROGRAMMING_RULES,
    fields: {
      mode: MODE_FIELD_DESCRIPTION,
      modifierPct: MODIFIER_PCT_DESCRIPTION,
      targetWeightLb: TARGET_WEIGHT_DESCRIPTION,
      accessory: ITEM_ACCESSORY_DESCRIPTION,
      unit: WEIGHT_UNIT_DESCRIPTION,
    },
  };
}
