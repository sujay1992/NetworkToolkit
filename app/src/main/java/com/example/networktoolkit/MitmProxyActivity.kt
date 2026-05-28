package com.example.networktoolkit

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.database.Cursor
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.provider.Settings
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity

class MitmProxyActivity : AppCompatActivity() {

    private lateinit var prefs: SharedPreferences
    private lateinit var btnStartStop: Button

    private val handler = Handler(Looper.getMainLooper())
    private val statusChecker = object : Runnable {
        override fun run() {
            updateButton()
            handler.postDelayed(this, 1000)
        }
    }

    private val caCertPicker = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            val path = getFilePathFromUri(uri)
            if (path != null) findViewById<EditText>(R.id.etCaCert).setText(path)
            else Toast.makeText(this, "Could not resolve path", Toast.LENGTH_SHORT).show()
        }
    }

    private val caKeyPicker = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            val path = getFilePathFromUri(uri)
            if (path != null) findViewById<EditText>(R.id.etCaKey).setText(path)
            else Toast.makeText(this, "Could not resolve path", Toast.LENGTH_SHORT).show()
        }
    }

    private val dumpDirPicker = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri: Uri? ->
        if (uri != null) {
            val path = getPathFromTreeUri(uri)
            if (path != null) findViewById<EditText>(R.id.etDumpDir).setText(path)
            else Toast.makeText(this, "Could not resolve path", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_mitm_proxy)
        supportActionBar?.title = "MITM Proxy"
        supportActionBar?.setDisplayHomeAsUpEnabled(true)

        prefs = getSharedPreferences("mitm_proxy", Context.MODE_PRIVATE)
        btnStartStop = findViewById(R.id.btnStartStop)

        loadSettings()

        findViewById<Button>(R.id.btnSave).setOnClickListener { saveSettings() }
        btnStartStop.setOnClickListener { toggleService() }

        findViewById<Button>(R.id.btnBrowseCaCert).setOnClickListener {
            caCertPicker.launch(arrayOf("*/*"))
        }
        findViewById<Button>(R.id.btnBrowseCaKey).setOnClickListener {
            caKeyPicker.launch(arrayOf("*/*"))
        }
        findViewById<Button>(R.id.btnBrowseDumpDir).setOnClickListener {
            dumpDirPicker.launch(null)
        }
    }

    override fun onResume() {
        super.onResume()
        updateButton()
        handler.post(statusChecker)
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(statusChecker)
    }

    private fun toggleService() {
        if (MitmProxyService.isRunning()) {
            val intent = Intent(this, MitmProxyService::class.java).apply {
                action = MitmProxyService.ACTION_STOP
            }
            startService(intent)
        } else {
            if (!hasStoragePermission()) {
                requestStoragePermission()
                return
            }
            saveSettings()
            val intent = Intent(this, MitmProxyService::class.java)
            startForegroundService(intent)
        }
        handler.postDelayed({ updateButton() }, 500)
    }

    private fun hasStoragePermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else true
    }

    private fun requestStoragePermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Toast.makeText(this, "Please grant 'All files access' permission", Toast.LENGTH_LONG).show()
            val intent = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION).apply {
                data = Uri.parse("package:$packageName")
            }
            startActivity(intent)
        }
    }

    private fun updateButton() {
        btnStartStop.text = if (MitmProxyService.isRunning()) "Stop" else "Start"
    }

    private fun loadSettings() {
        findViewById<EditText>(R.id.etListenAddr).setText(prefs.getString("listen_addr", "0.0.0.0"))
        findViewById<EditText>(R.id.etListenPort).setText(prefs.getString("listen_port", "8080"))
        findViewById<EditText>(R.id.etCaCert).setText(prefs.getString("ca_cert", ""))
        findViewById<EditText>(R.id.etCaKey).setText(prefs.getString("ca_key", ""))
        findViewById<EditText>(R.id.etMaxThreads).setText(prefs.getString("max_threads", "100"))
        findViewById<EditText>(R.id.etConnectTimeout).setText(prefs.getString("connect_timeout", "10"))
        findViewById<EditText>(R.id.etCertCacheSize).setText(prefs.getString("cert_cache_size", "1000"))
        findViewById<Switch>(R.id.swLogging).isChecked = prefs.getBoolean("logging", true)

        val dumpMode = prefs.getString("dump_mode", "none") ?: "none"
        val spinnerDump = findViewById<Spinner>(R.id.spinnerDumpMode)
        val modes = arrayOf("none", "bin", "pcap")
        spinnerDump.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, modes)
        spinnerDump.setSelection(modes.indexOf(dumpMode).coerceAtLeast(0))

        findViewById<EditText>(R.id.etDumpDir).setText(prefs.getString("dump_dir", ""))

        val dumpScope = prefs.getString("dump_scope", "https") ?: "https"
        val spinnerScope = findViewById<Spinner>(R.id.spinnerDumpScope)
        val scopes = arrayOf("https", "all")
        spinnerScope.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, scopes)
        spinnerScope.setSelection(scopes.indexOf(dumpScope).coerceAtLeast(0))

        val pcapIpMode = prefs.getString("pcap_ip_mode", "real") ?: "real"
        val spinnerPcapIp = findViewById<Spinner>(R.id.spinnerPcapIpMode)
        val ipModes = arrayOf("real", "fake")
        spinnerPcapIp.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, ipModes)
        spinnerPcapIp.setSelection(ipModes.indexOf(pcapIpMode).coerceAtLeast(0))
    }

    private fun saveSettings() {
        prefs.edit().apply {
            putString("listen_addr", findViewById<EditText>(R.id.etListenAddr).text.toString())
            putString("listen_port", findViewById<EditText>(R.id.etListenPort).text.toString())
            putString("ca_cert", findViewById<EditText>(R.id.etCaCert).text.toString())
            putString("ca_key", findViewById<EditText>(R.id.etCaKey).text.toString())
            putString("max_threads", findViewById<EditText>(R.id.etMaxThreads).text.toString())
            putString("connect_timeout", findViewById<EditText>(R.id.etConnectTimeout).text.toString())
            putString("cert_cache_size", findViewById<EditText>(R.id.etCertCacheSize).text.toString())
            putBoolean("logging", findViewById<Switch>(R.id.swLogging).isChecked)
            putString("dump_mode", findViewById<Spinner>(R.id.spinnerDumpMode).selectedItem.toString())
            putString("dump_dir", findViewById<EditText>(R.id.etDumpDir).text.toString())
            putString("dump_scope", findViewById<Spinner>(R.id.spinnerDumpScope).selectedItem.toString())
            putString("pcap_ip_mode", findViewById<Spinner>(R.id.spinnerPcapIpMode).selectedItem.toString())
            apply()
        }
        Toast.makeText(this, "Settings saved", Toast.LENGTH_SHORT).show()
    }

    override fun onSupportNavigateUp(): Boolean { finish(); return true }

    private fun getFilePathFromUri(uri: Uri): String? {
        if (uri.scheme == "content") {
            val segments = uri.pathSegments
            // Handle external storage documents: content://com.android.externalstorage.documents/document/xxxx-xxxx%3Apath
            if (segments.size >= 2 && segments[0] == "document") {
                val doc = segments[1].replace("%3A", ":")
                if (doc.startsWith("primary:")) {
                    return Environment.getExternalStorageDirectory().absolutePath + "/" + doc.removePrefix("primary:")
                }
                // Handle SD card: storage-uuid:path
                val colonIdx = doc.indexOf(':')
                if (colonIdx > 0) {
                    val storageId = doc.substring(0, colonIdx)
                    val relativePath = doc.substring(colonIdx + 1)
                    if (storageId.length == 9) { // UUID format: xxxx-xxxx
                        return "/storage/$storageId/$relativePath"
                    }
                }
            }
            // Fallback: tree document provider
            if (segments.size >= 2 && segments[0] == "tree") {
                val tree = segments[1].replace("%3A", ":")
                if (tree.startsWith("primary:")) {
                    return Environment.getExternalStorageDirectory().absolutePath + "/" + tree.removePrefix("primary:")
                }
                // Handle SD card tree
                val colonIdx = tree.indexOf(':')
                if (colonIdx > 0) {
                    val storageId = tree.substring(0, colonIdx)
                    val relativePath = tree.substring(colonIdx + 1)
                    if (storageId.length == 9) { // UUID format: xxxx-xxxx
                        return "/storage/$storageId/$relativePath"
                    }
                }
            }
        }
        // Fallback: file URI
        if (uri.scheme == "file") return uri.path
        return null
    }

    private fun getPathFromTreeUri(uri: Uri): String? {
        val segments = uri.pathSegments
        if (segments.size >= 2 && segments[0] == "tree") {
            val tree = segments[1].replace("%3A", ":")
            if (tree.startsWith("primary:")) {
                return Environment.getExternalStorageDirectory().absolutePath + "/" + tree.removePrefix("primary:")
            }
            // Handle SD card: storage-uuid:path
            val colonIdx = tree.indexOf(':')
            if (colonIdx > 0) {
                val storageId = tree.substring(0, colonIdx)
                val relativePath = tree.substring(colonIdx + 1)
                if (storageId.length == 9) { // UUID format: xxxx-xxxx
                    return "/storage/$storageId/$relativePath"
                }
            }
        }
        return null
    }
}
