package com.example.networktoolkit

import android.app.*
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import org.json.JSONArray
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Reverse Port Forwarder — compatible with the C++ implementation.
 *
 * Protocol:
 *   Client -> Server: CONTROL\n
 *   Client -> Server: FORWARD <remote_port> <local_host> <local_port>\n  (repeatable)
 *   Client -> Server: READY\n
 *   Server -> Client: OK <remote_port>\n | ERROR <remote_port> <reason>\n
 *   Server -> Client: CONNECT <remote_port> <session_id>\n
 *   Client -> Server: (new TCP) DATA <session_id>\n
 */
class ReversePortForwardService : Service() {

    companion object {
        const val TAG = "ReversePortFwd"
        const val CHANNEL_ID = "reverse_port_fwd_channel"
        const val NOTIFICATION_ID = 1003
        const val ACTION_STOP = "com.example.networktoolkit.STOP_REVERSE_PORT_FWD"

        private val running = AtomicBoolean(false)
        fun isRunning() = running.get()
    }

    private var executor: ExecutorService? = null
    private var mainThread: Thread? = null
    private var serverSocket: ServerSocket? = null
    // Server mode: session tracking
    private val pendingSessions = ConcurrentHashMap<Int, Socket>()
    private val nextSessionId = AtomicInteger(1)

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

        val prefs = getSharedPreferences("reverse_port_forward", Context.MODE_PRIVATE)
        val mode = prefs.getString("mode", "client") ?: "client"
        val maxThreads = prefs.getString("max_threads", "200")?.toIntOrNull() ?: 200
        val bufferSize = prefs.getString("buffer_size", "65536")?.toIntOrNull() ?: 65536
        val logging = prefs.getBoolean("logging", true)

        if (logging) AppLogger.init(this, TAG)
        running.set(true)

        if (mode == "client") {
            val serverAddr = prefs.getString("server_address", "") ?: ""
            val serverPort = prefs.getString("server_port", "9000")?.toIntOrNull() ?: 9000
            val reconnectInterval = (prefs.getString("reconnect_interval", "5")?.toIntOrNull() ?: 5) * 1000L
            val connectTimeout = (prefs.getString("client_connect_timeout", "10")?.toIntOrNull() ?: 10) * 1000
            val recvTimeout = (prefs.getString("client_recv_timeout", "60")?.toIntOrNull() ?: 60) * 1000

            executor = Executors.newFixedThreadPool(maxThreads)

            // Load rules from JSON
            data class FwdRule(val remotePort: Int, val localAddr: String, val localPort: Int)
            val rulesList = mutableListOf<FwdRule>()
            val rulesJson = prefs.getString("rules", "[]") ?: "[]"
            try {
                val arr = org.json.JSONArray(rulesJson)
                for (i in 0 until arr.length()) {
                    val obj = arr.getJSONObject(i)
                    rulesList.add(FwdRule(
                        obj.getInt("remote_port"),
                        obj.getString("local_addr"),
                        obj.getInt("local_port")
                    ))
                }
            } catch (_: Exception) {}

            if (serverAddr.isEmpty() || rulesList.isEmpty()) {
                if (logging) AppLogger.log(TAG, "ERROR: Missing client config or no rules")
                running.set(false); stopSelf(); return START_NOT_STICKY
            }

            startForeground(NOTIFICATION_ID, buildNotification("Client -> $serverAddr:$serverPort (${rulesList.size} rules)"))

            mainThread = Thread {
                runClient(serverAddr, serverPort, rulesList.map { Triple(it.remotePort, it.localAddr, it.localPort) }, reconnectInterval, connectTimeout, recvTimeout, bufferSize, logging)
            }
            mainThread!!.start()
        } else {
            val listenAddr = prefs.getString("srv_listen_addr", "0.0.0.0") ?: "0.0.0.0"
            val listenPort = prefs.getString("srv_listen_port", "9000")?.toIntOrNull() ?: 9000
            val srvConnectTimeout = (prefs.getString("srv_connect_timeout", "10")?.toIntOrNull() ?: 10) * 1000
            val srvRecvTimeout = (prefs.getString("srv_recv_timeout", "60")?.toIntOrNull() ?: 60) * 1000
            val srvMaxThreads = prefs.getString("srv_max_threads", "200")?.toIntOrNull() ?: 200

            executor = Executors.newFixedThreadPool(srvMaxThreads)

            startForeground(NOTIFICATION_ID, buildNotification("Server on :$listenPort"))

            mainThread = Thread { runServer(listenAddr, listenPort, srvConnectTimeout, srvRecvTimeout, bufferSize, logging) }
            mainThread!!.start()
        }

        return START_NOT_STICKY
    }

    // ===================== CLIENT MODE =====================

    private fun runClient(
        serverAddr: String, serverPort: Int,
        rules: List<Triple<Int, String, Int>>, // (remotePort, localAddr, localPort)
        reconnectInterval: Long, connectTimeout: Int, recvTimeout: Int, bufferSize: Int, logging: Boolean
    ) {
        // Build a lookup: remotePort -> (localAddr, localPort)
        val ruleMap = rules.associate { it.first to Pair(it.second, it.third) }

        while (running.get()) {
            var control: Socket? = null
            try {
                control = Socket()
                control.connect(InetSocketAddress(serverAddr, serverPort), connectTimeout)
                control.soTimeout = recvTimeout

                if (logging) AppLogger.log(TAG, "[C] Connected to server $serverAddr:$serverPort")

                val out = control.getOutputStream()

                // Send CONTROL handshake
                out.write("CONTROL\n".toByteArray())
                out.flush()

                // Send all FORWARD rules
                for ((remotePort, localAddr, localPort) in rules) {
                    out.write("FORWARD $remotePort $localAddr $localPort\n".toByteArray())
                    out.flush()
                    if (logging) AppLogger.log(TAG, "[C] Sent: FORWARD $remotePort $localAddr $localPort")
                }

                // Send READY
                out.write("READY\n".toByteArray())
                out.flush()

                // Read server responses
                while (running.get()) {
                    val line = readLine(control) ?: throw IOException("Server disconnected")

                    when {
                        line.startsWith("OK ") -> {
                            val port = line.removePrefix("OK ").trim().toIntOrNull()
                            if (logging) AppLogger.log(TAG, "[C] Server confirmed port $port")
                        }
                        line.startsWith("ERROR ") -> {
                            if (logging) AppLogger.log(TAG, "[C] Server error: $line")
                        }
                        line.startsWith("CONNECT ") -> {
                            val parts = line.removePrefix("CONNECT ").trim().split(" ")
                            val rPort = parts.getOrNull(0)?.toIntOrNull() ?: continue
                            val sessionId = parts.getOrNull(1)?.toIntOrNull() ?: continue

                            // Lookup where to connect locally for this remote port
                            val target = ruleMap[rPort]
                            if (target == null) {
                                if (logging) AppLogger.log(TAG, "[C] No rule for port $rPort")
                                continue
                            }

                            if (logging) AppLogger.log(TAG, "[C] Tunnel request: port $rPort session $sessionId -> ${target.first}:${target.second}")

                            executor?.submit {
                                handleClientTunnel(serverAddr, serverPort, sessionId, target.first, target.second, rPort, connectTimeout, recvTimeout, bufferSize, logging)
                            }
                        }
                        else -> {
                            if (logging) AppLogger.log(TAG, "[C] Unknown: $line")
                        }
                    }
                }
            } catch (e: Exception) {
                if (logging && running.get()) AppLogger.log(TAG, "[C] Error: ${e.message}, reconnecting...")
            } finally {
                runCatching { control?.close() }
            }
            if (running.get()) {
                try { Thread.sleep(reconnectInterval) } catch (_: InterruptedException) { break }
            }
        }
    }

    private fun handleClientTunnel(
        serverAddr: String, serverPort: Int, sessionId: Int,
        localAddr: String, localPort: Int, remotePort: Int,
        connectTimeout: Int, recvTimeout: Int, bufferSize: Int, logging: Boolean
    ) {
        var dataConn: Socket? = null
        var localConn: Socket? = null
        try {
            // Connect to local service first
            localConn = Socket()
            localConn.connect(InetSocketAddress(localAddr, localPort), connectTimeout)
            localConn.soTimeout = recvTimeout

            // Open data channel to server
            dataConn = Socket()
            dataConn.connect(InetSocketAddress(serverAddr, serverPort), connectTimeout)
            dataConn.soTimeout = recvTimeout
            dataConn.getOutputStream().write("DATA $sessionId\n".toByteArray())
            dataConn.getOutputStream().flush()

            if (logging) AppLogger.log(TAG, "[C] Session $sessionId: tunnel active (server:$remotePort <-> $localAddr:$localPort)")

            // Relay
            val t1 = relay(dataConn, localConn, bufferSize)
            val t2 = relay(localConn, dataConn, bufferSize)
            t1.join()
            t2.join()

            if (logging) AppLogger.log(TAG, "[C] Session $sessionId: tunnel closed")
        } catch (e: Exception) {
            if (logging) AppLogger.log(TAG, "[C] Session $sessionId error: ${e.message}")
        } finally {
            runCatching { dataConn?.close() }
            runCatching { localConn?.close() }
        }
    }

    // ===================== SERVER MODE =====================

    private fun runServer(listenAddr: String, listenPort: Int, connectTimeout: Int, recvTimeout: Int, bufferSize: Int, logging: Boolean) {
        try {
            serverSocket = ServerSocket()
            serverSocket!!.reuseAddress = true
            serverSocket!!.bind(InetSocketAddress(listenAddr, listenPort))
            if (logging) AppLogger.log(TAG, "[S] Server listening on $listenAddr:$listenPort")

            while (running.get()) {
                val client = try { serverSocket!!.accept() } catch (e: IOException) { break }
                executor?.submit { handleServerConnection(client, recvTimeout, bufferSize, logging) }
            }
        } catch (e: Exception) {
            if (logging) AppLogger.log(TAG, "[S] ERROR: ${e.message}")
        } finally {
            running.set(false)
            stopSelf()
        }
    }

    private fun handleServerConnection(client: Socket, recvTimeout: Int, bufferSize: Int, logging: Boolean) {
        try {
            client.soTimeout = recvTimeout
            val firstLine = readLine(client) ?: run { client.close(); return }

            when {
                firstLine == "CONTROL" -> handleControlClient(client, bufferSize, logging)
                firstLine.startsWith("DATA ") -> {
                    val sessionId = firstLine.removePrefix("DATA ").trim().toIntOrNull()
                    if (sessionId != null) {
                        val incoming = pendingSessions.remove(sessionId)
                        if (incoming != null) {
                            if (logging) AppLogger.log(TAG, "[S] Data channel for session $sessionId")
                            val t1 = relay(client, incoming, bufferSize)
                            val t2 = relay(incoming, client, bufferSize)
                            t1.join()
                            t2.join()
                            runCatching { incoming.close() }
                        } else {
                            if (logging) AppLogger.log(TAG, "[S] Unknown session $sessionId")
                        }
                    }
                    runCatching { client.close() }
                }
                else -> {
                    if (logging) AppLogger.log(TAG, "[S] Unknown: $firstLine")
                    client.close()
                }
            }
        } catch (e: Exception) {
            if (logging) AppLogger.log(TAG, "[S] Connection error: ${e.message}")
            runCatching { client.close() }
        }
    }

    private fun handleControlClient(control: Socket, bufferSize: Int, logging: Boolean) {
        val clientAddr = control.remoteSocketAddress.toString()
        if (logging) AppLogger.log(TAG, "[S] Control client from $clientAddr")

        data class FwdRule(val remotePort: Int, val localHost: String, val localPort: Int)
        val rules = mutableListOf<FwdRule>()
        val listeners = mutableListOf<ServerSocket>()

        try {
            // Phase 1: receive FORWARD rules then READY
            while (true) {
                val line = readLine(control) ?: return
                when {
                    line == "READY" -> break
                    line.startsWith("FORWARD ") -> {
                        val parts = line.removePrefix("FORWARD ").split(" ")
                        if (parts.size >= 3) {
                            val rPort = parts[0].toIntOrNull() ?: continue
                            val lHost = parts[1]
                            val lPort = parts[2].toIntOrNull() ?: continue
                            rules.add(FwdRule(rPort, lHost, lPort))
                        }
                    }
                }
            }

            // Phase 2: open public listeners for each rule
            for (rule in rules) {
                try {
                    val ss = ServerSocket()
                    ss.reuseAddress = true
                    ss.bind(InetSocketAddress("0.0.0.0", rule.remotePort))
                    listeners.add(ss)

                    control.getOutputStream().write("OK ${rule.remotePort}\n".toByteArray())
                    control.getOutputStream().flush()

                    if (logging) AppLogger.log(TAG, "[S] Listening on :${rule.remotePort} for $clientAddr")

                    // Launch listener thread for this port
                    executor?.submit {
                        runPublicListener(ss, rule.remotePort, control, bufferSize, logging)
                    }
                } catch (e: Exception) {
                    control.getOutputStream().write("ERROR ${rule.remotePort} ${e.message}\n".toByteArray())
                    control.getOutputStream().flush()
                    if (logging) AppLogger.log(TAG, "[S] Failed port ${rule.remotePort}: ${e.message}")
                }
            }

            if (logging) AppLogger.log(TAG, "[S] Client $clientAddr: ${listeners.size} listeners active")

            // Phase 3: keep control alive (block until disconnect)
            control.soTimeout = 0
            val buf = ByteArray(1)
            while (true) {
                val n = control.getInputStream().read(buf)
                if (n <= 0) break
            }
        } catch (_: Exception) {
        } finally {
            if (logging) AppLogger.log(TAG, "[S] Client $clientAddr disconnected")
            listeners.forEach { runCatching { it.close() } }
            runCatching { control.close() }
        }
    }

    private fun runPublicListener(ss: ServerSocket, remotePort: Int, control: Socket, bufferSize: Int, logging: Boolean) {
        try {
            while (running.get() && !control.isClosed) {
                val incoming = try { ss.accept() } catch (e: IOException) { break }
                val sessionId = nextSessionId.getAndIncrement()

                if (logging) AppLogger.log(TAG, "[S:$remotePort] Incoming ${incoming.remoteSocketAddress}, session $sessionId")

                pendingSessions[sessionId] = incoming

                // Signal client: CONNECT <remote_port> <session_id>
                try {
                    synchronized(control) {
                        control.getOutputStream().write("CONNECT $remotePort $sessionId\n".toByteArray())
                        control.getOutputStream().flush()
                    }
                } catch (e: Exception) {
                    if (logging) AppLogger.log(TAG, "[S:$remotePort] Control lost: ${e.message}")
                    pendingSessions.remove(sessionId)
                    runCatching { incoming.close() }
                    break
                }

                // Timeout: if data channel not received in 10s, cleanup
                executor?.submit {
                    Thread.sleep(10000)
                    val orphan = pendingSessions.remove(sessionId)
                    if (orphan != null) {
                        if (logging) AppLogger.log(TAG, "[S] Session $sessionId timed out")
                        runCatching { orphan.close() }
                    }
                }
            }
        } catch (e: Exception) {
            if (logging) AppLogger.log(TAG, "[S:$remotePort] Listener error: ${e.message}")
        }
    }

    // ===================== UTILITY =====================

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

    private fun readLine(socket: Socket): String? {
        val input = socket.getInputStream()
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
        pendingSessions.values.forEach { runCatching { it.close() } }
        pendingSessions.clear()
        mainThread?.interrupt()
        executor?.shutdownNow()
        AppLogger.close()
        super.onDestroy()
    }

    private fun buildNotification(detail: String): Notification {
        val stopIntent = Intent(this, ReversePortForwardService::class.java).apply { action = ACTION_STOP }
        val stopPending = PendingIntent.getService(this, 2, stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Reverse Port Forwarder")
            .setContentText(detail)
            .setSmallIcon(android.R.drawable.ic_menu_rotate)
            .addAction(android.R.drawable.ic_media_pause, "Stop", stopPending)
            .setOngoing(true)
            .build()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(CHANNEL_ID, "Reverse Port Forwarder",
                NotificationManager.IMPORTANCE_LOW)
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }
}
