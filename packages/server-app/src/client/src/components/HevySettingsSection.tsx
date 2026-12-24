import React, { useCallback, useEffect, useRef, useState } from 'react';
import { Check, Download, Key, RefreshCw, ShieldCheck, Trash2 } from 'lucide-react';
import type {
  Exercise,
  HevyExerciseMapping,
  HevyStatus,
  UserProfile,
} from '../types';
import { HevyExerciseMappingsPanel } from './HevyExerciseMappingsPanel';

interface HevySettingsSectionProps {
  users: UserProfile[];
  activeUser: UserProfile | null;
  exercises: Exercise[];
  accentTextColor: string;
  refreshBootstrap: () => Promise<void>;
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
  const [feedback, setFeedback] = useState<{ ok: boolean; text: string } | null>(null);
  const loadGenRef = useRef(0);

  useEffect(() => {
    if (!targetUserId && (activeUser?.id || users[0]?.id)) {
      setTargetUserId(activeUser?.id ?? users[0]?.id ?? '');
    }
  }, [activeUser?.id, users, targetUserId]);

  const loadHevyData = useCallback(async () => {
    const gen = ++loadGenRef.current;
    setLoading(true);
    try {
      const [statusRes, mapRes] = await Promise.all([
        fetch('/api/integrations/hevy/status'),
        fetch('/api/integrations/hevy/mappings'),
      ]);
      if (gen !== loadGenRef.current) return;
      if (statusRes.ok) {
        setStatus((await statusRes.json()) as HevyStatus);
      }
      if (mapRes.ok) {
        setMappings((await mapRes.json()) as HevyExerciseMapping[]);
      }
    } catch {
      // leave previous state visible
    } finally {
      if (gen === loadGenRef.current) setLoading(false);
    }
  }, []);

  useEffect(() => {
    void loadHevyData();
  }, [loadHevyData]);

  const handleSaveApiKey = async (e: React.FormEvent) => {
    e.preventDefault();
    const key = apiKeyDraft.trim();
    if (!key) {
      setFeedback({ ok: false, text: 'Enter your Hevy Pro API key first.' });
      return;
    }
    loadGenRef.current++;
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
    loadGenRef.current++;
    setSavingKey(true);
    setFeedback(null);
    try {
      const resp = await fetch('/api/integrations/hevy/config', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ clearApiKey: true }),
      });
      const data = await resp.json().catch(() => null);
      if (resp.ok && data) {
        setStatus(data as HevyStatus);
        setApiKeyDraft('');
        setFeedback({ ok: true, text: 'Hevy API key cleared.' });
      } else {
        setFeedback({ ok: false, text: data?.error || 'Could not clear Hevy API key.' });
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
    loadGenRef.current++;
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

      {/* Shared Hevy Exercise Mappings Panel */}
      <HevyExerciseMappingsPanel
        mappings={mappings}
        exercises={exercises}
        loading={loading}
        accentTextColor={accentTextColor}
        onMappingsChange={setMappings}
        refreshBootstrap={refreshBootstrap}
      />
    </div>
  );
};
