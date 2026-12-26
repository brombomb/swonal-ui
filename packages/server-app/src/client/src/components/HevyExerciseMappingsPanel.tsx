import React, { useEffect, useMemo, useRef, useState } from 'react';
import {
  AlertTriangle,
  Check,
  ChevronDown,
  RotateCcw,
  Search,
  Sparkles,
  X,
} from 'lucide-react';
import type { Exercise, HevyExerciseMapping, HevyWeightMode } from '../types';
import { isBarMove } from '../utils/barWeight';
import {
  hevyKgToSwonalLb,
  rawHevyLb,
  suggestedWeightModeForSwonalExercise,
  suggestTonalAlternatives,
} from '../utils/hevySuggestions';

export type HevyMappingFilter = 'all' | 'unmapped' | 'off_tonal' | 'overridden';

interface HevyExerciseMappingsPanelProps {
  mappings: HevyExerciseMapping[];
  exercises: Exercise[];
  loading?: boolean;
  accentTextColor: string;
  onMappingsChange: React.Dispatch<React.SetStateAction<HevyExerciseMapping[]>>;
  refreshBootstrap: () => Promise<void>;
  /** Optional header action (e.g., Sync / Settings link when embedded inside /companion). */
  headerAction?: React.ReactNode;
  compact?: boolean;
}

function formatLb(lb: number | null): string {
  if (lb == null || !Number.isFinite(lb) || lb <= 0) return '—';
  return `${lb % 1 === 0 ? lb.toFixed(0) : lb.toFixed(1)} lb`;
}

interface SwonalExerciseComboboxProps {
  valueId: string | null;
  valueName: string | null;
  disabled: boolean;
  exercises: Exercise[];
  suggestions: Exercise[];
  onSelect: (exerciseId: string | null) => void;
}

const SwonalExerciseCombobox: React.FC<SwonalExerciseComboboxProps> = ({
  valueId,
  valueName,
  disabled,
  exercises,
  suggestions,
  onSelect,
}) => {
  const [open, setOpen] = useState(false);
  const [query, setQuery] = useState('');
  const containerRef = useRef<HTMLDivElement>(null);
  const inputRef = useRef<HTMLInputElement>(null);

  useEffect(() => {
    if (!open) return;
    const onPointerDown = (e: PointerEvent) => {
      if (!containerRef.current?.contains(e.target as Node)) {
        setOpen(false);
      }
    };
    const onKeyDown = (e: KeyboardEvent) => {
      if (e.key === 'Escape') setOpen(false);
    };
    document.addEventListener('pointerdown', onPointerDown);
    document.addEventListener('keydown', onKeyDown);
    return () => {
      document.removeEventListener('pointerdown', onPointerDown);
      document.removeEventListener('keydown', onKeyDown);
    };
  }, [open]);

  useEffect(() => {
    if (open) {
      setQuery('');
      setTimeout(() => inputRef.current?.focus(), 0);
    }
  }, [open]);

  const currentEx = useMemo(
    () => (valueId ? exercises.find((e) => e.id === valueId) ?? null : null),
    [exercises, valueId]
  );

  const { filteredSuggestions, filteredOffTonal, filteredOnTonal } = useMemo(() => {
    const q = query.trim().toLowerCase();
    const matches = (ex: Exercise) =>
      !q ||
      ex.name.toLowerCase().includes(q) ||
      ex.muscleGroup.toLowerCase().includes(q) ||
      ex.accessory.toLowerCase().includes(q);
    const sug = suggestions.filter(matches);
    const sugIds = new Set(sug.map((s) => s.id));
    const sorted = [...exercises].sort((a, b) => a.name.localeCompare(b.name));
    return {
      filteredSuggestions: sug,
      filteredOffTonal: sorted.filter((e) => e.place === 'off-tonal' && matches(e)),
      filteredOnTonal: sorted.filter(
        (e) => e.place !== 'off-tonal' && !sugIds.has(e.id) && matches(e)
      ),
    };
  }, [exercises, suggestions, query]);

  const pick = (id: string | null) => {
    setOpen(false);
    onSelect(id);
  };

  return (
    <div ref={containerRef} className="relative">
      <button
        type="button"
        disabled={disabled}
        onClick={() => setOpen((v) => !v)}
        aria-expanded={open}
        className="w-full surface-card px-3 py-2 rounded-xl font-bold text-left flex items-center justify-between gap-2 disabled:opacity-50 border border-white/10"
      >
        <span className="truncate">
          {currentEx ? (
            <>
              {currentEx.name}{' '}
              <span className="opacity-65 font-normal">
                ({currentEx.place === 'off-tonal' ? 'Off-Tonal' : currentEx.accessory})
              </span>
            </>
          ) : valueName ? (
            valueName
          ) : (
            <span className="text-amber-300">Unmapped — pick Swonal movement</span>
          )}
        </span>
        <ChevronDown
          size={14}
          className={`shrink-0 opacity-70 transition-transform ${open ? 'rotate-180' : ''}`}
        />
      </button>

      {open && (
        <div
          className="absolute left-0 right-0 mt-1.5 z-40 rounded-2xl border border-white/15 shadow-2xl overflow-hidden"
          style={{ backgroundColor: 'var(--bg-surface-solid, var(--bg-surface))' }}
        >
          <div className="p-2 border-b border-white/10 flex items-center gap-2">
            <Search size={13} className="opacity-60 shrink-0" />
            <input
              ref={inputRef}
              type="text"
              value={query}
              onChange={(e) => setQuery(e.target.value)}
              placeholder="Search Swonal movements, muscle, or accessory..."
              className="w-full bg-transparent text-xs outline-none"
            />
            {query && (
              <button
                type="button"
                onClick={() => setQuery('')}
                className="opacity-60 hover:opacity-100"
                aria-label="Clear search"
              >
                <X size={13} />
              </button>
            )}
          </div>

          <div className="max-h-64 overflow-y-auto divide-y divide-white/5 text-xs">
            <button
              type="button"
              onClick={() => pick(null)}
              className={`w-full px-3 py-2 text-left hover:bg-white/10 flex items-center justify-between ${
                !valueId ? 'font-black text-amber-300' : 'opacity-75'
              }`}
            >
              <span>Unmapped</span>
              {!valueId && <Check size={13} />}
            </button>

            {filteredSuggestions.length > 0 && (
              <div>
                <p className="px-3 py-1 text-[10px] uppercase font-black opacity-60 tracking-wider">
                  ★ Suggested Tonal Alternatives
                </p>
                {filteredSuggestions.map((ex) => (
                  <button
                    key={`sug-${ex.id}`}
                    type="button"
                    onClick={() => pick(ex.id)}
                    className={`w-full px-3 py-2 text-left hover:bg-white/10 flex items-center justify-between gap-2 ${
                      valueId === ex.id ? 'font-black' : ''
                    }`}
                  >
                    <span className="truncate">
                      {ex.name}{' '}
                      <span className="opacity-60 font-normal">
                        · {ex.accessory} · {ex.muscleGroup}
                      </span>
                    </span>
                    {valueId === ex.id && <Check size={13} style={{ color: 'var(--accent-primary)' }} />}
                  </button>
                ))}
              </div>
            )}

            {filteredOffTonal.length > 0 && (
              <div>
                <p className="px-3 py-1 text-[10px] uppercase font-black opacity-60 tracking-wider">
                  Off-Tonal Moves (Dumbbell / Bodyweight)
                </p>
                {filteredOffTonal.map((ex) => (
                  <button
                    key={ex.id}
                    type="button"
                    onClick={() => pick(ex.id)}
                    className={`w-full px-3 py-2 text-left hover:bg-white/10 flex items-center justify-between gap-2 ${
                      valueId === ex.id ? 'font-black' : ''
                    }`}
                  >
                    <span className="truncate">
                      {ex.name} <span className="opacity-60 font-normal">· Off-Tonal</span>
                    </span>
                    {valueId === ex.id && <Check size={13} style={{ color: 'var(--accent-primary)' }} />}
                  </button>
                ))}
              </div>
            )}

            {filteredOnTonal.length > 0 && (
              <div>
                <p className="px-3 py-1 text-[10px] uppercase font-black opacity-60 tracking-wider">
                  All On-Tonal Moves
                </p>
                {filteredOnTonal.map((ex) => (
                  <button
                    key={ex.id}
                    type="button"
                    onClick={() => pick(ex.id)}
                    className={`w-full px-3 py-2 text-left hover:bg-white/10 flex items-center justify-between gap-2 ${
                      valueId === ex.id ? 'font-black' : ''
                    }`}
                  >
                    <span className="truncate">
                      {ex.name}{' '}
                      <span className="opacity-60 font-normal">
                        · {ex.accessory} · {ex.muscleGroup}
                      </span>
                    </span>
                    {valueId === ex.id && <Check size={13} style={{ color: 'var(--accent-primary)' }} />}
                  </button>
                ))}
              </div>
            )}

            {filteredSuggestions.length === 0 &&
              filteredOffTonal.length === 0 &&
              filteredOnTonal.length === 0 && (
                <p className="px-3 py-4 text-center opacity-60">
                  No Swonal movements matching &ldquo;{query}&rdquo;
                </p>
              )}
          </div>
        </div>
      )}
    </div>
  );
};

export const HevyExerciseMappingsPanel: React.FC<HevyExerciseMappingsPanelProps> = ({
  mappings,
  exercises,
  loading = false,
  accentTextColor,
  onMappingsChange,
  refreshBootstrap,
  headerAction,
  compact = false,
}) => {
  const [searchQuery, setSearchQuery] = useState('');
  const [filter, setFilter] = useState<HevyMappingFilter>('all');
  const [savingIds, setSavingIds] = useState<Set<string>>(() => new Set());
  const [savedBadgeId, setSavedBadgeId] = useState<string | null>(null);
  const [feedback, setFeedback] = useState<{ ok: boolean; text: string } | null>(null);

  const exerciseById = useMemo(
    () => new Map(exercises.map((e) => [e.id, e])),
    [exercises]
  );

  const suggestionsByTemplateId = useMemo(() => {
    const map = new Map<string, Exercise[]>();
    for (const m of mappings) {
      map.set(m.hevyTemplateId, suggestTonalAlternatives(m.hevyTitle, exercises, 4));
    }
    return map;
  }, [mappings, exercises]);

  const counts = useMemo(() => {
    let unmapped = 0;
    let offTonal = 0;
    let overridden = 0;
    for (const m of mappings) {
      if (!m.swonalExerciseId) unmapped++;
      if (m.isOffTonal) offTonal++;
      if (!m.autoMapped) overridden++;
    }
    return { total: mappings.length, unmapped, offTonal, overridden };
  }, [mappings]);

  const filteredMappings = useMemo(() => {
    const q = searchQuery.trim().toLowerCase();
    return mappings.filter((m) => {
      if (filter === 'unmapped' && m.swonalExerciseId) return false;
      if (filter === 'off_tonal' && !m.isOffTonal) return false;
      if (filter === 'overridden' && m.autoMapped) return false;
      if (!q) return true;
      return (
        m.hevyTitle.toLowerCase().includes(q) ||
        m.hevyTemplateId.toLowerCase().includes(q) ||
        (m.swonalExerciseName ?? '').toLowerCase().includes(q)
      );
    });
  }, [mappings, searchQuery, filter]);

  const flashSaved = (id: string) => {
    setSavedBadgeId(id);
    setTimeout(() => {
      setSavedBadgeId((cur) => (cur === id ? null : cur));
    }, 2200);
  };

  const setRowSaving = (id: string, saving: boolean) => {
    setSavingIds((prev) => {
      const next = new Set(prev);
      if (saving) next.add(id);
      else next.delete(id);
      return next;
    });
  };

  const handleUpdateMapping = async (
    hevyTemplateId: string,
    patch: { swonalExerciseId?: string | null; isOffTonal?: boolean; weightMode?: HevyWeightMode }
  ) => {
    setRowSaving(hevyTemplateId, true);
    setFeedback(null);
    try {
      const resp = await fetch(
        `/api/integrations/hevy/mappings/${encodeURIComponent(hevyTemplateId)}`,
        {
          method: 'PUT',
          headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify(patch),
        }
      );
      const data = await resp.json();
      if (!resp.ok) {
        setFeedback({ ok: false, text: data?.error || 'Failed to update mapping.' });
      } else {
        const updated = data as HevyExerciseMapping;
        onMappingsChange((prev) =>
          prev.map((m) => (m.hevyTemplateId === hevyTemplateId ? updated : m))
        );
        flashSaved(hevyTemplateId);
        setFeedback({
          ok: true,
          text: `Saved "${updated.hevyTitle}" → ${updated.swonalExerciseName ?? 'Unmapped'} (${updated.isOffTonal ? 'Off-Tonal' : 'On-Tonal'} · ${updated.weightMode === 'total' ? 'Total ÷ 2' : 'Per-Arm'} → ${formatLb(updated.lastWeightLb)}).`,
        });
        await refreshBootstrap();
      }
    } catch (err) {
      setFeedback({ ok: false, text: err instanceof Error ? err.message : 'Mapping update failed.' });
    } finally {
      setRowSaving(hevyTemplateId, false);
    }
  };

  const handleResetToAuto = async (hevyTemplateId: string) => {
    setRowSaving(hevyTemplateId, true);
    setFeedback(null);
    try {
      const resp = await fetch(
        `/api/integrations/hevy/mappings/${encodeURIComponent(hevyTemplateId)}/reset`,
        { method: 'POST' }
      );
      const data = await resp.json();
      if (!resp.ok) {
        setFeedback({ ok: false, text: data?.error || 'Failed to reset mapping.' });
      } else {
        const updated = data as HevyExerciseMapping;
        onMappingsChange((prev) =>
          prev.map((m) => (m.hevyTemplateId === hevyTemplateId ? updated : m))
        );
        flashSaved(hevyTemplateId);
        setFeedback({
          ok: true,
          text: `Reset "${updated.hevyTitle}" to auto-inferred defaults (${updated.swonalExerciseName ?? 'Unmapped'} · ${updated.isOffTonal ? 'Off-Tonal' : 'On-Tonal'} · ${formatLb(updated.lastWeightLb)}).`,
        });
        await refreshBootstrap();
      }
    } catch (err) {
      setFeedback({ ok: false, text: err instanceof Error ? err.message : 'Reset failed.' });
    } finally {
      setRowSaving(hevyTemplateId, false);
    }
  };

  const handleSelectSwonalExercise = (m: HevyExerciseMapping, nextExerciseId: string | null) => {
    if (!nextExerciseId) {
      void handleUpdateMapping(m.hevyTemplateId, { swonalExerciseId: null });
      return;
    }
    const chosen = exerciseById.get(nextExerciseId);
    if (!chosen) {
      void handleUpdateMapping(m.hevyTemplateId, { swonalExerciseId: nextExerciseId });
      return;
    }
    const chosenIsOffTonal = chosen.place === 'off-tonal';
    const patch: { swonalExerciseId: string; isOffTonal: boolean; weightMode?: HevyWeightMode } = {
      swonalExerciseId: chosen.id,
      isOffTonal: chosenIsOffTonal,
    };
    if (m.isOffTonal && !chosenIsOffTonal) {
      patch.weightMode = suggestedWeightModeForSwonalExercise(chosen, m.weightMode);
    }
    void handleUpdateMapping(m.hevyTemplateId, patch);
  };

  const handlePickTonalAlternative = (m: HevyExerciseMapping, alt: Exercise) => {
    const nextWeightMode = m.isOffTonal
      ? suggestedWeightModeForSwonalExercise(alt, m.weightMode)
      : m.weightMode;
    void handleUpdateMapping(m.hevyTemplateId, {
      swonalExerciseId: alt.id,
      isOffTonal: false,
      weightMode: nextWeightMode,
    });
  };

  return (
    <section
      id="hevy-mappings"
      className={`surface-card rounded-3xl ${compact ? 'p-5' : 'p-6'} space-y-4`}
    >
      <div className="flex flex-wrap items-start justify-between gap-3">
        <div>
          <div className="flex flex-wrap items-center gap-2">
            <h3 className="text-lg font-black">Hevy Exercise Mappings</h3>
            {counts.unmapped > 0 && (
              <button
                type="button"
                onClick={() => setFilter('unmapped')}
                className="px-2.5 py-0.5 rounded-full text-[11px] font-black bg-amber-500/20 text-amber-300 border border-amber-500/45 inline-flex items-center gap-1 hover:bg-amber-500/30"
              >
                <AlertTriangle size={12} />
                <span>{counts.unmapped} Unmapped</span>
              </button>
            )}
          </div>
          <p className="text-xs opacity-70 mt-0.5">
            Link each Hevy <code className="font-mono">exercise_template_id</code> to a Swonal
            movement, toggle <strong>Per-Arm</strong> vs <strong>Total (÷2)</strong>, or mark
            dumbbell/bodyweight moves <strong>Off-Tonal</strong>. Manual overrides are preserved on
            future syncs.
          </p>
        </div>
        {headerAction}
      </div>

      {/* Search & Filter Pills */}
      <div className="flex flex-wrap items-center justify-between gap-2.5">
        <div className="inline-flex flex-wrap items-center gap-1 elevated-pill p-1 rounded-xl text-[11px] font-bold">
          {(
            [
              { id: 'all', label: `All (${counts.total})`, alert: false },
              { id: 'unmapped', label: `Unmapped (${counts.unmapped})`, alert: counts.unmapped > 0 },
              { id: 'off_tonal', label: `Off-Tonal (${counts.offTonal})`, alert: false },
              { id: 'overridden', label: `Overridden (${counts.overridden})`, alert: false },
            ] as const
          ).map((f) => {
            const active = filter === f.id;
            return (
              <button
                key={f.id}
                type="button"
                onClick={() => setFilter(f.id)}
                className={`px-2.5 py-1 rounded-lg transition-all inline-flex items-center gap-1 ${
                  active
                    ? 'shadow-sm'
                    : f.alert
                      ? 'text-amber-300 hover:opacity-100'
                      : 'opacity-75 hover:opacity-100'
                }`}
                style={
                  active
                    ? { backgroundColor: 'var(--accent-primary)', color: accentTextColor }
                    : undefined
                }
              >
                {f.alert && !active && <AlertTriangle size={11} />}
                <span>{f.label}</span>
              </button>
            );
          })}
        </div>

        <div className="elevated-pill px-3 py-1.5 rounded-xl flex items-center gap-2 min-w-[200px] flex-1 sm:flex-initial">
          <Search size={13} className="opacity-60 shrink-0" />
          <input
            type="search"
            value={searchQuery}
            onChange={(e) => setSearchQuery(e.target.value)}
            placeholder="Search Hevy or Swonal move..."
            className="w-full bg-transparent text-xs outline-none"
          />
        </div>
      </div>

      {feedback && (
        <p
          className={`text-xs font-bold flex items-center gap-1.5 ${
            feedback.ok ? 'text-emerald-400' : 'text-rose-400'
          }`}
        >
          {feedback.ok ? <Check size={14} /> : <AlertTriangle size={14} />}
          <span>{feedback.text}</span>
        </p>
      )}

      {loading ? (
        <p className="text-xs opacity-65 py-6 text-center">Loading Hevy exercise mappings...</p>
      ) : filteredMappings.length === 0 ? (
        <div className="elevated-pill rounded-2xl p-5 text-xs opacity-75 text-center">
          {mappings.length === 0
            ? 'No Hevy exercises synced yet. Configure your Hevy Pro API key and run "Sync from Hevy" to populate mappings.'
            : 'No exercise mappings match your current filter.'}
        </div>
      ) : (
        <div className="space-y-3">
          {filteredMappings.map((m) => {
            const busy = savingIds.has(m.hevyTemplateId);
            const justSaved = savedBadgeId === m.hevyTemplateId;
            const suggestions = suggestionsByTemplateId.get(m.hevyTemplateId) ?? [];
            const linkedEx = m.swonalExerciseId ? exerciseById.get(m.swonalExerciseId) ?? null : null;
            const isBar = isBarMove(linkedEx);
            const rawLb = rawHevyLb(m.lastWeightKg);
            const previewPerArmLb = hevyKgToSwonalLb(m.lastWeightKg, m.weightMode, m.isOffTonal);
            const isUnmapped = !m.swonalExerciseId;

            return (
              <div
                key={m.hevyTemplateId}
                className={`elevated-pill rounded-2xl p-4 space-y-3 text-xs border ${
                  isUnmapped ? 'border-amber-500/45' : 'border-transparent'
                }`}
              >
                {/* Row Header: Hevy Title + Status Badges + Reset to Auto */}
                <div className="flex flex-wrap items-start justify-between gap-2">
                  <div className="min-w-0 space-y-1">
                    <div className="flex flex-wrap items-center gap-1.5">
                      <p className="font-black text-sm">{m.hevyTitle}</p>
                      <span className="font-mono text-[10px] px-2 py-0.5 rounded-md surface-card opacity-75">
                        {m.hevyTemplateId}
                      </span>
                      {m.hevyEquipment && (
                        <span className="text-[10px] uppercase font-bold px-2 py-0.5 rounded-md surface-card opacity-75">
                          {m.hevyEquipment}
                        </span>
                      )}
                      {isUnmapped ? (
                        <span className="text-[10px] uppercase font-bold px-2 py-0.5 rounded-md bg-amber-500/20 text-amber-300">
                          Unmapped
                        </span>
                      ) : (
                        <span
                          className={`text-[10px] uppercase font-bold px-2 py-0.5 rounded-md ${
                            m.isOffTonal
                              ? 'bg-amber-500/20 text-amber-300'
                              : 'bg-cyan-500/15 text-cyan-300'
                          }`}
                        >
                          {m.isOffTonal ? 'Off-Tonal' : 'On-Tonal'}
                        </span>
                      )}
                      <span
                        className={`text-[10px] uppercase font-bold px-2 py-0.5 rounded-md ${
                          m.autoMapped
                            ? 'surface-card opacity-65'
                            : 'bg-emerald-500/15 text-emerald-400'
                        }`}
                      >
                        {m.autoMapped ? 'Auto' : 'Overridden'}
                      </span>
                      {justSaved && (
                        <span className="text-[10px] uppercase font-bold px-2 py-0.5 rounded-md bg-emerald-500/25 text-emerald-300 inline-flex items-center gap-1">
                          <Check size={10} />
                          <span>Saved</span>
                        </span>
                      )}
                    </div>

                    {/* Live Weight Conversion Preview */}
                    <p className="text-[11px] opacity-80 font-mono">
                      {m.lastWeightKg != null && rawLb != null && previewPerArmLb != null ? (
                        <>
                          Hevy {m.lastWeightKg.toFixed(1)} kg ({formatLb(rawLb)})
                          {m.weightMode === 'total' ? ' ÷ 2' : ' × 1'} →{' '}
                          <strong style={{ color: 'var(--accent-primary)' }}>
                            {formatLb(previewPerArmLb)}
                            {m.isOffTonal ? ' target' : ' / arm'}
                          </strong>
                          {!m.isOffTonal && isBar ? (
                            <span className="opacity-75">
                              {' '}
                              ({formatLb(previewPerArmLb * 2)} bar total)
                            </span>
                          ) : null}
                        </>
                      ) : (
                        <span className="opacity-70">Bodyweight / Timed (no logged weight)</span>
                      )}
                    </p>
                  </div>

                  {!m.autoMapped && (
                    <button
                      type="button"
                      disabled={busy}
                      onClick={() => void handleResetToAuto(m.hevyTemplateId)}
                      className="surface-card px-2.5 py-1.5 rounded-xl text-[11px] font-bold opacity-80 hover:opacity-100 inline-flex items-center gap-1 shrink-0 disabled:opacity-50"
                      title="Reset to locally auto-inferred Swonal exercise, Off-Tonal flag, and weight mode"
                    >
                      <RotateCcw size={11} />
                      <span>Reset to Auto</span>
                    </button>
                  )}
                </div>

                {/* Quick Pick Chips: Do Off-Tonal + Suggested Tonal Alternatives */}
                {suggestions.length > 0 && (
                  <div className="flex flex-wrap items-center gap-1.5">
                    <span className="text-[10px] uppercase font-bold opacity-65 inline-flex items-center gap-1 mr-0.5">
                      <Sparkles size={11} style={{ color: 'var(--accent-primary)' }} />
                      <span>Quick pick:</span>
                    </span>
                    <button
                      type="button"
                      disabled={busy}
                      onClick={() => {
                        if (!m.isOffTonal) {
                          void handleUpdateMapping(m.hevyTemplateId, { isOffTonal: true });
                        }
                      }}
                      className={`px-2.5 py-1 rounded-lg font-bold text-[11px] border transition-all disabled:opacity-50 ${
                        m.isOffTonal
                          ? 'bg-amber-500/20 text-amber-300 border-amber-500/50'
                          : 'surface-card opacity-80 hover:opacity-100 border-transparent'
                      }`}
                    >
                      {m.isOffTonal ? '✓ Off-Tonal' : 'Off-Tonal'}
                    </button>
                    {suggestions.map((alt) => {
                      const selected = !m.isOffTonal && m.swonalExerciseId === alt.id;
                      return (
                        <button
                          key={alt.id}
                          type="button"
                          disabled={busy}
                          onClick={() => handlePickTonalAlternative(m, alt)}
                          className={`px-2.5 py-1 rounded-lg font-bold text-[11px] border transition-all disabled:opacity-50 ${
                            selected
                              ? 'border-transparent shadow-sm'
                              : 'surface-card opacity-85 hover:opacity-100 border-transparent'
                          }`}
                          style={
                            selected
                              ? {
                                  backgroundColor: 'var(--accent-primary)',
                                  color: accentTextColor,
                                }
                              : undefined
                          }
                        >
                          {selected ? '✓ ' : ''}
                          {alt.name}{' '}
                          <span className="opacity-70 font-normal">· {alt.accessory}</span>
                        </button>
                      );
                    })}
                  </div>
                )}

                {/* Inline Controls: Searchable Swonal Movement Picker | Off-Tonal | Per-Arm / Total (÷2) */}
                <div className="grid grid-cols-1 md:grid-cols-12 gap-2.5 items-end">
                  <div className="md:col-span-6 space-y-1">
                    <span className="text-[10px] uppercase font-bold opacity-65 block">
                      Swonal Movement
                    </span>
                    <SwonalExerciseCombobox
                      valueId={m.swonalExerciseId}
                      valueName={m.swonalExerciseName}
                      disabled={busy}
                      exercises={exercises}
                      suggestions={suggestions}
                      onSelect={(id) => handleSelectSwonalExercise(m, id)}
                    />
                  </div>

                  <div className="md:col-span-3 space-y-1">
                    <span className="text-[10px] uppercase font-bold opacity-65 block">
                      Weight Mode
                    </span>
                    <div className="grid grid-cols-2 gap-1 surface-card p-1 rounded-xl">
                      {(['per_arm', 'total'] as const).map((mode) => {
                        const active = m.weightMode === mode;
                        return (
                          <button
                            key={mode}
                            type="button"
                            disabled={busy}
                            onClick={() => {
                              if (!active) {
                                void handleUpdateMapping(m.hevyTemplateId, { weightMode: mode });
                              }
                            }}
                            className={`py-1.5 px-2 rounded-lg font-black text-[11px] transition-all disabled:opacity-50 ${
                              active ? 'shadow-sm' : 'opacity-65 hover:opacity-100'
                            }`}
                            style={
                              active
                                ? {
                                    backgroundColor: 'var(--accent-primary)',
                                    color: accentTextColor,
                                  }
                                : undefined
                            }
                          >
                            {mode === 'per_arm' ? 'Per-Arm' : 'Total (÷2)'}
                          </button>
                        );
                      })}
                    </div>
                  </div>

                  <div className="md:col-span-3 space-y-1">
                    <span className="text-[10px] uppercase font-bold opacity-65 block">
                      Off-Tonal
                    </span>
                    <button
                      type="button"
                      disabled={busy}
                      onClick={() =>
                        void handleUpdateMapping(m.hevyTemplateId, {
                          isOffTonal: !m.isOffTonal,
                        })
                      }
                      className={`w-full px-3 py-2 rounded-xl font-black text-xs border transition-all disabled:opacity-50 ${
                        m.isOffTonal
                          ? 'bg-amber-500/20 text-amber-300 border-amber-500/45'
                          : 'surface-card opacity-90 border-transparent'
                      }`}
                    >
                      {m.isOffTonal ? 'Off-Tonal (DB/BW)' : 'On-Tonal Cables'}
                    </button>
                  </div>
                </div>
              </div>
            );
          })}
        </div>
      )}
    </section>
  );
};
