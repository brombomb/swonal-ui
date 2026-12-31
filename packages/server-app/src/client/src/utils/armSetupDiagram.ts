import type { Exercise } from '../types';
import { acceptedPositions, armsMatchExercise, formatArmTarget } from './armPositions';

export type ArmPositionsInput = {
  height?: { left?: number; right?: number };
  rotation?: { left?: number; right?: number };
  angle?: { left?: number; right?: number };
};

export const RAIL_TOP_V1 = 9;
const ANGLE_DEGREES = [0, 36, 56, 82, 109, 135];
const ROTATION_DEGREES = [0, 0, 30, 50, 70, 90, 110];

export function heightFraction(height: number, railTop = RAIL_TOP_V1): number {
  const top = Math.max(2, railTop);
  return Math.max(0, Math.min(1, (height - 1) / (top - 1)));
}

export function angleDegrees(angle: number): number {
  const idx = Math.max(0, Math.min(ANGLE_DEGREES.length - 1, Math.round(angle)));
  return ANGLE_DEGREES[idx];
}

export function rotationDegrees(rotation: number): number {
  const idx = Math.max(1, Math.min(ROTATION_DEGREES.length - 1, Math.round(rotation)));
  return ROTATION_DEGREES[idx];
}

export function fanCanvasAngle(swingDeg: number, isLeft: boolean): number {
  return isLeft ? 180 - swingDeg : swingDeg;
}

/**
 * Whether redundant `H# R# A#` numeric text labels should be shown.
 * Hidden whenever the visual arm-position diagram is shown; kept only as a text fallback when no diagram is rendered.
 */
export function shouldShowArmNumericLabels(diagramShown: boolean): boolean {
  return !diagramShown;
}

/**
 * Header text for the arm-setup card. Omits `H# R# A#` numeric codes when [diagramShown] is true.
 */
export function armDiagramHeaderText(
  aligned: boolean,
  targetText: string | null,
  diagramShown = true
): string {
  if (!targetText) return 'NO MOVEMENT SELECTED';
  if (!shouldShowArmNumericLabels(diagramShown)) {
    return aligned ? 'ARMS SET' : 'ADJUST ARMS';
  }
  return aligned ? `ARMS SET  ${targetText}` : `TARGET  ${targetText}`;
}

export type ArmPartStatus = 'in_set' | 'adjust' | 'neutral';

export interface WebArmDiagramSide {
  height: number;
  rotation: number;
  angle: number;
  heightFraction: number;
  rotationDeg: number;
  angleDeg: number;
  heightStatus: ArmPartStatus;
  rotationStatus: ArmPartStatus;
  angleStatus: ArmPartStatus;
  matched: boolean;
}

export interface WebArmDiagramModel {
  railTop: number;
  aligned: boolean;
  targetText: string;
  targetHeightFractions: number[];
  recommendedHeightFraction: number;
  targetRotationDegs: number[];
  recommendedAngleDeg: number;
  left: WebArmDiagramSide;
  right: WebArmDiagramSide;
}

export function buildWebArmDiagram(
  exercise: Exercise,
  arms: ArmPositionsInput | null | undefined
): WebArmDiagramModel {
  const okH = acceptedPositions(exercise.allowedHeights, exercise.recommendedHeight);
  const okR = acceptedPositions(exercise.allowedRotations, exercise.recommendedRotation);
  const okA = acceptedPositions(exercise.allowedAngles, exercise.recommendedAngle);

  const lH = Math.round(arms?.height?.left ?? 0);
  const rH = Math.round(arms?.height?.right ?? 0);
  const lR = Math.round(arms?.rotation?.left ?? 0);
  const rR = Math.round(arms?.rotation?.right ?? 0);
  const lA = Math.round(arms?.angle?.left ?? 0);
  const rA = Math.round(arms?.angle?.right ?? 0);

  const railTop = Math.max(RAIL_TOP_V1, lH, rH, ...okH);

  const makeSide = (h: number, r: number, a: number): WebArmDiagramSide => {
    const heightStatus: ArmPartStatus = h > 0 && okH.includes(h) ? 'in_set' : 'adjust';
    const rotationStatus: ArmPartStatus = r > 0 && okR.includes(r) ? 'in_set' : 'adjust';
    const angleStatus: ArmPartStatus = okA.includes(a) ? 'in_set' : 'adjust';
    return {
      height: h,
      rotation: r,
      angle: a,
      heightFraction: heightFraction(h > 0 ? h : 1, railTop),
      rotationDeg: rotationDegrees(r > 0 ? r : 1),
      angleDeg: angleDegrees(a),
      heightStatus,
      rotationStatus,
      angleStatus,
      matched: heightStatus === 'in_set' && rotationStatus === 'in_set' && angleStatus === 'in_set',
    };
  };

  return {
    railTop,
    aligned: armsMatchExercise(exercise, arms ?? undefined),
    targetText: formatArmTarget(exercise),
    targetHeightFractions: okH.map((h) => heightFraction(h, railTop)),
    recommendedHeightFraction: heightFraction(exercise.recommendedHeight, railTop),
    targetRotationDegs: okR.map((r) => rotationDegrees(r)),
    recommendedAngleDeg: angleDegrees(exercise.recommendedAngle),
    left: makeSide(lH, lR, lA),
    right: makeSide(rH, rR, rA),
  };
}
