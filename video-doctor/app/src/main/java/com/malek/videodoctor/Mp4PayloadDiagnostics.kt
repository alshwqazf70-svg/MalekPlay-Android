package com.malek.videodoctor

import android.content.Context
import android.net.Uri
import android.os.PowerManager
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Reads every AVC sample in the requested PTS interval directly from ISO-BMFF chunk offsets.
 * The source descriptor is opened read-only; no output or mutation is performed.
 */
object Mp4PayloadDiagnostics {
    private val scalarBuffer = ThreadLocal<ByteBuffer>()
    private val sampleBuffer = ThreadLocal<ByteArray>()
    private data class Box(val type: String, val payload: Long, val end: Long)
    private data class Run(val count: Long, val value: Long)
    internal data class StscEntry(val firstChunk: Long, val samplesPerChunk: Long, val descriptionIndex: Long)
    private data class Sample(val index: Int, val offset: Long, val size: Int, val pts: Long, val chunk: Int, val chunkEnd: Long, val descriptionIndex: Long)
    private data class Description(val codec: String, val avc: AvcConfig?)
    private data class AvcConfig(val lengthSize: Int, val valid: Boolean, val detail: String)
    internal data class NalCheck(val valid: Boolean, val count: Int, val summary: String)

    fun inspect(context: Context, uri: Uri, startUs: Long, endUs: Long,
                cancelled: AtomicBoolean, progress: (String) -> Unit): String {
        if (startUs < 0 || endUs <= startUs) return "نطاق PTS غير صالح."
        val started = SystemClock.elapsedRealtime()
        try {
            context.contentResolver.openFileDescriptor(uri, "r")?.let { pfd ->
                ParcelFileDescriptor.AutoCloseInputStream(pfd).channel.use { ch ->
                    val fileSize = ch.size()
                    val top = boxes(ch, 0, fileSize, cancelled)
                    val moov = top.singleOrNull { it.type == "moov" } ?: return "تعذر تحديد moov واحد."
                    if (top.any { it.type == "moof" } || boxes(ch, moov.payload, moov.end, cancelled).any { it.type == "mvex" })
                        return "الملف fragmented MP4؛ فحص trun/tfhd غير مدعوم بعد."
                    val mdats = top.filter { it.type == "mdat" }.map { it.payload to it.end }
                    val traks = boxes(ch, moov.payload, moov.end, cancelled).filter { it.type == "trak" }
                    val out = StringBuilder()
                    out.append("الفحص المباشر لبايتات عينات H.264 من stsz + stsc + stco/co64\n")
                    out.append("الملف الأصلي مفتوح للقراءة فقط؛ لا كتابة ولا إعادة تغليف.\n")
                    out.append("نطاق PTS: ${fmt(startUs)} إلى ${fmt(endUs)}\n")
                    var foundVideo = false
                    for ((trackNo, trak) in traks.withIndex()) {
                        check(cancelled, started, context)
                        val tc = boxes(ch, trak.payload, trak.end, cancelled)
                        val mdia = tc.firstOrNull { it.type == "mdia" } ?: continue
                        val mc = boxes(ch, mdia.payload, mdia.end, cancelled)
                        val handlerBox = mc.firstOrNull { it.type == "hdlr" } ?: continue
                        val handler = ascii(ch, handlerBox.payload + 8, 4)
                        if (handler != "vide") continue
                        foundVideo = true
                        val mdhd = mc.firstOrNull { it.type == "mdhd" } ?: error("mdhd مفقود")
                        val timescale = if (u8(ch, mdhd.payload) == 1) u32(ch, mdhd.payload + 20) else u32(ch, mdhd.payload + 12)
                        require(timescale > 0)
                        val minf = mc.first { it.type == "minf" }
                        val stbl = boxes(ch, minf.payload, minf.end, cancelled).first { it.type == "stbl" }
                        val tb = boxes(ch, stbl.payload, stbl.end, cancelled)
                        val sizeBox = tb.firstOrNull { it.type == "stsz" || it.type == "stz2" } ?: error("stsz/stz2 مفقود")
                        val stsc = tb.firstOrNull { it.type == "stsc" } ?: error("stsc مفقود")
                        val offsetsBox = tb.firstOrNull { it.type == "stco" || it.type == "co64" } ?: error("stco/co64 مفقود")
                        val stts = tb.firstOrNull { it.type == "stts" } ?: error("stts مفقود")
                        val sizes = parseSizes(ch, sizeBox, cancelled)
                        val sc = parseSc(ch, stsc, cancelled)
                        val chunks = parseOffsets(ch, offsetsBox, cancelled)
                        val decodeRuns = parseRuns(ch, stts, false, cancelled)
                        val cttsBox = tb.firstOrNull { it.type == "ctts" }
                        val compRuns = if (cttsBox != null) parseRuns(ch, cttsBox, true, cancelled) else emptyList()
                        val pts = presentationTimes(sizes.size, decodeRuns, compRuns, timescale, cancelled)
                        require(pts.size == sizes.size) { "تغطية جداول التوقيت لا تطابق عدد العينات" }
                        val descriptions = parseSampleDescriptions(ch, tb.firstOrNull { it.type == "stsd" }, cancelled)
                        val samples = mapSamples(sizes, sc, chunks, pts, descriptions.size, cancelled)
                        val chunkRanges = ArrayList<Triple<Int, Long, Long>>()
                        var lastChunk = -1
                        for (sample in samples) {
                            if (sample.chunk != lastChunk) {
                                chunkRanges.add(Triple(sample.chunk, sample.offset, sample.chunkEnd))
                                lastChunk = sample.chunk
                            }
                        }
                        val overlappingChunks = findOverlappingChunks(chunkRanges)
                        progress("اكتملت مطابقة جداول الفيديو؛ يجري تجهيز فحص جميع عينات النطاق.")
                        out.append("\nالمسار $trackNo: video | samples=${sizes.size} | chunks=${chunks.size} | timescale=$timescale\n")
                        out.append("أوصاف العينات stsd: ${descriptions.size} | أنواعها وتهيئتها: ${descriptions.mapIndexed { i, d -> "${i + 1}:${d.codec}:${d.avc?.detail ?: "لا يوجد avcC"}" }.joinToString(" | ")}\n")
                        val before = samples.indices.filter { pts[it] < startUs }.maxByOrNull { pts[it] }
                        val after = samples.indices.filter { pts[it] > endUs }.minByOrNull { pts[it] }
                        val region = samples.indices.filter { pts[it] in startUs..endUs }
                        val descriptionCounts = region.groupingBy { samples[it].descriptionIndex }.eachCount()
                        out.append("توزيع عينات النطاق حسب sample_description_index: ${descriptionCounts.entries.sortedBy { it.key }.joinToString(", ") { "${it.key}=${it.value}" }}\n")
                        out.append("عينات النطاق المطلوب: ${region.size} | عينة سياقية قبله: ${before?.plus(1) ?: "لا يوجد"} | بعده: ${after?.plus(1) ?: "لا يوجد"}\n")
                        var parsed = 0L
                        var malformed = 0L
                        var empty = 0L
                        var unsafe = 0L
                        var outsideMdat = 0L
                        var overlap = 0L
                        var unsupportedDescription = 0L
                        val failures = ArrayList<String>()
                        val validExamples = ArrayList<String>()
                        val contextResults = ArrayList<String>()
                        val contextSamples = listOfNotNull(before, after).distinct()
                        val reportSamples = region + contextSamples
                        out.append("يجري تحليل كل عينة داخل نافذة PTS؛ عينات السياق قبل/بعد تعرض للمقارنة فقط.\n")
                        for ((position, idx) in reportSamples.withIndex()) {
                            if (cancelled.get() || Thread.currentThread().isInterrupted) throw CancellationException()
                            if (position % 128 == 0) check(cancelled, started, context)
                            val countedInRange = position < region.size
                            val s = samples[idx]
                            val inMdat = mdats.any { s.offset >= it.first && s.offset <= it.second && s.size.toLong() <= it.second - s.offset }
                            val next = samples.getOrNull(idx + 1)?.takeIf { it.chunk == s.chunk }
                            val nextOffset = next?.offset
                            val boundaryOk = if (nextOffset != null)
                                s.offset <= nextOffset && s.size.toLong() <= nextOffset - s.offset
                            else s.offset <= s.chunkEnd && s.size.toLong() <= s.chunkEnd - s.offset
                            val chunkOverlap = s.chunk in overlappingChunks
                            val rangeSafe = !chunkOverlap && mdats.any {
                                isSampleRangeSafe(s.offset, s.size, it.first, it.second, nextOffset, s.chunkEnd)
                            }
                            val desc = descriptions.getOrNull(s.descriptionIndex.toInt() - 1)
                            val config = desc?.avc
                            if (s.size == 0) {
                                if (countedInRange) empty++
                                else contextResults.add("#${idx + 1} PTS=${fmt(s.pts)}: عينة سياق بحجم صفر")
                            } else if (!inMdat || !rangeSafe || !boundaryOk) {
                                if (countedInRange) {
                                    if (!inMdat) outsideMdat++ else overlap++
                                    unsafe++
                                } else contextResults.add("#${idx + 1} PTS=${fmt(s.pts)}: خارج mdat أو حدود العينة/chunk غير آمنة")
                            } else if (s.size > 16 * 1024 * 1024) {
                                if (countedInRange) unsafe++
                                else contextResults.add("#${idx + 1} PTS=${fmt(s.pts)}: لم تُقرأ؛ الحجم يتجاوز الحد الآمن")
                            } else if (desc == null || config == null || !config.valid) {
                                if (countedInRange) unsupportedDescription++
                                else contextResults.add("#${idx + 1} PTS=${fmt(s.pts)}: لا توجد تهيئة AVC قابلة للتحقق")
                            } else {
                                var nal: NalCheck
                                var bytes = sampleBuffer.get() ?: ByteArray(256 * 1024).also { sampleBuffer.set(it) }
                                if (bytes.size < s.size) {
                                    bytes = ByteArray(s.size)
                                    sampleBuffer.set(bytes)
                                }
                                readSampleBytes(ch, s.offset, bytes, s.size, fileSize)
                                nal = inspectAvcPayload(bytes, s.size, config.lengthSize)
                                if (nal.valid) {
                                    if (countedInRange) {
                                        parsed++
                                        if (validExamples.size < 8) validExamples.add(
                                            "#${idx + 1} PTS=${fmt(s.pts)} size=${s.size} offset=${s.offset} desc=${s.descriptionIndex} | ${nal.summary}"
                                        )
                                    } else contextResults.add("#${idx + 1} PTS=${fmt(s.pts)}: NAL صالح بنيويًا | ${nal.summary}")
                                } else {
                                    if (countedInRange) {
                                        malformed++
                                        if (failures.size < 24) failures.add("#${idx + 1} PTS=${fmt(s.pts)} desc=${s.descriptionIndex}: ${nal.summary}")
                                    } else contextResults.add("#${idx + 1} PTS=${fmt(s.pts)}: فشل تحليل NAL | ${nal.summary}")
                                }
                            }
                            if (position % 256 == 0 || position == reportSamples.lastIndex) {
                                progress("تحليل عينات H.264: ${position + 1}/${reportSamples.size} | اجتازت البنية: $parsed | تعذر التحليل: $malformed")
                            }
                        }
                        out.append("\nنتيجة فحص النطاق الكامل:\n")
                        val classified = parsed + malformed + empty + unsafe + unsupportedDescription
                        val unclassified = (region.size.toLong() - classified).coerceAtLeast(0L)
                        out.append("داخل PTS: ${region.size} | اجتازت تحليل بنية NAL: $parsed | فشل تحليل NAL: $malformed | عينات حجمها صفر: $empty | غير آمنة/لم تُقرأ: $unsafe | خارج mdat: $outsideMdat | تداخل/حدود غير سليمة: $overlap | chunks متداخلة في المسار: ${overlappingChunks.size} | وصف/avcC غير مدعوم: $unsupportedDescription | غير مصنفة: $unclassified\n")
                        out.append("عينات سياق إضافية قبل/بعد النطاق: ${contextSamples.size}\n")
                        if (contextResults.isNotEmpty()) {
                            out.append("مقارنة العينات السياقية قبل/بعد النطاق:\n")
                            contextResults.forEach { out.append("- ").append(it).append("\n") }
                        }
                        if (validExamples.isNotEmpty()) {
                            out.append("أمثلة عينات اجتازت تحليل بنية NAL (حتى 8):\n")
                            validExamples.forEach { out.append("- ").append(it).append("\n") }
                        }
                        if (failures.isNotEmpty()) {
                            out.append("أمثلة فشل تحليل NAL (حتى 24؛ لا تعني وحدها تلف H.264):\n")
                            failures.forEach { out.append("- ").append(it).append("\n") }
                        }
                        out.append("\nمهم: فشل تحليل بنية NAL لا يثبت تلف الترميز؛ قد ينتج عن صيغة عينة غير مدعومة أو اختلافات في التهيئة. إثبات صلاحية H.264 يتطلب فك ترميز مستقل. الملف الأصلي للقراءة فقط.\n")
                    }
                    if (!foundVideo) out.append("لم يُعثر على مسار فيديو في trak.\n")
                    return out.toString()
                }
            } ?: return "تعذر فتح الملف للقراءة."
        } catch (_: CancellationException) {
            return "أُلغي الفحص؛ لم يتم تعديل الملف الأصلي."
        } catch (t: Throwable) {
            return "تعذر فحص بايتات العينات: ${t.javaClass.simpleName}: ${t.message ?: "خطأ غير معروف"}\nلم يتم تعديل الملف الأصلي."
        } finally {
            sampleBuffer.remove()
            scalarBuffer.remove()
        }
    }

    internal fun inspectAvcPayload(data: ByteArray, validSize: Int, lengthSize: Int): NalCheck {
        if (validSize < 0 || validSize > data.size) return NalCheck(false, 0, "حجم العينة خارج سعة الذاكرة")
        if (validSize == 0) return NalCheck(false, 0, "عينة فارغة")
        fun validHeader(at: Int): Boolean {
            if (at !in 0 until validSize) return false
            val h = data[at].toInt() and 255
            val type = h and 0x1f
            return (h and 0x80) == 0 && type in 1..23
        }
        if (lengthSize != 1 && lengthSize != 2 && lengthSize != 4) return NalCheck(false, 0, "طول NAL غير صالح حسب avcC")
        val widths = listOf(lengthSize)
        for (width in widths) {
            var p = 0
            var count = 0
            val types = ArrayList<Int>()
            var valid = true
            while (p < validSize && count < 512) {
                if (p > validSize - width) { valid = false; break }
                var n = 0L
                for (i in 0 until width) n = (n shl 8) or (data[p + i].toLong() and 255)
                p += width
                if (n < 2L || n > (validSize - p).toLong()) { valid = false; break }
                if (!validHeader(p)) { valid = false; break }
                types.add(data[p].toInt() and 0x1f)
                count++
                p += n.toInt()
            }
            if (valid && p == validSize && count > 0) {
                return NalCheck(true, count, "length-prefixed(width=$width,count=$count,types=${types.take(12).joinToString(",")})")
            }
        }
        val starts = ArrayList<Pair<Int, Int>>()
        var i = 0
        while (i + 3 <= validSize) {
            val width = when {
                data[i] == 0.toByte() && data[i + 1] == 0.toByte() && data[i + 2] == 1.toByte() -> 3
                i + 4 <= validSize && data[i] == 0.toByte() && data[i + 1] == 0.toByte() &&
                    data[i + 2] == 0.toByte() && data[i + 3] == 1.toByte() -> 4
                else -> 0
            }
            if (width > 0) { starts.add(i to width); i += width } else i++
        }
        if (starts.isNotEmpty() && starts.first().first == 0) {
            val types = ArrayList<Int>()
            var valid = true
            for ((index, start) in starts.withIndex()) {
                val header = start.first + start.second
                val end = starts.getOrNull(index + 1)?.first ?: validSize
                if (end - header < 2 || !validHeader(header)) { valid = false; break }
                types.add(data[header].toInt() and 0x1f)
            }
            if (valid && types.isNotEmpty()) return NalCheck(true, types.size, "Annex-B(count=${types.size},types=${types.take(12).joinToString(",")})")
        }
        return NalCheck(false, 0, "تعذر تفسير العينة كبنية NAL مكتملة")
    }

    private fun mapSamples(sizes: LongArray, sc: List<StscEntry>, chunks: LongArray, pts: LongArray,
                           descriptionCount: Int, cancel: AtomicBoolean): List<Sample> {
        require(sc.isNotEmpty() && chunks.isNotEmpty() && sizes.size == pts.size && descriptionCount > 0)
        require(sc.first().firstChunk == 1L) { "أول stsc.first_chunk يجب أن يساوي 1" }
        require(sc.zipWithNext().all { (a, b) -> b.firstChunk > a.firstChunk } &&
            sc.all { it.firstChunk in 1..chunks.size.toLong() && it.samplesPerChunk in 1..sizes.size.toLong() &&
                it.descriptionIndex in 1..descriptionCount.toLong() }) { "تسلسل stsc أو sample_description_index غير صالح" }
        var expectedSamples = 0L
        for (ci in chunks.indices) {
            if (cancel.get()) throw CancellationException()
            val entry = stscEntryForChunk(ci + 1L, sc) ?: error("لا توجد قاعدة stsc للـ chunk")
            expectedSamples = Math.addExact(expectedSamples, entry.samplesPerChunk)
        }
        require(expectedSamples == sizes.size.toLong()) { "توزيع stsc لا يطابق عدد عينات stsz/stz2" }
        val out = ArrayList<Sample>(sizes.size)
        var sample = 0
        for (ci in chunks.indices) {
            if (cancel.get()) throw CancellationException()
            val r = stscEntryForChunk(ci + 1L, sc) ?: error("لا توجد قاعدة stsc للـ chunk")
            val chunkStart = chunks[ci]
            var off = chunkStart
            val first = sample
            val take = minOf(r.samplesPerChunk, (sizes.size - sample).toLong()).toInt()
            repeat(take) {
                val size = sizes[sample]
                require(size in 0..(64L * 1024 * 1024)) { "حجم عينة خارج الحد الآمن عند #" + (sample + 1) + ": " + size }
                require(off <= Long.MAX_VALUE - size)
                out.add(Sample(sample, off, size.toInt(), pts[sample], ci + 1, 0, r.descriptionIndex))
                off += size
                sample++
            }
            for (j in first until sample) out[j] = out[j].copy(chunkEnd = off)
            if (sample == sizes.size) break
        }
        require(sample == sizes.size) { "توزيع stsc/stco لم يغط كل العينات" }
        return out
    }

    private fun presentationTimes(n:Int, stts:List<Run>, ctts:List<Run>, scale:Long, cancel:AtomicBoolean):LongArray {
        require(scale > 0L)
        require(stts.sumOf { it.count } == n.toLong()) { "مجموع stts لا يطابق عدد العينات" }
        if (ctts.isNotEmpty()) require(ctts.sumOf { it.count } == n.toLong()) { "مجموع ctts لا يطابق عدد العينات" }
        val result=LongArray(n); var index=0; var dts=0L
        for(r in stts) repeat(r.count.toInt()) {
            if(index>=n) return@repeat
            if(index%8192==0 && cancel.get()) throw CancellationException()
            result[index++]=dts; dts=Math.addExact(dts,r.value)
        }
        require(index==n) { "stts لا يغطي جميع العينات" }
        if(ctts.isNotEmpty()) {
            index=0
            for(r in ctts) repeat(r.count.toInt()) {
                if(index<n) { result[index]=Math.addExact(result[index],r.value); index++ }
            }
            require(index==n) { "ctts لا يغطي جميع العينات" }
        }
        // Convert presentation timestamps to microseconds without overflowing intermediate multiplication.
        for (i in result.indices) {
            val ticks = result[i]
            val whole = ticks / scale
            val remainder = ticks % scale
            result[i] = Math.addExact(Math.multiplyExact(whole, 1_000_000L), remainder * 1_000_000L / scale)
        }
        return result
    }

    private fun nearestIndex(pts:LongArray, targetUs:Long):Int {
        var best=-1; var delta=Long.MAX_VALUE
        for(i in pts.indices) { val d=kotlin.math.abs(pts[i]-targetUs); if(d<delta){delta=d;best=i} }
        return best
    }
    private fun nearestIndex(pts:LongArray, targetUs:Long, scale:Long)=nearestIndex(pts,targetUs)

    internal fun stscEntryForChunk(chunkNumber: Long, entries: List<StscEntry>): StscEntry? {
        if (chunkNumber < 1L || entries.isEmpty()) return null
        var low = 0
        var high = entries.size
        while (low < high) {
            val mid = (low + high) ushr 1
            if (entries[mid].firstChunk <= chunkNumber) low = mid + 1 else high = mid
        }
        return entries.getOrNull(low - 1)
    }

    internal fun findOverlappingChunks(ranges: List<Triple<Int, Long, Long>>): Set<Int> {
        val sorted = ranges.sortedBy { it.second }
        val activeByEnd = java.util.PriorityQueue<Triple<Int, Long, Long>>(compareBy { it.third })
        val activeIds = LinkedHashSet<Int>()
        val unmarkedActiveIds = LinkedHashSet<Int>()
        val overlaps = LinkedHashSet<Int>()
        for (range in sorted) {
            while (activeByEnd.isNotEmpty() && activeByEnd.peek().third <= range.second) {
                val expired = activeByEnd.poll()
                activeIds.remove(expired.first)
                unmarkedActiveIds.remove(expired.first)
            }
            if (range.third <= range.second) continue
            if (activeIds.isNotEmpty()) {
                overlaps.add(range.first)
                overlaps.addAll(unmarkedActiveIds)
                unmarkedActiveIds.clear()
            }
            activeByEnd.add(range)
            activeIds.add(range.first)
            unmarkedActiveIds.add(range.first)
        }
        return overlaps
    }

    internal fun isSampleRangeSafe(offset: Long, size: Int, mdatStart: Long, mdatEnd: Long,
                                   nextSampleOffset: Long?, chunkEnd: Long): Boolean {
        if (offset < mdatStart || size <= 0 || offset > mdatEnd || size.toLong() > mdatEnd - offset) return false
        val boundary = nextSampleOffset ?: chunkEnd
        return boundary >= offset && size.toLong() <= boundary - offset
    }

    internal fun avcLengthSizeFromConfig(data: ByteArray, allowInBandParameterSets: Boolean = false): Int? {
        if (data.size < 7 || (data[0].toInt() and 255) != 1) return null
        if ((data[4].toInt() and 0xfc) != 0xfc || (data[5].toInt() and 0xe0) != 0xe0) return null
        val width = (data[4].toInt() and 3) + 1
        if (width != 1 && width != 2 && width != 4) return null
        var p = 6
        val spsCount = data[5].toInt() and 31
        if (spsCount == 0 && !allowInBandParameterSets) return null
        repeat(spsCount) {
            if (p + 2 > data.size) return null
            val n = ((data[p].toInt() and 255) shl 8) or (data[p + 1].toInt() and 255)
            p += 2
            if (n <= 0 || n > data.size - p || (data[p].toInt() and 31) != 7) return null
            p += n
        }
        if (p >= data.size) return null
        val ppsCount = data[p++].toInt() and 255
        if (ppsCount == 0 && !allowInBandParameterSets) return null
        repeat(ppsCount) {
            if (p + 2 > data.size) return null
            val n = ((data[p].toInt() and 255) shl 8) or (data[p + 1].toInt() and 255)
            p += 2
            if (n <= 0 || n > data.size - p || (data[p].toInt() and 31) != 8) return null
            p += n
        }
        return width
    }

    private fun parseSampleDescriptions(ch: FileChannel, stsd: Box?, cancelled: AtomicBoolean): List<Description> {
        require(stsd != null && stsd.end - stsd.payload >= 8L) { "stsd مفقود أو مبتور" }
        require(u32(ch, stsd.payload) == 0L) { "إصدار stsd غير مدعوم" }
        val count = u32(ch, stsd.payload + 4)
        require(count in 1..256L) { "عدد sample descriptions خارج الحد الآمن" }
        val entries = boxes(ch, stsd.payload + 8L, stsd.end, cancelled)
        require(entries.size == count.toInt()) { "عدد stsd entries لا يطابق entry_count" }
        return entries.mapIndexed { index, entry ->
            if (cancelled.get()) throw CancellationException()
            val codec = entry.type
            if (codec != "avc1" && codec != "avc3") return@mapIndexed Description(codec, null)
            val childrenStart = entry.payload + 78L
            if (childrenStart > entry.end) return@mapIndexed Description(codec, null)
            val children = boxes(ch, childrenStart, entry.end, cancelled)
            val avcBox = children.firstOrNull { it.type == "avcC" }
                ?: return@mapIndexed Description(codec, null)
            val avcBytes = avcBox.end - avcBox.payload
            if (avcBytes !in 7L..(4L * 1024L * 1024L)) return@mapIndexed Description(codec, AvcConfig(4, false, "حجم avcC خارج الحد الآمن"))
            val bytes = read(ch, avcBox.payload, avcBytes.toInt())
            val lengthSize = avcLengthSizeFromConfig(bytes, allowInBandParameterSets = codec == "avc3")
            Description(codec, AvcConfig(lengthSize ?: 4, lengthSize != null,
                if (lengthSize == null) "avcC أو SPS/PPS مبتور/غير صالح"
                else if (codec == "avc3") "avcC صالح؛ قد تكون SPS/PPS داخل العينات"
                else "avcC وسلاسل SPS/PPS صالحة بنيويًا"))
        }
    }
    private fun parseSizes(ch: FileChannel, b: Box, c: AtomicBoolean): LongArray {
        require(b.end - b.payload >= 12L) { "جدول الأحجام مبتور" }
        require(u32(ch, b.payload) == 0L) { "إصدار جدول الأحجام غير مدعوم" }
        val n = u32(ch, b.payload + 8)
        require(n in 1..500_000L) { "عدد العينات يتجاوز حد الذاكرة الوقائي (500,000)" }
        return when (b.type) {
            "stsz" -> {
                val fixed = u32(ch, b.payload + 4)
                if (fixed != 0L) LongArray(n.toInt()) { fixed }
                else {
                    require(12L + n * 4L <= b.end - b.payload)
                    LongArray(n.toInt()) { i ->
                        if (i % 8192 == 0 && c.get()) throw CancellationException()
                        u32(ch, b.payload + 12L + i * 4L)
                    }
                }
            }
            "stz2" -> {
                val fieldSize = u8(ch, b.payload + 7)
                require(fieldSize == 4 || fieldSize == 8 || fieldSize == 16) { "stz2 field_size غير صالح" }
                val bytes = when (fieldSize) { 4 -> (n + 1L) / 2L; 8 -> n; else -> n * 2L }
                require(12L + bytes <= b.end - b.payload)
                LongArray(n.toInt()) { i ->
                    if (i % 8192 == 0 && c.get()) throw CancellationException()
                    when (fieldSize) {
                        4 -> { val v = u8(ch, b.payload + 12L + i / 2L); if (i % 2 == 0) (v ushr 4).toLong() else (v and 15).toLong() }
                        8 -> u8(ch, b.payload + 12L + i).toLong()
                        else -> { val p = b.payload + 12L + i * 2L; ((u8(ch, p) shl 8) or u8(ch, p + 1)).toLong() }
                    }
                }
            }
            else -> error("نوع جدول أحجام غير مدعوم")
        }
    }
    private fun parseSc(ch:FileChannel,b:Box,c:AtomicBoolean):List<StscEntry> {
        require(b.end - b.payload >= 8L) { "stsc مبتور" }
        val n=u32(ch,b.payload+4); require(n<=500_000&&8+n*12<=b.end-b.payload)
        return (0 until n.toInt()).map{i->if(i%8192==0&&c.get())throw CancellationException();StscEntry(u32(ch,b.payload+8+i*12L),u32(ch,b.payload+12+i*12L),u32(ch,b.payload+16+i*12L))}
    }
    private fun parseOffsets(ch:FileChannel,b:Box,c:AtomicBoolean):LongArray {
        require(b.end - b.payload >= 8L) { "جدول chunk offsets مبتور" }
        val n=u32(ch,b.payload+4); val w=if(b.type=="co64")8 else 4
        require(n<=500_000&&8+n*w<=b.end-b.payload)
        return LongArray(n.toInt()){i->if(i%8192==0&&c.get())throw CancellationException();if(w==8) ch.readLong(b.payload+8+i*8L) else u32(ch,b.payload+8+i*4L)}
    }
    private fun parseRuns(ch:FileChannel,b:Box,composition:Boolean,c:AtomicBoolean):List<Run> {
        require(b.end - b.payload >= 8L) { "جدول التوقيت مبتور" }
        val version=u8(ch,b.payload); require(version==0 || (composition&&version==1))
        val n=u32(ch,b.payload+4); require(n in 1..500_000L&&8+n*8<=b.end-b.payload)
        return (0 until n.toInt()).map{i->
            if(i%8192==0&&c.get())throw CancellationException()
            val p=b.payload+8+i*8L
            val count=u32(ch,p)
            require(count in 1..1_000_000L) { "عدد عينات run غير صالح" }
            val raw=u32(ch,p+4)
            Run(count,if(composition&&version==1)raw.toInt().toLong() else raw)
        }
    }
    private fun boxes(ch:FileChannel,start:Long,end:Long,c:AtomicBoolean):List<Box>{
        val a=mutableListOf<Box>();var p=start
        while(p+8<=end){if(c.get())throw CancellationException();val sz=u32(ch,p);val type=ascii(ch,p+4,4);var h=8L
            val size=when(sz){0L->end-p;1L->{h=16;ch.readLong(p+8).also{require(it>=16)}};else->sz}
            require(size>=h&&size<=end-p){"صندوق $type خارج حدود الحاوية"};a.add(Box(type,p+h,p+size));p+=size}
        require(p==end);return a
    }
    private fun ascii(ch:FileChannel,p:Long,n:Int)=String(read(ch,p,n),Charsets.US_ASCII)
    private fun scalar(ch: FileChannel, p: Long, n: Int): ByteBuffer {
        require(p >= 0L && n in 1..8 && p <= ch.size() - n.toLong())
        val b = scalarBuffer.get() ?: ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN).also { scalarBuffer.set(it) }
        b.clear()
        b.limit(n)
        var at = p
        while (b.hasRemaining()) {
            val count = ch.read(b, at)
            if (count <= 0) error("EOF at $at")
            at += count
        }
        b.flip()
        return b
    }
    private fun u8(ch:FileChannel,p:Long)=scalar(ch,p,1).get().toInt() and 255
    private fun u32(ch:FileChannel,p:Long)=scalar(ch,p,4).int.toLong() and 0xffffffffL
    private fun FileChannel.readLong(p:Long)=scalar(this,p,8).long.also{require(it>=0)}
    internal fun readSampleBytes(ch: FileChannel, p: Long, target: ByteArray, n: Int, fileSize: Long = ch.size()) {
        require(p >= 0L && n in 1..target.size && p <= fileSize - n.toLong())
        val b = ByteBuffer.wrap(target, 0, n)
        var at = p
        while (b.hasRemaining()) {
            val count = ch.read(b, at)
            if (count <= 0) error("EOF at $at")
            at += count
        }
    }
    private fun read(ch:FileChannel,p:Long,n:Int):ByteArray{
        require(p>=0&&n>=0&&p<=ch.size()-n.toLong())
        val b=ByteBuffer.allocate(n);var at=p
        while(b.hasRemaining()){val r=ch.read(b,at);if(r<=0)error("EOF at $at");at+=r}
        return b.array()
    }
    private fun check(c:AtomicBoolean,start:Long,ctx:Context){
        if(c.get()||Thread.currentThread().isInterrupted)throw CancellationException()
        if(SystemClock.elapsedRealtime()-start>10*60*1000L)error("تجاوز الفحص حد 10 دقائق")
        if(android.os.Build.VERSION.SDK_INT>=29){val pm=ctx.getSystemService(Context.POWER_SERVICE) as? PowerManager
            if(pm!=null&&pm.currentThermalStatus>=PowerManager.THERMAL_STATUS_SEVERE)error("أوقف الفحص لحماية الهاتف من الحرارة")}
    }
    private fun fmt(us:Long)="%02d:%02d.%03d".format(us/60_000_000,(us/1_000_000)%60,(us/1000)%1000)
}
