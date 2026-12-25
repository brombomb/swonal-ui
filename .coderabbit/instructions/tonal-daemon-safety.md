---
id: tonal-daemon-safety
paths:
  - "packages/tonal-daemon/**/*.py"
---

Follow all Tonal Daemon safety and Python 3.8 rules in `AGENTS.md`. Path-specific reminders:

- **Python 3.8 (Termux):** No `X | Y` unions without `from __future__ import annotations`, no `match`/`case`, and no runtime builtin generic subscripts (`list[...]`, `dict[...]`).
- **Motor safety:** Keep resistance bounds (`5.0..200.0 lb`), heartbeat watchdog, fail-safe `disable_resistance()`, read-only link guards (`allow_motor_commands = False`), and ensure arm buttons never toggle weight.
- **Tests:** Cover motor or serial protocol changes with unit tests in `packages/tonal-daemon/tests/`.
