import React, { useEffect, useState } from 'react';
import { Trophy, Sparkles, X } from 'lucide-react';
import type { PrNotificationItem } from '../utils/prNotifications';
import { getContrastTextColor } from '../utils/units';

interface PrNotificationBannerProps {
  notification: PrNotificationItem | null;
  onDismiss: () => void;
  /** Optional vertical offset class to clear a sticky top header without overlapping the dial. */
  topOffsetClassName?: string;
}

/**
 * Non-blocking Pelotonal-style PR celebration banner pinned to the top/upper stage.
 * Never obstructs the center weight dial or WEIGHT OFF control, respects Swonal CSS theme tokens
 * in both light and dark modes, auto-dismisses, and supports instant tap-to-dismiss.
 */
export const PrNotificationBanner: React.FC<PrNotificationBannerProps> = ({
  notification,
  onDismiss,
  topOffsetClassName = 'top-4',
}) => {
  const [entered, setEntered] = useState(false);

  useEffect(() => {
    if (!notification) {
      setEntered(false);
      return;
    }
    setEntered(false);
    const raf = requestAnimationFrame(() => setEntered(true));
    return () => cancelAnimationFrame(raf);
  }, [notification?.id]);

  if (!notification) return null;

  const accent = notification.accentHex ?? 'var(--accent-primary)';
  const accentText = notification.accentHex
    ? getContrastTextColor(notification.accentHex)
    : 'var(--accent-text, #06090E)';

  return (
    <div
      className={`fixed ${topOffsetClassName} left-1/2 -translate-x-1/2 z-40 pointer-events-none w-[calc(100%-2rem)] max-w-xl px-1`}
      role="status"
      aria-live="polite"
      aria-atomic="true"
    >
      <div
        onClick={onDismiss}
        onKeyDown={(e) => {
          if (e.key === 'Enter' || e.key === ' ' || e.key === 'Escape') {
            e.preventDefault();
            onDismiss();
          }
        }}
        role="button"
        tabIndex={0}
        aria-label={`${notification.badgeText}: ${notification.exerciseName}, ${notification.valueText}, ${notification.deltaText}. Tap to dismiss.`}
        className={`pointer-events-auto relative overflow-hidden rounded-2xl border shadow-2xl cursor-pointer select-none transition-all duration-300 ease-out ${
          entered ? 'opacity-100 translate-y-0 scale-100' : 'opacity-0 -translate-y-4 scale-95'
        }`}
        style={{
          backgroundColor: 'var(--bg-card)',
          borderColor: accent,
          boxShadow: '0 14px 36px rgba(0, 0, 0, 0.35), 0 0 24px var(--accent-glow)',
        }}
      >
        {/* Top accent shimmer bar */}
        <div className="h-1 w-full" style={{ backgroundColor: accent }} />

        <div className="flex items-center gap-3.5 px-4 py-3.5">
          {/* Trophy icon medallion */}
          <div
            className="shrink-0 w-12 h-12 rounded-xl flex items-center justify-center shadow-inner"
            style={{ backgroundColor: accent, color: accentText }}
          >
            <Trophy size={24} strokeWidth={2.4} />
          </div>

          {/* Center: PR type badges, exercise name, previous best */}
          <div className="min-w-0 flex-1">
            <div className="flex flex-wrap items-center gap-1.5 mb-0.5">
              <span
                className="inline-flex items-center gap-1 px-2 py-0.5 rounded-md text-[10px] font-black uppercase tracking-wider"
                style={{ backgroundColor: accent, color: accentText }}
              >
                <Sparkles size={10} />
                {notification.badgeText}
              </span>
              {notification.secondaryBadges.map((badge) => (
                <span
                  key={badge}
                  className="inline-flex items-center px-1.5 py-0.5 rounded-md text-[10px] font-extrabold uppercase tracking-wider border"
                  style={{
                    borderColor: 'var(--border-subtle)',
                    color: 'var(--accent-ink)',
                  }}
                >
                  +{badge}
                </span>
              ))}
              {notification.lifterName && (
                <span
                  className="text-[11px] font-bold uppercase tracking-wide truncate"
                  style={{ color: 'var(--text-muted)' }}
                >
                  · {notification.lifterName}
                </span>
              )}
            </div>

            <div
              className="text-base font-black leading-tight truncate"
              style={{ color: 'var(--text-primary)' }}
            >
              {notification.exerciseName}
            </div>

            {notification.previousBestText && (
              <div
                className="text-xs font-semibold tabular-nums mt-0.5"
                style={{ color: 'var(--text-muted)' }}
              >
                {notification.previousBestText}
              </div>
            )}
          </div>

          {/* Right: New record value + Delta pill */}
          <div className="shrink-0 text-right flex flex-col items-end gap-1">
            <div
              className="text-xl font-mono font-black tabular-nums leading-none"
              style={{ color: 'var(--accent-ink)' }}
            >
              {notification.valueText}
            </div>
            <span
              className="inline-flex items-center px-2.5 py-0.5 rounded-full text-[11px] font-mono font-black tabular-nums tracking-tight"
              style={{ backgroundColor: accent, color: accentText }}
            >
              {notification.deltaText}
            </span>
          </div>

          {/* Subtle close affordance */}
          <span
            aria-hidden="true"
            className="shrink-0 p-1 rounded-lg opacity-55 hover:opacity-100 transition-opacity"
            style={{ color: 'var(--text-muted)' }}
          >
            <X size={16} />
          </span>
        </div>

        {/* Auto-dismiss progress bar */}
        <div className="h-0.5 w-full opacity-25" style={{ backgroundColor: 'var(--border-subtle)' }}>
          <div
            key={notification.id}
            className="h-full origin-left"
            style={{
              backgroundColor: accent,
              width: entered ? '0%' : '100%',
              transition: entered ? `width ${notification.durationMs}ms linear` : 'none',
            }}
          />
        </div>
      </div>
    </div>
  );
};
