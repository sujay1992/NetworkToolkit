package com.example.networktoolkit

import android.app.*
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import java.io.*
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.*
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

class FileServerService : Service() {

    companion object {
        const val TAG = "FileServer"
        const val CHANNEL_ID = "file_server_channel"
        const val NOTIFICATION_ID = 1004
        const val ACTION_STOP = "com.example.networktoolkit.STOP_FILE_SERVER"

        private val running = AtomicBoolean(false)
        fun isRunning() = running.get()

        fun sanitizePath(path: String): String? {
            val segments = path.split("/").filter { it.isNotEmpty() && it != "." }
            val resolved = mutableListOf<String>()
            for (seg in segments) {
                if (seg == "..") {
                    if (resolved.isEmpty()) return null
                    resolved.removeAt(resolved.size - 1)
                } else {
                    if (seg.contains('\u0000') || seg.contains('\\')) return null
                    resolved.add(seg)
                }
            }
            return resolved.joinToString("/")
        }
    }

    private var serverSocket: ServerSocket? = null
    private var executor: ExecutorService? = null
    private var acceptThread: Thread? = null
    private var uploadManager: UploadManager? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }

        val prefs = getSharedPreferences("file_server", Context.MODE_PRIVATE)
        val listenAddr = prefs.getString("listen_addr", "0.0.0.0") ?: "0.0.0.0"
        val listenPort = prefs.getString("listen_port", "8080")?.toIntOrNull() ?: 8080

        // Load storage roots from JSON
        val storageRoots = mutableListOf<StorageRoot>()
        val storageJson = prefs.getString("storage_entries", null)
        if (storageJson != null) {
            try {
                val arr = org.json.JSONArray(storageJson)
                for (i in 0 until arr.length()) {
                    val obj = arr.getJSONObject(i)
                    storageRoots.add(StorageRoot(obj.getString("name"), obj.getString("path")))
                }
            } catch (_: Exception) {}
        }
        if (storageRoots.isEmpty()) {
            storageRoots.add(StorageRoot("InternalStorage",
                android.os.Environment.getExternalStorageDirectory().absolutePath))
        }

        val maxUploadSize = prefs.getString("max_upload_size", "104857600")?.toLongOrNull() ?: 104857600L
        val maxThreads = prefs.getString("max_threads", "100")?.toIntOrNull() ?: 100
        val maxParallelUploadsRaw = prefs.getString("max_parallel_uploads", "0")?.toIntOrNull() ?: 0
        val maxParallelUploads = if (maxParallelUploadsRaw <= 0) 4 else maxParallelUploadsRaw
        val uploadChunkSize = prefs.getString("upload_chunk_size", "1048576")?.toIntOrNull() ?: 1048576
        val uploadEnabled = prefs.getBoolean("upload_enabled", true)
        val directoryListing = prefs.getBoolean("directory_listing", true)
        val logging = prefs.getBoolean("logging", true)
        val excludePatterns = prefs.getString("exclude_patterns", "")
            ?.split(",")?.map { it.trim() }?.filter { it.isNotEmpty() } ?: emptyList()

        val settings = Settings(
            listenAddr, listenPort, storageRoots, uploadEnabled,
            maxUploadSize, maxThreads, maxParallelUploads, uploadChunkSize,
            directoryListing, logging, excludePatterns
        )

        // Ensure all storage roots exist
        for (root in storageRoots) {
            val dir = File(root.path)
            if (!dir.exists()) dir.mkdirs()
        }

        startForeground(NOTIFICATION_ID, buildNotification(listenPort))
        running.set(true)

        if (logging) AppLogger.init(this, TAG)
        uploadManager = UploadManager(storageRoots, maxUploadSize, uploadChunkSize)

        executor = Executors.newFixedThreadPool(maxThreads)

        acceptThread = Thread {
            try {
                serverSocket = ServerSocket()
                serverSocket!!.reuseAddress = true
                serverSocket!!.bind(InetSocketAddress(listenAddr, listenPort))
                if (logging) AppLogger.log(TAG, "File server listening on $listenAddr:$listenPort, roots=${storageRoots.map { it.name }}")

                while (running.get()) {
                    val client = try { serverSocket!!.accept() } catch (e: IOException) { break }
                    executor?.submit {
                        handleClient(client, settings)
                    }
                }
            } catch (e: Exception) {
                if (logging) AppLogger.log(TAG, "ERROR Server: ${e.message}")
            } finally {
                running.set(false)
                stopSelf()
            }
        }
        acceptThread!!.start()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        running.set(false)
        try { serverSocket?.close() } catch (_: Exception) {}
        executor?.shutdownNow()
        uploadManager?.shutdown()
        AppLogger.log(TAG, "File server stopped")
        super.onDestroy()
    }

    // =========================================================================
    // Client handling
    // =========================================================================

    private fun handleClient(client: Socket, settings: Settings) {
        try {
            client.soTimeout = 30000
            val input = BufferedInputStream(client.getInputStream())
            val output = BufferedOutputStream(client.getOutputStream())

            val headerBytes = readHttpHeaders(input) ?: run {
                sendError(output, 400, "Bad Request")
                return
            }
            val headerStr = String(headerBytes)
            val request = parseHttpRequest(headerStr) ?: run {
                sendError(output, 400, "Bad Request")
                return
            }

            if (settings.logging) AppLogger.log(TAG, "${request.method} ${request.path}")

            // Route the request
            when {
                // Upload routes
                settings.uploadEnabled && request.method == "GET" && request.path == "/upload" -> {
                    sendHtml(output, 200, getUploadPageHtml())
                }
                settings.uploadEnabled && request.method == "POST" && request.path == "/upload/init" -> {
                    handleUploadInit(input, output, request, headerBytes, settings)
                }
                settings.uploadEnabled && request.method == "POST" && request.path == "/upload/file" -> {
                    handleUploadFile(input, output, request, headerBytes, settings)
                }
                settings.uploadEnabled && request.method == "POST" && request.path == "/upload/complete" -> {
                    handleUploadComplete(input, output, request, headerBytes)
                }
                settings.uploadEnabled && request.method == "POST" && request.path == "/upload/complete-file" -> {
                    handleUploadCompleteFile(input, output, request, headerBytes)
                }
                settings.uploadEnabled && request.method == "POST" && request.path == "/upload/cancel" -> {
                    handleUploadCancel(input, output, request, headerBytes)
                }
                // API endpoints
                request.method == "GET" && request.path == "/api/config" -> {
                    sendJson(output, 200, """{"max_parallel_uploads":${settings.maxParallelUploads}}""")
                }
                request.method == "GET" && request.path == "/api/list" -> {
                    handleApiList(output, request, settings)
                }
                // File serving
                request.method == "GET" || request.method == "HEAD" -> {
                    handleFileServing(output, request, settings)
                }
                else -> sendError(output, 405, "Method Not Allowed")
            }
        } catch (e: Exception) {
            if (settings.logging) AppLogger.log(TAG, "ERROR client: ${e.message}")
        } finally {
            try { client.close() } catch (_: Exception) {}
        }
    }

    // =========================================================================
    // File Serving
    // =========================================================================

    private fun resolveStoragePath(urlPath: String, settings: Settings): Pair<StorageRoot, File>? {
        // urlPath is already sanitized (no leading slash), e.g. "InternalStorage/sub/file.txt"
        if (urlPath.isEmpty()) return null // root level = virtual
        val firstSeg = urlPath.substringBefore("/")
        val rest = urlPath.substringAfter("/", "")
        val root = settings.storageRoots.find { it.name == firstSeg } ?: return null
        val file = if (rest.isEmpty()) File(root.path) else File(root.path, rest)
        return Pair(root, file)
    }

    private fun handleFileServing(output: BufferedOutputStream, request: HttpRequest, settings: Settings) {
        val safePath = sanitizePath(request.path)
        if (safePath == null) {
            sendError(output, 400, "Bad Request")
            return
        }

        // Virtual root: show storage list
        if (safePath.isEmpty()) {
            if (!request.path.endsWith("/")) {
                sendRedirect(output, request.path + "/")
                return
            }
            if (settings.uploadEnabled) {
                sendHtml(output, 200, getUploadPageHtml())
            } else {
                serveVirtualRoot(output, settings)
            }
            return
        }

        val resolved = resolveStoragePath(safePath, settings)
        if (resolved == null) {
            sendError(output, 404, "Not Found")
            return
        }

        val (root, fsPath) = resolved
        if (!fsPath.exists()) {
            sendError(output, 404, "Not Found")
            return
        }

        if (fsPath.isDirectory) {
            if (!request.path.endsWith("/")) {
                sendRedirect(output, request.path + "/")
                return
            }
            val indexFile = File(fsPath, "index.html")
            if (indexFile.exists()) {
                serveFile(output, indexFile, request.method == "HEAD")
            } else if (settings.uploadEnabled) {
                // SPA includes both file browser and upload panel at bottom
                sendHtml(output, 200, getUploadPageHtml())
            } else if (settings.directoryListing) {
                serveDirListing(output, request.path, fsPath, settings)
            } else {
                sendError(output, 403, "Forbidden")
            }
        } else {
            serveFile(output, fsPath, request.method == "HEAD")
        }
    }

    private fun serveVirtualRoot(output: BufferedOutputStream, settings: Settings) {
        if (!settings.directoryListing) {
            sendError(output, 403, "Forbidden")
            return
        }
        val html = buildString {
            append("<!DOCTYPE html><html><head><meta charset=\"utf-8\">")
            append("<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">")
            append("<title>File Server</title>")
            append("<style>body{font-family:monospace;margin:20px}table{border-collapse:collapse;width:100%}")
            append("th,td{text-align:left;padding:4px 12px}th{border-bottom:2px solid #333}")
            append("tr:hover{background:#f0f0f0}a{text-decoration:none;color:#0366d6}.sz{text-align:right}</style>")
            append("</head><body><h1>Storage</h1>")
            if (settings.uploadEnabled) {
                append("<p><a href=\"/upload\" style=\"display:inline-block;padding:8px 16px;background:#0366d6;color:#fff;border-radius:4px;text-decoration:none\">")
                append("&#8593; Upload Files</a></p>")
            }
            append("<table><tr><th>Name</th><th class=\"sz\">Size</th><th>Path</th></tr>")
            for (root in settings.storageRoots) {
                val encodedName = java.net.URLEncoder.encode(root.name, "UTF-8").replace("+", "%20")
                append("<tr><td><a href=\"/$encodedName/\">${root.name}/</a></td>")
                append("<td class=\"sz\">-</td>")
                append("<td>${root.path}</td></tr>")
            }
            append("</table></body></html>")
        }
        sendHtml(output, 200, html)
    }

    private fun serveFile(output: BufferedOutputStream, file: File, headOnly: Boolean) {
        val mime = getMimeType(file.name)
        val size = file.length()
        sendHeaders(output, 200, "OK", mime, size)
        if (headOnly) { output.flush(); return }

        FileInputStream(file).use { fis ->
            val buf = ByteArray(65536)
            var n: Int
            while (fis.read(buf).also { n = it } > 0) {
                output.write(buf, 0, n)
            }
        }
        output.flush()
    }

    private fun serveDirListing(output: BufferedOutputStream, urlPath: String, dir: File, settings: Settings) {
        val entries = dir.listFiles()?.filter { f ->
            settings.excludePatterns.none { pat -> wildcardMatch(pat, f.name) }
        }?.sortedWith(compareBy({ !it.isDirectory }, { it.name.lowercase() })) ?: emptyList()

        val html = buildString {
            append("<!DOCTYPE html><html><head><meta charset=\"utf-8\">")
            append("<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">")
            append("<title>Index of $urlPath</title>")
            append("<style>body{font-family:monospace;margin:20px}table{border-collapse:collapse;width:100%}")
            append("th,td{text-align:left;padding:4px 12px}th{border-bottom:2px solid #333}")
            append("tr:hover{background:#f0f0f0}a{text-decoration:none;color:#0366d6}.sz{text-align:right}</style>")
            append("</head><body><h1>Index of $urlPath</h1>")

            append("<table><tr><th>Name</th><th class=\"sz\">Size</th><th>Modified</th></tr>")
            if (urlPath != "/") {
                append("<tr><td><a href=\"../\">..</a></td><td></td><td></td></tr>")
            }
            val sdf = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
            for (f in entries) {
                val link = URLEncoder.encode(f.name, "UTF-8").replace("+", "%20") +
                    if (f.isDirectory) "/" else ""
                append("<tr><td><a href=\"$link\">${f.name}${if (f.isDirectory) "/" else ""}</a></td>")
                append("<td class=\"sz\">${if (f.isDirectory) "-" else formatSize(f.length())}</td>")
                append("<td>${sdf.format(Date(f.lastModified()))}</td></tr>")
            }
            append("</table></body></html>")
        }
        sendHtml(output, 200, html)
    }

    // =========================================================================
    // Upload Handlers
    // =========================================================================

    private fun handleUploadInit(input: BufferedInputStream, output: BufferedOutputStream,
                                  request: HttpRequest, headerBytes: ByteArray, settings: Settings) {
        val body = readRequestBody(input, request, headerBytes)
        if (body == null) { sendError(output, 400, "Bad Request"); return }
        val json = String(body)

        // Parse JSON: { "target_dir": "/sub", "files": [{name, size, path}] }
        val targetDir = URLDecoder.decode(extractJsonString(json, "target_dir") ?: "/", "UTF-8")
        val files = extractJsonFileArray(json)
        if (files.isEmpty()) { sendJson(output, 400, """{"error":"no files"}"""); return }

        // Validate sizes
        for (f in files) {
            if (f.size > settings.maxUploadSize) {
                sendJson(output, 413, """{"error":"file too large: ${f.name}"}""")
                return
            }
        }

        val result = uploadManager!!.batchInit(files, targetDir)
        if (result == null) { sendJson(output, 400, """{"error":"invalid target directory"}"""); return }
        // Build response
        val resp = buildString {
            append("""{"batch_id":"${result.batchId}","files":[""")
            result.files.forEachIndexed { i, fr ->
                if (i > 0) append(",")
                append("""{"upload_id":"${fr.uploadId}","resume_offset":${fr.resumeOffset}}""")
            }
            append("]}")
        }
        sendJson(output, 200, resp)
    }

    private fun handleUploadFile(input: BufferedInputStream, output: BufferedOutputStream,
                                  request: HttpRequest, headerBytes: ByteArray, settings: Settings) {
        val uploadId = request.headers["x-upload-id"]
        val offset = request.headers["x-offset"]?.toLongOrNull() ?: 0L
        if (uploadId == null) { sendJson(output, 400, """{"error":"missing X-Upload-Id"}"""); return }

        val contentLength = request.contentLength
        // Allow 0-byte upload (file already fully uploaded, resume_offset == size)
        if (contentLength == 0L) { sendJson(output, 200, """{"ok":true}"""); return }
        if (contentLength < 0) { sendJson(output, 400, """{"error":"missing content-length"}"""); return }

        val headerEndIdx = findHeaderEnd(headerBytes)
        val bodyAlready = headerBytes.copyOfRange(headerEndIdx, headerBytes.size)

        val success = uploadManager!!.writeChunkStreaming(uploadId, offset, bodyAlready, input,
            contentLength.toInt() - bodyAlready.size)
        if (success) sendJson(output, 200, """{"ok":true}""")
        else sendJson(output, 500, """{"error":"write failed"}""")
    }

    private fun handleUploadComplete(input: BufferedInputStream, output: BufferedOutputStream,
                                      request: HttpRequest, headerBytes: ByteArray) {
        val body = readRequestBody(input, request, headerBytes)
        if (body == null) { sendError(output, 400, "Bad Request"); return }
        val json = String(body)
        val batchId = extractJsonString(json, "batch_id")
        if (batchId == null) { sendJson(output, 400, """{"error":"missing batch_id"}"""); return }

        if (uploadManager!!.batchComplete(batchId)) sendJson(output, 200, """{"ok":true}""")
        else sendJson(output, 500, """{"error":"batch complete failed"}""")
    }

    private fun handleUploadCompleteFile(input: BufferedInputStream, output: BufferedOutputStream,
                                          request: HttpRequest, headerBytes: ByteArray) {
        val body = readRequestBody(input, request, headerBytes)
        if (body == null) { sendError(output, 400, "Bad Request"); return }
        val json = String(body)
        val uploadId = extractJsonString(json, "upload_id")
        if (uploadId == null) { sendJson(output, 400, """{"error":"missing upload_id"}"""); return }

        if (uploadManager!!.completeFile(uploadId)) {
            uploadManager!!.removeCompleted(uploadId)
            sendJson(output, 200, """{"ok":true}""")
        } else {
            sendJson(output, 500, """{"error":"complete-file failed"}""")
        }
    }

    private fun handleUploadCancel(input: BufferedInputStream, output: BufferedOutputStream,
                                    request: HttpRequest, headerBytes: ByteArray) {
        val body = readRequestBody(input, request, headerBytes)
        if (body == null) { sendError(output, 400, "Bad Request"); return }
        val json = String(body)
        val uploadId = extractJsonString(json, "upload_id")
        if (uploadId == null) { sendJson(output, 400, """{"error":"missing upload_id"}"""); return }

        if (uploadManager!!.cancel(uploadId)) sendJson(output, 200, """{"ok":true}""")
        else sendJson(output, 404, """{"error":"upload not found"}""")
    }

    // =========================================================================
    // API: /api/list
    // =========================================================================

    private fun handleApiList(output: BufferedOutputStream, request: HttpRequest, settings: Settings) {
        val pathParam = request.queryParams["path"] ?: "/"
        val safePath = sanitizePath(pathParam)
        if (safePath == null) { sendJson(output, 400, "[]"); return }

        // Virtual root: list storage names as directories
        if (safePath.isEmpty()) {
            val json = buildString {
                append("[")
                settings.storageRoots.forEachIndexed { i, root ->
                    if (i > 0) append(",")
                    val escapedName = root.name.replace("\\", "\\\\").replace("\"", "\\\"")
                    append("""{"name":"$escapedName","is_dir":true,"size":0,"modified":""}""")
                }
                append("]")
            }
            sendJson(output, 200, json)
            return
        }

        val resolved = resolveStoragePath(safePath, settings)
        if (resolved == null) { sendJson(output, 404, "[]"); return }
        val (_, dir) = resolved
        if (!dir.exists() || !dir.isDirectory) { sendJson(output, 404, "[]"); return }

        val entries = dir.listFiles()?.filter { f ->
            settings.excludePatterns.none { pat -> wildcardMatch(pat, f.name) }
        }?.sortedWith(compareBy({ !it.isDirectory }, { it.name.lowercase() })) ?: emptyList()

        val sdf = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
        val json = buildString {
            append("[")
            entries.forEachIndexed { i, f ->
                if (i > 0) append(",")
                val escapedName = f.name.replace("\\", "\\\\").replace("\"", "\\\"")
                append("""{"name":"$escapedName","is_dir":${f.isDirectory},"size":${f.length()},"modified":"${sdf.format(Date(f.lastModified()))}"}""")
            }
            append("]")
        }
        sendJson(output, 200, json)
    }

    // =========================================================================
    // HTTP Parsing
    // =========================================================================

    data class HttpRequest(
        val method: String,
        val path: String,
        val query: String,
        val headers: Map<String, String>,
        val contentLength: Long,
        val queryParams: Map<String, String>
    )

    private fun readHttpHeaders(input: BufferedInputStream): ByteArray? {
        val buffer = ByteArrayOutputStream(4096)
        var prev = 0
        var count = 0
        while (count < 8192) {
            val b = input.read()
            if (b == -1) return if (buffer.size() > 0) buffer.toByteArray() else null
            buffer.write(b)
            count++
            // Detect \r\n\r\n
            if (buffer.size() >= 4) {
                val arr = buffer.toByteArray()
                val sz = arr.size
                if (sz >= 4 && arr[sz-4] == '\r'.code.toByte() && arr[sz-3] == '\n'.code.toByte()
                    && arr[sz-2] == '\r'.code.toByte() && arr[sz-1] == '\n'.code.toByte()) {
                    return arr
                }
            }
        }
        return buffer.toByteArray() // headers too large but return what we have
    }

    private fun parseHttpRequest(headerStr: String): HttpRequest? {
        val lines = headerStr.split("\r\n")
        if (lines.isEmpty()) return null
        val parts = lines[0].split(" ")
        if (parts.size < 3) return null

        val method = parts[0]
        val rawUri = parts[1]
        val qIdx = rawUri.indexOf('?')
        val path = if (qIdx >= 0) URLDecoder.decode(rawUri.substring(0, qIdx), "UTF-8")
                   else URLDecoder.decode(rawUri, "UTF-8")
        val query = if (qIdx >= 0) rawUri.substring(qIdx + 1) else ""

        val headers = mutableMapOf<String, String>()
        for (i in 1 until lines.size) {
            val line = lines[i]
            if (line.isEmpty()) break
            val colonIdx = line.indexOf(':')
            if (colonIdx > 0) {
                headers[line.substring(0, colonIdx).trim().lowercase()] =
                    line.substring(colonIdx + 1).trim()
            }
        }

        val contentLength = headers["content-length"]?.toLongOrNull() ?: -1L

        // Parse query params
        val queryParams = mutableMapOf<String, String>()
        if (query.isNotEmpty()) {
            query.split("&").forEach { param ->
                val eqIdx = param.indexOf('=')
                if (eqIdx > 0) {
                    queryParams[URLDecoder.decode(param.substring(0, eqIdx), "UTF-8")] =
                        URLDecoder.decode(param.substring(eqIdx + 1), "UTF-8")
                }
            }
        }

        return HttpRequest(method, path, query, headers, contentLength, queryParams)
    }

    private fun readRequestBody(input: BufferedInputStream, request: HttpRequest, headerBytes: ByteArray): ByteArray? {
        if (request.contentLength <= 0) return ByteArray(0)
        val headerEndIdx = findHeaderEnd(headerBytes)
        val bodyAlready = headerBytes.copyOfRange(headerEndIdx, headerBytes.size)
        val remaining = request.contentLength.toInt() - bodyAlready.size
        if (remaining <= 0) return bodyAlready

        val fullBody = ByteArrayOutputStream(request.contentLength.toInt())
        fullBody.write(bodyAlready)
        val buf = ByteArray(8192)
        var left = remaining
        while (left > 0) {
            val n = input.read(buf, 0, minOf(buf.size, left))
            if (n <= 0) break
            fullBody.write(buf, 0, n)
            left -= n
        }
        return fullBody.toByteArray()
    }

    private fun findHeaderEnd(data: ByteArray): Int {
        for (i in 0 until data.size - 3) {
            if (data[i] == '\r'.code.toByte() && data[i+1] == '\n'.code.toByte()
                && data[i+2] == '\r'.code.toByte() && data[i+3] == '\n'.code.toByte()) {
                return i + 4
            }
        }
        return data.size
    }

    // =========================================================================
    // HTTP Responses
    // =========================================================================

    private fun sendHeaders(output: BufferedOutputStream, code: Int, reason: String,
                            contentType: String, contentLength: Long) {
        val hdr = "HTTP/1.1 $code $reason\r\n" +
            "Content-Type: $contentType\r\n" +
            "Content-Length: $contentLength\r\n" +
            "Connection: close\r\n\r\n"
        output.write(hdr.toByteArray())
    }

    private fun sendError(output: BufferedOutputStream, code: Int, reason: String) {
        val body = "<html><body><h1>$code $reason</h1></body></html>"
        sendHeaders(output, code, reason, "text/html; charset=utf-8", body.length.toLong())
        output.write(body.toByteArray())
        output.flush()
    }

    private fun sendHtml(output: BufferedOutputStream, code: Int, html: String) {
        val bytes = html.toByteArray(Charsets.UTF_8)
        sendHeaders(output, code, "OK", "text/html; charset=utf-8", bytes.size.toLong())
        output.write(bytes)
        output.flush()
    }

    private fun sendJson(output: BufferedOutputStream, code: Int, json: String) {
        val bytes = json.toByteArray(Charsets.UTF_8)
        val reason = if (code == 200) "OK" else "Error"
        sendHeaders(output, code, reason, "application/json", bytes.size.toLong())
        output.write(bytes)
        output.flush()
    }

    private fun sendRedirect(output: BufferedOutputStream, location: String) {
        val body = "<html><body>Redirecting...</body></html>"
        val hdr = "HTTP/1.1 301 Moved Permanently\r\n" +
            "Location: $location\r\n" +
            "Content-Type: text/html\r\n" +
            "Content-Length: ${body.length}\r\n" +
            "Connection: close\r\n\r\n"
        output.write(hdr.toByteArray())
        output.write(body.toByteArray())
        output.flush()
    }

    // =========================================================================
    // Utilities
    // =========================================================================

    private fun wildcardMatch(pattern: String, name: String): Boolean {
        return wildcardMatchImpl(pattern, 0, name, 0)
    }

    private fun wildcardMatchImpl(pat: String, pi: Int, str: String, si: Int): Boolean {
        var p = pi; var s = si
        while (p < pat.length) {
            when (pat[p]) {
                '*' -> {
                    p++
                    if (p == pat.length) return true
                    while (s <= str.length) {
                        if (wildcardMatchImpl(pat, p, str, s)) return true
                        s++
                    }
                    return false
                }
                '?' -> { if (s >= str.length) return false; p++; s++ }
                else -> {
                    if (s >= str.length || pat[p].lowercaseChar() != str[s].lowercaseChar()) return false
                    p++; s++
                }
            }
        }
        return s == str.length
    }

    private fun getMimeType(filename: String): String {
        val ext = filename.substringAfterLast('.', "").lowercase()
        return when (ext) {
            "html", "htm" -> "text/html; charset=utf-8"
            "css" -> "text/css"
            "js" -> "application/javascript"
            "json" -> "application/json"
            "xml" -> "application/xml"
            "txt", "log", "md" -> "text/plain; charset=utf-8"
            "pdf" -> "application/pdf"
            "zip" -> "application/zip"
            "gz", "tgz" -> "application/gzip"
            "tar" -> "application/x-tar"
            "7z" -> "application/x-7z-compressed"
            "rar" -> "application/x-rar-compressed"
            "png" -> "image/png"
            "jpg", "jpeg" -> "image/jpeg"
            "gif" -> "image/gif"
            "svg" -> "image/svg+xml"
            "ico" -> "image/x-icon"
            "webp" -> "image/webp"
            "mp3" -> "audio/mpeg"
            "mp4" -> "video/mp4"
            "webm" -> "video/webm"
            "ogg" -> "audio/ogg"
            "wav" -> "audio/wav"
            "woff" -> "font/woff"
            "woff2" -> "font/woff2"
            "ttf" -> "font/ttf"
            "csv" -> "text/csv"
            "doc" -> "application/msword"
            "docx" -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
            "xls" -> "application/vnd.ms-excel"
            "xlsx" -> "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
            "ppt" -> "application/vnd.ms-powerpoint"
            "apk" -> "application/vnd.android.package-archive"
            else -> "application/octet-stream"
        }
    }

    private fun formatSize(size: Long): String {
        return when {
            size < 1024 -> "$size B"
            size < 1048576 -> "%.1f KB".format(size / 1024.0)
            size < 1073741824L -> "%.1f MB".format(size / 1048576.0)
            else -> "%.1f GB".format(size / 1073741824.0)
        }
    }

    // =========================================================================
    // JSON helpers (minimal, no library needed)
    // =========================================================================

    private fun extractJsonString(json: String, key: String): String? {
        val pattern = "\"$key\"\\s*:\\s*\"([^\"]*)\""
        val match = Regex(pattern).find(json) ?: return null
        return match.groupValues[1]
    }

    data class FileInitReq(val name: String, val size: Long, val path: String)

    private fun extractJsonFileArray(json: String): List<FileInitReq> {
        val result = mutableListOf<FileInitReq>()
        val filesMatch = Regex("\"files\"\\s*:\\s*\\[(.*)\\]", RegexOption.DOT_MATCHES_ALL).find(json) ?: return result
        val arrayContent = filesMatch.groupValues[1]

        // Match individual objects
        Regex("\\{[^}]+\\}").findAll(arrayContent).forEach { objMatch ->
            val obj = objMatch.value
            val name = extractJsonString(obj, "name") ?: return@forEach
            val sizeStr = Regex("\"size\"\\s*:\\s*(\\d+)").find(obj)?.groupValues?.get(1) ?: return@forEach
            val path = extractJsonString(obj, "path") ?: ""
            result.add(FileInitReq(name, sizeStr.toLong(), path))
        }
        return result
    }

    // =========================================================================
    // Upload Manager
    // =========================================================================

    class UploadManager(private val storageRoots: List<StorageRoot>, private val maxUploadSize: Long, private val chunkSize: Int) {
        private val uploads = ConcurrentHashMap<String, UploadInfo>()
        private val batches = ConcurrentHashMap<String, MutableList<String>>() // batchId -> uploadIds
        private val idCounter = AtomicLong(0)
        private val tag = TAG

        data class UploadInfo(
            val uploadId: String,
            val filename: String,
            val relPath: String,
            val totalSize: Long,
            var received: Long = 0,
            val partPath: String,
            val finalPath: String,
            var completed: Boolean = false
        )

        data class BatchInitResult(
            val batchId: String,
            val files: List<FileInitResult>
        )

        data class FileInitResult(val uploadId: String, val resumeOffset: Long)

        private fun generateId(): String {
            val sdf = SimpleDateFormat("yyyyMMddHHmmss", Locale.US)
            val ts = sdf.format(Date())
            val seq = idCounter.incrementAndGet()
            return "${ts}_${"%04d".format(seq)}"
        }

        fun batchInit(files: List<FileInitReq>, targetDir: String): BatchInitResult? {
            val batchId = generateId()
            val fileResults = mutableListOf<FileInitResult>()
            val uploadIds = mutableListOf<String>()

            // Resolve targetDir through storage roots: e.g. "/InternalStorage/sub"
            val safePath = sanitizePath(targetDir) ?: return null
            if (safePath.isEmpty()) return null // can't upload to virtual root

            val firstSeg = safePath.substringBefore("/")
            val rest = safePath.substringAfter("/", "")
            val root = storageRoots.find { it.name == firstSeg } ?: return null
            val baseDir = if (rest.isEmpty()) File(root.path) else File(root.path, rest)

            for (f in files) {
                val uploadId = generateId()
                val relPath = f.path.replace("\\", "/").trimStart('/')
                val dir = if (relPath.isEmpty()) baseDir else File(baseDir, relPath)
                if (!dir.exists()) dir.mkdirs()

                val finalPath = File(dir, f.name).absolutePath
                val partPath = "$finalPath.part"

                // Check for existing .part or final file for resume
                val partFile = File(partPath)
                val finalFile = File(finalPath)
                val resumeOffset: Long
                if (finalFile.exists() && finalFile.length() == f.size) {
                    // Already fully uploaded — report full size so SPA skips transfer
                    resumeOffset = f.size
                } else if (partFile.exists()) {
                    val existing = partFile.length()
                    if (existing in 1..f.size) {
                        resumeOffset = existing
                    } else {
                        if (existing > f.size) partFile.delete()
                        resumeOffset = 0L
                    }
                } else {
                    resumeOffset = 0L
                }

                uploads[uploadId] = UploadInfo(
                    uploadId, f.name, relPath, f.size,
                    resumeOffset, partPath, finalPath
                )
                uploadIds.add(uploadId)
                fileResults.add(FileInitResult(uploadId, resumeOffset))
            }

            batches[batchId] = uploadIds.toMutableList()
            return BatchInitResult(batchId, fileResults)
        }

        fun writeChunkStreaming(uploadId: String, offset: Long, initialData: ByteArray,
                                 input: BufferedInputStream, remaining: Int): Boolean {
            val info = uploads[uploadId] ?: return false
            try {
                val raf = RandomAccessFile(info.partPath, "rw")
                raf.seek(offset)

                // Write initial data already read
                if (initialData.isNotEmpty()) {
                    raf.write(initialData)
                }

                // Stream remaining from input
                if (remaining > 0) {
                    val buf = ByteArray(chunkSize)
                    var left = remaining
                    while (left > 0) {
                        val n = input.read(buf, 0, minOf(buf.size, left))
                        if (n <= 0) break
                        raf.write(buf, 0, n)
                        left -= n
                    }
                }

                info.received = raf.length()
                raf.close()
                return true
            } catch (e: Exception) {
                AppLogger.log(tag, "ERROR write chunk $uploadId: ${e.message}")
                return false
            }
        }

        fun completeFile(uploadId: String): Boolean {
            val info = uploads[uploadId] ?: return false
            if (info.completed) return true  // already completed = success

            // If final file already exists with correct size (re-upload skip case)
            val finalFile = File(info.finalPath)
            if (finalFile.exists() && finalFile.length() == info.totalSize) {
                info.completed = true
                return true
            }

            val partFile = File(info.partPath)
            if (!partFile.exists()) {
                // Handle 0-byte files
                if (info.totalSize == 0L) {
                    File(info.finalPath).parentFile?.mkdirs()
                    finalFile.createNewFile()
                    info.completed = true
                    return true
                }
                return false
            }

            if (partFile.length() < info.totalSize) {
                AppLogger.log(tag, "complete-file $uploadId incomplete: ${partFile.length()}/${info.totalSize}")
                return false
            }

            if (finalFile.exists()) finalFile.delete()
            val success = partFile.renameTo(finalFile)
            if (success) {
                info.completed = true
                AppLogger.log(tag, "Upload complete: ${info.filename} -> ${info.finalPath}")
            }
            return success
        }

        fun batchComplete(batchId: String): Boolean {
            val ids = batches[batchId] ?: return false
            var allOk = true
            for (id in ids) {
                if (!completeFile(id)) allOk = false
            }
            // Clean up completed entries
            for (id in ids) {
                val info = uploads[id]
                if (info != null && info.completed) uploads.remove(id)
            }
            batches.remove(batchId)
            return allOk
        }

        fun removeCompleted(uploadId: String) {
            val info = uploads[uploadId]
            if (info != null && info.completed) uploads.remove(uploadId)
        }

        fun cancel(uploadId: String): Boolean {
            val info = uploads.remove(uploadId) ?: return false
            val partFile = File(info.partPath)
            if (partFile.exists()) partFile.delete()
            AppLogger.log(tag, "Upload cancelled: ${info.filename}")
            return true
        }

        fun shutdown() {
            uploads.clear()
            batches.clear()
        }
    }

    // =========================================================================
    // Upload page HTML (embedded SPA)
    // =========================================================================

    private fun getUploadPageHtml(): String = """<!DOCTYPE html>
<html><head><meta charset="utf-8"><title>File Server</title>
<style>
*{box-sizing:border-box}
body{font-family:sans-serif;margin:0;padding:20px;padding-bottom:240px}
h1{margin:0 0 10px}
table{border-collapse:collapse;width:100%}
th,td{text-align:left;padding:4px 12px}
th{border-bottom:2px solid #333}
tr:hover{background:#f0f0f0}
a{text-decoration:none;color:#0366d6}
.sz{text-align:right}
#upanel{position:fixed;bottom:0;left:0;right:0;background:#fff;border-top:2px solid #0366d6;
  box-shadow:0 -2px 8px rgba(0,0,0,.15);z-index:1000;transition:height .3s;overflow:hidden}
#upanel.collapsed{height:36px}
#upanel.expanded{height:260px}
#uheader{display:flex;align-items:center;padding:6px 16px;background:#f8f9fa;cursor:pointer;border-bottom:1px solid #ddd}
#uheader span{flex:1;font-weight:bold;font-size:14px}
#ubody{padding:8px 16px;overflow-y:auto;height:calc(100% - 36px)}
.drop{border:2px dashed #ccc;padding:12px;text-align:center;margin:4px 0;border-radius:6px;cursor:pointer;font-size:13px}
.drop.over{border-color:#0366d6;background:#f0f7ff}
.ufi{display:flex;align-items:center;padding:3px 0;font-size:13px;gap:4px}
.ufn{flex:1;overflow:hidden;text-overflow:ellipsis;white-space:nowrap}
.ufsz{font-size:11px;color:#888;white-space:nowrap}
.upb{width:120px;height:12px;background:#eee;border-radius:6px;overflow:hidden;flex-shrink:0}
.upf{height:100%;background:#4caf50;transition:width .2s}
.ust{font-size:11px;color:#666;min-width:50px;text-align:right}
.ubtn{padding:4px 10px;margin:0 1px;cursor:pointer;border:1px solid #ccc;border-radius:3px;background:#fff;font-size:12px}
.ubtn.primary{background:#0366d6;color:#fff;border:none}
.ubtn.danger{background:#d32f2f;color:#fff;border:none}
.ubtn-sm{padding:1px 6px;font-size:15px;line-height:1;min-width:24px;vertical-align:middle}
#ustatus{font-size:12px;color:#333;margin:0 4px}
.ucontrols{display:flex;align-items:center;gap:4px;flex-wrap:wrap}
.uflist{max-height:140px;overflow-y:auto;margin:4px 0}
</style></head><body>
<div id="listing"></div>

<div id="upanel" class="collapsed">
  <div id="uheader" onclick="togglePanel()">
    <span id="uhtitle">&#8593; Upload</span>
    <span id="uhtoggle">&#9650;</span>
  </div>
  <div id="ubody">
    <div class="drop" id="udz">Drop files/folders here, or use buttons below</div>
    <div class="ucontrols">
      <input type="file" id="ufi" multiple style="display:none">
      <input type="file" id="ufo" webkitdirectory style="display:none">
      <button class="ubtn" onclick="document.getElementById('ufi').click()">+ Files</button>
      <button class="ubtn" onclick="document.getElementById('ufo').click()">+ Folder</button>
      <button class="ubtn primary" id="uqueueall" onclick="queueAll()" disabled>Upload All</button>
      <button class="ubtn danger" id="ustopall" onclick="stopAll()" style="display:none">Stop All</button>
      <button class="ubtn" onclick="clearDone()">Clear Done</button>
      <span id="ustatus"></span>
    </div>
    <div class="uflist" id="ufl"></div>
  </div>
</div>

<script>
var curPath='/';
var queue=[];
var nextId=0, activeUploads=0, maxParallel=0;
var EFFECTIVE_PARALLEL=4;

function navigate(path){curPath=path;history.pushState(null,'',path);loadDir(path);}
window.onpopstate=function(){loadDir(location.pathname)};
function loadDir(path){
  curPath=path;
  fetch('/api/list?path='+encodeURIComponent(decodeURIComponent(path))).then(function(r){return r.json()}).then(function(data){renderDir(path,data);})
  .catch(function(){document.getElementById('listing').innerHTML='<h1>Error loading directory</h1>';});
}
function renderDir(path,data){
  var h='<h1>Index of '+esc(path)+'</h1>';
  h+='<table><tr><th>Name</th><th class="sz">Size</th><th>Modified</th></tr>';
  if(path!=='/'){h+='<tr><td><a href="#" onclick="navigate(\''+esc(parentPath(path))+'\');return false">..</a></td><td></td><td></td></tr>';}
  for(var i=0;i<data.length;i++){
    var e=data[i],link=path+(path.endsWith('/')?'':'/')+encodeURIComponent(e.name)+(e.is_dir?'/':'');
    if(e.is_dir){
      h+='<tr><td><a href="#" onclick="navigate(\''+esc(link)+'\');return false">'+esc(e.name)+'/</a></td><td class="sz">-</td><td>'+esc(e.modified)+'</td></tr>';
    }else{
      h+='<tr><td><a href="'+esc(link)+'">'+esc(e.name)+'</a></td><td class="sz">'+fmtSize(e.size)+'</td><td>'+esc(e.modified)+'</td></tr>';
    }
  }
  h+='</table>';
  document.getElementById('listing').innerHTML=h;
}
function parentPath(p){var s=p.replace(/\/$/,'');var i=s.lastIndexOf('/');return i<=0?'/':s.substring(0,i+1);}
function fmtSize(b){if(b<1024)return b+' B';if(b<1048576)return(b/1024).toFixed(1)+' KB';if(b<1073741824)return(b/1048576).toFixed(1)+' MB';return(b/1073741824).toFixed(1)+' GB';}
function esc(s){return String(s).replace(/&/g,'&amp;').replace(/</g,'&lt;').replace(/>/g,'&gt;').replace(/"/g,'&quot;').replace(/'/g,'&#39;');}

function togglePanel(){
  var p=document.getElementById('upanel');
  if(p.classList.contains('collapsed')){p.classList.remove('collapsed');p.classList.add('expanded');}
  else{p.classList.remove('expanded');p.classList.add('collapsed');}
}

var udz=document.getElementById('udz'),ufi=document.getElementById('ufi'),ufo=document.getElementById('ufo');
udz.addEventListener('dragover',function(e){e.preventDefault();udz.classList.add('over')});
udz.addEventListener('dragleave',function(){udz.classList.remove('over')});
udz.addEventListener('drop',function(e){
  e.preventDefault();udz.classList.remove('over');
  var items=e.dataTransfer.items,p=[];
  for(var i=0;i<items.length;i++){var en=items[i].webkitGetAsEntry();if(en)p.push(walk(en,''));}
  Promise.all(p).then(function(arrs){var f=[];arrs.forEach(function(a){f=f.concat(a)});addFiles(f)});
});
udz.addEventListener('click',function(){ufi.click()});

function walk(entry,path){
  return new Promise(function(resolve){
    if(entry.isFile){entry.file(function(f){resolve([{file:f,path:path}])});}
    else if(entry.isDirectory){
      readAll(entry.createReader(),function(entries){
        var np=path?path+'/'+entry.name:entry.name;
        var p=entries.map(function(c){return walk(c,np)});
        Promise.all(p).then(function(arrs){var r=[];arrs.forEach(function(a){r=r.concat(a)});resolve(r)});
      });
    } else resolve([]);
  });
}
function readAll(reader,cb,all){
  all=all||[];reader.readEntries(function(entries){
    if(!entries.length){cb(all);return;}
    all=all.concat(Array.prototype.slice.call(entries));readAll(reader,cb,all);
  });
}

ufi.addEventListener('change',function(){addFiles(Array.prototype.map.call(ufi.files,function(f){return{file:f,path:''}}));ufi.value='';});
ufo.addEventListener('change',function(){
  addFiles(Array.prototype.map.call(ufo.files,function(f){
    var p=f.webkitRelativePath.split('/');p.pop();return{file:f,path:p.join('/')};
  }));ufo.value='';
});

function addFiles(nf){
  nf.forEach(function(f){queue.push({file:f.file,path:f.path,state:'pending',batchId:null,uploadId:null,resumeOff:0,xhr:null,id:nextId++});});
  render();
  var p=document.getElementById('upanel');p.classList.remove('collapsed');p.classList.add('expanded');
}

function render(){
  var fl=document.getElementById('ufl');fl.innerHTML='';
  for(var i=0;i<queue.length;i++){
    var q=queue[i];
    var name=q.path?q.path+'/'+q.file.name:q.file.name;
    var d=document.createElement('div');d.className='ufi';
    var h='<span class="ufn" title="'+esc(name)+'">'+esc(name)+'</span>';
    h+='<span class="ufsz">'+fmtSize(q.file.size)+'</span>';
    h+='<div class="upb"><div class="upf" id="up'+q.id+'" style="width:0%"></div></div>';
    h+='<span class="ust" id="us'+q.id+'">'+sLabel(q.state)+'</span>';
    if(q.state==='pending'||q.state==='failed'){
      h+='<button class="ubtn primary ubtn-sm" onclick="queueFile('+i+')" title="Upload">&#8593;</button>';
      h+='<button class="ubtn ubtn-sm" onclick="removeFile('+i+')" title="Remove">&times;</button>';
    }else if(q.state==='queued'){
      h+='<button class="ubtn ubtn-sm" onclick="removeFile('+i+')" title="Remove from queue">&times;</button>';
    }else if(q.state==='uploading'){
      h+='<button class="ubtn danger ubtn-sm" onclick="cancelFile('+i+')" title="Cancel">&#10007;</button>';
    }
    d.innerHTML=h;fl.appendChild(d);
  }
  updStatus();
}
function sLabel(s){
  var m={pending:'Pending',queued:'Queued',initializing:'Init...',uploading:'Uploading...','done-stream':'Finalizing...',done:'Done',failed:'Failed',cancelled:'Cancelled'};
  return m[s]||s;
}
function setP(id,pct,t){var p=document.getElementById('up'+id),s=document.getElementById('us'+id);if(p)p.style.width=pct+'%';if(s)s.textContent=t;}
function updStatus(){
  var up=0,qd=0,dn=0,pn=0,fl=0;
  queue.forEach(function(q){if(q.state==='uploading'||q.state==='done-stream'||q.state==='initializing')up++;else if(q.state==='queued')qd++;else if(q.state==='done')dn++;else if(q.state==='pending'||q.state==='failed')pn++;});
  var t='';
  if(up)t='Uploading'+(qd?' ('+qd+' queued)':'');
  else if(qd)t=qd+' queued';
  else if(dn)t=dn+' done';
  document.getElementById('ustatus').textContent=t;
  document.getElementById('uhtitle').textContent=up?'\u2191 Uploading...':(qd?'\u2191 '+qd+' queued':'\u2191 Upload');
  document.getElementById('uqueueall').disabled=!pn;
  document.getElementById('ustopall').style.display=(up||qd)?'':'none';
}
function queueFile(i){
  if(queue[i]&&(queue[i].state==='pending'||queue[i].state==='failed')){
    queue[i].state='queued';render();
    singleFileUpload(i);
  }
}
function queueAll(){
  var indices=[];
  queue.forEach(function(q,i){if(q.state==='pending'||q.state==='failed'){q.state='initializing';indices.push(i);}});
  if(!indices.length)return;
  render();
  batchInit(indices);
}
function removeFile(i){
  var s=queue[i]&&queue[i].state;
  if(s==='pending'||s==='queued'||s==='failed'||s==='cancelled'){queue.splice(i,1);render();}
}
function cancelFile(i){
  var q=queue[i];
  if(q&&q.state==='uploading'&&q.xhr){
    q.xhr.abort();q.state='cancelled';
    if(q.uploadId&&!q.batchId){fetch('/upload/cancel',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({upload_id:q.uploadId})}).catch(function(){});}
    render();
  }
}
function clearDone(){
  queue=queue.filter(function(q){return (q.state!=='done'&&q.state!=='cancelled')||q.busy;});render();
}
function stopAll(){
  queue.forEach(function(q){
    if(q.state==='uploading'&&q.xhr){q.xhr.abort();q.xhr=null;q.state='failed';setP(q.id,0,'Stopped');}
    else if(q.state==='queued'||q.state==='initializing'||q.state==='done-stream'){
      q.state='pending';q.batchId=null;q.uploadId=null;q.resumeOff=0;
    }
  });
  render();
}

async function batchInit(indices){
  var files=indices.map(function(i){var q=queue[i];return{name:q.file.name,size:q.file.size,path:q.path||''};});
  var ir;
  try{
    var r=await fetch('/upload/init',{method:'POST',headers:{'Content-Type':'application/json'},
      body:JSON.stringify({target_dir:curPath,files:files})});
    if(!r.ok)throw new Error('HTTP '+r.status);
    ir=await r.json();
  }catch(e){
    indices.forEach(function(i){queue[i].state='failed';setP(queue[i].id,0,'Init failed');});
    render();return;
  }
  var batchId=ir.batch_id,validCount=0;
  for(var i=0;i<indices.length;i++){
    var q=queue[indices[i]],fr=ir.files&&ir.files[i];
    if(!fr||!fr.upload_id){q.state='failed';setP(q.id,0,'Rejected');}
    else{q.batchId=batchId;q.uploadId=fr.upload_id;q.resumeOff=fr.resume_offset||0;q.state='queued';validCount++;}
  }
  render();
  processQueue();
}

function processQueue(){
  var limit=maxParallel>0?maxParallel:EFFECTIVE_PARALLEL;
  var started=false;
  while(activeUploads<limit){
    var q=null;
    for(var i=0;i<queue.length;i++){if(queue[i].state==='queued'){q=queue[i];break;}}
    if(!q)break;
    q.state='uploading';
    activeUploads++;started=true;
    (function(item){streamFile(item).then(async function(){
      activeUploads--;
      await completeFileAfterStream(item);
      processQueue();
    }).catch(function(e){activeUploads--;processQueue();});})(q);
  }
  if(started)render();
}

async function completeFileAfterStream(q){
  if(q.state!=='done-stream')return;
  q.busy=true;
  try{
    var cr=await fetch('/upload/complete-file',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({upload_id:q.uploadId})});
    var cBody=await cr.json();
    if(cr.ok&&cBody.ok){q.state='done';setP(q.id,100,'Done');}
    else{q.state='failed';setP(q.id,0,'Complete failed');}
  }catch(e){
    q.state='failed';setP(q.id,0,'Complete failed');
  }
  q.busy=false;
  render();
  if(!queue.some(function(q){return q.state==='uploading'||q.state==='queued'||q.state==='initializing'||q.state==='done-stream';}))loadDir(curPath);
}

async function streamFile(q){
  if(q.resumeOff>0)setP(q.id,Math.round(q.resumeOff/q.file.size*100),'Resuming...');
  var ok=await new Promise(function(resolve){
    var sendBlob=(q.resumeOff>0)?q.file.slice(q.resumeOff):q.file;
    var total=q.file.size;
    var xhr=new XMLHttpRequest();q.xhr=xhr;
    xhr.open('POST','/upload/file',true);
    xhr.setRequestHeader('Content-Type','application/octet-stream');
    xhr.setRequestHeader('X-Upload-Id',q.uploadId);
    if(q.resumeOff>0)xhr.setRequestHeader('X-Offset',q.resumeOff.toString());
    xhr.upload.onprogress=function(e){
      if(e.lengthComputable){var done=q.resumeOff+e.loaded;var pct=total>0?Math.round(done/total*100):100;setP(q.id,pct,pct+'%');}
    };
    xhr.onload=function(){resolve(xhr.status===200);};
    xhr.onerror=function(){resolve(false);};
    xhr.onabort=function(){resolve(false);};
    xhr.send(sendBlob);
  });
  q.xhr=null;
  if(ok){q.state='done-stream';setP(q.id,100,'Finalizing...');}
  else if(q.state==='uploading'){q.state='failed';setP(q.id,0,'Failed');}
  render();
}

async function singleFileUpload(idx){
  var q=queue[idx];
  q.state='uploading';activeUploads++;render();
  var ir;
  try{
    var r=await fetch('/upload/init',{method:'POST',headers:{'Content-Type':'application/json'},
      body:JSON.stringify({target_dir:curPath,files:[{name:q.file.name,size:q.file.size,path:q.path||''}]})});
    ir=await r.json();
  }catch(e){q.state='failed';setP(q.id,0,'Init failed');activeUploads--;render();return;}
  var fr=ir.files&&ir.files[0];
  if(!fr||!fr.upload_id){q.state='failed';setP(q.id,0,'Rejected');activeUploads--;render();return;}
  q.batchId=ir.batch_id;q.uploadId=fr.upload_id;q.resumeOff=fr.resume_offset||0;
  await streamFile(q);
  activeUploads--;
  if(q.state==='done-stream'){
    try{
      var cr=await fetch('/upload/complete-file',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({upload_id:q.uploadId})});
      var cBody=await cr.json();
      if(cr.ok&&cBody.ok){q.state='done';setP(q.id,100,'Done');}else{q.state='failed';setP(q.id,0,'Complete failed');}
    }catch(e){q.state='failed';setP(q.id,0,'Complete failed');}
  }
  render();
  if(!queue.some(function(q){return q.state==='uploading'||q.state==='queued';}))loadDir(curPath);
}

fetch('/api/config').then(function(r){return r.json()}).then(function(c){maxParallel=c.max_parallel_uploads||0;}).catch(function(){});
loadDir(location.pathname==='/'||location.pathname==='/upload'?'/':location.pathname);
</script></body></html>"""

    // =========================================================================
    // Notification
    // =========================================================================

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(CHANNEL_ID, "File Server",
                NotificationManager.IMPORTANCE_LOW).apply {
                description = "File Server service"
            }
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    private fun buildNotification(port: Int): Notification {
        val stopIntent = Intent(this, FileServerService::class.java).apply { action = ACTION_STOP }
        val stopPending = PendingIntent.getService(this, 0, stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("File Server")
            .setContentText("Serving on port $port")
            .setSmallIcon(android.R.drawable.ic_menu_upload)
            .addAction(android.R.drawable.ic_media_pause, "Stop", stopPending)
            .setOngoing(true)
            .build()
    }

    // =========================================================================
    // Settings data class
    // =========================================================================

    data class StorageRoot(val name: String, val path: String)

    data class Settings(
        val listenAddr: String,
        val listenPort: Int,
        val storageRoots: List<StorageRoot>,
        val uploadEnabled: Boolean,
        val maxUploadSize: Long,
        val maxThreads: Int,
        val maxParallelUploads: Int,
        val uploadChunkSize: Int,
        val directoryListing: Boolean,
        val logging: Boolean,
        val excludePatterns: List<String>
    )
}
