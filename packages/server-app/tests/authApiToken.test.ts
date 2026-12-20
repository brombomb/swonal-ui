import fs from 'fs';
import type { IncomingMessage } from 'http';
import os from 'os';
import path from 'path';
import { afterAll, afterEach, beforeAll, beforeEach, describe, expect, it } from 'vitest';
import { createSwonalServer, SwonalServerHandle } from '../src/server/index';
import { ensureApiToken, isRequestAuthenticated } from '../src/server/services/authService';
import { invalidateRuntimeSettingsCache, updateRuntimeSettings } from '../src/server/services/runtimeSettings';

// SWONAL_API_TOKEN is the token kiosks and MCP clients are paired with. Logging in to the web dashboard (or
// opening Settings, which shows the token) used to generate a new token and save it in runtime settings, where
// it took precedence over the environment's: every paired kiosk then got 401 on sync. These tests pin that the
// environment's token stays the one handed out and accepted.

const ENV_TOKEN = 'env-token-0123456789abcdef0123456789abcdef01234567';
const PASSCODE = '8185';

function lanRequest(headers: Record<string, string> = {}, url = '/api/themes'): IncomingMessage {
  return { headers, url, socket: { remoteAddress: '192.168.0.123' } } as unknown as IncomingMessage;
}

function savedSettings(file: string): Record<string, unknown> {
  return JSON.parse(fs.readFileSync(file, 'utf8')) as Record<string, unknown>;
}

describe('API token with SWONAL_API_TOKEN set', () => {
  let tmpDir: string;
  let settingsFile: string;
  const prev = {
    settingsFile: process.env.SWONAL_SETTINGS_FILE,
    token: process.env.SWONAL_API_TOKEN,
    passcode: process.env.SWONAL_AUTH_PASSCODE,
  };

  beforeAll(() => {
    tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'swonal-auth-token-'));
    settingsFile = path.join(tmpDir, 'swonal-settings.json');
    process.env.SWONAL_SETTINGS_FILE = settingsFile;
  });

  beforeEach(() => {
    // Passcode on, localhost not trusted, so every check below goes through the token / cookie path.
    fs.writeFileSync(settingsFile, JSON.stringify({ authTrustLocalhost: false }), 'utf8');
    invalidateRuntimeSettingsCache();
    process.env.SWONAL_API_TOKEN = ENV_TOKEN;
    process.env.SWONAL_AUTH_PASSCODE = PASSCODE;
  });

  afterEach(() => {
    invalidateRuntimeSettingsCache();
  });

  afterAll(() => {
    const restore = (key: string, value: string | undefined) => {
      if (value === undefined) delete process.env[key];
      else process.env[key] = value;
    };
    restore('SWONAL_SETTINGS_FILE', prev.settingsFile);
    restore('SWONAL_API_TOKEN', prev.token);
    restore('SWONAL_AUTH_PASSCODE', prev.passcode);
    invalidateRuntimeSettingsCache();
    fs.rmSync(tmpDir, { recursive: true, force: true });
  });

  it('hands out the environment token and saves nothing', () => {
    expect(ensureApiToken()).toBe(ENV_TOKEN);
    expect(ensureApiToken()).toBe(ENV_TOKEN);
    expect(savedSettings(settingsFile).apiToken).toBeUndefined();
  });

  it('keeps accepting the environment token after ensureApiToken runs (login, Settings page)', () => {
    ensureApiToken();
    invalidateRuntimeSettingsCache();
    expect(isRequestAuthenticated(lanRequest({ authorization: `Bearer ${ENV_TOKEN}` }))).toBe(true);
  });

  it('accepts both the environment token and a token an older version saved', () => {
    updateRuntimeSettings({ apiToken: 'saved-by-an-older-version' });
    expect(isRequestAuthenticated(lanRequest({ authorization: `Bearer ${ENV_TOKEN}` }))).toBe(true);
    expect(isRequestAuthenticated(lanRequest({ authorization: 'Bearer saved-by-an-older-version' }))).toBe(true);
    // ensureApiToken still hands out the environment's token, the one kiosks are told to use.
    expect(ensureApiToken()).toBe(ENV_TOKEN);
  });

  it('refuses a wrong or missing token', () => {
    expect(isRequestAuthenticated(lanRequest({ authorization: 'Bearer nope' }))).toBe(false);
    expect(isRequestAuthenticated(lanRequest({ authorization: `Bearer ${ENV_TOKEN}x` }))).toBe(false);
    expect(isRequestAuthenticated(lanRequest())).toBe(false);
  });

  it('accepts the environment token as a query token only where allowed', () => {
    const req = lanRequest({}, `/ws/sync?token=${ENV_TOKEN}`);
    expect(isRequestAuthenticated(req, { allowQueryToken: true })).toBe(true);
    expect(isRequestAuthenticated(req)).toBe(false);
  });

  it('without SWONAL_API_TOKEN, generates one token, saves it and keeps it', () => {
    delete process.env.SWONAL_API_TOKEN;
    const first = ensureApiToken();
    expect(first).toMatch(/^[0-9a-f]{48}$/);
    invalidateRuntimeSettingsCache();
    expect(ensureApiToken()).toBe(first);
    expect(savedSettings(settingsFile).apiToken).toBe(first);
    expect(isRequestAuthenticated(lanRequest({ authorization: `Bearer ${first}` }))).toBe(true);
  });
});

describe('logging in does not lock out kiosks paired with SWONAL_API_TOKEN', () => {
  let tmpDir: string;
  let settingsFile: string;
  let srv: SwonalServerHandle;
  let baseUrl: string;
  const prev = {
    settingsFile: process.env.SWONAL_SETTINGS_FILE,
    token: process.env.SWONAL_API_TOKEN,
    passcode: process.env.SWONAL_AUTH_PASSCODE,
  };

  beforeAll(async () => {
    tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'swonal-auth-login-'));
    settingsFile = path.join(tmpDir, 'swonal-settings.json');
    process.env.SWONAL_SETTINGS_FILE = settingsFile;
    process.env.SWONAL_API_TOKEN = ENV_TOKEN;
    process.env.SWONAL_AUTH_PASSCODE = PASSCODE;
    // The test client connects from 127.0.0.1: turn localhost trust off so the token is really checked.
    fs.writeFileSync(settingsFile, JSON.stringify({ authTrustLocalhost: false }), 'utf8');
    invalidateRuntimeSettingsCache();
    srv = await createSwonalServer({ port: 0, connectDaemonWs: false });
    baseUrl = `http://127.0.0.1:${srv.port}`;
  });

  afterAll(async () => {
    await srv.close();
    const restore = (key: string, value: string | undefined) => {
      if (value === undefined) delete process.env[key];
      else process.env[key] = value;
    };
    restore('SWONAL_SETTINGS_FILE', prev.settingsFile);
    restore('SWONAL_API_TOKEN', prev.token);
    restore('SWONAL_AUTH_PASSCODE', prev.passcode);
    invalidateRuntimeSettingsCache();
    fs.rmSync(tmpDir, { recursive: true, force: true });
  });

  it('login, then the Settings token request: the kiosk token still works and is the one shown', async () => {
    const kioskGet = () =>
      fetch(`${baseUrl}/api/auth/status`, { headers: { Authorization: `Bearer ${ENV_TOKEN}` } });
    const protectedGet = () =>
      fetch(`${baseUrl}/api/exercises`, { headers: { Authorization: `Bearer ${ENV_TOKEN}` } });

    expect((await protectedGet()).status).toBe(200);
    expect((await fetch(`${baseUrl}/api/exercises`)).status).toBe(401);
    expect((await kioskGet()).ok).toBe(true);

    const login = await fetch(`${baseUrl}/api/auth/login`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ passcode: PASSCODE }),
    });
    expect(login.status).toBe(200);
    const cookie = (login.headers.get('set-cookie') ?? '').split(';')[0];
    expect(cookie).toMatch(/^swonal_session=/);

    const token = await fetch(`${baseUrl}/api/auth/token`, { headers: { Cookie: cookie } });
    expect(token.status).toBe(200);
    expect(((await token.json()) as { apiToken: string }).apiToken).toBe(ENV_TOKEN);

    expect((await protectedGet()).status).toBe(200);
    expect(savedSettings(settingsFile).apiToken).toBeUndefined();
  });
});
