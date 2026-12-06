import 'dotenv/config';
import { StdioServerTransport } from '@modelcontextprotocol/sdk/server/stdio.js';
import { createSwonalMcpServer } from './mcpServer';
import { prisma } from '../db';
import { runStartupSchemaUpgrades } from '../services/schemaUpgrade';

async function main() {
  // Same upgrades, and the same failure handling, as the HTTP server: a failed SetLog upgrade throws
  // and main() exits. stdout is the MCP channel, so log to stderr.
  await runStartupSchemaUpgrades(prisma, (m) => console.error(m));
  const server = createSwonalMcpServer();
  const transport = new StdioServerTransport();
  await server.connect(transport);
  console.error('swonal-ui MCP server running on stdio');
}

main().catch((err) => {
  console.error('Failed to start MCP stdio server:', err);
  process.exit(1);
});
