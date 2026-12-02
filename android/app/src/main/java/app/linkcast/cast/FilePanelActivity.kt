package app.linkcast.cast

import android.app.DownloadManager
import android.content.Intent
import android.content.res.ColorStateList
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity

/**
 * 手机作为发送端时的文件面板：
 *  - 选择文件发给指定观看端；
 *  - 管理观看端「上传文件」权限（允许/拒绝/收回）；
 *  - 查看发送状态、收到的文件，并把收到的文件转发给别人。
 */
class FilePanelActivity : AppCompatActivity() {

    private lateinit var scroll: ScrollView
    private lateinit var selectedFileText: TextView
    private lateinit var recipientsBox: LinearLayout
    private lateinit var permissionBox: LinearLayout
    private lateinit var statusBox: LinearLayout
    private lateinit var receivedBox: LinearLayout
    private lateinit var sendButton: Button

    private var pendingUri: Uri? = null
    private var forwardingFile: CastEngine.ReceivedFileInfo? = null
    private val checkedIds = linkedSetOf<String>()
    private var recipientSignature = ""

    private val main = Handler(Looper.getMainLooper())
    private val refreshTick = object : Runnable {
        override fun run() {
            refreshDynamic()
            main.postDelayed(this, 1200)
        }
    }

    private val pickFile = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            pendingUri = uri
            forwardingFile = null
            renderSelectedFile()
            try {
                contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (_: Exception) {
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!CastEngine.isRunning()) {
            Toast.makeText(this, "请先开始投屏", Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        setContentView(R.layout.activity_file_panel)
        window.statusBarColor = getColor(R.color.lc_primary)
        androidx.core.view.WindowInsetsControllerCompat(window, window.decorView).isAppearanceLightStatusBars = false

        scroll = findViewById(R.id.contentScroll)
        selectedFileText = findViewById(R.id.tvSelectedFile)
        recipientsBox = findViewById(R.id.recipientsBox)
        permissionBox = findViewById(R.id.permissionBox)
        statusBox = findViewById(R.id.statusBox)
        receivedBox = findViewById(R.id.receivedBox)
        sendButton = findViewById(R.id.btnSend)

        findViewById<Button>(R.id.btnBack).setOnClickListener { finish() }
        findViewById<View>(R.id.filePickBox).setOnClickListener { pickFile.launch(arrayOf("*/*")) }
        sendButton.setOnClickListener { sendSelectedFile() }
        findViewById<Button>(R.id.btnOpenDownloads).setOnClickListener {
            runCatching { startActivity(Intent(DownloadManager.ACTION_VIEW_DOWNLOADS)) }
                .onFailure { Toast.makeText(this, "无法打开下载目录", Toast.LENGTH_SHORT).show() }
        }

        renderRecipients()
        renderSelectedFile()
        refreshDynamic()
    }

    override fun onResume() {
        super.onResume()
        main.removeCallbacks(refreshTick)
        main.post(refreshTick)
    }

    override fun onPause() {
        main.removeCallbacks(refreshTick)
        super.onPause()
    }

    private fun sendSelectedFile() {
        if (checkedIds.isEmpty()) {
            Toast.makeText(this, "请选择至少一个观看端", Toast.LENGTH_SHORT).show()
            return
        }
        val forward = forwardingFile
        if (forward != null) {
            val err = CastEngine.sendReceivedFileToViewers(forward, checkedIds.toList())
            Toast.makeText(this, err ?: "已开始转发", Toast.LENGTH_SHORT).show()
            if (err == null) {
                forwardingFile = null
                pendingUri = null
                renderSelectedFile()
            }
            refreshDynamic()
            return
        }
        val uri = pendingUri ?: return
        val err = CastEngine.sendFileToViewers(uri, checkedIds.toList())
        Toast.makeText(this, err ?: "已开始发送", Toast.LENGTH_SHORT).show()
        if (err == null) {
            pendingUri = null
            renderSelectedFile()
        }
        refreshDynamic()
    }

    private fun renderSelectedFile() {
        val forward = forwardingFile
        if (forward != null) {
            selectedFileText.text = "转发：${forward.name}"
            sendButton.text = "转发给选中的观看端"
            sendButton.isEnabled = checkedIds.isNotEmpty()
            return
        }
        sendButton.text = "发送给选中的观看端"
        val uri = pendingUri
        if (uri == null) {
            selectedFileText.text = "未选择文件"
        } else {
            val (name, size) = describe(uri)
            selectedFileText.text = "$name · ${formatBytes(size)}"
        }
        sendButton.isEnabled = pendingUri != null && checkedIds.isNotEmpty()
    }

    private fun describe(uri: Uri): Pair<String, Long> {
        var name = uri.lastPathSegment?.substringAfterLast('/') ?: "文件"
        var size = -1L
        runCatching {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    c.getString(0)?.takeIf { it.isNotBlank() }?.let { name = it }
                    if (!c.isNull(1)) size = c.getLong(1)
                }
            }
        }
        return name to size
    }

    private fun renderRecipients() {
        val viewers = CastEngine.viewerList()
        val signature = viewers.joinToString("|") { it.optString("deviceId") }
        if (signature == recipientSignature) return
        recipientSignature = signature
        val known = viewers.map { it.optString("deviceId") }.toSet()
        checkedIds.retainAll(known)
        if (checkedIds.isEmpty()) checkedIds.addAll(known)
        recipientsBox.removeAllViews()
        if (viewers.isEmpty()) {
            recipientsBox.addView(caption("还没有观看端加入"))
        } else {
            for (p in viewers) {
                val id = p.optString("deviceId")
                val box = CheckBox(this).apply {
                    text = p.optString("deviceName", id)
                    textSize = 13f
                    setTextColor(getColor(R.color.lc_text))
                    buttonTintList = ColorStateList.valueOf(getColor(R.color.lc_primary))
                    isChecked = checkedIds.contains(id)
                    setPadding(0, dp(2), 0, dp(2))
                    setOnCheckedChangeListener { _, checked ->
                        if (checked) checkedIds.add(id) else checkedIds.remove(id)
                        sendButton.isEnabled = checkedIds.isNotEmpty() && (pendingUri != null || forwardingFile != null)
                    }
                }
                recipientsBox.addView(box)
            }
        }
        sendButton.isEnabled = checkedIds.isNotEmpty() && (pendingUri != null || forwardingFile != null)
    }

    /** 选中「观看端上传的文件」并准备转发给其他人 */
    private fun forwardReceived(file: CastEngine.ReceivedFileInfo) {
        forwardingFile = file
        pendingUri = null
        val ids = CastEngine.viewerList().map { it.optString("deviceId") }
        val others = ids.filter { it != file.fromId }
        checkedIds.clear()
        checkedIds.addAll(if (others.isNotEmpty()) others else ids)
        recipientSignature = ""
        renderRecipients()
        renderSelectedFile()
        scroll.smoothScrollTo(0, 0)
        Toast.makeText(this, "已选择转发文件，勾选接收人后点下方发送", Toast.LENGTH_LONG).show()
    }

    private fun refreshDynamic() {
        renderRecipients()

        // 上传权限
        permissionBox.removeAllViews()
        val viewers = CastEngine.viewerList()
        if (viewers.isEmpty()) {
            permissionBox.addView(caption("还没有观看端加入"))
        } else {
            for (p in viewers) {
                val id = p.optString("deviceId")
                val name = p.optString("deviceName", id)
                val state = CastEngine.fileUploadState(id)
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, dp(5), 0, dp(5))
                }
                row.addView(
                    TextView(this).apply {
                        text = name
                        textSize = 13f
                        setTextColor(getColor(R.color.lc_text))
                        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    },
                )
                when (state) {
                    "granted" -> {
                        row.addView(tag("已允许", "success"))
                        row.addView(chip("收回", false) { CastEngine.respondFileUpload(id, false) })
                    }
                    "pending" -> {
                        row.addView(tag("请求上传", "warning"))
                        row.addView(chip("允许", true) { CastEngine.respondFileUpload(id, true) })
                        row.addView(chip("拒绝", false) { CastEngine.respondFileUpload(id, false) })
                    }
                    else -> {
                        row.addView(tag("未授权", "soft"))
                        row.addView(chip("允许上传", true) { CastEngine.respondFileUpload(id, true) })
                    }
                }
                permissionBox.addView(row)
            }
        }

        // 发送状态
        statusBox.removeAllViews()
        val statuses = CastEngine.fileStatusList()
        if (statuses.isEmpty()) {
            statusBox.addView(caption("暂无发送任务"))
        } else {
            for (s in statuses.takeLast(12).reversed()) {
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setBackgroundResource(R.drawable.bg_row_soft)
                    setPadding(dp(10), dp(8), dp(10), dp(8))
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ).apply { bottomMargin = dp(6) }
                }
                row.addView(
                    TextView(this).apply {
                        text = "${s.fileName} → ${s.targetName}\n${stateLabel(s.state, s.progress)}${s.error?.let { "（$it）" } ?: ""}"
                        textSize = 12f
                        setTextColor(getColor(R.color.lc_text2))
                        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    },
                )
                if (s.state == "waiting" || s.state == "sent" || s.state == "received") {
                    row.addView(
                        chip(if (s.state == "waiting") "提醒" else "提醒下载", false) {
                            val ok = CastEngine.remindOutgoingFile(s.targetId, s.fileId)
                            Toast.makeText(
                                this,
                                if (ok) "已提醒 ${s.targetName}" else "提醒失败：连接已断开",
                                Toast.LENGTH_SHORT,
                            ).show()
                        },
                    )
                }
                if (s.state == "waiting" || s.state == "sending") {
                    row.addView(
                        chip("取消", false) {
                            CastEngine.cancelOutgoingFile(s.targetId, s.fileId)
                            Toast.makeText(this, "已取消发送给 ${s.targetName}", Toast.LENGTH_SHORT).show()
                            refreshDynamic()
                        },
                    )
                }
                statusBox.addView(row)
            }
        }

        // 收到的文件
        receivedBox.removeAllViews()
        val received = CastEngine.receivedFileList()
        if (received.isEmpty()) {
            receivedBox.addView(caption("还没有收到文件"))
        } else {
            for (f in received.take(8)) {
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setBackgroundResource(R.drawable.bg_row_soft)
                    setPadding(dp(10), dp(8), dp(10), dp(8))
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ).apply { bottomMargin = dp(6) }
                }
                row.addView(
                    TextView(this).apply {
                        text = "FILE"
                        textSize = 8f
                        setTextColor(getColor(R.color.lc_white))
                        setTypeface(typeface, android.graphics.Typeface.BOLD)
                        gravity = Gravity.CENTER
                        setBackgroundResource(R.drawable.bg_file_badge)
                        layoutParams = LinearLayout.LayoutParams(dp(36), dp(36)).apply { marginEnd = dp(10) }
                    },
                )
                row.addView(
                    LinearLayout(this).apply {
                        orientation = LinearLayout.VERTICAL
                        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                        addView(
                            TextView(this@FilePanelActivity).apply {
                                text = f.name
                                textSize = 13f
                                setTextColor(getColor(R.color.lc_text))
                                maxLines = 1
                                ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
                            },
                        )
                        addView(
                            TextView(this@FilePanelActivity).apply {
                                text = f.location
                                textSize = 11f
                                setTextColor(getColor(R.color.lc_text2))
                                maxLines = 1
                                ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
                            },
                        )
                    },
                )
                if (f.uri != null) {
                    row.addView(chip("转发", true) { forwardReceived(f) })
                }
                receivedBox.addView(row)
            }
        }
    }

    private fun stateLabel(state: String, pct: Int): String = when (state) {
        "waiting" -> "等待对方接受"
        "sending" -> "发送中 $pct%"
        "sent" -> "已发送 · 待下载"
        "received" -> "已接收 · 待下载"
        "downloaded" -> "已下载"
        "rejected" -> "已拒绝"
        "timeout" -> "未接受"
        "cancelled" -> "已取消"
        else -> "失败"
    }

    private fun tag(text: String, kind: String): TextView =
        TextView(this).apply {
            this.text = text
            textSize = 11f
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(3), dp(8), dp(3))
            when (kind) {
                "success" -> {
                    setBackgroundResource(R.drawable.bg_tag_success)
                    setTextColor(getColor(R.color.lc_success))
                }
                "warning" -> {
                    setBackgroundResource(R.drawable.bg_tag_warning)
                    setTextColor(getColor(R.color.lc_warning))
                }
                "danger" -> {
                    setBackgroundResource(R.drawable.bg_tag_danger)
                    setTextColor(getColor(R.color.lc_danger))
                }
                else -> {
                    setBackgroundResource(R.drawable.bg_tag_soft)
                    setTextColor(getColor(R.color.lc_text2))
                }
            }
        }

    private fun chip(text: String, primary: Boolean, onClick: () -> Unit): TextView =
        TextView(this).apply {
            this.text = text
            textSize = 11f
            gravity = Gravity.CENTER
            setPadding(dp(10), dp(6), dp(10), dp(6))
            setBackgroundResource(if (primary) R.drawable.bg_btn_primary else R.drawable.bg_btn_ghost)
            setTextColor(getColor(if (primary) R.color.lc_white else R.color.lc_text2))
            isClickable = true
            isFocusable = true
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { marginStart = dp(6) }
            setOnClickListener { onClick() }
        }

    private fun caption(text: String): TextView =
        TextView(this).apply {
            this.text = text
            textSize = 12f
            setTextColor(getColor(R.color.lc_text2))
            setPadding(0, dp(4), 0, dp(4))
        }

    private fun formatBytes(n: Long): String {
        if (n <= 0) return "未知大小"
        val kb = n / 1024.0
        return when {
            kb < 1024 -> String.format("%.1f KB", kb)
            kb < 1024 * 1024 -> String.format("%.1f MB", kb / 1024)
            else -> String.format("%.2f GB", kb / 1024 / 1024)
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
}
