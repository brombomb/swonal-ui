import React, { useCallback, useEffect, useMemo, useState } from 'react';
import { Check, Download, Key, RefreshCw, ShieldCheck, Sparkles, Trash2 } from 'lucide-react';
import type {
  Exercise,
  HevyExerciseMapping,
  HevyStatus,
  HevyWeightMode,
  UserProfile,
} from '../types';
import {
  suggestedWeightModeForSwonalExercise,
  suggestTonalAlternatives,
} from '../utils/hevySuggestions';

interface HevySettingsSectionProps {
  users: UserProfile[];
  activeUser: UserProfile | null;
  exercises: Exercise[];
  accentTextColor: string;
  refreshBootstrap: () => Promise<void>;
}

const KG_TO_LB = 1 / 0.45359237;

function formatRawLb(kg: number | null): string {
  if (kg == null || !Number.isFinite(kg) || kg <= 0) return '—';
  const lb = Math.round(kg * KG_TO_LB * 10) / 10;
  return `${lb % 1 === 0 ? lb.toFixed(0) : lb.toFixed(1)} lb`;
}

function formatWeightLb(lb: number | null): string {
  if (lb == null || !Number.isFinite(lb) || lb <= 0) return '—';
  return `${lb % 1 === 0 ? lb.toFixed(0) : lb.toFixed(1)} lb`;
}

export const HevySettingsSection: React.FC<HevySettingsSectionProps> = ({
  users,
  activeUser,
  exercises,
  accentTextColor,
  refreshBootstrap,
}) => {
  const [status, setStatus] = useState<HevyStatus | null>(null);
  const [mappings, setMappings] = useState<HevyExerciseMapping[]>([]);
  const [loading, setLoading] = useState(true);
  const [apiKeyDraft, setApiKeyDraft] = useState('');
  const [savingKey, setSavingKey] = useState(false);
  const [syncing, setSyncing] = useState(false);
  const [targetUserId, setTargetUserId] = useState<string>(activeUser?.id ?? users[0]?.id ?? '');
  const [searchQuery, setSearchQuery] = useState('');
  const [placeFilter, setPlaceFilter] = useState<'all' | 'off_tonal' | 'on_tonal'>('all');
  const [savingMappingId, setSavingMappingId] = useState<string | null>(null);
  const [feedback, setFeedback] = useState<{ ok: boolean; text: string } | null>(null);

  useEffect(() => {
    if (!targetUserId && (activeUser?.id || users[0]?.id)) {
      setTargetUserId(activeUser?.id ?? users[0]?.id ?? '');
    }
  }, [activeUser?.id, users, targetUserId]);

  const loadHevyData = useCallback(async () => {
    setLoading(true);
    try {
      const [statusRes, mapRes] = await Promise.all([
        fetch('/api/integrations/hevy/status'),
        fetch('/api/integrations/hevy/mappings'),
      ]);
      if (statusRes.ok) {
        setStatus((await statusRes.json()) as HevyStatus);
      }
      if (mapRes.ok) {
        setMappings((await mapRes.json()) as HevyExerciseMapping[]);
      }
    } catch {
      // leave previous state visible
    } finally {
      setLoading(false);
    }
  }, []);

  useEffect(() => {
    void loadHevyData();
  }, [loadHevyData]);

  const exerciseById = useMemo(
    () => new Map(exercises.map((e) => [e.id, e])),
    [exercises]
  );

  const { offTonalExercises, onTonalExercises } = useMemo(() => {
    const sorted = [...exercises].sort((a, b) => a.name.localeCompare(b.name));
    return {
      offTonalExercises: sorted.filter((e) => e.place === 'off-tonal'),
      onTonalExercises: sorted.filter((e) => e.place !== 'off-tonal'),
    };
  }, [exercises]);

  const suggestionsByTemplateId = useMemo(() => {
    const map = new Map<string, Exercise[]>();
    for (const m of mappings) {
      map.set(m.hevyTemplateId, suggestTonalAlternatives(m.hevyTitle, exercises, 4));
    }
    return map;
  }, [mappings, exercises]);

  const filteredMappings = useMemo(() => {
    const q = searchQuery.trim().toLowerCase();
    return mappings.filter((m) => {
      if (placeFilter === 'off_tonal' && !m.isOffTonal) return false;
      if (placeFilter === 'on_tonal' && m.isOffTonal) return false;
      if (!q) return true;
      return (
        m.hevyTitle.toLowerCase().includes(q) ||
        m.hevyTemplateId.toLowerCase().includes(q) ||
        (m.swonalExerciseName ?? '').toLowerCase().includes(q)
      );
    });
  }, [mappings, searchQuery, placeFilter]);

  const offTonalCount = useMemo(
    () => mappings.filter((m) => m.isOffTonal).length,
    [mappings]
  );

  const handleSaveApiKey = async (e: React.FormEvent) => {
    e.preventDefault();
    const key = apiKeyDraft.trim();
    if (!key) {
      setFeedback({ ok: false, text: 'Enter your Hevy Pro API key first.' });
      return;
    }
    setSavingKey(true);
    setFeedback(null);
    try {
      const resp = await fetch('/api/integrations/hevy/config', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ apiKey: key }),
      });
      const data = await resp.json();
      if (!resp.ok) {
        setFeedback({ ok: false, text: data?.error || 'Could not save Hevy API key.' });
      } else {
        setStatus(data as HevyStatus);
        setApiKeyDraft('');
        setFeedback({ ok: true, text: 'Hevy API key saved locally (encrypted at rest on Tonal).' });
      }
    } catch (err) {
      setFeedback({ ok: false, text: err instanceof Error ? err.message : 'Failed to save API key.' });
    } finally {
      setSavingKey(false);
    }
  };

  const handleClearApiKey = async () => {
    setSavingKey(true);
    setFeedback(null);
    try {
      const resp = await fetch('/api/integrations/hevy/config', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ clearApiKey: true }),
      });
      if (resp.ok) {
        setStatus((await resp.json()) as HevyStatus);
        setApiKeyDraft('');
        setFeedback({ ok: true, text: 'Hevy API key cleared.' });
      }
    } catch {
      setFeedback({ ok: false, text: 'Failed to clear Hevy API key.' });
    } finally {
      setSavingKey(false);
    }
  };

  const handleSyncFromHevy = async () => {
    const uid = targetUserId || activeUser?.id || users[0]?.id;
    if (!uid) {
      setFeedback({ ok: false, text: 'Select a target lifter before syncing.' });
      return;
    }
    setSyncing(true);
    setFeedback(null);
    try {
      const resp = await fetch('/api/integrations/hevy/sync', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ userId: uid }),
      });
      const data = await resp.json();
      if (!resp.ok) {
        setFeedback({ ok: false, text: data?.error || 'Hevy sync failed.' });
        void loadHevyData();
      } else {
        if (data.status) setStatus(data.status as HevyStatus);
        if (Array.isArray(data.mappings)) setMappings(data.mappings as HevyExerciseMapping[]);
        const s = data.summary;
        setFeedback({
          ok: true,
          text: `Synced ${s?.routinesSynced ?? 0} routine(s) (${s?.routinesCreated ?? 0} new, ${s?.routinesUpdated ?? 0} updated), scanned ${s?.workoutsScanned ?? 0} recent workout(s), and applied ${s?.weightsApplied ?? 0} default weight(s).`,
        });
        await refreshBootstrap();
      }
    } catch (err) {
      setFeedback({ ok: false, text: err instanceof Error ? err.message : 'Hevy sync request failed.' });
    } finally {
      setSyncing(false);
    }
  };

  const handleUpdateMapping = async (
    hevyTemplateId: string,
    patch: { swonalExerciseId?: string | null; isOffTonal?: boolean; weightMode?: HevyWeightMode }
  ) => {
    setSavingMappingId(hevyTemplateId);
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
        setMappings((prev) =>
          prev.map((m) => (m.hevyTemplateId === hevyTemplateId ? updated : m))
        );
        setFeedback({
          ok: true,
          text: `Updated "${updated.hevyTitle}" → ${updated.swonalExerciseName ?? 'Unmapped'} (${updated.isOffTonal ? 'Off-Tonal' : 'On-Tonal'} · ${updated.weightMode === 'total' ? 'Total ÷ 2' : 'Per Arm'} → ${formatWeightLb(updated.lastWeightLb)}).`,
        });
        await refreshBootstrap();
      }
    } catch (err) {
      setFeedback({ ok: false, text: err instanceof Error ? err.message : 'Mapping update failed.' });
    } finally {
      setSavingMappingId(null);
    }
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

  const handleSelectSwonalExercise = (m: HevyExerciseMapping, nextExerciseId: string) => {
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

  return (
    <div className="space-y-6">
      {/* API Key & Sync Card */}
      <section className="surface-card rounded-3xl p-6 space-y-5">
        <div className="flex flex-wrap items-start justify-between gap-3">
          <div className="flex items-center gap-2.5">
            <Download size={22} style={{ color: 'var(--accent-primary)' }} />
            <div>
              <div className="flex flex-wrap items-center gap-2">
                <h2 className="text-xl font-black">Hevy Pro Read-Only Sync</h2>
                <span className="px-2.5 py-0.5 rounded-full text-[10px] font-bold uppercase bg-cyan-500/15 text-cyan-300 border border-cyan-500/35 inline-flex items-center gap-1">
                  <ShieldCheck size={11} />
                  <span>GET Only · No Writes</span>
                </span>
                {status?.configured ? (
                  <span className="px-2.5 py-0.5 rounded-full text-[10px] font-bold uppercase bg-emerald-500/15 text-emerald-400 border border-emerald-500/35">
                    API Key Saved
                  </span>
                ) : (
                  <span className="px-2.5 py-0.5 rounded-full text-[10px] font-bold uppercase bg-amber-500/15 text-amber-300 border border-amber-500/35">
                    Not Configured
                  </span>
                )}
              </div>
              <p className="text-xs opacity-70 mt-0.5">
                Pulls your Hevy routines and latest logged exercise weights from{' '}
                <code className="font-mono">https://api.hevyapp.com</code> so starting a Hevy
                routine on Tonal automatically sets each exercise&apos;s default weight.
              </p>
            </div>
          </div>
        </div>

        {/* Local API Key Form */}
        <form onSubmit={handleSaveApiKey} className="space-y-2.5 text-xs">
          <label className="block space-y-1 font-bold">
            <span className="opacity-70 uppercase flex items-center gap-1.5">
              <Key size={12} />
              <span>Hevy Pro API Key (sent via api-key header)</span>
            </span>
            <div className="flex flex-wrap items-center gap-2">
              <input
                type="password"
                autoComplete="off"
                value={apiKeyDraft}
                onChange={(e) => setApiKeyDraft(e.target.value)}
                placeholder={
                  status?.configured
                    ? 'Saved locally — paste a new key to replace'
                    : 'Paste your Hevy Pro API key'
                }
                className="flex-1 min-w-[220px] elevated-pill px-4 py-2.5 rounded-xl font-mono text-sm outline-none"
              />
              <button
                type="submit"
                disabled={savingKey}
                className="px-4 py-2.5 rounded-xl font-black text-xs disabled:opacity-50"
                style={{ backgroundColor: 'var(--accent-primary)', color: accentTextColor }}
              >
                {savingKey ? 'Saving...' : 'Save API Key'}
              </button>
              {status?.configured && (
                <button
                  type="button"
                  disabled={savingKey}
                  onClick={() => void handleClearApiKey()}
                  className="elevated-pill px-3 py-2.5 rounded-xl text-xs font-bold text-rose-400 inline-flex items-center gap-1 disabled:opacity-50"
                >
                  <Trash2 size={13} />
                  <span>Clear</span>
                </button>
              )}
            </div>
          </label>
        </form>

        {/* Sync Controls */}
        <div className="elevated-pill rounded-2xl p-4 space-y-3">
          <div className="flex flex-wrap items-center justify-between gap-3">
            <div className="flex flex-wrap items-center gap-2 text-xs">
              <span className="font-bold opacity-75">Sync routines for lifter:</span>
              <select
                aria-label="Target lifter for Hevy sync"
                value={targetUserId}
                onChange={(e) => setTargetUserId(e.target.value)}
                className="surface-card px-3 py-1.5 rounded-xl font-bold outline-none"
              >
                {users.map((u) => (
                  <option key={u.id} value={u.id}>
                    {u.name}
                  </option>
                ))}
              </select>
            </div>
            <button
              type="button"
              disabled={!status?.configured || syncing}
              onClick={() => void handleSyncFromHevy()}
              className="px-5 py-2.5 rounded-xl font-black text-sm inline-flex items-center gap-2 disabled:opacity-50"
              style={{ backgroundColor: 'var(--accent-primary)', color: accentTextColor }}
            >
              <RefreshCw size={15} className={syncing ? 'animate-spin' : ''} />
              <span>{syncing ? 'Syncing from Hevy...' : 'Sync from Hevy'}</span>
            </button>
          </div>

          {status?.lastSyncedAt && (
            <div className="grid grid-cols-2 sm:grid-cols-4 gap-2 text-[11px]">
              <div className="surface-card rounded-xl px-3 py-2">
                <p className="opacity-60 uppercase font-bold">Last Sync</p>
                <p className="font-mono font-bold truncate">
                  {new Date(status.lastSyncedAt).toLocaleString()}
                </p>
              </div>
              <div className="surface-card rounded-xl px-3 py-2">
                <p className="opacity-60 uppercase font-bold">Synced Routines</p>
                <p className="font-mono font-black text-sm">{status.syncedRoutineCount}</p>
              </div>
              <div className="surface-card rounded-xl px-3 py-2">
                <p className="opacity-60 uppercase font-bold">Mapped Moves</p>
                <p className="font-mono font-black text-sm">{status.mappingCount}</p>
              </div>
              <div className="surface-card rounded-xl px-3 py-2">
                <p className="opacity-60 uppercase font-bold">Weights Applied</p>
                <p className="font-mono font-black text-sm">
                  {status.lastSyncSummary?.weightsApplied ?? 0}
                </p>
              </div>
            </div>
          )}

          {status?.lastError && (
            <p className="text-xs font-bold text-rose-400">Last error: {status.lastError}</p>
          )}
        </div>

        {feedback && (
          <p
            className={`text-xs font-bold flex items-center gap-1.5 ${
              feedback.ok ? 'text-emerald-400' : 'text-rose-400'
            }`}
          >
            {feedback.ok ? <Check size={14} /> : null}
            <span>{feedback.text}</span>
          </p>
        )}
      </section>

      {/* Exercise Mapping Table */}
      <section className="surface-card rounded-3xl p-6 space-y-4">
        <div className="flex flex-wrap items-center justify-between gap-3">
          <div>
            <h3 className="text-lg font-black">Hevy Exercise Mappings &amp; Tonal Alternatives</h3>
            <p className="text-xs opacity-70">
              Keep any dumbbell or bodyweight move <strong>Off-Tonal</strong>, or tap a similar{' '}
              <strong>Tonal Alternative</strong> to do it on cables instead. Choose{' '}
              <strong>Per Arm</strong> (1:1 kg→lb) or <strong>Total ÷ 2</strong> (barbell /
              combined weight halved to Swonal&apos;s per-cable load).
            </p>
          </div>
          <div className="flex flex-wrap items-center gap-2">
            <div className="inline-flex items-center gap-1 elevated-pill p-1 rounded-xl text-[11px] font-bold">
              {(
                [
                  { id: 'all', label: `All (${mappings.length})` },
                  { id: 'off_tonal', label: `Off-Tonal (${offTonalCount})` },
                  { id: 'on_tonal', label: `On-Tonal (${mappings.length - offTonalCount})` },
                ] as const
              ).map((f) => {
                const active = placeFilter === f.id;
                return (
                  <button
                    key={f.id}
                    type="button"
                    onClick={() => setPlaceFilter(f.id)}
                    className={`px-2.5 py-1 rounded-lg transition-all ${
                      active ? 'shadow-sm' : 'opacity-70 hover:opacity-100'
                    }`}
                    style={
                      active
                        ? { backgroundColor: 'var(--accent-primary)', color: accentTextColor }
                        : undefined
                    }
                  >
                    {f.label}
                  </button>
                );
              })}
            </div>
            <input
              type="search"
              value={searchQuery}
              onChange={(e) => setSearchQuery(e.target.value)}
              placeholder="Filter exercises..."
              className="elevated-pill px-3.5 py-2 rounded-xl text-xs outline-none min-w-[180px]"
            />
          </div>
        </div>

        {loading ? (
          <p className="text-xs opacity-65 py-6 text-center">Loading Hevy mappings...</p>
        ) : filteredMappings.length === 0 ? (
          <div className="elevated-pill rounded-2xl p-5 text-xs opacity-75 text-center">
            {mappings.length === 0
              ? 'No Hevy exercise mappings yet. Save your Hevy Pro API key above and click "Sync from Hevy" to import routines and populate the mapping table.'
              : 'No mappings match your current filter.'}
          </div>
        ) : (
          <div className="space-y-3">
            {filteredMappings.map((m) => {
              const busy = savingMappingId === m.hevyTemplateId;
              const suggestions = suggestionsByTemplateId.get(m.hevyTemplateId) ?? [];
              const suggestionIds = new Set(suggestions.map((s) => s.id));
              return (
                <div
                  key={m.hevyTemplateId}
                  className="elevated-pill rounded-2xl p-4 space-y-3 text-xs"
                >
                  <div className="flex flex-wrap items-start justify-between gap-2">
                    <div className="min-w-0">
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
                        <span
                          className={`text-[10px] uppercase font-bold px-2 py-0.5 rounded-md ${
                            m.isOffTonal
                              ? 'bg-amber-500/20 text-amber-300'
                              : 'bg-cyan-500/15 text-cyan-300'
                          }`}
                        >
                          {m.isOffTonal ? 'Off-Tonal' : 'On-Tonal'}
                        </span>
                        {!m.autoMapped && (
                          <span className="text-[10px] uppercase font-bold px-2 py-0.5 rounded-md bg-emerald-500/15 text-emerald-400">
                            Custom
                          </span>
                        )}
                      </div>
                      <p className="text-[11px] opacity-70 mt-0.5 font-mono">
                        Hevy last:{' '}
                        {m.lastWeightKg != null
                          ? `${m.lastWeightKg.toFixed(1)} kg (${formatRawLb(m.lastWeightKg)})`
                          : 'Bodyweight / Timed'}
                        {m.lastReps ? ` × ${m.lastReps}` : ''} → Swonal default:{' '}
                        <strong style={{ color: 'var(--accent-primary)' }}>
                          {formatWeightLb(m.lastWeightLb)}
                        </strong>
                        {!m.isOffTonal && m.lastWeightLb != null ? ' / arm' : ''}
                      </p>
                    </div>
                  </div>

                  {/* Quick One-Tap Mode & Tonal Alternatives Row */}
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
                      {m.isOffTonal ? '✓ Do Off-Tonal' : 'Do Off-Tonal'}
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
                          title={`Switch to Tonal exercise "${alt.name}" (${alt.accessory})`}
                        >
                          {selected ? '✓ ' : ''}
                          {alt.name}{' '}
                          <span className="opacity-70 font-normal">· {alt.accessory}</span>
                        </button>
                      );
                    })}
                  </div>

                  <div className="grid grid-cols-1 md:grid-cols-12 gap-2.5 items-center">
                    {/* Grouped Swonal Exercise Selector */}
                    <label className="md:col-span-6 space-y-1">
                      <span className="text-[10px] uppercase font-bold opacity-65 block">
                        Swonal Exercise (any Tonal or Off-Tonal move)
                      </span>
                      <select
                        disabled={busy}
                        value={m.swonalExerciseId ?? ''}
                        onChange={(e) => handleSelectSwonalExercise(m, e.target.value)}
                        className="w-full surface-card px-3 py-2 rounded-xl font-bold outline-none disabled:opacity-50"
                      >
                        <option value="">Unmapped</option>
                        {suggestions.length > 0 && (
                          <optgroup label="★ Suggested Tonal Alternatives">
                            {suggestions.map((ex) => (
                              <option key={`sug-${ex.id}`} value={ex.id}>
                                {ex.name} ({ex.accessory})
                              </option>
                            ))}
                          </optgroup>
                        )}
                        <optgroup label="Off-Tonal Moves (Dumbbell / Bodyweight)">
                          {offTonalExercises.map((ex) => (
                            <option key={ex.id} value={ex.id}>
                              {ex.name} (Off-Tonal)
                            </option>
                          ))}
                        </optgroup>
                        <optgroup label="All On-Tonal Moves">
                          {onTonalExercises
                            .filter((ex) => !suggestionIds.has(ex.id))
                            .map((ex) => (
                              <option key={ex.id} value={ex.id}>
                                {ex.name} ({ex.accessory})
                              </option>
                            ))}
                        </optgroup>
                      </select>
                    </label>

                    {/* Off-Tonal Toggle */}
                    <div className="md:col-span-3 space-y-1">
                      <span className="text-[10px] uppercase font-bold opacity-65 block">
                        Equipment Mode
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
                            ? 'bg-amber-500/20 text-amber-300 border-amber-500/40'
                            : 'surface-card opacity-90 border-transparent'
                        }`}
                      >
                        {m.isOffTonal ? 'Off-Tonal (Dumbbell/BW)' : 'On-Tonal Cables'}
                      </button>
                    </div>

                    {/* Weight Mode Toggle */}
                    <div className="md:col-span-3 space-y-1">
                      <span className="text-[10px] uppercase font-bold opacity-65 block">
                        Hevy Weight Mode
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
                              {mode === 'per_arm' ? 'Per Arm' : 'Total ÷ 2'}
                            </button>
                          );
                        })}
                      </div>
                    </div>
                  </div>
                </div>
              );
            })}
          </div>
        )}
      </section>
    </div>
  );
};
