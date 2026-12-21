package com.malek.videodoctor

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.SystemClock
import android.os.Build
import android.os.PowerManager
import java.util.Locale
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max

/**
 * Decide whether the extractor has crossed a safe end boundary.
 * Video decode-order samples can carry reordered presentation timestamps (B-frames),
 * so only a later sync sample proves the preceding GOP has been submitted.
 */
internal fun shouldStopBeforeSample(mime: String, samplePtsUs: Long, endUs: Long, isSyncSample: Boolean): Boolean {
    return samplePtsUs < 0L || (samplePtsUs > endUs && (!mime.startsWith("video/") || isSyncSample))
}

/** Flags a decoder that accepts samples through the requested end but emits no decoded
 * frame timestamps near that end. EOS control-buffer timestamps are deliberately excluded. */
internal fun decoderCoverageWarning(inputMaxPtsUs: Long, decodedOutputMaxPtsUs: Long, endUs: Long,
                                    toleranceUs: Long = 1_000_000L): Boolean {
    return inputMaxPtsUs >= endUs - toleranceUs &&
        (decodedOutputMaxPtsUs < 0L || decodedOutputMaxPtsUs < endUs - toleranceUs)
}

internal fun bothTracksStopEarly(
    videoInputMaxPtsUs: Long, videoOutputMaxPtsUs: Long,
    audioInputMaxPtsUs: Long, audioOutputMaxPtsUs: Long,
    endUs: Long, toleranceUs: Long = 1_000_000L
): Boolean {
    return videoInputMaxPtsUs >= endUs - toleranceUs &&
        audioInputMaxPtsUs >= endUs - toleranceUs &&
        (videoOutputMaxPtsUs < 0L || videoOutputMaxPtsUs < endUs - toleranceUs) &&
        (audioOutputMaxPtsUs < 0L || audioOutputMaxPtsUs < endUs - toleranceUs)
}

/**
 * Read-only decoder diagnostics. The selected source is opened in read-only mode
 * and is never rewritten. This checks decoder output timing, not visual pixel quality.
 */
object DecodeDiagnostics {
    private data class TrackProgress(val inputMaxPtsUs: Long, val outputMaxPtsUs: Long, val eosObserved: Boolean)
    private class ThermalAbortException(message: String) : IllegalStateException(message)

    private const val DEQUEUE_TIMEOUT_US = 10_000L
    private const val MAX_TRACK_WALL_MS = 10L * 60L * 1000L
    private const val MAX_IDLE_MS = 45_000L
    private const val PROGRESS_SAMPLE_STEP = 750L

    fun scan(
        context: Context,
        uri: Uri,
        startUs: Long,
        endUs: Long,
        cancelled: AtomicBoolean,
        onProgress: (String) -> Unit
    ): String {
        if (startUs < 0L || endUs <= startUs) return "نطاق الفحص غير صالح."
        val metadata = MediaExtractor()
        try {
            checkCancelled(cancelled)
            context.contentResolver.openFileDescriptor(uri, "r")!!.use {
                metadata.setDataSource(it.fileDescriptor)
            }
            val tracks = mutableListOf<Triple<Int, String, MediaFormat>>()
            var longestDurationUs = 0L
            for (i in 0 until metadata.trackCount) {
                checkCancelled(cancelled)
                val format = metadata.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("video/") || mime.startsWith("audio/")) {
                    tracks += Triple(i, mime, format)
                    if (format.containsKey(MediaFormat.KEY_DURATION)) {
                        longestDurationUs = max(longestDurationUs, format.getLong(MediaFormat.KEY_DURATION))
                    }
                }
            }
            if (tracks.isEmpty()) return "لم يتم العثور على مسارات صوت أو فيديو."
            if (longestDurationUs > 0L && startUs >= longestDurationUs) {
                return "بداية النطاق تتجاوز مدة الملف. مدة المسارات: ${time(longestDurationUs)}."
            }
            val effectiveEndUs = if (longestDurationUs > 0L) minOf(endUs, longestDurationUs) else endUs
            if (effectiveEndUs <= startUs) return "النطاق المحدد لا يحتوي على بيانات قابلة للفحص."

            val report = StringBuilder()
            report.append("فحص فك الترميز وتحليل التوقيت: ").append(time(startUs))
                .append(" إلى ").append(time(effectiveEndUs)).append("\n")
            report.append("الملف الأصلي للقراءة فقط؛ لم تتم كتابة أي بيانات عليه.\n")
            report.append("عدد المسارات الصوتية/المرئية: ").append(tracks.size).append("\n\n")
            val trackProgress = mutableMapOf<Int, TrackProgress>()
            for ((index, mime, format) in tracks) {
                checkCancelled(cancelled)
                onProgress("تحليل المسار $index ($mime) من ${time(startUs)} إلى ${time(effectiveEndUs)}")
                report.append(decodeTrack(context, uri, index, mime, format, startUs, effectiveEndUs, cancelled, onProgress, trackProgress))
                    .append("\n\n")
            }
            val videoTrack = tracks.firstOrNull { it.second.startsWith("video/") }
            val audioTrack = tracks.firstOrNull { it.second.startsWith("audio/") }
            if (videoTrack != null && audioTrack != null) {
                val videoProgress = trackProgress[videoTrack.first]
                val audioProgress = trackProgress[audioTrack.first]
                report.append("مقارنة نهاية فك الترميز بين الصوت والصورة:\n")
                if (videoProgress != null && audioProgress != null) {
                    report.append("أعلى PTS مفكوك للفيديو: ").append(time(videoProgress.outputMaxPtsUs)).append("\n")
                    report.append("أعلى PTS مفكوك للصوت: ").append(time(audioProgress.outputMaxPtsUs)).append("\n")
                    if (videoProgress.outputMaxPtsUs >= 0L && audioProgress.outputMaxPtsUs >= 0L) {
                        val deltaUs = kotlin.math.abs(videoProgress.outputMaxPtsUs - audioProgress.outputMaxPtsUs)
                        report.append("الفارق بين نهايتي الإخراج: ").append(String.format(Locale.US, "%.3f ms", deltaUs / 1000.0)).append("\n")
                    } else {
                        report.append("تعذر حساب الفارق؛ أحد المسارين لم ينتج PTS إخراج صالحًا.\n")
                    }
                    if (bothTracksStopEarly(videoProgress.inputMaxPtsUs, videoProgress.outputMaxPtsUs,
                            audioProgress.inputMaxPtsUs, audioProgress.outputMaxPtsUs, effectiveEndUs)) {
                        report.append("الاستنتاج: وصل إدخال المسارين قرب نهاية النطاق، لكن إخراج المسارين توقف مبكرًا أو لم ينتج PTS صالحًا؛ هذا نمط مشترك يستحق فحص مصدر البيانات أو سلوك المفككين، ولا يثبت وحده تلف الملف.\n")
                    }
                } else {
                    report.append("تعذر إجراء مقارنة مكتملة؛ أحد المسارين لم ينتج ملخص توقيت صالحًا.\n")
                }
                report.append("\n")
            }
            report.append("كيفية قراءة التقرير:\n")
            report.append("- مخازن الإخراج تعني أن المفكك أعاد بيانات؛ ولا تثبت وحدها أن الصورة سليمة.\n")
            report.append("- فجوات التوقيت الكبيرة أو التوقيتات الصفرية/المكررة/المتراجعة تستحق التحقيق، لكنها ليست وحدها إثباتًا لفساد الملف.\n")
            report.append("- الفحص لا يعرض الإطارات على الشاشة ولا يقيس نجاح Surface/renderer في المشغل.")
            return report.toString()
        } catch (_: CancellationException) {
            return "أُلغي الفحص بناءً على طلبك.\nالملف الأصلي لم يتم تعديله."
        } catch (thermal: ThermalAbortException) {
            return "أوقفنا الفحص تلقائيًا لحماية الهاتف من الحرارة المرتفعة.\n" + (thermal.message ?: "") + "\nالملف الأصلي لم يتم تعديله."
        } catch (t: Throwable) {
            return "تعذر بدء الفحص: " + describeError(t)
        } finally {
            try { metadata.release() } catch (_: Throwable) {}
        }
    }

    private fun decodeTrack(
        context: Context,
        uri: Uri,
        trackIndex: Int,
        mime: String,
        sourceFormat: MediaFormat,
        startUs: Long,
        endUs: Long,
        cancelled: AtomicBoolean,
        onProgress: (String) -> Unit,
        trackProgress: MutableMap<Int, TrackProgress>
    ): String {
        var extractor: MediaExtractor? = null
        var codec: MediaCodec? = null
        var samplesFed = 0L
        var prerollSamples = 0L
        var postrollSamples = 0L
        var outputBuffers = 0L
        var eosBuffersWithData = 0L
        var nonEmptyOutputBuffers = 0L
        var nonEmptyOutputsInRange = 0L
        var decodedBytesTotal = 0L
        var decodedBytesInRange = 0L
        var outputInRange = 0L
        var zeroPtsOutputs = 0L
        var firstInputUs = -1L
        var lastInputUs = -1L
        var firstOutputUs = -1L
        var lastOutputUs = -1L
        var minOutputUs = Long.MAX_VALUE
        var maxOutputUs = Long.MIN_VALUE
        var minAnyDecodedOutputUs = Long.MAX_VALUE
        var maxAnyDecodedOutputUs = Long.MIN_VALUE
        var decodedOutputsBeforeRange = 0L
        var decodedOutputsAfterRange = 0L
        var inputSamplesQueued = 0L
        var inputLargestGapUs = 0L
        var outputLargestGapUs = 0L
        var inputRegressions = 0L
        var outputRegressions = 0L
        var inputDuplicates = 0L
        var outputDuplicates = 0L
        var codecName = "غير معروف"
        var outputFormatDescription = "لم يبلّغ المفكك عن صيغة إخراج جديدة"
        val outputDeltas = ArrayList<Long>(4096)
        val startedAt = SystemClock.elapsedRealtime()
        var lastActivityAt = startedAt
        var lastProgressAt = startedAt
        var lastThermalCheckAt = startedAt
        var previousInputUs = -1L
        var previousOutputUs = -1L
        var minInputPtsUs = Long.MAX_VALUE
        var maxInputPtsUs = Long.MIN_VALUE
        var eosQueued = false
        var eosObserved = false
        var eosOutputPtsUs = -1L
        var emptyOutputBuffers = 0L
        var codecConfigBuffers = 0L

        try {
            extractor = MediaExtractor()
            context.contentResolver.openFileDescriptor(uri, "r")!!.use {
                extractor.setDataSource(it.fileDescriptor)
            }
            extractor.selectTrack(trackIndex)
            // Decode from the previous sync sample so inter-frame references are available.
            extractor.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            codec = MediaCodec.createDecoderByType(mime)
            codecName = codec.name
            codec.configure(sourceFormat, null, null, 0)
            codec.start()

            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            while (!outputDone) {
                checkCancelled(cancelled)
                val now = SystemClock.elapsedRealtime()
                if (now - startedAt > MAX_TRACK_WALL_MS) {
                    throw IllegalStateException("تجاوز المسار الحد الوقائي البالغ 10 دقائق.")
                }
                if (now - lastActivityAt > MAX_IDLE_MS) {
                    throw IllegalStateException("لم يحدث أي تقدم لمدة 45 ثانية؛ أوقفنا الفحص لتجنب التعليق.")
                }
                if (Build.VERSION.SDK_INT >= 29 && now - lastThermalCheckAt >= 2_000L) {
                    lastThermalCheckAt = now
                    val powerManager = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
                    if (powerManager != null && powerManager.currentThermalStatus >= PowerManager.THERMAL_STATUS_SEVERE) {
                        throw ThermalAbortException("وصلت حالة الحرارة إلى مستوى شديد؛ اترك الهاتف يبرد ثم أعد المحاولة.")
                    }
                }
                var didWork = false

                if (!inputDone) {
                    val inputIndex = codec.dequeueInputBuffer(DEQUEUE_TIMEOUT_US)
                    if (inputIndex >= 0) {
                        val inputBuffer = codec.getInputBuffer(inputIndex)
                            ?: throw IllegalStateException("تعذر الوصول إلى مخزن إدخال المفكك")
                        inputBuffer.clear()
                        val samplePts = extractor.sampleTime
                        val sampleFlags = extractor.sampleFlags
                        val isSyncSample = (sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0
                        // Video samples are commonly returned in decode order. B-frame
                        // presentation timestamps can cross the requested end before all
                        // pictures belonging to the interval have been submitted. For video,
                        // stop only at the next sync sample beyond the end; for audio, PTS
                        // ordering is normally monotonic and no video-style reordering applies.
                        val reachedSafeBoundary = shouldStopBeforeSample(mime, samplePts, endUs, isSyncSample)
                        val sampleSize = if (!reachedSafeBoundary) {
                            extractor.readSampleData(inputBuffer, 0)
                        } else {
                            -1
                        }
                        if (sampleSize < 0) {
                            val eosPts = if (lastInputUs >= 0L) lastInputUs else endUs
                            codec.queueInputBuffer(inputIndex, 0, 0, eosPts, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            eosQueued = true
                            inputDone = true
                        } else {
                            if (samplePts >= 0L) {
                                minInputPtsUs = minOf(minInputPtsUs, samplePts)
                                maxInputPtsUs = maxOf(maxInputPtsUs, samplePts)
                            }
                            if (samplePts < startUs) {
                                prerollSamples++
                            } else if (samplePts > endUs) {
                                postrollSamples++
                            } else {
                                if (firstInputUs < 0L) firstInputUs = samplePts
                                if (previousInputUs >= 0L) {
                                    val delta = samplePts - previousInputUs
                                    when {
                                        delta < 0L -> inputRegressions++
                                        delta == 0L -> inputDuplicates++
                                        else -> inputLargestGapUs = max(inputLargestGapUs, delta)
                                    }
                                }
                                previousInputUs = samplePts
                                lastInputUs = samplePts
                                samplesFed++
                            }
                            if ((sampleFlags and MediaExtractor.SAMPLE_FLAG_ENCRYPTED) != 0) {
                                throw IllegalStateException("يحتوي المسار على عينات مشفرة/DRM؛ لا يمكن فحصها دون مفاتيح وفك تشفير معتمد.")
                            }
                            val codecInputFlags = if (isSyncSample) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                            codec.queueInputBuffer(inputIndex, 0, sampleSize, samplePts, codecInputFlags)
                            inputSamplesQueued++
                            if (!extractor.advance()) {
                                // The next loop iteration queues EOS using the last valid PTS.
                            }
                            didWork = true
                            val progressNow = SystemClock.elapsedRealtime()
                            if (samplesFed > 0L && (samplesFed % PROGRESS_SAMPLE_STEP == 0L ||
                                    progressNow - lastProgressAt >= 2_000L)) {
                                lastProgressAt = progressNow
                                onProgress("المسار $trackIndex: $samplesFed عينة ضمن النطاق؛ آخر إدخال ${time(lastInputUs)}؛ المفكك $codecName")
                            }
                        }
                        didWork = true
                    }
                }

                val outputIndex = codec.dequeueOutputBuffer(info, DEQUEUE_TIMEOUT_US)
                when {
                    outputIndex >= 0 -> {
                        outputBuffers++
                        val pts = info.presentationTimeUs
                        val eos = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                        val codecConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                        val hasDecodedData = !codecConfig && info.size > 0
                        if (eos) {
                            eosObserved = true
                            eosOutputPtsUs = pts
                        }
                        if (codecConfig) codecConfigBuffers++
                        if (!codecConfig && info.size == 0) emptyOutputBuffers++
                        if (hasDecodedData) {
                            if (eos) eosBuffersWithData++
                            if (pts == 0L) zeroPtsOutputs++
                            nonEmptyOutputBuffers++
                            decodedBytesTotal += info.size.toLong()
                            minAnyDecodedOutputUs = minOf(minAnyDecodedOutputUs, pts)
                            maxAnyDecodedOutputUs = maxOf(maxAnyDecodedOutputUs, pts)
                            if (pts < startUs) decodedOutputsBeforeRange++
                            if (pts > endUs) decodedOutputsAfterRange++
                        }
                        // EOS may be attached to the final non-empty decoded frame.
                        // Count that frame, but never count an empty EOS marker as a picture.
                        if (!codecConfig && pts in startUs..endUs) {
                            outputInRange++
                            if (hasDecodedData) {
                                nonEmptyOutputsInRange++
                                decodedBytesInRange += info.size.toLong()
                                if (firstOutputUs < 0L) firstOutputUs = pts
                                minOutputUs = minOf(minOutputUs, pts)
                                maxOutputUs = maxOf(maxOutputUs, pts)
                                if (previousOutputUs >= 0L) {
                                    val delta = pts - previousOutputUs
                                    when {
                                        delta < 0L -> outputRegressions++
                                        delta == 0L -> outputDuplicates++
                                        else -> {
                                            outputLargestGapUs = max(outputLargestGapUs, delta)
                                            if (outputDeltas.size < 100_000) outputDeltas.add(delta)
                                        }
                                    }
                                }
                                previousOutputUs = pts
                                lastOutputUs = pts
                            }
                        }
                        try {
                            codec.releaseOutputBuffer(outputIndex, false)
                        } finally {
                            if (eos) outputDone = true
                        }
                        didWork = true
                    }
                    outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        outputFormatDescription = describeFormat(codec.outputFormat)
                        didWork = true
                    }
                }
                if (didWork) lastActivityAt = SystemClock.elapsedRealtime()
            }

            if (samplesFed == 0L || outputBuffers == 0L || nonEmptyOutputsInRange == 0L) {
                throw IllegalStateException("لم ينتج المفكك بيانات إخراج غير فارغة داخل النطاق؛ لا يمكن اعتبار الفحص ناجحًا لهذا المسار.")
            }
            val elapsedMs = (SystemClock.elapsedRealtime() - startedAt).coerceAtLeast(1L)
            val medianDeltaUs = median(outputDeltas)
            val suspiciousGapUs = if (medianDeltaUs > 0L) max(500_000L, medianDeltaUs * 5L) else 1_000_000L
            val suspiciousGaps = if (medianDeltaUs > 0L) outputDeltas.count { it > suspiciousGapUs } else 0
            val kind = if (mime.startsWith("video/")) "مسار الفيديو" else "مسار الصوت"

            trackProgress[trackIndex] = TrackProgress(maxInputPtsUs, maxOutputUs, eosObserved)
            return buildString {
                append(kind).append(" (").append(mime).append(")\n")
                append("المفكك: ").append(codecName).append("\n")
                append("صيغة الإخراج التي أبلغ عنها المفكك: ").append(outputFormatDescription).append("\n")
                append("عينات الإدخال ضمن النطاق: ").append(samplesFed).append("\n")
                append("إجمالي عينات الإدخال التي أُرسلت فعليًا إلى المفكك: ").append(inputSamplesQueued).append("\n")
                append("أدنى/أعلى PTS لعينات الإدخال (كل العينات): ")
                    .append(if (minInputPtsUs == Long.MAX_VALUE) "غير متاح" else time(minInputPtsUs))
                    .append(" إلى ").append(if (maxInputPtsUs == Long.MIN_VALUE) "غير متاح" else time(maxInputPtsUs)).append("\n")
                append("عينات ما قبل نقطة البداية (تهيئة المراجع): ").append(prerollSamples).append("\n")
                append("عينات ما بعد نهاية النطاق (إعادة ترتيب إطارات الفيديو): ").append(postrollSamples).append("\n")
                append("مخازن الإخراج الكلية (بما فيها EOS): ").append(outputBuffers).append("\n")
                append("مخازن إخراج فارغة (بما فيها علامة EOS الفارغة): ").append(emptyOutputBuffers).append("\n")
                append("مخازن إعداد الترميز: ").append(codecConfigBuffers).append("\n")
                append("تم إرسال EOS إلى المفكك: ").append(if (eosQueued) "نعم" else "لا").append("\n")
                append("استُلمت علامة EOS من المفكك: ").append(if (eosObserved) "نعم" else "لا")
                    .append(if (eosObserved) " | PTS=" + time(eosOutputPtsUs) else "").append("\n")
                append("مخازن EOS التي حملت بيانات فعلية: ").append(eosBuffersWithData).append("\n")
                append("مخازن الإخراج ذات PTS داخل النطاق: ").append(outputInRange).append("\n")
                append("مخازن الإخراج غير الفارغة (كل التوقيتات): ").append(nonEmptyOutputBuffers).append("\n")
                append("مخازن الإخراج غير الفارغة داخل النطاق: ").append(nonEmptyOutputsInRange).append("\n")
                append("مخرجات مفكوكة غير فارغة قبل النطاق/بعده: ").append(decodedOutputsBeforeRange)
                    .append(" / ").append(decodedOutputsAfterRange).append("\n")
                append("أدنى/أعلى PTS لجميع المخرجات المفكوكة غير الفارغة: ")
                    .append(if (minAnyDecodedOutputUs == Long.MAX_VALUE) "غير متاح" else time(minAnyDecodedOutputUs))
                    .append(" إلى ").append(if (maxAnyDecodedOutputUs == Long.MIN_VALUE) "غير متاح" else time(maxAnyDecodedOutputUs)).append("\n")
                append("حجم البيانات الخام لكل المخرجات: ").append(decodedBytesTotal / 1024L).append(" KiB\n")
                append("حجم البيانات الخام داخل النطاق: ").append(decodedBytesInRange / 1024L).append(" KiB\n")
                append("أول توقيت إدخال ضمن النطاق: ").append(time(firstInputUs)).append("\n")
                append("آخر توقيت إدخال ضمن النطاق: ").append(time(lastInputUs)).append("\n")
                append("أول توقيت إخراج ضمن النطاق: ").append(time(firstOutputUs)).append("\n")
                append("آخر توقيت إخراج ضمن النطاق: ").append(time(lastOutputUs)).append("\n")
                append("أعلى PTS لإطار مفكوك داخل النطاق: ").append(if (maxOutputUs == Long.MIN_VALUE) "غير متاح" else time(maxOutputUs)).append("\n")
                append("مدى توقيتات الإخراج: ").append(if (minOutputUs == Long.MAX_VALUE) "غير متاح" else time(minOutputUs))
                    .append(" إلى ").append(if (maxOutputUs == Long.MIN_VALUE) "غير متاح" else time(maxOutputUs)).append("\n")
                append("مخرجات بتوقيت صفري (PTS=0): ").append(zeroPtsOutputs).append("\n")
                append("أكبر قفزة موجبة بين PTS لعينات الإدخال حسب ترتيب المستخرج (ليست فجوة عرض مؤكدة): ").append(timeDelta(inputLargestGapUs)).append("\n")
                append("أكبر قفزة موجبة بين PTS لمخرجات المفكك حسب ترتيب تسليمها (ليست فجوة عرض مؤكدة): ").append(timeDelta(outputLargestGapUs)).append("\n")
                append("وسيط الفاصل بين توقيتات الإخراج: ").append(timeDelta(medianDeltaUs)).append("\n")
                append("قفزات PTS موجبة في ترتيب تسليم المفكك أكبر من العتبة الإحصائية ").append(timeDelta(suspiciousGapUs)).append(": ").append(suspiciousGaps).append("\n")
                append("توقيتات إدخال مكررة/متراجعة: ").append(inputDuplicates).append(" / ").append(inputRegressions).append("\n")
                append("توقيتات إخراج مكررة/متراجعة: ").append(outputDuplicates).append(" / ").append(outputRegressions).append("\n")
                append("زمن الفحص لهذا المسار: ").append(elapsedMs / 1000.0).append(" ثانية\n")
                if (nonEmptyOutputsInRange == 0L) {
                    append("تحذير: لم ينتج المفكك أي مخزن غير فارغ داخل النطاق؛ لا تعتبر هذا المسار فحصًا ناجحًا للبيانات المرئية.\n")
                }
                if (decoderCoverageWarning(maxInputPtsUs, maxOutputUs, endUs)) {
                    append("تحذير مهم: وصلت عينات الإدخال إلى نهاية النطاق تقريبًا، لكن آخر PTS لإطار مفكوك بقي بعيدًا عن نهاية النطاق. هذا يشير إلى نقص تغطية الإخراج أو توقف مبكر داخل المفكك، رغم عدم وقوع استثناء.")
                } else if (!eosObserved) {
                    append("تحذير: انتهى مسار الفحص دون رصد علامة EOS من المفكك؛ لا يمكن اعتبار اكتمال التدفق مؤكدًا.")
                } else {
                    append("النتيجة: رُصدت علامة EOS ووصل إخراج الإطارات إلى نهاية النطاق تقريبًا. هذا لا يثبت سلامة كل إطار بصريًا.")
                }
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (thermal: ThermalAbortException) {
            throw thermal
        } catch (t: Throwable) {
            trackProgress[trackIndex] = TrackProgress(maxInputPtsUs, maxOutputUs, eosObserved)
            return buildString {
                append(if (mime.startsWith("video/")) "مسار الفيديو" else "مسار الصوت")
                append(" (").append(mime).append(")\nالمفكك: ").append(codecName)
                append("\nعينات الإدخال ضمن النطاق قبل الخطأ: ").append(samplesFed)
                append("\nمخازن الإخراج قبل الخطأ: ").append(outputBuffers)
                append("\nآخر توقيت إدخال: ").append(time(lastInputUs))
                append("\nآخر توقيت إخراج: ").append(time(lastOutputUs))
                append("\nالنتيجة: توقف/فشل الفحص: ").append(describeError(t))
            }
        } finally {
            try { codec?.stop() } catch (_: Throwable) {}
            try { codec?.release() } catch (_: Throwable) {}
            try { extractor?.release() } catch (_: Throwable) {}
        }
    }

    private fun describeFormat(format: MediaFormat): String {
        val parts = mutableListOf<String>()
        fun addInt(key: String, label: String) {
            try { if (format.containsKey(key)) parts += "$label=${format.getInteger(key)}" } catch (_: Throwable) {}
        }
        addInt(MediaFormat.KEY_WIDTH, "width")
        addInt(MediaFormat.KEY_HEIGHT, "height")
        addInt(MediaFormat.KEY_SAMPLE_RATE, "sample-rate")
        addInt(MediaFormat.KEY_CHANNEL_COUNT, "channels")
        addInt(MediaFormat.KEY_COLOR_FORMAT, "color-format")
        return if (parts.isEmpty()) format.toString() else parts.joinToString(", ")
    }

    private fun median(values: List<Long>): Long {
        if (values.isEmpty()) return 0L
        val sorted = values.sorted()
        return sorted[sorted.size / 2]
    }

    private fun checkCancelled(cancelled: AtomicBoolean) {
        if (cancelled.get() || Thread.currentThread().isInterrupted) {
            throw CancellationException("تم إلغاء الفحص")
        }
    }

    private fun describeError(t: Throwable): String {
        if (t is MediaCodec.CodecException) {
            return "CodecException: " + (t.message ?: "خطأ مفكك الترميز") +
                "\ndiagnosticInfo=" + t.diagnosticInfo +
                "\nerrorCode=" + t.errorCode +
                "\nrecoverable=" + t.isRecoverable +
                "\ntransient=" + t.isTransient
        }
        return t.javaClass.simpleName + ": " + (t.message ?: "خطأ غير معروف")
    }

    private fun timeDelta(us: Long): String {
        if (us <= 0L) return "00:00.000"
        return String.format(Locale.US, "%.3f ms", us / 1000.0)
    }

    private fun time(us: Long): String {
        if (us < 0L) return "غير متاح"
        val seconds = us / 1_000_000L
        return String.format(Locale.US, "%02d:%02d.%03d",
            seconds / 60L, seconds % 60L, (us % 1_000_000L) / 1_000L)
    }
}
