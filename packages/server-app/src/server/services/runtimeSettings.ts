import fs from 'fs';
import path from 'path';
import { getPublicBaseUrl } from '../config';

export interface PersistedAiCoachConfig {
  provider: 'local' | 'openai' | 'anthropic' | 'gemini' | 'ollama';
  model: string;
  apiKey?: string;
  baseUrl?: string;
}

export interface PersistedHomeAssistantConfig {
  mqttBrokerUrl?: string;
  mqttUsername?: string;
  mqttPassword?: string;
  mqttTopicPrefix?: string;
  mqttDiscoveryEnabled?: boolean;
  webhookUrl?: string;
  webhookToken?: string;
  haUrl?: string;
  haToken?: string;
}

export interface PersistedMusicProvidersConfig {
  plexamp?: {
    plexampUrl?: string;
    plexServerUrl?: string;
    plexToken?: string;
  };
  youtube_music?: {
    apiUrl?: string;
    authToken?: string;
    haEntityId?: string;
  };
  apple_music?: {
    developerToken?: string;
    musicUserToken?: string;
    haEntityId?: string;
  };
  amazon_music?: {
    haEntityId?: string;
  };
}

export interface RuntimeSettingsData {
  publicUrlOverride?: string | null;
  authPasscodeHash?: string | null;
  authTrustLocalhost?: boolean;
  /** Legacy tokens could be obtained anonymously. Never use for authentication. */
  apiToken?: string | null;
  householdApiToken?: string | null;
  favoritePlaylistsByUser?: Record<string, string[]>;
  demoPipByUser?: Record<string, boolean>;
  lastRestoreAtMs?: number;
  experimentalModesEnabled?: boolean;
  aiCoach?: PersistedAiCoachConfig;
  homeAssistant?: PersistedHomeAssistantConfig;
  musicProviders?: PersistedMusicProvidersConfig;
}

function resolveSettingsFilePath(): string {
  if (process.env.SWONAL_SETTINGS_FILE) {
    return process.env.SWONAL_SETTINGS_FILE;
  }
  const baseDir = fs.existsSync('/data')
    ? '/data'
    : path.resolve(__dirname, '../../../data');
  return path.join(baseDir, 'swonal-settings.json');
}

let cachedFilePath: string | null = null;
let cachedSettings: RuntimeSettingsData | null = null;

export function invalidateRuntimeSettingsCache(): void {
  cachedFilePath = null;
  cachedSettings = null;
}

function readSettingsFile(): RuntimeSettingsData {
  const filePath = resolveSettingsFilePath();
  if (cachedSettings !== null && cachedFilePath === filePath) {
    return cachedSettings;
  }
  try {
    if (!fs.existsSync(filePath)) {
      cachedFilePath = filePath;
      cachedSettings = {};
      return cachedSettings;
    }
    const raw = fs.readFileSync(filePath, 'utf8');
    cachedFilePath = filePath;
    cachedSettings = JSON.parse(raw) as RuntimeSettingsData;
    return cachedSettings;
  } catch {
    cachedFilePath = filePath;
    cachedSettings = {};
    return cachedSettings;
  }
}

function writeSettingsFile(data: RuntimeSettingsData): void {
  const filePath = resolveSettingsFilePath();
  const dir = path.dirname(filePath);
  if (!fs.existsSync(dir)) {
    fs.mkdirSync(dir, { recursive: true });
  }
  fs.writeFileSync(filePath, JSON.stringify(data, null, 2), { encoding: 'utf8', mode: 0o600 });
  try {
    fs.chmodSync(filePath, 0o600);
  } catch {
    // Best-effort permission hardening on non-POSIX filesystems
  }
  cachedFilePath = filePath;
  cachedSettings = data;
}

export function getPublicUrlOverride(): string | null {
  const data = readSettingsFile();
  const val = (data.publicUrlOverride ?? '').trim().replace(/\/+$/, '');
  return val || null;
}

export function setPublicUrlOverride(url: string | null): string | null {
  const cleaned = (url ?? '').trim().replace(/\/+$/, '');
  const normalized =
    cleaned && !/^https?:\/\//i.test(cleaned) ? `https://${cleaned}` : cleaned;
  const current = readSettingsFile();
  writeSettingsFile({
    ...current,
    publicUrlOverride: normalized || null,
  });
  return normalized || null;
}

export function getEffectivePublicBaseUrl(): string {
  return getPublicUrlOverride() || getPublicBaseUrl();
}

export function getRuntimeSettings(): RuntimeSettingsData {
  return readSettingsFile();
}

export function updateRuntimeSettings(patch: Partial<RuntimeSettingsData>): RuntimeSettingsData {
  const next = { ...readSettingsFile(), ...patch };
  writeSettingsFile(next);
  return next;
}

export function getFavoritePlaylistIds(userId: string): string[] {
  const data = readSettingsFile();
  const map = data.favoritePlaylistsByUser;
  if (!map || !Object.prototype.hasOwnProperty.call(map, userId)) return [];
  const list = map[userId];
  return Array.isArray(list) ? list : [];
}

export function toggleFavoritePlaylistId(userId: string, playlistId: string): string[] {
  if (userId === '__proto__' || userId === 'constructor' || userId === 'prototype') {
    return [];
  }
  const data = readSettingsFile();
  const map: Record<string, string[]> = Object.assign(Object.create(null), data.favoritePlaylistsByUser ?? {});
  const existing = Object.prototype.hasOwnProperty.call(map, userId) && Array.isArray(map[userId]) ? map[userId] : [];
  const current = new Set(existing);
  if (current.has(playlistId)) {
    current.delete(playlistId);
  } else {
    current.add(playlistId);
  }
  const updated = Array.from(current);
  map[userId] = updated;
  writeSettingsFile({ ...data, favoritePlaylistsByUser: { ...map } });
  return updated;
}

export function getDemoPipEnabled(userId: string): boolean {
  const pending = pendingRestoreDemoPip.get(userId);
  if (pending !== undefined) return pending;
  const data = readSettingsFile();
  const map = data.demoPipByUser;
  if (!map || !Object.prototype.hasOwnProperty.call(map, userId)) return true;
  return typeof map[userId] === 'boolean' ? map[userId] : true;
}

const pendingRestoreDemoPip = new Map<string, boolean>();
let pendingRestoreAtMs: number | null = null;

export function setDemoPipEnabled(userId: string, enabled: boolean): boolean {
  const data = readSettingsFile();
  const map = { ...(data.demoPipByUser ?? {}) };
  for (const [k, v] of pendingRestoreDemoPip) {
    map[k] = v;
  }
  map[userId] = enabled;
  const next: RuntimeSettingsData = {
    ...data,
    demoPipByUser: map,
    ...(pendingRestoreAtMs !== null
      ? { lastRestoreAtMs: Math.max(data.lastRestoreAtMs ?? 0, pendingRestoreAtMs) }
      : {}),
  };
  writeSettingsFile(next);
  pendingRestoreDemoPip.clear();
  pendingRestoreAtMs = null;
  return enabled;
}

export function getLastRestoreAtMs(): number {
  const persisted = readSettingsFile().lastRestoreAtMs ?? 0;
  return Math.max(persisted, pendingRestoreAtMs ?? 0);
}

/**
 * Atomically persists post-commit restore settings (Demo PiP preferences + lastRestoreAtMs cursor
 * invalidation marker). If the disk write fails, pending entries remain queued so a subsequent
 * retry still flushes them even if the SQLite rows were already committed.
 */
export function commitRestoreRuntimeSettings(
  demoPipUpdates: ReadonlyArray<readonly [string, boolean]>,
  restoredAtMs: number | null
): void {
  for (const [uid, enabled] of demoPipUpdates) {
    pendingRestoreDemoPip.set(uid, enabled);
  }
  if (restoredAtMs !== null) {
    pendingRestoreAtMs = Math.max(pendingRestoreAtMs ?? 0, restoredAtMs);
  }
  if (pendingRestoreDemoPip.size === 0 && pendingRestoreAtMs === null) return;

  const data = readSettingsFile();
  const map = { ...(data.demoPipByUser ?? {}) };
  for (const [k, v] of pendingRestoreDemoPip) {
    map[k] = v;
  }
  const next: RuntimeSettingsData = {
    ...data,
    demoPipByUser: map,
    ...(pendingRestoreAtMs !== null
      ? { lastRestoreAtMs: Math.max(data.lastRestoreAtMs ?? 0, pendingRestoreAtMs) }
      : {}),
  };
  writeSettingsFile(next);
  pendingRestoreDemoPip.clear();
  pendingRestoreAtMs = null;
}

export function getExperimentalModesEnabled(): boolean {
  const data = readSettingsFile();
  return data.experimentalModesEnabled === true;
}

export function setExperimentalModesEnabled(enabled: boolean): boolean {
  const data = readSettingsFile();
  writeSettingsFile({ ...data, experimentalModesEnabled: Boolean(enabled) });
  return Boolean(enabled);
}
