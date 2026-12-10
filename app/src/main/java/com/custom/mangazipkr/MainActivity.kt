package com.custom.mangazipkr

import android.os.Bundle
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity

class MainActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val textView = TextView(this).apply {
            text = "MangaZipKR 준비 완료"
            textSize = 20f
        }
        setContentView(textView)
    }
}
