import 'dotenv/config';
import { StdioServerTransport } from '@modelcontextprotocol/sdk/server/stdio.js';
import { createSwonalMcpServer } from './mcpServer';
import { prisma } from '../db';
import { ensureSetLogPlanColumns } from '../setPlan';

async function main() {
  // The MCP tools read set logs; an older database may not have the plan columns yet.
  await ensureSetLogPlanColumns(prisma);
  const server = createSwonalMcpServer();
  const transport = new StdioServerTransport();
  await server.connect(transport);
  console.error('swonal-ui MCP server running on stdio');
}

main().catch((err) => {
  console.error('Failed to start MCP stdio server:', err);
  process.exit(1);
});
