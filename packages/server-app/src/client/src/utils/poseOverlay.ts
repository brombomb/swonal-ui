export interface ImageLandmark {
  x: number;
  y: number;
  visibility: number;
}

const legChains = [
  { shoulder: 11, hip: 23, knee: 25, ankle: 27 },
  { shoulder: 12, hip: 24, knee: 26, ankle: 28 },
] as const;
export type LegChain = typeof legChains[number];

export function tracksLegs(exercise: { name: string; muscleGroup: string } | null | undefined): boolean {
  if (!exercise) return false;
  return /^legs\b/i.test(exercise.muscleGroup) || /\b(?:squats?|dead[\s-]*lifts?)\b/i.test(exercise.name);
}

export function visibleLeg(points: readonly (ImageLandmark | null)[], previous: LegChain | null): LegChain | null {
  const confidence = ({ hip, knee, ankle }: LegChain) =>
    Math.min(points[hip]?.visibility ?? 0, points[knee]?.visibility ?? 0, points[ankle]?.visibility ?? 0);
  const [left, right] = legChains;
  const best = confidence(left) >= confidence(right) ? left : right;
  const score = confidence(best);
  if (score === 0) return null;
  // Keep the same side while both legs are visible at nearly the same confidence.
  const priorScore = previous ? confidence(previous) : 0;
  return previous && priorScore > 0 && priorScore + 0.12 >= score ? previous : best;
}

export function landmarkInFrame(point: ImageLandmark | undefined, minVisibility = 0.65): point is ImageLandmark {
  return !!point && point.visibility >= minVisibility
    && point.x >= 0 && point.x <= 1 && point.y >= 0 && point.y <= 1;
}

export class PoseOverlay {
  private points: (ImageLandmark | null)[] = [];
  private time = -Infinity;

  update(landmarks: readonly ImageLandmark[], time: number) {
    const elapsed = time - this.time;
    const previous = elapsed <= 150 ? this.points : [];
    const stillBlend = 1 - Math.exp(-elapsed / 45);

    this.points = landmarks.map((point, index) => {
      const last = previous[index];
      // Keep a point through small confidence fluctuations, but drop it as soon as it is occluded.
      if (!landmarkInFrame(point, last ? 0.65 : 0.72)) return null;
      if (!last) return point;

      const travel = Math.hypot(point.x - last.x, point.y - last.y);
      const blend = Math.max(stillBlend, Math.min(1, travel / 0.018));
      return {
        x: last.x + (point.x - last.x) * blend,
        y: last.y + (point.y - last.y) * blend,
        visibility: point.visibility,
      };
    });
    this.time = time;
    return this.points;
  }

  clear() {
    this.points = [];
    this.time = -Infinity;
  }
}
