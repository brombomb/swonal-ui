import React, { useEffect, useState } from 'react';
import { Activity, CalendarDays, Dumbbell, Play, Search, Star } from 'lucide-react';
import { readPlans } from './TrainingPrograms';
import { calendarDays, dayMs } from '../utils/programCalendar';
import type { useSwonalState } from '../hooks/useSwonalState';

type State = ReturnType<typeof useSwonalState>;
type Plan = Awaited<ReturnType<typeof readPlans>>[number];
type Destination = 'routines' | 'exercises' | 'programs' | 'workouts' | 'calendar' | 'lift';

export function nextProgram(plans: Plan[]) {
  return plans.find(p => p.run?.status === 'active' && p.weeks.flat()[p.completed]);
}

function ProgramCard({ owner, templates, open }: {
  owner: string; templates: State['templates']; open: (id?:string) => void;
}) {
  const [attempt, retry] = useState(0);
  const [result, setResult] = useState<Plan | 'loading' | 'error' | undefined>('loading');
  useEffect(() => {
    const controller = new AbortController();
    readPlans(owner, controller.signal).then(plans => {
      if (!controller.signal.aborted) setResult(nextProgram(plans));
    }).catch(() => { if (!controller.signal.aborted) setResult('error'); });
    return () => controller.abort();
  }, [owner, attempt, templates]);
  if (result === 'loading') return <p data-page-pending role="status">Loading program…</p>;
  if (result === 'error') return <button className="elevated-pill rounded-xl min-h-14 px-6"
    onClick={() => { setResult('loading'); retry(n => n + 1); }}>Could not load program · Retry</button>;
  const ids = result?.weeks.flat() ?? [];
  const next = result && templates.find(t => t.userId === owner && t.id === ids[result.completed]);
  const dates = result ? calendarDays(result) : [];
  const day = result && dates[result.completed];
  const week = result ? result.weeks.findIndex((_,i)=>result.weeks.slice(0,i+1).flat().length>result.completed)+1 : 0;
  const completed = result?.history?.filter(h => !h.skipped).length ?? result?.completed ?? 0;
  return <section className="surface-card rounded-3xl p-6 space-y-4" style={{ border: '1px solid var(--accent-ink)' }}>
    {result && day != null ? <>
      <p className="text-sm font-bold tracking-widest" style={{ color: 'var(--accent-ink)' }}>YOUR CURRENT PROGRAM<span className="float-right rounded-lg border px-6">WEEK {week} / {result.weeks.length}</span></p>
      <button className="leading-tight text-[48px] font-black text-left break-words" onClick={()=>open(result.id)}>{result.name}</button>
      <h3 className="text-3xl leading-tight font-bold break-words">{next?.name ?? 'View scheduled workout'}</h3>
      <div className="grid grid-cols-7 gap-2">
        {Array.from({ length: 7 }, (_, n) => {
          const date = day - ((day + 3) % 7) + n;
          const index = dates.indexOf(date);
          return <div key={date} className="rounded-xl py-4 text-center elevated-pill"
            style={date === day ? { background: 'var(--accent-primary)', color: 'var(--accent-ink-contrast, #101522)' } : undefined}>
            <b>{new Date(date * dayMs).toLocaleDateString(undefined, { weekday: 'short', timeZone: 'UTC' })}</b>
            <div className="text-sm mt-2">{date === day ? 'Next' : index < 0 ? 'Rest' :
              result.history?.[index]?.skipped ? 'Skipped' : index < result.completed ? 'Done' : 'Train'}</div>
          </div>;
        })}
      </div>
      <progress className="w-full" value={completed} max={ids.length} />
      <p>{completed} of {ids.length} workouts completed</p>
    </> : <><h3 className="text-3xl font-bold">Find your next program</h3>
      <p>Choose a training plan or start a session below.</p></>}
    <button onClick={() => open(result?.id)} className="rounded-xl w-full min-h-24 text-[30px] font-black"
      style={{ background: 'var(--accent-primary)', color: 'var(--accent-ink-contrast, #101522)' }}>
      {result ? 'Continue program' : 'Browse programs'}
    </button>
  </section>;
}

export function TrainingHome({swonal,go,ongoing,partner}: {
  swonal: State; go: (destination: Destination) => void; ongoing: boolean; partner: React.ReactNode;
}) {
  const { activeUser, templates, programsAvailable, users } = swonal;
  if (!activeUser) return null;
  const tile = 'elevated-pill rounded-2xl p-5 min-h-48 flex items-center gap-4 text-left';
  const icon = 'p-3 rounded-xl shrink-0 bg-[var(--accent-muted)] text-[var(--accent-ink)]';
  function card(title: string, description: string, Icon: typeof Play, action: Destination) {
    return <button className={tile} onClick={() => go(action)}>
      <Icon className={icon} size={56}/><span><b className="block text-[33px]">{title}</b>
      <span className="text-[24px] text-[var(--text-muted)]">{description}</span></span>
    </button>;
  }
  return <div className="console-home mx-auto max-w-5xl space-y-8">
    <h1 id="library-dialog-title" className="text-[58px] leading-tight font-black break-words">Welcome back, {activeUser.name}</h1>
    {!ongoing && programsAvailable && <ProgramCard key={activeUser.id} owner={activeUser.id} templates={templates}
      open={id => go(id ? 'calendar' : 'programs')}/>}
    <h2 className="text-3xl font-bold">Train your way</h2>
    <div className="grid sm:grid-cols-2 gap-4">
      {card(ongoing ? 'Return to training' : 'Free Lift', 'Open session · Full control', Dumbbell, 'lift')}
        {card('Saved routines', 'Your custom sessions', Star, 'routines')}
        {programsAvailable && card('Programs', 'Browse training plans', CalendarDays, 'programs')}
        {programsAvailable && card('Workouts', 'Choose a session', Play, 'workouts')}
        <div className="col-span-full grid">{card('Exercises', 'Choose an individual movement', Search, 'exercises')}</div>
        <a href="/history" className={tile}><Activity className={icon} size={56}/>
          <span><b className="block text-2xl">Progress</b>Strength and activity</span></a>
      {users.length > 1 && <div className={tile}>{partner}<span>Train with a partner</span></div>}
    </div>
  </div>;
}
