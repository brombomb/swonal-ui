import { afterEach, describe, expect, it } from 'vitest';
import {
  answerOwnerProbes,
  DECLARATION_OWNER_CHANNEL,
  DECLARATION_OWNER_KEY,
  DECLARED_ACCESSORY_KEY,
  DECLARED_BY_KEY,
  type DeclarationStorage,
  leftBehindDeclaration,
  ownerStillOpen,
  storeDeclaration,
  storedDeclarationOwner,
  takeOverIfLeftBehind,
  takeOverLeftBehind,
  UNSAVED_CLEAR_LINK_KEY,
} from '../src/client/src/utils/declarationOwner';
import { UNSAVED_CLEAR } from '../src/client/src/utils/accessoryDeclaration';

// A reload, a remount (Lock Now) and a duplicated tab all start with the tab's sessionStorage: an owner (one mount of
// the page's state hook) asks, over a BroadcastChannel, whether the owner that stored a declaration is still open
// before clearing it as left behind.

const channels: BroadcastChannel[] = [];
const open = (): BroadcastChannel => {
  const channel = new BroadcastChannel(DECLARATION_OWNER_CHANNEL);
  channels.push(channel);
  return channel;
};

afterEach(() => {
  for (const channel of channels.splice(0)) channel.close();
});

describe('ownerStillOpen', () => {
  it('is true when the page that stored the declaration answers (a tab duplicated from it)', async () => {
    answerOwnerProbes(open(), 'page-a');
    await expect(ownerStillOpen(open(), 'page-a', 5000)).resolves.toBe(true);
  });

  it('is false when no page answers for it (a reload: that page is gone)', async () => {
    answerOwnerProbes(open(), 'page-b');
    await expect(ownerStillOpen(open(), 'page-a', 100)).resolves.toBe(false);
  });

  it('is false with no other page open', async () => {
    await expect(ownerStillOpen(open(), 'page-a', 100)).resolves.toBe(false);
  });

  it('a page asking answers no probe for itself', async () => {
    const asker = open();
    answerOwnerProbes(asker, 'page-a');
    // BroadcastChannel never delivers a page's own message to itself: only another page can answer.
    await expect(ownerStillOpen(asker, 'page-a', 100)).resolves.toBe(false);
  });

  it('ignores malformed messages and still hears the owner answer', async () => {
    const owner = open();
    answerOwnerProbes(owner, 'page-a');
    const asker = open();
    const pending = ownerStillOpen(asker, 'page-a', 5000);
    const other = open();
    // Destructuring null would throw in the listener without the check.
    other.postMessage(null);
    other.postMessage('noise');
    other.postMessage({ type: 'open', page: 42 });
    await expect(pending).resolves.toBe(true);
  });
});

/** A sessionStorage stand-in; [failing] makes every call throw, as unavailable storage does. */
function storage(entries: Record<string, string> = {}, failing = false): DeclarationStorage & { map: Map<string, string> } {
  const map = new Map(Object.entries(entries));
  const check = () => {
    if (failing) throw new Error('storage unavailable');
  };
  return {
    map,
    getItem: (key) => (check(), map.get(key) ?? null),
    setItem: (key, value) => (check(), void map.set(key, value)),
    removeItem: (key) => (check(), void map.delete(key)),
  };
}

describe('storedDeclarationOwner', () => {
  it('names the page that stored a declaration, empty when it names none, null when none is held', () => {
    expect(storedDeclarationOwner(storage({ [DECLARED_ACCESSORY_KEY]: 'BAR', [DECLARED_BY_KEY]: 'page-a' }))).toBe('page-a');
    expect(storedDeclarationOwner(storage({ [DECLARED_ACCESSORY_KEY]: 'BAR' }))).toBe('');
    expect(storedDeclarationOwner(storage())).toBeNull();
    expect(storedDeclarationOwner(storage({ [DECLARED_ACCESSORY_KEY]: 'BAR' }, true))).toBeNull();
  });
});

describe('storeDeclaration and leftBehindDeclaration', () => {
  it('keeps a declaration with the owner that made it, which a takeover keeps for its clear', () => {
    const s = storage();
    storeDeclaration(s, 'BAR', 'mount-1', 'link-a');
    expect(Object.fromEntries(s.map)).toEqual({
      [DECLARED_ACCESSORY_KEY]: 'BAR',
      [DECLARED_BY_KEY]: 'mount-1',
      [DECLARATION_OWNER_KEY]: 'mount-1',
    });
    expect(takeOverLeftBehind(s, 'mount-1', false, 'mount-2')).toBe(true);
    expect(s.map.get(DECLARED_BY_KEY)).toBe('mount-2');
    expect(leftBehindDeclaration(s)).toEqual({ owner: 'mount-1', unsavedClearLink: null });
  });

  it("keeps a clear the daemon couldn't save, with the daemon link it failed on, until a new declaration", () => {
    const s = storage();
    storeDeclaration(s, 'BAR', 'mount-1', 'link-a');
    storeDeclaration(s, UNSAVED_CLEAR, 'mount-1', 'link-a');
    expect(s.map.get(DECLARED_ACCESSORY_KEY)).toBe('BAR');
    expect(leftBehindDeclaration(s)).toEqual({ owner: 'mount-1', unsavedClearLink: 'link-a' });
    // Failed with no daemon link id known: '' (sent again only after a drop seen).
    storeDeclaration(s, UNSAVED_CLEAR, 'mount-1', null);
    expect(leftBehindDeclaration(s).unsavedClearLink).toBe('');
    storeDeclaration(s, 'HANDLES', 'mount-1', 'link-a');
    expect(leftBehindDeclaration(s)).toEqual({ owner: 'mount-1', unsavedClearLink: null });
    // Settled: nothing is left.
    storeDeclaration(s, UNSAVED_CLEAR, 'mount-1', 'link-a');
    storeDeclaration(s, null, 'mount-1', 'link-a');
    expect(s.map.size).toBe(0);
  });

  it('reads one stored by an earlier version, or unreadable storage, as naming no owner', () => {
    const none = { owner: '', unsavedClearLink: null };
    expect(leftBehindDeclaration(storage({ [DECLARED_ACCESSORY_KEY]: 'BAR' }))).toEqual(none);
    expect(leftBehindDeclaration(storage({}, true))).toEqual(none);
  });
});

describe('takeOverLeftBehind', () => {
  const held = (by?: string) =>
    storage(by === undefined ? { [DECLARED_ACCESSORY_KEY]: 'BAR' } : { [DECLARED_ACCESSORY_KEY]: 'BAR', [DECLARED_BY_KEY]: by });

  it("takes over a closed page's declaration and clears it", () => {
    const s = held('page-a');
    expect(takeOverLeftBehind(s, 'page-a', false, 'page-b')).toBe(true);
    expect(s.map.get(DECLARED_BY_KEY)).toBe('page-b');
    expect(s.map.get(DECLARED_ACCESSORY_KEY)).toBe('BAR');
  });

  it('takes over and clears one stored with no page (an earlier version)', () => {
    const s = held();
    expect(takeOverLeftBehind(s, '', false, 'page-b')).toBe(true);
    expect(s.map.get(DECLARED_BY_KEY)).toBe('page-b');
  });

  it("drops an open tab's copy (a duplicated tab) and clears nothing", () => {
    const s = held('page-a');
    s.map.set(DECLARATION_OWNER_KEY, 'page-a');
    s.map.set(UNSAVED_CLEAR_LINK_KEY, 'link-a');
    expect(takeOverLeftBehind(s, 'page-a', true, 'page-b')).toBe(false);
    expect(s.map.size).toBe(0);
  });

  it('leaves alone a declaration this page made while it asked', () => {
    const closed = held('page-b');
    expect(takeOverLeftBehind(closed, 'page-a', false, 'page-b')).toBe(false);
    expect(closed.map.get(DECLARED_BY_KEY)).toBe('page-b');
    const open = held('page-b');
    expect(takeOverLeftBehind(open, 'page-a', true, 'page-b')).toBe(false);
    expect(open.map.get(DECLARED_ACCESSORY_KEY)).toBe('BAR');
  });

  it("leaves nothing to clear once this page's own clear removed it", () => {
    expect(takeOverLeftBehind(storage(), 'page-a', false, 'page-b')).toBe(false);
  });

  it("never clears an open tab's declaration when the storage fails, and clears a closed page's all the same", () => {
    expect(takeOverLeftBehind(storage({}, true), 'page-a', true, 'page-b')).toBe(false);
    expect(takeOverLeftBehind(storage({}, true), 'page-a', false, 'page-b')).toBe(true);
  });
});

describe('takeOverIfLeftBehind', () => {
  const held = (by: string) => storage({ [DECLARED_ACCESSORY_KEY]: 'BAR', [DECLARED_BY_KEY]: by });

  it("takes over and clears what an earlier mount left after a remount (Lock Now): its channel closed", async () => {
    const s = held('mount-1');
    const earlier = open();
    answerOwnerProbes(earlier, 'mount-1');
    // Unmounted: its effect cleanup closed its channel.
    earlier.close();
    await expect(takeOverIfLeftBehind(s, open(), 'mount-2', () => false, 100)).resolves.toBe(true);
    expect(s.map.get(DECLARED_BY_KEY)).toBe('mount-2');
  });

  it("leaves an open tab's declaration to it (a duplicated tab), dropping the copy", async () => {
    const s = held('mount-1');
    answerOwnerProbes(open(), 'mount-1');
    await expect(takeOverIfLeftBehind(s, open(), 'mount-2', () => false, 5000)).resolves.toBe(false);
    expect(s.map.size).toBe(0);
  });

  it("never takes its own declaration for left behind, and checks nothing when none is held", async () => {
    await expect(takeOverIfLeftBehind(held('mount-1'), open(), 'mount-1', () => false, 100)).resolves.toBe(false);
    await expect(takeOverIfLeftBehind(storage(), open(), 'mount-1', () => false, 100)).resolves.toBe(false);
  });

  it('takes it as left behind without a BroadcastChannel, or when it names no owner', async () => {
    await expect(takeOverIfLeftBehind(held('mount-1'), null, 'mount-2')).resolves.toBe(true);
    await expect(takeOverIfLeftBehind(storage({ [DECLARED_ACCESSORY_KEY]: 'BAR' }), open(), 'mount-2')).resolves.toBe(true);
  });

  it("survives StrictMode's repeated effect setup without a probe: the cancelled run takes nothing over", async () => {
    const cases: Array<[ReturnType<typeof storage>, BroadcastChannel | null]> = [
      // Stored by an earlier version: no owner to ask.
      [storage({ [DECLARED_ACCESSORY_KEY]: 'BAR' }), open()],
      // No BroadcastChannel.
      [held('mount-0'), null],
    ];
    for (const [s, channel] of cases) {
      let firstCancelled = false;
      const first = takeOverIfLeftBehind(s, channel, 'mount-1', () => firstCancelled);
      // StrictMode runs the cleanup, then the setup again, synchronously, with the same mount (same id).
      firstCancelled = true;
      const second = takeOverIfLeftBehind(s, channel, 'mount-1', () => false);
      await expect(first).resolves.toBe(false);
      await expect(second).resolves.toBe(true);
      expect(s.map.get(DECLARED_BY_KEY)).toBe('mount-1');
    }
  });

  it('takes nothing over once the mount ended meanwhile', async () => {
    const s = held('mount-1');
    await expect(takeOverIfLeftBehind(s, open(), 'mount-2', () => true, 100)).resolves.toBe(false);
    expect(s.map.get(DECLARED_BY_KEY)).toBe('mount-1');
  });
});
