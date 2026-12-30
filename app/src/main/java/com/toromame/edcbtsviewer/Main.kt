package com.toromame.edcbtsviewer

import android.app.Activity
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.graphics.Color
import android.media.MediaCodecList
import android.view.Gravity
import android.view.SurfaceView
import android.view.View
import android.view.WindowManager
import android.content.pm.ActivityInfo
import android.graphics.drawable.GradientDrawable
import android.view.ViewGroup
import java.io.BufferedReader
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.pm.PackageManager
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.io.InputStreamReader
import android.widget.*
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.ts.TsExtractor
import java.io.InputStream
import java.net.*
import java.util.concurrent.atomic.AtomicBoolean

class MainActivity : Activity() {
    private val analyzer = TsAnalyzer()
    private val running = AtomicBoolean(false)
    private var worker: Thread? = null
    private var udpSocket: DatagramSocket? = null
    private var tcpSocket: Socket? = null
    private var tcpServer: ServerSocket? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    @Volatile private var status = "停止中"
    @Volatile private var sourceAddr = "-"
    @Volatile private var startTimeMs = 0L
    @Volatile private var forwardErrors = 0L
    @Volatile private var forwardedBytes = 0L
    @Volatile private var datagrams = 0L
    @Volatile private var lastDatagramSize = 0
    @Volatile private var maxDatagramSize = 0
    @Volatile private var rawDatagrams = 0L
    @Volatile private var lastReceiveMs = 0L
    @Volatile private var lastRawSource = "-"
    @Volatile private var udpBindState = "未bind"
    @Volatile private var decodePath = "-"
    @Volatile private var droppedFrames = 0L
    private val sourceLock = UdpSourceLock()
    private val playerFeed = PlayerFeed()
    private var player: ExoPlayer? = null
    @Volatile private var videoEnabled = true
    @Volatile private var firstFrameRendered = false
    @Volatile private var playerError: String? = null
    private var serviceIdsInSpinner: List<Int> = emptyList()
    private var suppressSpinnerEvent = false
    private val headerStripper = SendTsTcpHeaderStripper()
    private val logLines = ArrayDeque<String>()

    private lateinit var deviceIpView: TextView
    private var uiTick = 0
    private lateinit var statsView: TextView
    private lateinit var pidView: TextView
    private lateinit var logView: TextView
    private lateinit var udpPortInput: EditText
    private lateinit var tcpHostInput: EditText
    private lateinit var tcpPortInput: EditText
    private lateinit var fwdUdpCheck: CheckBox
    private lateinit var fwdUdpHost: EditText
    private lateinit var fwdUdpPort: EditText
    private lateinit var fwdTcpCheck: CheckBox
    private lateinit var fwdTcpHost: EditText
    private lateinit var fwdTcpPort: EditText
    private lateinit var videoCheck: CheckBox
    private lateinit var serviceSpinner: Spinner
    private lateinit var surfaceView: SurfaceView
    private lateinit var videoOverlay: TextView
    private lateinit var videoContainer: FrameLayout

    private var miraConnection: HttpURLConnection? = null
    private var miraServices: List<MiraService> = emptyList()
    @Volatile private var miraVersion = ""
    private lateinit var miraUrlInput: EditText
    private lateinit var miraServiceSpinner: Spinner
    private lateinit var miraDecodeCheck: CheckBox
    private lateinit var miraStatusView: TextView
    private lateinit var edcbPanel: LinearLayout
    private lateinit var miraPanel: LinearLayout
    private lateinit var edcbTabBtn: Button
    private lateinit var miraTabBtn: Button
    private lateinit var detailPanel: LinearLayout
    private var fullscreen = false
    private var fsContainer: FrameLayout? = null
    private var fsControls: LinearLayout? = null
    private var videoParent: ViewGroup? = null
    private var videoIndex = 0

    private lateinit var epgSourceSpinner: Spinner
    private lateinit var epgView: TextView
    private lateinit var timerView: TextView
    @Volatile private var epgPrograms: List<MiraProgram> = emptyList()
    @Volatile private var epgServiceId = -1
    @Volatile private var epgFetchedAt = 0L
    data class ViewTimer(val serviceUniqueId: Long, val serviceId: Int, val startAt: Long,
                         val title: String, val autoTune: Boolean)
    private var viewTimers: MutableList<ViewTimer> = mutableListOf()

    private var fwdUdpSocket: DatagramSocket? = null
    private var fwdUdpAddr: InetSocketAddress? = null
    private var fwdTcpSocket: Socket? = null
    private val udpForwardBuffer = UdpForwardBuffer()
    @Volatile private var forwardErrorLogged = false
    @Volatile private var playerRetry = 0
    private var pidTick = 0
    private var lastPidMs = 0L

    /** 転送設定 (UIから読んでワーカースレッドへ渡す。名前解決/接続はUIスレッドでしない) */
    data class ForwardConfig(
        val udpEnabled: Boolean, val udpHost: String, val udpPort: Int,
        val tcpEnabled: Boolean, val tcpHost: String, val tcpPort: Int
    )
    @Volatile private var forwardConfig: ForwardConfig? = null

    private val handler = Handler(Looper.getMainLooper())
    private var lastBytes = 0L
    private var lastTimeMs = 0L
    private var lastPidCounts = HashMap<Int, Long>()
    private var smoothedBps = 0.0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val prefs = getSharedPreferences("viewer", Context.MODE_PRIVATE)
        val bg = 0xFF121417.toInt(); val card = 0xFF1C1F24.toInt()
        val accent = 0xFF4FC3F7.toInt(); val fg = 0xFFE8EAED.toInt(); val sub = 0xFF9AA0A6.toInt()
        window.statusBarColor = bg; window.navigationBarColor = bg
        fun cardBg() = GradientDrawable().apply {
            setColor(card); cornerRadius = 24f
        }
        fun label(t: String, size: Float = 14f, color: Int = fg) = TextView(this).apply {
            text = t; textSize = size; setTextColor(color)
        }
        fun input(hint: String, value: String) = EditText(this).apply {
            this.hint = hint; setText(value); textSize = 15f
            setTextColor(fg); setHintTextColor(sub)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        fun row(vararg v: android.view.View) = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            v.forEach { addView(it) }
        }
        fun btn(t: String, f: () -> Unit) = Button(this).apply {
            text = t; setTextColor(bg); textSize = 14f
            background = GradientDrawable().apply { setColor(accent); cornerRadius = 20f }
            setPadding(28, 10, 28, 10)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                .apply { setMargins(6, 6, 6, 6) }
            setOnClickListener { f() }
        }
        fun panel(): LinearLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; background = cardBg()
            setPadding(28, 20, 28, 20)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                .apply { setMargins(0, 10, 0, 10) }
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(24, 24, 24, 24)
            setBackgroundColor(bg)
        }
        root.addView(label("TSビューア", 22f))
        deviceIpView = label("EDCB / Mirakurun 映像表示・解析  この端末: ${ownIps()}", 12f, sub)
        root.addView(deviceIpView)

        // 映像エリア
        videoCheck = CheckBox(this).apply {
            text = "映像表示 (音声含む)"; isChecked = true; setTextColor(fg)
            setOnCheckedChangeListener { _, checked ->
                videoEnabled = checked
                videoContainer.visibility = if (checked) View.VISIBLE else View.GONE
                if (checked) { if (running.get()) startPlayer() } else stopPlayer()
            }
        }
        serviceSpinner = Spinner(this)
        serviceSpinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item,
            listOf("自動 (先頭サービス)"))
        serviceSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (suppressSpinnerEvent) return
                val svcId = if (position == 0) -1 else serviceIdsInSpinner.getOrNull(position - 1) ?: -1
                if (svcId != playerFeed.selectedServiceId) {
                    applyServiceSelection(svcId)
                    log("サービス選択: " + if (svcId < 0) "自動" else "0x%04X".format(svcId))
                    if (running.get() && videoEnabled) startPlayer()
                }
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
        surfaceView = SurfaceView(this)
        videoOverlay = TextView(this).apply {
            textSize = 15f; setTextColor(Color.WHITE); gravity = Gravity.CENTER
            setBackgroundColor(0xFF000000.toInt()); setPadding(24, 24, 24, 24)
            text = "映像待ち (受信開始で表示します)"
        }
        videoContainer = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 600)
            addView(surfaceView, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
            addView(videoOverlay, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
            setOnClickListener { if (fullscreen) toggleFsControls() else enterFullscreen() }
        }
        root.addView(videoContainer)
        videoContainer.post {
            val w = videoContainer.width
            if (w > 0 && !fullscreen) videoContainer.layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, w * 9 / 16)
        }
        root.addView(row(videoCheck, label("サービス"), serviceSpinner,
            btn("全画面") { enterFullscreen() }))

        // ソース切替タブ
        fun styleTab(b: Button, active: Boolean) {
            b.background = GradientDrawable().apply {
                setColor(if (active) accent else card); cornerRadius = 20f
            }
            b.setTextColor(if (active) bg else fg)
        }
        edcbTabBtn = btn("EDCB (UDP/TCP)") { showSourcePanel(true) }
        miraTabBtn = btn("Mirakurun") { showSourcePanel(false) }
        root.addView(row(edcbTabBtn, miraTabBtn,
            btn("停止") { stopAll("停止しました") }))

        // EDCBパネル
        edcbPanel = panel()
        edcbPanel.addView(label("EDCB側のUDP送信先に この端末IP:1234 を設定 (ブロードキャスト可)。Wi-Fiでは UDPPacket=7 推奨", 12f, sub))
        udpPortInput = input("UDPポート", "1234")
        edcbPanel.addView(row(label("UDP受信ポート"), udpPortInput,
            btn("UDP受信開始") { startUdp() }))
        tcpHostInput = input("TCPホスト", "")
        tcpPortInput = input("TCPポート", "22000")
        edcbPanel.addView(row(label("TCP接続先"), tcpHostInput, tcpPortInput))
        edcbPanel.addView(row(
            btn("TCP接続して受信") { startTcpClient() },
            btn("TCP待ち受け") { startTcpServer() }))
        root.addView(edcbPanel)

        // Mirakurunパネル
        miraPanel = panel()
        miraUrlInput = input("例: http://192.168.1.10:40772",
            prefs.getString("miraUrl", "") ?: "")
        miraPanel.addView(row(label("サーバー"), miraUrlInput))
        miraDecodeCheck = CheckBox(this).apply {
            text = "スクランブル解除 (decode=1)"; setTextColor(fg)
            isChecked = prefs.getBoolean("miraDecode", true)
        }
        miraServiceSpinner = Spinner(this)
        miraServiceSpinner.adapter = ArrayAdapter(this,
            android.R.layout.simple_spinner_dropdown_item, listOf("(未取得)"))
        miraStatusView = label("", 12f, sub)
        miraPanel.addView(row(
            btn("接続テスト/一覧取得") { fetchMiraServices() },
            miraDecodeCheck))
        miraPanel.addView(row(label("チャンネル"), miraServiceSpinner))
        miraPanel.addView(row(btn("視聴開始") { startMirakurun() }))
        miraPanel.addView(miraStatusView)
        epgSourceSpinner = Spinner(this)
        epgSourceSpinner.adapter = ArrayAdapter(this,
            android.R.layout.simple_spinner_dropdown_item, listOf("EPG: Mirakurun", "EPG: なし"))
        epgSourceSpinner.setSelection(if (prefs.getBoolean("epgMirakurun", true)) 0 else 1)
        epgView = label("EPG未取得", 13f, sub)
        timerView = label("", 12f, sub)
        miraPanel.addView(row(epgSourceSpinner,
            btn("EPG更新") { fetchEpg() },
            btn("次の番組を視聴予約") { reserveNextProgram() }))
        miraPanel.addView(epgView)
        miraPanel.addView(timerView)
        miraPanel.visibility = View.GONE
        root.addView(miraPanel)
        styleTab(edcbTabBtn, true); styleTab(miraTabBtn, false)

        // 詳細 (転送・統計) 折りたたみ
        detailPanel = panel()
        fwdUdpCheck = CheckBox(this).apply { text = "UDP転送"; setTextColor(fg) }
        fwdUdpHost = input("転送先ホスト", "")
        fwdUdpPort = input("ポート", "1234")
        detailPanel.addView(row(fwdUdpCheck, fwdUdpHost, fwdUdpPort))
        fwdTcpCheck = CheckBox(this).apply { text = "TCP転送"; setTextColor(fg) }
        fwdTcpHost = input("転送先ホスト", "")
        fwdTcpPort = input("ポート", "22000")
        detailPanel.addView(row(fwdTcpCheck, fwdTcpHost, fwdTcpPort))
        detailPanel.addView(row(
            btn("テストTS送信 (転送先へ)") { sendTestTs() },
            btn("統計リセット") { analyzer.reset(); lastPidCounts.clear(); lastBytes = 0; lastTimeMs = 0; smoothedBps = 0.0; log("統計をリセット") }))
        detailPanel.visibility = View.GONE
        root.addView(row(btn("詳細 (転送)") {
            detailPanel.visibility =
                if (detailPanel.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        }))
        root.addView(detailPanel)

        statsView = TextView(this).apply {
            textSize = 13f; typeface = android.graphics.Typeface.MONOSPACE; setTextColor(fg)
            background = cardBg(); setPadding(28, 20, 28, 20)
        }
        pidView = TextView(this).apply {
            textSize = 12f; typeface = android.graphics.Typeface.MONOSPACE; setTextColor(sub)
        }
        logView = TextView(this).apply { textSize = 12f; setTextColor(sub) }
        root.addView(statsView)
        root.addView(label("サービス / PID", 14f, sub))
        root.addView(pidView)
        root.addView(label("ログ", 14f, sub))
        root.addView(logView)
        setContentView(ScrollView(this).apply { setBackgroundColor(bg); addView(root) })
        loadViewTimers()
        log("起動。スクランブル解除はしません (Mirakurunはdecode=1でサーバー側解除可)")
        handler.post(updateRunnable)
    }

    override fun onDestroy() { stopAll("終了"); stopPlayer(); handler.removeCallbacksAndMessages(null); super.onDestroy() }

    // ---- LAN経路固定 ----
    // インターネットなし判定 (?付き) のWi-FiをAndroidが避け、既定経路が
    // モバイル回線になると宅内サーバー宛てが届かずtimeoutになる。
    // LAN宛て通信はWi-Fi (無ければ有線) ネットワークへ明示的に固定する。
    private fun lanNetwork(): Network? = try {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val nets = cm.allNetworks.filter { net ->
            val caps = cm.getNetworkCapabilities(net)
            caps != null && !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        }
        nets.firstOrNull {
            cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        } ?: nets.firstOrNull {
            cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true
        }
    } catch (e: Exception) { null }

    /** LAN宛てなら固定先ネットワーク、そうでなければ null (既定経路) */
    private fun networkForHost(host: String): Network? =
        if (Mirakurun.isLanHost(host)) lanNetwork() else null

    private fun routeDesc(host: String): String = when {
        !Mirakurun.isLanHost(host) -> "既定経路"
        lanNetwork() != null -> "Wi-Fi経路固定"
        else -> "Wi-Fi未検出のため既定経路"
    }

    /** LAN宛てならWi-Fi経由で開くHTTP接続と経路説明を返す */
    private fun openHttp(urlStr: String): Pair<HttpURLConnection, String> {
        val url = URL(urlStr)
        val host = url.host ?: ""
        val net = networkForHost(host)
        val conn = (net?.openConnection(url) ?: url.openConnection()) as HttpURLConnection
        return conn to routeDesc(host)
    }

    /** LAN宛てならWi-Fi経由のTCPソケット (未接続) を返す */
    private fun createTcpSocket(host: String): Socket =
        networkForHost(host)?.socketFactory?.createSocket() ?: Socket()

    /** UDPソケットをWi-Fi経路へ固定する (bind前に呼ぶこと)。失敗しても続行 */
    private fun bindDatagramToLan(sock: DatagramSocket, host: String?) {
        val net = if (host == null) lanNetwork() else networkForHost(host)
        try { net?.bindSocket(sock) } catch (e: Exception) {
            log("UDP Wi-Fi経路固定失敗 (既定経路で続行): ${e.message}")
        }
    }

    private fun ownIps(): String {
        // まずConnectivityManagerのWi-Fi/有線ネットワークのLinkPropertiesから取る
        // (NetworkInterface列挙だけだと端末によりwlanが拾えず「不明」になる)
        try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val found = mutableListOf<String>()
            for (net in cm.allNetworks) {
                val caps = cm.getNetworkCapabilities(net) ?: continue
                val kind = when {
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "有線"
                    else -> continue
                }
                val lp = cm.getLinkProperties(net) ?: continue
                for (la in lp.linkAddresses) {
                    val addr = la.address
                    if (addr is Inet4Address && !addr.isLoopbackAddress)
                        found.add("${addr.hostAddress} ($kind)")
                }
            }
            if (found.isNotEmpty()) return found.distinct().joinToString(", ")
        } catch (e: Exception) { /* フォールバックへ */ }
        return try {
            NetworkInterface.getNetworkInterfaces().toList()
                .filter { !it.isLoopback && (it.isUp || it.name.startsWith("wlan") || it.name.startsWith("eth")) }
                .flatMap { it.inetAddresses.toList() }
                .filter { it is Inet4Address && !it.isLoopbackAddress }
                .joinToString(", ") { it.hostAddress ?: "" }
                .ifEmpty { "不明 (Wi-Fi未接続?)" }
        } catch (e: Exception) { "取得失敗" }
    }

    private fun log(msg: String) {
        synchronized(logLines) {
            logLines.addLast(msg)
            while (logLines.size > 30) logLines.removeFirst()
        }
    }

    private fun acquireMulticastLock() {
        try {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            multicastLock = wm.createMulticastLock("edcb-ts").apply {
                setReferenceCounted(false); acquire()
            }
        } catch (e: Exception) { log("マルチキャストロック失敗: ${e.message}") }
    }
    private fun releaseMulticastLock() {
        try { if (multicastLock?.isHeld == true) multicastLock?.release() } catch (e: Exception) {}
        multicastLock = null
    }

    /** UIスレッドで転送設定だけ読み取る (名前解決・接続はしない) */
    private fun captureForwardConfig(): ForwardConfig = ForwardConfig(
        udpEnabled = fwdUdpCheck.isChecked,
        udpHost = fwdUdpHost.text.toString().trim(),
        udpPort = fwdUdpPort.text.toString().toIntOrNull() ?: -1,
        tcpEnabled = fwdTcpCheck.isChecked,
        tcpHost = fwdTcpHost.text.toString().trim(),
        tcpPort = fwdTcpPort.text.toString().toIntOrNull() ?: -1
    )

    /** LAN宛てホスト名はWi-FiネットワークのDNSで解決する (.lan等が既定経路で引けない対策) */
    private fun resolveHost(host: String): InetAddress {
        val net = networkForHost(host)
        if (net != null) {
            try {
                val addrs = net.getAllByName(host)
                if (addrs.isNotEmpty()) return addrs[0]
            } catch (e: Exception) { /* 既定解決へフォールバック */ }
        }
        return InetAddress.getByName(host)
    }

    /** ワーカースレッドから呼ぶこと (名前解決・TCP接続を含むため) */
    private fun openForwarders(cfg: ForwardConfig?): Boolean {
        closeForwarders()
        udpForwardBuffer.reset()
        forwardErrorLogged = false
        if (cfg == null || (!cfg.udpEnabled && !cfg.tcpEnabled)) return true
        var ok = true
        if (cfg.udpEnabled) {
            try {
                require(cfg.udpHost.isNotEmpty()) { "UDP転送先ホストが空です" }
                require(cfg.udpPort in 1..65535) { "UDP転送先ポートが不正です" }
                val addr = resolveHost(cfg.udpHost)
                fwdUdpAddr = InetSocketAddress(addr, cfg.udpPort)
                fwdUdpSocket = DatagramSocket(null).apply {
                    broadcast = true // 255.255.255.255宛て送信に必要
                    try { sendBufferSize = 1024 * 1024 } catch (e: Exception) {}
                    bindDatagramToLan(this, cfg.udpHost)
                    bind(InetSocketAddress(0))
                }
                log("UDP転送先 ${cfg.udpHost} (${addr.hostAddress}):${cfg.udpPort} " +
                    "(${routeDesc(cfg.udpHost)}) 1316B/データグラムで送信")
            } catch (e: Exception) {
                log("UDP転送先オープン失敗: ${cfg.udpHost}:${cfg.udpPort} " +
                    "[${e.javaClass.simpleName}: ${e.message}]")
                fwdUdpSocket = null; fwdUdpAddr = null; ok = false
            }
        }
        if (cfg.tcpEnabled) {
            try {
                require(cfg.tcpHost.isNotEmpty()) { "TCP転送先ホストが空です" }
                require(cfg.tcpPort in 1..65535) { "TCP転送先ポートが不正です" }
                val addr = resolveHost(cfg.tcpHost)
                fwdTcpSocket = createTcpSocket(cfg.tcpHost).apply {
                    try { sendBufferSize = 1024 * 1024 } catch (e: Exception) {}
                    connect(InetSocketAddress(addr, cfg.tcpPort), 5000); tcpNoDelay = true
                }
                log("TCP転送先 ${cfg.tcpHost} (${addr.hostAddress}):${cfg.tcpPort} 接続済み (${routeDesc(cfg.tcpHost)})")
            } catch (e: Exception) {
                log("TCP転送先オープン失敗: ${cfg.tcpHost}:${cfg.tcpPort} " +
                    "[${e.javaClass.simpleName}: ${e.message}]")
                try { fwdTcpSocket?.close() } catch (e2: Exception) {}
                fwdTcpSocket = null; ok = false
            }
        }
        return ok
    }
    private fun closeForwarders() {
        // UDP持ち越し分を最後に送る
        try {
            val sock = fwdUdpSocket; val addr = fwdUdpAddr
            if (sock != null && addr != null) {
                udpForwardBuffer.flush()?.let { sock.send(DatagramPacket(it, it.size, addr)) }
            }
        } catch (e: Exception) {}
        try { fwdUdpSocket?.close() } catch (e: Exception) {}
        try { fwdTcpSocket?.close() } catch (e: Exception) {}
        fwdUdpSocket = null; fwdUdpAddr = null; fwdTcpSocket = null
    }
    private fun forward(data: ByteArray, off: Int, len: Int) {
        // UDP: 1316B (7パケット) へ分割して送る。64KB一括送信は
        // フラグメント欠落/サイズ超過で使い物にならなかった
        val udpSock = fwdUdpSocket; val udpAddr = fwdUdpAddr
        if (udpSock != null && udpAddr != null) {
            try {
                for (dg in udpForwardBuffer.offer(data, off, len)) {
                    udpSock.send(DatagramPacket(dg, dg.size, udpAddr))
                    forwardedBytes += dg.size
                }
            } catch (e: Exception) {
                forwardErrors++
                if (!forwardErrorLogged) {
                    forwardErrorLogged = true
                    log("UDP転送エラー: $udpAddr [${e.javaClass.simpleName}: ${e.message}]")
                }
            }
        }
        val tcpSock = fwdTcpSocket
        if (tcpSock != null) {
            try {
                tcpSock.getOutputStream().write(data, off, len)
                forwardedBytes += len
            } catch (e: Exception) {
                forwardErrors++
                if (!forwardErrorLogged) {
                    forwardErrorLogged = true
                    log("TCP転送エラー: [${e.javaClass.simpleName}: ${e.message}]")
                }
            }
        }
    }

    private fun beginRun(desc: String): Boolean {
        if (running.get()) { log("すでに受信中です。先に停止してください"); return false }
        // 転送先の名前解決/接続はワーカースレッド側で行う (UIスレッドでは例外になる)
        forwardConfig = captureForwardConfig()
        analyzer.reset(); lastPidCounts.clear(); smoothedBps = 0.0
        forwardedBytes = 0; forwardErrors = 0
        datagrams = 0; lastDatagramSize = 0; maxDatagramSize = 0
        rawDatagrams = 0; lastReceiveMs = 0; lastRawSource = "-"; udpBindState = "未bind"
        decodePath = "-"; droppedFrames = 0
        lastBytes = 0; lastTimeMs = 0
        sourceLock.reset(); headerStripper.reset()
        sourceAddr = "-"; startTimeMs = System.currentTimeMillis()
        playerFeed.reset()
        applyServiceSelection(playerFeed.selectedServiceId)
        running.set(true); status = desc; log(desc)
        if (videoEnabled) startPlayer()
        return true
    }

    private fun startUdp() {
        val port = udpPortInput.text.toString().toIntOrNull()
        if (port == null || port !in 1..65535) { log("UDPポートが不正です"); return }
        if (!beginRun("UDP $port で待ち受け中 (ブロードキャスト/ユニキャスト)")) return
        acquireMulticastLock()
        worker = Thread {
            try {
                openForwarders(forwardConfig)
                val sock = DatagramSocket(null).apply {
                    reuseAddress = true; broadcast = true
                    try { receiveBufferSize = 8 * 1024 * 1024 } catch (e: Exception) {}
                    bindDatagramToLan(this, null)
                    bind(InetSocketAddress(port))
                }
                udpSocket = sock
                udpBindState = "bind済み ${sock.localAddress?.hostAddress ?: "0.0.0.0"}:${sock.localPort}" +
                    " broadcast=${sock.broadcast} reuse=${sock.reuseAddress}" +
                    " multicastLock=${multicastLock?.isHeld == true}" +
                    " 経路=${if (lanNetwork() != null) "Wi-Fi固定" else "既定"}"
                log("UDP $udpBindState 受信バッファ ${sock.receiveBufferSize}B")
                val buf = ByteArray(65536)
                while (running.get()) {
                    val pkt = DatagramPacket(buf, buf.size)
                    sock.receive(pkt)
                    rawDatagrams++
                    lastReceiveMs = System.currentTimeMillis()
                    val src = "${pkt.address.hostAddress}:${pkt.port}"
                    lastRawSource = src
                    // 複数チューナーのブロードキャスト混線を防ぐため送信元を固定
                    if (!sourceLock.accept(src, System.currentTimeMillis())) continue
                    sourceAddr = src
                    datagrams++
                    lastDatagramSize = pkt.length
                    if (pkt.length > maxDatagramSize) maxDatagramSize = pkt.length
                    if (videoEnabled) playerFeed.offer(buf, pkt.offset, pkt.length)
                    analyzer.feed(buf, pkt.offset, pkt.length)
                    forward(buf, pkt.offset, pkt.length)
                }
            } catch (e: Exception) {
                udpBindState = "エラー: ${e.message}"
                if (running.get()) log("UDPエラー: ${e.message}")
            } finally { stopInternal() }
        }.apply { isDaemon = true; priority = Thread.MAX_PRIORITY; start() }
    }

    private fun tcpReadLoop(input: InputStream) {
        val buf = ByteArray(65536)
        while (running.get()) {
            val n = input.read(buf)
            if (n < 0) { log("TCP接続が閉じられました"); break }
            if (n > 0) {
                // EDCB TCPはポート22000-22999以外では8バイトヘッダ付き。自動判定して除去
                val ts = headerStripper.feed(buf, 0, n)
                if (ts.isNotEmpty()) {
                    if (videoEnabled) playerFeed.offer(ts, 0, ts.size)
                    analyzer.feed(ts, 0, ts.size)
                    forward(ts, 0, ts.size)
                }
            }
        }
    }

    private fun startTcpClient() {
        val host = tcpHostInput.text.toString().trim()
        val port = tcpPortInput.text.toString().toIntOrNull()
        if (host.isEmpty() || port == null || port !in 1..65535) { log("TCP接続先が不正です"); return }
        if (!beginRun("TCP $host:$port へ接続中")) return
        worker = Thread {
            try {
                openForwarders(forwardConfig)
                val sock = createTcpSocket(host).apply {
                    try { receiveBufferSize = 1024 * 1024 } catch (e: Exception) {}
                    connect(InetSocketAddress(resolveHost(host), port), 10000); tcpNoDelay = true }
                tcpSocket = sock
                sourceAddr = "$host:$port"; status = "TCP受信中 $host:$port"
                log("TCP接続しました (${routeDesc(host)})")
                tcpReadLoop(sock.getInputStream())
            } catch (e: Exception) {
                if (running.get()) log("TCPエラー: $host:$port (${routeDesc(host)}) [${e.javaClass.simpleName}: ${e.message}]")
            } finally { stopInternal() }
        }.apply { isDaemon = true; start() }
    }

    private fun startTcpServer() {
        val port = tcpPortInput.text.toString().toIntOrNull()
        if (port == null || port !in 1..65535) { log("TCPポートが不正です"); return }
        if (!beginRun("TCP $port で待ち受け中")) return
        worker = Thread {
            try {
                openForwarders(forwardConfig)
                val server = ServerSocket().apply {
                    reuseAddress = true
                    bind(InetSocketAddress(port))
                }
                tcpServer = server
                while (running.get()) {
                    val sock = server.accept()
                    tcpSocket = sock
                    headerStripper.reset()
                    sourceAddr = "${sock.inetAddress.hostAddress}:${sock.port}"
                    status = "TCP受信中 (待ち受け) $sourceAddr"
                    log("TCP接続を受けました: $sourceAddr")
                    try { tcpReadLoop(sock.getInputStream()) } finally {
                        try { sock.close() } catch (e: Exception) {}
                        tcpSocket = null
                    }
                    if (running.get()) { status = "TCP $port で待ち受け中"; log("再び待ち受けます") }
                }
            } catch (e: Exception) {
                if (running.get()) log("TCP待ち受けエラー: ${e.message}")
            } finally { stopInternal() }
        }.apply { isDaemon = true; start() }
    }

    private fun stopInternal() {
        running.set(false)
        try { udpSocket?.close() } catch (e: Exception) {}
        try { tcpSocket?.close() } catch (e: Exception) {}
        try { tcpServer?.close() } catch (e: Exception) {}
        try { miraConnection?.disconnect() } catch (e: Exception) {}
        miraConnection = null
        udpSocket = null; tcpSocket = null; tcpServer = null
        closeForwarders(); releaseMulticastLock()
        playerFeed.close()
        if (Looper.myLooper() == Looper.getMainLooper()) stopPlayer()
        else handler.post { stopPlayer() }
        if (status != "停止中") status = "停止中"
    }
    private fun stopAll(msg: String) {
        val was = running.get()
        stopInternal()
        if (was) log(msg)
    }

    /** 合成TS (PAT/PMT/SDT/NULL) を転送先へ送るテスト送信 */
    private fun sendTestTs() {
        if (!fwdUdpCheck.isChecked && !fwdTcpCheck.isChecked) {
            log("テスト送信: UDP転送かTCP転送にチェックして宛先を入れてください"); return
        }
        val cfg = captureForwardConfig()
        Thread {
            var openedHere = false
            try {
                if (fwdUdpSocket == null && fwdTcpSocket == null) {
                    // 名前解決/接続はこのスレッドで行う (UIスレッドでは例外になる)
                    if (!openForwarders(cfg)) return@Thread
                    openedHere = !running.get()
                }
                val packets = TestTs.generate()
                // 7パケットずつ送る (EDCBのUDP送信と同程度)
                var i = 0
                while (i < packets.size) {
                    val n = minOf(7, packets.size - i)
                    val chunk = ByteArray(n * 188)
                    for (k in 0 until n) System.arraycopy(packets[i + k], 0, chunk, k * 188, 188)
                    forward(chunk, 0, chunk.size)
                    i += n
                    Thread.sleep(10)
                }
                log("テストTS送信完了: ${packets.size}パケット")
            } catch (e: Exception) {
                log("テスト送信エラー: ${e.message}")
            } finally {
                if (openedHere) closeForwarders()
            }
        }.apply { isDaemon = true; start() }
    }


    /** 選択サービスのPIDフィルタをPlayerFeedへ反映する */
    private fun applyServiceSelection(serviceId: Int) {
        playerFeed.selectedServiceId = serviceId
        if (serviceId < 0) {
            playerFeed.selectedPmtPid = -1
            playerFeed.allowedPids = emptySet()
            return
        }
        synchronized(analyzer) {
            val svc = analyzer.services[serviceId]
            if (svc != null && svc.pmtPid > 0 && svc.streams.isNotEmpty()) {
                playerFeed.selectedPmtPid = svc.pmtPid
                val allowed = HashSet<Int>()
                allowed.add(0x0000); allowed.add(svc.pmtPid); allowed.add(0x0011); allowed.add(0x0014)
                if (svc.pcrPid > 0) allowed.add(svc.pcrPid)
                svc.streams.forEach { allowed.add(it.pid) }
                playerFeed.allowedPids = allowed
            } else {
                // PMT未取得の間はフィルタなし (取得後に再選択/再起動で効く)
                playerFeed.selectedPmtPid = -1
                playerFeed.allowedPids = emptySet()
            }
        }
    }

    private val decoderCache = HashMap<String, Boolean>()
    private fun hasDecoder(mime: String): Boolean = decoderCache.getOrPut(mime) { try {
        MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.any { info ->
            !info.isEncoder && info.supportedTypes.any { it.equals(mime, ignoreCase = true) }
        }
    } catch (e: Exception) { false } }

    /**
     * 映像プレイヤーを (再) 起動する。UIスレッドから呼ぶこと。
     * retry: 0=通常, 1=再初期化, 2=H.264/H.265をSWデコーダ優先, 3=音声のみ
     */
    private fun startPlayer(retry: Int = 0) {
        stopPlayer()
        playerFeed.clearQueue()
        firstFrameRendered = false
        if (retry == 0) { playerRetry = 0; playerError = null }
        try {
            // 駒落ち/再バッファを減らすため開始バッファを厚めに取る (遅延より安定優先)
            val loadControl = DefaultLoadControl.Builder()
                .setBufferDurationsMs(5000, 20000, 1500, 3000)
                .setTargetBufferBytes(32 * 1024 * 1024)
                .setPrioritizeTimeOverSizeThresholds(true)
                .build()
            // HWデコーダ優先、MPEG-2は無ければSWデコード (FFmpeg) へフォールバック
            val renderers = Mpeg2SwRenderersFactory(this, preferSoftwareVideo = retry == 2)
                .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_OFF)
                .setEnableDecoderFallback(true)
            val exo = ExoPlayer.Builder(this, renderers)
                .setLoadControl(loadControl)
                .build()
            exo.setVideoSurfaceView(surfaceView)
            Mpeg2Sw.targetWidth = surfaceView.width
            Mpeg2Sw.targetHeight = surfaceView.height
            exo.setAudioAttributes(AudioAttributes.DEFAULT, true)
            exo.addListener(object : Player.Listener {
                override fun onPlayerError(error: PlaybackException) {
                    // 詳細はログへ、画面表示は簡潔に。止めずに段階的に復旧を試みる
                    log("映像エラー: ${error.errorCodeName} ${error.message ?: ""}".take(200))
                    if (running.get() && videoEnabled && playerRetry < 3) {
                        playerRetry++
                        val next = playerRetry
                        playerError = "映像デコーダエラー。再試行中… ($next/3)"
                        log("映像復旧を試行: " + when (next) {
                            1 -> "プレイヤー再初期化"
                            2 -> "H.264/H.265をソフトウェアデコーダへ切替"
                            else -> "音声のみ再生へ切替"
                        })
                        handler.postDelayed({
                            if (running.get() && videoEnabled) startPlayer(next)
                        }, 500)
                    } else {
                        playerError = "映像を表示できません (${error.errorCodeName})"
                    }
                }
                override fun onRenderedFirstFrame() {
                    firstFrameRendered = true
                    playerRetry = 0
                    playerError = null
                    videoOverlay.visibility = View.GONE
                    log("映像表示開始")
                }
                override fun onVideoSizeChanged(videoSize: VideoSize) {
                    log("映像サイズ ${videoSize.width}x${videoSize.height}")
                }
            })
            exo.addAnalyticsListener(object : AnalyticsListener {
                override fun onVideoDecoderInitialized(
                    eventTime: AnalyticsListener.EventTime, decoderName: String,
                    initializedTimestampMs: Long
                ) {
                    decodePath = when {
                        decoderName.contains("ffmpeg", true) || decoderName.contains("mpeg2sw", true) ->
                            "SW ($decoderName)"
                        decoderName.startsWith("c2.android", true) || decoderName.contains("OMX.google", true) ->
                            "MediaCodec-SW ($decoderName)"
                        else -> "HW ($decoderName)"
                    }
                    log("映像デコーダ: $decodePath")
                }
                override fun onDroppedVideoFrames(
                    eventTime: AnalyticsListener.EventTime, droppedFramesCount: Int,
                    elapsedMs: Long
                ) { droppedFrames += droppedFramesCount }
            })
            val source = ProgressiveMediaSource.Factory(
                { QueueDataSource(playerFeed) },
                ExtractorsFactory { arrayOf(TsExtractor()) }
            ).createMediaSource(MediaItem.fromUri("edcb://ts"))
            if (retry == 3) {
                exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
                    .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, true).build()
                playerError = "映像デコーダエラーのため音声のみ再生中"
            }
            exo.setMediaSource(source)
            exo.playWhenReady = true
            exo.prepare()
            player = exo
        } catch (e: Exception) {
            playerError = e.message
            log("プレイヤー起動失敗: ${e.message}")
        }
    }

    private fun stopPlayer() {
        try { player?.release() } catch (e: Exception) {}
        player = null
    }

    /** 選択中 (または先頭) サービスの映像/音声PIDのスクランブル率と映像種別 */
    private fun streamScrambleInfo(): Triple<Double, String?, Long> {
        synchronized(analyzer) {
            val svc = (if (playerFeed.selectedServiceId > 0)
                analyzer.services[playerFeed.selectedServiceId] else null)
                ?: analyzer.services.values.firstOrNull { it.streams.isNotEmpty() }
                ?: return Triple(0.0, null, 0L)
            var total = 0L; var scrambled = 0L; var videoType: String? = null
            for (st in svc.streams) {
                if (st.streamType == 0x1B || st.streamType == 0x24 || st.streamType == 0x02 ||
                    st.streamType == 0x01 || st.streamType == 0x42) videoType = st.typeName
                val stat = analyzer.pidStats[st.pid] ?: continue
                total += stat.packets; scrambled += stat.scrambled
            }
            val ratio = if (total > 0) scrambled.toDouble() / total else 0.0
            return Triple(ratio, videoType, total)
        }
    }

    private fun updateVideoOverlay() {
        if (!videoEnabled) return
        val (scrRatio, videoType, streamPackets) = streamScrambleInfo()
        val msg: String? = when {
            firstFrameRendered -> null
            streamPackets > 200 && scrRatio > 0.5 ->
                "スクランブルTSのため表示できません\nEDCB側でスクランブル解除設定/B-CASを確認してください"
            videoType != null && videoType.contains("MPEG2") && !hasDecoder("video/mpeg2") && !Mpeg2Sw.available ->
                "この端末はMPEG-2映像デコードに非対応です\n音声のみ再生します (EDCB側でH.264へ変換等が必要)"
            videoType != null && videoType.contains("MPEG1") && !hasDecoder("video/mpeg") && !Mpeg2Sw.available ->
                "この端末はMPEG-1映像デコードに非対応です\n音声のみ再生します"
            playerError != null ->
                "映像エラー: $playerError"
            running.get() ->
                "映像待ち (バッファリング中)..."
            !running.get() ->
                "映像待ち (受信開始で表示します)"
            else -> null
        }
        if (msg == null) {
            videoOverlay.visibility = View.GONE
        } else {
            videoOverlay.text = msg
            videoOverlay.visibility = View.VISIBLE
        }
    }

    private fun updateServiceSpinner() {
        val ids: List<Int>
        val labels = mutableListOf("自動 (先頭サービス)")
        synchronized(analyzer) {
            ids = analyzer.services.values.filter { it.streams.isNotEmpty() }
                .map { it.serviceId }.sorted()
            for (id in ids) {
                val svc = analyzer.services[id]
                labels.add("0x%04X".format(id) + (svc?.name?.let { " $it" } ?: ""))
            }
        }
        if (ids == serviceIdsInSpinner) return
        serviceIdsInSpinner = ids
        val current = playerFeed.selectedServiceId
        suppressSpinnerEvent = true
        serviceSpinner.adapter = ArrayAdapter(this,
            android.R.layout.simple_spinner_dropdown_item, labels)
        val idx = ids.indexOf(current)
        serviceSpinner.setSelection(if (idx >= 0) idx + 1 else 0)
        suppressSpinnerEvent = false
    }

    private val updateRunnable = object : Runnable {
        override fun run() {
            updateUi()
            handler.postDelayed(this, 500)
        }
    }

    private fun fmtRate(bpsIn: Double): String { val bps = maxOf(0.0, bpsIn); return when {
        bps >= 1_000_000 -> "%.2f Mbps".format(bps / 1_000_000)
        bps >= 1_000 -> "%.1f kbps".format(bps / 1_000)
        else -> "%.0f bps".format(bps)
    } }

    private fun updateUi() {
        val now = System.currentTimeMillis()
        checkViewTimers(now)
        // 映像再生中は統計の詳細解析を間引く (5秒周期で1秒だけ有効)
        analyzer.detailSections = !running.get() || !videoEnabled ||
            ((now - startTimeMs) / 1000) % 5 == 0L
        // 起動後にWi-Fiへつながった場合も表示が追従するよう定期更新 (約2秒毎)
        if (++uiTick % 4 == 0 && ::deviceIpView.isInitialized) {
            val t = "EDCB / Mirakurun 映像表示・解析  この端末: ${ownIps()}"
            if (deviceIpView.text.toString() != t) deviceIpView.text = t
        }
        val bytes = analyzer.totalBytes
        if (lastTimeMs > 0 && now > lastTimeMs) {
            val inst = maxOf(0.0, (bytes - lastBytes) * 8.0 * 1000.0 / (now - lastTimeMs))
            smoothedBps = maxOf(0.0,
                if (smoothedBps == 0.0) inst else smoothedBps * 0.6 + inst * 0.4)
        }
        val dtSec = if (lastPidMs > 0) (now - lastPidMs) / 1000.0 else 2.0
        lastBytes = bytes; lastTimeMs = now
        val elapsed = if (startTimeMs > 0 && running.get()) (now - startTimeMs) / 1000 else 0
        statsView.text = buildString {
            append("状態: $status\n")
            append("送信元: $sourceAddr  経過: ${elapsed}秒\n")
            append("ビットレート: ${fmtRate(smoothedBps)}  総量: ${bytes / 1024} KiB\n")
            append("TSパケット: ${analyzer.tsPackets}  同期: ${if (analyzer.synced) "OK (stride ${analyzer.stride})" else "未同期"}\n")
            append("同期喪失: ${analyzer.syncLosses}  スキップ: ${analyzer.skippedBytes}B  CCエラー: ${analyzer.ccErrors}\n")
            val scrPct = if (analyzer.tsPackets > 0) analyzer.scrambledPackets * 100.0 / analyzer.tsPackets else 0.0
            append("TEI: ${analyzer.teiPackets}  スクランブル: ${analyzer.scrambledPackets} (%.1f%%)\n".format(scrPct))
            if (status.startsWith("UDP") || rawDatagrams > 0) {
                val lastRx = if (lastReceiveMs == 0L) "未受信"
                    else "${(now - lastReceiveMs) / 1000}秒前 ($lastRawSource)"
                append("UDP bind: $udpBindState\n")
                append("UDPデータグラム: 受信$rawDatagrams 受付$datagrams 直近${lastDatagramSize}B 最大${maxDatagramSize}B 他送信元無視:${sourceLock.ignoredPackets} 最終受信:$lastRx\n")
                if (rawDatagrams == 0L && running.get())
                    append("UDP未着: EDCB側UDP送信の有効化/送信先IP・ポート、APのブロードキャスト遮断を確認 (ユニキャスト推奨)\n")
            }
            if (headerStripper.headerDetected) append("SendTSTCPヘッダ除去中: ${headerStripper.headersStripped}件\n")
            append("転送: ${forwardedBytes / 1024} KiB  UDPデータグラム: ${udpForwardBuffer.datagrams}  転送エラー: $forwardErrors\n")
            if (videoEnabled) append("映像キュー: ${playerFeed.queuedBytes / 1024} KiB  破棄: ${playerFeed.droppedBytes / 1024} KiB  表示: ${if (firstFrameRendered) "中" else "待ち"}\n")
            if (videoEnabled) append("デコード経路: $decodePath  フレーム落ち: $droppedFrames")
        }
        // PID一覧は約2秒毎にだけ再構築する
        if (++pidTick % 4 != 0) {
            updateVideoOverlay()
            synchronized(logLines) {
                val t = logLines.joinToString("\n")
                if (logView.text.toString() != t) logView.text = t
            }
            return
        }
        val sb = StringBuilder()
        synchronized(analyzer) {
            if (analyzer.services.isNotEmpty()) {
                for (svc in analyzer.services.values.sortedBy { it.serviceId }) {
                    sb.append("サービス 0x%04X".format(svc.serviceId))
                    svc.name?.let { sb.append(" $it") }
                    svc.provider?.let { sb.append(" ($it)") }
                    if (svc.pmtPid >= 0) sb.append(" PMT=0x%04X".format(svc.pmtPid))
                    sb.append("\n")
                    for (st in svc.streams) {
                        sb.append("  PID 0x%04X %s\n".format(st.pid, st.typeName))
                    }
                }
            }
            val rows = analyzer.pidStats.values.map { stat ->
                val prev = lastPidCounts[stat.pid] ?: stat.packets
                val rate = if (dtSec > 0) (stat.packets - prev) * 188.0 * 8 / dtSec else 0.0
                Triple(stat, rate, stat.packets)
            }.sortedByDescending { it.second }
            lastPidCounts = HashMap(analyzer.pidStats.mapValues { it.value.packets })
            lastPidMs = now
            for ((stat, rate, _) in rows.take(24)) {
                val name = stat.typeName ?: TsAnalyzer.knownPidName(stat.pid) ?: ""
                sb.append("PID 0x%04X (%5d) %10s %8d pkt".format(stat.pid, stat.pid, fmtRate(rate), stat.packets))
                if (stat.ccErrors > 0) sb.append(" CCerr=${stat.ccErrors}")
                if (stat.scrambled > 0) sb.append(" 暗号")
                if (name.isNotEmpty()) sb.append(" $name")
                sb.append("\n")
            }
            if (rows.isEmpty()) sb.append("(まだ受信していません)")
        }
        if (pidView.text.toString() != sb.toString()) pidView.text = sb.toString()
        updateServiceSpinner()
        if (playerFeed.selectedServiceId > 0) applyServiceSelection(playerFeed.selectedServiceId)
        updateVideoOverlay()
        synchronized(logLines) {
            val t = logLines.joinToString("\n")
            if (logView.text.toString() != t) logView.text = t
        }
    }

    // ---- ソース切替 ----
    private fun showSourcePanel(edcb: Boolean) {
        edcbPanel.visibility = if (edcb) View.VISIBLE else View.GONE
        miraPanel.visibility = if (edcb) View.GONE else View.VISIBLE
        val accent = 0xFF4FC3F7.toInt(); val card = 0xFF1C1F24.toInt()
        val bg = 0xFF121417.toInt(); val fg = 0xFFE8EAED.toInt()
        fun style(b: Button, active: Boolean) {
            b.background = GradientDrawable().apply {
                setColor(if (active) accent else card); cornerRadius = 20f
            }
            b.setTextColor(if (active) bg else fg)
        }
        style(edcbTabBtn, edcb); style(miraTabBtn, !edcb)
    }

    // ---- Mirakurun ----
    private fun miraBase(): String? {
        val base = Mirakurun.normalizeBaseUrl(miraUrlInput.text.toString())
        if (base == null) {
            log("Mirakurun URLが不正です (例: http://192.168.1.10:40772)")
            return null
        }
        getSharedPreferences("viewer", Context.MODE_PRIVATE).edit()
            .putString("miraUrl", base)
            .putBoolean("miraDecode", miraDecodeCheck.isChecked)
            .putBoolean("epgMirakurun", epgSourceSpinner.selectedItemPosition == 0)
            .apply()
        return base
    }

    /**
     * HTTP GET。接続timeoutは8秒固定、読み取りtimeoutは引数。
     * 失敗時は接続先URL・例外種別・経路を含む例外を投げる (画面表示用)。
     */
    private fun httpGetText(url: String, readTimeoutMs: Int = 15000): Pair<Int, String> {
        val (conn, route) = openHttp(url)
        try {
            conn.connectTimeout = 8000; conn.readTimeout = readTimeoutMs
            conn.setRequestProperty("Accept", "application/json")
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.let {
                BufferedReader(InputStreamReader(it, "UTF-8")).use { r -> r.readText() }
            } ?: ""
            return code to text
        } catch (e: Exception) {
            throw Exception("$url ($route) [${e.javaClass.simpleName}: ${e.message}]", e)
        } finally {
            conn.disconnect()
        }
    }

    private fun fetchMiraServices() {
        val base = miraBase() ?: return
        miraStatusView.text = "接続中: $base (${routeDesc(URL(base).host ?: "")})"
        Thread {
            try {
                val (vCode, vText) = httpGetText(Mirakurun.versionUrl(base))
                if (vCode !in 200..299) throw Exception("version HTTP $vCode: ${vText.take(120)}")
                miraVersion = Mirakurun.parseVersion(vText) ?: "?"
                val (code, text) = httpGetText(Mirakurun.servicesUrl(base), 30000)
                if (code !in 200..299) throw Exception("services HTTP $code: ${text.take(120)}")
                val services = Mirakurun.parseServices(text)
                handler.post {
                    miraServices = services
                    miraServiceSpinner.adapter = ArrayAdapter(this,
                        android.R.layout.simple_spinner_dropdown_item,
                        services.map { it.label }.ifEmpty { listOf("(サービスなし)") })
                    // 初期選択はワンセグを避けてフルセグを優先する
                    val defIdx = Mirakurun.defaultServiceIndex(services)
                    if (defIdx > 0) {
                        miraServiceSpinner.setSelection(defIdx)
                        log("初期選択: ${services[defIdx].label} (ワンセグ回避)")
                    }
                    miraStatusView.text = "Mirakurun $miraVersion / サービス${services.size}件 (${routeDesc(URL(base).host ?: "")})"
                    log("Mirakurun接続OK: $base version=$miraVersion サービス${services.size}件")
                    if (epgSourceSpinner.selectedItemPosition == 0) fetchEpg()
                }
            } catch (e: Exception) {
                handler.post {
                    miraStatusView.text = "接続失敗: ${e.message}"
                    log("Mirakurun接続失敗: ${e.message}")
                }
            }
        }.apply { isDaemon = true; start() }
    }

    private fun selectedMiraService(): MiraService? =
        miraServices.getOrNull(miraServiceSpinner.selectedItemPosition)

    private fun startMirakurun() {
        val svc = selectedMiraService()
        if (svc == null) { log("先に「接続テスト/一覧取得」でサービスを取得してください"); return }
        startMirakurunService(svc)
    }

    private fun startMirakurunService(svc: MiraService) {
        val base = miraBase() ?: return
        val decode = miraDecodeCheck.isChecked
        if (!beginRun("Mirakurun ${svc.label} 接続中")) return
        sourceAddr = base
        worker = Thread {
            val url = Mirakurun.streamUrl(base, svc.id, decode)
            try {
                openForwarders(forwardConfig)
                val (conn, route) = openHttp(url)
                miraConnection = conn
                // 接続8秒、応答ヘッダ待ち30秒 (チューナー起動待ち)、本文は無期限
                conn.connectTimeout = 8000; conn.readTimeout = 30000
                conn.setRequestProperty("Accept", "video/MP2T")
                val code = conn.responseCode
                conn.readTimeout = 0
                if (code !in 200..299) {
                    val err = conn.errorStream?.let {
                        BufferedReader(InputStreamReader(it, "UTF-8")).use { r -> r.readText() }
                    } ?: ""
                    throw Exception("HTTP $code ${err.take(160)}" +
                        if (code == 503 || code == 409) " (チューナー競合/空きなしの可能性)" else "")
                }
                status = "Mirakurun受信中 ${svc.label}"
                log("Mirakurunストリーム開始: ${svc.label} decode=$decode ($route)")
                val buf = ByteArray(65536)
                val input = java.io.BufferedInputStream(conn.inputStream, 256 * 1024)
                while (running.get()) {
                    val n = input.read(buf)
                    if (n < 0) { log("Mirakurunストリームが終了しました"); break }
                    if (n > 0) {
                        if (videoEnabled) playerFeed.offer(buf, 0, n)
                        analyzer.feed(buf, 0, n)
                        forward(buf, 0, n)
                    }
                }
            } catch (e: Exception) {
                if (running.get()) log("Mirakurunエラー: $url [${e.javaClass.simpleName}: ${e.message}]")
            } finally { stopInternal() }
        }.apply { isDaemon = true; priority = Thread.MAX_PRIORITY; start() }
    }

    // ---- EPG ----
    private fun fmtTime(ms: Long): String =
        SimpleDateFormat("MM/dd HH:mm", Locale.JAPAN).format(Date(ms))

    private fun fetchEpg() {
        if (epgSourceSpinner.selectedItemPosition != 0) {
            epgView.text = "EPG: なし (設定で無効)"
            return
        }
        val base = miraBase() ?: return
        val svc = selectedMiraService()
        val sid = svc?.serviceId ?: -1
        epgView.text = "EPG取得中..."
        Thread {
            try {
                val (code, text) = httpGetText(MirakurunProgramsUrl(base), 60000)
                if (code !in 200..299) throw Exception("programs HTTP $code: ${text.take(120)}")
                val programs = parseMiraPrograms(text, sid)
                handler.post {
                    epgPrograms = programs; epgServiceId = sid
                    epgFetchedAt = System.currentTimeMillis()
                    updateEpgView()
                    log("EPG取得: ${programs.size}件 (serviceId=$sid)")
                }
            } catch (e: Exception) {
                handler.post { epgView.text = "EPG取得失敗: ${e.message}" }
            }
        }.apply { isDaemon = true; start() }
    }

    private fun updateEpgView() {
        if (epgSourceSpinner.selectedItemPosition != 0) return
        val (now, next) = nowNextPrograms(epgPrograms, System.currentTimeMillis())
        fun fmt(p: MiraProgram?) = if (p == null) "なし" else
            "${fmtTime(p.startAt)}-${fmtTime(p.endAt)} ${p.name}" +
                if (p.description.isNotEmpty()) "\n  ${p.description.take(80)}" else ""
        epgView.text = "現在: ${fmt(now)}\n次: ${fmt(next)}" +
            if (epgFetchedAt > 0) "\n(EPG取得 ${fmtTime(epgFetchedAt)})" else ""
        updateTimerView()
    }

    // ---- 視聴予約 (録画予約ではない) ----
    private fun reserveNextProgram() {
        val svc = selectedMiraService()
        if (svc == null) { log("先にサービス一覧を取得してください"); return }
        val (_, next) = nowNextPrograms(epgPrograms, System.currentTimeMillis())
        if (next == null) { log("次の番組がEPGにありません。EPG更新してください"); return }
        viewTimers.removeAll { it.serviceUniqueId == svc.id && it.startAt == next.startAt }
        viewTimers.add(ViewTimer(svc.id, svc.serviceId, next.startAt, next.name, true))
        saveViewTimers(); updateTimerView()
        log("視聴予約: ${fmtTime(next.startAt)} ${next.name} (開始時に通知+自動選局。録画はしません)")
        requestNotificationPermission()
    }

    private fun saveViewTimers() {
        val text = viewTimers.joinToString("\n") {
            listOf(it.serviceUniqueId, it.serviceId, it.startAt,
                it.title.replace("\n", " ").replace("|", " "), it.autoTune).joinToString("|")
        }
        getSharedPreferences("viewer", Context.MODE_PRIVATE).edit()
            .putString("viewTimers", text).apply()
    }

    private fun loadViewTimers() {
        val text = getSharedPreferences("viewer", Context.MODE_PRIVATE)
            .getString("viewTimers", "") ?: ""
        viewTimers = text.lines().filter { it.isNotBlank() }.mapNotNull { line ->
            val p = line.split("|")
            if (p.size < 5) null else ViewTimer(
                p[0].toLongOrNull() ?: return@mapNotNull null,
                p[1].toIntOrNull() ?: 0,
                p[2].toLongOrNull() ?: return@mapNotNull null,
                p[3], p[4].toBoolean())
        }.toMutableList()
        updateTimerView()
    }

    private fun updateTimerView() {
        if (!::timerView.isInitialized) return
        val upcoming = viewTimers.filter { it.startAt > System.currentTimeMillis() - 60000 }
            .sortedBy { it.startAt }
        timerView.text = if (upcoming.isEmpty()) "" else
            "視聴予約: " + upcoming.joinToString(" / ") { "${fmtTime(it.startAt)} ${it.title}" }
    }

    private fun checkViewTimers(now: Long) {
        val due = viewTimers.filter { it.startAt in (now - 120000)..now }
        if (due.isEmpty()) return
        viewTimers.removeAll(due); saveViewTimers(); updateTimerView()
        for (t in due) {
            log("視聴予約の開始時刻: ${t.title}")
            notifyTimer(t)
            if (t.autoTune) {
                val svc = miraServices.firstOrNull { it.id == t.serviceUniqueId }
                if (svc != null && !running.get()) {
                    showSourcePanel(false)
                    startMirakurunService(svc)
                } else if (svc == null) {
                    log("自動選局不可: サービス一覧未取得 (先に一覧取得してください)")
                }
            }
        }
    }

    private fun requestNotificationPermission() {
        if (android.os.Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
                PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 1)
        }
    }

    private fun notifyTimer(t: ViewTimer) {
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (android.os.Build.VERSION.SDK_INT >= 26) {
                nm.createNotificationChannel(NotificationChannel(
                    "view-timer", "視聴予約", NotificationManager.IMPORTANCE_DEFAULT))
            }
            val n = android.app.Notification.Builder(this, "view-timer")
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle("視聴予約の番組が始まります")
                .setContentText(t.title)
                .setAutoCancel(true)
                .build()
            nm.notify((t.startAt % 100000).toInt(), n)
        } catch (e: Exception) { log("通知失敗: ${e.message}") }
    }

    // ---- 全画面 ----
    private fun enterFullscreen() {
        if (fullscreen) return
        fullscreen = true
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        window.decorView.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
            View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_LAYOUT_STABLE)
        videoParent = videoContainer.parent as? ViewGroup
        videoIndex = videoParent?.indexOfChild(videoContainer) ?: 0
        videoParent?.removeView(videoContainer)
        val decor = window.decorView as ViewGroup
        val fs = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        fs.addView(videoContainer, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        val controls = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER
            setBackgroundColor(0x88000000.toInt()); setPadding(24, 12, 24, 12)
            addView(Button(this@MainActivity).apply {
                text = "全画面解除"
                setOnClickListener { exitFullscreen() }
            })
            addView(Button(this@MainActivity).apply {
                text = "停止"
                setOnClickListener { stopAll("停止しました") }
            })
        }
        fs.addView(controls, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM))
        decor.addView(fs, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        fsContainer = fs; fsControls = controls
        handler.postDelayed({ if (fullscreen) fsControls?.visibility = View.GONE }, 3000)
    }

    private fun toggleFsControls() {
        fsControls?.visibility =
            if (fsControls?.visibility == View.VISIBLE) View.GONE else View.VISIBLE
    }

    private fun exitFullscreen() {
        if (!fullscreen) return
        fullscreen = false
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_VISIBLE
        fsContainer?.removeView(videoContainer)
        (window.decorView as ViewGroup).removeView(fsContainer)
        fsContainer = null; fsControls = null
        videoParent?.addView(videoContainer, minOf(videoIndex, videoParent?.childCount ?: 0))
        videoContainer.post {
            val w = videoContainer.width
            if (w > 0) videoContainer.layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, w * 9 / 16)
        }
    }

    override fun onBackPressed() {
        if (fullscreen) exitFullscreen() else super.onBackPressed()
    }

}
