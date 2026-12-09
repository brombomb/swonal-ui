// Which page stored a declaration a tab's sessionStorage holds. A reload keeps that storage, and so does a tab
// duplicated from it (the browser copies it), so on load a page asks whether the page that stored the declaration is
// still open before taking it as left behind: only a closed page's (a reload's) is cleared, never an open tab's.

/** Where the declaration this tab holds is kept (sessionStorage), so a reload of the tab can clear it. */
export const DECLARED_ACCESSORY_KEY = 'swonal_declared_accessory';
/** The page (one load of a tab) that made or took over that declaration. */
export const DECLARED_BY_KEY = 'swonal_declared_accessory_page';

/** The part of sessionStorage used here. */
export type DeclarationStorage = Pick<Storage, 'getItem' | 'setItem' | 'removeItem'>;

/**
 * The page that stored the declaration [storage] holds ('' when it names none, as an earlier version stored none), or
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

/**
 * Once this page ([pageId]) asked whether page [owner] (from [storedDeclarationOwner]) is still open ([open]):
 * whether to clear the declaration [storage] holds as left behind. Not if this page declared since (its own id is
 * stored then). An open owner's copy (in a tab duplicated from it) is dropped and left to that tab, even if the
 * storage fails. Otherwise this page takes it over (so a tab duplicated from this one leaves it to this page) and
 * clears it; with storage failing it is cleared all the same.
 */
export function takeOverLeftBehind(storage: DeclarationStorage, owner: string, open: boolean, pageId: string): boolean {
  if (open) {
    try {
      if (storage.getItem(DECLARED_BY_KEY) === owner) {
        storage.removeItem(DECLARED_ACCESSORY_KEY);
        storage.removeItem(DECLARED_BY_KEY);
      }
    } catch {
      // Left to the open tab all the same.
    }
    return false;
  }
  try {
    if (storage.getItem(DECLARED_BY_KEY) !== (owner || null)) return false;
    storage.setItem(DECLARED_BY_KEY, pageId);
  } catch {
    // Storage unavailable: cleared all the same.
  }
  return true;
}

/** The BroadcastChannel the pages of this origin ask and answer on. */
export const DECLARATION_OWNER_CHANNEL = 'swonal-accessory-declaration-owner';
/** How long a page waits for the page that stored a declaration to answer before taking it as closed. */
export const OWNER_PROBE_TIMEOUT_MS = 1000;

type OwnerMessage = { type: 'probe' | 'open'; page: string };

function ownerMessage(data: unknown): OwnerMessage | null {
  if (typeof data !== 'object' || data === null) return null;
  const { type, page } = data as Record<string, unknown>;
  return (type === 'probe' || type === 'open') && typeof page === 'string' ? { type, page } : null;
}

/** Answers other pages asking whether page [pageId] (this one) is still open. */
export function answerOwnerProbes(channel: BroadcastChannel, pageId: string): void {
  channel.addEventListener('message', (event: MessageEvent) => {
    const msg = ownerMessage(event.data);
    if (msg?.type === 'probe' && msg.page === pageId) channel.postMessage({ type: 'open', page: pageId });
  });
}

/** Whether page [ownerId] is still open: it answers on [channel] within [timeoutMs]. */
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
