/**
 * Decides when a commanded target weight has settled and been confirmed loaded by motor telemetry
 * so the web client plays `soundEngine.playWeightReady()` once.
 *
 * Mirrors `packages/android-kiosk/app/src/main/java/com/swonal/kiosk/model/WeightReadyCuePolicy.kt`.
 * Allocation-free on the 30 Hz telemetry hot path: holds only primitive state.
 */
export const WEIGHT_READY_TOLERANCE_LB = 0.25;
export const WEIGHT_READY_SETTLE_MS = 250;

export class WeightReadyCueTracker {
  private pendingTargetLb: number = Number.NaN;
  private commandedAtMs = 0;

  constructor(
    private readonly settleMs: number = WEIGHT_READY_SETTLE_MS,
    private readonly toleranceLb: number = WEIGHT_READY_TOLERANCE_LB
  ) {}

  get hasPending(): boolean {
    return !Number.isNaN(this.pendingTargetLb);
  }

  /** Records a newly commanded target weight sent to the motor board at `nowMs`. */
  onWeightCommanded(targetWeightLb: number, nowMs: number): void {
    if (!Number.isFinite(targetWeightLb)) return;
    this.pendingTargetLb = targetWeightLb;
    this.commandedAtMs = nowMs;
  }

  /** Clears any pending confirmation (e.g. on refusal, disconnect, or engagement). */
  clear(): void {
    this.pendingTargetLb = Number.NaN;
    this.commandedAtMs = 0;
  }

  /**
   * Evaluates a live telemetry frame at `nowMs`.
   *
   * Returns `true` at most once per settled commanded load, when:
   * - a weight load was commanded (`onWeightCommanded`),
   * - weight is disengaged (`weightEnabled` is `false`),
   * - no partner switch load hold is active (`heldForSwitchLoad` is `false`),
   * - telemetry confirms `Math.abs(targetWeightLb - commandedWeightLb) <= toleranceLb`, and
   * - at least `settleMs` have elapsed since the latest command so rapid +/- taps don't spam.
   */
  onFrame(
    targetWeightLb: number,
    weightEnabled: boolean,
    heldForSwitchLoad: boolean,
    nowMs: number
  ): boolean {
    const target = this.pendingTargetLb;
    if (Number.isNaN(target)) return false;
    if (weightEnabled) {
      // Lifter already engaged weight; never fire a stale ready chime after disengage.
      this.clear();
      return false;
    }
    if (heldForSwitchLoad) return false;
    if (!Number.isFinite(targetWeightLb)) return false;
    if (Math.abs(targetWeightLb - target) > this.toleranceLb) return false;
    if (nowMs - this.commandedAtMs < this.settleMs) return false;
    this.clear();
    return true;
  }
}
