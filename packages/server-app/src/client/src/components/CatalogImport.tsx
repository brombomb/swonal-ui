import { ConsoleWorkouts } from './ConsoleWorkouts';
import { readCurrentTemplate } from '../utils/workoutStart';
import { useEffect, useRef, useState } from 'react';
import { Upload } from 'lucide-react';
import type { WorkoutTemplate } from '../types';

const button = 'elevated-pill min-h-12 rounded-xl px-4 py-2 text-sm font-bold disabled:opacity-50';
type Workout = {
  id: string;
  title: string;
  programs: string;
  level?: string;
  area?: string;
  seconds?: number;
};

export function CatalogImport({ disabled, server, onImported }: {
  disabled: boolean;
  server: boolean;
  onImported: () => void;
}) {
  const [file, setFile] = useState<File>();
  const [message, setMessage] = useState('');
  const [uploading, setUploading] = useState(false);
  const input = useRef<HTMLInputElement>(null);
  const request = useRef<AbortController | null>(null);
  useEffect(() => () => request.current?.abort(), []);

  async function upload() {
    if (!file || uploading) return;
    const controller = new AbortController();
    request.current = controller;
    setUploading(true);
    setMessage('Uploading and checking catalog…');
    try {
      const response = await fetch('/api/program-library/import', {
        method: 'POST',
        headers: { 'Content-Type': 'application/octet-stream' },
        body: file,
        signal: controller.signal,
      });
      const result = await response.json();
      if (!response.ok) throw new Error(result.error || 'Catalog import failed.');
      if (controller.signal.aborted) return;
      setMessage(`Added ${result.programs} programs, ${result.workouts} workouts and ${result.movementsAdded} movements.`);
      setFile(undefined);
      if (input.current) input.current.value = '';
      onImported();
    } catch (e) {
      if (!controller.signal.aborted) setMessage(e instanceof Error ? e.message : 'Could not import catalog.');
    } finally {
      if (!controller.signal.aborted) setUploading(false);
    }
  }

  return (
    <details className="rounded-xl border border-current/20 px-3">
      <summary className="cursor-pointer py-3 font-bold"><Upload className="inline mr-2" size={17} />Import catalog</summary>
      <div className="space-y-3 pb-3 text-sm">
        <p>Imports for all profiles. Existing programs, workouts and movements are kept.</p>
        <label className="block">Version 3 catalog (.zip or .db) · up to 128 MiB
          <input type="file" accept=".zip,.db,.sqlite,.sqlite3" ref={input} disabled={uploading}
            className="mt-2 block w-full file:mr-2 file:rounded-xl file:px-3 file:min-h-12"
            onChange={(e) => {
              const selected = e.target.files?.[0];
              const invalid = selected && (selected.size < 512 || selected.size > 128 * 1024 * 1024);
              setMessage(invalid ? 'Choose a valid catalog up to 128 MiB.' : '');
              setFile(invalid ? undefined : selected);
            }} />
        </label>
        <p>Include one database and optional MP4 animations in the ZIP, up to 128 MiB total uncompressed. Animations fill missing demos and replace generic diagrams. Verified V1 demos can upgrade matching legacy clips. Custom media stays in place.</p>
        <button type="button" className={button} onClick={upload} disabled={!file || uploading || disabled}>
          {uploading ? 'Importing…' : server ? 'Import to server' : 'Import to trainer'}
        </button>
        {message && <p role="status">{message}</p>}
      </div>
    </details>
  );
}

export function CatalogWorkouts({ navigation, userId, disabled, queue, beginSelection, onStart }: {
  userId: string;
  disabled: boolean;
  navigation?: {origin:string; back:()=>void; saved:WorkoutTemplate[]};
  queue: boolean;
  beginSelection: () => () => boolean;
  onStart: (template: WorkoutTemplate) => void;
}) {
  const [workouts, setWorkouts] = useState<Workout[]>();
  const [query, setQuery] = useState('');
  const [limit, setLimit] = useState(20);
  const [attempt,retry] = useState(0);
  const [starting, setStarting] = useState('');
  const [error, setError] = useState('');
  const request = useRef<AbortController | null>(null);
  useEffect(() => {
    const controller = new AbortController();
    request.current = controller;
    fetch('/api/program-library/workouts', { signal: controller.signal })
      .then(async (r) => {
        if (!r.ok) throw new Error();
        const data = await r.json();
        if (!controller.signal.aborted) setWorkouts(data);
      })
      .catch(() => { if (!controller.signal.aborted) setError('Could not load catalog workouts.'); });
    return () => controller.abort();
  }, [attempt]);

  async function start(workoutId: string) {
    const current = beginSelection();
    const signal = request.current?.signal;
    if (!signal || signal.aborted) return;
    setStarting(workoutId);
    setError('');
    try {
      const response = await fetch('/api/program-library/workouts', {
        method: 'POST', headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ userId, workoutId }), signal,
      });
      if (!response.ok) throw new Error();
      const template: WorkoutTemplate = await response.json();
      if (!current() || signal.aborted || template.userId !== userId) return;
      const verified = await readCurrentTemplate(userId, template.id, signal, template);
      if (current() && !signal.aborted) onStart(verified);
    } catch {
      if (!signal?.aborted) setError('Could not prepare this workout. Check that its movements are available.');
    } finally {
      if (!signal?.aborted) setStarting('');
    }
  }

  if (navigation) return <ConsoleWorkouts {...navigation} catalog={workouts}
    busy={disabled || !!starting} choose={start} preview={onStart} error={error}
    retry={()=>{setError('');setWorkouts(undefined);retry(n=>n+1);}}/>;

  const search = query.trim().toLowerCase();
  const matches = workouts?.filter((w) =>
    [w.programs, w.title, w.area, w.level].join(' ').toLowerCase().includes(search));
  return (
    <div className="space-y-3">
      <p className="text-sm">Start without enrolling. Only your next scheduled workout counts toward program progress.</p>
      <input className={button + ' w-full'} value={query} aria-label="Search catalog workouts"
        placeholder="Search workout, program, area or level" onChange={(e) => { setQuery(e.target.value); setLimit(20); }} />
      {error && <p role="alert">{error}</p>}
      {!matches && !error && <p>Loading workouts…</p>}
      {matches && <p className="text-sm">{matches.length} workouts</p>}
      {matches?.slice(0, limit).map((w) => (
        <article key={w.id} className="flex flex-wrap items-center gap-2 rounded-xl border border-current/20 p-3">
          <div className="min-w-0 flex-1 basis-44 break-words">
            <p className="text-xs opacity-75">{w.programs}</p>
            <h3 className="font-bold">{w.title}</h3>
            <p className="text-xs">{[w.level, w.area, w.seconds && Math.ceil(w.seconds / 60) + ' min'].filter(Boolean).join(' · ')}</p>
          </div>
          <button type="button" className={button} disabled={disabled || !!starting} onClick={() => start(w.id)}>
            {starting === w.id ? 'Preparing…' : queue ? 'Queue workout' : 'Start workout'}
          </button>
        </article>
      ))}
      {matches && matches.length > limit &&
        <button type="button" className={button} onClick={() => setLimit(limit + 20)}>Show more</button>}
    </div>
  );
}
