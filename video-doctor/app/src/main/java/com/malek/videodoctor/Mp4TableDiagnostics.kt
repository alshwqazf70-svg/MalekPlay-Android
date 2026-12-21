package com.malek.videodoctor

import android.content.Context
import android.net.Uri
import android.media.MediaExtractor
import android.os.Build
import android.os.PowerManager
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicLong

/**
 * Read-only ISO-BMFF sample-table inspection. It validates table structure and maps
 * sample sizes to chunk offsets; it does not decode media payloads or repair the file.
 */
object Mp4TableDiagnostics {
    private data class Box(val type: String, val start: Long, val payload: Long, val end: Long)
    private data class Stsc(val firstChunk: Long, val samplesPerChunk: Long, val descriptionIndex: Long)
    private data class Run(val count: Long, val value: Long)
    private data class Mdat(val start: Long, val end: Long)
    private val primitiveBuffers = ThreadLocal.withInitial { ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN) }
    private data class TrackTables(
        val handler: String,
        val trackId: Long,
        val timescale: Long,
        val sampleSizes: LongArray,
        val stsc: List<Stsc>,
        val chunkOffsets: LongArray,
        val stts: List<Run>,
        val ctts: List<Run>,
        val cttsVersion: Int,
        val syncSamples: LongArray?,
        val hasStsz: Boolean,
        val hasStz2: Boolean,
        val sampleDescriptionCount: Long,
        val hasStsc: Boolean,
        val hasChunkOffsets: Boolean,
        val hasStts: Boolean
    )

    fun inspect(context: Context, uri: Uri, cancelled: java.util.concurrent.atomic.AtomicBoolean,
                onProgress: (String) -> Unit): String {
        val started = SystemClock.elapsedRealtime()
        val lastThermalCheck = AtomicLong(started)
        try {
            context.contentResolver.openFileDescriptor(uri, "r")?.let { pfd ->
                ParcelFileDescriptor.AutoCloseInputStream(pfd).channel.use { channel ->
                    val fileSize = channel.size()
                    if (fileSize < 16L) return "الملف أصغر من أن يحتوي بنية MP4 صالحة."
                    val top = boxes(channel, 0L, fileSize, cancelled)
                    val moov = top.filter { it.type == "moov" }
                    if (top.any { it.type == "moof" } || (moov.size == 1 && children(channel, moov[0], cancelled).any { it.type == "mvex" })) {
                        return "اكتُشف MP4 مجزأ (fragmented MP4 / moof-mvex). هذه النسخة لا تحلل trun/tfhd بعد؛ أوقفنا التقييم بدل إعطاء نتيجة مضللة. الملف الأصلي لم يتغير."
                    }
                    val mdats = top.filter { it.type == "mdat" }.map { Mdat(it.payload, it.end) }
                    if (moov.size != 1) return "نتيجة فحص MP4: عدد صناديق moov هو ${moov.size}؛ المتوقع صندوق واحد."
                    if (mdats.isEmpty()) return "لم يتم العثور على صندوق mdat في المستوى الأعلى؛ لا يمكن ربط جداول العينات ببيانات الوسائط."
                    val tracks = children(channel, moov[0], cancelled).filter { it.type == "trak" }
                    val out = StringBuilder()
                    out.append("الفحص البنيوي لجداول MP4 (ISO-BMFF)\n")
                    out.append("الملف للقراءة فقط؛ لم تتم كتابة أو تعديل أي بيانات.\n")
                    out.append("حجم الملف: ").append(fileSize).append(" bytes | صناديق mdat: ").append(mdats.size).append("\n")
                    out.append("هذا فحص جداول الحاوية وليس تحققًا كاملًا من H.264/AAC أو فك الترميز.\n\n")
                    var parsedTracks = 0
                    for ((trackIndex, trak) in tracks.withIndex()) {
                        check(cancelled, started, lastThermalCheck, context)
                        onProgress("فحص جداول MP4 للمسار $trackIndex...")
                        val tables = parseTrack(channel, trak, cancelled)
                        if (tables == null) {
                            out.append("المسار $trackIndex: تعذر العثور على بنية mdia/minf/stbl مكتملة.\n\n")
                            continue
                        }
                        parsedTracks++
                        out.append("المسار $trackIndex (${tables.handler}, track_ID=${tables.trackId})\n")
                        out.append("timescale: ").append(tables.timescale).append("\n")
                        val sizes = tables.sampleSizes
                        out.append(if (tables.hasStz2 && !tables.hasStsz) "stz2: samples=" else "stsz: samples=").append(sizes.size)
                            .append(" | zero=").append(sizes.count { it == 0L })
                            .append(" | nonzero=").append(sizes.count { it > 0L })
                            .append(" | total_bytes=").append(sizes.fold(0L) { a, b -> safeAdd(a, b) }).append("\n")
                        out.append("stsd: sample descriptions=").append(tables.sampleDescriptionCount).append("\n")
                        out.append("stsc: entries=").append(tables.stsc.size)
                            .append(" | stco/co64: chunks=").append(tables.chunkOffsets.size).append("\n")
                        out.append("stts: entries=").append(tables.stts.size)
                            .append(" | ctts: entries=").append(tables.ctts.size)
                            .append(" (version ").append(tables.cttsVersion).append(")")
                            .append(" | stss: ").append(if (tables.syncSamples == null) "غير موجود (كل العينات قد تُعد sync وفق الصيغة)" else tables.syncSamples.size.toString()).append("\n")
                        val issues = mutableListOf<String>()
                        if (!tables.hasStsz && !tables.hasStz2) issues += "جدول أحجام العينات stsz/stz2 مفقود"
                        if (tables.hasStsz && tables.hasStz2) issues += "وجود stsz وstz2 معًا؛ يجب مراجعة الجدول"
                        if (!tables.hasStsc) issues += "stsc مفقود"
                        issues += validateStscEntries(tables.stsc.map { Triple(it.firstChunk, it.samplesPerChunk, it.descriptionIndex) }, tables.chunkOffsets.size.toLong(), tables.sampleDescriptionCount, sizes.size.toLong())
                        if (!tables.hasChunkOffsets) issues += "stco/co64 مفقود"
                        if (!tables.hasStts) issues += "stts مفقود"
                        if (tables.stsc.isEmpty()) issues += "stsc بلا entries"
                        if (tables.chunkOffsets.isEmpty()) issues += "لا توجد chunk offsets"
                        if (tables.stts.isEmpty()) issues += "stts بلا entries"
                        if (tables.timescale <= 0L) issues += "timescale غير صالح"
                        validateRuns(tables.stts, sizes.size.toLong(), "stts", issues)
                        if (tables.ctts.isNotEmpty()) validateRuns(tables.ctts, sizes.size.toLong(), "ctts", issues)
                        if (tables.syncSamples != null) {
                            var prev = 0L
                            for (sample in tables.syncSamples) {
                                if (sample <= prev || sample > sizes.size.toLong()) {
                                    issues += "stss يحتوي رقم عينة غير مرتب أو خارج العدد عند $sample"
                                    break
                                }
                                prev = sample
                            }
                        }
                        val mapping = mapSamples(tables, mdats, fileSize, cancelled, started, lastThermalCheck, context)
                        out.append("مطابقة العينات مع chunks وmdat: mapped=").append(mapping.mapped)
                            .append("/").append(sizes.size)
                            .append(" | bytes_inside_mdat=").append(mapping.bytesInsideMdat)
                            .append(" | zero_samples=").append(mapping.zeroSamples)
                            .append(" | zero_offsets_inside_mdat=").append(mapping.zeroOffsetsInsideMdat).append("\n")
                        out.append("فحوص الحدود: خارج الملف=").append(mapping.outsideFile)
                            .append(" | خارج mdat=").append(mapping.outsideMdat)
                            .append(" | أخطاء chunk mapping=").append(mapping.mappingErrors).append("\n")
                        if (mapping.firstZeroSample > 0L) {
                            out.append("أول/آخر عينة صفرية حسب ترتيب decode sample: #")
                                .append(mapping.firstZeroSample).append("/#").append(mapping.lastZeroSample).append("\n")
                            out.append("أول/آخر إزاحة لعينة صفرية: ").append(mapping.firstZeroOffset)
                                .append("/").append(mapping.lastZeroOffset).append("\n")
                            out.append("آخر عينة غير صفرية قبل/أول عينة غير صفرية بعد الصفر: #")
                                .append(mapping.lastNonZeroBeforeZero).append("/#").append(mapping.firstNonZeroAfterZero).append("\n")
                        }
                        out.append("توقيت stts: samples_covered=").append(mapping.timingSamples)
                            .append(" | duration_ticks=").append(mapping.durationTicks)
                        if (tables.timescale > 0L) out.append(" | duration_seconds=")
                            .append(String.format(java.util.Locale.US, "%.3f", mapping.durationTicks.toDouble() / tables.timescale))
                        out.append("\n")
                        if (issues.isEmpty() && mapping.outsideFile == 0L && mapping.outsideMdat == 0L &&
                            mapping.mappingErrors == 0L && mapping.mapped == sizes.size.toLong()) {
                            out.append("نتيجة الجداول: لم يُكتشف تناقض بنيوي ضمن الاختبارات المنفذة.\n")
                        } else {
                            out.append("ملاحظات/تناقضات: ")
                            val all = issues + listOfNotNull(
                                if (mapping.outsideFile > 0L) "${mapping.outsideFile} عينة خارج حدود الملف" else null,
                                if (mapping.outsideMdat > 0L) "${mapping.outsideMdat} عينة خارج مناطق mdat" else null,
                                if (mapping.mappingErrors > 0L) "${mapping.mappingErrors} خطأ في توزيع العينات على chunks" else null,
                                if (mapping.mapped != sizes.size.toLong()) "لم تُربط جميع العينات بالـ chunks" else null
                            )
                            out.append(all.distinct().joinToString("؛ ")).append("\n")
                        }
                        out.append("\n")
                    }
                    out.append("المسارات التي أمكن تحليل جداولها: ").append(parsedTracks).append("/").append(tracks.size).append("\n")
                    out.append("مهم: وجود sample size=0 قد يكون مسموحًا في بعض مسارات/تنسيقات MP4؛ الحكم يعتمد على اتساق الجداول ومواقع البيانات، ولا يُعد وحده إثبات تلف.")
                    return out.toString()
                }
            } ?: return "تعذر فتح الملف للقراءة."
        } catch (_: CancellationException) {
            return "أُلغي فحص جداول MP4. الملف الأصلي لم يتم تعديله."
        } catch (t: Throwable) {
            return "تعذر فحص جداول MP4: ${t.javaClass.simpleName}: ${t.message ?: "خطأ غير معروف"}\nالملف الأصلي لم يتم تعديله."
        }
    }


    /**
     * Compare raw stsz/stz2 sizes with MediaExtractor using absolute sample
     * indexes from the beginning of each track. This is read-only.
     */
    fun crossCheckExtractor(context: Context, uri: Uri, startUs: Long, endUs: Long,
                            cancelled: java.util.concurrent.atomic.AtomicBoolean,
                            onProgress: (String) -> Unit): String {
        if (startUs < 0L || endUs <= startUs) return "نطاق المقارنة غير صالح."
        if (Build.VERSION.SDK_INT < 28) return "تتطلب مقارنة sampleSize إصدار Android 9 (API 28) أو أحدث."
        val started = SystemClock.elapsedRealtime()
        val lastThermalCheck = AtomicLong(started)
        val extractor = android.media.MediaExtractor()
        try {
            context.contentResolver.openFileDescriptor(uri, "r")?.let { pfd ->
                ParcelFileDescriptor.AutoCloseInputStream(pfd).channel.use { channel ->
                    val top = boxes(channel, 0L, channel.size(), cancelled)
                    val moov = top.singleOrNull { it.type == "moov" }
                        ?: return "تعذر تحديد صندوق moov واحد."
                    if (top.any { it.type == "moof" } ||
                        children(channel, moov, cancelled).any { it.type == "mvex" }) {
                        return "الملف fragmented MP4؛ هذه المقارنة لا تدعم trun/tfhd."
                    }
                    val traks = children(channel, moov, cancelled).filter { it.type == "trak" }
                    val tableTracks = traks.map { parseTrack(channel, it, cancelled) }
                    context.contentResolver.openFileDescriptor(uri, "r")?.use { source ->
                        extractor.setDataSource(source.fileDescriptor)
                    } ?: return "تعذر فتح الملف لمقارنة MediaExtractor."
                    if (extractor.trackCount == 0) return "لم يتم العثور على مسارات قابلة للمقارنة."
                    if (extractor.trackCount != traks.size) {
                        return "عدد مسارات MediaExtractor لا يطابق عدد trak؛ أوقفنا المقارنة لتجنب فهرسة خاطئة."
                    }

                    val trackCount = extractor.trackCount
                    val mimes = (0 until trackCount).map { i ->
                        extractor.getTrackFormat(i).getString(android.media.MediaFormat.KEY_MIME) ?: "unknown"
                    }
                    val visited = LongArray(trackCount)
                    val windowCounts = LongArray(trackCount)
                    val beforeCounts = LongArray(trackCount)
                    val afterCounts = LongArray(trackCount)
                    val tableDeclaredMismatch = LongArray(trackCount)
                    val tableReadMismatch = LongArray(trackCount)
                    val declaredReadMismatch = LongArray(trackCount)
                    val tableZeros = LongArray(trackCount)
                    val declaredZeros = LongArray(trackCount)
                    val readZeros = LongArray(trackCount)
                    val tablePositiveDeclaredZero = LongArray(trackCount)
                    val tablePositiveReadZero = LongArray(trackCount)
                    val declaredPositiveReadZero = LongArray(trackCount)
                    val readUnavailable = LongArray(trackCount)
                    val readErrors = LongArray(trackCount)
                    val missingTableEntries = LongArray(trackCount)
                    val firstMismatch = LongArray(trackCount) { -1L }
                    val examples = Array(trackCount) { mutableListOf<String>() }
                    val finished = BooleanArray(trackCount)
                    val boundaryIndexes = LongArray(trackCount) { -1L }
                    val maxSampleBytes = 64L * 1024L * 1024L
                    var sampleBuffer = ByteBuffer.allocate(64 * 1024)
                    var totalVisited = 0L
                    var reachedEndOfExtractor = false

                    val report = StringBuilder()
                    report.append("مطابقة ثلاثية مستقلة: stsz/stz2 مقابل sampleSize وreadSampleData\n")
                    report.append("الملف الأصلي للقراءة فقط؛ لم تتم كتابة أو تعديل أي بيانات.\n")
                    report.append("نطاق PTS: ").append(formatTime(startUs)).append(" إلى ")
                        .append(formatTime(endUs)).append("\n")
                    report.append("العد يبدأ من العينة الأولى في كل مسار، دون seek؛ أرقام العينات مطلقة.\n")
                    report.append("ستتوقف المقارنة لكل مسار عند حد آمن بعد النطاق (الصوت عند أول عينة لاحقة، والفيديو عند sync لاحق لإكمال GOP).\n\n")

                    for (i in 0 until trackCount) extractor.selectTrack(i)
                    while (true) {
                        check(cancelled, started, lastThermalCheck, context)
                        if (SystemClock.elapsedRealtime() - started > 10L * 60L * 1000L) {
                            throw IllegalStateException("تجاوزت المقارنة حد 10 دقائق؛ أوقفناها لحماية الهاتف.")
                        }
                        val pts = extractor.sampleTime
                        if (pts < 0L) {
                            reachedEndOfExtractor = true
                            break
                        }
                        val trackIndex = extractor.sampleTrackIndex
                        if (trackIndex !in 0 until trackCount) {
                            if (!extractor.advance()) {
                                reachedEndOfExtractor = true
                                break
                            }
                            continue
                        }
                        if (!finished[trackIndex]) {
                            val absoluteIndex = visited[trackIndex]
                            val mime = mimes[trackIndex]
                            val isVideo = mime.startsWith("video/")
                            val isSync = (extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0
                            val isSafeBoundary = pts > endUs && (!isVideo || isSync)
                            if (isSafeBoundary) {
                                finished[trackIndex] = true
                                boundaryIndexes[trackIndex] = absoluteIndex + 1L
                                visited[trackIndex]++
                            } else {
                                visited[trackIndex]++
                                when {
                                    pts < startUs -> beforeCounts[trackIndex]++
                                    pts > endUs -> afterCounts[trackIndex]++
                                    else -> {
                                        windowCounts[trackIndex]++
                                        val table = tableTracks[trackIndex]
                                        val tableSize = if (table != null &&
                                            absoluteIndex < table.sampleSizes.size.toLong()) {
                                            table.sampleSizes[absoluteIndex.toInt()]
                                        } else null
                                        val declaredSize = extractor.sampleSize
                                        var readSize = -1
                                        if (declaredSize >= 0L && declaredSize <= maxSampleBytes) {
                                            val needed = declaredSize.toInt().coerceAtLeast(1)
                                            if (needed > sampleBuffer.capacity()) {
                                                sampleBuffer = ByteBuffer.allocate(needed)
                                            }
                                            sampleBuffer.clear()
                                            readSize = try { extractor.readSampleData(sampleBuffer, 0) } catch (_: RuntimeException) { -1 }
                                            if (readSize < 0) readErrors[trackIndex]++
                                        } else {
                                            readUnavailable[trackIndex]++
                                        }
                                        if (tableSize == null) {
                                            missingTableEntries[trackIndex]++
                                        } else {
                                            if (tableSize == 0L) tableZeros[trackIndex]++
                                            if (declaredSize == 0L) declaredZeros[trackIndex]++
                                            if (readSize == 0) readZeros[trackIndex]++
                                            if (tableSize > 0L && declaredSize == 0L) tablePositiveDeclaredZero[trackIndex]++
                                            if (tableSize > 0L && readSize == 0) tablePositiveReadZero[trackIndex]++
                                            if (declaredSize > 0L && readSize == 0) declaredPositiveReadZero[trackIndex]++
                                            if (tableSize != declaredSize) tableDeclaredMismatch[trackIndex]++
                                            if (readSize >= 0 && tableSize != readSize.toLong()) tableReadMismatch[trackIndex]++
                                            if (readSize >= 0 && declaredSize != readSize.toLong()) declaredReadMismatch[trackIndex]++
                                            if ((tableSize != declaredSize || (readSize >= 0 && tableSize != readSize.toLong())) &&
                                                firstMismatch[trackIndex] < 0L) {
                                                firstMismatch[trackIndex] = absoluteIndex + 1L
                                            }
                                            if (examples[trackIndex].size < 24 &&
                                                (tableSize != declaredSize || (readSize >= 0 && tableSize != readSize.toLong()))) {
                                                examples[trackIndex].add(
                                                    "#" + (absoluteIndex + 1L) + " PTS=" + formatTime(pts) +
                                                        " stsz=" + tableSize + " sampleSize=" + declaredSize +
                                                        " readSampleData=" + readSize + " flags=" + extractor.sampleFlags
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        totalVisited++
                        if (totalVisited % 5000L == 0L) {
                            onProgress("مطابقة ثلاثية: تمت مراجعة " + totalVisited + " عينة من بداية المسارات...")
                        }
                        if (finished.all { it }) break
                        if (!extractor.advance()) {
                            reachedEndOfExtractor = true
                            break
                        }
                    }

                    var completedTracks = 0
                    var partialTracks = 0
                    for (trackIndex in 0 until trackCount) {
                        val table = tableTracks[trackIndex]
                        if (table == null) {
                            partialTracks++
                            report.append("المسار ").append(trackIndex).append(" (").append(mimes[trackIndex])
                                .append("): تعذر تحليل جداول MP4 لهذا المسار.\n\n")
                            continue
                        }
                        val expectedPrefix = when (table.handler) {
                            "vide" -> "video/"
                            "soun" -> "audio/"
                            else -> ""
                        }
                        if (expectedPrefix.isNotEmpty() && !mimes[trackIndex].startsWith(expectedPrefix)) {
                            report.append("المسار ").append(trackIndex)
                                .append(": handler=").append(table.handler)
                                .append(" لا يطابق MIME=").append(mimes[trackIndex])
                                .append("؛ لا نعتمد نتائج مطابقة هذا المسار.\n\n")
                            partialTracks++
                            continue
                        }
                        val stoppedAtSafeBoundary = boundaryIndexes[trackIndex] > 0L
                        val consumedWholeTrack = table.sampleSizes.isNotEmpty() &&
                            visited[trackIndex] == table.sampleSizes.size.toLong()
                        val trackComparisonComplete = stoppedAtSafeBoundary || consumedWholeTrack
                        if (trackComparisonComplete) completedTracks++ else partialTracks++
                        report.append("المسار ").append(trackIndex).append(" (").append(mimes[trackIndex])
                            .append(", track_ID=").append(table.trackId).append(")\n")
                        report.append("عينات جدول الأحجام=").append(table.sampleSizes.size)
                            .append(" | عينات تم تجاوزها من بداية المسار=").append(visited[trackIndex]).append("\n")
                        report.append("حالة المقارنة: ").append(if (trackComparisonComplete)
                            if (stoppedAtSafeBoundary) "اكتملت عند حد آمن بعد النطاق" else "وصلت إلى نهاية عينات المسار"
                            else "جزئية؛ لم يُثبت الوصول إلى حد آمن أو نهاية المسار").append("\n")
                        report.append("داخل نافذة PTS=").append(windowCounts[trackIndex])
                            .append(" | قبلها=").append(beforeCounts[trackIndex])
                            .append(" | بعد النطاق قبل حد التوقف=").append(afterCounts[trackIndex]).append("\n")
                        report.append("أول عينة حد آمن بعد النطاق=#")
                            .append(if (boundaryIndexes[trackIndex] > 0L) boundaryIndexes[trackIndex] else "لم يُرصد قبل EOS").append("\n")
                        report.append("داخل النافذة: صفر stsz=").append(tableZeros[trackIndex])
                            .append(" | صفر sampleSize=").append(declaredZeros[trackIndex])
                            .append(" | صفر readSampleData=").append(readZeros[trackIndex]).append("\n")
                        report.append("اختلافات الأحجام: stsz/sampleSize=").append(tableDeclaredMismatch[trackIndex])
                            .append(" | stsz/readSampleData=").append(tableReadMismatch[trackIndex])
                            .append(" | sampleSize/readSampleData=").append(declaredReadMismatch[trackIndex]).append("\n")
                        report.append("حالات مهمة: stsz موجب وsampleSize صفر=").append(tablePositiveDeclaredZero[trackIndex])
                            .append(" | stsz موجب وreadSampleData صفر=").append(tablePositiveReadZero[trackIndex])
                            .append(" | sampleSize موجب وreadSampleData صفر=").append(declaredPositiveReadZero[trackIndex])
                            .append(" | تعذر قراءة العينة بسبب حجم/حجم معلن غير صالح=").append(readUnavailable[trackIndex])
                            .append(" | أخطاء readSampleData=").append(readErrors[trackIndex]).append("\n")
                        if (missingTableEntries[trackIndex] > 0L) {
                            report.append("عينات بلا مدخل مقابل في جدول الأحجام=").append(missingTableEntries[trackIndex]).append("\n")
                        }
                        if (firstMismatch[trackIndex] > 0L) {
                            report.append("أول فهرس مختلف=").append(firstMismatch[trackIndex]).append("\n")
                            report.append("أمثلة الاختلافات (حتى 24):\n")
                            examples[trackIndex].forEach { report.append("- ").append(it).append("\n") }
                        } else if (windowCounts[trackIndex] > 0L && missingTableEntries[trackIndex] == 0L) {
                            report.append("نتيجة المقارنة: الأحجام الثلاثة متطابقة داخل النافذة، حيث أمكن قراءة العينة.\n")
                        }
                        if (boundaryIndexes[trackIndex] < 0L && !reachedEndOfExtractor) {
                            report.append("ملاحظة: لم يُرصد حد توقف مستقل لهذا المسار قبل انتهاء المقارنة.\n")
                        }
                        report.append("\n")
                    }
                    report.append("إجمالي العينات التي مر بها المستخرج=").append(totalVisited)
                        .append(" | وصل إلى نهاية المستخرج=").append(if (reachedEndOfExtractor) "نعم" else "لا؛ توقفت المسارات عند حدود آمنة").append("\n")
                    report.append("المسارات المكتملة=").append(completedTracks).append("/").append(trackCount)
                        .append(" | المسارات الجزئية/غير المطابقة=").append(partialTracks).append("\n")
                    report.append("تنبيه: مطابقة الفهارس تعتمد على ترتيب المسارات الذي يعرضه MediaExtractor مقابل ترتيب trak داخل moov؛ عند وجود مسارات متعددة من النوع نفسه يجب التحقق من track_ID وhandler.\n")
                    report.append("هذه مقارنة بنيوية ثلاثية؛ لا تفك H.264 ولا تثبت سلامة الصورة المعروضة.")
                    return report.toString()
                }
            } ?: return "تعذر فتح الملف للقراءة."
        } catch (_: CancellationException) {
            return "أُلغيت المقارنة؛ الملف الأصلي لم يتم تعديله."
        } catch (t: Throwable) {
            return "تعذرت المقارنة: " + t.javaClass.simpleName + ": " +
                (t.message ?: "خطأ غير معروف") + "\nالملف الأصلي لم يتم تعديله."
        } finally {
            try { extractor.release() } catch (_: Throwable) {}
        }
    }

    internal fun formatTime(us: Long): String {
        if (us < 0L) return "غير متاح"
        val seconds = us / 1_000_000L
        return String.format(java.util.Locale.US, "%02d:%02d.%03d",
            seconds / 60L, seconds % 60L, (us % 1_000_000L) / 1_000L)
    }

    private data class Mapping(
        val mapped: Long, val bytesInsideMdat: Long, val zeroSamples: Long,
        val zeroOffsetsInsideMdat: Long, val outsideFile: Long, val outsideMdat: Long,
        val mappingErrors: Long, val firstZeroSample: Long, val lastZeroSample: Long,
        val firstZeroOffset: Long, val lastZeroOffset: Long,
        val lastNonZeroBeforeZero: Long, val firstNonZeroAfterZero: Long,
        val timingSamples: Long, val durationTicks: Long
    )

    private fun mapSamples(t: TrackTables, mdats: List<Mdat>, fileSize: Long,
                           cancelled: java.util.concurrent.atomic.AtomicBoolean, started: Long,
                           lastThermalCheck: AtomicLong, context: Context): Mapping {
        var sample = 0L
        var mapped = 0L
        var bytesIn = 0L
        var zeros = 0L
        var zeroIn = 0L
        var outsideFile = 0L
        var outsideMdat = 0L
        var errors = 0L
        var firstZero = -1L
        var lastZero = -1L
        var firstZeroOffset = -1L
        var lastZeroOffset = -1L
        var lastNonZeroBefore = -1L
        var firstNonZeroAfter = -1L
        var seenZero = false
        var timingSamples = 0L
        var duration = 0L
        for (r in t.stts) {
            timingSamples = safeAdd(timingSamples, r.count)
            duration = safeAdd(duration, safeMultiply(r.count, r.value))
        }
        if (t.stsc.isEmpty() || t.chunkOffsets.isEmpty()) {
            return Mapping(0, 0, t.sampleSizes.count { it == 0L }.toLong(), 0, 0, 0,
                t.sampleSizes.size.toLong(), -1, -1, -1, -1, -1, -1, timingSamples, duration)
        }
        var stscIndex = 0
        for (chunkIndex in t.chunkOffsets.indices) {
            if (chunkIndex % 512 == 0) check(cancelled, started, lastThermalCheck, context)
            val chunkNumber = chunkIndex.toLong() + 1L
            while (stscIndex + 1 < t.stsc.size && t.stsc[stscIndex + 1].firstChunk <= chunkNumber) stscIndex++
            val rule = t.stsc[stscIndex]
            if (rule.firstChunk > chunkNumber || rule.samplesPerChunk <= 0L) {
                errors++
                continue
            }
            var offset = t.chunkOffsets[chunkIndex]
            var n = 0L
            while (n < rule.samplesPerChunk && sample < t.sampleSizes.size.toLong()) {
                if (sample % 8192L == 0L) check(cancelled, started, lastThermalCheck, context)
                val size = t.sampleSizes[sample.toInt()]
                val end = if (size > Long.MAX_VALUE - offset) Long.MAX_VALUE else offset + size
                mapped++
                if (offset < 0L || end > fileSize || end < offset) outsideFile++
                val inMdat = mdats.any { offset >= it.start && end <= it.end && (size > 0L || offset <= it.end) }
                if (inMdat) bytesIn = safeAdd(bytesIn, size) else outsideMdat++
                if (size == 0L) {
                    zeros++
                    if (inMdat) zeroIn++
                    if (!seenZero) {
                        firstZero = sample + 1L
                        firstZeroOffset = offset
                        seenZero = true
                    }
                    lastZero = sample + 1L
                    lastZeroOffset = offset
                } else if (!seenZero) {
                    lastNonZeroBefore = sample + 1L
                } else if (firstNonZeroAfter < 0L) {
                    firstNonZeroAfter = sample + 1L
                }
                offset = end
                sample++
                n++
            }
            if (sample >= t.sampleSizes.size.toLong()) break
        }
        if (sample < t.sampleSizes.size.toLong()) errors += t.sampleSizes.size.toLong() - sample
        return Mapping(mapped, bytesIn, zeros, zeroIn, outsideFile, outsideMdat, errors,
            firstZero, lastZero, firstZeroOffset, lastZeroOffset, lastNonZeroBefore,
            firstNonZeroAfter, timingSamples, duration)
    }

    private fun parseTrack(ch: FileChannel, trak: Box, cancelled: java.util.concurrent.atomic.AtomicBoolean): TrackTables? {
        val trakChildren = children(ch, trak, cancelled)
        val tkhd = trakChildren.firstOrNull { it.type == "tkhd" }
        val trackId = tkhd?.let { parseTrackId(ch, it) } ?: -1L
        val mdia = trakChildren.firstOrNull { it.type == "mdia" } ?: return null
        val mdiaChildren = children(ch, mdia, cancelled)
        val hdlr = mdiaChildren.firstOrNull { it.type == "hdlr" } ?: return null
        val handler = readAscii(ch, hdlr.payload + 8L, 4)
        val mdhd = mdiaChildren.firstOrNull { it.type == "mdhd" }
        val timescale = mdhd?.let { parseTimescale(ch, it) } ?: -1L
        val minf = mdiaChildren.firstOrNull { it.type == "minf" } ?: return null
        val stbl = children(ch, minf, cancelled).firstOrNull { it.type == "stbl" } ?: return null
        val tableBoxes = children(ch, stbl, cancelled)
        val stszBox = tableBoxes.firstOrNull { it.type == "stsz" }
        val stz2Box = tableBoxes.firstOrNull { it.type == "stz2" }
        val stsdBox = tableBoxes.firstOrNull { it.type == "stsd" }
        val stscBox = tableBoxes.firstOrNull { it.type == "stsc" }
        val stcoBox = tableBoxes.firstOrNull { it.type == "stco" || it.type == "co64" }
        val sttsBox = tableBoxes.firstOrNull { it.type == "stts" }
        val cttsBox = tableBoxes.firstOrNull { it.type == "ctts" }
        val stssBox = tableBoxes.firstOrNull { it.type == "stss" }
        val sizes = when {
            stszBox != null -> parseStsz(ch, stszBox, cancelled)
            stz2Box != null -> parseStz2(ch, stz2Box, cancelled)
            else -> LongArray(0)
        }
        val descriptionCount = stsdBox?.let { parseStsdCount(ch, it, cancelled) } ?: 0L
        val stsc = stscBox?.let { parseStsc(ch, it, cancelled) } ?: emptyList()
        val offsets = stcoBox?.let { parseOffsets(ch, it, cancelled) } ?: LongArray(0)
        val stts = sttsBox?.let { parseRuns(ch, it, false, cancelled).first } ?: emptyList()
        val cttsParsed = cttsBox?.let { parseRuns(ch, it, true, cancelled) }
        val ctts = cttsParsed?.first ?: emptyList()
        val cttsVersion = cttsParsed?.second ?: 0
        val sync = stssBox?.let { parseSync(ch, it, cancelled) }
        return TrackTables(handler, trackId, timescale, sizes, stsc, offsets, stts, ctts,
            cttsVersion, sync, stszBox != null, stz2Box != null, descriptionCount,
            stscBox != null, stcoBox != null, sttsBox != null)
    }

    private fun parseStsz(ch: FileChannel, b: Box, cancelled: java.util.concurrent.atomic.AtomicBoolean): LongArray {
        require(b.end - b.payload >= 12L) { "stsz truncated" }
        val fixed = u32(ch, b.payload + 4L)
        val count = u32(ch, b.payload + 8L)
        require(count <= 1_000_000L) { "stsz sample_count exceeds 1,000,000 safety limit" }
        val result = LongArray(count.toInt())
        if (fixed != 0L) {
            java.util.Arrays.fill(result, fixed)
        } else {
            require(12L + count * 4L <= b.end - b.payload) { "stsz entries truncated" }
            for (i in result.indices) {
                if (i % 8192 == 0 && cancelled.get()) throw CancellationException()
                result[i] = u32(ch, b.payload + 12L + i * 4L)
            }
        }
        return result
    }

    private fun parseStz2(ch: FileChannel, b: Box, cancelled: java.util.concurrent.atomic.AtomicBoolean): LongArray {
        require(b.end - b.payload >= 12L) { "stz2 truncated" }
        val fieldSize = u8(ch, b.payload + 7L)
        val count = u32(ch, b.payload + 8L)
        require(count <= 1_000_000L) { "stz2 sample_count exceeds 1,000,000 safety limit" }
        val requiredBytes = when (fieldSize) {
            4 -> (count + 1L) / 2L
            8 -> count
            16 -> count * 2L
            else -> throw IllegalArgumentException("unsupported stz2 field_size=$fieldSize")
        }
        require(12L + requiredBytes <= b.end - b.payload) { "stz2 entries truncated" }
        val raw = read(ch, b.payload + 12L, requiredBytes.toInt())
        return unpackCompactSizes(raw, fieldSize, count.toInt())
    }

    internal fun unpackCompactSizes(raw: ByteArray, fieldSize: Int, count: Int): LongArray {
        require(count >= 0)
        val needed = when (fieldSize) {
            4 -> (count.toLong() + 1L) / 2L
            8 -> count.toLong()
            16 -> count.toLong() * 2L
            else -> throw IllegalArgumentException("unsupported compact sample size width")
        }
        require(needed <= raw.size.toLong()) { "compact sample-size data truncated" }
        return LongArray(count) { i ->
            when (fieldSize) {
                4 -> {
                    val v = raw[i / 2].toInt() and 0xff
                    if (i % 2 == 0) (v ushr 4).toLong() else (v and 0x0f).toLong()
                }
                8 -> (raw[i].toInt() and 0xff).toLong()
                else -> (((raw[i * 2].toInt() and 0xff) shl 8) or
                    (raw[i * 2 + 1].toInt() and 0xff)).toLong()
            }
        }
    }

    private fun parseStsdCount(ch: FileChannel, b: Box, cancelled: java.util.concurrent.atomic.AtomicBoolean): Long {
        require(b.end - b.payload >= 8L) { "stsd truncated" }
        val declared = u32(ch, b.payload + 4L)
        require(declared <= 100_000L) { "stsd entry_count exceeds safety limit" }
        val entries = boxes(ch, b.payload + 8L, b.end, cancelled)
        require(entries.size.toLong() == declared) { "stsd entry_count does not match sample-entry boxes" }
        return declared
    }

    internal fun validateStscEntries(entries: List<Triple<Long, Long, Long>>, chunkCount: Long, descriptionCount: Long, sampleCount: Long): List<String> {
        val issues = mutableListOf<String>()
        if (entries.isEmpty()) return listOf("stsc بلا entries")
        if (entries[0].first != 1L) issues += "أول stsc.first_chunk يجب أن يساوي 1"
        var previous = 0L
        entries.forEachIndexed { index, entry ->
            val (first, perChunk, description) = entry
            if (first <= previous) issues += "stsc.first_chunk غير متزايد عند entry ${index + 1}"
            if (perChunk <= 0L) issues += "stsc.samples_per_chunk يساوي صفرًا عند entry ${index + 1}"
            if (first < 1L || first > chunkCount) issues += "stsc.first_chunk خارج عدد chunks عند entry ${index + 1}"
            if (description < 1L || description > descriptionCount) issues += "stsc.sample_description_index خارج stsd عند entry ${index + 1}"
            previous = first
        }
        var expectedSamples = 0L
        entries.forEachIndexed { index, entry ->
            val first = entry.first
            val last = if (index + 1 < entries.size) entries[index + 1].first - 1L else chunkCount
            val chunksInRun = (last - first + 1L).coerceAtLeast(0L)
            if (entry.second > 0L && chunksInRun > 0L) {
                val addition = if (chunksInRun > Long.MAX_VALUE / entry.second) Long.MAX_VALUE else chunksInRun * entry.second
                expectedSamples = safeAdd(expectedSamples, addition)
            }
        }
        if (expectedSamples != sampleCount) issues += "stsc يوزع $expectedSamples عينة بينما جدول الأحجام يحتوي $sampleCount"
        return issues.distinct()
    }
    private fun parseStsc(ch: FileChannel, b: Box, cancelled: java.util.concurrent.atomic.AtomicBoolean): List<Stsc> {
        require(b.end - b.payload >= 8L) { "stsc truncated" }
        val count = u32(ch, b.payload + 4L)
        require(count <= 500_000L && 8L + count * 12L <= b.end - b.payload) { "stsc entries exceed safety limit or are invalid" }
        return (0 until count.toInt()).map { i ->
            if (i % 8192 == 0 && cancelled.get()) throw CancellationException()
            val p = b.payload + 8L + i * 12L
            Stsc(u32(ch, p), u32(ch, p + 4L), u32(ch, p + 8L))
        }
    }

    private fun parseOffsets(ch: FileChannel, b: Box, cancelled: java.util.concurrent.atomic.AtomicBoolean): LongArray {
        require(b.end - b.payload >= 8L) { "chunk offset table truncated" }
        val count = u32(ch, b.payload + 4L)
        val wide = b.type == "co64"
        val width = if (wide) 8L else 4L
        require(count <= 1_000_000L && 8L + count * width <= b.end - b.payload) { "chunk offsets exceed safety limit or are invalid" }
        return LongArray(count.toInt()) { i ->
            if (i % 8192 == 0 && cancelled.get()) throw CancellationException()
            if (wide) {
                val v = i64(ch, b.payload + 8L + i * 8L)
                require(v >= 0L) { "co64 offset exceeds signed address range" }
                v
            } else u32(ch, b.payload + 8L + i * 4L)
        }
    }

    private fun parseRuns(ch: FileChannel, b: Box, composition: Boolean, cancelled: java.util.concurrent.atomic.AtomicBoolean): Pair<List<Run>, Int> {
        require(b.end - b.payload >= 8L) { "timing table truncated" }
        val version = u8(ch, b.payload)
        require(version == 0 || (composition && version == 1)) { "unsupported timing table version $version" }
        val count = u32(ch, b.payload + 4L)
        require(count <= 500_000L && 8L + count * 8L <= b.end - b.payload) { "timing entries exceed safety limit or are invalid" }
        val runs = (0 until count.toInt()).map { i ->
            if (i % 8192 == 0 && cancelled.get()) throw CancellationException()
            val p = b.payload + 8L + i * 8L
            val n = u32(ch, p)
            val raw = u32(ch, p + 4L)
            val value = if (composition && version == 1) raw.toInt().toLong() else raw
            Run(n, value)
        }
        return runs to version
    }

    private fun parseSync(ch: FileChannel, b: Box, cancelled: java.util.concurrent.atomic.AtomicBoolean): LongArray {
        require(b.end - b.payload >= 8L) { "stss truncated" }
        val count = u32(ch, b.payload + 4L)
        require(count <= 1_000_000L && 8L + count * 4L <= b.end - b.payload) { "stss entries exceed safety limit or are invalid" }
        return LongArray(count.toInt()) { i ->
            if (i % 8192 == 0 && cancelled.get()) throw CancellationException()
            u32(ch, b.payload + 8L + i * 4L)
        }
    }

    private fun parseTrackId(ch: FileChannel, b: Box): Long {
        val version = u8(ch, b.payload)
        return if (version == 1) u32(ch, b.payload + 20L) else u32(ch, b.payload + 12L)
    }

    private fun parseTimescale(ch: FileChannel, b: Box): Long {
        val version = u8(ch, b.payload)
        return if (version == 1) u32(ch, b.payload + 20L) else u32(ch, b.payload + 12L)
    }

    private fun validateRuns(runs: List<Run>, expected: Long, name: String, issues: MutableList<String>) {
        val count = runs.fold(0L) { a, r -> safeAdd(a, r.count) }
        if (count != expected) issues += "$name يغطي $count عينة بينما stsz يحتوي $expected"
        if (runs.any { it.count == 0L }) issues += "$name يحتوي run بعدد صفر"
    }

    private fun boxes(ch: FileChannel, start: Long, end: Long,
                      cancelled: java.util.concurrent.atomic.AtomicBoolean): List<Box> {
        val out = mutableListOf<Box>()
        var p = start
        while (p + 8L <= end) {
            if (cancelled.get() || Thread.currentThread().isInterrupted) throw CancellationException()
            val size32 = u32(ch, p)
            val type = readAscii(ch, p + 4L, 4)
            var header = 8L
            val size = when (size32) {
                0L -> end - p
                1L -> { header = 16L; i64(ch, p + 8L).also { require(it >= 16L) { "invalid largesize in $type" } } }
                else -> size32
            }
            require(size >= header && size <= end - p) { "box $type exceeds parent/file bounds at $p" }
            out += Box(type, p, p + header, p + size)
            p += size
        }
        require(p == end) { "trailing bytes or truncated box header in container" }
        return out
    }

    private fun children(ch: FileChannel, parent: Box, cancelled: java.util.concurrent.atomic.AtomicBoolean): List<Box> =
        boxes(ch, parent.payload, parent.end, cancelled)

    private fun readAscii(ch: FileChannel, at: Long, n: Int): String =
        String(read(ch, at, n), Charsets.US_ASCII)

    private fun primitive(ch: FileChannel, at: Long, length: Int): ByteBuffer {
        require(at >= 0L && at <= ch.size() - length.toLong()) { "read outside file bounds at $at" }
        val buffer = primitiveBuffers.get()
        buffer.clear()
        buffer.limit(length)
        var position = at
        while (buffer.hasRemaining()) {
            val got = ch.read(buffer, position)
            if (got <= 0) throw IllegalStateException("unexpected EOF at $position")
            position += got
        }
        buffer.flip()
        return buffer
    }

    private fun u8(ch: FileChannel, at: Long): Int = primitive(ch, at, 1).get().toInt() and 0xff
    private fun u32(ch: FileChannel, at: Long): Long = primitive(ch, at, 4).int.toLong() and 0xffffffffL
    private fun i64(ch: FileChannel, at: Long): Long = primitive(ch, at, 8).long

    private fun read(ch: FileChannel, at: Long, n: Int): ByteArray {
        require(at >= 0L && n >= 0 && at <= ch.size() - n.toLong()) { "read outside file bounds at $at" }
        val buffer = ByteBuffer.allocate(n)
        var position = at
        while (buffer.hasRemaining()) {
            val got = ch.read(buffer, position)
            if (got <= 0) throw IllegalStateException("unexpected EOF at $position")
            position += got
        }
        return buffer.array()
    }

    private fun safeAdd(a: Long, b: Long): Long =
        if (b > 0L && a > Long.MAX_VALUE - b) Long.MAX_VALUE else a + b
    private fun safeMultiply(a: Long, b: Long): Long =
        if (a == 0L || b == 0L) 0L else if (a > Long.MAX_VALUE / b) Long.MAX_VALUE else a * b

    private fun check(cancelled: java.util.concurrent.atomic.AtomicBoolean, started: Long,
                      lastThermalCheck: AtomicLong, context: Context) {
        if (cancelled.get() || Thread.currentThread().isInterrupted) throw CancellationException()
        val now = SystemClock.elapsedRealtime()
        if (now - started > 10L * 60L * 1000L) throw IllegalStateException("تجاوز الفحص الحد الوقائي البالغ 10 دقائق.")
        val previousThermalCheck = lastThermalCheck.get()
        if (Build.VERSION.SDK_INT >= 29 && now - previousThermalCheck >= 2_000L &&
            lastThermalCheck.compareAndSet(previousThermalCheck, now)) {
            val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
            if (pm != null && pm.currentThermalStatus >= PowerManager.THERMAL_STATUS_SEVERE) {
                throw IllegalStateException("أوقفنا الفحص لحماية الهاتف من الحرارة الشديدة.")
            }
        }
    }
}
