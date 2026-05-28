package com.example.networktoolkit

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.*
import androidx.appcompat.app.AppCompatActivity

class ProxyServerActivity : AppCompatActivity() {

    private lateinit var prefs: SharedPreferences
    private lateinit var btnStartStop: Button
    private val handler = Handler(Looper.getMainLooper())
    private val statusChecker = object : Runnable {
        override fun run() {
            updateButtonState()
            handler.postDelayed(this, 1000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_proxy_server)
        supportActionBar?.title = "Proxy Server"
        supportActionBar?.setDisplayHomeAsUpEnabled(true)

        prefs = getSharedPreferences("proxy_server", Context.MODE_PRIVATE)
        btnStartStop = findViewById(R.id.btnStartStop)
        loadSettings()

        findViewById<Button>(R.id.btnSave).setOnClickListener { saveSettings() }
        btnStartStop.setOnClickListener { toggleService() }
    }

    override fun onResume() {
        super.onResume()
        updateButtonState()
        handler.post(statusChecker)
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(statusChecker)
    }

    private fun toggleService() {
        if (ProxyServerService.isRunning()) {
            val intent = Intent(this, ProxyServerService::class.java).apply {
                action = ProxyServerService.ACTION_STOP
            }
            startService(intent)
            Toast.makeText(this, "Stopping...", Toast.LENGTH_SHORT).show()
        } else {
            saveSettings()
            val intent = Intent(this, ProxyServerService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(intent)
            } else {
                startService(intent)
            }
            Toast.makeText(this, "Started", Toast.LENGTH_SHORT).show()
        }
        handler.postDelayed({ updateButtonState() }, 500)
    }

    private fun updateButtonState() {
        if (ProxyServerService.isRunning()) {
            btnStartStop.text = "Stop"
            btnStartStop.setBackgroundColor(0xFFD32F2F.toInt())
        } else {
            btnStartStop.text = "Start"
            btnStartStop.setBackgroundColor(0xFF388E3C.toInt())
        }
    }

    private fun loadSettings() {
        findViewById<EditText>(R.id.etListenAddr).setText(prefs.getString("listen_addr", "0.0.0.0"))
        findViewById<EditText>(R.id.etListenPort).setText(prefs.getString("listen_port", "8080"))
        findViewById<EditText>(R.id.etMaxThreads).setText(prefs.getString("max_threads", "100"))
        findViewById<EditText>(R.id.etBufferSize).setText(prefs.getString("buffer_size", "65536"))
        findViewById<EditText>(R.id.etConnectTimeout).setText(prefs.getString("connect_timeout", "10"))
        findViewById<EditText>(R.id.etRecvTimeout).setText(prefs.getString("recv_timeout", "30"))
        findViewById<Switch>(R.id.swLogging).isChecked = prefs.getBoolean("logging", true)
    }

    private fun saveSettings() {
        prefs.edit().apply {
            putString("listen_addr", findViewById<EditText>(R.id.etListenAddr).text.toString())
            putString("listen_port", findViewById<EditText>(R.id.etListenPort).text.toString())
            putString("max_threads", findViewById<EditText>(R.id.etMaxThreads).text.toString())
            putString("buffer_size", findViewById<EditText>(R.id.etBufferSize).text.toString())
            putString("connect_timeout", findViewById<EditText>(R.id.etConnectTimeout).text.toString())
            putString("recv_timeout", findViewById<EditText>(R.id.etRecvTimeout).text.toString())
            putBoolean("logging", findViewById<Switch>(R.id.swLogging).isChecked)
            apply()
        }
        Toast.makeText(this, "Settings saved", Toast.LENGTH_SHORT).show()
    }

    override fun onSupportNavigateUp(): Boolean { finish(); return true }
}
