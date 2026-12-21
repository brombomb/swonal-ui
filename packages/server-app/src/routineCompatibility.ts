/** Prescriptions requiring the native program engine until browser playback supports them. */
export function requiresProgramTargets(blocks: unknown): boolean {
  if (!Array.isArray(blocks)) return false;
  return blocks.some((block) => Array.isArray(block?.items) && block.items.some((item: Record<string, unknown> | null) =>
    item != null && [item.setTargets, item.targetSeconds, item.programLoadPct, item.sourceSet, item.note]
      .some((value) => value != null)
  ));
}

export function requiresProgramTargetsJson(blocksJson: string): boolean {
  try {
    return requiresProgramTargets(JSON.parse(blocksJson));
  } catch {
    return false;
  }
}

export const PROGRAM_TARGETS_TRAINER_NOTICE = 'Open this program workout on the trainer to preserve its set prescriptions.';
