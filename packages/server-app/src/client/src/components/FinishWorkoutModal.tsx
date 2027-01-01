import React, { useEffect } from 'react';
import { Check, PauseCircle, Trash2, X } from 'lucide-react';

export interface FinishWorkoutModalProps {
  open: boolean;
  workoutName: string;
  progressText: string;
  weightEnabled: boolean;
  busy: boolean;
  onSave: () => void | Promise<void>;
  onPause: () => void | Promise<void>;
  onDiscard: () => void | Promise<void>;
  onClose: () => void;
}

/**
 * Interstitial modal opened when tapping Finish during an active workout.
 * Hardware safety invariant: automatically closes if resistance engages so
 * WEIGHT OFF is never obstructed.
 */
export const FinishWorkoutModal: React.FC<FinishWorkoutModalProps> = ({
  open,
  workoutName,
  progressText,
  weightEnabled,
  busy,
  onSave,
  onPause,
  onDiscard,
  onClose,
}) => {
  useEffect(() => {
    if (open && weightEnabled) {
      onClose();
    }
  }, [open, weightEnabled, onClose]);

  useEffect(() => {
    if (!open) return;
    const onKeyDown = (e: KeyboardEvent) => {
      if (e.key === 'Escape' && !busy) {
        onClose();
      }
    };
    window.addEventListener('keydown', onKeyDown);
    return () => window.removeEventListener('keydown', onKeyDown);
  }, [open, busy, onClose]);

  if (!open || weightEnabled) return null;

  return (
    <div
      className="fixed inset-0 z-50 flex items-center justify-center p-4 bg-black/70 backdrop-blur-sm"
      role="dialog"
      aria-modal="true"
      aria-labelledby="finish-workout-modal-title"
      onClick={(e) => {
        if (e.target === e.currentTarget && !busy) onClose();
      }}
    >
      <div
        className="w-full max-w-md rounded-3xl surface-card border p-6 shadow-2xl flex flex-col gap-4"
        style={{
          backgroundColor: 'var(--bg-surface)',
          borderColor: 'var(--border-subtle)',
          color: 'var(--text-primary)',
        }}
      >
        <div className="flex items-start justify-between gap-3">
          <div>
            <h2 id="finish-workout-modal-title" className="text-2xl font-black tracking-tight">
              Finish Workout?
            </h2>
            <p className="text-sm opacity-75 mt-1">
              {workoutName}
              {progressText ? ` • ${progressText}` : ''}
            </p>
          </div>
          <button
            type="button"
            onClick={onClose}
            disabled={busy}
            aria-label="Keep lifting"
            className="p-2 rounded-xl elevated-pill hover:opacity-90 disabled:opacity-40"
          >
            <X size={18} />
          </button>
        </div>

        <div className="flex flex-col gap-3 mt-1">
          <button
            type="button"
            disabled={busy}
            onClick={() => void onSave()}
            className="w-full min-h-[60px] px-5 py-3.5 rounded-2xl text-left flex items-center gap-3.5 transition hover:opacity-95 disabled:opacity-40"
            style={{
              backgroundColor: 'var(--accent-primary)',
              color: '#03131A',
            }}
          >
            <Check size={22} className="shrink-0" />
            <div>
              <div className="font-black text-base leading-tight">Save Workout</div>
              <div className="text-xs font-semibold opacity-80 mt-0.5">
                Finish and save this session to your workout history
              </div>
            </div>
          </button>

          <button
            type="button"
            disabled={busy}
            onClick={() => void onPause()}
            className="w-full min-h-[60px] px-5 py-3.5 rounded-2xl text-left elevated-pill flex items-center gap-3.5 transition hover:opacity-90 disabled:opacity-40"
          >
            <PauseCircle size={22} className="shrink-0" style={{ color: 'var(--accent-ink)' }} />
            <div>
              <div className="font-extrabold text-base leading-tight">Resume Later</div>
              <div className="text-xs opacity-75 mt-0.5">
                Pause progress and pick up at this exact set later
              </div>
            </div>
          </button>

          <button
            type="button"
            disabled={busy}
            onClick={() => void onDiscard()}
            className="w-full min-h-[60px] px-5 py-3.5 rounded-2xl text-left border flex items-center gap-3.5 transition hover:opacity-90 disabled:opacity-40"
            style={{
              borderColor: 'rgba(239, 68, 68, 0.45)',
              backgroundColor: 'rgba(239, 68, 68, 0.12)',
              color: '#F87171',
            }}
          >
            <Trash2 size={22} className="shrink-0" />
            <div>
              <div className="font-extrabold text-base leading-tight">Discard Workout</div>
              <div className="text-xs opacity-80 mt-0.5">
                Drop this session without saving to history or streaks
              </div>
            </div>
          </button>
        </div>

        <button
          type="button"
          disabled={busy}
          onClick={onClose}
          className="w-full min-h-[48px] mt-1 px-4 py-2.5 rounded-2xl elevated-pill font-bold text-sm hover:opacity-90 disabled:opacity-40"
        >
          Keep Lifting
        </button>
      </div>
    </div>
  );
};
