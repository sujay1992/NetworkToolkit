package com.example.networktoolkit

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView

class MainActivity : AppCompatActivity() {

    data class Tool(val name: String, val description: String, val activityClass: Class<*>)

    private val tools = listOf(
        Tool("Port Forwarder", "Forward TCP traffic from one port to another host:port", PortForwardActivity::class.java),
        Tool("Proxy Server", "HTTP/HTTPS forward proxy server", ProxyServerActivity::class.java),
        Tool("Reverse Port Forwarder", "Expose a local service through a remote server", ReversePortForwardActivity::class.java),
        Tool("MITM Proxy", "Man-in-the-middle proxy with TLS interception", MitmProxyActivity::class.java),
        Tool("File Server", "HTTP file server with upload support", FileServerActivity::class.java),
        Tool("Logs", "View log files from all tools", LogsActivity::class.java)
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        requestNotificationPermission()

        val recyclerView = findViewById<RecyclerView>(R.id.toolList)
        recyclerView.layoutManager = LinearLayoutManager(this)
        recyclerView.adapter = ToolAdapter(tools) { tool ->
            startActivity(Intent(this, tool.activityClass))
        }
    }

    private fun requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
                ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1001)
            }
        }
    }
}
