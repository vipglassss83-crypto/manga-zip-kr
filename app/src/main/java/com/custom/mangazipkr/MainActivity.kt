package com.custom.mangazipkr

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import java.io.ByteArrayOutputStream
import java.util.zip.ZipInputStream

class MainActivity : AppCompatActivity() {

    private lateinit var statusText: TextView
    private lateinit var pageImageView: ImageView
    private val pages = mutableListOf<Bitmap>()
    private var currentIndex = 0

    private val pickZipLauncher =
        registerForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
            if (uri != null) {
                loadZipImages(uri)
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 24, 24, 24)
        }

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val selectBtn = Button(this).apply {
            text = "ZIP 선택"
            setOnClickListener { pickZipLauncher.launch("application/zip") }
        }

        val prevBtn = Button(this).apply {
            text = "이전"
            setOnClickListener { showPage(currentIndex - 1) }
        }

        val nextBtn = Button(this).apply {
            text = "다음"
            setOnClickListener { showPage(currentIndex + 1) }
        }

        btnRow.addView(selectBtn)
        btnRow.addView(prevBtn)
        btnRow.addView(nextBtn)

        statusText = TextView(this).apply {
            text = "ZIP 파일을 선택하세요."
            textSize = 15f
            setPadding(0, 16, 0, 16)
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

        root.addView(btnRow)
        root.addView(statusText)
        root.addView(pageImageView)

        setContentView(root)
    }

    private fun loadZipImages(uri: Uri) {
        pages.clear()
        currentIndex = 0
        statusText.text = "ZIP 불러오는 중..."

        try {
            contentResolver.openInputStream(uri)?.use { inputStream ->
                ZipInputStream(inputStream).use { zip ->
                    val entries = mutableListOf<Pair<String, ByteArray>>()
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
                            entries.add(entry.name to out.toByteArray())
                        }
                        zip.closeEntry()
                        entry = zip.nextEntry
                    }

                    entries.sortBy { it.first.lowercase() }
                    for ((_, bytes) in entries) {
                        BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.let { bmp ->
                            pages.add(bmp)
                        }
                    }
                }
            }

            if (pages.isEmpty()) {
                statusText.text = "ZIP 안에 이미지 파일이 없습니다."
                pageImageView.setImageBitmap(null)
            } else {
                showPage(0)
            }
        } catch (e: Exception) {
            statusText.text = "오류: ${e.message ?: "ZIP 읽기 실패"}"
        }
    }

    private fun showPage(index: Int) {
        if (pages.isEmpty()) return
        currentIndex = index.coerceIn(0, pages.lastIndex)
        pageImageView.setImageBitmap(pages[currentIndex])
        statusText.text = "${currentIndex + 1} / ${pages.size} 페이지"
    }

    private fun isImageFile(name: String): Boolean {
        val lower = name.lowercase()
        return lower.endsWith(".jpg") ||
            lower.endsWith(".jpeg") ||
            lower.endsWith(".png") ||
            lower.endsWith(".webp")
    }
}
