# TVSRide — Living engineering and field-test runbook

Last substantive update: 2026-12-04 (IST).
Maintainer baseline: Android CI build **#142**, source commit `95bf4ea`; latest owner field APK #135.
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
| Latest verified product build | [Android #142](https://github.com/rmpsdroid/tvsride/actions/runs/47370400514), success, 2026-12-04 |
| Previous verified product build | [Android #139](https://github.com/rmpsdroid/tvsride/actions/runs/47368640255), success, 2026-12-04 |
| Primary field-test target | TVS Jupiter 110; observed cluster firmware `0x9` |
| Latest CI / owner-reported field APK | #135 text diagnostics 19/19 complete, 66/66 writes accepted; physical rows inconsistent; live SMS dedup unverified |
| Next gate | #142 consolidated field test: GATT mode, reconnect, navigation, listener and single-row diagnostics; continue community integration review |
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

| [#106](https://github.com/rmpsdroid/tvsride/actions/runs/46364058504) | 2026-11-30 | `ea38bbf` runbook only | Passed | No new application logic |
| [#107](https://github.com/rmpsdroid/tvsride/actions/runs/46364092047) | 2026-11-30 | `b74ef27` AGENTS runbook rule only | Passed tests, APK, permissions; artifact 15351602085 | Owner reports caller display FAIL; log contains r105 marker; duplicate-connect guard observed |

| [#113](https://github.com/rmpsdroid/tvsride/actions/runs/46451196698) | 2026-11-30 | `56f7c97` SIM ringing-only lifecycle, caller identity merge, TX sub-ID diagnostics | Failed | Pending |
| [#115](https://github.com/rmpsdroid/tvsride/actions/runs/46451556551) | 2026-11-30 | `cebaeb0` migrate existing lifecycle tests and add four lifecycle regressions | Passed; artifact 15394681831 | Same app logic tested in #116 |
| [#116](https://github.com/rmpsdroid/tvsride/actions/runs/46451764905) | 2026-11-30 | `2dda0a6` runbook only | Passed; artifact 15393803838 | Caller/message display FAIL; lifecycle partially verified in logs |
| [#118](https://github.com/rmpsdroid/tvsride/actions/runs/46635213296) | 2026-12-01 | `f595896` six synthetic display tests; transient call summaries and message TX metadata | Failed | Pending / superseded candidate |
| [#119](https://github.com/rmpsdroid/tvsride/actions/runs/46635357811) | 2026-12-01 | `8a40317` test driver and lifecycle regression corrections; diagnostic job ownership | Passed; artifact 15481701198 | Native display 0/7; 54/54 synthetic writes accepted; SMS inconsistent; video review pending |
| [#124](https://github.com/rmpsdroid/tvsride/actions/runs/47281465669) | 2026-12-04 | `e1b8698` upstream navigation liveness/replay + message completion/guard diagnostics | Passed; artifact 15815557319 | Auto-connect/nav recovery observed; SMS truncated; native caller not retested |
| [#127](https://github.com/rmpsdroid/tvsride/actions/runs/47317086784) | 2026-12-04 | `3125601` GATT readiness/discovery retry and reconnect backoff | Passed; artifact 15831696329 | Installed; UI scroll defect reported, BLE pending |
| [#129](https://github.com/rmpsdroid/tvsride/actions/runs/47318895149) | 2026-12-04 | `40b581a` separate Settings scroll states and saveable destination | Passed; artifact 15831348990 | Settings scroll fixes confirmed; diagnostics Back defect reported |
| [#131](https://github.com/rmpsdroid/tvsride/actions/runs/47320850185) | 2026-12-04 | `a959865` diagnostics BackHandler | Passed; artifact 15833786832 | UI accepted; Find My Vehicle works; auto-recovery observed; SMS truncated |
| [#135](https://github.com/rmpsdroid/tvsride/actions/runs/47345616088) | 2026-12-04 | `66a1407` retire old transport, filtered scan, dedup, width/pages and find logging | Passed; artifact 15847212883 | Synthetic text inconsistent; 66/66 accepted, 19/19 complete |
| [#138](https://github.com/rmpsdroid/tvsride/actions/runs/47368514813) | 2026-12-04 | `457abfe` single-row tests and serialized close | Passed; artifact 15858536452 | Superseded |
| [#139](https://github.com/rmpsdroid/tvsride/actions/runs/47368640255) | 2026-12-04 | `14eda7f` delayed-start timeout/ownership guards and tests | Passed; artifact 15859137401 | Standalone field test skipped by owner |
| [#142](https://github.com/rmpsdroid/tvsride/actions/runs/47370400514) | 2026-12-04 | `95bf4ea` property-aware GATT writes and listener recovery; fork register | Passed; artifact 15859601626 | Field testing pending |

Intermediate run numbers #75–103 and earlier historical runs have not been individually reconstructed. Do not infer that they all passed, or that every one was a rider-facing build. The complete CI history remains in [Android Actions](https://github.com/rmpsdroid/tvsride/actions/workflows/android.yml).

**Current artifact:** #142 → Artifacts → `app-debug`; ZIP digest `sha256:c751f3a8ddd7a3341e62a198f467e5f88194de9edadc5a2b8e2436f112516fa0`; expires 2027-03-04T15:56:40Z.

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

### 2026-11-30 — #107 field report (application logic equivalent to #105)

Owner reports incoming call still does not appear on the Jupiter 110. GitHub confirmed #106 and #107 are successful documentation-only builds (runbook and AGENTS respectively); no caller or BLE source changes after #105. The rotated redacted export includes an explicit service creation version `0.2.9-r105.4b77182` at 11:38:05; no r107 startup marker is present. The owner identifies the installed APK as #107; do not attribute every historical event to that APK.

- 16:09:24.445 RINGING; Samsung notification 16:09:24.802 has name but no national number or country code. All three `5B43` 21-byte caller frames accepted at 16:09:24.804/.924 and 16:09:25.045 (242 ms total). OFFHOOK 16:09:34.583, IDLE 16:09:41.641, two clear frames accepted 16:09:41.774. No logged disconnect in this call.
- 16:09:13 OFFHOOK-only event: number, country and name initially available; all three caller frames accepted. At 16:09:15 a later notification loses number and country, yet sends three more frames, potentially overwriting a richer caller record with blank fields. This is a separate reproducible data-lifecycle problem; physical rendering remains unverified.
- 17:48:25.768 OFFHOOK (not a logged ringing event); caller name available, number/country missing. Three frames accepted in 243 ms; IDLE 17:49:18.952; two clear frames at 17:49:19.081. Link ready 17:45:51.990 and next disconnect 17:53:15.501, so reconnect delay cannot explain all failed call displays. The exact owner-observed missed popup timestamp is not independently established.
- Duplicate connect suppression is observed (e.g. 17:45:51.620 and 17:53:22.004). Reconnect succeeds afterward. Status 147 still recurs; 50 scheduled retry attempts during an extended unavailable period, with monotonic backoff to 180 seconds; ignition and proximity context not supplied. Do not equate every out-of-range attempt with an unexpected drop.
- Older rotated section: missed-call notification after IDLE at 12:06:14.914 creates another caller alert at 12:06:15.157; later message notifications appear without corresponding replay. Investigate missed-call alert lifetime and message starvation; older segment is not confirmed as #107.
- Physical photos: cluster Bluetooth icon visible, one shows CONNECTION SUCCESSFUL, the other normal AVG ECONOMY 50 screen. Stationary speed 0, odometer 9323.3 and 9324.5 km, range 124 and 122 km respectively; no simultaneous app telemetry screenshot, so comparison remains unverified. Amber MIL is visible in the connection photo; engine/ignition context unknown. Clock display alone does not establish synchronization.

**Revised CALL-01 diagnosis:** Android detection and local BLE submission proven in stable-link windows; end-to-end caller display still fails per owner. The redacted export does not prove bytes arrived or firmware rendered them. `ClusterFrames.callerFrames` constructs sub 01/03 even with empty number/country; name-only calls go through that path. `Session.onAlert` replaces entire caller records, allowing less complete updates. `DashState.incomingCall` is not supplied by RideService and the actual Jupiter `Keepalive.build` uses byte 3 for overspeed and byte 4 for ambient temperature, whereas a different official-layout `PacketBuilder.mobileData` has call-status byte 4. Do not insert that flag into the Jupiter keepalive by guessing; obtain model-specific reference/capture first. Check caller payload framing, activation flags and inter-packet sequencing against the model-specific stock implementation. A name-only text-row fallback using the existing builder could be a controlled test, not a proven fix.

Next gate: stationary stock TVS Connect A/B call test (one BLE client at a time), record whether a saved/unsaved caller actually displays and whether message text displays in TVSRide. If available, compare a privacy-safe model-specific reference capture or vendor sender analysis (no real caller bytes in GitHub). If stock app works, compare activation and caller frames before changing wire protocol. Do not issue another unchanged APK as a fix. If stock test is unavailable, use a clearly labeled diagnostic build to isolate structured versus existing text-row alerts and caller identity downgrade.

### 2026-11-30 — owner clarification: SMS visible briefly

- Official TVS Connect has not yet been tested by the owner. No stock-app comparison result exists.
- The owner has seen a few SMS notifications physically appear on the Jupiter 110 cluster, but only as a brief flash, too short to read. This is positive visual evidence that at least some message alerts render; it does not establish their content, both rows, exact duration, or the WhatsApp display path. Exact build/time of those SMS observations was not specified.
- Current message replay is three sends spaced 1.5 seconds apart, after a 250 ms debounce. Those are phone-side submission timings, not a guarantee of on-screen dwell. Inspect the cluster's display arbitration / text row behavior and compare a short synthetic SMS and WhatsApp message separately while parked; note visible duration, whether flashes recur, and whether normal economy screen replaces the alert. Avoid indefinite replay or distracting long messages.
- CALL-01 remains open. A stock-app baseline is recommended (one BLE client at a time), but not required to continue investigating code. If stock caller ID works, compare activation and framing; if it also fails, check vehicle/app configuration and firmware support. Do not infer a missing call activation byte from message rendering alone.
- Candidate next controlled changes, not yet implemented: preserve richer caller fields within the same active call, distinguish name-only caller records from complete records, and evaluate an existing text-row fallback without changing keepalive byte semantics. Test message dwell separately rather than bundling unverified protocol changes.

### 2026-11-30 — official TVS Connect A/B baseline: caller display PASS

Owner disabled TVSRide, installed/connected the official TVS Connect app, and tested incoming SIM calls while stationary on the same Jupiter 110.

- Unsaved caller: physical cluster showed row 1 `CALL FROM`, row 2 the caller's number.
- After saving the same number as a test contact, a subsequent incoming call showed row 1 `CALL FROM`, row 2 the saved contact name.
- On answering, the cluster returned to the normal average-economy screen; no connected-call banner or call-duration timer was displayed. This supersedes the previous assumption that an incoming caller banner should persist until IDLE.
- Official app's Android permissions screen showed Call logs, Contacts and accounts, Phone, Nearby devices, Notifications, Location and Physical activity allowed. This establishes the official app's granted permission groups, not TVSRide's runtime grants, nor which API the official app used. TVSRide already declares READ_PHONE_STATE, READ_CALL_LOG and READ_CONTACTS; check actual grants and caller extraction before adding permissions. Posting notifications is distinct from notification-listener access.
- No official SMS/WhatsApp comparison result or reference BLE capture supplied. Photos prove the physical behavior, not the wire format. Do not publish the original photos, real number, or any device/location identifiers.

**Implication:** CALL-01 is a TVSRide interoperability failure on a demonstrably caller-capable cluster, not an unsupported hardware feature. Target the observed stock behavior for cellular incoming calls: show caller number or contact name while RINGING; on OFFHOOK or IDLE cancel any delayed fallback, clear the incoming banner, and prevent subsequent in-call notification updates from reopening it. Do not treat OFFHOOK alone as incoming ringing. Preserve separate handling for missed/outgoing opt-ins and non-SIM notification sources; guard against cross-call identity reuse and retain richer fields only within the same call.

Next implementation proposal: use existing permission grants and caller notification metadata (including a telephone URI if exposed) to improve identity acquisition, add lifecycle/identity regression tests, and compare the Jupiter-specific stock sender activation and caller sequence using permitted local analysis. If reference bytes are unavailable, use a bounded diagnostic text-row fallback with `CALL FROM` and the real available name/number, clearly labeled experimental; never fabricate a number or write guessed keepalive fields. Keep current BLE, clock, telemetry and vehicle-control layouts unchanged. No new product code or APK is claimed by this field-evidence entry.

### 2026-11-30 — upstream v0.3.3 review (no application changes)

Reviewed [athulkrishna2015/TVSRideCompanion v0.3.3](https://github.com/athulkrishna2015/TVSRideCompanion/tree/v0.3.3), release bump commit [3ec1716](https://github.com/athulkrishna2015/TVSRideCompanion/commit/3ec171622bcd50d555e6590a0b087361dd09046f), versionCode 22. [v0.2.9..v0.3.3 comparison](https://github.com/athulkrishna2015/TVSRideCompanion/compare/v0.2.9...v0.3.3) reports 47 commits. README/changelog at tag still describe 0.3.0 and explicitly leave caller/SMS physical rendering unconfirmed. Source version is authoritative.

- CALL-01: no new JupiterFrames, ClusterFrames or Keepalive changes in upstream tag-to-tag comparison. Direct fork comparison reveals an important existing difference: upstream callerFrames omits empty number/country/name subframes, whereas our fork deliberately sends number and country subframes even when empty. This is a controlled A/B candidate for name-only notifications, not proof of stock protocol. Upstream RideService passes null country code, uses less strict number extraction and calls buildCallerInfo for clear, which Jupiter returns null for. Preserve fork's structured identity, explicit clear and privacy-safe diagnostics; do not copy that service wholesale. Keepalive blob identical; no activation fix found.
- MSG-01: upstream still uses one SMS frame via buildSms; our documented text-row/replay path differs and has partial visual evidence. Await official SMS/WhatsApp observation before deciding on dwell or packet changes.
- P1 BLE-01: [df2dee1](https://github.com/athulkrishna2015/TVSRideCompanion/commit/df2dee152d0d0a24f908b6b5d5f158eacf3e6658) extends stale-GATT callback guards, discovery retry, deliberate vehicle switching and permission continuation. Some duplicate and stale callback protection already exists locally (#104/#105). Selectively adapt missing discovery recovery and old-client guards without weakening ready-state semantics or reconnect ownership. [a9f9a1f](https://github.com/athulkrishna2015/TVSRideCompanion/commit/a9f9a1fc54eaee1c467511d65e42a2134494db55) preserves scan timeout; inspect during scan regression work. The 30-minute cached parked-location freshness policy and exact permission action continuation are useful independent candidates.
- Notification listener bind state/rebind already exists in our fork. [d79122b](https://github.com/athulkrishna2015/TVSRideCompanion/commit/d79122ba4c95abc59b2c281ee2ba5f342766ca0e) adds 8-second notification-key cooldown and 60-second navigation watchdog/progress distance. Adapt watchdog and dedup semantics carefully: key-only dedup can suppress richer caller updates or new messages under reused keys. Retain timestamp-aware message identities and ring-only target.
- Diagnostics: SAF Create Document export, log filters/follow and scoped Compose updates are candidates for our existing Ride/Trips/Settings architecture. Preserve our stricter omission of raw BLE payloads in shared exports; do not substitute upstream selective regex redaction.
- Later: [low-fuel hysteresis](https://github.com/athulkrishna2015/TVSRideCompanion/commit/a40e3b1fea03c8a48b34815a7624eedf2c805b83), [thermal session](https://github.com/athulkrishna2015/TVSRideCompanion/commit/9cd8640487d5c55f221c9388cb3a54bec78b4004), Spanish nav, roundabout pictograms, explicit exit and foreground keep-screen-on. Only enable thermal/fuel rules with model-verified non-stale readings. Navigation retry already exists locally; do not import Ntorq display widths into Jupiter. Upstream [d7e9d5c](https://github.com/athulkrishna2015/TVSRideCompanion/commit/d7e9d5cc258a74e82d6132a9b971ff652eaa1bbe) explicitly integrates narrow rmpsdroid ride-flow/ghost-ride/nav-retry fixes; [6f617c8](https://github.com/athulkrishna2015/TVSRideCompanion/commit/6f617c8ea70204f2157dab6809bcecb0a038a98f) integrates safe fork navigation work.

Decision: selective ports with regression tests, not wholesale upstream merge. Keep PR #3, existing UX, privacy, CI-only build policy, and hardware evidence. Caller display remains priority; no new APK from this review. Individual commits/files reviewed selectively, not a complete line-by-line audit of all upstream changes.

### 2026-11-30 — official app notification reference completed (video and owner report)

Owner reports no SMS, WhatsApp text or WhatsApp video-call notification appeared on the cluster with official TVS Connect, including after changing the default SMS app. These are negative results under the tested configuration, not evidence that every version/model/configuration lacks those features. Earlier TVSRide observation of some SMS flashes remains separate positive-but-incomplete hardware evidence.

Reviewed the owner's 33.9-second stationary cluster video at one-second intervals (relative to video start; actual caller digits omitted). 0–1 s: AVG ECONOMY with green phone icon. 2–8 s: CALL FROM and unsaved national number. 9–19 s: native two-line missed-call counter showing 02 and scrolling MISSED CALLS. 20–23 s: normal AVG ECONOMY screen (green handset visible again in parts of this interval). 24–33 s: CALL FROM and saved contact label. The missed-call display persists roughly 11 seconds; transitions are approximate, not measured from phone event timestamps. Final ringing sequence is still visible at video end, so answer/clear behavior is supported by the owner's earlier report, not by the ending of this clip. The clip does not distinguish rejected from unanswered calls or establish how the missed-call count was obtained.

New source correlation: Keepalive.build has an existing missedCalls argument defaulting to zero and encodes it at byte 10 of the clock-bearing mobile-data frame. JupiterDriver.buildPing does not supply a nonzero value and RideService does not acquire a missed-call count. Investigate stock model-specific sender and semantics before wiring this field; do not invent count, force an unverified activation flag or assume every rejected call counts as missed. Preserve the user's missed/outgoing opt-in and runtime permission requirements. The green handset icon preceding the caller text is another useful activation clue, not proof of a specific wire byte.

Next product scope: incoming SIM number/name during RINGING, clear on answer/reject/end, preserve richer identity within a call, investigate native activation and missed-call count as separate features. SMS/WhatsApp remain independent best-effort enhancements; do not replace our existing message text-row path with unverified upstream SMS framing. Prioritize CALL-01, then validate native missed calls and message readability separately. No need to repeat the completed official call/SMS/WhatsApp tests before proceeding; no packet capture or code changes in this documentation update.

### Phase 1A — incoming SIM lifecycle and identity (Android #113)

- Product commit [56f7c97](https://github.com/rmpsdroid/tvsride/commit/56f7c97704e5b549de785ba3895064c9a87c4b11); [Android #113](https://github.com/rmpsdroid/tvsride/actions/runs/46451196698), CI Failed; artifact not yet verified. Hardware pending. #113 failed during unit-test Kotlin compilation because existing tests still called `setSimCallActive`; application compilation had succeeded. Test migration and four additional lifecycle regression cases committed as [cebaeb0](https://github.com/rmpsdroid/tvsride/commit/cebaeb06236550793a79b39ea06bdcd3ced91176), [Android #115](https://github.com/rmpsdroid/tvsride/actions/runs/46451556551), CI Passed; artifact 15394681831. Field evidence in #116 entry below.
- Incoming phone-source alerts now require an observed mirrored RINGING state. OFFHOOK/IDLE cancel delayed fallback and remove incoming banner; subsequent generic phone notifications outside ringing are suppressed. Non-SIM and explicitly opted-in missed/outgoing notifications retain separate paths.
- Within a ringing interval, compatible updates retain caller number/country/name and use a stable key; conflicting known identities replace rather than inherit. Caller Person telephone URI considered alongside existing extras. Six pure JVM merge tests added. Lifecycle transitions and notification/callback order still need field validation; notification posted before RINGING may be ignored, and no SIM banner is generated if the phone-state monitor is unavailable.
- Caller TX logs now include 21-byte 5B43 sub-ID, count, length and local acceptance without raw identity. No change to Jupiter caller builder, keepalive, BLE transport, clock, telemetry, calibration, message replay or permissions.
- Reference notes contain conflicting model-specific keepalive interpretations; no verified stock Jupiter activation sequence or capture is available. Native caller display remains unresolved until tested. A two-line synthetic diagnostic panel/text fallback experiment and native missed-call field integration are deferred to separate controlled changes; this build is the Android-side isolation step.

Hardware test: disable official app, verify TVSRide Phone/Contacts/Call logs and notification listener grants, connect while parked, test unsaved and saved incoming calls, answer/reject, and confirm no stale popup. Record exact test time and whether green handset icon or caller text appears; export redacted diagnostics. If still absent, compare the supported native caller sequence with a bounded synthetic text-row diagnostic, not a guessed keepalive byte.

### 2026-12-01 — Android #116 field report: caller/message rendering still FAIL

Build provenance: #115 (source cebaeb0) passed CI including JVM tests, permission assertions and APK upload; #116 (source 2dda0a6) is the subsequent documentation-only rebuild of the same application logic, also passed CI. The owner installed #116; rotated redacted export explicitly records service startup v0.2.9-r116.69b67db at 21:29:43.200 (line 3024). All counts below start at that marker, excluding older r105 history. Export contains 43,572 lines. Times after midnight refer to the subsequent day; individual entries do not contain dates.

- 21 observed RINGING events: 9 while last logged state CONNECTED, 10 DISCONNECTED, 2 CONNECTING. 17 native caller sequences and 3 generic call-text submissions reported written; not unique calls or cluster acknowledgments.
- 15:07:06.427 RINGING while connected. Name-only alert at 15:07:06.911; sub 01/03/02 accepted 15:07:06.920–07.167. At 15:07:09.042 number, country and name all available; sub 01/03/02 accepted again through 15:07:09.285. IDLE 15:07:36.154, two clear frames 15:07:36.280. No recorded disconnect during ringing. Navigation notifications also occurred in this interval. Owner reports no call display; exact visual observation not timestamped to this particular event. Lines 42291–42412.
- 12:24:28.849 RINGING; number/country available, no name; sub 01/03 accepted twice. OFFHOOK 12:24:30.215, clear submitted at 12:24:30.358; richer notification at 12:24:31.555 ignored outside ringing. Lines 34887–34930. This verifies phone-side ringing-only lifecycle, not visual clear.
- 15:07:37.525 category=missed_call notification generated another native caller sequence after IDLE; after a subsequent disconnect, that stale alert was resent at 15:12:08.233–08.716 (lines 42420–42429, 43192–43217). The missed/outgoing opt-in path still shares native incoming frames; separate it from ringing and enforce bounded lifetime, no replay of stale call records. This may also block message replay via CALL priority; inspect before claiming causality.
- 29 message notification observations: 5 CONNECTED, 5 CONNECTING, 19 DISCONNECTED; 4 reported completed message replays. At 14:45:00.567 WhatsApp observed while connected, 14:45:04.190 replay completed (3 sends, 2 rows). Navigation also active. Owner reports no message display. Do not attribute every unseen message to display protocol: most observations were offline.
- 228 GATT disconnect records after #116 marker: 197 during CONNECTING and 31 after CONNECTED (last logged state). These counts include unsuccessful connection attempts and long unavailable periods; ignition/range not known. At final 16:31:47.558 RINGING the app was disconnected, despite number/country acquisition; no caller TX logged for that event. Duplicate connect suppression and successful reconnects observed.
- Cluster photo shows 0 km/h, odometer 9368.1 km, average economy 51, range dashes and near-empty gauge appearance, Bluetooth indicator visible. No simultaneous app reading or call-state confirmation. Recommend refuel before further testing; do not interpret dashes as zero range or a telemetry regression without comparison.

Conclusion: CALL-01 remains FAIL on hardware despite complete identity and accepted frames; Android lifecycle changes are partially validated, CALL-02 remains open for stale missed-call replay. BLE-01 and MSG-01 remain open. Next Phase 1B: stationary diagnostics with synthetic native caller and existing two-row text tests separately, no navigation during tests, connected/fresh state required, bounded duration and cleanup; trace sub-ID/acceptance and record actual handset icon/text. Fix missed-call classification and stale replay without touching unverified keepalive fields. Obtain a model-specific stock BLE capture if possible to compare activation, packet format and sequence; earlier capture difficulties are documented in docs/CAPTURE.md. No speculative calibration/control writes. No application change in this field-evidence update.

### 2026-12-01 — Phase 1B: controlled Jupiter notification diagnostics

Product commits [f595896](https://github.com/rmpsdroid/tvsride/commit/f5958964f90ae21e37e03437c9683e7d6b2a5805) and [8a40317](https://github.com/rmpsdroid/tvsride/commit/8a40317ca81dfe92d4c6e5781d52737006bcf1af). [Android #118](https://github.com/rmpsdroid/tvsride/actions/runs/46635213296): Failed; APK not verified. [Android #119](https://github.com/rmpsdroid/tvsride/actions/runs/46635357811): Passed all CI checks; artifact 15481701198, ZIP digest sha256:61bcd259e6620f3cda98adfc253d8deef55d39a94b23c4e9584fe10e5f5a838b. Use #119, the successful candidate; #118 failed four unit tests because the test used the uninitialized registry. Hardware pending. #118's initial test used a registry that may not be initialized in JVM tests; #119 constructs the Jupiter driver explicitly and adds missed-call regressions and diagnostic job ownership hardening.

Implemented Settings → Advanced & diagnostics → Cluster Testing. Six synthetic display tests: native number (01/03), name only (02 filtered from existing builder), complete (01/03/02), CALL FROM / TEST NUMBER text rows, SMS FROM TEST / HELLO single row-pair, and the same SMS three transmissions spaced 1.5 s. Native tests use existing builder with a reserved fictional number; they do not dial anything. Native clear uses the existing 01/03 empty frames; text clear uses empty text rows. Neither clear nor physical rendering is proven. Each test is bounded (five seconds observation after final submission) and does not replay on reconnect. UI requires owner confirmation parked, actual Jupiter 110 connection and navigation off. Service checks fresh zero-speed telemetry, idle monitored SIM state, no HUD/alert/pending message, navigation mirroring disabled and same connected transport; stops on failed guards or cancellation and attempts clear on that same connected transport only. No keepalive, calibration, rider-control or vehicle packet layout changes.

Missed/outgoing optional SIM notifications are now transient text summaries, never native incoming caller frames; recognize missed_call category, skip offline and during real alerts, expire after five seconds and do not queue/replay on reconnect. Native missed-call counter remains deferred. Message replay logs now record repeat index, row, header, size and Android acceptance without identity or payload. No upstream BLE port in this isolated diagnostic build.

Parked test procedure:
1. Install successful #119 app-debug artifact over #116; disable official TVS Connect, verify Phone/Contacts/Call logs and notification-listener permission. Refuel if needed. Ignition on, scooter secure, engine off if live speed still available. Do not test while riding.
2. Stop active maps navigation, turn Navigation mirroring off in TVSRide, dismiss phone notifications and wait for a fresh connected speed of 0. Open Cluster Testing and confirm parked. If blocked, note the UI message; fresh speed frames, monitored idle SIM state and no pending alert are required.
3. Run each of the six buttons in order. Wait until status says finished/stopped and the physical display is normal before proceeding. Record exact time, local accepted/total, green handset icon, actual row text, static/flash/scroll and seconds visible, and whether automatic clear worked. If still visible, stop and cycle ignition safely before another test; do not assume the next case is independent. The stop/clear button cancels a running test; it is not a generic reset after completion.
4. Then test one real saved and unsaved incoming call and one SMS/WhatsApp message with navigation still off, separately from synthetic tests. Export redacted log and ideally a short video of each test (synthetic content only; hide any live phone numbers). Do not send raw private captures to public GitHub.

Decision: If only native tests fail, investigate stock caller activation / frame layout; if name-only works, compare empty-field handling; if text rows work, investigate live arbitration and refresh; if all accepted but none render, compare stock BLE capture and display activation without guessed keepalive bytes. If guard blocks, fix diagnostics first rather than infer protocol failure. CALL-01/02, MSG-01, BLE-01 remain open.

### 2026-12-01 — #119 Phase 1B owner field report

Owner ran six synthetic diagnostics. Native number-only: no response; native name-only: no response; native complete name/number: no response. Caller text (CALL FROM): owner refers to supplied video, visual result not independently established in this review. Single SMS row pair and three-repeat SMS: owner reports inconsistent display. Actual SIM call and actual SMS/WhatsApp were not tested in this session. Video 20261201_185815.mp4 supplied; local video reader unavailable during review, so no verified frame timestamps, text, duration or clear behavior. No corresponding redacted #119 diagnostic export supplied yet. Do not mark the synthetic writes accepted or tests unblocked until their status/log confirms that.

Interpretation: all three reported native display variants failed; complete synthetic identity and omitting empty fields did not produce a visible response. If logs confirm successful submissions, focus shifts toward Jupiter-specific native activation/framing/sequence rather than Android caller metadata. Inconsistent text-row display remains separate; repeat count alone is not a demonstrated fix. Obtain the #119 redacted diagnostic export first and correlate test start/blocked/accepted/clear events. If accepted yet invisible, compare stock app BLE writes during a controlled stationary incoming SIM call, ideally from the current phone or another supported Android device. Prior October HCI snoop attempts on RMX3312 produced header-only captures (docs/CAPTURE.md); do not assume capture will work or require root. Keep raw Bluetooth/bugreport data local; extract only relevant sanitized cluster frames. No speculative keepalive or calibration writes. No new product build from this field report. CALL-01/02, MSG-01 and BLE-01 remain open.

### 2026-12-01 — #119 diagnostic log confirmation

Redacted export tvsride-20261201-185947.log (44,851 lines) explicitly identifies v0.2.9-r119.ee9f3d8 at lines 43682 and 44581. Counts below are limited to #119; prior r105/r116 rotated history is excluded.

| Synthetic test | Runs with frames submitted | Local accepted frames | Owner visual result |
| --- | --- | --- | --- |
| NUMBER (01/03) | 3 | 6/6 | No response |
| NAME (02 only) | 2 | 2/2 | No response |
| COMPLETE (01/03/02) | 2 | 6/6 | No response |
| TEXT (4C/63) | 9 | 18/18 | Video supplied, not independently decoded |
| MESSAGE (4C/63) | 5 | 10/10 | Inconsistent |
| MESSAGE_REPEAT (4C/63 x3) | 2 | 12/12 | Inconsistent |

23 runs, 22 finished=true, one MESSAGE_REPEAT finished=false despite all six frames accepted and both clear frames accepted. All 54 test-frame submissions and all 46 clear-frame submissions reported accepted=true. These are local Android write results, not peripheral acknowledgments or evidence of rendering. Eleven further requests were blocked by the combined safety guard (reason not individually logged). No recorded disconnection during the first test group, 18:52:59.162 connected through 18:55:00.941 last single SMS test completed. Native trials 18:53:26.395 through 18:53:47.826 (lines 44185–44222), and 18:57:53.872 through 18:58:35.957 (lines 44642–44717). In total seven native trials with 14 accepted caller frames, zero reported physical responses. Second group connected 18:57:46.323; next disconnect 18:59:44.242, after tests. Last repeated SMS finished=false at 18:59:27.220 after six accepted frames and both clear writes; exact reason not identified (lines 44805–44826).

An incidental live WhatsApp notification arrived 18:55:02.580, followed by six accepted message row writes and replay completion at 18:55:06.202; no visual result reported. Eleven diagnostic blocks begin during this replay and continue until 18:57:21.559, despite no logged disconnect in that interval. Source review finds Session.alert persists after normal message replay unless cleared by listener removal; testAllowed rejects any non-null alert. A lingering real message is a plausible cause, not confirmed because the guard has no per-condition trace. Future diagnostic improvement: log specific guard reason and give normal messages bounded eligibility without bypassing the safety checks. Do not infer repeat timing or visible duration from accepted writes.

Decision: CALL-01 now has strong isolation evidence against missing identity or reconnect as the sole cause. Do not repeat the same native packet variants or change 0x4A fields by guessing. Next obtain a model-specific reference from official TVS Connect: idle, incoming SIM ringing, answer, end, using a short controlled parked HCI capture if available on the Samsung. Compare exact frame types, length/checksum, payload, order, activation and timing against our known builders. Earlier Realme capture failure documented in docs/CAPTURE.md; don't require root or promise capture availability. If reference capture fails, inspect existing model-specific source evidence and keep native protocol unresolved. No new app code/build from this review; keep #119 installed pending protocol evidence. Original supplied video still not independently readable. Raw packet payloads are deliberately omitted from shared TVSRide export; do not publish personal caller data or unfiltered HCI/bugreport logs.

### 2026-12-04 — upstream v0.3.7 review and navigation/message maintenance

Owner reports HCI snoop attempt on Samsung S26 Ultra / One UI 9.5 beta yielded no snoop file in the bug report. Reference payload unavailable; reason unconfirmed. No further capture required now; continue independent development. CALL-01 remains unresolved.

Upstream [v0.3.7](https://github.com/athulkrishna2015/TVSRideCompanion/tree/v0.3.7), master identical at review, commit 35951331261d7a0a318497be130187709c4ad0b4, versionCode 26, changelog Dec 2. [v0.3.3...v0.3.7](https://github.com/athulkrishna2015/TVSRideCompanion/compare/v0.3.3...v0.3.7): 15 commits, 11 files. v0.3.4 quiet-route liveness and maps picker; v0.3.5 active nav replay after reconnect; v0.3.6 retain provider across repost; v0.3.7 Google Maps large-icon arrow classifier (not hardware validated). No JupiterFrames, ClusterFrames, Keepalive or BLE transport changes in this interval. Full v0.2.9...v0.3.7: 62 commits, 67 files. Prior v0.3.3 BLE review remains relevant.

Product commit [e1b8698](https://github.com/rmpsdroid/tvsride/commit/e1b869897389c2a10eb7e9aff8fe8f8615ef0cf0), [Android #124](https://github.com/rmpsdroid/tvsride/actions/runs/47281465669): Passed; artifact 15815557319. Adapted v0.3.4–v0.3.6 nav liveness policy and JVM tests, active-notification replay on bind/reconnect, removal grace/recheck, retain route when listener unavailable, ignore distance-less reposts and unrelated non-navigation notices. Replay excludes calls/messages; preserves fork classification. Logs omit route text. Deferred picker and v0.3.7 icon classifier pending validation on target. Fork-specific correction: release exact completed message from Session without clearing newer same-key message or ringing call; two JVM lifecycle regressions. Join message replay cancellation before caller TX. Specific diagnostic block/interruption reasons; preserve parked/zero-speed/fresh/idle SIM/nav/alert/link guards. No version/signing/vehicle packet changes, no hardware validation. No wholesale merge.

Test after successful CI: install #124 over #119. Park, nav off, receive real SMS/WhatsApp, let replay finish, check synthetic text test no longer blocked by completed alert. If blocked record exact reason. With nav on, start route parked, background Maps, cycle ignition parked, confirm current instruction resumes, cancel and check HUD clears. Export redacted log. Do not operate phone while riding. No need to repeat all native caller variants. CALL-01/02, MSG-01 and BLE-01 remain open. Next selective v0.3.3 BLE reliability work and model-specific protocol source review; no speculative activation changes.

### 2026-12-04 — #124 owner field test and log confirmation

Owner installed #124 and reports automatic connection on ignition ON, working maps navigation and successful resume after turning the key fully OFF/ON during a stop. Incoming SMS is physically visible but only approximately the first two words; large video available from owner but not supplied for review. Find My Vehicle while nearby with ignition OFF was not tested. No new incoming SIM call display test reported.

Redacted export tvsride-20261204-154539.log contains 50,405 lines. Filtered to #124 startup v0.2.9-r124.a4ebabc at line 45318 (14:29:23.645) through 15:45:36.838. Earlier rotated builds excluded. First successful connection 15:10:03.516 follows associated vehicle appeared 15:09:58.203. Eight CONNECTED transitions, 42 GATT status=147 disconnect events (34 from CONNECTING, 8 from CONNECTED), ten duplicate-connect suppressions. Ignition/range not independently recorded for each drop; do not treat them all as live-link failures. Navigation listener records 513 mirrored step events (including reposts, not distinct turns), provider org.ungoogled.android.apps.maps. Key evidence: disconnect 15:12:55.006 (line 45944), CONNECTED 15:13:02.655 (45959), nav step mirrored 15:13:02.670 (45963); another disconnect 15:13:13.948 (45981), CONNECTED 15:13:20.805 (45997), nav mirrored 15:13:20.816 (46000). Owner confirms physical navigation recovery, without precise switch timestamps. Navigation ended markers at 15:19:40.994 and 15:38:00.962; no corresponding visual clear confirmation. No #124 synthetic cluster-test events or RINGING callback in this export; do not mark caller display or diagnostic-block correction physically verified.

15 message notifications (14 from SMS app com.mezo, 1 WhatsApp); 13 observed connected, 2 disconnected. Fourteen completed replay sequences, 84/84 local accepted text writes, no rejected message write logged. Example SMS-app posts 15:18:24.213 and .669 followed by two complete three-repeat, two-row sequences ending 15:18:31.457 (lines 47196–47238). These might be updates of one notification rather than distinct messages; exported data cannot establish identity. Owner observes truncated SMS, exact event/row/duration unknown. Source inspection: Jupiter buildTextRow uses PacketBuilder.textRow with a 20-byte frame and maximum 17-byte text payload; repeat sequence sends the same row pair three times at 1.5-second intervals, not successive body windows. This is a concrete software limit, not proof of exact physical display width. Next investigate privacy-safe timestamp/content-equivalence dedup and bounded word/window paging on existing display protocol, separate parked diagnostic tests for row width and dwell. Prefer short sender/preview while riding, full message on phone when safely parked; avoid scrolling long live messages while riding. Keep native caller activation unresolved, no guessed vehicle packets. Reconnect backoff/presence tuning still needed; preserve #124 recovery. No additional product code/build from this review.

CI #124 passed; artifact 15815557319, ZIP digest sha256:6c4f37b5775ff64f41efe2fefed7a72471d936b08e8223395cc10bdb75aa4c56, expires 2027-03-04T06:27:31Z. #125 passed per Actions; only RUNBOOK.md changed between source commits, so #124 remains the product baseline.

### Deferred post-stability roadmap — vehicle ownership records and backup

Owner requests fuel log, service history, major component changes (e.g. tyres), and backup/restore including Google backup, after core companion functions stabilize. Record as backlog, not current sprint. Suggested local-first Vehicle Care / Garage area: fill-ups (odometer, litres, cost, full-tank flag; full-to-full measured economy and cost/km only with sufficient records); service/repair records (date, odometer, work, parts, cost, optional receipts); replacement records (tyres, battery, oil, belts, other consumables) and optional date/km-based reminders using owner/manual intervals; expense summary. Use connected odometer as an editable suggestion with timestamp; do not assume a sensor reading or service interval. Plan stable vehicle/record IDs and schema versions before implementing records. Manual portable versioned export/import with validation, preview, duplicate handling and opt-in attachments; backup/restore test before launch. Existing AndroidManifest.xml sets android:allowBackup="false". Consider opt-in Android/Google system backup with scoped include/exclude rules and device eligibility/quota limitations; also manual local file export and optional user-selected cloud storage. Do not back up raw Bluetooth logs, transient notifications, credentials or precise location by default. Restore safely without losing current records; do not equate OS backup with live synchronization. Preserve no TVS account/server dependency. Detailed design deferred until core is stable.

### 2026-12-04 — #127 BLE reliability hardening

Product commit [3125601](https://github.com/rmpsdroid/tvsride/commit/3125601f05b1963900c859c4fdccc577a32ceb70), [Android #127](https://github.com/rmpsdroid/tvsride/actions/runs/47317086784): Passed; artifact 15831696329. Targeted follow-up to #124 field recovery; selectively adapts upstream connection-status check and discovery-retry concept without wholesale merge. Reject unsuccessful connected-status callbacks; retry refused/failed service discovery once after 750 ms (within existing setup deadline); close GATT before publishing disconnected state; do not mark ready if read notification registration or CCCD subscription fails; clear queued CCCDs on close. Handle disabled Bluetooth and refused GATT open, re-check same client/write characteristic/connected state after write pacing. Stop old navigation and keepalive loops on actual disconnect; preserve Session HUD/replay and first 5/10/20/40 s retries. Backoff 60 s for attempts 5–10, 180 s thereafter (previously 60 s until attempt 34); presence-triggered connection still supported. Added JVM tests for retry limits and backoff. No new permissions, signing, packet layout, caller, SMS or UI changes. Strict CCCD readiness and retry behavior need hardware confirmation; cannot infer reduction in actual status-147 drops or battery usage from CI. Existing explicit vehicle-switch close ordering and deeper pre-scan/callback races remain for separate review.

Test after successful CI: install #127 over #124; parked scooter, ignition off for ~30 s, on, confirm automatic connection and telemetry; repeat with phone locked; start Maps route while parked, key off/on, check navigation resumes; leave scooter off/out of range briefly, return and switch on, check recovery. Optional ignition-off Find My Vehicle only if connection remains established; do not treat no powered cluster as an app failure. Export redacted log and note approximate key times. No phone interaction while riding. Preserve #124 as rollback baseline. SMS paging/dedup deferred to independent build; caller reference unavailable. Vehicle Care/backup deferred.

### 2026-12-04 — Settings scroll-state regression and #129 UI fix

Owner screen recording (37.6 seconds) from installed #127 shows Settings category list scrolled below Ride preferences; short category pages can clamp the shared offset, causing return to top; Advanced & diagnostics opens partway down (observed around 25.6 s and 29.5 s), requiring scrolling up to Cluster Testing/header (27.6 s and 31.5 s). Owner reports same issue when opening Appearance and returning. Source confirms MoreScreen used one LazyColumn with implicit shared state for list and detail. No new Bluetooth hardware test evidence from this recording.

Product commit [40b581a](https://github.com/rmpsdroid/tvsride/commit/40b581a24158c4a586723f5e20654683a8b7b50c), [Android #129](https://github.com/rmpsdroid/tvsride/actions/runs/47318895149): Passed; artifact 15831348990. MoreScreen now keeps a separate saveable LazyListState for category list and keyed detail state (new detail visits start at top; same active detail may restore on recreation). MainActivity uses a settings SaveableStateHolder so temporary navigation to logs/scanner or another tab preserves settings destination/offset. No BLE, permission, notification, wire format or preference changes. No device Compose test run; verify behavior manually. CI #127 passed; artifact 15831696329, digest sha256:4ece88129b49a4b9d293eacccf43be60285f8c99958ab4da1945326eab7c5be5; installed #127 UI confirmed by owner, BLE reliability field test pending. #128 was documentation only.

Acceptance: install successful #129 over #127; no scooter needed for UI test. Scroll Settings below Ride preferences, open Appearance and Data & privacy, return using header arrow and system Back, verify previous list offset. Open Advanced & diagnostics, confirm heading and Cluster Testing visible from top. Scroll to bottom, back, reopen Advanced, confirm starts at top. Enter Open diagnostics and return, confirm same Advanced destination/offset; switch tabs and back, confirm Settings state retained. Test search and theme change if desired. Continue parked #127 BLE tests using #129 because transport unchanged. Do not mark fixed until owner confirms.

### 2026-12-04 — #129 Settings acceptance and #131 diagnostics Back fix

Owner confirms all previous Settings scroll-state issues rectified on #129. New report: Settings → Advanced & diagnostics → Open diagnostics, system edge Back gesture exits app to Android home rather than returning to Advanced; header arrow works, other Settings Back gestures work. Source inspection confirms LogScreen only wired header IconButton to onBack, missing Compose BackHandler. Product commit [a959865](https://github.com/rmpsdroid/tvsride/commit/a9598653b0b120eb69e1f963892ac6a9ce754bc3) adds BackHandler(enabled = onBack != null) invoking the same callback. No manifest changes, no other UI, BLE, permissions or protocol changes. [Android #131](https://github.com/rmpsdroid/tvsride/actions/runs/47320850185): Passed; artifact 15833786832. System Back destination fix does not assert custom predictive animation. Test both left/right edge completed gestures, cancelled gesture, header arrow, then Back to category list, verify scroll restoration. No scooter required. #129 CI passed, artifact 15831348990; BLE field verification still pending, #124 last validated nav recovery.

### 2026-12-04 — #131 UI acceptance; resume regular hardware testing

Owner confirms diagnostics Back/UI issue rectified in installed #131. #131 CI passed; artifact 15833786832, digest sha256:aee38f749b278e3b3a793d6c9b68df80aa3758ccd5f4b0c8a6bbc4f8d675bcac. No further UI regression reported; predictive gesture animation not separately evaluated. #131 retains #127 BLE reliability changes and #129 scroll fix. No new application change needed for this report.

Next field gate: automatic connect with app backgrounded and screen locked; parked ignition OFF/ON after 30 s and after 3–5 min; leave/return to scooter and verify presence-triggered recovery; navigation recovery with active route and screen locked, cancel route; test ignition-OFF proximity/Find My Vehicle only if a BLE connection is available; receive a synthetic longer SMS, WhatsApp text and saved-contact SIM call while parked. Record approximate times, actual cluster behavior, connection delay and any manual intervention, export redacted log. Ignition-OFF non-advertising is a hardware capability question, not automatically an app failure. #124 remains last confirmed navigation/auto-connect hardware baseline; #127 transport improvements not yet field verified. No need to repeat #119 synthetic native caller variants or HCI capture. Ownership records and backup deferred.

### 2026-12-04 — #131 hardware field report: Find My Vehicle and BLE recovery

Owner reports Find My Vehicle worked and message text remains limited to a few words. Exact ignition state, find command timing and physical response details are not specified; do not infer ignition-OFF support. Redacted export tvsride-20261204-180930.log contains 55,037 lines. Installed versions explicitly recorded: #127 at line 50555 (16:06:52.473), #129 at 50643 (16:23:05.549), #131 v0.2.9-r131.4e7eb07 at 50725 (16:30:43.193). Earlier sessions excluded from #131 counts. #127/#129/#131 share BLE reliability logic; #131 adds only UI fixes relative to #127.

#131: 35 GATT status=147 records, 29 phase=CONNECTING and 6 phase=CONNECTED; 6 successful ready transitions, all with descriptor status=0; 7 duplicate requests suppressed. No recorded service-discovery retry/setup failure or unready-link dropped write in this interval. Six successful connections at 16:56:23.090, 16:56:46.164, 16:57:17.723, 17:12:46.792, 17:32:56.078, 17:43:17.139. Five recoveries from established-link loss: 7.596, 6.804, 43.776, 2.018, 7.661 seconds. Longest recorded uninterrupted connection 17:12:46.792–17:32:54.060 (20m 7.268s). Final 17:44:12.937 connected-phase drop followed by unsuccessful retries through export; no evidence of ignition/range for each event. Backoff reached 180000ms at #11 (16:40:01.895, line 50819), presence request 16:56:19.834 led to ready 16:56:23.090 (lines 50880–50889); three-minute scheduling also recurred after final drop. No measurable battery-use comparison or controlled disconnect rate claimed. Find My Vehicle is owner-confirmed in tested conditions only; no dedicated find event in redacted log. No #131 mirrored navigation step/end events, so #124 remains navigation field baseline.

Eight SMS-app notification observations (com.mezo), all during established links, eight completed replay sequences with 48/48 local accepted 20-byte writes (5B4C/5B63, two rows x three repeats). Four pairs of posts separated by 680, 511, 390 and 436 ms: 17:01:20, 17:04:31, 17:08:59, 17:35:58; each pair generated two complete replays (lines 51588–51628, 51913–51934, 52425–52457, 53969–54005). Could be notification updates or distinct messages; content omitted, identity unproven. Existing 17-byte payload per row and identical repeated preview are unchanged. No accepted-write evidence of full text rendering. No #131 synthetic test events. RINGING at 16:33:04 and 16:50:55 occurred before a ready connection; no new connected incoming caller display evidence.

Decision: keep #131 hardware baseline, preserve fast recovery and presence trigger. Next focused message candidate: timestamp/content-aware short dedup (retain real new messages and caller enrichment), explicit bounded stationary synthetic text-width/page/dwell diagnostics, keep live riding preview short and avoid guessing new packet types. BLE remains open for extended unavailable-period/presence and old-client ordering refinement; distinguish actual unexpected ready-link losses from ignition OFF/out-of-range. Add privacy-safe Find My request/stop and local submission metadata if needed; no change to find command payload. No new product build from this review.

### 2026-12-04 — #135 BLE client ownership, SMS repost suppression and text diagnostics

Product commit [66a1407](https://github.com/rmpsdroid/tvsride/commit/66a1407066e7fa2d1de59cfabc5d7e7157617723); [Android #135](https://github.com/rmpsdroid/tvsride/actions/runs/47345616088): Passed; artifact 15847212883. Preserves #131 hardware/UI baseline, #127 readiness/backoff and #124 navigation recovery. Before replacing or tearing down a transport, retire it synchronously, reject subsequent delayed GATT opens, stale writes and callbacks, and ignore inbound frames from superseded transport. Use address-filtered pre-connect scan, retain direct-GATT fallback and previous timings. Physical old-client close remains asynchronous; no claim that all controller-level overlaps or status-147 failures are fixed. Find My Vehicle request/stop and first changed keepalive flag local acceptance logged, without changing packet contents or semantics. 

MessageRepostPolicy keeps a bounded 32-entry in-memory cache (expires on subsequent observations). Same notification key, sender, body, count, message timestamp and mirror-text setting: suppress matching repost within 5 s for known MessagingStyle timestamp or 1 s without it; preserve different keys, body, count, timestamp and settings, clear on notification removal. Blank body never deduplicated. Without a stable timestamp, genuinely identical rapid same-key messages may be suppressed; assess against owner field logs. No private content logged by this policy. Live message preview and replay frame format unchanged. Added JVM tests for short-window/changed identity/removal and diagnostic rounds.

New Cluster Testing buttons: Text width — count visible characters (row 0: 12345678901234567; row 1: ABCDEFGHIJKLMNOPQ); Text pages — 3 short previews (PAGE 1/3 PLEASE, PAGE 2/3 COLLECT, PAGE 3/3 VEHICLE), 3 seconds between page submissions, final 5-second observation, same clear frames. Existing zero-speed/fresh telemetry, no navigation, idle SIM, no alert/link guards retained, checked every 250 ms between rounds; no live long-message paging. Physical width, dwell, page visibility and clear remain unverified. Native caller remains unresolved. No permission/signing/vehicle control changes.

Acceptance after successful CI: install #135 over #131. Park, official app disabled, ignition on. Verify auto-connect with screen locked; ignition OFF/ON and return after brief out-of-range period, record approximate timing; confirm current navigation recovers while parked. Test Find My Vehicle under same conditions that worked previously, record whether ignition was on/off. Turn off navigation mirroring, stop active route, dismiss alerts. Run the two new synthetic tests only, record visible characters in both rows, pages seen, dwell/clear, blocked reason if any. Send one SMS then a distinct SMS, observe display/repeats and export redacted log. No need to repeat failed native caller variants. Keep #131 fallback. No measured battery savings or hardware reliability claims from CI.

### 2026-12-04 — #135 field test: independent text rows / cluster display rotation

Owner reports intermittent/random message text in cluster information area. Redacted export tvsride-20261204-204544.log: 57,313 lines, #135 v0.2.9-r135.476ee79 begins at line 55168 (19:25:51.833). Exclude earlier #131 history. Nineteen parked synthetic tests completed: MESSAGE 8 (16/16 accepted), MESSAGE_REPEAT 3 (18/18), TEXT_WIDTH 4 (8/8), TEXT_PAGES 4 (24/24). All 66 test writes and 38 clearing writes report accepted=true; no blocked/interrupted tests or false write results. Zero nav step mirrored events in #135 segment. Critical last group connected 20:42:48.448; 14 tests from 20:43 through 20:45:31.408, no recorded disconnect during group. Example pages 20:45:07.247/10.384/13.522 first-row submission, second row ~125 ms later; clear 20:45:18.770/.892, lines 57234–57257. Nine real message observations earlier while disconnected; no live message replay in #135 segment. Do not attribute synthetic clips to real SMS or claim live repost dedup hardware verified.

Both supplied videos directly reviewed via sampled frames, 54.55 s (20261204_204436.mp4) and 47.28 s (166022.mp4). Stationary display, Bluetooth indicator visible. First clip: ~9.8 s fragment of test SMS heading, ~14.7 s HELLO, ~24.6 s portions of scrolling numeric/alphabetic width strings, ~34.4 s PAGE 1/3 and PLEASE, ~49.1 s page heading appears PAGE 1/3 with COLLECT. Second clip: ~17 s partial SMS FROM TEST, ~21.3 s partial heading and HELLO, ~29.8 s numeric string segment, ~46.8 s normal economy heading with COLLECT below. Frame samples do not establish exact dwell or synchronized mapping between video timestamps and log clock. Normal economy text interleaves with test rows, rows can appear independently; evidence of text rendering, not a reliable modal popup. 17-byte payload is not visible physical width; cluster itself scrolls the strings. Empty-row clears accepted but visual clear semantics uncertain. No actual native caller test in these clips.

BLE #135: 24 status-147 disconnect records (21 CONNECTING, 3 CONNECTED); 4 ready transitions. Established drop 20:17:44.636 → ready 20:17:51.424 (6.788 s), 20:24:34.552 → ready 20:24:41.533 (6.981 s), 20:42:42.324 → ready 20:42:48.448 (6.124 s). Ignition/range not recorded; no claim each drop is spontaneous. Early prolonged unavailable attempts follow 3-minute backoff. No navigation replay during this segment because no route observed.

Decision: MSG-01 remains partial/fail for consistent readable text; avoid adding long live paging or more repeated writes. Next isolate one short synthetic first-row-only vs second-row-only message, compare one-shot vs bounded refresh with normal keepalive intact and nav off, verify whether empty-row clear affects either row; use short unmistakable tokens and observe whole display cycle. Consider a concise one-row live preview only after validating it; no long scrolling text while riding. Do not invent display activation or change keepalive/calibration bytes without evidence. Native caller remains unresolved. No code change in this review; preserve #135 baseline. Raw log/videos remain private.

### 2026-12-04 — single-row diagnostics and serialized GATT replacement

Owner approved individual display-row isolation rather than scrolling, alongside continued BLE reliability work. Product commits [457abfe](https://github.com/rmpsdroid/tvsride/commit/457abfe95dd9317f1814817c48205d442599f0f4) / [14eda7f](https://github.com/rmpsdroid/tvsride/commit/14eda7f15cdfda1d5af99e56225dff5f4631ecac). [Android #138](https://github.com/rmpsdroid/tvsride/actions/runs/47368514813): Passed; artifact 15858536452; [Android #139](https://github.com/rmpsdroid/tvsride/actions/runs/47368640255): Passed; artifact 15859137401. #139 supersedes #138 with delayed-start timeout/ownership correction and pending-connection policy regression test. Use #139 only after successful CI and artifact upload. Keep #135 as rollback baseline.

Cluster Testing adds four prominent parked diagnostics, ROW1_ONCE (TOP), ROW2_ONCE (BOTTOM), ROW1_REFRESH (TOP x4), ROW2_REFRESH (BOTTOM x4). Existing 5B4C/5B63 row builders only. One-shot observes 10 s; refresh sends same one-row token four times at 2 s intervals and observes another 4 s. Clear only the targeted row on same connected link; preserve existing safety guards and keepalive. Earlier tests remain available separately; live message behavior unchanged. JVM regression verifies one row per round, correct header, single-row cleanup and bounded nominal test duration. Physical text dwell and clear behavior unverified.

BLE: retire superseded client before replacement, chain old transport close jobs, defer new connect until prior close completes. Per-transport start gate distinguishes pending start from disconnected; suppress duplicate same-vehicle requests and let reconnect owner await start before terminal state. Guard timeout/failed-open ownership and prevent late opens; disconnect retires transport; serialize close and initial GATT callback identity check. Preserve #135 readiness, filtered scan, backoff, nav recovery and Find My semantics. No new wire layout, permissions, signing, or live message changes. No hardware validation or measured power savings. Close ordering applies within the service instance; Android controller-level teardown and callbacks still require field verification.

Acceptance: install successful #139 over #135. Park, connect Jupiter, turn navigation mirroring off and stop route, dismiss alerts. Wait for normal cluster information, run four single-row buttons separately. For each note actual text appeared, steady vs intermittent/scrolling, approximate visibility duration, whether other row retained normal data and whether same row cleared; wait for normal display between cases. Stop on unsafe or unexpected behavior. Record blocked reason if any. Do not repeat old paging/native tests. Also check automatic connect on ignition ON, locked-phone OFF/ON cycle, return after 3–5 min unavailable, and navigation recovery on parked restart. Export one redacted log. Keep #135 fallback if connection regresses. Native caller unresolved; live SMS behavior/dedup still pending verification.

### 2026-12-04 — public fork review

Owner requested comparative research during #139 testing. GitHub repository search found 11 other named forks; direct fork-network endpoint unavailable, so not guaranteed exhaustive (renamed/private/unindexed forks may be missed). Compared default branches with upstream master and eight discovered feature branches. Ahead counts relative to upstream, not sums of independent changes across overlapping branches. Master ahead/behind: Aadithya-0 22/111, Carri2310 RTR 3/91; theAnkitK 0/61, anas43950 0/92, Shamik69 0/92, brnclassic 0/69, anshumanpati6 0/93, ten24bytes 0/38, Kasun-Vishvajith 0/76, asharibkhannn 0/93, sudheepm 0/15. Feature branches: anas43950 apache-rtr-160-4v-support +9, Shamik69 codespace branch +2, ten24bytes log-export-picker +0, Kasun notification-reader-recovery +7, raider-125 +7, diagnostic-bench +19, raider-srilanka +16 (overlap), sudheepm ntorq150-tft +25.

Priority references:
- [Kasun diagnostic bench](https://github.com/Kasun-Vishvajith/TVSRideCompanion/tree/codex/tvs-diagnostic-bench): GattWritePolicy chooses no-response if advertised, otherwise response if supported; transport awaits response callback with client/characteristic ownership. Our #139 still forces no-response. Inspect property-aware mode, callback correlation/timeout and refusal handling before selective port; no claim this will cure Jupiter status=147 or display. NotificationRebindGate throttles requests by 10 s; compare existing fork listener recovery. Separate stationary diagnostics offers alternate generic single-frame 0x43 caller vs split format, experimental not Jupiter verified; note-taking with raw frame journal, unlike our privacy-safe exports. Reuse methodology, not arbitrary payload writes or raw logging. Sender nickname mapping is possible later.
- [anas43950 Apache branch](https://github.com/anas43950/TVSRideCompanion/tree/apache-rtr-160-4v-support): tested pure LinkPolicy overlaps our existing duplicate suppression (ours checks model and scanning too); DataImport parses versioned export and merges rides/settings, Room schema, backup XML covers database/sharedprefs and excludes logs by domain. Actual backup XML includes whole database/sharedpref domains, narrower allowlist preferable for our privacy model. Use as future ownership/restore reference, not evidence Google restore tested. Apache N112-specific protocol is not Jupiter compatible by default.
- [Aadithya-0](https://github.com/Aadithya-0/TVSRideCompanion): direct route providers (ORS/OSRM), Maps share destination, route tracking and ride-detail maps; CallObserver obtains phone state and clears on OFFHOOK/IDLE, logs caller identity (do not port logging). Ntorq caller builder not proof of native Jupiter fix. Evaluate routing/privacy and provider terms later.
- [sudheepm TFT branch](https://github.com/sudheepm/TVSRideCompanion/tree/ntorq150-tft): detailed handoff, isolated TFT protocol, structured guidance/scheduler, bounded foreground sessions, reported hardware checkpoints; legacy OutboundWriteGate explicitly denies all legacy writes. Different U577 TFT, not drop-in Jupiter code. Scheduler concepts worth review.
- [Carri2310 RTR](https://github.com/Carri2310/TVSRideCompanionRTR) Apache support; Shamik69 sensor/GPS diagnostic branch; neither established a Jupiter caller/SMS fix in inspected material.

No verified Jupiter 110 caller activation or stable message popup found in inspected forks. No source port yet; review exact commit/license and hardware applicability before borrowing. No product code change. Preserve #139 tests; next priority property-aware BLE write review with callback safety and unchanged Jupiter protocol. 

### 2026-12-04 — #142 first community integration batch

Owner elects to skip standalone #139 field test, retain its changes and proceed through community integration priorities. #135 remains latest hardware-tested baseline; #139 CI passed, but its new row/connection handoff changes are not independently field validated. No demand to repeat #139 tests. [Community fork integration register](docs/FORK_INTEGRATION.md) records all 11 discovered fork owners, feature branches, inspected source blobs, individual contribution categories, attribution, adaptation/overlap/deferred decisions, compatibility and licensing constraints. Not exhaustive commit-level review; remaining source inspection is tracked, including small changes. Existing CC BY-NC 4.0 license matches inspected Kasun branch.

Product commit [95bf4ea](https://github.com/rmpsdroid/tvsride/commit/95bf4ea54c9c13417d175e1115cb970749087148), [Android #142](https://github.com/rmpsdroid/tvsride/actions/runs/47370400514): Passed; artifact 15859601626. Adapted Kasun-Vishvajith diagnostic branch GattWritePolicy and response-write approach: use no-response if advertised, else response when supported, reject unsupported properties during discovery; log selected mode; mutex covers response completion, verify client/characteristic ownership; cancellation cannot release an accepted response operation early, bounded 2-second response timeout closes ambiguous current GATT and existing reconnect policy recovers, retire/close resolves pending wait; preserve 120 ms pacing, prior no-response behavior, #139 handoff, existing protocol/keepalive/telemetry. Callback status is not physical display confirmation. No new raw payload logging. Adapted shared NotificationRebindGate: when access granted but listener unbound, request rebind on app resume or disconnect, 10-second throttle reset at bind; do not replay old call/message notifications. Five pure JVM tests added for mode and rebind gate; callback timing still requires Android/hardware verification. No new permissions or packet layouts. Jupiter actual mode not inferred from Raider evidence. 
Next: inspect remaining Kasun continuity/telemetry/diagnostic details and sudheepm scheduler design (one in-flight, monotonic clock, keepalive priority, cancellation/expiry, paired updates). Avoid borrowing TFT timings; inspect model-neutral design before live change. Alternate combined caller frame already exists in PacketBuilder but not Jupiter validated; defer live use. anas43950 backup/import/ride rules, Aadithya routing, Carri Spanish nav/model support, Shamik sensor capture, ten24bytes picker overlap and all remaining owners retained in register; no claims of comprehensive line-by-line review. No wholesale fork merge.
Field gate only after CI success: use #142 or later consolidated candidate, not #139; verify connection/recovery with ignition and screen lock, normal navigation, observe GATT mode in redacted logs; if convenient individual row tests retained, no demand repeat all prior tests. Keep #135 known hardware baseline. Native caller and consistent text unresolved; Vehicle Care/backup remain deferred.

### 2026-12-04 — #142 consolidated field-test gate

Owner agrees to consolidate meaningful patches rather than install each small change, and elects to test #142. CI completed successfully; artifact 15859601626, ZIP digest sha256:c751f3a8ddd7a3341e62a198f467e5f88194de9edadc5a2b8e2436f112516fa0, expires 2027-03-04T15:56:40Z. Before testing, export old redacted logs, then use diagnostics Clear if desired. Source Log.clear() resets in-memory ring, frame counters and pacing gates, not persisted rotating log files; subsequent exports may contain previous builds. Do not clear app storage or uninstall. Filter by build startup marker. Test parked auto-connect, ignition OFF/ON with phone locked, longer unavailable recovery, active navigation recovery/cancel, four new single-row tests retained from #139, one real SMS/WhatsApp and one SIM call if convenient; report actual display, blocked reason, approximate times and export redacted log. Find My Vehicle optional if connected with ignition off. Verify advertised GATT write mode and response failures from log, notification reader recovery in normal use. No need to repeat native caller variants, HCI capture or UI tests. #135 remains last hardware-tested baseline. CI success is not hardware proof. 

## 6. Open issues and priorities

| ID | Priority | Issue / next action | Closure evidence |
| --- | --- | --- | --- |
| CALL-01 | P0 | TVSRide caller popup absent; official TVS Connect displays number/name on the same cluster. Compare Jupiter-specific activation and caller sequence; fix incomplete caller identity and ringing lifecycle; avoid guessed keepalive bytes. | CALL FROM + number/name while ringing; normal dashboard on answer/reject/end; no stale popup; timestamp-matched log |
| BLE-01 | P0 | Repeated status 147 / occasional 133 and reconnect race; verify same-vehicle dedup, retry ownership, companion presence, screen-off and ignition cycle. Distinguish real out-of-range from unexpected drops. | Controlled tests with one connection owner, correct recovery and no unexplained duplicate attempts |
| CALL-02 | P1 | Rich caller details can be overwritten; previous OFFHOOK retention differs from stock behavior. Cancel delayed fallback on answer; suppress active-call notification redisplay; scope identity to current call; preserve missed/outgoing opt-ins. | No lost caller info during ringing or stale popup after answer/IDLE; opt-ins behave as intended |
| CALL-03 | P1 | Official cluster displays native missed-call count with scrolling text for roughly 11 seconds; fork keepalive missedCalls field defaults to zero. Verify semantics and count source, respect opt-in. | Correct count, bounded native display and automatic restoration, no stale/invented count |
| MSG-01 | P1 | Owner has seen some TVSRide SMS flash too briefly to read; official app did not display SMS/WhatsApp text/video calls in tested configuration. Exact content, dwell, WhatsApp, repeat and priority not verified. | Readable short alert while parked; sender/body (if enabled) correct; no call interruption; clear/expiry correct |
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

**Resume from #142 first community integration batch. Owner skips standalone #139 test; preserve #135 hardware baseline. Check CI, review remaining fork contributions and scheduler; native caller and consistent SMS remain open.**
