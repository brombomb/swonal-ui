import { afterAll, describe, expect, it, vi } from 'vitest';
import { createPrismaClient } from '../src/server/db';

// The MCP stdio entry shares this client, and stdout is its protocol channel.
describe('createPrismaClient', () => {
  const client = createPrismaClient({}, ['error']);
  afterAll(() => client.$disconnect());

  it('sends Prisma error logs to stderr, never stdout', async () => {
    const stdout = vi.spyOn(console, 'log').mockImplementation(() => {});
    const stderr = vi.spyOn(console, 'error').mockImplementation(() => {});
    try {
      await expect(client.$executeRawUnsafe('ALTER TABLE "NoSuchTable" ADD COLUMN "x" TEXT')).rejects.toThrow();
      expect(stdout).not.toHaveBeenCalled();
      expect(stderr.mock.calls.some(([line]) => String(line).startsWith('prisma:error'))).toBe(true);
    } finally {
      stdout.mockRestore();
      stderr.mockRestore();
    }
  });
});
