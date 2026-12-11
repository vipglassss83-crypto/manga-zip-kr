package com.custom.mangazipkr

import android.annotation.SuppressLint
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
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
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.ViewGroup
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlin.math.max
import kotlin.math.min

class MainActivity : AppCompatActivity() {

    companion object {
        private const val PREFS_NAME = "manga_zip_kr_prefs"
        private const val KEY_GEMINI_API = "gemini_api_key"
        private val MODEL_CANDIDATES = listOf(
            "gemini-3.5-flash-lite",
            "gemini-3.8-flash"
        )
        private const val REQUEST_DELAY_MS = 6500L
    }

    data class SpeechBubble(
        val ymin: Int,
        val xmin: Int,
        val ymax: Int,
        val xmax: Int,
        val translatedText: String
    )

    data class PageItem(
        val fileName: String,
        val originalBitmap: Bitmap,
        var bubbles: List<SpeechBubble> = emptyList(),
        var renderedBitmap: Bitmap? = null,
        var status: String = "대기 중"
    )

    private val pageList = mutableListOf<PageItem>()
    private lateinit var adapter: PageAdapter
    private lateinit var tvStatus: TextView
    private lateinit var btnSaveZip: Button

    private var fontScale = 1.0f
    private var currentJob: Job? = null
    private var currentZipName = "translated_manga.zip"
    private var lastErrorMessage: String? = null

    private val prefs by lazy {
        getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    private fun getSavedApiKey(): String {
        return prefs.getString(KEY_GEMINI_API, "")?.trim() ?: ""
    }

    private fun saveApiKey(key: String) {
        prefs.edit().putString(KEY_GEMINI_API, key.trim()).apply()
    }

    private val zipPickerLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            processZipFile(uri)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val rootLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#121212"))
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(16, 16, 16, 10)
            setBackgroundColor(Color.parseColor("#1E1E1E"))
        }

        val btnApiKey = Button(this).apply {
            text = "API키"
            setOnClickListener { showApiKeyDialog() }
        }

        val btnSelectZip = Button(this).apply {
            text = "ZIP열기"
            setOnClickListener {
                if (getSavedApiKey().isBlank()) {
                    Toast.makeText(
                        this@MainActivity,
                        "먼저 'API키' 버튼을 눌러 키를 입력해주세요!",
                        Toast.LENGTH_LONG
                    ).show()
                    showApiKeyDialog()
                    return@setOnClickListener
                }
                zipPickerLauncher.launch(arrayOf("application/zip", "application/x-zip-compressed", "*/*"))
            }
        }

        val btnFontMinus = Button(this).apply {
            text = "글씨-"
            setOnClickListener {
                fontScale = max(0.6f, fontScale - 0.1f)
                reRenderAllPages()
            }
        }

        val btnFontPlus = Button(this).apply {
            text = "글씨+"
            setOnClickListener {
                fontScale = min(2.0f, fontScale + 0.1f)
                reRenderAllPages()
            }
        }

        btnSaveZip = Button(this).apply {
            text = "ZIP저장"
            isEnabled = false
            setOnClickListener { saveTranslatedZip() }
        }

        val btnParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            setMargins(4, 0, 4, 0)
        }
        topBar.addView(btnApiKey, btnParams)
        topBar.addView(btnSelectZip, btnParams)
        topBar.addView(btnFontMinus, btnParams)
        topBar.addView(btnFontPlus, btnParams)
        topBar.addView(btnSaveZip, btnParams)

        val keyStatusText = if (getSavedApiKey().isBlank()) "API키 미등록" else "API키 등록됨"
        tvStatus = TextView(this).apply {
            text = "$keyStatusText · 말풍선내식자 · 글씨 ${String.format("%.2f", fontScale)}x"
            setTextColor(Color.parseColor("#E0E0E0"))
            textSize = 13f
            setPadding(24, 12, 24, 12)
            setBackgroundColor(Color.parseColor("#252525"))
            setOnClickListener {
                lastErrorMessage?.let { err ->
                    AlertDialog.Builder(this@MainActivity)
                        .setTitle("최근 번역 오류 상세")
                        .setMessage(err)
                        .setPositiveButton("확인", null)
                        .show()
                }
            }
        }

        val recyclerView = RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(this@MainActivity)
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        adapter = PageAdapter(pageList)
        recyclerView.adapter = adapter

        rootLayout.addView(topBar)
        rootLayout.addView(tvStatus)
        rootLayout.addView(recyclerView)

        setContentView(rootLayout)
    }

    private fun showApiKeyDialog() {
        val input = EditText(this).apply {
            hint = "AI Studio에서 복사한 API 키 붙여넣기"
            setText(getSavedApiKey())
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            setPadding(36, 28, 36, 28)
        }

        AlertDialog.Builder(this)
            .setTitle("Gemini API 키 설정")
            .setMessage("이 기기 내부에만 저장되며 GitHub에는 올라가지 않습니다.")
            .setView(input)
            .setPositiveButton("저장") { _, _ ->
                val entered = input.text.toString().trim()
                saveApiKey(entered)
                val statusLabel = if (entered.isBlank()) "API키 미등록" else "API키 등록됨"
                tvStatus.text = "$statusLabel · 글씨 ${String.format("%.2f", fontScale)}x"
                Toast.makeText(this, "API 키가 저장되었습니다.", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("취소", null)
            .show()
    }

    private fun processZipFile(uri: Uri) {
        currentJob?.cancel()
        pageList.clear()
        lastErrorMessage = null
        adapter.notifyDataSetChanged()
        btnSaveZip.isEnabled = false

        currentJob = lifecycleScope.launch(Dispatchers.IO) {
            withContext(Dispatchers.Main) {
                tvStatus.text = "ZIP 파일 압축 해제 중..."
            }

            try {
                contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                    val nameIndex = cursor.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                    if (cursor.moveToFirst() && nameIndex >= 0) {
                        val origName = cursor.getString(nameIndex)
                        currentZipName = origName.substringBeforeLast(".") + "_KR.zip"
                    }
                }

                val tempEntries = mutableListOf<Pair<String, ByteArray>>()
                contentResolver.openInputStream(uri)?.use { inputStream ->
                    ZipInputStream(inputStream).use { zis ->
                        var entry: ZipEntry? = zis.nextEntry
                        while (entry != null) {
                            if (!entry.isDirectory) {
                                val name = entry.name
                                val lower = name.lowercase()
                                if (lower.endsWith(".jpg") || lower.endsWith(".jpeg") ||
                                    lower.endsWith(".png") || lower.endsWith(".webp")
                                ) {
                                    tempEntries.add(name to zis.readBytes())
                                }
                            }
                            zis.closeEntry()
                            entry = zis.nextEntry
                        }
                    }
                }

                tempEntries.sortWith(compareBy { naturalSortKey(it.first) })

                for ((name, bytes) in tempEntries) {
                    val bmp = decodeSampledBitmap(bytes, 1400)
                    if (bmp != null) {
                        pageList.add(PageItem(fileName = name, originalBitmap = bmp))
                    }
                }

                withContext(Dispatchers.Main) {
                    adapter.notifyDataSetChanged()
                    if (pageList.isEmpty()) {
                        tvStatus.text = "ZIP 안에 이미지 파일이 없습니다."
                        return@withContext
                    }
                    btnSaveZip.isEnabled = true
                }

                var totalBubbles = 0
                for (i in pageList.indices) {
                    if (!isActive) break
                    val item = pageList[i]

                    withContext(Dispatchers.Main) {
                        tvStatus.text = "AI 번역 중 (${i + 1} / ${pageList.size}) - ${item.fileName.substringAfterLast("/")}"
                    }

                    val bubbles = requestGeminiTranslationWithRetry(item.originalBitmap)
                    totalBubbles += bubbles.size
                    item.bubbles = bubbles
                    item.renderedBitmap = renderBubblesOnBitmap(item.originalBitmap, bubbles, fontScale)
                    item.status = "완료 (${bubbles.size}개)"

                    withContext(Dispatchers.Main) {
                        adapter.notifyItemChanged(i)
                    }

                    if (i < pageList.size - 1 && isActive) {
                        delay(REQUEST_DELAY_MS)
                    }
                }

                withContext(Dispatchers.Main) {
                    val errNote = lastErrorMessage?.let { " · 오류(탭해확인): ${it.take(45)}" } ?: ""
                    tvStatus.text = "완료 (${pageList.size}장, 말풍선 ${totalBubbles}개)$errNote"
                }

            } catch (e: CancellationException) {
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    lastErrorMessage = e.stackTraceToString()
                    tvStatus.text = "오류(탭해확인): ${e.localizedMessage ?: e.javaClass.simpleName}"
                }
            }
        }
    }

    private suspend fun requestGeminiTranslationWithRetry(bitmap: Bitmap): List<SpeechBubble> {
        val errors = mutableListOf<String>()

        for (model in MODEL_CANDIDATES) {
            var attempt = 0
            while (attempt < 3) {
                try {
                    return callGeminiVisionApi(bitmap, model)
                } catch (e: RateLimitException) {
                    attempt++
                    errors.add("$model(429)")
                    withContext(Dispatchers.Main) {
                        tvStatus.text = "$model 한도 대기(15초) 후 재시도 ${attempt}/3..."
                    }
                    delay(15_000L)
                } catch (e: TemporaryServerException) {
                    attempt++
                    errors.add("$model(503)")
                    withContext(Dispatchers.Main) {
                        tvStatus.text = "$model 혼잡(503), ${attempt * 5}초 후 재시도 (${attempt}/3)..."
                    }
                    delay(attempt * 5_000L)
                } catch (e: Exception) {
                    e.printStackTrace()
                    errors.add("$model: ${e.localizedMessage ?: e.javaClass.simpleName}")
                    break
                }
            }
        }

        if (errors.isNotEmpty()) {
            lastErrorMessage = errors.joinToString("\n")
            withContext(Dispatchers.Main) {
                tvStatus.text = "폴백 실패(탭해확인): ${errors.last().take(45)}"
            }
        }
        return emptyList()
    }

    private class RateLimitException : Exception("429 Rate Limit")
    private class TemporaryServerException(msg: String) : Exception(msg)

    private fun callGeminiVisionApi(bitmap: Bitmap, modelName: String): List<SpeechBubble> {
        val apiKey = getSavedApiKey()
        if (apiKey.isBlank()) {
            throw Exception("API 키가 설정되지 않았습니다.")
        }

        val baos = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.JPEG, 85, baos)
        val base64Image = Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)

        val prompt = """
            만화 페이지의 모든 말풍선과 나레이션 대사를 찾아 자연스러운 구어체 한국어로 번역해 줘.
            직역투(~한다, ~것이다)를 피하고 만화 말투로 압축해서 써 줘.
            효과음(쾅, 쓱 등)은 제외하고 실제 대사만 추출해.
            box_2d는 [ymin, xmin, ymax, xmax] (0~1000 정수)로 글자 영역을 감싸게 잡아줘.
        """.trimIndent()

        val responseSchema = JSONObject().apply {
            put("type", "ARRAY")
            put("items", JSONObject().apply {
                put("type", "OBJECT")
                put("properties", JSONObject().apply {
                    put("box_2d", JSONObject().apply {
                        put("type", "ARRAY")
                        put("items", JSONObject().apply { put("type", "INTEGER") })
                    })
                    put("ko", JSONObject().apply { put("type", "STRING") })
                })
                put("required", JSONArray().apply {
                    put("box_2d")
                    put("ko")
                })
            })
        }

        val requestJson = JSONObject().apply {
            put("contents", JSONArray().apply {
                put(JSONObject().apply {
                    put("parts", JSONArray().apply {
                        put(JSONObject().apply {
                            put("text", prompt)
                        })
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
                put("temperature", 0.7)
                put("responseMimeType", "application/json")
                put("responseSchema", responseSchema)
            })
        }

        val endpoint = "https://generativelanguage.googleapis.com/v1beta/models/$modelName:generateContent?key=$apiKey"
        val conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            setRequestProperty("Content-Type", "application/json; charset=UTF-8")
            connectTimeout = 30_000
            readTimeout = 60_000
            doOutput = true
        }

        OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { writer ->
            writer.write(requestJson.toString())
        }

        val responseCode = conn.responseCode
        if (responseCode == 429) {
            throw RateLimitException()
        }

        val responseStream = if (responseCode in 200..299) conn.inputStream else conn.errorStream
        val responseBody = responseStream.bufferedReader(Charsets.UTF_8).use { it.readText() }

        if (responseCode == 503 || responseCode == 500 || responseCode == 502 || responseCode == 504) {
            throw TemporaryServerException("API 오류 ($responseCode): $responseBody")
        }

        if (responseCode !in 200..299) {
            throw Exception("API 오류 ($responseCode): $responseBody")
        }

        return parseGeminiResponse(responseBody)
    }

    private fun parseGeminiResponse(responseBody: String): List<SpeechBubble> {
        val result = mutableListOf<SpeechBubble>()
        val root = JSONObject(responseBody)
        val candidates = root.optJSONArray("candidates")
            ?: throw Exception("응답 candidates 없음: ${responseBody.take(300)}")
        if (candidates.length() == 0) {
            throw Exception("응답 candidates 비어있음: ${responseBody.take(300)}")
        }

        val content = candidates.getJSONObject(0).optJSONObject("content")
            ?: throw Exception("응답 content 없음: ${responseBody.take(300)}")
        val parts = content.optJSONArray("parts")
            ?: throw Exception("응답 parts 없음: ${responseBody.take(300)}")

        var rawJsonText: String? = null
        for (p in 0 until parts.length()) {
            val partObj = parts.optJSONObject(p) ?: continue
            if (partObj.optBoolean("thought", false)) continue
            val txt = partObj.optString("text", "").trim()
            if (txt.isNotEmpty()) {
                rawJsonText = txt
                break
            }
        }

        var cleaned = rawJsonText ?: throw Exception("응답 text 파트 없음: ${responseBody.take(300)}")
        if (cleaned.startsWith("```")) {
            cleaned = cleaned.removePrefix("```json").removePrefix("```").removeSuffix("```").trim()
        }

        val jsonArray = try {
            JSONArray(cleaned)
        } catch (e: Exception) {
            throw Exception("JSON 파싱 실패: ${cleaned.take(300)}")
        }

        for (i in 0 until jsonArray.length()) {
            val obj = jsonArray.optJSONObject(i) ?: continue
            val box = obj.optJSONArray("box_2d") ?: continue
            val koText = obj.optString("ko", "").trim()
            if (box.length() == 4 && koText.isNotEmpty()) {
                result.add(
                    SpeechBubble(
                        ymin = box.getInt(0).coerceIn(0, 1000),
                        xmin = box.getInt(1).coerceIn(0, 1000),
                        ymax = box.getInt(2).coerceIn(0, 1000),
                        xmax = box.getInt(3).coerceIn(0, 1000),
                        translatedText = koText
                    )
                )
            }
        }
        return result
    }

    private fun renderBubblesOnBitmap(
        source: Bitmap,
        bubbles: List<SpeechBubble>,
        scale: Float
    ): Bitmap {
        val outBitmap = source.copy(Bitmap.Config.ARGB_8888, true)
        if (bubbles.isEmpty()) return outBitmap

        val canvas = Canvas(outBitmap)
        val w = outBitmap.width.toFloat()
        val h = outBitmap.height.toFloat()

        for (b in bubbles) {
            val left = ((b.xmin / 1000f) * w).toInt().coerceIn(0, outBitmap.width - 1)
            val top = ((b.ymin / 1000f) * h).toInt().coerceIn(0, outBitmap.height - 1)
            val right = ((b.xmax / 1000f) * w).toInt().coerceIn(left + 1, outBitmap.width)
            val bottom = ((b.ymax / 1000f) * h).toInt().coerceIn(top + 1, outBitmap.height)

            val boxWidth = max(40f, (right - left).toFloat())
            val boxHeight = max(30f, (bottom - top).toFloat())

            val bgColor = sampleBubbleBackgroundColor(source, left, top, right, bottom)
            val isDarkBg = Color.luminance(bgColor) < 0.45f
            val textColor = if (isDarkBg) Color.WHITE else Color.BLACK
            val outlineColor = if (isDarkBg) Color.BLACK else Color.WHITE

            val erasePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = bgColor
                style = Paint.Style.FILL
            }
            canvas.drawRect(left.toFloat(), top.toFloat(), right.toFloat(), bottom.toFloat(), erasePaint)

            val padding = 6f
            val innerWidth = max(20, (boxWidth - padding * 2).toInt())
            val innerHeight = max(20, (boxHeight - padding * 2).toInt())

            var textSizePx = max(16f, min(boxWidth / 6.8f, boxHeight / 3.2f)) * scale
            val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                color = textColor
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                textSize = textSizePx
            }

            var staticLayout = buildStaticLayout(b.translatedText, textPaint, innerWidth)
            while (staticLayout.height > innerHeight && textSizePx > 12f) {
                textSizePx -= 2f
                textPaint.textSize = textSizePx
                staticLayout = buildStaticLayout(b.translatedText, textPaint, innerWidth)
            }

            val outlinePaint = TextPaint(textPaint).apply {
                color = outlineColor
                style = Paint.Style.STROKE
                strokeWidth = max(2.5f, textSizePx * 0.14f)
                strokeJoin = Paint.Join.ROUND
            }
            val outlineLayout = buildStaticLayout(b.translatedText, outlinePaint, innerWidth)

            canvas.save()
            val offsetY = top + padding + max(0f, (innerHeight - staticLayout.height) / 2f)
            canvas.translate(left + padding, offsetY)
            outlineLayout.draw(canvas)
            staticLayout.draw(canvas)
            canvas.restore()
        }

        return outBitmap
    }

    private fun sampleBubbleBackgroundColor(
        bmp: Bitmap,
        left: Int,
        top: Int,
        right: Int,
        bottom: Int
    ): Int {
        val samplePoints = listOf(
            Pair(left + 2, top + 2),
            Pair(right - 3, top + 2),
            Pair(left + 2, bottom - 3),
            Pair(right - 3, bottom - 3),
            Pair((left + right) / 2, top + 2),
            Pair((left + right) / 2, bottom - 3)
        )
        var bestColor = Color.WHITE
        var highestLuminance = -1f
        for ((px, py) in samplePoints) {
            val sx = px.coerceIn(0, bmp.width - 1)
            val sy = py.coerceIn(0, bmp.height - 1)
            val c = bmp.getPixel(sx, sy)
            val lum = Color.luminance(c)
            if (lum > highestLuminance) {
                highestLuminance = lum
                bestColor = c
            }
        }
        return bestColor
    }

    private fun buildStaticLayout(text: String, paint: TextPaint, width: Int): StaticLayout {
        return StaticLayout.Builder.obtain(text, 0, text.length, paint, width)
            .setAlignment(Layout.Alignment.ALIGN_CENTER)
            .setLineSpacing(0f, 1.05f)
            .setIncludePad(false)
            .build()
    }

    private fun reRenderAllPages() {
        tvStatus.text = "글씨 배율 적용 중... (${String.format("%.2f", fontScale)}x)"
        lifecycleScope.launch(Dispatchers.Default) {
            for (i in pageList.indices) {
                val item = pageList[i]
                if (item.bubbles.isNotEmpty()) {
                    item.renderedBitmap = renderBubblesOnBitmap(item.originalBitmap, item.bubbles, fontScale)
                }
            }
            withContext(Dispatchers.Main) {
                adapter.notifyDataSetChanged()
                tvStatus.text = "글씨 ${String.format("%.2f", fontScale)}x 적용 완료"
            }
        }
    }

    private fun findExistingDownloadUri(displayName: String): Uri? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
            val projection = arrayOf(MediaStore.Downloads._ID)
            val selection = "${MediaStore.MediaColumns.DISPLAY_NAME} = ? AND ${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?"
            val selectionArgs = arrayOf(displayName, "%${Environment.DIRECTORY_DOWNLOADS}%")
            contentResolver.query(collection, projection, selection, selectionArgs, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val id = cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.Downloads._ID))
                    return ContentUris.withAppendedId(collection, id)
                }
            }
        }
        return null
    }

    private fun saveTranslatedZip() {
        if (pageList.isEmpty()) return
        tvStatus.text = "ZIP 파일 저장 중..."

        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val existingUri = findExistingDownloadUri(currentZipName)
                val targetUri: Uri
                var isOverwrite = false

                if (existingUri != null) {
                    targetUri = existingUri
                    isOverwrite = true
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        val pendingValues = ContentValues().apply {
                            put(MediaStore.Downloads.IS_PENDING, 1)
                        }
                        contentResolver.update(targetUri, pendingValues, null, null)
                    }
                } else {
                    val values = ContentValues().apply {
                        put(MediaStore.Downloads.DISPLAY_NAME, currentZipName)
                        put(MediaStore.Downloads.MIME_TYPE, "application/zip")
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                            put(MediaStore.Downloads.IS_PENDING, 1)
                        }
                    }
                    targetUri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                        ?: throw Exception("저장 경로 생성 실패")
                }

                contentResolver.openOutputStream(targetUri, "wt")?.use { out ->
                    ZipOutputStream(out).use { zos ->
                        for (item in pageList) {
                            val bmpToSave = item.renderedBitmap ?: item.originalBitmap
                            val cleanName = item.fileName.substringAfterLast("/").substringBeforeLast(".") + ".jpg"
                            zos.putNextEntry(ZipEntry(cleanName))
                            bmpToSave.compress(Bitmap.CompressFormat.JPEG, 92, zos)
                            zos.closeEntry()
                        }
                    }
                } ?: throw Exception("출력 스트림 열기 실패")

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val doneValues = ContentValues().apply {
                        put(MediaStore.Downloads.IS_PENDING, 0)
                    }
                    contentResolver.update(targetUri, doneValues, null, null)
                }

                val modeText = if (isOverwrite) "덮어쓰기 완료" else "저장 완료"
                withContext(Dispatchers.Main) {
                    tvStatus.text = "$modeText: Download/$currentZipName"
                    Toast.makeText(this@MainActivity, "$modeText ($currentZipName)", Toast.LENGTH_SHORT).show()
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    tvStatus.text = "저장 오류: ${e.localizedMessage}"
                }
            }
        }
    }

    private fun decodeSampledBitmap(bytes: ByteArray, maxDim: Int): Bitmap? {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        var inSampleSize = 1
        while (opts.outWidth / inSampleSize > maxDim || opts.outHeight / inSampleSize > maxDim) {
            inSampleSize *= 2
        }
        val decodeOpts = BitmapFactory.Options().apply { this.inSampleSize = inSampleSize }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decodeOpts)
    }

    private fun naturalSortKey(str: String): String {
        return str.replace(Regex("\\d+")) { it.value.padStart(8, '0') }
    }

    @SuppressLint("ClickableViewAccessibility")
    inner class ZoomablePageView(context: Context) : androidx.appcompat.widget.AppCompatImageView(context) {
        private var scaleFactor = 1.0f
        private var lastTouchX = 0f
        private var lastTouchY = 0f
        private var isDragging = false

        private val scaleDetector = ScaleGestureDetector(
            context,
            object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScale(detector: ScaleGestureDetector): Boolean {
                    val prevScale = scaleFactor
                    scaleFactor = (scaleFactor * detector.scaleFactor).coerceIn(1.0f, 4.0f)
                    if (scaleFactor != prevScale) {
                        scaleX = scaleFactor
                        scaleY = scaleFactor
                        pivotX = detector.focusX
                        pivotY = detector.focusY
                        if (scaleFactor <= 1.01f) {
                            resetZoom()
                        }
                        parent?.requestDisallowInterceptTouchEvent(scaleFactor > 1.01f)
                    }
                    return true
                }
            }
        )

        private val doubleTapDetector = GestureDetector(
            context,
            object : GestureDetector.SimpleOnGestureListener() {
                override fun onDoubleTap(e: MotionEvent): Boolean {
                    if (scaleFactor > 1.05f) {
                        resetZoom()
                    } else {
                        scaleFactor = 2.0f
                        pivotX = e.x
                        pivotY = e.y
                        scaleX = scaleFactor
                        scaleY = scaleFactor
                        parent?.requestDisallowInterceptTouchEvent(true)
                    }
                    return true
                }
            }
        )

        fun resetZoom() {
            scaleFactor = 1.0f
            scaleX = 1.0f
            scaleY = 1.0f
            translationX = 0f
            translationY = 0f
            isDragging = false
            parent?.requestDisallowInterceptTouchEvent(false)
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            scaleDetector.onTouchEvent(event)
            doubleTapDetector.onTouchEvent(event)

            if (event.pointerCount >= 2 || scaleFactor > 1.01f) {
                parent?.requestDisallowInterceptTouchEvent(true)
            }

            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    lastTouchX = event.x
                    lastTouchY = event.y
                    isDragging = scaleFactor > 1.01f
                }
                MotionEvent.ACTION_MOVE -> {
                    if (scaleFactor > 1.01f && !scaleDetector.isInProgress) {
                        if (!isDragging) {
                            lastTouchX = event.x
                            lastTouchY = event.y
                            isDragging = true
                        }
                        val dx = event.x - lastTouchX
                        val dy = event.y - lastTouchY
                        val maxTx = (width * (scaleFactor - 1f)) / 2f
                        val maxTy = (height * (scaleFactor - 1f)) / 2f
                        translationX = (translationX + dx).coerceIn(-maxTx, maxTx)
                        translationY = (translationY + dy).coerceIn(-maxTy, maxTy)
                        lastTouchX = event.x
                        lastTouchY = event.y
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    isDragging = false
                    if (scaleFactor <= 1.01f) {
                        parent?.requestDisallowInterceptTouchEvent(false)
                    }
                }
            }
            return true
        }
    }

    inner class PageAdapter(private val items: List<PageItem>) :
        RecyclerView.Adapter<PageAdapter.PageViewHolder>() {

        inner class PageViewHolder(val imageView: ZoomablePageView) : RecyclerView.ViewHolder(imageView)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): PageViewHolder {
            val iv = ZoomablePageView(parent.context).apply {
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
                adjustViewBounds = true
                scaleType = ImageView.ScaleType.FIT_CENTER
                setPadding(0, 0, 0, 12)
            }
            return PageViewHolder(iv)
        }

        override fun onBindViewHolder(holder: PageViewHolder, position: Int) {
            holder.imageView.resetZoom()
            val item = items[position]
            holder.imageView.setImageBitmap(item.renderedBitmap ?: item.originalBitmap)
        }

        override fun getItemCount(): Int = items.size
    }
}
