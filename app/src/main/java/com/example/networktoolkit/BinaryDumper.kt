package com.example.networktoolkit

import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

class BinaryDumper(
    private val dumpDir: String,
    private val hostname: String,
    connId: Long
) : TrafficDumper {
    companion object {
        const val DIRECTION_CLIENT_TO_SERVER: Byte = 0x01
        const val DIRECTION_SERVER_TO_CLIENT: Byte = 0x02
        private val fallbackCounter = AtomicLong(0)
    }

    private val output: OutputStream

    init {
        val dir = File(dumpDir)
        if (!dir.exists()) dir.mkdirs()

        val safeHost = hostname.map { ch ->
            if (ch.isLetterOrDigit() || ch == '-' || ch == '_') ch else '_'
        }.joinToString("")

        val id = if (connId > 0) connId else fallbackCounter.incrementAndGet()
        val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val file = File(dir, "${ts}_${safeHost}_$id.bin")
        output = BufferedOutputStream(FileOutputStream(file, false))
    }

    @Synchronized
    override fun write(direction: Byte, data: ByteArray, offset: Int, length: Int) {
        if (length <= 0) return
        output.write(direction.toInt())
        output.write((length ushr 24) and 0xFF)
        output.write((length ushr 16) and 0xFF)
        output.write((length ushr 8) and 0xFF)
        output.write(length and 0xFF)
        output.write(data, offset, length)
        output.flush()
    }

    @Synchronized
    override fun close() {
        runCatching { output.flush() }
        runCatching { output.close() }
    }
}
