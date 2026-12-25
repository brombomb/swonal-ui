---
id: server-app-parity
paths:
  - "packages/server-app/**/*.ts"
  - "packages/server-app/**/*.tsx"
---

Follow dual-engine parity and test-isolation rules in `AGENTS.md`. Path-specific reminders:

- Validate inputs, errors, and Prisma SQLite queries on REST/WebSocket routes.
- Keep payload/schema parity with `packages/android-kiosk` (`EmbeddedApiRouter` / `EmbeddedSwonalServer` / `SwonalDatabase`).
- Ensure tests use isolated temporary SQLite databases (never `.env` or `packages/server-app/prisma/data/swonal.db`).
