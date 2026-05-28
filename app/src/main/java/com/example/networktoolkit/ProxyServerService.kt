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
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class ProxyServerService : Service() {

    companion object {
        const val TAG = "ProxyServer"
        const val CHANNEL_ID = "proxy_server_channel"
        const val NOTIFICATION_ID = 1002
        const val ACTION_STOP = "com.example.networktoolkit.STOP_PROXY_SERVER"

        private val running = AtomicBoolean(false)
        fun isRunning() = running.get()
    }

    private var serverSocket: ServerSocket? = null
    private var executor: ExecutorService? = null
    private var acceptThread: Thread? = null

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

        val prefs = getSharedPreferences("proxy_server", Context.MODE_PRIVATE)
        val listenAddr = prefs.getString("listen_addr", "0.0.0.0") ?: "0.0.0.0"
        val listenPort = prefs.getString("listen_port", "8080")?.toIntOrNull() ?: 8080
        val maxThreads = prefs.getString("max_threads", "100")?.toIntOrNull() ?: 100
        val bufferSize = prefs.getString("buffer_size", "65536")?.toIntOrNull() ?: 65536
        val connectTimeout = (prefs.getString("connect_timeout", "10")?.toIntOrNull() ?: 10) * 1000
        val recvTimeout = (prefs.getString("recv_timeout", "30")?.toIntOrNull() ?: 30) * 1000
        val logging = prefs.getBoolean("logging", true)

        startForeground(NOTIFICATION_ID, buildNotification(listenPort))
        running.set(true)

        if (logging) AppLogger.init(this, TAG)

        executor = Executors.newFixedThreadPool(maxThreads)

        acceptThread = Thread {
            try {
                serverSocket = ServerSocket()
                serverSocket!!.reuseAddress = true
                serverSocket!!.bind(InetSocketAddress(listenAddr, listenPort))
                if (logging) AppLogger.log(TAG, "Proxy listening on $listenAddr:$listenPort")

                while (running.get()) {
                    val client = try { serverSocket!!.accept() } catch (e: IOException) { break }
                    executor?.submit {
                        handleClient(client, bufferSize, connectTimeout, recvTimeout, logging)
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

    private fun handleClient(
        client: Socket, bufferSize: Int, connectTimeout: Int, recvTimeout: Int, logging: Boolean
    ) {
        try {
            client.soTimeout = recvTimeout
            val input = BufferedInputStream(client.getInputStream())
            val firstLine = readLine(input) ?: return

            val parts = firstLine.split(" ")
            if (parts.size < 3) return

            val method = parts[0].uppercase()
            val target = parts[1]

            if (method == "CONNECT") {
                handleConnect(client, input, target, bufferSize, connectTimeout, recvTimeout, logging)
            } else {
                handleHttp(client, input, firstLine, target, bufferSize, connectTimeout, recvTimeout, logging)
            }
        } catch (e: Exception) {
            if (logging) AppLogger.log(TAG, "Client error: ${e.message}")
        } finally {
            runCatching { client.close() }
        }
    }

    private fun handleConnect(
        client: Socket, clientInput: BufferedInputStream, target: String,
        bufferSize: Int, connectTimeout: Int, recvTimeout: Int, logging: Boolean
    ) {
        val (host, port) = parseHostPort(target, 443)

        // Read and discard remaining headers
        while (true) {
            val line = readLine(clientInput) ?: return
            if (line.isEmpty()) break
        }

        val remote = Socket()
        try {
            remote.connect(InetSocketAddress(host, port), connectTimeout)
            remote.soTimeout = recvTimeout

            // Send 200 Connection Established
            val out = client.getOutputStream()
            out.write("HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray())
            out.flush()

            if (logging) AppLogger.log(TAG, "CONNECT $host:$port")

            // Bidirectional relay
            val t1 = relay(client, remote, bufferSize)
            val t2 = relay(remote, client, bufferSize)
            t1.join()
            t2.join()
        } finally {
            runCatching { remote.close() }
        }
    }

    private fun handleHttp(
        client: Socket, clientInput: BufferedInputStream, firstLine: String, url: String,
        bufferSize: Int, connectTimeout: Int, recvTimeout: Int, logging: Boolean
    ) {
        // Parse URL: http://host:port/path
        val hostPortPath = if (url.startsWith("http://")) url.removePrefix("http://") else url
        val slashIdx = hostPortPath.indexOf('/')
        val hostPort = if (slashIdx >= 0) hostPortPath.substring(0, slashIdx) else hostPortPath
        val path = if (slashIdx >= 0) hostPortPath.substring(slashIdx) else "/"

        val (host, port) = parseHostPort(hostPort, 80)

        // Read headers
        val headers = mutableListOf<String>()
        var contentLength = 0
        while (true) {
            val line = readLine(clientInput) ?: return
            if (line.isEmpty()) break
            if (!line.startsWith("Proxy-", ignoreCase = true)) {
                headers.add(line)
            }
            if (line.startsWith("Content-Length:", ignoreCase = true)) {
                contentLength = line.substringAfter(":").trim().toIntOrNull() ?: 0
            }
        }

        val remote = Socket()
        try {
            remote.connect(InetSocketAddress(host, port), connectTimeout)
            remote.soTimeout = recvTimeout

            if (logging) AppLogger.log(TAG, "${firstLine.split(" ")[0]} $host:$port$path")

            val remoteOut = remote.getOutputStream()
            // Rewrite request line with relative path
            val method = firstLine.split(" ")[0]
            val version = firstLine.split(" ").getOrElse(2) { "HTTP/1.1" }
            remoteOut.write("$method $path $version\r\n".toByteArray())
            for (h in headers) {
                remoteOut.write("$h\r\n".toByteArray())
            }
            remoteOut.write("\r\n".toByteArray())

            // Forward body if present
            if (contentLength > 0) {
                val body = ByteArray(contentLength)
                var read = 0
                while (read < contentLength) {
                    val n = clientInput.read(body, read, contentLength - read)
                    if (n < 0) break
                    read += n
                }
                remoteOut.write(body, 0, read)
            }
            remoteOut.flush()

            // Relay response back to client
            val buf = ByteArray(bufferSize)
            val clientOut = client.getOutputStream()
            val remoteIn = remote.getInputStream()
            while (true) {
                val n = remoteIn.read(buf)
                if (n < 0) break
                clientOut.write(buf, 0, n)
                clientOut.flush()
            }
        } finally {
            runCatching { remote.close() }
        }
    }

    private fun relay(from: Socket, to: Socket, bufferSize: Int): Thread {
        return Thread {
            try {
                val buf = ByteArray(bufferSize)
                val input = from.getInputStream()
                val output = to.getOutputStream()
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    output.write(buf, 0, n)
                    output.flush()
                }
            } catch (_: Exception) {
            } finally {
                runCatching { from.shutdownInput() }
                runCatching { to.shutdownOutput() }
            }
        }.also { it.start() }
    }

    private fun parseHostPort(hostPort: String, defaultPort: Int): Pair<String, Int> {
        val colonIdx = hostPort.lastIndexOf(':')
        return if (colonIdx > 0) {
            val host = hostPort.substring(0, colonIdx)
            val port = hostPort.substring(colonIdx + 1).toIntOrNull() ?: defaultPort
            host to port
        } else {
            hostPort to defaultPort
        }
    }

    private fun readLine(input: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val b = input.read()
            if (b == -1) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) return sb.toString().trimEnd('\r')
            sb.append(b.toChar())
        }
    }

    override fun onDestroy() {
        running.set(false)
        runCatching { serverSocket?.close() }
        acceptThread?.interrupt()
        executor?.shutdownNow()
        AppLogger.close()
        super.onDestroy()
    }

    private fun buildNotification(listenPort: Int): Notification {
        val stopIntent = Intent(this, ProxyServerService::class.java).apply { action = ACTION_STOP }
        val stopPending = PendingIntent.getService(this, 1, stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Proxy Server Active")
            .setContentText("Listening on :$listenPort")
            .setSmallIcon(android.R.drawable.ic_menu_compass)
            .addAction(android.R.drawable.ic_media_pause, "Stop", stopPending)
            .setOngoing(true)
            .build()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(CHANNEL_ID, "Proxy Server",
                NotificationManager.IMPORTANCE_LOW)
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }
}
