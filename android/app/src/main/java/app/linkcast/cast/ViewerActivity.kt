package app.linkcast.cast

import android.os.Bundle
import android.text.InputType
import android.util.Log
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import org.webrtc.EglBase
import org.webrtc.RendererCommon
import org.webrtc.SurfaceViewRenderer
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

    private var eglBase: EglBase? = null
    private var track: VideoTrack? = null
    private var muted = false
    private var ending = false
    private var pwdDialog: AlertDialog? = null
    private var roomLabel = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_viewer)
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
        btnSendDanmaku.setOnClickListener {
            val text = etDanmaku.text.toString().trim()
            if (text.isNotEmpty() && danmakuEnabled) {
                ViewerEngine.sendDanmaku(text)
                etDanmaku.setText("")
            }
        }
        renderDanmakuState()

        eglBase = EglBase.create()
        renderer.init(eglBase!!.eglBaseContext, null)
        renderer.setEnableHardwareScaler(true)
        renderer.setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FIT)
        renderer.setMirror(false)

        findViewById<Button>(R.id.btnViewerClose).setOnClickListener { finish() }
        findViewById<Button>(R.id.btnViewerExit).setOnClickListener { finish() }
        btnMute.setOnClickListener {
            muted = !muted
            ViewerEngine.muteAudio(muted)
            btnMute.text = if (muted) "🔇 已静音" else "🔊 声音"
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
            eglBase!!.eglBaseContext,
        )
        hideSystemBars()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemBars()
    }

    private fun hideSystemBars() {
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    override fun onStop() {
        super.onStop()
        // 观看端独占设备身份与信令连接：退到后台即结束，避免与发送端互相顶号
        if (!isChangingConfigurations) finish()
    }

    override fun onDestroy() {
        ViewerEngine.listener = null
        ViewerEngine.stop()
        track?.removeSink(renderer)
        track = null
        renderer.release()
        runCatching { eglBase?.release() }
        eglBase = null
        pwdDialog?.dismiss()
        pwdDialog = null
        super.onDestroy()
    }

    // ---------- ViewerEngine.Listener ----------

    override fun onSignaling(status: String) {
        if (status == "open") tvStats.text = ""
    }

    override fun onState(state: String, detail: String) {
        when (state) {
            "playing" -> {
                if (track != null) {
                    tvStatus.visibility = View.GONE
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
        if (this.track === track) return
        this.track?.removeSink(renderer)
        this.track = track
        if (track != null) {
            track.addSink(renderer)
            renderer.visibility = View.VISIBLE
            tvStatus.visibility = View.GONE
        } else {
            renderer.visibility = View.INVISIBLE
            tvStatus.text = "等待发送端画面…"
            tvStatus.visibility = View.VISIBLE
        }
    }

    override fun onStats(kbps: Int, fps: Int, rttMs: Int, width: Int, height: Int) {
        val parts = mutableListOf<String>()
        if (width > 0 && height > 0) parts += "${width}×${height}"
        if (kbps > 0) parts += String.format(Locale.US, "%.1f Mbps", kbps / 1000.0)
        if (fps > 0) parts += "$fps fps"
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

    override fun onLog(line: String) {
        Log.d("LinkCastViewer", line)
        logLines.addLast(line)
        while (logLines.size > 4) logLines.removeFirst()
        tvViewerLog.text = logLines.joinToString("\n")
    }

    companion object {
        const val EXTRA_HOST = "host"
        const val EXTRA_CODE = "code"
        const val EXTRA_TOKEN = "token"
        const val EXTRA_DEVICE_NAME = "deviceName"
    }
}
