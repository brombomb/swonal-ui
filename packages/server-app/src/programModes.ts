import type { CompositeMode } from './server/modeCombos';

export function programMode(raw?: string | null) {
  const flags = new Set(raw?.split(',').map(s => s.trim()));
  const curves = (['eccentric', 'chains', 'flex'] as const).filter(f => flags.has(f));
  const curve = curves.length !== 1 ? null : curves[0] === 'flex' ? 'smart_flex' : curves[0];
  const assist = flags.has('spotter') ? 'spotter' : flags.has('burnout') || flags.has('dropSet') ? 'burnout' : null;
  const mode = curve && assist ? `${curve}+${assist}` as CompositeMode : curve ?? assist ?? 'standard';
  return { mode, modifierPct: curve ? 25 : 0 };
}

// Mirror the kiosk's first working load when a standalone web client has PRs but no kiosk memory.
export function programWeight(pct: number, reps: number, max?: number | null, oneRepMax?: number) {
  if (!Number.isFinite(pct) || pct < 1 || pct > 100 || !max || !Number.isFinite(max) || max <= 0) return 5;
  let base = max * 0.85;
  if (oneRepMax && oneRepMax > 0 && reps > 1) base = Math.min(base, oneRepMax / (1 + reps / 30) * 0.9);
  const working = Math.min(200, Math.floor(base / 5 + 1e-9) * 5);
  return Math.max(5, Math.floor(working * pct / 100));
}
