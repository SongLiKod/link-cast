package app.linkcast.cast

import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.Looper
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

    interface Listener {
        fun onSignalStatus(status: String)
        fun onRoomReady(roomCode: String, link: String)
        fun onRoomClosed(reason: String)
        fun onViewersChanged(count: Int)
        fun onStats(bitrateKbps: Int, fps: Int, rttMs: Int, codec: String)
        fun onCtrlRequest(fromId: String, fromName: String)
        fun onDanmaku(fromName: String, text: String)
        fun onDanmakuEnabled(enabled: Boolean)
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
    private val fileReceivers = mutableMapOf<String, FileReceiver>()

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
    private var danmakuEnabled = true
    private var roomCode = ""
    private var roomQrToken = ""
    private var linkUrl = ""
    private var joinedOnce = false
    private var rejoinPending = false
    private var running = false

    private val pcs = mutableMapOf<String, PeerConnection>()
    private val channels = mutableMapOf<String, MutableMap<String, DataChannel>>()
    private val viewers = mutableMapOf<String, JSONObject>()
    private val lastBytes = mutableMapOf<String, Pair<Long, Long>>() // peerId → (bytes, ts)
    private val iceServers = mutableListOf<PeerConnection.IceServer>()
    private var statTick = 0L

    /** 远端候选先于 answer 到达时暂存，setRemoteDescription 成功后补投（§5.6 双向 trickle） */
    private val pendingIce = mutableMapOf<String, MutableList<IceCandidate>>()

    /** P2P 失败→申请中继的去重：无 TURN 配置时只重建一次，避免无限重建循环 */
    private val relayRequested = mutableSetOf<String>()
    private var turnAvailable = false

    /** 当前采集分辨率（横竖屏切换时驱动 changeCaptureFormat） */
    private var captureW = 0
    private var captureH = 0
    private var pendingCaptureW = 0
    private var pendingCaptureH = 0
    private var stableSizeTicks = 0

    // ---------- 采集画面自检：本机悬浮提示的 FLAG_SECURE 可能让整屏采集变黑 ----------
    private var probeStartAt = 0L
    private var lastProbeAt = 0L
    private var blackProbes = 0
    private var probeStopped = false

    private val probeSink = org.webrtc.VideoSink { frame -> probeCaptureFrame(frame) }

    private fun probeCaptureFrame(frame: VideoFrame) {
        if (probeStopped) return
        val now = System.currentTimeMillis()
        if (probeStartAt == 0L) probeStartAt = now
        // 只在开始投屏后的前 30 秒自检（若是遮挡导致的黑屏会立刻出现），避免长期占用开销
        if (now - probeStartAt > 30_000) {
            probeStopped = true
            return
        }
        if (now - lastProbeAt < 2500) return
        lastProbeAt = now

        val mean = runCatching { meanLuma(frame) }.getOrNull() ?: return
        if (mean <= 4) {
            blackProbes++
            if (blackProbes >= 3 && !probeStopped) {
                probeStopped = true
                appCtx?.let { CastOverlay.disableByProbe(it) }
            }
        } else {
            blackProbes = 0
        }
    }

    /** 稀疏采样 Y 分量求平均亮度（0=全黑） */
    private fun meanLuma(frame: VideoFrame): Int? {
        val src = frame.buffer
        val i420: VideoFrame.I420Buffer = if (src is VideoFrame.I420Buffer) src else src.toI420() ?: return null
        try {
            val w = i420.width
            val h = i420.height
            if (w <= 0 || h <= 0) return null
            val stride = i420.strideY
            val y = i420.dataY
            val stepX = maxOf(1, w / 24)
            val stepY = maxOf(1, h / 24)
            var sum = 0L
            var n = 0
            var yy = 0
            while (yy < h) {
                var xx = 0
                while (xx < w) {
                    sum += (y.get(yy * stride + xx).toInt() and 0xFF).toLong()
                    n++
                    xx += stepX
                }
                yy += stepY
            }
            return if (n == 0) null else (sum / n).toInt()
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
    ) {
        if (running) return
        running = true
        appCtx = ctx.applicationContext
        hostIp = host
        deviceName = name
        receiverBase = receiverUrl.trim()
        desiredRoomCode = roomCodeInput.trim()
        danmakuEnabled = true
        joinedOnce = false
        rejoinPending = false
        roomCode = ""
        roomQrToken = ""
        linkUrl = ""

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
            screenCapturer.startCapture(w, h, 30)
            projection = screenCapturer.mediaProjection
            SystemAudioCapture.configure(projection, wantSystemAudio)
            videoTrack = factory!!.createVideoTrack("screen", videoSource)
            videoTrack!!.setEnabled(true)
            runCatching { videoTrack!!.addSink(probeSink) }
            probeStartAt = System.currentTimeMillis()
            lastProbeAt = 0L
            blackProbes = 0
            probeStopped = false
            log("采集已启动 ${w}x${h}@30fps")
        } catch (e: Exception) {
            log("屏幕采集失败: ${e.message}")
            stopInternal(leaveRoom = false, stopProjection = true)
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
                log("系统停止了屏幕采集")
                stopInternal(leaveRoom = true, stopProjection = false)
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

    /** 采集失败/房间结束/用户停止时，结束后台服务与悬浮提示 */
    private fun stopShareService() {
        val ctx = appCtx ?: return
        runCatching { ctx.stopService(Intent(ctx, ScreenShareService::class.java)) }
    }

    private fun stopInternal(leaveRoom: Boolean, stopProjection: Boolean) {
        running = false
        main.removeCallbacks(tickRunnable)
        if (leaveRoom) signaling?.send("room.leave", JSONObject().put("reason", "hangup"))
        for ((_, pc) in pcs) runCatching { pc.close() }
        pcs.clear()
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
        runCatching { videoTrack?.removeSink(probeSink) }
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
        runCatching { signaling?.close() }
        signaling = null
        if (stopProjection) runCatching { projection?.stop() }
        projection = null
        runCatching { factory?.dispose() }
        factory = null
        SystemAudioCapture.shutdown()
        runCatching { eglBase?.release() }
        eglBase = null
        roomCode = ""
        roomQrToken = ""
        desiredRoomCode = ""
        danmakuEnabled = true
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

    /** 采集分辨率：取当前显示尺寸，长边封顶 1920（1080p 免费档，§6.3） */
    private fun computeCaptureSize(ctx: Context): Pair<Int, Int> {
        val dm = ctx.resources.displayMetrics
        var w = dm.widthPixels and 1.inv()
        var h = dm.heightPixels and 1.inv()
        val longSide = maxOf(w, h)
        if (longSide > 1920) {
            val scale = 1920f / longSide
            w = (w * scale).toInt() and 1.inv()
            h = (h * scale).toInt() and 1.inv()
        }
        if (w <= 0) w = 720
        if (h <= 0) h = 1280
        return w to h
    }

    /**
     * 横竖屏/分屏导致显示尺寸变化时调整采集格式（§7.3.2 旋转、§9.3 A-05）。
     * 每秒随统计 tick 检查一次，避免依赖配置回调在后台进程的可达性。
     */
    private fun checkCaptureSize() {
        val ctx = appCtx ?: return
        if (!running || capturer == null) return
        val (w, h) = computeCaptureSize(ctx)
        if (w == captureW && h == captureH) {
            stableSizeTicks = 0
            return
        }
        // 视频全屏/横竖屏切换时 displayMetrics 会短暂抖动，连续两秒稳定后再改，
        // 避免反复 changeCaptureFormat 导致画面中断。
        if (w != pendingCaptureW || h != pendingCaptureH) {
            pendingCaptureW = w
            pendingCaptureH = h
            stableSizeTicks = 1
            return
        }
        stableSizeTicks++
        if (stableSizeTicks < 2) return
        try {
            capturer?.changeCaptureFormat(w, h, 30)
            captureW = w
            captureH = h
            stableSizeTicks = 0
            log("屏幕方向变化，采集分辨率调整为 ${w}x${h}")
        } catch (e: Exception) {
            stableSizeTicks = 0
            log("采集分辨率调整失败（保持原分辨率）: ${e.message}")
        }
    }

    private fun initFactory(ctx: Context) {
        WebRtcCore.ensure(ctx)
        eglBase = EglBase.create()
        // H.264 只开放 baseline/CBP（关闭 High profile）：部分机型的硬件解码器
        // 不接受 High profile，会表现为"已连接但一直黑屏"。baseline 全平台可解。
        val encoder = DefaultVideoEncoderFactory(eglBase!!.eglBaseContext, true, false)
        val decoder = DefaultVideoDecoderFactory(eglBase!!.eglBaseContext)
        val builder = PeerConnectionFactory.builder()
            .setVideoEncoderFactory(encoder)
            .setVideoDecoderFactory(decoder)
        if (wantSystemAudio) {
            // 自建 ADM：在录音线程进读循环前把麦克风 AudioRecord 换成回放捕获实例
            builder.setAudioDeviceModule(SystemAudioCapture.createDeviceModule(ctx))
        }
        factory = builder.createPeerConnectionFactory()
        if (wantSystemAudio) {
            audioSource = factory!!.createAudioSource(MediaConstraints())
            audioTrack = factory!!.createAudioTrack("audio", audioSource)
            audioTrack!!.setEnabled(true)
        }
    }

    // ---------- 信令 ----------

    private fun connectSignaling() {
        val url = "ws://$hostIp:8787"
        log("连接信令 $url")
        signaling = SignalingClient(
            url,
            { type, payload -> handleSignal(type, payload) },
            { status ->
                main.post {
                    listener?.onSignalStatus(status)
                    if (status != "open" || !running) return@post
                    if (roomCode.isNotEmpty() && roomQrToken.isNotEmpty()) {
                        // 断线后重入同一房间（qrToken 定位，§6.5）
                        rejoinPending = true
                        signaling?.send(
                            "room.join",
                            JSONObject()
                                .put("kind", "qr")
                                .put("qrToken", roomQrToken)
                                .put("device", deviceMsg(appCtx ?: return@post)),
                        )
                        log("信令重连成功，正在重新加入房间…")
                    } else {
                        // 首次连接：创建房间（§6.3），房间码与二维码由 room.state 下发
                        createRoom()
                    }
                }
            },
        )
        signaling?.connect()
    }

    private fun deviceMsg(ctx: Context) = Msg.device(ctx, deviceName, wantSystemAudio)

    /** 接收页链接：允许自定义基址，留空时回落到 https://<电脑地址>:5173（Web 端已启用 HTTPS） */
    private fun receiverLink(code: String): String {
        val base = receiverBase.trimEnd('/', '#').ifBlank { "https://$hostIp:5173" }
        return "$base/#/join?code=$code"
    }

    private fun createRoom() {
        val ctx = appCtx ?: return
        val req = JSONObject().put("mode", "open").put("device", deviceMsg(ctx))
        if (desiredRoomCode.isNotEmpty()) req.put("roomCode", desiredRoomCode)
        signaling?.send("room.create", req)
        log("已请求创建房间…")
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
                    if (code.isNotEmpty() && code != roomCode) {
                        // 首次创建或断线后重建房间：刷新房间码/二维码
                        roomCode = code
                        linkUrl = receiverLink(roomCode)
                        main.post { listener?.onRoomReady(roomCode, linkUrl) }
                        log("房间已创建：$roomCode")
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
                main.post { listener?.onCtrlRequest(from, peerName) }
            }

            "room.danmaku" -> {
                val enabled = payload.optBoolean("enabled", true)
                danmakuEnabled = enabled
                main.post { listener?.onDanmakuEnabled(enabled) }
            }

            "danmaku.new" -> {
                val name = payload.optString("deviceName", "观众")
                val text = payload.optString("text")
                if (text.isNotEmpty()) main.post { listener?.onDanmaku(name, text) }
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
                log("已被移出房间：$reason")
                stopInternal(leaveRoom = false, stopProjection = true)
                stopShareService()
                main.post { listener?.onRoomClosed(reason) }
            }

            "error" -> {
                val code = payload.optInt("code")
                val msg = payload.optString("message")
                log("服务端错误 $code: $msg")
                // 断线重入失败（房间已被回收）→ 重建房间，避免界面停留在失效房间码
                if (rejoinPending && (code == 4001 || code == 4002 || code == 4006)) {
                    rejoinPending = false
                    roomCode = ""
                    roomQrToken = ""
                    createRoom()
                    log("原房间已失效，正在重新创建…")
                } else if (roomCode.isEmpty() && code in 6000..6999) {
                    // 首次创建失败（如自定义房间号被占用/格式错误）
                    stopInternal(leaveRoom = false, stopProjection = true)
                    stopShareService()
                    main.post { listener?.onRoomClosed(msg) }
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
        val cfg = PeerConnection.RTCConfiguration(iceServers).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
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

        pc.addTrack(track, listOf(STREAM_ID))
        // 系统声音：与画面同流，接收页 <video> 同时拿到 audio 轨
        audioTrack?.let { pc.addTrack(it, listOf(STREAM_ID)) }

        pc.createOffer(object : SdpObserver {
            override fun onCreateSuccess(desc: SessionDescription) {
                pc.setLocalDescription(object : SdpObserver {
                    override fun onSetSuccess() {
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

    private fun closePc(peerId: String) {
        pcs.remove(peerId)?.let { runCatching { it.close() } }
        channels.remove(peerId)?.values?.forEach { runCatching { it.close() } }
        fileReceivers.remove(peerId)?.close()
        lastBytes.remove(peerId)
        pendingIce.remove(peerId)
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
                        PeerConnection.PeerConnectionState.CONNECTED -> relayRequested.remove(peerId)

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
            }

            override fun onMessage(buffer: DataChannel.Buffer) {
                if (label == "file") {
                    val rx = fileReceiver(peerId) ?: return
                    if (buffer.binary) {
                        rx.onBinary(buffer.data)
                    } else {
                        val bytes = ByteArray(buffer.data.remaining())
                        buffer.data.get(bytes)
                        rx.onText(String(bytes))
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
        val created = FileReceiver(
            ctx,
            { text -> channels[peerId]?.get("file")?.let { sendOn(it, text) } },
            { line -> log("[$peerId] $line") },
        )
        fileReceivers[peerId] = created
        return created
    }

    private fun sendOn(ch: DataChannel, text: String) {
        if (ch.state() != DataChannel.State.OPEN) return
        val buf = ByteBuffer.wrap(text.toByteArray())
        ch.send(DataChannel.Buffer(buf, false))
    }

    // ---------- 统计与延迟采样（每 1s） ----------

    fun onTick() {
        if (!running) return
        checkCaptureSize()
        statTick = System.currentTimeMillis()
        // meta 通道发延迟采样（接收页计算端到端延迟）
        val sample = JSONObject().put("ch", "meta").put("t", "latency.sample").put("captureTs", System.currentTimeMillis()).toString()
        for ((peerId, map) in channels) map["meta"]?.let { sendOn(it, sample) }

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
            for (s in stats.values) {
                val m = s.members
                when (s.type) {
                    "outbound-rtp" -> {
                        val kind = m["kind"] as? String ?: m["mediaType"] as? String
                        if (kind == "video") {
                            bytes = (m["bytesSent"] as? Number)?.toLong() ?: 0L
                            fps = (m["framesPerSecond"] as? Number)?.toInt() ?: 0
                            codecId = m["codecId"] as? String ?: codecId
                        }
                    }

                    "candidate-pair" -> {
                        if (m["state"] == "succeeded") {
                            val r = (m["currentRoundTripTime"] as? Number)?.toDouble()
                            if (r != null) rtt = maxOf(rtt, (r * 1000).toInt())
                        }
                    }
                }
            }
            val codecName = (codecMap[codecId] ?: "").substringAfter("/")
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

    fun bindContext(ctx: Context) {
        appCtx = ctx.applicationContext
    }

    fun isRunning(): Boolean = running
    fun roomCode(): String = roomCode
    fun linkUrl(): String = linkUrl
    fun danmakuEnabled(): Boolean = danmakuEnabled
}
