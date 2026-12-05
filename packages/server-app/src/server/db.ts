import { Prisma, PrismaClient } from '@prisma/client';

type LogLevel = 'warn' | 'error';

/**
 * A Prisma client whose own logs go to stderr. Prisma prints `emit: 'stdout'` logs with console.log,
 * and on the MCP stdio entry stdout is the protocol channel, so any non-protocol line there (a
 * startup schema-upgrade race logs a Prisma error) can break the client.
 */
export function createPrismaClient(
  options: Omit<Prisma.PrismaClientOptions, 'log'> = {},
  levels: LogLevel[] = process.env.NODE_ENV === 'development' ? ['warn', 'error'] : ['error']
): PrismaClient {
  const client = new PrismaClient({
    ...options,
    log: levels.map((level) => ({ emit: 'event' as const, level })),
  }) as unknown as PrismaClient<Prisma.PrismaClientOptions, LogLevel>;
  for (const level of levels) {
    client.$on(level, (e: Prisma.LogEvent) => console.error(`prisma:${level} ${e.message}`));
  }
  return client as unknown as PrismaClient;
}

const globalForPrisma = globalThis as unknown as {
  prisma: PrismaClient | undefined;
};

export const prisma = globalForPrisma.prisma ?? createPrismaClient();

if (process.env.NODE_ENV !== 'production') {
  globalForPrisma.prisma = prisma;
}
