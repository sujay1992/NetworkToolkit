package com.example.networktoolkit

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.ViewGroup
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import org.json.JSONArray
import org.json.JSONObject

class FileServerActivity : AppCompatActivity() {

    data class StorageEntry(var name: String, var path: String)

    private lateinit var prefs: SharedPreferences
    private lateinit var btnStartStop: Button
    private lateinit var llStorageList: LinearLayout
    private val storageEntries = mutableListOf<StorageEntry>()

    private val handler = Handler(Looper.getMainLooper())
    private val statusChecker = object : Runnable {
        override fun run() {
            updateButton()
            handler.postDelayed(this, 1000)
        }
    }

    private val dirPickerLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri: Uri? ->
        if (uri != null) {
            contentResolver.takePersistableUriPermission(uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            val path = getPathFromTreeUri(uri)
            if (path != null) {
                val dirName = path.substringAfterLast("/").ifEmpty { "Storage" }
                storageEntries.add(StorageEntry(dirName, path))
                renderStorageList()
            } else {
                Toast.makeText(this, "Could not resolve path", Toast.LENGTH_SHORT).show()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_file_server)
        supportActionBar?.title = "File Server"
        supportActionBar?.setDisplayHomeAsUpEnabled(true)

        prefs = getSharedPreferences("file_server", Context.MODE_PRIVATE)
        btnStartStop = findViewById(R.id.btnStartStop)
        llStorageList = findViewById(R.id.llStorageList)

        loadSettings()

        findViewById<Button>(R.id.btnSave).setOnClickListener { saveSettings() }
        findViewById<Button>(R.id.btnAddStorage).setOnClickListener { dirPickerLauncher.launch(null) }
        btnStartStop.setOnClickListener { toggleService() }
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
        if (FileServerService.isRunning()) {
            val intent = Intent(this, FileServerService::class.java).apply {
                action = FileServerService.ACTION_STOP
            }
            startService(intent)
        } else {
            if (!hasStoragePermission()) {
                requestStoragePermission()
                return
            }
            saveSettings()
            val intent = Intent(this, FileServerService::class.java)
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
        btnStartStop.text = if (FileServerService.isRunning()) "Stop" else "Start"
    }

    // =========================================================================
    // Storage list UI
    // =========================================================================

    private fun renderStorageList() {
        llStorageList.removeAllViews()
        for (i in storageEntries.indices) {
            val entry = storageEntries[i]
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, 8, 0, 8)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            }

            // Name row: editable name + remove button
            val nameRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val etName = EditText(this).apply {
                setText(entry.name)
                textSize = 14f
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                hint = "Display Name"
                val idx = i
                addTextChangedListener(object : TextWatcher {
                    override fun afterTextChanged(s: Editable?) {
                        if (idx < storageEntries.size) storageEntries[idx].name = s.toString()
                    }
                    override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                    override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                })
            }
            nameRow.addView(etName)

            val btnRemove = Button(this).apply {
                text = "✕"
                textSize = 14f
                minWidth = 0
                minimumWidth = 0
                setPadding(16, 0, 16, 0)
                val idx = i
                setOnClickListener {
                    storageEntries.removeAt(idx)
                    renderStorageList()
                }
            }
            nameRow.addView(btnRemove)
            row.addView(nameRow)

            // Path row: editable path
            val etPath = EditText(this).apply {
                setText(entry.path)
                textSize = 12f
                setTextColor(Color.DKGRAY)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                hint = "/storage/..."
                val idx = i
                addTextChangedListener(object : TextWatcher {
                    override fun afterTextChanged(s: Editable?) {
                        if (idx < storageEntries.size) storageEntries[idx].path = s.toString()
                    }
                    override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                    override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                })
            }
            row.addView(etPath)

            // Divider
            val divider = android.view.View(this).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 1).apply { topMargin = 8 }
                setBackgroundColor(Color.LTGRAY)
            }
            row.addView(divider)

            llStorageList.addView(row)
        }
    }

    // =========================================================================
    // Settings persistence
    // =========================================================================

    private fun loadSettings() {
        val storageJson = prefs.getString("storage_entries", null)
        storageEntries.clear()
        if (storageJson != null) {
            try {
                val arr = JSONArray(storageJson)
                for (i in 0 until arr.length()) {
                    val obj = arr.getJSONObject(i)
                    storageEntries.add(StorageEntry(obj.getString("name"), obj.getString("path")))
                }
            } catch (_: Exception) {}
        }
        // Ensure internal storage is always present
        if (storageEntries.none { it.name == "InternalStorage" }) {
            val internalPath = Environment.getExternalStorageDirectory().absolutePath
            storageEntries.add(0, StorageEntry("InternalStorage", internalPath))
        }
        renderStorageList()

        findViewById<EditText>(R.id.etListenAddr).setText(prefs.getString("listen_addr", "0.0.0.0"))
        findViewById<EditText>(R.id.etListenPort).setText(prefs.getString("listen_port", "8080"))
        findViewById<EditText>(R.id.etMaxUploadSize).setText(prefs.getString("max_upload_size", "104857600"))
        findViewById<EditText>(R.id.etMaxThreads).setText(prefs.getString("max_threads", "100"))
        findViewById<EditText>(R.id.etMaxParallelUploads).setText(prefs.getString("max_parallel_uploads", "0"))
        findViewById<EditText>(R.id.etUploadChunkSize).setText(prefs.getString("upload_chunk_size", "1048576"))
        findViewById<Switch>(R.id.swUploadEnabled).isChecked = prefs.getBoolean("upload_enabled", true)
        findViewById<Switch>(R.id.swDirListing).isChecked = prefs.getBoolean("directory_listing", true)
        findViewById<Switch>(R.id.swLogging).isChecked = prefs.getBoolean("logging", true)
        findViewById<EditText>(R.id.etExcludePatterns).setText(prefs.getString("exclude_patterns", ""))
    }

    private fun saveSettings() {
        val arr = JSONArray()
        for (entry in storageEntries) {
            if (entry.path.isNotBlank()) {
                arr.put(JSONObject().apply {
                    put("name", entry.name)
                    put("path", entry.path)
                })
            }
        }

        prefs.edit().apply {
            putString("storage_entries", arr.toString())
            putString("listen_addr", findViewById<EditText>(R.id.etListenAddr).text.toString())
            putString("listen_port", findViewById<EditText>(R.id.etListenPort).text.toString())
            putString("max_upload_size", findViewById<EditText>(R.id.etMaxUploadSize).text.toString())
            putString("max_threads", findViewById<EditText>(R.id.etMaxThreads).text.toString())
            putString("max_parallel_uploads", findViewById<EditText>(R.id.etMaxParallelUploads).text.toString())
            putString("upload_chunk_size", findViewById<EditText>(R.id.etUploadChunkSize).text.toString())
            putBoolean("upload_enabled", findViewById<Switch>(R.id.swUploadEnabled).isChecked)
            putBoolean("directory_listing", findViewById<Switch>(R.id.swDirListing).isChecked)
            putBoolean("logging", findViewById<Switch>(R.id.swLogging).isChecked)
            putString("exclude_patterns", findViewById<EditText>(R.id.etExcludePatterns).text.toString())
            apply()
        }
        Toast.makeText(this, "Settings saved", Toast.LENGTH_SHORT).show()
    }

    // =========================================================================
    // URI to path conversion
    // =========================================================================

    private fun getPathFromTreeUri(uri: Uri): String? {
        val docId = try {
            android.provider.DocumentsContract.getTreeDocumentId(uri)
        } catch (e: Exception) {
            uri.lastPathSegment
        } ?: return null

        val split = docId.split(":")
        val storageId = split[0]
        val subPath = if (split.size > 1) split[1] else ""

        return when {
            storageId == "primary" || storageId.endsWith("primary") -> {
                if (subPath.isEmpty()) Environment.getExternalStorageDirectory().absolutePath
                else "${Environment.getExternalStorageDirectory().absolutePath}/$subPath"
            }
            else -> {
                val base = "/storage/$storageId"
                if (subPath.isEmpty()) base else "$base/$subPath"
            }
        }
    }

    override fun onSupportNavigateUp(): Boolean { finish(); return true }
}
