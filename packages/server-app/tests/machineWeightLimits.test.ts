import fs from 'node:fs';
import path from 'node:path';
import { afterEach, describe, expect, it } from 'vitest';
import {
  askedPctForShown,
  cappedModifierPct,
  formatDisplayWeight,
  KG_TO_LB,
  liveModifierPctStep,
  machineMaxFromHealth,
  machineMaxLb,
  machineModelFromHealth,
  motorTopLb,
  nextWeightClampNotice,
  quickWeightFits,
  quickWeights,
  routineStepWeightLb,
  safeBaseWeightLb,
  sentWeightLoad,
  rememberSentLoad,
  setMachineMaxFromHealth,
  setWeightCommand,
  stepDisplayWeight,
  weightClampNotice,
} from '../src/client/src/utils/units';
import { perArmFromShown, shownLimits } from '../src/client/src/utils/barWeight';
import { routineStepLoad, setWeightMessage, stepLoadMessage } from '../src/client/src/utils/motorCommands';
import { flaggedStepLoadMessages } from '../src/client/src/utils/owedStepLoad';
import { executeCoachSuggestedAction, voiceActionFitsDial, voiceDialRangeReply, type VoiceActionHandlers } from '../src/client/src/utils/voiceCommands';

// The motor's weight is per cable: a Tonal 1 takes at most 100 lb per cable, a Tonal 2 125 (stock's own ranges).
const TONAL2_HEALTH = {
  status: 'ok',
  maximum_resistance_lb: 125,
  machine_model: 'tonal2',
  machine_model_source: 'serial',
  model_max_per_cable_lb: 125,
  weight_is_per_cable: true,
};
const TONAL1_HEALTH = { ...TONAL2_HEALTH, maximum_resistance_lb: 100, machine_model: 'tonal1', model_max_per_cable_lb: 100 };
// A daemon from before model limits: its raw configured max, no model.
const OLD_DAEMON_HEALTH = { status: 'ok', mock_mode: false, maximum_resistance_lb: 200 };

afterEach(() => {
  setMachineMaxFromHealth({});
});

describe('weight keypad quick weights (web client)', () => {
  it("are a Tonal 2's only when the daemon says tonal2, else a Tonal 1's", () => {
    expect(quickWeights('LB', machineModelFromHealth(TONAL2_HEALTH))).toEqual([10, 25, 50, 75, 100, 125]);
    expect(quickWeights('KG', machineModelFromHealth(TONAL2_HEALTH))).toEqual([5, 10, 20, 30, 45, 55]);
    // A Tonal 1, an older daemon with no model, an unknown or unreadable model, and no reply.
    for (const health of [TONAL1_HEALTH, OLD_DAEMON_HEALTH, { machine_model: 'tonal9' }, { machine_model: 2 }, null]) {
      expect(quickWeights('LB', machineModelFromHealth(health))).toEqual([10, 25, 35, 50, 75, 100]);
      expect(quickWeights('KG', machineModelFromHealth(health))).toEqual([5, 10, 15, 25, 35, 45]);
    }
    // Offline, the per-cable top is a Tonal 1's again, so the quick weights are too.
    expect(machineModelFromHealth({ ...TONAL2_HEALTH, status: 'offline' })).toBeNull();
  });

  it("all fit within their machine's limit", () => {
    for (const health of [TONAL1_HEALTH, TONAL2_HEALTH]) {
      const model = machineModelFromHealth(health);
      const top = machineMaxFromHealth(health);
      expect(quickWeights('LB', model).every((lb) => lb <= top)).toBe(true);
      expect(quickWeights('KG', model).every((kg) => kg * KG_TO_LB <= top)).toBe(true);
    }
  });

  it("are bar totals on a Smart Bar move: the same loads per arm, all within the bar's range", () => {
    for (const health of [TONAL1_HEALTH, TONAL2_HEALTH]) {
      const model = machineModelFromHealth(health);
      const limits = { minLb: 5, maxLb: machineMaxFromHealth(health) };
      const top = shownLimits(limits, true).maxLb;
      for (const unit of ['LB', 'KG'] as const) {
        const totals = quickWeights(unit, model, true);
        expect(totals).toEqual(quickWeights(unit, model).map((w) => w * 2));
        expect(totals.every((w) => quickWeightFits(w, unit, top))).toBe(true);
      }
      expect(quickWeights('LB', model, true).map((w) => perArmFromShown(w, 'LB', true, limits))).toEqual([
        ...quickWeights('LB', model),
      ]);
    }
    // An owner's 60 lb cap is 120 lb on the bar.
    const capped = shownLimits({ minLb: 5, maxLb: 60 }, true).maxLb;
    expect(quickWeights('LB', 'tonal1', true).filter((w) => quickWeightFits(w, 'LB', capped))).toEqual([20, 50, 70, 100]);
  });

  it("can't be picked above an owner's lower cap", () => {
    const fits = (health: object, unit: 'LB' | 'KG') =>
      quickWeights(unit, machineModelFromHealth(health)).filter((w) =>
        quickWeightFits(w, unit, machineMaxFromHealth(health))
      );
    const capped = { ...TONAL2_HEALTH, maximum_resistance_lb: 60 };
    expect(fits(capped, 'LB')).toEqual([10, 25, 50]);
    expect(fits(capped, 'KG')).toEqual([5, 10, 20]);
    // A cap equal to a quick weight keeps it.
    expect(fits({ ...TONAL2_HEALTH, maximum_resistance_lb: 75 }, 'LB')).toEqual([10, 25, 50, 75]);
    // 99 lb reads 45 KG on the dial, but 45 kg is 99.2 lb.
    const cap99 = { ...TONAL1_HEALTH, maximum_resistance_lb: 99 };
    expect(formatDisplayWeight(99, 'KG')).toBe(45);
    expect(fits(cap99, 'KG')).toEqual([5, 10, 15, 25, 35]);
    expect(fits({ ...cap99, maximum_resistance_lb: 99.3 }, 'KG')).toEqual([5, 10, 15, 25, 35, 45]);
    // A doubled top (a Smart Bar's total: 198 lb reads 90 KG, but 90 kg is 198.4 lb).
    expect(quickWeightFits(90, 'KG', 198)).toBe(false);
    expect(quickWeightFits(89.5, 'KG', 198)).toBe(true);
    // At the machine's own top, all six.
    for (const health of [TONAL1_HEALTH, TONAL2_HEALTH]) {
      expect(fits(health, 'LB')).toHaveLength(6);
      expect(fits(health, 'KG')).toHaveLength(6);
    }
    const view = fs.readFileSync(path.resolve(__dirname, '../src/client/src/components/KioskView.tsx'), 'utf8');
    expect(view).toMatch(
      /!quickWeightFits\(\s*preset,\s*activeUnit,\s*shownLimits\(\{ minLb: MIN_WEIGHT_LB, maxLb: machineMaxLb \}, weightKeypadBar\)\.maxLb\s*\)/
    );
  });

  it('SAFETY: no quick or typed weight is ever sent over the cap, whatever the rounding', () => {
    const over: string[] = [];
    for (let tenths = 50; tenths <= 1250; tenths++) {
      const maxLb = tenths / 10;
      for (const unit of ['LB', 'KG'] as const) {
        const toLb = (shown: number) => (unit === 'KG' ? shown * KG_TO_LB : shown);
        for (const model of ['tonal1', 'tonal2']) {
          for (const w of quickWeights(unit, model)) {
            if (quickWeightFits(w, unit, maxLb) && toLb(w) > maxLb + 1e-9) over.push(`${w} ${unit} offered under ${maxLb}`);
          }
        }
        // Every half step, well past the top: what goes to the motor, a mode's extra load included.
        for (let halves = 1; halves <= 300; halves++) {
          for (const mode of ['standard', 'eccentric', 'chains']) {
            const sent = setWeightCommand(toLb(halves / 2), mode, 25, maxLb);
            if (sent.weight_lb * (1 + sent.modifier_pct / 100) > maxLb) over.push(`${halves / 2} ${unit} ${mode} under ${maxLb}`);
          }
        }
      }
    }
    expect(over).toEqual([]);
  });

  it('are the same numbers as the kiosk keypad', () => {
    const kotlin = fs.readFileSync(
      path.resolve(__dirname, '../../android-kiosk/app/src/main/java/com/swonal/kiosk/ui/dialogs/KeypadPresets.kt'),
      'utf8'
    );
    for (const model of ['tonal1', 'tonal2']) {
      for (const unit of ['LB', 'KG'] as const) {
        const list = kotlin.match(new RegExp(`${model.toUpperCase()}_${unit} = listOf\\(([^)]*)\\)`))?.[1];
        expect(list?.split(',').map(Number)).toEqual([...quickWeights(unit, model)]);
      }
    }
  });
});

describe('machine max per cable (web client)', () => {
  it('starts at 100 lb, a Tonal 1, until a /health reply says otherwise', () => {
    expect(machineMaxLb()).toBe(100);
    expect(safeBaseWeightLb(150, 'standard', 0)).toBe(100);
    expect(setWeightCommand(150, 'standard', 0)).toEqual({ weight_lb: 100, modifier_pct: 0 });
    // Eccentric 60%: the base is kept and the extra trimmed so the peak stays within 100 (stock's q() rule).
    expect(setWeightCommand(100, 'eccentric', 60)).toEqual({ weight_lb: 100, modifier_pct: 0 });
    expect(setWeightCommand(80, 'eccentric', 60)).toEqual({ weight_lb: 80, modifier_pct: 25 });
    expect(setWeightCommand(70, 'eccentric', 60)).toEqual({ weight_lb: 70, modifier_pct: 42 });
    // 150 lb Standard: the base alone is capped.
    expect(setWeightCommand(150, 'standard', 0)).toEqual({ weight_lb: 100, modifier_pct: 0 });
    // Chains goes to 100%: 60 x 1.66 = 99.6.
    expect(setWeightCommand(60, 'chains', 100)).toEqual({ weight_lb: 60, modifier_pct: 66 });
    expect(stepDisplayWeight(99, 5, 'LB')).toBe(100);
  });

  it("follows a Tonal 2's 125 lb", () => {
    expect(setMachineMaxFromHealth(TONAL2_HEALTH)).toBe(125);
    expect(machineMaxLb()).toBe(125);
    expect(setWeightCommand(150, 'standard', 0)).toEqual({ weight_lb: 125, modifier_pct: 0 });
    expect(setWeightCommand(100, 'eccentric', 60)).toEqual({ weight_lb: 100, modifier_pct: 25 });
    expect(stepDisplayWeight(124, 5, 'LB')).toBe(125);
    expect(setMachineMaxFromHealth(TONAL1_HEALTH)).toBe(100);
  });

  it('gives an older daemon that reports 200 lb and no model the Tonal 1 limit', () => {
    expect(setMachineMaxFromHealth(OLD_DAEMON_HEALTH)).toBe(100);
    expect(setWeightCommand(185, 'standard', 0)).toEqual({ weight_lb: 100, modifier_pct: 0 });
  });

  it('never goes above 125 lb, whatever a daemon reports', () => {
    expect(machineMaxFromHealth({ maximum_resistance_lb: 300, model_max_per_cable_lb: 300 })).toBe(125);
    expect(machineMaxFromHealth({ maximum_resistance_lb: 300, model_max_per_cable_lb: 125 })).toBe(125);
    expect(setMachineMaxFromHealth({ maximum_resistance_lb: 300, model_max_per_cable_lb: 300 })).toBe(125);
    expect(setWeightCommand(300, 'standard', 0).weight_lb).toBe(125);
  });

  it("keeps the owner's lower cap, and ignores values that aren't a weight", () => {
    expect(machineMaxFromHealth({ ...TONAL2_HEALTH, maximum_resistance_lb: 60 })).toBe(60);
    expect(machineMaxFromHealth({ ...TONAL2_HEALTH, maximum_resistance_lb: Number.NaN })).toBe(125);
    expect(machineMaxFromHealth({ ...TONAL2_HEALTH, maximum_resistance_lb: '60' })).toBe(125);
    expect(machineMaxFromHealth({ maximum_resistance_lb: 125, model_max_per_cable_lb: '125' })).toBe(100);
    expect(machineMaxFromHealth({ maximum_resistance_lb: 0, model_max_per_cable_lb: -1 })).toBe(100);
    expect(machineMaxFromHealth({ maximum_resistance_lb: 2 })).toBe(100);
    expect(machineMaxFromHealth({ status: 'offline', detail: 'Daemon unreachable' })).toBe(100);
    expect(machineMaxFromHealth(null)).toBe(100);
    // A Tonal 2 that goes offline drops back to the safe fallback.
    setMachineMaxFromHealth(TONAL2_HEALTH);
    expect(setMachineMaxFromHealth({ status: 'offline' })).toBe(100);
    // A failed poll never raises an owner's lower cap.
    setMachineMaxFromHealth({ ...TONAL2_HEALTH, maximum_resistance_lb: 40 });
    expect(setMachineMaxFromHealth(null)).toBe(40);
    expect(setMachineMaxFromHealth({ status: 'offline' })).toBe(40);
    expect(setMachineMaxFromHealth(TONAL2_HEALTH)).toBe(125);
  });

  it('says nothing when the kg the lifter sees did not change', () => {
    // 45.5 KG stored as 100.5 lb goes out at 100 lb on a Tonal 1: both read 45.5 KG.
    expect(weightClampNotice(100.5, 'standard', 0, 'KG', 100)).toBeNull();
    expect(weightClampNotice(150, 'standard', 0, 'KG', 100)).toBe('68 KG is over the 45.5 KG per cable limit. Set to 45.5 KG.');
  });

  it("voice targets and the dial's range reply stop at the machine's top", () => {
    const sent: number[] = [];
    const h: VoiceActionHandlers = {
      currentWeightLb: 95,
      activeUnit: 'LB',
      exercises: [],
      setTargetWeight: (lb: number) => {
        sent.push(lb);
      },
      setWeightEnabled: () => {},
      setWeightMode: () => {},
      startRest: () => {},
      logSet: () => {},
    } as unknown as VoiceActionHandlers;
    executeCoachSuggestedAction({ type: 'set_weight_target', targetLb: 185, label: '' }, h);
    executeCoachSuggestedAction({ type: 'set_weight_delta', deltaLb: 20, label: '' }, h);
    expect(sent).toEqual([100, 100]);
    // A mode's extra trims its %, not the dial: the range is the machine's in every mode.
    expect(voiceDialRangeReply('LB', 'eccentric', 60)).toBe('The dial allows 5–100 lb now. Ask the Coach again.');
  });
});

describe('weightClampNotice (the web client says when a weight is lowered)', () => {
  it('says a weight over the machine was set to its top', () => {
    expect(weightClampNotice(185, 'standard', 0, 'LB')).toBe(
      "185 LB is over the 100 LB per cable limit. Set to 100 LB."
    );
    expect(weightClampNotice(185, 'standard', 0, 'KG')).toBe(
      "84 KG is over the 45.5 KG per cable limit. Set to 45.5 KG."
    );
  });

  it("says a mode's extra was trimmed to keep the peak within the top", () => {
    expect(weightClampNotice(80, 'eccentric', 60, 'LB')).toBe(
      'Eccentric trimmed to 25% to keep the peak within 100 LB per cable.'
    );
    expect(weightClampNotice(100, 'eccentric', 60, 'LB')).toBe(
      'Eccentric trimmed to 0% to keep the peak within 100 LB per cable.'
    );
    expect(weightClampNotice(80, 'eccentric', 60, 'KG')).toBe(
      'Eccentric trimmed to 25% to keep the peak within 45.5 KG per cable.'
    );
    // An experimental mode by its own name.
    expect(weightClampNotice(80, 'bell_eccentric', 60, 'LB')).toMatch(/^Bell \+ Ecc trimmed to 25% /);
  });

  it('says both when the base was capped and the extra trimmed', () => {
    expect(weightClampNotice(185, 'chains+spotter', 100, 'LB')).toBe(
      '185 LB is over the 100 LB per cable limit. Set to 100 LB. Chains trimmed to 0% to keep the peak within 100 LB per cable.'
    );
    // kg: the base sentence only when the dial shows a change; the trim is said either way.
    expect(weightClampNotice(100.5, 'eccentric', 60, 'KG')).toBe(
      'Eccentric trimmed to 0% to keep the peak within 45.5 KG per cable.'
    );
  });

  it('says nothing when the weight goes out as asked', () => {
    expect(weightClampNotice(100, 'standard', 0, 'LB')).toBeNull();
    expect(weightClampNotice(62.5, 'eccentric', 60, 'LB')).toBeNull();
    // More than the mode uses is not a trim: Eccentric uses at most 60%.
    expect(weightClampNotice(50, 'eccentric', 80, 'LB')).toBeNull();
    expect(weightClampNotice(2, 'standard', 0, 'LB')).toBeNull();
    setMachineMaxFromHealth(TONAL2_HEALTH);
    expect(weightClampNotice(120, 'standard', 0, 'LB')).toBeNull();
  });

  it('is told once per asked/sent pair, and again after a load that went out as asked', () => {
    const first = nextWeightClampNotice(null, 185, 'standard', 0, 'LB');
    expect(first.notice).toBe("185 LB is over the 100 LB per cable limit. Set to 100 LB.");
    const again = nextWeightClampNotice(first.key, 185, 'standard', 0, 'LB');
    expect(again).toEqual({ key: first.key, notice: null });
    const other = nextWeightClampNotice(again.key, 150, 'standard', 0, 'LB');
    expect(other.notice).toBe("150 LB is over the 100 LB per cable limit. Set to 100 LB.");
    const asAsked = nextWeightClampNotice(other.key, 80, 'standard', 0, 'LB');
    expect(asAsked).toEqual({ key: null, notice: null });
    expect(nextWeightClampNotice(asAsked.key, 150, 'standard', 0, 'LB').notice).not.toBeNull();
  });

  it('tells a new trim of the same base again (the key holds the % sent)', () => {
    const first = nextWeightClampNotice(null, 80, 'eccentric', 60, 'LB');
    expect(first.notice).toBe('Eccentric trimmed to 25% to keep the peak within 100 LB per cable.');
    expect(nextWeightClampNotice(first.key, 80, 'eccentric', 60, 'LB')).toEqual({ key: first.key, notice: null });
    const lower = nextWeightClampNotice(first.key, 80, 'eccentric', 50, 'LB');
    expect(lower.key).not.toBe(first.key);
    expect(lower.notice).toBe('Eccentric trimmed to 25% to keep the peak within 100 LB per cable.');
    expect(nextWeightClampNotice(lower.key, 70, 'eccentric', 60, 'LB').notice).toBe(
      'Eccentric trimmed to 42% to keep the peak within 100 LB per cable.'
    );
  });
});

describe('cappedModifierPct (the mode extra trimmed to the top, as the daemon checks it)', () => {
  /** The daemon's _profile_peak_lb for a load-adding mode, in tenths of a pound. */
  const peakLb = (base: number, pct: number) => {
    const t = Math.round(base * 10);
    return (t + Math.floor((t * pct) / 100 + 0.5)) / 10;
  };

  it('is the largest whole % whose total and peak stay within the top', () => {
    expect(cappedModifierPct(100, 'eccentric', 60, 100)).toBe(0);
    expect(cappedModifierPct(80, 'eccentric', 60, 100)).toBe(25);
    expect(cappedModifierPct(70, 'eccentric', 60, 100)).toBe(42);
    expect(peakLb(70, 42)).toBeLessThanOrEqual(100);
    expect(peakLb(70, 43)).toBeGreaterThan(100);
    expect(cappedModifierPct(100, 'eccentric', 60, 125)).toBe(25);
    expect(cappedModifierPct(60, 'chains', 100, 100)).toBe(66);
    expect(cappedModifierPct(60, 'chains+burnout', 100, 100)).toBe(66);
    expect(cappedModifierPct(50, 'smart_flex', 60, 100)).toBe(60);
  });

  it('keeps the effective % for a mode that adds no load, and trims every load-adding mode within the top', () => {
    expect(cappedModifierPct(100, 'standard', 60, 100)).toBe(0);
    expect(cappedModifierPct(100, 'spotter', 60, 100)).toBe(0);
    for (const mode of ['eccentric', 'chains', 'smart_flex', 'bell_eccentric', 'eccentric+spotter']) {
      for (let tenths = 50; tenths <= 1250; tenths += 5) {
        const base = tenths / 10;
        for (const top of [40, 100, 125]) {
          if (base > top) continue;
          const p = cappedModifierPct(base, mode, 100, top);
          expect(base * (1 + p / 100), `${mode} ${base} ${top}`).toBeLessThanOrEqual(top);
          expect(peakLb(base, p), `${mode} ${base} ${top}`).toBeLessThanOrEqual(top);
        }
      }
    }
  });
});

describe('the last two loads sent (a refused or not yet echoed send leaves the dial on the one before)', () => {
  it('still finds the % asked for a load shown again after a newer send', () => {
    setMachineMaxFromHealth({});
    const first = sentWeightLoad(100, 'eccentric', 60);
    expect([first.weightLb, first.sentPct, first.askedPct]).toEqual([100, 0, 60]);
    let loads = rememberSentLoad([null, null], first);
    const second = sentWeightLoad(95, 'eccentric', askedPctForShown(loads, { target_weight_lb: 100, profile_mode: 'eccentric', modifier_pct: 0 }));
    expect([second.weightLb, second.sentPct]).toEqual([95, 5]);
    loads = rememberSentLoad(loads, second);
    // A frame built before the second send still shows 100 lb at 0%: its 60% is still known.
    expect(askedPctForShown(loads, { target_weight_lb: 100, profile_mode: 'eccentric', modifier_pct: 0 })).toBe(60);
    expect(askedPctForShown(loads, { target_weight_lb: 95, profile_mode: 'eccentric', modifier_pct: 5 })).toBe(60);
    // Anything else: the % shown
    expect(askedPctForShown(loads, { target_weight_lb: 90, profile_mode: 'eccentric', modifier_pct: 0 })).toBe(0);
    // The same load sent again doesn't push the one before out
    loads = rememberSentLoad(loads, second);
    expect(askedPctForShown(loads, { target_weight_lb: 100, profile_mode: 'eccentric', modifier_pct: 0 })).toBe(60);
  });

  it("tells a trim again when only the mode or the top changes it (the key holds both)", () => {
    setMachineMaxFromHealth({});
    const ecc = nextWeightClampNotice(null, 80, 'eccentric', 60, 'LB');
    expect(ecc.notice).toBe('Eccentric trimmed to 25% to keep the peak within 100 LB per cable.');
    const flex = nextWeightClampNotice(ecc.key, 80, 'smart_flex', 60, 'LB');
    expect(flex.notice).toBe('Smart Flex trimmed to 25% to keep the peak within 100 LB per cable.');
    // Same base and asked %, a Tonal 2's top: 56% now, told again
    setMachineMaxFromHealth({ maximum_resistance_lb: 125, model_max_per_cable_lb: 125 });
    const t2 = nextWeightClampNotice(ecc.key, 80, 'eccentric', 60, 'LB');
    expect(t2.notice).toBe('Eccentric trimmed to 56% to keep the peak within 125 LB per cable.');
    setMachineMaxFromHealth({});
  });
});

describe('the last few loads sent (several quick sends before telemetry echoes the first)', () => {
  it('still finds the % asked for a load shown two distinct sends back', () => {
    setMachineMaxFromHealth({});
    const shown = { target_weight_lb: 100, profile_mode: 'eccentric', modifier_pct: 0 };
    // 100 lb at Eccentric 60% goes out at 0% on a Tonal 1.
    let loads = rememberSentLoad([], sentWeightLoad(100, 'eccentric', 60));
    // 95 and 90 go out before telemetry echoes the first: the dial still shows 100 lb at 0%.
    loads = rememberSentLoad(loads, sentWeightLoad(95, 'eccentric', 60));
    loads = rememberSentLoad(loads, sentWeightLoad(90, 'eccentric', 60));
    expect(askedPctForShown(loads, shown)).toBe(60);
    // A dial step to 80 from that frame asks 60% and goes out at 25%, not at the 0% shown.
    expect(setWeightCommand(80, 'eccentric', askedPctForShown(loads, shown))).toEqual({ weight_lb: 80, modifier_pct: 25 });
  });

  it('keeps the last four distinct loads, newest first; a load sent again moves to the front', () => {
    setMachineMaxFromHealth({});
    let loads = rememberSentLoad([], sentWeightLoad(100, 'eccentric', 60));
    for (const lb of [95, 90, 85]) loads = rememberSentLoad(loads, sentWeightLoad(lb, 'eccentric', 60));
    expect(loads.map((l) => l.weightLb)).toEqual([85, 90, 95, 100]);
    loads = rememberSentLoad(loads, sentWeightLoad(95, 'eccentric', 60));
    expect(loads.map((l) => l.weightLb)).toEqual([95, 85, 90, 100]);
    loads = rememberSentLoad(loads, sentWeightLoad(80, 'eccentric', 60));
    expect(loads.map((l) => l.weightLb)).toEqual([80, 95, 85, 90]);
    expect(askedPctForShown(loads, { target_weight_lb: 100, profile_mode: 'eccentric', modifier_pct: 0 })).toBe(0);
  });

  it('is what the web client keeps', () => {
    const hook = fs.readFileSync(path.resolve(__dirname, '../src/client/src/hooks/useSwonalState.ts'), 'utf8');
    expect(hook).toContain('const lastSentLoadRef = useRef<SentWeightLoad[]>([]);');
  });
});

describe('askedPctForShown (a weight change starts from the % asked, as stock reuses the asked extras)', () => {
  const frame = (target_weight_lb: number, profile_mode: string, modifier_pct: number) => ({
    target_weight_lb,
    profile_mode,
    modifier_pct,
  });

  it('gives a trimmed extra back when the lifter dials the base down', () => {
    // 100 lb at Eccentric 60% on a Tonal 1 goes out as 100 lb at 0%; the daemon then reports 0%.
    const last = sentWeightLoad(100, 'eccentric', 60);
    expect(last).toEqual({ weightLb: 100, profile: 'eccentric', sentPct: 0, askedPct: 60 });
    const shown = frame(100, 'eccentric', 0);
    // A -5 dial step from the shown load starts from the asked 60%: 95 lb goes out at 5% (95 x 1.05 = 99.75).
    const pct = askedPctForShown(last, shown);
    expect(pct).toBe(60);
    expect(setWeightCommand(stepDisplayWeight(shown.target_weight_lb, -5, 'LB'), 'eccentric', pct)).toEqual({
      weight_lb: 95,
      modifier_pct: 5,
    });
    // Down to 70 lb: 42% (70 x 1.42 = 99.4).
    expect(setWeightCommand(70, 'eccentric', pct)).toEqual({ weight_lb: 70, modifier_pct: 42 });
    // The +5% modifier button starts from the % shown (0), not the asked 60: it asks 5, not 65.
    expect(liveModifierPctStep(shown.profile_mode, shown.modifier_pct, 5)).toBe(5);
  });

  it('is the % shown once the shown load is not the one this client set', () => {
    const last = sentWeightLoad(80, 'eccentric', 60);
    expect(last).toEqual({ weightLb: 80, profile: 'eccentric', sentPct: 25, askedPct: 60 });
    expect(askedPctForShown(last, frame(80, 'eccentric', 25))).toBe(60);
    expect(askedPctForShown(last, frame(80, 'ECCENTRIC', 25))).toBe(60);
    // Another weight, mode or % (someone set it by hand: the kiosk, another client, the ±5% buttons).
    expect(askedPctForShown(last, frame(85, 'eccentric', 25))).toBe(25);
    expect(askedPctForShown(last, frame(80, 'chains', 25))).toBe(25);
    expect(askedPctForShown(last, frame(80, 'eccentric', 30))).toBe(30);
    expect(askedPctForShown(null, frame(80, 'eccentric', 25))).toBe(25);
    // A load that went out untrimmed asks what it sent.
    expect(askedPctForShown(sentWeightLoad(50, 'chains', 40), frame(50, 'chains', 40))).toBe(40);
  });

  it('is what the web client uses for a weight change only, never for the modifier buttons, a mode change or a log', () => {
    const read = (file: string) => fs.readFileSync(path.resolve(__dirname, file), 'utf8').replace(/\r\n/g, '\n');
    const hook = read('../src/client/src/hooks/useSwonalState.ts');
    // Every load sent is noted with its asked %: the lifter's own, a step load, an owed load's delivery.
    expect(hook).toContain('lastSentLoadRef.current = rememberSentLoad(lastSentLoadRef.current, sentWeightLoad(weightLb, profile, modifierPct));');
    expect(hook).toContain('if (load) lastSentLoadRef.current = rememberSentLoad(lastSentLoadRef.current, sentWeightLoad(load.weightLb, load.mode, load.modifierPct));');
    // setWeight and setCoachWeight start from it when the caller names no % in the shown mode.
    expect(hook).toContain('? askedPctForShown(lastSentLoadRef.current, telemetry)');
    expect(hook.match(/const modifierPct = weightChangePct\(profile, pct\);/g)?.length).toBe(2);
    // A mode change starts from the % shown; a logged set records what was lifted (the % shown; off the Tonal, #339,
    // standard at 0% and the step's own weight: loggedWeightLb).
    expect(hook).toContain('const pick = pickFor(telemetry.profile_mode, telemetry.modifier_pct, canCombine);');
    expect(hook).toContain(
      'modifierPct: isOffTonal(activeExercise) ? 0 : telemetry.modifier_pct,\n          weightLb: loggedWeight,'
    );
    expect(hook).toContain('const loggedWeight = loggedWeightLb(activeExercise, currentStep, telemetry.target_weight_lb);');
    // The modifier buttons step the % shown and name it.
    const companion = read('../src/client/src/components/CompanionView.tsx');
    expect(companion).toContain('liveModifierPctStep(telemetry.profile_mode, telemetry.modifier_pct, 5);');
    expect(companion).toContain('setWeight(telemetry.target_weight_lb, telemetry.profile_mode, nextPct);');
    // The dial taps name no %, so they start from the asked one.
    // On a bar move the step moves the bar total (#380's stepPerArm); still no %.
    expect(companion).toContain('setWeight(stepPerArm(telemetry.target_weight_lb, -stepSmall, activeUnit, activeBar))');
    const kiosk = read('../src/client/src/components/KioskView.tsx');
    expect(kiosk).toContain('setWeight(stepPerArm(telemetry.target_weight_lb, -stepSmall, activeUnit, activeBar))');
    expect(kiosk).toContain('onClick={() => setWeight(overloadSuggestion.recommendedWeightLb)}');
  });
});

describe('a routine step stores what was entered (5-200 lb), not the machine top', () => {
  it('keeps a 120 lb target on a 100 lb machine; only what goes to the motor is capped', () => {
    setMachineMaxFromHealth({});
    expect(machineMaxLb()).toBe(100);
    expect(routineStepWeightLb(120, 'LB')).toBe(120);
    expect(routineStepWeightLb(250, 'LB')).toBe(200);
    expect(routineStepWeightLb(2, 'LB')).toBe(5);
    expect(routineStepWeightLb(60, 'KG')).toBe(132.5);
    expect(routineStepWeightLb(100, 'KG')).toBe(200);
    // Sent: the base is capped at the top.
    expect(setWeightCommand(routineStepWeightLb(120, 'LB'), 'standard', 0)).toEqual({ weight_lb: 100, modifier_pct: 0 });
  });

  it("is what the routine builder's weight entry commits, with the 5-200 lb input range", () => {
    const companion = fs.readFileSync(path.resolve(__dirname, '../src/client/src/components/CompanionView.tsx'), 'utf8');
    // A bar move's total is halved within the stored range held to the bar's top (#380); any other entry as is.
    expect(companion).toContain(': routineStepWeightLb(val, draft.unit);');
    // The bar's input range follows the machine's bar total (CodeRabbit #380); other moves keep 5-200 lb.
    expect(companion).toContain("max={itemBar ? storedBarInputRange(fieldUnit).max : fieldUnit === 'KG' ? 91 : 200}");
    expect(companion).not.toMatch(/Math\.min\(machineMaxLb,/);
  });
});

describe("an AUTO step's step_load keeps the mode's % (the kiosk trims it at the lifter's AUTO weight)", () => {
  const step = (autoWeight: boolean) =>
    routineStepLoad({
      targetWeightLb: 100,
      mode: 'eccentric',
      modifierPct: 60,
      autoWeight,
      exerciseId: 'ex-bench',
      targetReps: 8,
    });

  it("sends an AUTO step's effective % untrimmed against its placeholder weight", () => {
    setMachineMaxFromHealth({});
    // At 100 lb on a Tonal 1, Eccentric 60% would trim to 0%; the kiosk may load the lifter's 60 lb AUTO weight.
    expect(stepLoadMessage('id-1', 'u-alex', null, step(true))).toMatchObject({
      weight_lb: 100,
      profile: 'eccentric',
      modifier_pct: 60,
      auto: true,
    });
    // More than the mode uses still goes as its effective % (Eccentric at most 60).
    expect(stepLoadMessage('id-2', 'u-alex', null, { ...step(true), modifierPct: 80 }).modifier_pct).toBe(60);
  });

  it('trims every final motor command: a fixed step_load, set_weight, and the flagged loads server-app gets', () => {
    setMachineMaxFromHealth({});
    expect(stepLoadMessage('id-3', 'u-alex', null, step(false)).modifier_pct).toBe(0);
    const auto = step(true);
    expect(setWeightMessage(auto.weightLb, auto.mode, auto.modifierPct, true).modifier_pct).toBe(0);
    const [weight] = flaggedStepLoadMessages({ accessory: null, load: auto });
    expect(weight).toMatchObject({ type: 'set_weight', weight_lb: 100, modifier_pct: 0 });
  });
});

describe('the Companion voice guard takes the grid top it offered', () => {
  it('accepts a 60.3 lb target under a 60.36 lb max, and refuses it once the max falls below', () => {
    setMachineMaxFromHealth({ maximum_resistance_lb: 60.36, model_max_per_cable_lb: 100 });
    try {
      expect(motorTopLb()).toBe(60.3);
      const action = { type: 'set_weight_target', targetLb: 60.3 } as Parameters<typeof voiceActionFitsDial>[0];
      expect(voiceActionFitsDial(action, 50, 'standard', 0)).toBe(true);
      // Float noise at the top still fits
      const noisy = { type: 'set_weight_target', targetLb: 60.1 + 0.2 } as Parameters<typeof voiceActionFitsDial>[0];
      expect(voiceActionFitsDial(noisy, 50, 'standard', 0)).toBe(true);
      setMachineMaxFromHealth({ maximum_resistance_lb: 55, model_max_per_cable_lb: 100 });
      expect(voiceActionFitsDial(action, 50, 'standard', 0)).toBe(false);
      // A 60.2 grid top offered under 60.26, then the max falls to 60.16: refused, not rounded down to 60.0
      setMachineMaxFromHealth({ maximum_resistance_lb: 60.16, model_max_per_cable_lb: 100 });
      const offered = { type: 'set_weight_target', targetLb: 60.2 } as Parameters<typeof voiceActionFitsDial>[0];
      expect(voiceActionFitsDial(offered, 50, 'standard', 0)).toBe(false);
    } finally {
      setMachineMaxFromHealth({});
    }
  });
});

describe('a capped base sized again stays where it was (idempotent at a fractional top)', () => {
  it('keeps 60.2 at a 60.26 top, and every .1/.2/.6/.7 top, on a second pass', async () => {
    const server = await import('../src/server/utils/units');
    for (const top of [60.11, 60.26, 60.66, 60.71]) {
      const once = safeBaseWeightLb(70, 'standard', 0, top);
      expect(safeBaseWeightLb(once, 'standard', 0, top)).toBe(once);
      expect(once).toBeLessThanOrEqual(top);
      const sOnce = server.safeBaseWeightLb(70, 'standard', 0, top);
      expect(server.safeBaseWeightLb(sOnce, 'standard', 0, top)).toBe(sOnce);
    }
    expect(safeBaseWeightLb(70, 'standard', 0, 60.26)).toBe(60.2);
  });
});

describe("a capped base stays on the motor's 0.1 lb grid (the daemon rounds to 0.1 lb and refuses a peak over the top)", () => {
  /** The daemon's _profile_peak_lb: base rounded to 0.1 lb (half to even, as Python's round), extra in tenths. */
  const daemonPeakLb = (base: number, pct: number) => {
    const scaled = base * 10;
    const floor = Math.floor(scaled);
    const diff = scaled - floor;
    const t = Math.abs(diff - 0.5) < 1e-9 ? (floor % 2 === 0 ? floor : floor + 1) : Math.round(scaled);
    return (t + (pct > 0 ? Math.floor((t * pct) / 100 + 0.5) : 0)) / 10;
  };

  it('clamps a base to the largest 0.1 lb value not above an off-grid top', () => {
    expect(motorTopLb(60.06)).toBe(60);
    expect(motorTopLb(60.26)).toBe(60.2);
    for (const top of [60, 60.3, 100, 125]) expect(motorTopLb(top)).toBe(top);
    const sent = setWeightCommand(70, 'standard', 0, 60.06);
    expect(sent).toEqual({ weight_lb: 60, modifier_pct: 0 });
    expect(daemonPeakLb(sent.weight_lb, sent.modifier_pct)).toBeLessThanOrEqual(60.06);
    expect(setWeightCommand(70, 'standard', 0, 60.26).weight_lb).toBe(60.2);
    // A mode's extra on the capped base: still within the top.
    const ecc = setWeightCommand(70, 'eccentric', 60, 60.06);
    expect(ecc.weight_lb).toBe(60);
    expect(daemonPeakLb(ecc.weight_lb, ecc.modifier_pct)).toBeLessThanOrEqual(60.06);
    // Tops on the grid send themselves, as before.
    expect(setWeightCommand(70, 'standard', 0, 60.3).weight_lb).toBe(60.3);
    expect(setWeightCommand(70, 'standard', 0, 60).weight_lb).toBe(60);
    expect(setWeightCommand(150, 'standard', 0, 100).weight_lb).toBe(100);
    expect(setWeightCommand(150, 'standard', 0, 125).weight_lb).toBe(125);
  });

  it('the dial steps, voice targets and range reply stop at that grid top', () => {
    setMachineMaxFromHealth({ ...TONAL2_HEALTH, maximum_resistance_lb: 60.06 });
    expect(machineMaxLb()).toBe(60.06);
    expect(stepDisplayWeight(59, 5, 'LB')).toBe(60);
    expect(stepDisplayWeight(59, 5, 'KG')).toBe(60);
    expect(safeBaseWeightLb(70)).toBe(60);
    const sent: number[] = [];
    const h = {
      currentWeightLb: 55,
      activeUnit: 'LB',
      exercises: [],
      setTargetWeight: (lb: number) => {
        sent.push(lb);
      },
    } as unknown as VoiceActionHandlers;
    executeCoachSuggestedAction({ type: 'set_weight_target', targetLb: 70, label: '' }, h);
    executeCoachSuggestedAction({ type: 'set_weight_delta', deltaLb: 10, label: '' }, h);
    expect(sent).toEqual([60, 60]);
    expect(voiceDialRangeReply('LB', 'standard', 0)).toBe('The dial allows 5–60 lb now. Ask the Coach again.');
    // The notice names the top the base was set to.
    expect(weightClampNotice(70, 'standard', 0, 'LB')).toBe('70 LB is over the 60 LB per cable limit. Set to 60 LB.');
  });

  it('server: its own loads (Work-In rotation) too', async () => {
    const server = await import('../src/server/utils/units');
    expect(server.motorTopLb(60.06)).toBe(60);
    expect(server.motorTopLb(60.26)).toBe(60.2);
    for (const top of [60, 60.3, 100, 125]) expect(server.motorTopLb(top)).toBe(top);
    expect(server.safeBaseWeightLb(70, 'standard', 0, 60.06)).toBe(60);
    expect(server.safeBaseWeightLb(70, 'standard', 0, 60.26)).toBe(60.2);
    expect(server.safeBaseWeightLb(70, 'standard', 0, 60.3)).toBe(60.3);
    expect(server.cappedModifierPct(60, 'eccentric', 60, 60.06)).toBe(0);
    try {
      server.noteDaemonHealth({ maximum_resistance_lb: 60.06, model_max_per_cable_lb: 125 });
      expect(server.safeBaseWeightLb(70, 'standard', 0)).toBe(60);
    } finally {
      server.noteDaemonHealth({});
    }
  });
});

describe('server: the motor top for its own loads (Work-In rotation)', () => {
  it('follows the daemon /health it passes on, 100 lb until one arrives, never above 125', async () => {
    const server = await import('../src/server/utils/units');
    try {
      expect(server.motorMaxPerCableLb()).toBe(100);
      // 150 lb Standard and 100 lb at Eccentric +60 % on a Tonal 1: the base is kept, the extra trimmed
      expect(server.safeBaseWeightLb(150, 'standard', 0)).toBe(100);
      expect(server.safeBaseWeightLb(100, 'eccentric', 60)).toBe(100);
      expect(server.cappedModifierPct(100, 'eccentric', 60)).toBe(0);
      expect(server.cappedModifierPct(80, 'eccentric', 60)).toBe(25);
      expect(server.cappedModifierPct(70, 'eccentric', 60)).toBe(42);
      expect(server.cappedModifierPct(60, 'chains', 100)).toBe(66);
      expect(
        server.noteDaemonHealth({ maximum_resistance_lb: 125, model_max_per_cable_lb: 125, machine_model: 'tonal2' })
      ).toBe(125);
      expect(server.safeBaseWeightLb(150, 'standard', 0)).toBe(125);
      expect(server.cappedModifierPct(100, 'eccentric', 60)).toBe(25);
      // An older daemon (200, no model): a Tonal 1's 100
      expect(server.noteDaemonHealth({ maximum_resistance_lb: 200 })).toBe(100);
      // Bogus values are held at 125
      expect(server.noteDaemonHealth({ maximum_resistance_lb: 300, model_max_per_cable_lb: 300 })).toBe(125);
      // Unreachable: back to 100 at most, never up (an owner's 40 lb cap stays)
      expect(server.noteDaemonHealth(null)).toBe(100);
      server.noteDaemonHealth({ maximum_resistance_lb: 40, model_max_per_cable_lb: 100 });
      expect(server.noteDaemonHealth(null)).toBe(40);
    } finally {
      server.noteDaemonHealth({});
    }
  });

  it('the /api/daemon/health proxy feeds it', () => {
    const src = fs.readFileSync(path.join(__dirname, '../src/server/routes/daemonRoutes.ts'), 'utf8');
    expect(src).toContain("noteDaemonHealth(out.status === 200 ? out.data : null)");
  });
});
