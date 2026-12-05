export const HEART_RATE_STALE_MS = 8_000;
export const DEFAULT_MAX_HR_BPM = 190;

export interface HeartRateZones {
  lowerBounds: [number, number, number, number];
}

export interface HeartRateLiveSnapshot {
  bpm: number;
  zone: number;
  zoneName: string;
  source: string;
  sensorName?: string | null;
  userId?: string | null;
  updatedAt: string;
}

export interface HeartRateSummary {
  averageBpm: number;
  peakBpm: number;
  sampleCount: number;
  monitoredMs: number;
  zoneMs: number[];
  zones?: HeartRateZones | null;
}

export function heartRateZonesFromMaxHr(maxHr = DEFAULT_MAX_HR_BPM): HeartRateZones {
  const clamped = Math.min(230, Math.max(110, Math.round(maxHr)));
  const z2 = Math.min(237, Math.max(40, Math.round(clamped * 0.6)));
  const z3 = Math.max(z2 + 1, Math.min(238, Math.max(41, Math.round(clamped * 0.7))));
  const z4 = Math.max(z3 + 1, Math.min(239, Math.max(42, Math.round(clamped * 0.8))));
  const z5 = Math.max(z4 + 1, Math.min(240, Math.max(43, Math.round(clamped * 0.9))));
  return { lowerBounds: [z2, z3, z4, z5] };
}

export function heartRateZoneForBpm(bpm: number, zones: HeartRateZones = heartRateZonesFromMaxHr()): number {
  let zone = 1;
  for (const bound of zones.lowerBounds) {
    if (bpm >= bound) zone += 1;
  }
  return zone;
}

export function heartRateZoneName(zone: number): string {
  switch (zone) {
    case 1:
      return 'Warm-Up';
    case 2:
      return 'Fat Burn';
    case 3:
      return 'Aerobic';
    case 4:
      return 'Threshold';
    case 5:
      return 'Peak';
    default:
      return `Zone ${zone}`;
  }
}

export function parseHeartRateSummaryJson(raw: string | null | undefined): HeartRateSummary | null {
  if (!raw) return null;
  try {
    const parsed = JSON.parse(raw) as Partial<HeartRateSummary>;
    if (
      typeof parsed.averageBpm !== 'number' ||
      typeof parsed.peakBpm !== 'number' ||
      typeof parsed.sampleCount !== 'number' ||
      typeof parsed.monitoredMs !== 'number' ||
      !Array.isArray(parsed.zoneMs)
    ) {
      return null;
    }
    return {
      averageBpm: Math.round(parsed.averageBpm),
      peakBpm: Math.round(parsed.peakBpm),
      sampleCount: Math.max(0, Math.round(parsed.sampleCount)),
      monitoredMs: Math.max(0, Math.round(parsed.monitoredMs)),
      zoneMs: parsed.zoneMs.slice(0, 5).map((v) => (typeof v === 'number' && v >= 0 ? Math.round(v) : 0)),
      zones: parsed.zones ?? null,
    };
  } catch {
    return null;
  }
}

/** In-memory live heart-rate state with monotonic freshness tracking (shared by REST + WebSocket). */
export class LiveHeartRateStore {
  private current: HeartRateLiveSnapshot | null = null;
  private lastSampleAtMs = 0;

  record(
    bpm: number,
    options: {
      source?: string;
      sensorName?: string | null;
      userId?: string | null;
      maxHr?: number;
      nowMs?: number;
    } = {}
  ): HeartRateLiveSnapshot | null {
    const rounded = Math.round(bpm);
    if (!Number.isFinite(rounded) || rounded < 25 || rounded > 250) return null;
    const nowMs = options.nowMs ?? Date.now();
    const zones = heartRateZonesFromMaxHr(options.maxHr ?? DEFAULT_MAX_HR_BPM);
    const zone = heartRateZoneForBpm(rounded, zones);
    const snapshot: HeartRateLiveSnapshot = {
      bpm: rounded,
      zone,
      zoneName: heartRateZoneName(zone),
      source: options.source?.trim() || 'api',
      sensorName: options.sensorName?.trim() || null,
      userId: options.userId?.trim() || null,
      updatedAt: new Date(nowMs).toISOString(),
    };
    this.current = snapshot;
    this.lastSampleAtMs = nowMs;
    return snapshot;
  }

  getFresh(nowMs = Date.now()): HeartRateLiveSnapshot | null {
    if (!this.current) return null;
    const age = nowMs - this.lastSampleAtMs;
    if (age < 0 || age >= HEART_RATE_STALE_MS) return null;
    return this.current;
  }

  clear(): void {
    this.current = null;
    this.lastSampleAtMs = 0;
  }
}
