package com.malekplay.player.effects

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES20
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.BaseGlShaderProgram
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.nio.ByteBuffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Real-driver pixel tests for the production GLSL stage.
 *
 * The first pass verifies that a disabled stage is an identity transform,
 * including all four image quadrants. The second verifies that enabling detail
 * changes pixel values. This is intentionally an EGL/GLES instrumentation test,
 * not a JVM test or a counter-only assertion.
 */
@RunWith(AndroidJUnit4::class)
@OptIn(UnstableApi::class)
class VideoEnhancementPipelinePixelInstrumentedTest {
    private val context: Context
        get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun passthroughPreservesTextureOrientationAndDetailStageChangesPixels() {
        val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        assertTrue("No EGL display available", display != EGL14.EGL_NO_DISPLAY)
        val versions = IntArray(2)
        assertTrue(EGL14.eglInitialize(display, versions, 0, versions, 1))
        assertTrue("Could not bind OpenGL ES API", EGL14.eglBindAPI(EGL14.EGL_OPENGL_ES_API))

        var surface: EGLSurface = EGL14.EGL_NO_SURFACE
        var eglContext = EGL14.EGL_NO_CONTEXT
        var inputTexture = 0
        var outputTexture = 0
        var framebuffer = 0
        var passthrough: BaseGlShaderProgram? = null
        try {
            val config = chooseConfig(display)
            surface = EGL14.eglCreatePbufferSurface(
                display, config,
                intArrayOf(EGL14.EGL_WIDTH, SIZE, EGL14.EGL_HEIGHT, SIZE, EGL14.EGL_NONE), 0
            )
            assertTrue("Could not create pbuffer", surface != EGL14.EGL_NO_SURFACE)
            eglContext = EGL14.eglCreateContext(
                display, config, EGL14.EGL_NO_CONTEXT,
                intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0
            )
            assertTrue("Could not create GLES2 context", eglContext != EGL14.EGL_NO_CONTEXT)
            assertTrue(EGL14.eglMakeCurrent(display, surface, surface, eglContext))

            val source = quadrantPattern()
            inputTexture = createTexture(source)
            outputTexture = createEmptyTexture()
            framebuffer = createFramebuffer(outputTexture)
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, framebuffer)
            GLES20.glViewport(0, 0, SIZE, SIZE)

            val mutableEffect = VideoEnhancementPipelineEffect()
            passthrough = mutableEffect
                .toGlShaderProgram(context, /* useHdr = */ false) as BaseGlShaderProgram
            listOf(8 to 8, 16 to 9, 9 to 16, 640 to 360, 1920 to 1080).forEach { (width, height) ->
                val configured = passthrough.configure(width, height)
                assertEquals(width, configured.width)
                assertEquals(height, configured.height)
            }
            // Restore the dimensions of the actual test texture before drawing.
            passthrough.configure(SIZE, SIZE)
            passthrough.drawFrame(inputTexture, 1L)
            GLES20.glFinish()
            val identityOutput = readPixels()
            assertTrue(
                "Disabled shader changed pixel data or flipped/rotated the texture",
                maxChannelDelta(source, identityOutput) <= 1
            )

            // Change the AtomicReference after program creation. The very same
            // GL program must begin changing output pixels without graph rebuild.
            mutableEffect.update(
                VideoEnhancementPipelineConfig(
                    detailEnabled = true,
                    detailStrength = 1.20f,
                    contrastBoost = 0.22f,
                    clarityStrength = 0.30f
                )
            )
            passthrough.drawFrame(inputTexture, 2L)
            GLES20.glFinish()
            val enhancedOutput = readPixels()
            assertTrue(
                "Runtime-enabled detail stage produced byte-identical pixels",
                maxChannelDelta(source, enhancedOutput) >= MIN_VISIBLE_CHANNEL_DELTA
            )

            // Turning the stages off on the same program must restore exact
            // pass-through output; stale preset strengths may not keep filtering.
            mutableEffect.update(VideoEnhancementPipelineConfig())
            passthrough.drawFrame(inputTexture, 3L)
            GLES20.glFinish()
            val disabledAgainOutput = readPixels()
            assertTrue(
                "Runtime disable did not restore identity output",
                maxChannelDelta(source, disabledAgainOutput) <= 1
            )

            // Exercise real texture allocation and rendering after input-size
            // changes, not just configure() return values. Portrait and
            // landscape transitions must preserve all four image quadrants.
            listOf(16 to 9, 9 to 16, 64 to 36).forEachIndexed { index, (width, height) ->
                val resizedSource = quadrantPattern(width, height)
                val resizedInput = createTexture(resizedSource, width, height)
                val resizedOutput = createEmptyTexture(width, height)
                val resizedFramebuffer = createFramebuffer(resizedOutput)
                try {
                    GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, resizedFramebuffer)
                    GLES20.glViewport(0, 0, width, height)
                    val outputSize = passthrough.configure(width, height)
                    assertEquals(width, outputSize.width)
                    assertEquals(height, outputSize.height)
                    passthrough.drawFrame(resizedInput, 4L + index)
                    GLES20.glFinish()
                    assertTrue(
                        "Resized $width x $height frame changed orientation or pixel values",
                        maxChannelDelta(resizedSource, readPixels(width, height)) <= 1
                    )
                } finally {
                    GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
                    GLES20.glDeleteFramebuffers(1, intArrayOf(resizedFramebuffer), 0)
                    GLES20.glDeleteTextures(1, intArrayOf(resizedInput), 0)
                    GLES20.glDeleteTextures(1, intArrayOf(resizedOutput), 0)
                }
            }

            // Quantitative image-quality checks on synthetic source frames. These
            // run the exact production shader on the device GLES driver and compare
            // input/output pixels, rather than trusting draw counters.
            val noiseSource = grayscaleNoisePattern(SIZE, SIZE, seed = 1337)
            mutableEffect.update(
                VideoEnhancementPipelineConfig(
                    denoiseEnabled = true,
                    denoiseStrength = 0.44f
                )
            )
            val denoised = renderPixels(
                passthrough, framebuffer, noiseSource, SIZE, SIZE, 20L
            )
            val inputNoise = lumaStdDev(noiseSource, SIZE, SIZE, border = 2)
            val outputNoise = lumaStdDev(denoised, SIZE, SIZE, border = 2)
            assertTrue(
                "Denoise did not measurably reduce flat-field noise: input=$inputNoise output=$outputNoise",
                outputNoise < inputNoise * 0.92
            )

            val textureSource = checkerboardPattern(SIZE, SIZE, low = 116, high = 140)
            mutableEffect.update(
                VideoEnhancementPipelineConfig(
                    detailEnabled = true,
                    detailStrength = 1.12f,
                    contrastBoost = 0.19f,
                    clarityStrength = 0.27f
                )
            )
            val detailed = renderPixels(
                passthrough, framebuffer, textureSource, SIZE, SIZE, 21L
            )
            val sourceTextureContrast = neighborContrast(textureSource, SIZE, SIZE, border = 2)
            val outputTextureContrast = neighborContrast(detailed, SIZE, SIZE, border = 2)
            assertTrue(
                "Detail stage did not increase fine-texture contrast: input=$sourceTextureContrast output=$outputTextureContrast",
                outputTextureContrast > sourceTextureContrast * 1.05
            )

            // A magnified low-resolution source is the case users report as
            // "the toggle does nothing". With the same preset detail strength,
            // the resolution boost must add a clearly measurable amount of
            // mid-frequency contrast beyond the plain 1-texel mask.
            val gradualTexture = gradedTexturePattern(SIZE, SIZE, low = 96, high = 150)
            mutableEffect.update(
                VideoEnhancementPipelineConfig(
                    detailEnabled = true,
                    detailStrength = VideoEnhancementProfile.BALANCED.detailStrength,
                    contrastBoost = VideoEnhancementProfile.BALANCED.contrastBoost,
                    clarityStrength = VideoEnhancementProfile.BALANCED.clarityStrength,
                    resolutionBoost = 0f,
                    // Production's post-Lanczos detail stage sees a larger texture:
                    // a 144p frame on a phone display is commonly magnified ~4x.
                    // Keep that real source-pixel footprint in this regression test.
                    sourceTexelScale = 4.2f
                )
            )
            val unboosted = renderPixels(
                passthrough, framebuffer, gradualTexture, SIZE, SIZE, 24L
            )
            mutableEffect.update(
                VideoEnhancementPipelineConfig(
                    detailEnabled = true,
                    detailStrength = VideoEnhancementProfile.BALANCED.detailStrength,
                    contrastBoost = VideoEnhancementProfile.BALANCED.contrastBoost,
                    clarityStrength = VideoEnhancementProfile.BALANCED.clarityStrength,
                    resolutionBoost = 1f,
                    sourceTexelScale = 4.2f
                )
            )
            val boosted = renderPixels(
                passthrough, framebuffer, gradualTexture, SIZE, SIZE, 25L
            )
            // Persist a real production-shader comparison image from the emulator.
            // The CI workflow pulls this app-scoped file and publishes it as an artifact.
            saveComparisonPng(gradualTexture, boosted, "balanced-low-resolution")
            val unboostedContrast = neighborContrast(unboosted, SIZE, SIZE, border = 2)
            val boostedContrast = neighborContrast(boosted, SIZE, SIZE, border = 2)
            assertTrue(
                "Resolution boost did not add visible mid-frequency contrast: " +
                    "unboosted=$unboostedContrast boosted=$boostedContrast",
                boostedContrast > unboostedContrast * 1.08
            )
            assertTrue(
                "Resolution boost increased contrast but did not change pixels",
                maxChannelDelta(unboosted, boosted) >= MIN_VISIBLE_CHANNEL_DELTA
            )
            // Even at full boost the stage must stay inside the anti-ringing
            // envelope: no clipped highlights on a mid-grey ramp.
            val boostedMax = maxRgb(boosted)
            assertTrue("Boost introduced a clipped highlight: max=$boostedMax", boostedMax <= 250)

            // A hard edge is a worst-case ringing probe. The output may sharpen
            // the transition, but must not develop a large bright overshoot.
            val edgeSource = verticalEdgePattern(SIZE, SIZE, left = 0, right = 220)
            val edgeOutput = renderPixels(
                passthrough, framebuffer, edgeSource, SIZE, SIZE, 22L
            )
            val edgeMax = maxRgb(edgeOutput)
            val edgeMin = minRgb(edgeOutput)
            assertTrue("Sharpening introduced a bright edge halo: max=$edgeMax", edgeMax <= 232)
            assertTrue("Sharpening introduced invalid negative/clipped output", edgeMin >= 0)

            // A flat coloured patch must not acquire a visible RGB tint.
            val colorSource = solidColorPattern(SIZE, SIZE, 96, 132, 176)
            val colorOutput = renderPixels(
                passthrough, framebuffer, colorSource, SIZE, SIZE, 23L
            )
            val channelDeltas = meanChannelDeltas(colorSource, colorOutput)
            assertTrue(
                "Enhancement shifted neutral colour channels: deltas=$channelDeltas",
                channelDeltas.all { it <= 2.0 }
            )

            assertEquals("Unexpected GL error after pixel readback", GLES20.GL_NO_ERROR, GLES20.glGetError())
        } finally {
            runCatching { passthrough?.release() }
            if (eglContext != EGL14.EGL_NO_CONTEXT) {
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
                if (framebuffer != 0) GLES20.glDeleteFramebuffers(1, intArrayOf(framebuffer), 0)
                if (inputTexture != 0) GLES20.glDeleteTextures(1, intArrayOf(inputTexture), 0)
                if (outputTexture != 0) GLES20.glDeleteTextures(1, intArrayOf(outputTexture), 0)
                EGL14.eglMakeCurrent(
                    display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT
                )
                EGL14.eglDestroyContext(display, eglContext)
            }
            if (surface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, surface)
            EGL14.eglTerminate(display)
        }
    }

    private fun renderPixels(
        program: BaseGlShaderProgram,
        framebuffer: Int,
        source: ByteArray,
        width: Int,
        height: Int,
        timestampUs: Long
    ): ByteArray {
        val input = createTexture(source, width, height)
        try {
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, framebuffer)
            GLES20.glViewport(0, 0, width, height)
            val configured = program.configure(width, height)
            assertEquals(width, configured.width)
            assertEquals(height, configured.height)
            program.drawFrame(input, timestampUs)
            GLES20.glFinish()
            return readPixels(width, height)
        } finally {
            GLES20.glDeleteTextures(1, intArrayOf(input), 0)
        }
    }

    private fun saveComparisonPng(source: ByteArray, enhanced: ByteArray, name: String) {
        val sourceBitmap = rgbaBitmap(source, SIZE, SIZE)
        val enhancedBitmap = rgbaBitmap(enhanced, SIZE, SIZE)
        val output = Bitmap.createBitmap(SIZE * 2, SIZE + 28, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(output)
        canvas.drawColor(Color.rgb(18, 18, 24))
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 12f
            textAlign = Paint.Align.CENTER
        }
        canvas.drawText("ORIGINAL", SIZE / 2f, 19f, paint)
        canvas.drawText("ENHANCED", SIZE * 1.5f, 19f, paint)
        canvas.drawBitmap(sourceBitmap, 0f, 28f, null)
        canvas.drawBitmap(enhancedBitmap, SIZE.toFloat(), 28f, null)
        // Publish the evidence through MediaStore instead of either APK's
        // private data directory. The emulator runner may tear down or omit the
        // instrumentation package data directory between test and artifact steps.
        check(Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            "MediaStore Downloads evidence export requires Android 10 or newer"
        }
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "$name.png")
            put(MediaStore.MediaColumns.MIME_TYPE, "image/png")
            put(
                MediaStore.MediaColumns.RELATIVE_PATH,
                Environment.DIRECTORY_DOWNLOADS + "/MalekPlayer-evidence"
            )
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = requireNotNull(
            resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
        ) { "Could not create comparison image in MediaStore Downloads" }
        try {
            resolver.openOutputStream(uri, "w").use { stream ->
                requireNotNull(stream) { "Could not open comparison image output stream" }
                check(output.compress(Bitmap.CompressFormat.PNG, 100, stream)) {
                    "Could not encode comparison PNG"
                }
                stream.flush()
            }
            val published = ContentValues().apply {
                put(MediaStore.MediaColumns.IS_PENDING, 0)
            }
            check(resolver.update(uri, published, null, null) == 1) {
                "Could not publish comparison PNG in MediaStore"
            }
        } catch (failure: Throwable) {
            resolver.delete(uri, null, null)
            throw failure
        }
        sourceBitmap.recycle()
        enhancedBitmap.recycle()
        output.recycle()
    }

    private fun rgbaBitmap(bytes: ByteArray, width: Int, height: Int): Bitmap {
        val argb = IntArray(width * height)
        for (index in argb.indices) {
            val offset = index * 4
            val red = bytes[offset].toInt() and 0xff
            val green = bytes[offset + 1].toInt() and 0xff
            val blue = bytes[offset + 2].toInt() and 0xff
            val alpha = bytes[offset + 3].toInt() and 0xff
            argb[index] = Color.argb(alpha, red, green, blue)
        }
        return Bitmap.createBitmap(argb, width, height, Bitmap.Config.ARGB_8888)
    }

    private fun gradedTexturePattern(
        width: Int,
        height: Int,
        low: Int,
        high: Int
    ): ByteArray {
        val pixels = ByteArray(width * height * 4)
        for (y in 0 until height) for (x in 0 until width) {
            // A smooth diagonal ramp (low-frequency) modulated by fine noise-free
            // texture so both the narrow and the wide high-pass contribute.
            val ramp = low + ((high - low) * (x + y) / (width + height))
            val texture = if ((x / 3 + y / 3) % 2 == 0) 6 else -6
            val value = (ramp + texture).coerceIn(0, 255)
            val offset = (y * width + x) * 4
            pixels[offset] = value.toByte()
            pixels[offset + 1] = value.toByte()
            pixels[offset + 2] = value.toByte()
            pixels[offset + 3] = 0xff.toByte()
        }
        return pixels
    }

    private fun grayscaleNoisePattern(width: Int, height: Int, seed: Int): ByteArray {
        val random = kotlin.random.Random(seed)
        val pixels = ByteArray(width * height * 4)
        for (index in 0 until width * height) {
            val value = (128 + random.nextInt(-20, 21)).coerceIn(0, 255)
            val offset = index * 4
            pixels[offset] = value.toByte()
            pixels[offset + 1] = value.toByte()
            pixels[offset + 2] = value.toByte()
            pixels[offset + 3] = 0xff.toByte()
        }
        return pixels
    }

    private fun checkerboardPattern(
        width: Int,
        height: Int,
        low: Int,
        high: Int
    ): ByteArray {
        val pixels = ByteArray(width * height * 4)
        for (y in 0 until height) for (x in 0 until width) {
            val value = if ((x + y) % 2 == 0) low else high
            val offset = (y * width + x) * 4
            pixels[offset] = value.toByte()
            pixels[offset + 1] = value.toByte()
            pixels[offset + 2] = value.toByte()
            pixels[offset + 3] = 0xff.toByte()
        }
        return pixels
    }

    private fun verticalEdgePattern(
        width: Int,
        height: Int,
        left: Int,
        right: Int
    ): ByteArray {
        val pixels = ByteArray(width * height * 4)
        for (y in 0 until height) for (x in 0 until width) {
            val value = if (x < width / 2) left else right
            val offset = (y * width + x) * 4
            pixels[offset] = value.toByte()
            pixels[offset + 1] = value.toByte()
            pixels[offset + 2] = value.toByte()
            pixels[offset + 3] = 0xff.toByte()
        }
        return pixels
    }

    private fun solidColorPattern(
        width: Int,
        height: Int,
        red: Int,
        green: Int,
        blue: Int
    ): ByteArray {
        val pixels = ByteArray(width * height * 4)
        for (index in 0 until width * height) {
            val offset = index * 4
            pixels[offset] = red.toByte()
            pixels[offset + 1] = green.toByte()
            pixels[offset + 2] = blue.toByte()
            pixels[offset + 3] = 0xff.toByte()
        }
        return pixels
    }

    private fun lumaStdDev(
        pixels: ByteArray,
        width: Int,
        height: Int,
        border: Int
    ): Double {
        val values = ArrayList<Double>()
        for (y in border until height - border) for (x in border until width - border) {
            val offset = (y * width + x) * 4
            values += 0.2126 * (pixels[offset].toInt() and 0xff) +
                0.7152 * (pixels[offset + 1].toInt() and 0xff) +
                0.0722 * (pixels[offset + 2].toInt() and 0xff)
        }
        val mean = values.average()
        return kotlin.math.sqrt(values.sumOf { (it - mean) * (it - mean) } / values.size)
    }

    private fun neighborContrast(
        pixels: ByteArray,
        width: Int,
        height: Int,
        border: Int
    ): Double {
        var total = 0.0
        var count = 0
        for (y in border until height - border) for (x in border until width - border - 1) {
            val first = (y * width + x) * 4
            val second = first + 4
            val firstLuma = 0.2126 * (pixels[first].toInt() and 0xff) +
                0.7152 * (pixels[first + 1].toInt() and 0xff) +
                0.0722 * (pixels[first + 2].toInt() and 0xff)
            val secondLuma = 0.2126 * (pixels[second].toInt() and 0xff) +
                0.7152 * (pixels[second + 1].toInt() and 0xff) +
                0.0722 * (pixels[second + 2].toInt() and 0xff)
            total += kotlin.math.abs(firstLuma - secondLuma)
            count++
        }
        return total / count
    }

    private fun maxRgb(pixels: ByteArray): Int {
        var maximum = 0
        for (index in pixels.indices step 4) {
            maximum = maxOf(
                maximum,
                pixels[index].toInt() and 0xff,
                pixels[index + 1].toInt() and 0xff,
                pixels[index + 2].toInt() and 0xff
            )
        }
        return maximum
    }

    private fun minRgb(pixels: ByteArray): Int {
        var minimum = 255
        for (index in pixels.indices step 4) {
            minimum = minOf(
                minimum,
                pixels[index].toInt() and 0xff,
                pixels[index + 1].toInt() and 0xff,
                pixels[index + 2].toInt() and 0xff
            )
        }
        return minimum
    }

    private fun meanChannelDeltas(first: ByteArray, second: ByteArray): List<Double> {
        val sums = DoubleArray(3)
        var pixels = 0
        for (index in first.indices step 4) {
            for (channel in 0..2) {
                sums[channel] += kotlin.math.abs(
                    (first[index + channel].toInt() and 0xff) -
                        (second[index + channel].toInt() and 0xff)
                )
            }
            pixels++
        }
        return sums.map { it / pixels }
    }

    private fun chooseConfig(display: EGLDisplay): EGLConfig {
        val attributes = intArrayOf(
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT, EGL14.EGL_NONE
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val count = IntArray(1)
        assertTrue(EGL14.eglChooseConfig(display, attributes, 0, configs, 0, 1, count, 0))
        assertTrue("No GLES2 pbuffer config", count[0] > 0)
        return requireNotNull(configs[0])
    }

    private fun quadrantPattern(width: Int = SIZE, height: Int = SIZE): ByteArray {
        val pixels = ByteArray(width * height * 4)
        for (y in 0 until height) {
            for (x in 0 until width) {
                val color = when {
                    x < width / 2 && y < height / 2 -> intArrayOf(230, 35, 25, 255)
                    x >= width / 2 && y < height / 2 -> intArrayOf(20, 210, 45, 255)
                    x < width / 2 -> intArrayOf(30, 55, 225, 255)
                    else -> intArrayOf(225, 210, 35, 255)
                }
                val offset = (y * width + x) * 4
                for (channel in 0..3) pixels[offset + channel] = color[channel].toByte()
            }
        }
        return pixels
    }

    private fun createTexture(pixels: ByteArray, width: Int = SIZE, height: Int = SIZE): Int {
        val texture = IntArray(1)
        GLES20.glGenTextures(1, texture, 0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texture[0])
        setTextureParameters()
        val pixelBuffer = ByteBuffer.allocateDirect(pixels.size)
        pixelBuffer.put(pixels).position(0)
        GLES20.glTexImage2D(
            GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, width, height, 0,
            GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, pixelBuffer
        )
        return texture[0]
    }

    private fun createEmptyTexture(width: Int = SIZE, height: Int = SIZE): Int {
        val texture = IntArray(1)
        GLES20.glGenTextures(1, texture, 0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texture[0])
        setTextureParameters()
        GLES20.glTexImage2D(
            GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, width, height, 0,
            GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null
        )
        return texture[0]
    }

    private fun setTextureParameters() {
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_NEAREST)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_NEAREST)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
    }

    private fun createFramebuffer(texture: Int): Int {
        val framebuffer = IntArray(1)
        GLES20.glGenFramebuffers(1, framebuffer, 0)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, framebuffer[0])
        GLES20.glFramebufferTexture2D(
            GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0,
            GLES20.GL_TEXTURE_2D, texture, 0
        )
        assertEquals(
            "Offscreen framebuffer is incomplete",
            GLES20.GL_FRAMEBUFFER_COMPLETE,
            GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER)
        )
        return framebuffer[0]
    }

    private fun readPixels(width: Int = SIZE, height: Int = SIZE): ByteArray {
        val buffer = ByteBuffer.allocateDirect(width * height * 4)
        GLES20.glReadPixels(
            0, 0, width, height, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, buffer
        )
        val pixels = ByteArray(width * height * 4)
        buffer.position(0)
        buffer.get(pixels)
        return pixels
    }

    private fun maxChannelDelta(first: ByteArray, second: ByteArray): Int =
        first.indices.maxOf { index ->
            kotlin.math.abs((first[index].toInt() and 0xff) - (second[index].toInt() and 0xff))
        }

    private companion object {
        const val SIZE = 64
        const val MIN_VISIBLE_CHANNEL_DELTA = 2
    }
}
