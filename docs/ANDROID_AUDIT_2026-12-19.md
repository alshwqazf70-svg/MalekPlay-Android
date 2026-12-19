# Android audit — 19 December 2026

Repository: https://github.com/alshwqazf70-svg/MalekPlay-Android

Branch: `arena/b1fc4fe7-malekplay-android`. Starting HEAD and required ancestor:
`22652c68b7714170f55925170d3e71404ec5d19a`.

Final validated code HEAD: `98913ecea0be5cd87148fd9fb455dcfcd3c76542`.
Issues 1–9, 11 and 13–17 have verified code/test changes; 10 and 12 retain
documented security decisions and runtime limitations. Dependency maintenance
(18) adopts Hilt 2.57.2, AGP 8.10.1 and Media3 1.10.1, with the other upgrades
explicitly deferred below. The final fresh validation passed 1,045 JVM tests,
58 desktop tests, four resource/invariant tests, lint and both debug APK builds.
Android device tests and signed release validation remain outstanding.

Initial untracked work: `MalekPlay-APK.zip`, `MalekPlayer-APK-f1440cc1.zip`, and
`app/schemas/com.malekplay.data.local.MalekPlayDatabase/4.json`. APK archives are
excluded from commits. Schema 4 is verified by actual KSP generation; no schema
or identity hash is handwritten. No branch changes or destructive Git operations.

## Technical findings

1. Comparison release was conditional on an unsuccessful gesture. Cleanup now
   runs in `finally`; cancellation propagates, the latest callback is used, and
   `DisposableEffect` remains independent. Unit tests exercise normal, cancelled,
   exceptional and repeated presses. Touch/banner/scroll behaviour needs a device.
2. Repeat and shuffle listeners now refresh navigation availability. Tests use
   Media3 itself for empty/single/multiple queues, repeat-all boundaries,
   repeat-one and shuffle. Repeat-one is translated to repeat-off for manual
   navigation by Media3; no index-based navigation override was added.
3. Recovery callbacks previously used newly allocated Handlers, so removing a
   callback did not address the Handler that posted it. A single main-thread
   owner now replaces/cancels its pending task and permanently closes on service
   destruction. Robolectric exercises replacement, cancellation and destruction.
4. ExoPlayer already exposes `onSurfaceSizeChanged`, so no new session command is
   needed. Valid actual surface dimensions take priority; disappearance clears
   the cached dimensions. DisplayManager supplies initial fallback on API 23+.
   The service no longer requests window metrics without a window context.
   Portrait/landscape/embedded/invalid dimensions are unit-tested. Actual display
   routing, Google AI surfaces and rotation require Android device verification.
5. The first valid recovery-counter snapshot establishes a silent baseline.
   Subsequent increases notify; missing/negative snapshots and counter resets do
   not. Reconnection explicitly resets the baseline.
6. Lanczos and the detail shader now share the same resolved, budget-limited
   target. Scaling compares target/source long and short edges consistently.
   The 1..16 clamp remains. Without Lanczos the input still contains decoded
   source texels, so its scale remains 1; using display coverage for this shader
   input would widen its sampling radius incorrectly. Display coverage still
   controls the existing resolution boost. Shader strengths are unchanged.
7. Local double-tap feedback reads the live Media3 position before/after the
   bounded seek, including Media3's immediate pending-position masking. The HUD
   accumulates milliseconds before displaying whole seconds. DLNA relative seeks
   are serialized and announce only after successful command completion; actual
   remote renderer positioning still requires device tests.
8. Gesture intervals use uptime, date/filename timestamps are unchanged, and
   only 5/10/15/30-second settings are accepted. Invalid values default to 10.
9. Exact cached SSHJ 0.40.0 bytecode calls `java.util.Base64` through its known-host
   parser; SFTP loads trusted known_hosts before connecting. Platform API metadata
   places Base64 and Instant at API 26. SMBJ 0.14.0 exposes Instant conversion in
   FileTime, although that alone does not prove an active SMB listing failure.
   Core desugaring 2.1.5 contains both implementations and is enabled because of
   the verified SSHJ path. An instrumentation smoke test exercises both APIs.
10. SSHJ already attempts BouncyCastle registration through SecurityUtils. It
    avoids duplicate provider names but Android's existing `BC` can differ from
    the bundled provider. Blind global provider replacement would be unsafe.
    No provider or algorithm-negotiation change is made. Exact Android-provider
    negotiation against an SSH server remains unverified; no Ed25519, Curve25519
    or ChaCha20 support claim is made.
11. Database version is 4; KSP schema export is configured. Migration definitions
    retain 1→2→3→4. The existing legacy-v2 and v3 migration tests are preserved;
    instrumentation additionally validates exported v2/v3 against generated v4.
12. PlaybackService remains `exported=false`. There is no declared Android Auto
    browser integration requiring external binding. Notification/session tokens
    do not establish a requirement to export the service. Existing trusted
    controller/custom-command checks remain. System output switching and external
    device behaviour are not claimed as tested.
13. Validated WebDAV roots support Nextcloud/ownCloud. URI paths are validated
    before OkHttp normalization; joining is segment-based, and absolute paths
    must remain under the configured root. Both UI callers now supply the saved
    root as the endpoint boundary. HTTPS, no user-info/query/fragment, no redirects,
    encoded separator/traversal rejection and XXE restrictions remain. Namespace
    awareness fixes DAV response lookup with getElementsByTagNameNS.
14. All backup transports use an explicit allowlist omitting the entire family
    preference file. Explicit exclude entries outside an allowlist are rejected
    by Android lint, so exclusion is represented by omission. Every five failures
    gives 60s, 5m, then 30m lockout; history persists across expiry/recreation and
    resets after successful verification or PIN replacement. An old persisted
    lockout with zero failures is migrated as one completed threshold. Hashing,
    salt generation, constant-time verification and zeroization are unchanged.
    Restoring a backup consequently requires setting up family controls again,
    including the PIN, approved media and session limits.
15. No production FileProvider URI-generating caller was found in either Android
    module. Broad external/files roots and duplicate cache entries are removed;
    the existing cache-sharing root remains. SAF, MediaStore and UltraShare
    workflows do not use the removed roots. Runtime sharing tests remain pending.
16. Both release jobs require successful unit-tests and android-lint jobs through
    GitHub's default success gate. Existing triggers/signing/configuration remain.
    README now accurately states that CI does not launch an emulator.
17. No caller starts the platform Visualizer. Audio UI captures the PCM spectrum;
    its fallback was permanently empty. Platform capture code is removed, while
    public start/stop/waveform APIs remain as PCM adapters. Equalizer/virtualizer
    processing is preserved. Existing RECORD_AUDIO permission belongs to active
    UltraShare screen mirroring and is not added or removed for this change.

## Validation and limitations

First build overlapped source edits and failed; it is not baseline evidence.
The next incremental KAPT build failed resolving an existing class. A fresh build
directory and disabled incremental compilation resolved that failure. The first
27 playback tests then passed. The first full suite reported 1,034 tests,
zero failures/errors and two optional Python interoperability skips, but lint
failed on three backup allowlist/exclude errors. Those errors were corrected
without suppressing lint or weakening backup restrictions.

Build output is isolated using `/tmp/opencode/audit-isolated.gradle`, which sets
each project's build directory under `/tmp/opencode/malekplay-audit-build`.
Project caches also use a separate directory. Commands include `--no-build-cache`,
`-Pkotlin.incremental=false`, `-Pkapt.incremental.apt=false`, and `--max-workers=2`.
Original workspace build products and user work are preserved.

Initial JDK: Corretto 21.0.13; project Java target remains 17. Android SDK 36 is installed.
No connected physical device, emulator binary or system image is present. The
KVM node exists but this user lacks read/write access. API 23/24 SFTP/SMB, API 29/30
display sizing, API 31–34 permissions/services/projection, and API 35–36 runtime
regressions remain device-test work. Building an instrumentation APK is not an
instrumentation-test pass. Release signing credentials are not used or fabricated.

English/Arabic resources have 781 matching keys. String placeholder multisets
match. Plural argument types match, preserving Arabic one/two forms which spell
out the number. All resource XML parses. No translation was changed.

Security boundaries narrowed: backup scope, FileProvider roots and WebDAV browse
roots. PlaybackService was not exported. Credential-vault AES-GCM and PIN hash
implementations are unchanged. XXE and path-validation tests must remain enabled.

Additional validation findings: a WebDAV test initially expected '+' to be
percent-escaped even though '+' is a valid literal URL path character. It now
checks the decoded path rather than one valid serialization. The Room schema
loader initially assumed every entity had an `indices` array; Room omits that
field for tables without indexes. The loader now treats it as optional. Neither
change relaxes production path validation or database schema validation.

An additional real ExoPlayer seek test initially used an unprepared URL-only
placeholder, whose seek command is correctly unavailable. Its fixture now
supplies an actual seekable 60-second timeline and checks repeated seeks, both
boundaries, and pending positions without waiting for the UI ticker. The
unavailable-command behaviour remains covered separately.

Desktop validation initially exited 1 because the system Python environment had
no `cryptography` package. Installing `desktop/requirements.txt` into
`/tmp/opencode/malekplay-audit-python` resolved the environmental error: all
58 desktop tests passed, exit 0. Resource/security/CI invariant checks passed
all four tests, exit 0. The Android suite enables optional cross-language tests
using `ULTRASHARE_CROSS_LANG=1` and that virtual environment's Python executable.

Runtime validation is blocked by both missing emulator/system-image binaries and
denied read/write access to `/dev/kvm`; `adb devices -l` reports no devices.
No emulator, instrumentation or physical-device pass is claimed.

## Validated implementation and commits

The combined implementation passed `:app:testDebugUnitTest :app:lint
:app:assembleDebug :app:assembleDebugAndroidTest` with exit 0 before dependency
maintenance: 1,045 JVM tests, zero failures/errors/skips; lint zero errors,
382 warnings and two informational findings. Optional Kotlin/Python TCP tests
were enabled. This validation applies to the combined tree; intermediate commits
were separated using index-only hunks and were not individually rebuilt.

The original database schema 4 stayed byte-for-byte identical after KSP:
SHA-256 `ac07b05e5efa05d8a395c765965e5d076c7ef644416b50c824859525474cf4c0`.
Its identity hash matches generated `MalekPlayDatabase_Impl.kt`. The debug APK
contains desugared Base64 and Instant implementations and all four original
ABIs: arm64-v8a, armeabi-v7a, x86 and x86_64.

| Issue | Status and commit | Principal files |
| --- | --- | --- |
| 1 | Fixed; `8dab6eda` | VideoEnhancementSheet.kt, ComparisonBypass.kt, ComparisonBypassTest.kt |
| 2 | Fixed; `73d01168` | PlayerViewModel.kt, QueueModesTest.kt |
| 3 | Fixed; `6776e87c` | PlaybackService.kt, PendingGpuRecovery.kt and its tests |
| 4 | Fixed in code; runtime display checks pending; `268f1483` | PlaybackService.kt, EnhancementDisplaySize.kt and its tests |
| 5 | Fixed; `2ea0c5f2` | PlayerViewModel.kt, GpuRecoveryCounter.kt and its tests |
| 6 | Fixed; shader visual checks pending; `05c23cfe` | PlaybackService.kt, VideoEnhancementPolicy.kt, DetailTexelScaleTest.kt |
| 7 | Fixed; real renderer/DLNA checks pending; `acb04242` | PlaybackSeek.kt, PlayerViewModel.kt, VideoPlayerScreen.kt, QueueModesTest.kt, PlaybackSeekTest.kt |
| 8 | Fixed; `3a2accd1` | PlayerGesturePolicy.kt, PlayerSettings.kt, VideoPlayerScreen.kt and policy tests |
| 9 | Fixed API dependency configuration; API 23/24 execution pending; `bf7dcb2b` | app/build.gradle.kts, LegacyNetworkApisInstrumentedTest.kt |
| 10 | Inspected; no provider change; Android negotiation remains unverified | SftpClient.kt, SSHJ SecurityUtils bytecode |
| 11 | Fixed missing tracked export, migration checks pass on JVM; device tests pending; `468667da` | generated 4.json, ExportedRoomMigrationTest.kt, RoomMigrationInstrumentedTest.kt |
| 12 | Reviewed; service intentionally remains private; external-device tests pending | AndroidManifest.xml, PlaybackService.kt |
| 13 | Fixed; `7ae152f4` | WebDavClient.kt, both network UI callers, WebDavRootTest.kt |
| 14 | Fixed; `131ddf45` | ParentalControlManager.kt, both backup XML formats, parental/resource tests |
| 15 | Restricted; instrumentation execution pending; `9467379a` | file_paths.xml, FileProviderPathsInstrumentedTest.kt, resource tests |
| 16 | Fixed; `0fbfd24a`; invariant script also runs in the unit-test CI job | android.yml, README.md, test_audit_resources.py |
| 17 | Fixed; `eb6c3cce` | AudioEffectsController.kt, AudioPlayerScreen.kt, controller/PCM tests |
| 18 | Completed compatible updates and documented deferrals; Hilt `27ac3e69`, AGP `cf321e6c`, Media3 `98913ece` | gradle/libs.versions.toml, ass-media-local/build.gradle.kts |

Evidence before dependency changes is preserved under
`/tmp/opencode/evidence-before-dependencies/`, including JUnit XML, HTML/lint
reports and `summary.json`. The source HEAD in that summary is the original
baseline because validation preceded committing the verified working tree.
The 15 implementation commits end at `eb6c3cce` and preserve the baseline as an
ancestor. At the user's explicit request, all 19 commits through
`cf321e6c2d4d3e9d468ce4baf01bf3e4cc6526b5` were pushed without force to the
specified origin branch. Local and remote SHAs matched afterward; `git status`
and `git log -n 10 --oneline` confirmed the result. No history rewrite occurred.

## Dependency compatibility assessment

Maintenance began after the successful validation and 15 implementation commits.
Authoritative Maven metadata and POM/AAR contents were fetched on 19 December
2026 and retained under `/tmp/opencode/dependency-inspection/` and
`/tmp/opencode/dependency-metadata.json`.

* Compose's latest stable BOM is 2026.12.00 (UI 1.13.1). Its AAR requires API 24,
  compile SDK 37.1 and AGP 9.1.0; it violates the fixed minSdk 23 and current build
  stack. August/September BOMs also require compile SDK 37 and AGP 9.1.0.
  Candidate 2026.06.01 uses UI/runtime/foundation/animation 1.11.4, Material3 1.4.0
  and icons 1.7.8. Their inspected AARs require at most compile SDK 35, AGP 8.6.0
  and minSdk 23, with Kotlin dependencies at most 2.1.20. No SDK/toolchain increase
  is needed. Full compilation/tests determine whether this candidate is adopted.
* Media3 1.11.1 is the latest stable release; 1.12.0-rc01 is excluded. ExoPlayer's
  AAR requires compile SDK 36 and minSdk 23, compatible with the declared app
  settings. The local ASS bridge has three hardcoded 1.9.4 declarations that must
  move together with the application; Maven ass-media is not actually consumed.
* Hilt 2.61 is current stable and pulls Kotlin stdlib 2.3.21. The compatible
  2.57.2 patch keeps stdlib 2.1.21 and is assessed first without changing the
  Kotlin/KSP pair or migrating annotation processing.
* Kotlin 2.2.20 and KSP 2.2.20-2.0.3 already form a matched pair. Newest releases
  are Kotlin 2.5.0 and KSP 2.3.16; a toolchain migration is deferred. No mismatched
  compiler/processor pairing is introduced. Google's old KSP metadata endpoint is
  stale; the current versions were checked against Maven Central instead.
* Room 2.8.5 is already the latest stable version. Keep its runtime/compiler/test
  artifacts aligned and preserve the generated schema.
* The stale assMedia=0.4.0 catalog alias is unused: the app uses ass-media-local
  with ass-kt/ass 0.5.1 and custom renderer/release handling. Latest upstream
  ass-media is 0.5.1 (0.6.0-rc01 excluded). Replacing the local bridge or its native
  artifacts requires separate libass/ABI/device validation and is deferred.
* SMBJ 0.15.0, SSHJ 0.50.0 and OkHttp 5.5.1 are current stable. Existing versions
  remain 0.14.0, 0.40.0 and 4.12.0: no real SMB/SFTP server or Android device is
  available to validate provider negotiation, authentication or transport changes.
  This is a compatibility deferral, not a claim that old versions are current or
  free of vulnerabilities. No cipher/provider/security default is weakened.
* Other catalog releases were enumerated (core 1.20.0, activity 1.13.1, lifecycle
  2.11.1, navigation 2.10.2, datastore 1.3.0, AndroidX Hilt 1.4.0, AGP 9.5.3).
  They remain unchanged; adopting them requires a separate compatibility migration.

Each adopted dependency family is committed separately only after unit tests,
lint and both debug APK builds pass. Final versions/results follow below.

The pre-maintenance debug build also emitted D8 Kotlin-metadata rewrite warnings
from the local ASS module and app classes. Kotlin 2.2 needs R8/D8 8.10.21 or
newer; AGP 8.9.2 predates that compatibility. AGP 8.10.1 is assessed as a separate
dependency step, preserving Gradle 8.11.1, Java target 17, SDK 36, signing and
release build configuration. Its published Gradle requirement is 8.11.1.
References: https://developer.android.com/build/kotlin-support and
https://developer.android.com/build/releases/past-releases/agp-8-10-0-release-notes.

For reproducible final validation, `scripts/validate_android_audit.sh` creates a
new unique output directory, isolated Gradle project cache and complete log. It
does not clean or delete existing work. Install `desktop/requirements.txt` in a
virtual environment first, then run:

```sh
JAVA_HOME=/path/to/jdk17 \
PYTHON=/path/to/venv/bin/python ULTRASHARE_CROSS_LANG=1 \
bash scripts/validate_android_audit.sh
```

This runs resource/security/CI invariants, all desktop tests, JVM tests, lint and
both debug APK builds, preserving the actual Gradle exit code. It does not claim
to execute instrumentation tests. Final validation uses an isolated Corretto
17.0.21.1 installation to match CI's Java major version; earlier runs used Java 21.

The first Hilt candidate run exited 1 on an existing screen-mirroring integration
test. Its latch required all 15 frames while its own queue-policy assertions
allowed replacement configuration to remove older queued video frames. Production
queue eviction was confirmed in `ScreenMirrorBroadcasterHub.ViewerSession.enqueue`.
The test now waits for delivery of the first two video frames before replacing
their configuration, then requires the exact sequence 1,2,3,4,5,6. Assertions for
audio sequence, zero drops and zero spurious keyframe requests remain. No timeout
was increased and no test was disabled. Three targeted reruns passed on Java 17.
The subsequent full suite passed all 1,045 tests, but its enclosing command reached
the tool's 600-second limit during APK processing (exit 143); the incomplete build
is not counted as a validation pass. Remaining tasks were resumed separately.

Hilt validation then completed with exit 0 on Java 17: 1,045 JVM tests, no
failures/errors/skips; lint zero errors, 382 warnings, two informational findings;
both APKs built. The synchronization fix is `40c3ac1d`; Hilt 2.57.2 is `27ac3e69`.
CI invariant execution and the isolated validation runner are `acf0345d`.
Full evidence is under `/tmp/opencode/evidence-hilt-2572/`; the original failure
and timeout logs remain available and are not replaced with successful results.

AGP 8.10.1 passed the same four Gradle tasks on Java 17 with exit 0 and was
committed as `cf321e6c`. All 1,045 JVM tests passed with no skips. Lint reports
zero errors and 345 warnings with the updated lint engine. The Kotlin metadata
rewrite warnings are absent; no diagnostic suppression or R8 override was added.
Evidence is under `/tmp/opencode/evidence-agp-8101/`. The Gradle wrapper stays at
8.11.1 and the app's SDK/version/ABI/signing settings are unchanged.

Compose BOM 2026.06.01 compiled and passed all 1,045 JVM tests, but its newer
lint checks found 65 existing UI-observability errors across eight UI files:
63 LocalContextGetResourceValueCall and two NonObservableLocale. That candidate
is not committed. No lint baseline, suppression or disabled check was added.
An intermediate stable BOM, 2025.12.01 (Compose 1.10.0), is evaluated separately
to keep a broad UI localization refactor out of this maintenance step. The
June-candidate failure is retained in `/tmp/opencode/dependency-compose.log`.

The intermediate Compose 2025.12.01 candidate also compiled and passed the JVM
suite but failed the same 63 resource-observability lint checks, exit 1; its log
is `/tmp/opencode/dependency-compose-intermediate.log`. Compose is consequently
kept at the original BOM 2025.01.00. Neither candidate is adopted. Updating these
63 resource lookups and two locale reads across eight UI files is deferred to a
dedicated localization-observability change with runtime language-switch tests.
There is no lint suppression, baseline, disabled detector or compiler downgrade.

Media3 1.11.1 is assessed next. The local ASS bridge now obtains its three Media3
dependencies from the same catalog aliases as the app, preventing version drift.
Native ass-kt/ass artifacts, renderer code and public APIs remain unchanged.

Media3 1.11.1 compiled and passed the JVM suite, but its Cast dependency upgrades
Compose transitively to UI 1.11.1, reproducing the 65 UI lint errors even with the
original Compose BOM. Gradle dependency insight confirmed this dependency path;
the failure and graph are retained in `/tmp/opencode/dependency-media3.log` and
`/tmp/opencode/media3-compose-dependency-insight.log`. This release is deferred
with the Compose migration. No forced transitive downgrade is introduced.
The stable intermediate Media3 1.10.1 keeps the previous Cast framework 22.1.0
and Material3 1.3.1 requirements; it is evaluated with the original Compose BOM.

Media3 1.10.1 passed all four Gradle tasks with exit 0: 1,045 JVM tests, no
failures/errors/skips, zero lint errors, 345 warnings, and both APK builds. It is
committed as `98913ecea0be5cd87148fd9fb455dcfcd3c76542`. The app and local ASS
bridge share catalog versions; native artifacts and custom renderer APIs remain
unchanged. Evidence is under `/tmp/opencode/evidence-media3-1101/`.

| Family | Original | Final | Decision |
| --- | --- | --- | --- |
| Hilt | 2.57.1 | 2.57.2 | Validated compatible patch; 2.61 deferred |
| AGP | 8.9.2 | 8.10.1 | Validated Kotlin 2.2/D8 alignment; Gradle 8.11.1 retained |
| Media3 | 1.9.4 | 1.10.1 | App and ASS bridge aligned; 1.11.1 deferred with Compose migration |
| Compose BOM | 2025.01.00 | 2025.01.00 | Two compiled/tested candidates failed lint; no suppression |
| Kotlin / KSP | 2.2.20 / 2.2.20-2.0.3 | unchanged | Matched compiler/processor pair retained |
| Room | 2.8.5 | unchanged | Latest stable checked; schema/migrations preserved |
| Local ass / ass-kt | 0.5.1 / 0.5.1 | unchanged | Actual runtime dependencies; unused catalog alias is not an upgrade |
| SMBJ / SSHJ / OkHttp | 0.14.0 / 0.40.0 / 4.12.0 | unchanged | Transport/provider updates need server/device validation |

## Final isolated validation

The final run used Corretto 17.0.21.1, SDK 36, Gradle 8.11.1, Python from the
isolated environment and `ULTRASHARE_CROSS_LANG=1`. It ran the committed
`scripts/validate_android_audit.sh` with the command above against code HEAD
`98913ecea0be5cd87148fd9fb455dcfcd3c76542`. The final documentation commit
contains only this report and its evidence summary; it changes no tested code.

Fresh outputs and project cache:
`/tmp/opencode/malekplay-audit.Y4UveaDV/`. Build-cache reuse and incremental
Kotlin/KAPT compilation were disabled. Shared downloaded dependencies were
reused; no previous compiled project outputs were reused. Gradle reported
`135 actionable tasks: 135 executed`, completing in 8m 53s.

| Validation | Actual result | Exit |
| --- | --- | --- |
| Resource/security/CI invariants | 4 passed; 781 matching English/Arabic keys and placeholders; XML parsed | 0 |
| Desktop Python suite | 58 passed | 0 |
| `:app:testDebugUnitTest` | 1,045 passed, zero failures/errors/skips; optional Python interoperability enabled | 0 |
| `:app:lint` | Zero errors, 345 warnings, zero informational findings | 0 |
| `:app:assembleDebug` | APK built; package com.malekplay, version 2 / 2.0.0, minSdk 23, target/compile SDK 36 | 0 |
| `:app:assembleDebugAndroidTest` | Instrumentation APK built; tests not executed | 0 |
| Schema and preservation assertions | Generated Room identity matches; schema 4 byte-identical; original APK archives unchanged | 0 |
| Overall isolated validation | `AUDIT_GRADLE_EXIT=0` and `FINAL_ISOLATED_VALIDATION_EXIT=0` | 0 |

The debug APK contains arm64-v8a, armeabi-v7a, x86 and x86_64 native libraries,
and the desugared Base64/Instant implementations. Final artifact SHA-256 values:

* Debug APK (114,660,400 bytes):
  `39022fda1cf5c23d4d421e1e2ffe5ea18cb3215d91a67bb02e8be3fa671e05e0`.
* Instrumentation APK (1,292,769 bytes):
  `92acac70fa847d76b5f4f31d2fccbd825fcf1e31a7a58693413287c8a7194046`.
* Room schema 4:
  `ac07b05e5efa05d8a395c765965e5d076c7ef644416b50c824859525474cf4c0`.

Full final JUnit XML/lint reports and a machine-readable summary are retained in
`/tmp/opencode/evidence-final/`; the complete combined log is
`/tmp/opencode/final-audit-run.log`. A durable summary is committed beside this
report as `ANDROID_AUDIT_2026-12-19.evidence.json`. Earlier intermediate artifact
hashes are kept in their evidence directories; the hashes above identify the
fresh final build.

The baseline remains an ancestor. Byte comparisons additionally confirm that
the Android manifest, Gradle properties/wrapper/settings, ProGuard rules,
NetworkCredentialVault, PrivateVaultCrypto and Pbkdf2HmacSha256 match baseline.
The two pre-existing APK ZIP archives remain untracked and untouched. Generated
Python caches are excluded from commits. No branch switch, reset, clean, forced
push or history rewrite was used.

## Full implementation commit references

```text
8dab6eda70fe75001677238521a6a4f200ee35ed  comparison cleanup
73d0116816db10ca9ffc1adec8958e7befc7b802  repeat/shuffle navigation
6776e87c8f88419f1c99b19fe43a29dce60076f6  GPU recovery lifecycle
268f1483979c6d82a97e571939541fad88e9740a  playback surface dimensions
2ea0c5f2f6b987f4f5fc902a7b25495e44026764  recovery-counter baseline
05c23cfead07fa00bc04b471e87a7880dc97c9b5  detail shader texel scale
acb04242426ccd57cf723f8d15a024b64a36e5e4  actual seek feedback
3a2accd181e73d105784fff6340a81fe9fb0efca  gesture clock/interval validation
bf7dcb2bd6c4d8c20152dcf5bd2a45a5a8f46440  legacy API desugaring
468667dac747255bac88e6369185ebe8c85a34fb  Room export/migration coverage
7ae152f41c575702de926f679eb571fe7ea2e602  WebDAV collection roots
131ddf458dec3aff4ad97f7ec6733bb52c5d749a  backup scope/progressive lockout
9467379a12800c49aac025052c4d4a580a629cf9  FileProvider scope
0fbfd24a2e03bb5ccfaa3736f424b530904c3c6d  release CI gates
eb6c3cce53d5a5b92f3868edaa447832e634e229  PCM visualizer adapters
acf0345d512981e0f4f0bc9cf91bf3ae719a6141  CI invariants/isolated validation
40c3ac1d605a87c7a817f72b6dc2705c91f228d4  mirroring test synchronization
27ac3e69922d36b0a986e9dc203a76efc301434a  Hilt 2.57.2
cf321e6c2d4d3e9d468ce4baf01bf3e4cc6526b5  AGP 8.10.1
98913ecea0be5cd87148fd9fb455dcfcd3c76542  aligned Media3 1.10.1
```

## Remaining Android runtime validation

The following work needs an emulator or physical Android device and appropriate
media/network endpoints. None of it is represented as completed by JVM tests or
APK compilation:

* Execute `:app:connectedDebugAndroidTest`, including Room migrations,
  FileProvider permitted/rejected paths and the desugared API smoke tests.
* On API 23/24, connect to actual SMB and SFTP servers using saved credentials
  and known-host verification; record the Android provider and negotiated
  algorithms. Exercise WebDAV collection roots against Nextcloud/ownCloud.
* On API 29/30 and 35/36, exercise surface sizing through rotation, embedded and
  fullscreen playback, external displays and Google enhancement surfaces; inspect
  Lanczos/detail output and cancellation/recovery during repeated seeks.
* Exercise comparison cancellation, scrolling and repeated holds; repeat/shuffle
  navigation; accumulated local seek feedback and serialized DLNA seeks on an
  actual renderer. Verify PCM visualizer output during playback.
* On API 31–34, exercise notification/service and media permissions, projection,
  Bluetooth, lock-screen controls and system output switching. Verify backup and
  restore require family controls to be configured again and do not restore PIN
  state; verify persistent lockout through process recreation and expiry.
* With real release credentials, build and install the signed, minified release
  APK/AAB through the existing configuration and verify native subtitles and the
  preserved ABIs. Debug builds do not establish release/R8 runtime correctness.

Security and application identity remain bounded by the original design:
HTTPS and WebDAV root validation, XXE protection, credential isolation and
redirect restrictions remain enabled; no cryptographic algorithm, provider,
PIN derivation or authentication default was weakened. PlaybackService remains
private. The Android manifest, application/version properties, ABI selection,
release signing/minification configuration and ProGuard rules retain their
baseline settings. The only app build-script additions enable desugaring.
