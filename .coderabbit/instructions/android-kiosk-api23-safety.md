---
id: android-kiosk-api23-safety
paths:
  - "packages/android-kiosk/**/*.kt"
---

Follow all Android Kiosk safety, API 23, and R8 rules in `AGENTS.md`. Path-specific reminders:

- **API 23 (`minSdk = 23`):** Flag API 24+ calls (`java.time.*`, `java.util.Base64`, `List.of`, `Map.of`, `removeIf`, `repeat`); prefer `IsoTime` and `Base64Compat`.
- **Safety & dialogs:** Check `repo.isWeightCurrentlyEngaged()` across both telemetry streams, override `BaseSwonalDialog.cancelableOnOutside`, unwind parent full-screen dialogs on safety-dismiss, and keep emergency `WEIGHT OFF` available even under `authRequired`.
- **R8 & parity:** Keep `@Serializable` models in `com.swonal.kiosk.*` covered by `proguard-rules.pro` and keep REST/SQLite changes in sync with `packages/server-app`.
