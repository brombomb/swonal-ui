import type { Reference } from '../components/TrainingPrograms';

export const filters = [
  'Level',
  'Length',
  'Days/week',
  'Goal',
  'Training type',
  'Max time',
  'Body area',
  'Exclude gear',
] as const;
export type Filters = Partial<Record<(typeof filters)[number], string>>;
export const tags = (text?: string) => [
  ...new Set(
    (text || '')
      .split(',')
      .map((t) => t.trim())
      .filter(Boolean),
  ),
];
const normalize = (s: string) =>
  s
    .toLowerCase()
    .replace(/[^a-z0-9]+/g, ' ')
    .trim();
export const initial = (p: Reference) => p.name[0]?.toUpperCase().match(/[A-Z]/)?.[0] || '#';
export function searchPrograms(
  programs: Reference[],
  f: Filters,
  query: string,
  letter: string,
  movements: Record<string, string>,
) {
  const q = normalize(query);
  const words = q.split(' ');
  const results = programs.filter((p) => {
    if (
      (letter && initial(p) !== letter) ||
      (f.Level && p.level !== f.Level) ||
      (f.Length && p.weeks !== Number(f.Length)) ||
      (f['Days/week'] && p.workoutsPerWeek !== Number(f['Days/week'])) ||
      (f.Goal && !tags(p.goals).includes(f.Goal)) ||
      (f['Training type'] && p.trainingType !== f['Training type']) ||
      (f['Max time'] && (p.maxSeconds ?? Infinity) > Number(f['Max time']) * 60) ||
      (f['Body area'] && !tags(p.regions).includes(f['Body area'])) ||
      (f['Exclude gear'] && tags(p.equipment).includes(f['Exclude gear']))
    )
      return false;
    if (!q) return true;
    const text = normalize([p.name, p.description, p.goals, p.trainingType, movements[p.id]].join(' '));
    return words.every((w) => text.includes(w));
  });
  if (q)
    results.sort((a, b) => Number(normalize(b.name).includes(q)) - Number(normalize(a.name).includes(q)));
  return results;
}
export function goalRows(plans: Reference[]) {
  const rows = new Map<string, Reference[]>([
    ['Build Muscle', []],
    ['Improve Fitness', []],
    ['Get Lean', []],
  ]);
  for (const p of plans) {
    const goals = tags(p.goals);
    for (const goal of goals.length ? goals : ['Other programs']) {
      if (!rows.has(goal)) rows.set(goal, []);
      rows.get(goal)!.push(p);
    }
  }
  return [...rows].filter(([, items]) => items.length);
}
