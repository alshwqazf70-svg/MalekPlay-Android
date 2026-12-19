# Adaptive video enhancement — Part 2

This supplements the older `VIDEO_ENHANCEMENT_2_1.md`; its historical panel-size,
strength and always-attached-stage descriptions are not the current policy.

## Current behavior

- There is no 1088p source eligibility ceiling. Resolution demand decreases
  continuously from low-resolution footage through 1080p/1088p, 1440p and 4K+.
  Explicitly requested color processing remains available without spatial passes.
- Source demand, presentation magnification, metadata-based compression estimates,
  user choices and GPU/thermal budgets are independent inputs. Bitrate is a proxy,
  not a measurement of decoded noise. Missing metadata uses conservative defaults.
- Published Media3 `VideoSize` describes visible cropped geometry; coded format
  dimensions are only a fallback. There is no guessed 1088-to-1080 crop.
- Visible output geometry wins over decoder surfaces, including Google's redirected
  input. Layout/surface changes are deduplicated; recreation releases observers.
- Media3's separable radius-3 Lanczos retains uniform, aspect-preserving fitting and
  bounded intermediate textures. Inactive spatial passes are omitted entirely.
- Denoise protects thin edges and skin, and responds to estimated compression.
  Vibrance-only branches before neighborhood sampling. HDR values are not clamped
  to SDR, and alpha is retained.
- Google upscale/denoise flags come from the shared adaptive policy and independent
  user choices. Binary Google options cannot represent tiny filter strengths or
  vibrance. Internal fallback preserves requested stages, and Google/internal
  spatial pipelines do not run together. Existing local, clear, non-DRM surface
  routing restrictions remain in place.
- Compose's SurfaceView synchronization workaround is enabled only on Android 14
  and disabled during Google routing. Player, resize, transform and subtitle updates
  skip unchanged assignments. Replacement views receive fresh styling.

## Automated coverage

`VideoEnhancementRegressionMatrixTest` covers 128p–8K source classes, embedded
through 8K displays, portrait/landscape equivalence, effective texture budgets,
SDK 23–35 policy decisions, all presets, independent Google choices, malformed
metadata, visible/coded dimensions, thermal states, RAM limits and dropped-frame
caps. Related player tests cover observer lifecycle, replacement PlayerViews,
subtitle styling, Android 14 synchronization and finite shader uniforms.

Targeted validation after each improvement uses `:app:testDebugUnitTest --tests
'com.malekplay.player.*'`. Full unit and resource-audit checks are also required
before handoff. Resource-backed Robolectric tests run at SDK 28 by default because
Robolectric 4.14.1 cannot use the app's target SDK 36; explicit SDK annotations still
take precedence. App minimum/target SDK and release versions are unchanged.

### Software GLES evidence (2026-12-19)

An isolated Mesa llvmpipe EGL/GLES runtime compiled and linked the before/after
production shader sources and rendered deterministic synthetic frames. Checks
passed with exit 0:

| Check | Observed result |
| --- | --- |
| HDR/alpha passthrough | Values above 1 and alpha preserved; maximum channel error 0.001953 on RGB values in 0–4 (sampler precision) |
| Vibrance-only equivalence | Before/after maximum channel error 0 |
| Flat-region noise | Standard deviation 0.025335 → 0.021217 |
| Thin text edges | Maximum channel change 0.000315 |

Vertex/fragment GLSL ES compilation, including the legacy mediump fragment
variant, passed separately. The software harness and logs are retained in
`/tmp/opencode/check-enhancement-shaders.py` and
`/tmp/opencode/part2-shader-render.log` in the validation workspace.

These are software-renderer checks, **not mobile GPU performance or visual-quality
measurements**. Timings from llvmpipe must not be treated as phone speedups.

## Device-only checks still required

- Run the existing GLES/pixel/MediaCodec instrumentation tests on real devices.
- Check Android 14 surface synchronization during rotation, fullscreen, PiP,
  split-screen, output recreation and navigation; verify Android 15 without the workaround.
- Exercise supported/unsupported Google service/module paths, model installation,
  native output restoration, remote playback rejection and thermal transitions.
- Inspect real compressed footage, skin, subtitles/thin text, HDR highlights and
  halos; measure frame times, dropped frames, memory and sustained thermal behavior.

No physical device was available for this work. Part 3 is not included.
