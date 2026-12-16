package com.pckumanda.app

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

class MainActivity : Activity() {

    companion object {
        private const val PREFS = "pc_kumanda_prefs"
        private const val DEFAULT_DEVICE_ID = ""
        private const val DEFAULT_SECRET = ""
        private const val DEFAULT_MAC = ""
        private const val DEFAULT_IP = ""
        private const val DEFAULT_BROKER = ""
        private const val DEFAULT_PORT = 8883
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var mqtt: MqttTlsClient? = null
    private var lastNonce: String = ""
    private var lastPcNonce: String = ""
    private var espOnline: Boolean = false
    private var pcAgentOnline: Boolean = false
    private var pcState: String = "UNKNOWN"

    private lateinit var tvCloudStatus: TextView
    private lateinit var tvEspStatus: TextView
    private lateinit var tvEspMeta: TextView
    private lateinit var tvPcStatus: TextView
    private lateinit var tvAgentStatus: TextView
    private lateinit var pcDot: View
    private lateinit var espDot: View
    private lateinit var btnPower: Button
    private lateinit var btnShutdown: Button
    private lateinit var btnReboot: Button
    private lateinit var btnSleep: Button
    private lateinit var tvLog: TextView
    private val logs = ArrayDeque<String>()

    private fun dp(v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    private fun roundedBg(fillHex: String, radiusDp: Int, strokeHex: String? = null, strokeDp: Int = 1): GradientDrawable {
        return GradientDrawable().apply {
            setColor(Color.parseColor(fillHex))
            cornerRadius = dp(radiusDp).toFloat()
            if (strokeHex != null) {
                setStroke(dp(strokeDp), Color.parseColor(strokeHex))
            }
        }
    }

    private fun prefs() = getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private fun deviceId() = prefs().getString("device_id", DEFAULT_DEVICE_ID) ?: DEFAULT_DEVICE_ID
    private fun secret() = prefs().getString("secret", DEFAULT_SECRET) ?: DEFAULT_SECRET
    private fun pcMac() = prefs().getString("pc_mac", DEFAULT_MAC) ?: DEFAULT_MAC
    private fun pcIp() = prefs().getString("pc_ip", DEFAULT_IP) ?: DEFAULT_IP
    private fun brokerHost() = prefs().getString("broker", DEFAULT_BROKER) ?: DEFAULT_BROKER
    private fun brokerPort() = prefs().getInt("port", DEFAULT_PORT)
    private fun brokerUser() = prefs().getString("user", "") ?: ""
    private fun brokerPass() = prefs().getString("pass", "") ?: ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        @Suppress("DEPRECATION")
        window.statusBarColor = Color.parseColor("#0B1120")
        @Suppress("DEPRECATION")
        window.navigationBarColor = Color.parseColor("#0B1120")
        setContentView(buildUi())
        connectMqtt()
    }

    override fun onDestroy() {
        mqtt?.stop()
        super.onDestroy()
    }

    private fun buildUi(): View {
        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#0B1120"))
            isFillViewport = true
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(22), dp(20), dp(24))
        }

        // Top Header Bar
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleCol.addView(TextView(this).apply {
            text = "PC Kumanda v1.1"
            setTextColor(Color.parseColor("#F8FAFC"))
            textSize = 23f
            typeface = Typeface.DEFAULT_BOLD
        })
        tvCloudStatus = TextView(this).apply {
            text = "Bulut köprüsüne bağlanılıyor..."
            setTextColor(Color.parseColor("#94A3B8"))
            textSize = 13f
        }
        titleCol.addView(tvCloudStatus)
        header.addView(titleCol)

        val btnSettings = Button(this).apply {
            text = "Ayarlar"
            setTextColor(Color.parseColor("#E2E8F0"))
            textSize = 13f
            isAllCaps = false
            background = roundedBg("#1E293B", 12, "#334155")
            setPadding(dp(14), dp(8), dp(14), dp(8))
            setOnClickListener { showSettingsDialog() }
        }
        header.addView(btnSettings)
        root.addView(header)

        // Status Cards Row
        val statusRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(18) }
        }

        // PC Status Card
        val pcCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg("#162033", 18, "#25344D")
            setPadding(dp(16), dp(14), dp(16), dp(14))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8)
            }
        }
        val pcHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        pcDot = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(10), dp(10)).apply { marginEnd = dp(8) }
            background = roundedBg("#64748B", 10)
        }
        pcHeader.addView(pcDot)
        pcHeader.addView(TextView(this).apply {
            text = "MASAÜSTÜ PC"
            setTextColor(Color.parseColor("#94A3B8"))
            textSize = 11f
            typeface = Typeface.DEFAULT_BOLD
        })
        pcCard.addView(pcHeader)
        tvPcStatus = TextView(this).apply {
            text = "Bekleniyor..."
            setTextColor(Color.parseColor("#F8FAFC"))
            textSize = 19f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, dp(6), 0, dp(2))
        }
        pcCard.addView(tvPcStatus)
        pcCard.addView(TextView(this).apply {
            text = pcIp()
            setTextColor(Color.parseColor("#64748B"))
            textSize = 12f
        })
        statusRow.addView(pcCard)

        // ESP32 Status Card
        val espCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg("#162033", 18, "#25344D")
            setPadding(dp(16), dp(14), dp(16), dp(14))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(8)
            }
        }
        val espHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        espDot = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(10), dp(10)).apply { marginEnd = dp(8) }
            background = roundedBg("#64748B", 10)
        }
        espHeader.addView(espDot)
        espHeader.addView(TextView(this).apply {
            text = "ESP32 KÖPRÜ"
            setTextColor(Color.parseColor("#94A3B8"))
            textSize = 11f
            typeface = Typeface.DEFAULT_BOLD
        })
        espCard.addView(espHeader)
        tvEspStatus = TextView(this).apply {
            text = "Çevrimdışı"
            setTextColor(Color.parseColor("#F8FAFC"))
            textSize = 19f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, dp(6), 0, dp(2))
        }
        espCard.addView(tvEspStatus)
        tvEspMeta = TextView(this).apply {
            text = "Bağlantı yok"
            setTextColor(Color.parseColor("#64748B"))
            textSize = 12f
        }
        espCard.addView(tvEspMeta)
        statusRow.addView(espCard)
        root.addView(statusRow)

        // Big Power Button Container
        val powerBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = roundedBg("#131C2E", 24, "#1E293B")
            setPadding(dp(20), dp(22), dp(20), dp(18))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(16) }
        }

        btnPower = Button(this).apply {
            text = "⏻\nPC'Yİ AÇ"
            setTextColor(Color.WHITE)
            textSize = 20f
            typeface = Typeface.DEFAULT_BOLD
            isAllCaps = false
            background = roundedBg("#0284C7", 85, "#38BDF8", 3)
            layoutParams = LinearLayout.LayoutParams(dp(164), dp(164))
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                sendEspAction("WAKE")
            }
        }
        powerBox.addView(btnPower)

        powerBox.addView(TextView(this).apply {
            text = "ESP32 ile uzaktan Wake-on-LAN gönderir"
            setTextColor(Color.parseColor("#94A3B8"))
            textSize = 12f
            gravity = Gravity.CENTER
            setPadding(0, dp(12), 0, 0)
        })
        root.addView(powerBox)

        // PC Shutdown / Reboot / Sleep Control Card
        val pcCtrlBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg("#162033", 20, "#25344D")
            setPadding(dp(16), dp(14), dp(16), dp(16))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(14) }
        }

        val ctrlHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        ctrlHeader.addView(TextView(this).apply {
            text = "PC KAPATMA / KONTROL"
            setTextColor(Color.parseColor("#94A3B8"))
            textSize = 11f
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        tvAgentStatus = TextView(this).apply {
            text = "Ajan: Bekleniyor"
            setTextColor(Color.parseColor("#64748B"))
            textSize = 11f
            typeface = Typeface.DEFAULT_BOLD
        }
        ctrlHeader.addView(tvAgentStatus)
        pcCtrlBox.addView(ctrlHeader)

        btnShutdown = Button(this).apply {
            text = "⏻  Bilgisayarı Kapat"
            setTextColor(Color.WHITE)
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            isAllCaps = false
            background = roundedBg("#991B1B", 14, "#EF4444")
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(48)
            ).apply { topMargin = dp(12) }
            setOnClickListener {
                confirmPcAction(
                    "SHUTDOWN",
                    "Bilgisayarı Kapat",
                    "Masaüstü bilgisayar 5 saniye içinde tamamen kapatılacak. Emin misin?"
                )
            }
        }
        pcCtrlBox.addView(btnShutdown)

        val subPowerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        }
        btnReboot = Button(this).apply {
            text = "↻  Yeniden Başlat"
            setTextColor(Color.parseColor("#FDE68A"))
            textSize = 14f
            isAllCaps = false
            background = roundedBg("#3B280E", 14, "#D97706")
            layoutParams = LinearLayout.LayoutParams(0, dp(44), 1f).apply { marginEnd = dp(6) }
            setOnClickListener {
                confirmPcAction(
                    "REBOOT",
                    "Yeniden Başlat",
                    "Masaüstü bilgisayar yeniden başlatılacak. Emin misin?"
                )
            }
        }
        btnSleep = Button(this).apply {
            text = "☾  Uykuya Al"
            setTextColor(Color.parseColor("#DDD6FE"))
            textSize = 14f
            isAllCaps = false
            background = roundedBg("#2E1065", 14, "#7C3AED")
            layoutParams = LinearLayout.LayoutParams(0, dp(44), 1f).apply { marginStart = dp(6) }
            setOnClickListener {
                confirmPcAction(
                    "SLEEP",
                    "Uykuya Al",
                    "Masaüstü bilgisayar uyku moduna alınacak. Emin misin?"
                )
            }
        }
        subPowerRow.addView(btnReboot)
        subPowerRow.addView(btnSleep)
        pcCtrlBox.addView(subPowerRow)
        root.addView(pcCtrlBox)

        // Secondary Action Buttons
        val actionRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
        }

        val btnRefresh = Button(this).apply {
            text = "Durumu Yenile"
            setTextColor(Color.parseColor("#E2E8F0"))
            textSize = 13f
            isAllCaps = false
            background = roundedBg("#1E293B", 14, "#334155")
            layoutParams = LinearLayout.LayoutParams(0, dp(44), 1f).apply { marginEnd = dp(6) }
            setOnClickListener { sendEspAction("PING") }
        }
        actionRow.addView(btnRefresh)

        val btnLocalWol = Button(this).apply {
            text = "Ev Wi-Fi Direkt Aç"
            setTextColor(Color.parseColor("#38BDF8"))
            textSize = 13f
            isAllCaps = false
            background = roundedBg("#162033", 14, "#0284C7")
            layoutParams = LinearLayout.LayoutParams(0, dp(44), 1f).apply { marginStart = dp(6) }
            setOnClickListener { sendDirectLocalWol() }
        }
        actionRow.addView(btnLocalWol)
        root.addView(actionRow)

        // Log Card
        val logCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg("#0F172A", 16, "#1E293B")
            setPadding(dp(14), dp(12), dp(14), dp(14))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(14) }
        }
        logCard.addView(TextView(this).apply {
            text = "CANLI GÜNLÜK"
            setTextColor(Color.parseColor("#64748B"))
            textSize = 11f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, 0, 0, dp(6))
        })
        tvLog = TextView(this).apply {
            text = "Uygulama başlatıldı."
            setTextColor(Color.parseColor("#CBD5E1"))
            textSize = 12f
            typeface = Typeface.MONOSPACE
        }
        logCard.addView(tvLog)
        root.addView(logCard)

        scroll.addView(root)
        return scroll
    }

    private fun log(msg: String) {
        val ts = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
        mainHandler.post {
            logs.addFirst("[$ts] $msg")
            while (logs.size > 12) logs.removeLast()
            tvLog.text = logs.joinToString("\n")
        }
    }

    private fun updateUiState() {
        mainHandler.post {
            if (espOnline) {
                tvEspStatus.text = "Çevrimiçi"
                tvEspStatus.setTextColor(Color.parseColor("#4ADE80"))
                espDot.background = roundedBg("#22C55E", 10)
            } else {
                tvEspStatus.text = "Çevrimdışı"
                tvEspStatus.setTextColor(Color.parseColor("#F87171"))
                espDot.background = roundedBg("#EF4444", 10)
                tvEspMeta.text = "ESP32 bekleniyor"
            }

            if (pcAgentOnline) {
                tvAgentStatus.text = "Ajan: Hazır ✓"
                tvAgentStatus.setTextColor(Color.parseColor("#4ADE80"))
                btnShutdown.alpha = 1.0f
                btnReboot.alpha = 1.0f
                btnSleep.alpha = 1.0f
            } else {
                tvAgentStatus.text = "Ajan: Çevrimdışı"
                tvAgentStatus.setTextColor(Color.parseColor("#94A3B8"))
                btnShutdown.alpha = 0.5f
                btnReboot.alpha = 0.5f
                btnSleep.alpha = 0.5f
            }

            val effectivePc = if (pcAgentOnline) "ON" else pcState
            when (effectivePc) {
                "ON" -> {
                    tvPcStatus.text = "AÇIK"
                    tvPcStatus.setTextColor(Color.parseColor("#4ADE80"))
                    pcDot.background = roundedBg("#22C55E", 10)
                    btnPower.text = "⏻\nPC AÇIK"
                    btnPower.background = roundedBg("#15803D", 85, "#4ADE80", 3)
                }
                "OFF" -> {
                    tvPcStatus.text = "KAPALI"
                    tvPcStatus.setTextColor(Color.parseColor("#FBBF24"))
                    pcDot.background = roundedBg("#F59E0B", 10)
                    btnPower.text = "⏻\nPC'Yİ AÇ"
                    btnPower.background = roundedBg("#0284C7", 85, "#38BDF8", 3)
                }
                else -> {
                    tvPcStatus.text = "Bilinmiyor"
                    tvPcStatus.setTextColor(Color.parseColor("#CBD5E1"))
                    pcDot.background = roundedBg("#64748B", 10)
                    btnPower.text = "⏻\nPC'Yİ AÇ"
                    btnPower.background = roundedBg("#0284C7", 85, "#38BDF8", 3)
                }
            }
        }
    }

    private fun connectMqtt() {
        mqtt?.stop()
        val devId = deviceId()
        val host = brokerHost()
        if (host.isBlank() || devId.isBlank() || secret().isBlank()) {
            mainHandler.post {
                tvCloudStatus.text = "Ayarlar gerekli (⚙)"
                tvCloudStatus.setTextColor(Color.parseColor("#FBBF24"))
            }
            log("! Lütfen ⚙ Ayarlar menüsünden Broker, Device ID ve HMAC Secret bilgilerini girin.")
            return
        }
        val topics = listOf(
            "pcwake/$devId/status",
            "pcwake/$devId/ack",
            "pcwake/$devId/pc_status",
            "pcwake/$devId/pc_ack"
        )
        val cid = "android-pckumanda-" + (System.currentTimeMillis() % 100000)

        log("TLS MQTT bağlanılıyor: $host:${brokerPort()}")
        val client = MqttTlsClient(
            host = host,
            port = brokerPort(),
            clientId = cid,
            username = brokerUser(),
            password = brokerPass(),
            onConnected = {
                mainHandler.post {
                    tvCloudStatus.text = "Bulut bağlı (TLS Şifreli)"
                    tvCloudStatus.setTextColor(Color.parseColor("#4ADE80"))
                }
                log("Bulut köprüsüne bağlandı.")
            },
            onDisconnected = { reason ->
                mainHandler.post {
                    tvCloudStatus.text = "Yeniden bağlanılıyor..."
                    tvCloudStatus.setTextColor(Color.parseColor("#FBBF24"))
                }
                log("Bağlantı koptu: $reason")
            },
            onMessage = { topic, payload ->
                handleMqttMessage(topic, payload)
            }
        )
        mqtt = client
        client.start(topics)
    }

    private fun handleMqttMessage(topic: String, payload: String) {
        try {
            val json = JSONObject(payload)
            when {
                topic.endsWith("/pc_status") -> {
                    pcAgentOnline = json.optBoolean("agent", false)
                    val n = json.optString("nonce", "")
                    if (n.isNotEmpty()) lastPcNonce = n
                    updateUiState()
                }
                topic.endsWith("/pc_ack") -> {
                    val ok = json.optBoolean("ok", false)
                    val msg = json.optString("msg", "")
                    when (msg) {
                        "SHUTDOWN_OK" -> log("✓ Bilgisayar 5 saniye içinde kapatılıyor...")
                        "REBOOT_OK" -> log("✓ Bilgisayar yeniden başlatılıyor...")
                        "SLEEP_OK" -> log("✓ Bilgisayar uykuya alınıyor...")
                        "AUTH_FAIL" -> log("! Kapatma yetkisi yenilendi, tekrar deneyin.")
                        else -> log(if (ok) "✓ PC: $msg" else "! PC Hata: $msg")
                    }
                }
                topic.endsWith("/status") -> {
                    espOnline = json.optBoolean("online", false)
                    pcState = json.optString("pc", "UNKNOWN")
                    val n = json.optString("nonce", "")
                    if (n.isNotEmpty()) lastNonce = n
                    val ip = json.optString("ip", "")
                    val rssi = json.optInt("rssi", 0)
                    mainHandler.post {
                        if (espOnline && ip.isNotEmpty()) {
                            tvEspMeta.text = "$ip  (${rssi} dBm)"
                        }
                    }
                    updateUiState()
                }
                topic.endsWith("/ack") -> {
                    val ok = json.optBoolean("ok", false)
                    val msg = json.optString("msg", "")
                    val pc = json.optString("pc", "")
                    if (pc.isNotEmpty()) pcState = pc
                    updateUiState()
                    when (msg) {
                        "WOL_SENT" -> log("✓ ESP32 Wake-on-LAN paketini gönderdi! PC açılıyor...")
                        "PONG" -> log("✓ Durum güncellendi: PC $pcState")
                        "AUTH_FAIL" -> log("! Yetki yenileniyor, tekrar deneyin.")
                        else -> log(if (ok) "✓ $msg" else "! Hata: $msg")
                    }
                }
            }
        } catch (e: Exception) {
            log("Mesaj çözülemedi: ${e.message}")
        }
    }

    private fun hmacSha256Hex(key: String, data: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        return mac.doFinal(data.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }

    private fun sendEspAction(action: String) {
        val client = mqtt
        if (client == null || !client.isConnected()) {
            log("! Bulut bağlantısı hazır değil, bekleniyor...")
            return
        }
        if (!espOnline || lastNonce.isEmpty()) {
            log("! ESP32 henüz çevrimiçi değil (Wi-Fi/güç kontrol edin).")
            return
        }

        val nonce = lastNonce
        val sig = hmacSha256Hex(secret(), "$action:$nonce")
        val body = JSONObject().apply {
            put("act", action)
            put("nonce", nonce)
            put("sig", sig)
        }.toString()

        val cmdTopic = "pcwake/${deviceId()}/cmd"
        Thread {
            val sent = client.publish(cmdTopic, body, retain = false)
            if (sent) {
                log("→ ESP32 komutu gönderildi ($action)...")
            } else {
                log("! Komut gönderilemedi.")
            }
        }.start()
    }

    private fun confirmPcAction(action: String, title: String, message: String) {
        if (!pcAgentOnline || lastPcNonce.isEmpty()) {
            log("! PC Kapatma Ajanı şu an çevrimdışı (PC kapalı veya ajan çalışmıyor).")
            return
        }
        AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage(message)
            .setPositiveButton("Evet") { _, _ ->
                sendPcAction(action)
            }
            .setNegativeButton("İptal", null)
            .show()
    }

    private fun sendPcAction(action: String) {
        val client = mqtt
        if (client == null || !client.isConnected()) {
            log("! Bulut bağlantısı hazır değil.")
            return
        }
        if (!pcAgentOnline || lastPcNonce.isEmpty()) {
            log("! PC Kapatma Ajanı çevrimdışı.")
            return
        }
        val nonce = lastPcNonce
        val sig = hmacSha256Hex(secret(), "$action:$nonce")
        val body = JSONObject().apply {
            put("act", action)
            put("nonce", nonce)
            put("sig", sig)
        }.toString()

        val cmdTopic = "pcwake/${deviceId()}/pc_cmd"
        Thread {
            val sent = client.publish(cmdTopic, body, retain = false)
            if (sent) {
                log("→ PC komutu gönderildi ($action)...")
            } else {
                log("! PC komutu gönderilemedi.")
            }
        }.start()
    }

    private fun sendDirectLocalWol() {
        val macClean = pcMac().replace(":", "").replace("-", "").trim()
        if (macClean.length != 12) {
            log("! Geçersiz MAC adresi: ${pcMac()}")
            return
        }
        Thread {
            try {
                val macBytes = ByteArray(6) { i ->
                    macClean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
                }
                val magic = ByteArray(6 + 16 * 6)
                for (i in 0 until 6) magic[i] = 0xFF.toByte()
                for (i in 0 until 16) System.arraycopy(macBytes, 0, magic, 6 + i * 6, 6)

                val ipParts = pcIp().split(".")
                val subnetBroadcast = if (ipParts.size == 4) {
                    "${ipParts[0]}.${ipParts[1]}.${ipParts[2]}.255"
                } else "255.255.255.255"

                DatagramSocket().use { sock ->
                    sock.broadcast = true
                    repeat(3) {
                        sock.send(DatagramPacket(magic, magic.size, InetAddress.getByName("255.255.255.255"), 9))
                        sock.send(DatagramPacket(magic, magic.size, InetAddress.getByName(subnetBroadcast), 9))
                        Thread.sleep(100)
                    }
                }
                log("✓ Yerel Wi-Fi'dan direkt WoL gönderildi (${pcMac()})")
            } catch (e: Exception) {
                log("! Yerel WoL hatası: ${e.message}")
            }
        }.start()
    }

    private fun showSettingsDialog() {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(8))
        }
        fun field(label: String, initial: String, numeric: Boolean = false, masked: Boolean = false): EditText {
            box.addView(TextView(this).apply {
                text = label
                textSize = 12f
                setPadding(0, dp(8), 0, dp(2))
            })
            return EditText(this).apply {
                setText(initial)
                if (numeric) {
                    inputType = InputType.TYPE_CLASS_NUMBER
                } else if (masked) {
                    inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                }
                box.addView(this)
            }
        }

        val etMac = field("PC MAC Adresi", pcMac())
        val etIp = field("PC Yerel IP", pcIp())
        val etBroker = field("MQTT Broker (TLS)", brokerHost())
        val etPort = field("MQTT Port", brokerPort().toString(), numeric = true)
        val etUser = field("MQTT Kullanıcı Adı (opsiyonel)", brokerUser())
        val etPass = field("MQTT Şifre (opsiyonel)", brokerPass(), masked = true)
        val etDevId = field("ESP32 Device ID", deviceId())
        val etSecret = field("HMAC Paylaşılan Gizli Anahtar (Secret)", secret(), masked = true)

        val scroll = ScrollView(this).apply { addView(box) }

        AlertDialog.Builder(this)
            .setTitle("Bağlantı Ayarları")
            .setView(scroll)
            .setPositiveButton("Kaydet") { _, _ ->
                prefs().edit()
                    .putString("pc_mac", etMac.text.toString().trim())
                    .putString("pc_ip", etIp.text.toString().trim())
                    .putString("broker", etBroker.text.toString().trim())
                    .putInt("port", etPort.text.toString().trim().toIntOrNull() ?: DEFAULT_PORT)
                    .putString("user", etUser.text.toString().trim())
                    .putString("pass", etPass.text.toString())
                    .putString("device_id", etDevId.text.toString().trim())
                    .putString("secret", etSecret.text.toString().trim())
                    .apply()
                log("Ayarlar kaydedildi, yeniden bağlanılıyor...")
                connectMqtt()
            }
            .setNegativeButton("İptal", null)
            .show()
    }
}
