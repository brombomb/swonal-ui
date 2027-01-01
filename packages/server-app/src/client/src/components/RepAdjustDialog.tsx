import React, { useEffect, useRef } from 'react';
import { X } from 'lucide-react';
import { MAX_LOGGED_REPS, repAdjustPresets } from '../utils/setReps';

interface RepAdjustDialogProps {
  open: boolean;
  repCount: number;
  targetReps?: number | null;
  weightEnabled: boolean;
  logPending?: boolean;
  accentTextColor: string;
  onAdjust: (delta: number) => void;
  onClose: () => void;
}

/**
 * Compact tap-to-adjust rep popover for Web Kiosk & Phone Companion.
 * Safety invariant: closes immediately whenever [weightEnabled] becomes true so WEIGHT OFF is never obstructed.
 */
export const RepAdjustDialog: React.FC<RepAdjustDialogProps> = ({
  open,
  repCount,
  targetReps,
  weightEnabled,
  logPending = false,
  accentTextColor,
  onAdjust,
  onClose,
}) => {
  const dialogRef = useRef<HTMLDialogElement>(null);

  useEffect(() => {
    const el = dialogRef.current;
    if (!el) return;
    if (open && !weightEnabled) {
      if (!el.open) el.showModal();
    } else if (el.open) {
      el.close();
      if (open && weightEnabled) onClose();
    }
  }, [open, weightEnabled, onClose]);

  const presets = repAdjustPresets(targetReps);
  const controlsDisabled = weightEnabled || logPending;

  return (
    <dialog
      ref={dialogRef}
      onClose={onClose}
      aria-labelledby="rep-adjust-dialog-title"
      className="rounded-3xl p-6 max-w-sm w-[92vw] border shadow-2xl"
      style={{
        backgroundColor: 'var(--bg-surface-solid)',
        borderColor: 'var(--border-top-highlight)',
        color: 'var(--text-primary)',
      }}
    >
      <div className="flex items-center justify-between mb-4">
        <h2 id="rep-adjust-dialog-title" className="text-lg font-black tracking-tight">
          Adjust Reps
        </h2>
        <button
          type="button"
          onClick={onClose}
          aria-label="Close rep adjuster"
          className="elevated-pill w-10 h-10 rounded-xl flex items-center justify-center"
        >
          <X size={18} />
        </button>
      </div>

      <div className="flex items-center justify-between gap-4 mb-4">
        <button
          type="button"
          disabled={controlsDisabled || repCount <= 0}
          onClick={() => onAdjust(-1)}
          aria-label="Remove a rep from this set"
          className="elevated-pill min-w-[72px] min-h-[56px] rounded-2xl font-mono font-black text-2xl disabled:opacity-35"
        >
          −1
        </button>
        <div className="text-center font-mono tabular-nums">
          <span className="text-5xl font-black leading-none">{repCount}</span>
          {targetReps != null ? (
            <span className="text-xl font-bold opacity-55"> / {targetReps}</span>
          ) : null}
        </div>
        <button
          type="button"
          disabled={controlsDisabled || repCount >= MAX_LOGGED_REPS}
          onClick={() => onAdjust(1)}
          aria-label="Add a rep to this set"
          className="elevated-pill min-w-[72px] min-h-[56px] rounded-2xl font-mono font-black text-2xl disabled:opacity-35"
        >
          +1
        </button>
      </div>

      <div className="grid grid-cols-5 gap-2 mb-4">
        {presets.map((val) => {
          const active = repCount === val;
          return (
            <button
              key={val}
              type="button"
              disabled={controlsDisabled}
              onClick={() => {
                const delta = val - repCount;
                if (delta !== 0) onAdjust(delta);
              }}
              aria-label={`Set completed reps to ${val}`}
              className={`min-h-[48px] rounded-xl font-mono font-black text-base transition disabled:opacity-35 ${
                active ? '' : 'elevated-pill'
              }`}
              style={
                active
                  ? { backgroundColor: 'var(--accent-primary)', color: accentTextColor }
                  : undefined
              }
            >
              {val}
            </button>
          );
        })}
      </div>

      <button
        type="button"
        onClick={onClose}
        className="w-full min-h-[48px] rounded-2xl font-black text-sm"
        style={{ backgroundColor: 'var(--accent-primary)', color: accentTextColor }}
      >
        Done
      </button>
    </dialog>
  );
};
