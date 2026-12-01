package app.linkcast.cast

import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.InputType
import android.util.Log
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.SurfaceHolder
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import org.webrtc.RendererCommon
import org.webrtc.SurfaceViewRenderer
import org.webrtc.VideoSink
import org.webrtc.VideoTrack
import java.util.ArrayDeque
import java.util.Locale

/**
 * 观看端：全屏播放发送端画面（远端声音由 WebRTC ADM 自动输出）。
 * 支持房间码 / 接收页链接 / 扫码进入，密码房在连接后弹窗补密码。
 */
class ViewerActivity : AppCompatActivity(), ViewerEngine.Listener {

    private lateinit var renderer: SurfaceViewRenderer
    private lateinit var tvTitle: TextView
    private lateinit var tvStats: TextView
    private lateinit var tvStatus: TextView
    private lateinit var btnMute: Button
    private lateinit var tvDanmaku: TextView
    private lateinit var etDanmaku: EditText
    private lateinit var btnViewerDanmaku: Button
    private lateinit var btnSendDanmaku: Button
    private lateinit var tvViewerLog: TextView

    private val danmakuLines = ArrayDeque<String>()
    private val logLines = ArrayDeque<String>()
    private var danmakuEnabled = true
    private var danmakuShow = true

    private var track: VideoTrack? = null
    private var muted = false
    private var ending = false
    private var pwdDialog: AlertDialog? = null
    private var roomLabel = ""
    private var joinHost = ""
    private var joinCode: String? = null
    private var joinToken: String? = null
    private var webHintShown = false

    // ---- 画面缩放/平移（PPT 字太小、看不清细节时放大） ----
    /** 1 = 原始大小；最大 5x */
    private var zoom = 1f
    private var panX = 0f
    private var panY = 0f
    private var lastZoomApplyAt = 0L

    /** 渲染器实际收到的帧数：用于区分“没有视频数据”和“有数据但没画出来” */
    @Volatile
    private var renderedFrames = 0
    private var lastWatchdogLogAt = 0L
    private var watchdogReattaches = 0
    private var lastSeenFrames = -1
    private var stalledSince = 0L
    private var noFrameSince = 0L
    private val ui = Handler(Looper.getMainLooper())

    private val frameCounter = VideoSink {
        renderedFrames++
        if (renderedFrames == 1) {
            ui.post {
                appendLog("首帧已到达并开始渲染")
                tvStatus.visibility = View.GONE
            }
        }
    }

    private val frameWatchdog = object : Runnable {
        override fun run() {
            if (!ViewerEngine.isRunning()) return
            val t = track
            if (t == null) {
                ui.postDelayed(this, 3000)
                return
            }
            val now = System.currentTimeMillis()
            val frames = renderedFrames
            if (frames == 0) {
                if (noFrameSince == 0L) noFrameSince = now
                if (now - lastWatchdogLogAt > 5000) {
                    lastWatchdogLogAt = now
                    appendLog("已连接但未收到可渲染帧（检查发送端采集/编码）")
                }
                if (!webHintShown && now - noFrameSince > 10_000) {
                    webHintShown = true
                    AlertDialog.Builder(this@ViewerActivity)
                        .setTitle("原生内核没有画面")
                        .setMessage(
                            "已经连接，但 10 秒内没有渲染出画面。\n\n" +
                                "可以改用「网页内核」观看 —— 它用的是和电脑网页端完全相同的 WebRTC 解码路径。",
                        )
                        .setPositiveButton("切换网页内核") { _, _ -> openWebKernel() }
                        .setNegativeButton("继续等待", null)
                        .show()
                }
                // 渲染器可能在后台重建过 Surface：前两次补挂尝试恢复，之后交给引擎重建会话
                if (watchdogReattaches < 2) {
                    watchdogReattaches++
                    reattachSink()
                }
            } else if (frames == lastSeenFrames) {
                // 画面卡住：连续一段时间没有任何新帧
                if (stalledSince == 0L) {
                    stalledSince = now
                } else if (now - stalledSince > 12_000 && watchdogReattaches < 3) {
                    watchdogReattaches++
                    stalledSince = 0L
                    appendLog("画面 12 秒无新帧，重新挂载渲染管线")
                    reattachSink()
                }
            } else {
                stalledSince = 0L
            }
            lastSeenFrames = frames
            ui.postDelayed(this, 4000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_viewer)
        // 黑色窗口背景：Surface 重建的瞬间不会闪出主题的浅色底（白屏）
        window.setBackgroundDrawable(ColorDrawable(Color.BLACK))
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.statusBarColor = android.graphics.Color.BLACK
        window.navigationBarColor = android.graphics.Color.BLACK

        renderer = findViewById(R.id.renderer)
        tvTitle = findViewById(R.id.tvViewerTitle)
        tvStats = findViewById(R.id.tvViewerStats)
        tvStatus = findViewById(R.id.tvViewerStatus)
        btnMute = findViewById(R.id.btnViewerMute)
        tvDanmaku = findViewById(R.id.tvViewerDanmaku)
        etDanmaku = findViewById(R.id.etViewerDanmaku)
        btnViewerDanmaku = findViewById(R.id.btnViewerDanmaku)
        btnSendDanmaku = findViewById(R.id.btnViewerSendDanmaku)
        tvViewerLog = findViewById(R.id.tvViewerLog)

        btnViewerDanmaku.setOnClickListener {
            danmakuShow = !danmakuShow
            renderDanmakuState()
        }
        // 弹幕输入行默认收起（不挡画面），点「💬 弹幕」再展开
        val rowDanmaku = findViewById<android.view.View>(R.id.rowDanmakuInput)
        findViewById<Button>(R.id.btnViewerDanmakuToggle).setOnClickListener {
            if (danmakuEnabled) {
                rowDanmaku.visibility = if (rowDanmaku.visibility == View.VISIBLE) View.GONE else View.VISIBLE
                if (rowDanmaku.visibility == View.VISIBLE) {
                    etDanmaku.requestFocus()
                    (getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager)
                        .showSoftInput(etDanmaku, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
                } else {
                    hideKeyboard()
                }
            }
        }
        btnSendDanmaku.setOnClickListener {
            val text = etDanmaku.text.toString().trim()
            if (text.isNotEmpty() && danmakuEnabled) {
                ViewerEngine.sendDanmaku(text)
                etDanmaku.setText("")
            }
        }
        renderDanmakuState()

        // 加入超时等状态时，点一下状态文字即可重试
        tvStatus.setOnClickListener { ViewerEngine.retryJoin() }

        // 渲染器与解码器共用同一个 EglBase（由 ViewerEngine 持有，不随 Activity 释放）
        val egl = ViewerEngine.eglBase()
        renderer.init(egl.eglBaseContext, null)
        renderer.setEnableHardwareScaler(true)
        renderer.setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FIT)
        renderer.setMirror(false)
        renderer.visibility = View.VISIBLE
        renderer.holder.addCallback(
            object : SurfaceHolder.Callback {
                override fun surfaceCreated(holder: SurfaceHolder) {
                    appendLog("Surface 已创建（重新挂载渲染）")
                    // 从后台/全屏返回时 Surface 会重建，此时补挂一次确保画面立刻回来
                    if (track != null) reattachSink()
                }

                override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                    Log.d("LinkCastViewer", "surface ${width}x$height")
                }

                override fun surfaceDestroyed(holder: SurfaceHolder) {
                    appendLog("Surface 已销毁（进入后台或切屏）")
                }
            },
        )
        ui.removeCallbacks(frameWatchdog)
        ui.postDelayed(frameWatchdog, 5000)

        findViewById<Button>(R.id.btnViewerClose).setOnClickListener { finish() }
        findViewById<Button>(R.id.btnViewerExit).setOnClickListener { finish() }
        // 截图当前观看画面（SurfaceView 用 PixelCopy 抓取）
        findViewById<Button>(R.id.btnViewerShot).setOnClickListener { captureViewerShot() }
        // 截图当前观看画面（SurfaceView 用 PixelCopy 抓取）
        findViewById<Button>(R.id.btnViewerShot).setOnClickListener { captureViewerShot() }
        findViewById<Button>(R.id.btnViewerWeb).setOnClickListener { openWebKernel() }
        btnMute.setOnClickListener {
            muted = !muted
            ViewerEngine.muteAudio(muted)
            btnMute.text = if (muted) "🔇 已静音" else "🔊 声音"
        }
        findViewById<Button>(R.id.btnViewerRefresh).setOnClickListener {
            appendLog("手动刷新画面")
            // 1) 本地重挂渲染管线（Surface 重建后一直黑的情况）
            reattachSink()
            renderedFrames = 0
            lastWatchdogLogAt = 0L
            watchdogReattaches = 0
            lastSeenFrames = -1
            stalledSince = 0L
            ui.removeCallbacks(frameWatchdog)
            ui.postDelayed(frameWatchdog, 5000)
            // 2) 让发送端重建会话，强制重新出关键帧；如果从来没收过画面则直接硬重连
            if (renderedFrames == 0) {
                ViewerEngine.hardReconnect()
            } else {
                ViewerEngine.refreshVideo()
            }
        }

        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() = finish()
            },
        )

        val host = intent.getStringExtra(EXTRA_HOST) ?: ""
        val code = intent.getStringExtra(EXTRA_CODE)
        val token = intent.getStringExtra(EXTRA_TOKEN)
        joinHost = host
        joinCode = code
        joinToken = token
        roomLabel = when {
            !code.isNullOrEmpty() -> "房间 $code"
            !token.isNullOrEmpty() -> "扫码加入"
            else -> ""
        }
        tvTitle.text = if (roomLabel.isEmpty()) "LinkCast 观看" else "LinkCast · $roomLabel"

        if (host.isEmpty() || (code.isNullOrEmpty() && token.isNullOrEmpty())) {
            Toast.makeText(this, "加入参数不完整", Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        ViewerEngine.listener = this
        ViewerEngine.start(
            this,
            host,
            code,
            token,
            null,
            intent.getStringExtra(EXTRA_DEVICE_NAME) ?: "Android 观看端",
        )
        hideSystemBars()
        setupZoomGestures()
    }

    /**
     * 双指捏合 / 双击放大 / 单指拖动平移（原生内核）。
     * 用的是「放大渲染器布局尺寸」而不是 View 的 scale 属性：
     * SurfaceView 的画面在独立 surface 上，scaleX/scaleY 不会作用到画面本身。
     */
    private fun setupZoomGestures() {
        val scale = ScaleGestureDetector(
            this,
            object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScale(detector: ScaleGestureDetector): Boolean {
                    zoom = (zoom * detector.scaleFactor).coerceIn(1f, 5f)
                    if (zoom <= 1.001f) {
                        panX = 0f
                        panY = 0f
                    }
                    applyZoom(false)
                    return true
                }

                override fun onScaleEnd(detector: ScaleGestureDetector) {
                    applyZoom(true)
                }
            },
        )
        val gestures = GestureDetector(
            this,
            object : GestureDetector.SimpleOnGestureListener() {
                override fun onDown(e: MotionEvent): Boolean = true

                override fun onDoubleTap(e: MotionEvent): Boolean {
                    zoom = if (zoom > 1.2f) 1f else 2.5f
                    panX = 0f
                    panY = 0f
                    applyZoom(true)
                    Toast.makeText(
                        this@ViewerActivity,
                        if (zoom > 1f) "已放大 ${zoom}x（拖动画面查看细节）" else "已恢复原始大小",
                        Toast.LENGTH_SHORT,
                    ).show()
                    return true
                }

                override fun onScroll(e1: MotionEvent?, e2: MotionEvent, distanceX: Float, distanceY: Float): Boolean {
                    if (zoom <= 1.001f || scale.isInProgress) return false
                    panX -= distanceX
                    panY -= distanceY
                    applyZoom(false)
                    return true
                }
            },
        )
        renderer.setOnTouchListener { _, e ->
            scale.onTouchEvent(e)
            gestures.onTouchEvent(e)
            true
        }
    }

    private fun applyZoom(force: Boolean) {
        val parent = renderer.parent as? View ?: return
        val pw = parent.width
        val ph = parent.height
        if (pw <= 0 || ph <= 0) return
        val now = SystemClock.uptimeMillis()
        if (!force && now - lastZoomApplyAt < 60) return
        lastZoomApplyAt = now
        val z = zoom.coerceIn(1f, 5f)
        zoom = z
        val w = (pw * z).toInt().coerceAtLeast(pw)
        val h = (ph * z).toInt().coerceAtLeast(ph)
        val maxX = ((w - pw) / 2f).coerceAtLeast(0f)
        val maxY = ((h - ph) / 2f).coerceAtLeast(0f)
        panX = panX.coerceIn(-maxX, maxX)
        panY = panY.coerceIn(-maxY, maxY)
        val lp = renderer.layoutParams as? FrameLayout.LayoutParams ?: FrameLayout.LayoutParams(w, h)
        lp.width = w
        lp.height = h
        lp.gravity = Gravity.TOP or Gravity.START
        lp.leftMargin = ((pw - w) / 2f + panX).toInt()
        lp.topMargin = ((ph - h) / 2f + panY).toInt()
        renderer.layoutParams = lp
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemBars()
    }

    override fun onResume() {
        super.onResume()
        hideSystemBars()
        // 回到前台：Surface 可能刚重建，补挂一次渲染器
        if (track != null && renderedFrames == 0) reattachSink()
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        // 旋转后父容器尺寸变了：重置缩放，按新尺寸重新应用
        zoom = 1f
        panX = 0f
        panY = 0f
        renderer.post { applyZoom(true) }
        hideSystemBars()
    }

    private fun hideSystemBars() {
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    override fun onDestroy() {
        ui.removeCallbacksAndMessages(null)
        // 顺序很重要：先摘掉渲染器（主线程），再停引擎、最后释放渲染器
        detachSink()
        ViewerEngine.listener = null
        ViewerEngine.stop()
        runCatching { renderer.release() }
        pwdDialog?.dismiss()
        pwdDialog = null
        super.onDestroy()
    }

    /** 挂载远端视频轨（渲染器 + 帧计数） */
    private fun attachSink(t: VideoTrack) {
        if (track !== t) {
            detachSink()
            track = t
        }
        // removeSink 后再 addSink 是幂等的，可强制渲染器重建内部管线
        runCatching { t.removeSink(renderer) }
        runCatching { t.addSink(renderer) }
        runCatching { t.removeSink(frameCounter) }
        runCatching { t.addSink(frameCounter) }
        renderer.visibility = View.VISIBLE
        watchdogReattaches = 0
        lastSeenFrames = -1
        stalledSince = 0L
        noFrameSince = 0L
        ui.removeCallbacks(frameWatchdog)
        ui.postDelayed(frameWatchdog, 5000)
    }

    private fun detachSink() {
        val t = track
        if (t != null) {
            runCatching { t.removeSink(renderer) }
            runCatching { t.removeSink(frameCounter) }
        }
        renderedFrames = 0
    }

    /** Surface 重建/长时间无帧时重新挂载，触发渲染管线重新初始化 */
    private fun reattachSink() {
        val t = track ?: return
        renderedFrames = 0
        runCatching { t.removeSink(renderer) }
        runCatching { t.addSink(renderer) }
        runCatching { t.removeSink(frameCounter) }
        runCatching { t.addSink(frameCounter) }
    }

    /** 切到网页内核：先释放原生会话（避免同一设备在房间里重复占位），再打开 WebView 观看页 */
    private fun openWebKernel() {
        val host = joinHost
        if (host.isEmpty()) {
            Toast.makeText(this, "还没有房间参数，无法用网页内核打开", Toast.LENGTH_SHORT).show()
            return
        }
        ending = true
        ViewerEngine.listener = null
        ViewerEngine.stop()
        finish()
        startActivity(
            Intent(this, WebViewerActivity::class.java)
                .putExtra(EXTRA_HOST, host)
                .putExtra(EXTRA_CODE, joinCode)
                .putExtra(EXTRA_TOKEN, joinToken),
        )
    }

    // ---------- ViewerEngine.Listener ----------

    override fun onSignaling(status: String) {
        if (status == "open") tvStats.text = ""
    }

    override fun onState(state: String, detail: String) {
        when (state) {
            "playing" -> {
                if (track != null) {
                    // 真正画出第一帧后（frameCounter 回调里）再隐藏提示
                    if (renderedFrames > 0) tvStatus.visibility = View.GONE
                } else {
                    tvStatus.text = "等待发送端画面…"
                    tvStatus.visibility = View.VISIBLE
                }
            }

            "joined" -> {
                if (detail.isNotEmpty()) tvStatus.text = detail
                tvStatus.visibility = View.VISIBLE
            }

            "joining", "pending", "reconnecting", "sender_left", "join_timeout" -> {
                if (detail.isNotEmpty()) tvStatus.text = detail
                tvStatus.visibility = View.VISIBLE
            }

            else -> Unit
        }
    }

    override fun onVideoTrack(track: VideoTrack?) {
        if (track == null) {
            if (this.track == null) return
            detachSink()
            this.track = null
            // 不隐藏 SurfaceView：隐藏会销毁 Surface，重新显示时必然先黑/白
            tvStatus.text = "等待发送端画面…"
            tvStatus.visibility = View.VISIBLE
            return
        }
        if (this.track === track) return
        attachSink(track)
        appendLog("已挂载远端视频轨")
        // 状态提示保持可见，直到真的画出第一帧（避免"纯黑屏"看不出是无帧还是没渲染）
        tvStatus.text = "正在接收画面…"
        tvStatus.visibility = View.VISIBLE
    }

    override fun onStats(kbps: Int, fps: Int, rttMs: Int, width: Int, height: Int, codec: String) {
        val parts = mutableListOf<String>()
        if (codec.isNotEmpty()) parts += codec
        if (width > 0 && height > 0) parts += "${width}×${height}"
        if (kbps > 0) parts += String.format(Locale.US, "%.1f Mbps", kbps / 1000.0)
        parts += "$fps fps"
        if (rttMs > 0) parts += "RTT ${rttMs}ms"
        tvStats.text = parts.joinToString(" · ")
    }

    override fun onNeedPassword() {
        if (pwdDialog?.isShowing == true) return
        val input = EditText(this).apply {
            hint = "请输入房间密码"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        pwdDialog = AlertDialog.Builder(this)
            .setTitle("该房间需要密码")
            .setView(input)
            .setPositiveButton("加入") { _, _ ->
                ViewerEngine.submitPassword(input.text.toString())
            }
            .setNegativeButton("取消") { _, _ -> finish() }
            .setOnCancelListener { finish() }
            .show()
    }

    override fun onDanmaku(fromName: String, text: String) {
        danmakuLines.addLast("$fromName：$text")
        while (danmakuLines.size > 6) danmakuLines.removeFirst()
        renderDanmakuState()
    }

    override fun onDanmakuEnabled(enabled: Boolean) {
        danmakuEnabled = enabled
        if (!enabled) {
            danmakuLines.clear()
            etDanmaku.setText("")
        }
        renderDanmakuState()
    }

    /** 保存当前观看画面（SurfaceView 内容用 PixelCopy 抓取） */
    private fun captureViewerShot() {
        val w = renderer.width
        val h = renderer.height
        if (w <= 0 || h <= 0) {
            Toast.makeText(this, "还没有画面", Toast.LENGTH_SHORT).show()
            return
        }
        runCatching {
            val bmp = android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888)
            android.view.PixelCopy.request(
                renderer,
                bmp,
                { result ->
                    if (result == android.view.PixelCopy.SUCCESS) {
                        val ok = Screenshots.saveBitmap(this, bmp, "LinkCast-view")
                        Toast.makeText(
                            this,
                            if (ok) "截图已保存（相册 Pictures/LinkCast）" else "截图保存失败",
                            Toast.LENGTH_SHORT,
                        ).show()
                    } else {
                        Toast.makeText(this, "截图失败（画面受保护或不可读）", Toast.LENGTH_SHORT).show()
                    }
                    bmp.recycle()
                },
                ui,
            )
        }.onFailure {
            Toast.makeText(this, "截图失败：${it.message}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun hideKeyboard() {
        runCatching {
            val imm = getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager
            imm.hideSoftInputFromWindow(etDanmaku.windowToken, 0)
        }
    }

    private fun renderDanmakuState() {
        val visible = danmakuEnabled && danmakuShow && danmakuLines.isNotEmpty()
        tvDanmaku.visibility = if (visible) View.VISIBLE else View.GONE
        tvDanmaku.text = danmakuLines.joinToString("\n")
        btnViewerDanmaku.isEnabled = danmakuEnabled
        btnViewerDanmaku.text = when {
            !danmakuEnabled -> "房主已关弹幕"
            danmakuShow -> "弹幕开"
            else -> "弹幕关"
        }
        etDanmaku.isEnabled = danmakuEnabled
        btnSendDanmaku.isEnabled = danmakuEnabled
        etDanmaku.hint = if (danmakuEnabled) "发条弹幕…" else "弹幕已关闭"
    }

    override fun onEnded(reason: String) {
        if (ending) return
        ending = true
        Toast.makeText(this, reason, Toast.LENGTH_SHORT).show()
        finish()
    }

    override fun onLog(line: String) = appendLog(line)

    private fun appendLog(line: String) {
        Log.d("LinkCastViewer", line)
        logLines.addLast(line)
        while (logLines.size > 6) logLines.removeFirst()
        tvViewerLog.text = logLines.joinToString("\n")
    }

    companion object {
        const val EXTRA_HOST = "host"
        const val EXTRA_CODE = "code"
        const val EXTRA_TOKEN = "token"
        const val EXTRA_DEVICE_NAME = "deviceName"
    }
}
