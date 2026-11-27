package app.linkcast.cast

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.widget.Button
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.MultiFormatWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 发送端主界面（§8.1 / FR-DC 三步连接）：
 * 填电脑地址 → 创建投屏（屏幕采集授权）→ 展示房间码/二维码 → 观看端扫码上屏。
 */
class MainActivity : AppCompatActivity(), CastEngine.Listener {

    private lateinit var etHost: TextView
    private lateinit var btnCreate: Button
    private lateinit var btnStop: Button
    private lateinit var tvSignal: TextView
    private lateinit var tvViewers: TextView
    private lateinit var tvBitrate: TextView
    private lateinit var tvFps: TextView
    private lateinit var tvRtt: TextView
    private lateinit var tvCodec: TextView
    private lateinit var roomCard: android.view.View
    private lateinit var tvRoomCode: TextView
    private lateinit var ivQr: ImageView
    private lateinit var tvLink: TextView
    private lateinit var tvLog: TextView

    private val prefs by lazy { getSharedPreferences("linkcast", MODE_PRIVATE) }
    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.getDefault())

    private val projectionLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val data = result.data
            if (result.resultCode == RESULT_OK && data != null) {
                startShareService(result.resultCode, data)
            } else {
                appendLog("已取消屏幕采集授权")
            }
        }

    private val notifLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) {
            launchProjection()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        etHost = findViewById(R.id.etHost)
        btnCreate = findViewById(R.id.btnCreate)
        btnStop = findViewById(R.id.btnStop)
        tvSignal = findViewById(R.id.tvSignalStatus)
        tvViewers = findViewById(R.id.tvViewers)
        tvBitrate = findViewById(R.id.tvBitrate)
        tvFps = findViewById(R.id.tvFps)
        tvRtt = findViewById(R.id.tvRtt)
        tvCodec = findViewById(R.id.tvCodec)
        roomCard = findViewById(R.id.roomCard)
        tvRoomCode = findViewById(R.id.tvRoomCode)
        ivQr = findViewById(R.id.ivQr)
        tvLink = findViewById(R.id.tvLink)
        tvLog = findViewById(R.id.tvLog)

        etHost.setText(prefs.getString("host", ""))
        btnCreate.setOnClickListener { onCreateClicked() }
        btnStop.setOnClickListener { onStopClicked() }

        findViewById<Button>(R.id.btnCopyCode).setOnClickListener {
            copy("房间码", tvRoomCode.text.toString())
        }
        findViewById<Button>(R.id.btnCopyLink).setOnClickListener {
            copy("接收链接", tvLink.text.toString())
        }

        CastEngine.bindContext(this)
        if (CastEngine.isRunning()) {
            btnCreate.isEnabled = false
            btnStop.isEnabled = true
        }
    }

    override fun onStart() {
        super.onStart()
        CastEngine.listener = this
    }

    override fun onStop() {
        if (CastEngine.listener === this) CastEngine.listener = null
        super.onStop()
    }

    private fun hostInput(): String =
        etHost.text.toString().trim()
            .removePrefix("http://").removePrefix("https://")
            .trimEnd('/')

    private fun onCreateClicked() {
        val host = hostInput()
        if (host.isEmpty()) {
            Toast.makeText(this, "请先填写电脑局域网地址", Toast.LENGTH_SHORT).show()
            return
        }
        prefs.edit().putString("host", host).apply()
        if (CastEngine.isRunning()) {
            Toast.makeText(this, "已在投屏中", Toast.LENGTH_SHORT).show()
            return
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            launchProjection()
        }
    }

    private fun launchProjection() {
        val pm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        appendLog("请求屏幕采集授权…")
        projectionLauncher.launch(pm.createScreenCaptureIntent())
    }

    private fun startShareService(code: Int, data: Intent) {
        val intent = Intent(this, ScreenShareService::class.java)
            .putExtra("resultCode", code)
            .putExtra("data", data)
            .putExtra("host", hostInput())
            .putExtra("deviceName", deviceName())
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(intent) else startService(intent)
        btnCreate.isEnabled = false
        btnStop.isEnabled = true
        appendLog("投屏服务已启动")
    }

    private fun onStopClicked() {
        CastEngine.stopByUser()
        stopService(Intent(this, ScreenShareService::class.java))
        resetRoomUi()
        btnCreate.isEnabled = true
        btnStop.isEnabled = false
        appendLog("已停止投屏")
    }

    private fun deviceName(): String = "${Build.MANUFACTURER} ${Build.MODEL} 手机"

    private fun copy(label: String, text: String) {
        if (text.isBlank()) return
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
        cm.setPrimaryClip(android.content.ClipData.newPlainText(label, text))
        Toast.makeText(this, "${label}已复制", Toast.LENGTH_SHORT).show()
    }

    private fun resetRoomUi() {
        roomCard.visibility = android.view.View.GONE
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
    }

    // ---------- CastEngine.Listener（主线程回调） ----------

    override fun onSignalStatus(status: String) {
        val label = when (status) {
            "open" -> "信令：已连接"
            "connecting" -> "信令：连接中…"
            "reconnecting" -> "信令：重连中…"
            else -> "信令：已断开"
        }
        tvSignal.text = label
    }

    override fun onRoomReady(roomCode: String, link: String) {
        tvRoomCode.text = roomCode
        tvLink.text = link
        roomCard.visibility = android.view.View.VISIBLE
        renderQr(link)
        appendLog("房间就绪，等待观看端扫码…")
    }

    override fun onRoomClosed(reason: String) {
        resetRoomUi()
        btnCreate.isEnabled = true
        btnStop.isEnabled = false
        appendLog("房间已结束：$reason")
    }

    override fun onViewersChanged(count: Int) {
        tvViewers.text = "观看端 $count"
    }

    override fun onStats(bitrateKbps: Int, fps: Int, rttMs: Int, codec: String) {
        tvBitrate.text = "码率 $bitrateKbps kbps"
        tvFps.text = "帧率 $fps fps"
        tvRtt.text = "RTT $rttMs ms"
        tvCodec.text = if (codec.isNotEmpty()) codec.uppercase() else ""
    }

    override fun onCtrlRequest(fromId: String, fromName: String) {
        AlertDialog.Builder(this)
            .setTitle("观看端请求控制")
            .setMessage("「$fromName」请求控制本机。v0.1 仅记录控制事件，系统级注入将在无障碍服务接入后开放。")
            .setPositiveButton("允许并记录") { _, _ -> CastEngine.respondControl(fromId, true) }
            .setNegativeButton("拒绝") { _, _ -> CastEngine.respondControl(fromId, false) }
            .setCancelable(true)
            .show()
    }

    override fun onLog(line: String) {
        appendLog(line)
    }
}
