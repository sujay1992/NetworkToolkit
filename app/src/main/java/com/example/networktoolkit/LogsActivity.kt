package com.example.networktoolkit

import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import java.io.File

class LogsActivity : AppCompatActivity() {

    private lateinit var adapter: LogFileAdapter
    private val files = mutableListOf<File>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_logs)
        supportActionBar?.title = "Logs"
        supportActionBar?.setDisplayHomeAsUpEnabled(true)

        val logsDir = AppLogger.getLogsDir(this)
        findViewById<TextView>(R.id.tvLogsDir).text = "Location: ${logsDir.absolutePath}"

        adapter = LogFileAdapter(files) { file ->
            val intent = Intent(this, LogViewActivity::class.java)
            intent.putExtra("file_path", file.absolutePath)
            startActivity(intent)
        }

        val rv = findViewById<RecyclerView>(R.id.logFilesList)
        rv.layoutManager = LinearLayoutManager(this)
        rv.adapter = adapter

        findViewById<Button>(R.id.btnClearLogs).setOnClickListener {
            AlertDialog.Builder(this)
                .setTitle("Delete All Logs?")
                .setMessage("This will permanently delete all log files.")
                .setPositiveButton("Delete") { _, _ ->
                    logsDir.listFiles()?.forEach { it.delete() }
                    refreshFiles()
                    Toast.makeText(this, "Logs cleared", Toast.LENGTH_SHORT).show()
                }
                .setNegativeButton("Cancel", null)
                .show()
        }
    }

    override fun onResume() {
        super.onResume()
        refreshFiles()
    }

    private fun refreshFiles() {
        files.clear()
        files.addAll(AppLogger.getLogFiles(this))
        adapter.notifyDataSetChanged()
    }

    override fun onSupportNavigateUp(): Boolean { finish(); return true }
}

class LogFileAdapter(
    private val files: List<File>,
    private val onClick: (File) -> Unit
) : RecyclerView.Adapter<LogFileAdapter.VH>() {

    class VH(view: View) : RecyclerView.ViewHolder(view) {
        val tvName: TextView = view.findViewById(R.id.tvFileName)
        val tvSize: TextView = view.findViewById(R.id.tvFileSize)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_log_file, parent, false)
        return VH(view)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val file = files[position]
        holder.tvName.text = file.name
        holder.tvSize.text = formatSize(file.length())
        holder.itemView.setOnClickListener { onClick(file) }
    }

    override fun getItemCount() = files.size

    private fun formatSize(bytes: Long): String = when {
        bytes < 1024 -> "$bytes B"
        bytes < 1024 * 1024 -> "${bytes / 1024} KB"
        else -> "${"%.1f".format(bytes / (1024.0 * 1024.0))} MB"
    }
}
