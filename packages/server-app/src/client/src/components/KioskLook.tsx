import React, { useCallback, useEffect, useMemo, useReducer, useRef, useState } from 'react';
import { BarChart3, ChevronLeft, ChevronRight, Heart, Mic, Music, SlidersHorizontal, X } from 'lucide-react';
import type { useSwonalState } from '../hooks/useSwonalState';
import type { Exercise, UserProfile, WorkoutTemplate } from '../types';
import { modeSupportsModifier } from '../types';
import { acceptedPositions, acceptedRotations, ArmMotion, armsSet } from '../utils/armPositions';
import { ATTACHMENT_BUTTONS, accessoryLabel } from '../utils/accessoryLabels';
import { barPerArmLimits, isBarMove, perArmFromShown, shownWeight, stepPerArm } from '../utils/barWeight';
import { ASSISTS, WEIGHT_MODES, weightPart } from '../utils/modeCombos';
import { isPillLit } from '../utils/modePicks';
import {
  angleOf,
  bodyParts,
  DIAL_CENTER_R,
  DIAL_OFF_R,
  engages,
  type LookScreen,
  MOVEMENTS,
  movePlace,
  offOnTouch,
  pickExercises,
  RestOver,
  RingDrag,
  SetTrace,
  shownScreen,
} from '../utils/newLook';
import { sidesOf, sidesRepsSuffix } from '../utils/sidesLabel';
import { isTimedOnly } from '../utils/setPlan';
import { getContrastTextColor, liveModifierPctStep, MIN_WEIGHT_LB } from '../utils/units';
import './KioskLook.css';

type Swonal = ReturnType<typeof useSwonalState>;
type Plan = { id: string; weeks: string[][]; completed: number; run?: { status: string } };

interface Props {
  swonal: Swonal;
  light: boolean;
  listening: boolean;
  onLibrary: (tab: 'routines' | 'exercises' | 'programs') => void;
  onKeypad: () => void;
  onMusic: () => void;
  onVoice: () => void;
  onFriends: () => void;
  onProfiles: () => void;
  onPhone: () => void;
  onHardware: () => void;
  onClassic: () => void;
}

const DIAL = 270;
const MID = DIAL / 2;
const MODE_NAMES: Record<string, string> = {
  standard: 'Standard', eccentric: 'Eccentric', chains: 'Chains', smart_flex: 'Smart Flex', spotter: 'Spotter', burnout: 'Burnout',
};
// Who's lifting? shows once per page load, as it does when the machine starts.
let loggedIn = false;

const clock = (s: number) => `${Math.floor(s / 60)}:${String(s % 60).padStart(2, '0')}`;
const compact = (v: number) => v.toFixed(1).replace(/\.0$/, '');

const Face: React.FC<{ user: UserProfile; big?: boolean; dim?: boolean; badge?: number }> = ({ user, big, dim, badge }) => (
  <span className="look-face-wrap" style={{ position: 'relative' }}>
    <span
      className={`look-face ${big ? 'big' : ''}`}
      style={{ backgroundColor: user.accentColor, color: getContrastTextColor(user.accentColor), opacity: dim ? 0.4 : 1 }}
    >
      {user.name.trim().slice(0, 1).toUpperCase()}
    </span>
    {badge !== undefined && <span className="look-badge look-lit">{badge}</span>}
  </span>
);

/**
 * One arm's guide: rotation, angle and height as dots with a pointer where the arm is. The kiosk's `ArmGuideView`.
 * With no exercise no dot is lit, and the pointer is plain.
 */
const ArmGuide: React.FC<{ ex: Exercise | undefined; arms: Swonal['telemetry']['arm_positions']; side: 'left' | 'right'; phase: string }> = ({
  ex, arms, side, phase,
}) => {
  const x = (v: number) => (side === 'left' ? v : 78 - v);
  const unlocked = !!arms.rotation[side === 'left' ? 'left_unlocked' : 'right_unlocked'];
  const row = (name: string, y: number, now: number, ok: number[], all: number[], at: (n: number) => [number, number, number]) => {
    const good = ok.includes(now);
    const [px, py, a] = at(now);
    const r = (a * Math.PI) / 180;
    const [dx, dy] = [Math.cos(r), Math.sin(r)];
    const [tx, ty] = [px - dx * 11.5, py - dy * 11.5];
    const [bx, by] = [tx - dx * 13, ty - dy * 13];
    const color = !ex ? 'var(--text-primary)' : good && !unlocked ? 'var(--set)' : 'var(--adjust)';
    const stored = name === 'ROTATION' && now === 1;
    return (
      <g key={name}>
        <text x={x(37)} y={y} textAnchor="middle" fontSize="11.3" fontWeight="600" letterSpacing=".5" fill={good ? 'var(--set)' : 'var(--soft)'}>
          {name}
        </text>
        {all.map((n) => {
          const [cx, cy] = at(n);
          const target = ok.includes(n);
          return (
            <circle key={n} cx={x(cx)} cy={cy} r={target ? 5.6 : 3.9}
              fill={target ? (good ? 'var(--set)' : 'var(--accent-ink)') : 'var(--dot)'} />
          );
        })}
        {stored ? (
          <text x={x(37)} y={104} textAnchor="middle" fontSize="11.3" fontWeight="600" fill="var(--adjust)">UNLATCHED</text>
        ) : (
          <path
            d={`M${x(tx)} ${ty}L${x(bx - dy * 4.6)} ${by + dx * 4.6}L${x(bx + dy * 4.6)} ${by - dx * 4.6}Z`}
            stroke={color} strokeWidth="1.4" fill={unlocked ? 'none' : color}
          />
        )}
      </g>
    );
  };
  const arc = (cx: number, cy: number, r: number, a: number): [number, number, number] => [
    cx + r * Math.cos((a * Math.PI) / 180), cy + r * Math.sin((a * Math.PI) / 180), a,
  ];
  const clamp = (n: number, lo: number, hi: number) => Math.min(hi, Math.max(lo, n));
  const heights = ex ? acceptedPositions(ex.allowedHeights, ex.recommendedHeight) : [];
  const top = Math.max(9, ...heights);
  return (
    <svg
      className={`look-at look-guide ${phase}`} viewBox="0 0 78 427" width="45" height="246" role="img"
      aria-label={`${side} arm: height ${arms.height[side]}, rotation ${arms.rotation[side]}, angle ${arms.angle[side]}`}
      style={side === 'left' ? { left: 22, top: 328 } : { right: 22, top: 328 }}
    >
      {row('ROTATION', 10.5, Math.round(arms.rotation[side]), ex ? acceptedRotations(ex) : [], [2, 3, 4, 5, 6], (n) =>
        arc(59, 27, 54, 176 - (clamp(n, 2, 6) - 2) * 23))}
      {row('ANGLE', 126, Math.round(arms.angle[side]), ex ? acceptedPositions(ex.allowedAngles, ex.recommendedAngle) : [], [1, 2, 3, 4, 5], (n) =>
        arc(62, 182, 47, 180 - (3 - clamp(n, 0, 5)) * 26))}
      {row('HEIGHT', 252, Math.round(arms.height[side]), heights, Array.from({ length: top }, (_, i) => i + 1), (n) =>
        [27, 401 - (clamp(n, 1, top) - 1) * (132 / (top - 1)), 180])}
      {unlocked && <text x={x(37)} y={424} textAnchor="middle" fontSize="11.3" fontWeight="600" fill="var(--adjust)">LOCK ARM</text>}
    </svg>
  );
};

const Graph: React.FC<{ title: string; peak: string; paths: [string, string]; height: number }> = ({ title, peak, paths, height }) => (
  <div style={{ marginBottom: 6 }}>
    <div className="look-row" style={{ justifyContent: 'space-between', fontSize: 12 }}>
      <span style={{ fontWeight: 700 }}>{title}</span>
      <span style={{ color: 'var(--mute)' }}>{peak}</span>
    </div>
    <svg viewBox={`0 0 230 ${height}`} width="100%" height={height} preserveAspectRatio="none" aria-hidden="true">
      <path d={`M0 ${height - 0.5}H230`} stroke="var(--mute)" strokeWidth=".6" />
      <path d={paths[0]} fill="none" stroke="var(--left)" strokeWidth="1.8" strokeLinejoin="round" vectorEffect="non-scaling-stroke" />
      <path d={paths[1]} fill="none" stroke="var(--right)" strokeWidth="1.8" strokeLinejoin="round" vectorEffect="non-scaling-stroke" />
    </svg>
  </div>
);

export const KioskLook: React.FC<Props> = (props) => {
  const { swonal, light } = props;
  const {
    users, activeUser, activeUnit: unit, exercises, templates, sessionState, telemetry, activeExercise: ex, currentStep: step,
    currentStepIdx, routineSteps, activeTemplateName, restSecondsRemaining: rest, setRepCount: reps, justLift,
    machineMaxLb, subscribeLiveTelemetry, setWeightEnabled,
  } = swonal;
  const on = telemetry.weight_enabled;
  const known = swonal.wsConnected && swonal.daemonConnected && !telemetry.link_lost && !telemetry.snapshot; // a replayed frame says nothing about now
  const bar = isBarMove(ex);
  const open = !!sessionState.activeSessionId || routineSteps.length > 0;

  const [place, move] = useReducer(movePlace, { chosen: loggedIn ? 'home' : 'who', weightOn: false, workoutOpen: false });
  useEffect(() => move({ type: 'weight', on }), [on]);
  useEffect(() => move({ type: 'workout', open }), [open]);
  const screen = on ? 'lift' : shownScreen(place);
  // A dropped frame or the page connecting is over within the second, and would only flash the button
  const [unsure, setUnsure] = useState(false);
  useEffect(() => {
    setUnsure(false);
    if (known) return;
    const timer = window.setTimeout(() => setUnsure(true), 1000);
    return () => window.clearTimeout(timer);
  }, [known]);
  const go = (to: LookScreen) => {
    setMenu(null);
    move({ type: 'go', screen: to });
  };

  // ---- menus: they open under the top bar, end above the dial, and close when the weight comes on
  const [menu, setMenu] = useState<null | 'settings' | 'workout' | 'end'>(null);
  useEffect(() => {
    if (on) setMenu(null);
  }, [on]);

  // ---- data on or off, remembered for each lifter in this browser
  const dataKey = `swonal_look_data_${activeUser?.id ?? ''}`;
  const [showData, setShowData] = useState(false);
  useEffect(() => setShowData(window.localStorage.getItem(dataKey) === '1'), [dataKey]);
  const toggleData = () => {
    window.localStorage.setItem(dataKey, showData ? '0' : '1');
    setShowData(!showData);
  };

  // ---- the set's trace and the balance curve, from the live frames
  const trace = useRef(new SetTrace());
  const [, redraw] = useReducer((n: number) => n + 1, 0);
  const balanceDot = useRef<SVGCircleElement>(null);
  const evenArms = !ex || sidesOf(ex) === 'together';
  useEffect(() => {
    let wasOn = false;
    let last = 0;
    return subscribeLiveTelemetry((f) => {
      if (f.weight_enabled && !wasOn) trace.current.reset();
      wasOn = f.weight_enabled;
      if (!f.weight_enabled) return;
      trace.current.add(f.left_cable, f.right_cable);
      const ahead = Math.max(-1, Math.min(1, (f.right_cable.position - f.left_cable.position) / 40));
      const a = ((ahead * 32 - 90) * Math.PI) / 180;
      balanceDot.current?.setAttribute('cx', String(MID + 127 * Math.cos(a)));
      balanceDot.current?.setAttribute('cy', String(MID + 127 * Math.sin(a)));
      const now = performance.now();
      if (now - last > 100) {
        last = now;
        redraw();
      }
    });
  }, [subscribeLiveTelemetry]);
  const lastSet = useRef<{ reps: number; lb: number; bar: boolean } | null>(null);
  // The load is only known while the weight is on; the last rep can still be counted just after.
  if (on && reps > 0) lastSet.current = { reps, lb: telemetry.applied_resistance_lb, bar };
  else if (reps > 0 && lastSet.current) lastSet.current.reps = reps;

  // ---- the dial
  const shown = (lb: number, exact = false) => shownWeight(lb, unit, bar, exact);
  const drag = useRef<RingDrag | null>(null);
  const press = useRef(false);
  const offAt = useRef(0);
  const wasOn = useRef(on);
  if (wasOn.current && !on) offAt.current = performance.now();
  wasOn.current = on;
  const [turned, setTurned] = useState<number | null>(null);
  // Never a weight turned to for another lifter, move or unit.
  useEffect(() => {
    drag.current = null;
    setTurned(null);
  }, [on, activeUser?.id, ex?.id, unit, bar, telemetry.target_weight_lb]);
  // A weight let go of that the motor never took: back to the one it has.
  const [waiting, setWaiting] = useState(false);
  useEffect(() => {
    if (!waiting) return;
    const timer = window.setTimeout(() => {
      setWaiting(false);
      if (!drag.current) setTurned(null);
    }, 2000);
    return () => window.clearTimeout(timer);
  }, [waiting]);
  const range = bar ? barPerArmLimits({ minLb: MIN_WEIGHT_LB, maxLb: machineMaxLb }) : { minLb: MIN_WEIGHT_LB, maxLb: machineMaxLb };
  const top = shown(range.maxLb);
  const at = (e: React.PointerEvent) => {
    const box = e.currentTarget.getBoundingClientRect();
    const k = DIAL / box.width;
    return [(e.clientX - box.left) * k - MID, (e.clientY - box.top) * k - MID] as const;
  };
  const turnOff = useCallback(() => {
    offAt.current = performance.now();
    setWeightEnabled(false);
  }, [setWeightEnabled]);
  const turnOn = () => {
    // A bar tilt is normal use: turning the weight back on is the answer to it. Any other cutout is acknowledged first.
    const cutout = swonal.safetyEvent;
    if (known && (!cutout || cutout.reason === 'BAR_TILT_CUTOUT')) setWeightEnabled(true);
  };
  const onDown = (e: React.PointerEvent) => {
    const [dx, dy] = at(e);
    const dist = Math.hypot(dx, dy);
    if (dist > DIAL_OFF_R) return;
    // WEIGHT OFF, never a toggle: a reading that came late can't make this turn it on.
    if (offOnTouch(dist, on || !known)) {
      press.current = false;
      turnOff();
      return;
    }
    e.currentTarget.setPointerCapture(e.pointerId);
    if (dist <= DIAL_CENTER_R) press.current = true;
    else drag.current = new RingDrag(shown(telemetry.target_weight_lb), shown(range.minLb), top, unit === 'KG' ? 0.5 : 1, angleOf(dx, dy));
  };
  const onMove = (e: React.PointerEvent) => {
    const d = drag.current;
    if (d?.moveTo(angleOf(...at(e)))) setTurned(d.value);
  };
  const onUp = (e: React.PointerEvent) => {
    const [dx, dy] = at(e);
    const began = press.current;
    const d = drag.current;
    press.current = false;
    drag.current = null;
    if (d?.moved && !on && known) {
      swonal.setWeight(perArmFromShown(d.value, unit, bar, range));
      setWaiting(true);
    } else if (d?.moved) setTurned(null);
    else if (!on && engages(began, Math.hypot(dx, dy), performance.now() - offAt.current)) turnOn();
  };
  const cancel = () => {
    press.current = false;
    drag.current = null;
    setTurned(null);
  };

  // ---- today's workout: the program's next day, else a routine planned for this weekday
  const [plans, setPlans] = useState<{ user: string; list: Plan[] } | null>(null);
  const readPlans = useCallback(async (user: string): Promise<Plan[]> => {
    const r = await fetch(`/api/programs?userId=${encodeURIComponent(user)}`, { cache: 'no-store' });
    const list: unknown = r.ok ? await r.json() : [];
    return Array.isArray(list) ? (list as Plan[]) : [];
  }, []);
  const userId = activeUser?.id;
  const latest = useRef({ userId, on, screen, open });
  latest.current = { userId, on, screen, open };
  const starting = useRef(false);
  useEffect(() => {
    if (!userId || (screen !== 'home' && screen !== 'share')) return;
    let live = true;
    readPlans(userId).then((list) => live && setPlans({ user: userId, list })).catch(() => undefined);
    return () => {
      live = false;
    };
  }, [userId, screen, readPlans]);
  const nextOf = (list: Plan[]) => {
    const p = list.find((x) => x.run?.status === 'active' && x.completed < x.weeks.flat().length);
    return p ? { id: p.weeks.flat()[p.completed], week: p.weeks.findIndex((_, i) => p.weeks.slice(0, i + 1).flat().length > p.completed) + 1 } : null;
  };
  const day = plans?.user === userId ? nextOf(plans?.list ?? []) : null;
  const programDay = day ? templates.find((t) => t.id === day.id) : undefined;
  const today = programDay ?? templates.find((t) => !t.archivedAt && t.userId === userId && t.scheduleDays?.includes(new Date().getDay()));
  const start = async (tpl: WorkoutTemplate) => {
    if (on || !userId || starting.current) return;
    // A program's day is checked against its progress as it is now.
    if (tpl === programDay) {
      starting.current = true;
      const list = await readPlans(userId).catch(() => null);
      starting.current = false;
      if (!list || nextOf(list)?.id !== tpl.id) {
        if (list) setPlans({ user: userId, list });
        return;
      }
      // Something else was picked while that was read: it stays.
      const now = latest.current;
      if (now.userId !== userId || now.on || now.screen !== screen || now.open !== open) return;
    }
    void swonal.startWorkoutTemplate(tpl);
  };

  // ---- taking turns
  const [turns, setTurns] = useState<string[]>([]);
  const [fromWho, setFromWho] = useState(false);
  const openTurns = () => {
    setFromWho(screen === 'who');
    // Turns left over from before end here, as for a login; an open workout keeps them.
    if (sessionState.partnerModeEnabled && !open) swonal.togglePartnerMode(false);
    // A lifter who is already in goes first; from "Who's lifting?" nobody is in yet.
    setTurns(screen !== 'who' && userId ? [userId] : []);
    go('share');
  };
  const tapTurn = (id: string) => {
    if (open && id === userId) return;
    const next = turns.includes(id) ? turns.filter((t) => t !== id) : [...turns, id];
    setTurns(next);
    if (next[0] && next[0] !== userId) swonal.switchUser(next[0]);
  };
  const turnsReady = turns.length >= 2 && turns[0] === userId;
  const share = (then: () => void) => () => {
    if (on) return;
    swonal.togglePartnerMode(true, turns);
    then();
  };

  // ---- free lift
  const [movement, setMovement] = useState<string | null>(null);
  const [part, setPart] = useState<string | null>(null);
  const [query, setQuery] = useState('');
  const parts = useMemo(() => bodyParts(exercises), [exercises]);
  const found = useMemo(() => pickExercises(exercises, movement, part, query), [exercises, movement, part, query]);

  // ---- arm guides: up while an arm moves or has to, faded out once set, gone with the weight on
  const target = ex && ex.place !== 'off-tonal' ? ex : undefined;
  const armed = known && !!telemetry.arm_positions?.height;
  const motion = useRef(new ArmMotion());
  const [armsMoving, setArmsMoving] = useState(false);
  const armsLive = armed && !on;
  useEffect(() => {
    const left = motion.current.see(telemetry.arm_positions, armsLive, performance.now());
    setArmsMoving(left > 0);
    if (left <= 0 || left === Infinity) return undefined;
    const over = setTimeout(() => setArmsMoving(false), left);
    return () => clearTimeout(over);
  }, [telemetry.arm_positions, armsLive]);
  const guide = !armsLive ? 'hidden-now' : armsMoving || (target && !armsSet(target, telemetry.arm_positions)) ? '' : 'gone';

  const timed = !!step?.targetSeconds;
  // Past zero the rest clock counts up until the next lift. A timed step needs its own button as soon as the rest is up.
  const restOver = useRef(new RestOver());
  const [over, setOver] = useState(-1);
  const restDone = on || reps > 0 || timed || !sessionState.activeSessionId;
  useEffect(() => {
    if (restDone) restOver.current.end();
    const tick = () => setOver(restOver.current.see(rest, performance.now()));
    tick();
    if (rest > 0 || restDone) return;
    const timer = window.setInterval(tick, 500);
    return () => window.clearInterval(timer);
  }, [rest, restDone]);
  const endRest = () => {
    restOver.current.end();
    setOver(-1);
    if (rest > 0) swonal.skipRestTimer();
  };
  const isOver = rest <= 0 && over >= 0;
  const moment = on ? 'lifting' : reps > 0 ? 'set' : rest > 0 || isOver ? 'rest' : 'ready';
  const time = clock(swonal.interval.remaining ?? step?.targetSeconds ?? 0);
  const media = ex?.mediaUrl && swonal.showDemoPip ? ex.mediaUrl : null;
  const clipOpacity = moment === 'ready' ? 1 : on ? (showData ? 0.26 : 0.72) : showData ? 0.2 : 0.4;
  const u = unit === 'KG' ? 'kg' : 'lb';
  const target = turned ?? shown(on ? telemetry.applied_resistance_lb : telemetry.target_weight_lb, on);
  const big = unit === 'KG' ? compact(target) : String(Math.round(target));
  const sweep = known ? Math.max(0, Math.min(1, target / top)) : 0;
  const mode = weightPart(telemetry.profile_mode);
  const steps = unit === 'KG' ? [-2.5, -0.5, 0.5, 2.5] : [-5, -1, 1, 5];
  const bump = moment === 'rest' && swonal.overloadSuggestion?.ready ? swonal.overloadSuggestion.recommendedBumpLb : null;
  const speed = (v: number) => (unit === 'KG' ? `${Math.round(v)} cm/s` : `${(v / 2.54).toFixed(0)} in/s`);
  const far = (v: number) => (unit === 'KG' ? `${Math.round(v)} cm` : `${(v / 2.54).toFixed(0)} in`);
  const graphs = (h: number, beside = false) => (
    <>
      <div style={beside ? { display: 'grid', gridTemplateColumns: '1fr 1fr', gap: 14 } : undefined}>
      <Graph title="Range" peak={`up to ${far(trace.current.peakRange)}`} height={h} paths={trace.current.paths(false, 230, h)} />
      <Graph title="Lifting speed" peak={`up to ${speed(trace.current.peakSpeed)}`} height={h} paths={trace.current.paths(true, 230, h)} />
      </div>
      <div className="look-row" style={{ fontSize: 11.5, gap: 12 }}>
        <span style={{ color: 'var(--left)' }}>━ Left</span>
        <span style={{ color: 'var(--right)' }}>━ Right</span>
      </div>
    </>
  );
  const title = moment === 'rest' ? 'Rest' : ex?.name ?? (justLift ? 'Just Lift' : swonal.missingExerciseId ? 'Exercise not found' : 'Pick an exercise');
  const line = step
    ? `Set ${step.setNumber} of ${step.totalSetsInItem} · ${isTimedOnly(step) ? `${step.targetSeconds} sec` : `${step.targetReps} reps${sidesRepsSuffix(step.targetReps, sidesOf(ex))}`}`
    : ex ? 'Free Lift · tap the name for another' : justLift ? 'Nothing is saved' : 'Tap here to choose';
  const busy = swonal.busy !== null;
  const pickAnother = () => (step ? setMenu('workout') : go('free'));
  const tile = (name: string, note: string, onClick: () => void, disabled = false) => (
    <button key={name} type="button" className="look-tile" onClick={onClick} disabled={disabled}>
      <span className="look-cut" style={{ display: 'block' }}>{name}</span>
      <small className="look-cut">{note}</small>
    </button>
  );
  const item = (label: string, onClick: () => void, note?: string, lit = false) => (
    <button key={label} type="button" className={lit ? 'look-lit' : ''} onClick={() => { setMenu(null); onClick(); }}>
      {label}
      {note && <small>{note}</small>}
    </button>
  );
  const stepsLeft = routineSteps.length - currentStepIdx - 1;
  const logOut = () => {
    loggedIn = false;
    setMenu(null);
    move({ type: 'logOut' });
  };
  const logIn = (id: string) => {
    // Logging in alone ends turns left over from before; an open workout keeps them.
    if (sessionState.partnerModeEnabled && !open) swonal.togglePartnerMode(false);
    if (id !== userId) swonal.switchUser(id);
    loggedIn = true;
    move({ type: 'logIn' });
  };
  const goHomeLoggedIn = (then: () => void) => () => {
    loggedIn = true;
    then();
  };
  const now = new Date();

  return (
    <>
      <div className={`look-bg ${light ? 'look-light' : ''}`} aria-hidden="true" />
      <div className={`look ${light ? 'look-light' : ''}`} style={{ '--look-ink': getContrastTextColor(activeUser?.accentColor ?? '#00F0FF') } as React.CSSProperties}>
        {(screen === 'lift' || screen === 'home') && media && (
          <div className="look-at look-clip" style={{ opacity: screen === 'home' ? 0.6 : clipOpacity, left: screen === 'home' ? 28 : undefined, transform: screen === 'home' ? 'scale(1.26)' : undefined }}>
            {/\.(mp4|webm|mov|m4v)(\?|$)/i.test(media) ? (
              <video key={media} src={media} autoPlay loop muted playsInline />
            ) : (
              <img src={media} alt="" />
            )}
          </div>
        )}

        {/* ---- top bar */}
        {screen !== 'who' && screen !== 'share' && activeUser && (
          <button type="button" className="look-at look-row" style={{ left: 26, top: 22, height: 40, maxWidth: 160, opacity: 1 }} disabled={on} onClick={logOut} title="Someone else">
            <Face user={activeUser} />
            <span className="look-cut" style={{ fontSize: 16, fontWeight: 700 }}>
              {sessionState.partnerModeEnabled && screen === 'lift' ? `${activeUser.name}'s turn` : activeUser.name}
            </span>
          </button>
        )}
        <div className="look-at look-row" style={{ right: 26, top: 22, height: 40 }}>
          {screen === 'lift' && (
            <>
              <button type="button" className="look-pill look-cut" style={{ maxWidth: 130 }} disabled={on} onClick={() => setMenu(menu === 'workout' ? null : 'workout')}>
                {activeTemplateName ?? (justLift ? 'Just Lift' : 'Free Lift')}
              </button>
              <button type="button" className={`look-round ${showData ? 'look-on' : ''}`} aria-pressed={showData} aria-label={showData ? 'Hide data' : 'Show data'} onClick={toggleData}>
                <BarChart3 size={17} />
              </button>
            </>
          )}
          {screen === 'home' && <button type="button" className="look-pill" onClick={logOut}>Log out</button>}
          {(screen === 'free' || screen === 'share') && (
            <button type="button" className="look-pill" onClick={() => go(screen === 'share' && fromWho ? 'who' : open || justLift ? 'lift' : 'home')}>Back</button>
          )}
          <button type="button" className="look-round" aria-label="Settings" disabled={on} onClick={() => setMenu(menu === 'settings' ? null : 'settings')}>
            <SlidersHorizontal size={17} />
          </button>
        </div>

        {/* ---- who's lifting */}
        {screen === 'who' && (
          <>
            <div className="look-at" style={{ left: 0, right: 0, top: 138, textAlign: 'center' }}>
              <div style={{ fontSize: 74, fontWeight: 800, lineHeight: 1.05 }}>{now.toLocaleTimeString([], { hour: 'numeric', minute: '2-digit' }).replace(/\s?[AP]M$/i, '')}</div>
              <div style={{ fontSize: 15, color: 'var(--mute)' }}>{now.toLocaleDateString([], { weekday: 'long', month: 'long', day: 'numeric' })}</div>
            </div>
            <div className="look-at" style={{ left: 30, width: 380, top: 326, textAlign: 'center' }}>
              <h1 style={{ fontSize: 24, fontWeight: 800, marginBottom: 22 }}>Who&apos;s lifting?</h1>
              <div className="look-people">
                {users.map((p) => (
                  <button key={p.id} type="button" className="look-person" onClick={() => logIn(p.id)}><Face user={p} big />{p.name}</button>
                ))}
                <button type="button" className="look-person" onClick={props.onProfiles}>
                  <span className="look-face big" style={{ background: 'var(--over)' }}>+</span>Add
                </button>
              </div>
              {users.length > 1 && !sessionState.activeSessionId && (
                <button type="button" className="look-pill" style={{ marginTop: 20, height: 40, fontSize: 14 }} onClick={openTurns}>Take turns</button>
              )}
              {open && <p style={{ marginTop: 18, fontSize: 13.5, color: 'var(--mute)' }}>{activeUser?.name}&apos;s workout is still open</p>}
            </div>
          </>
        )}

        {/* ---- home */}
        {screen === 'home' && (
          <div className="look-at" style={{ left: 70, width: 300, top: 366, display: 'grid', gap: 8 }}>
            <h1 style={{ fontSize: 21, fontWeight: 800 }}>What are we doing?</h1>
            {open ? (
              <button type="button" className="look-tile look-on" onClick={() => go('lift')}>
                Keep lifting<small className="look-cut">{activeTemplateName ?? 'Free Lift'}</small>
              </button>
            ) : today && (
              <div className="look-card look-on look-row" style={{ justifyContent: 'space-between' }}>
                <div style={{ minWidth: 0, color: 'var(--text-primary)' }}>
                  <div style={{ fontSize: 12.5, fontWeight: 700, color: 'var(--accent-ink)' }}>{today === programDay ? `Today · Week ${day?.week}` : 'Today'}</div>
                  <div className="look-cut" style={{ fontSize: 18, fontWeight: 700 }}>{today.name}</div>
                  <div style={{ fontSize: 12.5, color: 'var(--soft)' }}>{today.blocks.reduce((n, b) => n + b.items.length, 0)} exercises</div>
                </div>
                <button type="button" className="look-pill look-lit" disabled={busy} onClick={() => void start(today)}>Start</button>
              </div>
            )}
            <div className="look-row">
              {tile('Programs', 'Weeks, planned', () => props.onLibrary('programs'))}
              {tile('Routines', 'Your workouts', () => props.onLibrary('routines'))}
            </div>
            <div className="look-row">
              {tile('Free Lift', 'Any exercise', () => go('free'))}
              {tile('Just Lift', 'Nothing is saved', () => { swonal.selectJustLift(); go('lift'); }, open)}
            </div>
          </div>
        )}

        {/* ---- taking turns */}
        {screen === 'share' && (
          <div className="look-at" style={{ left: 30, width: 380, top: 170, textAlign: 'center' }}>
            <h1 style={{ fontSize: 24, fontWeight: 800, marginBottom: 18 }}>Who&apos;s taking turns?</h1>
            <div className="look-people">
              {users.map((p) => {
                const i = turns.indexOf(p.id);
                return (
                  <button key={p.id} type="button" className="look-person" aria-pressed={i >= 0} onClick={() => tapTurn(p.id)}>
                    <Face user={p} big dim={i < 0} badge={i < 0 ? undefined : i + 1} />{p.name}
                  </button>
                );
              })}
            </div>
            <p style={{ margin: '14px 0 8px', fontSize: 13.5, color: 'var(--mute)' }}>
              {turnsReady ? 'What are we doing?' : "Tap two or more, in the order you'll lift"}
            </p>
            {turnsReady && (
              <div style={{ width: 300, margin: '0 auto', display: 'grid', gap: 8 }}>
                {open ? tile('This workout', activeTemplateName ?? 'Free Lift', share(() => go('lift'))) : (
                  <>
                    {today && tile(`${activeUser?.name}'s workout`, `${today.name}, today`, goHomeLoggedIn(share(() => void start(today))), busy)}
                    {tile('A routine', 'Pick from the saved ones', goHomeLoggedIn(share(() => props.onLibrary('routines'))))}
                    {tile('One exercise', 'Free Lift, taking turns', goHomeLoggedIn(share(() => go('free'))))}
                  </>
                )}
              </div>
            )}
          </div>
        )}

        {/* ---- free lift */}
        {screen === 'free' && (
          <>
            <h1 className="look-at" style={{ left: 26, top: 96, fontSize: 26, fontWeight: 800 }}>Free Lift</h1>
            <input
              className="look-at look-pill" style={{ left: 214, top: 93, width: 200, height: 38, color: 'inherit' }}
              value={query} onChange={(e) => setQuery(e.target.value)} placeholder="Search" aria-label="Search exercises"
            />
            <div className="look-at look-scroll" style={{ left: 26, top: 152, width: 108, height: 580 }}>
              {[null, ...MOVEMENTS].map((m) => (
                <button key={m ?? 'all'} type="button" className={`look-choice ${movement === m && !part ? 'look-lit' : ''}`} onClick={() => { setMovement(m); setPart(null); }}>
                  {m ?? 'All'}
                </button>
              ))}
              <div style={{ margin: '10px 10px 4px', fontSize: 11.5, color: 'var(--mute)' }}>Body part</div>
              {parts.map((p) => (
                <button key={p} type="button" className={`look-choice look-cut ${part === p ? 'look-lit' : ''}`} onClick={() => { setPart(part === p ? null : p); setMovement(null); }}>
                  {p.replace('Legs / ', '')}
                </button>
              ))}
            </div>
            <div className="look-at look-scroll" style={{ left: 146, top: 152, width: 268, height: 580 }}>
              {found.map((e) => (
                <button key={e.id} type="button" className="look-move" onClick={() => { if (!on && swonal.selectFreeExercise(e)) go('lift'); }}>
                  <span className="look-cut">{e.name}</span>
                  <span>{e.muscleGroup.replace('Legs / ', '')}</span>
                </button>
              ))}
              {found.length === 0 && <p style={{ color: 'var(--mute)', fontSize: 14 }}>No exercise matches.</p>}
            </div>
          </>
        )}

        {/* ---- lifting: everything above the dial changes, the dial and the bars under it never do */}
        {screen === 'lift' && (
          <>
            {routineSteps.length > 0 && (
              <div className="look-at" style={{ left: 26, top: 70, width: 388, height: 4, borderRadius: 2, background: 'var(--over)' }}>
                <div style={{ width: `${(100 * currentStepIdx) / routineSteps.length}%`, height: '100%', borderRadius: 2, background: 'var(--accent-primary)' }} />
              </div>
            )}
            <button type="button" className="look-at" style={{ left: 26, top: 86, width: 286, textAlign: 'left', opacity: 1 }} disabled={on} onClick={pickAnother}>
              <h1 className="look-cut" style={{ fontSize: title.length > 20 ? 20 : title.length > 15 ? 24 : 29, fontWeight: 800, lineHeight: '34px' }}>{title}</h1>
              <span className="look-cut" style={{ display: 'block', fontSize: 14.5, color: 'var(--soft)' }}>{moment === 'rest' && ex ? `Next: ${ex.name}` : line}</span>
              {step?.note && moment === 'ready' && <span className="look-cut" style={{ display: 'block', fontSize: 13, color: 'var(--mute)' }}>{step.note}</span>}
            </button>
            {!justLift && (
              <div className="look-at look-row" style={{ right: 26, top: 84 }}>
                <button type="button" className="look-round" style={{ width: 42, height: 42 }} aria-label="Back one" disabled={on || busy} onClick={() => stepRoutineSafe(-1)}><ChevronLeft size={21} /></button>
                <button type="button" className="look-round" style={{ width: 42, height: 42 }} aria-label="Next one" disabled={on || busy} onClick={() => stepRoutineSafe(1)}><ChevronRight size={21} /></button>
              </div>
            )}

            {on && (
              <>
                <button type="button" className="look-at" style={{ left: 26, top: 146, textAlign: 'left', cursor: timed ? 'pointer' : 'default' }} onClick={timed ? swonal.interval.toggle : undefined}>
                  <span style={{ display: 'block', fontSize: timed ? 50 : 112, fontWeight: 800, lineHeight: 1, fontVariantNumeric: 'tabular-nums' }}>{timed ? time : reps}</span>
                  <span style={{ fontSize: 15, color: 'var(--soft)' }}>{timed ? 'left' : step ? `of ${step.targetReps} reps` : reps === 1 ? 'rep' : 'reps'}</span>
                </button>
                {showData && <div className="look-at" style={{ left: 176, top: 146, width: 238 }}>{graphs(42)}</div>}
                {swonal.vbtMetrics.fatigueAlert && !telemetry.profile_mode.includes('spotter') && (
                  <button type="button" className="look-at look-pill" style={{ left: 26, top: 294, height: 28, fontSize: 12.5, color: 'var(--amber)' }} onClick={() => swonal.tapModePill('spotter')}>
                    Slowing down: add spotter
                  </button>
                )}
              </>
            )}

            {(moment === 'rest' || moment === 'set') && (
              <>
                <button type="button" className="look-at" style={{ left: 26, top: 142, fontSize: 54, fontWeight: 800, lineHeight: '58px', fontVariantNumeric: 'tabular-nums', opacity: moment === 'rest' && !isOver && swonal.pausedRest ? 0.5 : 1, color: isOver ? 'var(--amber)' : undefined }}
                  onClick={moment === 'rest' && !isOver ? swonal.toggleRestPause : undefined} aria-label={isOver ? `${clock(over)} over the planned rest` : moment === 'rest' ? `${clock(rest)} of rest left. Tap to pause or go on` : undefined}>
                  {isOver ? `+${clock(over)}` : moment === 'rest' ? clock(rest) : `${reps} ${reps === 1 ? 'rep' : 'reps'}`}
                </button>
                <div className="look-at look-row" style={{ right: 26, top: 156 }}>
                  {moment === 'rest' ? (
                    <button type="button" className="look-pill look-lit" onClick={endRest}>{isOver ? 'Done' : 'Skip rest'}</button>
                  ) : justLift ? (
                    <button type="button" className="look-pill look-lit" onClick={swonal.resetReps}>Start over</button>
                  ) : (
                    <button type="button" className="look-pill look-lit" disabled={!ex || busy} onClick={() => void swonal.completeSet()}>Log set</button>
                  )}
                </div>
                {(moment === 'set' || lastSet.current) && (
                  <div className="look-at look-card" style={{ left: 26, top: 206, width: 388 }}>
                    <div className="look-row" style={{ justifyContent: 'space-between', fontSize: 14, fontWeight: 700 }}>
                      <span>{moment === 'set' || !lastSet.current ? 'This set' : `That set: ${lastSet.current.reps} × ${compact(shownWeight(lastSet.current.lb, unit, lastSet.current.bar))} ${u}`}</span>
                      {moment === 'rest' && swonal.lastPrBanner && <span style={{ color: 'var(--set)' }}>New best</span>}
                    </div>
                    {showData && trace.current.points.length > 1 && <div style={{ marginTop: 4 }}>{graphs(40, true)}</div>}
                  </div>
                )}
              </>
            )}
            {timed && !on && moment !== 'rest' && (
              <button type="button" className="look-at look-pill" style={{ left: 26, top: 292, height: 34 }} onClick={swonal.interval.toggle}>{time} · start or pause</button>
            )}

            {armed && (['left', 'right'] as const).map((side) => <ArmGuide key={side} ex={target} arms={telemetry.arm_positions} side={side} phase={guide} />)}

            <svg
              className="look-at look-dial" style={{ left: 220 - MID, top: 444 - MID }} width={DIAL} height={DIAL} viewBox={`0 0 ${DIAL} ${DIAL}`}
              role="button" tabIndex={0} aria-pressed={on}
              aria-label={`${big} ${u} ${bar ? 'total' : 'per arm'}. ${!known ? 'No word from the motor. Tap for weight off' : on ? 'Weight on. Tap to turn off' : 'Weight off. Tap the centre to turn on, turn the ring to change it'}`}
              onPointerDown={onDown} onPointerMove={onMove} onPointerUp={onUp} onPointerCancel={cancel}
              onKeyDown={(e) => {
                if (e.key !== 'Enter' && e.key !== ' ') return;
                e.preventDefault();
                if (e.repeat) return;
                if (on || !known) turnOff();
                else if (performance.now() - offAt.current > 700) turnOn();
              }}
            >
              <defs>
                <radialGradient id="look-disk" cx=".5" cy=".25" r=".8">
                  <stop offset="0" stopColor={on && known ? 'var(--lit-in)' : light ? '#fff' : '#2b3448'} />
                  <stop offset="1" stopColor={on && known ? 'var(--lit-out)' : light ? '#dde3ec' : '#151c2c'} />
                </radialGradient>
              </defs>
              <circle cx={MID} cy={MID} r="108" fill="none" stroke="var(--over)" strokeWidth="14" />
              <circle cx={MID} cy={MID} r="108" fill="none" stroke={on ? 'var(--accent-primary)' : 'var(--dot)'}
                strokeWidth="14" strokeLinecap="round" pathLength="100" strokeDasharray={`${sweep * 100} 100`} transform={`rotate(-90 ${MID} ${MID})`} />
              {on && known && <circle cx={MID} cy={MID} r="88" fill="none" stroke="var(--accent-primary)" strokeOpacity=".25" strokeWidth="16" />}
              <circle cx={MID} cy={MID} r="78" fill="url(#look-disk)" stroke={known ? 'var(--dot)' : 'var(--amber)'} strokeWidth={known ? 1.5 : 3} />
              <g textAnchor="middle" fill={on && known ? 'var(--look-ink)' : 'var(--text-primary)'}>
                <text x={MID} y={MID + 12} fontSize={big.length > 3 ? 48 : 64} fontWeight="800" letterSpacing="-1.5">{known ? big : '--'}</text>
                <text x={MID} y={MID + 30} fontSize={known ? 12.5 : 10.5} opacity=".8">{known ? `${u} ${bar ? 'total' : 'per arm'}` : 'No word from the motor'}</text>
                <text x={MID} y={MID + 51} fontSize="13.5" fontWeight="700" opacity={on || !known ? 1 : 0.75}>{!known ? 'Tap: weight off' : on ? 'Tap to turn off' : 'Tap to turn on'}</text>
              </g>
              {!on && known && (
                <g transform={`rotate(${sweep * 360} ${MID} ${MID})`}>
                  <circle cx={MID} cy={MID - 108} r="17" fill="var(--floor)" />
                  <circle cx={MID} cy={MID - 108} r="13" fill={light ? 'var(--accent-ink)' : 'var(--text-primary)'} />
                </g>
              )}
              {on && evenArms && (
                <g>
                  <path d={`M${MID + 127 * Math.cos((-122 * Math.PI) / 180)} ${MID + 127 * Math.sin((-122 * Math.PI) / 180)}A127 127 0 0 1 ${MID + 127 * Math.cos((-58 * Math.PI) / 180)} ${MID + 127 * Math.sin((-58 * Math.PI) / 180)}`}
                    fill="none" stroke="var(--line)" strokeWidth="7" strokeLinecap="round" />
                  <circle ref={balanceDot} cx={MID} cy={MID - 127} r="6.5" fill="var(--text-primary)" stroke="var(--floor)" strokeWidth="3" />
                </g>
              )}
            </svg>

            <div className="look-at look-row" style={{ left: 0, right: 0, top: 574, height: 37, justifyContent: 'center' }}>
              {steps.slice(0, 2).map((d) => (
                <button key={d} type="button" className="look-pill" onClick={() => swonal.setWeight(stepPerArm(telemetry.target_weight_lb, d, unit, bar))}>{d}</button>
              ))}
              <button type="button" className="look-pill" disabled={on} onClick={props.onKeypad}>Type</button>
              {steps.slice(2).map((d, i) => (
                <button key={d} type="button" className={`look-pill ${i === 1 && bump ? 'look-on' : ''}`}
                  onClick={() => swonal.setWeight(i === 1 && bump ? telemetry.target_weight_lb + bump : stepPerArm(telemetry.target_weight_lb, d, unit, bar))}>
                  +{i === 1 && bump ? `${compact(shown(bump))} ready` : d}
                </button>
              ))}
            </div>
            <div className="look-at look-bar" style={{ top: 622, height: 36 }}>
              <span>Mode</span>
              <div className="look-segs">
                {WEIGHT_MODES.map((m) => {
                  const lit = isPillLit(telemetry.profile_mode, m);
                  const pct = lit && modeSupportsModifier(mode as never);
                  const nudge = (d: number) => {
                    const next = liveModifierPctStep(telemetry.profile_mode, telemetry.modifier_pct, d);
                    if (next !== null) swonal.setWeight(telemetry.target_weight_lb, telemetry.profile_mode, next);
                  };
                  return pct ? (
                    <div key={m} className="look-lit">
                      <button type="button" aria-label={`Less ${MODE_NAMES[m]}`} style={{ padding: '8px 7px' }} onClick={() => nudge(-5)}>−</button>
                      {MODE_NAMES[m]} {telemetry.modifier_pct}%
                      <button type="button" aria-label={`More ${MODE_NAMES[m]}`} style={{ padding: '8px 7px' }} onClick={() => nudge(5)}>+</button>
                    </div>
                  ) : (
                    <button key={m} type="button" aria-pressed={lit} className={lit ? 'look-lit' : ''} onClick={() => swonal.tapModePill(m)}>{MODE_NAMES[m]}</button>
                  );
                })}
              </div>
            </div>
            <div className="look-at look-bar" style={{ top: 664, height: 34 }}>
              <span>Add</span>
              <div className="look-adds">
                {ASSISTS.map((m) => {
                  const lit = isPillLit(telemetry.profile_mode, m);
                  return <button key={m} type="button" aria-pressed={lit} className={lit ? 'look-on' : ''} onClick={() => swonal.tapModePill(m)}>{MODE_NAMES[m]}</button>;
                })}
              </div>
            </div>
            <div className="look-at look-bar" style={{ top: 706, height: 36 }}>
              <span>Attach</span>
              <div className="look-segs" style={{ opacity: on ? 0.35 : 1 }}>
                {ATTACHMENT_BUTTONS.map((a) => (
                  <button key={a} type="button" style={{ opacity: 1 }} disabled={on} aria-pressed={telemetry.accessory === a} className={telemetry.accessory === a ? 'look-amber' : ''} onClick={() => swonal.setAccessory(a)}>
                    {accessoryLabel(a, { short: true }).toLowerCase().replace(/^./, (c) => c.toUpperCase())}
                  </button>
                ))}
              </div>
            </div>
          </>
        )}

        {/* ---- a motor change owed or refused, or a start that failed: above the dial, never over it */}
        <div className={swonal.motorNotice ? 'look-at look-row look-notice' : ''}>
          <span role="status" aria-live="polite" style={{ flex: 1 }}>{swonal.motorNotice}</span>
          {swonal.motorNoticeDismissable && (
            <button type="button" className="look-round" aria-label="Dismiss load notice" onClick={swonal.dismissUnconfirmedLoad}><X size={15} /></button>
          )}
        </div>

        {/* ---- weight off from any other screen, until the motor says it is off */}
        {screen !== 'lift' && unsure && !known && (
          <button type="button" className="look-at look-pill look-off" style={{ left: 57, width: 326, top: 703, height: 40, background: 'var(--adjust)', color: '#1a1204' }} onClick={turnOff}>
            Weight off
          </button>
        )}

        {/* ---- bottom strip */}
        <div className="look-at look-row" style={{ left: 28, width: 384, top: 751, height: 32, justifyContent: 'space-between', fontSize: 12.5, color: 'var(--soft)' }}>
          <span className="look-row" style={{ gap: 5, width: 60 }}>
            {swonal.heartRate && <><Heart size={14} style={{ color: ['#94a3b8', '#60a5fa', '#34d399', '#fbbf24', '#f87171'][Math.max(0, Math.min(4, swonal.heartRate.zone - 1))] }} />{swonal.heartRate.bpm}</>}
          </span>
          <button type="button" className="look-row look-cut" style={{ gap: 6, height: 32, maxWidth: 230 }} onClick={props.onMusic}>
            <Music size={14} style={{ flex: 'none' }} />
            <span className="look-cut">{swonal.musicState.trackName || 'Music'}</span>
          </button>
          <button type="button" className="look-round" style={{ width: 32, height: 32, color: props.listening ? 'var(--set)' : undefined }} aria-pressed={props.listening} aria-label="Voice coach" onClick={props.onVoice}>
            <Mic size={15} />
          </button>
        </div>

        {menu && (
          <>
            <div className="look-at look-scrim" onClick={() => setMenu(null)} />
            <div className="look-at look-menu" style={{ right: 26, width: 224 }}>
              {menu === 'settings' && (
                <>
                  {screen !== 'who' && item('History and awards', () => window.location.assign('/history'))}
                  {screen !== 'who' && users.length > 1 && (sessionState.partnerModeEnabled
                    ? item('Stop taking turns', () => swonal.togglePartnerMode(false))
                    : item('Take turns', openTurns))}
                  {item('Friends', props.onFriends)}
                  {item('Phone', props.onPhone)}
                  {item('Colors and lifters', props.onProfiles)}
                  {item('Classic screen', props.onClassic)}
                  {item('All settings', () => window.location.assign('/settings'))}
                  {item(known ? 'Machine connected' : 'Machine not connected', props.onHardware)}
                </>
              )}
              {menu === 'workout' && (
                <>
                  {!step && item(justLift ? 'Pick an exercise' : 'Another exercise', () => go('free'))}
                  {!justLift && ex && item('Log a set by hand', () => void swonal.completeSet())}
                  {item('Another workout', () => props.onLibrary('routines'))}
                  {ex && item(swonal.showDemoPip ? 'Hide the form clip' : 'Show the form clip', () => swonal.setShowDemoPip(!swonal.showDemoPip))}
                  {item('Step away', () => go('home'), open ? 'It stays open' : undefined)}
                  {open && <button type="button" onClick={() => (stepsLeft > 0 ? setMenu('end') : (setMenu(null), void swonal.finishActiveWorkout()))}>End workout</button>}
                </>
              )}
              {menu === 'end' && (
                <>
                  <p style={{ padding: '6px 10px', fontSize: 14.5, fontWeight: 700 }}>End early? {stepsLeft} {stepsLeft === 1 ? 'set' : 'sets'} left.</p>
                  {item('End and save', () => void swonal.finishActiveWorkout(), undefined, true)}
                  {item('Keep lifting', () => undefined)}
                </>
              )}
            </div>
          </>
        )}
      </div>
    </>
  );

  function stepRoutineSafe(delta: number) {
    if (!on) void swonal.stepRoutine(delta);
  }
};
