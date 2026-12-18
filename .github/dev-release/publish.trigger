SIM Hub Dev prerelease trigger — 2026-12-18
Release base: 0.19.0; source: develop after unified R4 operation recovery integration.
Scope: schema-14 operation journal with exact-ID replay/409 conflicts and event-purge rollback fence; Web operation center and Android operation/recovery journals for OTA, pending SMS, token, node-key rotation and reset lifecycle; shared-pool replay evidence; 1 strict local OTA metadata migration; isolated local lab CLI with API29/30/35 emulators, Playwright, P2P sandbox and real coturn verification.
Require exact-commit CI, Security scan, six CodeQL jobs, P2P preview/android-sandbox and Android API 29/30 compatibility; signed OCI/APK prerelease.
Physical-device acceptance was explicitly waived for this Dev prerelease; no experimental P2P promotion to Stable.
