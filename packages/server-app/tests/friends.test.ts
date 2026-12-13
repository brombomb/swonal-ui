import { afterAll, afterEach, beforeAll, describe, expect, it, vi } from 'vitest';
import { generateSecretKey, getPublicKey, nip19, verifyEvent } from 'nostr-tools';
import { DEFAULT_USERS } from '../prisma/seed';
import { prisma } from '../src/server/db';
import { createSwonalServer, SwonalServerHandle } from '../src/server/index';
import {
  normalizePubkey,
  getOrCreateUserIdentity,
  addFriend,
  listFriends,
  removeFriend,
  publishWorkout,
  publishRoutine,
  importRoutine,
  publishReaction,
  getFeed,
  syncFeed,
  closePool,
  parseRelays,
  DEFAULT_RELAYS,
} from '../src/server/services/nostrFriendsService';

describe('Decentralized Peer-to-Peer Friends System (Nostr Protocol)', () => {
  let srv: SwonalServerHandle;
  let baseUrl: string;
  let testFriendPubkeyHex: string;
  let testFriendNpub: string;
  let importedTemplateId: string | null = null;

  beforeAll(async () => {
    srv = await createSwonalServer({ port: 0, connectDaemonWs: false });
    baseUrl = `http://127.0.0.1:${srv.port}`;

    // Generate a mock friend's Nostr identity
    const friendSk = generateSecretKey();
    testFriendPubkeyHex = getPublicKey(friendSk);
    testFriendNpub = nip19.npubEncode(testFriendPubkeyHex);
  });

  afterAll(async () => {
    closePool();
    if (importedTemplateId) {
      await prisma.workoutTemplate.delete({ where: { id: importedTemplateId } }).catch(() => {});
    }
    // Clean up friend activity & friend relations created during test
    await prisma.friend.deleteMany({
      where: { userId: DEFAULT_USERS.USER_ONE_ID },
    }).catch(() => {});
    await prisma.friendActivity.deleteMany({
      where: { friendPubkeyHex: testFriendPubkeyHex },
    }).catch(() => {});
    await srv.close();
    await prisma.$disconnect();
  });

  describe('Key & Identity Management', () => {
    it('normalizes npub and 64-character hex strings correctly', () => {
      const normalizedFromNpub = normalizePubkey(testFriendNpub);
      expect(normalizedFromNpub.pubkeyHex).toBe(testFriendPubkeyHex.toLowerCase());
      expect(normalizedFromNpub.npub).toBe(testFriendNpub);

      const normalizedFromHex = normalizePubkey(testFriendPubkeyHex);
      expect(normalizedFromHex.pubkeyHex).toBe(testFriendPubkeyHex.toLowerCase());
      expect(normalizedFromHex.npub).toBe(testFriendNpub);

      expect(() => normalizePubkey('invalid-key')).toThrow();
    });

    it('generates self-sovereign secp256k1 identity on demand and protects private keys', async () => {
      const identity = await getOrCreateUserIdentity(DEFAULT_USERS.USER_ONE_ID);
      expect(identity.userId).toBe(DEFAULT_USERS.USER_ONE_ID);
      expect(identity.npub).toMatch(/^npub1[0-9a-z]+$/);
      expect(identity.pubkeyHex).toMatch(/^[0-9a-f]{64}$/);
      expect(identity.shareWorkouts).toBe(true);
      expect(identity.relays.length).toBeGreaterThan(0);
      expect((identity as any).nostrPrivKeyHex).toBeUndefined();

      // Subsequent retrieval yields identical pubkey
      const cached = await getOrCreateUserIdentity(DEFAULT_USERS.USER_ONE_ID);
      expect(cached.pubkeyHex).toBe(identity.pubkeyHex);
    });
  });

  describe('Relays saved before the identity exists', () => {
    const PRIVATE_RELAYS = ['ws://127.0.0.1:7777'];
    const createdUserIds: string[] = [];

    async function createFreshUser(name: string): Promise<string> {
      const user = await prisma.user.create({ data: { name } });
      createdUserIds.push(user.id);
      return user.id;
    }

    afterAll(async () => {
      await prisma.user.deleteMany({ where: { id: { in: createdUserIds } } }).catch(() => {});
    });

    it('keeps relays posted before the first identity read (HTTP)', async () => {
      const userId = await createFreshUser('Relay First');

      const postRes = await fetch(`${baseUrl}/api/friends/identity/${userId}`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ relays: PRIVATE_RELAYS }),
      });
      expect(postRes.status).toBe(200);

      const getRes = await fetch(`${baseUrl}/api/friends/identity/${userId}`);
      expect(getRes.status).toBe(200);
      const identity = await getRes.json();
      expect(identity.npub).toMatch(/^npub1[0-9a-z]+$/);
      expect(identity.relays).toEqual(PRIVATE_RELAYS);

      const stored = await prisma.user.findUnique({ where: { id: userId }, select: { nostrRelays: true } });
      expect(JSON.parse(stored!.nostrRelays!)).toEqual(PRIVATE_RELAYS);
    });

    it('keeps saved relays when publishing a workout creates the identity', async () => {
      const userId = await createFreshUser('Relay First Share');
      await prisma.user.update({
        where: { id: userId },
        data: { nostrRelays: JSON.stringify(PRIVATE_RELAYS) },
      });

      // publishWorkout goes through getUserSecretKey, which creates the identity on demand
      const event = await publishWorkout(userId, {
        sessionId: 'relay-first-session',
        routineName: 'Relay Test Routine',
        totalVolumeLb: 1000,
        durationSec: 600,
      });
      expect(event).not.toBeNull();

      const stored = await prisma.user.findUnique({ where: { id: userId }, select: { nostrRelays: true } });
      expect(JSON.parse(stored!.nostrRelays!)).toEqual(PRIVATE_RELAYS);
    });

    it('still gives a user with no saved relays the defaults', async () => {
      const userId = await createFreshUser('No Relays');
      const identity = await getOrCreateUserIdentity(userId);
      expect(identity.relays).toEqual(DEFAULT_RELAYS);

      const stored = await prisma.user.findUnique({ where: { id: userId }, select: { nostrRelays: true } });
      expect(JSON.parse(stored!.nostrRelays!)).toEqual(DEFAULT_RELAYS);
    });

    it('leaves an existing identity and its relays unchanged', async () => {
      const userId = await createFreshUser('Existing Identity');
      const first = await getOrCreateUserIdentity(userId);
      await prisma.user.update({
        where: { id: userId },
        data: { nostrRelays: JSON.stringify(PRIVATE_RELAYS) },
      });

      const again = await getOrCreateUserIdentity(userId);
      expect(again.pubkeyHex).toBe(first.pubkeyHex);
      expect(again.npub).toBe(first.npub);
      expect(again.relays).toEqual(PRIVATE_RELAYS);
    });
  });

  describe('Relay list validation and stored-relay parsing', () => {
    const PRIVATE_RELAYS = ['wss://relay.private.example', 'ws://127.0.0.1:7777'];
    const createdUserIds: string[] = [];

    async function createPrivateRelayUser(name: string): Promise<string> {
      const user = await prisma.user.create({
        data: { name, nostrRelays: JSON.stringify(PRIVATE_RELAYS), shareWorkouts: true },
      });
      createdUserIds.push(user.id);
      return user.id;
    }

    async function postSettings(userId: string, body: unknown) {
      return fetch(`${baseUrl}/api/friends/identity/${userId}`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify(body),
      });
    }

    async function storedSettings(userId: string) {
      return prisma.user.findUnique({
        where: { id: userId },
        select: { nostrRelays: true, shareWorkouts: true },
      });
    }

    afterAll(async () => {
      await prisma.user.deleteMany({ where: { id: { in: createdUserIds } } }).catch(() => {});
    });

    it('rejects a mistyped relay instead of switching to the public defaults', async () => {
      const userId = await createPrivateRelayUser('Relay Typo');

      const res = await postSettings(userId, { relays: ['wss:/relay.private.example'], shareWorkouts: false });
      expect(res.status).toBe(400);
      const body = await res.json();
      expect(body.error).toMatch(/wss:\/relay\.private\.example/);
      expect(body.invalidRelays).toEqual(['wss:/relay.private.example']);

      // Nothing from the rejected request was saved, including shareWorkouts sent with it.
      const stored = await storedSettings(userId);
      expect(JSON.parse(stored!.nostrRelays!)).toEqual(PRIVATE_RELAYS);
      expect(stored!.shareWorkouts).toBe(true);
    });

    it('rejects the whole list when only some entries are invalid', async () => {
      const userId = await createPrivateRelayUser('Relay Partial');

      const res = await postSettings(userId, { relays: ['wss://relay.private.example', 'relay.backup.example', 'wss://'] });
      expect(res.status).toBe(400);
      expect((await res.json()).invalidRelays).toEqual(['relay.backup.example', 'wss://']);
      expect(JSON.parse((await storedSettings(userId))!.nostrRelays!)).toEqual(PRIVATE_RELAYS);
    });

    it('rejects an empty list, a non-string entry, and a relays value that is not a list (null included)', async () => {
      const userId = await createPrivateRelayUser('Relay Shapes');

      for (const relays of [[], ['wss://relay.private.example', 42], 'wss://relay.private.example', null]) {
        const res = await postSettings(userId, { relays, shareWorkouts: false });
        expect(res.status, JSON.stringify(relays)).toBe(400);
        const body = await res.json();
        expect(body.error).toMatch(/ws:\/\/ or wss:\/\//);
        expect(Array.isArray(body.invalidRelays)).toBe(true);
      }
      // Nothing from the rejected requests was saved, including the shareWorkouts sent with them.
      const stored = await storedSettings(userId);
      expect(JSON.parse(stored!.nostrRelays!)).toEqual(PRIVATE_RELAYS);
      expect(stored!.shareWorkouts).toBe(true);
    });

    it('saves a valid list trimmed, and leaves relays alone when none are sent', async () => {
      const userId = await createPrivateRelayUser('Relay Valid');

      const res = await postSettings(userId, { relays: ['  wss://relay.other.example  ', 'ws://10.0.0.5:7777'] });
      expect(res.status).toBe(200);
      expect(JSON.parse((await res.json()).nostrRelays)).toEqual(['wss://relay.other.example', 'ws://10.0.0.5:7777']);

      const toggle = await postSettings(userId, { shareWorkouts: false });
      expect(toggle.status).toBe(200);
      const stored = await storedSettings(userId);
      expect(JSON.parse(stored!.nostrRelays!)).toEqual(['wss://relay.other.example', 'ws://10.0.0.5:7777']);
      expect(stored!.shareWorkouts).toBe(false);
    });

    it('reads stored relays: unset or empty means the defaults, unusable means none', () => {
      expect(parseRelays(null)).toEqual(DEFAULT_RELAYS);
      expect(parseRelays(undefined)).toEqual(DEFAULT_RELAYS);
      expect(parseRelays('')).toEqual(DEFAULT_RELAYS);
      expect(parseRelays('[]')).toEqual(DEFAULT_RELAYS);
      expect(parseRelays(JSON.stringify(PRIVATE_RELAYS))).toEqual(PRIVATE_RELAYS);

      // A set but damaged value never becomes the public defaults.
      expect(parseRelays('{not json')).toBeNull();
      expect(parseRelays('"wss://relay.private.example"')).toBeNull();
      expect(parseRelays('[42]')).toBeNull();
      expect(parseRelays('["wss:/relay.private.example"]')).toBeNull();
      // Usable entries are kept, the rest skipped.
      expect(parseRelays('["wss://relay.private.example", 42, "relay.other"]')).toEqual([
        'wss://relay.private.example',
      ]);
    });

    it('accepts an upper-case ws:// or wss:// prefix but still rejects a missing slash', async () => {
      const userId = await createPrivateRelayUser('Relay Case');

      const ok = await postSettings(userId, { relays: ['WSS://Relay.Private.Example'] });
      expect(ok.status).toBe(200);
      expect(JSON.parse((await ok.json()).nostrRelays)).toEqual(['WSS://Relay.Private.Example']);

      const bad = await postSettings(userId, { relays: ['WSS:/Relay.Private.Example'] });
      expect(bad.status).toBe(400);
      expect((await bad.json()).invalidRelays).toEqual(['WSS:/Relay.Private.Example']);
    });

    describe('when the stored relay setting is unusable', () => {
      afterEach(() => {
        vi.restoreAllMocks();
      });

      it('shares and syncs with no relays instead of the public defaults', async () => {
        const userId = await createPrivateRelayUser('Relay Corrupt');
        await getOrCreateUserIdentity(userId);
        await prisma.user.update({ where: { id: userId }, data: { nostrRelays: '{not json' } });
        const warn = vi.spyOn(console, 'warn').mockImplementation(() => {});

        // The identity reports no relays rather than the defaults.
        expect((await getOrCreateUserIdentity(userId)).relays).toEqual([]);

        // The workout is still signed and cached locally, but not sent anywhere.
        const event = await publishWorkout(userId, {
          sessionId: 'corrupt-relays-session',
          routineName: 'Relay Test Routine',
          totalVolumeLb: 1000,
          durationSec: 600,
        });
        expect(event).not.toBeNull();
        expect(warn).toHaveBeenCalledWith(expect.stringMatching(/not publishing event/));

        await expect(syncFeed(userId)).resolves.toEqual({ syncedCount: 0 });
        expect(warn).toHaveBeenCalledWith(expect.stringMatching(/not syncing the feed/));

        expect((await storedSettings(userId))!.nostrRelays).toBe('{not json');
      });

      it('does not replace an unusable value with the defaults when creating the identity', async () => {
        const userId = await createPrivateRelayUser('Relay Corrupt Before Identity');
        await prisma.user.update({ where: { id: userId }, data: { nostrRelays: '[42]' } });

        const identity = await getOrCreateUserIdentity(userId);
        expect(identity.relays).toEqual([]);
        expect((await storedSettings(userId))!.nostrRelays).toBe('[42]');
      });

      it('publishes to the usable entries of a mixed list only', async () => {
        const userId = await createPrivateRelayUser('Relay Mixed');
        await getOrCreateUserIdentity(userId);
        await prisma.user.update({
          where: { id: userId },
          data: { nostrRelays: '["wss://relay.private.example", 42]' },
        });
        const warn = vi.spyOn(console, 'warn').mockImplementation(() => {});

        expect((await getOrCreateUserIdentity(userId)).relays).toEqual(['wss://relay.private.example']);
        await publishWorkout(userId, {
          sessionId: 'mixed-relays-session',
          routineName: 'Relay Test Routine',
          totalVolumeLb: 1000,
          durationSec: 600,
        });
        expect(warn).not.toHaveBeenCalled();
      });
    });
  });

  describe('Friend Management', () => {
    let createdFriendId: string;

    it('adds a friend via npub and prevents self-friending', async () => {
      const myIdentity = await getOrCreateUserIdentity(DEFAULT_USERS.USER_ONE_ID);
      await expect(addFriend(DEFAULT_USERS.USER_ONE_ID, myIdentity.npub)).rejects.toThrow(
        /Cannot add yourself/i
      );

      const friend = await addFriend(
        DEFAULT_USERS.USER_ONE_ID,
        testFriendNpub,
        'Sarah Connor'
      );
      expect(friend.displayName).toBe('Sarah Connor');
      expect(friend.pubkeyHex).toBe(testFriendPubkeyHex.toLowerCase());
      expect(friend.npub).toBe(testFriendNpub);
      createdFriendId = friend.id;

      const friendsList = await listFriends(DEFAULT_USERS.USER_ONE_ID);
      expect(friendsList.some((f) => f.id === createdFriendId)).toBe(true);
    });

    it('removes a friend cleanly', async () => {
      await removeFriend(DEFAULT_USERS.USER_ONE_ID, createdFriendId);
      const friendsList = await listFriends(DEFAULT_USERS.USER_ONE_ID);
      expect(friendsList.some((f) => f.id === createdFriendId)).toBe(false);

      // Re-add for following feed tests
      await addFriend(DEFAULT_USERS.USER_ONE_ID, testFriendNpub, 'Sarah Connor');
    });
  });

  describe('Event Signing & Feed Verification', () => {
    it('signs and verifies workout completion events (kind 30101)', async () => {
      const event = await publishWorkout(DEFAULT_USERS.USER_ONE_ID, {
        sessionId: 'test-session-123',
        routineName: 'Chest Hypertrophy',
        totalVolumeLb: 18500,
        durationSec: 2400,
        prs: ['Bench Press'],
        setLogs: [
          {
            exercise: { name: 'Bench Press' },
            weightLb: 225,
            repsCompleted: 8,
            volumeLb: 1800,
          },
          // 6 full reps + 4 lighter Burnout reps: all 10 count in the rep total.
          {
            exercise: { name: 'Bench Press' },
            weightLb: 200,
            repsCompleted: 6,
            assistedReps: 4,
            volumeLb: 1950,
          },
          // A negative lighter-rep count adds nothing.
          {
            exercise: { name: 'Bench Press' },
            weightLb: 200,
            repsCompleted: 5,
            assistedReps: -3,
            volumeLb: 1000,
          },
        ],
      });

      expect(event).not.toBeNull();
      if (!event) return;

      expect(event.kind).toBe(30101);
      expect(verifyEvent(event)).toBe(true);

      const parsed = JSON.parse(event.content);
      expect(parsed.routineName).toBe('Chest Hypertrophy');
      expect(parsed.totalVolumeLb).toBe(18500);
      expect(parsed.setsCount).toBe(3);
      expect(parsed.repsCount).toBe(23);
      expect(parsed.prs).toContain('Bench Press');
    });

    it('publishes and imports routine templates (kind 30102)', async () => {
      // Create a test routine template
      const template = await prisma.workoutTemplate.create({
        data: {
          userId: DEFAULT_USERS.USER_ONE_ID,
          name: 'P2P Test Routine',
          description: 'A great upper routine',
          blocksJson: JSON.stringify([{ name: 'Warmup' }]),
        },
      });

      const event = await publishRoutine(DEFAULT_USERS.USER_ONE_ID, template.id);
      expect(event.kind).toBe(30102);
      expect(verifyEvent(event)).toBe(true);

      // Import the routine
      const imported = await importRoutine(DEFAULT_USERS.USER_ONE_ID, event.id);
      expect(imported.name).toContain('P2P Test Routine');
      importedTemplateId = imported.id;

      // Clean up original template
      await prisma.workoutTemplate.delete({ where: { id: template.id } });
    });

    it('publishes reaction events (kind 7) and aggregates in getFeed', async () => {
      const workoutEvent = await publishWorkout(DEFAULT_USERS.USER_ONE_ID, {
        sessionId: 'test-session-react',
        routineName: 'Leg Day Annihilation',
        totalVolumeLb: 22000,
        durationSec: 3000,
      });
      expect(workoutEvent).not.toBeNull();
      if (!workoutEvent) return;

      const reaction = await publishReaction(
        DEFAULT_USERS.USER_ONE_ID,
        workoutEvent.id,
        workoutEvent.pubkey,
        '🔥'
      );
      expect(reaction.kind).toBe(7);
      expect(verifyEvent(reaction)).toBe(true);

      const feed = await getFeed(DEFAULT_USERS.USER_ONE_ID);
      const post = feed.find((item) => item.id === workoutEvent.id);
      expect(post).toBeDefined();
      expect(post?.reactions.some((r) => r.emoji === '🔥')).toBe(true);
    });
  });

  describe('REST API Endpoints (/api/friends)', () => {
    it('GET /api/friends/identity/:userId returns self-sovereign identity', async () => {
      const res = await fetch(`${baseUrl}/api/friends/identity/${DEFAULT_USERS.USER_ONE_ID}`);
      expect(res.status).toBe(200);
      const body = (await res.json()) as any;
      expect(body.npub).toMatch(/^npub1/);
      expect(body.shareWorkouts).toBe(true);
      expect(Array.isArray(body.relays)).toBe(true);
      expect(body.nostrPrivKeyHex).toBeUndefined();
    });

    it('POST /api/friends/identity/:userId updates relay and share preferences', async () => {
      const res = await fetch(`${baseUrl}/api/friends/identity/${DEFAULT_USERS.USER_ONE_ID}`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
          shareWorkouts: false,
          relays: ['wss://relay.damus.io', 'wss://nos.lol'],
        }),
      });
      expect(res.status).toBe(200);
      const updated = (await res.json()) as any;
      expect(updated.shareWorkouts).toBe(false);

      // Re-enable
      await fetch(`${baseUrl}/api/friends/identity/${DEFAULT_USERS.USER_ONE_ID}`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ shareWorkouts: true }),
      });
    });

    it('GET /api/friends/:userId and POST /api/friends/:userId manage friends over HTTP', async () => {
      // Add a friend
      const postRes = await fetch(`${baseUrl}/api/friends/${DEFAULT_USERS.USER_ONE_ID}`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
          npubOrHex: testFriendNpub,
          displayName: 'Coach John',
        }),
      });
      expect(postRes.status).toBe(200);
      const friendData = (await postRes.json()) as any;
      expect(friendData.displayName).toBe('Coach John');

      // List friends
      const listRes = await fetch(`${baseUrl}/api/friends/${DEFAULT_USERS.USER_ONE_ID}`);
      expect(listRes.status).toBe(200);
      const listData = (await listRes.json()) as any[];
      expect(listData.some((f) => f.id === friendData.id)).toBe(true);

      // Delete friend
      const delRes = await fetch(
        `${baseUrl}/api/friends/${DEFAULT_USERS.USER_ONE_ID}/${friendData.id}`,
        { method: 'DELETE' }
      );
      expect(delRes.status).toBe(200);
    });

    it('GET /api/friends/feed/:userId returns structured activity feed with reactions', async () => {
      const res = await fetch(`${baseUrl}/api/friends/feed/${DEFAULT_USERS.USER_ONE_ID}`);
      expect(res.status).toBe(200);
      const feed = (await res.json()) as any[];
      expect(Array.isArray(feed)).toBe(true);
      if (feed.length > 0) {
        expect(feed[0]).toHaveProperty('id');
        expect(feed[0]).toHaveProperty('kind');
        expect(feed[0]).toHaveProperty('payload');
        expect(feed[0]).toHaveProperty('reactions');
      }
    });

    it('POST /api/friends/react/:userId records reactions to posts', async () => {
      const feedRes = await fetch(`${baseUrl}/api/friends/feed/${DEFAULT_USERS.USER_ONE_ID}`);
      const feed = (await feedRes.json()) as any[];
      if (feed.length > 0) {
        const target = feed[0];
        const reactRes = await fetch(`${baseUrl}/api/friends/react/${DEFAULT_USERS.USER_ONE_ID}`, {
          method: 'POST',
          headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify({
            targetEventId: target.id,
            targetPubkey: target.authorPubkey,
            emoji: '🏆',
          }),
        });
        expect(reactRes.status).toBe(200);
        const data = (await reactRes.json()) as any;
        expect(data.success).toBe(true);
      }
    });
  });
});
