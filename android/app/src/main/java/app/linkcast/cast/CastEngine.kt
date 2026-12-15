package app.linkcast.cast

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.media.projection.MediaProjection
import android.hardware.display.VirtualDisplay
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import org.json.JSONObject
import org.webrtc.CapturerObserver
import org.webrtc.CandidatePairChangeEvent
import org.webrtc.DataChannel
import org.webrtc.IceCandidateErrorEvent
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RTCStatsReport
import org.webrtc.RtpReceiver
import org.webrtc.RtpTransceiver
import org.webrtc.ScreenCapturerAndroid
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoCapturer
import org.webrtc.VideoFrame
import org.webrtc.VideoSource
import org.webrtc.VideoTrack
import java.nio.ByteBuffer
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 投屏引擎（单例）：串起 信令 + 屏幕采集 + WebRTC 推流 + 统计。
 * 生命周期由 ScreenShareService（前台服务持有 MediaProjection）驱动。
 *
 * 与 web/src 侧协议对称：
 *  - 发起方创建 offer 与三条数据通道 ctrl / file / meta（§6.6）
 *  - meta 通道每秒发 latency.sample（端到端延迟由接收页计算）
 *  - 文件通道接收观看端发来的文件（meta→ack→分片→done，落盘到下载目录）
 *  - ctrl 通道的控制帧交给 ControlInjector 注入（需无障碍服务已开启）
 *  - wantSystemAudio 时改用自建 ADM，把 WebRTC 的麦克风 AudioRecord 换成回放捕获实例
 */
object CastEngine {

    const val STREAM_ID = "linkcast_screen"

    data class OutgoingFileStatus(
        val fileId: String,
        val fileName: String,
        val targetId: String,
        val targetName: String,
        val state: String,
        val progress: Int,
        val error: String?,
    )

    data class ReceivedFileInfo(
        val name: String,
        val location: String,
        val uri: String?,
        val fromId: String,
        val at: Long,
    )

    interface Listener {
        fun onSignalStatus(status: String)
        fun onRoomReady(roomCode: String, link: String)
        fun onRoomClosed(reason: String)
        fun onViewersChanged(count: Int)
        fun onStats(bitrateKbps: Int, fps: Int, rttMs: Int, codec: String)
        fun onCtrlRequest(fromId: String, fromName: String)
        fun onDanmaku(fromName: String, text: String)
        fun onDanmakuEnabled(enabled: Boolean)
        fun onApprovalRequest(deviceId: String, deviceName: String)
        /** 观看端请求上传文件（需房主允许） */
        fun onFileUploadRequest(deviceId: String, deviceName: String) {}
        /** 建房失败（如房间号被占用 6001），用于界面弹窗而不是只写日志 */
        fun onRoomCreateFailed(code: Int, message: String)
        fun onLog(line: String)
    }

    var listener: Listener? = null

    private val main = Handler(Looper.getMainLooper())
    private var factory: PeerConnectionFactory? = null
    private var eglBase: EglBase? = null
    private var textureHelper: SurfaceTextureHelper? = null
    private var videoSource: VideoSource? = null
    private var videoTrack: VideoTrack? = null
    private var audioSource: org.webrtc.AudioSource? = null
    private var audioTrack: org.webrtc.AudioTrack? = null
    private var capturer: VideoCapturer? = null
    private var projection: MediaProjection? = null
    private var signaling: SignalingClient? = null
    /** 最近一次信令状态：Activity 从后台回来时用它刷新界面，避免显示过期状态 */
    @Volatile
    private var lastSignalStatus = "connecting"
    private var lastNetworkReconnectAt = 0L
    private val fileReceivers = mutableMapOf<String, FileReceiver>()
    private val fileSenders = java.util.concurrent.ConcurrentHashMap<String, FileSender>()
    private val outgoingFileStatuses = java.util.concurrent.ConcurrentHashMap<String, OutgoingFileStatus>()
    private val receivedFileInfos = java.util.concurrent.CopyOnWriteArrayList<ReceivedFileInfo>()
    private val fileUploadPending = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val fileUploadGranted = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val fileSendExecutor = java.util.concurrent.Executors.newCachedThreadPool()

    private val tickRunnable = object : Runnable {
        override fun run() {
            if (!running) return
            onTick()
            main.postDelayed(this, 1000)
        }
    }

    private var hostIp = ""
    private var deviceName = "Android"
    /** 接收页基址（留空则用 http://<电脑地址>:5173） */
    private var receiverBase = ""
    private var wantSystemAudio = false
    private var desiredRoomCode = ""
    private var roomMode = "open"
    private var roomPassword = ""
    private var danmakuEnabled = true
    /** 没有悬浮窗权限时只提示一次，避免每条弹幕都刷日志 */
    @Volatile
    private var danmakuOverlayWarned = false
    private var roomCode = ""
    private var roomQrToken = ""
    private var linkUrl = ""
    /** 房间创建时间（服务端 createdAt；用于本机显示「已创建多久」） */
    @Volatile
    private var roomCreatedAt = 0L
    private var joinedOnce = false
    private var rejoinPending = false
    /**
     * 本次启动要「重新加入」的房间二维码 token（进程被系统回收后从 SharedPreferences 恢复）。
     * 与 roomQrToken 不同：它在房间尚未恢复前就有值，用于信令连上后直接 room.join。
     */
    private var rejoinQrToken = ""
    private var running = false

    private val pcs = mutableMapOf<String, PeerConnection>()
    private val senders = mutableMapOf<String, org.webrtc.RtpSender>()
    private val channels = mutableMapOf<String, MutableMap<String, DataChannel>>()
    private val viewers = mutableMapOf<String, JSONObject>()
    private val lastBytes = mutableMapOf<String, Pair<Long, Long>>() // peerId → (bytes, ts)
    private val iceServers = mutableListOf<PeerConnection.IceServer>()
    private var statTick = 0L
    private var playoutTick = 0

    /** 远端候选先于 answer 到达时暂存，setRemoteDescription 成功后补投（§5.6 双向 trickle） */
    private val pendingIce = mutableMapOf<String, MutableList<IceCandidate>>()

    /** P2P 失败→申请中继的去重：无 TURN 配置时只重建一次，避免无限重建循环 */
    private val relayRequested = mutableSetOf<String>()
    private var turnAvailable = false

    /** 当前采集分辨率 */
    private var captureW = 0
    private var captureH = 0
    private var pendingCaptureW = 0
    private var pendingCaptureH = 0
    private var stableSizeTicks = 0

    // ---------- 采集帧监视：本地预览 + 亮度自检 ----------
    private var framesSeen = 0L
    private var lastSampleAt = 0L
    private var darkSamples = 0
    private var lastDarkLogAt = 0L

    @Volatile
    private var previewListener: ((Bitmap, Int) -> Unit)? = null

    /** 采集预览：直接显示进入编码器的画面，是黑屏问题的第一手证据（第二参数为平均亮度） */
    fun setPreviewListener(listener: ((Bitmap, Int) -> Unit)?) {
        previewListener = listener
    }

    private val frameSink = org.webrtc.VideoSink { frame -> onCaptureFrame(frame) }

    /** 截图请求：下一帧到达时抓一张全尺寸图 */
    @Volatile
    private var screenshotPending = false

    /** 录制器（仅画面） */
    private var recorder: ScreenRecorder? = null

    fun isRecording(): Boolean = recorder?.isRecording() == true

    /** 开始/停止录制，返回新的录制状态 */
    @Synchronized
    fun toggleRecording(): Boolean {
        val track = videoTrack
        val existing = recorder
        if (existing != null) {
            val name = runCatching { track?.let { existing.stop(it) } }.getOrNull()
            recorder = null
            log(if (name != null) "录制已保存：Movies/LinkCast/$name" else "录制已停止（未录制到画面）")
            return false
        }
        val ctx = appCtx ?: return false
        val egl = eglBase ?: return false
        if (track == null || captureW <= 0) return false
        val rec = ScreenRecorder(ctx, egl, captureW, captureH)
        val ok = runCatching { rec.start(track) }.getOrDefault(false)
        if (!ok) {
            log("录制启动失败（该机型可能不支持边投边录），可改用电脑端录制")
            return false
        }
        recorder = rec
        log("开始录制（仅画面，保存到相册 Movies/LinkCast）")
        return true
    }

    private fun stopRecording() {
        val rec = recorder ?: return
        recorder = null
        runCatching { videoTrack?.let { rec.stop(it) } }
    }

    fun requestScreenshot(): Boolean {
        if (!running || videoTrack == null) return false
        screenshotPending = true
        return true
    }

    private fun onCaptureFrame(frame: VideoFrame) {
        framesSeen++
        if (screenshotPending) {
            screenshotPending = false
            runCatching { saveFrameScreenshot(frame) }
        }
        // 只有在「采集预览」可见（App 在前台）时才做帧采样。
        // 每帧 toI420 需要 GPU 回读，放在采集线程上会周期性卡住编码（表现为一秒一卡），
        // 所以后台投屏时一律不采样。
        val preview = previewListener ?: return
        val now = System.currentTimeMillis()
        if (now - lastSampleAt < 2000) return // 2 秒采样一次
        lastSampleAt = now

        val sample = runCatching { sampleFrame(frame, true) }.getOrNull() ?: return
        sample.bitmap?.let { bmp -> main.post { preview.invoke(bmp, sample.mean) } }
        // 连续 10 秒几乎全黑 → 采到的内容本身就是黑的（DRM/安全图层），不是传输问题
        if (sample.mean <= 6) darkSamples++ else darkSamples = 0
        if (darkSamples >= 5 && now - lastDarkLogAt > 30_000) {
            lastDarkLogAt = now
            log(
                "采集画面几乎全黑（平均亮度 ${sample.mean}/255）：" +
                    "若手机屏幕正常显示，说明这段内容系统禁止采集（DRM/安全图层），不是传输问题",
            )
        }
    }

    private class FrameSample(val mean: Int, val bitmap: Bitmap?)

    /** 截图：把当前采集帧按原分辨率转成 JPEG 存相册 */
    private fun saveFrameScreenshot(frame: VideoFrame) {
        val src = frame.buffer
        val i420: VideoFrame.I420Buffer = if (src is VideoFrame.I420Buffer) src else src.toI420() ?: return
        try {
            val w = i420.width
            val h = i420.height
            if (w <= 0 || h <= 0) return
            val yStride = i420.strideY
            val uStride = i420.strideU
            val vStride = i420.strideV
            val yData = i420.dataY
            val uData = i420.dataU
            val vData = i420.dataV
            val pixels = IntArray(w * h)
            for (y in 0 until h) {
                val cy = y / 2
                val row = y * yStride
                val crow = cy * uStride
                val crowV = cy * vStride
                for (x in 0 until w) {
                    val cx = x / 2
                    val luma = ((yData.get(row + x).toInt() and 0xFF) - 16).coerceAtLeast(0)
                    val u = (uData.get(crow + cx).toInt() and 0xFF) - 128
                    val v = (vData.get(crowV + cx).toInt() and 0xFF) - 128
                    val r = ((298 * luma + 409 * v + 128) shr 8).coerceIn(0, 255)
                    val g = ((298 * luma - 100 * u - 208 * v + 128) shr 8).coerceIn(0, 255)
                    val b = ((298 * luma + 516 * u + 128) shr 8).coerceIn(0, 255)
                    pixels[y * w + x] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                }
            }
            val bmp = Bitmap.createBitmap(pixels, w, h, Bitmap.Config.ARGB_8888)
            val ctx = appCtx
            val ok = ctx != null && Screenshots.saveBitmap(ctx, bmp, "LinkCast-screen")
            bmp.recycle()
            log(if (ok) "截图已保存（相册 Pictures/LinkCast）" else "截图保存失败")
        } finally {
            if (i420 !== src) i420.release()
        }
    }

    private fun sampleFrame(frame: VideoFrame, withBitmap: Boolean): FrameSample? {
        val src = frame.buffer
        val i420: VideoFrame.I420Buffer = if (src is VideoFrame.I420Buffer) src else src.toI420() ?: return null
        try {
            val w = i420.width
            val h = i420.height
            if (w <= 0 || h <= 0) return null
            val yStride = i420.strideY
            val yData = i420.dataY

            // 稀疏采样 Y 分量求平均亮度（0 = 全黑）
            var sum = 0L
            var n = 0
            val stepX = maxOf(1, w / 24)
            val stepY = maxOf(1, h / 24)
            var yy = 0
            while (yy < h) {
                var xx = 0
                while (xx < w) {
                    sum += (yData.get(yy * yStride + xx).toInt() and 0xFF).toLong()
                    n++
                    xx += stepX
                }
                yy += stepY
            }
            val mean = if (n == 0) 0 else (sum / n).toInt()
            if (!withBitmap) return FrameSample(mean, null)

            val pw = 96
            val ph = 54
            val uStride = i420.strideU
            val vStride = i420.strideV
            val uData = i420.dataU
            val vData = i420.dataV
            val pixels = IntArray(pw * ph)
            for (py in 0 until ph) {
                val sy = (py * h / ph).coerceIn(0, h - 1)
                val cy = sy / 2
                for (px in 0 until pw) {
                    val sx = (px * w / pw).coerceIn(0, w - 1)
                    val cx = sx / 2
                    val luma = ((yData.get(sy * yStride + sx).toInt() and 0xFF) - 16).coerceAtLeast(0)
                    val u = (uData.get(cy * uStride + cx).toInt() and 0xFF) - 128
                    val v = (vData.get(cy * vStride + cx).toInt() and 0xFF) - 128
                    val r = ((298 * luma + 409 * v + 128) shr 8).coerceIn(0, 255)
                    val g = ((298 * luma - 100 * u - 208 * v + 128) shr 8).coerceIn(0, 255)
                    val b = ((298 * luma + 516 * u + 128) shr 8).coerceIn(0, 255)
                    pixels[py * pw + px] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                }
            }
            return FrameSample(mean, Bitmap.createBitmap(pixels, pw, ph, Bitmap.Config.ARGB_8888))
        } finally {
            if (i420 !== src) i420.release()
        }
    }

    private fun log(line: String) {
        main.post { listener?.onLog(line) }
    }

    /** 供 ControlInjector / SystemAudioCapture 等外部组件写运行日志 */
    fun logPublic(line: String) = log(line)

    // ---------- 生命周期 ----------

    @Synchronized
    fun start(
        ctx: Context,
        permIntent: Intent,
        host: String,
        name: String,
        receiverUrl: String = "",
        systemAudio: Boolean = false,
        roomCodeInput: String = "",
        mode: String = "open",
        password: String = "",
        rejoinToken: String = "",
    ) {
        if (running) return
        running = true
        appCtx = ctx.applicationContext
        hostIp = host
        deviceName = name
        receiverBase = receiverUrl.trim()
        desiredRoomCode = roomCodeInput.trim()
        val wantsRejoin = rejoinToken.trim().isNotEmpty()
        // 记住这次使用的服务器/接收页参数：即使进程被系统杀掉，回来点「重新加入房间」
        // 仍能连到原来那台电脑，而不是当前输入框里可能已经改过的地址。
        prefs(ctx).edit()
            .putString("activeHost", host)
            .putString("activeReceiver", receiverBase)
            .putBoolean("activeSystemAudio", systemAudio)
            .putString("activeRoomMode", mode)
            .putString("activeRoomPassword", password)
            .apply()
        if (!wantsRejoin) {
            // 全新的投屏会话：清掉上一次断线留下的房间身份，等 room.state 写入新的
            clearSavedRoom(ctx)
        }
        autoScale = 1f
        runtimeFpsCap = 0
        limitStreak = 0
        healthyTicks = 0
        lastLimitReason = ""
        lastNetInfo = ""
        lastRemoteLost = 0L
        lastCodecName = ""
        lastSignalStatus = "connecting"
        lastNetworkReconnectAt = 0L
        roomMode = if (mode in listOf("open", "password", "approval")) mode else "open"
        roomPassword = password
        danmakuEnabled = true
        danmakuOverlayWarned = false
        joinedOnce = false
        rejoinPending = false
        rejoinQrToken = if (wantsRejoin) rejoinToken.trim() else ""
        roomCode = ""
        roomQrToken = ""
        roomCreatedAt = 0L
        linkUrl = ""
        fileUploadPending.clear()
        fileUploadGranted.clear()
        outgoingFileStatuses.clear()
        fileSenders.clear()
        if (wantsRejoin) {
            // 先把上次保存的房间码/链接显示出来；信令连上后用 room.join(qrToken) 回到原房间。
            roomCode = desiredRoomCode
            roomQrToken = rejoinQrToken
            roomCreatedAt = prefs(ctx).getLong("activeRoomCreatedAt", 0L)
            linkUrl = prefs(ctx).getString("activeLink", "").orEmpty()
        }

        val micGranted = ctx.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
        wantSystemAudio = systemAudio && SystemAudioCapture.supported && micGranted
        if (systemAudio && !wantSystemAudio) {
            log(
                if (!SystemAudioCapture.supported) "系统声音需 Android 10 及以上，本次仅投画面"
                else "未授予麦克风权限，系统声音未开启",
            )
        }

        iceServers.clear()
        iceServers.add(
            PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer(),
        )

        try {
            initFactory(ctx)
        } catch (e: Exception) {
            log("WebRTC 初始化失败: ${e.message}")
            running = false
            stopShareService()
            main.post { listener?.onRoomClosed("WebRTC 初始化失败") }
            return
        }

        // 屏幕采集（整屏，FR-MODE-01）
        try {
            val (w, h) = computeCaptureSize(ctx)
            captureW = w
            captureH = h
            textureHelper = SurfaceTextureHelper.create("CaptureThread", eglBase!!.eglBaseContext)
            videoSource = factory!!.createVideoSource(true)
            // 该 fork 的构造签名为 (采集授权 Intent, MediaProjection.Callback)，
            // MediaProjection 由 ScreenCapturerAndroid 在 startCapture 时创建。
            // 不能再在 Service 里 getMediaProjection，否则会报
            // "Don't re-use the resultData to retrieve the same projection instance"。
            val screenCapturer = ScreenCapturerAndroid(permIntent, projectionCallback)
            capturer = screenCapturer
            screenCapturer.initialize(textureHelper, ctx.applicationContext, videoSource!!.capturerObserver)
            val q0 = quality(ctx)
            screenCapturer.startCapture(w, h, q0.fps)
            // 限制源的输出帧率：高刷屏（90/120Hz）会给编码器灌 90~120fps，把编码线程打满
            runCatching { videoSource?.adaptOutputFormat(w, h, q0.fps) }
            projection = screenCapturer.mediaProjection
            SystemAudioCapture.configure(projection, wantSystemAudio)
            videoTrack = factory!!.createVideoTrack("screen", videoSource)
            videoTrack!!.setEnabled(true)
            runCatching { videoTrack!!.addSink(frameSink) }
            lastSampleAt = 0L
            darkSamples = 0
            lastDarkLogAt = 0L
            framesSeen = 0L
            log("采集已启动 ${w}x${h}@${q0.fps}fps · 码率上限 ${q0.maxKbps / 1000}Mbps")
        } catch (e: Exception) {
            log("屏幕采集失败: ${e.message}")
            stopInternal(leaveRoom = false, stopProjection = true, keepIdentity = rejoinQrToken.isNotEmpty())
            stopShareService()
            main.post { listener?.onRoomClosed("屏幕采集失败") }
            return
        }

        connectSignaling()
        main.removeCallbacks(tickRunnable)
        main.postDelayed(tickRunnable, 1000)
    }

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            // ScreenCapturerAndroid 在采集线程回调；统一切回主线程清理
            main.post {
                if (!running) return@post // 主动停止流程已自行清理，避免重复 teardown
                log("系统停止了屏幕采集（房间身份已保留，可重新加入）")
                // 关键：不发送 room.leave、不删除房间身份。观看端可能还在房间里，
                // 保留 qrToken 后用户点「重新加入房间」就能回到同一个房间。
                stopInternal(leaveRoom = false, stopProjection = false, keepIdentity = true)
                stopShareService()
                listener?.onRoomClosed("采集已停止")
            }
        }
    }

    @Synchronized
    fun stopByUser() {
        if (!running) return
        log("用户停止投屏")
        stopInternal(leaveRoom = true, stopProjection = true)
        stopShareService()
        main.post { listener?.onRoomClosed("已停止") }
    }

    /**
     * 网络切换（Wi-Fi ↔ 移动网络、路由器重连）后旧 WebSocket 可能变成半开状态，
     * 服务层会调用这里主动重连。
     */
    fun onNetworkChanged() {
        if (!running) return
        // 某些机型/系统会在 Wi-Fi 信号变化时反复回调 onAvailable；
        // 10 秒内只重连一次，避免出现「一直重连中」的循环。
        val now = System.currentTimeMillis()
        if (now - lastNetworkReconnectAt < 10_000) {
            log("网络变化，但刚重连过，本次忽略")
            return
        }
        lastNetworkReconnectAt = now
        log("网络已变化，正在重连信令…")
        reconnectSignaling("网络变化")
    }

    /** 手动刷新连接（发送端界面按钮）：重建信令 + PeerConnection，并按 qrToken 回到原房间 */
    @Synchronized
    fun refreshConnection() {
        if (!running) {
            log("投屏已停止，请点「重新加入房间」重新授权屏幕采集")
            return
        }
        // Wi-Fi 断开再恢复时，旧 WebSocket 常常是「半开」状态：isConnected 仍为 true，
        // 但 offer/answer 发不出去。所以手动刷新不尝试复用旧连接，直接重建信令，
        // 由服务端保留的房间 + qrToken 重新加入（观看端不需要退出）。
        main.post {
            if (!running) return@post
            log("手动刷新：正在重建信令并重新加入房间…")
            reconnectSignaling("手动刷新")
        }
    }

    /** 后台服务被系统回收：保留房间身份，用户回来后可以重新加入 */
    fun onServiceDestroyed() {
        if (!running) return
        log("投屏服务被系统回收（房间身份已保留，可重新加入）")
        stopInternal(leaveRoom = false, stopProjection = true, keepIdentity = true)
    }

    private fun reconnectSignaling(reason: String) {
        main.post {
            if (!running) return@post
            for ((_, pc) in pcs) runCatching { pc.close() }
            pcs.clear()
            senders.clear()
            channels.clear()
            viewers.clear()
            lastBytes.clear()
            pendingIce.clear()
            runCatching { signaling?.close() }
            signaling = null
            rejoinPending = true
            log("$reason：正在重新连接信令…")
            connectSignaling()
        }
    }

    /** 采集失败/房间结束/用户停止时，结束后台服务与悬浮提示 */
    private fun stopShareService() {
        val ctx = appCtx ?: return
        runCatching { ctx.stopService(Intent(ctx, ScreenShareService::class.java)) }
    }

    private fun stopInternal(leaveRoom: Boolean, stopProjection: Boolean, keepIdentity: Boolean = false) {
        running = false
        autoScale = 1f
        runtimeFpsCap = 0
        limitStreak = 0
        healthyTicks = 0
        lastLimitReason = ""
        lastNetInfo = ""
        lastRemoteLost = 0L
        lastCodecName = ""
        lastSignalStatus = "closed"
        stopRecording()
        main.removeCallbacks(tickRunnable)
        if (leaveRoom) signaling?.send("room.leave", JSONObject().put("reason", "hangup"))
        for ((_, pc) in pcs) runCatching { pc.close() }
        pcs.clear()
        senders.clear()
        channels.values.forEach { map -> map.values.forEach { runCatching { it.close() } } }
        channels.clear()
        viewers.clear()
        lastBytes.clear()
        try {
            capturer?.stopCapture()
        } catch (_: Exception) {
        }
        capturer?.dispose()
        capturer = null
        runCatching { videoTrack?.removeSink(frameSink) }
        videoTrack?.dispose()
        videoTrack = null
        videoSource?.dispose()
        videoSource = null
        audioTrack?.dispose()
        audioTrack = null
        audioSource?.dispose()
        audioSource = null
        textureHelper?.dispose()
        textureHelper = null
        fileReceivers.values.forEach { it.close() }
        fileReceivers.clear()
        fileSenders.clear()
        outgoingFileStatuses.clear()
        fileUploadPending.clear()
        fileUploadGranted.clear()
        runCatching { signaling?.close() }
        signaling = null
        if (stopProjection) runCatching { projection?.stop() }
        projection = null
        runCatching { factory?.dispose() }
        factory = null
        SystemAudioCapture.shutdown()
        runCatching { eglBase?.release() }
        eglBase = null
        if (keepIdentity) {
            // 断线/系统回收采集：保留房间码与二维码 token，观看端可以继续留在房间，
            // 发送端回来后用「重新加入房间」回到同一房间。
            appCtx?.let { persistSavedRoom(it) }
            log("房间身份已保留：$roomCode（可重新加入）")
        } else {
            appCtx?.let { clearSavedRoom(it) }
            roomCode = ""
            roomQrToken = ""
            roomCreatedAt = 0L
            desiredRoomCode = ""
            linkUrl = ""
        }
        rejoinQrToken = ""
        danmakuEnabled = true
        danmakuOverlayWarned = false
        joinedOnce = false
        pendingIce.clear()
        relayRequested.clear()
        turnAvailable = false
        captureW = 0
        captureH = 0
        pendingCaptureW = 0
        pendingCaptureH = 0
        stableSizeTicks = 0
        wantSystemAudio = false
    }

    /**
     * 悬浮提示自愈：部分 ROM/视频 App 会把 `TYPE_APPLICATION_OVERLAY` 窗口直接移除，
     * 这里每秒检查一次，被移除就重新加回来（用户主动关闭时不会打扰）。
     */
    private fun maintainOverlay() {
        val ctx = appCtx ?: return
        if (!CastOverlay.isEnabled(ctx)) return
        if (CastOverlay.isShowing()) return
        if (!CastOverlay.canDraw(ctx)) return
        CastOverlay.show(ctx)
    }

    /** 画质档位 + 帧率 + 编码 + 传输：与 Web/Windows 发送端对齐 */
    private data class Quality(val maxLongSide: Int, val fps: Int, val maxKbps: Int)

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("linkcast", Context.MODE_PRIVATE)

    /** 把当前房间身份写入本地：进程被系统回收后仍能重新加入同一个房间 */
    private fun persistSavedRoom(ctx: Context) {
        if (roomCode.isEmpty() || roomQrToken.isEmpty()) return
        prefs(ctx).edit()
            .putString("activeRoomCode", roomCode)
            .putString("activeQrToken", roomQrToken)
            .putString("activeLink", linkUrl)
            .putLong("activeRoomCreatedAt", roomCreatedAt)
            .apply()
    }

    /** 只清除房间身份，保留用户填写的服务器/接收页地址 */
    private fun clearSavedRoom(ctx: Context) {
        prefs(ctx).edit()
            .remove("activeRoomCode")
            .remove("activeQrToken")
            .remove("activeLink")
            .remove("activeRoomCreatedAt")
            .apply()
    }

    /**
     * 运行时帧率上限：默认跟随设置；连续 CPU 受限时自动降到 30（只降不升，避免来回抖动）。
     * 0 = 未限制。
     */
    @Volatile
    private var runtimeFpsCap = 0

    private fun configuredFps(ctx: Context): Int =
        prefs(ctx).getString("castFps", "60")?.toIntOrNull()?.coerceIn(15, 60) ?: 60

    private fun effectiveFps(ctx: Context): Int {
        val want = configuredFps(ctx)
        return if (runtimeFpsCap in 1 until want) runtimeFpsCap else want
    }

    private fun quality(ctx: Context): Quality {
        val p = prefs(ctx)
        val fps = effectiveFps(ctx)
        // 码率给足：屏幕内容（文字/UI/视频）比摄像头画面更需要码率，否则大屏上会发虚。
        // 这里给的是"上限"，实际由 BWE 决定；给高一点不浪费，带宽不够时会自动降。
        val base = when (p.getString("castQuality", "auto")) {
            "smooth" -> Quality(1280, fps, 3000)
            "hd" -> Quality(1920, fps, 20000)
            "uhd" -> Quality(3840, fps, 30000)
            else -> Quality(1920, fps, 20000)
        }
        // 码率可单独覆盖（0 / 空 = 跟随档位）
        val override = p.getString("castBitrate", "auto")?.toIntOrNull() ?: 0
        return if (override > 0) base.copy(maxKbps = override) else base
    }

    /** 物理显示尺寸（getRealMetrics），避免用 App 窗口尺寸导致先降采样再放大 */
    private fun realDisplaySize(ctx: Context): Pair<Int, Int> {
        return try {
            val dm = android.util.DisplayMetrics()
            val dmgr = ctx.getSystemService(Context.DISPLAY_SERVICE) as android.hardware.display.DisplayManager
            val display = dmgr.getDisplay(android.view.Display.DEFAULT_DISPLAY)
            if (display != null) {
                display.getRealMetrics(dm)
                if (dm.widthPixels > 0 && dm.heightPixels > 0) return dm.widthPixels to dm.heightPixels
            }
            val rdm = ctx.resources.displayMetrics
            rdm.widthPixels to rdm.heightPixels
        } catch (t: Throwable) {
            val rdm = ctx.resources.displayMetrics
            rdm.widthPixels to rdm.heightPixels
        }
    }

    /** 长边按画质档位封顶后再乘自适应系数（网络/编码吃紧时自动降分辨率） */
    private fun computeCaptureSize(ctx: Context): Pair<Int, Int> {
        val (pw, ph) = realDisplaySize(ctx)
        var w = pw and 1.inv()
        var h = ph and 1.inv()
        val longSide = maxOf(w, h)
        var cap = quality(ctx).maxLongSide
        cap = (cap * autoScale).toInt()
        if (longSide > cap) {
            val scale = cap.toFloat() / longSide
            w = (w * scale).toInt() and 1.inv()
            h = (h * scale).toInt() and 1.inv()
        }
        if (w <= 0) w = 720
        if (h <= 0) h = 1280
        return w to h
    }

    /**
     * 屏幕旋转/分屏时调整采集分辨率（§7.3.2）。
     *
     * 关键：**绝不能调用 `VideoCapturer.changeCaptureFormat()`**。
     * stream-webrtc-android 1.3.10 里 `ScreenCapturerAndroid.changeCaptureFormat()` 的实现是：
     *     virtualDisplay.release();   →   createVirtualDisplay();   // 用同一个 MediaProjection 重建
     * 旧显示器已经释放，Android 14+ 又不允许一个 MediaProjection 再建第二个虚拟显示器，
     * 采集会彻底停掉 —— 观看端就停在最后一帧（通常正是"视频全屏"切换动画里那一帧黑屏）。
     * 这也是"视频一全屏观看端就没画面"的根因。
     *
     * 这里改为反射拿到内部 VirtualDisplay，用 `VirtualDisplay.resize()` **原地改分辨率**，
     * 不释放、不重建。失败就保持原分辨率（宁可不改，也不能断流）。
     */
    private fun checkCaptureSize() {
        val ctx = appCtx ?: return
        if (!running || capturer == null) return
        val (w, h) = computeCaptureSize(ctx)
        if (w == captureW && h == captureH) {
            stableSizeTicks = 0
            return
        }
        // 旋转过程中 displayMetrics 会抖动，连续两秒稳定后再改
        if (w != pendingCaptureW || h != pendingCaptureH) {
            pendingCaptureW = w
            pendingCaptureH = h
            stableSizeTicks = 1
            return
        }
        stableSizeTicks++
        if (stableSizeTicks < 2) return
        stableSizeTicks = 0
        val dpi = ctx.resources.displayMetrics.densityDpi
        if (resizeProjectionDisplay(w, h, dpi)) {
            captureW = w
            captureH = h
            // 源输出尺寸/帧率同步更新，避免 resize 后仍按旧尺寸做无效缩放
            runCatching { videoSource?.adaptOutputFormat(w, h, quality(ctx).fps) }
            log("屏幕方向变化，采集分辨率原地调整为 ${w}x${h}")
        } else {
            log("屏幕方向变化，但无法原地调整采集分辨率，保持 ${captureW}x${captureH}（不影响投屏）")
        }
    }

    /** 用 VirtualDisplay.resize() 原地改分辨率（不释放、不重建虚拟显示器） */
    private fun resizeProjectionDisplay(w: Int, h: Int, dpi: Int): Boolean {
        val cap = capturer as? ScreenCapturerAndroid ?: return false
        val helper = textureHelper ?: return false
        return try {
            val field = ScreenCapturerAndroid::class.java.getDeclaredField("virtualDisplay")
            field.isAccessible = true
            val display = field.get(cap) as? VirtualDisplay ?: return false
            val done = CountDownLatch(1)
            val ok = AtomicBoolean(false)
            val posted = helper.handler.post {
                try {
                    helper.setTextureSize(w, h)
                    display.resize(w, h, dpi)
                    ok.set(true)
                } catch (t: Throwable) {
                    log("采集分辨率调整失败: ${t.message}")
                } finally {
                    done.countDown()
                }
            }
            if (!posted) return false
            done.await(3, TimeUnit.SECONDS)
            ok.get()
        } catch (t: Throwable) {
            log("无法调整采集分辨率: ${t.javaClass.simpleName} ${t.message}")
            false
        }
    }

    private fun initFactory(ctx: Context) {
        WebRtcCore.ensure(ctx)
        eglBase = EglBase.create()
        // H.264 只开放 baseline/CBP（关闭 High profile）：部分机型的硬件解码器
        // 不接受 High profile，会表现为"已连接但一直黑屏"。baseline 全平台可解。
        // H.264 profile：默认 baseline 兼容优先；设置里可切 High Profile（同码率更清晰，约 +10~15% 效率）
        val highProfile = prefs(ctx).getString("h264Profile", "quality") == "quality"
        val encoder = DefaultVideoEncoderFactory(eglBase!!.eglBaseContext, true, highProfile)
        val decoder = DefaultVideoDecoderFactory(eglBase!!.eglBaseContext)
        val builder = PeerConnectionFactory.builder()
            .setVideoEncoderFactory(encoder)
            .setVideoDecoderFactory(decoder)
        if (wantSystemAudio) {
            // 自建 ADM：在录音线程进读循环前把麦克风 AudioRecord 换成回放捕获实例
            builder.setAudioDeviceModule(SystemAudioCapture.createDeviceModule(ctx))
        }
        factory = builder.createPeerConnectionFactory()
        // 记录本机真正支持的编码器，方便判断"选了 H.264 却还是 VP8"是不是设备不支持
        runCatching {
            val names = factory
                ?.getRtpSenderCapabilities(org.webrtc.MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO)
                ?.codecs
                ?.mapNotNull { codecNameOf(it).takeIf { n -> n.isNotBlank() } }
                ?.distinct()
            if (!names.isNullOrEmpty()) log("本机可用视频编码：${names.joinToString(" / ")}")
        }
        if (wantSystemAudio) {
            audioSource = factory!!.createAudioSource(MediaConstraints())
            audioTrack = factory!!.createAudioTrack("audio", audioSource)
            audioTrack!!.setEnabled(true)
        }
    }

    // ---------- 信令 ----------

    private fun connectSignaling() {
        val url = "ws://${Hosts.forUrl(hostIp)}:8787"
        log("连接信令 $url")
        lateinit var client: SignalingClient
        client = SignalingClient(
            url,
            // 只处理「当前这条信令连接」的消息；旧连接关闭过程中的迟到消息直接丢弃
            { type, payload -> if (signaling === client) handleSignal(type, payload) },
            { status ->
                main.post {
                    // 关键：旧连接的 onClosed/onFailure 可能晚于新连接的 onOpen 到达，
                    // 如果不判断就会把「已连接」覆盖成「重连中…」，界面永远停在重连中。
                    if (signaling !== client) return@post
                    lastSignalStatus = status
                    listener?.onSignalStatus(status)
                    if (status != "open" || !running) return@post
                    val tokenForRejoin = roomQrToken.ifEmpty { rejoinQrToken }
                    if (tokenForRejoin.isNotEmpty()) {
                        // 断线后重入同一房间（qrToken 定位，§6.5）
                        rejoinPending = true
                        signaling?.send(
                            "room.join",
                            JSONObject()
                                .put("kind", "qr")
                                .put("qrToken", tokenForRejoin)
                                .put("device", deviceMsg(appCtx ?: return@post)),
                        )
                        log("信令已连接，正在重新加入房间${if (roomCode.isNotEmpty()) " $roomCode" else ""}…")
                    } else {
                        // 首次连接：创建房间（§6.3），房间码与二维码由 room.state 下发
                        createRoom()
                    }
                }
            },
            { message -> if (signaling === client) log("信令连接异常：$message") },
        )
        signaling = client
        client.connect()
    }

    private fun deviceMsg(ctx: Context) = Msg.device(ctx, deviceName, wantSystemAudio)

    /** 接收页链接：允许自定义基址；手机内置服务运行时用本机局域网地址，否则回落到 https://<电脑地址>:5173 */
    private fun receiverLink(code: String): String {
        val base = receiverBase.trimEnd('/', '#').ifBlank {
            if (LocalServer.isRunning()) LocalServer.receiverBase()
            else "https://${Hosts.forUrl(hostIp)}:5173"
        }
        return "$base/#/join?code=$code"
    }

    private fun createRoom() {
        val ctx = appCtx ?: return
        val req = JSONObject().put("mode", roomMode).put("device", deviceMsg(ctx))
        if (roomMode == "password" && roomPassword.isNotBlank()) req.put("password", roomPassword)
        if (desiredRoomCode.isNotEmpty()) req.put("roomCode", desiredRoomCode)
        signaling?.send("room.create", req)
        log("已请求创建房间（${if (roomMode == "password") "密码房" else if (roomMode == "approval") "审批房" else "开放"}）…")
    }

    /** 房主开关弹幕 */
    fun setDanmaku(enabled: Boolean) {
        signaling?.send("room.danmaku", JSONObject().put("enabled", enabled))
    }

    /** 房间内发弹幕（服务端广播回所有成员） */
    fun sendDanmaku(text: String) {
        val body = text.trim()
        if (body.isEmpty() || !danmakuEnabled) return
        signaling?.send("danmaku.send", JSONObject().put("text", body.take(200)))
    }

    private var appCtx: Context? = null

    private fun handleSignal(type: String, payload: JSONObject) {
        when (type) {
            "room.state" -> {
                val room = payload.optJSONObject("room") ?: return
                appCtx?.let { ctx ->
                    if (!running) return
                    val code = room.optString("roomCode")
                    val token = room.optString("qrToken")
                    val dm = room.optBoolean("danmaku", true)
                    if (dm != danmakuEnabled) {
                        danmakuEnabled = dm
                        main.post { listener?.onDanmakuEnabled(dm) }
                    }
                    if (token.isNotEmpty()) roomQrToken = token
                    if (code.isNotEmpty()) {
                        val changed = code != roomCode || linkUrl.isEmpty()
                        roomCode = code
                        if (roomCreatedAt <= 0L) {
                            roomCreatedAt = room.optLong("createdAt", System.currentTimeMillis())
                        }
                        // 每次收到 room.state 都刷新接收链接（用户可能改了接收页地址）
                        linkUrl = receiverLink(roomCode)
                        persistSavedRoom(ctx)
                        if (changed) {
                            main.post { listener?.onRoomReady(roomCode, linkUrl) }
                            log("房间已就绪：$roomCode")
                        }
                    }
                    // 同步观看端集合
                    val peers = room.optJSONArray("peers") ?: JSONArray_NULL
                    val remote = mutableMapOf<String, JSONObject>()
                    val selfId = DeviceId.get(ctx)
                    for (i in 0 until peers.length()) {
                        val p = peers.optJSONObject(i) ?: continue
                        if (p.optString("deviceId") != selfId) {
                            remote[p.optString("deviceId")] = p
                        }
                    }
                    if (rejoinPending) {
                        for ((id, _) in pcs) closePc(id)
                        rejoinPending = false
                        joinedOnce = true
                    }
                    // 移除离场
                    for (id in pcs.keys.toList()) if (!remote.containsKey(id)) closePc(id)
                    // 建立新会话
                    for ((id, _) in remote) if (!pcs.containsKey(id)) createPcAndOffer(id)
                    viewers.clear()
                    viewers.putAll(remote)
                    main.post { listener?.onViewersChanged(viewers.size) }
                }
            }

            "peer.joined" -> {
                val peer = payload.optJSONObject("peer") ?: return
                val id = peer.optString("deviceId")
                if (id.isEmpty()) return
                viewers[id] = peer
                main.post { listener?.onViewersChanged(viewers.size) }
                log("观看端加入：${peer.optString("deviceName")}")
                if (running && roomCode.isNotEmpty()) createPcAndOffer(id)
            }

            "peer.left" -> {
                val id = payload.optString("deviceId")
                closePc(id)
                viewers.remove(id)
                main.post { listener?.onViewersChanged(viewers.size) }
                log("观看端离开：$id")
            }

            "rtc.answer" -> {
                val from = payload.optString("from")
                val sdp = payload.optString("sdp")
                val pc = pcs[from] ?: return
                pc.setRemoteDescription(
                    object : SdpObserver {
                        override fun onSetSuccess() = flushPendingIce(from, pc)
                        override fun onSetFailure(error: String?) = log("setRemote(answer) 失败: $error")
                        override fun onCreateSuccess(p0: SessionDescription?) {}
                        override fun onCreateFailure(p0: String?) {}
                    },
                    SessionDescription(SessionDescription.Type.ANSWER, sdp),
                )
            }

            "rtc.candidate" -> {
                val from = payload.optString("from")
                val pc = pcs[from] ?: return
                val cand = payload.optString("candidate")
                if (cand.isEmpty()) return
                val ice = IceCandidate(
                    payload.optString("sdpMid", "0"),
                    payload.optInt("sdpMLineIndex", 0),
                    cand,
                )
                // answer 尚未就绪时先入队，避免 addIceCandidate 被丢弃
                if (pc.remoteDescription != null) {
                    pc.addIceCandidate(ice)
                } else {
                    pendingIce.getOrPut(from) { mutableListOf() }.add(ice)
                }
            }

            "rtc.restart" -> {
                val from = payload.optString("from")
                if (!pcs.containsKey(from)) return
                log("对端请求 ICE restart，重建会话")
                closePc(from)
                createPcAndOffer(from)
            }

            "relay.assign" -> {
                val turnUrl = payload.optString("turnUrl")
                if (turnUrl.isNotEmpty()) {
                    turnAvailable = true
                    relayRequested.clear()
                    iceServers.clear()
                    iceServers.add(PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer())
                    iceServers.add(
                        PeerConnection.IceServer.builder(turnUrl)
                            .setUsername(payload.optString("username"))
                            .setPassword(payload.optString("credential"))
                            .createIceServer(),
                    )
                    log("已分配加密中继，重建全部会话")
                    for ((id, _) in pcs) closePc(id)
                    for ((id, _) in viewers) createPcAndOffer(id)
                }
            }

            "ctrl.request" -> {
                val from = payload.optString("from")
                val peerName = viewers[from]?.optString("deviceName") ?: from
                if (payload.optString("scope", "input") == "file") {
                    fileUploadPending.add(from)
                    appCtx?.let {
                        CastOverlay.showFileNotice(it, "「$peerName」请求上传文件，打开 App 允许")
                    }
                    ScreenShareService.notifyFileRequest(from, peerName)
                    main.post { listener?.onFileUploadRequest(from, peerName) }
                } else {
                    main.post { listener?.onCtrlRequest(from, peerName) }
                }
            }

            "room.approval_request" -> {
                val peer = payload.optJSONObject("peer") ?: return
                val id = peer.optString("deviceId")
                val peerName = peer.optString("deviceName", "设备")
                if (id.isNotEmpty()) main.post { listener?.onApprovalRequest(id, peerName) }
            }

            "room.danmaku" -> {
                val enabled = payload.optBoolean("enabled", true)
                danmakuEnabled = enabled
                main.post { listener?.onDanmakuEnabled(enabled) }
            }

            "danmaku.new" -> {
                val name = payload.optString("deviceName", "观众")
                val text = payload.optString("text")
                if (text.isNotEmpty()) {
                    main.post {
                        listener?.onDanmaku(name, text)
                        appCtx?.let { ctx ->
                            // 1) 悬浮弹幕（需要悬浮窗权限，实时可见）
                            CastOverlay.showDanmaku(ctx, name, text)
                            // 2) 常驻通知（没有悬浮窗权限时的兜底，下拉即可看到/回复）
                            ScreenShareService.updateDanmaku(name, text)
                            if (!CastOverlay.canDraw(ctx) && !danmakuOverlayWarned) {
                                danmakuOverlayWarned = true
                                log("收到弹幕，但没有悬浮窗权限，无法实时显示；下拉通知栏可查看/回复，或在设置里开启悬浮窗")
                            }
                        }
                    }
                }
            }

            "room.ended" -> {
                val reason = payload.optString("reason", "ended")
                log("房间已结束：$reason")
                stopInternal(leaveRoom = false, stopProjection = true)
                stopShareService()
                main.post { listener?.onRoomClosed(reason) }
            }

            "room.kicked" -> {
                val reason = payload.optString("reason", "kicked")
                // 快速重连时服务端会把「旧连接」标记为 duplicate_device 并踢掉；
                // 这是新连接接管，不是真的被房主移出房间，不能因此停止投屏。
                if (reason == "duplicate_device") {
                    log("旧信令连接已被新连接替换（快速重连），忽略")
                } else {
                    log("已被移出房间：$reason")
                    stopInternal(leaveRoom = false, stopProjection = true)
                    stopShareService()
                    main.post { listener?.onRoomClosed(reason) }
                }
            }

            "error" -> {
                val code = payload.optInt("code")
                val msg = payload.optString("message")
                log("服务端错误 $code: $msg")
                // 断线重入失败（房间已被回收）→ 重建房间，避免界面停留在失效房间码
                if (rejoinPending && (code == 4001 || code == 4002 || code == 4006)) {
                    rejoinPending = false
                    // 尽量沿用原来的房间号：房间过期/被回收后，若该号仍空闲就重新创建同一个号
                    if (roomCode.isNotEmpty() && desiredRoomCode.isEmpty()) desiredRoomCode = roomCode
                    roomCode = ""
                    roomQrToken = ""
                    rejoinQrToken = ""
                    linkUrl = ""
                    createRoom()
                    log("原房间已失效，正在重新创建…")
                } else if (roomCode.isEmpty() && code in 6000..6999) {
                    // 首次创建失败（如自定义房间号被占用/格式错误）
                    stopInternal(leaveRoom = false, stopProjection = true)
                    stopShareService()
                    main.post {
                        listener?.onRoomCreateFailed(code, msg)
                        listener?.onRoomClosed(msg)
                    }
                }
            }

            "pong", "stats.ack", "entitlement.update" -> Unit

            "app.disconnect" -> {
                log("信令断开，等待重连…")
                for ((id, _) in pcs) closePc(id)
            }
        }
    }

    private val JSONArray_NULL = org.json.JSONArray()

    /** 审批房：允许/拒绝加入 */
    fun respondApproval(deviceId: String, grant: Boolean) {
        signaling?.send(
            if (grant) "room.approve" else "room.reject",
            JSONObject().put("deviceId", deviceId),
        )
        log(if (grant) "已批准 $deviceId 加入" else "已拒绝 $deviceId 加入")
    }

    /** 当前房间的观看端列表（deviceId → 名称/平台/延迟） */
    fun viewerList(): List<JSONObject> = viewers.values.map { it }

    /** 踢出观看端（房主权限） */
    fun kickViewer(deviceId: String) {
        signaling?.send("room.kick", JSONObject().put("deviceId", deviceId))
        log("已请求移出观看端：$deviceId")
    }

    fun respondControl(fromId: String, grant: Boolean) {
        signaling?.send(
            if (grant) "ctrl.grant" else "ctrl.revoke",
            JSONObject().put("to", fromId).put("scope", "input"),
        )
        if (grant) {
            // 授予后接收端会重新挂载控制捕获、seq 从 1 重新计数
            ControlInjector.resetSession()
            val a11y = appCtx?.let { ControlInjector.isServiceEnabled(it) } ?: false
            log(
                if (a11y) "已授予 $fromId 控制权限，点击/拖拽/滚轮将注入本机屏幕"
                else "已授予 $fromId 控制权限，但无障碍服务未开启，事件不会被注入",
            )
        } else {
            log("已拒绝控制请求")
        }
    }

    // ---------- WebRTC 会话（每观看端一个 PeerConnection） ----------

    private fun createPcAndOffer(peerId: String) {
        val f = factory ?: return
        val track = videoTrack ?: return
        val ctx = appCtx ?: return
        val p = prefs(ctx)
        val cfg = PeerConnection.RTCConfiguration(iceServers).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
            // 屏幕共享：给一个最低码率，避免自适应把画面压到糊/卡
            screencastMinBitrate = 600_000
            if (p.getString("castTransport", "auto") == "relay") {
                iceTransportsType = PeerConnection.IceTransportsType.RELAY
            }
        }
        val pc = f.createPeerConnection(cfg, pcObserver(peerId)) ?: run {
            log("创建 PeerConnection 失败")
            return
        }
        pcs[peerId] = pc

        // 数据通道（§6.6）：ctrl 可靠 / file 可靠 / meta 不可靠
        val map = mutableMapOf<String, DataChannel>()
        for (label in listOf("ctrl", "file", "meta")) {
            val init = DataChannel.Init()
            if (label == "meta") {
                init.ordered = false
                init.maxRetransmits = 0
            }
            val ch = pc.createDataChannel(label, init)
            map[label] = ch
            registerChannel(peerId, label, ch)
        }

        pc.addTrack(track, listOf(STREAM_ID))?.let { senders[peerId] = it }
        // 立刻应用帧率/码率上限（不必等 CONNECTED，避免开头几秒按屏幕刷新率编码导致卡顿）
        main.post { applySenderParams(peerId) }
        // 系统声音：与画面同流，接收页 <video> 同时拿到 audio 轨
        audioTrack?.let { pc.addTrack(it, listOf(STREAM_ID)) }
        // 指定编码（仅影响 offer，不影响其他会话）
        applyCodecPreference(pc)

        pc.createOffer(object : SdpObserver {
            override fun onCreateSuccess(desc: SessionDescription) {
                pc.setLocalDescription(object : SdpObserver {
                    override fun onSetSuccess() {
                        logOfferedVideoCodecs(pc.localDescription?.description ?: "")
                        signaling?.send(
                            "rtc.offer",
                            JSONObject().put("to", peerId).put("sdp", pc.localDescription.description),
                        )
                    }

                    override fun onSetFailure(error: String?) = log("setLocal 失败: $error")
                    override fun onCreateSuccess(p0: SessionDescription?) {}
                    override fun onCreateFailure(p0: String?) {}
                }, desc)
            }

            override fun onCreateFailure(error: String?) = log("createOffer 失败: $error")
            override fun onSetSuccess() {}
            override fun onSetFailure(error: String?) {}
        }, MediaConstraints())
        log("已向 $peerId 发起 offer")
    }

    private fun networkMode(): String =
        appCtx?.let { prefs(it).getString("networkMode", "lan") } ?: "lan"

    private fun usageMode(): String =
        appCtx?.let { prefs(it).getString("usageMode", "watch") } ?: "watch"

    /** 按使用模式 + 网络场景给观看端建议的缓冲（ms） */
    private fun presetPlayoutMs(): Int {
        return if (usageMode() == "control") {
            if (networkMode() == "wan") 220 else 120
        } else {
            if (networkMode() == "wan") 2500 else 1500
        }
    }

    /** 通过 meta 通道告诉 Web/Windows 接收端本次建议的 jitter buffer、网络场景和使用模式 */
    private fun sendPlayoutHint(peerId: String) {
        val ch = channels[peerId]?.get("meta") ?: return
        if (ch.state() != DataChannel.State.OPEN) return
        sendOn(
            ch,
            JSONObject()
                .put("ch", "meta")
                .put("t", "playout")
                .put("bufferMs", presetPlayoutMs())
                .put("mode", networkMode())
                .put("usage", usageMode())
                .toString(),
        )
    }

    /** 设置页修改体验模式/网络场景/使用模式/手动参数后，立即重新应用并推送 */
    fun refreshPlayoutHints() {
        main.post {
            for (peerId in senders.keys.toList()) applySenderParams(peerId)
            for (peerId in channels.keys.toList()) sendPlayoutHint(peerId)
        }
    }

    private fun closePc(peerId: String) {
        pcs.remove(peerId)?.let { runCatching { it.close() } }
        senders.remove(peerId)
        channels.remove(peerId)?.values?.forEach { runCatching { it.close() } }
        fileReceivers.remove(peerId)?.close()
        fileSenders.remove(peerId)
        fileUploadPending.remove(peerId)
        fileUploadGranted.remove(peerId)
        for (key in outgoingFileStatuses.keys.toList()) {
            if (outgoingFileStatuses[key]?.targetId == peerId) outgoingFileStatuses.remove(key)
        }
        lastBytes.remove(peerId)
        pendingIce.remove(peerId)
    }

    /**
     * 编码参数调优（流畅度关键）：
     * - maxFramerate=30：不让编码器去追高刷屏的 90/120fps；
     * - maxBitrate：给 1080p 一个合理上限，避免 BWE 冲太高后丢包/抖动；
     * - MAINTAIN_FRAMERATE：带宽/CPU 不足时优先降分辨率保帧率（画面顺滑，而不是掉帧）。
     */
    private fun applySenderParams(peerId: String) {
        val sender = senders[peerId] ?: return
        val ctx = appCtx ?: return
        val q = quality(ctx)
        try {
            val params = sender.parameters ?: return
            val degrade = if (usageMode() == "control") {
                // 控制模式优先保帧率：宁可分辨率降，也不要卡操作
                org.webrtc.RtpParameters.DegradationPreference.MAINTAIN_FRAMERATE
            } else {
                when (prefs(ctx).getString("castDegradation", "framerate")) {
                    "resolution" -> org.webrtc.RtpParameters.DegradationPreference.MAINTAIN_RESOLUTION
                    "balanced" -> org.webrtc.RtpParameters.DegradationPreference.BALANCED
                    else -> org.webrtc.RtpParameters.DegradationPreference.MAINTAIN_FRAMERATE
                }
            }
            params.degradationPreference = degrade
            for (enc in params.encodings) {
                enc.maxFramerate = q.fps
                enc.maxBitrateBps = q.maxKbps * 1000
                // 码率下限取上限的 ~8%：既不会一抖动就糊，也不会把 BWE 顶死导致排队丢包
                enc.minBitrateBps = maxOf(600_000, q.maxKbps * 80)
                enc.networkPriority = 1
            }
            val ok = sender.setParameters(params)
            log(
                if (ok) "[$peerId] 编码参数：${q.fps}fps / 上限 ${q.maxKbps}kbps / 下限 ${maxOf(600, q.maxKbps * 80 / 1000)}kbps"
                else "[$peerId] 编码参数被拒绝（继续使用默认值）",
            )
        } catch (t: Throwable) {
            log("[$peerId] 编码参数设置失败: ${t.message}")
        }
    }

    /** 编码能力里的编解码名（libwebrtc 的 name 有时为空，用 mimeType 兜底） */
    private fun codecNameOf(c: org.webrtc.RtpCapabilities.CodecCapability?): String {
        if (c == null) return ""
        val n = c.name
        if (!n.isNullOrBlank()) return n
        return (c.mimeType ?: "").substringAfter("/", "")
    }

    private fun codecMatches(c: org.webrtc.RtpCapabilities.CodecCapability, want: String): Boolean {
        if (codecNameOf(c).equals(want, ignoreCase = true)) return true
        return (c.mimeType ?: "").endsWith("/$want", ignoreCase = true)
    }

    /**
     * 把所选视频编码排到 offer 最前面（不是删掉其它编码）。
     *
     * 为什么是"重排"而不是"只保留"：
     * - 只保留 H.264 会把 RTX（丢包重传）一起删掉，弱网时卡顿更明显；
     * - 保留完整列表，对端不支持时还能自动回退，不会直接失败；
     * - 排在最前面时，浏览器/对端会优先选它（已实测 Chrome：H.264 排第一 → 协商 H.264）。
     *
     * auto 也优先 H.264（硬件编码、同码率比 VP8 清晰）；本机没有 H.264 编码器时自然回落 VP8。
     */
    private fun applyCodecPreference(pc: PeerConnection) {
        val ctx = appCtx ?: return
        val want = when (prefs(ctx).getString("castCodec", "auto")) {
            "h264", "auto" -> "H264"
            "vp8" -> "VP8"
            "vp9" -> "VP9"
            "av1" -> "AV1"
            else -> "H264"
        }
        val caps = runCatching {
            factory?.getRtpSenderCapabilities(org.webrtc.MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO)
        }.getOrNull()
        if (caps == null) {
            log("读取本机编码能力失败，${want} 设置未生效（继续系统默认选择）")
            return
        }
        val all = caps.codecs ?: emptyList()
        val available = all.map { codecNameOf(it) }.filter { it.isNotBlank() }.distinct()
        val selected = all.filter { codecMatches(it, want) }
        if (selected.isEmpty()) {
            log("本机编码器不支持 $want（可用：${available.joinToString("/")}），已回退系统默认")
            return
        }
        // 所选编码放最前，其余保持原顺序 —— 既优先所选，又保留 RTX/重传与回退能力
        val rest = all.filter { !codecMatches(it, want) }
        val ordered = selected + rest
        var applied = 0
        for (t in pc.getTransceivers()) {
            if (t.isStopped) continue
            val isVideo = t.mediaType == org.webrtc.MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO ||
                runCatching { t.sender?.track()?.kind() == "video" }.getOrDefault(false)
            if (!isVideo) continue
            val r = runCatching { t.setCodecPreferences(ordered) }
            if (r.isSuccess) applied++ else log("设置编码偏好失败：${r.exceptionOrNull()?.message}")
        }
        if (applied == 0) log("没有可应用编码偏好的视频通道，$want 设置未生效")
        else log("已优先使用视频编码 $want（应用到 $applied 条视频通道；重新投屏后生效）")
    }

    /** 从本地 offer SDP 里解析实际发出的视频编码（payload type → 编码名），用于定位编码选择是否真的生效 */
    private fun logOfferedVideoCodecs(sdp: String) {
        val rtpmap = mutableMapOf<String, String>()
        var inVideo = false
        val payloads = mutableListOf<String>()
        for (raw in sdp.split("\r\n", "\n")) {
            val line = raw.trim()
            if (line.startsWith("m=")) {
                inVideo = line.startsWith("m=video")
                if (inVideo) {
                    payloads.clear()
                    payloads += line.substringAfter("RTP/AVP ").substringAfter("RTP/SAVPF ").trim().split(" ").filter { it.isNotBlank() }
                }
                continue
            }
            if (!inVideo) continue
            if (line.startsWith("a=rtpmap:")) {
                val body = line.removePrefix("a=rtpmap:")
                val pt = body.substringBefore(" ")
                val enc = body.substringAfter(" ").substringBefore("/")
                rtpmap[pt] = enc
            }
        }
        if (payloads.isEmpty()) return
        val names = payloads.mapNotNull { pt -> rtpmap[pt]?.let { "$pt=$it" } }
        if (names.isNotEmpty()) log("offer 视频编码：${names.joinToString(" ")}")
    }

    /** answer 就绪后补投此前缓存的远端候选 */
    private fun flushPendingIce(peerId: String, pc: PeerConnection) {
        val queued = pendingIce.remove(peerId) ?: return
        for (c in queued) pc.addIceCandidate(c)
        if (queued.isNotEmpty()) log("[$peerId] 已补投 ${queued.size} 条远端候选")
    }

    private fun pcObserver(peerId: String): PeerConnection.Observer =
        object : PeerConnection.Observer {
            override fun onIceCandidate(candidate: IceCandidate) {
                signaling?.send(
                    "rtc.candidate",
                    JSONObject()
                        .put("to", peerId)
                        .put("candidate", candidate.sdp)
                        .put("sdpMid", candidate.sdpMid)
                        .put("sdpMLineIndex", candidate.sdpMLineIndex),
                )
            }

            override fun onConnectionChange(newState: PeerConnection.PeerConnectionState) {
                log("[$peerId] 连接状态 $newState")
                // 会话地图为主线程约束：统一切回主线程处理
                main.post {
                    when (newState) {
                        PeerConnection.PeerConnectionState.CONNECTED -> {
                            relayRequested.remove(peerId)
                            applySenderParams(peerId)
                            sendPlayoutHint(peerId)
                        }

                        PeerConnection.PeerConnectionState.FAILED -> {
                            if (!running || !pcs.containsKey(peerId)) return@post
                            if (!turnAvailable && relayRequested.contains(peerId)) {
                                // 未配置 TURN 时只重建一次，避免 P2P 持续失败导致无限重建
                                log("[$peerId] 打洞失败且未配置跨网中继，已停止自动重建")
                                return@post
                            }
                            relayRequested.add(peerId)
                            signaling?.send("relay.assign", JSONObject())
                            closePc(peerId)
                            createPcAndOffer(peerId)
                        }

                        else -> Unit
                    }
                }
            }

            override fun onSignalingChange(state: PeerConnection.SignalingState?) {}
            override fun onIceConnectionChange(state: PeerConnection.IceConnectionState?) {}
            override fun onIceConnectionReceivingChange(receiving: Boolean) {}
            override fun onIceGatheringChange(state: PeerConnection.IceGatheringState?) {}
            override fun onIceCandidateError(error: IceCandidateErrorEvent?) {}
            override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>?) {}
            override fun onAddStream(stream: MediaStream?) {}
            override fun onRemoveStream(stream: MediaStream?) {}
            override fun onDataChannel(channel: DataChannel?) {}
            override fun onRenegotiationNeeded() {}
            override fun onSelectedCandidatePairChanged(event: CandidatePairChangeEvent?) {}
            override fun onTrack(transceiver: RtpTransceiver?) {}
            override fun onAddTrack(receiver: RtpReceiver?, mediaStreams: Array<out MediaStream>?) {}
        }

    private fun registerChannel(peerId: String, label: String, ch: DataChannel) {
        channels.getOrPut(peerId) { mutableMapOf() }[label] = ch
        ch.registerObserver(object : DataChannel.Observer {
            override fun onBufferedAmountChange(previousAmount: Long) {}
            override fun onStateChange() {
                log("[$peerId] 通道 $label → ${ch.state()}")
                // meta 通道刚打开时补推一次观看端缓冲建议（连接状态可能早于通道打开）
                if (label == "meta" && ch.state() == DataChannel.State.OPEN) sendPlayoutHint(peerId)
            }

            override fun onMessage(buffer: DataChannel.Buffer) {
                if (label == "file") {
                    if (buffer.binary) {
                        fileReceiver(peerId)?.onBinary(buffer.data)
                    } else {
                        val bytes = ByteArray(buffer.data.remaining())
                        buffer.data.get(bytes)
                        val text = String(bytes)
                        // 先交给「本端发出的文件」处理 meta_ack/received/downloaded/abort
                        if (fileSenders[peerId]?.onText(text) == true) return
                        fileReceiver(peerId)?.onText(text)
                    }
                    return
                }
                if (buffer.binary) return
                val bytes = ByteArray(buffer.data.remaining())
                buffer.data.get(bytes)
                val text = String(bytes)
                if (label == "ctrl") ControlInjector.onFrame(text)
            }
        })
    }

    /** 每个观看端一个接收器：回执要发回它自己的 file 通道 */
    private fun fileReceiver(peerId: String): FileReceiver? {
        fileReceivers[peerId]?.let { return it }
        val ctx = appCtx ?: return null
        val fromName = viewers[peerId]?.optString("deviceName") ?: "观看端"
        val created = FileReceiver(
            ctx,
            { text -> channels[peerId]?.get("file")?.let { sendOn(it, text) } },
            { line -> log("[$peerId] $line") },
            allowUpload = { fileUploadGranted.contains(peerId) },
            onSaved = { name, location, uri ->
                receivedFileInfos.add(0, ReceivedFileInfo(name, location, uri, peerId, System.currentTimeMillis()))
                if (receivedFileInfos.size > 50) receivedFileInfos.removeAt(receivedFileInfos.lastIndex)
                log("[$peerId] 已保存 $name：$location")
                CastOverlay.showFileNotice(ctx, "已收到「$fromName」的文件：$name")
                ScreenShareService.notifyFileReceived(name, fromName)
            },
            onStarted = { name ->
                CastOverlay.showFileNotice(ctx, "「$fromName」正在发送文件：$name")
                ScreenShareService.notifyFileStarted(name, fromName)
            },
        )
        fileReceivers[peerId] = created
        return created
    }

    /** 画质受限原因（cpu / bandwidth / other / none），变化时写日志，用于判断卡顿来源 */
    private var lastLimitReason = ""

    /** 自适应降分辨率系数（1.0 = 不降；网络/编码吃紧时逐步降到 0.6） */
    private var autoScale = 1f
    private var limitStreak = 0
    private var healthyTicks = 0
    private var lastNetInfo = ""
    private var lastNetLogAt = 0L
    private var lastRemoteLost = 0L
    /** 上一次实际协商到的视频编码，变化时打日志（用来确认 H.264 是否真的生效） */
    private var lastCodecName = ""

    /** 编码输出尺寸/目标码率变化时写日志，便于判断"糊"是分辨率掉了还是码率不够 */
    private var lastEncInfo = ""

    private fun maybeLogEncodeInfo(w: Int, h: Int, targetBps: Long, fps: Int) {
        if (w <= 0 || h <= 0) return
        val kbps = if (targetBps > 0) targetBps / 1000 else 0
        val capFps = appCtx?.let { effectiveFps(it) } ?: 0
        val info = "${w}x${h}@${if (kbps > 0) "${kbps}kbps" else "?"} ${fps}fps"
        if (info == lastEncInfo) return
        lastEncInfo = info
        log(
            "编码输出：$info（采集 ${captureW}x${captureH}，上限 ${capFps}fps）" +
                if (kbps in 1..1500) "· 码率偏低，大屏会发虚，可换「超清」或改用 5GHz Wi-Fi" else "",
        )
    }

    private fun reportLimitation(reason: String) {
        if (reason.isEmpty()) return
        if (reason != lastLimitReason) {
            lastLimitReason = reason
            when (reason) {
                "cpu" -> log("画质受限：手机编码跟不上（CPU），正在尝试自动降低帧率")
                "bandwidth" -> log("画质受限：网络带宽不足（bandwidth），建议靠近路由器或用 5GHz Wi-Fi")
                "none" -> log("画质受限解除，编码恢复正常")
            }
        }
        if (reason == "none") {
            limitStreak = 0
            return
        }
        limitStreak++
        // 只对 CPU 做一次「降帧率」处理：连续 6 秒编码跟不上就把上限降到 30fps。
        // 不再自动改采集分辨率 —— 重建 VirtualDisplay 会强制关键帧、造成明显卡顿，
        // 分辨率的自适应交给 WebRTC（MAINTAIN_FRAMERATE）更平滑。
        if (reason == "cpu" && limitStreak >= 6 && runtimeFpsCap == 0) {
            val ctx = appCtx
            if (ctx != null && configuredFps(ctx) > 30) {
                runtimeFpsCap = 30
                limitStreak = 0
                log("持续编码压力，自动把帧率上限降到 30fps（优先保证不卡；重新开始投屏可恢复）")
                main.post {
                    if (!running) return@post
                    val q = quality(ctx)
                    runCatching { videoSource?.adaptOutputFormat(captureW, captureH, q.fps) }
                    for (id in senders.keys.toList()) applySenderParams(id)
                }
            }
        }
        // 带宽不足：交给 WebRTC 自适应（保持帧率、降编码分辨率），这里只提示一次。
        if (reason == "bandwidth" && limitStreak == 6) {
            log("带宽不足：已交给自适应降低编码分辨率（保持帧率）；若持续卡顿请改用 5GHz Wi-Fi 或有线")
        }
    }

    /** 每 10 秒打印一次网络质量（丢包/NACK/PLI/抖动），用来区分"手机编码不行"还是"Wi-Fi 丢包" */
    private fun maybeLogNetwork(nack: Long, pli: Long, remoteLost: Long, jitterSec: Double) {
        val now = System.currentTimeMillis()
        if (now - lastNetLogAt < 10_000) return
        lastNetLogAt = now
        val lostDelta = if (remoteLost >= lastRemoteLost) remoteLost - lastRemoteLost else remoteLost
        lastRemoteLost = remoteLost
        val jitterMs = (jitterSec * 1000).toInt()
        val info = "nack=$nack pli=$pli lost=${lostDelta}/10s jitter=${jitterMs}ms"
        if (info == lastNetInfo) return
        lastNetInfo = info
        val bad = lostDelta > 100 || jitterMs > 80
        log("网络质量：$info" + if (bad) "（丢包/抖动偏高，建议用 5GHz Wi-Fi 或靠近路由器）" else "")
    }

    private fun sendOn(ch: DataChannel, text: String): Boolean {
        if (ch.state() != DataChannel.State.OPEN) return false
        val buf = ByteBuffer.wrap(text.toByteArray())
        return ch.send(DataChannel.Buffer(buf, false))
    }

    private fun sendBinary(ch: DataChannel, buf: ByteBuffer): Boolean {
        if (ch.state() != DataChannel.State.OPEN) return false
        return ch.send(DataChannel.Buffer(buf, true))
    }

    // ---------- 统计与延迟采样（每 1s） ----------

    fun onTick() {
        if (!running) return
        checkCaptureSize()
        maintainOverlay()
        statTick = System.currentTimeMillis()
        // meta 通道发延迟采样（接收页计算端到端延迟）
        val sample = JSONObject().put("ch", "meta").put("t", "latency.sample").put("captureTs", System.currentTimeMillis()).toString()
        for ((peerId, map) in channels) map["meta"]?.let { sendOn(it, sample) }
        // meta 不可靠：每 2 秒重发一次缓冲/网络场景，避免单次丢包后观看端一直用默认值
        playoutTick++
        if (playoutTick % 2 == 0) {
            for (peerId in channels.keys.toList()) sendPlayoutHint(peerId)
        }

        // 取第一个观看端做实时统计（多观看端时以首个为准，避免多个回调互相覆盖）
        val entry = pcs.entries.firstOrNull() ?: return
        val (peerId, pc) = entry
        pc.getStats { report: RTCStatsReport ->
            val stats = report.statsMap
            val codecMap = mutableMapOf<String, String>()
            for (s in stats.values) {
                if (s.type == "codec") {
                    codecMap[s.id] = (s.members["mimeType"] as? String) ?: ""
                }
            }
            var bytes = 0L
            var fps = 0
            var codecId = ""
            var rtt = 0
            var limitReason = ""
            var encW = 0
            var encH = 0
            var targetBps = 0L
            var nackCount = 0L
            var pliCount = 0L
            var remoteLost = 0L
            var remoteJitter = 0.0
            for (s in stats.values) {
                val m = s.members
                when (s.type) {
                    "outbound-rtp" -> {
                        val kind = m["kind"] as? String ?: m["mediaType"] as? String
                        if (kind == "video") {
                            bytes = (m["bytesSent"] as? Number)?.toLong() ?: 0L
                            fps = (m["framesPerSecond"] as? Number)?.toInt() ?: 0
                            codecId = m["codecId"] as? String ?: codecId
                            limitReason = (m["qualityLimitationReason"] as? String) ?: ""
                            encW = (m["frameWidth"] as? Number)?.toInt() ?: encW
                            encH = (m["frameHeight"] as? Number)?.toInt() ?: encH
                            targetBps = (m["targetBitrate"] as? Number)?.toLong() ?: targetBps
                            nackCount = (m["nackCount"] as? Number)?.toLong() ?: nackCount
                            pliCount = (m["pliCount"] as? Number)?.toLong() ?: pliCount
                        }
                    }

                    "remote-inbound-rtp" -> {
                        remoteLost = (m["packetsLost"] as? Number)?.toLong() ?: remoteLost
                        remoteJitter = (m["jitter"] as? Number)?.toDouble() ?: remoteJitter
                    }

                    "candidate-pair" -> {
                        if (m["state"] == "succeeded") {
                            val r = (m["currentRoundTripTime"] as? Number)?.toDouble()
                            if (r != null) rtt = maxOf(rtt, (r * 1000).toInt())
                        }
                    }
                }
            }
            reportLimitation(limitReason)
            maybeLogEncodeInfo(encW, encH, targetBps, fps)
            maybeLogNetwork(nackCount, pliCount, remoteLost, remoteJitter)
            val codecName = (codecMap[codecId] ?: "").substringAfter("/")
            if (codecName.isNotEmpty() && codecName != lastCodecName) {
                lastCodecName = codecName
                log("实际协商视频编码：${codecName.uppercase()}（设置里选的编码若与这里不同，说明本机/对端不支持所选编码）")
            }
            val now = System.currentTimeMillis()
            val prev = lastBytes[peerId]
            var kbps = 0
            if (prev != null && now > prev.second && bytes >= prev.first) {
                kbps = ((bytes - prev.first) * 8 / (now - prev.second)).toInt()
            }
            lastBytes[peerId] = bytes to now

            main.post { listener?.onStats(kbps, fps, rtt, codecName) }
            signaling?.send(
                "stats.report",
                JSONObject()
                    .put("stage", "encode")
                    .put("rttMs", rtt)
                    .put("lossPct", 0)
                    .put("bitrateKbps", kbps)
                    .put("fps", fps)
                    .put("e2eLatencyMs", 0),
            )
        }
    }

    // ---------- 文件传输面板 API ----------

    private fun queryFileMeta(uri: Uri): Triple<String, Long, String>? {
        val ctx = appCtx ?: return null
        val resolver = ctx.contentResolver
        var name = uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() } ?: "文件"
        var size = -1L
        runCatching {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    c.getString(0)?.takeIf { it.isNotBlank() }?.let { name = it }
                    if (!c.isNull(1)) size = c.getLong(1)
                }
            }
        }
        if (size < 0) {
            // 少数文件提供方不返回 SIZE：先复制到缓存确认大小（发送前不会整份读进内存）
            val probe = File(ctx.cacheDir, "send_probe_${System.currentTimeMillis()}")
            runCatching {
                resolver.openInputStream(uri)?.use { input ->
                    probe.outputStream().use { output -> input.copyTo(output) }
                }
                size = probe.length()
            }
            probe.delete()
        }
        if (size <= 0) return null
        val mime = resolver.getType(uri) ?: "application/octet-stream"
        return Triple(name, size, mime)
    }

    /** 房主把手机上的文件发给选中的观看端；返回 null 表示已开始 */
    @Synchronized
    fun sendFileToViewers(uri: Uri, peerIds: List<String>): String? {
        if (!running) return "请先开始投屏"
        val ctx = appCtx ?: return "投屏未运行"
        val meta = queryFileMeta(uri) ?: return "无法读取文件（可能没有访问权限）"
        val targets = peerIds.distinct().filter { viewers.containsKey(it) }
        if (targets.isEmpty()) return "请至少选择一个观看端"
        var started = 0
        for (peerId in targets) {
            if (fileSenders[peerId]?.active == true) continue
            val ch = channels[peerId]?.get("file") ?: continue
            if (ch.state() != DataChannel.State.OPEN) continue
            val targetName = viewers[peerId]?.optString("deviceName") ?: peerId
            val fileId = "and_${System.currentTimeMillis().toString(36)}_${peerId.takeLast(6)}"
            val key = "$peerId:$fileId"
            outgoingFileStatuses[key] = OutgoingFileStatus(fileId, meta.first, peerId, targetName, "waiting", 0, null)
            val sender = FileSender(
                ctx,
                { line -> log("[$peerId] $line") },
                { text -> sendOn(ch, text) },
                { buf -> sendBinary(ch, buf) },
                { ch.bufferedAmount() },
                { state, progress, error ->
                    outgoingFileStatuses[key] = OutgoingFileStatus(fileId, meta.first, peerId, targetName, state, progress, error)
                },
                if (networkMode() == "lan" || usageMode() == "control") 256 * 1024L else 1024 * 1024L,
            )
            fileSenders[peerId] = sender
            fileSendExecutor.execute { sender.send(uri, meta.first, meta.second, meta.third, fileId) }
            started++
        }
        return if (started == 0) "观看端文件通道未就绪，或已有文件正在发送" else null
    }

    fun fileStatusList(): List<OutgoingFileStatus> = outgoingFileStatuses.values.toList()

    fun cancelOutgoingFile(targetId: String, fileId: String) {
        fileSenders[targetId]?.let { if (it.matches(fileId)) it.cancel() }
    }

    fun remindOutgoingFile(targetId: String, fileId: String): Boolean {
        return fileSenders[targetId]?.let { if (it.matches(fileId)) it.remind() else false } ?: false
    }

    fun receivedFileList(): List<ReceivedFileInfo> = receivedFileInfos.toList()

    /** 把观看端上传的文件转发给其他观看端 */
    fun sendReceivedFileToViewers(file: ReceivedFileInfo, peerIds: List<String>): String? {
        val uri = file.uri?.takeIf { it.isNotBlank() }?.let { Uri.parse(it) }
            ?: return "找不到原文件（可能已被删除或移动）"
        return sendFileToViewers(uri, peerIds)
    }

    /** none / pending / granted */
    fun fileUploadState(deviceId: String): String = when {
        fileUploadGranted.contains(deviceId) -> "granted"
        fileUploadPending.contains(deviceId) -> "pending"
        else -> "none"
    }

    fun respondFileUpload(deviceId: String, grant: Boolean) {
        signaling?.send(
            if (grant) "ctrl.grant" else "ctrl.revoke",
            JSONObject().put("to", deviceId).put("scope", "file"),
        )
        fileUploadPending.remove(deviceId)
        if (grant) fileUploadGranted.add(deviceId) else fileUploadGranted.remove(deviceId)
        log(if (grant) "已允许 $deviceId 上传文件" else "已拒绝/收回 $deviceId 的上传权限")
    }

    fun bindContext(ctx: Context) {
        appCtx = ctx.applicationContext
    }

    /** 是否存在可重新加入的房间（断线/服务被系统回收后保留） */
    fun hasSavedRoom(): Boolean {
        val ctx = appCtx ?: return false
        val p = prefs(ctx)
        return p.getString("activeRoomCode", "").orEmpty().isNotEmpty() &&
            p.getString("activeQrToken", "").orEmpty().isNotEmpty()
    }

    fun savedRoomCode(): String = appCtx?.let { prefs(it).getString("activeRoomCode", "").orEmpty() }.orEmpty()

    fun savedQrToken(): String = appCtx?.let { prefs(it).getString("activeQrToken", "").orEmpty() }.orEmpty()

    fun savedHost(): String = appCtx?.let { prefs(it).getString("activeHost", "").orEmpty() }.orEmpty()

    fun savedReceiverUrl(): String =
        appCtx?.let { prefs(it).getString("activeReceiver", "").orEmpty() }.orEmpty()

    fun savedSystemAudio(): Boolean =
        appCtx?.let { prefs(it).getBoolean("activeSystemAudio", false) } ?: false

    fun savedRoomMode(): String =
        appCtx?.let { prefs(it).getString("activeRoomMode", "open").orEmpty() }.orEmpty().ifEmpty { "open" }

    fun savedRoomPassword(): String =
        appCtx?.let { prefs(it).getString("activeRoomPassword", "").orEmpty() }.orEmpty()

    fun savedLink(): String = appCtx?.let { prefs(it).getString("activeLink", "").orEmpty() }.orEmpty()

    fun savedRoomCreatedAt(): Long = appCtx?.let { prefs(it).getLong("activeRoomCreatedAt", 0L) } ?: 0L

    /** 用户明确「停止投屏」：彻底忘记房间，不再提供重新加入 */
    fun forgetRoom() {
        appCtx?.let { clearSavedRoom(it) }
        roomCode = ""
        roomQrToken = ""
        roomCreatedAt = 0L
        rejoinQrToken = ""
        linkUrl = ""
    }

    fun isRunning(): Boolean = running
    fun roomCode(): String = roomCode
    fun signalStatus(): String = lastSignalStatus
    fun roomCreatedAt(): Long = roomCreatedAt
    fun linkUrl(): String = linkUrl
    fun danmakuEnabled(): Boolean = danmakuEnabled
}
