package app.linkcast.cast

import android.app.DownloadManager
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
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
import org.json.JSONObject

/**
 * 手机作为发送端时的文件面板：
 *  - 选择文件发给指定观看端；
 *  - 管理观看端「上传文件」权限（允许/拒绝/收回）；
 *  - 查看发送状态和已接收文件，打开系统下载目录。
 */
class FilePanelActivity : AppCompatActivity() {

    private lateinit var root: LinearLayout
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
        title = "文件传输"
        scroll = ScrollView(this)
        root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(24))
        }
        scroll.addView(root)
        setContentView(scroll)

        root.addView(
            Button(this).apply {
                text = "← 返回"
                isAllCaps = false
                setOnClickListener { finish() }
            },
        )
        root.addView(titleText("文件传输", 20f, true))
        root.addView(
            TextView(this).apply {
                text = "手机作为发送端时，可以给观看端发文件；观看端要给你传文件，需要在这里允许。"
                textSize = 12f
                setPadding(0, dp(2), 0, dp(10))
            },
        )

        // 发送文件
        root.addView(section("发送文件给观看端"))
        val pick = Button(this).apply {
            text = "选择文件"
            isAllCaps = false
            setOnClickListener { pickFile.launch(arrayOf("*/*")) }
        }
        root.addView(pick)
        selectedFileText = TextView(this).apply {
            text = "未选择文件"
            textSize = 13f
            setPadding(0, dp(6), 0, dp(6))
        }
        root.addView(selectedFileText)
        root.addView(label("发送给（可多选）"))
        recipientsBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(recipientsBox)
        sendButton = Button(this).apply {
            text = "发送给选中的观看端"
            isAllCaps = false
            isEnabled = false
            setOnClickListener { sendSelectedFile() }
        }
        root.addView(sendButton)

        // 上传权限
        root.addView(section("观看端上传权限"))
        root.addView(
            TextView(this).apply {
                text = "观看端发来文件前需要房主允许；也可以在请求弹窗里直接处理。"
                textSize = 12f
                setPadding(0, 0, 0, dp(6))
            },
        )
        permissionBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(permissionBox)

        // 发送状态
        root.addView(section("发送状态"))
        statusBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(statusBox)

        // 收到的文件
        root.addView(section("收到的文件"))
        receivedBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(receivedBox)
        root.addView(
            Button(this).apply {
                text = "打开系统下载目录"
                isAllCaps = false
                setOnClickListener {
                    runCatching { startActivity(Intent(DownloadManager.ACTION_VIEW_DOWNLOADS)) }
                        .onFailure { Toast.makeText(this@FilePanelActivity, "无法打开下载目录", Toast.LENGTH_SHORT).show() }
                }
            },
        )

        renderRecipients()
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

    private fun sendSelectedFile(): Unit {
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

    private fun renderSelectedFile(): Unit {
        val forward = forwardingFile
        if (forward != null) {
            selectedFileText.text = "转发：${forward.name}（来自 ${forward.location}）"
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

    /** 选中「观看端上传的文件」并准备转发给其他人 */
    private fun forwardReceived(file: CastEngine.ReceivedFileInfo): Unit {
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

    private fun renderRecipients(): Unit {
        val viewers = CastEngine.viewerList()
        val signature = viewers.joinToString("|") { it.optString("deviceId") }
        if (signature == recipientSignature) return
        recipientSignature = signature
        val known = viewers.map { it.optString("deviceId") }.toSet()
        checkedIds.retainAll(known)
        if (checkedIds.isEmpty()) checkedIds.addAll(known)
        recipientsBox.removeAllViews()
        if (viewers.isEmpty()) {
            recipientsBox.addView(label("还没有观看端加入"))
            return
        }
        for (p in viewers) {
            val id = p.optString("deviceId")
            val box = CheckBox(this).apply {
                text = p.optString("deviceName", id)
                textSize = 13f
                isChecked = checkedIds.contains(id)
                setOnCheckedChangeListener { _, checked ->
                    if (checked) checkedIds.add(id) else checkedIds.remove(id)
                    sendButton.isEnabled = pendingUri != null && checkedIds.isNotEmpty()
                }
            }
            recipientsBox.addView(box)
        }
        sendButton.isEnabled = pendingUri != null && checkedIds.isNotEmpty()
    }

    private fun refreshDynamic(): Unit {
        renderRecipients()
        // 上传权限
        permissionBox.removeAllViews()
        val viewers = CastEngine.viewerList()
        if (viewers.isEmpty()) {
            permissionBox.addView(label("还没有观看端加入"))
        } else {
            for (p in viewers) {
                val id = p.optString("deviceId")
                val name = p.optString("deviceName", id)
                val state = CastEngine.fileUploadState(id)
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = android.view.Gravity.CENTER_VERTICAL
                    setPadding(0, dp(3), 0, dp(3))
                }
                row.addView(
                    TextView(this).apply {
                        text = name
                        textSize = 13f
                        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    },
                )
                row.addView(
                    TextView(this).apply {
                        text = when (state) {
                            "granted" -> "已允许"
                            "pending" -> "请求上传"
                            else -> "未授权"
                        }
                        textSize = 11f
                        setPadding(dp(6), 0, dp(6), 0)
                    },
                )
                if (state == "granted") {
                    row.addView(smallButton("收回") { CastEngine.respondFileUpload(id, false) })
                } else {
                    row.addView(smallButton("允许") { CastEngine.respondFileUpload(id, true) })
                    if (state == "pending") row.addView(smallButton("拒绝") { CastEngine.respondFileUpload(id, false) })
                }
                permissionBox.addView(row)
            }
        }

        // 发送状态
        statusBox.removeAllViews()
        val statuses = CastEngine.fileStatusList()
        if (statuses.isEmpty()) {
            statusBox.addView(label("暂无发送任务"))
        } else {
            for (s in statuses.takeLast(12).reversed()) {
                statusBox.addView(
                    TextView(this).apply {
                        text = "${s.fileName} → ${s.targetName}：${stateLabel(s.state, s.progress)}${s.error?.let { "（$it）" } ?: ""}"
                        textSize = 12f
                        setPadding(0, dp(2), 0, dp(2))
                    },
                )
            }
        }

        // 收到的文件
        receivedBox.removeAllViews()
        val received = CastEngine.receivedFileList()
        if (received.isEmpty()) {
            receivedBox.addView(label("还没有收到文件"))
        } else {
            for (f in received.take(8)) {
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = android.view.Gravity.CENTER_VERTICAL
                    setPadding(0, dp(3), 0, dp(3))
                }
                row.addView(
                    TextView(this).apply {
                        text = "${f.name}\n${f.location}"
                        textSize = 12f
                        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    },
                )
                if (f.uri != null) {
                    row.addView(smallButton("转发") { forwardReceived(f) })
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
        else -> "失败"
    }

    private fun smallButton(text: String, onClick: () -> Unit): Button =
        Button(this).apply {
            this.text = text
            textSize = 11f
            isAllCaps = false
            minWidth = 0
            minimumWidth = 0
            setPadding(dp(8), 0, dp(8), 0)
            layoutParams = LinearLayout.LayoutParams(dp(64), dp(34)).apply { marginStart = dp(4) }
            setOnClickListener { onClick() }
        }

    private fun section(text: String): TextView =
        TextView(this).apply {
            this.text = text
            textSize = 16f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setPadding(0, dp(16), 0, dp(6))
        }

    private fun label(text: String): TextView =
        TextView(this).apply {
            this.text = text
            textSize = 12f
            setPadding(0, dp(2), 0, dp(2))
        }

    private fun titleText(text: String, size: Float, bold: Boolean): TextView =
        TextView(this).apply {
            this.text = text
            textSize = size
            if (bold) setTypeface(typeface, android.graphics.Typeface.BOLD)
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
