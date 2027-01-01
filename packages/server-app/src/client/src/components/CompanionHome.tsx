import React from 'react';
import { Activity, CalendarDays, Dumbbell, Play, Star } from 'lucide-react';

export type HomeDestination = 'remote' | 'calendar' | 'programs' | 'workouts' | 'routines' | 'history';

interface Props {
  name: string;
  syncHub: boolean;
  programs: boolean;
  ongoing: boolean;
  open: (destination: HomeDestination) => void;
}

/** The Sync Hub can send a workout to a trainer, but it never acts as a live remote. */
export function CompanionHome({ name, syncHub, programs, ongoing, open }: Props) {
  function card(destination: HomeDestination, Icon: typeof Play, title: string, detail: string) {
    return <button type="button" className="elevated-pill flex gap-4 items-center text-left p-4 rounded-2xl min-h-24"
      onClick={() => open(destination)}>
      <Icon size={46} className="p-3 rounded-xl shrink-0 bg-[var(--accent-muted)] text-[var(--accent-ink)]"/>
      <span><strong className="block text-lg">{title}</strong>
        <span className="text-sm text-[var(--text-muted)]">{detail}</span></span>
    </button>;
  }
  return <section aria-label="Training home" className="space-y-5">
    <h1 className="text-3xl font-black break-words">Welcome back, {name}</h1>
    <div className="grid gap-3 md:grid-cols-2">
      {!syncHub && card('remote', Dumbbell, ongoing ? 'Return to training' : 'Free Lift',
        ongoing ? 'Resume the trainer remote' : 'Choose a movement on the remote')}
      {programs && card('programs', CalendarDays, 'Programs', 'Training calendar and program library')}
      {programs && card('workouts', Play, 'Workouts', 'Choose a standalone session')}
      {card('routines', Star, 'Saved routines', 'Your custom sessions')}
      {card('history', Activity, 'Progress', 'Strength and activity')}
    </div>
  </section>;
}
