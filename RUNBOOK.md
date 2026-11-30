# TVSRide — Living engineering and field-test runbook

Last substantive update: 2026-11-30 (IST).
Maintainer baseline: Android CI build **#105**, source commit `e69fd9a`.
Product initiative: **TVSRide 2.0**; Android package `dev.tvsopen`; app version base `0.2.9` (the 2.0 name describes the UX initiative, not the APK version number).

This is the handover and operational source of truth for the fork. Read it before starting any new TVSRide work, even in a new chat or development session. Update it whenever a new product build is available or hardware evidence changes. Detailed protocol, design and development references remain authoritative for their respective areas.

## 1. Current checkpoint — start here

| Item | Current state |
| --- | --- |
| Repository | [rmpsdroid/tvsride](https://github.com/rmpsdroid/tvsride) |
| Default branch | `master` |
| Reliability branch | `feat/call-reconnect-ride-fixes` — [PR #1](https://github.com/rmpsdroid/tvsride/pull/1), open draft |
| Upstream feature port | [PR #2](https://github.com/rmpsdroid/tvsride/pull/2), merged into reliability branch |
| Active UX and field-fix branch | `design/tvsride-2.0-ux-foundation` — [PR #3](https://github.com/rmpsdroid/tvsride/pull/3), open, stacked on PR #1 |
| Latest verified product build | [Android #105](https://github.com/rmpsdroid/tvsride/actions/runs/46360488003), success, 2026-11-30 |
| Previous verified product build | [Android #104](https://github.com/rmpsdroid/tvsride/actions/runs/46152810228), success, 2026-11-28 |
| Primary field-test target | TVS Jupiter 110; observed cluster firmware `0x9` |
| Next gate | Install #105 (or a verified newer product build) and repeat stationary incoming SIM call + reconnect tests |
| Release status | Development APK; no new tagged release or merge implied |

**Do not restart the project, switch to an unrelated upstream fork, or merge the stacked PRs without the maintainer's decision.** Check current PR heads and Actions before making changes; this snapshot can age.

## 2. Product scope and architecture

TVSRide is a local-first third-party SmartXonnect companion for the owner's vehicle. The app connects directly to the instrument cluster over BLE; TVS accounts, cloud APIs, servers and telemetry uploads are out of scope. Maps networking is deliberately limited to the embedded maps functionality as documented in the code. No vendor APK redistribution, no speculative vehicle writes, and no publishing personal data.

- Kotlin / Jetpack Compose / Material 3; application ID `dev.tvsopen`; min SDK 26, compile and target SDK 34; Java/Kotlin target 17, CI JDK 21.
- Model-specific drivers implement the shared `ProtocolDriver` interface. Jupiter 110/125 have their own frame layouts; Ntorq and compatible models have separate handling. The generic driver is a framing-only fallback, not proof of full model support.
- The BLE transport owns discovery, GATT setup, MTU, notifications and paced writes; the service owns connection lifecycle, retries, wake locks and mirrored alerts. Compose reads session state, not raw packets.

```mermaid
flowchart TD
  Phone["Android telephony and notifications"] --> Listener["TelephonyCallMonitor / MapsNotificationListener"]
  Listener --> Session["Session: alerts, HUD, telemetry"]
  Prefs["RidePrefs"] --> Ride["RideService"]
  Session --> Ride
  Ride --> Nav["NavigationBridge"]
  Ride --> Driver["ProtocolDriver"]
  Nav --> Driver
  Driver --> BLE["ScooterBleService"]
  BLE <-->|GATT| Cluster["TVS instrument cluster"]
  BLE --> Session
  Session --> UI["Ride / Trips / Settings"]
  BLE --> Log["On-device logs / redacted export"]
  Ride --> Log
```

| Package / file | Responsibility |
| --- | --- |
| `protocol/` | `ProtocolDriver.kt`, `JupiterFrames.kt`, `NtorqDriver.kt`, `ClusterFrames.kt`, frame constants, packet builders, model capabilities |
| `transport/` | `ScooterBleService.kt`, `RideService.kt`, `RideConnectionPolicy.kt`, `TelephonyCallMonitor.kt`, connection and foreground lifecycle |
| `nav/` | `MapsNotificationListener.kt`, navigation bridge, notification/caller parsing and text formatting |
| `session/` | Live telemetry, HUD, alert priority, ride tracking, parking and connection state |
| `prefs/` | Existing preference keys, saved vehicle/model, settings and opt-ins |
| `ui/` | Compose Ride, Trips, searchable Settings, Diagnostics, scanning and theme |
| `log/` | On-device frame capture, rotating file sink and sanitized export |
| `app/src/test/` | JVM tests; protocol byte layouts and regressions, model capabilities, connection policy |
| `.github/workflows/android.yml` | CI compilation, tests, permission checks, signed debug artifact |

### Protocol boundaries

Known GATT service: `5456534D-5647-5341-5342-454E544F5251`; write characteristic `00005352-0000-1000-8000-00805f9b34fb`; read characteristic `00005354-0000-1000-8000-00805f9b34fb`. These are protocol constants, not personal device identifiers.

Key Jupiter frame families: inbound `0x10` primary telemetry, `0x11` service/diagnostics, `0x18` engine, `0x19` economy/range; outbound `0x4A` keepalive, `0x43` caller information, `0x4C/0x63` text rows, `0x4E/0x4F` navigation and `0x50` pictogram. Caller sequence uses sub-IDs 01 national number, 03 country code, 02 contact name if available. These are implemented/transcribed formats; physical display behavior is a separate test.

Keep source provenance distinct: APK-transcribed, inherited/unverified, simulator-verified, captured on real hardware. Do not extrapolate Ntorq behavior to Jupiter or change checksums, packet sizes, field offsets or calibration commands without evidence and regression tests.

## 3. Completed engineering milestones

"Implemented" means code exists, not that every physical feature works.

### Foundation and inherited work

- BLE discovery, model selection, direct GATT connection, notifications, MTU negotiation, frame decoding and paced writes; per-model capabilities and generic fallback.
- Earlier Ntorq hardware evidence established unfiltered discovery (no advertised service UUID), no required bonding/challenge on that unit, big-endian inbound fields and corrected odometer scaling. These findings are model-specific.
- Navigation notification parsing, pictograms and text, keepalive, Find My, rider greeting, local ride history and log capture.
- App permission onboarding and saved-vehicle reconnect; optional notification access for navigation/call mirroring, not a prerequisite for basic telemetry.
- CI JVM protocol tests, signing configuration and manifest invariants.
- Source: [README](README.md), [protocol notes](docs/PROTOCOL.md), [agent rules](AGENTS.md).

### PR #1 — call, message, reconnect and ride-history reliability

- SIM state independent of Samsung notification replacement; 1.2 s grace after RINGING for richer notification details.
- Local contact lookup where permission is granted; libphonenumber separates national number and country code; generic caller labels excluded from structured caller name.
- Jupiter caller frames and generic text fallback; messages cannot replace an active call; newest pending message is restored after call.
- Jupiter messages use documented text rows instead of unverified SMS ID `0x53`; sender and optional body, notification update coalescing and three-send replay; pending message lifetime 120 s; notification timestamp in deduplication identity.
- Bounded wake locks protect the first 5/10/20 s retry windows; longer backoff and companion presence manage later recovery. Ride finalization has a reconnect grace period and odometer corrections.
- Companion-device setup feature declared to enable Android association prompt.
- Clock investigation: the earlier log showed correctly encoded local time/date in keepalives, but display acceptance was not established by that log.

### PR #2 — opt-in feature port (merged 2026-11-27)

- Android 12+ Companion Device Manager presence auto-connect for the saved scooter (opt-in, default off).
- Optional message-body mirroring and missed/outgoing call labels (default off).
- Preserved existing extraction, packet sequencing, protocol transparency and privacy protections; baseline bumped to 0.2.9.

### PR #3 — TVSRide 2.0 UX milestones

| Milestone | Implemented |
| --- | --- |
| 1 — Ride-first | Ride / Trips / Settings replace four primary tabs; dashboard, live speed/fuel/RPM/range, expandable vehicle details, local trips; Diagnostics moved behind Settings |
| 2 — Settings | Searchable category index and dedicated pages; existing preferences/actions preserved; notification-access guidance; consistent connection-state wording |
| 3 — Model-aware | Explicit telemetry/rider-name capabilities; generic keepalive disabled; unsupported controls hidden; uncertainty labels; JVM model capability tests |
| 4 — Diagnostics/privacy | Model/link/freshness/retry/permission health snapshot; clock-sync capability marked pending; raw frames on-device only; redacted shared exports omit opaque BLE payloads |
| 5 — Field fixes (#104) | Idempotent same-vehicle connect during scan/connect/connected; OFFHOOK retains mirrored SIM-call lifetime until IDLE; JVM connection-policy tests |
| 6 — Follow-up (#105) | Reconnect job ownership isolated; stale transport callbacks ignored; cancelled retry cannot clear a newer retry or release its wake lock; safe caller TX frame header/size/acceptance/elapsed diagnostics |

The UX details and remaining design acceptance criteria live in [docs/TVSRIDE_2_UX.md](docs/TVSRIDE_2_UX.md). #104 did not change the caller packet layout; #105 adds diagnostic metadata rather than asserting display success.

## 4. Build ledger

Record product builds using the Actions run number, source/head SHA, CI outcome, artifact and actual hardware result. A GitHub PR build may use a generated merge SHA for its APK version suffix; record the source SHA separately. A run number is not a release tag.

| Build | Date | Source / change | CI | Hardware |
| --- | --- | --- | --- | --- |
| #71 | Earlier PR #1 | `de6799e` reliability baseline | Passed per PR #1 | Pending end-to-end caller/message/clock |
| #72 | Earlier PR #1 | `53c3908` companion feature declaration | Passed per PR #1; artifact uploaded | Association prompt requires user consent |
| #73 | Earlier PR #1 | `c618533` bounded reconnect wake lock | Passed per PR #1; artifact uploaded | Reconnect still needs testing |
| #74 | 2026-11-28 field baseline | TVSRide 2.0 initial test baseline reported in project discussion | Exact run/SHA not independently recovered here | Dashboard screenshots and redacted log supplied; SIM display failed |
| [#104](https://github.com/rmpsdroid/tvsride/actions/runs/46152810228) | 2026-11-28 | [`94cc940`](https://github.com/rmpsdroid/tvsride/commit/94cc9407ffc6aa1c5caa3d13bf2cac9428fbbefc) duplicate connect policy + OFFHOOK | Passed tests, APK, permissions; artifact 15266208797 | Pending |
| [#105](https://github.com/rmpsdroid/tvsride/actions/runs/46360488003) | 2026-11-30 | [`e69fd9a`](https://github.com/rmpsdroid/tvsride/commit/e69fd9afcc36b41a26f5555adf9d3ac5106f5b25) retry ownership + caller TX traces | Passed tests, APK, permissions; artifact 15350211547 | Pending |

Intermediate run numbers #75–103 and earlier historical runs have not been individually reconstructed. Do not infer that they all passed, or that every one was a rider-facing build. The complete CI history remains in [Android Actions](https://github.com/rmpsdroid/tvsride/actions/workflows/android.yml).

**Current artifact:** open #105 → Artifacts → `app-debug`; ZIP artifact digest (not APK digest) `sha256:2b31805ce8baea385a63b3fa44139740c2d7d4e2d1406bd590f8a52d216a1aed`. Artifact expiry reported by GitHub: 2027-02-28. Never download an unrelated upstream APK.

## 5. Field evidence — Jupiter 110

### 2026-11-28: cluster and TVSRide dashboard comparison

Screenshots were taken with the scooter stationary and app showing Connected. Only non-identifying observations are recorded here.

| Reading | Cluster | App | Assessment |
| --- | --- | --- | --- |
| Speed | 0 km/h | 0 km/h | Matches at rest |
| Odometer | 9293.6 km | 9293.6 km | Matches |
| Average economy | 50 | 50 km/L | Matches |
| Estimated range | 152 km | 152 km | Matches (corrected from earlier mistaken 156 reading) |
| Fuel | Gauge segment interpretation unclear | 4/6 bars | Needs direct segment comparison |
| Clock | 6:04 PM | phone 6:04 | Matches in this snapshot only |
| Engine warning | Amber MIL visible | Check engine Off | Discrepancy; ignition/engine state and bit mapping need verification |
| Battery | Not shown numerically | 12.4 V | App-only observation |
| Temperature | Not shown | Coolant 0 °C | Unverified; may be unavailable/sentinel; use model-appropriate label |
| Firmware | Not shown | 0x9 | App-reported cluster firmware |

No proof of moving speed, trip accounting, dynamic fuel/economy readings, clock sync across power cycles, or battery/temperature accuracy from this single stationary snapshot. An amber MIL with ignition on and engine stopped can be a normal self-check; never use the app's Off label to dismiss a warning that persists when the engine runs.

### SIM-call and BLE evidence (redacted shared log, 2026-11-28)

Reported symptom: a real incoming SIM call did not display on the cluster. A long log contains multiple calls and connection sessions. The exact missed-call event has not been uniquely tied to one timestamp.

- 18:09:00.247 RINGING; 18:09:00.708 caller alert prepared (name available, number/country unavailable); 18:09:00.954 app reports 3 caller frames written; 18:09:11.306 OFFHOOK; 18:09:30.666 app reports 2 clear frames written after IDLE. No logged disconnect within this sequence. This is strong evidence of phone-side submission, **not proof the cluster rendered anything**.
- 19:13:04.328 GATT status 147 disconnect; 19:13:05.633 OFFHOOK; 19:13:09 reconnect; 19:13:11 companion presence triggers another same-vehicle connect; 19:13:15.283 GATT ready; 19:13:15.773 3 caller frames reported written; 19:13:16.446 another 2 reported written; 19:13:43 disconnect; 19:13:56 IDLE. This illustrates a reconnect gap and duplicate attempt, not proof that it caused the reported missed popup.
- Repeated 147 disconnects, occasional 133 descriptor failure and overlapping retries appeared elsewhere. Actual radio/ignition/range context is not known for all drops.
- Shared export deliberately omits raw BLE payloads. Do not infer exact bytes or cluster receipt from it. The transport uses write-without-response; acceptance by Android is not an acknowledgement from the cluster.

#104 addresses duplicate connection requests and OFFHOOK lifetime. #105 further isolates retry ownership and adds logs of caller frame headers, counts, byte lengths, local acceptance and elapsed time. The missing caller display remains open even if reconnect behavior improves.

## 6. Open issues and priorities

| ID | Priority | Issue / next action | Closure evidence |
| --- | --- | --- | --- |
| CALL-01 | P0 | SIM incoming caller popup absent; test #105 while link stable, compare saved/unsaved/withheld caller, ringing/answered/ended; inspect safe TX trace. If still absent, compare against known-good stock app/capture using owner's hardware and synthetic caller details. Investigate activation state, sequence, field handling and timing before changing packets. | Visual popup during ring plus correct clear; timestamp-matched log |
| BLE-01 | P0 | Repeated status 147 / occasional 133 and reconnect race; verify same-vehicle dedup, retry ownership, companion presence, screen-off and ignition cycle. Distinguish real out-of-range from unexpected drops. | Controlled tests with one connection owner, correct recovery and no unexplained duplicate attempts |
| CALL-02 | P1 | Caller details may become less complete in later Samsung notifications; missed/outgoing labels and post-IDLE stale alert behavior need regression coverage. | No lost caller info or stale popup; opt-ins behave as intended |
| MSG-01 | P1 | Jupiter message rows, repeat, reconnect queue and priority relative to call not visually verified. | Sender/body (if enabled) correct; no call interruption; clear/expiry correct |
| TEL-01 | P1 | MIL discrepancy and zero coolant reading; verify ignition states, firmware fields and unsupported/sentinel handling. | Matched readings or truthful unavailable labels, supported by model evidence |
| TEL-02 | P1 | Fuel segments, moving speed/RPM, trip distance and economy/range freshness. | Timestamp-matched real readings; no double scaling or invented zeros |
| CLK-01 | P1 | Clock observed matching once; test resync after ignition/reconnect and AM/PM. | Repeated visual comparison before/after known changes, safe log metadata |
| UX-01 | P2 | Full Settings categories, Diagnostics, dark/daylight, disconnected/connecting/stale states, accessibility and rider controls. | Screenshots and checklist, no unsupported controls |
| RIDE-01 | P2 | Ride recording, brief reconnect grace, finalization and parked spot behavior. | No duplicate/truncated trips in controlled ride test |
| CTRL-01 | P2 | Navigation arrows/text, Find My, rider greeting, brightness and other documented supported controls need per-feature hardware verification. | Actual display/action confirmed while parked, owner-approved changes only |

The priority labels are proposed triage, not a claim of safety-critical vehicle control. Do not test or operate phone/cluster controls while riding; use a passenger or review evidence after stopping. Do not make unverified calibration changes.

## 7. Build and install procedure (CI only)

Follow [AGENTS.md](AGENTS.md). **Do not run Gradle locally**, even for a syntax check. For other heavy local tasks cap to two cores (taskset 0,1; nice 15; explicit worker cap), as documented there.

1. Confirm the active PR/branch and current head. Keep changes small; add targeted JVM regression coverage for protocol arithmetic or lifecycle policy; check Kotlin syntax/comment balance.
2. Commit to the active branch, not `master`; keep the existing stacked PR open.
3. Open [Android Actions](https://github.com/rmpsdroid/tvsride/actions/workflows/android.yml). Verify the specific run belongs to the expected source commit/PR and reaches actual success. CI executes `:app:testDebugUnitTest :app:assembleDebug`, verifies the manifest permission set and uploads `app-debug`. Task ordering alone is not success.
4. Download artifact, extract APK; check signing and hash before installation. Preserve preferences/logs; do not uninstall unless a confirmed signing incompatibility requires a deliberate migration.
5. Install and verify the on-device version in About or via package metadata.

```bash
# Use a GitHub CLI session authenticated for this repository, if available.
gh run view 46360488003 -R rmpsdroid/tvsride
gh run download 46360488003 -R rmpsdroid/tvsride -n app-debug -D /tmp/tvsride-105
sha256sum /tmp/tvsride-105/app-debug.apk
# Locate apksigner in your installed Android SDK, then verify the APK:
apksigner verify --print-certs /tmp/tvsride-105/app-debug.apk
adb devices
adb install -r /tmp/tvsride-105/app-debug.apk
adb shell dumpsys package dev.tvsopen | grep -E 'versionCode=|versionName='
```

Expected project signer SHA-256 per AGENTS.md: `089a702ffddf65e89aa9c29b2b289e896bf54b55b4e652977368988bfb687030`. The key is stored outside the repository and materialized by CI secrets; never commit credentials or keys. Fork CI can fall back to debug signing; don't assume signature equality.

Manifest checks include INTERNET (embedded maps only), BLE/notification/companion permissions, and caller-ID READ_CALL_LOG, READ_CONTACTS, READ_PHONE_STATE; CI checks ANSWER_PHONE_CALLS and CALL_PHONE are absent. Optional notification access and companion association require user consent on-device.

## 8. Repeatable hardware acceptance checklist

For each new product APK, make a copy of the checklist in a dated field-test entry. Record PASS / FAIL / BLOCKED / NOT RUN individually, test build, source SHA, cluster model/firmware, Android version, start/end times, context (ignition/engine state, screen state, range), and redacted evidence. CI pass is not hardware pass.

- [ ] Install over previous build and confirm settings and local history retained.
- [ ] Launch disconnected: no invented telemetry; correct status and recovery action.
- [ ] Connect saved Jupiter 110; verify GATT ready and fresh telemetry.
- [ ] Compare odometer, speed, fuel, average economy, range, battery/temperature if available, MIL with ignition on and after engine start, and clock.
- [ ] Stationary incoming SIM call from saved contact: observe ring and caller popup before answering.
- [ ] Unsaved caller and withheld number: appropriate fallback with no fake number.
- [ ] Answer/end, reject, and missed call: expected clear; no lingering alert.
- [ ] Repeat with phone screen off, app backgrounded, and when Bluetooth reconnects while a call is still ringing.
- [ ] Receive a message during a call; call wins; latest message can surface afterward; message body only if opted in.
- [ ] Verify no simultaneous duplicate GATT connection attempts; controlled ignition off/on; screen-off reconnect and companion presence if associated.
- [ ] Verify navigation with a planned route while stationary; Find My and greeting/brightness only when deliberately enabled.
- [ ] Check all Settings categories, Diagnostics, dark/daylight readability, telemetry freshness and unsupported-model states.
- [ ] After a controlled real ride, check Trips distance, duration, reconnect grace and finalization; no phone interaction while riding.
- [ ] Export sanitized diagnostics, confirm privacy redaction; add a field-test result to this runbook.

For #105 caller tests, compare timestamps of RINGING, notification observed, caller alert prepared, caller TX lines, visual appearance, OFFHOOK/IDLE and clear. A logged accepted=true only establishes local submission. If no display, capture the missing popup observation and exact time; do not declare success from logs alone.

## 9. Diagnostics and privacy

In TVSRide 2.0 use Settings → Advanced & diagnostics → Diagnostics / Logs (labels may vary with build). Capture redacted exports and note exact test time, model, firmware and version. Do not share actual phone numbers, caller names, message content, MAC, parked coordinates, routes, account information or raw BLE payloads in this public repository.

For controlled local analysis only:

```bash
adb logcat -d -b crash
adb shell run-as dev.tvsopen ls -l files/logs/
adb exec-out run-as dev.tvsopen cat files/logs/tvsride.log > private-session.log
```

Keep private captures outside the repository; redact before sharing. The app log can lag logcat because file flushing is batched. On-device DEBUG frames are useful for protocol verification, not suitable for public exports. Never publish a vendor APK, proprietary decompilation, signing materials or personally identifying screenshots. Refer to [AGENTS.md](AGENTS.md) for capture constraints and evidence provenance.

## 10. Living runbook maintenance contract

**Every future product build:** before handing off an APK, check CI result, add or update its row in §4, update §1 if it is the newest verified product build, record changes and limitations in §3/6, and append a dated field-test record when available. Use Pending for hardware until the owner provides evidence. Record failed product builds too when they affect the debugging history; do not replace earlier rows. If CI is still running, record it as such, then reconcile when the actual result is available.

Recommended sequence: code + regression tests → CI success/failure → runbook update → user-facing build link + test instructions → hardware evidence → issue status update. Documentation-only runbook commits may themselves trigger Actions; keep those in the Actions history and do **not** recursively generate a runbook entry for each documentation-only build. If a later app change is mixed with docs, treat it as a product build.

This is a manual/agent-maintained living document, not an installed webhook or autonomous background monitor. Keep the active branch and PR up to date; preserve history in Git. Update this file in the same development workflow rather than letting essential details live only in chat.

### New build / field-test entry template

```text
Date / timezone:
Build number / run URL:
Branch / PR / source SHA / actual APK label:
CI status and test/permission results:
Artifact link / expiry / APK SHA-256 if verified:
Changes and issue IDs:
Explicitly unchanged:
Installation and version confirmation:
Vehicle model / firmware / Android version:
Hardware checklist outcomes:
Evidence (sanitized, timestamped):
Observed vs inferred:
Regressions / blockers:
Next action / acceptance criteria:
```

## 11. References and handoff

- [PR #1 — reliability baseline](https://github.com/rmpsdroid/tvsride/pull/1)
- [PR #2 — v0.2.9 feature port](https://github.com/rmpsdroid/tvsride/pull/2)
- [PR #3 — TVSRide 2.0 active branch](https://github.com/rmpsdroid/tvsride/pull/3)
- [Android CI and artifacts](https://github.com/rmpsdroid/tvsride/actions/workflows/android.yml)
- [UX specification](docs/TVSRIDE_2_UX.md), [protocol](docs/PROTOCOL.md), [development rules](AGENTS.md), [repository overview](README.md)

Some inherited documentation still describes the old four-tab interface, earlier signing practices or different permission checks. For current implementation, prefer the active source, actual CI workflow and this dated checkpoint over stale inherited prose. The original chat history and intermediate builds were not exhaustively recoverable for this initial edition; the verified PRs, commits, screenshots and available redacted log form the evidence base. Do not fill historical gaps with guesses.

**Resume from #105: validate the incoming SIM call display and reconnect behavior on the physical Jupiter 110 before claiming either issue fixed.**
