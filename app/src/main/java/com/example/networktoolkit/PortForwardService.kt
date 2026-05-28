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
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class PortForwardService : Service() {

    companion object {
        const val TAG = "PortForward"
        const val CHANNEL_ID = "port_forward_channel"
        const val NOTIFICATION_ID = 1001
        const val ACTION_STOP = "com.example.networktoolkit.STOP_PORT_FORWARD"

        private val running = AtomicBoolean(false)
        fun isRunning() = running.get()
    }

    private val serverSockets = mutableListOf<ServerSocket>()
    private val acceptThreads = mutableListOf<Thread>()
    private var executor: ExecutorService? = null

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

        val prefs = getSharedPreferences("port_forward", Context.MODE_PRIVATE)
        val maxThreads = prefs.getString("max_threads", "200")?.toIntOrNull() ?: 200
        val bufferSize = prefs.getString("buffer_size", "65536")?.toIntOrNull() ?: 65536
        val connectTimeout = (prefs.getString("connect_timeout", "10")?.toIntOrNull() ?: 10) * 1000
        val recvTimeout = (prefs.getString("recv_timeout", "60")?.toIntOrNull() ?: 60) * 1000
        val logging = prefs.getBoolean("logging", true)

        // Load rules
        val rulesJson = prefs.getString("rules", "[]") ?: "[]"
        val rules = mutableListOf<ForwardRule>()
        try {
            val arr = JSONArray(rulesJson)
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                rules.add(ForwardRule(
                    obj.getInt("listen_port"),
                    obj.getString("target_host"),
                    obj.getInt("target_port")
                ))
            }
        } catch (_: Exception) {}

        if (rules.isEmpty()) {
            stopSelf()
            return START_NOT_STICKY
        }

        val summary = rules.joinToString(", ") { ":${it.listenPort}→${it.targetHost}:${it.targetPort}" }
        startForeground(NOTIFICATION_ID, buildNotification(rules.size, summary))
        running.set(true)

        if (logging) AppLogger.init(this, TAG)

        executor = Executors.newFixedThreadPool(maxThreads)

        for (rule in rules) {
            val ss = ServerSocket()
            ss.reuseAddress = true
            try {
                ss.bind(InetSocketAddress("0.0.0.0", rule.listenPort))
                serverSockets.add(ss)
                if (logging) AppLogger.log(TAG, "Listening :${rule.listenPort} → ${rule.targetHost}:${rule.targetPort}")

                val thread = Thread {
                    try {
                        while (running.get()) {
                            val client = try { ss.accept() } catch (e: IOException) { break }
                            executor?.submit {
                                handleConnection(client, rule.targetHost, rule.targetPort, bufferSize, connectTimeout, recvTimeout, logging)
                            }
                        }
                    } catch (e: Exception) {
                        if (logging) AppLogger.log(TAG, "ERROR Listener :${rule.listenPort}: ${e.message}")
                    }
                }
                thread.start()
                acceptThreads.add(thread)
            } catch (e: Exception) {
                if (logging) AppLogger.log(TAG, "ERROR bind :${rule.listenPort}: ${e.message}")
                runCatching { ss.close() }
            }
        }

        if (serverSockets.isEmpty()) {
            if (logging) AppLogger.log(TAG, "ERROR No listeners started")
            running.set(false)
            stopSelf()
        }

        return START_NOT_STICKY
    }

    private fun handleConnection(
        client: Socket, targetHost: String, targetPort: Int,
        bufferSize: Int, connectTimeout: Int, recvTimeout: Int, logging: Boolean
    ) {
        var remote: Socket? = null
        try {
            client.soTimeout = recvTimeout
            remote = Socket()
            remote.connect(InetSocketAddress(targetHost, targetPort), connectTimeout)
            remote.soTimeout = recvTimeout

            if (logging) AppLogger.log(TAG, "${client.remoteSocketAddress} → $targetHost:$targetPort")

            val t1 = relay(client, remote, bufferSize)
            val t2 = relay(remote, client, bufferSize)
            t1.join()
            t2.join()
        } catch (e: Exception) {
            if (logging) AppLogger.log(TAG, "Connection error: ${e.message}")
        } finally {
            runCatching { client.close() }
            runCatching { remote?.close() }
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

    override fun onDestroy() {
        running.set(false)
        serverSockets.forEach { runCatching { it.close() } }
        acceptThreads.forEach { it.interrupt() }
        executor?.shutdownNow()
        serverSockets.clear()
        acceptThreads.clear()
        AppLogger.close()
        super.onDestroy()
    }

    private fun buildNotification(ruleCount: Int, summary: String): Notification {
        val stopIntent = Intent(this, PortForwardService::class.java).apply { action = ACTION_STOP }
        val stopPending = PendingIntent.getService(this, 0, stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Port Forwarder ($ruleCount rules)")
            .setContentText(summary)
            .setSmallIcon(android.R.drawable.ic_menu_share)
            .addAction(android.R.drawable.ic_media_pause, "Stop", stopPending)
            .setOngoing(true)
            .setStyle(NotificationCompat.BigTextStyle().bigText(summary))
            .build()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(CHANNEL_ID, "Port Forwarder",
                NotificationManager.IMPORTANCE_LOW)
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }
}
