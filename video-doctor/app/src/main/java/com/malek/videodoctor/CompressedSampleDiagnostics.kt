package com.malek.videodoctor

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import java.nio.ByteBuffer
import java.util.Locale
import java.util.concurrent.CancellationException

/**
 * Read-only inspection of compressed access units returned by MediaExtractor.
 * It deliberately does not claim to validate full H.264/AAC conformance or expose DTS:
 * Android's MediaExtractor sample API exposes presentation timestamps (PTS), not DTS.
 */
object CompressedSampleDiagnostics {
    private const val MAX_SAMPLE_BYTES = 64L * 1024L * 1024L
    private const val INITIAL_BUFFER_BYTES = 256 * 1024
    private const val FALLBACK_BUFFER_BYTES = 16 * 1024 * 1024
    private const val MAX_TRACK_SCAN_MS = 10L * 60L * 1000L

    internal data class NalResult(val parsed: Boolean, val count: Int, val idr: Int,
                                 val sps: Int, val pps: Int, val vcl: Int)

    internal data class AvcConfig(val lengthSize: Int, val sps: Int, val pps: Int, val parsed: Boolean)

    private data class TrackStats(
        val samples: Long, val before: Long, val after: Long,
        val configSps: Int, val configPps: Int, val configParsed: Boolean,
        val zeroSize: Long, val declaredZeroSize: Long, val zeroReadWithDeclaredData: Long,
        val zeroBefore: Long, val zeroInRange: Long, val zeroAfter: Long, val zeroUnknownPts: Long,
        val zeroSync: Long, val zeroNonSync: Long, val firstZeroPts: Long, val lastZeroPts: Long,
        val sizeMismatches: Long, val encrypted: Long, val sync: Long,
        val minBytes: Int, val maxBytes: Int, val totalBytes: Long,
        val ptsRegressions: Long, val ptsDuplicates: Long,
        val nalParsed: Long, val nalUnparsed: Long, val nalCount: Long,
        val idr: Long, val sps: Long, val pps: Long, val vcl: Long,
        val adtsHeaders: Long,
        val sequenceDiagnostics: String
    )

    fun scan(context: Context, uri: Uri, startUs: Long, endUs: Long,
             cancelled: java.util.concurrent.atomic.AtomicBoolean,
             onProgress: (String) -> Unit): String {
        if (startUs < 0L || endUs <= startUs) return "نطاق الفحص غير صالح."
        val metadata = MediaExtractor()
        try {
            checkCancelled(cancelled)
            context.contentResolver.openFileDescriptor(uri, "r")!!.use {
                metadata.setDataSource(it.fileDescriptor)
            }
            val tracks = mutableListOf<Triple<Int, String, MediaFormat>>()
            for (i in 0 until metadata.trackCount) {
                val format = metadata.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime == "video/avc" || mime == "audio/mp4a-latm") tracks += Triple(i, mime, format)
            }
            if (tracks.isEmpty()) return "لم يتم العثور على مسارات AVC/AAC قابلة لهذا الفحص."
            val report = StringBuilder()
            report.append("الفحص الجنائي للعينات المضغوطة: ")
                .append(time(startUs)).append(" إلى ").append(time(endUs)).append("\n")
            report.append("الملف الأصلي للقراءة فقط؛ لم تتم كتابة أي بيانات عليه.\n")
            report.append("هذا فحص بنيوي مبدئي للعينات، وليس إثباتًا كاملًا لمطابقة H.264/AAC.\n")
            report.append("ملاحظة التوقيت: MediaExtractor يتيح PTS هنا؛ لا يتيح DTS لكل عينة عبر هذه الواجهة.\n\n")
            for ((index, mime, format) in tracks) {
                checkCancelled(cancelled)
                onProgress("فحص العينات المضغوطة للمسار $index ($mime)...")
                val stats = scanTrack(context, uri, index, mime, format, startUs, endUs, cancelled, onProgress)
                report.append("المسار ").append(index).append(" (").append(mime).append(")\n")
                report.append("العينات المفحوصة ضمن نافذة القراءة: ").append(stats.samples)
                    .append(" | قبل النطاق: ").append(stats.before)
                    .append(" | بعد النطاق (عينات أُخذت لإكمال GOP قبل حد التوقف): ").append(stats.after).append("\n")
                report.append("الحجم: ").append(stats.totalBytes).append(" bytes إجمالًا")
                    .append(" | أصغر/أكبر عينة: ").append(if (stats.minBytes == Int.MAX_VALUE) 0 else stats.minBytes)
                    .append("/").append(stats.maxBytes).append(" bytes")
                    .append(" | readSampleData أعاد صفرًا: ").append(stats.zeroSize)
                    .append(" | sampleSize المعلن صفر: ").append(stats.declaredZeroSize)
                    .append(" | قراءة صفرية رغم حجم معلن موجب: ").append(stats.zeroReadWithDeclaredData)
                    .append(" | اختلاف الحجم المعلن/المقروء: ").append(stats.sizeMismatches).append("\n")
                report.append("توزيع العينات التي أعادت حجمًا صفريًا حسب PTS: قبل النطاق=").append(stats.zeroBefore)
                    .append(" | داخله=").append(stats.zeroInRange)
                    .append(" | بعده=").append(stats.zeroAfter)
                    .append(" | PTS غير متاح=").append(stats.zeroUnknownPts).append("\n")
                report.append("أعلام العينات ذات الحجم الصفري: Sync=").append(stats.zeroSync)
                    .append(" | Non-sync=").append(stats.zeroNonSync)
                    .append(" | أول/آخر PTS=").append(time(stats.firstZeroPts))
                    .append(" / ").append(time(stats.lastZeroPts)).append("\n")
                if (mime == "video/avc") report.append(stats.sequenceDiagnostics).append("\n")
                report.append("أعلام العينات: Sync=").append(stats.sync)
                    .append(" | مشفرة/DRM=").append(stats.encrypted)
                    .append(" | PTS مكرر/متراجع=").append(stats.ptsDuplicates).append("/")
                    .append(stats.ptsRegressions)
                    .append(" (قد يعكس التراجع إعادة ترتيب الإطارات؛ ليس دليل تلف بمفرده)\n")
                if (mime == "video/avc") {
                    report.append("بيانات تهيئة الترميز CSD: SPS=").append(stats.configSps)
                        .append(" | PPS=").append(stats.configPps)
                        .append(" | أمكن تحليلها=").append(if (stats.configParsed) "نعم" else "جزئيًا/غير معروف").append("\n")
                    report.append("تحليل وحدات H.264 NAL: عينات أمكن تحليلها=").append(stats.nalParsed)
                        .append(" | غير محسومة=").append(stats.nalUnparsed)
                        .append(" | NAL=").append(stats.nalCount)
                        .append(" | VCL=").append(stats.vcl)
                        .append(" | IDR=").append(stats.idr)
                        .append(" | SPS=").append(stats.sps)
                        .append(" | PPS=").append(stats.pps).append("\n")
                    if (stats.nalUnparsed > 0L) {
                        report.append("تنبيه: بعض العينات لم تتطابق بوضوح مع أطوال NAL الشائعة؛ قد يكون تنسيق العينة أو بيانات CSD مختلفًا، وهذا وحده لا يثبت تلفها.\n")
                    }
                    if (stats.nalParsed > 0L && stats.idr == 0L) {
                        report.append("ملاحظة: لم تُرصد وحدة IDR بين العينات التي أمكن تحليلها؛ قد تكون نافذة الفحص داخل GOP ولا يدل ذلك وحده على تلف.\n")
                    } else if (stats.nalParsed == 0L && stats.nalUnparsed > 0L) {
                        report.append("تعذر التحقق من وجود IDR لأن تنسيق NAL لم يُحلل؛ لا يمكن استنتاج غياب IDR من هذه النتيجة.\n")
                    }
                } else {
                    report.append("عينات AAC التي تبدأ بترويسة ADTS: ").append(stats.adtsHeaders)
                        .append(" من ").append(stats.samples)
                        .append(" (غياب ADTS طبيعي غالبًا داخل MP4 لأن العينات تكون AAC access units خامًا).\n")
                }
                if (stats.encrypted > 0L) report.append("تعذر التحقق من محتوى العينات المشفرة دون مسار DRM ومفاتيحه.\n")
                report.append("\n")
            }
            report.append("حدود الفحص:\n")
            report.append("- فُحصت حدود العينات وأحجامها وأعلامها وتوقيت PTS، مع تحليل NAL مبدئي للفيديو.\n")
            report.append("- لم يتم فك ضغط كل إطار/كتلة AAC للتحقق من صحة البتات بالكامل.\n")
            report.append("- لم يتم استنتاج DTS أو الحكم على سلامة الصورة المعروضة.\n")
            report.append("- أي عينة غير محسومة تحتاج فحصًا أعمق؛ لا تُصنّف تلقائيًا كتالف.")
            return report.toString()
        } catch (_: CancellationException) {
            return "أُلغي فحص العينات المضغوطة. الملف الأصلي لم يتم تعديله."
        } catch (t: Throwable) {
            return "تعذر إكمال فحص العينات المضغوطة: ${t.javaClass.simpleName}: ${t.message ?: "خطأ غير معروف"}\nالملف الأصلي لم يتم تعديله."
        } finally {
            try { metadata.release() } catch (_: Throwable) {}
        }
    }

    private fun scanTrack(context: Context, uri: Uri, index: Int, mime: String,
                          format: MediaFormat, startUs: Long, endUs: Long,
                          cancelled: java.util.concurrent.atomic.AtomicBoolean, onProgress: (String) -> Unit): TrackStats {
        val extractor = MediaExtractor()
        var samples = 0L
        val avcConfig = if (mime == "video/avc") readAvcConfig(format) else AvcConfig(4, 0, 0, false)
        var before = 0L
        var after = 0L
        var zero = 0L
        var declaredZero = 0L
        var zeroReadWithDeclaredData = 0L
        var zeroBefore = 0L
        var zeroInRange = 0L
        var zeroAfter = 0L
        var zeroUnknownPts = 0L
        var zeroSync = 0L
        var zeroNonSync = 0L
        var firstZeroPts = -1L
        var lastZeroPts = -1L
        var sizeMismatches = 0L
        var encrypted = 0L
        var sync = 0L
        var minBytes = Int.MAX_VALUE
        var maxBytes = 0
        var totalBytes = 0L
        var regressions = 0L
        var duplicates = 0L
        var previousPts = -1L
        var nalParsed = 0L
        var nalUnparsed = 0L
        var nalCount = 0L
        var idr = 0L
        var sps = 0L
        var pps = 0L
        var vcl = 0L
        var adts = 0L
        var runZero: Boolean? = null
        var runStartIndex = -1L
        var runStartPts = -1L
        var runCount = 0L
        var runTransitions = 0L
        var lastRunPts = -1L
        val runLines = mutableListOf<String>()
        val lastRunLines = java.util.ArrayDeque<String>()
        var lastZeroIndex = -1L
        var nonZeroAfterLastZero = 0L
        var lastNonZeroAfterLastZeroPts = -1L
        var longestZeroRun = 0L
        var longestZeroRunStartIndex = -1L
        var longestZeroRunEndIndex = -1L
        var longestZeroRunStartPts = -1L
        var longestZeroRunEndPts = -1L
        val secondBuckets = java.util.TreeMap<Long, LongArray>()
        val beforeBoundary = java.util.ArrayDeque<String>()
        val boundaryLines = mutableListOf<String>()
        var captureAfterBoundary = -1
        var firstZeroIndex = -1L
        var firstNonZeroIndex = -1L
        var firstNonZeroPts = -1L
        var lastNonZeroIndex = -1L
        var lastNonZeroPts = -1L
        fun flushRun() {
            val zeroRun = runZero ?: return
            runTransitions++
            val kind = if (zeroRun) "صفر" else "غير صفري"
            val lastIndex = runStartIndex + runCount - 1L
            val line = kind + " #" + runStartIndex + "..#" + lastIndex +
                " PTS " + time(runStartPts) + ".." + time(lastRunPts) + " عدد=" + runCount
            if (runLines.size < 32) runLines.add(line)
            lastRunLines.addLast(line)
            while (lastRunLines.size > 8) lastRunLines.removeFirst()
            if (zeroRun && runCount > longestZeroRun) {
                longestZeroRun = runCount
                longestZeroRunStartIndex = runStartIndex
                longestZeroRunEndIndex = runStartIndex + runCount - 1L
                longestZeroRunStartPts = runStartPts
                longestZeroRunEndPts = lastRunPts
            }
        }
        val startedAt = SystemClock.elapsedRealtime()
        var lastThermalCheckAt = startedAt
        var lastProgressAt = startedAt
        try {
            context.contentResolver.openFileDescriptor(uri, "r")!!.use {
                extractor.setDataSource(it.fileDescriptor)
            }
            extractor.selectTrack(index)
            extractor.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            var buffer = ByteBuffer.allocate(if (Build.VERSION.SDK_INT >= 28) INITIAL_BUFFER_BYTES else FALLBACK_BUFFER_BYTES)
            while (true) {
                checkCancelled(cancelled)
                val now = SystemClock.elapsedRealtime()
                if (now - startedAt > MAX_TRACK_SCAN_MS) {
                    throw IllegalStateException("تجاوز فحص المسار الحد الوقائي البالغ 10 دقائق؛ يمكنك تضييق النطاق وإعادة المحاولة.")
                }
                if (Build.VERSION.SDK_INT >= 29 && now - lastThermalCheckAt >= 2_000L) {
                    lastThermalCheckAt = now
                    val powerManager = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
                    if (powerManager != null && powerManager.currentThermalStatus >= PowerManager.THERMAL_STATUS_SEVERE) {
                        throw IllegalStateException("أوقفنا فحص العينات لحماية الهاتف من الحرارة الشديدة؛ اتركه يبرد ثم أعد المحاولة.")
                    }
                }
                val pts = extractor.sampleTime
                val flags = extractor.sampleFlags
                val isSync = (flags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0
                if (shouldStopBeforeSample(mime, pts, endUs, isSync)) break
                val expectedSize = if (Build.VERSION.SDK_INT >= 28) extractor.sampleSize else -1L
                if (expectedSize == 0L) declaredZero++
                if (expectedSize > MAX_SAMPLE_BYTES) throw IllegalStateException("عينة تتجاوز 64 MiB؛ أوقفنا الفحص لحماية الذاكرة.")
                if (expectedSize > buffer.capacity().toLong()) buffer = ByteBuffer.allocate(expectedSize.toInt())
                buffer.clear()
                val size = extractor.readSampleData(buffer, 0)
                if (size < 0) break
                samples++
                val sampleIndex = samples
                if (mime == "video/avc") {
                    val isZeroSample = size == 0
                    if (runZero == null) {
                        runZero = isZeroSample
                        runStartIndex = sampleIndex
                        runStartPts = pts
                        runCount = 0L
                    } else if (runZero != isZeroSample) {
                        flushRun()
                        runZero = isZeroSample
                        runStartIndex = sampleIndex
                        runStartPts = pts
                        runCount = 0L
                    }
                    runCount++
                    lastRunPts = pts
                    if (isZeroSample) {
                        if (firstZeroIndex < 0L) firstZeroIndex = sampleIndex
                        lastZeroIndex = sampleIndex
                        nonZeroAfterLastZero = 0L
                        lastNonZeroAfterLastZeroPts = -1L
                    } else {
                        if (firstNonZeroIndex < 0L) {
                            firstNonZeroIndex = sampleIndex
                            firstNonZeroPts = pts
                        }
                        lastNonZeroIndex = sampleIndex
                        lastNonZeroPts = pts
                        if (firstZeroIndex >= 0L) {
                            nonZeroAfterLastZero++
                            lastNonZeroAfterLastZeroPts = pts
                        }
                    }
                    if (pts >= 0L) {
                        val bucket = secondBuckets.getOrPut(pts / 1_000_000L) { LongArray(4) }
                        if (isZeroSample) {
                            bucket[0]++
                            if (isSync) bucket[2]++
                        } else {
                            bucket[1]++
                            if (isSync) bucket[3]++
                        }
                    }
                    val detail = "#" + sampleIndex + " PTS=" + time(pts) + " size=" + size +
                        " declared=" + expectedSize + " sync=" + if (isSync) "1" else "0"
                    if (captureAfterBoundary == -1 && isZeroSample) {
                        boundaryLines.addAll(beforeBoundary)
                        boundaryLines.add(detail)
                        captureAfterBoundary = 8
                    } else if (captureAfterBoundary > 0) {
                        boundaryLines.add(detail)
                        captureAfterBoundary--
                    }
                    if (captureAfterBoundary == -1) {
                        beforeBoundary.addLast(detail)
                        while (beforeBoundary.size > 8) beforeBoundary.removeFirst()
                    }
                }
                val progressNow = SystemClock.elapsedRealtime()
                if (samples % 500L == 0L || progressNow - lastProgressAt >= 2_000L) {
                    lastProgressAt = progressNow
                    onProgress("المسار $index ($mime): تمت قراءة $samples عينة؛ آخر PTS ${time(pts)}")
                }
                if (pts < startUs) before++ else if (pts > endUs) after++
                if (pts >= 0L && previousPts >= 0L) {
                    val delta = pts - previousPts
                    if (delta < 0L) regressions++ else if (delta == 0L) duplicates++
                }
                if (pts >= 0L) previousPts = pts
                if (size == 0) {
                    zero++
                    if (expectedSize > 0L) zeroReadWithDeclaredData++
                    if (isSync) zeroSync++ else zeroNonSync++
                    if (pts >= 0L) {
                        if (firstZeroPts < 0L) firstZeroPts = pts
                        lastZeroPts = pts
                        when {
                            pts < startUs -> zeroBefore++
                            pts > endUs -> zeroAfter++
                            else -> zeroInRange++
                        }
                    } else {
                        zeroUnknownPts++
                    }
                }
                if (expectedSize >= 0L && size.toLong() != expectedSize) sizeMismatches++
                if (isSync) sync++
                if ((flags and MediaExtractor.SAMPLE_FLAG_ENCRYPTED) != 0) encrypted++
                minBytes = minOf(minBytes, size)
                maxBytes = maxOf(maxBytes, size)
                totalBytes += size.toLong()
                if (mime == "video/avc" && size > 0) {
                    val parsed = if (buffer.hasArray()) {
                        // MediaExtractor filled this heap buffer from offset 0; parse only
                        // the valid sample length and avoid one ByteArray allocation per frame.
                        parseAvcSampleAuto(buffer.array(), size, avcConfig.lengthSize)
                    } else {
                        val bytes = ByteArray(size)
                        val copy = buffer.duplicate()
                        copy.position(0)
                        copy.get(bytes)
                        parseAvcSampleAuto(bytes, avcConfig.lengthSize)
                    }
                    if (parsed.parsed) nalParsed++ else nalUnparsed++
                    nalCount += parsed.count
                    idr += parsed.idr
                    sps += parsed.sps
                    pps += parsed.pps
                    vcl += parsed.vcl
                } else if (mime == "audio/mp4a-latm" && size >= 2) {
                    val a = buffer.get(0).toInt() and 0xff
                    val b = buffer.get(1).toInt() and 0xff
                    if (a == 0xff && (b and 0xf6) == 0xf0) adts++
                }
                if (!extractor.advance()) break
            }
        } finally {
            try { extractor.release() } catch (_: Throwable) {}
        }
        if (mime == "video/avc") flushRun()
        val sequenceReport = if (mime == "video/avc") buildString {
            append("تسلسل أحجام عينات الفيديو حسب ترتيب MediaExtractor (الأرقام نسبية لهذه النافذة):\n")
            append("أول عينة صفرية=#").append(if (firstZeroIndex >= 0L) firstZeroIndex else "غير متاح")
                .append(" | أول عينة غير صفرية=#").append(if (firstNonZeroIndex >= 0L) firstNonZeroIndex else "غير متاح")
                .append(" عند ").append(time(firstNonZeroPts))
                .append(" | آخر عينة غير صفرية=#").append(if (lastNonZeroIndex >= 0L) lastNonZeroIndex else "غير متاح")
                .append(" عند ").append(time(lastNonZeroPts)).append("\n")
            append("آخر عينة صفرية=#").append(if (lastZeroIndex >= 0L) lastZeroIndex else "غير متاح")
                .append(" | آخر عينة غير صفرية=#").append(if (lastNonZeroIndex >= 0L) lastNonZeroIndex else "غير متاح")
                .append(" | عينات غير صفرية بعد آخر عينة صفرية=").append(nonZeroAfterLastZero)
                .append(" | آخر PTS غير صفري بعد آخر صفر=").append(time(lastNonZeroAfterLastZeroPts)).append("\n")
            append("أطول مقطع صفري متصل: ").append(longestZeroRun)
                .append(" عينة (#").append(if (longestZeroRunStartIndex >= 0L) longestZeroRunStartIndex else "غير متاح")
                .append("..#").append(if (longestZeroRunEndIndex >= 0L) longestZeroRunEndIndex else "غير متاح")
                .append(") PTS ").append(time(longestZeroRunStartPts)).append("..").append(time(longestZeroRunEndPts)).append("\n")
            append("عدد مقاطع التتابع صفر/غير صفر=").append(runTransitions)
                .append(" | أول المقاطع المرصودة (بحد أقصى 32):\n")
            if (runLines.isEmpty()) append("- لا توجد عينات فيديو ضمن النطاق.\n")
            else runLines.forEach { append("- ").append(it).append("\n") }
            append("آخر المقاطع المرصودة (بحد أقصى 8):\n")
            if (lastRunLines.isEmpty()) append("- غير متاح\n")
            else lastRunLines.forEach { append("- ").append(it).append("\n") }
            append("سياق أول عينة صفرية (8 عينات قبلها و8 بعدها كحد أقصى):\n")
            if (boundaryLines.isEmpty()) append("- غير متاح\n")
            else boundaryLines.forEach { append("- ").append(it).append("\n") }
            if (firstZeroPts >= 0L) {
                append("توزيع العينات حول أول PTS صفري (ثانية بثانية، ±10 ثوانٍ):\n")
                val center = firstZeroPts / 1_000_000L
                for (sec in (center - 10L)..(center + 10L)) {
                    val b = secondBuckets[sec] ?: LongArray(4)
                    append(String.format(Locale.US, "%.3f", sec.toDouble())).append("s: ")
                        .append("zero=").append(b[0]).append(", nonzero=").append(b[1])
                        .append(", zeroSync=").append(b[2]).append(", nonzeroSync=").append(b[3]).append("\n")
                }
            }
            append("تنبيه: التتابع وفق ترتيب تسليم MediaExtractor؛ لا يثبت وحده ترتيب العرض أو تلف البتات.")
        } else ""
        return TrackStats(samples, before, after, avcConfig.sps, avcConfig.pps, avcConfig.parsed,
            zero, declaredZero, zeroReadWithDeclaredData,
            zeroBefore, zeroInRange, zeroAfter, zeroUnknownPts, zeroSync, zeroNonSync,
            firstZeroPts, lastZeroPts, sizeMismatches,
            encrypted, sync, minBytes, maxBytes, totalBytes, regressions, duplicates,
            nalParsed, nalUnparsed, nalCount, idr, sps, pps, vcl, adts, sequenceReport)
    }

    private fun readAvcConfig(format: MediaFormat): AvcConfig {
        fun bytes(key: String): ByteArray? = try {
            val b = format.getByteBuffer(key)?.duplicate() ?: return null
            ByteArray(b.remaining()).also { b.get(it) }
        } catch (_: Throwable) { null }
        return parseAvcConfigBytes(bytes("csd-0"), bytes("csd-1"))
    }

    internal fun parseAvcConfigBytes(csd0: ByteArray?, csd1: ByteArray?): AvcConfig {
        if (csd0 != null && csd0.size >= 7 && (csd0[0].toInt() and 0xff) == 1) {
            var p = 6
            var spsCount = 0
            var ppsCount = 0
            val declaredSps = csd0[5].toInt() and 0x1f
            repeat(declaredSps) {
                if (p + 2 > csd0.size) return AvcConfig(4, spsCount, ppsCount, false)
                val n = ((csd0[p].toInt() and 0xff) shl 8) or (csd0[p + 1].toInt() and 0xff)
                p += 2
                if (n <= 0 || p + n > csd0.size) return AvcConfig(4, spsCount, ppsCount, false)
                if ((csd0[p].toInt() and 0x1f) == 7) spsCount++
                p += n
            }
            if (p >= csd0.size) return AvcConfig(((csd0[4].toInt() and 3) + 1).coerceIn(1, 4), spsCount, ppsCount, false)
            val declaredPps = csd0[p++].toInt() and 0xff
            repeat(declaredPps) {
                if (p + 2 > csd0.size) return AvcConfig(4, spsCount, ppsCount, false)
                val n = ((csd0[p].toInt() and 0xff) shl 8) or (csd0[p + 1].toInt() and 0xff)
                p += 2
                if (n <= 0 || p + n > csd0.size) return AvcConfig(4, spsCount, ppsCount, false)
                if ((csd0[p].toInt() and 0x1f) == 8) ppsCount++
                p += n
            }
            return AvcConfig(((csd0[4].toInt() and 3) + 1).coerceIn(1, 4), spsCount, ppsCount, true)
        }
        val spsCount = countConfigNal(csd0, 7) + countConfigNal(csd1, 7)
        val ppsCount = countConfigNal(csd0, 8) + countConfigNal(csd1, 8)
        return AvcConfig(4, spsCount, ppsCount, spsCount + ppsCount > 0)
    }

    private fun countConfigNal(data: ByteArray?, wantedType: Int): Int {
        if (data == null || data.isEmpty()) return 0
        var count = 0
        var i = 0
        var foundStartCode = false
        while (i + 3 < data.size) {
            var prefix = 0
            if (data[i] == 0.toByte() && data[i + 1] == 0.toByte() && data[i + 2] == 1.toByte()) prefix = 3
            else if (i + 4 < data.size && data[i] == 0.toByte() && data[i + 1] == 0.toByte() &&
                data[i + 2] == 0.toByte() && data[i + 3] == 1.toByte()) prefix = 4
            if (prefix > 0) {
                foundStartCode = true
                val nalAt = i + prefix
                if (nalAt < data.size && (data[nalAt].toInt() and 0x1f) == wantedType) count++
                i = nalAt + 1
            } else i++
        }
        if (!foundStartCode && (data[0].toInt() and 0x1f) == wantedType) count++
        return count
    }

    /**
     * MediaExtractor may expose AVC access units as length-prefixed NALs or Annex-B
     * start-code sequences, depending on the extractor/container path. Prefer the
     * framing declared by avcC; only fall back to Annex-B when length parsing fails.
     */
    internal fun parseAvcSampleAuto(data: ByteArray, lengthSize: Int): NalResult =
        parseAvcSampleAuto(data, data.size, lengthSize)

    internal fun parseAvcSampleAuto(data: ByteArray, validLength: Int, lengthSize: Int): NalResult {
        if (validLength < 0 || validLength > data.size) return NalResult(false, 0, 0, 0, 0, 0)
        val lengthPrefixed = parseAvcSample(data, lengthSize, validLength)
        if (lengthPrefixed.parsed) return lengthPrefixed
        return parseAnnexBAvcSample(data, validLength)
    }

    private fun parseAnnexBAvcSample(data: ByteArray, validLength: Int): NalResult {
        if (validLength == 0) return NalResult(false, 0, 0, 0, 0, 0)
        fun startCodeAt(i: Int): Int {
            if (i + 3 <= validLength && data[i] == 0.toByte() &&
                data[i + 1] == 0.toByte() && data[i + 2] == 1.toByte()) return 3
            if (i + 4 <= validLength && data[i] == 0.toByte() &&
                data[i + 1] == 0.toByte() && data[i + 2] == 0.toByte() &&
                data[i + 3] == 1.toByte()) return 4
            return 0
        }
        if (startCodeAt(0) == 0) return NalResult(false, 0, 0, 0, 0, 0)
        var count = 0
        var idr = 0
        var sps = 0
        var pps = 0
        var vcl = 0
        var offset = 0
        while (offset < validLength) {
            val prefix = startCodeAt(offset)
            if (prefix == 0) return NalResult(false, 0, 0, 0, 0, 0)
            val nalStart = offset + prefix
            var next = nalStart
            while (next < validLength && startCodeAt(next) == 0) next++
            var nalEnd = if (next < validLength) next else validLength
            while (nalEnd > nalStart && data[nalEnd - 1] == 0.toByte()) nalEnd--
            if (nalEnd <= nalStart) return NalResult(false, 0, 0, 0, 0, 0)
            val header = data[nalStart].toInt() and 0xff
            val type = header and 0x1f
            if ((header and 0x80) != 0 || type !in 1..23) return NalResult(false, 0, 0, 0, 0, 0)
            count++
            when (type) {
                1, 2, 3, 4 -> vcl++
                5 -> { idr++; vcl++ }
                7 -> sps++
                8 -> pps++
            }
            if (next >= validLength) break
            offset = next
        }
        return NalResult(count > 0, count, idr, sps, pps, vcl)
    }

    internal fun parseAvcSample(data: ByteArray, lengthSize: Int): NalResult =
        parseAvcSample(data, lengthSize, data.size)

    private fun parseAvcSample(data: ByteArray, lengthSize: Int, validLength: Int): NalResult {
        if (validLength <= 0 || validLength > data.size || lengthSize !in 1..4) return NalResult(false, 0, 0, 0, 0, 0)
        var offset = 0
        var count = 0
        var idr = 0
        var sps = 0
        var pps = 0
        var vcl = 0
        while (offset < validLength) {
            if (validLength - offset < lengthSize) return NalResult(false, 0, 0, 0, 0, 0)
            var nalSize = 0L
            for (i in 0 until lengthSize) nalSize = (nalSize shl 8) or (data[offset + i].toLong() and 0xffL)
            offset += lengthSize
            if (nalSize <= 0L || nalSize > (validLength - offset).toLong()) {
                return NalResult(false, 0, 0, 0, 0, 0)
            }
            val header = data[offset].toInt() and 0xff
            val type = header and 0x1f
            if ((header and 0x80) != 0 || type !in 1..23) return NalResult(false, 0, 0, 0, 0, 0)
            count++
            when (type) {
                1, 2, 3, 4 -> vcl++
                5 -> { idr++; vcl++ }
                7 -> sps++
                8 -> pps++
            }
            offset += nalSize.toInt()
        }
        return NalResult(count > 0, count, idr, sps, pps, vcl)
    }

    private fun checkCancelled(cancelled: java.util.concurrent.atomic.AtomicBoolean) {
        if (cancelled.get() || Thread.currentThread().isInterrupted) throw CancellationException()
    }

    private fun time(us: Long): String {
        if (us < 0L) return "غير متاح"
        val totalMs = us / 1000L
        return String.format(Locale.US, "%02d:%02d.%03d",
            totalMs / 60_000L, (totalMs / 1000L) % 60L, totalMs % 1000L)
    }
}
