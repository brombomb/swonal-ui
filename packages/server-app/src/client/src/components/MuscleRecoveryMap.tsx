import { useEffect, useState } from 'react';
import { Activity, ChevronRight, Dumbbell, Layers3, Target, Timer } from 'lucide-react';
import type { WorkoutSession } from '../types';
import { formatDisplayWeight } from '../utils/units';
import './muscle-recovery-map.css';

export interface Muscle {
  group: string;
  weightedSets: number;
  recentWeightedSets: number;
  recentExposure: number;
  lastTrainedMs: number;
  inferredSets: number;
}

export interface MuscleReadinessResult {
  muscles: Muscle[];
  volumeLb: number;
}

type ReadinessSource =
  | { userId: string; history: WorkoutSession[]; loadReadiness?: never }
  | { loadReadiness: (signal: AbortSignal) => Promise<MuscleReadinessResult>; userId?: never; history?: never };

// Each path is one visible anatomical surface or muscle head. Training data
// colors the named region as a unit when it only identifies a broad group.
export const anatomy: Record<'Front' | 'Back', Record<string, string[]>> = {
  Front: {
    'Front delts': ['M96 67.2 C91.5 65.8 87.5 65.3 84 66.2 C81.3 69.8 79.2 73.8 78 78.4 C76.4 85 76 93 76.4 100.6 C79 96.3 81.6 92 83.8 87.5 C86.2 83 88 78.5 90 74.5 C91.8 71 94 68.8 96 67.2Z'],
    'Side delts': ['M80.3 66.7 C76 67.5 72.9 70.1 71.3 74.6 C68.3 80.1 67 87 67.3 94 C67.6 97.2 68.8 99.8 70.6 101.4 C71.6 101.6 72.2 101.6 72.2 101.4 C72.5 93.5 73.7 85 76.4 78 C77.9 73.7 79.8 69.9 82 66.6 C81.4 66.5 80.8 66.6 80.3 66.7Z'],
    Pecs: [
      'M118.5 68.5 C112 67 104 67 98.5 68.5 C93 72 89 78 86 86 L86.5 87.5 C95 83.5 107 79 118.5 77Z',
      'M118.5 78.5 C107 80.5 95.5 85.5 86.5 89.5 C86.5 92 87 94.5 88.5 96.5 C93 101.5 99 105.5 107 105.5 C112 105.5 116 104.5 118.5 103Z',
    ],
    Biceps: [
      'M72.5 103 C67.5 106 63 110.5 60.6 116 C59.4 119.8 59.4 124 60.4 127.2 C61.8 130.2 65.4 131.6 69.8 130.4 C70.4 124 71.4 116 73.4 109.5 C74.1 107 74 104.6 72.5 103Z',
      'M75.8 102.2 C78 101.4 80.2 101.1 82 101.5 C81.4 107 79.9 113 77.8 118.5 C76.1 122.8 74.3 126.6 72 129.5 C72.3 123 73 116 74.8 109.5 C75.5 107 76 104.5 75.8 102.2Z',
    ],
    Forearms: [
      'M60.5 131 C62.8 134 62.5 138.5 61.8 144 C60.9 151 59.4 157.5 57.8 163 L56.6 163 C55.4 156 54 148 54.4 141 C54.9 136 57.6 133.4 60.5 131Z',
      'M65 132.8 C67.3 133.4 69.3 134.3 70.8 135.2 C69.3 139.5 66.5 146 65 152.5 C64 156.5 62.6 160.5 61 164 C61.8 156 63.4 147 64 140.5 C64.3 137.5 64.5 135 65 132.8Z',
    ],
    Abs: [
      'M105 107.5 Q112 106 119 107 L119 119 Q111 121 104 119 Q104 113 105 107.5Z',
      'M104 121 Q111 123 119 121 L119 132 Q111 134 104 132 Q103 126.5 104 121Z',
      'M104 134 Q111 136 119 134 L119 146 Q111 147.5 105 145.5 Q103 139.5 104 134Z',
      'M105 147.5 Q112 149.5 119 148 L119 165 Q112.5 162.5 108.5 157 Q105.5 152.5 105 147.5Z',
    ],
    Obliques: [
      'M92.5 116 C96.5 116.8 100 118 102 120.5 C101 129 101 138 103 146 C104 151 106 156 108.5 159.5 C102 158 97 154.5 94 149.5 C94.5 141 94.5 133 93.8 125.5 C93.4 121.5 93 118.5 92.5 116Z',
      'M89 102 L97.5 105.5 L91.5 108.3 L98 111.5 L92 114 Q90 108 89 102Z',
    ],
    'Hip abductors': ['M93 152.5 Q97.5 154 100 158.5 Q95 161.5 91.8 168 Q90 160.5 93 152.5Z'],
    Quads: [
      'M101.5 160.5 C106.5 169 109.5 183 108.8 199 C108.2 210 105.8 219 102.2 225.5 C100.4 220 99.6 211 99.6 201 C99.4 187 99.6 173 101.5 160.5Z',
      'M92.8 170.5 C96 178 98.5 194 98.5 211 C98.5 219.5 97.8 225.5 96.6 230 C94.5 226 92.8 220 91.8 213 C90.9 206 90.4 199 90.4 192 C90.4 184 91.2 177 92.8 170.5Z',
      'M111.8 193.5 C113.8 201 114.2 209 112.6 216 C111.6 221 110 225 107.8 228.5 C106 231 104 232 102.5 231 C106.8 223.5 110.2 210 111.8 193.5Z',
    ],
    Adductors: ['M104.5 162.5 C110 164 114.5 166.5 117.3 169.5 C116.8 177 115.6 185 113.6 192 C111.3 182 108.3 172 104.5 162.5Z'],
  },
  Back: {
    'Rear delts': ['M89.5 66.8 C80.8 66 73.7 68.6 70.4 75.2 C67.4 81 66.6 88.5 67.5 96.5 C73 94 77.7 90.5 81.5 86.8 C86.6 82.6 89.6 77.4 90.8 72 C91.1 70 90.6 68.3 89.5 66.8Z'],
    'Rotator cuff': ['M92 68.6 C95.5 71.2 99 74.3 102 77.6 C103.2 79 104.2 80.6 105 82.3 C104.5 88.5 103.3 94.5 101.5 99.5 C97.2 100.3 93 99.8 89.4 98.3 C87.6 96.8 86.3 94.6 85.5 92.2 C87.9 88.8 89.8 84.5 91 79.5 C91.8 76 92.2 72.3 92 68.6Z'],
    'Upper traps': ['M119 53.6 C116.8 54 114.4 54.4 112.6 54.8 C112.2 56.8 110.9 58.7 108.6 60 C102 62.6 95 63.6 90.4 65.6 C96 69.5 101.5 74.5 105.5 79.5 C109 84 113.5 86.5 119 87.5Z'],
    'Mid back': ['M119 89.5 C114.5 88.5 110 86.5 106.5 83.5 C105 91 105.5 98 108.5 104.5 C111.5 111 115.5 116.5 119 122Z'],
    Lats: ['M88.6 101 C93 102.2 98.6 102 103.6 99.8 C105.3 103.6 107.8 107.4 110.2 111.6 C111.6 114.2 111.2 116.6 111.2 119 L110.8 143 C104 139 99.6 134.5 96.8 129 C93.3 121.5 90.3 111.5 88.6 101Z'],
    'Spinal erectors': ['M113.5 119.5 C115.5 121.5 117.5 123.5 119 124.5 L119 149.5 C116.5 150.5 114 150 112.5 148 C112.5 138.5 112.8 129 113.5 119.5Z'],
    Triceps: [
      'M67.5 98 C70.5 100 72.8 103.5 72.8 108.5 C71.8 116 68.8 123 64.5 128 C62 128.6 60.3 126.6 60.3 123 C60.8 113 63.5 104 67.5 98Z',
      'M76 99.5 C79 100.3 81.2 100.6 82.6 101.2 C80.8 108.3 78.8 116 75.6 123.5 C74 127.4 71.6 129.6 69 129.2 C72 120 74.8 110 76 99.5Z',
    ],
    Forearms: [
      'M62.5 131.5 C64.6 134.6 64.8 139 63.8 145 C62.6 151.5 60.4 157.8 58.2 163 L56.6 163 C55.4 156 54 148 54.4 141 C55 136 58.4 133.2 62.5 131.5Z',
      'M66.8 133.2 C68.2 133.8 69.6 134.4 70.8 135.2 C69.3 139.5 66.5 146 65 152.5 C64 156.5 62.8 160.2 61.2 163.6 C62.6 156.5 65 148.5 65.8 141.5 C66.2 138.6 66.4 135.8 66.8 133.2Z',
    ],
    'Hip abductors': ['M95 142.5 C99.5 142.3 104.3 143.2 108.8 145.4 C104 146.5 99.4 148.4 95.2 151.6 C94.6 148.5 94.5 145.5 95 142.5Z'],
    Glutes: ['M96.8 152.5 C103.5 149.5 111.5 149.8 119 154.5 L119 163.5 C116.5 171 110 175.5 102 175.5 C96 175 91.8 170 91 163.5 C91 159 93.2 155.3 96.8 152.5Z'],
    Hamstrings: [
      'M91.8 178.5 C96.5 180 100.5 181.5 102.8 182 C101 194 101.2 207 102 219 C102.2 225 101 230 99 233 C95.5 229 93 221.5 91.8 213 C90.9 206 90.6 199 90.6 192 C90.6 186 90.9 182 91.8 178.5Z',
      'M105.5 181.5 C109.8 181.4 113.4 180.4 116 178.8 C115.8 190.5 114.4 202 112.6 212.5 C111.4 220.5 109 227.5 105.8 233 C104.4 222.5 104 211 104 198 C104 191 104.5 185.5 105.5 181.5Z',
    ],
    Calves: [
      'M95.2 241.5 C99 242.5 102 246 103 251 C104 260 103 268 100.2 274.5 C97.8 278.5 95.7 278.8 94.2 276.3 C92.3 268.5 91.6 258.5 92.3 251.5 C92.8 246.5 93.7 243.5 95.2 241.5Z',
      'M106 243.5 C109.2 246.5 111 253 111.2 260.5 C111 269.5 108.4 277.5 104.5 282 C103.5 278 104 270 105 262 C105.8 254 106 248.5 106 243.5Z',
      'M95.5 281 C99 283 103 284 106 284 C105 289 104 293 103 297 L99.5 297 C98.5 292 97 286 95.5 281Z',
    ],
  },
};

export const neutralAnatomy = {
  Front: [
    'M94 242 C97 244 100 250 101 258 C101 270 101 282 100 294 L98.5 294 C95 282 92 270 91 260 C91 252 92 246 94 242Z',
    'M108 244 C112 250 112 260 111 268 C110 276 108.5 284 106.5 290 C105 280 104 268 104 258 C104 251 106 247 108 244Z',
  ],
  Back: [],
};

export const BODY_SILHOUETTE_PATHS = [
  'M120 14 C112 14 106.5 19 106.5 27 C106.5 29 106.5 30.5 107 31.5 C104 29.5 102.5 32 103 35.5 C103.5 39 105.5 41.5 108 41 C108.5 43.5 109.5 45.5 110.5 47 C112.5 50 115.5 52 120 52 C124.5 52 127.5 50 129.5 47 C130.5 45.5 131.5 43.5 132 41 C134.5 41.5 136.5 39 137 35.5 C137.5 32 136 29.5 133 31.5 C133.5 30.5 133.5 29 133.5 27 C133.5 19 128 14 120 14Z',
  'M120 52 C115.5 52 112.5 50 110.5 47 C111 51 110.5 55 108.5 57.5 C102 60.5 94 61.5 88 64 C80 63.5 72.5 67 69 74 C65.5 79.5 64 87 64.5 95 C62.5 101 59 109 58.5 117 C58.2 121.5 58.2 125 58 128.5 C55.5 133 52 139 52 146 C52 154 54.5 160 55.5 166 C53 170.5 51 177 51 183 C51 188 52.5 192.5 55.5 193 C57 193.2 58 192.5 58.6 191.6 C59.6 192.6 61.3 192 62 190 C62.8 188 63 185 62.8 181 C64.5 181.5 66.6 180.5 66.5 178 C66.3 175 64.8 171 64 167 C64.5 158 67.5 147 70.5 140 C72 136.5 73 134 73.5 131.5 C77 124 81 116 82.5 109 C83.3 104 84.6 99.5 86 96 C87 103 88 110 90 118 C92 125 93 131 93 137 C93 143 92 148 91 153 C89 160 87 170 87 180 C87 195 89 210 92 222 C93 227 94 232 93 237 C90 246 89 256 90 264 C91 275 95 285 97 294 C97.5 298 94 303 93 309 C93 313 96 314 100 314 L108.5 314 C112 314 113 311 112 307 C111 303 109.5 300 109 296 C109 288 111 280 112 272 C113 262 113 252 111 245 C110 240 111 234 112 229 C114 215 116 200 117 188 C118 178 119 170 120 166 C121 170 122 178 123 188 C124 200 126 215 128 229 C129 234 130 240 129 245 C127 252 127 262 128 272 C129 280 131 288 131 296 C130.5 300 129 303 128 307 C127 311 128 314 131.5 314 L140 314 C144 314 147 313 147 309 C146 303 142.5 298 143 294 C145 285 149 275 150 264 C151 256 150 246 147 237 C146 232 147 227 148 222 C151 210 153 195 153 180 C153 170 151 160 149 153 C148 148 147 143 147 137 C147 131 148 125 150 118 C152 110 153 103 154 96 C155.4 99.5 156.7 104 157.5 109 C159 116 163 124 166.5 131.5 C167 134 168 136.5 169.5 140 C172.5 147 175.5 158 176 167 C175.2 171 173.7 175 173.5 178 C173.4 180.5 175.5 181.5 177.2 181 C177 185 177.2 188 178 190 C178.7 192 180.4 192.6 181.4 191.6 C182 192.5 183 193.2 184.5 193 C187.5 192.5 189 188 189 183 C189 177 187 170.5 184.5 166 C185.5 160 188 154 188 146 C188 139 184.5 133 182 128.5 C181.8 125 181.8 121.5 181.5 117 C181 109 177.5 101 175.5 95 C176 87 174.5 79.5 171 74 C167.5 67 160 63.5 152 64 C146 61.5 138 60.5 131.5 57.5 C129.5 55 129 51 129.5 47 C127.5 50 124.5 52 120 52Z',
];

const regionNames = new Map([['Legs', 'Legs · Front'], ['Legs / Posterior', 'Legs · Posterior']]);
const thumbnailPaths = new Map([...Object.entries(anatomy.Back), ...Object.entries(anatomy.Front)]);
const anatomicalGroups = [...thumbnailPaths.keys()].sort((a, b) => a.localeCompare(b));

function regionName(group: string) {
  return regionNames.get(group) ?? group;
}

function MuscleThumbnail({ group, color }: { group: string; color: string }) {
  const paths = thumbnailPaths.get(group);
  const arm = ['Biceps', 'Triceps', 'Forearms'].includes(group);
  const legs = ['Glutes', 'Hip abductors', 'Quads', 'Adductors', 'Hamstrings'].includes(group);
  const viewBox = group === 'Calves' ? '83 230 74 84' : arm ? '40 86 160 100' : legs ? '79 140 82 98' : '64 52 112 114';
  return (
    <svg className="recovery-thumbnail" viewBox={viewBox} aria-hidden="true" fill={color}>
      {paths ? <><g>{paths.map(path => <path key={path} d={path} />)}</g>
        <g transform="translate(240 0) scale(-1 1)">{paths.map(path => <path key={path} d={path} />)}</g></>
        : <circle cx="120" cy="112" r="18" />}
    </svg>
  );
}

function exposure(muscle?: Muscle) {
  if (!muscle) return { label: 'No recent sets', level: 'empty', color: 'var(--map-empty)' };
  if (muscle.recentExposure >= 3) return { label: 'Higher recent load', level: 'high', color: 'var(--map-high)' };
  if (muscle.recentExposure >= 1) return { label: 'Moderate recent load', level: 'mid', color: 'var(--map-mid)' };
  return { label: 'Lower recent load', level: 'low', color: 'var(--map-low)' };
}

const REFRESH_INTERVAL_MS = 60_000;
const dateLabel = new Intl.DateTimeFormat(undefined, { month: 'short', day: 'numeric' });

export class ReadinessBusyError extends Error {
  constructor(readonly retryAfterMs: number) { super('Muscle readiness is busy'); }
}

async function loadWithRetry(load: () => Promise<MuscleReadinessResult>, signal: AbortSignal) {
  for (let attempt = 0; ; attempt++) {
    if (signal.aborted) throw new DOMException('Readiness request cancelled', 'AbortError');
    try {
      return await load();
    } catch (error) {
      if (!(error instanceof ReadinessBusyError) || attempt >= 2) throw error;
      await new Promise<void>(resolve => {
        const timer = window.setTimeout(done, error.retryAfterMs);
        function done() {
          window.clearTimeout(timer);
          signal.removeEventListener('abort', done);
          resolve();
        }
        signal.addEventListener('abort', done, { once: true });
        if (signal.aborted) done();
      });
    }
  }
}

async function fetchReadiness(userId: string, signal: AbortSignal): Promise<MuscleReadinessResult> {
  const response = await fetch(`/api/readiness/${encodeURIComponent(userId)}`, { signal });
  if (response.status === 503 && response.headers.has('Retry-After')) {
    const seconds = Number(response.headers.get('Retry-After'));
    if (Number.isFinite(seconds) && seconds > 0) {
      throw new ReadinessBusyError(Math.min(seconds, 5) * 1000);
    }
  }
  if (!response.ok) throw new Error('Readiness request failed');
  return response.json();
}

export function MuscleRecoveryMap({ userId, history, unit, loadReadiness }: ReadinessSource & {
  unit: Parameters<typeof formatDisplayWeight>[1];
}) {
  const [result, setResult] = useState<MuscleReadinessResult | null>(null);
  const [error, setError] = useState(false);
  const [attempt, setAttempt] = useState(0);
  const [selected, setSelected] = useState<string | null>(null);
  const [pickerOpen, setPickerOpen] = useState(false);

  useEffect(() => {
    const request = new AbortController();
    let loading = false;
    async function load() {
      if (loading) return;
      loading = true;
      try {
        const data = await loadWithRetry(
          () => loadReadiness ? loadReadiness(request.signal) : fetchReadiness(userId, request.signal),
          request.signal,
        );
        if (!request.signal.aborted) {
          setResult(data);
          setError(false);
        }
      } catch {
        if (!request.signal.aborted) setError(true);
      } finally {
        loading = false;
      }
    }
    function refreshWhenVisible() {
      if (document.visibilityState === 'visible') void load();
    }

    void load();
    document.addEventListener('visibilitychange', refreshWhenVisible);
    const interval = window.setInterval(refreshWhenVisible, REFRESH_INTERVAL_MS);
    return () => {
      request.abort();
      document.removeEventListener('visibilitychange', refreshWhenVisible);
      window.clearInterval(interval);
    };
  }, [userId, history, attempt, loadReadiness]);

  const current = result;
  const ranked = (current?.muscles ?? [])
    .filter(muscle => muscle.recentExposure > 0)
    .sort((a, b) => b.recentExposure - a.recentExposure);
  const byGroup = new Map(ranked.map(muscle => [muscle.group, muscle]));
  const selectedGroup = selected ?? ranked[0]?.group;
  const selectedMuscle = current?.muscles.find(muscle => muscle.group === selectedGroup);
  const mostTrained = current?.muscles.reduce<Muscle | undefined>(
    (best, muscle) => !best || muscle.weightedSets > best.weightedSets ? muscle : best, undefined
  );
  const weightedSets = current?.muscles.reduce((sum, muscle) => sum + muscle.weightedSets, 0) ?? 0;
  const groupsWithLoad = ranked.length;
  const highLoad = ranked.find(muscle => muscle.recentExposure >= 3);
  const lightGroups = ranked.filter(muscle => muscle.recentExposure < 1
    && ['Pecs', 'Lats', 'Quads', 'Glutes', 'Hamstrings', 'Calves', 'Chest', 'Back', 'Legs', 'Legs / Posterior'].includes(muscle.group));
  const lighter = lightGroups[lightGroups.length - 1];
  const stats = [
    { icon: Timer, label: 'Recent muscle load', value: `${groupsWithLoad} groups`, detail: 'With load in the last 72 hours' },
    { icon: Dumbbell, label: 'Training load (7D)', value: weightedSets, detail: 'Weighted sets across muscle groups' },
    { icon: Layers3, label: 'Volume (7D)', value: `${Number(formatDisplayWeight(current?.volumeLb ?? 0, unit)).toLocaleString()} ${unit === 'LB' ? 'lb' : 'kg'}`, detail: 'Total logged weight × reps' },
    { icon: Target, label: 'Most trained (7D)', value: mostTrained?.group ?? '—', detail: mostTrained ? `${mostTrained.weightedSets} weighted sets` : 'No qualifying sets' },
  ];

  return (
    <section id="overview" className="recovery-map scroll-mt-24" aria-labelledby="muscle-recovery-title">
      <header className="recovery-header">
        <div className="recovery-icon"><Activity size={27} aria-hidden="true" /></div>
        <div className="recovery-heading">
          <h2 id="muscle-recovery-title">Muscle Recovery & Readiness</h2>
          <p>Muscle load from the last 72 hours, with a seven-day training summary.</p>
        </div>
      </header>
      {error && (
        <p role="status">{current ? "Couldn’t refresh muscle recovery." : "Couldn’t load muscle recovery."}{' '}
          <button type="button" className="elevated-pill rounded-lg px-3 py-1" onClick={() => {
            setError(false);
            setAttempt(value => value + 1);
          }}>Retry</button>
        </p>
      )}
      {!current && !error && <p role="status">Loading muscle recovery…</p>}
      {current && (
        <>
          <div className="recovery-stats">
            {stats.map(({ icon: Icon, label, value, detail }) => (
              <div key={label} className="recovery-stat surface-card">
                <Icon size={22} aria-hidden="true" />
                <div><h3>{label}</h3><strong>{value}</strong><p>{detail}</p></div>
              </div>
            ))}
          </div>
          <div className="recovery-content">
            <div className="recovery-figures surface-card">
              {loadReadiness ? (
                <div className="recovery-muscle-picker">
                  <span>Inspect a muscle</span>
                  <button type="button" className="recovery-picker-trigger" aria-expanded={pickerOpen} aria-label="Inspect a muscle"
                    onClick={() => setPickerOpen(open => !open)}>
                    {selectedGroup && thumbnailPaths.has(selectedGroup) ? regionName(selectedGroup) : 'Select a muscle'} ▾
                  </button>
                  {pickerOpen && (
                    <div className="recovery-picker-options" role="group" aria-label="Muscle options">
                      {anatomicalGroups.map(group => (
                        <button type="button" key={group} aria-pressed={selectedGroup === group}
                          onClick={() => { setSelected(group); setPickerOpen(false); }}>
                          {regionName(group)}
                        </button>
                      ))}
                    </div>
                  )}
                </div>
              ) : <label className="recovery-muscle-picker">
                Inspect a muscle
                <select value={selectedGroup && thumbnailPaths.has(selectedGroup) ? selectedGroup : ''}
                  onChange={event => setSelected(event.target.value)}>
                  <option value="" disabled>Select a muscle</option>
                  {anatomicalGroups.map(group => <option key={group} value={group}>{regionName(group)}</option>)}
                </select>
              </label>}
              <p className="recovery-detail" role="status">{selectedGroup && <>
                {selectedGroup} · {selectedMuscle ? `Last trained ${dateLabel.format(selectedMuscle.lastTrainedMs)}` : 'No mapped load in the last 72 hours'}
                {!!selectedMuscle?.inferredSets && ' · Includes sets attributed from the workout owner'}
              </>}</p>
              <div className="recovery-legend">
                <h3>Muscle map</h3>
                {[
                  ['low', 'Lower load'],
                  ['mid', 'Moderate load'],
                  ['high', 'Higher load'],
                  ['empty', 'No mapped load'],
                ].map(([color, label]) => (
                  <span key={color}><i style={{ background: `var(--map-${color})` }} />{label}</span>
                ))}
              </div>
              {(['Front', 'Back'] as const).map(side => (
                <figure key={side}>
                  <svg viewBox="38 12 164 309" aria-hidden="true">
                    <defs>
                      <radialGradient id={`recovery-body-${side}`} cx="48%" cy="32%" r="75%">
                        <stop stopColor="#384b66" />
                        <stop offset="1" stopColor="#131d30" />
                      </radialGradient>
                      <linearGradient id={`recovery-shine-${side}`}>
                        <stop stopColor="#101827" stopOpacity=".38" />
                        <stop offset=".53" stopColor="#fff" stopOpacity=".24" />
                        <stop offset="1" stopColor="#101827" stopOpacity=".18" />
                      </linearGradient>
                    </defs>
                    {/* Head, then body. The body path starts and ends with the head's two jaw curves,
                        traced back, so the two meet on the jawline: change them together, and keep
                        BodyMapPaths.kt on the kiosk in step. */}
                    <g fill={`url(#recovery-body-${side})`} className="recovery-base">
                      <path d="M120 14 C112 14 106.5 19 106.5 27 C106.5 29 106.5 30.5 107 31.5 C104 29.5 102.5 32 103 35.5 C103.5 39 105.5 41.5 108 41 C108.5 43.5 109.5 45.5 110.5 47 C112.5 50 115.5 52 120 52 C124.5 52 127.5 50 129.5 47 C130.5 45.5 131.5 43.5 132 41 C134.5 41.5 136.5 39 137 35.5 C137.5 32 136 29.5 133 31.5 C133.5 30.5 133.5 29 133.5 27 C133.5 19 128 14 120 14Z" />
                      <path d="M120 52 C115.5 52 112.5 50 110.5 47 C111 51 110.5 55 108.5 57.5 C102 60.5 94 61.5 88 64 C80 63.5 72.5 67 69 74 C65.5 79.5 64 87 64.5 95 C62.5 101 59 109 58.5 117 C58.2 121.5 58.2 125 58 128.5 C55.5 133 52 139 52 146 C52 154 54.5 160 55.5 166 C53 170.5 51 177 51 183 C51 188 52.5 192.5 55.5 193 C57 193.2 58 192.5 58.6 191.6 C59.6 192.6 61.3 192 62 190 C62.8 188 63 185 62.8 181 C64.5 181.5 66.6 180.5 66.5 178 C66.3 175 64.8 171 64 167 C64.5 158 67.5 147 70.5 140 C72 136.5 73 134 73.5 131.5 C77 124 81 116 82.5 109 C83.3 104 84.6 99.5 86 96 C87 103 88 110 90 118 C92 125 93 131 93 137 C93 143 92 148 91 153 C89 160 87 170 87 180 C87 195 89 210 92 222 C93 227 94 232 93 237 C90 246 89 256 90 264 C91 275 95 285 97 294 C97.5 298 94 303 93 309 C93 313 96 314 100 314 L108.5 314 C112 314 113 311 112 307 C111 303 109.5 300 109 296 C109 288 111 280 112 272 C113 262 113 252 111 245 C110 240 111 234 112 229 C114 215 116 200 117 188 C118 178 119 170 120 166 C121 170 122 178 123 188 C124 200 126 215 128 229 C129 234 130 240 129 245 C127 252 127 262 128 272 C129 280 131 288 131 296 C130.5 300 129 303 128 307 C127 311 128 314 131.5 314 L140 314 C144 314 147 313 147 309 C146 303 142.5 298 143 294 C145 285 149 275 150 264 C151 256 150 246 147 237 C146 232 147 227 148 222 C151 210 153 195 153 180 C153 170 151 160 149 153 C148 148 147 143 147 137 C147 131 148 125 150 118 C152 110 153 103 154 96 C155.4 99.5 156.7 104 157.5 109 C159 116 163 124 166.5 131.5 C167 134 168 136.5 169.5 140 C172.5 147 175.5 158 176 167 C175.2 171 173.7 175 173.5 178 C173.4 180.5 175.5 181.5 177.2 181 C177 185 177.2 188 178 190 C178.7 192 180.4 192.6 181.4 191.6 C182 192.5 183 193.2 184.5 193 C187.5 192.5 189 188 189 183 C189 177 187 170.5 184.5 166 C185.5 160 188 154 188 146 C188 139 184.5 133 182 128.5 C181.8 125 181.8 121.5 181.5 117 C181 109 177.5 101 175.5 95 C176 87 174.5 79.5 171 74 C167.5 67 160 63.5 152 64 C146 61.5 138 60.5 131.5 57.5 C129.5 55 129 51 129.5 47 C127.5 50 124.5 52 120 52Z" />
                    </g>
                    <g className="recovery-neutral-anatomy">
                      {neutralAnatomy[side].map(path => <path key={path} d={path} />)}
                      <g transform="translate(240 0) scale(-1 1)">
                        {neutralAnatomy[side].map(path => <path key={path} d={path} />)}
                      </g>
                    </g>
                    {Object.entries(anatomy[side]).map(([group, paths]) => (
                      <g key={group} data-muscle={group} className={selectedGroup === group ? 'recovery-muscle selected' : 'recovery-muscle'}
                        fill={exposure(byGroup.get(group)).color} onClick={() => setSelected(group)}>
                        {[false, true].map(mirror => (
                          <g key={String(mirror)} transform={mirror ? 'translate(240 0) scale(-1 1)' : undefined}>
                            {paths.map(path => <path key={path} d={path} />)}
                            {paths.map(path => <path key={path} d={path} className="recovery-shine"
                              fill={`url(#recovery-shine-${side})`} />)}
                          </g>
                        ))}
                      </g>
                    ))}
                  </svg>
                  <figcaption>{side}</figcaption>
                </figure>
              ))}
            </div>
            <div id="muscle-groups" className="recovery-history surface-card scroll-mt-24">
              <div className="recovery-table-head"><span>Muscle group</span><span>Load (sets)</span><span>Recent load</span></div>
              {!ranked.length && <p>No muscle load from sets logged in the last 72 hours.</p>}
              <div className="recovery-groups" role="region" aria-label="Muscles with recent load"
                tabIndex={ranked.length > 0 ? 0 : undefined}>
                {ranked.map(muscle => {
                  const { group } = muscle;
                  const status = exposure(muscle);
                  return (
                    <button key={group} type="button" aria-pressed={selectedGroup === group}
                      onClick={() => setSelected(group)} className="recovery-group">
                      <span className="recovery-group-name">
                        <MuscleThumbnail group={group} color={status.color} />
                        <span><strong>{regionName(group)}</strong><small>{group === 'Arms' ? 'Specific muscle unknown' : `Last trained ${dateLabel.format(muscle.lastTrainedMs)}`}</small></span>
                      </span>
                      <strong className="recovery-total">{muscle.recentWeightedSets}</strong>
                      <span className="recovery-load">
                        <span className={`load-${status.level}`}>{status.label.replace(' recent load', '')}</span>
                        <ChevronRight size={14} aria-hidden="true" />
                      </span>
                    </button>
                  );
                })}
              </div>
            </div>
          </div>
          <aside className="recovery-insight" aria-label="Training recommendation">
            <div className="recovery-insight-label"><Target size={25} aria-hidden="true" /><strong>Training recommendation</strong></div>
            <div className="recovery-insight-copy">
              <h3>{lighter ? `Consider ${regionName(lighter.group).toLowerCase()}`
                : ranked.length ? 'Review recent training load' : 'No recent muscle load'}</h3>
              <p>{lighter && highLoad ? `${regionName(highLoad.group)} has higher recent load. ${regionName(lighter.group)} has lower recent load in your logged sets.`
                : lighter ? `${regionName(lighter.group)} has lower recent load in your logged sets.`
                : ranked.length ? 'Use the muscle map to compare recent load before planning your next session.'
                : 'Muscle load appears here after a set is logged.'}</p>
            </div>
            {lighter && <a href="#muscle-groups" onClick={() => setSelected(lighter.group)}>Review muscle <ChevronRight size={16} /></a>}
          </aside>
        </>
      )}
      <p className="recovery-note">Recent load fades over 72 hours. Each mapped muscle gets its own load estimate. Broad tags on custom exercises stay in the table. Unmapped areas remain neutral.</p>
    </section>
  );
}
