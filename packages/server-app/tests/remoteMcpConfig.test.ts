import { expect, it } from 'vitest';
import { remoteMcpConfig } from '../src/client/src/utils/remoteMcpConfig';

const lan = 'http://192.168.1.2:3000/mcp';

it.each([lan, 'http://localhost.example/mcp', 'http://localhost@remote.example/mcp', 'invalid'])(
  'omits bearer credentials for %s with either authentication mode', url => {
    for (const passcode of [false, true]) {
      const { config } = remoteMcpConfig(url, 'secret', passcode, true, null);
      expect(JSON.stringify(config)).not.toContain('Bearer');
    }
  }
);

it.each(['https://home.example/mcp', 'http://localhost/mcp', 'http://127.0.0.1/mcp', 'http://[::1]/mcp'])(
  'keeps usable credentials on %s', url => {
    const { config } = remoteMcpConfig(url, 'secret', false, false, null);
    expect(config.mcpServers['swonal-ui'].headers?.Authorization).toBe('Bearer secret');
    expect(remoteMcpConfig(url, null, false, false, null).config.mcpServers['swonal-ui'].headers).toBeUndefined();
  }
);

it('scopes tunnel confirmation to an explicitly configured endpoint', () => {
  const config = (url: string, configured: boolean) => remoteMcpConfig(url, 'secret', false, configured, lan);
  expect(config(lan, true).config.mcpServers['swonal-ui'].headers?.Authorization).toBe('Bearer secret');
  expect(config(lan, false).canConfirmTunnel).toBe(false);
  expect(JSON.stringify(config(lan, false))).not.toContain('secret');
  expect(JSON.stringify(config(lan + '/other', true))).not.toContain('secret');
});
