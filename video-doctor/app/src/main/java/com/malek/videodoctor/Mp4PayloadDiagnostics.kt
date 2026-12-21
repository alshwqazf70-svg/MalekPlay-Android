package com.malek.videodoctor

import android.content.Context
import android.net.Uri
import android.os.PowerManager
import android.os.SystemClock
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Reads selected AVC samples directly from ISO-BMFF chunk offsets.
 * The source descriptor is opened read-only; no output or mutation is performed.
 */
object Mp4PayloadDiagnostics {
    private data class Box(val type: String, val payload: Long, val end: Long)
    private data class Run(val count: Long, val value: Long)
    private data class Sc(val first: Long, val perChunk: Long)
    private data class Sample(val index: Int, val offset: Long, val size: Int, val pts: Long, val chunk: Int, val chunkEnd: Long)

    fun inspect(context: Context, uri: Uri, startUs: Long, endUs: Long,
                cancelled: AtomicBoolean, progress: (String) -> Unit): String {
        if (startUs < 0 || endUs <= startUs) return "نطاق PTS غير صالح."
        val started = SystemClock.elapsedRealtime()
        try {
            context.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                FileInputStream(pfd.fileDescriptor).channel.use { ch ->
                    val top = boxes(ch, 0, ch.size(), cancelled)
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
                        val samples = mapSamples(sizes, sc, chunks, pts, cancelled)
                        progress("اكتملت مطابقة جداول الفيديو؛ جارٍ تحديد العينات المرجعية.")
                        val avc = findAvcConfig(ch, tb.firstOrNull { it.type == "stsd" })
                        val lengthSize = avc?.takeIf { it.size > 4 }?.let { ((it[4].toInt() and 3) + 1).takeIf { width -> width == 1 || width == 2 || width == 4 } } ?: 4
                        out.append("\nالمسار $trackNo: video/avc | samples=${sizes.size} | chunks=${chunks.size} | timescale=$timescale\n")
                        out.append("حقل طول NAL من avcC: ${if (avc != null) "$lengthSize bytes" else "avcC غير مستخرج؛ جُرّبت أطوال 4/2/1"}\n")
                        val targets = listOf(startUs - 2_000_000L, startUs,
                            startUs + (endUs - startUs) / 2, endUs - 2_000_000L, endUs)
                        val chosen = linkedSetOf<Int>()
                        for (t in targets) {
                            val idx = nearestIndex(pts, t, timescale)
                            if (idx >= 0) {
                                for (d in -1..1) if (idx+d in samples.indices) chosen.add(idx+d)
                            }
                        }
                        // Also sample evenly across the requested interval to detect a sustained pattern.
                        for (n in 0..12) {
                            val t = startUs + (endUs-startUs)*n/12
                            val idx = nearestIndex(pts, t, timescale)
                            if (idx >= 0) chosen.add(idx)
                        }
                        out.append("عينات ممثلة قبل/داخل/بعد المنطقة (العدد ${chosen.size}):\n")
                        for (idx in chosen.sorted()) {
                            check(cancelled, started, context)
                            val s = samples[idx]
                            progress("فحص العينة #${idx + 1} من ${chosen.size} عينة مرجعية.")
                            val inMdat = mdats.any { s.offset >= it.first && s.offset + s.size <= it.second }
                            val next = samples.getOrNull(idx+1)
                            val boundaryOk = if (next != null && next.chunk == s.chunk) s.offset + s.size <= next.offset
                                else s.offset + s.size <= s.chunkEnd
                            val safeToRead = inMdat && boundaryOk && s.size in 1..(16 * 1024 * 1024)
                            val bytes = if (safeToRead) read(ch, s.offset, s.size) else ByteArray(0)
                            val nal = if (safeToRead) inspectNals(bytes, lengthSize)
                                else NalResult("تُركت القراءة: العينة خارج mdat أو حدودها/حجمها غير آمن")
                            val prefix = bytes.take(16).joinToString(" ") { "%02X".format(it) }
                            out.append("#${idx+1} PTS=${fmt(s.pts)} size=${s.size} offset=${s.offset} chunk=${s.chunk}")
                                .append(" mdat=${if(inMdat) "داخل" else "خارج"} sample-boundary=${if(boundaryOk) "OK" else "OVERLAP"}\n")
                            out.append("  prefix=$prefix | NAL=${nal.summary}\n")
                        }
                        out.append("\nتفسير الحدود: فحص sample-boundary يقارن نهاية العينة ببداية التالية داخل chunk، أو بنهاية chunk عند آخر عينة فيه.\n")
                        out.append("مهم: سلامة حدود العينة وظهور NAL لا يثبتان وحدهما صلاحية H.264؛ يلزم فك ترميز مستقل.\n")
                    }
                    if (!foundVideo) out.append("لم يُعثر على مسار فيديو في trak.\n")
                    return out.toString()
                }
            } ?: return "تعذر فتح الملف للقراءة."
        } catch (_: CancellationException) {
            return "أُلغي الفحص؛ لم يتم تعديل الملف الأصلي."
        } catch (t: Throwable) {
            return "تعذر فحص بايتات العينات: ${t.javaClass.simpleName}: ${t.message ?: "خطأ غير معروف"}\nلم يتم تعديل الملف الأصلي."
        }
    }

    private data class NalResult(val summary: String)
    private fun inspectNals(b: ByteArray, len: Int): NalResult {
        if (b.isEmpty()) return NalResult("عينة فارغة")
        for (width in listOf(len, 4, 2, 1).distinct()) {
            var p=0; var count=0; val types=mutableListOf<Int>(); var valid=true
            while (p < b.size && count < 128) {
                if (p+width>b.size) { valid=false; break }
                var n=0L
                for (i in 0 until width) n=(n shl 8) or (b[p+i].toLong() and 255)
                p+=width
                if (n<=0 || n>b.size-p) { valid=false; break }
                val header=b[p].toInt() and 255
                if ((header and 0x80)!=0 || (header and 0x1f)==0) { valid=false; break }
                types.add(header and 0x1f); count++; p+=n.toInt()
            }
            if (valid && p==b.size && count>0) return NalResult("length-prefixed(width=$width,count=$count,types=${types.take(12).joinToString(",")})")
        }
        val starts=mutableListOf<Int>(); var i=0
        while(i+3<=b.size) {
            if (b[i]==0.toByte() && b[i+1]==0.toByte() && (b[i+2]==1.toByte() || (i+3<b.size && b[i+2]==0.toByte() && b[i+3]==1.toByte()))) {
                starts.add(i); i += if(b[i+2]==1.toByte()) 3 else 4
            } else i++
        }
        if(starts.isNotEmpty()) {
            val types=starts.mapNotNull { p -> val h=p+if(b[p+2]==1.toByte()) 3 else 4; if(h<b.size) b[h].toInt() and 31 else null }
            if(types.isNotEmpty()) return NalResult("Annex-B(count=${types.size},types=${types.take(12).joinToString(",")})")
        }
        return NalResult("تعذر تفسير NAL كبنية length-prefixed أو Annex-B")
    }

    private fun mapSamples(sizes: LongArray, sc: List<Sc>, chunks: LongArray, pts: LongArray, cancel: AtomicBoolean): List<Sample> {
        require(sc.isNotEmpty() && chunks.isNotEmpty() && sizes.size == pts.size)
        require(sc.first().first == 1L) { "أول stsc.first_chunk يجب أن يساوي 1" }
        require(sc.zipWithNext().all { (a, b) -> b.first > a.first } &&
            sc.all { it.first in 1..chunks.size.toLong() && it.perChunk in 1..sizes.size.toLong() }) {
            "تسلسل stsc غير صالح"
        }
        var expectedSamples = 0L
        var countRule = 0
        for (ci in chunks.indices) {
            while (countRule + 1 < sc.size && sc[countRule + 1].first <= ci + 1L) countRule++
            expectedSamples = Math.addExact(expectedSamples, sc[countRule].perChunk)
        }
        require(expectedSamples == sizes.size.toLong()) {
            "stsc يوزع $expectedSamples عينة بينما stsz/stz2 يحتوي ${sizes.size}"
        }
        val out = ArrayList<Sample>(sizes.size)
        var sample = 0
        var rule = 0
        for (ci in chunks.indices) {
            if (cancel.get()) throw CancellationException()
            while (rule + 1 < sc.size && sc[rule + 1].first <= ci + 1L) rule++
            val r = sc[rule]
            require(r.first <= ci + 1L && r.perChunk > 0L)
            val chunkStart = chunks[ci]
            var off = chunkStart
            val first = sample
            val take = minOf(r.perChunk, (sizes.size - sample).toLong()).toInt()
            repeat(take) {
                val size = sizes[sample]
                require(size in 0..(16L * 1024 * 1024)) { "حجم عينة خارج الحد الآمن عند #" + (sample + 1) + ": " + size }
                require(off <= Long.MAX_VALUE - size)
                out.add(Sample(sample, off, size.toInt(), pts[sample], ci + 1, 0))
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

    private fun findAvcConfig(ch:FileChannel, stsd:Box?):ByteArray? {
        if(stsd==null) return null
        val descriptionBytes = stsd.end - stsd.payload
        if (descriptionBytes !in 8L..(4L * 1024L * 1024L)) return null
        val bytes=read(ch,stsd.payload,descriptionBytes.toInt())
        for(i in 4 until bytes.size-8) if(bytes[i]==97.toByte()&&bytes[i+1]==118.toByte()&&bytes[i+2]==99.toByte()&&bytes[i+3]==67.toByte()) {
            val size=((bytes[i-4].toInt() and 255) shl 24) or ((bytes[i-3].toInt() and 255) shl 16) or ((bytes[i-2].toInt() and 255) shl 8) or (bytes[i-1].toInt() and 255)
            if(size>=8 && i-4+size<=bytes.size) return bytes.copyOfRange(i+4,i-4+size)
        }
        return null
    }
    private fun parseSizes(ch: FileChannel, b: Box, c: AtomicBoolean): LongArray {
        require(b.end - b.payload >= 12L) { "جدول الأحجام مبتور" }
        require(u32(ch, b.payload) == 0L) { "إصدار جدول الأحجام غير مدعوم" }
        val n = u32(ch, b.payload + 8)
        require(n in 1..1_000_000L) { "عدد العينات خارج حد الذاكرة الآمن" }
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
    private fun parseSc(ch:FileChannel,b:Box,c:AtomicBoolean):List<Sc> {
        require(b.end - b.payload >= 8L) { "stsc مبتور" }
        val n=u32(ch,b.payload+4); require(n<=1_000_000&&8+n*12<=b.end-b.payload)
        return (0 until n.toInt()).map{i->if(i%8192==0&&c.get())throw CancellationException();Sc(u32(ch,b.payload+8+i*12L),u32(ch,b.payload+12+i*12L))}
    }
    private fun parseOffsets(ch:FileChannel,b:Box,c:AtomicBoolean):LongArray {
        require(b.end - b.payload >= 8L) { "جدول chunk offsets مبتور" }
        val n=u32(ch,b.payload+4); val w=if(b.type=="co64")8 else 4
        require(n<=1_000_000&&8+n*w<=b.end-b.payload)
        return LongArray(n.toInt()){i->if(i%8192==0&&c.get())throw CancellationException();if(w==8) ch.readLong(b.payload+8+i*8L) else u32(ch,b.payload+8+i*4L)}
    }
    private fun parseRuns(ch:FileChannel,b:Box,composition:Boolean,c:AtomicBoolean):List<Run> {
        require(b.end - b.payload >= 8L) { "جدول التوقيت مبتور" }
        val version=u8(ch,b.payload); require(version==0 || (composition&&version==1))
        val n=u32(ch,b.payload+4); require(n<=1_000_000&&8+n*8<=b.end-b.payload)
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
    private fun u8(ch:FileChannel,p:Long)=read(ch,p,1)[0].toInt() and 255
    private fun u32(ch:FileChannel,p:Long)=ByteBuffer.wrap(read(ch,p,4)).order(ByteOrder.BIG_ENDIAN).int.toLong() and 0xffffffffL
    private fun FileChannel.readLong(p:Long)=ByteBuffer.wrap(read(this,p,8)).order(ByteOrder.BIG_ENDIAN).long.also{require(it>=0)}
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
