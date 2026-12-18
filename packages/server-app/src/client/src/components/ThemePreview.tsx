import React, { useId } from 'react';
import { cornerRadius, PreviewPack, previewColors, previewFontStack } from '../utils/themePreview';

/**
 * An approximate HTML mock of the kiosk's workout screen, drawn from a theme pack: the background
 * (canvas, center glow, grid), cards, raised buttons, a quick preferences popup, a dialog, text,
 * borders, the load dial's idle disk with a weight, the music dock and the accent. The parts no pack
 * can change (the WEIGHT OFF pill, the warning banner, the dial's fonts) are drawn from Classic and
 * the fixed safety colors, and outlined when [showLocked] is on.
 */
interface ThemePreviewProps {
  pack: PreviewPack;
  isDark: boolean;
  accentHex: string;
  showLocked: boolean;
}

const MONO = "'JetBrains Mono', ui-monospace, SFMono-Regular, Menlo, monospace";
const INTER = "'Inter', system-ui, -apple-system, 'Segoe UI', Roboto, sans-serif";

function gridImage(color: string, isDark: boolean): string {
  const svg = isDark
    ? `<svg xmlns='http://www.w3.org/2000/svg' width='22' height='22'><path d='M11 8.6v4.8M8.6 11h4.8' stroke='${color}' stroke-width='1' stroke-linecap='square'/></svg>`
    : `<svg xmlns='http://www.w3.org/2000/svg' width='22' height='22'><path d='M22 0H0v22' fill='none' stroke='${color}' stroke-width='1'/></svg>`;
  return `url("data:image/svg+xml,${encodeURIComponent(svg)}")`;
}

const lockedOutline: React.CSSProperties = {
  outline: '2px dashed #FFE600',
  outlineOffset: 2,
  boxShadow: '0 0 0 4px rgba(17, 17, 17, 0.85)',
};

function LockedTag({ children }: { children: React.ReactNode }) {
  return (
    <span
      className="absolute z-10 px-1.5 py-0.5 rounded text-[9px] font-bold whitespace-nowrap"
      style={{ background: '#111', color: '#FFE600', fontFamily: INTER, top: -9, right: 6, boxShadow: '0 0 0 1px #FFE600' }}
    >
      {children}
    </span>
  );
}

export const ThemePreview: React.FC<ThemePreviewProps> = ({ pack, isDark, accentHex, showLocked }) => {
  const c = previewColors(pack, isDark, accentHex);
  const k = c.keys;
  const r = (dp: number) => cornerRadius(dp, pack.corners) * 0.75;
  const font = previewFontStack(pack.fontFamily);

  const bevel = (radiusDp: number): React.CSSProperties => ({
    borderRadius: r(radiusDp),
    border: `1px solid ${k.borderSubtle}`,
    borderTopColor: k.borderTopHighlight,
    borderBottomColor: k.borderBottomFade,
  });
  const card: React.CSSProperties = { ...bevel(18), background: `linear-gradient(180deg, ${k.surfaceTop}, ${k.surfaceBottom})` };
  const raised = (radiusDp = 12): React.CSSProperties => ({
    background: k.elevated,
    border: `1px solid ${k.borderSubtle}`,
    borderRadius: r(radiusDp),
    color: k.textPrimary,
  });

  // The load dial (LoadDialView's proportions), idle at 40 of 200.
  const S = 220;
  const cx = S / 2;
  const ring = S * 0.445;
  const disk = ring * 0.768;
  const sc = ring / 276;
  const ticks: string[] = [];
  for (let i = 0; i < 60; i += 5) {
    const a = ((i * 6 - 90) * Math.PI) / 180;
    const ri = 238 * sc;
    const ro = 250 * sc;
    ticks.push(`M${(cx + ri * Math.cos(a)).toFixed(2)} ${(cx + ri * Math.sin(a)).toFixed(2)}L${(cx + ro * Math.cos(a)).toFixed(2)} ${(cx + ro * Math.sin(a)).toFixed(2)}`);
  }
  const a2 = -Math.PI / 2 + 0.2 * 2 * Math.PI;
  const arc = `M${cx} ${cx - ring}A${ring} ${ring} 0 0 1 ${(cx + ring * Math.cos(a2)).toFixed(2)} ${(cx + ring * Math.sin(a2)).toFixed(2)}`;
  const pillW = 214 * sc * 1.15;
  const pillH = 54 * sc * 1.15;
  // Spaced a little wider than the kiosk's dial so the small labels stay readable here.
  const pillTop = cx + 30;
  const gradId = `disk-${useId().replace(/[^a-zA-Z0-9_-]/g, '')}`;

  return (
    <div
      className="relative overflow-hidden w-full mx-auto select-none"
      style={{
        maxWidth: 360,
        borderRadius: 14,
        backgroundColor: k.canvas,
        backgroundImage: `radial-gradient(circle at 100% 0%, ${c.accentMuted} 0%, transparent 45%), ${gridImage(k.gridLine, isDark)}, radial-gradient(circle at 50% 22%, ${k.canvasCenter} 0%, ${k.canvas} 78%)`,
        boxShadow: '0 0 0 1px rgba(127,127,127,0.35), 0 10px 30px rgba(0,0,0,0.35)',
        color: k.textPrimary,
        fontFamily: font,
      }}
      role="img"
      aria-label={`Preview of ${pack.name || 'this theme'} in ${isDark ? 'dark' : 'light'} mode`}
    >
      <div className="p-3 space-y-2.5">
        {/* Top bar */}
        <div className="flex items-center gap-2 px-2.5 py-2" style={card}>
          <div
            className="flex items-center gap-1.5 pl-1 pr-2.5 py-1"
            style={{ background: c.accentMuted, border: `1.5px solid ${c.accentInk}`, borderRadius: r(12) }}
          >
            <span
              className="w-5 h-5 rounded-full flex items-center justify-center text-[10px] font-black"
              style={{ background: c.accent, color: c.accentText }}
            >
              A
            </span>
            <span className="text-[11px] font-bold">Alex</span>
          </div>
          <div className="px-2.5 py-1 text-[11px] font-bold opacity-75" style={raised(12)}>
            Guest
          </div>
          <div className="flex-1" />
          {['☰', '★'].map((g) => (
            <span key={g} className="w-7 h-7 flex items-center justify-center text-xs" style={{ ...raised(12), color: c.accentInk }}>
              {g}
            </span>
          ))}
        </div>

        {/* Warning banner: fixed safety colors and corners */}
        <div
          className="relative flex items-start gap-2 px-3 py-2"
          style={{
            background: c.warningBg,
            border: `1px solid ${c.warningBorder}`,
            borderRadius: 14 * 0.75,
            fontFamily: 'system-ui, sans-serif',
            ...(showLocked ? lockedOutline : null),
          }}
        >
          {showLocked && <LockedTag>Locked: safety colors</LockedTag>}
          <span aria-hidden className="text-sm leading-none" style={{ color: c.warningText }}>
            ▲
          </span>
          <div className="min-w-0">
            <p className="text-[10px] font-extrabold tracking-wide" style={{ color: c.warningText }}>
              MOTOR STATUS UNKNOWN
            </p>
            <p className="text-[10px] leading-snug" style={{ color: k.textPrimary }}>
              Keep the weight off until you&apos;ve checked.
            </p>
          </div>
        </div>

        {/* Exercise card */}
        <div className="px-3.5 py-3" style={card}>
          <div className="flex items-center gap-2">
            <span
              className="px-2 py-0.5 text-[9px] font-extrabold tracking-wider"
              style={{ background: c.accent, color: c.accentText, borderRadius: 999 }}
            >
              FREE LIFT
            </span>
            <span className="text-[11px] font-semibold" style={{ color: k.textMuted }}>
              Chest
            </span>
          </div>
          <p className="text-lg font-extrabold leading-tight mt-1" style={{ color: k.textPrimary }}>
            Bench Press
          </p>
          <p className="text-[11px] mt-0.5" style={{ color: k.textMuted }}>
            Last time: 3×10 @ 40 lb
          </p>
          <div className="flex items-center gap-2 mt-2">
            <span className="px-2.5 py-1.5 text-[11px] font-bold" style={raised(10)}>
              Routines
            </span>
            <span
              className="px-2.5 py-1.5 text-[11px] font-extrabold"
              style={{ background: c.accent, color: c.accentText, borderRadius: r(10) }}
            >
              Start routine ▶
            </span>
          </div>
        </div>

        {/* The load dial, idle */}
        <div className="relative flex justify-center">
          <svg width={S} height={S} viewBox={`0 0 ${S} ${S}`} aria-hidden style={{ display: 'block', maxWidth: '100%' }}>
            <defs>
              <radialGradient id={gradId} cx="50%" cy="32%" r="64%">
                <stop offset="0" stopColor={k.dialIdleCenter} />
                <stop offset="0.68" stopColor={k.dialIdleMid} />
                <stop offset="1" stopColor={k.dialIdleEdge} />
              </radialGradient>
              <radialGradient id={`${gradId}-spot`} cx="50%" cy="50%" r="50%">
                <stop offset="0" stopColor={c.accentGlow} stopOpacity="0.25" />
                <stop offset="0.7" stopColor={c.accentGlow} stopOpacity="0" />
              </radialGradient>
            </defs>
            <circle cx={cx} cy={cx} r={S / 2} fill={`url(#${gradId}-spot)`} />
            <circle cx={cx} cy={cx} r={ring} fill="none" stroke={k.elevated} strokeWidth={36 * sc} />
            <path d={ticks.join('')} stroke={c.tickMajor} strokeWidth={2.2 * sc * 1.5} strokeLinecap="round" />
            <path d={arc} fill="none" stroke={c.idleArc} strokeWidth={36 * sc} strokeLinecap="round" />
            <circle cx={cx} cy={cx} r={disk} fill={`url(#${gradId})`} stroke={k.borderSubtle} strokeWidth={4 * sc} />
            <text x={cx} y={cx + 6} textAnchor="middle" fill={k.textPrimary} style={{ font: `800 ${120 * sc}px ${MONO}` }}>
              40
            </text>
            <text
              x={cx}
              y={cx + 21}
              textAnchor="middle"
              fill={c.unitLabel}
              style={{ font: `800 ${Math.max(9, 20 * sc)}px ${INTER}`, letterSpacing: 1.4 }}
            >
              TARGET LB
            </text>
            <rect
              x={cx - pillW / 2}
              y={pillTop}
              width={pillW}
              height={pillH}
              rx={pillH / 2}
              fill={c.weightOffBg}
              stroke={c.weightOffBorder}
              strokeWidth={2 * sc}
            />
            <text
              x={cx}
              y={pillTop + pillH / 2}
              dominantBaseline="central"
              textAnchor="middle"
              fill={c.weightOffText}
              style={{ font: `900 ${Math.max(8.5, 18 * sc)}px ${INTER}`, letterSpacing: 1.2 }}
            >
              WEIGHT OFF
            </text>
            {showLocked && (
              <rect
                x={cx - pillW / 2 - 4}
                y={pillTop - 4}
                width={pillW + 8}
                height={pillH + 8}
                rx={pillH / 2 + 4}
                fill="none"
                stroke="#FFE600"
                strokeWidth={2}
                strokeDasharray="5 3"
              />
            )}
          </svg>
          {showLocked && (
            <span
              className="absolute px-1.5 py-0.5 rounded text-[9px] font-bold"
              style={{ background: '#111', color: '#FFE600', fontFamily: INTER, bottom: 2, boxShadow: '0 0 0 1px #FFE600' }}
            >
              Locked: WEIGHT OFF pill and the dial&apos;s fonts
            </span>
          )}
        </div>

        {/* Weight steppers */}
        <div className="flex items-center justify-center gap-1.5">
          {['−5', '−1'].map((t) => (
            <span key={t} className="w-10 h-8 flex items-center justify-center text-sm font-bold" style={{ ...raised(12), fontFamily: MONO }}>
              {t}
            </span>
          ))}
          <span className="px-1 text-[9px] font-bold tracking-wider" style={{ color: k.textMuted, fontFamily: MONO }}>
            5–200 LB
          </span>
          {['+1', '+5'].map((t) => (
            <span key={t} className="w-10 h-8 flex items-center justify-center text-sm font-bold" style={{ ...raised(12), fontFamily: MONO }}>
              {t}
            </span>
          ))}
        </div>

        {/* Symmetry slider with its center notch */}
        <div className="px-3 py-2" style={card}>
          <div className="flex justify-between text-[10px] font-bold">
            <span>FORM SYMMETRY</span>
            <span className="px-1.5" style={{ color: c.accentInk, background: c.accentMuted, borderRadius: r(8) }}>
              BALANCED
            </span>
          </div>
          <div className="relative h-3.5 mt-1.5">
            <div className="absolute inset-x-0 top-[3px] h-2 rounded-full" style={{ background: k.elevated, boxShadow: `inset 0 0 0 1px ${k.borderSubtle}` }} />
            <div className="absolute top-0 h-3.5" style={{ left: 'calc(50% - 0.75px)', width: 1.5, background: k.notchTick }} />
            <div className="absolute top-[4px] h-1.5 w-4 rounded-full" style={{ left: 'calc(52% - 8px)', background: c.accent }} />
          </div>
        </div>

        {/* A solid popup (quick preferences) */}
        <div className="ml-auto w-[72%] px-3 py-2.5 space-y-1.5" style={{ ...bevel(14), background: k.surfaceSolid }}>
          <p className="text-[10px] font-extrabold tracking-wider">SETTINGS</p>
          <div className="flex items-center justify-between gap-2">
            <span className="text-[10px]" style={{ color: k.textMuted }}>
              Brightness
            </span>
            <span className="px-2 py-0.5 text-[10px] font-bold" style={raised(8)}>
              80%
            </span>
          </div>
        </div>

        {/* A dialog over the screen */}
        <div
          className="px-3.5 py-3 space-y-2"
          style={{ ...bevel(16), background: k.dialog, boxShadow: '0 8px 24px rgba(0,0,0,0.35)' }}
        >
          <p className="text-sm font-extrabold">Workout summary</p>
          <p className="text-[11px] leading-snug" style={{ color: k.textMuted }}>
            4 sets · 38 reps · 1,520 lb moved
          </p>
          <div className="flex gap-1.5">
            <span
              className="px-2 py-1 text-[10px] font-bold"
              style={{ background: c.accentMuted, color: c.accentInk, border: `1.5px solid ${c.accentInk}`, borderRadius: r(9) }}
            >
              Selected
            </span>
            <span className="px-2 py-1 text-[10px] font-bold" style={{ ...raised(9), color: k.textMuted }}>
              Other
            </span>
            <span className="flex-1" />
            <span className="px-2.5 py-1 text-[10px] font-extrabold" style={{ background: c.accent, color: c.accentText, borderRadius: r(10) }}>
              Done
            </span>
          </div>
        </div>

        {/* Music dock */}
        <div
          className="flex items-center gap-2 px-3 py-2"
          style={{ ...bevel(18), background: k.secondaryBar }}
        >
          <span className="w-7 h-7 shrink-0" style={{ background: k.elevated, borderRadius: r(8) }} aria-hidden />
          <div className="min-w-0 flex-1">
            <p className="text-[11px] font-bold truncate">Now playing</p>
            <p className="text-[10px] truncate" style={{ color: k.textMuted }}>
              Workout mix
            </p>
          </div>
          <span
            className="w-7 h-7 rounded-full flex items-center justify-center text-[10px]"
            style={{ background: c.accent, color: c.accentText }}
            aria-hidden
          >
            ▶
          </span>
        </div>
      </div>
    </div>
  );
};

export default ThemePreview;
