export interface HealthWarning {
  code: string;
  message: string;
}

/**
 * Warnings from GET /api/health. A missing or malformed list means nothing to show: the kiosk's
 * built-in server sends none, and nor does a server to a caller who is not signed in.
 */
export function parseHealthWarnings(body: unknown): HealthWarning[] {
  const warnings = (body as { warnings?: unknown } | null)?.warnings;
  if (!Array.isArray(warnings)) return [];
  return warnings.filter(
    (w): w is HealthWarning => typeof w?.code === 'string' && typeof w?.message === 'string'
  );
}
