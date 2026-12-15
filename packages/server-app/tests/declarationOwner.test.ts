import { afterEach, describe, expect, it } from 'vitest';
import {
  answerOwnerProbes,
  DECLARATION_OWNER_CHANNEL,
  DECLARATION_OWNER_KEY,
  DECLARED_ACCESSORY_KEY,
  DECLARED_BY_KEY,
  type DeclarationStorage,
  CLOSED_OWNER_KEY,
  leftBehindDeclaration,
  noteOwnerClosed,
  noteOwnerOpen,
  ownerClosed,
  ownerStillOpen,
  storeDeclaration,
  storedDeclarationOwner,
  takeOverIfLeftBehind,
  takeOverLeftBehind,
  UNSAVED_CLEAR_LINK_KEY,
  UNSAVED_CLEAR_OWNER_KEY,
  UNSAVED_CLEAR_PENDING_KEY,
} from '../src/client/src/utils/declarationOwner';
import { UNSAVED_CLEAR, UNSAVED_CLEAR_PENDING } from '../src/client/src/utils/accessoryDeclaration';

// A reload, a remount (Lock Now) and a duplicated tab all start with the tab's sessionStorage: an owner (one mount of
// the page's state hook) clears a declaration as left behind only once the owner that stored it noted itself closed
// there. Otherwise it asks, over a BroadcastChannel, whether that owner is open: an answer leaves the declaration to
// it; no answer is no proof it is gone, so nothing is cleared.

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
    expect(leftBehindDeclaration(s)).toEqual({
      owner: 'mount-1',
      held: true,
      unsavedClearLink: null,
      unsavedClearOwners: null,
      unsavedClearPending: false,
    });
  });

  it("keeps a clear the daemon couldn't save, with its owner and the daemon link it failed on, apart from a newer declaration", () => {
    const s = storage();
    storeDeclaration(s, 'BAR', 'mount-1', 'link-a');
    storeDeclaration(s, UNSAVED_CLEAR, 'mount-1', 'link-a', ['mount-1']);
    // Only the unsaved clear is owed: no declaration (nor a clear of one) left to send at once.
    expect(s.map.get(DECLARED_BY_KEY)).toBe('mount-1');
    expect(leftBehindDeclaration(s)).toEqual({
      owner: '',
      held: false,
      unsavedClearLink: 'link-a',
      unsavedClearOwners: ['mount-1'],
      unsavedClearPending: false,
    });
    // Failed with no daemon link id known: '' (sent again only after a drop seen).
    storeDeclaration(s, UNSAVED_CLEAR, 'mount-1', null, ['mount-1']);
    expect(leftBehindDeclaration(s).unsavedClearLink).toBe('');
    // A reload (mount-2) inherited it and declared the rope: that declaration is stored, and the unsaved clear stays
    // apart, naming mount-1, with the link it failed on.
    storeDeclaration(s, UNSAVED_CLEAR, 'mount-1', 'link-a', ['mount-1']);
    storeDeclaration(s, 'ROPE', 'mount-2', 'link-b', ['mount-1']);
    expect(leftBehindDeclaration(s)).toEqual({
      owner: 'mount-2',
      held: true,
      unsavedClearLink: 'link-a',
      unsavedClearOwners: ['mount-1'],
      unsavedClearPending: false,
    });
    // Retired (a declaration seen saved after it): only the declaration is left.
    storeDeclaration(s, 'HANDLES', 'mount-2', 'link-b', null);
    expect(leftBehindDeclaration(s)).toEqual({
      owner: 'mount-2',
      held: true,
      unsavedClearLink: null,
      unsavedClearOwners: null,
      unsavedClearPending: false,
    });
    // Settled: nothing is left.
    storeDeclaration(s, UNSAVED_CLEAR, 'mount-2', 'link-a', ['mount-2']);
    storeDeclaration(s, null, 'mount-2', 'link-a');
    expect(s.map.size).toBe(0);
  });

  it('keeps every owner the unsaved clears name, in order, and reads an unreadable list as the declaration owner', () => {
    const s = storage();
    storeDeclaration(s, UNSAVED_CLEAR, 'mount-2', 'link-a', ['mount-1', 'mount-2']);
    expect(leftBehindDeclaration(s).unsavedClearOwners).toEqual(['mount-1', 'mount-2']);
    storeDeclaration(s, 'ROPE', 'mount-3', 'link-b', ['mount-1', 'mount-2']);
    expect(leftBehindDeclaration(s)).toEqual({
      owner: 'mount-3',
      held: true,
      unsavedClearLink: 'link-a',
      unsavedClearOwners: ['mount-1', 'mount-2'],
      unsavedClearPending: false,
    });
    for (const unreadable of ['not json', '[]', '[7]', '"mount-1"']) {
      s.map.set(UNSAVED_CLEAR_OWNER_KEY, unreadable);
      expect(leftBehindDeclaration(s).unsavedClearOwners).toEqual(['mount-3']);
    }
  });

  it('keeps a resend going out as pending until a reply stores the unsaved clear again or a declaration replaces it', () => {
    const s = storage();
    storeDeclaration(s, UNSAVED_CLEAR_PENDING, 'mount-2', 'link-a', ['mount-1']);
    expect(s.map.get(DECLARED_ACCESSORY_KEY)).toBe(UNSAVED_CLEAR);
    expect(leftBehindDeclaration(s)).toEqual({
      owner: '',
      held: false,
      unsavedClearLink: 'link-a',
      unsavedClearOwners: ['mount-1'],
      unsavedClearPending: true,
    });
    storeDeclaration(s, UNSAVED_CLEAR, 'mount-2', 'link-a', ['mount-1']);
    expect(leftBehindDeclaration(s).unsavedClearPending).toBe(false);
    storeDeclaration(s, UNSAVED_CLEAR_PENDING, 'mount-2', 'link-a', ['mount-1']);
    storeDeclaration(s, 'BAR', 'mount-2', 'link-a', ['mount-1']);
    expect(leftBehindDeclaration(s).unsavedClearPending).toBe(false);
    storeDeclaration(s, UNSAVED_CLEAR_PENDING, 'mount-2', 'link-a', ['mount-1']);
    storeDeclaration(s, null, 'mount-2', 'link-a');
    expect(s.map.has(UNSAVED_CLEAR_PENDING_KEY)).toBe(false);
    // A stray marker with no unsaved clear stored (its link) is no pending clear.
    s.map.set(UNSAVED_CLEAR_PENDING_KEY, '1');
    s.map.set(DECLARED_ACCESSORY_KEY, 'BAR');
    expect(leftBehindDeclaration(s).unsavedClearPending).toBe(false);
  });

  it('reads one stored by an earlier version, or unreadable storage, as a declaration naming no owner', () => {
    const none = { owner: '', held: true, unsavedClearLink: null, unsavedClearOwners: null, unsavedClearPending: false };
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
    s.map.set(UNSAVED_CLEAR_OWNER_KEY, 'page-a');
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

describe('noteOwnerClosed, noteOwnerOpen and ownerClosed', () => {
  it('notes the owner that went away, until it is open again (a repeated effect setup)', () => {
    const s = storage({ [DECLARED_ACCESSORY_KEY]: 'BAR', [DECLARED_BY_KEY]: 'mount-1' });
    expect(ownerClosed(s, 'mount-1')).toBe(false);
    noteOwnerClosed(s, 'mount-1');
    expect(ownerClosed(s, 'mount-1')).toBe(true);
    expect(ownerClosed(s, 'mount-2')).toBe(false);
    // Another owner opening leaves mount-1's note.
    noteOwnerOpen(s, 'mount-2');
    expect(ownerClosed(s, 'mount-1')).toBe(true);
    noteOwnerOpen(s, 'mount-1');
    expect(ownerClosed(s, 'mount-1')).toBe(false);
    expect(s.map.has(CLOSED_OWNER_KEY)).toBe(false);
  });

  it("notes nothing for an owner that doesn't answer for the stored declaration, so an earlier owner's note stays", () => {
    const s = storage({ [DECLARED_ACCESSORY_KEY]: 'BAR', [DECLARED_BY_KEY]: 'mount-1' });
    noteOwnerClosed(s, 'mount-1');
    noteOwnerClosed(s, 'mount-2');
    expect(ownerClosed(s, 'mount-1')).toBe(true);
    noteOwnerClosed(storage(), 'mount-2');
    expect(storage().map.size).toBe(0);
  });

  it('proves nothing gone, and throws nothing, when the storage fails', () => {
    const s = storage({}, true);
    noteOwnerClosed(s, 'mount-1');
    noteOwnerOpen(s, 'mount-1');
    expect(ownerClosed(s, 'mount-1')).toBe(false);
  });
});

describe('takeOverIfLeftBehind', () => {
  const held = (by: string) => storage({ [DECLARED_ACCESSORY_KEY]: 'BAR', [DECLARED_BY_KEY]: by });

  it('takes over and clears what an earlier mount left once it noted itself closed (a reload, a remount)', async () => {
    const s = held('mount-1');
    noteOwnerClosed(s, 'mount-1');
    await expect(takeOverIfLeftBehind(s, open(), 'mount-2', () => false, 100)).resolves.toBe(true);
    expect(s.map.get(DECLARED_BY_KEY)).toBe('mount-2');
  });

  it("never clears on silence: an open tab too slow to answer (a duplicated tab) keeps its declaration", async () => {
    // The original tab answers only after the asker stopped waiting: BroadcastChannel sets no deadline.
    const s = held('mount-1');
    const original = open();
    original.addEventListener('message', () => {
      setTimeout(() => original.postMessage({ type: 'open', page: 'mount-1' }), 150);
    });
    await expect(takeOverIfLeftBehind(s, open(), 'mount-2', () => false, 50)).resolves.toBe(false);
    // Nothing taken over: no clear goes out, and the copy is left as it was.
    expect(Object.fromEntries(s.map)).toEqual({ [DECLARED_ACCESSORY_KEY]: 'BAR', [DECLARED_BY_KEY]: 'mount-1' });
    // Likewise with nothing answering at all (a page that ended without noting it, or another owner's note): an owner
    // nothing answers for, apart from the slow one above, which is still due to answer.
    const gone = held('mount-3');
    gone.map.set(CLOSED_OWNER_KEY, 'mount-0');
    await expect(takeOverIfLeftBehind(gone, open(), 'mount-2', () => false, 50)).resolves.toBe(false);
    expect(gone.map.get(DECLARED_BY_KEY)).toBe('mount-3');
    await new Promise((r) => setTimeout(r, 200));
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

  it('without a BroadcastChannel, takes it as left behind only once its owner noted itself closed', async () => {
    const s = held('mount-1');
    await expect(takeOverIfLeftBehind(s, null, 'mount-2')).resolves.toBe(false);
    expect(s.map.get(DECLARED_BY_KEY)).toBe('mount-1');
    noteOwnerClosed(s, 'mount-1');
    await expect(takeOverIfLeftBehind(s, null, 'mount-2')).resolves.toBe(true);
  });

  it('takes one stored with no owner (an earlier version) as left behind: its clear names the new owner', async () => {
    await expect(takeOverIfLeftBehind(storage({ [DECLARED_ACCESSORY_KEY]: 'BAR' }), open(), 'mount-2')).resolves.toBe(true);
  });

  it("survives StrictMode's repeated effect setup without a probe: the cancelled run takes nothing over", async () => {
    const cases: Array<[ReturnType<typeof storage>, BroadcastChannel | null]> = [
      // Stored by an earlier version: no owner to ask.
      [storage({ [DECLARED_ACCESSORY_KEY]: 'BAR' }), open()],
      // Noted closed, with no BroadcastChannel.
      [held('mount-0'), null],
    ];
    noteOwnerClosed(cases[1][0], 'mount-0');
    expect(ownerClosed(cases[1][0], 'mount-0')).toBe(true);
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

  it("still takes over a reloaded owner's declaration through StrictMode's cleanup and setup writes in between", async () => {
    // mount-1 reloaded while holding the bar: its pagehide noted it closed. mount-2's effect runs setup, cleanup,
    // setup, each writing its own note as the hook does.
    const s = held('mount-1');
    noteOwnerClosed(s, 'mount-1');
    let firstCancelled = false;
    noteOwnerOpen(s, 'mount-2');
    const first = takeOverIfLeftBehind(s, open(), 'mount-2', () => firstCancelled, 50);
    firstCancelled = true;
    noteOwnerClosed(s, 'mount-2');
    noteOwnerOpen(s, 'mount-2');
    const second = takeOverIfLeftBehind(s, open(), 'mount-2', () => false, 50);
    await expect(first).resolves.toBe(false);
    await expect(second).resolves.toBe(true);
    expect(s.map.get(DECLARED_BY_KEY)).toBe('mount-2');
  });

  it('takes nothing over once the mount ended meanwhile', async () => {
    const s = held('mount-1');
    await expect(takeOverIfLeftBehind(s, open(), 'mount-2', () => true, 100)).resolves.toBe(false);
    expect(s.map.get(DECLARED_BY_KEY)).toBe('mount-1');
  });
});
