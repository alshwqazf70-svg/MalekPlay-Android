package com.malek.videodoctor

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import com.arthenica.ffmpegkit.FFmpegKit
import com.arthenica.ffmpegkit.FFmpegSession
import com.arthenica.ffmpegkit.ReturnCode
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Independent MP4 demux/decode diagnostic using FFmpegKit.
 * Opens the selected SAF document read-only and never creates or modifies media files.
 */
object FFmpegDiagnostics {
    private val activeSessionId = AtomicLong(-1L)

    fun cancelActive() {
        val id = activeSessionId.get()
        if (id >= 0L) FFmpegKit.cancel(id)
    }

    fun scan(
        context: Context,
        uri: Uri,
        startUs: Long,
        endUs: Long,
        cancelled: AtomicBoolean,
        onProgress: (String) -> Unit
    ): String {
        require(startUs >= 0L && endUs > startUs) { "Invalid FFmpeg scan range." }
        var pfd: ParcelFileDescriptor? = null
        try {
            pfd = context.contentResolver.openFileDescriptor(uri, "r")
                ?: throw IllegalStateException("تعذر فتح الملف للقراءة.")
            val inputPath = "/proc/self/fd/${pfd.fd}"
            val startSeconds = String.format(java.util.Locale.US, "%.6f", startUs / 1_000_000.0)
            val durationSeconds = String.format(java.util.Locale.US, "%.6f", (endUs - startUs) / 1_000_000.0)
            val args = arrayOf(
                "-hide_banner", "-nostdin", "-v", "warning",
                "-threads", "2",
                "-ss", startSeconds,
                "-i", inputPath,
                "-t", durationSeconds,
                "-map", "0:v:0",
                "-map", "0:a:0?",
                "-sn", "-dn",
                "-f", "null", "-"
            )

            val done = CountDownLatch(1)
            val completed = AtomicReference<FFmpegSession?>(null)
            val logLines = java.util.Collections.synchronizedList(mutableListOf<String>())
            val startedAt = SystemClock.elapsedRealtime()
            val lastMediaTimeMs = AtomicLong(0L)
            val session = FFmpegKit.executeWithArgumentsAsync(
                args,
                { finished ->
                    completed.set(finished)
                    done.countDown()
                },
                { log ->
                    val line = log.message?.trim().orEmpty()
                    if (line.isNotEmpty()) synchronized(logLines) {
                        if (logLines.size >= 500) logLines.removeAt(0)
                        logLines.add(line)
                    }
                },
                { stats ->
                    val elapsed = (SystemClock.elapsedRealtime() - startedAt) / 1000L
                    val time = stats.time
                    lastMediaTimeMs.accumulateAndGet(time, ::maxOf)
                    onProgress(
                        "اختبار FFmpeg المستقل جارٍ...\n" +
                        "الوقت المنقضي: ${elapsed}s | موضع فك الترميز: ${time} ms\n" +
                        "فك الترميز البرمجي للصوت والصورة يعمل دون MediaExtractor."
                    )
                }
            )
            activeSessionId.set(session.sessionId)
            var cancelSent = false
            var timedOut = false
            try {
                while (!done.await(300, TimeUnit.MILLISECONDS)) {
                    if ((cancelled.get() || Thread.currentThread().isInterrupted ||
                         SystemClock.elapsedRealtime() - startedAt > 20L * 60L * 1000L) && !cancelSent) {
                        timedOut = !cancelled.get()
                        FFmpegKit.cancel(session.sessionId)
                        cancelSent = true
                    }
                }
                if (cancelled.get()) throw java.util.concurrent.CancellationException()
                if (timedOut) throw IllegalStateException("تجاوز الاختبار الحد الوقائي البالغ 20 دقيقة.")
            } finally {
                activeSessionId.compareAndSet(session.sessionId, -1L)
            }

            val finished = completed.get() ?: throw IllegalStateException("انتهت جلسة FFmpeg دون نتيجة.")
            val logCopy = synchronized(logLines) { logLines.toList() }
            val warnings = logCopy.filter {
                it.contains("error", true) || it.contains("invalid", true) ||
                it.contains("corrupt", true) || it.contains("conceal", true) ||
                it.contains("non-monoton", true) || it.contains("missing", true)
            }.take(80)
            val returnCodeSuccess = ReturnCode.isSuccess(finished.returnCode)
            val expectedDurationMs = (endUs - startUs) / 1000L
            val finalMediaTimeMs = lastMediaTimeMs.get()
            val reachedRequestedEnd = finalMediaTimeMs >= (expectedDurationMs - maxOf(1500L, expectedDurationMs / 100L))
            val success = returnCodeSuccess && reachedRequestedEnd
            return buildString {
                appendLine("اختبار FFmpeg المستقل — MP4 demux + software decode")
                appendLine("النطاق المطلوب: ${startSeconds}s إلى ${String.format(java.util.Locale.US, "%.3f", endUs / 1_000_000.0)}s")
                appendLine("زمن التنفيذ الفعلي: ${finished.duration} ms")
                appendLine("آخر موضع وسائط أبلغ عنه FFmpeg: ${finalMediaTimeMs} ms من أصل ${expectedDurationMs} ms مطلوبة")
                appendLine("رمز الخروج: ${finished.returnCode}")
                appendLine("النتيجة: " + when {
                    !returnCodeSuccess -> "فشل FFmpeg في إكمال فك الترميز (رمز خروج غير ناجح)."
                    !reachedRequestedEnd -> "انتهت الجلسة دون الوصول إلى نهاية النطاق المطلوب؛ لا نعد هذا نجاحًا."
                    else -> "اكتمل فك الترميز ووصل تقدم الوسائط إلى نهاية النطاق المطلوب."
                })
                appendLine()
                appendLine("تحذيرات/أخطاء FFmpeg ذات الصلة:")
                if (warnings.isEmpty()) appendLine("لم يسجل FFmpeg رسائل خطأ/فساد/إخفاء أخطاء ضمن السجل الملتقط.")
                else warnings.forEach { appendLine(it) }
                appendLine()
                appendLine("مهم: هذا يثبت تقدم مفكك FFmpeg حتى نهاية النطاق فقط؛ لا يثبت وحده سلامة كل إطار بصريًا أو إصلاح الملف.")
                appendLine("الملف الأصلي فُتح بوضع القراءة فقط ولم تُنشأ نسخة معدلة.")
                if (!success && logCopy.isNotEmpty()) {
                    appendLine()
                    appendLine("آخر رسائل FFmpeg:")
                    logCopy.takeLast(35).forEach { appendLine(it) }
                }
            }
        } finally {
            try { pfd?.close() } catch (_: Throwable) {}
        }
    }
}
