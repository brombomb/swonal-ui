// Which owner stored a declaration a tab's sessionStorage holds: an owner is one mount of the page's state hook (one
// per page load, and another after a remount such as Lock Now). A reload keeps that storage, and so does a tab
// duplicated from it (the browser copies it), so on mount an owner asks whether the one that stored the declaration is
// still open before taking it as left behind: only a gone owner's (a reload's, a remount's) is cleared, never an open
// tab's.

import { UNSAVED_CLEAR, type PersistedDeclaration } from './accessoryDeclaration';

/** Where the declaration this tab holds is kept (sessionStorage), so a reload of the tab can clear it. */
export const DECLARED_ACCESSORY_KEY = 'swonal_declared_accessory';
/** The owner that made or took over that declaration (the one that answers for it). */
export const DECLARED_BY_KEY = 'swonal_declared_accessory_page';
/** The owner that made it, which its clear names: kept when another owner takes it over. */
export const DECLARATION_OWNER_KEY = 'swonal_declared_accessory_owner';
/**
 * Set when its clear is owed as unsaved (answered `NOT_PERSISTED`, or followed or refused by a declaration that wasn't
 * saved): the id of the server's daemon link it failed on ('' unknown), so a reload sends it again only once another
 * link is seen.
 */
export const UNSAVED_CLEAR_LINK_KEY = 'swonal_declared_accessory_unsaved_clear';

/** The part of sessionStorage used here. */
export type DeclarationStorage = Pick<Storage, 'getItem' | 'setItem' | 'removeItem'>;

/**
 * The owner that stored the declaration [storage] holds ('' when it names none, as an earlier version stored none), or
 * null when none is held or the storage can't be read.
 */
export function storedDeclarationOwner(storage: DeclarationStorage): string | null {
  try {
    if (!storage.getItem(DECLARED_ACCESSORY_KEY)) return null;
    return storage.getItem(DECLARED_BY_KEY) ?? '';
  } catch {
    return null;
  }
}

function forgetDeclaration(storage: DeclarationStorage): void {
  for (const key of [DECLARED_ACCESSORY_KEY, DECLARED_BY_KEY, DECLARATION_OWNER_KEY, UNSAVED_CLEAR_LINK_KEY]) {
    storage.removeItem(key);
  }
}

/**
 * Stores what owner [ownerId]'s declaration tells it ([declared], see [PersistedDeclaration]): a declaration it made,
 * an unsaved clear (with [daemonLinkId], the server's daemon link it failed on), or nothing owed. Throws when storage
 * fails.
 */
export function storeDeclaration(
  storage: DeclarationStorage,
  declared: PersistedDeclaration,
  ownerId: string,
  daemonLinkId: string | null
): void {
  if (declared === UNSAVED_CLEAR) {
    storage.setItem(UNSAVED_CLEAR_LINK_KEY, daemonLinkId ?? '');
  } else if (declared) {
    storage.setItem(DECLARED_ACCESSORY_KEY, declared);
    storage.setItem(DECLARED_BY_KEY, ownerId);
    storage.setItem(DECLARATION_OWNER_KEY, ownerId);
    storage.removeItem(UNSAVED_CLEAR_LINK_KEY);
  } else {
    forgetDeclaration(storage);
  }
}

/**
 * The declaration [storage] holds, once taken over ([takeOverIfLeftBehind]): the owner its clear names ('' when an
 * earlier version stored none), and, for a clear answered `NOT_PERSISTED`, the daemon link it failed on ('' unknown;
 * null when it wasn't). Unreadable storage reads as an ordinary declaration of no named owner.
 */
export function leftBehindDeclaration(storage: DeclarationStorage): { owner: string; unsavedClearLink: string | null } {
  try {
    return {
      owner: storage.getItem(DECLARATION_OWNER_KEY) ?? '',
      unsavedClearLink: storage.getItem(UNSAVED_CLEAR_LINK_KEY),
    };
  } catch {
    return { owner: '', unsavedClearLink: null };
  }
}

/**
 * Once owner [ownerId] asked whether owner [owner] (from [storedDeclarationOwner]) is still open ([open]): whether to
 * clear the declaration [storage] holds as left behind. Not if [ownerId] declared since (its own id is stored then).
 * An open owner's copy (in a tab duplicated from it) is dropped and left to that tab, even if the storage fails.
 * Otherwise [ownerId] takes it over (so a tab duplicated from this one leaves it to [ownerId]) and clears it; with
 * storage failing it is cleared all the same.
 */
export function takeOverLeftBehind(storage: DeclarationStorage, owner: string, open: boolean, ownerId: string): boolean {
  if (open) {
    try {
      if (storage.getItem(DECLARED_BY_KEY) === owner) forgetDeclaration(storage);
    } catch {
      // Left to the open tab all the same.
    }
    return false;
  }
  try {
    if (storage.getItem(DECLARED_BY_KEY) !== (owner || null)) return false;
    storage.setItem(DECLARED_BY_KEY, ownerId);
  } catch {
    // Storage unavailable: cleared all the same.
  }
  return true;
}

/** The BroadcastChannel the owners of this origin's pages ask and answer on. */
export const DECLARATION_OWNER_CHANNEL = 'swonal-accessory-declaration-owner';
/** How long an owner waits for the one that stored a declaration to answer before taking it as gone. */
export const OWNER_PROBE_TIMEOUT_MS = 1000;

type OwnerMessage = { type: 'probe' | 'open'; page: string };

function ownerMessage(data: unknown): OwnerMessage | null {
  if (typeof data !== 'object' || data === null) return null;
  const { type, page } = data as Record<string, unknown>;
  return (type === 'probe' || type === 'open') && typeof page === 'string' ? { type, page } : null;
}

/** Answers others asking whether owner [ownerId] (this one) is still open, until [channel] is closed. */
export function answerOwnerProbes(channel: BroadcastChannel, ownerId: string): void {
  channel.addEventListener('message', (event: MessageEvent) => {
    const msg = ownerMessage(event.data);
    if (msg?.type === 'probe' && msg.page === ownerId) channel.postMessage({ type: 'open', page: ownerId });
  });
}

/** Whether owner [ownerId] is still open: it answers on [channel] within [timeoutMs]. */
export function ownerStillOpen(
  channel: BroadcastChannel,
  ownerId: string,
  timeoutMs: number = OWNER_PROBE_TIMEOUT_MS
): Promise<boolean> {
  return new Promise((resolve) => {
    const onMessage = (event: MessageEvent) => {
      const msg = ownerMessage(event.data);
      if (msg?.type === 'open' && msg.page === ownerId) finish(true);
    };
    const timer = setTimeout(() => finish(false), timeoutMs);
    function finish(open: boolean) {
      clearTimeout(timer);
      channel.removeEventListener('message', onMessage);
      resolve(open);
    }
    channel.addEventListener('message', onMessage);
    channel.postMessage({ type: 'probe', page: ownerId });
  });
}

/**
 * On mount of owner [ownerId]: whether the declaration [storage] holds was left behind by another owner that is gone (a
 * reload's, a remount's: nothing answers on [channel] for it within [timeoutMs]), now taken over by [ownerId] and to be
 * cleared ([takeOverLeftBehind]). Without [channel], or for one stored with no owner, it is taken as left behind.
 * [cancelled]: the mount ended meanwhile, so nothing is taken over.
 */
export async function takeOverIfLeftBehind(
  storage: DeclarationStorage,
  channel: BroadcastChannel | null,
  ownerId: string,
  cancelled: () => boolean = () => false,
  timeoutMs: number = OWNER_PROBE_TIMEOUT_MS
): Promise<boolean> {
  const owner = storedDeclarationOwner(storage);
  if (owner === null || owner === ownerId) return false;
  // Awaited also without a probe, so nothing is taken over before a mount that ends at once (React StrictMode's
  // repeated effect setup) can cancel it: the repeated setup then finds the declaration still left behind.
  const open = channel && owner ? await ownerStillOpen(channel, owner, timeoutMs) : await Promise.resolve(false);
  return !cancelled() && takeOverLeftBehind(storage, owner, open, ownerId);
}
