import { defineConfig } from 'vitest/config';

export default defineConfig({
  test: {
    include: ['tests/**/*.test.ts'],
    globalSetup: ['tests/setup/seedDatabase.ts'],
    setupFiles: ['tests/setup/isolateDatabase.ts'],
    environment: 'node',
  },
});
