package com.custom.mangazipkr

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
import android.view.Gravity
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
        private const val MODEL_NAME = "gemini-3.8-flash"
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
            text = "$keyStatusText · 글씨 ${String.format("%.2f", fontScale)}x"
            setTextColor(Color.parseColor("#E0E0E0"))
            textSize = 13f
            setPadding(24, 12, 24, 12)
            setBackgroundColor(Color.parseColor("#252525"))
        }

        val recyclerView = RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(this@MainActivity)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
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
                    val bmp = decodeSampledBitmap(bytes, 1600)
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

                for (i in pageList.indices) {
                    if (!isActive) break
                    val item = pageList[i]

                    withContext(Dispatchers.Main) {
                        tvStatus.text = "AI 번역 중 (${i + 1} / ${pageList.size}) - ${item.fileName.substringAfterLast("/")}"
                    }

                    val bubbles = requestGeminiTranslationWithRetry(item.originalBitmap)
                    item.bubbles = bubbles
                    item.renderedBitmap = renderBubblesOnBitmap(item.originalBitmap, bubbles, fontScale)
                    item.status = "완료 (${bubbles.size}개 말풍선)"

                    withContext(Dispatchers.Main) {
                        adapter.notifyItemChanged(i)
                    }

                    if (i < pageList.size - 1 && isActive) {
                        delay(REQUEST_DELAY_MS)
                    }
                }

                withContext(Dispatchers.Main) {
                    tvStatus.text = "전체 번역 완료! (${pageList.size}장) · 글씨 ${String.format("%.2f", fontScale)}x"
                }

            } catch (e: CancellationException) {
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    tvStatus.text = "오류 발생: ${e.localizedMessage}"
                }
            }
        }
    }

    private suspend fun requestGeminiTranslationWithRetry(bitmap: Bitmap): List<SpeechBubble> {
        var attempt = 0
        while (attempt < 3) {
            try {
                return callGeminiVisionApi(bitmap)
            } catch (e: RateLimitException) {
                attempt++
                withContext(Dispatchers.Main) {
                    tvStatus.text = "무료 한도 잠시 대기 중 (35초 후 재시도 ${attempt}/3)..."
                }
                delay(35_000L)
            } catch (e: Exception) {
                e.printStackTrace()
                return emptyList()
            }
        }
        return emptyList()
    }

    private class RateLimitException : Exception("429 Rate Limit")

    private fun callGeminiVisionApi(bitmap: Bitmap): List<SpeechBubble> {
        val apiKey = getSavedApiKey()
        if (apiKey.isBlank()) {
            throw Exception("API 키가 설정되지 않았습니다.")
        }

        val baos = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.JPEG, 85, baos)
        val base64Image = Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)

        val prompt = """
            너는 전문 만화 식자 및 번역가야.
            이 만화 페이지 이미지에서 대사가 들어있는 모든 말풍선과 나레이션 박스를 찾아서, 원어(러시아어, 일본어, 영어, 스페인어 등 무엇이든)를 문맥과 캐릭터 말투에 어울리는 아주 자연스러운 구어체 한국어로 번역해 줘.
            단순 의성어/의태어 배경 효과음은 제외하고 실제 읽어야 할 대사만 추출해.
            
            반드시 아래 JSON 배열 형식으로만 응답하고 다른 설명은 절대 붙이지 마.
            좌표(box_2d)는 이미지 전체 크기를 0~1000으로 정규화한 [ymin, xmin, ymax, xmax] 정수 배열이야.
            
            [
              {"box_2d": [120, 450, 260, 680], "ko": "자연스러운 한국어 번역 대사"}
            ]
        """.trimIndent()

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
                put("temperature", 0.3)
                put("responseMimeType", "application/json")
            })
        }

        val endpoint = "https://generativelanguage.googleapis.com/v1beta/models/$MODEL_NAME:generateContent?key=$apiKey"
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

        if (responseCode !in 200..299) {
            throw Exception("API 오류 ($responseCode): $responseBody")
        }

        return parseGeminiResponse(responseBody)
    }

    private fun parseGeminiResponse(responseBody: String): List<SpeechBubble> {
        val result = mutableListOf<SpeechBubble>()
        val root = JSONObject(responseBody)
        val candidates = root.optJSONArray("candidates") ?: return result
        if (candidates.length() == 0) return result

        val content = candidates.getJSONObject(0).optJSONObject("content") ?: return result
        val parts = content.optJSONArray("parts") ?: return result
        if (parts.length() == 0) return result

        var rawText = parts.getJSONObject(0).optString("text", "").trim()
        if (rawText.startsWith("```")) {
            rawText = rawText.removePrefix("```json").removePrefix("```").removeSuffix("```").trim()
        }

        val jsonArray = JSONArray(rawText)
        for (i in 0 until jsonArray.length()) {
            val obj = jsonArray.getJSONObject(i)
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

        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.FILL
        }
        val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#CCCCCC")
            style = Paint.Style.STROKE
            strokeWidth = 2f
        }

        for (b in bubbles) {
            val left = (b.xmin / 1000f) * w
            val top = (b.ymin / 1000f) * h
            val right = (b.xmax / 1000f) * w
            val bottom = (b.ymax / 1000f) * h

            val boxWidth = max(40f, right - left)
            val boxHeight = max(30f, bottom - top)

            val rect = RectF(left, top, left + boxWidth, top + boxHeight)
            canvas.drawRoundRect(rect, 14f, 14f, bgPaint)
            canvas.drawRoundRect(rect, 14f, 14f, borderPaint)

            val padding = 8f
            val innerWidth = max(20, (boxWidth - padding * 2).toInt())
            val innerHeight = max(20, (boxHeight - padding * 2).toInt())

            var textSizePx = max(16f, min(boxWidth / 7f, boxHeight / 3.5f)) * scale
            val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.BLACK
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                textSize = textSizePx
            }

            var staticLayout = buildStaticLayout(b.translatedText, textPaint, innerWidth)
            while (staticLayout.height > innerHeight && textSizePx > 12f) {
                textSizePx -= 2f
                textPaint.textSize = textSizePx
                staticLayout = buildStaticLayout(b.translatedText, textPaint, innerWidth)
            }

            canvas.save()
            val offsetY = top + padding + max(0f, (innerHeight - staticLayout.height) / 2f)
            canvas.translate(left + padding, offsetY)
            staticLayout.draw(canvas)
            canvas.restore()
        }

        return outBitmap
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

    private fun saveTranslatedZip() {
        if (pageList.isEmpty()) return
        tvStatus.text = "ZIP 파일 저장 중..."

        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, currentZipName)
                    put(MediaStore.Downloads.MIME_TYPE, "application/zip")
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                    }
                }

                val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    ?: throw Exception("저장 경로 생성 실패")

                contentResolver.openOutputStream(uri)?.use { out ->
                    ZipOutputStream(out).use { zos ->
                        for (item in pageList) {
                            val bmpToSave = item.renderedBitmap ?: item.originalBitmap
                            val cleanName = item.fileName.substringAfterLast("/").substringBeforeLast(".") + ".jpg"
                            zos.putNextEntry(ZipEntry(cleanName))
                            bmpToSave.compress(Bitmap.CompressFormat.JPEG, 92, zos)
                            zos.closeEntry()
                        }
                    }
                }

                withContext(Dispatchers.Main) {
                    tvStatus.text = "저장 완료: Download/$currentZipName"
                    Toast.makeText(this@MainActivity, "Download 폴더에 저장되었습니다!", Toast.LENGTH_SHORT).show()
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

    inner class PageAdapter(private val items: List<PageItem>) :
        RecyclerView.Adapter<PageAdapter.PageViewHolder>() {

        inner class PageViewHolder(val imageView: ImageView) : RecyclerView.ViewHolder(imageView)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): PageViewHolder {
            val iv = ImageView(parent.context).apply {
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
            val item = items[position]
            holder.imageView.setImageBitmap(item.renderedBitmap ?: item.originalBitmap)
        }

        override fun getItemCount(): Int = items.size
    }
}
