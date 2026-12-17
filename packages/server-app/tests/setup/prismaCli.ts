import { execFileSync } from 'child_process';
import fs from 'fs';
import { createRequire } from 'module';
import path from 'path';

/** The server-app package root, where `prisma/schema.prisma` lives. */
export const packageRoot = path.resolve(__dirname, '../..');

/**
 * The Prisma CLI's JS entry point, from the `bin` of the `prisma` package this package resolves.
 * Run it through `process.execPath`: on Windows `node_modules/.bin/prisma` is a shell shim that
 * `execFileSync` cannot launch, and Node refuses to run `prisma.cmd` without `shell: true`.
 */
function prismaCliPath(): string {
  const requireFromPackage = createRequire(path.join(packageRoot, 'package.json'));
  const manifestPath = requireFromPackage.resolve('prisma/package.json');
  const { bin } = JSON.parse(fs.readFileSync(manifestPath, 'utf8')) as { bin?: string | Record<string, string> };
  const entry = typeof bin === 'string' ? bin : bin?.prisma;
  if (!entry) throw new Error(`No "prisma" bin entry in ${manifestPath}`);
  return path.resolve(path.dirname(manifestPath), entry);
}

/**
 * Runs the Prisma CLI from this package's root, straight through Node rather than `npx` (whose
 * package lookup and shell cost seconds per call on a loaded Windows machine). Throws on a non-zero
 * exit, with the CLI's output on the error.
 */
export function runPrisma(args: string[], env: NodeJS.ProcessEnv = process.env): void {
  execFileSync(process.execPath, [prismaCliPath(), ...args], { cwd: packageRoot, env, stdio: 'pipe' });
}
