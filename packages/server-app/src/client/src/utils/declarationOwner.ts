// Which owner stored a declaration a tab's sessionStorage holds: an owner is one mount of the page's state hook (one
// per page load, and another after a remount such as Lock Now). A reload keeps that storage, and so does a tab
// duplicated from it (the browser copies it), so on mount an owner takes a declaration as left behind only on proof
// that the owner that stored it is gone: that owner noted itself closed in this tab's storage as it went (a reload's,
// a remount's). Anything else (no such note: an open tab this one was duplicated from, slow to answer, or a page that
// ended without noting it) is never cleared from here: a hold left stale beats one dropped under an open tab.

import { UNSAVED_CLEAR, UNSAVED_CLEAR_PENDING, type PersistedDeclaration } from './accessoryDeclaration';
import { isAccessoryType } from './accessories';

/** Where the declaration this tab holds is kept (sessionStorage), so a reload of the tab can clear it. */
export const DECLARED_ACCESSORY_KEY = 'swonal_declared_accessory';
/** The owner that made or took over that declaration (the one that answers for it). */
export const DECLARED_BY_KEY = 'swonal_declared_accessory_page';
/** The owner that made it, which its clear names: kept when another owner takes it over. */
export const DECLARATION_OWNER_KEY = 'swonal_declared_accessory_owner';
/**
 * Set while a clear is owed as unsaved (answered `NOT_PERSISTED`, followed or refused by a declaration that wasn't
 * saved, or still owed when its page declared again): the id of the server's daemon link it failed on ('' unknown), so
 * a reload sends it again only once another link is seen, unless its resend was out ([UNSAVED_CLEAR_PENDING_KEY]).
 */
export const UNSAVED_CLEAR_LINK_KEY = 'swonal_declared_accessory_unsaved_clear';
/**
 * The owners those unsaved clears name (a JSON array): kept apart from the declaration's, which a newer declaration
 * replaces.
 */
export const UNSAVED_CLEAR_OWNER_KEY = 'swonal_declared_accessory_unsaved_clear_owner';
/** Set while a clear of the first of those owners went out with no reply yet ([UNSAVED_CLEAR_PENDING]). */
export const UNSAVED_CLEAR_PENDING_KEY = 'swonal_declared_accessory_unsaved_clear_pending';
/**
 * The owner that last went away for good in this tab (a reload, a page closed, a remount): noted as it goes, so the
 * next mount here knows a declaration that owner stored was left behind.
 */
export const CLOSED_OWNER_KEY = 'swonal_declared_accessory_closed_owner';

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
  for (const key of [
    DECLARED_ACCESSORY_KEY,
    DECLARED_BY_KEY,
    DECLARATION_OWNER_KEY,
    UNSAVED_CLEAR_LINK_KEY,
    UNSAVED_CLEAR_OWNER_KEY,
    UNSAVED_CLEAR_PENDING_KEY,
  ]) {
    storage.removeItem(key);
  }
}

/**
 * Stores what owner [ownerId]'s declaration tells it ([declared], see [PersistedDeclaration]): a declaration it made,
 * only unsaved clears owed (with [daemonLinkId], the server's daemon link they failed on), or nothing owed; and
 * [unsavedClearOwners], the owners the unsaved clears still owed name (null: none), kept with a declaration made after
 * them (with the link they failed on), so that declaration doesn't drop them. Throws when storage fails.
 */
export function storeDeclaration(
  storage: DeclarationStorage,
  declared: PersistedDeclaration,
  ownerId: string,
  daemonLinkId: string | null,
  unsavedClearOwners: string[] | null = null
): void {
  if (declared === UNSAVED_CLEAR || declared === UNSAVED_CLEAR_PENDING) {
    // No declaration (nor a clear of one) owed any more: only the unsaved clears, under this owner.
    storage.setItem(DECLARED_ACCESSORY_KEY, UNSAVED_CLEAR);
    if (declared === UNSAVED_CLEAR_PENDING) storage.setItem(UNSAVED_CLEAR_PENDING_KEY, '1');
    else storage.removeItem(UNSAVED_CLEAR_PENDING_KEY);
    storage.setItem(DECLARED_BY_KEY, ownerId);
    storage.removeItem(DECLARATION_OWNER_KEY);
    storage.setItem(UNSAVED_CLEAR_LINK_KEY, daemonLinkId ?? '');
    storage.setItem(UNSAVED_CLEAR_OWNER_KEY, JSON.stringify(unsavedClearOwners ?? [ownerId]));
  } else if (declared) {
    storage.setItem(DECLARED_ACCESSORY_KEY, declared);
    storage.setItem(DECLARED_BY_KEY, ownerId);
    storage.setItem(DECLARATION_OWNER_KEY, ownerId);
    storage.removeItem(UNSAVED_CLEAR_PENDING_KEY);
    if (unsavedClearOwners === null) {
      storage.removeItem(UNSAVED_CLEAR_LINK_KEY);
      storage.removeItem(UNSAVED_CLEAR_OWNER_KEY);
    } else {
      if (storage.getItem(UNSAVED_CLEAR_LINK_KEY) === null) storage.setItem(UNSAVED_CLEAR_LINK_KEY, daemonLinkId ?? '');
      storage.setItem(UNSAVED_CLEAR_OWNER_KEY, JSON.stringify(unsavedClearOwners));
    }
  } else {
    forgetDeclaration(storage);
  }
}

/**
 * The owners stored under [UNSAVED_CLEAR_OWNER_KEY] ([stored]): a JSON array of strings, or [fallback] alone when
 * there is none or it can't be read.
 */
function ownerList(stored: string | null, fallback: string): string[] {
  try {
    const parsed: unknown = stored === null ? null : JSON.parse(stored);
    if (Array.isArray(parsed) && parsed.length > 0 && parsed.every((o) => typeof o === 'string')) return parsed;
  } catch {
    // Not a list: read as none.
  }
  return [fallback];
}

/** What an earlier mount left owed ([leftBehindDeclaration]). */
export type LeftBehind = {
  /** The owner a clear of the declaration names ('' when an earlier version stored none). */
  owner: string;
  /** Whether a declaration (or a clear of it no reply settled) is owed: false when only an unsaved clear is. */
  held: boolean;
  /** For a clear owed as unsaved, the daemon link it failed on ('' unknown); null when none is owed. */
  unsavedClearLink: string | null;
  /** The owners those unsaved clears name; null when none is owed. */
  unsavedClearOwners: string[] | null;
  /** Whether a clear of the first of them went out with no reply to it yet ([UNSAVED_CLEAR_PENDING]). */
  unsavedClearPending: boolean;
};

/**
 * The declaration [storage] holds, once taken over ([takeOverIfLeftBehind]). Unreadable storage reads as an ordinary
 * declaration of no named owner.
 */
export function leftBehindDeclaration(storage: DeclarationStorage): LeftBehind {
  try {
    const owner = storage.getItem(DECLARATION_OWNER_KEY) ?? '';
    const unsavedClearLink = storage.getItem(UNSAVED_CLEAR_LINK_KEY);
    return {
      owner,
      held: isAccessoryType(storage.getItem(DECLARED_ACCESSORY_KEY)),
      unsavedClearLink,
      unsavedClearOwners: unsavedClearLink === null ? null : ownerList(storage.getItem(UNSAVED_CLEAR_OWNER_KEY), owner),
      unsavedClearPending: unsavedClearLink !== null && storage.getItem(UNSAVED_CLEAR_PENDING_KEY) !== null,
    };
  } catch {
    return { owner: '', held: true, unsavedClearLink: null, unsavedClearOwners: null, unsavedClearPending: false };
  }
}

/**
 * Once owner [ownerId] found owner [owner] (from [storedDeclarationOwner]) open ([open]: it answered) or gone (false:
 * it noted itself closed, [ownerClosed]): whether to clear the declaration [storage] holds as left behind. Not if
 * [ownerId] declared since (its own id is stored then). An open owner's copy (in a tab duplicated from it) is dropped
 * and left to that tab, even if the storage fails. A gone owner's [ownerId] takes over (so a tab duplicated from this
 * one leaves it to [ownerId]) and clears; with storage failing it is cleared all the same.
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

/**
 * Owner [ownerId] is going away for good (its page unloaded and not kept for going back, or its mount ended): noted in
 * this tab's storage, so the next mount here takes a declaration it stored as left behind ([takeOverIfLeftBehind]).
 * Only while it answers for the declaration stored ([DECLARED_BY_KEY]): an owner that holds none (a new mount still
 * checking an earlier one's, as in StrictMode's repeated effect setup) leaves that earlier owner's note as it is.
 */
export function noteOwnerClosed(storage: DeclarationStorage, ownerId: string): void {
  try {
    if (storage.getItem(DECLARED_BY_KEY) === ownerId) storage.setItem(CLOSED_OWNER_KEY, ownerId);
  } catch {
    // Storage unavailable: its declaration is then never taken as left behind (it stays held: fails safe).
  }
}

/** Owner [ownerId] is (again) open: a note that it closed (StrictMode's repeated effect setup) goes. */
export function noteOwnerOpen(storage: DeclarationStorage, ownerId: string): void {
  try {
    if (storage.getItem(CLOSED_OWNER_KEY) === ownerId) storage.removeItem(CLOSED_OWNER_KEY);
  } catch {
    // Storage unavailable: nothing was noted either.
  }
}

/** Whether owner [owner] noted itself closed in [storage] ([noteOwnerClosed]): proof it is gone. */
export function ownerClosed(storage: DeclarationStorage, owner: string): boolean {
  try {
    return storage.getItem(CLOSED_OWNER_KEY) === owner;
  } catch {
    return false;
  }
}

/** The BroadcastChannel the owners of this origin's pages ask and answer on. */
export const DECLARATION_OWNER_CHANNEL = 'swonal-accessory-declaration-owner';
/** How long an owner waits for the one that stored a declaration to answer that it is open. */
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

/**
 * Whether owner [ownerId] answered on [channel] within [timeoutMs] that it is open. False is no proof it is gone:
 * BroadcastChannel sets no deadline for an answer, so an open tab may just be slow.
 */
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
 * On mount of owner [ownerId]: whether the declaration [storage] holds was left behind by another owner that is gone,
 * now taken over by [ownerId] and to be cleared ([takeOverLeftBehind]). Gone only on proof: that owner noted itself
 * closed in this tab's storage ([ownerClosed]: a reload's, a remount's). One stored with no owner (an earlier version)
 * is taken as left behind too: its clear names [ownerId]'s own owner id, which the daemon refuses for any declaration
 * another app made. Otherwise the owner may be open (a tab this one was duplicated from) and nothing is cleared: if it
 * answers on [channel] within [timeoutMs], the copy here is dropped and left to it; with no answer (or no channel) it
 * is left as it is, unknown (a stale hold beats one dropped under an open tab). [cancelled]: the mount ended
 * meanwhile, so nothing is taken over or dropped.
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
  if (!owner || ownerClosed(storage, owner)) {
    // Awaited, so nothing is taken over before a mount that ends at once (React StrictMode's repeated effect setup)
    // can cancel it: the repeated setup then finds the declaration still left behind.
    await Promise.resolve();
    return !cancelled() && takeOverLeftBehind(storage, owner, false, ownerId);
  }
  if (channel && (await ownerStillOpen(channel, owner, timeoutMs)) && !cancelled()) {
    takeOverLeftBehind(storage, owner, true, ownerId);
  }
  return false;
}
