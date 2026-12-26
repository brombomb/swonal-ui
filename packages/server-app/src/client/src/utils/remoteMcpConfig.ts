// Clipboard, QR and preview must all use the same credential decision.
export function remoteMcpConfig(
  url: string,
  token: string | null,
  passcodeEnabled: boolean,
  configuredEndpoint: boolean,
  confirmedTunnel: string | null
) {
  let endpoint: URL | undefined;
  try {
    const parsed = new URL(url);
    if (!parsed.username && !parsed.password) endpoint = parsed;
  } catch {
    // An invalid override must never receive credentials.
  }
  const loopback = endpoint && ['localhost', '127.0.0.1', '[::1]'].includes(endpoint.hostname);
  const http = endpoint?.protocol === 'http:';
  const credential = token || (passcodeEnabled ? '<YOUR_SWONAL_API_TOKEN>' : null);
  const canConfirmTunnel = Boolean(credential && configuredEndpoint && http && !loopback);
  const secure = endpoint?.protocol === 'https:' || (http && loopback) ||
    (canConfirmTunnel && confirmedTunnel === url);
  const headers = secure && credential ? { Authorization: `Bearer ${credential}` } : undefined;
  return {
    canConfirmTunnel,
    config: { mcpServers: { 'swonal-ui': { url: endpoint?.href ?? url, headers } } },
  };
}
