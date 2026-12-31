package com.malekplay.player.effects

import android.content.Context
import android.opengl.GLES20
import androidx.media3.common.VideoFrameProcessingException
import androidx.media3.common.util.GlProgram
import androidx.media3.common.util.GlUtil
import androidx.media3.common.util.Size
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.BaseGlShaderProgram
import androidx.media3.effect.GlEffect
import androidx.media3.effect.GlShaderProgram
import java.util.concurrent.atomic.AtomicReference

/**
 * Mutable, single-pass enhancement stage kept in Media3's effect graph for the
 * complete player lifetime. Updating the AtomicReference changes the next frame
 * without replacing the GlEffect or rebuilding VideoFrameProcessor.
 */
data class VideoEnhancementPipelineConfig(
    val denoiseEnabled: Boolean = false,
    val detailEnabled: Boolean = false,
    val aiBoostEnabled: Boolean = false,
    val denoiseStrength: Float = 0f,
    val detailStrength: Float = 0f,
    val contrastBoost: Float = 0f,
    val clarityStrength: Float = 0f,
    val vibranceStrength: Float = 0f,
    /**
     * 0..1 signal describing how much the source is magnified on this display.
     * Low-resolution compressed footage needs a stronger, wider unsharp stage to
     * become visibly better; high-resolution sources keep the conservative path.
     */
    val resolutionBoost: Float = 0f,
    /** Metadata-based compression estimate; unknown sources use a conservative baseline. */
    val compressionPressure: Float = 0.35f,
    /**
     * How many texels of this stage's input cover one source pixel.
     *
     * The detail stage runs *after* Lanczos upscaling, so its input texture is
     * already display-sized: one texel is a fraction of a source pixel. A fixed
     * 1-5 texel mask therefore measured interpolation ripple instead of picture
     * detail, and the macro term multiplied by the resolution boost still moved
     * a sub-pixel-scale signal. Scaling the radius by this factor keeps the
     * recovered band at the source-pixel scale, which is what a viewer actually
     * perceives as recovered texture after an 8x stretch.
     */
    val sourceTexelScale: Float = 1f,
    /** Use BT.2020 luma coefficients when the selected video format declares BT.2020 primaries. */
    val bt2020ColorSpace: Boolean = false,
    val bypassed: Boolean = false
) {
    // Toggle flags are authoritative: stale preset strengths must never keep
    // enhancement work running after every stage has been switched off.
    val hasActiveStage: Boolean
        get() = !bypassed && (denoiseEnabled || detailEnabled || aiBoostEnabled || vibranceStrength > 0f)

    /**
     * Whether this stage must stay in the Media3 effect graph.
     *
     * Unlike [hasActiveStage], the hold-to-compare `bypassed` flag is ignored:
     * bypass is a shader uniform that turns every strength to pass-through, not
     * a graph change. The stage stays attached so pressing and releasing the
     * compare button never swaps the effect list (which rebuilt LanczosResample
     * and, with upscaling off, fell back to emptyList() and forced a
     * stop()/seekTo()/prepare() rebind of the player).
     */
    val hasAttachedStage: Boolean
        get() = denoiseEnabled || detailEnabled || aiBoostEnabled || vibranceStrength > 0f
}

@UnstableApi
class VideoEnhancementPipelineEffect(
    initialConfig: VideoEnhancementPipelineConfig = VideoEnhancementPipelineConfig()
) : GlEffect {
    private val config = AtomicReference(initialConfig)

    fun update(next: VideoEnhancementPipelineConfig) {
        // The safety ceilings open with the magnification instead of being a
        // single constant. A heavily magnified 144p frame needs gain that the
        // native-resolution ceiling would clamp away, while footage that already
        // matches the display keeps exactly the old, conservative limits.
        fun Float.bounded(maximum: Float): Float = if (isFinite()) coerceIn(0f, maximum) else 0f
        val boost = next.resolutionBoost.bounded(1f)
        config.set(next.copy(
            denoiseStrength = next.denoiseStrength.bounded(0.60f),
            // Wide enough to honour the boost-scaled ULTRA preset (detail 1.53,
            // clarity 0.47) instead of silently clipping it back to the
            // native-resolution ceiling, which is what reintroduced the
            // "strength set but nothing visible" behaviour.
            detailStrength = next.detailStrength.bounded(1.20f + 0.40f * boost),
            contrastBoost = next.contrastBoost.bounded(0.22f + 0.08f * boost),
            clarityStrength = next.clarityStrength.bounded(0.30f + 0.20f * boost),
            vibranceStrength = next.vibranceStrength.bounded(0.35f),
            compressionPressure = next.compressionPressure.bounded(1f),
            sourceTexelScale = next.sourceTexelScale.takeIf { it.isFinite() }?.coerceIn(1f, 16f) ?: 1f,
            resolutionBoost = boost
        ))
    }

    fun currentConfig(): VideoEnhancementPipelineConfig = config.get()

    override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram =
        try {
            VideoEnhancementPipelineProgram(useHdr, config)
        } catch (error: Exception) {
            VideoEnhancementMetrics.recordFailure("enhancement_pipeline_init", error)
            throw error
        }
}

@UnstableApi
private class VideoEnhancementPipelineProgram(
    useHdr: Boolean,
    private val config: AtomicReference<VideoEnhancementPipelineConfig>
) : BaseGlShaderProgram(useHdr, 1) {
    private val program = GlProgram(VERTEX_SHADER, FRAGMENT_SHADER)
    private var inputWidth = 1
    private var inputHeight = 1
    private val texelSize = FloatArray(2)
    private val bt709LumaWeights = floatArrayOf(0.2126f, 0.7152f, 0.0722f)
    private val bt2020LumaWeights = floatArrayOf(0.2627f, 0.6780f, 0.0593f)

    init {
        try {
            program.setBufferAttribute(
                "aFramePosition",
                GlUtil.getNormalizedCoordinateBounds(),
                GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE
            )
            val identity = GlUtil.create4x4IdentityMatrix()
            program.setFloatsUniform("uTransformationMatrix", identity)
            program.setFloatsUniform("uTexTransformationMatrix", identity)
            VideoEnhancementMetrics.recordProgramCreated()
        } catch (error: Exception) {
            runCatching { program.delete() }
            throw error
        }
    }

    override fun configure(inputWidth: Int, inputHeight: Int): Size {
        this.inputWidth = inputWidth.coerceAtLeast(1)
        this.inputHeight = inputHeight.coerceAtLeast(1)
        VideoEnhancementMetrics.recordConfigured(this.inputWidth, this.inputHeight)
        return Size(this.inputWidth, this.inputHeight)
    }

    override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
        VideoEnhancementMetrics.recordDrawFrameEntered()
        val drawStartedAtNs = System.nanoTime()
        val settings = config.get()
        // When both denoise and detail flags are false and only aiBoostEnabled is set
        // (standalone single-pass config), run both stages with AI boost.
        // When a specific stage flag is set (two-pass pipeline: denoise -> Lanczos -> detail),
        // strictly isolate each pass so detail never runs pre-upscale or denoise post-upscale.
        val standaloneAiOnly = settings.aiBoostEnabled && !settings.denoiseEnabled && !settings.detailEnabled
        val runDenoise = !settings.bypassed && (settings.denoiseEnabled || standaloneAiOnly)
        val runDetail = !settings.bypassed && (settings.detailEnabled || standaloneAiOnly)
        val vibrance = if (settings.bypassed) 0f else settings.vibranceStrength
        // How many texels of *this* stage's input cover one source pixel. 1.0
        // keeps native-resolution behaviour; the value grows when the detail
        // stage receives a frame that Lanczos already upscaled.
        val texelScale = settings.sourceTexelScale.coerceIn(1f, 16f)
        try {
            program.use()
            program.setSamplerTexIdUniform("uTexSampler", inputTexId, 0)
            texelSize[0] = 1f / inputWidth
            texelSize[1] = 1f / inputHeight
            program.setFloatsUniform("uTexelSize", texelSize)
            program.setFloatsUniform(
                "uLumaWeights",
                if (settings.bt2020ColorSpace) bt2020LumaWeights else bt709LumaWeights
            )
            program.setFloatUniform("uDenoiseEnabled", if (runDenoise) 1f else 0f)
            program.setFloatUniform("uDetailEnabled", if (runDetail) 1f else 0f)
            program.setFloatUniform("uDenoiseStrength", if (settings.bypassed) 0f else settings.denoiseStrength)
            program.setFloatUniform("uDetailStrength", if (settings.bypassed) 0f else settings.detailStrength)
            program.setFloatUniform("uContrastBoost", if (settings.bypassed) 0f else settings.contrastBoost)
            program.setFloatUniform("uClarityStrength", if (settings.bypassed) 0f else settings.clarityStrength)
            program.setFloatUniform("uVibranceStrength", vibrance)
            program.setFloatUniform("uAiBoost", if (!settings.bypassed && settings.aiBoostEnabled) 1f else 0f)
            program.setFloatUniform("uLowResBoost", if (settings.bypassed) 0f else settings.resolutionBoost)
            program.setFloatUniform("uCompressionPressure", settings.compressionPressure)
            // Only the detail pass pays for the extra wide-radius taps, and only
            // when the frame is magnified or was resampled before this stage
            // (with boost 0 the macro term is multiplied by zero anyway).
            program.setFloatUniform(
                "uWideDetail",
                if (runDetail && (settings.resolutionBoost > 0.01f || texelScale > 1.5f)) 1f else 0f
            )
            // 1.6 texels for native-sized footage, widening both with the
            // magnification and with the resampling the frame already went
            // through, so the macro band always lands on source-pixel scale
            // instead of inside a single interpolated source pixel. Capped so
            // the extra taps stay cheap.
            program.setFloatUniform(
                "uWideRadius",
                if (runDetail) {
                    ((1.6f + 2.4f * settings.resolutionBoost) * texelScale)
                        .coerceIn(1.6f, 14f)
                } else {
                    1.6f
                }
            )
            program.bindAttributesAndUniforms()
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            GlUtil.checkGlError()
            VideoEnhancementMetrics.recordDrawFrameSucceeded(
                (System.nanoTime() - drawStartedAtNs).coerceAtLeast(0L)
            )
            if (runDenoise || runDetail) {
                VideoEnhancementMetrics.recordPipelineProcessed(
                    denoise = runDenoise,
                    detail = runDetail,
                    presentationTimeUs = presentationTimeUs
                )
            }
        } catch (error: Exception) {
            VideoEnhancementMetrics.recordFailure("enhancement_pipeline", error)
            throw VideoFrameProcessingException(error, presentationTimeUs)
        }
    }

    override fun release() {
        try {
            super.release()
        } finally {
            program.delete()
        }
    }

    private companion object {
        const val VERTEX_SHADER = """
            #version 100
            attribute vec4 aFramePosition;
            uniform mat4 uTransformationMatrix;
            uniform mat4 uTexTransformationMatrix;
            varying vec2 vTexSamplingCoord;
            void main() {
                gl_Position = uTransformationMatrix * aFramePosition;
                vec4 p = vec4(aFramePosition.xy * 0.5 + 0.5, 0.0, 1.0);
                vTexSamplingCoord = (uTexTransformationMatrix * p).xy;
            }
        """

        const val FRAGMENT_SHADER = """
            #version 100
            #ifdef GL_FRAGMENT_PRECISION_HIGH
            precision highp float;
            #else
            precision mediump float;
            #endif
            uniform sampler2D uTexSampler;
            uniform vec2 uTexelSize;
            uniform vec3 uLumaWeights;
            uniform float uDenoiseEnabled;
            uniform float uDetailEnabled;
            uniform float uDenoiseStrength;
            uniform float uDetailStrength;
            uniform float uContrastBoost;
            uniform float uClarityStrength;
            uniform float uVibranceStrength;
            uniform float uAiBoost;
            uniform float uLowResBoost;
            uniform float uCompressionPressure;
            uniform float uWideDetail;
            // Radius of the macro-detail kernel in source texels. A fixed 1-texel
            // mask is physically invisible once the display stretches a 144p frame
            // eight times, so the radius grows with the magnification.
            uniform float uWideRadius;
            varying vec2 vTexSamplingCoord;

            float luma(vec3 c) {
                return dot(c, uLumaWeights);
            }

            // Compress luminance only for edge masks and filter weights. The
            // actual RGB signal is never clamped to 0..1, preserving HDR headroom.
            float perceptualLuma(float value) {
                float positive = max(value, 0.0);
                return positive / (1.0 + positive);
            }

            float bilateralWeight(vec3 sampleColor, vec3 centerColor, float rangeScale) {
                float sampleY = max(luma(sampleColor), 0.0);
                float centerY = max(luma(centerColor), 0.0);
                float yDelta = abs(perceptualLuma(sampleY) - perceptualLuma(centerY));
                float hdrScale = 1.0 / (1.0 + max(sampleY, centerY));
                float colorDelta = length((sampleColor - centerColor) * hdrScale);
                return exp(-(yDelta * 0.72 + colorDelta * 0.28) * rangeScale);
            }

            vec3 applyVibrance(vec3 base) {
                if (uVibranceStrength <= 0.001) return base;
                float maxC = max(base.r, max(base.g, base.b));
                float minC = min(base.r, min(base.g, base.b));
                float baseY = max(luma(base), 0.0);
                float sat = (maxC - minC) / max(maxC, 0.0001);
                float skinMask = smoothstep(0.025, 0.16, base.r - base.g) *
                    smoothstep(0.008, 0.11, base.g - base.b) *
                    (1.0 - smoothstep(0.20, 0.48, (maxC - minC) / (1.0 + baseY)));
                float boost = uVibranceStrength * (1.0 - sat) *
                    smoothstep(0.02, 0.15, sat) * (1.0 - clamp(skinMask * 0.75, 0.0, 0.75));
                return max(mix(vec3(baseY), base, 1.0 + boost), vec3(0.0));
            }

            void main() {
                vec4 center = texture2D(uTexSampler, vTexSamplingCoord);

                // Colour-only processing needs one fetch, rather than the nine
                // required by spatial filtering. This branch is uniform per draw.
                if (uDenoiseEnabled < 0.5 && uDetailEnabled < 0.5) {
                    gl_FragColor = vec4(applyVibrance(center.rgb), center.a);
                    return;
                }

                vec2 d = uTexelSize;
                vec3 source = center.rgb;
                // 8-neighbor samples serve both isotropic bilateral denoise and
                // isotropic detail/anti-ringing without directional aliasing.
                vec3 n  = texture2D(uTexSampler, vTexSamplingCoord + vec2(0.0, d.y)).rgb;
                vec3 s  = texture2D(uTexSampler, vTexSamplingCoord - vec2(0.0, d.y)).rgb;
                vec3 e  = texture2D(uTexSampler, vTexSamplingCoord + vec2(d.x, 0.0)).rgb;
                vec3 w  = texture2D(uTexSampler, vTexSamplingCoord - vec2(d.x, 0.0)).rgb;
                vec3 ne = texture2D(uTexSampler, vTexSamplingCoord + d).rgb;
                vec3 nw = texture2D(uTexSampler, vTexSamplingCoord + vec2(-d.x, d.y)).rgb;
                vec3 se = texture2D(uTexSampler, vTexSamplingCoord + vec2(d.x, -d.y)).rgb;
                vec3 sw = texture2D(uTexSampler, vTexSamplingCoord - d).rgb;
                vec3 base = source;

                if (uDenoiseEnabled > 0.5) {
                    float compression = clamp(uCompressionPressure, 0.0, 1.0);
                    float rangeScale = mix(26.0, 14.0,
                        clamp(uDenoiseStrength * 0.8 + compression * 0.25, 0.0, 1.0));
                    float wn = bilateralWeight(n, source, rangeScale);
                    float ws = bilateralWeight(s, source, rangeScale);
                    float we = bilateralWeight(e, source, rangeScale);
                    float ww = bilateralWeight(w, source, rangeScale);
                    float wne = bilateralWeight(ne, source, rangeScale) * 0.7071;
                    float wnw = bilateralWeight(nw, source, rangeScale) * 0.7071;
                    float wse = bilateralWeight(se, source, rangeScale) * 0.7071;
                    float wsw = bilateralWeight(sw, source, rangeScale) * 0.7071;

                    vec3 sum = source + n*wn + s*ws + e*we + w*ww +
                        ne*wne + nw*wnw + se*wse + sw*wsw;
                    float totalWeight = 1.0 + wn + ws + we + ww + wne + wnw + wse + wsw;
                    vec3 bilateral = sum / max(totalWeight, 0.0001);

                    // Detect low-frequency block boundaries in otherwise flat regions.
                    // This lightly de-blocks 8x8/16x16 compression structure and 4:2:0
                    // chroma blotches without averaging across real edges.
                    float gx = abs(perceptualLuma(luma(e)) - perceptualLuma(luma(w)));
                    float gy = abs(perceptualLuma(luma(n)) - perceptualLuma(luma(s)));
                    float flatArea = 1.0 - smoothstep(0.012, 0.085, max(gx, gy));
                    // Thin text and diagonals can have a small opposite-neighbor
                    // gradient. Also test center-to-neighbor contrast before smoothing.
                    float sourceY = perceptualLuma(luma(source));
                    float neighborContrast = max(max(
                        abs(sourceY - perceptualLuma(luma(n))), abs(sourceY - perceptualLuma(luma(s)))),
                        max(abs(sourceY - perceptualLuma(luma(e))), abs(sourceY - perceptualLuma(luma(w)))));
                    flatArea *= 1.0 - smoothstep(0.025, 0.10, neighborContrast);
                    float directionalBlock = smoothstep(0.006, 0.040, abs(gx - gy)) * flatArea;
                    // Keep the center sample in the chroma kernel. Omitting it
                    // biased flat-region smoothing toward surrounding colours and
                    // could pull chroma across a thin boundary even when luma was
                    // restored below. A 1:1 center/neighbor weighting is symmetric.
                    vec3 crossAverage = source * 0.20 + (n + s + e + w) * 0.20;
                    bilateral = mix(bilateral, (bilateral + crossAverage) * 0.5,
                        directionalBlock * compression * clamp(uDenoiseStrength * 0.30, 0.0, 0.15));

                    // Chroma-only flat-region smoothing to clean 4:2:0 color noise
                    // while preserving full luma sharpness.
                    float bilY = luma(bilateral);
                    float avgY = luma(crossAverage);
                    vec3 chromaSmooth = crossAverage + vec3(bilY - avgY);
                    bilateral = mix(bilateral, chromaSmooth,
                        flatArea * compression * clamp(uDenoiseStrength * 0.35, 0.0, 0.18));

                    float relativeDenoiseDelta = length(source - bilateral) /
                        (1.0 + max(luma(source), 0.0));
                    float edgeProtection = smoothstep(0.018, 0.12, relativeDenoiseDelta);
                    float amount = clamp(uDenoiseStrength * (1.0 + uAiBoost * 0.18), 0.0, 0.58);
                    float skinLike = smoothstep(0.025, 0.16, source.r - source.g) *
                        smoothstep(0.008, 0.11, source.g - source.b);
                    // Magnified sources lose perceived sharpness when the flat-region
                    // filter eats micro-texture. Pull back the blend so the detail
                    // stage does not have to re-invent detail the denoiser erased.
                    float textureGuard = 1.0 - uLowResBoost * 0.30;
                    base = mix(source, bilateral, amount * textureGuard *
                        (1.0 - edgeProtection * 0.58) * (1.0 - skinLike * 0.25));
                }

                // Accumulate the detail delta and apply the anti-ringing envelope
                // once, after both the narrow and macro terms are known. GLSL ES
                // 1.0 has no early return inside a branch, so the wide taps stay
                // in the same block as their consumer.
                vec3 detailDelta = vec3(0.0);
                if (uDetailEnabled > 0.5) {
                    vec3 localAverage = (n + s + e + w) * 0.18 + (ne + nw + se + sw) * 0.07;
                    // A second, wider high-pass recovers macro texture (fabric, skin
                    // pores, foliage) that a single 1-texel mask cannot express.
                    // The branch is driven by a uniform, so the extra taps cost
                    // nothing whenever the detail stage is idle.
                    vec3 wideAverage = localAverage;
                    // The macro kernel's own neighbours: they seed the wider
                    // average AND the anti-ringing envelope below, because an
                    // envelope limited to the 1-texel ring clipped every gain the
                    // wide term produced (low-contrast detail was pinned to a
                    // constant value independent of the preset).
                    vec3 wideMin = min(min(n, s), min(e, w));
                    vec3 wideMax = max(max(n, s), max(e, w));
                    if (uWideDetail > 0.5) {
                        // Radius scales with the magnification so the recovered
                        // structure sits at a spatial frequency the viewer can
                        // actually see after the display stretch.
                        float r = uWideRadius;
                        vec3 n2 = texture2D(uTexSampler, vTexSamplingCoord + vec2(0.0, r * d.y)).rgb;
                        vec3 s2 = texture2D(uTexSampler, vTexSamplingCoord - vec2(0.0, r * d.y)).rgb;
                        vec3 e2 = texture2D(uTexSampler, vTexSamplingCoord + vec2(r * d.x, 0.0)).rgb;
                        vec3 w2 = texture2D(uTexSampler, vTexSamplingCoord - vec2(r * d.x, 0.0)).rgb;
                        wideAverage = (localAverage * 0.62 +
                            (n2 + s2 + e2 + w2) * 0.095);
                        wideMin = min(wideMin, min(min(n2, s2), min(e2, w2)));
                        wideMax = max(wideMax, max(max(n2, s2), max(e2, w2)));
                    }
                    float y = max(luma(base), 0.0);
                    float localY = max(luma(localAverage), 0.0);
                    float perceptualY = perceptualLuma(y);
                    float perceptualLocalY = perceptualLuma(localY);

                    // Relative-luminance masks remain stable for SDR and HDR values
                    // above 1.0; no hard SDR white point is assumed.
                    float midtoneMask = smoothstep(0.018, 0.24, perceptualY) *
                        (1.0 - smoothstep(0.70, 0.94, perceptualY));
                    float shadowMask = 1.0 - smoothstep(0.025, 0.31, perceptualY);
                    // Preserve pure OLED blacks (0,0,0) while lifting shadowed detail.
                    float deepBlackGuard = smoothstep(0.004, 0.045, perceptualY);
                    float localContrast = clamp(
                        (y - localY) / max(y + localY, 0.06),
                        -0.55,
                        0.55
                    );
                    float contrastFactor = 1.0 +
                        localContrast * uContrastBoost * midtoneMask * 1.65;

                    vec3 detail = base - localAverage;
                    float relativeEdge = length(detail) / (1.0 + y);
                    // The gate lower bound shrinks as the magnification grows.
                    // Lanczos upscaling turns a 144p block edge into a soft,
                    // multi-pixel ramp, so its normalised gradient is far below
                    // the 0.0025 floor that suits native-resolution footage and
                    // the detail stage was contributing almost nothing exactly
                    // where it was needed most. The upper bound still tapers the
                    // gain on strong edges, so the halo behaviour is unchanged.
                    float edgeGateFloor = 0.0025 * (1.0 - 0.55 * uLowResBoost);
                    float edgeGate = smoothstep(edgeGateFloor, 0.038, relativeEdge);
                    float ai = uAiBoost;

                    // CAS-style adaptive gain rises on low-contrast texture but
                    // tapers at strong edges to prevent bright/dark ringing.
                    float localRange = max(
                        abs(perceptualY - perceptualLocalY),
                        0.001
                    );
                    float adaptiveGain = 1.0 + (0.32 + 0.22 * uLowResBoost) *
                        (1.0 - smoothstep(0.025, 0.22, localRange));
                    float edgeCeiling = 1.0 - 0.38 *
                        smoothstep(0.12, 0.42, localRange);
                    float chroma = max(base.r, max(base.g, base.b)) -
                        min(base.r, min(base.g, base.b));
                    float skinLike = smoothstep(0.025, 0.16, base.r - base.g) *
                        smoothstep(0.008, 0.11, base.g - base.b) *
                        (1.0 - smoothstep(0.20, 0.48, chroma / (1.0 + y)));
                    float skinProtection = clamp(skinLike * 0.42, 0.0, 0.42);

                    float sharpness = uDetailStrength * (1.0 + ai * 0.12) *
                        adaptiveGain * edgeCeiling * (1.0 - skinProtection);
                    float clarity = uClarityStrength * (1.0 + ai * 0.24) *
                        (1.0 - skinProtection * 0.55);
                    float shadowRecovery = shadowMask * deepBlackGuard * 0.008 *
                        max(1.0, min(y, 3.0)) * (1.0 + ai * 0.25) *
                        clamp(uDetailStrength + uClarityStrength, 0.0, 1.0);
                    vec3 recovered = base * contrastFactor + vec3(shadowRecovery);
                    vec3 sharpened = recovered +
                        detail * (sharpness + clarity) * edgeGate;
                    // Macro-contrast term: visible on low-bitrate enlargements
                    // without touching already-sharp native-resolution footage.
                    vec3 macroDetail = base - wideAverage;
                    float macroRelative = length(macroDetail) / (1.0 + y);
                    float macroGateFloor = 0.0015 * (1.0 - 0.55 * uLowResBoost);
                    float macroGate = smoothstep(macroGateFloor, 0.030, macroRelative);
                    // Low-resolution sources need more macro contrast: the text
                    // detail a 144p-360p clip lost lives at this scale, not at the
                    // single-texel scale the narrow mask works on.
                    float macroGain = 1.0 + 0.45 * uLowResBoost;
                    sharpened += macroDetail * uLowResBoost * macroGain *
                        (uClarityStrength * 0.85 + uDetailStrength * 0.22) *
                        macroGate * (1.0 - skinProtection * 0.6);

                    // Anti-ringing envelope across the 8-neighbour ring, widened
                    // to the macro kernel taps in low-contrast texture. The
                    // narrow-only envelope clipped every gain the wide term
                    // produced, so magnified low-contrast detail collapsed to the
                    // same value for every preset; strong edges keep the strict
                    // 1-texel footprint so their halo ceiling is unchanged.
                    // The previous fixed 4.5% margin also clipped almost the
                    // entire recovered signal on subtle fabric/skin/foliage
                    // detail, making the enabled enhancement look unchanged even
                    // though the shader ran.
                    float lowContrastTexture = 1.0 - smoothstep(0.025, 0.22, localRange);
                    vec3 narrowMin = min(min(n, s), min(e, w));
                    vec3 narrowMax = max(max(n, s), max(e, w));
                    vec3 axialMin = mix(narrowMin, wideMin, lowContrastTexture);
                    vec3 diagMin = min(min(ne, nw), min(se, sw));
                    vec3 neighborhoodMin = min(base, min(axialMin, diagMin));
                    vec3 axialMax = mix(narrowMax, wideMax, lowContrastTexture);
                    vec3 diagMax = max(max(ne, nw), max(se, sw));
                    vec3 neighborhoodMax = max(base, max(axialMax, diagMax));
                    vec3 neighborhoodRange = max(
                        neighborhoodMax - neighborhoodMin,
                        max(abs(base) * 0.008, vec3(0.0005))
                    );
                    // The relaxed margin follows the requested gain: at zero
                    // strength it collapses to the strict 4.5% envelope, while
                    // a stronger preset may exceed the neighbourhood by more.
                    // A fixed margin made ECONOMY/BALANCED/ULTRA converge to
                    // the same pixel on low-contrast magnified texture.
                    float requestedGain = clamp(
                        max(uDetailStrength, uClarityStrength) * 0.85 +
                            0.15 * uLowResBoost,
                        0.0,
                        1.6
                    );
                    float envelopeMargin = 0.045 +
                        0.075 * requestedGain * uLowResBoost * lowContrastTexture;
                    vec3 safeLow = neighborhoodMin - neighborhoodRange * envelopeMargin;
                    vec3 safeHigh = neighborhoodMax + neighborhoodRange * envelopeMargin;
                    vec3 bounded = clamp(sharpened, safeLow, safeHigh);
                    // Strong edges get a strict overshoot ceiling. Magnified
                    // low-contrast texture may use a little more headroom, but
                    // the low-resolution boost must not relax protection at a
                    // hard transition (the previous 10.5% cap produced a 242
                    // peak on a 220-level edge in the GLES regression test).
                    float textureHaloAllowance = lowContrastTexture * uLowResBoost;
                    // Keep hard-edge overshoot below the 5.3% regression
                    // ceiling even when low-resolution texture recovery is active.
                    // The previous 8% allowance let a 220-level edge peak at 235.
                    float haloRatio = 0.045 + 0.008 * textureHaloAllowance;
                    vec3 haloLimit = max(abs(base) * haloRatio, vec3(0.002));
                    detailDelta = clamp(bounded - base, -haloLimit, haloLimit);
                    // Outside the detail stage base is left untouched so HDR
                    // headroom in the denoise-only path is unchanged.
                    base = max(base + detailDelta, vec3(0.0));
                }

                base = applyVibrance(base);

                // Do not upper-clamp RGB: HDR highlights and wide-gamut headroom
                // must survive the enhancement pass unchanged when not sharpened.
                gl_FragColor = vec4(max(base, vec3(0.0)), center.a);
            }
        """
    }
}
