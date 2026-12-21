package com.malek.videodoctor

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Build
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class SurfaceRenderTestActivity : Activity() {
    private val worker = Executors.newSingleThreadExecutor()
    private lateinit var surfaceView: SurfaceView
    private lateinit var startButton: Button
    private lateinit var cancelButton: Button
    private lateinit var finishButton: Button
    private lateinit var status: TextView
    private lateinit var report: TextView
    @Volatile private var surfaceReady = false
    @Volatile private var cancellation: AtomicBoolean? = null
    private var busy = false
    private var source: Uri? = null
    private var startUs = 0L
    private var endUs = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        source = if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra(EXTRA_URI, Uri::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra<Uri>(EXTRA_URI)
        }
        startUs = intent.getLongExtra(EXTRA_START_US, -1L)
        endUs = intent.getLongExtra(EXTRA_END_US, -1L)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(18, 18, 18, 18)
            setBackgroundColor(0xFF101018.toInt())
        }
        val title = TextView(this).apply {
            text = "اختبار عرض الإطارات على Surface"
            textSize = 20f
            setTextColor(0xFFE9D5FF.toInt())
        }
        val explanation = TextView(this).apply {
            text = "سيتم فك مسار الفيديو وعرضه داخل هذه النافذة فعليًا. أبقِ الهاتف مستقرًا ولا تنتقل إلى تطبيق آخر أثناء الاختبار."
            textSize = 14f
            setTextColor(0xFFE5E5E5.toInt())
            setPadding(0, 8, 0, 8)
        }
        surfaceView = SurfaceView(this).apply { setBackgroundColor(0xFF000000.toInt()) }
        root.addView(surfaceView, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(220)))
        status = TextView(this).apply {
            text = "جارٍ تجهيز سطح العرض..."
            textSize = 14f
            setTextColor(0xFFE5E5E5.toInt())
            setPadding(0, 10, 0, 8)
        }
        startButton = Button(this).apply {
            text = "بدء اختبار Surface"
            isEnabled = false
            setOnClickListener { runTest() }
        }
        cancelButton = Button(this).apply {
            text = "إلغاء الاختبار"
            isEnabled = false
            setOnClickListener {
                cancellation?.set(true)
                text = "جارٍ الإيقاف بأمان..."
                isEnabled = false
            }
        }
        finishButton = Button(this).apply {
            text = "العودة إلى التقرير"
            isEnabled = false
            setOnClickListener {
                setResult(RESULT_OK, Intent().putExtra(EXTRA_RESULT, report.text.toString()))
                finish()
            }
        }
        report = TextView(this).apply {
            text = "سيظهر هنا عدد الإطارات التي طلب المفكك عرضها وعدد إشعارات اكتمال العرض التي أعادها النظام."
            textSize = 14f
            setTextColor(0xFFFFFFFF.toInt())
            setPadding(0, 12, 0, 12)
            setTextIsSelectable(true)
        }
        root.addView(title)
        root.addView(explanation)
        root.addView(status)
        root.addView(startButton)
        root.addView(cancelButton)
        root.addView(finishButton)
        root.addView(report)
        setContentView(ScrollView(this).apply { addView(root) })

        surfaceView.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                surfaceReady = holder.surface.isValid
                updateReady()
            }
            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                surfaceReady = holder.surface.isValid && width > 0 && height > 0
                updateReady()
            }
            override fun surfaceDestroyed(holder: SurfaceHolder) {
                surfaceReady = false
                if (busy) cancellation?.set(true)
                updateReady()
            }
        })
        if (source == null || startUs < 0L || endUs <= startUs) status.text = "بيانات الملف أو نطاق الفحص غير صالح."
    }

    private fun updateReady() {
        runOnUiThread {
            if (!busy) {
                startButton.isEnabled = surfaceReady && source != null && endUs > startUs
                status.text = if (surfaceReady) "سطح العرض جاهز. اضغط بدء الاختبار." else "انتظار تجهيز SurfaceView..."
            }
        }
    }

    private fun runTest() {
        val uri = source ?: return
        if (busy || !surfaceReady || !surfaceView.holder.surface.isValid) return
        busy = true
        val token = AtomicBoolean(false)
        cancellation = token
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        startButton.isEnabled = false
        cancelButton.isEnabled = true
        finishButton.isEnabled = false
        status.text = "الاختبار جارٍ؛ لا تغلق هذه الشاشة."
        report.text = "جارٍ فك الإطارات وتسليمها إلى Surface..."
        worker.execute {
            val result = try {
                SurfaceRenderDiagnostics.scan(this, uri, surfaceView.holder.surface, startUs, endUs, token) { progress ->
                    runOnUiThread { if (!token.get()) status.text = progress }
                }
            } catch (t: Throwable) {
                "تعذر إكمال اختبار Surface: " + t.javaClass.simpleName + ": " + (t.message ?: "خطأ غير معروف")
            }
            runOnUiThread {
                report.text = result
                busy = false
                cancellation = null
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                startButton.isEnabled = surfaceReady
                cancelButton.isEnabled = false
                finishButton.isEnabled = true
                status.text = "انتهى اختبار Surface. يمكنك العودة وإرسال التقرير."
            }
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density + 0.5f).toInt()

    override fun onDestroy() {
        cancellation?.set(true)
        worker.shutdownNow()
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        super.onDestroy()
    }

    companion object {
        const val EXTRA_URI = "com.malek.videodoctor.SURFACE_URI"
        const val EXTRA_START_US = "com.malek.videodoctor.SURFACE_START_US"
        const val EXTRA_END_US = "com.malek.videodoctor.SURFACE_END_US"
        const val EXTRA_RESULT = "com.malek.videodoctor.SURFACE_RESULT"
    }
}
