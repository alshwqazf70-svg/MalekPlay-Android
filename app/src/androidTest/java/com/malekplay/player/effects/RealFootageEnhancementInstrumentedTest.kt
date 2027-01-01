package com.malekplay.player.effects

import android.content.ContentValues
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES20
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
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Runs the production enhancement shader on the five real, same-timestamp
 * Wikimedia footage frames staged by the CI workflow. The source PNGs remain
 * at their original resolutions on disk; each is enlarged to a common working
 * canvas before the production detail stage, matching the post-upscale stage
 * position in the Media3 graph.
 */
@RunWith(AndroidJUnit4::class)
@OptIn(UnstableApi::class)
class RealFootageEnhancementInstrumentedTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val labels = listOf("144p", "240p", "360p", "480p", "1080p-reference")
    private val width = 512
    private val height = 288

    @Test
    fun realFootageFramesProduceProductionShaderBeforeAfterEvidence() {
        val framesDir = File(context.filesDir, "real-footage/frames")
        val fixturesPresent = framesDir.isDirectory && labels.all { File(framesDir, "$it.png").isFile }
        val requiredByDedicatedWorkflow =
            InstrumentationRegistry.getArguments().getString("requireRealFootage") == "true"
        if (requiredByDedicatedWorkflow) {
            assertTrue("Dedicated workflow did not stage all five fixtures in app-private storage: ${framesDir.absolutePath}",
                fixturesPresent)
        } else {
            assumeTrue("Dedicated real-footage workflow stages fixtures; skipping general instrumentation: ${framesDir.absolutePath}",
                fixturesPresent)
        }

        val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        assertTrue("No EGL display available", display != EGL14.EGL_NO_DISPLAY)
        val versions = IntArray(2)
        assertTrue(EGL14.eglInitialize(display, versions, 0, versions, 1))
        assertTrue(EGL14.eglBindAPI(EGL14.EGL_OPENGL_ES_API))
        var surface: EGLSurface = EGL14.EGL_NO_SURFACE
        var eglContext = EGL14.EGL_NO_CONTEXT
        var program: BaseGlShaderProgram? = null
        val sheets = Bitmap.createBitmap(width * 2, (height + 36) * labels.size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(sheets)
        canvas.drawColor(Color.rgb(16, 16, 22))
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 18f
        }
        val metrics = StringBuilder()
        try {
            val config = chooseConfig(display)
            surface = EGL14.eglCreatePbufferSurface(
                display, config,
                intArrayOf(EGL14.EGL_WIDTH, width, EGL14.EGL_HEIGHT, height, EGL14.EGL_NONE), 0
            )
            assertTrue("Could not create GLES pbuffer", surface != EGL14.EGL_NO_SURFACE)
            eglContext = EGL14.eglCreateContext(
                display, config, EGL14.EGL_NO_CONTEXT,
                intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0
            )
            assertTrue("Could not create GLES2 context", eglContext != EGL14.EGL_NO_CONTEXT)
            assertTrue(EGL14.eglMakeCurrent(display, surface, surface, eglContext))

            val outputTexture = createTexture(width, height)
            val framebuffer = IntArray(1)
            GLES20.glGenFramebuffers(1, framebuffer, 0)
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, framebuffer[0])
            GLES20.glFramebufferTexture2D(
                GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0,
                GLES20.GL_TEXTURE_2D, outputTexture, 0
            )
            assertEquals("Incomplete real-footage framebuffer", GLES20.GL_FRAMEBUFFER_COMPLETE,
                GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER))
            GLES20.glViewport(0, 0, width, height)

            val effect = VideoEnhancementPipelineEffect()
            program = effect.toGlShaderProgram(context, false) as BaseGlShaderProgram
            program.configure(width, height)

            labels.forEachIndexed { index, label ->
                val file = File(framesDir, "$label.png")
                val decoded = requireNotNull(BitmapFactory.decodeFile(file.absolutePath)) {
                    "Could not decode $label real-footage PNG"
                }
                val sourceHeight = decoded.height
                val working = Bitmap.createScaledBitmap(decoded, width, height, true)
                decoded.recycle()
                val input = bitmapToRgba(working)
                val inputTexture = createTexture(width, height, input)
                try {
                    effect.update(VideoEnhancementPipelineConfig())
                    GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, framebuffer[0])
                    program.drawFrame(inputTexture, index * 1_000_000L + 1L)
                    GLES20.glFinish()
                    val passThrough = readPixels()

                    effect.update(
                        VideoEnhancementPipelineConfig(
                            detailEnabled = true,
                            detailStrength = VideoEnhancementProfile.BALANCED.detailStrength,
                            contrastBoost = VideoEnhancementProfile.BALANCED.contrastBoost,
                            clarityStrength = VideoEnhancementProfile.BALANCED.clarityStrength,
                            resolutionBoost = (1f - sourceHeight.toFloat() / 1080f).coerceIn(0f, 1f),
                            sourceTexelScale = (1080f / sourceHeight).coerceIn(1f, 16f)
                        )
                    )
                    program.drawFrame(inputTexture, index * 1_000_000L + 2L)
                    GLES20.glFinish()
                    val enhanced = readPixels()
                    val delta = meanAbsRgbDelta(passThrough, enhanced)
                    val beforeDetail = neighborContrast(passThrough)
                    val afterDetail = neighborContrast(enhanced)
                    val maxValue = maxRgb(enhanced)
                    val minValue = minRgb(enhanced)
                    assertTrue("$label output did not change under production shader (delta=$delta)", delta > 0.02)
                    assertTrue("$label output contains invalid pixel values", minValue >= 0 && maxValue <= 255)
                    metrics.append("$label source=${decodedWidth(label)}x$sourceHeight ")
                        .append("mean_abs_rgb_delta=${"%.4f".format(java.util.Locale.US, delta)} ")
                        .append("neighbor_contrast_before=${"%.4f".format(java.util.Locale.US, beforeDetail)} ")
                        .append("neighbor_contrast_after=${"%.4f".format(java.util.Locale.US, afterDetail)} ")
                        .append("max_rgb=$maxValue min_rgb=$minValue\\n")

                    val y = index * (height + 36)
                    paint.textSize = 18f
                    canvas.drawText("$label  |  BEFORE", 12f, y + 25f, paint)
                    canvas.drawText("$label  |  ENHANCED", width + 12f, y + 25f, paint)
                    canvas.drawBitmap(rgbaBitmap(passThrough), 0f, (y + 36).toFloat(), null)
                    canvas.drawBitmap(rgbaBitmap(enhanced), width.toFloat(), (y + 36).toFloat(), null)
                    working.recycle()
                } finally {
                    GLES20.glDeleteTextures(1, intArrayOf(inputTexture), 0)
                }
            }
            assertEquals("Unexpected GLES error after real-footage processing", GLES20.GL_NO_ERROR, GLES20.glGetError())
            publishEvidence(sheets, metrics.toString())
            GLES20.glDeleteFramebuffers(1, framebuffer, 0)
            GLES20.glDeleteTextures(1, intArrayOf(outputTexture), 0)
        } finally {
            runCatching { program?.release() }
            if (eglContext != EGL14.EGL_NO_CONTEXT) {
                EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                EGL14.eglDestroyContext(display, eglContext)
            }
            if (surface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, surface)
            EGL14.eglTerminate(display)
            sheets.recycle()
        }
    }

    private fun decodedWidth(label: String) = when (label) {
        "144p" -> 256; "240p" -> 426; "360p" -> 640; "480p" -> 854; else -> 1920
    }

    private fun chooseConfig(display: EGLDisplay): EGLConfig {
        val attrs = intArrayOf(
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8, EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT, EGL14.EGL_NONE
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val count = IntArray(1)
        assertTrue(EGL14.eglChooseConfig(display, attrs, 0, configs, 0, 1, count, 0))
        assertTrue("No GLES2 pbuffer config", count[0] > 0)
        return requireNotNull(configs[0])
    }

    private fun createTexture(w: Int, h: Int, bytes: ByteArray? = null): Int {
        val ids = IntArray(1)
        GLES20.glGenTextures(1, ids, 0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, ids[0])
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        val buffer = bytes?.let { ByteBuffer.wrap(it) }
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, w, h, 0,
            GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, buffer)
        return ids[0]
    }

    private fun bitmapToRgba(bitmap: Bitmap): ByteArray {
        val pixels = IntArray(width * height)
        bitmap.getPixels(pixels, 0, width, 0, 0, width, height)
        val bytes = ByteArray(pixels.size * 4)
        pixels.forEachIndexed { i, pixel ->
            val o = i * 4
            bytes[o] = Color.red(pixel).toByte()
            bytes[o + 1] = Color.green(pixel).toByte()
            bytes[o + 2] = Color.blue(pixel).toByte()
            bytes[o + 3] = Color.alpha(pixel).toByte()
        }
        return bytes
    }

    private fun readPixels(): ByteArray {
        val bytes = ByteArray(width * height * 4)
        val buffer = ByteBuffer.allocateDirect(bytes.size)
        GLES20.glReadPixels(0, 0, width, height, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, buffer)
        buffer.position(0)
        buffer.get(bytes)
        return bytes
    }

    private fun rgbaBitmap(bytes: ByteArray): Bitmap {
        val pixels = IntArray(width * height)
        for (i in pixels.indices) {
            val o = i * 4
            pixels[i] = Color.argb(bytes[o + 3].toInt() and 255, bytes[o].toInt() and 255,
                bytes[o + 1].toInt() and 255, bytes[o + 2].toInt() and 255)
        }
        return Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888)
    }

    private fun neighborContrast(bytes: ByteArray): Double {
        var total = 0.0
        var count = 0
        for (y in 1 until height - 1) for (x in 1 until width - 1) {
            val a = (y * width + x) * 4
            val b = a + 4
            val ya = 0.2126 * (bytes[a].toInt() and 255) + 0.7152 * (bytes[a + 1].toInt() and 255) + 0.0722 * (bytes[a + 2].toInt() and 255)
            val yb = 0.2126 * (bytes[b].toInt() and 255) + 0.7152 * (bytes[b + 1].toInt() and 255) + 0.0722 * (bytes[b + 2].toInt() and 255)
            total += kotlin.math.abs(ya - yb); count++
        }
        return total / count
    }

    private fun meanAbsRgbDelta(a: ByteArray, b: ByteArray): Double {
        var total = 0L
        for (i in a.indices step 4) for (c in 0..2) total += kotlin.math.abs((a[i + c].toInt() and 255) - (b[i + c].toInt() and 255))
        return total.toDouble() / (width * height * 3)
    }

    private fun maxRgb(bytes: ByteArray): Int {
        var v = 0
        for (i in bytes.indices step 4) for (c in 0..2) v = maxOf(v, bytes[i + c].toInt() and 255)
        return v
    }

    private fun minRgb(bytes: ByteArray): Int {
        var v = 255
        for (i in bytes.indices step 4) for (c in 0..2) v = minOf(v, bytes[i + c].toInt() and 255)
        return v
    }

    private fun publishEvidence(bitmap: Bitmap, report: String) {
        val resolver = context.contentResolver
        fun write(name: String, mime: String, bytes: (java.io.OutputStream) -> Unit) {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, mime)
                put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/MalekPlayer-evidence")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = requireNotNull(resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values))
            try {
                resolver.openOutputStream(uri, "w").use { stream ->
                    requireNotNull(stream); bytes(stream); stream.flush()
                }
                resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
            } catch (error: Throwable) {
                resolver.delete(uri, null, null); throw error
            }
        }
        write("real-footage-before-after.png", "image/png") {
            check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
        }
        write("real-footage-quality-metrics.txt", "text/plain") { it.write(report.toByteArray(Charsets.UTF_8)) }
    }
}
