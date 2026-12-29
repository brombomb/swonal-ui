import type { Exercise } from '../types';
import { sidesOf } from './sidesLabel';

/** Positions that count as aligned: the allowed set, or just the recommended value when it is empty. */
export function acceptedPositions(allowed: number[] | undefined, recommended: number): number[] {
  return allowed && allowed.length > 0 ? allowed : [recommended];
}

/**
 * Accepted rotations that latch (2–6), as on the kiosk: 1 is storage, where the arm is loose. A 1 is dropped, or
 * becomes 2 (the nearest that latches) when it is all there is.
 */
export function acceptedRotations(ex: Pick<Exercise, 'allowedRotations' | 'recommendedRotation'>): number[] {
  const latching = acceptedPositions(ex.allowedRotations, ex.recommendedRotation).filter((r) => r >= 2 && r <= 6);
  return latching.length > 0 ? latching : [Math.min(6, Math.max(2, ex.recommendedRotation))];
}

/** One accepted rotation to put an arm at: the recommended one, or the first accepted when that is storage. */
export function rotationTarget(ex: Pick<Exercise, 'allowedRotations' | 'recommendedRotation'>): number {
  const accepted = acceptedRotations(ex);
  return accepted.includes(ex.recommendedRotation) ? ex.recommendedRotation : accepted[0];
}

type SidePair = { left?: number; right?: number } | undefined;
type ArmPositions = {
  height?: SidePair;
  rotation?: { left?: number; right?: number; left_unlocked?: boolean; right_unlocked?: boolean };
  angle?: SidePair;
};

/**
 * Live arms vs. an exercise's accepted positions. Two-arm and alternating exercises need both arms
 * in place; one-side exercises need only the working arm, either side.
 */
export function armsMatchExercise(
  ex: Exercise,
  arms: { height?: SidePair; rotation?: SidePair; angle?: SidePair } | undefined,
): boolean {
  const okH = acceptedPositions(ex.allowedHeights, ex.recommendedHeight);
  const okR = acceptedRotations(ex);
  const okA = acceptedPositions(ex.allowedAngles, ex.recommendedAngle);
  const sideOk = (side: 'left' | 'right') =>
    okH.includes(Math.round(arms?.height?.[side] ?? -1)) &&
    okR.includes(Math.round(arms?.rotation?.[side] ?? -1)) &&
    okA.includes(Math.round(arms?.angle?.[side] ?? -1));
  const oneArm = ex.unilateral && sidesOf(ex) !== 'alternating';
  return oneArm ? sideOk('left') || sideOk('right') : sideOk('left') && sideOk('right');
}

/** Whether the arms that have to move are in place and locked there: an unlocked arm still needs its guide. */
export function armsSet(ex: Exercise, arms: ArmPositions | undefined): boolean {
  const locked = (pair: SidePair): SidePair => ({
    left: arms?.rotation?.left_unlocked ? undefined : pair?.left,
    right: arms?.rotation?.right_unlocked ? undefined : pair?.right,
  });
  return armsMatchExercise(ex, { height: locked(arms?.height), rotation: locked(arms?.rotation), angle: locked(arms?.angle) });
}

/**
 * Whether an arm is being moved: a setting changed in the last [ARM_MOVE_HOLD_MS], or an arm is unlocked. Same rule as
 * the kiosk's `ArmMotion`.
 */
export const ARM_MOVE_HOLD_MS = 2500;
export class ArmMotion {
  private last: string | null = null;
  private until = 0;

  /** [live]: the readings are current and the weight is off. Returns how long the arms still count as moving, in ms. */
  see(arms: ArmPositions | undefined, live: boolean, now: number): number {
    if (!live || !arms) {
      this.last = null;
      this.until = 0;
      return 0;
    }
    const { height, rotation, angle } = arms;
    const next = [
      height?.left, height?.right, rotation?.left, rotation?.right, angle?.left, angle?.right,
      !!rotation?.left_unlocked, !!rotation?.right_unlocked,
    ].join();
    if (this.last !== null && this.last !== next) this.until = now + ARM_MOVE_HOLD_MS;
    this.last = next;
    // A stored arm (rotation 1) never locks: it would count as moving for as long as it is put away.
    const loose = (rotation?.left_unlocked && rotation.left !== 1) || (rotation?.right_unlocked && rotation.right !== 1);
    return loose ? Infinity : Math.max(0, this.until - now);
  }
}

/** Compact set label: [4, 5] -> "4–5", [4, 6] -> "4,6", [3, 4, 5, 7] -> "3–5,7". */
export function formatPositionSet(allowed: number[] | undefined, recommended: number): string {
  const values = Array.from(new Set(acceptedPositions(allowed, recommended))).sort((a, b) => a - b);
  const parts: string[] = [];
  for (let i = 0; i < values.length; i++) {
    let j = i;
    while (j + 1 < values.length && values[j + 1] === values[j] + 1) j++;
    parts.push(j > i ? `${values[i]}–${values[j]}` : `${values[i]}`);
    i = j;
  }
  return parts.join(',');
}

/** e.g. "H3–4 R4–5 A1" */
export function formatArmTarget(ex: Exercise): string {
  return [
    `H${formatPositionSet(ex.allowedHeights, ex.recommendedHeight)}`,
    `R${formatPositionSet(acceptedRotations(ex), ex.recommendedRotation)}`,
    `A${formatPositionSet(ex.allowedAngles, ex.recommendedAngle)}`,
  ].join(' ');
}

/** Parses admin text input like "4,5" or "4 5" into ints; returns null when a token isn't an integer. */
export function parsePositionSetInput(text: string): number[] | null {
  const tokens = text.split(/[\s,]+/).filter((t) => t.length > 0);
  const values = tokens.map(Number);
  return values.every((v) => Number.isInteger(v)) ? values : null;
}

/** A non-empty set always includes its recommended value; an empty set stays empty. */
export function withRecommended(values: number[], recommended: number): number[] {
  return values.length > 0 ? Array.from(new Set([...values, recommended])).sort((a, b) => a - b) : [];
}
