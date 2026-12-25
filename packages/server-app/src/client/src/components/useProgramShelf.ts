import { useCallback, useEffect, useRef, useState } from 'react';
import { filters, type Filters } from '../utils/companionLibrary';

type Shelf = { stars: string[]; recent: string[]; filters: Filters; updatedAtMs?: number };
type Edit =
  | ({ action: 'merge' } & Shelf)
  | { action: 'favorite'; id: string; enabled: boolean }
  | { action: 'view'; id: string }
  | { action: 'filter'; filters: Filters }
  | { action: 'reset' };

function legacy(user: string): Shelf {
  const empty = { stars: [], recent: [], filters: {} };
  try {
    const data = JSON.parse(localStorage.getItem('programShelf:' + user) || '{}');
    const f = JSON.parse(localStorage.getItem('swonal:programFilters:' + user) || '{}');
    const ids = (list: unknown) =>
      Array.isArray(list) ? list.filter((v) => typeof v === 'string' && v.length && v.length <= 128) : [];
    return {
      stars: ids(data?.stars).slice(0, 5000),
      recent: ids(data?.recent).slice(0, 20),
      filters: filters.reduce<Filters>((result, key) => {
        if (typeof f?.[key] === 'string' && f[key]) result[key] = f[key];
        return result;
      }, {}),
    };
  } catch {
    return empty;
  }
}

// Each edit has an independent storage key. A tab can acknowledge only the edit
// it sent, so a stale tab cannot replace or remove another tab's pending edits.
type PendingEdit = { key: string; edit: Edit; saved: Shelf; persisted: boolean };
type Outbox = { edits: PendingEdit[]; saved: Shelf; busy: boolean; initialized: boolean };
const outboxes = new Map<string, Outbox>();
const outboxKey = (user: string) => 'swonal:programShelfOutbox:' + user;
const editPrefix = (user: string) => 'swonal:programShelfEdit:' + encodeURIComponent(user) + ':';
const tabId = Math.random().toString(36).slice(2);
let sequence = 0;

export function loadPendingEdits(user: string): PendingEdit[] {
  const pending: PendingEdit[] = [];
  try {
    const prefix = editPrefix(user);
    for (let i = 0; i < localStorage.length; i++) {
      const key = localStorage.key(i);
      if (!key?.startsWith(prefix)) continue;
      const value = JSON.parse(localStorage.getItem(key) || 'null');
      if (value?.edit && value?.saved) pending.push({ key, ...value, persisted: true });
    }
  } catch { /* storage unavailable; retain in-memory edits */ }
  return pending.sort((a, b) => a.key.localeCompare(b.key));
}

export function enqueueProgramShelfEdit(user: string, outbox: Outbox, edit: Edit, saved: Shelf) {
  const pending = {
    key: editPrefix(user) + Date.now().toString().padStart(16, '0') + ':' + tabId + ':' + String(sequence++).padStart(8, '0'),
    edit,
    saved,
    persisted: false,
  };
  outbox.edits.push(pending);
  outbox.saved = saved;
  try { localStorage.setItem(pending.key, JSON.stringify({ edit, saved })); pending.persisted = true; } catch { /* retain in memory */ }
}

function isAcknowledged(pending: PendingEdit) {
  if (!pending.persisted) return false;
  try { return !localStorage.getItem(pending.key); }
  catch { return false; }
}

export function acknowledgeProgramShelfEdit(outbox: Outbox, pending: PendingEdit) {
  // If removal fails, do not advance to newer edits ahead of a durable replay.
  if (pending.persisted) localStorage.removeItem(pending.key);
  outbox.edits = outbox.edits.filter(item => item.key !== pending.key);
}

export function getProgramShelfOutbox(user: string): Outbox {
  const existing = outboxes.get(user);
  if (existing) return existing;
  const edits = loadPendingEdits(user);
  const result: Outbox = { edits, saved: edits[edits.length - 1]?.saved ?? legacy(user), busy: false, initialized: edits.length > 0 };
  // Migrate the previous single-key queue. The individual keys are durable before
  // removing the original record.
  try {
    const stored = JSON.parse(localStorage.getItem(outboxKey(user)) || 'null');
    if (stored && Array.isArray(stored.edits) && Array.isArray(stored.saved?.stars) &&
        Array.isArray(stored.saved?.recent) && stored.saved?.filters) {
      for (const edit of stored.edits) enqueueProgramShelfEdit(user, result, edit, stored.saved);
      if (result.edits.every(item => localStorage.getItem(item.key))) localStorage.removeItem(outboxKey(user));
      result.initialized = true;
    }
  } catch { /* storage unavailable; retain in-memory outbox */ }
  outboxes.set(user, result);
  return result;
}

// Older browsers and HTTP LAN clients can lack Web Locks. An IndexedDB
// read/write transaction is exclusive across tabs and released on tab close.
// Queue reads only during an outstanding write so the transaction cannot
// auto-commit between sending the request and acknowledging its storage key.
async function withShelfWriter(user: string, write: () => Promise<void>) {
  const name = outboxKey(user);
  if (navigator.locks) return navigator.locks.request(name, write);
  const db = await new Promise<IDBDatabase>((resolve, reject) => {
    const request = indexedDB.open(name, 1);
    request.onupgradeneeded = () => request.result.createObjectStore('writer');
    let blocked = false;
    request.onblocked = () => {
      blocked = true;
      reject(new Error('Shelf writer blocked'));
    };
    request.onsuccess = () => blocked ? request.result.close() : resolve(request.result);
    request.onerror = () => reject(request.error);
  });
  try {
    await new Promise<void>((resolve, reject) => {
      const tx = db.transaction('writer', 'readwrite');
      const store = tx.objectStore('writer');
      let running = true;
      tx.onabort = () => reject(tx.error);
      tx.oncomplete = () => resolve();
      function keepOpen() {
        if (running) store.get(0).onsuccess = keepOpen;
      }
      store.get(0).onsuccess = () => {
        keepOpen();
        write().catch(reject).finally(() => { running = false; });
      };
    });
  } finally {
    db.close();
  }
}

const retryMessage = 'Program preferences haven’t synced. Retrying…';

// TrainingPrograms is keyed by profile. Serialize changes so rapid taps cannot arrive out of order.
export function useProgramShelf(user: string, watching: boolean) {
  const [outbox] = useState(() => getProgramShelfOutbox(user));
  const [saved, setSaved] = useState(() => outbox.saved);
  const [offline, setOffline] = useState(() => outbox.edits.length ? retryMessage : null);
  const mounted = useRef(false);
  const url = '/api/program-library/shelf?userId=' + encodeURIComponent(user);
  const refresh = useCallback(async () => {
    if (outbox.busy) return;
    outbox.busy = true;
    const nextEdit = (): PendingEdit | undefined => {
      const stored = loadPendingEdits(user);
      // In-memory edits may exist when storage is unavailable. Keep those, but
      // discard entries another tab has acknowledged.
      const pendingKeys = new Set(stored.map(item => item.key));
      outbox.edits = [...stored, ...outbox.edits.filter(item => {
        return !pendingKeys.has(item.key) && !isAcknowledged(item);
      })].sort((a, b) => a.key.localeCompare(b.key));
      return outbox.edits[0];
    };
    const sendOne = async (pending?: PendingEdit) => {
      const edit = pending?.edit;
      const controller = new AbortController();
      const timeout = setTimeout(() => controller.abort(), 10000);
      try {
        const response = await fetch(url, {
          signal: controller.signal,
          cache: 'no-store',
          ...(edit
            ? {
                method: 'POST',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify(edit),
                keepalive: edit.action !== 'merge',
              }
            : {}),
        });
        if (!response.ok) throw Error();
        const data = await response.json();
        if (
          data?.userId !== user ||
          !Array.isArray(data.stars) ||
          !Array.isArray(data.recent) ||
          !data.filters
        )
          throw Error();
        if (pending) {
          acknowledgeProgramShelfEdit(outbox, pending);
          if (pending.edit.action === 'merge') {
            try {
              localStorage.removeItem('programShelf:' + user);
              localStorage.removeItem('swonal:programFilters:' + user);
            } catch {
              /* storage disabled */
            }
          }
        }
        if (!outbox.edits.length) {
          outbox.saved = data;
          if (mounted.current) setSaved((old) =>
            old.updatedAtMs === data.updatedAtMs
              ? old
              : {
                  ...data,
                  filters: filters.every((k) => old.filters[k] === data.filters[k])
                    ? old.filters
                    : data.filters,
                },
          );
          if (mounted.current) setOffline(null);
        }
      } finally {
        clearTimeout(timeout);
      }
    };
    let waitingForWriter = false;
    try {
      do {
        if (!nextEdit()) {
          await sendOne();
        } else {
          // Even memory-only edits compete with other tabs at the server.
          waitingForWriter = true;
          let needsRead = false;
          await withShelfWriter(user, async () => {
            waitingForWriter = false;
            const current = nextEdit();
            if (current && !isAcknowledged(current)) await sendOne(current);
            else needsRead = true;
          });
          if (needsRead) await sendOne();
        }
      } while (outbox.edits.length);
    } catch {
      if (mounted.current) {
        setOffline(waitingForWriter
          ? 'Program preferences can’t sync across tabs. Keep this tab open, allow site storage and close other Swonal tabs. Retrying…'
          : retryMessage);
      }
    } finally {
      outbox.busy = false;
    }
  }, [outbox, url, user]);
  useEffect(() => {
    mounted.current = true;
    if (!outbox.initialized) {
      outbox.initialized = true;
      const prior = legacy(user);
      if (prior.stars.length || prior.recent.length || Object.keys(prior.filters).length)
        enqueueProgramShelfEdit(user, outbox, { action: 'merge', ...prior }, prior);
    }
    void refresh();
    const tick = () => {
      if (!document.hidden || outbox.edits.length) void refresh();
    };
    const timer = setInterval(tick, watching ? 1500 : 10000);
    document.addEventListener('visibilitychange', tick);
    window.addEventListener('online', tick);
    return () => {
      mounted.current = false;
      clearInterval(timer);
      document.removeEventListener('visibilitychange', tick);
      window.removeEventListener('online', tick);
    };
  }, [user, watching, outbox, refresh]);
  function send(edit: Edit, next: Shelf) {
    enqueueProgramShelfEdit(user, outbox, edit, { ...next, updatedAtMs: undefined });
    setSaved(outbox.saved);
    void refresh();
  }
  function shelf(field: 'stars' | 'recent', id: string) {
    if (field === 'stars') {
      const enabled = !outbox.saved.stars.includes(id);
      send(
        { action: 'favorite', id, enabled },
        { ...outbox.saved, stars: enabled ? [...outbox.saved.stars, id] : outbox.saved.stars.filter((v) => v !== id) },
      );
    } else
      send(
        { action: 'view', id },
        { ...outbox.saved, recent: [id, ...outbox.saved.recent.filter((v) => v !== id)].slice(0, 20) },
      );
  }
  function update(values: Filters) {
    if (!Object.keys(values).length) send({ action: 'reset' }, { ...outbox.saved, filters: {} });
    else send({ action: 'filter', filters: values }, { ...outbox.saved, filters: { ...outbox.saved.filters, ...values } });
  }
  return { saved, shelf, update, offline };
}
