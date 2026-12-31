import React, { useEffect, useState } from 'react';
import { AlertTriangle } from 'lucide-react';
import { HealthWarning, parseHealthWarnings } from '../utils/health';

const REFRESH_MS = 5 * 60 * 1000;

/** The server's health warnings (sync at risk, backups stopped). Renders nothing when there are none. */
export const HealthBanner: React.FC<{ className?: string }> = ({ className = '' }) => {
  const [warnings, setWarnings] = useState<HealthWarning[]>([]);

  useEffect(() => {
    let cancelled = false;
    const load = async () => {
      try {
        const resp = await fetch('/api/health', { cache: 'no-store' });
        if (!resp.ok) return;
        const next = parseHealthWarnings(await resp.json());
        if (!cancelled) setWarnings(next);
      } catch {
        // Offline: keep what is shown.
      }
    };
    void load();
    const timer = setInterval(load, REFRESH_MS);
    return () => {
      cancelled = true;
      clearInterval(timer);
    };
  }, []);

  if (warnings.length === 0) return null;
  return (
    <div className={className}>
      <div
        role="status"
        className="surface-card rounded-2xl px-4 py-2.5 text-xs font-bold flex items-start gap-2 border border-amber-500/40 text-amber-300 theme-status-warn"
      >
        <AlertTriangle size={15} className="shrink-0 mt-0.5" />
        <ul className="space-y-1">
          {warnings.map((w) => (
            <li key={w.code}>{w.message}</li>
          ))}
        </ul>
      </div>
    </div>
  );
};
