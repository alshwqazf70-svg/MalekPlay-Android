package com.malek.videodoctor

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import com.arthenica.ffmpegkit.FFmpegKit
import com.arthenica.ffmpegkit.FFmpegSession
import com.arthenica.ffmpegkit.ReturnCode
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Best-effort MP4 rescue. Source is opened read-only; all encoded output is written
 * to a private cache file before being copied to the user-selected SAF destination.
 */
object VideoRescue {
    private val activeSessionId = AtomicLong(-1L)

    fun cancelActive() {
        val id = activeSessionId.get()
        if (id >= 0L) FFmpegKit.cancel(id)
    }

    fun repair(
        context: Context,
        source: Uri,
        destination: Uri,
        cancelled: AtomicBoolean,
        onProgress: (String) -> Unit
    ): String {
        val temp = File(context.cacheDir, "malek_video_rescue_work.mp4")
        var sourcePfd: ParcelFileDescriptor? = null
        try {
            sourcePfd = context.contentResolver.openFileDescriptor(source, "r")
                ?: throw IllegalStateException("تعذر فتح الفيديو الأصلي للقراءة.")
            val inputPath = "/proc/self/fd/${sourcePfd.fd}"
            val errors = Collections.synchronizedList(mutableListOf<String>())

            // Pass 1: decode/re-encode video to skip undecodable frames; preserve AAC packets.
            var result = executePass(
                inputPath, temp, copyAudio = true, cancelled, errors, onProgress, 1
            )
            var passUsed = 1
            if (!result) {
                checkCancelled(cancelled)
                temp.delete()
                // Fallback: decode and re-encode audio too if packet-copy muxing failed.
                result = executePass(
                    inputPath, temp, copyAudio = false, cancelled, errors, onProgress, 2
                )
                passUsed = 2
            }
            checkCancelled(cancelled)
            if (!result || !temp.isFile || temp.length() < 1024L * 1024L) {
                throw IllegalStateException(
                    "لم ينتج FFmpeg نسخة MP4 مكتملة قابلة للاعتماد. رمز الفشل أو سجل الترميز يشير إلى تعذر الإنقاذ بهذه المحاولة."
                )
            }

            onProgress("اكتملت معالجة الوسائط. جارٍ نسخ النسخة الناتجة إلى المكان الذي اخترته...")
            val output = context.contentResolver.openOutputStream(destination, "w")
                ?: throw IllegalStateException("تعذر فتح ملف الوجهة للكتابة.")
            var copied = 0L
            output.use { raw ->
                BufferedOutputStream(raw, 1024 * 1024).use { out ->
                    BufferedInputStream(temp.inputStream(), 1024 * 1024).use { input ->
                        val buffer = ByteArray(1024 * 1024)
                        while (true) {
                            checkCancelled(cancelled)
                            val count = input.read(buffer)
                            if (count < 0) break
                            out.write(buffer, 0, count)
                            copied += count
                            if (copied % (16L * 1024L * 1024L) < buffer.size) {
                                onProgress("نسخ النسخة المُصلحة: ${copied / (1024L * 1024L)} MiB")
                            }
                        }
                        out.flush()
                    }
                }
            }
            if (copied != temp.length()) {
                throw IllegalStateException("لم يكتمل نسخ الملف الناتج: ${copied} من ${temp.length()} بايت.")
            }

            val log = synchronized(errors) { errors.distinct().takeLast(12) }
            return buildString {
                appendLine("اكتملت محاولة إنقاذ الفيديو وإنشاء نسخة جديدة.")
                appendLine("طريقة المعالجة: إعادة ترميز الفيديو H.264 باستخدام libx264 مع تجاهل/تجاوز أخطاء فك الترميز التي يمكن تجاوزها.")
                appendLine(if (passUsed == 1) "الصوت: نُقلت عينات AAC دون إعادة ضغط للمحافظة على جودتها." else "الصوت: أُعيد ترميزه إلى AAC لأن محاولة نقل العينات الأصلية لم تنجح.")
                appendLine("حجم النسخة الناتجة: ${copied} bytes")
                appendLine("الملف الأصلي لم يُفتح للكتابة ولم يتم تعديله.")
                appendLine("هذه محاولة إنقاذ وليست ضمانًا لاستعادة الإطارات المفقودة؛ قد تظهر فجوات أو تجمد في المنطقة التالفة.")
                if (log.isNotEmpty()) {
                    appendLine()
                    appendLine("ملاحظات فك الترميز التي رُصدت أثناء الإنقاذ:")
                    log.forEach { appendLine(it) }
                }
                appendLine()
                appendLine("اختبر النسخة الجديدة عند 40:00، ثم 42:20–43:00، ثم 56:20–57:00، وبعدها نهاية الفيديو.")
            }
        } finally {
            try { sourcePfd?.close() } catch (_: Throwable) {}
            temp.delete()
        }
    }

    private fun executePass(
        inputPath: String,
        outputFile: File,
        copyAudio: Boolean,
        cancelled: AtomicBoolean,
        errors: MutableList<String>,
        onProgress: (String) -> Unit,
        pass: Int
    ): Boolean {
        outputFile.delete()
        val args = mutableListOf(
            "-hide_banner", "-nostdin", "-y", "-v", "warning",
            "-threads", "2",
            "-fflags", "+discardcorrupt+genpts",
            "-err_detect", "ignore_err",
            "-i", inputPath,
            "-map", "0:v:0",
            "-map", "0:a:0?",
            "-sn", "-dn",
            "-c:v", "libx264",
            "-preset", "veryfast",
            "-crf", "23",
            "-pix_fmt", "yuv420p",
            "-threads:v", "2"
        )
        if (copyAudio) {
            args.addAll(listOf("-c:a", "copy"))
        } else {
            args.addAll(listOf("-c:a", "aac", "-b:a", "160k", "-threads:a", "1"))
        }
        args.addAll(listOf("-max_muxing_queue_size", "2048", "-avoid_negative_ts", "make_zero", "-movflags", "+faststart", outputFile.absolutePath))

        val done = CountDownLatch(1)
        val completed = AtomicReference<FFmpegSession?>(null)
        val startedAt = android.os.SystemClock.elapsedRealtime()
        val lastTimeMs = AtomicLong(0L)
        val session = FFmpegKit.executeWithArgumentsAsync(
            args.toTypedArray(),
            { finished -> completed.set(finished); done.countDown() },
            { log ->
                val line = log.message.orEmpty().trim()
                if (line.isNotEmpty() && line.contains(Regex("(?i)(error|invalid|corrupt|failed|conceal)"))) {
                    synchronized(errors) {
                        if (errors.size >= 40) errors.removeAt(0)
                        errors.add("المحاولة $pass: " + line.take(500))
                    }
                }
            },
            { stats ->
                val mediaMs = stats.time.toLong()
                lastTimeMs.accumulateAndGet(mediaMs) { old, new -> maxOf(old, new) }
                val elapsed = (android.os.SystemClock.elapsedRealtime() - startedAt) / 1000L
                onProgress(
                    "إنقاذ الفيديو — المحاولة $pass من 2\n" +
                        "زمن الوسائط المعالج: ${lastTimeMs.get() / 1000}s | الزمن المنقضي: ${elapsed}s\n" +
                        "الفيديو يعاد ترميزه لتجاوز الإطارات غير القابلة للفك. اترك الهاتف موصولًا بالشاحن وفي مكان جيد التهوية."
                )
            }
        )
        activeSessionId.set(session.sessionId)
        try {
            while (!done.await(500, TimeUnit.MILLISECONDS)) {
                if (cancelled.get() || Thread.currentThread().isInterrupted) {
                    FFmpegKit.cancel(session.sessionId)
                    throw java.util.concurrent.CancellationException("تم إلغاء الإصلاح.")
                }
            }
        } finally {
            activeSessionId.compareAndSet(session.sessionId, -1L)
        }
        checkCancelled(cancelled)
        val finished = completed.get() ?: return false
        return ReturnCode.isSuccess(finished.returnCode) && outputFile.isFile && outputFile.length() > 1024L * 1024L
    }

    private fun checkCancelled(cancelled: AtomicBoolean) {
        if (cancelled.get() || Thread.currentThread().isInterrupted) {
            throw java.util.concurrent.CancellationException("تم إلغاء الإصلاح.")
        }
    }
}
