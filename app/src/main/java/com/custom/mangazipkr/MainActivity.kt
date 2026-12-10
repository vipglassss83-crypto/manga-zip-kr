package com.custom.mangazipkr

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.net.Uri
import android.os.Bundle
import android.widget.Button
import android.widget.ImageView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.TranslatorOptions
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.util.zip.ZipInputStream

class MainActivity : AppCompatActivity() {

    private lateinit var statusText: TextView
    private lateinit var imageView: ImageView
    private lateinit var prevBtn: Button
    private lateinit var nextBtn: Button

    private val pages = mutableListOf<Bitmap>()
    private var currentIndex = 0

    private val recognizer = TextRecognition.getClient(
        JapaneseTextRecognizerOptions.Builder().build()
    )

    private val translator = Translation.getClient(
        TranslatorOptions.Builder()
            .setSourceLanguage(TranslateLanguage.JAPANESE)
            .setTargetLanguage(TranslateLanguage.KOREAN)
            .build()
    )

    private val pickZipLauncher = registerForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        if (uri != null) {
            loadZipPages(uri)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
            setPadding(24, 32, 24, 24)
        }

        val pickBtn = Button(this).apply {
            text = "ZIP 만화 파일 선택"
            setOnClickListener { pickZipLauncher.launch("application/zip") }
        }

        statusText = TextView(this).apply {
            text = "번역 모델 준비 중..."
            setTextColor(Color.WHITE)
            setPadding(0, 16, 0, 16)
        }

        imageView = ImageView(this).apply {
            layoutParams = android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
            scaleType = ImageView.ScaleType.FIT_CENTER
        }

        val navBar = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            setPadding(0, 16, 0, 0)
        }

        prevBtn = Button(this).apply {
            text = "이전 페이지"
            layoutParams = android.widget.LinearLayout.LayoutParams(0, -2, 1f)
            setOnClickListener {
                if (currentIndex > 0) {
                    currentIndex--
                    renderCurrentPage()
                }
            }
        }

        nextBtn = Button(this).apply {
            text = "다음 페이지"
            layoutParams = android.widget.LinearLayout.LayoutParams(0, -2, 1f)
            setOnClickListener {
                if (currentIndex < pages.lastIndex) {
                    currentIndex++
                    renderCurrentPage()
                }
            }
        }

        navBar.addView(prevBtn)
        navBar.addView(nextBtn)

        root.addView(pickBtn)
        root.addView(statusText)
        root.addView(imageView)
        root.addView(navBar)
        setContentView(root)

        prepareModels()
    }

    private fun prepareModels() {
        lifecycleScope.launch {
            try {
                val conditions = DownloadConditions.Builder().build()
                translator.downloadModelIfNeeded(conditions).await()
                statusText.text = "준비 완료! ZIP 파일을 선택하세요."
            } catch (e: Exception) {
                statusText.text = "모델 다운로드 실패(인터넷 연결 확인): ${e.message}"
            }
        }
    }

    private fun loadZipPages(uri: Uri) {
        lifecycleScope.launch {
            statusText.text = "ZIP 파일 읽는 중..."
            pages.clear()
            currentIndex = 0

            val extracted = withContext(Dispatchers.IO) {
                val list = mutableListOf<Bitmap>()
                contentResolver.openInputStream(uri)?.use { input ->
                    ZipInputStream(input).use { zip ->
                        var entry = zip.nextEntry
                        while (entry != null) {
                            if (!entry.isDirectory && isImageName(entry.name)) {
                                val out = ByteArrayOutputStream()
                                val buf = ByteArray(8192)
                                var len = zip.read(buf)
                                while (len > 0) {
                                    out.write(buf, 0, len)
                                    len = zip.read(buf)
                                }
                                val bmp = BitmapFactory.decodeByteArray(out.toByteArray(), 0, out.size())
                                if (bmp != null) {
                                    list.add(bmp.copy(Bitmap.Config.ARGB_8888, true))
                                }
                            }
                            zip.closeEntry()
                            entry = zip.nextEntry
                        }
                    }
                }
                list
            }

            if (extracted.isEmpty()) {
                statusText.text = "ZIP 안에 이미지가 없습니다."
                return@launch
            }

            pages.addAll(extracted)
            renderCurrentPage()
        }
    }

    private fun isImageName(name: String): Boolean {
        val lower = name.lowercase()
        return lower.endsWith(".jpg") || lower.endsWith(".jpeg") ||
            lower.endsWith(".png") || lower.endsWith(".webp")
    }

    private fun renderCurrentPage() {
        val original = pages[currentIndex]
        imageView.setImageBitmap(original)
        statusText.text = "${currentIndex + 1} / ${pages.size} 페이지 번역 중..."

        lifecycleScope.launch {
            try {
                val resultBitmap = translateBitmap(original)
                imageView.setImageBitmap(resultBitmap)
                statusText.text = "${currentIndex + 1} / ${pages.size} 페이지 (번역 완료)"
            } catch (e: Exception) {
                statusText.text = "${currentIndex + 1} / ${pages.size} 페이지 (오류: ${e.message})"
            }
        }
    }

    private suspend fun translateBitmap(source: Bitmap): Bitmap {
        val mutable = source.copy(Bitmap.Config.ARGB_8888, true)
        val canvas = Canvas(mutable)
        val visionImage = InputImage.fromBitmap(mutable, 0)
        val visionText = recognizer.process(visionImage).await()

        val boxPaint = Paint().apply {
            color = Color.WHITE
            style = Paint.Style.FILL
        }

        val textPaint = Paint().apply {
            color = Color.BLACK
            textSize = (mutable.width * 0.026f).coerceIn(22f, 54f)
            isAntiAlias = true
        }

        for (block in visionText.textBlocks) {
            val rect = block.boundingBox ?: continue
            val rawText = block.text.replace("\n", " ").trim()
            if (rawText.isEmpty()) continue

            val translated = try {
                translator.translate(rawText).await()
            } catch (_: Exception) {
                continue
            }

            canvas.drawRect(rect, boxPaint)
            canvas.drawText(
                translated,
                (rect.left + 6).toFloat(),
                (rect.top + textPaint.textSize).toFloat(),
                textPaint
            )
        }
        return mutable
    }

    override fun onDestroy() {
        super.onDestroy()
        recognizer.close()
        translator.close()
    }
}
