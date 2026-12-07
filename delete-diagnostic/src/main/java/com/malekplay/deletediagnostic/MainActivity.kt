package com.malekplay.deletediagnostic

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * Android 10 SAF fallback diagnostic.
 * It only lists/deletes files whose names begin with MP_DELETE_TEST_
 * from the exact folder explicitly selected by the user.
 */
class MainActivity : Activity() {
    private data class Entry(val uri: Uri, val name: String, val size: String)
    private lateinit var status: TextView
    private lateinit var rows: LinearLayout
    private var selectedTree: Uri? = null
    private val entries = LinkedHashMap<String, Entry>()
    private val selected = LinkedHashSet<String>()
    private val requestTree = 5101

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(18), dp(18), dp(18))
        }
        root.addView(TextView(this).apply {
            text = "تشخيص الحذف عبر مدير ملفات Android"
            textSize = 21f
        })
        root.addView(TextView(this).apply {
            text = "هذه نسخة تشخيص احتياطية لـ Android 10. اختر مجلد Download بنفسك. لن تعرض أو تحذف إلا الملفات التي يبدأ اسمها بـ MP_DELETE_TEST_."
            textSize = 15f
            setPadding(0, dp(10), 0, dp(10))
        })
        status = TextView(this).apply {
            text = "اختر مجلد Download للبحث عن الملف الذي بقي بعد حذفه من MediaStore."
            textSize = 14f
            setPadding(0, dp(8), 0, dp(10))
        }
        root.addView(status)
        root.addView(Button(this).apply {
            text = "اختيار مجلد Download وفحصه"
            setOnClickListener { chooseDownloadFolder() }
        })
        root.addView(Button(this).apply {
            text = "تحديث الملفات داخل المجلد المختار"
            setOnClickListener {
                val tree = selectedTree
                if (tree == null) status.text = "اختر مجلد Download أولاً." else loadTestFiles(tree)
            }
        })
        root.addView(Button(this).apply {
            text = "حذف ملفات الاختبار المحددة من التخزين"
            setOnClickListener { deleteSelected() }
        })
        rows = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(ScrollView(this).apply { addView(rows) },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(root)

        val saved = getSharedPreferences("saf", MODE_PRIVATE).getString("tree", null)
        if (saved != null) {
            selectedTree = Uri.parse(saved)
            loadTestFiles(selectedTree!!)
        }
    }

    private fun chooseDownloadFolder() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or
                Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
        }
        startActivityForResult(intent, requestTree)
    }

    @Deprecated("Uses platform document-tree picker callback.")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != requestTree) return
        val tree = data?.data
        if (resultCode != Activity.RESULT_OK || tree == null) {
            status.text = "لم يتم اختيار مجلد."
            return
        }
        try {
            val flags = (data.flags and (Intent.FLAG_GRANT_READ_URI_PERMISSION or
                Intent.FLAG_GRANT_WRITE_URI_PERMISSION))
            contentResolver.takePersistableUriPermission(tree, flags)
            selectedTree = tree
            getSharedPreferences("saf", MODE_PRIVATE).edit().putString("tree", tree.toString()).apply()
            loadTestFiles(tree)
        } catch (error: Exception) {
            status.text = "تعذر حفظ إذن المجلد: ${error.javaClass.simpleName}: ${error.message}"
        }
    }

    private fun loadTestFiles(tree: Uri) {
        entries.clear()
        selected.clear()
        rows.removeAllViews()
        try {
            val treeDocumentId = DocumentsContract.getTreeDocumentId(tree)
            val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(tree, treeDocumentId)
            val projection = arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_SIZE
            )
            contentResolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
                val idCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                val nameCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                val sizeCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
                while (cursor.moveToNext()) {
                    val name = if (nameCol >= 0) cursor.getString(nameCol).orEmpty() else ""
                    if (!name.startsWith("MP_DELETE_TEST_", ignoreCase = true)) continue
                    val documentId = if (idCol >= 0) cursor.getString(idCol) else continue
                    val size = if (sizeCol >= 0 && !cursor.isNull(sizeCol)) cursor.getLong(sizeCol).toString() else "غير معروف"
                    val uri = DocumentsContract.buildDocumentUriUsingTree(tree, documentId)
                    val entry = Entry(uri, name, size)
                    entries[uri.toString()] = entry
                }
            } ?: run {
                status.text = "مدير المستندات لم يُرجع قائمة ملفات لهذا المجلد."
                return
            }
            if (entries.isEmpty()) {
                status.text = "لم أجد ملفات MP_DELETE_TEST_ داخل المجلد المختار. تأكد أنك اخترت Download الصحيح وأن الفيديو التجريبي موجود فيه."
                return
            }
            status.text = "وجدت ${entries.size} ملف اختبار من خلال مدير الملفات (SAF)، حتى لو لم يظهر في MediaStore."
            entries.values.forEach { entry ->
                rows.addView(CheckBox(this).apply {
                    text = "${entry.name}\nالحجم: ${entry.size} بايت"
                    textSize = 14f
                    setPadding(0, dp(8), 0, dp(8))
                    setOnCheckedChangeListener { _, checked ->
                        if (checked) selected.add(entry.uri.toString()) else selected.remove(entry.uri.toString())
                    }
                })
            }
        } catch (error: Exception) {
            status.text = "تعذر فحص المجلد: ${error.javaClass.simpleName}: ${error.message}"
        }
    }

    private fun deleteSelected() {
        if (selected.isEmpty()) {
            status.text = "حدد ملف اختبار واحدًا على الأقل. لم يتم حذف أي ملف."
            return
        }
        val attempted = selected.toList().mapNotNull { entries[it] }
        val results = mutableListOf<String>()
        attempted.forEach { entry ->
            try {
                val deleted = DocumentsContract.deleteDocument(contentResolver, entry.uri)
                results += if (deleted) "${entry.name}: طلب الحذف نُفّذ؛ جارٍ التحقق من اختفاء الملف."
                    else "${entry.name}: مدير الملفات لم يؤكد الحذف (أعاد false)."
            } catch (error: Exception) {
                results += "${entry.name}: فشل الحذف عبر SAF — ${error.javaClass.simpleName}: ${error.message}"
            }
        }
        selected.clear()
        val tree = selectedTree
        if (tree == null) {
            status.text = results.joinToString("\n") + "\nتعذر التحقق: لم يعد مجلد Download محددًا."
            return
        }
        loadTestFiles(tree)
        val remainingNames = entries.values.map { it.name }.toSet()
        val verification = attempted.map { entry ->
            if (entry.name in remainingNames) "${entry.name}: **تحذير — ما زال ظاهرًا في مجلد Download بعد محاولة الحذف.**"
            else "${entry.name}: اختفى من قائمة مجلد Download بعد إعادة الفحص."
        }
        status.text = (results + verification).joinToString("\n") + "\n\n" + status.text
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
}
