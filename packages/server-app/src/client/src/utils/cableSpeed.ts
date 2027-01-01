import type { CableTelemetry, TelemetryFrame } from '../types';
import type { WeightUnit } from './units';

export const CM_PER_INCH = 2.54;

/**
 * An older daemon sends no `speed_in_s`. Its `velocity` is a stand-in of about half the cable's speed, in tenths of an
 * inch, so this is an estimate (on recorded V1 sets a little low at the peaks).
 */
const IN_S_PER_OLD_VELOCITY = 0.2;
/** A cable slower than this (in/s) isn't part of the lift. */
const MOVING_IN_S = 0.5;

/** How fast one cable moves, out or in, in inches per second. */
export function cableSpeedInS(cable: Partial<Pick<CableTelemetry, 'velocity' | 'speed_in_s'>>): number {
  const speed = cable.speed_in_s;
  // Relayed from another device unchecked, so not surely a number
  if (typeof speed === 'number' && Number.isFinite(speed) && speed >= 0) return speed;
  const velocity = Number(cable.velocity ?? 0);
  return Number.isFinite(velocity) ? Math.abs(velocity) * IN_S_PER_OLD_VELOCITY : 0;
}

/** The lift's speed: both cables' average while both move, else that of the one that does. */
export function liftSpeedInS(frame: Pick<TelemetryFrame, 'left_cable' | 'right_cable'>): number {
  const left = cableSpeedInS(frame.left_cable);
  const right = cableSpeedInS(frame.right_cable);
  return left > MOVING_IN_S && right > MOVING_IN_S ? (left + right) / 2 : Math.max(left, right);
}

/** in/s with pounds, cm/s with kilograms. */
export function formatSpeed(inS: number, unit: WeightUnit): { value: string; unitLabel: string } {
  return unit === 'KG'
    ? { value: (inS * CM_PER_INCH).toFixed(1), unitLabel: 'cm/s' }
    : { value: inS.toFixed(1), unitLabel: 'in/s' };
}

/** The same as one text. */
export function speedText(inS: number, unit: WeightUnit): string {
  const { value, unitLabel } = formatSpeed(inS, unit);
  return `${value} ${unitLabel}`;
}
