package com.malek.videodoctor

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.SystemClock
import java.util.Locale
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean

/** Read-only decoder diagnostics. Never modifies the selected media. */
object DecodeDiagnostics {
    private const val DEQUEUE_TIMEOUT_US = 10_000L
    private const val MAX_TRACK_DURATION_MS = 10L * 60L * 1000L
    private const val MAX_IDLE_MS = 45_000L

    fun scan(context: Context, uri: Uri, startUs: Long, endUs: Long,
        cancelled: AtomicBoolean, onProgress: (String) -> Unit): String {
        val metadata = MediaExtractor()
        try {
            checkCancelled(cancelled)
            context.contentResolver.openFileDescriptor(uri, "r")!!.use {
                metadata.setDataSource(it.fileDescriptor)
            }
            val tracks = mutableListOf<Pair<Int, String>>()
            for (i in 0 until metadata.trackCount) {
                checkCancelled(cancelled)
                val mime = metadata.getTrackFormat(i).getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("video/") || mime.startsWith("audio/")) tracks += i to mime
            }
            if (tracks.isEmpty()) return "لم يتم العثور على مسارات صوت أو فيديو."
            val report = StringBuilder()
            report.append("فحص فك الترميز الفعلي: ").append(time(startUs))
                .append(" إلى ").append(time(endUs)).append("\n")
            report.append("الملف الأصلي للقراءة فقط.\n\n")
            for ((index, mime) in tracks) {
                checkCancelled(cancelled)
                onProgress("فحص المسار " + index + " (" + mime + ") من " +
                    time(startUs) + " إلى " + time(endUs))
                report.append(decodeTrack(context, uri, index, mime, startUs, endUs, cancelled, onProgress))
                    .append("\n\n")
            }
            report.append("تنبيه: اكتمال فك الترميز دون استثناء لا يثبت سلامة كل إطار بصريًا؛ بعض المفككات تتجاوز أخطاء الإطارات.")
            return report.toString()
        } catch (_: CancellationException) {
            return "أُلغي الفحص بناءً على طلبك.\nالملف الأصلي لم يتم تعديله."
        } catch (t: Throwable) {
            return "تعذر بدء الفحص: " + describeError(t)
        } finally {
            try { metadata.release() } catch (_: Throwable) {}
        }
    }

    private fun decodeTrack(context: Context, uri: Uri, trackIndex: Int, mime: String,
        startUs: Long, endUs: Long, cancelled: AtomicBoolean, onProgress: (String) -> Unit): String {
        var extractor: MediaExtractor? = null
        var codec: MediaCodec? = null
        var samples = 0L
        var outputs = 0L
        var nonEmptyOutputs = 0L
        var decodedBytes = 0L
        var lastInputUs = -1L
        var lastOutputUs = -1L
        var codecName = "غير معروف"
        val startedAt = SystemClock.elapsedRealtime()
        var lastActivityAt = startedAt
        try {
            extractor = MediaExtractor()
            context.contentResolver.openFileDescriptor(uri, "r")!!.use {
                extractor.setDataSource(it.fileDescriptor)
            }
            val format = extractor.getTrackFormat(trackIndex)
            extractor.selectTrack(trackIndex)
            extractor.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            codec = MediaCodec.createDecoderByType(mime)
            codecName = codec.name
            codec.configure(format, null, null, 0)
            codec.start()

            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            var lastReported = 0L
            while (!outputDone) {
                checkCancelled(cancelled)
                val now = SystemClock.elapsedRealtime()
                if (now - startedAt > MAX_TRACK_DURATION_MS) {
                    throw IllegalStateException("تجاوز المسار الحد الوقائي البالغ 10 دقائق.")
                }
                if (now - lastActivityAt > MAX_IDLE_MS) {
                    throw IllegalStateException("لم يحدث أي تقدم لمدة 45 ثانية؛ أوقفنا الفحص لتجنب التعليق.")
                }
                var didWork = false
                if (!inputDone) {
                    val inputIndex = codec.dequeueInputBuffer(DEQUEUE_TIMEOUT_US)
                    if (inputIndex >= 0) {
                        val inputBuffer = codec.getInputBuffer(inputIndex)
                            ?: throw IllegalStateException("تعذر الوصول إلى مخزن إدخال المفكك")
                        inputBuffer.clear()
                        val pts = extractor.sampleTime
                        val size = if (pts >= 0L && pts <= endUs) extractor.readSampleData(inputBuffer, 0) else -1
                        if (size < 0) {
                            codec.queueInputBuffer(inputIndex, 0, 0,
                                if (lastInputUs >= 0L) lastInputUs else endUs,
                                MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            lastInputUs = pts
                            codec.queueInputBuffer(inputIndex, 0, size, pts, extractor.sampleFlags)
                            samples++
                            extractor.advance()
                            if (samples - lastReported >= 500L) {
                                lastReported = samples
                                onProgress("المسار " + trackIndex + ": " + samples +
                                    " عينة؛ آخر توقيت " + time(lastInputUs) + "؛ المفكك " + codecName)
                            }
                        }
                        didWork = true
                    }
                }
                val outputIndex = codec.dequeueOutputBuffer(info, DEQUEUE_TIMEOUT_US)
                when {
                    outputIndex >= 0 -> {
                        lastOutputUs = info.presentationTimeUs
                        outputs++
                        if (info.size > 0) {
                            nonEmptyOutputs++
                            decodedBytes += info.size.toLong()
                        }
                        val eos = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                        codec.releaseOutputBuffer(outputIndex, false)
                        if (eos) outputDone = true
                        didWork = true
                    }
                    outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> didWork = true
                }
                if (didWork) lastActivityAt = SystemClock.elapsedRealtime()
            }
            if (samples == 0L || outputs == 0L) {
                throw IllegalStateException("لم ينتج المفكك عينات أو مخازن إخراج ضمن النطاق المطلوب؛ تحقق من مدة الملف ونطاق الفحص.")
            }
            return buildString {
                append(if (mime.startsWith("video/")) "مسار الفيديو" else "مسار الصوت")
                append(" (").append(mime).append(")\nالمفكك: ").append(codecName)
                append("\nالعينات المرسلة: ").append(samples)
                append("\nمخازن الإخراج: ").append(outputs)
                append("\nمخازن الإخراج غير الفارغة: ").append(nonEmptyOutputs)
                append("\nحجم البيانات المفكوكة: ").append(decodedBytes / 1024L).append(" KiB")
                append("\nآخر توقيت إدخال: ").append(time(lastInputUs))
                append("\nآخر توقيت إخراج: ").append(time(lastOutputUs))
                append("\nالنتيجة: اكتمل فك ترميز المسار دون استثناء؛ هذه ليست شهادة سلامة بصرية كاملة.")
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (t: Throwable) {
            return buildString {
                append(if (mime.startsWith("video/")) "مسار الفيديو" else "مسار الصوت")
                append(" (").append(mime).append(")\nالمفكك: ").append(codecName)
                append("\nالعينات المرسلة قبل الخطأ: ").append(samples)
                append("\nمخازن الإخراج قبل الخطأ: ").append(outputs)
                append("\nآخر توقيت إدخال: ").append(time(lastInputUs))
                append("\nآخر توقيت إخراج: ").append(time(lastOutputUs))
                append("\nالنتيجة: فشل/توقف فك الترميز: ").append(describeError(t))
            }
        } finally {
            try { codec?.stop() } catch (_: Throwable) {}
            try { codec?.release() } catch (_: Throwable) {}
            try { extractor?.release() } catch (_: Throwable) {}
        }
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

    private fun time(us: Long): String {
        if (us < 0L) return "غير متاح"
        val seconds = us / 1_000_000L
        return String.format(Locale.US, "%02d:%02d.%03d",
            seconds / 60L, seconds % 60L, (us % 1_000_000L) / 1_000L)
    }
}
