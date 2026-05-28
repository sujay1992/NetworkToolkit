package com.example.networktoolkit

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.*
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import org.json.JSONArray
import org.json.JSONObject

class ReversePortForwardActivity : AppCompatActivity() {

    private lateinit var prefs: SharedPreferences
    private lateinit var btnStartStop: Button
    private lateinit var rulesAdapter: RpfRulesAdapter
    private val rules = mutableListOf<RpfRule>()

    private val handler = Handler(Looper.getMainLooper())
    private val statusChecker = object : Runnable {
        override fun run() {
            updateButtonState()
            handler.postDelayed(this, 1000)
        }
    }

    data class RpfRule(val remotePort: Int, val localAddr: String, val localPort: Int)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_reverse_port_forward)
        supportActionBar?.title = "Reverse Port Forwarder"
        supportActionBar?.setDisplayHomeAsUpEnabled(true)

        prefs = getSharedPreferences("reverse_port_forward", Context.MODE_PRIVATE)
        btnStartStop = findViewById(R.id.btnStartStop)

        // Mode spinner
        val spinnerMode = findViewById<Spinner>(R.id.spinnerMode)
        val modes = arrayOf("Client", "Server")
        spinnerMode.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, modes)

        spinnerMode.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, pos: Int, id: Long) {
                val isClient = pos == 0
                findViewById<LinearLayout>(R.id.layoutClient).visibility = if (isClient) View.VISIBLE else View.GONE
                findViewById<LinearLayout>(R.id.layoutServer).visibility = if (isClient) View.GONE else View.VISIBLE
            }
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
        }

        // Rules RecyclerView
        val rv = findViewById<RecyclerView>(R.id.rvRules)
        rulesAdapter = RpfRulesAdapter(rules) { pos -> rules.removeAt(pos); rulesAdapter.notifyItemRemoved(pos); saveRules() }
        rv.layoutManager = LinearLayoutManager(this)
        rv.adapter = rulesAdapter

        // Add rule button
        findViewById<Button>(R.id.btnAddRule).setOnClickListener {
            val remotePort = findViewById<EditText>(R.id.etNewRemotePort).text.toString().toIntOrNull()
            val localAddr = findViewById<EditText>(R.id.etNewLocalAddr).text.toString().ifBlank { "127.0.0.1" }
            val localPort = findViewById<EditText>(R.id.etNewLocalPort).text.toString().toIntOrNull()

            if (remotePort == null || remotePort <= 0 || localPort == null || localPort <= 0) {
                Toast.makeText(this, "Enter valid ports", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            rules.add(RpfRule(remotePort, localAddr, localPort))
            rulesAdapter.notifyItemInserted(rules.size - 1)
            saveRules()

            // Clear inputs
            findViewById<EditText>(R.id.etNewRemotePort).text.clear()
            findViewById<EditText>(R.id.etNewLocalAddr).text.clear()
            findViewById<EditText>(R.id.etNewLocalPort).text.clear()
        }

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
        if (ReversePortForwardService.isRunning()) {
            val intent = Intent(this, ReversePortForwardService::class.java).apply {
                action = ReversePortForwardService.ACTION_STOP
            }
            startService(intent)
            Toast.makeText(this, "Stopping...", Toast.LENGTH_SHORT).show()
        } else {
            saveSettings()
            val intent = Intent(this, ReversePortForwardService::class.java)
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
        if (ReversePortForwardService.isRunning()) {
            btnStartStop.text = "Stop"
            btnStartStop.setBackgroundColor(0xFFD32F2F.toInt())
        } else {
            btnStartStop.text = "Start"
            btnStartStop.setBackgroundColor(0xFF388E3C.toInt())
        }
    }

    private fun loadSettings() {
        val mode = prefs.getString("mode", "client") ?: "client"
        findViewById<Spinner>(R.id.spinnerMode).setSelection(if (mode == "server") 1 else 0)

        // Client settings
        findViewById<EditText>(R.id.etServerAddr).setText(prefs.getString("server_address", ""))
        findViewById<EditText>(R.id.etServerPort).setText(prefs.getString("server_port", "9000"))
        findViewById<EditText>(R.id.etReconnectInterval).setText(prefs.getString("reconnect_interval", "5"))
        findViewById<EditText>(R.id.etClientConnectTimeout).setText(prefs.getString("client_connect_timeout", "10"))
        findViewById<EditText>(R.id.etClientRecvTimeout).setText(prefs.getString("client_recv_timeout", "60"))

        // Server settings
        findViewById<EditText>(R.id.etSrvListenAddr).setText(prefs.getString("srv_listen_addr", "0.0.0.0"))
        findViewById<EditText>(R.id.etSrvListenPort).setText(prefs.getString("srv_listen_port", "9000"))
        findViewById<EditText>(R.id.etSrvConnectTimeout).setText(prefs.getString("srv_connect_timeout", "10"))
        findViewById<EditText>(R.id.etSrvRecvTimeout).setText(prefs.getString("srv_recv_timeout", "60"))
        findViewById<EditText>(R.id.etSrvMaxThreads).setText(prefs.getString("srv_max_threads", "200"))

        // Common
        findViewById<EditText>(R.id.etMaxThreads).setText(prefs.getString("max_threads", "200"))
        findViewById<EditText>(R.id.etBufferSize).setText(prefs.getString("buffer_size", "65536"))
        findViewById<Switch>(R.id.swLogging).isChecked = prefs.getBoolean("logging", true)

        // Load rules
        loadRules()
    }

    private fun loadRules() {
        rules.clear()
        val json = prefs.getString("rules", "[]") ?: "[]"
        try {
            val arr = JSONArray(json)
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                rules.add(RpfRule(
                    obj.getInt("remote_port"),
                    obj.getString("local_addr"),
                    obj.getInt("local_port")
                ))
            }
        } catch (_: Exception) {}
        rulesAdapter.notifyDataSetChanged()
    }

    private fun saveRules() {
        val arr = JSONArray()
        for (r in rules) {
            arr.put(JSONObject().apply {
                put("remote_port", r.remotePort)
                put("local_addr", r.localAddr)
                put("local_port", r.localPort)
            })
        }
        prefs.edit().putString("rules", arr.toString()).apply()
    }

    private fun saveSettings() {
        val mode = if (findViewById<Spinner>(R.id.spinnerMode).selectedItemPosition == 0) "client" else "server"
        prefs.edit().apply {
            putString("mode", mode)
            putString("server_address", findViewById<EditText>(R.id.etServerAddr).text.toString())
            putString("server_port", findViewById<EditText>(R.id.etServerPort).text.toString())
            putString("reconnect_interval", findViewById<EditText>(R.id.etReconnectInterval).text.toString())
            putString("client_connect_timeout", findViewById<EditText>(R.id.etClientConnectTimeout).text.toString())
            putString("client_recv_timeout", findViewById<EditText>(R.id.etClientRecvTimeout).text.toString())
            putString("srv_listen_addr", findViewById<EditText>(R.id.etSrvListenAddr).text.toString())
            putString("srv_listen_port", findViewById<EditText>(R.id.etSrvListenPort).text.toString())
            putString("srv_connect_timeout", findViewById<EditText>(R.id.etSrvConnectTimeout).text.toString())
            putString("srv_recv_timeout", findViewById<EditText>(R.id.etSrvRecvTimeout).text.toString())
            putString("srv_max_threads", findViewById<EditText>(R.id.etSrvMaxThreads).text.toString())
            putString("max_threads", findViewById<EditText>(R.id.etMaxThreads).text.toString())
            putString("buffer_size", findViewById<EditText>(R.id.etBufferSize).text.toString())
            putBoolean("logging", findViewById<Switch>(R.id.swLogging).isChecked)
            apply()
        }
        saveRules()
        Toast.makeText(this, "Settings saved", Toast.LENGTH_SHORT).show()
    }

    override fun onSupportNavigateUp(): Boolean { finish(); return true }

    // ========== RecyclerView Adapter ==========

    class RpfRulesAdapter(
        private val rules: List<RpfRule>,
        private val onDelete: (Int) -> Unit
    ) : RecyclerView.Adapter<RpfRulesAdapter.VH>() {

        class VH(v: View) : RecyclerView.ViewHolder(v) {
            val tvRule: TextView = v.findViewById(R.id.tvRule)
            val btnDelete: ImageButton = v.findViewById(R.id.btnDelete)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val v = LayoutInflater.from(parent.context).inflate(R.layout.item_forward_rule, parent, false)
            return VH(v)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val r = rules[position]
            holder.tvRule.text = ":${r.remotePort} -> ${r.localAddr}:${r.localPort}"
            holder.btnDelete.setOnClickListener { onDelete(holder.adapterPosition) }
        }

        override fun getItemCount() = rules.size
    }
}
