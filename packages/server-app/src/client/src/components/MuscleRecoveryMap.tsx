import { useEffect, useState } from 'react';
import { Activity, ChevronRight, Dumbbell, Layers3, Target, Timer } from 'lucide-react';
import type { WorkoutSession } from '../types';
import { formatDisplayWeight } from '../utils/units';
import './muscle-recovery-map.css';

interface Muscle {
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
const anatomy: Record<'Front' | 'Back', Record<string, string[]>> = {
  Front: {
    'Front delts': ['M101 68 C91 64 82 66 76 72 C70 78 68 87 67 94 C75 92 78 83 84 79 C89 76 96 75 101 68Z'],
    'Side delts': ['M86 80 C78 83 75 93 70 98 C75 102 81 99 85 93 L94 81Z'],
    Pecs: [
      'M116 75 C108 72 100 74 94 79 L86 92 C91 95 105 98 116 96Z',
      'M116 97 C102 99 93 95 87 94 Q90 103 99 106 Q108 110 116 105Z',
    ],
    Biceps: [
      'M78 99 Q83 92 87 95 C85 107 80 121 75 130 Q69 137 66 131 C64 122 71 108 78 99Z',
      'M69 101 Q74 98 77 98 C69 107 64 122 65 131 Q60 132 60 126Z',
    ],
    Forearms: [
      'M60 134 Q65 137 69 135 C65 145 58 159 54 171 L49 171 Q50 153 60 134Z',
      'M70 136 L74 131 C72 144 65 164 56 175 L55 172 C61 159 66 147 70 136Z',
    ],
    'Abs': ['M102 108 Q108 111 117 108 L117 119 Q111 120 102 117Z', 'M102 119 Q110 122 117 121 L117 131 Q108 132 102 128Z', 'M102 130 Q108 134 117 133 L117 145 Q109 145 103 142Z', 'M103 144 Q109 147 117 147 L118 163 Q108 160 105 155Z'],
    'Obliques': ['M91 101 Q97 106 101 109 L101 143 Q101 153 105 159 Q95 157 88 150 L89 126Z', 'M93 105 L99 109 L93 112Z'],
    'Hip abductors': ['M89 149 Q95 150 99 157 Q91 158 86 172 Q83 166 89 149Z'],
    'Quads': ['M100 161 C106 163 112 169 115 174 C110 184 108 201 106 219 L101 235 Q95 235 95 226 C91 205 93 176 100 161Z', 'M90 155 Q96 155 99 160 C90 176 89 207 94 226 L94 233 C85 225 82 199 84 176 Q85 163 90 155Z', 'M93 158 C97 174 103 182 109 190 L107 197 C100 187 95 175 92 165Z'],
    'Adductors': ['M115 179 C117 191 116 212 112 229 Q110 237 103 236 L107 220 Q110 194 115 179Z'],
  },
  Back: {
    'Rear delts': ['M101 68 C93 65 82 67 76 72 C71 77 68 86 67 94 Q75 99 84 90 L96 76Z'],
    'Rotator cuff': ['M84 91 L100 73 Q99 84 92 93 Q85 101 76 99Z'],
    'Upper traps': ['M114 62 Q117 65 117 71 L117 111 C112 103 108 93 101 87 L92 79 Q106 69 114 62Z'],
    'Mid back': ['M98 83 Q104 85 109 92 Q106 100 98 99 L88 101 Q94 92 98 83Z'],
    'Lats': ['M88 103 Q100 104 109 96 Q112 109 116 117 L116 143 Q104 140 96 132 Q89 124 88 103Z'],
    'Spinal erectors': ['M116 120 L119 124 L119 149 L112 147 Q114 134 116 120Z'],
    Triceps: [
      'M84 95 Q87 98 87 106 C85 117 78 131 73 137 Q68 137 69 131 Q73 113 84 95Z',
      'M67 99 Q75 101 80 97 Q73 108 68 129 Q64 136 61 132 C60 122 63 112 67 99Z',
    ],
    Forearms: [
      'M61 135 Q67 140 72 138 C67 151 61 164 54 173 L49 171 Q52 148 61 135Z',
      'M72 140 Q70 156 56 178 L54 175 Q65 153 72 140Z',
    ],
    'Hip abductors': ['M89 140 Q94 141 99 146 Q90 151 87 165 Q83 158 89 140Z'],
    'Glutes': ['M90 143 Q101 143 115 150 L118 163 Q116 173 107 177 Q96 178 87 169 Q85 157 90 143Z'],
    'Hamstrings': ['M88 172 Q95 179 101 178 Q96 190 97 209 L99 232 Q91 231 89 222 Q83 190 88 172Z', 'M104 178 Q112 177 116 171 C118 184 115 203 113 218 Q110 231 103 235 Q100 225 100 213 C98 199 100 185 104 178Z'],
    Calves: [
    'M93 238 Q98 239 101 248 Q105 258 101 270 L95 284 Q92 278 91 271 Q87 254 93 238Z',
    'M104 240 Q108 239 110 244 Q111 257 106 271 L100 279 Q105 261 103 250Z',
    'M95 284 L101 281 L98 299 L92 302Z',
    ],
  },
};

const neutralAnatomy = {
  Front: [
    'M95 244 Q101 239 108 244 C111 251 105 262 104 269 L98 296 L93 300 Q95 278 95 264Z',
    'M93 243 Q96 245 94 254 Q93 269 89 294 L87 297 Q87 283 89 266Z',
  ],
  Back: [],
};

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
  const viewBox = group === 'Calves' ? '83 230 74 84' : arm ? '40 86 160 100' : legs ? '79 132 82 175' : '64 63 112 99';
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

async function fetchReadiness(userId: string, signal: AbortSignal): Promise<MuscleReadinessResult> {
  const response = await fetch(`/api/readiness/${encodeURIComponent(userId)}`, { signal });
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

  useEffect(() => {
    const request = new AbortController();
    let loading = false;
    async function load() {
      if (loading) return;
      loading = true;
      try {
        const data = loadReadiness
          ? await loadReadiness(request.signal)
          : await fetchReadiness(userId, request.signal);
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
              <label className="recovery-muscle-picker">
                Inspect a muscle
                <select value={selectedGroup && thumbnailPaths.has(selectedGroup) ? selectedGroup : ''}
                  onChange={event => setSelected(event.target.value)}>
                  <option value="" disabled>Select a muscle</option>
                  {anatomicalGroups.map(group => <option key={group} value={group}>{regionName(group)}</option>)}
                </select>
              </label>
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
                    <g fill={`url(#recovery-body-${side})`} className="recovery-base">
                      <path d="M104 43 C99 42 99 35 101 33 L103 35 C101 19 112 13 120 13 C128 13 139 19 137 35 L139 33 C141 35 141 42 136 43 Q135 53 128 59 L128 64 112 64 112 59 Q105 53 104 43Z" />
                      <path d="M109 57 C109 64 98 66 87 67 C75 68 71 77 67 90 L63 104 C61 112 57 126 56 134 C50 149 47 164 46 174 L42 183 42 194 Q44 198 47 192 L49 186 49 197 Q51 200 53 195 L55 188 56 194 Q58 196 60 191 L63 181 62 176 C66 165 71 151 73 139 L82 120 88 103 Q88 121 86 140 C83 148 81 156 81 169 C79 187 83 208 87 227 Q91 235 89 242 C84 254 84 273 86 285 L84 300 79 308 Q76 313 84 314 L98 313 Q103 312 103 306 L104 291 C107 278 111 265 111 253 L110 241 Q115 229 116 215 L120 182 L124 215 Q125 229 130 241 L129 253 C129 265 133 278 136 291 L137 306 Q137 312 142 313 L156 314 Q164 313 161 308 L156 300 154 285 C156 273 156 254 151 242 Q149 235 153 227 C157 208 161 187 159 169 C159 156 157 148 154 140 Q152 121 152 103 L158 120 167 139 C169 151 174 165 178 176 L177 181 180 191 Q182 196 184 194 L185 188 187 195 Q189 200 191 197 L191 186 193 192 Q196 198 198 194 L198 183 194 174 C193 164 190 149 184 134 C183 126 179 112 177 104 L173 90 C169 77 165 68 153 67 C142 66 131 64 131 57Z" />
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
