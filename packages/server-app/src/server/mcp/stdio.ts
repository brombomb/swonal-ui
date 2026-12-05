import 'dotenv/config';
import { StdioServerTransport } from '@modelcontextprotocol/sdk/server/stdio.js';
import { createSwonalMcpServer } from './mcpServer';
import { prisma } from '../db';
import { ensureExerciseColumns, ensureSetLogColumns, ensureUserColumns } from '../services/schemaUpgrade';

async function main() {
  // Same columns the HTTP server adds at startup; stdout is the MCP channel, so log to stderr.
  await ensureExerciseColumns(prisma, (m) => console.error(m)).catch((err) =>
    console.error('[schema] adding Exercise columns failed:', err)
  );
  await ensureSetLogColumns(prisma, (m) => console.error(m)).catch((err) =>
    console.error('[schema] adding SetLog columns failed:', err)
  );
  await ensureUserColumns(prisma, (m) => console.error(m)).catch((err) =>
    console.error('[schema] adding User columns failed:', err)
  );
  const server = createSwonalMcpServer();
  const transport = new StdioServerTransport();
  await server.connect(transport);
  console.error('swonal-ui MCP server running on stdio');
}

main().catch((err) => {
  console.error('Failed to start MCP stdio server:', err);
  process.exit(1);
});
