package com.example.networktoolkit

import android.app.*
import android.content.Context
import android.content.Intent
import android.os.IBinder
import androidx.core.app.NotificationCompat
import java.io.*
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.KeyPair
import java.security.KeyStore
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager
import java.security.cert.X509Certificate

class MitmProxyService : Service() {

    companion object {
        const val TAG = "MitmProxy"
        const val CHANNEL_ID = "mitm_proxy_channel"
        const val NOTIFICATION_ID = 1004
        const val ACTION_STOP = "com.example.networktoolkit.STOP_MITM_PROXY"

        private val running = AtomicBoolean(false)
        fun isRunning() = running.get()
    }

    // Settings
    private var listenAddr = "0.0.0.0"
    private var listenPort = 8080
    private var maxThreads = 100
    private var connectTimeout = 10
    private var certCacheSize = 1000
    private var logging = true
    private var dumpMode = "none"
    private var dumpDir = ""
    private var dumpScope = "https"
    private var pcapIpMode = "real"
    private var caCertPath = ""
    private var caKeyPath = ""

    private var serverSocket: ServerSocket? = null
    private var executor: ExecutorService? = null
    private var acceptThread: Thread? = null
    private var certGenerator: CertGenerator? = null
    private val dumpConnCounter = AtomicLong(0)
    private var mitmActive = false  // true = CA loaded (real MITM), false = fallback tunnel mode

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

        val prefs = getSharedPreferences("mitm_proxy", Context.MODE_PRIVATE)
        listenAddr = prefs.getString("listen_addr", "0.0.0.0") ?: "0.0.0.0"
        listenPort = prefs.getString("listen_port", "8080")?.toIntOrNull() ?: 8080
        maxThreads = prefs.getString("max_threads", "100")?.toIntOrNull() ?: 100
        connectTimeout = prefs.getString("connect_timeout", "10")?.toIntOrNull() ?: 10
        certCacheSize = prefs.getString("cert_cache_size", "1000")?.toIntOrNull() ?: 1000
        logging = prefs.getBoolean("logging", true)
        dumpMode = prefs.getString("dump_mode", "none") ?: "none"
        dumpDir = prefs.getString("dump_dir", "") ?: ""
        dumpScope = prefs.getString("dump_scope", "https") ?: "https"
        pcapIpMode = prefs.getString("pcap_ip_mode", "real") ?: "real"
        caCertPath = prefs.getString("ca_cert", "") ?: ""
        caKeyPath = prefs.getString("ca_key", "") ?: ""

        startForeground(NOTIFICATION_ID, buildNotification(listenPort))
        running.set(true)

        if (logging) AppLogger.init(this, TAG)
        if (logging) AppLogger.log(TAG, "MITM Proxy starting on $listenAddr:$listenPort")

        // Part 2: Initialize CertGenerator with Bouncy Castle
        if (caCertPath.isNotEmpty() && caKeyPath.isNotEmpty()) {
            try {
                val gen = CertGenerator(caCertPath, caKeyPath, certCacheSize)
                if (gen.isReady()) {
                    certGenerator = gen
                    mitmActive = true
                    if (logging) AppLogger.log(TAG, "CertGenerator initialized, cache_size=$certCacheSize")
                } else {
                    mitmActive = false
                    if (logging) AppLogger.log(TAG, "CA cert/key could not be loaded, falling back to plain tunnel mode")
                }
            } catch (e: Exception) {
                mitmActive = false
                if (logging) AppLogger.log(TAG, "CertGenerator init failed: ${e.message}, falling back to plain tunnel mode")
            }
        } else {
            mitmActive = false
            if (logging) AppLogger.log(TAG, "CA cert/key paths not set, falling back to plain tunnel mode (no MITM)")
        }

        // Update notification icon based on MITM status
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIFICATION_ID, buildNotification(listenPort))

        // Create dump directory if needed
        if (dumpMode != "none" && dumpDir.isNotEmpty()) {
            val dir = File(dumpDir)
            if (!dir.exists()) dir.mkdirs()
        }

        executor = Executors.newFixedThreadPool(maxThreads)

        acceptThread = Thread {
            try {
                serverSocket = ServerSocket()
                serverSocket!!.reuseAddress = true
                serverSocket!!.bind(InetSocketAddress(listenAddr, listenPort))
                if (logging) AppLogger.log(TAG, "Listening on $listenAddr:$listenPort")

                while (running.get()) {
                    val client = try { serverSocket!!.accept() } catch (e: IOException) { break }
                    executor?.submit { handleConnection(client) }
                }
            } catch (e: Exception) {
                if (logging) AppLogger.log(TAG, "Server error: ${e.message}")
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
        acceptThread?.join(3000)
        executor?.shutdownNow()
        certGenerator?.shutdown()
        if (logging) AppLogger.log(TAG, "MITM Proxy stopped")
        super.onDestroy()
    }

    // =========================================================================
    // Connection handling
    // =========================================================================

    private fun handleConnection(client: Socket) {
        try {
            client.soTimeout = connectTimeout * 1000
            val input = BufferedInputStream(client.getInputStream())

            // Read the first line to determine request type
            val firstLine = readLine(input) ?: return
            val clientAddr = client.inetAddress.hostAddress ?: "unknown"
            val clientPort = client.port

            if (logging) AppLogger.log(TAG, "[$clientAddr:$clientPort] $firstLine")

            val parts = firstLine.split(" ")
            if (parts.size < 3) {
                client.close()
                return
            }

            val method = parts[0].uppercase()

            if (method == "CONNECT") {
                // HTTPS MITM interception
                handleConnect(client, input, firstLine)
            } else {
                // Plain HTTP proxy
                handleHttpRequest(client, input, firstLine)
            }
        } catch (e: Exception) {
            if (logging) AppLogger.log(TAG, "Connection error: ${e.message}")
        } finally {
            try { client.close() } catch (_: Exception) {}
        }
    }

    // =========================================================================
    // Plain HTTP proxy (Part 3 will flesh this out)
    // =========================================================================

    private fun handleHttpRequest(client: Socket, input: BufferedInputStream, firstLine: String) {
        val output = client.getOutputStream()
        var dump: TrafficDumper? = null

        val parts = firstLine.split(" ")
        if (parts.size < 2) {
            sendError(output, 400, "Bad Request")
            return
        }

        val method = parts[0]
        val url = parts[1]
        val version = parts.getOrElse(2) { "HTTP/1.1" }

        if (!url.startsWith("http://", ignoreCase = true)) {
            sendError(output, 400, "Bad Request - not an absolute URL")
            return
        }

        val afterScheme = url.substring(7)
        val slashIdx = afterScheme.indexOf('/')
        val hostPort = if (slashIdx >= 0) afterScheme.substring(0, slashIdx) else afterScheme
        val path = if (slashIdx >= 0) afterScheme.substring(slashIdx) else "/"

        val (host, port) = parseHostPort(hostPort, 80)

        if (host.isEmpty()) {
            sendError(output, 400, "Bad Request - empty host")
            return
        }

        val headers = mutableListOf<String>()
        var hasHost = false
        var contentLength = 0

        while (true) {
            val line = readLine(input) ?: return
            if (line.isEmpty()) break

            if (line.startsWith("Proxy-", ignoreCase = true)) continue
            if (line.startsWith("Connection:", ignoreCase = true)) continue

            if (line.startsWith("Host:", ignoreCase = true)) hasHost = true
            if (line.startsWith("Content-Length:", ignoreCase = true)) {
                contentLength = line.substringAfter(":").trim().toIntOrNull() ?: 0
            }

            headers.add(line)
        }

        if (!hasHost) {
            headers.add(0, "Host: $hostPort")
        }

        if (logging) AppLogger.log(TAG, "$method $host:$port$path")

        val remote: Socket
        try {
            remote = Socket()
            remote.connect(InetSocketAddress(host, port), connectTimeout * 1000)
        } catch (e: Exception) {
            sendError(output, 502, "Bad Gateway - cannot connect to $host:$port")
            return
        }

        try {
            val remoteOut = remote.getOutputStream()
            val remoteIn = BufferedInputStream(remote.getInputStream())
            dump = createTrafficDumper("http", host, client, remote)

            val requestLine = "$method $path $version\r\n"
            remoteOut.write(requestLine.toByteArray())
            for (header in headers) {
                remoteOut.write((header + "\r\n").toByteArray())
            }
            remoteOut.write("\r\n".toByteArray())
            remoteOut.flush()

            if (contentLength == 0) {
                // The client->remote relay still forwards any body that follows the headers.
            }

            relay(input, output, remoteIn, remoteOut, dump)
        } finally {
            runCatching { dump?.close() }
            try { remote.close() } catch (_: Exception) {}
        }
    }

    // =========================================================================
    // CONNECT handler (Part 4 will add TLS MITM)
    // =========================================================================

    private fun handleConnect(client: Socket, input: BufferedInputStream, firstLine: String) {
        val output = client.getOutputStream()

        // Parse "CONNECT host:port HTTP/1.x"
        val parts = firstLine.split(" ")
        if (parts.size < 2) {
            sendError(output, 400, "Bad Request")
            return
        }

        val hostPort = parts[1]
        val colonIdx = hostPort.lastIndexOf(':')
        val host: String
        val port: Int
        if (colonIdx >= 0) {
            host = hostPort.substring(0, colonIdx)
            port = hostPort.substring(colonIdx + 1).toIntOrNull() ?: 443
        } else {
            host = hostPort
            port = 443
        }

        // Read and discard remaining CONNECT headers
        var line = readLine(input)
        while (line != null && line.isNotEmpty()) {
            line = readLine(input)
        }

        val generator = certGenerator
        if (generator == null) {
            if (logging) AppLogger.log(TAG, "HTTPS MITM unavailable (CA not loaded), falling back to plain CONNECT tunnel for $host:$port")
            tunnelPlainConnect(client, output, host, port, input)
            return
        }

        val remoteTls = connectToServerTls(host, port) ?: run {
            sendError(output, 502, "Bad Gateway - cannot connect to $host:$port")
            if (logging) AppLogger.log(TAG, "CONNECT: cannot reach $host:$port")
            return
        }

        val serverCert = try {
            remoteTls.session.peerCertificates.firstOrNull() as? X509Certificate
        } catch (_: Exception) {
            null
        }

        val forged = generator.getCertForHostname(host, serverCert)
        if (forged == null) {
            runCatching { remoteTls.close() }
            sendError(output, 502, "Bad Gateway - cannot forge cert for $host")
            if (logging) AppLogger.log(TAG, "CONNECT: could not forge cert for $host")
            return
        }

        // Send 200 BEFORE starting TLS with client — client won't initiate TLS until it receives this
        output.write("HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray())
        output.flush()

        val clientTls = createServerTlsSocket(client, host, forged.first, forged.second, certGenerator!!.getCACertificate())
        if (clientTls == null) {
            runCatching { remoteTls.close() }
            if (logging) AppLogger.log(TAG, "CONNECT: client TLS setup failed for $host")
            return
        }

        if (logging) AppLogger.log(TAG, "CONNECT MITM established: $host:$port")

        var dump: TrafficDumper? = null
        try {
            dump = createTrafficDumper("connect", host, clientTls, remoteTls)
            val clientIn = BufferedInputStream(clientTls.inputStream)
            val clientOut = clientTls.outputStream
            val remoteIn = BufferedInputStream(remoteTls.inputStream)
            val remoteOut = remoteTls.outputStream
            relay(clientIn, clientOut, remoteIn, remoteOut, dump)
        } finally {
            runCatching { dump?.close() }
            runCatching { clientTls.close() }
            runCatching { remoteTls.close() }
        }
    }

    // =========================================================================
    // Utility functions
    // =========================================================================

    private fun tunnelPlainConnect(client: Socket, output: OutputStream, host: String, port: Int, input: BufferedInputStream) {
        val remote: Socket
        try {
            remote = Socket()
            remote.connect(InetSocketAddress(host, port), connectTimeout * 1000)
        } catch (e: Exception) {
            sendError(output, 502, "Bad Gateway - cannot connect to $host:$port")
            return
        }

        output.write("HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray())
        output.flush()

        try {
            val remoteIn = BufferedInputStream(remote.getInputStream())
            val remoteOut = remote.getOutputStream()
            val dump = createTrafficDumper("connect", host, client, remote)
            relay(input, output, remoteIn, remoteOut, dump)
        } finally {
            runCatching { remote.close() }
        }
    }

    private fun connectToServerTls(host: String, port: Int): SSLSocket? {
        return try {
            val context = SSLContext.getInstance("TLS")
            context.init(null, arrayOf<TrustManager>(trustAllManager()), SecureRandom())
            val socketFactory = context.socketFactory as SSLSocketFactory
            val socket = socketFactory.createSocket() as SSLSocket
            socket.useClientMode = true
            socket.connect(InetSocketAddress(host, port), connectTimeout * 1000)
            socket.startHandshake()
            socket
        } catch (e: Exception) {
            if (logging) AppLogger.log(TAG, "TLS connect to $host:$port failed: ${e.message}")
            null
        }
    }

    private fun createServerTlsSocket(client: Socket, hostname: String, cert: X509Certificate, keyPair: KeyPair, caCert: X509Certificate?): SSLSocket? {
        return try {
            val keyStore = KeyStore.getInstance(KeyStore.getDefaultType())
            keyStore.load(null, null)
            // Include full chain: leaf cert + CA cert so client can verify the chain
            val chain = if (caCert != null) arrayOf(cert, caCert) else arrayOf(cert)
            keyStore.setKeyEntry("mitm", keyPair.private, CharArray(0), chain)

            val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
            kmf.init(keyStore, CharArray(0))

            val context = SSLContext.getInstance("TLS")
            context.init(kmf.keyManagers, null, SecureRandom())

            val factory = context.socketFactory as SSLSocketFactory
            val sslSocket = factory.createSocket(client, hostname, client.port, true) as SSLSocket
            sslSocket.useClientMode = false
            sslSocket.needClientAuth = false
            sslSocket.startHandshake()
            sslSocket
        } catch (e: Exception) {
            if (logging) AppLogger.log(TAG, "TLS server setup for $hostname failed: ${e.message}")
            null
        }
    }

    private fun trustAllManager(): X509TrustManager {
        return object : X509TrustManager {
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
        }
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

    private fun relay(clientIn: InputStream, clientOut: OutputStream,
                      remoteIn: InputStream, remoteOut: OutputStream,
                      dump: TrafficDumper? = null) {
        val buf = ByteArray(65536)

        // Two threads: client->remote and remote->client
        val t = Thread {
            try {
                while (running.get()) {
                    val n = remoteIn.read(buf)
                    if (n <= 0) break
                    dump?.write(BinaryDumper.DIRECTION_SERVER_TO_CLIENT, buf, 0, n)
                    clientOut.write(buf, 0, n)
                    clientOut.flush()
                }
            } catch (_: Exception) {}
        }
        t.start()

        try {
            while (running.get()) {
                val n = clientIn.read(buf)
                if (n <= 0) break
                dump?.write(BinaryDumper.DIRECTION_CLIENT_TO_SERVER, buf, 0, n)
                remoteOut.write(buf, 0, n)
                remoteOut.flush()
            }
        } catch (_: Exception) {}

        t.join(2000)
    }

    private fun readLine(input: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val b = input.read()
            if (b == -1) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) {
                if (sb.isNotEmpty() && sb.last() == '\r') sb.deleteCharAt(sb.length - 1)
                return sb.toString()
            }
            sb.append(b.toChar())
        }
    }

    private fun sendError(output: OutputStream, code: Int, message: String) {
        val body = "<html><body><h1>$code $message</h1></body></html>"
        val resp = "HTTP/1.1 $code $message\r\n" +
                "Content-Type: text/html\r\n" +
                "Content-Length: ${body.length}\r\n" +
                "Connection: close\r\n\r\n$body"
        output.write(resp.toByteArray())
        output.flush()
    }

    private fun createTrafficDumper(kind: String, hostname: String, clientSocket: Socket, serverSocket: Socket): TrafficDumper? {
        if (dumpMode == "none" || dumpDir.isEmpty()) return null
        if (kind == "http" && dumpScope != "all") return null

        val id = dumpConnCounter.incrementAndGet()
        return try {
            when (dumpMode) {
                "bin" -> BinaryDumper(dumpDir, hostname, id)
                "pcap" -> PcapDumper(dumpDir, hostname, clientSocket, serverSocket, pcapIpMode, id)
                else -> null
            }
        } catch (e: Exception) {
            if (logging) AppLogger.log(TAG, "Traffic dump unavailable for $hostname: ${e.message}")
            null
        }
    }

    // =========================================================================
    // Notification
    // =========================================================================

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID, "MITM Proxy", NotificationManager.IMPORTANCE_LOW
        ).apply { description = "MITM Proxy service" }
        (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
            .createNotificationChannel(channel)
    }

    private fun buildNotification(port: Int): Notification {
        val stopIntent = Intent(this, MitmProxyService::class.java).apply { action = ACTION_STOP }
        val stopPending = PendingIntent.getService(this, 0, stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

        val icon = if (mitmActive) R.drawable.ic_server_notification else R.drawable.ic_server_fallback
        val title = if (mitmActive) "MITM Proxy" else "MITM Proxy (Tunnel)"
        val text = if (mitmActive) "Running on port $port" else "Running on port $port — fallback mode (no CA)"

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(text)
            .setSmallIcon(icon)
            .addAction(android.R.drawable.ic_delete, "Stop", stopPending)
            .setOngoing(true)
            .build()
    }
}
