export const JOINTS = [
  { label: 'Shoulder movement', points: [13, 11, 23] },
  { label: 'Shoulder movement', points: [14, 12, 24] },
  { label: 'Elbow movement', points: [11, 13, 15] },
  { label: 'Elbow movement', points: [12, 14, 16] },
  { label: 'Hip movement', points: [11, 23, 25] },
  { label: 'Hip movement', points: [12, 24, 26] },
  { label: 'Knee movement', points: [23, 25, 27] },
  { label: 'Knee movement', points: [24, 26, 28] },
  { label: 'Ankle movement', points: [25, 27, 31] },
  { label: 'Ankle movement', points: [26, 28, 32] },
] as const;

interface Point { x: number; y: number; z: number }

export function jointAngle(first: Point, center: Point, last: Point): number {
  const ax = first.x - center.x;
  const ay = first.y - center.y;
  const az = first.z - center.z;
  const bx = last.x - center.x;
  const by = last.y - center.y;
  const bz = last.z - center.z;
  const length = Math.hypot(ax, ay, az) * Math.hypot(bx, by, bz);
  if (length < 1e-8) return NaN;
  const cosine = (ax * bx + ay * by + az * bz) / length;
  return Math.acos(Math.max(-1, Math.min(1, cosine))) * 180 / Math.PI;
}

interface SampleRange { min: number; max: number; samples: number }
interface Comparison {
  joint: typeof JOINTS[number]['label'];
  change: 'Similar to previous rep' | 'More than previous rep' | 'Less than previous rep';
}
export interface RepFeedback { seconds?: number; comparison?: Comparison }

export class RepMotionTracker {
  private previousRanges: (number | null)[] = [];
  private lastRepAt?: number;
  private samples: (SampleRange | undefined)[] = [];
  private frameCount = 0;
  private lastFrameAt?: number;
  private gapInRep = false;

  constructor(private startsAtBoundary = false) {}

  markVideoGap() {
    this.gapInRep = true;
  }

  sample(angles: readonly (number | null)[], time: number) {
    if (this.lastFrameAt !== undefined && time - this.lastFrameAt > 350) this.gapInRep = true;
    this.lastFrameAt = time;
    this.frameCount += 1;
    angles.forEach((angle, index) => {
      if (angle === null || !Number.isFinite(angle)) return;
      const range = this.samples[index];
      if (range) {
        range.min = Math.min(range.min, angle);
        range.max = Math.max(range.max, angle);
        range.samples += 1;
      } else {
        this.samples[index] = { min: angle, max: angle, samples: 1 };
      }
    });
  }

  finish(time: number, skipped = false): RepFeedback {
    const seconds = skipped || this.lastRepAt === undefined ? undefined : (time - this.lastRepAt) / 1000;
    const validRep = this.startsAtBoundary && !skipped && !this.gapInRep && this.lastFrameAt !== undefined && time - this.lastFrameAt < 350;
    const ranges = JOINTS.map((_, index) => {
      const range = this.samples[index];
      return validRep && range && range.samples >= Math.max(6, this.frameCount * 0.85)
        ? range.max - range.min : null;
    });
    let comparison: Comparison | undefined;
    let largestMovement = 19;
    for (const [index, range] of ranges.entries()) {
      const previous = this.previousRanges[index];
      if (range === null || previous == null || Math.min(previous, range) <= largestMovement) continue;
      largestMovement = Math.min(previous, range);
      const difference = range - previous;
      const threshold = Math.max(12, previous * 0.15);
      comparison = {
        joint: JOINTS[index].label,
        change: difference > threshold ? 'More than previous rep'
          : difference < -threshold ? 'Less than previous rep' : 'Similar to previous rep',
      };
    }

    this.lastRepAt = time;
    this.previousRanges = ranges;
    this.samples = [];
    this.frameCount = 0;
    this.startsAtBoundary = true;
    this.gapInRep = false;
    return { seconds, comparison };
  }
}
