import { afterEach, expect, it, vi } from 'vitest';

afterEach(() => { vi.unstubAllGlobals(); vi.resetModules(); });

it('preserves independent edits from two tabs and acknowledges only the sent edit', async () => {
  const values = new Map<string, string>();
  vi.stubGlobal('localStorage', {
    get length() { return values.size; },
    key: (index: number) => [...values.keys()][index] ?? null,
    getItem: (key: string) => values.get(key) ?? null,
    setItem: (key: string, value: string) => values.set(key, value),
    removeItem: (key: string) => values.delete(key),
  });
  const first = await import('../src/client/src/components/useProgramShelf');
  const offline = first.getProgramShelfOutbox('u1');
  first.enqueueProgramShelfEdit('u1', offline, { action: 'favorite', id: 'p', enabled: true },
    { stars: ['p'], recent: [], filters: {} });
  expect(first.getProgramShelfOutbox('u1')).toBe(offline);
  expect(first.getProgramShelfOutbox('u2').edits).toEqual([]);

  vi.resetModules();
  const second = await import('../src/client/src/components/useProgramShelf');
  const otherTab = second.getProgramShelfOutbox('u1');
  second.enqueueProgramShelfEdit('u1', otherTab, { action: 'filter', filters: { Goal: 'Strength' } },
    { stars: ['p'], recent: [], filters: { Goal: 'Strength' } });
  first.acknowledgeProgramShelfEdit(offline, offline.edits[0]);
  expect(second.loadPendingEdits('u1').map(item => item.edit)).toEqual([
    { action: 'filter', filters: { Goal: 'Strength' } },
  ]);
  vi.resetModules();
  const reopened = await import('../src/client/src/components/useProgramShelf');
  const pending = reopened.getProgramShelfOutbox('u1');
  expect(pending.saved.filters).toEqual({ Goal: 'Strength' });
  reopened.acknowledgeProgramShelfEdit(pending, pending.edits[0]);
  expect(reopened.loadPendingEdits('u1')).toEqual([]);
});

it('keeps the older edit first if its durable acknowledgement fails, then recovers on retry', async () => {
  const removeItem = vi.fn().mockImplementationOnce(() => { throw new Error('storage unavailable'); });
  vi.stubGlobal('localStorage', { length: 0, getItem: () => null, setItem: vi.fn(), removeItem });
  const shelf = await import('../src/client/src/components/useProgramShelf');
  const box = shelf.getProgramShelfOutbox('retry');
  for (const enabled of [true, false]) {
    shelf.enqueueProgramShelfEdit('retry', box, { action: 'favorite', id: 'p', enabled },
      { stars: enabled ? ['p'] : [], recent: [], filters: {} });
  }
  const first = box.edits[0];
  expect(() => shelf.acknowledgeProgramShelfEdit(box, first)).toThrow('storage unavailable');
  expect(box.edits[0]).toBe(first);
  shelf.acknowledgeProgramShelfEdit(box, first);
  expect(box.edits.map(item => item.edit)).toEqual([{ action: 'favorite', id: 'p', enabled: false }]);
});
