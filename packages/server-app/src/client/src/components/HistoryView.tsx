import React, { useCallback } from 'react';
import { Activity, ArrowLeft, Calendar, Dumbbell, Settings, Smartphone, TrendingUp, Trophy } from 'lucide-react';
import { useSwonalState } from '../hooks/useSwonalState';
import { ProgressionAnalytics } from './ProgressionAnalytics';
import { formatDisplayWeight, getContrastTextColor } from '../utils/units';
import { isBarExerciseId, shownWeight, totalSuffix } from '../utils/barWeight';
import { formatTut, sumTutSeconds } from '../utils/timeUnderTension';

interface HistoryViewProps {
  swonal: ReturnType<typeof useSwonalState>;
}

export const HistoryView: React.FC<HistoryViewProps> = ({ swonal }) => {
  const { users, activeUser, activeUnit, personalRecords, sessions, exercises, switchUser, isSyncHub } = swonal;
  // Stable, so the memoized progression charts don't re-render for it.
  // From the catalog, else (a move it no longer lists, kept by a PR) the move the PR record carries.
  const isBarExercise = useCallback(
    (exerciseId: string) =>
      isBarExerciseId(exercises, exerciseId, personalRecords.find((pr) => pr.exerciseId === exerciseId)?.exercise),
    [exercises, personalRecords]
  );

  return (
    <div
      className="relative swonal-canvas min-h-screen pb-16 overflow-x-hidden transition-colors duration-300"
      style={{ color: 'var(--text-primary)' }}
    >
      <header
        className="sticky top-0 z-20 border-b px-4 py-3"
        style={{ borderColor: 'var(--border-subtle)', backgroundColor: 'var(--bg-dialog)' }}
      >
        <div className="max-w-[1440px] mx-auto flex flex-wrap items-center justify-between gap-3">
          <div className="flex flex-wrap items-center gap-2">
            {!isSyncHub ? (
              <>
                <a
                  href="/kiosk"
                  className="elevated-pill px-3.5 py-2 rounded-xl text-xs font-bold flex items-center gap-1.5 hover:opacity-90"
                >
                  <ArrowLeft size={15} />
                  <span>Kiosk</span>
                </a>
                <a
                  href="/companion"
                  className="elevated-pill px-3.5 py-2 rounded-xl text-xs font-bold flex items-center gap-1.5 hover:opacity-90"
                >
                  <Smartphone size={15} />
                  <span>Companion</span>
                </a>
              </>
            ) : (
              <>
                <a
                  href="/"
                  className="elevated-pill px-3.5 py-2 rounded-xl text-xs font-bold flex items-center gap-1.5 hover:opacity-90"
                >
                  <ArrowLeft size={15} />
                  <span>Hub</span>
                </a>
                <a
                  href="/settings"
                  className="elevated-pill px-3.5 py-2 rounded-xl text-xs font-bold flex items-center gap-1.5 hover:opacity-90"
                >
                  <Settings size={15} />
                  <span>Settings</span>
                </a>
              </>
            )}
            <h1 className="text-lg font-black ml-1 flex items-center gap-2">
              <TrendingUp size={18} style={{ color: 'var(--accent-primary)' }} />
              <span>{activeUser ? `${activeUser.name}'s History & PRs` : 'History & PRs'}</span>
            </h1>
          </div>

          <div className="flex items-center gap-2">
            {users.map((u) => {
              const active = u.id === activeUser?.id;
              return (
                <button
                  key={u.id}
                  type="button"
                  onClick={() => void switchUser(u.id)}
                  className={`flex items-center gap-1.5 px-3 py-1.5 rounded-full text-xs font-bold ${
                    active ? '' : 'elevated-pill opacity-75'
                  }`}
                  style={
                    active
                      ? {
                          backgroundColor: u.accentColor,
                          color: getContrastTextColor(u.accentColor),
                        }
                      : undefined
                  }
                >
                  <span>{u.name}</span>
                </button>
              );
            })}
          </div>
        </div>
      </header>

      <nav
        aria-label="History sections"
        className="flex flex-wrap justify-center gap-x-2 border-b border-[var(--border-subtle)]"
      >
        {[
          { href: '/companion?tab=history', label: 'Muscle Readiness', icon: Activity },
          { href: '#workouts', label: 'Workouts', icon: Calendar },
          { href: '#records', label: 'PRs', icon: Trophy },
          { href: '#analytics', label: 'Analytics', icon: TrendingUp },
        ].map(({ href, label, icon: Icon }) => (
          <a
            key={href}
            href={href}
            className="inline-flex items-center gap-2 border-b-2 border-transparent px-4 py-3.5 text-sm font-bold hover:border-[var(--accent-primary)] focus-visible:outline focus-visible:outline-2 focus-visible:-outline-offset-2 focus-visible:outline-[var(--accent-primary)]"
          >
            <Icon size={17} />
            {label}
          </a>
        ))}
      </nav>
      <main className="max-w-[1440px] mx-auto px-4 pt-6 space-y-6">
        <div id="analytics" className="scroll-mt-24">
          <ProgressionAnalytics
            sessions={sessions}
            personalRecords={personalRecords}
            unit={activeUnit}
            isBarExercise={isBarExercise}
          />
        </div>

        {/* Personal Records */}
        <section id="records" className="surface-card rounded-3xl p-6 space-y-3 scroll-mt-24">
          <div className="flex items-center gap-2">
            <Trophy size={20} style={{ color: 'var(--accent-primary)' }} />
            <h2 className="text-lg font-black">Personal Records ({personalRecords.length})</h2>
          </div>
          {personalRecords.length === 0 ? (
            <p className="text-xs opacity-70 elevated-pill rounded-2xl p-4">
              Complete sets to start tracking Personal Records.
            </p>
          ) : (
            <div className="grid grid-cols-1 sm:grid-cols-2 gap-2.5">
              {personalRecords.map((pr) => {
                // Smart Bar moves show the bar total (per arm x 2): as the catalog has the move now, else as the record does.
                const bar = isBarExerciseId(exercises, pr.exerciseId, pr.exercise);
                return (
                <div
                  key={pr.id}
                  className="elevated-pill rounded-2xl p-3.5 flex items-center justify-between gap-3"
                >
                  <div className="min-w-0">
                    <p className="font-extrabold text-sm truncate">
                      {pr.exercise?.name ?? 'Exercise'}
                    </p>
                    <p className="text-xs opacity-65">{pr.exercise?.muscleGroup}</p>
                  </div>
                  <div className="text-right font-mono tabular-nums shrink-0">
                    <p className="font-black text-sm" style={{ color: 'var(--accent-primary)' }}>
                      {shownWeight(pr.oneRepMaxEst, activeUnit, bar)} {activeUnit}
                      {totalSuffix(bar)} 1RM
                    </p>
                    <p className="text-[11px] opacity-70">
                      Best: {shownWeight(pr.maxWeightLb, activeUnit, bar)} {activeUnit}
                      {totalSuffix(bar)}
                    </p>
                  </div>
                </div>
                );
              })}
            </div>
          )}
        </section>

        {/* Recent Sessions */}
        <section id="workouts" className="surface-card rounded-3xl p-6 space-y-3 scroll-mt-24">
          <div className="flex items-center gap-2">
            <Calendar size={20} style={{ color: 'var(--accent-primary)' }} />
            <h2 className="text-lg font-black">Recent Workout Sessions ({sessions.length})</h2>
          </div>
          {sessions.length === 0 ? (
            <p className="text-xs opacity-70 elevated-pill rounded-2xl p-4">
              No workout sessions logged yet.
            </p>
          ) : (
            <div className="space-y-2.5">
              {sessions.slice(0, 15).map((s) => {
                const tutLabel = formatTut(sumTutSeconds(s.setLogs));
                return (
                <div
                  key={s.id}
                  className="elevated-pill rounded-2xl p-4 flex flex-wrap items-center justify-between gap-3"
                >
                  <div className="flex items-center gap-3 min-w-0">
                    <Dumbbell size={18} style={{ color: 'var(--accent-primary)' }} />
                    <div className="min-w-0">
                      <p className="font-extrabold text-sm truncate">
                        {s.template?.name ?? 'Free Lift Session'}
                      </p>
                      <p className="text-xs opacity-65">
                        {new Date(s.startedAt).toLocaleDateString()} • {s.setLogs?.length ?? 0} sets{tutLabel ? ` • ${tutLabel} TUT` : ''}
                      </p>
                    </div>
                  </div>
                  <span className="font-mono font-black text-sm">
                    {formatDisplayWeight(s.totalVolume ?? 0, activeUnit)} {activeUnit}
                  </span>
                </div>
                );
              })}
            </div>
          )}
        </section>
      </main>
    </div>
  );
};
