package com.custom.mangazipkr

import android.content.ContentValues
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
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
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.concurrent.Executors
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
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
    private lateinit var fontSmallerBtn: Button
    private lateinit var fontLargerBtn: Button
    private lateinit var exportZipBtn: Button

    private val uiScope = CoroutineScope(Dispatchers.Main + Job())
    private val ioExecutor = Executors.newSingleThreadExecutor()

    private data class LangConfig(
        val label: String,
        val code: String,
        val mlkitLang: String?
    )

    private data class TranslatedBlock(
        val rect: Rect,
        val text: String
    )

    private val supportedLangs = listOf(
        LangConfig("자동 인식 (AUTO)", "auto", null),
        LangConfig("일본어 (JA)", "ja", TranslateLanguage.JAPANESE),
        LangConfig("영어 (EN)", "en", TranslateLanguage.ENGLISH),
        LangConfig("포르투갈어 (PT)", "pt", TranslateLanguage.PORTUGUESE),
        LangConfig("중국어 (ZH)", "zh", TranslateLanguage.CHINESE)
    )

    private val pageFiles = mutableListOf<File>()
    private val rawImageCache = mutableMapOf<Int, ByteArray>()
    private val translatedBlocksCache = mutableMapOf<Int, List<TranslatedBlock>>()

    private var currentBookName: String = "comic_ko"
    private var currentBitmap: Bitmap? = null
    private var currentIndex = 0
    private var fontScale = 1.0f
    private var isBusy = false

    private val imageMatrix = Matrix()
    private val matrixValues = FloatArray(9)
    private var zoomScale = 1.0f
    private val minZoom = 1.0f
    private val maxZoom = 4.0f
    private var lastPanX = 0f
    private var lastPanY = 0f
    private var isPanning = false

    private lateinit var scaleDetector: ScaleGestureDetector
    private lateinit var gestureDetector: GestureDetector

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
            setPadding(16, 16, 16, 16)
        }

        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        selectBtn = Button(this).apply {
            text = "ZIP"
            setOnClickListener { pickZipLauncher.launch("application/zip") }
        }

        langSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@MainActivity,
                android.R.layout.simple_spinner_dropdown_item,
                supportedLangs.map { it.code.uppercase() }
            )
        }

        fontSmallerBtn = Button(this).apply {
            text = "글씨-"
            setOnClickListener { changeFontScale(-0.15f) }
        }

        fontLargerBtn = Button(this).apply {
            text = "글씨+"
            setOnClickListener { changeFontScale(+0.15f) }
        }

        exportZipBtn = Button(this).apply {
            text = "ZIP저장"
            setOnClickListener { exportTranslatedZip() }
        }

        topRow.addView(selectBtn)
        topRow.addView(langSpinner)
        topRow.addView(fontSmallerBtn)
        topRow.addView(fontLargerBtn)
        topRow.addView(exportZipBtn)

        statusText = TextView(this).apply {
            text = "좌·우 이동 / 핀치 줌 · 글씨 ${String.format("%.2f", fontScale)}x"
            textSize = 13f
            setPadding(0, 8, 0, 8)
        }

        pageImageView = ImageView(this).apply {
            scaleType = ImageView.ScaleType.MATRIX
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
            post { resetZoomAndFit() }
            setOnTouchListener { _, event -> handleImageTouch(event) }
        }

        setupGestures()

        root.addView(topRow)
        root.addView(statusText)
        root.addView(pageImageView)

        setContentView(root)
    }

    private fun exportTranslatedZip() {
        if (isBusy) return
        if (pageFiles.isEmpty()) {
            statusText.text = "먼저 ZIP을 선택해 번역된 페이지가 있어야 합니다."
            return
        }

        isBusy = true
        setControlsEnabled(false)
        statusText.text = "다운로드 폴더에 덮어쓰기 저장 중..."

        uiScope.launch {
            try {
                val outZipName = "${currentBookName}_ko.zip"
                val savedLocation = withContext(Dispatchers.IO) {
                    val tempZip = File(cacheDir, outZipName)
                    ZipOutputStream(FileOutputStream(tempZip)).use { zos ->
                        val buf = ByteArray(8192)
                        pageFiles.forEachIndexed { idx, imgFile ->
                            if (!imgFile.exists()) return@forEachIndexed
                            val entryName = String.format("%04d.jpg", idx + 1)
                            zos.putNextEntry(ZipEntry(entryName))
                            FileInputStream(imgFile).use { fis ->
                                var len = fis.read(buf)
                                while (len > 0) {
                                    zos.write(buf, 0, len)
                                    len = fis.read(buf)
                                }
                            }
                            zos.closeEntry()
                        }
                    }
                    writeZipToDownloadsOverwrite(tempZip, outZipName)
                }
                statusText.text = "덮어쓰기 완료: $savedLocation"
            } catch (e: Exception) {
                statusText.text = "ZIP 저장 실패: ${e.message ?: "오류"}"
            } finally {
                isBusy = false
                setControlsEnabled(true)
            }
        }
    }

    private fun writeZipToDownloadsOverwrite(sourceZip: File, fileName: String): String {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = contentResolver
            val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
            val selection = "${MediaStore.MediaColumns.DISPLAY_NAME} = ? AND ${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?"
            val selectionArgs = arrayOf(fileName, "%${Environment.DIRECTORY_DOWNLOADS}%")

            var targetUri: Uri? = null
            resolver.query(collection, arrayOf(MediaStore.MediaColumns._ID), selection, selectionArgs, null)
                ?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val id = cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID))
                        targetUri = Uri.withAppendedPath(collection, id.toString())
                    }
                }

            if (targetUri == null) {
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                    put(MediaStore.MediaColumns.MIME_TYPE, "application/zip")
                    put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
                targetUri = resolver.insert(collection, values)
            } else {
                val updateValues = ContentValues().apply {
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
                resolver.update(targetUri!!, updateValues, null, null)
            }

            val finalUri = targetUri ?: throw IllegalStateException("다운로드 항목 생성 실패")
            resolver.openOutputStream(finalUri, "wt")?.use { out ->
                FileInputStream(sourceZip).use { input ->
                    input.copyTo(out)
                }
            } ?: throw IllegalStateException("출력 스트림 열기 실패")

            val doneValues = ContentValues().apply {
                put(MediaStore.MediaColumns.IS_PENDING, 0)
            }
            resolver.update(finalUri, doneValues, null, null)
            "Download/$fileName"
        } else {
            @Suppress("DEPRECATION")
            val downloadsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            downloadsDir.mkdirs()
            val outFile = File(downloadsDir, fileName)
            FileInputStream(sourceZip).use { input ->
                FileOutputStream(outFile, false).use { output ->
                    input.copyTo(output)
                }
            }
            outFile.absolutePath
        }
    }

    private fun setupGestures() {
        scaleDetector = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                val factor = detector.scaleFactor
                val targetZoom = (zoomScale * factor).coerceIn(minZoom, maxZoom)
                val actualFactor = targetZoom / zoomScale
                zoomScale = targetZoom
                imageMatrix.postScale(actualFactor, actualFactor, detector.focusX, detector.focusY)
                clampMatrixTranslation()
                pageImageView.imageMatrix = imageMatrix
                return true
            }
        })

        gestureDetector = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDoubleTap(e: MotionEvent): Boolean {
                resetZoomAndFit()
                return true
            }

            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                if (pageFiles.isEmpty()) return false
                val width = pageImageView.width
                if (width <= 0) return false
                if (e.x < width * 0.35f) {
                    showPage(currentIndex - 1)
                } else if (e.x > width * 0.65f) {
                    showPage(currentIndex + 1)
                }
                return true
            }
        })
    }

    private fun handleImageTouch(event: MotionEvent): Boolean {
        scaleDetector.onTouchEvent(event)
        gestureDetector.onTouchEvent(event)

        if (!scaleDetector.isInProgress) {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    lastPanX = event.x
                    lastPanY = event.y
                    isPanning = zoomScale > 1.01f
                }
                MotionEvent.ACTION_MOVE -> {
                    if (isPanning && event.pointerCount == 1) {
                        val dx = event.x - lastPanX
                        val dy = event.y - lastPanY
                        lastPanX = event.x
                        lastPanY = event.y
                        imageMatrix.postTranslate(dx, dy)
                        clampMatrixTranslation()
                        pageImageView.imageMatrix = imageMatrix
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    isPanning = false
                }
            }
        }
        return true
    }

    private fun resetZoomAndFit() {
        val drawable = pageImageView.drawable ?: return
        val viewW = pageImageView.width.toFloat()
        val viewH = pageImageView.height.toFloat()
        val bmpW = drawable.intrinsicWidth.toFloat()
        val bmpH = drawable.intrinsicHeight.toFloat()
        if (viewW <= 0f || viewH <= 0f || bmpW <= 0f || bmpH <= 0f) return

        val fitScale = minOf(viewW / bmpW, viewH / bmpH)
        val dx = (viewW - bmpW * fitScale) * 0.5f
        val dy = (viewH - bmpH * fitScale) * 0.5f

        zoomScale = 1.0f
        imageMatrix.reset()
        imageMatrix.postScale(fitScale, fitScale)
        imageMatrix.postTranslate(dx, dy)
        pageImageView.imageMatrix = imageMatrix
    }

    private fun clampMatrixTranslation() {
        val drawable = pageImageView.drawable ?: return
        val viewW = pageImageView.width.toFloat()
        val viewH = pageImageView.height.toFloat()
        val bmpW = drawable.intrinsicWidth.toFloat()
        val bmpH = drawable.intrinsicHeight.toFloat()
        if (viewW <= 0f || viewH <= 0f || bmpW <= 0f || bmpH <= 0f) return

        imageMatrix.getValues(matrixValues)
        val scaleX = matrixValues[Matrix.MSCALE_X]
        val scaleY = matrixValues[Matrix.MSCALE_Y]
        var transX = matrixValues[Matrix.MTRANS_X]
        var transY = matrixValues[Matrix.MTRANS_Y]

        val scaledW = bmpW * scaleX
        val scaledH = bmpH * scaleY

        transX = if (scaledW <= viewW) {
            (viewW - scaledW) * 0.5f
        } else {
            transX.coerceIn(viewW - scaledW, 0f)
        }

        transY = if (scaledH <= viewH) {
            (viewH - scaledH) * 0.5f
        } else {
            transY.coerceIn(viewH - scaledH, 0f)
        }

        matrixValues[Matrix.MTRANS_X] = transX
        matrixValues[Matrix.MTRANS_Y] = transY
        imageMatrix.setValues(matrixValues)
    }

    private fun setControlsEnabled(enabled: Boolean) {
        selectBtn.isEnabled = enabled
        fontSmallerBtn.isEnabled = enabled
        fontLargerBtn.isEnabled = enabled
        exportZipBtn.isEnabled = enabled
        langSpinner.isEnabled = enabled
    }

    private fun changeFontScale(delta: Float) {
        if (isBusy) return
        val nextScale = (fontScale + delta).coerceIn(0.6f, 2.2f)
        if (nextScale == fontScale) return
        fontScale = nextScale

        if (pageFiles.isEmpty()) {
            statusText.text = "현재 글씨 배율: ${String.format("%.2f", fontScale)}x"
            return
        }

        val rawBytes = rawImageCache[currentIndex]
        val blocks = translatedBlocksCache[currentIndex]
        if (rawBytes == null || blocks == null) {
            statusText.text = "원본 캐시가 없어 글씨를 다시 그릴 수 없습니다. (${String.format("%.2f", fontScale)}x)"
            return
        }

        isBusy = true
        setControlsEnabled(false)
        statusText.text = "글씨 크기(${String.format("%.2f", fontScale)}x) 적용 중..."

        uiScope.launch {
            try {
                val outFile = withContext(Dispatchers.IO) {
                    val raw = BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size)
                        ?: return@withContext null
                    try {
                        val rendered = renderTranslatedBitmap(raw, blocks, fontScale)
                        val targetFile = pageFiles[currentIndex]
                        FileOutputStream(targetFile).use { fos ->
                            rendered.compress(Bitmap.CompressFormat.JPEG, 88, fos)
                        }
                        if (rendered != raw) rendered.recycle()
                        targetFile
                    } finally {
                        raw.recycle()
                    }
                }

                if (outFile != null) {
                    showPage(currentIndex, keepZoom = true)
                } else {
                    statusText.text = "글씨 크기 적용에 실패했습니다."
                }
            } finally {
                isBusy = false
                setControlsEnabled(true)
            }
        }
    }

    private fun importAndTranslateBook(uri: Uri) {
        val langConfig = supportedLangs[langSpinner.selectedItemPosition]
        val bookName = resolveZipName(uri)
        currentBookName = "${bookName}_${langConfig.code}"
        val bookDir = File(filesDir, "manga_library/$currentBookName").apply {
            mkdirs()
        }

        pageFiles.clear()
        rawImageCache.clear()
        translatedBlocksCache.clear()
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
        setControlsEnabled(false)
        statusText.text = "${langConfig.label} 준비 중..."

        uiScope.launch {
            val translators = mutableMapOf<String, Translator>()
            val recognizers = mutableListOf<TextRecognizer>()
            try {
                val isAuto = langConfig.code == "auto"
                val fixedMlkitLang = langConfig.mlkitLang ?: TranslateLanguage.JAPANESE

                if (!isAuto) {
                    val recognizer = createRecognizerForMlkitLang(fixedMlkitLang)
                    recognizers.add(recognizer)
                    translators[fixedMlkitLang] = prepareTranslator(fixedMlkitLang)
                } else {
                    recognizers.add(TextRecognition.getClient(JapaneseTextRecognizerOptions.Builder().build()))
                    recognizers.add(TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build()))
                    recognizers.add(TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS))
                }

                statusText.text = "ZIP 압축 해제 중..."
                val extracted = withContext(Dispatchers.IO) {
                    
