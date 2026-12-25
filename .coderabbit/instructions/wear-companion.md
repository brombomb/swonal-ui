---
id: wear-companion
paths:
  - "packages/wear-companion/**/*.kt"
---

Wear OS (`wear`, `minSdk = 30`, `targetSdk = 35`) and Android phone (`mobile`, `minSdk = 28`, `targetSdk = 35`) companion apps with shared library (`shared`).

- **SDK & permission compatibility:** Preserve `BODY_SENSORS` compatibility mode on API 36 while `targetSdk = 35`, and verify permission changes have unit tests (e.g. `WearPermissionsTest`).
- **Offline/protocol parity:** Keep companion WebSocket/REST payloads aligned with `packages/android-kiosk` (`EmbeddedApiRouter`) and `packages/server-app`.
- **R8 & release builds:** Keep `@Serializable` / reflected models safe under release minification (`:wear:assembleRelease`, `:mobile:assembleRelease`).
