package com.malek.videodoctor

import android.app.Activity
import android.content.Intent
import android.content.ClipboardManager
import android.content.ClipData
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.Bundle
import android.os.Build
import android.view.Gravity
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean

class MainActivity : Activity() {
    private val worker = Executors.newSingleThreadExecutor()
    private lateinit var report: TextView
    private lateinit var chooseButton: Button
    private lateinit var repairButton: Button
    private lateinit var decodeButton: Button
    private lateinit var surfaceButton: Button
    private lateinit var compressedButton: Button
    private lateinit var tableButton: Button
    private lateinit var crossCheckButton: Button
    private lateinit var payloadButton: Button
    private lateinit var ffmpegButton: Button
    private lateinit var rescueButton: Button
    private lateinit var saveButton: Button
    private lateinit var cancelButton: Button
    private lateinit var copyReportButton: Button
    private lateinit var shareReportButton: Button
    private lateinit var startMinuteInput: EditText
    private lateinit var endMinuteInput: EditText
    @Volatile private var scanCancellation: AtomicBoolean? = null
    private var input: Uri? = null
    private var busy = false
    private var canRemux = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(22, 24, 22, 20)
            setBackgroundColor(0xFF101018.toInt())
        }
        val title = TextView(this).apply {
            text = "Malek Video Doctor"
            textSize = 24f
            setTextColor(0xFFE9D5FF.toInt())
            gravity = Gravity.CENTER
        }
        val intro = TextView(this).apply {
            text = "فحص محلي لملفات MP4 ومحاولة إعادة تغليفها دون إعادة ضغط. لا يتم رفع أي ملف إلى الإنترنت."
            textSize = 15f
            setTextColor(0xFFE5E5E5.toInt())
            setPadding(0, 16, 0, 16)
        }
        chooseButton = Button(this).apply {
            text = "اختيار ملف الفيديو"
            setOnClickListener {
                val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "video/*"
                }
                startActivityForResult(i, REQ_INPUT)
            }
        }
        repairButton = Button(this).apply {
            text = "فحص الملف أولاً"
            isEnabled = false
            setOnClickListener { runDiagnostic() }
        }
        decodeButton = Button(this).apply {
            text = "فحص فك الترميز وتحليل التوقيت"
            isEnabled = false
            setOnClickListener { runDecodeScan() }
        }
        surfaceButton = Button(this).apply {
            text = "اختبار عرض الإطارات على Surface"
            isEnabled = false
            setOnClickListener { launchSurfaceTest() }
        }
        compressedButton = Button(this).apply {
            text = "فحص العينات المضغوطة (H.264 / AAC)"
            isEnabled = false
            setOnClickListener { runCompressedScan() }
        }
        tableButton = Button(this).apply {
            text = "الفحص الجنائي لجداول MP4 (stsz / stsc / stco / stts)"
            isEnabled = false
            setOnClickListener { runMp4TableScan() }
        }
        crossCheckButton = Button(this).apply {
            text = "مطابقة جداول MP4 مع MediaExtractor (فحص ثلاثي)"
            isEnabled = false
            setOnClickListener { runExtractorTableCrossCheck() }
        }
        ffmpegButton = Button(this).apply {
            text = "اختبار FFmpeg المستقل (فك H.264 + AAC)"
            isEnabled = false
            setOnClickListener { runFfmpegScan() }
        }
        payloadButton = Button(this).apply {
            text = "قراءة بايتات عينات H.264 مباشرة من MP4"
            isEnabled = false
            setOnClickListener { runPayloadScan() }
        }
        rescueButton = Button(this).apply {
            text = "إصلاح وإنقاذ الفيديو (إنشاء نسخة جديدة)"
            isEnabled = false
            setOnClickListener {
                val i = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "video/mp4"
                    putExtra(Intent.EXTRA_TITLE, "Malek_rescued.mp4")
                }
                startActivityForResult(i, REQ_REPAIR_OUTPUT)
            }
        }
        val rangeLabel = TextView(this).apply {
            text = "نطاق الفحص والإنقاذ بالدقائق (يمكن إدخال كسور مثل 42.5):"
            textSize = 14f
            setTextColor(0xFFE5E5E5.toInt())
            setPadding(0, 8, 0, 4)
        }
        val rangeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        startMinuteInput = createMinuteInput("40", "بداية بالدقائق")
        endMinuteInput = createMinuteInput("59", "نهاية بالدقائق")
        rangeRow.addView(TextView(this).apply {
            text = "من"
            setTextColor(0xFFE5E5E5.toInt())
            setPadding(0, 0, 8, 0)
        })
        rangeRow.addView(startMinuteInput, LinearLayout.LayoutParams(0, 52, 1f))
        rangeRow.addView(TextView(this).apply {
            text = "  إلى  "
            setTextColor(0xFFE5E5E5.toInt())
        })
        rangeRow.addView(endMinuteInput, LinearLayout.LayoutParams(0, 52, 1f))
        cancelButton = Button(this).apply {
            text = "إلغاء الفحص الجاري"
            isEnabled = false
            setOnClickListener {
                scanCancellation?.set(true)
                FFmpegDiagnostics.cancelActive()
                VideoRescue.cancelActive()
                text = "جارٍ إيقاف الفحص بأمان..."
                isEnabled = false
            }
        }
        saveButton = Button(this).apply {
            text = "إنشاء نسخة MP4 مُعاد تغليفها"
            isEnabled = false
            setOnClickListener {
                val i = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "video/mp4"
                    putExtra(Intent.EXTRA_TITLE, "Malek_remuxed.mp4")
                }
                startActivityForResult(i, REQ_OUTPUT)
            }
        }
        report = TextView(this).apply {
            text = "اختر الحلقة للبدء. سيبقى الملف الأصلي دون تعديل."
            textSize = 14f
            setTextColor(0xFFFFFFFF.toInt())
            setPadding(0, 18, 0, 18)
            // Allow long-press selection and Android's native Copy action.
            setTextIsSelectable(true)
        }
        copyReportButton = Button(this).apply {
            text = "نسخ التقرير كاملًا"
            setOnClickListener {
                val content = report.text?.toString().orEmpty()
                if (content.isBlank()) {
                    android.widget.Toast.makeText(this@MainActivity, "لا يوجد تقرير لنسخه بعد.", android.widget.Toast.LENGTH_SHORT).show()
                } else {
                    val clipboard = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
                    clipboard.setPrimaryClip(ClipData.newPlainText("Malek Video Doctor", content))
                    android.widget.Toast.makeText(this@MainActivity, "تم نسخ التقرير. يمكنك لصقه هنا.", android.widget.Toast.LENGTH_SHORT).show()
                }
            }
        }
        shareReportButton = Button(this).apply {
            text = "مشاركة التقرير كنص"
            setOnClickListener {
                val content = report.text?.toString().orEmpty()
                if (content.isBlank()) {
                    android.widget.Toast.makeText(this@MainActivity, "لا يوجد تقرير لمشاركته بعد.", android.widget.Toast.LENGTH_SHORT).show()
                } else {
                    val send = Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(Intent.EXTRA_SUBJECT, "Malek Video Doctor - تقرير الفحص")
                        putExtra(Intent.EXTRA_TEXT, content)
                    }
                    startActivity(Intent.createChooser(send, "مشاركة تقرير الفحص"))
                }
            }
        }
        root.addView(title)
        root.addView(intro)
        root.addView(chooseButton)
        root.addView(repairButton)
        root.addView(rangeLabel)
        root.addView(rangeRow)
        root.addView(decodeButton)
        root.addView(surfaceButton)
        root.addView(compressedButton)
        root.addView(tableButton)
        root.addView(crossCheckButton)
        root.addView(payloadButton)
        root.addView(ffmpegButton)
        root.addView(rescueButton)
        root.addView(cancelButton)
        root.addView(saveButton)
        root.addView(copyReportButton)
        root.addView(shareReportButton)
        root.addView(report)
        setContentView(ScrollView(this).apply { addView(root) })
    }

    @Deprecated("Deprecated for API 23 compatibility")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_SURFACE_TEST) {
            if (resultCode == RESULT_OK) {
                report.text = data?.getStringExtra(SurfaceRenderTestActivity.EXTRA_RESULT) ?: "عاد اختبار Surface دون تقرير."
            }
            return
        }
        if (resultCode != RESULT_OK || data?.data == null) return
        if (requestCode == REQ_INPUT) {
            input = data.data
            canRemux = false
            try { contentResolver.takePersistableUriPermission(data.data!!, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: Exception) {}
            report.text = "تم اختيار الملف. اضغط فحص الملف أولاً."
            repairButton.isEnabled = true
            decodeButton.isEnabled = true
            surfaceButton.isEnabled = true
            compressedButton.isEnabled = true
            tableButton.isEnabled = true
            crossCheckButton.isEnabled = true
            payloadButton.isEnabled = true
            ffmpegButton.isEnabled = true
            rescueButton.isEnabled = true
            saveButton.isEnabled = false
        } else if (requestCode == REQ_OUTPUT) {
            remux(input ?: return, data.data!!)
        } else if (requestCode == REQ_REPAIR_OUTPUT) {
            repairWithFfmpeg(input ?: return, data.data!!)
        }
    }

    /**
     * Use an explicit high-contrast numeric field instead of relying on the device theme's
     * default EditText styling. Fractional minutes allow precise diagnostic ranges.
     * LTR input direction keeps digits readable inside the Arabic RTL screen.
     */
    private fun createMinuteInput(initialValue: String, accessibilityLabel: String): EditText {
        return EditText(this).apply {
            setSingleLine(true)
            setText(initialValue)
            hint = accessibilityLabel
            contentDescription = accessibilityLabel
            // Fractional minutes allow a narrow test around timestamps such as 42:29.647.
            inputType = android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL
            setTextColor(0xFFFFFFFF.toInt())
            setHintTextColor(0xFFBDBDCC.toInt())
            setBackgroundColor(0xFF292938.toInt())
            setPadding(12, 0, 12, 0)
            gravity = Gravity.CENTER
            textDirection = android.view.View.TEXT_DIRECTION_LTR
            textAlignment = android.view.View.TEXT_ALIGNMENT_CENTER
            imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_DONE
            isFocusable = true
            isFocusableInTouchMode = true
            setSelectAllOnFocus(false)
        }
    }

    private fun readMinuteValue(field: EditText): Double? {
        // Android keyboards may emit the Arabic decimal separator or a comma.
        val normalized = field.text.toString().trim()
            .replace(',', '.')
            .replace('٫', '.')
        return normalized.toDoubleOrNull()
    }

    private fun launchSurfaceTest() {
        val uri = input ?: return
        if (busy) return
        val startMinutes = readMinuteValue(startMinuteInput)
        val endMinutes = readMinuteValue(endMinuteInput)
        if (startMinutes == null || endMinutes == null || !startMinutes.isFinite() ||
            !endMinutes.isFinite() || startMinutes < 0.0 || endMinutes <= startMinutes || endMinutes > 1440.0) {
            android.widget.Toast.makeText(this, "أدخل نطاقًا صحيحًا بالدقائق أولًا.", android.widget.Toast.LENGTH_LONG).show()
            return
        }
        val launch = Intent(this, SurfaceRenderTestActivity::class.java).apply {
            putExtra(SurfaceRenderTestActivity.EXTRA_URI, uri)
            putExtra(SurfaceRenderTestActivity.EXTRA_START_US, (startMinutes * 60_000_000.0).toLong())
            putExtra(SurfaceRenderTestActivity.EXTRA_END_US, (endMinutes * 60_000_000.0).toLong())
        }
        startActivityForResult(launch, REQ_SURFACE_TEST)
    }



    /**
     * Runs a completely independent FFmpeg demux + software decode pass.
     * The SAF file descriptor is exposed through /proc/self/fd; the source is never copied
     * or opened for writing. FFmpegKit runs on the existing worker executor.
     */
    private fun runFfmpegScan() {
        val uri = input ?: return
        if (busy) return
        val startMinutes = readMinuteValue(startMinuteInput)
        val endMinutes = readMinuteValue(endMinuteInput)
        if (startMinutes == null || endMinutes == null ||
            !startMinutes.isFinite() || !endMinutes.isFinite() ||
            startMinutes < 0.0 || endMinutes <= startMinutes || endMinutes > 1440.0) {
            android.widget.Toast.makeText(this, "أدخل نطاقًا صحيحًا بالدقائق أولًا.", android.widget.Toast.LENGTH_LONG).show()
            return
        }
        busy = true
        val cancellation = AtomicBoolean(false)
        scanCancellation = cancellation
        ffmpegButton.isEnabled = false
        chooseButton.isEnabled = false
        repairButton.isEnabled = false
        decodeButton.isEnabled = false
        surfaceButton.isEnabled = false
        compressedButton.isEnabled = false
        tableButton.isEnabled = false
        crossCheckButton.isEnabled = false
        payloadButton.isEnabled = false
        saveButton.isEnabled = false
        cancelButton.isEnabled = true
        cancelButton.text = "إلغاء فحص FFmpeg"
        report.text = "جارٍ تشغيل FFmpeg بمحلل MP4 ومفكك H.264/AAC مستقلين عن MediaExtractor...\\nالملف الأصلي للقراءة فقط. قد يستغرق فك 19 دقيقة عدة دقائق."
        worker.execute {
            val result = try {
                FFmpegDiagnostics.scan(
                    this, uri,
                    (startMinutes * 60_000_000.0).toLong(),
                    (endMinutes * 60_000_000.0).toLong(),
                    cancellation
                ) { progress ->
                    runOnUiThread { if (!cancellation.get()) report.text = progress }
                }
            } catch (_: CancellationException) {
                "أُلغي اختبار FFmpeg. الملف الأصلي لم يتم تعديله."
            } catch (t: Throwable) {
                "تعذر إكمال اختبار FFmpeg: ${t.javaClass.simpleName}: ${t.message ?: "خطأ غير معروف"}"
            }
            runOnUiThread {
                report.text = result
                chooseButton.isEnabled = true
                ffmpegButton.isEnabled = input != null
                repairButton.isEnabled = input != null
                decodeButton.isEnabled = input != null
                surfaceButton.isEnabled = input != null
                compressedButton.isEnabled = input != null
                tableButton.isEnabled = input != null
                crossCheckButton.isEnabled = input != null
                payloadButton.isEnabled = input != null
                saveButton.isEnabled = canRemux
                cancelButton.isEnabled = false
                cancelButton.text = "إلغاء الفحص الجاري"
                scanCancellation = null
                busy = false
            }
        }
    }

    private fun runExtractorTableCrossCheck() {
        val uri = input ?: return
        if (busy) return
        val startMinutes = readMinuteValue(startMinuteInput)
        val endMinutes = readMinuteValue(endMinuteInput)
        if (startMinutes == null || endMinutes == null || !startMinutes.isFinite() ||
            !endMinutes.isFinite() || startMinutes < 0.0 || endMinutes <= startMinutes || endMinutes > 1440.0) {
            android.widget.Toast.makeText(this, "أدخل نطاقًا صحيحًا بالدقائق أولًا.", android.widget.Toast.LENGTH_LONG).show()
            return
        }
        busy = true
        val cancellation = AtomicBoolean(false)
        scanCancellation = cancellation
        chooseButton.isEnabled = false
        repairButton.isEnabled = false
        decodeButton.isEnabled = false
        surfaceButton.isEnabled = false
        compressedButton.isEnabled = false
        tableButton.isEnabled = false
        crossCheckButton.isEnabled = false
        payloadButton.isEnabled = false
        saveButton.isEnabled = false
        cancelButton.isEnabled = true
        cancelButton.text = "إلغاء الفحص الجاري"
        report.text = "جارٍ مطابقة أحجام العينات من بداية المسارات حتى نهاية النطاق...\nلا تتم قراءة أو تعديل محتوى الملف المضغوط."
        worker.execute {
            val result = try {
                Mp4TableDiagnostics.crossCheckExtractor(
                    this, uri, (startMinutes * 60_000_000.0).toLong(),
                    (endMinutes * 60_000_000.0).toLong(), cancellation
                ) { progress ->
                    runOnUiThread { if (!cancellation.get()) report.text = progress }
                }
            } catch (_: CancellationException) {
                "أُلغيت مطابقة MediaExtractor مع جداول MP4. الملف الأصلي لم يتم تعديله."
            } catch (t: Throwable) {
                "تعذرت مطابقة MediaExtractor مع جداول MP4: ${t.javaClass.simpleName}: ${t.message ?: "خطأ غير معروف"}"
            }
            runOnUiThread {
                report.text = result
                chooseButton.isEnabled = true
                repairButton.isEnabled = input != null
                decodeButton.isEnabled = input != null
                surfaceButton.isEnabled = input != null
                compressedButton.isEnabled = input != null
                tableButton.isEnabled = input != null
                crossCheckButton.isEnabled = input != null
                payloadButton.isEnabled = input != null
                saveButton.isEnabled = canRemux
                cancelButton.isEnabled = false
                cancelButton.text = "إلغاء الفحص الجاري"
                scanCancellation = null
                busy = false
            }
        }
    }

    private fun runPayloadScan() {
        val uri = input ?: return
        if (busy) return
        val startMinutes = readMinuteValue(startMinuteInput)
        val endMinutes = readMinuteValue(endMinuteInput)
        if (startMinutes == null || endMinutes == null || !startMinutes.isFinite() ||
            !endMinutes.isFinite() || startMinutes < 0.0 || endMinutes <= startMinutes || endMinutes > 1440.0) {
            android.widget.Toast.makeText(this, "أدخل نطاقًا صحيحًا بالدقائق؛ النهاية يجب أن تكون أكبر من البداية وأقل من 24 ساعة.", android.widget.Toast.LENGTH_LONG).show()
            return
        }
        busy = true
        val cancellation = AtomicBoolean(false)
        scanCancellation = cancellation
        chooseButton.isEnabled = false
        repairButton.isEnabled = false
        decodeButton.isEnabled = false
        surfaceButton.isEnabled = false
        compressedButton.isEnabled = false
        tableButton.isEnabled = false
        crossCheckButton.isEnabled = false
        payloadButton.isEnabled = false
        saveButton.isEnabled = false
        cancelButton.isEnabled = true
        cancelButton.text = "إلغاء الفحص الجاري"
        report.text = "جارٍ قراءة بايتات عينات الفيديو مباشرة من إزاحاتها داخل mdat...\nالملف الأصلي للقراءة فقط."
        worker.execute {
            val result = try {
                Mp4PayloadDiagnostics.inspect(
                    this, uri,
                    (startMinutes * 60_000_000.0).toLong(),
                    (endMinutes * 60_000_000.0).toLong(),
                    cancellation
                ) { progress ->
                    runOnUiThread { if (!cancellation.get()) report.text = progress }
                }
            } catch (_: CancellationException) {
                "أُلغي فحص بايتات العينات. الملف الأصلي لم يتم تعديله."
            } catch (t: Throwable) {
                "تعذر فحص بايتات العينات: ${t.javaClass.simpleName}: ${t.message ?: "خطأ غير معروف"}"
            }
            runOnUiThread {
                report.text = result
                chooseButton.isEnabled = true
                repairButton.isEnabled = input != null
                decodeButton.isEnabled = input != null
                surfaceButton.isEnabled = input != null
                compressedButton.isEnabled = input != null
                tableButton.isEnabled = input != null
                crossCheckButton.isEnabled = input != null
                payloadButton.isEnabled = input != null
                ffmpegButton.isEnabled = input != null
                rescueButton.isEnabled = input != null
                saveButton.isEnabled = canRemux
                cancelButton.isEnabled = false
                cancelButton.text = "إلغاء الفحص الجاري"
                scanCancellation = null
                busy = false
            }
        }
    }

    private fun runMp4TableScan() {
        val uri = input ?: return
        if (busy) return
        busy = true
        val cancellation = AtomicBoolean(false)
        scanCancellation = cancellation
        chooseButton.isEnabled = false
        repairButton.isEnabled = false
        decodeButton.isEnabled = false
        surfaceButton.isEnabled = false
        compressedButton.isEnabled = false
        tableButton.isEnabled = false
        crossCheckButton.isEnabled = false
        payloadButton.isEnabled = false
        saveButton.isEnabled = false
        cancelButton.isEnabled = true
        cancelButton.text = "إلغاء الفحص الجاري"
        report.text = "جارٍ فحص جداول MP4 الداخلية وربط العينات بمناطق mdat...\nالملف الأصلي للقراءة فقط."
        worker.execute {
            val result = try {
                Mp4TableDiagnostics.inspect(this, uri, cancellation) { progress ->
                    runOnUiThread { if (!cancellation.get()) report.text = progress }
                }
            } catch (_: CancellationException) {
                "أُلغي فحص جداول MP4. الملف الأصلي لم يتم تعديله."
            } catch (t: Throwable) {
                "تعذر فحص جداول MP4: " + t.javaClass.simpleName + ": " + (t.message ?: "خطأ غير معروف")
            }
            runOnUiThread {
                report.text = result
                chooseButton.isEnabled = true
                repairButton.isEnabled = input != null
                decodeButton.isEnabled = input != null
                surfaceButton.isEnabled = input != null
                compressedButton.isEnabled = input != null
                tableButton.isEnabled = input != null
                crossCheckButton.isEnabled = input != null
                payloadButton.isEnabled = input != null
                saveButton.isEnabled = canRemux
                cancelButton.isEnabled = false
                cancelButton.text = "إلغاء الفحص الجاري"
                scanCancellation = null
                busy = false
            }
        }
    }

    private fun runDiagnostic() {
        val uri = input ?: return
        if (busy) return
        busy = true
        val cancellation = AtomicBoolean(false)
        scanCancellation = cancellation
        chooseButton.isEnabled = false
        repairButton.isEnabled = false
        decodeButton.isEnabled = false
        surfaceButton.isEnabled = false
        compressedButton.isEnabled = false
        tableButton.isEnabled = false
        crossCheckButton.isEnabled = false
        payloadButton.isEnabled = false
        saveButton.isEnabled = false
        cancelButton.isEnabled = true
        cancelButton.text = "إلغاء الفحص الجاري"
        report.text = "جارٍ فحص مسارات الفيديو والصوت وقراءة العينات...\nيمكنك إلغاء العملية في أي وقت."
        worker.execute {
            val result = try {
                inspectContainer(uri, cancellation) { progress ->
                    runOnUiThread { if (!cancellation.get()) report.text = progress }
                }
            } catch (_: CancellationException) {
                "أُلغي فحص الحاوية بناءً على طلبك. الملف الأصلي لم يتم تعديله."
            } catch (t: Throwable) {
                "تعذر إكمال الفحص: ${t.javaClass.simpleName}: ${t.message ?: "خطأ غير معروف"}"
            }
            runOnUiThread {
                canRemux = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                    (result.contains("video/") || result.contains("audio/"))
                val finalReport = if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O &&
                    (result.contains("video/") || result.contains("audio/"))) {
                    result + "\n\nإعادة التغليف عبر SAF تتطلب Android 8.0 (API 26) أو أحدث؛ بقية فحوصات القراءة فقط متاحة على هذا الجهاز."
                } else result
                report.text = finalReport
                chooseButton.isEnabled = true
                repairButton.isEnabled = true
                decodeButton.isEnabled = true
                surfaceButton.isEnabled = input != null
                compressedButton.isEnabled = input != null
                tableButton.isEnabled = input != null
                crossCheckButton.isEnabled = input != null
                payloadButton.isEnabled = input != null
                saveButton.isEnabled = canRemux
                cancelButton.isEnabled = false
                cancelButton.text = "إلغاء الفحص الجاري"
                scanCancellation = null
                busy = false
            }
        }
    }

    /**
     * Container inspection is performed per track. Mixing audio and video samples
     * into one timestamp sequence would make the reported gap metric misleading.
     */
    private class InspectionAbortException(message: String) : IllegalStateException(message)

    private fun inspectContainer(uri: Uri, cancelled: AtomicBoolean, onProgress: (String) -> Unit): String {
        val metadata = MediaExtractor()
        try {
            checkOperationCancelled(cancelled)
            contentResolver.openFileDescriptor(uri, "r")!!.use {
                metadata.setDataSource(it.fileDescriptor)
            }
            val trackCount = metadata.trackCount
            if (trackCount == 0) return "لم يتم العثور على أي مسارات داخل الملف."
            val report = StringBuilder()
            report.append("فحص الحاوية ومسارات الوسائط\n")
            report.append("عدد المسارات: ").append(trackCount).append("\n")
            var failedTracks = 0L
            for (index in 0 until trackCount) {
                checkOperationCancelled(cancelled)
                val format = metadata.getTrackFormat(index)
                val mime = format.getString(MediaFormat.KEY_MIME) ?: "unknown"
                val durationUs = try {
                    if (format.containsKey(MediaFormat.KEY_DURATION)) format.getLong(MediaFormat.KEY_DURATION) else -1L
                } catch (_: Throwable) { -1L }
                report.append("\nالمسار ").append(index).append(": ").append(mime)
                if (durationUs >= 0L) report.append(" | المدة: ").append(String.format(java.util.Locale.US, "%.2f", durationUs / 1_000_000.0)).append(" ثانية")
                try {
                    if (format.containsKey(MediaFormat.KEY_WIDTH)) report.append(" | ").append(format.getInteger(MediaFormat.KEY_WIDTH)).append("×").append(format.getInteger(MediaFormat.KEY_HEIGHT))
                    if (format.containsKey(MediaFormat.KEY_SAMPLE_RATE)) report.append(" | معدل الصوت: ").append(format.getInteger(MediaFormat.KEY_SAMPLE_RATE)).append(" Hz")
                    if (format.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) report.append(" | القنوات: ").append(format.getInteger(MediaFormat.KEY_CHANNEL_COUNT))
                    if (format.containsKey(MediaFormat.KEY_FRAME_RATE)) report.append(" | FPS: ").append(format.getInteger(MediaFormat.KEY_FRAME_RATE))
                    if (format.containsKey(MediaFormat.KEY_BIT_RATE)) report.append(" | Bitrate: ").append(format.getInteger(MediaFormat.KEY_BIT_RATE)).append(" bit/s")
                    if (format.containsKey(MediaFormat.KEY_ROTATION)) report.append(" | الدوران: ").append(format.getInteger(MediaFormat.KEY_ROTATION)).append("°")
                } catch (_: Throwable) {}
                report.append("\n")

                val trackExtractor = MediaExtractor()
                try {
                    contentResolver.openFileDescriptor(uri, "r")!!.use {
                        trackExtractor.setDataSource(it.fileDescriptor)
                    }
                    trackExtractor.selectTrack(index)
                    var buffer = ByteBuffer.allocate(if (Build.VERSION.SDK_INT >= 28) 1024 * 1024 else 16 * 1024 * 1024)
                    var samples = 0L
                    var syncSamples = 0L
                    var encryptedSamples = 0L
                    var firstPts = -1L
                    var lastPts = -1L
                    var previousPts = -1L
                    var largestGapUs = 0L
                    var duplicatePts = 0L
                    var regressivePts = 0L
                    var largestSampleBytes = 0
                    val trackStartedAt = android.os.SystemClock.elapsedRealtime()
                    var lastThermalCheckAt = trackStartedAt
                    while (true) {
                        checkOperationCancelled(cancelled)
                        val now = android.os.SystemClock.elapsedRealtime()
                        if (now - trackStartedAt > 10L * 60L * 1000L) {
                            throw InspectionAbortException("تجاوز فحص المسار الحد الوقائي البالغ 10 دقائق؛ أوقفنا القراءة لحماية الهاتف.")
                        }
                        if (Build.VERSION.SDK_INT >= 29 && now - lastThermalCheckAt >= 2_000L) {
                            lastThermalCheckAt = now
                            val pm = getSystemService(POWER_SERVICE) as? android.os.PowerManager
                            if (pm != null && pm.currentThermalStatus >= android.os.PowerManager.THERMAL_STATUS_SEVERE) {
                                throw InspectionAbortException("أوقفنا فحص الحاوية لحماية الهاتف من الحرارة الشديدة؛ اتركه يبرد ثم أعد المحاولة.")
                            }
                        }
                        if (Build.VERSION.SDK_INT >= 28) {
                            val required = trackExtractor.sampleSize
                            if (required > 64L * 1024L * 1024L) {
                                throw IllegalStateException("حجم عينة غير معتاد يتجاوز 64 MiB؛ أوقفنا الفحص لحماية الذاكرة.")
                            }
                            if (required > buffer.capacity().toLong()) buffer = ByteBuffer.allocate(required.toInt())
                        }
                        buffer.clear()
                        val size = trackExtractor.readSampleData(buffer, 0)
                        if (size < 0) break
                        val pts = trackExtractor.sampleTime
                        val flags = trackExtractor.sampleFlags
                        if (firstPts < 0L && pts >= 0L) firstPts = pts
                        if (pts >= 0L && previousPts >= 0L) {
                            val delta = pts - previousPts
                            when {
                                delta < 0L -> regressivePts++
                                delta == 0L -> duplicatePts++
                                else -> largestGapUs = maxOf(largestGapUs, delta)
                            }
                        }
                        if (pts >= 0L) {
                            previousPts = pts
                            lastPts = pts
                        }
                        if ((flags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) syncSamples++
                        if ((flags and MediaExtractor.SAMPLE_FLAG_ENCRYPTED) != 0) encryptedSamples++
                        largestSampleBytes = maxOf(largestSampleBytes, size)
                        samples++
                        if (samples % 500L == 0L) {
                            onProgress("فحص الحاوية: المسار $index ($mime)، تمت قراءة $samples عينة.")
                        }
                        if (!trackExtractor.advance()) break
                    }
                    report.append("  العينات: ").append(samples)
                        .append(" | عينات مفتاحية: ").append(syncSamples)
                        .append(" | عينات مشفرة/DRM: ").append(encryptedSamples)
                        .append(" | أكبر عينة: ").append(largestSampleBytes).append(" bytes\n")
                    report.append("  التوقيت: ").append(if (firstPts >= 0L) String.format(java.util.Locale.US, "%.3f", firstPts / 1_000_000.0) else "غير متاح")
                        .append(" إلى ").append(if (lastPts >= 0L) String.format(java.util.Locale.US, "%.3f", lastPts / 1_000_000.0) else "غير متاح").append(" ثانية\n")
                    report.append("  أكبر قفزة موجبة بين PTS حسب ترتيب MediaExtractor (ليست فجوة عرض مؤكدة): ").append(String.format(java.util.Locale.US, "%.3f", largestGapUs / 1_000_000.0))
                        .append(" ثانية | توقيتات مكررة/متراجعة: ").append(duplicatePts).append("/").append(regressivePts).append("\n")
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (abort: InspectionAbortException) {
                    throw abort
                } catch (t: Throwable) {
                    failedTracks++
                    report.append("  تعذر إكمال قراءة هذا المسار: ").append(t.javaClass.simpleName)
                        .append(": ").append(t.message ?: "خطأ غير معروف").append("\n")
                } finally {
                    try { trackExtractor.release() } catch (_: Throwable) {}
                }
            }
            report.append("\n")
            if (failedTracks > 0L) {
                report.append("تحذير اكتمال الفحص: تعذرت قراءة ").append(failedTracks)
                    .append(" من أصل ").append(trackCount)
                    .append(" مسارًا؛ التقرير جزئي ولا يجوز اعتباره فحصًا كاملًا لكل المسارات.\n")
            } else {
                report.append("حالة القراءة: اكتملت قراءة جميع المسارات التي أبلغت عنها الحاوية دون أخطاء قراءة.\n")
            }
            report.append("تنبيه: هذا فحص للحاوية والعينات المضغوطة؛ ليس اختبارًا كاملًا لفك الترميز أو العرض المرئي.")
            return report.toString()
        } finally {
            try { metadata.release() } catch (_: Throwable) {}
        }
    }

    private fun checkOperationCancelled(cancelled: AtomicBoolean) {
        if (cancelled.get() || Thread.currentThread().isInterrupted) {
            throw CancellationException("تم إلغاء العملية.")
        }
    }

    private fun runDecodeScan() {
        val uri = input ?: return
        if (busy) return
        busy = true
        val cancellation = AtomicBoolean(false)
        scanCancellation = cancellation
        chooseButton.isEnabled = false
        repairButton.isEnabled = false
        decodeButton.isEnabled = false
        surfaceButton.isEnabled = false
        compressedButton.isEnabled = false
        tableButton.isEnabled = false
        crossCheckButton.isEnabled = false
        payloadButton.isEnabled = false
        saveButton.isEnabled = false
        cancelButton.isEnabled = true
        cancelButton.text = "إلغاء الفحص الجاري"
        val startMinutes = readMinuteValue(startMinuteInput)
        val endMinutes = readMinuteValue(endMinuteInput)
        if (startMinutes == null || endMinutes == null ||
            !startMinutes.isFinite() || !endMinutes.isFinite() ||
            startMinutes < 0.0 || endMinutes <= startMinutes || endMinutes > 1440.0) {
            busy = false
            scanCancellation = null
            cancelButton.isEnabled = false
            chooseButton.isEnabled = true
            repairButton.isEnabled = true
            decodeButton.isEnabled = true
            surfaceButton.isEnabled = input != null
            compressedButton.isEnabled = input != null
            tableButton.isEnabled = input != null
            crossCheckButton.isEnabled = input != null
                payloadButton.isEnabled = input != null
            cancelButton.text = "إلغاء الفحص الجاري"
            saveButton.isEnabled = canRemux
            android.widget.Toast.makeText(this, "أدخل نطاقًا صحيحًا بالدقائق؛ النهاية يجب أن تكون أكبر من البداية وأقل من 24 ساعة.", android.widget.Toast.LENGTH_LONG).show()
            return
        }
        val startUs = (startMinutes * 60_000_000.0).toLong()
        val endUs = (endMinutes * 60_000_000.0).toLong()
        report.text = "بدء فحص فك الترميز وتحليل توقيت المخرجات من " + startMinutes + " إلى " + endMinutes + " دقيقة...\nالحد الوقائي 10 دقائق لكل مسار، والتوقف التلقائي عند انعدام التقدم 45 ثانية.\nالفحص يقرأ الملف فقط ولا يعرض الإطارات على الشاشة. أوقفه إذا ارتفعت حرارة الهاتف كثيرًا."
        worker.execute {
            val result = try {
                DecodeDiagnostics.scan(
                    this, uri, startUs, endUs,
                    cancellation
                ) { progress ->
                    runOnUiThread {
                        if (!cancellation.get()) report.text = progress
                    }
                }
            } catch (_: CancellationException) {
                "أُلغي فحص فك الترميز. الملف الأصلي لم يتم تعديله."
            } catch (t: Throwable) {
                "تعذر إكمال الفحص: " + t.javaClass.simpleName + ": " + (t.message ?: "خطأ غير معروف")
            }
            runOnUiThread {
                report.text = result
                chooseButton.isEnabled = true
                repairButton.isEnabled = true
                decodeButton.isEnabled = true
                surfaceButton.isEnabled = input != null
                compressedButton.isEnabled = input != null
                tableButton.isEnabled = input != null
                crossCheckButton.isEnabled = input != null
                payloadButton.isEnabled = input != null
                saveButton.isEnabled = canRemux
                cancelButton.isEnabled = false
                cancelButton.text = "إلغاء الفحص الجاري"
                scanCancellation = null
                busy = false
            }
        }
    }


    private fun runCompressedScan() {
        val uri = input ?: return
        if (busy) return
        val startMinutes = readMinuteValue(startMinuteInput)
        val endMinutes = readMinuteValue(endMinuteInput)
        if (startMinutes == null || endMinutes == null || !startMinutes.isFinite() ||
            !endMinutes.isFinite() || startMinutes < 0.0 || endMinutes <= startMinutes || endMinutes > 1440.0) {
            android.widget.Toast.makeText(this, "أدخل نطاقًا صحيحًا بالدقائق أولًا.", android.widget.Toast.LENGTH_LONG).show()
            return
        }
        busy = true
        val cancellation = AtomicBoolean(false)
        scanCancellation = cancellation
        chooseButton.isEnabled = false
        repairButton.isEnabled = false
        decodeButton.isEnabled = false
        surfaceButton.isEnabled = false
        compressedButton.isEnabled = false
        tableButton.isEnabled = false
        crossCheckButton.isEnabled = false
        payloadButton.isEnabled = false
        saveButton.isEnabled = false
        cancelButton.isEnabled = true
        report.text = "جارٍ تحليل عينات H.264 وAAC المضغوطة...\nالملف الأصلي للقراءة فقط. أوقف الفحص إذا ارتفعت حرارة الهاتف."
        worker.execute {
            val result = try {
                CompressedSampleDiagnostics.scan(
                    this, uri, (startMinutes * 60_000_000.0).toLong(),
                    (endMinutes * 60_000_000.0).toLong(), cancellation
                ) { progress ->
                    runOnUiThread { if (!cancellation.get()) report.text = progress }
                }
            } catch (_: CancellationException) {
                "أُلغي فحص العينات المضغوطة. الملف الأصلي لم يتم تعديله."
            } catch (t: Throwable) {
                "تعذر فحص العينات المضغوطة: ${t.javaClass.simpleName}: ${t.message ?: "خطأ غير معروف"}"
            }
            runOnUiThread {
                report.text = result
                chooseButton.isEnabled = true
                repairButton.isEnabled = true
                decodeButton.isEnabled = true
                surfaceButton.isEnabled = input != null
                compressedButton.isEnabled = input != null
                tableButton.isEnabled = input != null
                crossCheckButton.isEnabled = input != null
                payloadButton.isEnabled = input != null
                saveButton.isEnabled = canRemux
                cancelButton.isEnabled = false
                scanCancellation = null
                busy = false
            }
        }
    }

    /**
     * Salvages the selected source into a new MP4. The original is opened read-only.
     * Work is first written to the app cache, then copied to the SAF destination.
     */
    private fun repairWithFfmpeg(source: Uri, target: Uri) {
        if (busy) return
        val startMinutes = readMinuteValue(startMinuteInput)
        val endMinutes = readMinuteValue(endMinuteInput)
        if (startMinutes == null || endMinutes == null || !startMinutes.isFinite() ||
            !endMinutes.isFinite() || startMinutes < 0.0 || endMinutes <= startMinutes || endMinutes > 1440.0) {
            android.widget.Toast.makeText(this, "أدخل نطاقًا صحيحًا بالدقائق قبل بدء الإنقاذ.", android.widget.Toast.LENGTH_LONG).show()
            return
        }
        val startUs = (startMinutes * 60_000_000.0).toLong()
        val endUs = (endMinutes * 60_000_000.0).toLong()
        busy = true
        val cancellation = AtomicBoolean(false)
        scanCancellation = cancellation
        listOf(chooseButton, repairButton, decodeButton, surfaceButton, compressedButton,
            tableButton, crossCheckButton, payloadButton, ffmpegButton, rescueButton, saveButton)
            .forEach { it.isEnabled = false }
        cancelButton.isEnabled = true
        cancelButton.text = "إلغاء الإصلاح"
        report.text = "بدء محاولة إنقاذ الفيديو...\nسيبقى الملف الأصلي للقراءة فقط. قد تستغرق إعادة الترميز وقتًا طويلًا وترفع حرارة الهاتف."
        worker.execute {
            val result = try {
                VideoRescue.repair(this, source, target, startUs, endUs, cancellation) { progress ->
                    runOnUiThread { if (!cancellation.get()) report.text = progress }
                }
            } catch (_: CancellationException) {
                "أُلغي الإصلاح. الملف الأصلي لم يتغير؛ احذف النسخة الجزئية إذا أُنشئت."
            } catch (t: Throwable) {
                "تعذر إكمال الإصلاح: ${t.javaClass.simpleName}: ${t.message ?: "خطأ غير معروف"}\nالملف الأصلي لم يتغير."
            }
            runOnUiThread {
                report.text = result
                chooseButton.isEnabled = true
                repairButton.isEnabled = input != null
                decodeButton.isEnabled = input != null
                surfaceButton.isEnabled = input != null
                compressedButton.isEnabled = input != null
                tableButton.isEnabled = input != null
                crossCheckButton.isEnabled = input != null
                payloadButton.isEnabled = input != null
                ffmpegButton.isEnabled = input != null
                rescueButton.isEnabled = input != null
                saveButton.isEnabled = canRemux
                cancelButton.isEnabled = false
                cancelButton.text = "إلغاء الفحص الجاري"
                scanCancellation = null
                busy = false
            }
        }
    }

    private fun remux(source: Uri, target: Uri) {
        // MediaMuxer(FileDescriptor, ...) was added in API 26. Keep the rest of the
        // read-only diagnostics available on API 24-25 without risking NoSuchMethodError.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            report.text = "إعادة التغليف عبر SAF تتطلب Android 8.0 (API 26) أو أحدث. لم يتم إنشاء ملف أو تعديل الأصل."
            return
        }
        if (busy) return
        busy = true
        val cancellation = AtomicBoolean(false)
        scanCancellation = cancellation
        chooseButton.isEnabled = false
        repairButton.isEnabled = false
        decodeButton.isEnabled = false
        surfaceButton.isEnabled = false
        compressedButton.isEnabled = false
        tableButton.isEnabled = false
        crossCheckButton.isEnabled = false
        payloadButton.isEnabled = false
        saveButton.isEnabled = false
        cancelButton.isEnabled = true
        cancelButton.text = "إلغاء الفحص الجاري"
        report.text = "جارٍ إنشاء نسخة جديدة دون إعادة ضغط...\nيمكنك إلغاء العملية؛ قد يلزم حذف الملف الجزئي."
        worker.execute {
            var extractor: MediaExtractor? = null
            var muxer: MediaMuxer? = null
            var outputPfd: android.os.ParcelFileDescriptor? = null
            var muxerStarted = false
            val result = try {
                extractor = MediaExtractor()
                contentResolver.openFileDescriptor(source, "r")!!.use { extractor.setDataSource(it.fileDescriptor) }
                outputPfd = contentResolver.openFileDescriptor(target, "w")
                    ?: throw IllegalStateException("تعذر فتح ملف الوجهة للكتابة.")
                muxer = MediaMuxer(outputPfd!!.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                val trackMap = mutableMapOf<Int, Int>()
                var skippedTracks = 0
                for (i in 0 until extractor.trackCount) {
                    val format = extractor.getTrackFormat(i)
                    val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
                    if (mime.startsWith("video/") || mime.startsWith("audio/")) {
                        trackMap[i] = muxer!!.addTrack(format)
                    } else {
                        skippedTracks++
                    }
                }
                if (trackMap.isEmpty()) throw IllegalStateException("لم يتم العثور على مسارات صوت أو فيديو قابلة لإعادة التغليف.")
                trackMap.keys.forEach { extractor.selectTrack(it) }
                muxer!!.start()
                muxerStarted = true
                var buffer = ByteBuffer.allocate(if (Build.VERSION.SDK_INT >= 28) 1024 * 1024 else 16 * 1024 * 1024)
                val info = MediaCodec.BufferInfo()
                var samplesWritten = 0L
                while (true) {
                    checkOperationCancelled(cancellation)
                    if (Build.VERSION.SDK_INT >= 28) {
                        val required = extractor.sampleSize
                        if (required > 64L * 1024L * 1024L) {
                            throw IllegalStateException("حجم عينة يتجاوز 64 MiB؛ أوقفنا العملية لحماية الذاكرة.")
                        }
                        if (required > buffer.capacity().toLong()) buffer = ByteBuffer.allocate(required.toInt())
                    }
                    buffer.clear()
                    val size = extractor.readSampleData(buffer, 0)
                    if (size < 0) break
                    val sampleFlags = extractor.sampleFlags
                    if ((sampleFlags and MediaExtractor.SAMPLE_FLAG_ENCRYPTED) != 0) {
                        throw IllegalStateException("المسار يحتوي عينات مشفرة/DRM؛ لا يمكن إعادة تغليفها بهذه الأداة.")
                    }
                    val outTrack = trackMap[extractor.sampleTrackIndex]
                    if (outTrack != null) {
                        info.offset = 0
                        info.size = size
                        info.presentationTimeUs = extractor.sampleTime
                        info.flags = if ((sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                        muxer!!.writeSampleData(outTrack, buffer, info)
                        samplesWritten++
                    }
                    if (!extractor.advance()) break
                }
                if (samplesWritten == 0L) throw IllegalStateException("لم تُكتب أي عينات؛ النسخة الناتجة غير صالحة.")
                muxer!!.stop()
                muxerStarted = false
                "اكتملت محاولة إعادة التغليف. عدد العينات المكتوبة: $samplesWritten. المسارات الأخرى المتروكة: $skippedTracks. قد لا تنتقل الترجمات أو البيانات الوصفية. اختبر النسخة عند موضع التوقف؛ إعادة التغليف لا تصلح تلف بيانات الترميز."
            } catch (cancelled: CancellationException) {
                "أُلغيت إعادة التغليف. الملف الأصلي لم يتغير؛ احذف ملف الوجهة الجزئي إذا تم إنشاؤه."
            } catch (t: Throwable) {
                "فشلت إعادة التغليف: ${t.javaClass.simpleName}: ${t.message ?: "خطأ غير معروف"}\nاحتفظ بالأصل؛ لم يتم تعديله. إذا أُنشئ ملف وجهة جزئي، احذفه قبل إعادة المحاولة."
            } finally {
                if (muxerStarted) {
                    try { muxer?.stop() } catch (_: Throwable) {}
                }
                try { extractor?.release() } catch (_: Throwable) {}
                // Release the muxer before closing the file descriptor it writes to.
                try { muxer?.release() } catch (_: Throwable) {}
                try { outputPfd?.close() } catch (_: Throwable) {}
            }
            runOnUiThread {
                report.text = result
                chooseButton.isEnabled = true
                repairButton.isEnabled = true
                decodeButton.isEnabled = true
                surfaceButton.isEnabled = input != null
                compressedButton.isEnabled = input != null
                tableButton.isEnabled = input != null
                crossCheckButton.isEnabled = input != null
                payloadButton.isEnabled = input != null
                saveButton.isEnabled = canRemux
                cancelButton.isEnabled = false
                cancelButton.text = "إلغاء الفحص الجاري"
                scanCancellation = null
                busy = false
            }
        }
    }

    override fun onDestroy() {
        // Interrupt the worker and explicitly cancel native FFmpeg sessions. Interrupting
        // an executor thread alone does not stop FFmpegKit's native processing session.
        scanCancellation?.set(true)
        VideoRescue.cancelActive()
        FFmpegDiagnostics.cancelActive()
        worker.shutdownNow()
        super.onDestroy()
    }

    companion object {
        private const val REQ_INPUT = 10
        private const val REQ_OUTPUT = 11
        private const val REQ_SURFACE_TEST = 12
        private const val REQ_REPAIR_OUTPUT = 13
    }
}
