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

data class ForwardRule(val listenPort: Int, val targetHost: String, val targetPort: Int)

class PortForwardActivity : AppCompatActivity() {

    private lateinit var prefs: SharedPreferences
    private lateinit var btnStartStop: Button
    private lateinit var adapter: RuleAdapter
    private val rules = mutableListOf<ForwardRule>()
    private val handler = Handler(Looper.getMainLooper())
    private val statusChecker = object : Runnable {
        override fun run() {
            updateButtonState()
            handler.postDelayed(this, 1000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_port_forward)
        supportActionBar?.title = "Port Forwarder"
        supportActionBar?.setDisplayHomeAsUpEnabled(true)

        prefs = getSharedPreferences("port_forward", Context.MODE_PRIVATE)
        btnStartStop = findViewById(R.id.btnStartStop)

        adapter = RuleAdapter(rules) { position ->
            rules.removeAt(position)
            adapter.notifyItemRemoved(position)
            saveRules()
        }
        val rv = findViewById<RecyclerView>(R.id.rulesList)
        rv.layoutManager = LinearLayoutManager(this)
        rv.adapter = adapter

        loadSettings()

        findViewById<Button>(R.id.btnAddRule).setOnClickListener { addRule() }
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

    private fun addRule() {
        val listenPort = findViewById<EditText>(R.id.etListenPort).text.toString().toIntOrNull()
        val targetHost = findViewById<EditText>(R.id.etTargetHost).text.toString().trim()
        val targetPort = findViewById<EditText>(R.id.etTargetPort).text.toString().toIntOrNull()

        if (listenPort == null || listenPort <= 0) {
            Toast.makeText(this, "Invalid listen port", Toast.LENGTH_SHORT).show(); return
        }
        if (targetHost.isEmpty()) {
            Toast.makeText(this, "Target host required", Toast.LENGTH_SHORT).show(); return
        }
        if (targetPort == null || targetPort <= 0) {
            Toast.makeText(this, "Invalid target port", Toast.LENGTH_SHORT).show(); return
        }
        if (rules.any { it.listenPort == listenPort }) {
            Toast.makeText(this, "Port $listenPort already in use", Toast.LENGTH_SHORT).show(); return
        }

        rules.add(ForwardRule(listenPort, targetHost, targetPort))
        adapter.notifyItemInserted(rules.size - 1)
        saveRules()

        // Clear inputs
        findViewById<EditText>(R.id.etListenPort).text.clear()
        findViewById<EditText>(R.id.etTargetHost).text.clear()
        findViewById<EditText>(R.id.etTargetPort).text.clear()
    }

    private fun toggleService() {
        if (PortForwardService.isRunning()) {
            val intent = Intent(this, PortForwardService::class.java).apply {
                action = PortForwardService.ACTION_STOP
            }
            startService(intent)
            Toast.makeText(this, "Stopping...", Toast.LENGTH_SHORT).show()
        } else {
            if (rules.isEmpty()) {
                Toast.makeText(this, "Add at least one forwarding rule", Toast.LENGTH_SHORT).show()
                return
            }
            saveSettings()
            val intent = Intent(this, PortForwardService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(intent)
            } else {
                startService(intent)
            }
            Toast.makeText(this, "Started ${rules.size} rule(s)", Toast.LENGTH_SHORT).show()
        }
        handler.postDelayed({ updateButtonState() }, 500)
    }

    private fun updateButtonState() {
        if (PortForwardService.isRunning()) {
            btnStartStop.text = "Stop"
            btnStartStop.setBackgroundColor(0xFFD32F2F.toInt())
        } else {
            btnStartStop.text = "Start"
            btnStartStop.setBackgroundColor(0xFF388E3C.toInt())
        }
    }

    private fun loadSettings() {
        val json = prefs.getString("rules", "[]") ?: "[]"
        rules.clear()
        try {
            val arr = JSONArray(json)
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                rules.add(ForwardRule(
                    obj.getInt("listen_port"),
                    obj.getString("target_host"),
                    obj.getInt("target_port")
                ))
            }
        } catch (_: Exception) {}
        adapter.notifyDataSetChanged()

        findViewById<EditText>(R.id.etMaxThreads).setText(prefs.getString("max_threads", "200"))
        findViewById<EditText>(R.id.etBufferSize).setText(prefs.getString("buffer_size", "65536"))
        findViewById<EditText>(R.id.etConnectTimeout).setText(prefs.getString("connect_timeout", "10"))
        findViewById<EditText>(R.id.etRecvTimeout).setText(prefs.getString("recv_timeout", "60"))
        findViewById<Switch>(R.id.swLogging).isChecked = prefs.getBoolean("logging", true)
    }

    private fun saveRules() {
        val arr = JSONArray()
        for (rule in rules) {
            arr.put(JSONObject().apply {
                put("listen_port", rule.listenPort)
                put("target_host", rule.targetHost)
                put("target_port", rule.targetPort)
            })
        }
        prefs.edit().putString("rules", arr.toString()).apply()
    }

    private fun saveSettings() {
        saveRules()
        prefs.edit().apply {
            putString("max_threads", findViewById<EditText>(R.id.etMaxThreads).text.toString())
            putString("buffer_size", findViewById<EditText>(R.id.etBufferSize).text.toString())
            putString("connect_timeout", findViewById<EditText>(R.id.etConnectTimeout).text.toString())
            putString("recv_timeout", findViewById<EditText>(R.id.etRecvTimeout).text.toString())
            putBoolean("logging", findViewById<Switch>(R.id.swLogging).isChecked)
            apply()
        }
    }

    override fun onSupportNavigateUp(): Boolean { finish(); return true }
}

class RuleAdapter(
    private val rules: List<ForwardRule>,
    private val onDelete: (Int) -> Unit
) : RecyclerView.Adapter<RuleAdapter.VH>() {

    class VH(view: View) : RecyclerView.ViewHolder(view) {
        val tvRule: TextView = view.findViewById(R.id.tvRule)
        val btnDelete: ImageButton = view.findViewById(R.id.btnDelete)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_forward_rule, parent, false)
        return VH(view)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val rule = rules[position]
        holder.tvRule.text = ":${rule.listenPort} → ${rule.targetHost}:${rule.targetPort}"
        holder.btnDelete.setOnClickListener { onDelete(position) }
    }

    override fun getItemCount() = rules.size
}
