# Android compatibility, audio and lifecycle audit — 19 December 2026

Repository: `alshwqazf70-svg/MalekPlay-Android`\
Branch: `arena/b1fc4fe7-malekplay-android`\
Starting HEAD: `065756fe0ecafb4a16e87226dc2394f314b4f2ca`

This dated follow-up records Part 3 work separately from the earlier Android
audit. It distinguishes static/source or JVM evidence from Android runtime and
server interoperability evidence. No claim of a physical-device, instrumentation,
performance, thermal, PSNR or SSIM measurement is made unless explicitly recorded.

## 1. SSHJ, BouncyCastle and Android provider compatibility

**Status: audited statically; no provider or SSH algorithm change made.**

### Verified from this checkout

- `debugRuntimeClasspath` resolves SSHJ `0.40.0`, BouncyCastle `bcprov-jdk18on`
  `1.80.2` (selected over transitive `1.80`/`1.79`), `bcpkix-jdk18on` `1.80`,
  and `bcutil-jdk18on` `1.80.2`. `app/build.gradle.kts` enables core-library
  desugaring `2.1.5`. The dependency graph command was `:app:dependencies
  --configuration debugRuntimeClasspath`; exit code **0**.
- The app calls `new SSHClient()` and does not supply a custom SSHJ `Config`.
  SSHJ bytecode confirms this selects `DefaultConfig`. The configuration source
  offers KEX families including Curve25519, ECDH/NIST and finite-field DH;
  host-key families including Ed25519, ECDSA, RSA/SHA-2 and legacy RSA/DSA
  entries; AES-GCM/CTR/CBC and OpenSSH ChaCha20-Poly1305 cipher candidates; and
  several legacy cipher/MAC candidates. This is a **library candidate/default
  configuration list**, not a measured or guaranteed negotiated set. SSHJ
  conditionally filters cipher factories when its runtime initialization probe
  fails. The actual offer and selected KEX, host-key signature, cipher and MAC
  depend on provider availability and the server proposal.
- SSHJ `SecurityUtils` attempts to register the bundled BouncyCastle provider
  under its own provider name. It does not replace an already registered
  same-name provider. Its registration path probes algorithms, records a provider
  name, and later obtains JCA/JCE services by provider name. Android's built-in
  `BC` may therefore be the provider used if it is present; inspecting desktop
  JDK services or the bundled BouncyCastle jar cannot establish Android's
  API/OEM-specific algorithm support. Blindly removing or replacing Android's
  provider would alter process-wide crypto behavior and was not done.
- Both `SftpClient.list` and `NetworkMediaDataSource.openSftp` check a non-empty,
  app-private `known_hosts` file, call `ssh.loadKnownHosts(...)`, and only then
  connect. SSHJ bytecode shows `loadKnownHosts(File)` installs an
  `OpenSSHKnownHosts` verifier. No permissive verifier or host-key bypass is
  installed. Credentials remain app-private; password character arrays are
  cleared in `finally`; timeouts are configured; disconnect/close paths are
  present.
- Existing `LegacyNetworkApisInstrumentedTest` exercises SSHJ Base64 and SMBJ
  `Instant` desugaring. It does not execute SSH negotiation or test actual
  providers/servers.

### Not verified / required follow-up

- API 23–25 and API 29 Android runtime provider inventories, provider precedence,
  and real SSHJ operations were not executed here. JVM unit tests and an APK build
  cannot establish them.
- No live OpenSSH server test captured client/server proposals or the negotiated
  algorithms, checked mismatch/unknown-host rejection, or exercised known-host
  rotation. Add device tests against a controlled OpenSSH server before claiming
  those properties. Cover modern RSA-SHA2/Ed25519/ECDSA keys where supported and
  document any server compatibility constraints; do not silently re-enable weak
  suites to make an endpoint connect.
- No provider surgery, SSH algorithm filtering, SSHJ/BouncyCastle version upgrade,
  or fallback trust policy change was justified by static inspection alone.
  Security review: known-host verification paths retained; algorithm negotiation
  and API compatibility remain **unverified at runtime**.

### Files, tests and commit

- Production files audited: `app/src/main/java/com/malekplay/network/SftpClient.kt`,
  `app/src/main/java/com/malekplay/player/NetworkMediaDataSource.kt`,
  `app/src/main/java/com/malekplay/network/NetworkClientTimeouts.kt`,
  `app/build.gradle.kts`.
- Existing test inspected: `app/src/androidTest/java/com/malekplay/network/LegacyNetworkApisInstrumentedTest.kt`;
  not run in this environment.
- Static dependency/bytecode inspection only; no new tests or production code
  changes for this item. The dependency graph command exited **0**.
- Documentation commit SHA: recorded below after push.

## 2. Audio visualization accuracy

**Status: corrected label and removed input-independent modulation; targeted JVM
regression passed.**

`TenBandEqualizerAudioProcessor.publishPcmSpectrum()` did not perform an FFT or
produce 32 frequency bins. It sampled one channel, derived three approximate
low/mid/high energy measures, blended those across 32 display positions, and
previously applied a time-based sine modulation unrelated to PCM input. The
visualizer is now explicitly labeled in English and Arabic as an approximate
audio-energy display, not a frequency spectrum. The synthetic modulation was
removed so bars no longer move independently of the signal. Existing public
`pcmSpectrum`/`waveform` names and 32-bar layout are retained for compatibility;
their comments now state the actual semantics. This is not an FFT and no frequency
resolution or spectral accuracy claim is made.

**Files:** `TenBandEqualizerAudioProcessor.kt`, `AudioEffectsController.kt`,
`AudioPlayerScreen.kt`, `values/strings.xml`, `values-ar/strings.xml`, and
`TenBandEqualizerAudioProcessorTest.kt`.

**Regression added:** a decoded 180 Hz tone should emphasize the coarse low-energy
display region relative to an 8 kHz tone, and vice versa; output must remain finite
and 32 values. `:app:testDebugUnitTest --tests
'com.malekplay.player.audio.TenBandEqualizerAudioProcessorTest'` passed all five
tests, zero failures/errors/skips, exit **0**. `python3 -B -m unittest discover -s
scripts -p test_audit_resources.py -v` passed four tests, exit **0**, including
English/Arabic resource-key and placeholder parity.

## 3. Sidecar subtitle discovery and storage boundaries

**Status: restored for legacy MediaStore-owned videos; scoped-storage path remains
unchanged; Robolectric SDK 23/28/29 regressions passed.**

Previously, every API below 29 returned no automatic sidecar match. The library
scanner represents legacy folders with a bucket ID rather than a path, so using
that value as a directory is unsafe and ambiguous. The resolver now takes the
API 23–28 path only for a `content://media` video with
`READ_EXTERNAL_STORAGE` already granted, gets its display name and `DATA` path
from that exact MediaStore row, derives its parent directory, and queries the
MediaStore files index for subtitle content URIs. Results are checked again
against the exact parent, basename/language-suffix matching, and the existing
extension allowlist. The parameterized directory prefix escapes SQL `LIKE`
metacharacters and excludes descendants; it never opens a raw filesystem path.
Missing paths, non-MediaStore/document URIs, denied permissions, and provider
errors return no match. API 29+ continues to query only the video's
`RELATIVE_PATH`; no broad-storage permission or raw-path access was added.

**Files:** `LocalSubtitleResolver.kt` and new
`LocalSubtitleResolverQueryTest.kt`.

**Regression:** fake MediaStore queries cover exact parent vs nested descendants,
escaped `%`/`_` path characters, real filename vs metadata title, denied legacy
permission, missing `DATA`, document URI denial, provider `SecurityException`,
and unchanged API 29 `RELATIVE_PATH` behavior. The targeted command
`:app:testDebugUnitTest --tests 'com.malekplay.player.LocalSubtitleResolver*Test'`
passed 16 tests (12 SDK-configured query cases plus four filename-policy tests),
zero failures/errors/skips, exit **0**. This is Robolectric/JVM coverage, not an
instrumentation or physical-storage test. API 23, API 28, and API 29 Android
devices remain untested.

## 4. Player lifecycle and focused performance review

**Status: fixed one reproducible resource leak; targeted JVM regressions passed.**

The playback service owns the audio effects, player/session, thermal/display/audio
callbacks, and cast HTTP bridge; its `onDestroy` path unregisters listeners,
closes/releases owned objects, and cancels or drains progress work. The player
ViewModel cancels its polling/download work and releases the controller future;
Compose `DisposableEffect` owners remove surface/diagnostic callbacks and restore
screen state. Network data sources close SFTP/SMB handles in `close`, and the cast
HTTP handler closes each upstream source in `finally` while server shutdown closes
sockets and stops its bounded executor.

One concrete hole existed in `AudioEffectsController.attach`: native
`Virtualizer` construction could succeed, then querying/configuring it could throw
before the object was assigned to the controller field. The failure fallback
would leave no reference available to `releaseSessionEffects`, leaking the native
effect. Setup now releases the newly created instance on any failed post-construction
step before preserving the existing software-DSP fallback. Session replacement,
invalid-session detach, and repeated controller release remain idempotent.

**Files:** `AudioEffectsController.kt` and new
`AudioEffectsLifecycleTest.kt`.

**Regression:** a Robolectric shadow throws during the platform effect setup and
asserts the native effect registry is empty while software DSP remains available.
The same test suite replaces sessions, detaches, and releases twice to verify no
accumulation. The targeted controller/lifecycle JVM command passed three tests,
zero failures/errors/skips, exit **0**.

**Focused performance observations (static/source evidence only):** the PCM
energy display is computed only when capture is enabled. Its actual throttle is
28 ms (at most approximately 35.7 updates/second), not the unused legacy
`VISUALIZER_CAPTURE_RATE_HZ = 10` constant. Sampling uses a stride of
`max(1, frameCount / 256)`: it targets roughly 256 samples for large buffers but
can inspect up to 511 frames because of integer division. The player UI ticker runs only
during active playback at one-second intervals; the video diagnostics poller is
scoped to the visible diagnostics sheet. No performance, battery, thermal, or
allocation benchmark was run; no claim about measured runtime cost is made.

**Not tested:** real Android audio-effect implementations, service teardown under
process death, lifecycle/device rotation on hardware, GL resource behavior on
OEM drivers, and profiler traces remain device/instrumentation checks.

## 5. Final validation, security status and remaining limits

All three required Gradle tasks were run as separate invocations against the final
production source revision (commit `7c1700ae`). They used the offline dependency
cache, a single Gradle worker and a 1 GiB heap after an initial unconstrained lint
daemon disappeared. The final lint run reached analysis, found the missing
Media3 `@UnstableApi` opt-in, and failed once; adding the annotation to
`GoogleMediaEnhancementPlayerBridge` fixed that specific diagnostic. The final
lint run then passed with no errors (336 warnings and 2 hints).

| Final task | Exit | Result |
|---|---:|---|
| `:app:testDebugUnitTest` | **0** | 1,107 tests; 0 failures/errors; 2 skipped. |
| Resource-backed `PlayerView` tests, included by the unit-test task | **0** | 3 additional tests; 0 failures/errors/skips. |
| Combined JVM/Robolectric test result | **0** | 1,110 tests; 0 failures/errors; 2 skipped. |
| `:app:lint` | **0** | No errors; 336 warnings and 2 hints. |
| `:app:assembleDebug` | **0** | Debug APK assembled successfully (about 110 MiB). |

The two skips are `UltraShareBatchEndToEndTest` Python↔Kotlin TCP cases, which
require `ULTRASHARE_CROSS_LANG=1`; they were not enabled here. The separately run
`python3 -B -m unittest discover -s scripts -p test_audit_resources.py -v`
passed all four tests (exit **0**). English/Arabic resource-key and placeholder
parity passed (exit **0**). A host SQLite smoke check of the escaped sibling-path
selection passed (exit **0**); this is not Android MediaProvider execution.

**Security/storage status:** both SFTP paths continue to require a nonempty
known_hosts file and load it before connecting; no trust bypass, provider surgery,
algorithm downgrade, or additional broad-storage permission was introduced.
Legacy sidecar discovery queries MediaStore only with the existing read permission
and returns a content URI. Android 10+ scoped-storage lookup remains
`RELATIVE_PATH` based.
Existing backup exclusions and cache-only FileProvider exposure remain unchanged.

**Runtime evidence limits:** `adb devices` listed no attached device and no
emulator was available. Gradle unit tests here run on the JVM with Robolectric;
they are not Android instrumentation. No instrumentation suite, physical device,
emulator, API 23–25/API 29 provider test, real filesystem/MediaProvider sidecar
test, live OpenSSH negotiation, or device audio/GL/performance measurement ran.
SSH negotiation/provider behavior and actual hardware performance remain follow-up
checks, not verified claims.

### Part 3 commits

Starting HEAD was `065756fe0ecafb4a16e87226dc2394f314b4f2ca`; the ordered Part 3
implementation commits before this final audit update are:

| Commit | Change |
|---|---|
| `98e11af72825309bce4d7d41fd064d8082bde754` | Record SSHJ/provider compatibility and known_hosts audit. |
| `c5b57eb617389312847f5536bf7cd22399cedfef` | Label approximate PCM energy visualization accurately. |
| `be94be27e5b8a42527ab9986a0de6447954abb30` | Restore permission-bounded legacy MediaStore sidecar lookup. |
| `a92e09dd0dd0162ecb7fcf2d5b8b31f588cb2e75` | Release platform virtualizer after setup failure. |
| `92ba5e9afaf5fa2aed1fb0e4040c333a797ec4c5` | Clarify lifecycle/performance audit evidence. |
| `7c1700ae236c11eaf66815e1a4e9b77d55fd0ad0` | Fix the Media3 unstable-API lint diagnostic. |

The final audit-document commit SHA and final remote/working-tree equality are
recorded in the repository history and the accompanying completion report.


## Follow-up fixes on branch `arena/b1fc4fe7-malekplay-android`

The follow-up review at branch head `b8590d6467f3fafdf852a321b250250b2ae99114` found and corrected two player defects:
- Screenshot capture no longer rejects successful black or transparent frames based on pixel color. PixelCopy/TextureView capture success and storage success are the validity checks; regression coverage now saves black and transparent bitmap frames.
- Google spatial processing is not started when vibrance is requested, because that backend has no vibrance control. The existing `ADAPTIVE_IDLE` transition deliberately activates the internal GPU path with all requested stages, avoiding silent loss of color processing. A policy regression covers combined spatial + vibrance requests.

The follow-up also moved remaining player diagnostics, remote-output labels, GPU fallback messages, and Google bridge user-facing errors into matched English/Arabic resources.

CI evidence for the pre-follow-up head `b8590d6467f3fafdf852a321b250250b2ae99114`: Android lint, JVM unit tests, universal Debug APK, universal Release APK, Google Play AAB, and desktop companion protocol tests all completed successfully in workflow run [50520243278](https://github.com/alshwqazf70-svg/MalekPlay-Android/actions/runs/50520243278). These results do not validate this follow-up source until a new workflow run passes. Physical-device tests, real low-resolution footage quality comparisons, and thermal/performance measurements remain required.
