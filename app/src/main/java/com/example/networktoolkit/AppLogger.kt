package com.example.networktoolkit

import android.content.Context
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.io.PrintWriter
import java.text.SimpleDateFormat
import java.util.*
import java.util.concurrent.ConcurrentLinkedQueue

object AppLogger {

    private var writer: PrintWriter? = null
    private var currentFile: File? = null
    private val timeFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
    private val listeners = ConcurrentLinkedQueue<(String) -> Unit>()

    @Synchronized
    fun init(context: Context, tag: String) {
        val logsDir = File(context.getExternalFilesDir(null), "logs")
        logsDir.mkdirs()

        val timestamp = SimpleDateFormat("yyyy-MM-dd-HH-mm-ss", Locale.US).format(Date())
        val fileName = "${tag}_$timestamp.txt"
        currentFile = File(logsDir, fileName)

        writer = PrintWriter(FileOutputStream(currentFile!!, true), true)
        writer?.println("=== $tag started at ${Date()} ===")
    }

    @Synchronized
    fun log(tag: String, message: String) {
        val time = timeFormat.format(Date())
        val line = "[$time] [$tag] $message"

        // Write to file
        writer?.println(line)

        // Also logcat
        Log.d(tag, message)

        // Notify listeners (for live UI if needed)
        listeners.forEach { it(line) }
    }

    @Synchronized
    fun close() {
        writer?.println("=== Stopped at ${Date()} ===")
        writer?.close()
        writer = null
        currentFile = null
    }

    fun addListener(listener: (String) -> Unit) { listeners.add(listener) }
    fun removeListener(listener: (String) -> Unit) { listeners.remove(listener) }

    fun getLogFiles(context: Context): List<File> {
        val logsDir = File(context.getExternalFilesDir(null), "logs")
        if (!logsDir.exists()) return emptyList()
        return logsDir.listFiles()?.sortedByDescending { it.name } ?: emptyList()
    }

    fun getLogsDir(context: Context): File {
        val dir = File(context.getExternalFilesDir(null), "logs")
        dir.mkdirs()
        return dir
    }
}
