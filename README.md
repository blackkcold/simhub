<div align="center">

<img src="docs/assets/brand-banner.svg" width="100%" alt="SIM Hub — private SMS / SIM management" />

# SIM Hub

**Self-hosted Android SMS gateway and multi-SIM manager.**

Turn a spare Android phone or supported Linux cellular modem into your personal SMS relay. Manage conversations, accessible OTPs and SIM identities in a browser, PWA or native Android controller with end-to-end encryption.

[简体中文](README.zh-CN.md) · **English**

[![CI](https://github.com/blackkcold/simhub/actions/workflows/ci.yml/badge.svg)](https://github.com/blackkcold/simhub/actions/workflows/ci.yml)
[![Release](https://img.shields.io/github/v/release/blackkcold/simhub)](https://github.com/blackkcold/simhub/releases/latest)
[![MITNC](https://img.shields.io/badge/license-MITNC--1.0-blue)](LICENSE)

Android uses **one native Material 3 shell** for SIM Node and Management Center, with distinct role themes, adaptive navigation and on-device end-to-end decryption.

[Stable APK + Server](https://github.com/blackkcold/simhub/releases/latest) · [Dev releases](https://github.com/blackkcold/simhub/releases) · [Install the relay](docs/INSTALLATION.md) · [Enroll Android](docs/ANDROID_SETUP.md)

</div>

## Who is SIM Hub for?

- **Spare phone, multiple SIMs:** Keep authorized local SIMs/eSIMs in your own Android device; read their available SMS in one private conversation workspace with clear device/SIM labels.
- **Remote SMS access:** Open the HTTPS Web/PWA controller from another device and decrypt locally. Pair approved readers and reply only when the selected SIM and its message mode permit sending.
- **Self-hosted cellular modem:** Enroll a supported modem on Linux instead of an Android device. Follow the [modem setup guide](docs/INSTALLATION.md#7-enroll-a-linux--dji-modem-node).

Start with a Linux relay and [Android setup](docs/ANDROID_SETUP.md); the Android node requires Android 10+ and suitable SMS permissions. A controller does not require its own SIM. SIM Hub is not a voice-call service or an OTP bypass; protected SMS and offline/OEM restrictions still apply. See [SMS modes](#sms-modes-and-response-time) and [security boundaries](#security-and-boundaries).

## Interface previews

**Web / PWA · Conversations and direct replies**

![Desktop SMS conversations and reply composer preview](docs/assets/ui-desktop.svg)

**Web / PWA · Devices, SIM identities and diagnostics**

![Device and SIM overview, SMS sync and diagnostics preview](docs/assets/ui-devices.svg)

**Android · One app, two native modes**

<table>
<tr><th>Native SIM Node · Teal</th><th>Native Management Center · Indigo</th></tr>
<tr>
<td width="50%"><img src="docs/assets/ui-android.svg" alt="SIM Node native Android dashboard, illustrative data" width="100%"></td>
<td width="50%"><img src="docs/assets/ui-android-controller.svg" alt="Native Android management center overview with encrypted devices and command status, illustrative data" width="100%"></td>
</tr>
</table>

**Android · Compact SIM Node settings hub**

![Illustrative native SIM Node settings hub: live status, immediate sync, categorized configuration](docs/assets/ui-android-settings.svg)

**Mobile Web / PWA · Responsive encrypted conversation**

<p align="center"><img src="docs/assets/ui-mobile.svg" alt="Mobile responsive Web PWA conversation preview" width="43%"></p>

**Unfolded Android · Adaptive dual-pane SMS workspace (companion read-only mode)**

![Illustrative unfolded Android conversation view](docs/assets/ui-android-fold.svg)

<sub>Updated vector UI previews are based on the current Web/PWA and native Android layouts, with synthetic data; they are not live screenshots.</sub>

## Native Android experience

Use SIM Hub as a **SIM Node**, **Management Center**, or both. A native Material 3 shell offers adaptive navigation, separate role themes, paged messages and encrypted device management; browser authentication stays in the trusted system browser.

**SIM Node settings:** Five compact native categories, adaptive foldable layout and on-demand diagnostics.

**Same-phone approval:** Scan the QR or import a trusted HTTPS address, authenticate in the **system browser**, unlock the existing Vault and verify the fingerprint. Native access uses a Keystore signing identity. Browser WebAuthn and optional biometric app locking do not provide hardware-authenticated Vault decryption.

## Features

| Capability | What it does |
|---|---|
| **SMS and OTP** | Local/remote conversations, OTP extraction for accessible texts, SIM tags, filters and paging; read-only companion mode versus permission-gated full SMS-handler sending |
| **Send center** | Encrypted drafts, fixed device/SIM routes and original-command reconciliation; uncertain delivery stays explicit |
| **History search** | Cancellable client-side search of retained history, with coverage; queries stay local |
| **SIM labels** | Encrypted aliases/phone labels sync across controllers; source identity stays fixed |
| **Devices and SIMs** | Android / Linux modem nodes, SIM channel identity, signal, battery, Wi-Fi, installed app version and task states |
| **Private telemetry & one-shot location** | Battery/Wi-Fi/SIM gauges; opt-in Node Key–encrypted location, separately authorized remote requests and user-triggered OpenStreetMap viewing. [Details](docs/DEVICE_TELEMETRY_LOCATION.md) |
| **Shared SMS (opt-in)** | Authorized members decrypt an encrypted common pool with source attribution, history pagination, revocation and key rotation |
| **Pairing and security** | QR/link or eight-digit pairing code and fingerprint, one Global Vault, independent Node Keys, password/TOTP/Passkeys, native controller identity |
| **Reliability** | Encrypted local queue, manual immediate command/SMS sync, older-history rescan, foreground HTTPS long-poll, offline retry and durable acknowledgements |
| **Reset and OTA** | Remote unpair and recovery states, signed APK self-updates, opt-in Android remote OTA, verified Rootless Docker Relay upgrades |
| **Diagnostics** | Redacted logs, SMS Provider tests, CDM inspection and locally authorized Shizuku Shell console |

Editable SVG icons are in [design/icons](design/icons), with matching Android VectorDrawables.

## How it works

```mermaid
flowchart LR
  A["SIM / eSIM\nAndroid or modem"] -->|"Encrypted events"| B["Self-hosted relay\nCiphertext only"]
  B -->|"HTTPS"| C["Web / PWA\nLocal decrypt + reply"]
  C -->|"Encrypted SMS commands"| B
  B --> A
```

## Quick deployment

Requires **Linux + Docker Compose + Python 3**, two DNS names pointing to your server (for example `admin.example.com` and `node.example.com`), and inbound TCP **80/443**. Do **not** expose port **8787** publicly.

```bash
git clone https://github.com/blackkcold/simhub.git
cd simhub
python3 scripts/setup.py --admin-domain admin.example.com --node-domain node.example.com
```

The installer checks DNS / Docker / ports, creates the Admin Token, TOTP and owner-only `.env`, then starts Relay and Caddy HTTPS. **You must create DNS records at your provider.** For an existing Nginx / Caddy / Traefik proxy, add `--mode external` and configure dual-host TLS routing yourself.

Open the management URL, log in, initialize the single encrypted Global Vault once (or unlock it with the existing Vault password), then install the signed Android APK, enroll by QR/code and grant SMS receive/read/send permissions. Keeping the built-in Messages app as default is supported; switching to SIM Hub as the default SMS handler is optional.

**Stable / Dev:** [Release channel guide](docs/RELEASE_CHANNELS.md).

## Updates and compatibility tools

**Relay:** Signed, digest-pinned Rootless Docker upgrades with backup and rollback. [Deployment](docs/DEPLOYMENT.md).

**Android:** Signed APK checks work without pairing. Android 16+ can enable opt-in remote OTA with platform confirmation. [Remote OTA](docs/REMOTE_OTA.md).

**Compatibility lab:** On-device Shizuku shell (local authorization only), existing CDM association inspection/removal, SMS Provider/AppOps probes, and redacted logs. No remote Shell access or OTP bypass. [Compatibility lab](docs/COMPATIBILITY_LAB.md).

## SMS modes and response time

| Node mode | Receive/read | Send |
|---|---|---|
| **Companion — OEM Messages stays default** | Where Android allows SMS access | **Hidden/disabled by default** |
| **Full default SMS-handler** | Subject to Android permissions | Requires SEND_SMS and valid channel |
| **Companion developer override** | Same OS restrictions | Explicit time-limited test mode |
| **Supported modem** | Modem-dependent | Modem/channel capability checks |

Outgoing messages bind to a stable device, SIM Channel ID and Revision, never an assumed current SIM. Android 17 may delay protected OTPs for non-exempt non-default SMS apps by about three hours; Shizuku/CDM cannot override that rule.

Manual **Refresh device status** and **Check commands & sync SMS** directly contact Relay without waiting for routine energy maintenance. When foreground Relay is enabled, lightweight long-polling reacts promptly to remote work; Doze, offline/force-stopped phones and OEM policy still prevent guaranteed instant delivery. Server revocation and the device's local reset acknowledgement are distinct; original phone SMS remain intact.

## Security and boundaries

Relay cannot decrypt SMS or recover a lost Vault key. Passkeys authenticate administrators, not Vault recovery. Global Vault keys remain client-side; individual nodes have separate Node Keys. Shared SMS approval broadens the trusted readers; revocation cannot erase data previously downloaded. Sessions default to **8-hour idle / 24-hour absolute** limits.

No voice calls, complete MMS/RCS media support or privileged default-data-SIM switching. Remote commands are encrypted application actions; Shizuku Shell requires explicit **local** authorization.

## Documentation

[Quick deployment](docs/QUICKSTART.zh-CN.md) · [Installation](docs/INSTALLATION.md) · [Android setup](docs/ANDROID_SETUP.md) · [Security](docs/SECURITY_ARCHITECTURE.md) · [Shared SMS](docs/SHARED_SMS.md) · [Architecture](docs/ARCHITECTURE.md) · [MITNC-1.0](LICENSE) · source-available
