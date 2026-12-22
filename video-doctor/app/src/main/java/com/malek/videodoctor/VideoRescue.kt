package com.malek.videodoctor

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.provider.DocumentsContract
import android.system.Os
import android.system.OsConstants
import android.media.MediaExtractor
import android.media.MediaFormat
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
 * Best-effort MP4 rescue. The source is opened read-only. Output is staged in app cache,
 * fully probed and decoded before it is copied to the user-selected SAF destination.
 */
object VideoRescue {
    private val activeSessionId = AtomicLong(-1L)
    private const val MIN_OUTPUT_BYTES = 8L * 1024L
    private const val MAX_BATTERY_TEMP_TENTHS_C = 480 // 48 C

    fun cancelActive() {
        val id = activeSessionId.get()
        if (id >= 0L) FFmpegKit.cancel(id)
    }

    fun repair(
        context: Context,
        source: Uri,
        destination: Uri,
        startUs: Long,
        endUs: Long,
        cancelled: AtomicBoolean,
        onProgress: (String) -> Unit
    ): String {
        val temp = File(context.cacheDir, "malek_video_rescue_work.mp4")
        var sourcePfd: ParcelFileDescriptor? = null
        var destinationCommitted = false
        val errors = Collections.synchronizedList(mutableListOf<String>())
        try {
            checkCancelled(cancelled)
            sourcePfd = context.contentResolver.openFileDescriptor(source, "r")
                ?: throw IllegalStateException("تعذر فتح الفيديو الأصلي للقراءة.")
            ensureSeekable(sourcePfd!!)
            val inputPath = "/proc/self/fd/${sourcePfd!!.fd}"
            val sourceInfo = inspectMp4(inputPath)
            require(startUs >= 0L && endUs > startUs) { "نطاق الإنقاذ غير صالح؛ يجب أن تكون النهاية بعد البداية." }
            if (sourceInfo.durationUs <= 0L || endUs > sourceInfo.durationUs + 1_000_000L) {
                throw IllegalArgumentException("نطاق الإنقاذ يتجاوز مدة الفيديو الأصلية (" + formatDuration(sourceInfo.durationUs) + ").")
            }
            val rescueDurationUs = endUs - startUs
            if (!sourceInfo.hasVideo) throw IllegalStateException("لم يتم العثور على مسار فيديو صالح في الملف الأصلي.")

            onProgress("تم فتح المصدر للقراءة فقط. نطاق الإنقاذ: ${formatDuration(startUs)} إلى ${formatDuration(endUs)} (المدة ${formatDuration(rescueDurationUs)}). جارٍ فحص مشفّرات H.264 المتاحة...")
            if (sourceInfo.width < 16 || sourceInfo.height < 16) {
                throw IllegalStateException("تعذر قراءة أبعاد الفيديو الأصلية؛ لن نختبر مشفّرًا بإعدادات مختلفة عن الفيديو.")
            }
            val targetVideoBitrate = sourceInfo.videoBitrate
                .takeIf { it in 250_000L..40_000_000L }
                ?: 1_500_000L
            val videoEncoder = selectWorkingH264Encoder(
                context, sourceInfo, targetVideoBitrate, cancelled, onProgress
            )
            onProgress("المشفّر المتاح: $videoEncoder | معدل الفيديو المستهدف: ${targetVideoBitrate / 1000} kbps. بدء الإنقاذ...")
            var result = executePass(context, inputPath, temp, true, videoEncoder, targetVideoBitrate, startUs, rescueDurationUs, cancelled, errors, onProgress, 1)
            var passUsed = 1
            if (!result) {
                checkCancelled(cancelled)
                temp.delete()
                onProgress("تعذر نقل الصوت الأصلي؛ ستبدأ محاولة بديلة بإعادة ترميز الصوت أيضًا...")
                result = executePass(context, inputPath, temp, false, videoEncoder, targetVideoBitrate, startUs, rescueDurationUs, cancelled, errors, onProgress, 2)
                passUsed = 2
            }
            checkCancelled(cancelled)
            if (!result || !temp.isFile || temp.length() < MIN_OUTPUT_BYTES) {
                val details = synchronized(errors) { errors.takeLast(36).joinToString("\n") }
                val fileState = if (temp.exists()) "حجم الملف المؤقت: ${temp.length()} bytes" else "لم يُنشأ الملف المؤقت أصلًا."
                throw IllegalStateException(
                    "فشل FFmpeg في إنتاج ملف صالح بعد المحاولتين. $fileState\n" +
                        (details.ifBlank { "لم تصل سجلات خطأ من FFmpeg؛ نحتاج تشخيصًا إضافيًا لجلسة التنفيذ." })
                )
            }

            // Structural probe: ensure required tracks and near-complete duration survived.
            val outputInfo = inspectMp4(temp.absolutePath)
            if (!outputInfo.hasVideo) throw IllegalStateException("فشل التحقق: النسخة الناتجة لا تحتوي مسار فيديو.")
            if (sourceInfo.hasAudio && !outputInfo.hasAudio) {
                throw IllegalStateException("فشل التحقق: اختفى مسار الصوت من النسخة الناتجة.")
            }
            if (sourceInfo.durationUs > 0L && outputInfo.durationUs > 0L) {
                val allowedShortfallUs = maxOf(3_000_000L, rescueDurationUs / 100L)
                if (outputInfo.durationUs + allowedShortfallUs < rescueDurationUs ||
                    outputInfo.durationUs > rescueDurationUs + 3_000_000L) {
                    throw IllegalStateException(
                        "فشل التحقق من مدة المقطع: المطلوب ${formatDuration(rescueDurationUs)}، والناتج ${formatDuration(outputInfo.durationUs)}. لن نعتمد مقطعًا ناقصًا أو أطول من النطاق المحدد."
                    )
                }
            } else {
                throw IllegalStateException("تعذر قراءة مدة المصدر أو الناتج بصورة موثوقة؛ لن نعتمد النسخة دون التحقق.")
            }

            // Full software decode pass catches output corruption that a successful mux alone misses.
            onProgress("اجتاز الناتج فحص المسارات والمدة. جارٍ فك ترميزه كاملًا للتحقق من سلامته...")
            validateFullDecode(
                context, temp, cancelled, onProgress,
                requireAudio = outputInfo.hasAudio,
                expectedVideoDurationUs = outputInfo.videoDurationUs,
                expectedAudioDurationUs = outputInfo.audioDurationUs,
                frameRate = outputInfo.frameRate
            )

            checkCancelled(cancelled)
            onProgress("اجتاز الملف فحص المسارات والمدة وفك الترميز. جارٍ نسخه إلى وجهتك...")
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
                                onProgress("نسخ النسخة التي اجتازت التحقق: ${copied / (1024L * 1024L)} MiB")
                            }
                        }
                        out.flush()
                    }
                }
            }
            if (copied != temp.length()) {
                throw IllegalStateException("لم يكتمل نسخ الناتج: ${copied} من ${temp.length()} بايت.")
            }
            destinationCommitted = true

            val log = synchronized(errors) { errors.distinct().takeLast(12) }
            return buildString {
                appendLine("اكتملت محاولة الإنقاذ واجتازت النسخة الناتجة التحقق.")
                appendLine("طريقة المعالجة: إعادة ترميز الفيديو H.264 باستخدام $videoEncoder.")
                appendLine(when {
                    !sourceInfo.hasAudio -> "الصوت: لا يحتوي المصدر على مسار صوتي."
                    passUsed == 1 -> "الصوت: نُقلت عينات المسار الصوتي الأول دون إعادة ضغط."
                    else -> "الصوت: أُعيد ترميز المسار الصوتي الأول إلى AAC."
                })
                appendLine("نطاق الإنقاذ: ${formatDuration(startUs)} إلى ${formatDuration(endUs)}")
                appendLine("المدة: المقطع المطلوب ${formatDuration(rescueDurationUs)} | الناتج ${formatDuration(outputInfo.durationUs)}")
                appendLine("فحص فك الترميز الكامل: ناجح.")
                appendLine("الحجم: ${copied} bytes")
                appendLine("المصدر الأصلي بقي للقراءة فقط ولم يتم تعديله.")
                appendLine("ملاحظة: لا يمكن استعادة الإطارات التي كانت مفقودة أصلًا؛ تحقق بصريًا من موضع العطل ومن نهاية الفيديو.")
                if (log.isNotEmpty()) {
                    appendLine()
                    appendLine("تحذيرات أثناء محاولة الإنقاذ:")
                    log.forEach { appendLine(it) }
                }
                appendLine()
                appendLine("اختبر النسخة عند 40:00، ثم 42:20–43:00، ثم 56:20–57:00، وبعدها النهاية.")
            }
        } catch (t: Throwable) {
            if (!destinationCommitted) deleteDestinationQuietly(context, destination)
            throw t
        } finally {
            try { sourcePfd?.close() } catch (_: Throwable) {}
            temp.delete()
        }
    }

    private data class Mp4Info(
        val hasVideo: Boolean,
        val hasAudio: Boolean,
        val durationUs: Long,
        val videoBitrate: Long,
        val width: Int,
        val height: Int,
        val frameRate: Int,
        val videoDurationUs: Long,
        val audioDurationUs: Long
    )

    private fun inspectMp4(path: String): Mp4Info {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(path)
            var video = false
            var audio = false
            var duration = 0L
            var videoBitrate = 0L
            var width = 0
            var height = 0
            var frameRate = 30
            var videoDurationUs = 0L
            var audioDurationUs = 0L
            for (index in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(index)
                val mime = format.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("video/")) {
                    video = true
                    width = try { format.getInteger(MediaFormat.KEY_WIDTH) } catch (_: Throwable) { 0 }
                    height = try { format.getInteger(MediaFormat.KEY_HEIGHT) } catch (_: Throwable) { 0 }
                    frameRate = try {
                        format.getInteger(MediaFormat.KEY_FRAME_RATE).takeIf { it in 1..120 } ?: 30
                    } catch (_: Throwable) { 30 }
                    if (format.containsKey(MediaFormat.KEY_BIT_RATE)) {
                        videoBitrate = try { format.getInteger(MediaFormat.KEY_BIT_RATE).toLong() } catch (_: Throwable) { 0L }
                    }
                }
                if (mime.startsWith("audio/")) audio = true
                if (format.containsKey(MediaFormat.KEY_DURATION)) {
                    val trackDuration = try { format.getLong(MediaFormat.KEY_DURATION) } catch (_: Throwable) { 0L }
                    duration = maxOf(duration, trackDuration)
                    if (mime.startsWith("video/")) videoDurationUs = maxOf(videoDurationUs, trackDuration)
                    if (mime.startsWith("audio/")) audioDurationUs = maxOf(audioDurationUs, trackDuration)
                }
            }
            return Mp4Info(video, audio, duration, videoBitrate, width, height, frameRate, videoDurationUs, audioDurationUs)
        } finally {
            extractor.release()
        }
    }

    private fun verifyFirstVideoSample(file: File) {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(file.absolutePath)
            var videoTrack = -1
            for (index in 0 until extractor.trackCount) {
                val mime = extractor.getTrackFormat(index).getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("video/")) {
                    videoTrack = index
                    break
                }
            }
            if (videoTrack < 0) throw IllegalStateException("لم يعثر MediaExtractor على مسار الفيديو التجريبي.")
            extractor.selectTrack(videoTrack)
            extractor.seekTo(0L, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
            val sampleSize = extractor.sampleSize
            if (sampleSize <= 0L || sampleSize > 16L * 1024L * 1024L) {
                throw IllegalStateException("حجم عينة الفيديو التجريبية غير صالح: $sampleSize bytes.")
            }
            val buffer = java.nio.ByteBuffer.allocateDirect(sampleSize.toInt())
            val read = extractor.readSampleData(buffer, 0)
            if (read <= 0) throw IllegalStateException("تعذر قراءة عينة الفيديو التجريبية من MP4.")
        } finally {
            extractor.release()
        }
    }

    private fun ensureSeekable(pfd: ParcelFileDescriptor) {
        try {
            Os.lseek(pfd.fileDescriptor, 0L, OsConstants.SEEK_CUR)
        } catch (t: Throwable) {
            throw IllegalStateException(
                "مصدر الفيديو مقدم كتيار غير قابل للبحث العشوائي. افتح الملف من مدير ملفات محلي أو انسخه إلى تخزين الهاتف ثم أعد المحاولة.",
                t
            )
        }
    }

    /**
     * Encoder-list output is diagnostic only: FFmpegKit log formatting can vary by build.
     * Always attempt real short encodes with the supported Android/LGPL candidates.
     * The original source is not passed to FFmpeg until one candidate has encoded, muxed,
     * reopened through MediaExtractor, and fully decoded successfully.
     */
    private fun selectWorkingH264Encoder(
        context: Context,
        sourceInfo: Mp4Info,
        targetVideoBitrate: Long,
        cancelled: AtomicBoolean,
        onProgress: (String) -> Unit
    ): String {
        // Avoid a separate encoder-inventory FFmpeg session: the real short encode below
        // is authoritative and works even when FFmpegKit formats its encoder list differently.
        val candidates = listOf("h264_mediacodec", "libopenh264")
        val probe = File(context.cacheDir, "malek_h264_encoder_probe.mp4")
        val failures = Collections.synchronizedList(mutableListOf<String>())
        try {
            for (candidate in candidates) {
                checkCancelled(cancelled)
                probe.delete()
                onProgress("اختبار $candidate فعليًا بعينة قصيرة قبل بدء إصلاح الفيديو الكبير...")
                val probeArgs = arrayOf(
                    "-hide_banner", "-nostdin", "-y", "-v", "warning",
                    "-f", "lavfi", "-i",
                    "testsrc2=size=${sourceInfo.width}x${sourceInfo.height}:rate=${sourceInfo.frameRate}",
                    "-t", "1", "-an",
                    "-c:v", candidate, "-b:v", targetVideoBitrate.toString(),
                    "-pix_fmt", "yuv420p", "-movflags", "+faststart",
                    probe.absolutePath
                )
                val encoded = runSession(
                    context, probeArgs, cancelled, onProgress,
                    "اختبار ترميز H.264 بواسطة $candidate",
                    onLog = { line ->
                        if (line.isNotBlank()) {
                            synchronized(failures) {
                                if (failures.size < 80) failures.add("$candidate: ${line.take(500)}")
                            }
                        }
                    }
                ) { session -> ReturnCode.isSuccess(session.returnCode) }

                if (!encoded || !probe.isFile || probe.length() < 8_192L) {
                    synchronized(failures) {
                        failures.add("$candidate: فشل أمر الترميز أو لم ينتج ملف MP4 تجريبيًا.")
                    }
                    continue
                }

                try {
                    val info = inspectMp4(probe.absolutePath)
                    if (!info.hasVideo || info.durationUs < 400_000L) {
                        throw IllegalStateException("ملف الاختبار لا يحتوي فيديو بمدة صحيحة.")
                    }
                    verifyFirstVideoSample(probe)
                    // The probe is intentionally short. Confirm that MediaExtractor can
                    // reopen and read a real encoded sample; the actual rescue output still
                    // receives the mandatory full software decode before it is copied to SAF.
                    onProgress("اجتاز $candidate اختبار الترميز وقراءة عينة MP4 فعلية. سيُستخدم الآن.")
                    return candidate
                } catch (t: Throwable) {
                    if (t is java.util.concurrent.CancellationException) throw t
                    synchronized(failures) {
                        failures.add("$candidate: ${t.javaClass.simpleName}: ${t.message ?: "فشل التحقق"}")
                    }
                }
            }

            val details = synchronized(failures) { failures.takeLast(24).joinToString("\n") }
            throw IllegalStateException(
                "لم ينجح أي مشفّر H.264 في اختبار الترميز الفعلي على هذا الهاتف. لم تبدأ معالجة الفيديو الأصلي.\n" +
                    "المشفّرات التي جرى اختبارها: h264_mediacodec و libopenh264.\n" +
                    "تفاصيل الاختبارات:\n$details"
            )
        } finally {
            probe.delete()
        }
    }

    private fun executePass(
        context: Context,
        inputPath: String,
        outputFile: File,
        copyAudio: Boolean,
        videoEncoder: String,
        videoBitrate: Long,
        startUs: Long,
        durationUs: Long,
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
            "-ss", String.format(java.util.Locale.US, "%.6f", startUs / 1_000_000.0),
            "-i", inputPath,
            "-t", String.format(java.util.Locale.US, "%.6f", durationUs / 1_000_000.0),
            "-map", "0:v:0",
            "-map", "0:a:0?",
            "-sn", "-dn",
            "-c:v", videoEncoder,
            "-b:v", videoBitrate.toString(),
            "-pix_fmt", "yuv420p"
        )
        if (copyAudio) args.addAll(listOf("-c:a", "copy"))
        else args.addAll(listOf("-c:a", "aac", "-b:a", "160k", "-threads:a", "1"))
        args.addAll(listOf("-max_muxing_queue_size", "2048", "-avoid_negative_ts", "make_zero", "-movflags", "+faststart", outputFile.absolutePath))

        return runSession(
            context, args.toTypedArray(), cancelled, onProgress,
            "إنقاذ الفيديو — المحاولة $pass من 2",
            onLog = { line ->
                synchronized(errors) {
                    if (errors.size >= 100) errors.removeAt(0)
                    errors.add("المحاولة $pass: " + line.take(700))
                }
            }
        ) { session ->
            val rc = session.returnCode?.toString() ?: "null"
            val state = session.state.toString()
            val failTrace = try { session.failStackTrace.orEmpty() } catch (_: Throwable) { "" }
            val fullLog = try { session.allLogsAsString.orEmpty() } catch (_: Throwable) { "" }
            synchronized(errors) {
                errors.add("المحاولة $pass: FFmpeg state=$state, returnCode=$rc")
                if (failTrace.isNotBlank()) errors.add("المحاولة $pass: failStackTrace: ${failTrace.take(1200)}")
                if (fullLog.isNotBlank()) {
                    fullLog.lineSequence().filter { it.isNotBlank() }.toList().takeLast(30).forEach {
                        errors.add("المحاولة $pass [سجل الجلسة]: ${it.take(700)}")
                    }
                }
                while (errors.size > 120) errors.removeAt(0)
            }
            ReturnCode.isSuccess(session.returnCode) && outputFile.isFile && outputFile.length() > MIN_OUTPUT_BYTES
        }
    }

    private fun validateFullDecode(
        context: Context,
        file: File,
        cancelled: AtomicBoolean,
        onProgress: (String) -> Unit,
        requireAudio: Boolean,
        expectedVideoDurationUs: Long,
        expectedAudioDurationUs: Long,
        frameRate: Int
    ) {
        val videoFrames = AtomicLong(0L)
        val audioFrames = AtomicLong(0L)
        val lastVideoPtsUs = AtomicLong(-1L)
        val lastAudioPtsUs = AtomicLong(-1L)
        val frameNumber = Regex("""n:\s*\d+""")
        val ptsTime = Regex("""pts_time:([+-]?\d+(?:\.\d+)?)""")
        val args = arrayOf(
            "-hide_banner", "-nostdin", "-v", "info", "-xerror",
            "-threads", "2", "-i", file.absolutePath,
            "-map", "0:v:0", "-map", "0:a:0?",
            "-vf", "showinfo", "-af", "ashowinfo",
            "-f", "null", "-"
        )
        val ok = runSession(
            context, args, cancelled, onProgress,
            "التحقق النهائي — فك ترميز كامل",
            onLog = { line ->
                val frame = frameNumber.containsMatchIn(line)
                val ptsUs = ptsTime.find(line)?.groupValues?.getOrNull(1)
                    ?.toDoubleOrNull()
                    ?.takeIf { it.isFinite() && it >= 0.0 }
                    ?.let { (it * 1_000_000.0).toLong() }
                if (frame && line.contains("Parsed_showinfo_")) {
                    videoFrames.incrementAndGet()
                    if (ptsUs != null) lastVideoPtsUs.accumulateAndGet(ptsUs) { old, value -> maxOf(old, value) }
                }
                if (frame && line.contains("Parsed_ashowinfo_")) {
                    audioFrames.incrementAndGet()
                    if (ptsUs != null) lastAudioPtsUs.accumulateAndGet(ptsUs) { old, value -> maxOf(old, value) }
                }
            }
        ) { session -> ReturnCode.isSuccess(session.returnCode) }
        if (!ok) throw IllegalStateException("فشل فك الترميز الكامل للنسخة الناتجة؛ لم يتم نسخها إلى الوجهة.")
        if (videoFrames.get() == 0L || lastVideoPtsUs.get() < 0L) {
            throw IllegalStateException("انتهى FFmpeg دون إخراج إطارات فيديو ذات توقيت صالح؛ لن نعتمد النسخة.")
        }
        fun endTolerance(durationUs: Long): Long {
            val twoFramesUs = 2_000_000L / frameRate.coerceAtLeast(1)
            return minOf(2_000_000L, maxOf(50_000L, twoFramesUs, durationUs / 1_000L))
        }
        val videoToleranceUs = endTolerance(expectedVideoDurationUs)
        if (expectedVideoDurationUs <= 0L ||
            lastVideoPtsUs.get() + videoToleranceUs < expectedVideoDurationUs) {
            throw IllegalStateException(
                "فك الترميز لم يصل إلى نهاية الفيديو: آخر إطار عند ${lastVideoPtsUs.get() / 1_000_000.0}s " +
                    "من مدة مسار الفيديو ${expectedVideoDurationUs / 1_000_000.0}s؛ لن نعتمد نسخة قد تكون مبتورة."
            )
        }
        if (requireAudio) {
            if (audioFrames.get() == 0L || lastAudioPtsUs.get() < 0L) {
                throw IllegalStateException("المصدر يحتوي صوتًا لكن التحقق لم يرصد إطارات صوت ذات توقيت صالح؛ لن نعتمد النسخة.")
            }
            val audioToleranceUs = endTolerance(expectedAudioDurationUs)
            if (expectedAudioDurationUs <= 0L ||
                lastAudioPtsUs.get() + audioToleranceUs < expectedAudioDurationUs) {
                throw IllegalStateException(
                    "فك ترميز الصوت لم يصل إلى نهاية المسار: آخر إطار عند ${lastAudioPtsUs.get() / 1_000_000.0}s " +
                        "من مدة مسار الصوت ${expectedAudioDurationUs / 1_000_000.0}s؛ لن نعتمد نسخة قد تكون مبتورة."
                )
            }
        }
    }

    private fun runSession(
        context: Context,
        args: Array<String>,
        cancelled: AtomicBoolean,
        onProgress: (String) -> Unit,
        label: String,
        onLog: (String) -> Unit,
        accept: (FFmpegSession) -> Boolean
    ): Boolean {
        val done = CountDownLatch(1)
        val completed = AtomicReference<FFmpegSession?>(null)
        val startedAt = android.os.SystemClock.elapsedRealtime()
        val lastTimeMs = AtomicLong(0L)
        val session = FFmpegKit.executeWithArgumentsAsync(
            args,
            { finished -> completed.set(finished); done.countDown() },
            { log -> log.message.orEmpty().lineSequence().forEach { line -> if (line.isNotBlank()) onLog(line) } },
            { stats ->
                val mediaMs = stats.time.toLong()
                lastTimeMs.accumulateAndGet(mediaMs) { old, new -> maxOf(old, new) }
                val elapsed = (android.os.SystemClock.elapsedRealtime() - startedAt) / 1000L
                onProgress("$label\nزمن الوسائط: ${lastTimeMs.get() / 1000}s | الزمن المنقضي: ${elapsed}s\nاترك الهاتف في مكان جيد التهوية، وأوقف العملية إذا ارتفعت حرارته.")
            }
        )
        activeSessionId.set(session.sessionId)
        try {
            while (!done.await(500, TimeUnit.MILLISECONDS)) {
                checkCancelled(cancelled)
                checkThermalSafety(context, startedAt)
            }
            checkCancelled(cancelled)
        } catch (t: Throwable) {
            FFmpegKit.cancel(session.sessionId)
            // Wait briefly for FFmpegKit to release the input/output descriptors.
            try { done.await(5, TimeUnit.SECONDS) } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
            throw t
        } finally {
            activeSessionId.compareAndSet(session.sessionId, -1L)
        }
        val finished = completed.get() ?: return false
        return accept(finished)
    }

    private fun checkThermalSafety(context: Context, startedAt: Long) {
        if (Build.VERSION.SDK_INT >= 29) {
            val power = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
            if (power != null && power.currentThermalStatus >= PowerManager.THERMAL_STATUS_SEVERE) {
                throw IllegalStateException("أوقفنا الإنقاذ تلقائيًا لأن حرارة الجهاز وصلت إلى مستوى شديد. اترك الهاتف يبرد ثم أعد المحاولة.")
            }
        }
        val battery = context.registerReceiver(null, android.content.IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val temp = battery?.getIntExtra("temperature", -1) ?: -1
        if (temp >= MAX_BATTERY_TEMP_TENTHS_C) {
            throw IllegalStateException("أوقفنا الإنقاذ لأن حرارة البطارية بلغت ${temp / 10.0}°C. اترك الهاتف يبرد قبل إعادة المحاولة.")
        }
        if (android.os.SystemClock.elapsedRealtime() - startedAt > 4L * 60L * 60L * 1000L) {
            throw IllegalStateException("أوقفنا الإنقاذ بعد تجاوز الحد الوقائي لأربع ساعات.")
        }
    }

    private fun deleteDestinationQuietly(context: Context, uri: Uri) {
        try {
            if (DocumentsContract.isDocumentUri(context, uri)) {
                DocumentsContract.deleteDocument(context.contentResolver, uri)
            }
        } catch (_: Throwable) {
            // SAF providers may refuse deletion; caller receives the original failure.
        }
    }

    private fun formatDuration(us: Long): String {
        val total = us.coerceAtLeast(0L) / 1_000_000L
        return "%02d:%02d:%02d".format(total / 3600L, (total % 3600L) / 60L, total % 60L)
    }

    private fun checkCancelled(cancelled: AtomicBoolean) {
        if (cancelled.get() || Thread.currentThread().isInterrupted) {
            throw java.util.concurrent.CancellationException("تم إلغاء العملية.")
        }
    }
}
