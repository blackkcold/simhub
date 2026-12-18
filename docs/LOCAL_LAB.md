# Local Lab: simulator, isolated test services and automation CLI

`scripts/simhub_lab.py` is the local-only automation entry point for SIM Hub.
It never touches production, never pushes commits/branches and never starts a
release workflow. State lives in `$SIMHUB_LAB_DIR` (default
`$HOME/.cache/simhub-lab/<repo-name>`, mode 0700).

## Quick start

```bash
python3 scripts/simhub_lab.py doctor --json
python3 scripts/simhub_lab.py bootstrap --install-flock
python3 scripts/simhub_lab.py python --json
python3 scripts/simhub_lab.py web --json
python3 scripts/simhub_lab.py ops --json
python3 scripts/simhub_lab.py relay start --json
python3 scripts/simhub_lab.py relay enroll --json
python3 scripts/simhub_lab.py relay status --json
python3 scripts/simhub_lab.py relay stop --json
```

`bootstrap --with-gradle --with-emulator --api 35,29,30` installs a pinned
Gradle 9.6.0 toolchain, Android command-line tools/emulator and (when the
upstream repository has arm64-v8a images) the AVDs `simhub-api35`,
`simhub-api29`, `simhub-api30`. If an arm64 image is unavailable on Apple
Silicon, the CLI reports an explicit skip; API29/30 still run in CI. On macOS,
`brew install flock` removes the environment-only `scripts/test_backup.py`
failure.

`bootstrap --with-playwright` installs Playwright 1.56.1 and Chromium for real
browser UX checks. It may create `node_modules` in the repository like CI.

## Isolated services

- **Web Relay**: `relay start` launches the real Python Relay against the
  persistent isolated SQLite DB in `$SIMHUB_LAB_DIR/relay` (run `relay reset`
  to clear it) on a loopback random port with a synthetic admin token.
  Use `relay enroll` for a synthetic device (JSON written 0600).
- **Android acceptance Relay**: `android acceptance` reuses
  `scripts/cloud_android_relay.py` with an ephemeral HTTPS CA/certificate and
  `adb reverse tcp:18443 tcp:18443`, builds the `cloudAcceptance` variant and
  runs `scripts/run_cloud_android_acceptance.sh`. The ephemeral CA file under
  `android/app/src/cloudAcceptance/res/raw/` is overwritten per run and removed
  in cleanup.
- **Emulator**: `android min-api` and `android acceptance` boot an arm64 AVD
  headless (`-no-window -no-audio -no-boot-anim -gpu swiftshader_indirect`),
  wait for `sys.boot_completed`, run instrumentation and stop the emulator
  unless `--keep` is passed. Only the CLI-started emulator is stopped.
  `android p2p` builds the preview and runs host sandbox plus optional loopback
  TURN without booting an AVD; CI's emulator job runs `PeerInstrumentedTest`.
- **Fault/recovery**: `ops` runs operation-contract and idempotency/replay tests;
  `ops --recover` repeats response-loss/idempotency scenarios.

## CLI commands

| Command | Purpose |
|---|---|
| `doctor` | tool/SDK/venv/blocker report (`--json`) |
| `bootstrap` | venv pinned deps, optional Gradle/Android/Playwright/flock |
| `python` | full discovered Python regressions in the lab venv |
| `web` / `web --ui` | Web regression checks and Playwright UI suite |
| `relay start/stop/status/logs/reset/enroll` | isolated local test Relay lifecycle |
| `android jvm/lint/build` | Gradle JVM/lint/variant builds |
| `android min-api` | `NodeRecoveryInstrumentedTest` on available API29/30 AVDs |
| `android acceptance` | API35 isolated HTTPS Relay instrumentation suite |
| `android p2p [--turn]` | Dev `p2pPreview` build/sandbox; optional coturn |
| `ops [--recover]` | R4 operation contract + replay/recovery checks |
| `all [--no-emulator] [--with-ui] [--with-p2p]` | orchestrated stages, writes `lab-report.json` |
| `clean [--dry-run] [--yes]` | inspect/remove only this lab directory |

All commands support non-interactive execution; failure leaves logs under the
lab directory (`relay/relay.log`, `emulator/*.log`, `lab-report.json`).

## Simulation coverage and limits

Simulated locally as far as available: real Relay SQLite/WAL and HTTP/HTTPS,
Android APK/instrumentation on an emulator with GSM signal, battery and geo
fixes, Playwright Chromium UI, process restart/disconnect fault injection,
P2P protocol/sandbox and optional loopback TURN.

Not proven by local lab or CI: physical SIM carrier delivery, multi-SIM radio
behaviour, OEM Doze/background permissions, real biometrics/Keystore hardware
authentication, real Android installer prompts, real CGNAT/TURN/network
handover, production Relay deployment/upgrade. Reports must state these as
external gates rather than treating green emulator tests as hardware proof.
