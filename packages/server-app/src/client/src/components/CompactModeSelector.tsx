import React, { useEffect, useRef, useState } from 'react';
import { EXPERIMENTAL_DYNAMIC_MODES, modeSupportsModifier } from '../types';
import { ASSISTS, WEIGHT_MODES, label as modeLabel } from '../utils/modeCombos';
import { isPillLit } from '../utils/modePicks';
import {
  type ModeIconKey,
  iconKeyForPart,
  reduceModeFanoutState,
  resolveCollapsedModeIcons,
} from '../utils/modeIcons';

export function ModeIconSvg({
  icon,
  size = 20,
  className = '',
}: {
  icon: ModeIconKey;
  size?: number;
  className?: string;
}) {
  const common = {
    width: size,
    height: size,
    viewBox: '0 0 24 24',
    fill: 'none',
    'aria-hidden': true as const,
    className,
  };
  switch (icon) {
    case 'standard':
      return (
        <svg {...common}>
          <path d="M2 12h20" stroke="currentColor" strokeWidth="2.2" strokeLinecap="round" />
          <rect x="3.5" y="7.5" width="4.2" height="9" rx="1" fill="currentColor" />
          <rect x="16.3" y="7.5" width="4.2" height="9" rx="1" fill="currentColor" />
          <rect x="7.7" y="9.5" width="3.1" height="5" rx="0.8" fill="currentColor" />
          <rect x="13.2" y="9.5" width="3.1" height="5" rx="0.8" fill="currentColor" />
        </svg>
      );
    case 'eccentric':
      return (
        <svg {...common}>
          <path
            d="M4 6c4 0 7 2.5 8 9v1.5"
            stroke="currentColor"
            strokeWidth="2.2"
            strokeLinecap="round"
            strokeLinejoin="round"
          />
          <path
            d="M8.5 13.5L12 17.2l3.5-3.7"
            stroke="currentColor"
            strokeWidth="2.2"
            strokeLinecap="round"
            strokeLinejoin="round"
          />
          <path d="M5 20h14" stroke="currentColor" strokeWidth="2.2" strokeLinecap="round" />
        </svg>
      );
    case 'chains':
      return (
        <svg {...common}>
          <path
            d="M10.2 13.8a3.8 3.8 0 0 0 5.4 0l3.1-3.1a3.8 3.8 0 0 0-5.4-5.4l-1.5 1.5"
            stroke="currentColor"
            strokeWidth="2.2"
            strokeLinecap="round"
            strokeLinejoin="round"
          />
          <path
            d="M13.8 10.2a3.8 3.8 0 0 0-5.4 0l-3.1 3.1a3.8 3.8 0 0 0 5.4 5.4l1.5-1.5"
            stroke="currentColor"
            strokeWidth="2.2"
            strokeLinecap="round"
            strokeLinejoin="round"
          />
        </svg>
      );
    case 'smart_flex':
      return (
        <svg {...common}>
          <path
            d="M13.5 3L5.5 13h6l-1 8 8-10h-6z"
            stroke="currentColor"
            strokeWidth="2.1"
            strokeLinecap="round"
            strokeLinejoin="round"
          />
        </svg>
      );
    case 'spotter':
      return (
        <svg {...common}>
          <circle cx="12" cy="12" r="7" stroke="currentColor" strokeWidth="2.1" />
          <path
            d="M12 2v3M12 19v3M2 12h3M19 12h3"
            stroke="currentColor"
            strokeWidth="2.1"
            strokeLinecap="round"
          />
          <circle cx="12" cy="12" r="2" fill="currentColor" />
        </svg>
      );
    case 'burnout':
      return (
        <svg {...common}>
          <path
            d="M12 2.5c.4 3.2-2.6 5-2.6 7.8 0 1.4 1.1 2.5 2.4 2.5 1.6 0 2.5-1.2 2.4-2.8 2.4 1.6 3.8 3.9 3.8 6.5 0 3.1-2.7 5.2-6 5.2s-6-2.1-6-5.2c0-3.4 2.5-6.4 6-14z"
            stroke="currentColor"
            strokeWidth="2.1"
            strokeLinecap="round"
            strokeLinejoin="round"
          />
        </svg>
      );
    case 'experimental':
      return (
        <svg {...common}>
          <path
            d="M9 3h6M10 3v5.5L5.2 17.2C4.6 18.4 5.4 19.8 6.8 19.8h10.4c1.4 0 2.2-1.4 1.6-2.6L14 8.5V3"
            stroke="currentColor"
            strokeWidth="2.1"
            strokeLinecap="round"
            strokeLinejoin="round"
          />
          <path d="M7.6 15h8.8" stroke="currentColor" strokeWidth="1.8" strokeLinecap="round" />
        </svg>
      );
  }
}

interface CompactModeSelectorProps {
  activeMode: string;
  modifierPct: number;
  weightEnabled: boolean;
  assistAdds: boolean;
  experimentalModesEnabled: boolean;
  accentTextColor: string;
  variant: 'kiosk' | 'companion';
  onTapModePill: (id: string) => void;
  onSelectExperimentalMode: (modeId: string, defaultPct: number) => void;
  onStepModifierPct: (delta: number) => void;
}

export function CompactModeSelector({
  activeMode,
  modifierPct,
  weightEnabled,
  assistAdds,
  experimentalModesEnabled,
  accentTextColor,
  variant,
  onTapModePill,
  onSelectExperimentalMode,
  onStepModifierPct,
}: CompactModeSelectorProps) {
  const [expanded, setExpanded] = useState(false);
  const rootRef = useRef<HTMLDivElement>(null);

  // Hardware safety: auto-collapse immediately whenever weight engages.
  useEffect(() => {
    if (weightEnabled) {
      setExpanded((prev) => reduceModeFanoutState(prev, 'weight_engaged', true));
    }
  }, [weightEnabled]);

  // Collapse on outside click or Escape key.
  useEffect(() => {
    if (!expanded) return;
    const onPointerDown = (event: PointerEvent) => {
      if (rootRef.current && !rootRef.current.contains(event.target as Node)) {
        setExpanded((prev) => reduceModeFanoutState(prev, 'outside_click', weightEnabled));
      }
    };
    const onKeyDown = (event: KeyboardEvent) => {
      if (event.key === 'Escape') {
        setExpanded((prev) => reduceModeFanoutState(prev, 'dismiss', weightEnabled));
      }
    };
    document.addEventListener('pointerdown', onPointerDown);
    document.addEventListener('keydown', onKeyDown);
    return () => {
      document.removeEventListener('pointerdown', onPointerDown);
      document.removeEventListener('keydown', onKeyDown);
    };
  }, [expanded, weightEnabled]);

  const presentation = resolveCollapsedModeIcons(activeMode, modifierPct);
  const norm = (activeMode || 'standard').toLowerCase();
  const isNonStandard = norm !== 'standard';
  const showModifier = modeSupportsModifier(norm);
  const isKiosk = variant === 'kiosk';

  const handleToggle = () => {
    setExpanded((prev) => reduceModeFanoutState(prev, 'toggle', weightEnabled));
  };

  const handlePickMode = (id: string) => {
    onTapModePill(id);
    setExpanded((prev) => reduceModeFanoutState(prev, 'select_mode', weightEnabled));
  };

  const handlePickExperimental = (id: string, defaultPct: number) => {
    onSelectExperimentalMode(id, defaultPct);
    setExpanded((prev) => reduceModeFanoutState(prev, 'select_mode', weightEnabled));
  };

  return (
    <div ref={rootRef} className={`relative ${isKiosk ? 'flex items-center justify-center' : 'inline-block'}`}>
      <button
        type="button"
        onClick={handleToggle}
        disabled={weightEnabled}
        aria-expanded={expanded}
        aria-haspopup="true"
        aria-label={expanded ? `Collapse lift modes (${presentation.label})` : presentation.ariaLabel}
        title={presentation.label}
        className={`inline-flex items-center justify-center gap-1.5 rounded-2xl font-bold transition min-h-[48px] ${
          isKiosk ? 'min-w-[88px] px-4 py-3' : 'min-w-[76px] px-3.5 py-2.5'
        } ${isNonStandard ? '' : 'elevated-pill hover:opacity-100'} disabled:opacity-60`}
        style={
          isNonStandard
            ? {
                backgroundColor: 'var(--accent-primary)',
                color: accentTextColor,
                boxShadow: isKiosk ? '0 0 18px var(--accent-glow)' : undefined,
              }
            : undefined
        }
      >
        <ModeIconSvg icon={presentation.icons[0]} size={isKiosk ? 24 : 20} />
        {presentation.icons.length > 1 && (
          <>
            <span className="text-xs font-black opacity-80" aria-hidden="true">
              +
            </span>
            <ModeIconSvg icon={presentation.icons[1]} size={isKiosk ? 22 : 18} />
          </>
        )}
        {presentation.modifierBadge && (
          <span className="ml-0.5 font-mono text-xs font-extrabold">{presentation.modifierBadge}</span>
        )}
        <svg
          width={16}
          height={16}
          viewBox="0 0 24 24"
          fill="none"
          aria-hidden="true"
          className={`ml-0.5 opacity-75 transition-transform ${expanded ? 'rotate-180' : ''}`}
        >
          <path
            d="M6 9l6 6 6-6"
            stroke="currentColor"
            strokeWidth="2.4"
            strokeLinecap="round"
            strokeLinejoin="round"
          />
        </svg>
      </button>

      {expanded && !weightEnabled && (
        <div
          role="dialog"
          aria-label="Lift mode selector"
          className={`surface-card rounded-2xl p-3 shadow-2xl border z-30 space-y-2.5 ${
            isKiosk
              ? 'absolute right-0 bottom-full mb-2 w-[360px] max-w-[calc(100vw-2rem)]'
              : 'mt-2 w-full min-w-[280px] max-w-[360px]'
          }`}
          style={{ borderColor: 'var(--border-subtle)' }}
        >
          <div>
            <p className="text-[11px] font-bold uppercase tracking-wider opacity-70 mb-1.5">
              MODE · pick one
            </p>
            <div className="grid grid-cols-4 gap-1.5">
              {WEIGHT_MODES.map((id) => {
                const active = isPillLit(activeMode, id);
                return (
                  <button
                    key={id}
                    type="button"
                    aria-pressed={active}
                    onClick={() => handlePickMode(id)}
                    className={`min-h-[52px] px-1.5 py-2 rounded-xl flex flex-col items-center justify-center gap-1 text-[11px] font-extrabold transition ${
                      active ? '' : 'elevated-pill opacity-85 hover:opacity-100'
                    }`}
                    style={
                      active
                        ? { backgroundColor: 'var(--accent-primary)', color: accentTextColor }
                        : undefined
                    }
                  >
                    <ModeIconSvg icon={iconKeyForPart(id)} size={20} />
                    <span className="leading-none truncate max-w-full">{modeLabel(id)}</span>
                  </button>
                );
              })}
            </div>
          </div>

          <div>
            <p className="text-[11px] font-bold uppercase tracking-wider opacity-70 mb-1.5">
              ASSIST · optional, {assistAdds ? 'adds to mode' : 'replaces mode'}
            </p>
            <div className="grid grid-cols-2 gap-1.5">
              {ASSISTS.map((id) => {
                const active = isPillLit(activeMode, id);
                return (
                  <button
                    key={id}
                    type="button"
                    aria-pressed={active}
                    onClick={() => handlePickMode(id)}
                    className={`min-h-[48px] px-3 py-2 rounded-xl flex items-center justify-center gap-2 text-xs font-extrabold transition ${
                      active ? '' : 'elevated-pill opacity-85 hover:opacity-100'
                    }`}
                    style={
                      active
                        ? { backgroundColor: 'var(--accent-primary)', color: accentTextColor }
                        : undefined
                    }
                  >
                    <ModeIconSvg icon={iconKeyForPart(id)} size={18} />
                    <span>{modeLabel(id)}</span>
                  </button>
                );
              })}
            </div>
          </div>

          {showModifier && (
            <div className="elevated-pill rounded-xl px-3 py-2 flex items-center justify-between gap-2 text-xs">
              <span className="font-bold uppercase tracking-wider opacity-75">Modifier</span>
              <div className="flex items-center gap-2 font-mono font-bold">
                <button
                  type="button"
                  onClick={() => onStepModifierPct(-5)}
                  aria-label="Less extra load"
                  className="surface-card min-w-[48px] min-h-[40px] rounded-lg hover:opacity-85"
                >
                  -5%
                </button>
                <span className="min-w-[44px] text-center" style={{ color: 'var(--accent-ink)' }}>
                  {norm === 'eccentric_reduction' ? '-' : '+'}
                  {modifierPct}%
                </span>
                <button
                  type="button"
                  onClick={() => onStepModifierPct(5)}
                  aria-label="More extra load"
                  className="surface-card min-w-[48px] min-h-[40px] rounded-lg hover:opacity-85"
                >
                  +5%
                </button>
              </div>
            </div>
          )}

          {experimentalModesEnabled && (
            <div className="space-y-1.5 pt-1 border-t" style={{ borderColor: 'var(--border-subtle)' }}>
              <span className="inline-block px-1.5 py-0.5 rounded text-[10px] font-black uppercase tracking-wider bg-amber-500/20 text-amber-400 border border-amber-500/40">
                EXP
              </span>
              <div className="flex flex-wrap gap-1.5">
                {EXPERIMENTAL_DYNAMIC_MODES.map((m) => {
                  const active = norm === m.id;
                  return (
                    <button
                      key={m.id}
                      type="button"
                      title={m.description}
                      onClick={() => handlePickExperimental(m.id, m.defaultPct)}
                      className={`min-h-[40px] px-2.5 py-1.5 rounded-xl text-xs font-bold ${
                        active ? '' : 'elevated-pill opacity-85 border border-amber-500/30'
                      }`}
                      style={
                        active
                          ? { backgroundColor: 'var(--accent-primary)', color: accentTextColor }
                          : undefined
                      }
                    >
                      {m.label}
                    </button>
                  );
                })}
              </div>
            </div>
          )}
        </div>
      )}
    </div>
  );
}
