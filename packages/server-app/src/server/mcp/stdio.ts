import dotenv from 'dotenv';
import { StdioServerTransport } from '@modelcontextprotocol/sdk/server/stdio.js';
import { createSwonalMcpServer } from './mcpServer';
import { prisma } from '../db';
import { recoverCatalogPublication } from '../services/programImport';
import { runStartupSchemaUpgrades } from '../services/schemaUpgrade';

if (process.env.SWONAL_SKIP_DOTENV !== '1') {
  dotenv.config();
}

async function main() {
  // Same upgrades, and the same failure handling, as the HTTP server: a failed SetLog upgrade throws
  // and main() exits. stdout is the MCP channel, so log to stderr.
  await runStartupSchemaUpgrades(prisma, (m) => console.error(m));
  try {
    await recoverCatalogPublication();
  } catch {
    console.error('Program catalog unavailable until recovery succeeds.');
  }
  const server = createSwonalMcpServer();
  const transport = new StdioServerTransport();
  await server.connect(transport);
  console.error('swonal-ui MCP server running on stdio');
}

main().catch((err) => {
  console.error('Failed to start MCP stdio server:', err);
  process.exit(1);
});
