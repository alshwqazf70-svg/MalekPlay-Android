package com.malek.videodoctor

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.view.Surface
import java.util.Locale
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

internal fun shouldRenderSurfaceFrame(ptsUs: Long, startUs: Long, endUs: Long, codecConfig: Boolean, emptyOutput: Boolean = false): Boolean =
    !codecConfig && !emptyOutput && ptsUs >= startUs && ptsUs <= endUs

internal fun surfaceRenderVerdict(requested: Long, rendered: Long): String = when {
    requested <= 0L -> "لم تصل إطارات ضمن النطاق إلى مرحلة طلب العرض."
    rendered <= 0L -> "لم تصل أي إشارة اكتمال عرض من Surface رغم طلب عرض الإطارات؛ تحقق من توافق المفكك والجهاز."
    rendered < requested -> "وصلت إشارات عرض لبعض الإطارات فقط؛ توجد فجوة بين طلبات العرض وإشعارات Surface أو أن بعض الإشعارات تأخرت."
    rendered > requested -> "عدد إشعارات العرض تجاوز عدد طلبات العرض؛ توجد حالة عدم تطابق في العدّ ويجب عدم اعتبار الاختبار ناجحًا."
    else -> "تطابق عدد إشعارات اكتمال العرض مع عدد طلبات العرض المسجلة."
}

object SurfaceRenderDiagnostics {
    private const val WAIT_US = 10_000L
    private const val MAX_WALL_MS = 600_000L
    private const val MAX_IDLE_MS = 45_000L
    private const val SETTLE_MS = 2_500L

    fun scan(context: Context, uri: Uri, surface: Surface, startUs: Long, endUs: Long,
             cancelled: AtomicBoolean, onProgress: (String) -> Unit): String {
        if (startUs < 0L || endUs <= startUs) return "نطاق الفحص غير صالح."
        if (Build.VERSION.SDK_INT < 23) return "اختبار إشعارات العرض يتطلب Android 6.0 أو أحدث."
        if (!surface.isValid) return "سطح العرض غير صالح أو لم يجهز بعد."

        var metadata: MediaExtractor? = null
        var extractor: MediaExtractor? = null
        var codec: MediaCodec? = null
        var started = false
        val requests = AtomicLong(0L)
        val rendered = AtomicLong(0L)
        val lastRenderedPts = AtomicLong(-1L)
        val previousCallbackNs = AtomicLong(-1L)
        val largestGapNs = AtomicLong(0L)
        var track = -1
        var mime = "غير معروف"
        var codecName = "غير معروف"
        var actualEndUs = endUs
        var samplesFed = 0L
        var inputSamplesQueued = 0L
        var preroll = 0L
        var postroll = 0L
        var minInputPtsUs = Long.MAX_VALUE
        var maxInputPtsUs = Long.MIN_VALUE
        var outputBuffers = 0L
        var emptyOutputBuffers = 0L
        var codecConfigBuffers = 0L
        var eosObserved = false
        var eosOutputPtsUs = -1L
        var firstInputPts = -1L
        var lastInputPts = -1L
        var lastOutputPts = -1L
        var maxRequestedPtsUs = Long.MIN_VALUE
        val startClock = SystemClock.elapsedRealtime()
        var lastActivity = startClock
        var lastThermalCheck = startClock

        fun checkActive() {
            if (cancelled.get() || Thread.currentThread().isInterrupted) throw CancellationException()
            val now = SystemClock.elapsedRealtime()
            if (now - startClock > MAX_WALL_MS) throw IllegalStateException("تجاوز الاختبار الحد الوقائي البالغ 10 دقائق.")
            if (now - lastActivity > MAX_IDLE_MS) throw IllegalStateException("لم يحدث تقدم لمدة 45 ثانية؛ أوقفنا الاختبار.")
            if (Build.VERSION.SDK_INT >= 29 && now - lastThermalCheck >= 2_000L) {
                lastThermalCheck = now
                val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
                if (pm != null && pm.currentThermalStatus >= PowerManager.THERMAL_STATUS_SEVERE)
                    throw IllegalStateException("أوقف الاختبار لحماية الهاتف من الحرارة الشديدة.")
            }
        }

        try {
            metadata = MediaExtractor()
            context.contentResolver.openFileDescriptor(uri, "r")?.use { metadata.setDataSource(it.fileDescriptor) }
                ?: throw IllegalStateException("تعذر فتح ملف الفيديو.")
            var videoFormat: MediaFormat? = null
            var durationUs = -1L
            for (i in 0 until metadata.trackCount) {
                val candidate = metadata.getTrackFormat(i)
                val candidateMime = candidate.getString(MediaFormat.KEY_MIME) ?: continue
                if (candidateMime.startsWith("video/")) {
                    track = i
                    mime = candidateMime
                    videoFormat = candidate
                    if (candidate.containsKey(MediaFormat.KEY_DURATION)) durationUs = candidate.getLong(MediaFormat.KEY_DURATION)
                    break
                }
            }
            if (track < 0 || videoFormat == null) return "لم يتم العثور على مسار فيديو قابل للاختبار."
            if (durationUs > 0L) {
                if (startUs >= durationUs) return "بداية النطاق تتجاوز مدة الفيديو."
                actualEndUs = minOf(endUs, durationUs)
            }
            if (actualEndUs <= startUs) return "النطاق المحدد لا يحتوي على إطارات."

            checkActive()
            extractor = MediaExtractor()
            context.contentResolver.openFileDescriptor(uri, "r")?.use { extractor.setDataSource(it.fileDescriptor) }
                ?: throw IllegalStateException("تعذر إعادة فتح ملف الفيديو.")
            extractor.selectTrack(track)
            extractor.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)

            codec = MediaCodec.createDecoderByType(mime)
            codecName = codec.name
            codec.configure(videoFormat, surface, null, 0)
            codec.setOnFrameRenderedListener({ _, ptsUs, nanoTime ->
                if (ptsUs >= startUs && ptsUs <= actualEndUs) {
                    rendered.incrementAndGet()
                    lastRenderedPts.set(ptsUs)
                    val previous = previousCallbackNs.getAndSet(nanoTime)
                    if (previous > 0L && nanoTime > previous) {
                        val gap = nanoTime - previous
                        var old = largestGapNs.get()
                        while (gap > old && !largestGapNs.compareAndSet(old, gap)) old = largestGapNs.get()
                    }
                }
            }, Handler(Looper.getMainLooper()))
            codec.start()
            started = true

            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            var lastProgress = startClock
            while (!outputDone) {
                checkActive()
                var didWork = false
                if (!inputDone) {
                    val inIndex = codec.dequeueInputBuffer(WAIT_US)
                    if (inIndex >= 0) {
                        val pts = extractor.sampleTime
                        val flags = extractor.sampleFlags
                        val sync = (flags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0
                        if ((flags and MediaExtractor.SAMPLE_FLAG_ENCRYPTED) != 0)
                            throw IllegalStateException("مسار الفيديو مشفر/DRM ولا يمكن فحصه دون فك تشفير معتمد.")
                        if (shouldStopBeforeSample(mime, pts, actualEndUs, sync)) {
                            codec.queueInputBuffer(inIndex, 0, 0, if (samplesFed > 0L) lastInputPts else actualEndUs,
                                MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            val buffer = codec.getInputBuffer(inIndex) ?: throw IllegalStateException("تعذر الوصول إلى مخزن الإدخال.")
                            buffer.clear()
                            val size = extractor.readSampleData(buffer, 0)
                            if (size < 0) {
                                codec.queueInputBuffer(inIndex, 0, 0, if (samplesFed > 0L) lastInputPts else actualEndUs,
                                    MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputDone = true
                            } else {
                                if (pts >= 0L) {
                                    minInputPtsUs = minOf(minInputPtsUs, pts)
                                    maxInputPtsUs = maxOf(maxInputPtsUs, pts)
                                }
                                when {
                                    pts < startUs -> preroll++
                                    pts > actualEndUs -> postroll++
                                    else -> { samplesFed++; if (firstInputPts < 0L) firstInputPts = pts; lastInputPts = pts }
                                }
                                codec.queueInputBuffer(inIndex, 0, size, pts,
                                    if (sync) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
                                inputSamplesQueued++
                                extractor.advance()
                            }
                        }
                        didWork = true
                    }
                }
                val outIndex = codec.dequeueOutputBuffer(info, WAIT_US)
                when {
                    outIndex >= 0 -> {
                        outputBuffers++
                        val eos = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                        val config = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                        if (config) codecConfigBuffers++
                        if (info.size == 0 && !config) emptyOutputBuffers++
                        if (eos) {
                            eosObserved = true
                            eosOutputPtsUs = info.presentationTimeUs
                        }
                        // An empty EOS marker is a control signal, not a decoded picture.
                        // EOS may still accompany a non-empty final frame, which must render.
                        val emptyOutput = info.size == 0
                        val render = shouldRenderSurfaceFrame(info.presentationTimeUs, startUs, actualEndUs, config, emptyOutput)
                        if (render) {
                            requests.incrementAndGet()
                            lastOutputPts = info.presentationTimeUs
                            maxRequestedPtsUs = maxOf(maxRequestedPtsUs, info.presentationTimeUs)
                        }
                        codec.releaseOutputBuffer(outIndex, render)
                        if (eos) outputDone = true
                        didWork = true
                    }
                    outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> didWork = true
                }
                if (didWork) lastActivity = SystemClock.elapsedRealtime()
                val now = SystemClock.elapsedRealtime()
                if (now - lastProgress >= 2_000L) {
                    lastProgress = now
                    onProgress("Surface: input=" + samplesFed + ", render requests=" + requests.get() +
                        ", rendered callbacks=" + rendered.get() + ", codec=" + codecName)
                }
            }

            val settleUntil = SystemClock.elapsedRealtime() + SETTLE_MS
            while (SystemClock.elapsedRealtime() < settleUntil && rendered.get() < requests.get()) {
                if (cancelled.get() || Thread.currentThread().isInterrupted) break
                Thread.sleep(50L)
            }
            val elapsed = (SystemClock.elapsedRealtime() - startClock).coerceAtLeast(1L)
            val requested = requests.get()
            val renderedCount = rendered.get()
            return buildString {
                append("اختبار عرض الفيديو على SurfaceView\n")
                append("الملف الأصلي: قراءة فقط؛ لم تتم الكتابة أو إعادة الترميز.\n")
                append("مسار الفيديو: ").append(track).append(" (").append(mime).append(")\n")
                append("المفكك: ").append(codecName).append("\n")
                append("النطاق: ").append(time(startUs)).append(" إلى ").append(time(actualEndUs)).append("\n")
                append("عينات الفيديو المرسلة ضمن النطاق: ").append(samplesFed).append("\n")
                append("إجمالي عينات الإدخال المرسلة فعليًا: ").append(inputSamplesQueued).append("\n")
                append("أدنى/أعلى PTS لعينات الإدخال (بما فيها عينات GOP الإضافية): ")
                    .append(if (minInputPtsUs == Long.MAX_VALUE) "غير متاح" else time(minInputPtsUs))
                    .append(" إلى ").append(if (maxInputPtsUs == Long.MIN_VALUE) "غير متاح" else time(maxInputPtsUs)).append("\n")
                append("عينات ما قبل البداية: ").append(preroll).append("\n")
                append("عينات ما بعد النهاية لإكمال GOP: ").append(postroll).append("\n")
                append("مخازن إخراج المفكك: ").append(outputBuffers).append("\n")
                append("مخازن إخراج فارغة: ").append(emptyOutputBuffers).append("\n")
                append("مخازن إعداد الترميز: ").append(codecConfigBuffers).append("\n")
                append("استُلمت علامة EOS من المفكك: ").append(if (eosObserved) "نعم" else "لا")
                    .append(if (eosObserved) " | PTS=" + time(eosOutputPtsUs) else "").append("\n")
                append("طلبات تسليم الإطارات إلى Surface: ").append(requested).append("\n")
                append("إشعارات اكتمال العرض من MediaCodec: ").append(renderedCount).append("\n")
                append("أول PTS لعينة الإدخال ضمن النطاق: ").append(time(firstInputPts)).append("\n")
                append("آخر PTS طُلب عرضه على Surface: ").append(time(lastOutputPts)).append("\n")
                append("أعلى PTS طُلب عرضه على Surface: ").append(if (maxRequestedPtsUs == Long.MIN_VALUE) "غير متاح" else time(maxRequestedPtsUs)).append("\n")
                append("آخر PTS تلقى إشعار اكتمال العرض: ").append(time(lastRenderedPts.get())).append("\n")
                append("أكبر فجوة بين إشعارات العرض: ").append(String.format(Locale.US, "%.3f ms", largestGapNs.get() / 1_000_000.0)).append("\n")
                append("زمن الاختبار: ").append(String.format(Locale.US, "%.2f ثانية", elapsed / 1000.0)).append("\n")
                append("التقييم: ").append(surfaceRenderVerdict(requested, renderedCount)).append("\n")
                append("تنبيه: إشعار MediaCodec يثبت اكتمال العرض عبر Surface وفق واجهة النظام، لكنه لا يثبت ما ظهر فعليًا على لوحة الشاشة ولا يختبر مسار الرسم الخاص بمشغل MalekPlayer.")
            }
        } catch (_: CancellationException) {
            return "أُلغي اختبار Surface. الملف الأصلي لم يتغير."
        } catch (t: Throwable) {
            return "تعذر إكمال اختبار Surface: " + describe(t) +
                "\nطلبات العرض: " + requests.get() +
                "\nإشعارات العرض: " + rendered.get() +
                "\nآخر PTS تلقى إشعار عرض: " + time(lastRenderedPts.get()) +
                "\nالملف الأصلي لم يتغير."
        } finally {
            if (started) try { codec?.stop() } catch (_: Throwable) {}
            try { codec?.release() } catch (_: Throwable) {}
            try { extractor?.release() } catch (_: Throwable) {}
            try { metadata?.release() } catch (_: Throwable) {}
        }
    }

    private fun time(us: Long): String {
        if (us < 0L) return "غير متاح"
        val sec = us / 1_000_000L
        return String.format(Locale.US, "%02d:%02d.%03d", sec / 60L, sec % 60L, (us % 1_000_000L) / 1_000L)
    }

    private fun describe(t: Throwable): String {
        if (t is MediaCodec.CodecException) return "CodecException: " + (t.message ?: "خطأ مفكك الترميز") +
            "\ndiagnosticInfo=" + t.diagnosticInfo + "\nerrorCode=" + t.errorCode +
            "\nrecoverable=" + t.isRecoverable + "\ntransient=" + t.isTransient
        return t.javaClass.simpleName + ": " + (t.message ?: "خطأ غير معروف")
    }
}
