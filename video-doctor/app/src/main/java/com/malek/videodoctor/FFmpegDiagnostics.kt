package com.malek.videodoctor

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import com.arthenica.ffmpegkit.FFmpegKit
import com.arthenica.ffmpegkit.FFmpegSession
import com.arthenica.ffmpegkit.ReturnCode
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Independent MP4 demux/decode diagnostic using FFmpegKit.
 * The selected SAF document is opened read-only and is never copied or modified.
 */
object FFmpegDiagnostics {
    private const val KNOWN_FAILURE_POINT_SECONDS = 42.0 * 60.0 + 29.647
    private val activeSessionId = AtomicLong(-1L)
    private val videoFramePattern = Regex("""Parsed_showinfo[^\n]*?n:\s*(\d+)[^\n]*?pts_time:\s*([+-]?\d+(?:\.\d+)?)""")
    private val audioFramePattern = Regex("""Parsed_ashowinfo[^\n]*?n:\s*(\d+)[^\n]*?pts_time:\s*([+-]?\d+(?:\.\d+)?)""")
    // FFmpeg stream-mapping line used by the legacy combined scan to detect audio presence.
    private val audioStreamPattern = Regex("""(?i)\\bStream #\\d+:\\d+.*\\bAudio:""")
    private val diagnosticPattern = Regex(
        """(?i)(\berrors?\b|\bwarning\b|failed|failure|invalid|corrupt|conceal|non[- ]?monoton|missing|unable|could not|not found|overflow|underflow|unexpected|end of file|eof|i/o error|input/output error|permission denied|unsupported|no such file|overread|non-existing pps|invalid nal|conversion failed|exiting)"""
    )
    private val fatalPattern = Regex("""(?i)(\berrors?\b|failed|failure|invalid|corrupt|conceal|missing|unable|could not|not found|overflow|underflow|unexpected|end of file|\beof\b|i/o error|input/output error|overread|non-existing pps|invalid nal|conversion failed|exiting)""")
    private val warningPattern = Regex("""(?i)\bwarning\b""")

    fun cancelActive() {
        val id = activeSessionId.get()
        if (id >= 0L) FFmpegKit.cancel(id)
    }

    /**
     * Decode video and audio independently with fail-fast handling. This isolates the
     * first failing stream and keeps bounded logs; the source descriptor is read-only.
     */
    fun scanIsolated(
        context: Context, uri: Uri, startUs: Long, endUs: Long,
        cancelled: AtomicBoolean, onProgress: (String) -> Unit
    ): String {
        require(startUs >= 0L && endUs > startUs) { "Invalid diagnostic range." }
        val pfd = context.contentResolver.openFileDescriptor(uri, "r")
            ?: throw IllegalStateException("تعذر فتح الملف للقراءة.")
        try {
            try { Os.lseek(pfd.fileDescriptor, 0L, OsConstants.SEEK_CUR) }
            catch (t: Throwable) { throw IllegalStateException("مصدر الملف لا يدعم البحث العشوائي؛ أوقفنا التشخيص دون نسخ الملف.", t) }
            val inputPath = "/proc/self/fd/${pfd.fd}"
            val start = String.format(Locale.US, "%.6f", startUs / 1_000_000.0)
            val duration = String.format(Locale.US, "%.6f", (endUs - startUs) / 1_000_000.0)
            data class StreamResult(val name: String, val code: String, val frames: Long, val firstFrame: String, val errorContext: String, val errors: List<String>, val warnings: List<String>, val tail: List<String>, val timedOut: Boolean)
            fun runStream(name: String, map: String, filter: String, disableOther: String): StreamResult {
                if (cancelled.get()) throw java.util.concurrent.CancellationException()
                val args = arrayOf(
                    "-hide_banner", "-nostdin", "-loglevel", "info", "-xerror",
                    "-threads", "2", "-copyts", "-ss", start, "-i", inputPath, "-t", duration,
                    "-map", map, disableOther, "-sn", "-dn",
                    if (map.startsWith("0:v")) "-vf" else "-af", filter,
                    "-f", "null", "-"
                )
                val errors = java.util.Collections.synchronizedList(mutableListOf<String>())
                val warnings = java.util.Collections.synchronizedList(mutableListOf<String>())
                val tail = java.util.Collections.synchronizedList(mutableListOf<String>())
                val frames = AtomicLong(0L)
                val firstFrame = AtomicReference("غير متاح")
                val lastFrame = AtomicReference("لم تُرصد إطارات قبل الخطأ")
                val firstErrorContext = AtomicReference("لم تُلتقط رسالة خطأ")
                val done = CountDownLatch(1)
                val completed = AtomicReference<FFmpegSession?>(null)
                val started = SystemClock.elapsedRealtime()
                val session = FFmpegKit.executeWithArgumentsAsync(args, { finished -> completed.set(finished); done.countDown() }, { log ->
                    for (raw in log.message.orEmpty().lineSequence()) {
                        val line = raw.trim()
                        if (line.isEmpty()) continue
                        val match = if (map.startsWith("0:v")) videoFramePattern.find(line) else audioFramePattern.find(line)
                        if (match != null) {
                            frames.incrementAndGet()
                            val frameLabel = "n=${match.groupValues[1]}, pts_time=${match.groupValues[2]}"
                            if (firstFrame.get() == "غير متاح") firstFrame.set(frameLabel)
                            lastFrame.set(frameLabel)
                        }
                        if (fatalPattern.containsMatchIn(line)) {
                            if (firstErrorContext.get() == "لم تُلتقط رسالة خطأ") firstErrorContext.set("${lastFrame.get()} | $line")
                            synchronized(errors) { if (errors.size < 80) errors.add(line) }
                        } else if (warningPattern.containsMatchIn(line)) {
                            synchronized(warnings) { if (warnings.size < 40) warnings.add(line) }
                        }
                        synchronized(tail) { if (tail.size >= 20) tail.removeAt(0); tail.add(line) }
                    }
                }, { stats -> onProgress("تشخيص مستقل للمسار $name...\nتقدم FFmpeg: ${stats.time} ms | الإطارات/العينات المرصودة: ${frames.get()}\nالملف الأصلي للقراءة فقط.") })
                activeSessionId.set(session.sessionId)
                var timedOut = false
                var thermallyStopped = false
                try {
                    while (!done.await(250, TimeUnit.MILLISECONDS)) {
                        val hot = Build.VERSION.SDK_INT >= 29 && try {
                            val power = context.getSystemService(Context.POWER_SERVICE) as PowerManager
                            power.currentThermalStatus >= PowerManager.THERMAL_STATUS_SEVERE
                        } catch (_: Throwable) { false }
                        if (hot) thermallyStopped = true
                        if (cancelled.get() || Thread.currentThread().isInterrupted ||
                            SystemClock.elapsedRealtime() - started > 8L * 60L * 1000L || thermallyStopped) {
                            timedOut = !cancelled.get() && !thermallyStopped
                            FFmpegKit.cancel(session.sessionId)
                            break
                        }
                    }
                    while (!done.await(250, TimeUnit.MILLISECONDS)) { if (cancelled.get()) throw java.util.concurrent.CancellationException() }
                    if (cancelled.get()) throw java.util.concurrent.CancellationException()
                } finally { activeSessionId.compareAndSet(session.sessionId, -1L) }
                val finished = completed.get() ?: throw IllegalStateException("انتهت جلسة $name دون نتيجة.")
                val allErrors = synchronized(errors) { errors.toList() }.toMutableList()
                if (thermallyStopped) allErrors.add("أُوقف التشخيص تلقائيًا لأن حالة حرارة الجهاز بلغت المستوى الشديد.")
                return StreamResult(name, finished.returnCode.toString(), frames.get(), firstFrame.get(), firstErrorContext.get(), allErrors, synchronized(warnings) { warnings.toList() }, synchronized(tail) { tail.toList() }, timedOut)
            }
            // Video first, then audio: separate decoders make the failing stream unambiguous.
            val video = runStream("الفيديو H.264", "0:v:0", "showinfo", "-an")
            val audio = try { runStream("الصوت AAC", "0:a:0", "ashowinfo", "-vn") } catch (t: Throwable) {
                if (t is java.util.concurrent.CancellationException) throw t
                StreamResult("الصوت AAC", "ERROR", 0L, "غير متاح", t.message ?: t.javaClass.simpleName, listOf(t.message ?: t.javaClass.simpleName), emptyList(), emptyList(), false)
            }
            fun render(r: StreamResult): String = buildString {
                appendLine("المسار: ${r.name}")
                appendLine("رمز الخروج: ${r.code} | الإطارات/العينات التي ظهرت في مرشح المعلومات: ${r.frames}")
                appendLine("أول إطار/عينة مرصودة: ${r.firstFrame}")
                appendLine("أقرب إطار/عينة قبل أول رسالة خطأ: ${r.errorContext}")
                appendLine("النتيجة: " + when { r.timedOut -> "تجاوز حد 8 دقائق؛ التقرير جزئي."; r.code == "0" && r.errors.isEmpty() -> "لم يظهر خطأ قاتل في هذا المسار ضمن النطاق."; else -> "فشل/تحذير في هذا المسار؛ راجع أول الرسائل أدناه." })
                appendLine("أول رسائل الخطأ الفعلية (حتى 80):")
                if (r.errors.isEmpty()) appendLine("- لا توجد رسالة خطأ قاتلة مطابقة.") else r.errors.take(20).forEach { appendLine("- $it") }
                if (r.warnings.isNotEmpty()) {
                    appendLine("تحذيرات منفصلة (ليست دليلًا وحدها على تلف):")
                    r.warnings.take(8).forEach { appendLine("- $it") }
                }
                if (r.tail.isNotEmpty()) { appendLine("آخر رسائل المسار:"); r.tail.takeLast(8).forEach { appendLine("- $it") } }
            }
            return buildString {
                appendLine("تشخيص موضع أخطاء فك الترميز — اختبار مستقل لكل مسار")
                appendLine("النطاق: $start ثانية إلى ${(endUs / 1_000_000.0)} ثانية (مدة $duration ثانية)")
                appendLine("\n========== الفيديو ==========")
                append(render(video))
                appendLine("\n========== الصوت ==========")
                append(render(audio))
                appendLine("\nالخلاصة:")
                appendLine("- فصلنا فك الفيديو عن فك الصوت؛ لذلك لا تختلط أخطاء AAC بأخطاء H.264.")
                appendLine("- أضفنا -copyts للمحافظة على التوقيت الأصلي قدر الإمكان؛ تتم مطابقة الخطأ بأقرب إطار/عينة ناجحة قبله، لا بالعينة التالفة نفسها.")
                appendLine("- رقم العينة المطلق وإزاحة البايت لا يُذكران ما لم يثبتا من جداول MP4؛ هذا الاختبار لا يخمّنهما.")
                appendLine("- هذا تشخيص قراءة فقط، ولم يُنشئ ملفًا ولم يلمس الأصل.")
            }
        } finally { try { pfd.close() } catch (_: Throwable) {} }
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

            // FFmpeg's MP4 demuxer needs seeking. Probe the descriptor without changing its offset.
            try {
                Os.lseek(pfd.fileDescriptor, 0L, OsConstants.SEEK_CUR)
            } catch (t: Throwable) {
                throw IllegalStateException(
                    "مزود التخزين قدّم الملف كتيار غير قابل للبحث العشوائي؛ لا يمكن إجراء اختبار MP4 موثوق عبر هذا المصدر. " +
                        "لم ننسخ الملف إلى الذاكرة أو التخزين المؤقت لتجنب إنشاء نسخة ضخمة.",
                    t
                )
            }

            val inputPath = "/proc/self/fd/${pfd.fd}"
            val startSeconds = String.format(Locale.US, "%.6f", startUs / 1_000_000.0)
            val endSeconds = String.format(Locale.US, "%.6f", endUs / 1_000_000.0)
            val durationSeconds = String.format(Locale.US, "%.6f", (endUs - startUs) / 1_000_000.0)
            val args = arrayOf(
                "-hide_banner", "-nostdin", "-v", "info",
                "-threads", "2",
                "-ss", startSeconds,
                "-i", inputPath,
                "-t", durationSeconds,
                "-map", "0:v:0",
                "-map", "0:a:0?",
                "-vf", "showinfo",
                "-af", "ashowinfo",
                "-sn", "-dn",
                "-f", "null", "-"
            )

            val done = CountDownLatch(1)
            val completed = AtomicReference<FFmpegSession?>(null)
            // Keep bounded diagnostic/tail buffers. showinfo emits one log line per frame,
            // so retaining the complete session output would waste substantial phone memory.
            val diagnosticLines = java.util.Collections.synchronizedList(mutableListOf<String>())
            val tailLines = java.util.Collections.synchronizedList(mutableListOf<String>())
            val audioTrackDetected = java.util.concurrent.atomic.AtomicBoolean(false)
            val startedAt = SystemClock.elapsedRealtime()
            val lastMediaTimeMs = AtomicLong(0L)
            val videoFrames = AtomicLong(0L)
            val audioFrames = AtomicLong(0L)
            val videoAfterFailure = AtomicLong(0L)
            val audioAfterFailure = AtomicLong(0L)
            val videoLastAbsoluteUs = AtomicLong(-1L)
            val audioLastAbsoluteUs = AtomicLong(-1L)
            val startOffsetUs = startUs

            val session = FFmpegKit.executeWithArgumentsAsync(
                args,
                { finished ->
                    completed.set(finished)
                    done.countDown()
                },
                { log ->
                    val message = log.message.orEmpty()
                    for (rawLine in message.lineSequence()) {
                        val line = rawLine.trim()
                        if (line.isEmpty()) continue
                        videoFramePattern.find(line)?.let { match ->
                            val ptsUs = startOffsetUs + (match.groupValues[2].toDoubleOrNull()?.times(1_000_000.0)?.toLong() ?: 0L)
                            videoFrames.incrementAndGet()
                            videoLastAbsoluteUs.set(ptsUs)
                            if (ptsUs >= (KNOWN_FAILURE_POINT_SECONDS * 1_000_000.0).toLong()) videoAfterFailure.incrementAndGet()
                        }
                        audioFramePattern.find(line)?.let { match ->
                            val ptsUs = startOffsetUs + (match.groupValues[2].toDoubleOrNull()?.times(1_000_000.0)?.toLong() ?: 0L)
                            audioFrames.incrementAndGet()
                            audioLastAbsoluteUs.set(ptsUs)
                            if (ptsUs >= (KNOWN_FAILURE_POINT_SECONDS * 1_000_000.0).toLong()) audioAfterFailure.incrementAndGet()
                        }
                        if (audioStreamPattern.containsMatchIn(line)) audioTrackDetected.set(true)
                        if (diagnosticPattern.containsMatchIn(line)) synchronized(diagnosticLines) {
                            if (diagnosticLines.size >= 160) diagnosticLines.removeAt(0)
                            diagnosticLines.add(line)
                        }
                        synchronized(tailLines) {
                            if (tailLines.size >= 40) tailLines.removeAt(0)
                            tailLines.add(line)
                        }
                    }
                },
                { stats ->
                    val elapsed = (SystemClock.elapsedRealtime() - startedAt) / 1000L
                    val timeMs = stats.time.toLong()
                    lastMediaTimeMs.accumulateAndGet(timeMs) { old, new -> maxOf(old, new) }
                    onProgress(
                        "اختبار FFmpeg المستقل جارٍ...\n" +
                            "الوقت المنقضي: ${elapsed}s | تقدم الوسائط: ${timeMs} ms\n" +
                            "إطارات الفيديو: ${videoFrames.get()} | إطارات الصوت: ${audioFrames.get()}\n" +
                            "الملف الأصلي للقراءة فقط."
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
            } finally {
                activeSessionId.compareAndSet(session.sessionId, -1L)
            }

            val finished = completed.get() ?: throw IllegalStateException("انتهت جلسة FFmpeg دون نتيجة.")
            // The callback has already retained bounded diagnostic lines without frame spam.
            // Avoid getAllLogsAsString()/getOutput(): both can materialize the huge showinfo log.
            val failStackTrace = try { finished.failStackTrace.orEmpty() } catch (_: Throwable) { "" }
            val sessionState = try { finished.state.toString() } catch (_: Throwable) { "UNKNOWN" }
            val warnings = synchronized(diagnosticLines) { diagnosticLines.toList() }
            val tailCopy = synchronized(tailLines) { tailLines.toList() }
            val returnCodeSuccess = ReturnCode.isSuccess(finished.returnCode)
            val expectedDurationMs = (endUs - startUs) / 1000L
            val finalMediaTimeMs = lastMediaTimeMs.get()
            // A 1% tolerance would hide an early stop of more than 11 seconds in a
            // 19-minute scan. Use 0.1%, bounded to 250 ms–5 s and never over 10% of a short range.
            val endToleranceMs = minOf(
                5_000L,
                maxOf(250L, expectedDurationMs / 1_000L),
                maxOf(1L, expectedDurationMs / 10L)
            )
            val reachedRequestedEnd = finalMediaTimeMs >= (expectedDurationMs - endToleranceMs)
            val hasAudioTrack = audioTrackDetected.get()
            val videoDecoded = videoFrames.get() > 0L
            val audioDecoded = !hasAudioTrack || audioFrames.get() > 0L
            val success = !timedOut && returnCodeSuccess && reachedRequestedEnd && videoDecoded && audioDecoded
            val spansKnownFailure = endUs > (KNOWN_FAILURE_POINT_SECONDS * 1_000_000.0).toLong() &&
                startUs < (KNOWN_FAILURE_POINT_SECONDS * 1_000_000.0).toLong()

            return buildString {
                appendLine("اختبار FFmpeg المستقل — MP4 demux + software decode")
                appendLine("النطاق المطلوب: ${startSeconds}s إلى ${endSeconds}s")
                appendLine("زمن التنفيذ الفعلي: ${finished.duration} ms")
                appendLine("آخر تقدم وسائط أبلغ عنه FFmpeg: ${finalMediaTimeMs} ms من أصل ${expectedDurationMs} ms")
                appendLine("إطارات الفيديو المفكوكة: ${videoFrames.get()}")
                appendLine("آخر توقيت فيديو مرصود (تقريبي): ${videoLastAbsoluteUs.get()} us")
                appendLine("إطارات الصوت المفكوكة: ${audioFrames.get()}" + if (hasAudioTrack) "" else " (لم يُكتشف مسار صوت في الملف)")
                appendLine("آخر توقيت صوت مرصود (تقريبي): ${audioLastAbsoluteUs.get()} us")
                if (spansKnownFailure) {
                    appendLine("بعد نقطة المشكلة المعروفة 42:29.647:")
                    appendLine("  إطارات فيديو: ${videoAfterFailure.get()}")
                    appendLine("  إطارات صوت: ${audioAfterFailure.get()}")
                    appendLine("  ملاحظة: عدّاد ما بعد النقطة يعتمد على PTS الذي يخرجه مرشح showinfo/ashowinfo بعد seek.")
                } else {
                    appendLine("النطاق لا يعبر نقطة المقارنة المعروفة 42:29.647؛ وسّع النطاق لتضمينها.")
                }
                appendLine("حالة جلسة FFmpeg: ${sessionState}")
                if (timedOut) appendLine("سبب الإيقاف: تجاوز الحد الوقائي 20 دقيقة؛ تم إيقاف FFmpeg مع الاحتفاظ بالتشخيصات.")
                appendLine("هامش السماح للوصول إلى نهاية النطاق: ${endToleranceMs} ms")
                appendLine("رمز خروج FFmpeg: ${finished.returnCode}")
                appendLine("مكدس فشل FFmpegKit: " + if (failStackTrace.isBlank()) "لا يوجد" else failStackTrace.take(6000))
                appendLine("النتيجة: " + when {
                    timedOut -> "تجاوز الاختبار الحد الوقائي البالغ 20 دقيقة؛ التقرير جزئي ولا يعد نجاحًا."
                    !returnCodeSuccess -> "فشل FFmpeg في إكمال فك الترميز (رمز خروج غير ناجح)."
                    !reachedRequestedEnd -> "انتهت الجلسة دون الوصول إلى نهاية النطاق المطلوب؛ لا نعد هذا نجاحًا."
                    !videoDecoded -> "لم يرصد الاختبار أي إطار فيديو مفكوك."
                    !audioDecoded -> "تم اكتشاف مسار صوت لكن لم يرصد الاختبار أي إطار صوت مفكوك."
                    else -> "اكتمل فك الترميز ووصل تقدم الوسائط إلى نهاية النطاق المطلوب."
                })
                appendLine()
                appendLine("تحذيرات/أخطاء FFmpeg ذات الصلة:")
                if (warnings.isEmpty()) appendLine("لم تُلتقط رسائل خطأ/تحذير مطابقة من سجل FFmpeg.")
                else warnings.forEach { appendLine(it) }
                appendLine("عدد الرسائل التشخيصية المحفوظة: ${warnings.size} (حد أقصى 160)")
                appendLine("عدد آخر رسائل FFmpeg المحفوظة: ${tailCopy.size} (حد أقصى 40)")

                appendLine()
                appendLine("مهم: عدادات showinfo/ashowinfo تسجل إطارات المفكك لكل مسار، لكنها لا تثبت وحدها سلامة الصورة بصريًا أو إصلاح الملف.")
                appendLine("الملف الأصلي فُتح بوضع القراءة فقط ولم تُنشأ نسخة معدلة.")
                if (!success && tailCopy.isNotEmpty()) {
                    appendLine()
                    appendLine("آخر رسائل FFmpeg:")
                    tailCopy.forEach { appendLine(it) }
                }
            }
        } finally {
            try { pfd?.close() } catch (_: Throwable) {}
        }
    }
}
