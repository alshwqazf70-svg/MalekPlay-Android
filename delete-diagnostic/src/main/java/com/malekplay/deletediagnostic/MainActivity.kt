package com.malekplay.deletediagnostic

import android.Manifest
import android.app.Activity
import android.app.RecoverableSecurityException
import android.content.ContentUris
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.io.File
import java.util.ArrayDeque

/**
 * A deliberately isolated diagnostic for Android MediaStore deletion.
 * It only lists files in Download whose names begin with MP_DELETE_TEST_.
 * It never touches ordinary media or files received by MalekPlayer.
 */
class MainActivity : Activity() {
    private data class Entry(
        val uri: Uri,
        val name: String,
        val path: String?,
        val size: Long,
        val kind: String
    )

    private lateinit var status: TextView
    private lateinit var rows: LinearLayout
    private val selected = LinkedHashMap<String, Entry>()
    private val deleteQueue = ArrayDeque<Entry>()
    private val outcomes = mutableListOf<String>()
    private var pendingApproval: Entry? = null
    private var pendingBatch: List<Entry> = emptyList()

    private val requestCodeApproval = 4101
    private val requestCodeBatch = 4102
    private val requestCodePermission = 4103

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(18), dp(18), dp(18))
        }
        val title = TextView(this).apply {
            text = "تشخيص حذف ملفات Download"
            textSize = 22f
        }
        val instructions = TextView(this).apply {
            text = "هذه أداة اختبار مستقلة. لن تعرض أو تحذف إلا الملفات التي يبدأ اسمها بـ MP_DELETE_TEST_ داخل Download. انسخ ملفًا صوتيًا وفيديو تجريبيين إلى Download وغيّر اسميهما بهذا الشكل قبل الاختبار."
            textSize = 15f
            setPadding(0, dp(10), 0, dp(12))
        }
        status = TextView(this).apply {
            text = "اضغط تحديث للبحث عن ملفات الاختبار."
            textSize = 14f
            setPadding(0, dp(8), 0, dp(10))
        }
        val refresh = Button(this).apply {
            text = "تحديث ملفات الاختبار"
            setOnClickListener { ensureReadPermissionAndLoad() }
        }
        val delete = Button(this).apply {
            text = "حذف الملفات المحددة بعد موافقة Android"
            setOnClickListener { beginDelete() }
        }
        rows = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        val scroll = ScrollView(this).apply {
            addView(rows)
        }

        root.addView(title)
        root.addView(instructions)
        root.addView(status)
        root.addView(refresh)
        root.addView(delete)
        root.addView(scroll, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
        ))
        setContentView(root)
        ensureReadPermissionAndLoad()
    }

    private fun ensureReadPermissionAndLoad() {
        val permissions = if (Build.VERSION.SDK_INT >= 33) {
            arrayOf(Manifest.permission.READ_MEDIA_AUDIO, Manifest.permission.READ_MEDIA_VIDEO)
        } else {
            arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
        val missing = permissions.filter {
            checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            requestPermissions(missing.toTypedArray(), requestCodePermission)
        } else {
            loadTestFiles()
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == requestCodePermission) {
            if (grantResults.isNotEmpty() && grantResults.all { it == PackageManager.PERMISSION_GRANTED }) {
                loadTestFiles()
            } else {
                status.text = "لم يتم منح إذن قراءة الوسائط؛ لا يمكن فحص ملفات Download."
            }
        }
    }

    private fun loadTestFiles() {
        selected.clear()
        rows.removeAllViews()
        val found = mutableListOf<Entry>()
        queryCollection(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, "فيديو", found)
        queryCollection(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, "صوت", found)
        found.sortBy { it.name.lowercase() }

        if (found.isEmpty()) {
            status.text = "لم أجد ملفات اختبار. ضع نسخة تجريبية من MP3 وMP4 في Download وسمّهما مثل MP_DELETE_TEST_audio.mp3 وMP_DELETE_TEST_video.mp4 ثم اضغط تحديث."
            return
        }

        status.text = "وجدت ${found.size} ملف اختبار. اختر ملفًا واحدًا أولًا، ثم جرّب الحذف الجماعي بعد نجاح الاختبار الفردي."
        found.forEach { entry ->
            val check = CheckBox(this).apply {
                text = "${entry.kind}: ${entry.name}\nالحجم: ${entry.size} بايت"
                textSize = 14f
                setPadding(0, dp(8), 0, dp(8))
                setOnCheckedChangeListener { _, checked ->
                    if (checked) selected[entry.uri.toString()] = entry
                    else selected.remove(entry.uri.toString())
                }
            }
            rows.addView(check)
        }
    }

    private fun queryCollection(collection: Uri, kind: String, output: MutableList<Entry>) {
        val projection = arrayOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.DATA,
            MediaStore.MediaColumns.RELATIVE_PATH
        )
        try {
            contentResolver.query(collection, projection, null, null, null)?.use { cursor ->
                val idIndex = cursor.getColumnIndex(MediaStore.MediaColumns._ID)
                val nameIndex = cursor.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
                val sizeIndex = cursor.getColumnIndex(MediaStore.MediaColumns.SIZE)
                val pathIndex = cursor.getColumnIndex(MediaStore.MediaColumns.DATA)
                val relativeIndex = cursor.getColumnIndex(MediaStore.MediaColumns.RELATIVE_PATH)
                while (cursor.moveToNext()) {
                    val name = if (nameIndex >= 0) cursor.getString(nameIndex).orEmpty() else ""
                    if (!name.startsWith("MP_DELETE_TEST_", ignoreCase = true)) continue
                    val relative = if (relativeIndex >= 0) cursor.getString(relativeIndex).orEmpty() else ""
                    val path = if (pathIndex >= 0) cursor.getString(pathIndex)?.takeIf { it.isNotBlank() } else null
                    val inDownload = relative.startsWith("Download/", ignoreCase = true) ||
                        relative.equals("Download", ignoreCase = true) ||
                        (relative.isBlank() && path?.contains("/Download/", ignoreCase = true) == true)
                    if (!inDownload || idIndex < 0) continue
                    val id = cursor.getLong(idIndex)
                    val size = if (sizeIndex >= 0) cursor.getLong(sizeIndex) else 0L
                    output += Entry(ContentUris.withAppendedId(collection, id), name, path, size, kind)
                }
            } ?: run {
                status.text = "تعذر قراءة MediaStore (أعاد النظام نتيجة فارغة)."
            }
        } catch (error: Exception) {
            status.text = "خطأ أثناء قراءة الوسائط: ${error.message ?: error.javaClass.simpleName}"
        }
    }

    private fun beginDelete() {
        if (selected.isEmpty()) {
            status.text = "حدد ملف اختبار واحدًا على الأقل. لن تُحذف ملفات أخرى."
            return
        }
        deleteQueue.clear()
        deleteQueue.addAll(selected.values)
        outcomes.clear()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val batch = selected.values.toList()
            pendingBatch = batch
            try {
                val request = MediaStore.createDeleteRequest(contentResolver, batch.map { it.uri })
                startIntentSenderForResult(
                    request.intentSender, requestCodeBatch, null, 0, 0, 0
                )
            } catch (error: Exception) {
                status.text = "تعذر فتح موافقة Android: ${error.message ?: error.javaClass.simpleName}"
            }
        } else {
            deleteNextAndroid10()
        }
    }

    private fun deleteNextAndroid10() {
        if (deleteQueue.isEmpty()) {
            showOutcomes()
            return
        }
        val entry = deleteQueue.removeFirst()
        try {
            contentResolver.delete(entry.uri, null, null)
            verifyEntry(entry, "بعد محاولة الحذف")
            deleteNextAndroid10()
        } catch (security: SecurityException) {
            val recoverable = if (Build.VERSION.SDK_INT == Build.VERSION_CODES.Q) {
                security as? RecoverableSecurityException
            } else null
            if (recoverable == null) {
                outcomes += "${entry.name}: فشل الحذف بسبب صلاحية: ${security.message}"
                deleteNextAndroid10()
            } else {
                pendingApproval = entry
                try {
                    startIntentSenderForResult(
                        recoverable.userAction.actionIntent.intentSender,
                        requestCodeApproval, null, 0, 0, 0
                    )
                } catch (error: Exception) {
                    pendingApproval = null
                    outcomes += "${entry.name}: تعذر عرض موافقة النظام: ${error.message}"
                    deleteNextAndroid10()
                }
            }
        } catch (error: Exception) {
            outcomes += "${entry.name}: خطأ: ${error.message ?: error.javaClass.simpleName}"
            deleteNextAndroid10()
        }
    }

    @Deprecated("Uses the platform result callback for Android's recoverable media-delete consent.")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        when (requestCode) {
            requestCodeApproval -> {
                val entry = pendingApproval
                pendingApproval = null
                if (entry == null) {
                    deleteNextAndroid10()
                    return
                }
                if (resultCode == Activity.RESULT_OK) {
                    try {
                        // Android 10 requires retrying the same URI after consent.
                        contentResolver.delete(entry.uri, null, null)
                        verifyEntry(entry, "بعد الموافقة وإعادة المحاولة")
                    } catch (error: Exception) {
                        outcomes += "${entry.name}: وافقت على الطلب لكن إعادة الحذف فشلت: ${error.message ?: error.javaClass.simpleName}"
                    }
                } else {
                    outcomes += "${entry.name}: لم تتم الموافقة على الحذف."
                }
                deleteNextAndroid10()
            }
            requestCodeBatch -> {
                if (resultCode == Activity.RESULT_OK) {
                    pendingBatch.forEach { verifyEntry(it, "بعد موافقة Android") }
                } else {
                    pendingBatch.forEach { outcomes += "${it.name}: لم تتم الموافقة على الحذف." }
                }
                pendingBatch = emptyList()
                showOutcomes()
            }
        }
    }

    private fun verifyEntry(entry: Entry, phase: String) {
        val rowExists = try {
            contentResolver.query(
                entry.uri,
                arrayOf(MediaStore.MediaColumns._ID),
                null, null, null
            )?.use { it.moveToFirst() } ?: true
        } catch (_: Exception) {
            true
        }
        val diskExists = entry.path?.let { File(it).exists() }
        val result = when {
            rowExists && diskExists == true -> "فشل: السجل والملف ما زالا موجودين"
            rowExists -> "فشل/غير محسوم: ما زال سجل MediaStore موجودًا"
            diskExists == true -> "مشكلة مؤكدة: اختفى سجل MediaStore لكن الملف الفعلي ما زال على القرص"
            diskExists == false -> "نجاح: اختفى سجل MediaStore والملف الفعلي"
            else -> "غير محسوم: اختفى سجل MediaStore لكن تعذر فحص مسار الملف"
        }
        outcomes += "${entry.name} — ${phase}: ${result}"
    }

    private fun showOutcomes() {
        status.text = outcomes.joinToString("\n\n").ifBlank { "لم يتم تنفيذ أي محاولة حذف." }
        selected.clear()
        loadTestFiles()
        if (outcomes.isNotEmpty()) {
            status.text = outcomes.joinToString("\n\n") +
                "\n\nتحديث القائمة: إذا بقي الملف ظاهرًا هنا، فما زال في MediaStore."
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
}
