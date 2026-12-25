package com.litevpn.app

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.util.Base64
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.net.URL
import java.net.URLDecoder
import java.util.Collections
import java.util.Locale
import kotlin.concurrent.thread

data class VlessProfile(
    val name: String,
    val address: String,
    val port: Int,
    val uuid: String,
    val security: String,
    val network: String,
    val rawUri: String,
    val params: Map<String, String>
)

class MainActivity : AppCompatActivity() {

    private lateinit var btnImport: Button
    private lateinit var btnConnect: TextView
    private lateinit var btnSpeedTest: Button
    private lateinit var tvStatus: TextView
    private lateinit var tvPing: TextView
    private lateinit var tvSpeed: TextView
    private lateinit var statsCard: LinearLayout
    private lateinit var rvProfiles: RecyclerView

    private val profiles = mutableListOf<VlessProfile>()
    private val xrayLogs = Collections.synchronizedList(mutableListOf<String>())
    private var selectedIndex = -1
    private var xrayProcess: Process? = null
    private var isConnected = false

    private val socksPort = 10808
    private val httpPort = 10809

    private lateinit var adapter: ProfileAdapter

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        btnImport = findViewById(R.id.btnImport)
        btnConnect = findViewById(R.id.btnConnect)
        btnSpeedTest = findViewById(R.id.btnSpeedTest)
        tvStatus = findViewById(R.id.tvStatus)
        tvPing = findViewById(R.id.tvPing)
        tvSpeed = findViewById(R.id.tvSpeed)
        statsCard = findViewById(R.id.statsCard)
        rvProfiles = findViewById(R.id.rvProfiles)

        statsCard.background = makeCardBg("#151B28", "#242E42", 18f)
        updateConnectButtonStyle(false)

        adapter = ProfileAdapter()
        rvProfiles.layoutManager = LinearLayoutManager(this)
        rvProfiles.adapter = adapter

        loadSavedProfiles()

        btnImport.setOnClickListener { importFromClipboard() }
        btnConnect.setOnClickListener { toggleConnection() }
        btnSpeedTest.setOnClickListener { runSpeedTest() }
    }

    override fun onDestroy() {
        stopXray()
        super.onDestroy()
    }

    private fun importFromClipboard() {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val text = clipboard.primaryClip?.getItemAt(0)?.text?.toString()?.trim()
        if (text.isNullOrEmpty()) {
            Toast.makeText(this, "Буфер обмена пуст", Toast.LENGTH_SHORT).show()
            return
        }

        if (text.startsWith("http://") || text.startsWith("https://")) {
            tvStatus.text = "Загружаю подписку..."
            lifecycleScope.launch {
                val imported = withContext(Dispatchers.IO) {
                    try {
                        val conn = URL(text).openConnection() as HttpURLConnection
                        conn.connectTimeout = 8000
                        conn.readTimeout = 8000
                        conn.setRequestProperty("User-Agent", "LiteVPN/1.0")
                        val body = conn.inputStream.bufferedReader().readText()
                        parseMultiple(body)
                    } catch (e: Exception) {
                        emptyList()
                    }
                }
                addProfiles(imported)
            }
        } else {
            val imported = parseMultiple(text)
            addProfiles(imported)
        }
    }

    private fun addProfiles(newList: List<VlessProfile>) {
        if (newList.isEmpty()) {
            Toast.makeText(this, "Не нашёл vless:// ссылок", Toast.LENGTH_SHORT).show()
            tvStatus.text = if (isConnected) "Подключено" else "Отключено"
            return
        }
        profiles.addAll(newList)
        if (selectedIndex == -1) selectedIndex = 0
        saveProfiles()
        adapter.notifyDataSetChanged()
        tvStatus.text = "Добавлено профилей: ${newList.size}"
        Toast.makeText(this, "Импортировано: ${newList.size}", Toast.LENGTH_SHORT).show()
    }

    private fun toggleConnection() {
        if (isConnected) {
            stopXray()
            isConnected = false
            updateConnectButtonStyle(false)
            tvStatus.text = "Отключено"
            tvPing.text = "-- ms"
            tvSpeed.text = "-- Mbps"
            return
        }

        if (selectedIndex !in profiles.indices) {
            Toast.makeText(this, "Сначала добавь и выбери профиль", Toast.LENGTH_SHORT).show()
            return
        }

        val profile = profiles[selectedIndex]
        tvStatus.text = "Запуск Xray (${profile.name})..."

        lifecycleScope.launch {
            val error = withContext(Dispatchers.IO) { startXray(profile) }
            if (error == null) {
                isConnected = true
                updateConnectButtonStyle(true)
                tvStatus.text = "Xray активен • HTTP :$httpPort / SOCKS :$socksPort"
                runPingOnly()
            } else {
                isConnected = false
                updateConnectButtonStyle(false)
                tvStatus.text = "Ошибка запуска Xray"
                showErrorDialog(error)
            }
        }
    }

    private fun showErrorDialog(errorText: String) {
        AlertDialog.Builder(this)
            .setTitle("Причина ошибки Xray")
            .setMessage(errorText)
            .setPositiveButton("Копировать") { _, _ ->
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("xray_error", errorText))
                Toast.makeText(this, "Лог скопирован", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Закрыть", null)
            .show()
    }

    private fun startXray(profile: VlessProfile): String? {
        stopXray()
        xrayLogs.clear()
        return try {
            val configJson = buildXrayConfig(profile)
            val configFile = File(filesDir, "config.json")
            configFile.writeText(configJson)

            val libDir = File(applicationInfo.nativeLibraryDir)
            val binFile = File(libDir, "libxray.so")
            if (!binFile.exists()) {
                val filesList = libDir.list()?.joinToString(", ") ?: "пусто"
                return "Файл libxray.so не найден в ${libDir.absolutePath}\nСодержимое папки: $filesList"
            }

            val pb = ProcessBuilder(binFile.absolutePath, "run", "-c", configFile.absolutePath)
            pb.directory(filesDir)
            pb.environment()["XRAY_LOCATION_ASSET"] = filesDir.absolutePath
            pb.redirectErrorStream(true)
            val proc = pb.start()
            xrayProcess = proc

            thread(isDaemon = true, name = "xray-log-reader") {
                try {
                    proc.inputStream.bufferedReader().forEachLine { line ->
                        synchronized(xrayLogs) {
                            if (xrayLogs.size >= 80) xrayLogs.removeAt(0)
                            xrayLogs.add(line)
                        }
                    }
                } catch (_: Exception) {
                }
            }

            var ready = false
            for (i in 0 until 20) {
                if (!proc.isAlive) break
                if (isPortOpen(httpPort)) {
                    ready = true
                    break
                }
                Thread.sleep(100)
            }

            if (proc.isAlive && ready) {
                null
            } else if (proc.isAlive) {
                val logs = synchronized(xrayLogs) { xrayLogs.joinToString("\n") }.ifBlank { "нет вывода" }
                stopXray()
                "Xray запустился, но порт $httpPort не открылся:\n\n$logs"
            } else {
                Thread.sleep(100)
                val logs = synchronized(xrayLogs) { xrayLogs.joinToString("\n") }.ifBlank { "нет вывода" }
                val code = try { proc.exitValue() } catch (_: Exception) { -1 }
                "Xray завершился (код $code):\n\n$logs"
            }
        } catch (e: Exception) {
            "Исключение: ${e.javaClass.simpleName}\n${e.message}"
        }
    }

    private fun isPortOpen(port: Int): Boolean {
        return try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress("127.0.0.1", port), 150)
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun stopXray() {
        try {
            xrayProcess?.destroy()
            xrayProcess = null
        } catch (_: Exception) {
        }
    }

    private fun runPingOnly() {
        lifecycleScope.launch {
            tvPing.text = "..."
            val ms = withContext(Dispatchers.IO) { measurePing() }
            tvPing.text = if (ms >= 0) "$ms ms" else "ERR"
        }
    }

    private fun runSpeedTest() {
        if (!isConnected) {
            Toast.makeText(this, "Сначала нажми START", Toast.LENGTH_SHORT).show()
            return
        }
        btnSpeedTest.isEnabled = false
        tvSpeed.text = "Тест..."

        lifecycleScope.launch {
            val ms = withContext(Dispatchers.IO) { measurePing() }
            tvPing.text = if (ms >= 0) "$ms ms" else "ERR"

            val mbps = withContext(Dispatchers.IO) { measureDownloadSpeed() }
            tvSpeed.text = if (mbps >= 0) String.format(Locale.US, "%.1f Mbps", mbps) else "ERR"
            btnSpeedTest.isEnabled = true
        }
    }

    private fun measurePing(): Long {
        return try {
            val proxy = Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", httpPort))
            val start = System.currentTimeMillis()
            val conn = URL("https://www.gstatic.com/generate_204").openConnection(proxy) as HttpURLConnection
            conn.connectTimeout = 6000
            conn.readTimeout = 6000
            conn.responseCode
            conn.disconnect()
            System.currentTimeMillis() - start
        } catch (e: Exception) {
            -1L
        }
    }

    private fun measureDownloadSpeed(): Double {
        return try {
            val proxy = Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", httpPort))
            val conn = URL("https://speed.cloudflare.com/__down?bytes=10000000").openConnection(proxy) as HttpURLConnection
            conn.connectTimeout = 8000
            conn.readTimeout = 15000
            val start = System.nanoTime()
            val buf = ByteArray(16384)
            var total = 0L
            conn.inputStream.use { input ->
                while (true) {
                    val read = input.read(buf)
                    if (read == -1) break
                    total += read
                }
            }
            conn.disconnect()
            val seconds = (System.nanoTime() - start) / 1_000_000_000.0
            if (seconds <= 0.0) -1.0 else (total * 8.0) / (seconds * 1_000_000.0)
        } catch (e: Exception) {
            -1.0
        }
    }

    private fun parseMultiple(raw: String): List<VlessProfile> {
        val text = if (!raw.contains("vless://")) {
            try {
                var clean = raw.replace("\\s".toRegex(), "")
                    .replace('-', '+')
                    .replace('_', '/')
                val rem = clean.length % 4
                if (rem != 0) clean += "=".repeat(4 - rem)
                String(Base64.decode(clean, Base64.DEFAULT))
            } catch (e: Exception) {
                raw
            }
        } else raw

        return text.lines()
            .map { it.trim() }
            .filter { it.startsWith("vless://") }
            .mapNotNull { parseVlessUri(it) }
    }

    private fun parseVlessUri(uriStr: String): VlessProfile? {
        return try {
            val uri = Uri.parse(uriStr)
            val uuid = uri.userInfo ?: return null
            val host = uri.host ?: return null
            val port = if (uri.port > 0) uri.port else 443
            val rawName = uri.fragment ?: "$host:$port"
            val name = URLDecoder.decode(rawName, "UTF-8")

            val params = mutableMapOf<String, String>()
            for (key in uri.queryParameterNames) {
                uri.getQueryParameter(key)?.let { params[key] = it }
            }

            val security = params["security"]?.takeIf { it.isNotEmpty() } ?: "none"
            val network = params["type"]?.takeIf { it.isNotEmpty() } ?: "tcp"

            VlessProfile(name, host, port, uuid, security, network, uriStr, params)
        } catch (e: Exception) {
            null
        }
    }

    private fun buildXrayConfig(p: VlessProfile): String {
        val root = JSONObject()

        root.put("log", JSONObject().put("loglevel", "warning"))
        root.put("dns", JSONObject().put("servers", JSONArray().put("1.1.1.1").put("8.8.8.8")))

        val inbounds = JSONArray()
            .put(
                JSONObject()
                    .put("tag", "socks")
                    .put("port", socksPort)
                    .put("listen", "127.0.0.1")
                    .put("protocol", "socks")
                    .put("settings", JSONObject().put("udp", true))
            )
            .put(
                JSONObject()
                    .put("tag", "http")
                    .put("port", httpPort)
                    .put("listen", "127.0.0.1")
                    .put("protocol", "http")
            )
        root.put("inbounds", inbounds)

        val user = JSONObject()
            .put("id", p.uuid)
            .put("encryption", p.params["encryption"]?.takeIf { it.isNotEmpty() } ?: "none")
        val flow = p.params["flow"]
        if (!flow.isNullOrEmpty() && (p.network == "tcp" || p.network == "raw")) {
            user.put("flow", flow)
        }

        val vnext = JSONArray().put(
            JSONObject()
                .put("address", p.address)
                .put("port", p.port)
                .put("users", JSONArray().put(user))
        )

        val streamSettings = JSONObject()
            .put("network", p.network)
            .put("security", p.security)

        val fp = p.params["fp"]?.takeIf { it.isNotEmpty() } ?: "chrome"

        if (p.security == "reality") {
            streamSettings.put(
                "realitySettings",
                JSONObject()
                    .put("serverName", p.params["sni"] ?: "")
                    .put("fingerprint", fp)
                    .put("publicKey", p.params["pbk"] ?: "")
                    .put("shortId", p.params["sid"] ?: "")
                    .put("spiderX", p.params["spx"]?.takeIf { it.isNotEmpty() } ?: "/")
            )
        } else if (p.security == "tls") {
            val tls = JSONObject()
                .put("serverName", p.params["sni"]?.takeIf { it.isNotEmpty() } ?: p.address)
                .put("fingerprint", fp)
            p.params["alpn"]?.takeIf { it.isNotEmpty() }?.let { alpnStr ->
                val arr = JSONArray()
                alpnStr.split(",").map { it.trim() }.filter { it.isNotEmpty() }.forEach { arr.put(it) }
                if (arr.length() > 0) tls.put("alpn", arr)
            }
            streamSettings.put("tlsSettings", tls)
        }

        when (p.network) {
            "xhttp", "splithttp" -> {
                val xhttp = JSONObject()
                    .put("path", p.params["path"]?.takeIf { it.isNotEmpty() } ?: "/")
                p.params["host"]?.takeIf { it.isNotEmpty() }?.let { xhttp.put("host", it) }
                p.params["mode"]?.takeIf { it.isNotEmpty() }?.let { xhttp.put("mode", it) }
                p.params["extra"]?.takeIf { it.isNotEmpty() }?.let { extraStr ->
                    try {
                        xhttp.put("extra", JSONObject(extraStr))
                    } catch (_: Exception) {
                    }
                }
                streamSettings.put("xhttpSettings", xhttp)
            }
            "grpc" -> {
                streamSettings.put(
                    "grpcSettings",
                    JSONObject()
                        .put("serviceName", p.params["serviceName"] ?: "")
                        .put("multiMode", p.params["mode"] == "multi")
                )
            }
            "httpupgrade" -> {
                val hu = JSONObject().put("path", p.params["path"]?.takeIf { it.isNotEmpty() } ?: "/")
                p.params["host"]?.takeIf { it.isNotEmpty() }?.let { hu.put("host", it) }
                streamSettings.put("httpupgradeSettings", hu)
            }
            "ws" -> {
                val ws = JSONObject().put("path", p.params["path"]?.takeIf { it.isNotEmpty() } ?: "/")
                p.params["host"]?.takeIf { it.isNotEmpty() }?.let {
                    ws.put("headers", JSONObject().put("Host", it))
                }
                streamSettings.put("wsSettings", ws)
            }
        }

        val outbound = JSONObject()
            .put("tag", "proxy")
            .put("protocol", "vless")
            .put("settings", JSONObject().put("vnext", vnext))
            .put("streamSettings", streamSettings)

        root.put("outbounds", JSONArray().put(outbound))
        return root.toString(2)
    }

    private fun saveProfiles() {
        val arr = JSONArray()
        profiles.forEach { arr.put(it.rawUri) }
        getSharedPreferences("litevpn", Context.MODE_PRIVATE)
            .edit()
            .putString("uris", arr.toString())
            .putInt("selected", selectedIndex)
            .apply()
    }

    private fun loadSavedProfiles() {
        val prefs = getSharedPreferences("litevpn", Context.MODE_PRIVATE)
        val raw = prefs.getString("uris", null) ?: return
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                parseVlessUri(arr.getString(i))?.let { profiles.add(it) }
            }
            selectedIndex = prefs.getInt("selected", if (profiles.isNotEmpty()) 0 else -1)
            adapter.notifyDataSetChanged()
        } catch (_: Exception) {
        }
    }

    private fun updateConnectButtonStyle(active: Boolean) {
        val bg = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.parseColor(if (active) "#0D3B32" else "#151B28"))
            setStroke(8, Color.parseColor(if (active) "#00E5A0" else "#2B3750"))
        }
        btnConnect.background = bg
        btnConnect.text = if (active) "ON" else "START"
        btnConnect.setTextColor(Color.parseColor(if (active) "#00E5A0" else "#FFFFFF"))
    }

    private fun makeCardBg(fillHex: String, strokeHex: String, radiusDp: Float): GradientDrawable {
        val density = resources.displayMetrics.density
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusDp * density
            setColor(Color.parseColor(fillHex))
            setStroke((1.5f * density).toInt(), Color.parseColor(strokeHex))
        }
    }

    inner class ProfileAdapter : RecyclerView.Adapter<ProfileAdapter.Holder>() {
        inner class Holder(val root: LinearLayout, val title: TextView, val badge: TextView) :
            RecyclerView.ViewHolder(root)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val density = resources.displayMetrics.density
            val root = LinearLayout(parent.context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                val p = (14 * density).toInt()
                setPadding(p, p, p, p)
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = (10 * density).toInt() }
            }
            val title = TextView(parent.context).apply {
                textSize = 15f
                setTextColor(Color.WHITE)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            val badge = TextView(parent.context).apply {
                textSize = 11f
                setTextColor(Color.parseColor("#00E5A0"))
                setPadding((8 * density).toInt(), (4 * density).toInt(), (8 * density).toInt(), (4 * density).toInt())
            }
            root.addView(title)
            root.addView(badge)
            return Holder(root, title, badge)
        }

        override fun getItemCount() = profiles.size

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val item = profiles[position]
            val selected = position == selectedIndex
            holder.title.text = item.name
            holder.badge.text = "${item.security.uppercase()} • ${item.network.uppercase()}"
            holder.badge.background = makeCardBg("#102926", "#1D4D42", 8f)
            holder.root.background = makeCardBg(
                if (selected) "#1A2538" else "#151B28",
                if (selected) "#00E5A0" else "#242E42",
                14f
            )
            holder.root.setOnClickListener {
                selectedIndex = holder.bindingAdapterPosition
                saveProfiles()
                notifyDataSetChanged()
            }
            holder.root.setOnLongClickListener {
                val pos = holder.bindingAdapterPosition
                if (pos in profiles.indices) {
                    profiles.removeAt(pos)
                    if (selectedIndex >= profiles.size) selectedIndex = profiles.size - 1
                    saveProfiles()
                    notifyDataSetChanged()
                }
                true
            }
        }
    }
}
