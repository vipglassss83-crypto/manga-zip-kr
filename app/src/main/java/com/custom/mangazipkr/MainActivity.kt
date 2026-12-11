package com.custom.mangazipkr

import android.app.AlertDialog
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.*
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.text.InputType
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.util.Base64
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewGroup
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.*
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlin.math.max
import kotlin.math.min

class MainActivity : AppCompatActivity() {

    companion object {
        private const val REQUEST_DELAY_MS = 6500L
        private val CANDIDATE_MODELS = listOf(
            "gemini-3.5-flash-lite",
            "gemini-3.8-flash"
        )
    }

    data class BubbleItem(
        val ymin: Float,
        val xmin: Float,
        val ymax: Float,
        val xmax: Float,
        val translatedText: String
    )

    data class MangaPage(
        val fileName: String,
        val rawBytes: ByteArray,
        var renderedBitmap: Bitmap? = null,
        var isTranslating: Boolean = false,
        var isTranslated: Boolean = false,
        var errorMsg: String? = null,
        var bubbles: List<BubbleItem> = emptyList()
    )

    private val pages = mutableListOf<MangaPage>()
    private lateinit var recyclerView: RecyclerView
    private lateinit var adapter: PageAdapter
    private lateinit var statusText: TextView
    private lateinit var progressBar: ProgressBar
    private lateinit var btnApiKey: Button

    private var currentZipName = "translated_manga"
    private var currentSourceUri: Uri? = null
    private var translateJob: Job? = null
    private var fontScaleMultiplier = 1.0f
    private var currentKeyIndex = 0
    private val recentErrorLogs = ArrayDeque<String>()

    private val openZipLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        uri?.let {
            try {
                contentResolver.takePersistableUriPermission(
                    it,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
            } catch (_: Exception) {
            }
            loadZipFromUri(it)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#121212"))
        }

        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(16, 12, 16, 12)
            setBackgroundColor(Color.parseColor("#1E1E1E"))
            gravity = Gravity.CENTER_VERTICAL
        }

        btnApiKey = Button(this).apply {
            textSize = 12f
            setOnClickListener { showApiKeyDialog() }
        }
        updateApiKeyButtonText()

        val btnOpen = Button(this).apply {
            text = "ZIP열기"
            textSize = 12f
            setOnClickListener {
                openZipLauncher.launch(arrayOf("application/zip", "application/x-zip-compressed", "*/*"))
            }
        }

        val btnSave = Button(this).apply {
            text = "ZIP저장"
            textSize = 12f
            setOnClickListener { saveTranslatedZipToDownloads() }
        }

        val btnDeleteOriginal = Button(this).apply {
            text = "원본삭제"
            textSize = 12f
            setTextColor(Color.parseColor("#FF8A80"))
            setOnClickListener { confirmAndDeleteOriginal() }
        }

        val btnFontMinus = Button(this).apply {
            text = "가-"
            textSize = 12f
            setOnClickListener {
                fontScaleMultiplier = max(0.7f, fontScaleMultiplier - 0.1f)
                rerenderAllTranslatedPages()
            }
        }

        val btnFontPlus = Button(this).apply {
            text = "가+"
            textSize = 12f
            setOnClickListener {
                fontScaleMultiplier = min(1.6f, fontScaleMultiplier + 0.1f)
                rerenderAllTranslatedPages()
            }
        }

        val btnParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            setMargins(4, 0, 4, 0)
        }
        topBar.addView(btnApiKey, btnParams)
        topBar.addView(btnOpen, btnParams)
        topBar.addView(btnSave, btnParams)
        topBar.addView(btnDeleteOriginal, btnParams)
        topBar.addView(btnFontMinus, btnParams)
        topBar.addView(btnFontPlus, btnParams)

        statusText = TextView(this).apply {
            text = "API키를 입력한 뒤 ZIP열기로 만화 파일을 선택하세요."
            setTextColor(Color.parseColor("#E0E0E0"))
            textSize = 12f
            setPadding(20, 8, 20, 8)
            setBackgroundColor(Color.parseColor("#181818"))
            setOnClickListener {
                if (recentErrorLogs.isNotEmpty()) {
                    AlertDialog.Builder(this@MainActivity)
                        .setTitle("최근 번역 오류 상세")
                        .setMessage(recentErrorLogs.joinToString("\n"))
                        .setPositiveButton("확인", null)
                        .show()
                }
            }
        }

        progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
            visibility = View.GONE
        }

        recyclerView = RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(this@MainActivity)
            setBackgroundColor(Color.BLACK)
        }
        adapter = PageAdapter(pages)
        recyclerView.adapter = adapter

        root.addView(topBar)
        root.addView(statusText)
        root.addView(progressBar, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ))
        root.addView(recyclerView, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            0,
            1f
        ))

        setContentView(root)
    }

    private fun updateApiKeyButtonText() {
        val count = getApiKeys().size
        btnApiKey.text = if (count > 0) "API키($count)" else "API키"
    }

    private fun logErrorDetail(msg: String) {
        if (recentErrorLogs.size >= 15) {
            recentErrorLogs.removeFirst()
        }
        recentErrorLogs.addLast(msg)
    }

    private fun getSavedRawApiKeys(): String {
        return getSharedPreferences("manga_prefs", Context.MODE_PRIVATE)
            .getString("gemini_api_key", "") ?: ""
    }

    private fun getApiKeys(): List<String> {
        return getSavedRawApiKeys()
            .split('\n', ',', ';', ' ')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
    }

    private fun showApiKeyDialog() {
        val input = EditText(this).apply {
            hint = "AIzaSy... (줄바꿈 또는 쉼표로 여러 개 입력 가능)"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            minLines = 4
            maxLines = 8
            gravity = Gravity.TOP or Gravity.START
            setText(getSavedRawApiKeys())
        }
        AlertDialog.Builder(this)
            .setTitle("Gemini API 키 설정 (다중 키 지원)")
            .setMessage("여러 개 입력 시 429 한도 초과가 나면 자동으로 다음 키로 전환됩니다.")
            .setView(input)
            .setPositiveButton("저장") { _, _ ->
                getSharedPreferences("manga_prefs", Context.MODE_PRIVATE)
                    .edit()
                    .putString("gemini_api_key", input.text.toString().trim())
                    .apply()
                currentKeyIndex = 0
                updateApiKeyButtonText()
                val count = getApiKeys().size
                Toast.makeText(this, "API 키 ${count}개가 저장되었습니다.", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("취소", null)
            .show()
    }

    private fun loadZipFromUri(uri: Uri) {
        val apiKeys = getApiKeys()
        if (apiKeys.isEmpty()) {
            Toast.makeText(this, "먼저 상단의 [API키] 버튼을 눌러 키를 입력하세요.", Toast.LENGTH_LONG).show()
            showApiKeyDialog()
            return
        }

        translateJob?.cancel()
        pages.forEach { it.renderedBitmap?.recycle() }
        pages.clear()
        recentErrorLogs.clear()
        adapter.notifyDataSetChanged()
        currentSourceUri = uri

        val fileName = getFileNameFromUri(uri) ?: "manga.zip"
        currentZipName = fileName.substringBeforeLast(".")

        statusText.text = "ZIP 압축 해제 중..."
        progressBar.visibility = View.VISIBLE
        progressBar.progress = 0

        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val extracted = mutableListOf<MangaPage>()
                contentResolver.openInputStream(uri)?.use { inputStream ->
                    ZipInputStream(BufferedInputStream(inputStream)).use { zis ->
                        var entry: ZipEntry? = zis.nextEntry
                        while (entry != null) {
                            if (!entry.isDirectory && isImageFile(entry.name)) {
                                val bytes = zis.readBytes()
                                extracted.add(MangaPage(entry.name, bytes))
                            }
                            zis.closeEntry()
                            entry = zis.nextEntry
                        }
                    }
                }

                extracted.sortWith(compareBy { naturalSortKey(it.fileName) })

                withContext(Dispatchers.Main) {
                    if (extracted.isEmpty()) {
                        statusText.text = "ZIP 안에 이미지 파일이 없습니다."
                        progressBar.visibility = View.GONE
                        return@withContext
                    }
                    pages.addAll(extracted)
                    adapter.notifyDataSetChanged()
                    startSequentialTranslation()
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    statusText.text = "ZIP 읽기 오류: ${e.message}"
                    progressBar.visibility = View.GONE
                }
            }
        }
    }

    private fun startSequentialTranslation() {
        translateJob = lifecycleScope.launch(Dispatchers.Main) {
            val total = pages.size
            for (i in 0 until total) {
                val page = pages[i]
                page.isTranslating = true
                page.errorMsg = null
                adapter.notifyItemChanged(i)
                val keyCount = getApiKeys().size
                val activeKeyNum = (currentKeyIndex % max(1, keyCount)) + 1
                statusText.text = "AI 번역 중 (${i + 1} / $total) [키#$activeKeyNum/$keyCount] -${page.fileName.substringAfterLast('/')}"
                progressBar.progress = ((i * 100) / total)

                if (i > 0) {
                    delay(REQUEST_DELAY_MS)
                }

                val result = withContext(Dispatchers.IO) {
                    translateAndRenderPage(page)
                }

                page.isTranslating = false
                if (result.first != null) {
                    page.bubbles = result.second
                    page.renderedBitmap = result.first
                    page.isTranslated = true
                } else {
                    page.errorMsg = result.third ?: "번역 실패"
                }
                adapter.notifyItemChanged(i)
