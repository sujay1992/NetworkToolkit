package com.example.networktoolkit

import android.os.Bundle
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import java.io.File

class LogViewActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_log_view)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)

        val path = intent.getStringExtra("file_path") ?: run { finish(); return }
        val file = File(path)
        supportActionBar?.title = file.name

        val content = try { file.readText() } catch (_: Exception) { "(unable to read)" }
        findViewById<TextView>(R.id.tvLogContent).text = content
    }

    override fun onSupportNavigateUp(): Boolean { finish(); return true }
}
