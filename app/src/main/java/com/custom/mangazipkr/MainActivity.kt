package com.custom.mangazipkr

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import com.google.mlkit.vision.text.cyrillic.CyrillicTextRecognizerOptions
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipInputStream
import java.util.concurrent.Executors
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    private lateinit var statusText: TextView
    private lateinit var pageImageView: ImageView
    private lateinit var langSpinner: Spinner
    private lateinit var selectBtn: Button

    private val uiScope = CoroutineScope(Dispatchers.Main + Job())
    private val ioExecutor = Executors.newSingleThreadExecutor()

    private data class LangConfig(
        val label: String,
        val code: String,
        val mlkitLang: String
    )

    private val supportedLangs = listOf(
        LangConfig("일본어 (JA)", "ja", TranslateLanguage.JAPANESE),
        LangConfig("영어 (EN)", "en", TranslateLanguage.ENGLISH),
        LangConfig("러시아어 (RU)", "ru", TranslateLanguage.RUSSIAN),
        LangConfig("포르투갈어 (PT)", "pt", TranslateLanguage.PORTUGUESE)
    )

    private val pageFiles = mutableListOf<File>()
    private var currentBitmap: Bitmap? = null
    private var currentIndex = 0
    private var isBusy = false

    private val pickZipLauncher =
        registerForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
            if (uri != null && !isBusy) {
                importAndTranslateBook(uri)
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

        selectBtn = Button(this).apply {
            text = "ZIP 선택"
            setOnClickListener { pickZipLauncher.launch("application/zip") }
        }

        langSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@MainActivity,
                android.R.layout.simple_spinner_dropdown_item,
                supportedLangs.map { it.label }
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
            text = "언어(JA/EN/RU/PT)를 고르고 ZIP 파일을 선택하세요."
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

    private fun importAndTranslateBook(uri: Uri) {
        val langConfig = supportedLangs[langSpinner.selectedItemPosition]
        val bookName = resolveZipName(uri)
        val bookDir = File(filesDir, "manga_library/${bookName}_${langConfig.code}").apply {
            mkdirs()
        }

        pageFiles.clear()
        currentIndex = 0

        val existing = bookDir.listFiles { f -> f.isFile && isImageFile(f.name) }
            ?.sortedBy { it.name.lowercase() }
            .orEmpty()

        if (existing.isNotEmpty()) {
            pageFiles.addAll(existing)
            statusText.text = "저장된 번역본 불러옴 (${langConfig.label})"
            showPage(0)
            return
        }

        isBusy = true
        selectBtn.isEnabled = false
        statusText.text = "${langConfig.label} 번역 모델 준비 중..."

        uiScope.launch {
            var translator: Translator? = null
            var recognizer: TextRecognizer? = null
            try {
                translator = prepareTranslator(langConfig.mlkitLang)
                recognizer = createRecognizer(langConfig.code)

                statusText.text = "ZIP 압축 해제 중..."
                val extracted = withContext(Dispatchers.IO) {
                    extractImagesFromZip(uri)
                }

                if (extracted.isEmpty()) {
                    statusText.text = "ZIP 안에 이미지 파일이 없습니다."
                    pageImageView.setImageBitmap(null)
                    return@launch
                }

                for (i in extracted.indices) {
                    val (_, bytes) = extracted[i]
                    statusText.text = "${langConfig.label} OCR·번역 중 (${i + 1} / ${extracted.size})..."

                    val renderedFile = withContext(Dispatchers.IO) {
                        val raw = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return@withContext null
                        try {
                            val translatedBmp = translateBitmap(raw, recognizer, translator)
                            val outFile = File(bookDir, String.format("%04d_ko.jpg", i + 1))
                            FileOutputStream(outFile).use { fos ->
                                translatedBmp.compress(Bitmap.CompressFormat.JPEG, 88, fos)
                            }
                            if (translatedBmp != raw) translatedBmp.recycle()
                            outFile
                        } finally {
                            raw.recycle()
                        }
                    }

                    if (renderedFile != null) {
                        pageFiles.add(renderedFile)
                        if (pageFiles.size == 1) {
                            showPage(0)
                        }
                    }
                }

                if (pageFiles.isEmpty()) {
                    statusText.text = "이미지 처리에 실패했습니다."
                } else {
                    statusText.text = "${langConfig.label} 자동 번역 및 내부 저장 완료 (${pageFiles.size}장)"
                    showPage(currentIndex)
                }
            } catch (e: Exception) {
                statusText.text = "번역 오류: ${e.message ?: "처리 실패"}"
            } finally {
                recognizer?.close()
                translator?.close()
                isBusy = false
                selectBtn.isEnabled = true
            }
        }
    }

    private suspend fun prepareTranslator(sourceLang: String): Translator {
        val options = TranslatorOptions.Builder()
            .setSourceLanguage(sourceLang)
            .setTargetLanguage(TranslateLanguage.KOREAN)
            .build()
        val translator = Translation.getClient(options)
        val conditions = DownloadConditions.Builder().build()
        suspendCancellableCoroutine<Unit> { cont ->
            translator.downloadModelIfNeeded(conditions)
                .addOnSuccessListener { cont.resume(Unit) }
                .addOnFailureListener { e -> cont.resumeWithException(e) }
        }
        return translator
    }

    private fun createRecognizer(langCode: String): TextRecognizer {
        return when (langCode) {
            "ja" -> TextRecognition.getClient(JapaneseTextRecognizerOptions.Builder().build())
            "ru" -> TextRecognition.getClient(CyrillicTextRecognizerOptions.Builder().build())
            else -> TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS) // en, pt
        }
    }

    private suspend fun translateBitmap(
        source: Bitmap,
        recognizer: TextRecognizer,
        translator: Translator
    ): Bitmap {
        val inputImage = InputImage.fromBitmap(source, 0)
        val visionText = suspendCancellableCoroutine { cont ->
            recognizer.process(inputImage)
                .addOnSuccessListener { result -> cont.resume(result) }
                .addOnFailureListener { e -> cont.resumeWithException(e) }
        }

        val mutable = source.copy(Bitmap.Config.ARGB_8888, true)
        val canvas = Canvas(mutable)
        val boxPaint = Paint().apply {
            color = Color.argb(235, 255, 255, 255)
            style = Paint.Style.FILL
        }
        val borderPaint = Paint().apply {
            color = Color.argb(120, 40, 40, 40)
            style = Paint.Style.STROKE
            strokeWidth = 2f
        }
        val textPaint = Paint().apply {
            color = Color.BLACK
            isAntiAlias = true
        }

        for (block in visionText.textBlocks) {
            val rawText = block.text.trim()
            val rect: Rect? = block.boundingBox
            if (rawText.isEmpty() || rect == null || rect.width() <= 0 || rect.height() <= 0) {
                continue
            }

            val translatedText = try {
                suspendCancellableCoroutine<String> { cont ->
                    translator.translate(rawText)
                        .addOnSuccessListener { out -> cont.resume(out) }
                        .addOnFailureListener { _ -> cont.resume(rawText) }
                }
            } catch (_: Exception) {
                rawText
            }

            canvas.drawRect(rect, boxPaint)
            canvas.drawRect(rect, borderPaint)
            drawTextInRect(canvas, translatedText.trim(), rect, textPaint)
        }

        return mutable
    }

    private fun drawTextInRect(canvas: Canvas, text: String, rect: Rect, paint: Paint) {
        val pad = 4f
        val maxWidth = (rect.width() - pad * 2).coerceAtLeast(16f)
        val maxHeight = (rect.height() - pad * 2).coerceAtLeast(16f)

        var fontSize = (rect.height() * 0.45f).coerceIn(14f, 42f)
        var lines: List<String> = emptyList()

        while (fontSize >= 12f) {
            paint.textSize = fontSize
            lines = wrapLines(text, maxWidth, paint)
            val lineHeight = paint.fontSpacing
            if (lines.size * lineHeight <= maxHeight) {
                break
            }
            fontSize -= 2f
        }

        paint.textSize = fontSize
        val lineHeight = paint.fontSpacing
        var y = rect.top + pad + paint.textSize
        for (line in lines) {
            if (y > rect.bottom - pad) break
            canvas.drawText(line, rect.left + pad, y, paint)
            y += lineHeight
        }
    }

    private fun wrapLines(text: String, maxWidth: Float, paint: Paint): List<String> {
        val result = mutableListOf<String>()
        for (paragraph in text.split('\n')) {
            if (paragraph.isEmpty()) continue
            var sb = StringBuilder()
            for (ch in paragraph) {
                val candidate = sb.toString() + ch
                if (paint.measureText(candidate) <= maxWidth || sb.isEmpty()) {
                    sb.append(ch)
                } else {
                    result.add(sb.toString())
                    sb = StringBuilder().append(ch)
                }
            }
            if (sb.isNotEmpty()) {
                result.add(sb.toString())
            }
        }
        return result
    }

    private fun extractImagesFromZip(uri: Uri): List<Pair<String, ByteArray>> {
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
        return extracted.sortedBy { it.first.lowercase() }
    }

    private fun showPage(index: Int) {
        if (pageFiles.isEmpty()) return
        currentIndex = index.coerceIn(0, pageFiles.lastIndex)
        currentBitmap?.recycle()
        currentBitmap = BitmapFactory.decodeFile(pageFiles[currentIndex].absolutePath)
        pageImageView.setImageBitmap(currentBitmap)
        val langLabel = supportedLangs[langSpinner.selectedItemPosition].label
        statusText.text = "$langLabel · ${currentIndex + 1} / ${pageFiles.size} 페이지 (내부 저장됨)"
    }

    private fun resolveZipName(uri: Uri): String {
        val last = uri.lastPathSegment ?: "comic_zip"
        return last.substringAfterLast('/')
            .substringBeforeLast('.')
            .replace(Regex("[^a-zA-Z0-9가-힣_-]"), "_")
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
        ioExecutor.shutdown()
        super.onDestroy()
    }
}
