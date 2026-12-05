import 'dotenv/config';
import { StdioServerTransport } from '@modelcontextprotocol/sdk/server/stdio.js';
import { createSwonalMcpServer } from './mcpServer';
import { prisma } from '../db';
import { ensureExerciseColumns, ensureTemplateColumns } from '../services/schemaUpgrade';
import { ensureSetLogPlanColumns } from '../setPlan';

// stdout carries only MCP protocol messages (the transport writes them with process.stdout.write).
// Prisma prints its string-form error logs with console.log, so send console.log to stderr here.
console.log = (...args: unknown[]) => console.error(...args);

async function main() {
  // Same columns the HTTP server adds at startup; stdout is the MCP channel, so log to stderr.
  await ensureExerciseColumns(prisma, (m) => console.error(m)).catch((err) =>
    console.error('[schema] adding Exercise columns failed:', err)
  );
  await ensureTemplateColumns(prisma, (m) => console.error(m)).catch((err) =>
    console.error('[schema] adding WorkoutTemplate columns failed:', err)
  );
  // The MCP tools read set logs; an older database may not have the plan columns yet. A failure
  // here (locked or read-only database) is logged, not fatal: the server app adds them on start too.
  try {
    await ensureSetLogPlanColumns(prisma);
  } catch (err) {
    console.error('Could not check the SetLog plan columns:', err);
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
