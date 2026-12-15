package app.linkcast.cast

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.MultiFormatWriter
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 发送端主界面（§8.1 / FR-DC 三步连接）：
 * 填电脑地址 → 创建投屏（屏幕采集授权）→ 展示房间码/二维码 → 观看端扫码上屏。
 */
class MainActivity : AppCompatActivity(), CastEngine.Listener {

    private lateinit var etHost: TextView
    private lateinit var etReceiver: TextView
    private lateinit var etRoomCode: TextView
    private lateinit var etJoin: EditText
    private lateinit var cbSystemAudio: CheckBox
    private lateinit var btnA11y: Button
    private lateinit var spRoomMode: android.widget.Spinner
    private lateinit var etRoomPassword: EditText
    private lateinit var btnCreate: Button
    private lateinit var btnStop: Button
    private lateinit var btnRefreshLink: Button
    private lateinit var btnScreenshot: Button
    private lateinit var btnRecord: Button
    private lateinit var tvSignal: TextView
    private lateinit var tvViewers: TextView
    private lateinit var tvBitrate: TextView
    private lateinit var tvFps: TextView
    private lateinit var tvRtt: TextView
    private lateinit var tvCodec: TextView
    private lateinit var roomCard: android.view.View
    private lateinit var tvRoomCode: TextView
    private lateinit var tvRoomAge: TextView
    private lateinit var ivQr: ImageView
    private lateinit var tvLink: TextView
    private lateinit var tvLog: TextView
    private lateinit var logScroll: ScrollView
    private var logAutoScroll = true
    /** 本次屏幕采集授权是否用于「重新加入原房间」 */
    private var rejoinRequested = false
    private lateinit var danmakuCard: android.view.View
    private lateinit var btnDanmakuToggle: Button
    private lateinit var etDanmaku: EditText
    private lateinit var btnSendDanmaku: Button
    private lateinit var tvDanmakuFeed: TextView
    private lateinit var tvSharingBanner: TextView
    private var danmakuEnabled = true
    private lateinit var ivCapturePreview: ImageView
    private lateinit var tvParams: TextView
    private lateinit var llAddresses: LinearLayout
    private lateinit var llNearby: LinearLayout
    private lateinit var tvLocalServerStatus: TextView
    private lateinit var btnLocalServer: Button
    private val nearbyDevices = linkedMapOf<String, Discovery.Device>()

    private val prefs by lazy { getSharedPreferences("linkcast", MODE_PRIVATE) }
    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.getDefault())

    private val projectionLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val data = result.data
            val rejoin = rejoinRequested
            rejoinRequested = false
            if (result.resultCode == RESULT_OK && data != null) {
                startShareService(result.resultCode, data, rejoin)
            } else {
                appendLog(if (rejoin) "已取消重新加入房间" else "已取消屏幕采集授权")
                if (rejoin) updateRoomActionUi()
            }
        }

    /** 一次性申请本次投屏所需权限，全部走完再拉起采集授权 */
    private val permLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            launchProjection()
        }

    /** 内置扫码（zxing CaptureActivity 自动申请相机权限） */
    private val scanLauncher = registerForActivityResult(ScanContract()) { result ->
        val contents = result.contents
        if (!contents.isNullOrBlank()) {
            etJoin.setText(contents)
            startViewer(contents)
        }
    }

    private data class JoinTarget(val host: String, val code: String?, val token: String?)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        applySystemBarInsets()
        findViewById<TextView>(R.id.tvHeaderSub)?.text =
            "手机投屏到电脑/电视 · 局域网免费 · 无水印 · v${BuildConfig.VERSION_NAME}"

        etHost = findViewById(R.id.etHost)
        etReceiver = findViewById(R.id.etReceiver)
        etRoomCode = findViewById(R.id.etRoomCode)
        etJoin = findViewById(R.id.etJoin)
        cbSystemAudio = findViewById(R.id.cbSystemAudio)
        btnA11y = findViewById(R.id.btnA11y)
        spRoomMode = findViewById(R.id.spRoomMode)
        etRoomPassword = findViewById(R.id.etRoomPassword)
        spRoomMode.adapter = android.widget.ArrayAdapter(
            this,
            android.R.layout.simple_spinner_item,
            listOf("开放（凭码即可加入）", "密码保护", "需要我审批"),
        ).apply { setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
        spRoomMode.setSelection(prefs.getInt("roomModeIndex", 0).coerceIn(0, 2))
        spRoomMode.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, v: android.view.View?, position: Int, id: Long) {
                etRoomPassword.visibility = if (position == 1) android.view.View.VISIBLE else android.view.View.GONE
            }

            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) = Unit
        }
        btnCreate = findViewById(R.id.btnCreate)
        btnStop = findViewById(R.id.btnStop)
        btnRefreshLink = findViewById(R.id.btnRefreshLink)
        btnScreenshot = findViewById(R.id.btnScreenshot)
        btnRecord = findViewById(R.id.btnRecord)
        btnRecord.setOnClickListener {
            val on = CastEngine.toggleRecording()
            btnRecord.text = if (on) "■ 停止录制" else "● 录制"
            Toast.makeText(
                this,
                if (on) "开始录制（保存到相册 Movies/LinkCast）" else "已停止录制",
                Toast.LENGTH_SHORT,
            ).show()
        }
        btnScreenshot.setOnClickListener {
            if (CastEngine.requestScreenshot()) {
                Toast.makeText(this, "正在保存截图…", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this, "开始投屏后才能截图", Toast.LENGTH_SHORT).show()
            }
        }
        btnRefreshLink.setOnClickListener {
            if (CastEngine.isRunning()) {
                CastEngine.refreshConnection()
                Toast.makeText(this, "正在重建连接并重新加入房间…", Toast.LENGTH_SHORT).show()
            } else if (CastEngine.hasSavedRoom()) {
                startRejoinFlow()
            } else {
                Toast.makeText(this, "当前没有可重新加入的房间", Toast.LENGTH_SHORT).show()
            }
        }
        tvSignal = findViewById(R.id.tvSignalStatus)
        tvViewers = findViewById(R.id.tvViewers)
        tvViewers.setOnClickListener { showViewersDialog() }
        tvBitrate = findViewById(R.id.tvBitrate)
        tvFps = findViewById(R.id.tvFps)
        tvRtt = findViewById(R.id.tvRtt)
        tvCodec = findViewById(R.id.tvCodec)
        roomCard = findViewById(R.id.roomCard)
        (roomCard as? LinearLayout)?.let { card ->
            val btnFiles = Button(this).apply {
                text = "📁 文件（发送/权限）"
                textSize = 13f
                isAllCaps = false
                setOnClickListener {
                    if (CastEngine.isRunning()) {
                        startActivity(Intent(this@MainActivity, FilePanelActivity::class.java))
                    } else {
                        Toast.makeText(this@MainActivity, "开始投屏后可管理文件", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            card.addView(btnFiles, 1)
        }
        tvRoomCode = findViewById(R.id.tvRoomCode)
        tvRoomAge = findViewById(R.id.tvRoomAge)
        ivQr = findViewById(R.id.ivQr)
        tvLink = findViewById(R.id.tvLink)
        tvLog = findViewById(R.id.tvLog)
        logScroll = findViewById(R.id.logScroll)
        logScroll.setOnScrollChangeListener { _, _, _, _, _ ->
            val child = logScroll.getChildAt(0)
            logAutoScroll = child == null || logScroll.scrollY + logScroll.height >= child.height - 16
        }
        danmakuCard = findViewById(R.id.danmakuCard)
        btnDanmakuToggle = findViewById(R.id.btnDanmakuToggle)
        etDanmaku = findViewById(R.id.etDanmaku)
        btnSendDanmaku = findViewById(R.id.btnSendDanmaku)
        tvDanmakuFeed = findViewById(R.id.tvDanmakuFeed)
        tvSharingBanner = findViewById(R.id.tvSharingBanner)
        ivCapturePreview = findViewById(R.id.ivCapturePreview)
        tvParams = findViewById(R.id.tvParams)
        llAddresses = findViewById(R.id.llAddresses)
        llNearby = findViewById(R.id.llNearby)
        tvLocalServerStatus = findViewById(R.id.tvLocalServerStatus)
        btnLocalServer = findViewById(R.id.btnLocalServer)
        btnLocalServer.setOnClickListener {
            if (LocalServer.isRunning()) stopLocalServer() else startLocalServer(auto = false)
        }
        updateLocalServerUi()
        if (prefs.getBoolean("localServerEnabled", false)) startLocalServer(auto = true)
        findViewById<Button>(R.id.btnRefreshNet).setOnClickListener { refreshAddresses() }

        etHost.setText(prefs.getString("host", ""))
        etReceiver.setText(prefs.getString("receiver", ""))
        etRoomCode.setText(prefs.getString("roomCode", ""))
        etJoin.setText(prefs.getString("joinInput", ""))
        cbSystemAudio.isChecked = prefs.getBoolean("systemAudio", true)
        if (!SystemAudioCapture.supported) {
            cbSystemAudio.isChecked = false
            cbSystemAudio.isEnabled = false
            cbSystemAudio.text = "转发系统声音（需 Android 10+）"
        }

        btnCreate.setOnClickListener { onCreateClicked() }
        btnStop.setOnClickListener { onStopClicked() }
        btnA11y.setOnClickListener {
            refreshA11yButton()
            ControlInjector.openSettings(this)
        }
        findViewById<Button>(R.id.btnBackground).setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }
        findViewById<Button>(R.id.btnJoin).setOnClickListener { startViewer(etJoin.text.toString()) }
        findViewById<Button>(R.id.btnScan).setOnClickListener {
            if (CastEngine.isRunning()) {
                Toast.makeText(this, "投屏中无法加入观看，请先停止投屏", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val options = ScanOptions()
                .setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                .setPrompt("将接收页二维码放入框内")
                .setBeepEnabled(false)
                .setOrientationLocked(false)
            scanLauncher.launch(options)
        }

        findViewById<Button>(R.id.btnCopyCode).setOnClickListener {
            copy("房间码", tvRoomCode.text.toString())
        }
        findViewById<Button>(R.id.btnCopyLink).setOnClickListener {
            copy("接收链接", tvLink.text.toString())
        }
        btnDanmakuToggle.setOnClickListener {
            CastEngine.setDanmaku(!danmakuEnabled)
        }
        btnSendDanmaku.setOnClickListener { sendDanmaku() }

        CastEngine.bindContext(this)
        if (CastEngine.isRunning()) {
            // 进程存活但界面重建：恢复房间码/二维码，避免状态丢失
            btnCreate.isEnabled = false
            btnStop.isEnabled = true
            btnRefreshLink.isEnabled = true
            btnScreenshot.isEnabled = true
            btnRecord.isEnabled = true
            val code = CastEngine.roomCode()
            if (code.isNotEmpty()) {
                val link = CastEngine.linkUrl()
                tvRoomCode.text = code
                tvLink.text = link
                roomCard.visibility = android.view.View.VISIBLE
                danmakuCard.visibility = android.view.View.VISIBLE
                tvSharingBanner.text = "● 正在共享屏幕"
                danmakuEnabled = CastEngine.danmakuEnabled()
                renderDanmakuState()
                renderQr(link)
                startRoomAgeTicker()
            }
        } else if (CastEngine.hasSavedRoom()) {
            // 进程存活但投屏已断开（Wi-Fi 切换/系统停止采集）：保留房间卡片，
            // 让用户点「重新加入房间」回到观看端仍在的那个房间。
            renderSavedRoomUi()
        }
        updateRoomActionUi()
    }

    override fun onStart() {
        super.onStart()
        CastEngine.listener = this
        // 实时状态里的信令：如果投屏期间 Activity 在后台，状态可能已经变化，
        // 回来时用引擎里的最新状态刷新，避免一直停在「重连中…」。
        if (CastEngine.isRunning()) renderSignalStatus(CastEngine.signalStatus())
        startDiscovery()
        // 采集预览：直接显示编码进视频流的画面（黑屏时一眼看出是采集端还是传输端）
        CastEngine.setPreviewListener { bitmap, mean ->
            if (CastEngine.isRunning()) {
                ivCapturePreview.setImageBitmap(bitmap)
                if (mean <= 6) {
                    tvSharingBanner.text = "⚠ 采集画面几乎全黑（观看端也看不到）"
                    tvSharingBanner.setTextColor(ContextCompat.getColor(this, R.color.lc_danger))
                } else {
                    tvSharingBanner.text = "● 正在共享屏幕"
                    tvSharingBanner.setTextColor(ContextCompat.getColor(this, R.color.lc_success))
                }
            }
        }
    }

    /** 局域网自动发现：列出附近的电脑，点一下自动填入地址 */
    private fun startDiscovery() {
        nearbyDevices.clear()
        renderNearby()
        Discovery.start { device ->
            if (LocalServer.isRunning() && isOwnHost(device.host)) return@start
            runOnUiThread {
                val prev = nearbyDevices[device.host]
                if (prev == null || prev != device) {
                    nearbyDevices[device.host] = device
                    renderNearby()
                }
            }
        }
    }

    private fun stopDiscovery() {
        Discovery.stop()
    }

    private fun renderNearby() {
        if (!::llNearby.isInitialized) return
        llNearby.removeAllViews()
        if (nearbyDevices.isEmpty()) {
            llNearby.addView(
                TextView(this).apply {
                    text = "正在搜索…（电脑需运行投屏服务）"
                    textSize = 11f
                    setTextColor(ContextCompat.getColor(this@MainActivity, R.color.lc_text2))
                    setPadding(0, 2, 0, 2)
                },
            )
            return
        }
        for ((host, d) in nearbyDevices) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                setPadding(0, 3, 0, 3)
            }
            val label = "${d.name}  ·  $host:${d.signalPort}"
            row.addView(
                TextView(this).apply {
                    text = label
                    textSize = 12f
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
                    setTextColor(ContextCompat.getColor(this@MainActivity, R.color.lc_text))
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                },
            )
            row.addView(
                Button(this).apply {
                    text = "使用"
                    textSize = 11f
                    isAllCaps = false
                    isSingleLine = true
                    minWidth = 0
                    minimumWidth = 0
                    setPadding(0, 0, 0, 0)
                    layoutParams = LinearLayout.LayoutParams(dpToPx(56), dpToPx(32))
                    setOnClickListener {
                        etHost.setText(host)
                        if (etReceiver.text.isNullOrBlank()) {
                            etReceiver.setText("${d.webScheme}://$host:${d.webPort}")
                        }
                        prefs.edit()
                            .putString("host", host)
                            .putString("receiver", etReceiver.text.toString().trim())
                            .apply()
                        Toast.makeText(
                            this@MainActivity,
                            "已填入 ${d.name}（$host）",
                            Toast.LENGTH_SHORT,
                        ).show()
                        refreshAddresses()
                    }
                },
            )
            llNearby.addView(row)
        }
    }

    override fun onResume() {
        super.onResume()
        refreshA11yButton()
        refreshParamsSummary()
        updateLocalServerUi()
        refreshAddresses()
        if (CastEngine.isRunning()) {
            renderSignalStatus(CastEngine.signalStatus())
            CastOverlay.show(this)
        } else if (CastEngine.hasSavedRoom()) {
            // 从后台回来时，如果投屏已被系统断开，恢复「重新加入房间」入口
            renderSavedRoomUi()
        }
        updateRoomActionUi()
    }

    // ---------- 一键本机服务（无需电脑 / Node 环境） ----------

    private fun isOwnHost(host: String): Boolean {
        val bare = Hosts.bare(host)
        if (bare == "127.0.0.1" || bare == "::1" || bare == "localhost") return true
        return runCatching { LocalServer.lanAddresses().contains(bare) }.getOrDefault(false)
    }

    private fun startLocalServer(auto: Boolean) {
        if (LocalServer.isRunning()) {
            updateLocalServerUi()
            return
        }
        btnLocalServer.isEnabled = false
        tvLocalServerStatus.text = "本机服务：正在启动…"
        // 必须用前台服务承载服务端，否则切到浏览器/锁屏后进程被冻结，端口会超时不可达
        runCatching { LocalServerService.start(applicationContext) }
        Thread {
            var waited = 0
            while (!LocalServer.isRunning() && LocalServer.lastError == null && waited < 4000) {
                try {
                    Thread.sleep(100)
                } catch (_: InterruptedException) {
                    break
                }
                waited += 100
            }
            var error = LocalServer.lastError
            if (error == null && !LocalServer.isRunning()) {
                error = "本机服务启动失败：前台服务未就绪"
            }
            if (error == null && !LocalServer.selfCheck()) {
                error = "本机服务自检失败：端口 ${LocalServer.SIGNAL_PORT} 没有响应"
            }
            if (error == null) {
                // 前台服务已持有端口；再确认一次欢迎页也能返回 200
                error = verifyReceiverPage()
            }
            val finalError = error
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                btnLocalServer.isEnabled = true
                if (finalError == null) {
                    prefs.edit().putBoolean("localServerEnabled", true).apply()
                    val lan = LocalServer.primaryLanAddress()
                    val base = LocalServer.receiverBase()
                    val entries = LocalServer.lanEntries()
                    if (!auto || etHost.text.isNullOrBlank()) {
                        etHost.setText("127.0.0.1")
                        etReceiver.setText(base)
                        prefs.edit()
                            .putString("host", "127.0.0.1")
                            .putString("receiver", base)
                            .apply()
                    }
                    updateLocalServerUi()
                    refreshAddresses()
                    if (!auto) {
                        val msg = if (entries.isEmpty()) {
                            "本机服务已启动，但未检测到 Wi-Fi 局域网地址，请连接与电脑相同的 Wi-Fi"
                        } else {
                            "本机服务已启动！其他设备访问 http://${entries.first().ip}:${LocalServer.SIGNAL_PORT}/"
                        }
                        Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                    }
                    appendLog("本机服务已启动：$base（信令 ws://$lan:${LocalServer.SIGNAL_PORT}）")
                } else {
                    LocalServerService.stop(applicationContext)
                    prefs.edit().putBoolean("localServerEnabled", false).apply()
                    updateLocalServerUi()
                    Toast.makeText(this, finalError, Toast.LENGTH_LONG).show()
                    appendLog(finalError)
                }
            }
        }.start()
    }

    private fun verifyReceiverPage(): String? = runCatching {
        val conn = java.net.URL("http://127.0.0.1:${LocalServer.SIGNAL_PORT}/").openConnection() as java.net.HttpURLConnection
        conn.connectTimeout = 2500
        conn.readTimeout = 2500
        conn.requestMethod = "GET"
        val code = conn.responseCode
        val body = runCatching { conn.inputStream.bufferedReader().use { it.readText() } }.getOrDefault("")
        conn.disconnect()
        if (code != 200) "本机接收页返回异常（HTTP $code）"
        else if (!body.contains("<div id=\"root\"") && !body.contains("<!doctype html", ignoreCase = true)) {
            "本机接收页资源异常：请重新构建包含 Web 资源的 APK"
        } else null
    }.getOrElse { "本机接收页访问失败：${it.message ?: it.javaClass.simpleName}" }

    private fun stopLocalServer() {
        LocalServerService.stop(applicationContext)
        LocalServer.stop()
        prefs.edit().putBoolean("localServerEnabled", false).apply()
        updateLocalServerUi()
        Toast.makeText(this, "本机服务已停止", Toast.LENGTH_SHORT).show()
    }

    private fun updateLocalServerUi() {
        if (!::tvLocalServerStatus.isInitialized) return
        if (LocalServer.isRunning()) {
            val entries = LocalServer.lanEntries()
            val lines = if (entries.isEmpty()) {
                "未检测到 Wi-Fi 局域网地址，请连接与电脑相同的 Wi-Fi（手机流量地址无法被电脑访问）"
            } else {
                entries.joinToString("\n") { "http://${it.ip}:${LocalServer.SIGNAL_PORT}/  (${it.iface})" }
            }
            val lan = entries.firstOrNull()?.ip ?: "未连接 Wi-Fi"
            tvLocalServerStatus.text =
                "本机服务：运行中 · 自检正常\n其他设备浏览器打开：\n$lines\n手机 App 里的「电脑地址」填 $lan"
            btnLocalServer.text = "停止本机服务"
        } else {
            tvLocalServerStatus.text =
                "本机服务：未启动（启动后手机自带信令+接收页，无需电脑和 Node，一键可用）"
            btnLocalServer.text = "一键启动本机服务"
        }
    }

    /** 首页显示当前投屏参数（在「投屏设置」里改完返回后自动刷新） */
    private fun refreshParamsSummary() {
        cbSystemAudio.isChecked = prefs.getBoolean("systemAudio", true)
        val quality = when (prefs.getString("castQuality", "auto")) {
            "smooth" -> "流畅 720p"
            "hd" -> "高清 1080p"
            "uhd" -> "超清 4K"
            else -> "自动（原生）"
        }
        val fps = prefs.getString("castFps", "60") ?: "60"
        val codec = when (prefs.getString("castCodec", "auto")) {
            "h264" -> "H.264"
            "vp8" -> "VP8"
            "vp9" -> "VP9"
            "av1" -> "AV1"
            else -> "自动编码"
        }
        val transport = if (prefs.getString("castTransport", "auto") == "relay") "仅中继" else "自动直连"
        val bitrate = prefs.getString("castBitrate", "auto")?.toIntOrNull() ?: 0
        val bitrateLabel = if (bitrate > 0) " · ${bitrate / 1000}Mbps" else ""
        tvParams.text = "当前参数：$quality · ${fps}fps$bitrateLabel · $codec · $transport（点「投屏设置」修改）"
    }

    /** 读取并显示本机可访问地址（IPv4 多个 / IPv6 / 域名），点「复制」直接给观看端 */
    private fun refreshAddresses() {
        if (!::llAddresses.isInitialized) return
        llAddresses.removeAllViews()
        val host = Hosts.bare(hostInput())
        if (host.isEmpty()) {
            addAddressRow("请先在上方填写电脑地址（运行信令服务的 IP）", null)
            return
        }
        addAddressRow("正在读取 $host 的可访问地址…", null)
        val webPort = when {
            LocalServer.isRunning() && isOwnHost(host) -> LocalServer.WEB_PORT
            else -> Regex(":(\\d+)").find(receiverInput())?.groupValues?.get(1)?.toIntOrNull()
        }
        Thread {
            val list = NetInfo.fetch(host, webPort)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                llAddresses.removeAllViews()
                // 链路本地 IPv6（fe80::）跨设备基本不可用，默认不显示，列表更清爽
                val usable = list.filter { !it.linkLocal }
                val shown = if (usable.isNotEmpty()) usable else list
                if (shown.isEmpty()) {
                    addAddressRow("没有读到地址（确认电脑已启动、8787 端口可访问）", null)
                } else {
                    shown.forEach { a ->
                        val label = buildString {
                            append(a.family)
                            append("  ")
                            append(a.host)
                            if (a.linkLocal) append("（链路本地）")
                            append("  ")
                            append(a.iface)
                        }
                        addAddressRow(label, a.webUrl)
                    }
                    val hidden = list.size - shown.size
                    if (hidden > 0) addAddressRow("已隐藏 $hidden 个链路本地地址（跨设备通常不可用）", null)
                }
            }
        }.start()
    }

    private fun addAddressRow(label: String, copyText: String?) {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(0, 4, 0, 4)
        }
        row.addView(
            TextView(this).apply {
                text = label
                textSize = 11f
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.lc_text2))
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            },
        )
        if (copyText != null) {
            row.addView(
                Button(this).apply {
                    text = "复制"
                    textSize = 10f
                    isAllCaps = false
                    isSingleLine = true
                    minWidth = 0
                    minimumWidth = 0
                    setPadding(0, 0, 0, 0)
                    layoutParams = LinearLayout.LayoutParams(dpToPx(52), dpToPx(32))
                    setOnClickListener {
                        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                        cm.setPrimaryClip(android.content.ClipData.newPlainText("LinkCast", copyText))
                        Toast.makeText(this@MainActivity, "已复制：$copyText", Toast.LENGTH_SHORT).show()
                    }
                },
            )
        }
        llAddresses.addView(row)
    }

    private fun dpToPx(v: Int): Int = (v * resources.displayMetrics.density + 0.5f).toInt()

    override fun onStop() {
        stopRoomAgeTicker()
        CastEngine.setPreviewListener(null)
        if (CastEngine.listener === this) CastEngine.listener = null
        stopDiscovery()
        super.onStop()
    }

    /**
     * Android 15（targetSdk 35）默认强制 edge-to-edge，内容会画到状态栏/导航栏下面，
     * 标题会被系统状态栏、投屏胶囊挡住。这里按系统栏高度补齐页头与底部内边距。
     */
    private fun applySystemBarInsets() {
        val header = findViewById<android.view.View>(R.id.headerBar)
        val scroll = findViewById<android.view.View>(R.id.contentScroll)
        val baseTop = header.paddingTop
        val baseBottom = scroll.paddingBottom
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(
            findViewById(android.R.id.content),
        ) { _, insets ->
            val bars = insets.getInsets(androidx.core.view.WindowInsetsCompat.Type.systemBars())
            header.setPadding(header.paddingLeft, baseTop + bars.top, header.paddingRight, header.paddingBottom)
            scroll.setPadding(scroll.paddingLeft, scroll.paddingTop, scroll.paddingRight, baseBottom + bars.bottom)
            insets
        }
    }

    private fun refreshA11yButton() {
        val on = ControlInjector.isServiceEnabled(this)
        btnA11y.text = getString(if (on) R.string.a11y_on else R.string.a11y_off)
    }

    private fun hostInput(): String =
        etHost.text.toString().trim()
            .removePrefix("http://").removePrefix("https://")
            .trimEnd('/')

    private fun receiverInput(): String = etReceiver.text.toString().trim()

    // ---------- 加入观看 ----------

    private fun startViewer(raw: String) {
        if (CastEngine.isRunning()) {
            Toast.makeText(this, "投屏中无法加入观看，请先停止投屏", Toast.LENGTH_SHORT).show()
            return
        }
        val target = parseJoinTarget(raw)
        if (target == null) {
            Toast.makeText(this, "请输入 6 位房间码，或粘贴接收页链接/扫描二维码", Toast.LENGTH_LONG).show()
            return
        }
        prefs.edit().putString("joinInput", raw.trim()).apply()
        // 设置里选了「网页兼容」内核时，直接用 WebView 打开接收页（Chrome 的 WebRTC 实现）
        val webKernel = prefs.getString("viewerEngine", "native") == "web"
        val intent = if (webKernel) {
            Intent(this, WebViewerActivity::class.java)
        } else {
            Intent(this, ViewerActivity::class.java)
        }
            .putExtra(ViewerActivity.EXTRA_HOST, target.host)
            .putExtra(ViewerActivity.EXTRA_CODE, target.code)
            .putExtra(ViewerActivity.EXTRA_TOKEN, target.token)
            .putExtra(ViewerActivity.EXTRA_DEVICE_NAME, deviceName())
        startActivity(intent)
    }

    /**
     * 支持：
     *  - 6 位房间码（用「电脑地址」作为信令主机）
     *  - 接收页链接：https://host:5173/#/join?code=123456
     *  - 扫码链接：  https://host:5173/#/j/<qrToken>
     *  - 不带协议的 host:port/#/join?code=...
     */
    private fun parseJoinTarget(raw: String): JoinTarget? {
        val text = raw.trim()
        if (text.isEmpty()) return null
        if (Regex("^\\d{6}$").matches(text)) {
            val host = normalizeHost(hostInput()) ?: return null
            return JoinTarget(host, text, null)
        }
        val withScheme =
            if (text.startsWith("http://") || text.startsWith("https://")) text else "http://$text"
        val uri = runCatching { Uri.parse(withScheme) }.getOrNull() ?: return null
        val host = uri.host ?: return null
        val code = Regex("[?&]code=(\\d{6})").find(text)?.groupValues?.get(1)
        val token = Regex("/j/([A-Za-z0-9._-]+)").find(text)?.groupValues?.get(1)
        return when {
            code != null -> JoinTarget(host, code, null)
            token != null -> JoinTarget(host, null, token)
            else -> null
        }
    }

    private fun normalizeHost(raw: String): String? {
        if (raw.isBlank()) return null
        val s = raw.trim()
            .removePrefix("http://")
            .removePrefix("https://")
            .trimEnd('/')
        // IPv6：[a:b::1] / [a:b::1]:8787 / 裸 a:b::1（不带端口）
        if (s.startsWith("[")) return s.substringAfter("[").substringBefore("]")
        if (s.count { it == ':' } >= 2) return Hosts.bare(s)
        return runCatching { Uri.parse("http://$s").host }.getOrNull()
    }

    private fun onCreateClicked() {
        if (ViewerEngine.isRunning()) {
            Toast.makeText(this, "观看中无法发起投屏，请先退出观看", Toast.LENGTH_SHORT).show()
            return
        }
        val host = hostInput()
        if (host.isEmpty()) {
            Toast.makeText(this, "请先填写电脑局域网地址", Toast.LENGTH_SHORT).show()
            return
        }
        val desiredCode = etRoomCode.text.toString().trim()
        if (desiredCode.isNotEmpty() && !Regex("^\\d{6}$").matches(desiredCode)) {
            Toast.makeText(this, "自定义房间号需为 6 位数字", Toast.LENGTH_SHORT).show()
            return
        }
        prefs.edit()
            .putString("host", host)
            .putString("receiver", receiverInput())
            .putString("roomCode", desiredCode)
            .putBoolean("systemAudio", cbSystemAudio.isChecked)
            .apply()
        if (CastEngine.isRunning()) {
            Toast.makeText(this, "已在投屏中", Toast.LENGTH_SHORT).show()
            return
        }
        ensureOverlayThenStart()
    }

    /** 悬浮共享提示只在本机显示（FLAG_SECURE，不进入观看端画面） */
    private fun ensureOverlayThenStart() {
        val canDraw = CastOverlay.canDraw(this)
        val shareNeeds = CastOverlay.isEnabled(this) && !canDraw
        // 悬浮弹幕默认开启：没授权的话，投屏时观众弹幕就无法实时显示
        val danmakuNeeds = prefs.getBoolean("danmakuOverlay", true) && !canDraw
        if (!shareNeeds && !danmakuNeeds) {
            ensureBatteryThenStart()
            return
        }
        val message = when {
            shareNeeds && danmakuNeeds ->
                "开启后：\n" +
                    "1) 切到视频 App / 全屏播放时，左上角显示「正在共享屏幕」；\n" +
                    "2) 观众发来的弹幕会短暂显示在屏幕底部，实时可见。\n\n" +
                    "共享提示不会进入观看端画面；弹幕会出现在投屏画面里（观看端也能看到这一条）。"
            shareNeeds ->
                "开启后，即使你切到视频 App、全屏播放，也能在屏幕左上角看到「正在共享屏幕」。\n\n" +
                    "该提示只在本机显示，不会出现在观看端画面里。"
            else ->
                "观众发来的弹幕会短暂显示在屏幕底部，这样你切到视频 App 时也能实时看到。\n\n" +
                    "弹幕会出现在投屏画面里（观看端也能看到这一条），可在「投屏设置 → 悬浮弹幕」关闭。"
        }
        AlertDialog.Builder(this)
            .setTitle(if (danmakuNeeds && !shareNeeds) "开启悬浮弹幕" else "开启悬浮窗权限")
            .setMessage(message)
            .setPositiveButton("去开启") { _, _ -> CastOverlay.requestPermission(this) }
            .setNegativeButton("仍然投屏") { _, _ -> ensureBatteryThenStart() }
            .setOnCancelListener { ensureBatteryThenStart() }
            .show()
    }

    /** 电池优化白名单：避免后台/视频全屏时被系统回收 */
    private fun ensureBatteryThenStart() {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        val ignoring = pm.isIgnoringBatteryOptimizations(packageName)
        if (ignoring || prefs.getBoolean("bgPrompted", false)) {
            startShareFlow()
            return
        }
        prefs.edit().putBoolean("bgPrompted", true).apply()
        AlertDialog.Builder(this)
            .setTitle("允许后台稳定运行")
            .setMessage(
                "视频全屏或切到后台时，系统可能回收采集服务导致观看端断流。\n\n" +
                    "建议允许忽略电池优化，并在系统设置中允许自启动/后台运行（小米、华为、OPPO 等尤其需要）。",
            )
            .setPositiveButton("去设置") { _, _ -> openBatterySettings() }
            .setNegativeButton("仍然投屏") { _, _ -> startShareFlow() }
            .setOnCancelListener { startShareFlow() }
            .show()
    }

    private fun openBatterySettings() {
        try {
            startActivity(
                Intent(
                    Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:$packageName"),
                ),
            )
        } catch (_: Exception) {
            try {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            } catch (_: Exception) {
                /* noop */
            }
        }
    }

    private fun startShareFlow() {
        // 密码房：先校验密码
        if (spRoomMode.selectedItemPosition == 1 && etRoomPassword.text.toString().trim().length < 4) {
            Toast.makeText(this, "密码房需要至少 4 位密码", Toast.LENGTH_SHORT).show()
            etRoomPassword.requestFocus()
            return
        }
        val needed = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= 33 && !granted(Manifest.permission.POST_NOTIFICATIONS)) {
            needed += Manifest.permission.POST_NOTIFICATIONS
        }
        if (Build.VERSION.SDK_INT <= 28 && !granted(Manifest.permission.WRITE_EXTERNAL_STORAGE)) {
            needed += Manifest.permission.WRITE_EXTERNAL_STORAGE
        }
        if (cbSystemAudio.isChecked && !granted(Manifest.permission.RECORD_AUDIO)) {
            needed += Manifest.permission.RECORD_AUDIO
        }
        if (needed.isNotEmpty()) permLauncher.launch(needed.toTypedArray()) else launchProjection()
    }

    private fun granted(permission: String) =
        ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

    private fun launchProjection() {
        val pm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        appendLog("请求屏幕采集授权…")
        projectionLauncher.launch(pm.createScreenCaptureIntent())
    }

    /** 重新加入断开前仍在房间里的投屏（需要重新授权屏幕采集） */
    private fun startRejoinFlow() {
        val code = CastEngine.savedRoomCode()
        val token = CastEngine.savedQrToken()
        if (code.isEmpty() || token.isEmpty()) {
            Toast.makeText(this, "没有可重新加入的房间", Toast.LENGTH_SHORT).show()
            updateRoomActionUi()
            return
        }
        // 恢复上次连接到的服务器/接收页/房间参数，避免用户改过输入框后连错地址
        CastEngine.savedHost().takeIf { it.isNotBlank() }?.let { etHost.setText(it) }
        CastEngine.savedReceiverUrl().takeIf { it.isNotBlank() }?.let { etReceiver.setText(it) }
        etRoomCode.setText(code)
        etRoomPassword.setText(CastEngine.savedRoomPassword())
        cbSystemAudio.isChecked = CastEngine.savedSystemAudio() && SystemAudioCapture.supported
        when (CastEngine.savedRoomMode()) {
            "password" -> spRoomMode.setSelection(1)
            "approval" -> spRoomMode.setSelection(2)
            else -> spRoomMode.setSelection(0)
        }
        rejoinRequested = true
        appendLog("准备重新加入房间 $code…")
        val needed = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= 33 && !granted(Manifest.permission.POST_NOTIFICATIONS)) {
            needed += Manifest.permission.POST_NOTIFICATIONS
        }
        if (cbSystemAudio.isChecked && !granted(Manifest.permission.RECORD_AUDIO)) {
            needed += Manifest.permission.RECORD_AUDIO
        }
        if (needed.isNotEmpty()) permLauncher.launch(needed.toTypedArray()) else launchProjection()
    }

    private fun startShareService(code: Int, data: Intent, rejoin: Boolean = false) {
        val mode = if (rejoin) {
            CastEngine.savedRoomMode()
        } else {
            when (spRoomMode.selectedItemPosition) {
                1 -> "password"
                2 -> "approval"
                else -> "open"
            }
        }
        val host = if (rejoin) CastEngine.savedHost().ifBlank { hostInput() } else hostInput()
        val receiver = if (rejoin) CastEngine.savedReceiverUrl().ifBlank { receiverInput() } else receiverInput()
        val roomCode = if (rejoin) CastEngine.savedRoomCode() else etRoomCode.text.toString().trim()
        val systemAudio = if (rejoin) CastEngine.savedSystemAudio() else cbSystemAudio.isChecked
        val password = if (rejoin) CastEngine.savedRoomPassword() else etRoomPassword.text.toString()
        val intent = Intent(this, ScreenShareService::class.java)
            .putExtra("resultCode", code)
            .putExtra("data", data)
            .putExtra("host", host)
            .putExtra("deviceName", deviceName())
            .putExtra("receiverUrl", receiver)
            .putExtra("roomCode", roomCode)
            .putExtra("systemAudio", systemAudio)
            .putExtra("roomMode", mode)
            .putExtra("roomPassword", password)
            .putExtra("rejoinToken", if (rejoin) CastEngine.savedQrToken() else "")
        prefs.edit()
            .putInt("roomModeIndex", spRoomMode.selectedItemPosition)
            .apply()
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(intent) else startService(intent)
        btnCreate.isEnabled = false
        btnStop.isEnabled = true
        btnRefreshLink.isEnabled = true
        btnRefreshLink.text = "刷新连接"
        btnScreenshot.isEnabled = true
        btnRecord.isEnabled = true
        if (rejoin) {
            // 立即把房间卡片显示出来，等信令重新 join 成功后同步观看端
            roomCard.visibility = android.view.View.VISIBLE
            danmakuCard.visibility = android.view.View.VISIBLE
            tvRoomCode.text = roomCode
            tvLink.text = CastEngine.savedLink()
            renderQr(tvLink.text.toString())
            tvSharingBanner.text = "● 正在重新加入房间 $roomCode…"
            tvSharingBanner.setTextColor(ContextCompat.getColor(this, R.color.lc_success))
            startRoomAgeTicker()
            appendLog("正在重新加入房间 $roomCode（观看端无需退出）")
        } else {
            appendLog("投屏服务已启动")
        }
    }

    private fun onStopClicked() {
        CastEngine.stopByUser()
        // 用户主动停止：明确忘记房间，之后不再显示「重新加入」
        CastEngine.forgetRoom()
        stopService(Intent(this, ScreenShareService::class.java))
        resetRoomUi()
        btnCreate.isEnabled = true
        btnStop.isEnabled = false
        btnRefreshLink.isEnabled = false
        btnRefreshLink.text = "刷新连接"
        btnScreenshot.isEnabled = false
        btnRecord.isEnabled = false
        appendLog("已停止投屏")
    }

    private fun deviceName(): String = "${Build.MANUFACTURER} ${Build.MODEL} 手机"

    private fun copy(label: String, text: String) {
        if (text.isBlank()) return
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
        cm.setPrimaryClip(android.content.ClipData.newPlainText(label, text))
        Toast.makeText(this, "${label}已复制", Toast.LENGTH_SHORT).show()
    }

    private fun sendDanmaku() {
        val text = etDanmaku.text.toString().trim()
        if (text.isEmpty() || !danmakuEnabled) return
        CastEngine.sendDanmaku(text)
        etDanmaku.setText("")
    }

    private fun renderDanmakuState() {
        btnDanmakuToggle.text = if (danmakuEnabled) "关闭弹幕" else "开启弹幕"
        etDanmaku.isEnabled = danmakuEnabled
        btnSendDanmaku.isEnabled = danmakuEnabled
        etDanmaku.hint = if (danmakuEnabled) "发条弹幕，房间里所有人都能看到…" else "弹幕已关闭"
    }

    private fun appendDanmaku(name: String, text: String) {
        if (tvDanmakuFeed.text.toString() == "还没有弹幕，来发第一条吧") tvDanmakuFeed.setText("")
        tvDanmakuFeed.append("$name：$text\n")
        val all = tvDanmakuFeed.text.toString()
        if (all.length > 1200) tvDanmakuFeed.text = all.takeLast(1200)
    }

    /** 房间创建时长展示（每秒刷新） */
    private val uiHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val roomAgeTick = object : Runnable {
        override fun run() {
            val start = CastEngine.roomCreatedAt()
            if (start <= 0L || !CastEngine.isRunning()) return
            val s = ((System.currentTimeMillis() - start) / 1000).coerceAtLeast(0)
            val h = s / 3600
            val m = (s % 3600) / 60
            val sec = s % 60
            tvRoomAge.text = if (h > 0) {
                "房间已创建 $h:${"%02d".format(m)}:${"%02d".format(sec)}"
            } else {
                "房间已创建 ${"%02d".format(m)}:${"%02d".format(sec)}"
            }
            uiHandler.postDelayed(this, 1000)
        }
    }

    private fun startRoomAgeTicker() {
        uiHandler.removeCallbacks(roomAgeTick)
        uiHandler.post(roomAgeTick)
    }

    private fun stopRoomAgeTicker() {
        uiHandler.removeCallbacks(roomAgeTick)
        if (::tvRoomAge.isInitialized) tvRoomAge.text = ""
    }

    /**
     * 投屏已断开但房间还保留：显示房间卡片和「重新加入房间」按钮。
     * 观看端没有退出时，重新加入会回到同一个房间码，不需要观看端重新扫码。
     */
    private fun renderSavedRoomUi(reason: String? = null) {
        val code = CastEngine.savedRoomCode()
        if (code.isEmpty() || !CastEngine.hasSavedRoom()) {
            resetRoomUi()
            return
        }
        stopRoomAgeTicker()
        roomCard.visibility = android.view.View.VISIBLE
        danmakuCard.visibility = android.view.View.GONE
        tvRoomCode.text = code
        val link = CastEngine.savedLink()
        tvLink.text = link
        if (link.isNotBlank()) renderQr(link)
        tvSignal.text = "信令：已断开（房间可重新加入）"
        tvViewers.text = "观看端 --"
        tvBitrate.text = "码率 -- kbps"
        tvFps.text = "帧率 -- fps"
        tvRtt.text = "RTT -- ms"
        tvCodec.text = ""
        tvRoomAge.text = "房间 $code 仍保留"
        tvSharingBanner.text = "● 投屏已断开 · 房间 $code 仍可重新加入"
        tvSharingBanner.setTextColor(ContextCompat.getColor(this, R.color.lc_success))
        btnCreate.isEnabled = true
        btnStop.isEnabled = true
        btnRefreshLink.isEnabled = true
        btnRefreshLink.text = "重新加入房间"
        btnScreenshot.isEnabled = false
        btnRecord.isEnabled = false
        if (reason != null) {
            appendLog("投屏已断开：$reason（房间 $code 仍保留，可点「重新加入房间」）")
        }
    }

    /** 「刷新连接」在运行中=重连；已断开但有房间=重新加入 */
    private fun updateRoomActionUi() {
        if (CastEngine.isRunning()) {
            btnRefreshLink.text = "刷新连接"
            btnRefreshLink.isEnabled = true
        } else if (CastEngine.hasSavedRoom()) {
            btnRefreshLink.text = "重新加入房间"
            btnRefreshLink.isEnabled = true
            btnStop.isEnabled = true
            btnCreate.isEnabled = true
        } else {
            btnRefreshLink.text = "刷新连接"
            btnRefreshLink.isEnabled = false
        }
    }

    private fun resetRoomUi() {
        stopRoomAgeTicker()
        roomCard.visibility = android.view.View.GONE
        danmakuCard.visibility = android.view.View.GONE
        tvSignal.text = "信令：未连接"
        tvViewers.text = "观看端 0"
        tvBitrate.text = "码率 -- kbps"
        tvFps.text = "帧率 -- fps"
        tvRtt.text = "RTT -- ms"
        tvCodec.text = ""
    }

    private fun renderQr(content: String) {
        Thread {
            try {
                val hints = mapOf(EncodeHintType.MARGIN to 1, EncodeHintType.CHARACTER_SET to "UTF-8")
                val matrix = MultiFormatWriter().encode(content, BarcodeFormat.QR_CODE, 480, 480, hints)
                val bmp = Bitmap.createBitmap(matrix.width, matrix.height, Bitmap.Config.ARGB_8888)
                for (y in 0 until matrix.height) {
                    for (x in 0 until matrix.width) {
                        bmp.setPixel(x, y, if (matrix.get(x, y)) Color.BLACK else Color.WHITE)
                    }
                }
                runOnUiThread { ivQr.setImageBitmap(bmp) }
            } catch (e: Exception) {
                appendLog("二维码生成失败: ${e.message}")
            }
        }.start()
    }

    private fun appendLog(line: String) {
        val stamped = "[${timeFmt.format(Date())}] $line\n"
        tvLog.append(stamped)
        val text = tvLog.text.toString()
        if (text.length > 4000) tvLog.text = text.takeLast(4000)
        if (logAutoScroll) {
            logScroll.post { logScroll.fullScroll(android.view.View.FOCUS_DOWN) }
        }
    }

    // ---------- CastEngine.Listener（主线程回调） ----------

    override fun onSignalStatus(status: String) {
        renderSignalStatus(status)
    }

    /** 把信令状态渲染到实时状态区（从后台回来时也会用 CastEngine 的最新状态刷新） */
    private fun renderSignalStatus(status: String) {
        tvSignal.text = when (status) {
            "open" -> "信令：已连接"
            "connecting" -> "信令：连接中…"
            "reconnecting" -> "信令：重连中…"
            else -> "信令：已断开"
        }
    }

    override fun onRoomReady(roomCode: String, link: String) {
        tvRoomCode.text = roomCode
        tvLink.text = link
        roomCard.visibility = android.view.View.VISIBLE
        danmakuCard.visibility = android.view.View.VISIBLE
        tvSharingBanner.text = "● 正在共享屏幕 · 观看端 0"
        btnRefreshLink.text = "刷新连接"
        btnRefreshLink.isEnabled = true
        renderDanmakuState()
        renderQr(link)
        startRoomAgeTicker()
        appendLog("房间就绪，等待观看端扫码…")
        Toast.makeText(this, "已开始共享屏幕 · 下拉通知栏可直接发弹幕", Toast.LENGTH_SHORT).show()
    }

    override fun onRoomCreateFailed(code: Int, message: String) {
        val detail = when (code) {
            6001 -> "$message。\n\n请换一个 6 位数字，或把「自定义房间号」留空让 App 自动生成。"
            else -> message
        }
        if (code == 6001) {
            // 清空自定义房间号，下次点「开始投屏」会自动生成可用的
            etRoomCode.setText("")
            prefs.edit().putString("roomCode", "").apply()
        }
        AlertDialog.Builder(this)
            .setTitle("创建房间失败")
            .setMessage(detail)
            .setPositiveButton("知道了", null)
            .show()
    }

    override fun onRoomClosed(reason: String) {
        stopService(Intent(this, ScreenShareService::class.java))
        if (CastEngine.hasSavedRoom()) {
            // 采集被系统停止/网络断开：房间身份仍在，观看端可能还在房间里
            renderSavedRoomUi(reason)
        } else {
            resetRoomUi()
            btnCreate.isEnabled = true
            btnStop.isEnabled = false
            btnRefreshLink.isEnabled = false
            btnRefreshLink.text = "刷新连接"
            btnScreenshot.isEnabled = false
            btnRecord.isEnabled = false
            appendLog("房间已结束：$reason")
        }
    }

    override fun onViewersChanged(count: Int) {
        tvViewers.text = "观看端 $count"
        tvSharingBanner.text = "● 正在共享屏幕 · 观看端 $count"
        if (count == 0) {
            tvBitrate.text = "码率 -- kbps"
            tvFps.text = "帧率 -- fps"
            tvRtt.text = "RTT -- ms"
            tvCodec.text = ""
        }
    }

    override fun onStats(bitrateKbps: Int, fps: Int, rttMs: Int, codec: String) {
        tvBitrate.text = "码率 $bitrateKbps kbps"
        tvFps.text = "帧率 $fps fps"
        tvRtt.text = "RTT $rttMs ms"
        tvCodec.text = if (codec.isNotEmpty()) codec.uppercase() else ""
    }

    override fun onApprovalRequest(deviceId: String, deviceName: String) {
        AlertDialog.Builder(this)
            .setTitle("加入请求")
            .setMessage("「$deviceName」请求加入你的投屏房间。")
            .setPositiveButton("允许") { _, _ -> CastEngine.respondApproval(deviceId, true) }
            .setNegativeButton("拒绝") { _, _ -> CastEngine.respondApproval(deviceId, false) }
            .setCancelable(false)
            .show()
    }

    /** 点击「观看端 N」查看列表，可长按/点选踢人 */
    private fun showViewersDialog() {
        if (!CastEngine.isRunning()) {
            Toast.makeText(this, "开始投屏后这里会显示观看端", Toast.LENGTH_SHORT).show()
            return
        }
        val list = CastEngine.viewerList()
        if (list.isEmpty()) {
            Toast.makeText(this, "还没有观看端加入", Toast.LENGTH_SHORT).show()
            return
        }
        val labels = list.map { o ->
            val name = o.optString("deviceName", "设备")
            val platform = o.optString("platform", "")
            if (platform.isEmpty()) name else "$name（$platform）"
        }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("观看端（${list.size}）· 点一项可移出")
            .setItems(labels) { _, which ->
                val id = list[which].optString("deviceId")
                val name = list[which].optString("deviceName", "设备")
                AlertDialog.Builder(this)
                    .setTitle("移出「$name」？")
                    .setMessage("该设备会立即断开，可再次加入。")
                    .setPositiveButton("移出") { _, _ -> CastEngine.kickViewer(id) }
                    .setNegativeButton("取消", null)
                    .show()
            }
            .setPositiveButton("关闭", null)
            .show()
    }

    override fun onFileUploadRequest(fromId: String, fromName: String) {
        AlertDialog.Builder(this)
            .setTitle("上传文件请求")
            .setMessage("「$fromName」请求上传文件到本机。\n\n允许后，对方才能在文件面板里选择文件发送给你。")
            .setPositiveButton("允许") { _, _ -> CastEngine.respondFileUpload(fromId, true) }
            .setNegativeButton("拒绝") { _, _ -> CastEngine.respondFileUpload(fromId, false) }
            .setOnCancelListener { CastEngine.respondFileUpload(fromId, false) }
            .setCancelable(true)
            .show()
    }

    override fun onCtrlRequest(fromId: String, fromName: String) {
        refreshA11yButton()
        if (!ControlInjector.isServiceEnabled(this)) {
            AlertDialog.Builder(this)
                .setTitle("观看端请求控制")
                .setMessage(
                    "「$fromName」请求控制本机。\n\n被控注入依赖无障碍服务，" +
                        "请在系统设置 → 已安装的服务中开启「${getString(R.string.a11y_label)}」，" +
                        "返回本页后让观看端重新请求。",
                )
                .setPositiveButton("去开启") { _, _ ->
                    CastEngine.respondControl(fromId, false)
                    ControlInjector.openSettings(this)
                }
                .setNegativeButton("拒绝") { _, _ -> CastEngine.respondControl(fromId, false) }
                .setOnCancelListener { CastEngine.respondControl(fromId, false) }
                .setCancelable(true)
                .show()
            return
        }
        AlertDialog.Builder(this)
            .setTitle("观看端请求控制")
            .setMessage(
                "「$fromName」请求控制本机。\n\n允许后，观看端的点击 / 拖拽 / 滚轮会注入到本机屏幕；" +
                    "Esc→返回、Home→主页；其余按键与精确粘贴受系统限制不支持。",
            )
            .setPositiveButton("允许并注入") { _, _ -> CastEngine.respondControl(fromId, true) }
            .setNegativeButton("拒绝") { _, _ -> CastEngine.respondControl(fromId, false) }
            .setOnCancelListener { CastEngine.respondControl(fromId, false) }
            .setCancelable(true)
            .show()
    }

    override fun onDanmaku(fromName: String, text: String) {
        appendDanmaku(fromName, text)
    }

    override fun onDanmakuEnabled(enabled: Boolean) {
        danmakuEnabled = enabled
        renderDanmakuState()
    }

    override fun onLog(line: String) {
        appendLog(line)
    }
}
