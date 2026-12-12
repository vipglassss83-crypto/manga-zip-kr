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
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.json.JSONArray
import org.json.JSONObject
import java.io.*
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlin.math.max
import kotlin.math.min

class MainActivity : AppCompatActivity() {

    companion object {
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

    data class PageTranslationResult(
        val bitmap: Bitmap?,
        val bubbles: List<BubbleItem>,
        val error: String?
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
    private val keyCursor = AtomicInteger(0)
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

    @Synchronized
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
            .setMessage("여러 개 입력 시 등록된 키 개수만큼 동시에 병렬 번역하여 속도가 빨라집니다.")
            .setView(input)
            .setPositiveButton("저장") { _, _ ->
                getSharedPreferences("manga_prefs", Context.MODE_PRIVATE)
                    .edit()
                    .putString("gemini_api_key", input.text.toString().trim())
                    .apply()
                keyCursor.set(0)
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
                    startParallelTranslation()
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    statusText.text = "ZIP 읽기 오류: ${e.message}"
                    progressBar.visibility = View.GONE
                }
            }
        }
    }

    private fun startParallelTranslation() {
        translateJob = lifecycleScope.launch(Dispatchers.Main) {
            val total = pages.size
            val apiKeys = getApiKeys()
            val keyCount = max(1, apiKeys.size)
            // 등록된 키 개수만큼(최대 4장) 동시에 병렬 번역
            val concurrency = min(4, keyCount)
            val semaphore = Semaphore(concurrency)
            val completedCount = AtomicInteger(0)
            // 키가 많을수록 요청 간격을 짧게 조절 (1개: 4초, 2개: 1.5초, 3개 이상: 0.6초)
            val staggerDelayMs = when {
                keyCount >= 3 -> 600L
                keyCount == 2 -> 1500L
                else -> 4000L
            }

            statusText.text = "고속 병렬 번역 시작 (동시 ${concurrency}장 처리 / 총 $total 페이지)"

            val jobs = (0 until total).map { i ->
                launch {
                    semaphore.withPermit {
                        if (i > 0) {
                            delay(staggerDelayMs)
                        }
                        val page = pages[i]
                        page.isTranslating = true
                        page.errorMsg = null
                        adapter.notifyItemChanged(i)

                        val startKeyIdx = Math.floorMod(keyCursor.getAndIncrement(), keyCount)
                        val result = withContext(Dispatchers.IO) {
                            translateAndRenderPage(page, startKeyIdx)
                        }

                        page.isTranslating = false
                        if (result.bitmap != null) {
                            page.bubbles = result.bubbles
                            page.renderedBitmap = result.bitmap
                            page.isTranslated = true
                        } else {
                            page.errorMsg = result.error ?: "번역 실패"
                        }
                        adapter.notifyItemChanged(i)

                        val done = completedCount.incrementAndGet()
                        progressBar.progress = ((done * 100) / total)
                        statusText.text = "고속 병렬 번역 중 ($done / $total 완료, 동시 ${concurrency}장)"
                    }
                }
            }

            jobs.joinAll()

            progressBar.progress = 100
            progressBar.visibility = View.GONE
            val successCount = pages.count { it.isTranslated }
            val failCount = total - successCount
            statusText.text = if (failCount > 0) {
                "완료 ($successCount/$total 성공, ${failCount}장 실패 - 눌러서 오류 확인)"
            } else {
                "번역 완료! ($successCount / $total 페이지) - [ZIP저장] 또는 [원본삭제]"
            }
        }
    }

    private fun translateAndRenderPage(page: MangaPage, preferredKeyIdx: Int): PageTranslationResult {
        val apiKeys = getApiKeys()
        if (apiKeys.isEmpty()) return PageTranslationResult(null, emptyList(), "API 키 없음")

        // 업로드 속도 향상을 위해 AI 분석용 이미지를 1150px로 최적화
        val resizedForApi = decodeSampledBitmap(page.rawBytes, 1150)
            ?: return PageTranslationResult(null, emptyList(), "이미지 디코딩 실패")

        val baos = ByteArrayOutputStream()
        resizedForApi.compress(Bitmap.CompressFormat.JPEG, 82, baos)
        val base64Image = Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
        resizedForApi.recycle()

        val prompt = """
            You are a professional manga typesetter and Korean translator.
            Detect all speech bubbles, narration boxes, and dialogue text in this Japanese/Chinese comic page.
            Translate each text naturally into Korean matching the character's tone and context.
            Return ONLY a valid JSON array with no markdown fences or extra text.
            Each object must have:
            - "box_2d": [ymin, xmin, ymax, xmax] normalized from 0 to 1000
            - "text": translated Korean string (use \n for natural line breaks inside the bubble)
            If there is no dialogue text on the page, return [].
        """.trimIndent()

        val requestJson = JSONObject().apply {
            put("contents", JSONArray().apply {
                put(JSONObject().apply {
                    put("parts", JSONArray().apply {
                        put(JSONObject().apply { put("text", prompt) })
                        put(JSONObject().apply {
                            put("inline_data", JSONObject().apply {
                                put("mime_type", "image/jpeg")
                                put("data", base64Image)
                            })
                        })
                    })
                })
            })
            put("generationConfig", JSONObject().apply {
                put("temperature", 0.2)
                put("responseMimeType", "application/json")
            })
        }

        val requestPayload = requestJson.toString()
        var lastError = "알 수 없는 오류"

        for (round in 1..2) {
            if (round == 2) {
                Thread.sleep(10_000L)
            }

            val keysToTry = apiKeys.size
            for (kOffset in 0 until keysToTry) {
                val keyIdx = (preferredKeyIdx + kOffset) % apiKeys.size
                val apiKey = apiKeys[keyIdx]
                val keyLabel = "키#${keyIdx + 1}"
                var keyExhaustedBy429 = false

                for (modelName in CANDIDATE_MODELS) {
                    if (keyExhaustedBy429) break

                    for (attempt in 1..2) {
                        try {
                            val endpoint = "https://generativelanguage.googleapis.com/v1beta/models/$modelName:generateContent?key=$apiKey"
                            val url = URL(endpoint)
                            val conn = (url.openConnection() as HttpURLConnection).apply {
                                requestMethod = "POST"
                                setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                                connectTimeout = 25000
                                readTimeout = 50000
                                doOutput = true
                            }

                            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use {
                                it.write(requestPayload)
                            }

                            val code = conn.responseCode
                            if (code == 200) {
                                val responseStr = conn.inputStream.bufferedReader(Charsets.UTF_8).readText()
                                conn.disconnect()
                                val bubbles = parseBubblesFromGeminiResponse(responseStr)
                                val rendered = renderBubblesOnOriginal(page.rawBytes, bubbles)
                                return PageTranslationResult(rendered, bubbles, null)
                            } else {
                                val errBody = conn.errorStream?.bufferedReader(Charsets.UTF_8)?.readText() ?: ""
                                conn.disconnect()
                                val shortReason = extractApiErrorMessage(errBody)
                                lastError = "$keyLabel/$modelName($code)"
                                logErrorDetail("$lastError: $shortReason")

                                when (code) {
                                    429 -> {
                                        keyExhaustedBy429 = true
                                        break
                                    }
                                    503, 500 -> {
                                        Thread.sleep(attempt * 2_000L)
                                    }
                                    else -> {
                                        break
                                    }
                                }
                            }
                        } catch (e: Exception) {
                            lastError = "$keyLabel/${e.javaClass.simpleName}: ${e.message}"
                            logErrorDetail(lastError)
                            Thread.sleep(1_500L)
                        }
                    }
                }
            }
        }

        return PageTranslationResult(null, emptyList(), lastError)
    }

    private fun extractApiErrorMessage(errBody: String): String {
        return try {
            val json = JSONObject(errBody)
            json.optJSONObject("error")?.optString("message")?.take(80) ?: errBody.take(80)
        } catch (_: Exception) {
            errBody.take(80)
        }
    }

    private fun parseBubblesFromGeminiResponse(responseStr: String): List<BubbleItem> {
        val result = mutableListOf<BubbleItem>()
        val root = JSONObject(responseStr)
        val candidates = root.optJSONArray("candidates") ?: return result
        if (candidates.length() == 0) return result

        val parts = candidates.getJSONObject(0)
            .optJSONObject("content")
            ?.optJSONArray("parts") ?: return result
        if (parts.length() == 0) return result

        var rawText = parts.getJSONObject(0).optString("text", "[]").trim()
        if (rawText.startsWith("```")) {
            rawText = rawText.removePrefix("```json").removePrefix("```").removeSuffix("```").trim()
        }

        val arr = JSONArray(rawText)
        for (i in 0 until arr.length()) {
            val obj = arr.getJSONObject(i)
            val box = obj.optJSONArray("box_2d") ?: continue
            val text = obj.optString("text", "").trim()
            if (box.length() == 4 && text.isNotEmpty()) {
                result.add(
                    BubbleItem(
                        ymin = box.getDouble(0).toFloat(),
                        xmin = box.getDouble(1).toFloat(),
                        ymax = box.getDouble(2).toFloat(),
                        xmax = box.getDouble(3).toFloat(),
                        translatedText = text
                    )
                )
            }
        }
        return result
    }

    private fun renderBubblesOnOriginal(rawBytes: ByteArray, bubbles: List<BubbleItem>): Bitmap {
        val decoded = BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size)
        val mutable = decoded.copy(Bitmap.Config.ARGB_8888, true)
        if (decoded != mutable) decoded.recycle()

        val canvas = Canvas(mutable)
        val w = mutable.width.toFloat()
        val h = mutable.height.toFloat()

        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.FILL
        }

        val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        }

        for (b in bubbles) {
            val left = (b.xmin / 1000f) * w
            val top = (b.ymin / 1000f) * h
            val right = (b.xmax / 1000f) * w
            val bottom = (b.ymax / 1000f) * h

            val boxW = right - left
            val boxH = bottom - top
            if (boxW <= 8f || boxH <= 8f) continue

            val padX = boxW * 0.06f
            val padY = boxH * 0.06f
            val rect = RectF(
                max(0f, left + padX),
                max(0f, top + padY),
                min(w, right - padX),
                min(h, bottom - padY)
            )
            val radius = min(rect.width(), rect.height()) * 0.18f
            canvas.drawRoundRect(rect, radius, radius, bgPaint)

            val availW = max(10, (rect.width() * 0.90f).toInt())
            val availH = max(10, (rect.height() * 0.90f).toInt())

            var textSize = min(availH * 0.35f, max(18f, w * 0.028f)) * fontScaleMultiplier
            val minTextSize = 11f
            var staticLayout: StaticLayout

            while (true) {
                textPaint.textSize = textSize
                staticLayout = buildStaticLayout(b.translatedText, textPaint, availW)
                if (staticLayout.height <= availH || textSize <= minTextSize) {
                    break
                }
                textSize -= 1.5f
            }

            canvas.save()
            val textX = rect.left + (rect.width() - availW) / 2f
            val textY = rect.top + max(0f, (rect.height() - staticLayout.height) / 2f)
            canvas.translate(textX, textY)
            staticLayout.draw(canvas)
            canvas.restore()
        }

        return mutable
    }

    @Suppress("DEPRECATION")
    private fun buildStaticLayout(text: String, paint: TextPaint, width: Int): StaticLayout {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            StaticLayout.Builder.obtain(text, 0, text.length, paint, width)
                .setAlignment(Layout.Alignment.ALIGN_CENTER)
                .setLineSpacing(0f, 1.05f)
                .setIncludePad(false)
                .build()
        } else {
            StaticLayout(text, paint, width, Layout.Alignment.ALIGN_CENTER, 1.05f, 0f, false)
        }
    }

    private fun rerenderAllTranslatedPages() {
        if (pages.isEmpty()) return
        lifecycleScope.launch(Dispatchers.IO) {
            pages.forEachIndexed { idx, page ->
                if (page.isTranslated) {
                    val newBmp = renderBubblesOnOriginal(page.rawBytes, page.bubbles)
                    withContext(Dispatchers.Main) {
                        page.renderedBitmap?.recycle()
                        page.renderedBitmap = newBmp
                        adapter.notifyItemChanged(idx)
                    }
                }
            }
        }
    }

    private fun saveTranslatedZipToDownloads() {
        if (pages.isEmpty()) {
            Toast.makeText(this, "저장할 페이지가 없습니다.", Toast.LENGTH_SHORT).show()
            return
        }

        statusText.text = "번역본 ZIP 생성 중..."
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val outFileName = "${currentZipName}_KR.zip"
                val resolver = contentResolver
                val contentValues = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, outFileName)
                    put(MediaStore.MediaColumns.MIME_TYPE, "application/zip")
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                    }
                }

                val outUri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, contentValues)
                    ?: throw IOException("Downloads 경로 생성 실패")

                resolver.openOutputStream(outUri)?.use { os ->
                    ZipOutputStream(BufferedOutputStream(os)).use { zos ->
                        pages.forEachIndexed { index, page ->
                            val cleanName = String.format(Locale.US, "%03d.jpg", index + 1)
                            zos.putNextEntry(ZipEntry(cleanName))
                            val bmp = page.renderedBitmap
                            if (bmp != null) {
                                val baos = ByteArrayOutputStream()
                                bmp.compress(Bitmap.CompressFormat.JPEG, 92, baos)
                                zos.write(baos.toByteArray())
                            } else {
                                zos.write(page.rawBytes)
                            }
                            zos.closeEntry()
                        }
                    }
                }

                withContext(Dispatchers.Main) {
                    statusText.text = "저장 완료: Downloads/$outFileName"
                    Toast.makeText(this@MainActivity, "Downloads/$outFileName 저장 완료!", Toast.LENGTH_LONG).show()
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    statusText.text = "ZIP 저장 실패: ${e.message}"
                }
            }
        }
    }

    private fun confirmAndDeleteOriginal() {
        val uri = currentSourceUri
        if (uri == null) {
            Toast.makeText(this, "현재 열려 있는 원본 파일이 없습니다.", Toast.LENGTH_SHORT).show()
            return
        }

        AlertDialog.Builder(this)
            .setTitle("원본 ZIP 파일 삭제")
            .setMessage("번역본 저장을 완료하셨나요?\n원본 파일(${currentZipName}.zip)을 기기에서 영구 삭제합니다.")
            .setPositiveButton("삭제") { _, _ ->
                deleteOriginalZip(uri)
            }
            .setNegativeButton("취소", null)
            .show()
    }

    private fun deleteOriginalZip(uri: Uri) {
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                var deleted = false
                try {
                    deleted = android.provider.DocumentsContract.deleteDocument(contentResolver, uri)
                } catch (_: Exception) {
                }

                if (!deleted) {
                    val rows = contentResolver.delete(uri, null, null)
                    deleted = rows > 0
                }

                withContext(Dispatchers.Main) {
                    if (deleted) {
                        currentSourceUri = null
                        statusText.text = "원본 ZIP 삭제 완료 (${currentZipName}.zip)"
                        Toast.makeText(this@MainActivity, "원본 파일이 삭제되었습니다.", Toast.LENGTH_SHORT).show()
                    } else {
                        statusText.text = "원본 삭제 불가 (파일 앱에서 직접 삭제해 주세요)"
                        Toast.makeText(this@MainActivity, "선택 경로 권한 제한으로 자동 삭제가 불가합니다.", Toast.LENGTH_LONG).show()
                    }
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    statusText.text = "원본 삭제 오류: ${e.message}"
                }
            }
        }
    }

    private fun decodeSampledBitmap(bytes: ByteArray, reqMaxDim: Int): Bitmap? {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        var inSampleSize = 1
        while (opts.outWidth / inSampleSize > reqMaxDim || opts.outHeight / inSampleSize > reqMaxDim) {
            inSampleSize *= 2
        }
        val decodeOpts = BitmapFactory.Options().apply { this.inSampleSize = inSampleSize }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decodeOpts)
    }

    private fun isImageFile(name: String): Boolean {
        val lower = name.lowercase(Locale.ROOT)
        return (lower.endsWith(".jpg") || lower.endsWith(".jpeg") ||
                lower.endsWith(".png") || lower.endsWith(".webp")) &&
                !lower.contains("__macosx")
    }

    private fun naturalSortKey(str: String): String {
        return Regex("\\d+").replace(str) { it.value.padStart(10, '0') }
    }

    private fun getFileNameFromUri(uri: Uri): String? {
        contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            val nameIndex = cursor.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
            if (cursor.moveToFirst() && nameIndex >= 0) {
                return cursor.getString(nameIndex)
            }
        }
        return uri.lastPathSegment
    }

    override fun onDestroy() {
        translateJob?.cancel()
        pages.forEach { it.renderedBitmap?.recycle() }
        super.onDestroy()
    }

    inner class PageAdapter(private val items: List<MangaPage>) :
        RecyclerView.Adapter<PageAdapter.PageViewHolder>() {

        inner class PageViewHolder(val container: FrameLayout) : RecyclerView.ViewHolder(container) {
            val imageView: ZoomablePageView = ZoomablePageView(container.context)
            val overlayText: TextView = TextView(container.context).apply {
                setTextColor(Color.WHITE)
                setBackgroundColor(Color.parseColor("#99000000"))
                setPadding(24, 12, 24, 12)
                textSize = 14f
                gravity = Gravity.CENTER
            }

            init {
                container.addView(
                    imageView,
                    FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    )
                )
                container.addView(
                    overlayText,
                    FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        Gravity.CENTER
                    )
                )
            }
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): PageViewHolder {
            val frame = FrameLayout(parent.context).apply {
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
                setPadding(0, 0, 0, 8)
            }
            return PageViewHolder(frame)
        }

        override fun onBindViewHolder(holder: PageViewHolder, position: Int) {
            val item = items[position]
            val bmp = item.renderedBitmap
            if (bmp != null) {
                holder.imageView.setImageBitmap(bmp)
            } else {
                val preview = decodeSampledBitmap(item.rawBytes, 1080)
                holder.imageView.setImageBitmap(preview)
            }

            when {
                item.isTranslating -> {
                    holder.overlayText.visibility = View.VISIBLE
                    holder.overlayText.text = "번역 중... (${position + 1})"
                }
                item.errorMsg != null -> {
                    holder.overlayText.visibility = View.VISIBLE
                    holder.overlayText.text = "오류: ${item.errorMsg}"
                }
                else -> {
                    holder.overlayText.visibility = View.GONE
                }
            }
        }

        override fun getItemCount(): Int = items.size
    }

    class ZoomablePageView(context: Context) : androidx.appcompat.widget.AppCompatImageView(context) {
        private var currentScale = 1f
        private var translateX = 0f
        private var translateY = 0f
        private var lastTouchX = 0f
        private var lastTouchY = 0f

        private val scaleDetector = ScaleGestureDetector(
            context,
            object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScale(detector: ScaleGestureDetector): Boolean {
                    val prevScale = currentScale
                    currentScale = (currentScale * detector.scaleFactor).coerceIn(1f, 3.5f)
                    if (currentScale == 1f) {
                        translateX = 0f
                        translateY = 0f
                    } else if (prevScale != currentScale) {
                        clampTranslation()
                    }
                    applyTransform()
                    return true
                }
            }
        )

        init {
            adjustViewBounds = true
            scaleType = ScaleType.FIT_CENTER
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            scaleDetector.onTouchEvent(event)
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    lastTouchX = event.x
                    lastTouchY = event.y
                    parent?.requestDisallowInterceptTouchEvent(currentScale > 1f)
                }
                MotionEvent.ACTION_MOVE -> {
                    if (currentScale > 1f && !scaleDetector.isInProgress) {
                        parent?.requestDisallowInterceptTouchEvent(true)
                        translateX += (event.x - lastTouchX)
                        translateY += (event.y - lastTouchY)
                        clampTranslation()
                        applyTransform()
                    }
                    lastTouchX = event.x
                    lastTouchY = event.y
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    parent?.requestDisallowInterceptTouchEvent(false)
                }
            }
            return true
        }

        private fun clampTranslation() {
            val maxDx = (width * (currentScale - 1f)) / 2f
            val maxDy = (height * (currentScale - 1f)) / 2f
            translateX = translateX.coerceIn(-maxDx, maxDx)
            translateY = translateY.coerceIn(-maxDy, maxDy)
        }

        private fun applyTransform() {
            scaleX = currentScale
            scaleY = currentScale
            translationX = translateX
            translationY = translateY
        }
    }
}
