package com.custom.mangazipkr

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.ArrayAdapter
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipInputStream

class MainActivity : AppCompatActivity() {

    private lateinit var statusText: TextView
    private lateinit var pageImageView: ImageView
    private lateinit var langSpinner: Spinner

    private val supportedLangs = listOf(
        "일본어 (JA)" to "ja",
        "영어 (EN)" to "en",
        "러시아어 (RU)" to "ru",
        "포르투갈어 (PT)" to "pt"
    )

    private val pageFiles = mutableListOf<File>()
    private var currentBitmap: Bitmap? = null
    private var currentIndex = 0
    private var currentBookDir: File? = null

    private val pickZipLauncher =
        registerForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
            if (uri != null) {
                importAndPrepareBook(uri)
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(20, 20, 20, 20)
        }

        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val selectBtn = Button(this).apply {
            text = "ZIP 선택"
            setOnClickListener { pickZipLauncher.launch("application/zip") }
        }

        langSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@MainActivity,
                android.R.layout.simple_spinner_dropdown_item,
                supportedLangs.map { it.first }
            )
        }

        val prevBtn = Button(this).apply {
            text = "이전"
            setOnClickListener { showPage(currentIndex - 1) }
        }

        val nextBtn = Button(this).apply {
            text = "다음"
            setOnClickListener { showPage(currentIndex + 1) }
        }

        topRow.addView(selectBtn)
        topRow.addView(langSpinner)
        topRow.addView(prevBtn)
        topRow.addView(nextBtn)

        statusText = TextView(this).apply {
            text = "원문 언어(JA/EN/RU/PT)를 고르고 ZIP 파일을 선택하세요."
            textSize = 14f
            setPadding(0, 12, 0, 12)
        }

        pageImageView = ImageView(this).apply {
            adjustViewBounds = true
            scaleType = ImageView.ScaleType.FIT_CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        }

        root.addView(topRow)
        root.addView(statusText)
        root.addView(pageImageView)

        setContentView(root)
    }

    private fun importAndPrepareBook(uri: Uri) {
        pageFiles.clear()
        currentIndex = 0
        val selectedLangCode = supportedLangs[langSpinner.selectedItemPosition].second
        val bookName = resolveZipName(uri)
        val bookDir = File(filesDir, "manga_library/${bookName}_${selectedLangCode}").apply {
            mkdirs()
        }
        currentBookDir = bookDir

        val existingSaved = bookDir.listFiles { f -> f.isFile && isImageFile(f.name) }
            ?.sortedBy { it.name.lowercase() }
            .orEmpty()

        if (existingSaved.isNotEmpty()) {
            pageFiles.addAll(existingSaved)
            statusText.text = "저장된 번역본 불러옴 (${selectedLangCode.uppercase()})"
            showPage(0)
            return
        }

        statusText.text = "ZIP 압축 해제 및 자동 저장 중 (${selectedLangCode.uppercase()})..."

        try {
            val extracted = mutableListOf<Pair<String, ByteArray>>()
            contentResolver.openInputStream(uri)?.use { inputStream ->
                ZipInputStream(inputStream).use { zip ->
                    var entry = zip.nextEntry
                    while (entry != null) {
                        if (!entry.isDirectory && isImageFile(entry.name)) {
                            val out = ByteArrayOutputStream()
                            val buf = ByteArray(8192)
                            var len = zip.read(buf)
                            while (len > 0) {
                                out.write(buf, 0, len)
                                len = zip.read(buf)
                            }
                            extracted.add(entry.name to out.toByteArray())
                        }
                        zip.closeEntry()
                        entry = zip.nextEntry
                    }
                }
            }

            extracted.sortBy { it.first.lowercase() }

            if (extracted.isEmpty()) {
                statusText.text = "ZIP 안에 이미지 파일이 없습니다."
                pageImageView.setImageBitmap(null)
                return
            }

            extracted.forEachIndexed { idx, (_, bytes) ->
                val rawBitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                if (rawBitmap != null) {
                    val processedBitmap = applyAutoTranslatePlaceholder(rawBitmap, selectedLangCode)
                    val outFile = File(bookDir, String.format("%04d_ko.jpg", idx + 1))
                    FileOutputStream(outFile).use { fos ->
                        processedBitmap.compress(Bitmap.CompressFormat.JPEG, 88, fos)
                    }
                    pageFiles.add(outFile)
                    if (processedBitmap != rawBitmap) {
                        processedBitmap.recycle()
                    }
                    rawBitmap.recycle()
                }
            }

            if (pageFiles.isEmpty()) {
                statusText.text = "이미지 디코딩에 실패했습니다."
            } else {
                showPage(0)
            }
        } catch (e: Exception) {
            statusText.text = "오류: ${e.message ?: "처리 실패"}"
        }
    }

    private fun applyAutoTranslatePlaceholder(source: Bitmap, langCode: String): Bitmap {
        // 다음 단계에서 OCR + 번역 결과 텍스트를 실제 말풍선/영역에 합성하도록 연결할 지점
        val mutable = source.copy(Bitmap.Config.ARGB_8888, true)
        val canvas = Canvas(mutable)
        val barHeight = (mutable.height * 0.04f).coerceAtLeast(36f)
        val bgPaint = Paint().apply {
            color = Color.argb(190, 20, 20, 20)
        }
        val textPaint = Paint().apply {
            color = Color.WHITE
            textSize = (barHeight * 0.55f).coerceAtLeast(20f)
            isAntiAlias = true
        }
        canvas.drawRect(0f, 0f, mutable.width.toFloat(), barHeight, bgPaint)
        canvas.drawText(
            "[$langCode -> KO] 저장 완료",
            18f,
            barHeight * 0.7f,
            textPaint
        )
        return mutable
    }

    private fun showPage(index: Int) {
        if (pageFiles.isEmpty()) return
        currentIndex = index.coerceIn(0, pageFiles.lastIndex)
        currentBitmap?.recycle()
        currentBitmap = BitmapFactory.decodeFile(pageFiles[currentIndex].absolutePath)
        pageImageView.setImageBitmap(currentBitmap)
        val langLabel = supportedLangs[langSpinner.selectedItemPosition].first
        statusText.text = "$langLabel · ${currentIndex + 1} / ${pageFiles.size} 페이지 (내부 저장됨)"
    }

    private fun resolveZipName(uri: Uri): String {
        val last = uri.lastPathSegment ?: "comic_zip"
        return last.substringAfterLast('/').substringBeforeLast('.').replace(Regex("[^a-zA-Z0-9가-힣_-]"), "_")
    }

    private fun isImageFile(name: String): Boolean {
        val lower = name.lowercase()
        return !lower.contains("__macosx") &&
            (lower.endsWith(".jpg") ||
                lower.endsWith(".jpeg") ||
                lower.endsWith(".png") ||
                lower.endsWith(".webp"))
    }

    override fun onDestroy() {
        currentBitmap?.recycle()
        super.onDestroy()
    }
}
