import crypto from 'crypto';
import type { IncomingMessage } from 'http';
import type { Request, Response } from 'express';
import { getRuntimeSettings, updateRuntimeSettings } from './runtimeSettings';

const SESSION_COOKIE_NAME = 'swonal_session';
const SESSION_TTL_MS = 30 * 24 * 60 * 60 * 1000;
const EPHEMERAL_COOKIE_SECRET = crypto.randomBytes(32).toString('hex');

/** The API token set in the environment (`SWONAL_API_TOKEN`), if any. */
function envApiToken(): string | undefined {
  return process.env.SWONAL_API_TOKEN?.trim() || undefined;
}

function getCookieSecret(): string {
  // An old bearer may have been disclosed before the upgrade. Never use
  // bearer credentials as cookie signing keys, even during migration.
  return process.env.SWONAL_SESSION_SECRET?.trim() || EPHEMERAL_COOKIE_SECRET;
}

/**
 * The API token kiosks and MCP clients use. When `SWONAL_API_TOKEN` is set, that token is the one: it is
 * returned as is and nothing is generated or saved, so logging in or opening Settings can't replace the token
 * every paired kiosk already uses. Without it, a token saved in runtime settings, or a new one generated and saved.
 */
export function configuredApiToken(): string | undefined {
  return envApiToken() || getRuntimeSettings().householdApiToken?.trim() || undefined;
}

export function ensureApiToken(): string {
  const configured = configuredApiToken();
  if (configured) return configured;
  const generated = crypto.randomBytes(24).toString('hex');
  updateRuntimeSettings({ apiToken: null, householdApiToken: generated });
  return generated;
}

export function hashPasscode(passcode: string): string {
  const salt = crypto.randomBytes(16).toString('hex');
  const derived = crypto.scryptSync(passcode, salt, 64).toString('hex');
  return `${salt}:${derived}`;
}

export function verifyPasscodeHash(passcode: string, stored: string): boolean {
  const [salt, expectedHex] = stored.split(':');
  if (!salt || !expectedHex) return false;
  const derived = crypto.scryptSync(passcode, salt, 64);
  const expected = Buffer.from(expectedHex, 'hex');
  if (derived.length !== expected.length) return false;
  return crypto.timingSafeEqual(derived, expected);
}

export function isAuthEnabled(): boolean {
  if (process.env.SWONAL_AUTH_PASSCODE?.trim()) return true;
  return Boolean(getRuntimeSettings().authPasscodeHash);
}

export function isLocalhostTrusted(): boolean {
  const settings = getRuntimeSettings();
  return settings.authTrustLocalhost ?? true;
}

export function verifyPasscode(candidate: string): boolean {
  const envPass = process.env.SWONAL_AUTH_PASSCODE?.trim();
  if (envPass) {
    const a = Buffer.from(candidate, 'utf8');
    const b = Buffer.from(envPass, 'utf8');
    return a.length === b.length && crypto.timingSafeEqual(a, b);
  }
  const stored = getRuntimeSettings().authPasscodeHash;
  if (!stored) return false;
  return verifyPasscodeHash(candidate, stored);
}

function isLoopbackIp(rawIp: string): boolean {
  const ip = rawIp.trim().replace(/^::ffff:/i, '');
  if (!ip) return false;
  return ip === '127.0.0.1' || ip === '::1';
}

export function isDirectLocalhost(req: IncomingMessage): boolean {
  // Never trust a proxied request as direct localhost (prevents X-Forwarded-For spoofing)
  if (req.headers['x-forwarded-for'] || req.headers['forwarded'] || req.headers['cf-connecting-ip']) {
    return false;
  }
  const remoteAddr = req.socket?.remoteAddress || '';
  return isLoopbackIp(remoteAddr);
}

function parseCookies(cookieHeader: string | undefined): Record<string, string> {
  if (!cookieHeader) return {};
  const out: Record<string, string> = {};
  for (const part of cookieHeader.split(';')) {
    const eq = part.indexOf('=');
    if (eq <= 0) continue;
    const k = part.slice(0, eq).trim();
    const v = part.slice(eq + 1).trim();
    try {
      out[k] = decodeURIComponent(v);
    } catch {
      out[k] = v;
    }
  }
  return out;
}

export function createSessionCookieValue(): string {
  const payload = { iat: Date.now(), nonce: crypto.randomBytes(8).toString('hex') };
  const payloadB64 = Buffer.from(JSON.stringify(payload), 'utf8').toString('base64url');
  const sig = crypto
    .createHmac('sha256', getCookieSecret())
    .update(payloadB64)
    .digest('base64url');
  return `${payloadB64}.${sig}`;
}

export function verifySessionCookieValue(raw: string | undefined): boolean {
  if (!raw) return false;
  const dotIdx = raw.indexOf('.');
  if (dotIdx <= 0) return false;
  const payloadB64 = raw.slice(0, dotIdx);
  const sig = raw.slice(dotIdx + 1);
  const expectedSig = crypto
    .createHmac('sha256', getCookieSecret())
    .update(payloadB64)
    .digest('base64url');
  const a = Buffer.from(sig, 'utf8');
  const b = Buffer.from(expectedSig, 'utf8');
  if (a.length !== b.length || !crypto.timingSafeEqual(a, b)) return false;
  try {
    const parsed = JSON.parse(Buffer.from(payloadB64, 'base64url').toString('utf8')) as {
      iat?: number;
    };
    return typeof parsed.iat === 'number' && Date.now() - parsed.iat <= SESSION_TTL_MS;
  } catch {
    return false;
  }
}

export function isRequestAuthenticated(
  req: IncomingMessage,
  options?: { allowQueryToken?: boolean }
): boolean {
  // Network reachability alone must not grant household access (including
  // sync, MCP, token retrieval and passcode setup). A previously public
  // runtime token or cookie cannot bootstrap access with the lock off.
  const passcode = isAuthEnabled();
  if (isLocalhostTrusted() && isDirectLocalhost(req)) return true;

  const token = passcode ? configuredApiToken() : envApiToken();
  if (token) {
    const matchesApiToken = (provided: string): boolean => {
      const a = Buffer.from(provided, 'utf8');
      const b = Buffer.from(token, 'utf8');
      return a.length === b.length && crypto.timingSafeEqual(a, b);
    };
    const authHeader = req.headers.authorization;
    if (authHeader?.startsWith('Bearer ')) {
      if (matchesApiToken(authHeader.slice(7).trim())) return true;
    }
    if (passcode && options?.allowQueryToken && req.url) {
      try {
        const parsedUrl = new URL(req.url, 'http://localhost');
        const tokenParam = parsedUrl.searchParams.get('token') || '';
        if (tokenParam && matchesApiToken(tokenParam)) return true;
      } catch {
        // ignore URL parse failure
      }
    }
  }

  if (!passcode) return false;
  const cookies = parseCookies(req.headers.cookie);
  return verifySessionCookieValue(cookies[SESSION_COOKIE_NAME]);
}

export function setSessionCookie(req: Request, res: Response): void {
  const isHttps = req.secure || req.get('x-forwarded-proto') === 'https';
  res.cookie(SESSION_COOKIE_NAME, createSessionCookieValue(), {
    httpOnly: true,
    sameSite: 'lax',
    secure: isHttps,
    maxAge: SESSION_TTL_MS,
    path: '/',
  });
}

export function clearSessionCookie(res: Response): void {
  res.clearCookie(SESSION_COOKIE_NAME, { path: '/' });
}
