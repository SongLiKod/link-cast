package app.linkcast.cast

import android.content.Context
import android.os.Handler
import android.os.Looper
import org.json.JSONArray
import org.json.JSONObject
import org.webrtc.CandidatePairChangeEvent
import org.webrtc.DataChannel
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.IceCandidateErrorEvent
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.MediaStreamTrack
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RTCStatsReport
import org.webrtc.RtpReceiver
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.VideoTrack

/**
 * Android 观看端引擎：与 Web 接收页走同一套信令/WebRTC 协议。
 * - room.join（code 或 qrToken）→ 接收发送端 offer → answer
 * - 渲染远端视频轨由 Activity 挂到 SurfaceViewRenderer，远端音频由 WebRTC ADM 自动播放
 * - 发送端重新共享/ICE 失败时按新 offer 重建会话
 */
object ViewerEngine {

    interface Listener {
        fun onSignaling(status: String)
        fun onState(state: String, detail: String)
        fun onVideoTrack(track: VideoTrack?)
        fun onStats(kbps: Int, fps: Int, rttMs: Int, width: Int, height: Int, codec: String)
        fun onDanmaku(fromName: String, text: String)
        fun onDanmakuEnabled(enabled: Boolean)
        fun onNeedPassword()
        fun onEnded(reason: String)
        fun onLog(line: String)
    }

    var listener: Listener? = null

    private val main = Handler(Looper.getMainLooper())
    private var appCtx: Context? = null
    /**
     * 进程内共享的 EglBase：渲染器与解码器必须使用同一个 EGL 上下文，
     * 且不能随 Activity 销毁而释放（否则下次进入会用到已释放的上下文导致黑屏）。
     */
    private var sharedEgl: EglBase? = null
    private var factory: PeerConnectionFactory? = null
    private var signaling: SignalingClient? = null
    private var pc: PeerConnection? = null
    private var videoTrack: VideoTrack? = null

    /** 连接建立后仍收不到视频帧时的自愈：请求发送端重建会话以触发关键帧 */
    private var connectedSince = 0L
    private var lastDecodedFrames = -1L
    private var lastReceivedFrames = -1L
    private var noFrameRecoveries = 0
    private var lastRecoveryAt = 0L
    /** 收到 RTP 但一帧都解不出来时，改用 VP8 重新协商（H.264 硬解不兼容的机型） */
    private var forceVp8 = false

    private var running = false
    private var host = ""
    private var roomCode: String? = null
    private var qrToken: String? = null
    private var password: String? = null
    private var deviceName = "Android"

    private var remoteId: String? = null
    private var relayTried = false
    private var pendingApproval = false
    private var danmakuEnabled = true
    private var sentCandidates = 0
    private var recvCandidates = 0
    private val pendingIce = mutableListOf<IceCandidate>()
    private val iceServers = mutableListOf<PeerConnection.IceServer>()
    private var lastBytes = -1L
    private var lastTs = 0L

    private val statsRunnable = object : Runnable {
        override fun run() {
            if (!running) return
            sampleStats()
            main.postDelayed(this, 1000)
        }
    }

    private val joinTimeout = Runnable {
        if (!running || remoteId != null || pendingApproval) return@Runnable
        log("加入房间超时（10s 未收到 room.state）")
        state("join_timeout", "加入超时：请确认房间号/链接有效，电脑 8787 端口可访问")
    }

    fun isRunning(): Boolean = running

    /** 共享 EGL 上下文（渲染器与解码器共用，进程内只创建一次） */
    @Synchronized
    fun eglBase(): EglBase {
        sharedEgl?.let { return it }
        val created = EglBase.create()
        sharedEgl = created
        return created
    }

    /** 复用 PeerConnectionFactory，避免观看结束/返回时在主线程销毁导致卡死 */
    @Synchronized
    private fun ensureFactory(ctx: Context): PeerConnectionFactory? {
        factory?.let { return it }
        return try {
            WebRtcCore.ensure(ctx)
            val eglCtx = eglBase().eglBaseContext
            val created = PeerConnectionFactory.builder()
                .setVideoEncoderFactory(DefaultVideoEncoderFactory(eglCtx, true, true))
                .setVideoDecoderFactory(DefaultVideoDecoderFactory(eglCtx))
                .createPeerConnectionFactory()
            factory = created
            created
        } catch (ex: Exception) {
            log("WebRTC 初始化失败: ${ex.message}")
            null
        }
    }

    @Synchronized
    fun start(
        ctx: Context,
        host: String,
        code: String?,
        token: String?,
        pwd: String?,
        name: String,
    ) {
        if (running) stop()
        appCtx = ctx.applicationContext
        this.host = host.trim()
        roomCode = code?.trim()?.takeIf { it.isNotEmpty() }
        qrToken = token?.trim()?.takeIf { it.isNotEmpty() }
        password = pwd
        deviceName = name
        relayTried = false
        remoteId = null
        pendingApproval = false
        danmakuEnabled = true
        sentCandidates = 0
        recvCandidates = 0
        lastBytes = -1L
        lastTs = 0L
        connectedSince = 0L
        lastDecodedFrames = -1L
        lastReceivedFrames = -1L
        noFrameRecoveries = 0
        lastRecoveryAt = 0L
        forceVp8 = false
        running = true

        iceServers.clear()
        iceServers.add(PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer())

        if (ensureFactory(ctx) == null) {
            running = false
            main.post { listener?.onEnded("WebRTC 初始化失败") }
            return
        }

        val url = "ws://${Hosts.forUrl(host)}:8787"
        log("连接信令 $url")
        lateinit var client: SignalingClient
        client = SignalingClient(
            url,
            { type, payload -> if (signaling === client) handleSignal(type, payload) },
            { status -> if (signaling === client) onSignalStatus(status) },
        )
        signaling = client
        client.connect()
        main.removeCallbacks(statsRunnable)
        main.removeCallbacks(joinTimeout)
        main.postDelayed(statsRunnable, 1000)
        state("joining", "正在连接信令…")
    }

    @Synchronized
    fun stop() {
        if (!running) return
        running = false
        main.removeCallbacks(statsRunnable)
        main.removeCallbacks(joinTimeout)
        teardownPc()
        runCatching { signaling?.close() }
        signaling = null
        // 注意：不销毁 PeerConnectionFactory / EglBase。
        // 在返回键退出时于主线程 dispose 会阻塞 UI（表现为白屏卡死），
        // 而工厂本身很轻，留到进程结束由系统回收即可。
        pendingIce.clear()
        relayTried = false
        remoteId = null
        pendingApproval = false
        danmakuEnabled = true
        sentCandidates = 0
        recvCandidates = 0
        lastBytes = -1L
        lastTs = 0L
        connectedSince = 0L
        lastDecodedFrames = -1L
        lastReceivedFrames = -1L
        noFrameRecoveries = 0
        lastRecoveryAt = 0L
        forceVp8 = false
        main.post { listener?.onVideoTrack(null) }
        state("closed", "已退出观看")
        log("观看已停止")
    }

    fun submitPassword(pwd: String) {
        password = pwd
        join()
    }

    /** 加入超时后手动重试（界面点击状态文字可触发） */
    fun retryJoin() {
        if (!running) return
        log("手动重试加入房间")
        join()
    }

    /** 硬重连：信令半开/长时间连不上时，重建信令连接并重新入房 */
    fun hardReconnect() {
        if (!running) return
        log("手动重连：重建信令与会话")
        main.post {
            if (!running) return@post
            teardownPc()
            runCatching { signaling?.close() }
            signaling = null
            connectedSince = 0L
            lastDecodedFrames = -1L
            lastReceivedFrames = -1L
            noFrameRecoveries = 0
            lastRecoveryAt = 0L
            val url = "ws://${Hosts.forUrl(host)}:8787"
            lateinit var client: SignalingClient
            client = SignalingClient(
                url,
                { type, payload -> if (signaling === client) handleSignal(type, payload) },
                { status -> if (signaling === client) onSignalStatus(status) },
            )
            signaling = client
            client.connect()
            state("reconnecting", "正在重连…")
        }
    }

    /**
     * 手动刷新画面：
     * 观看页会先重挂渲染器，这里再请求发送端重建会话，强制重新出一个关键帧。
     * 卡帧/黑屏/切回前台后一直不动时，点一下「刷新」即可恢复。
     */
    fun refreshVideo() {
        if (!running) return
        val peer = remoteId
        if (peer == null) {
            log("还没有发送端，重新发起加入")
            join()
            return
        }
        log("手动刷新画面：请求发送端重建会话（重新出关键帧）")
        connectedSince = System.currentTimeMillis()
        lastDecodedFrames = -1L
        lastReceivedFrames = -1L
        lastRecoveryAt = 0L
        noFrameRecoveries = 0
        signaling?.send("rtc.restart", JSONObject().put("to", peer).put("reason", "manual_refresh"))
        state("reconnecting", "正在刷新画面…")
    }

    fun sendDanmaku(text: String) {
        val body = text.trim()
        if (body.isEmpty() || !danmakuEnabled) return
        signaling?.send("danmaku.send", JSONObject().put("text", body.take(200)))
    }

    /** 静音远端音频（WebRTC 远端音轨默认自动播放） */
    fun muteAudio(muted: Boolean) {
        pc?.getReceivers()?.forEach { receiver ->
            val track = receiver.track()
            if (track is org.webrtc.AudioTrack) track.setEnabled(!muted)
        }
    }

    private fun onSignalStatus(status: String) {
        if (!running) return
        log("信令状态: $status")
        main.post { listener?.onSignaling(status) }
        when (status) {
            "open" -> join()
            "reconnecting" -> state("reconnecting", "信令重连中…")
            "closed" -> state("closed", "信令已断开")
        }
    }

    private fun join() {
        val ctx = appCtx ?: return
        val payload = JSONObject().put("device", Msg.viewerDevice(ctx, deviceName))
        val code = roomCode
        val token = qrToken
        when {
            !code.isNullOrEmpty() -> payload.put("kind", "code").put("roomCode", code)
            !token.isNullOrEmpty() -> payload.put("kind", "qr").put("qrToken", token)
            else -> return
        }
        password?.takeIf { it.isNotBlank() }?.let { payload.put("password", it) }
        signaling?.send("room.join", payload)
        state("joining", "正在加入房间…")
        log("发送 room.join（code=${code ?: "-"} token=${token ?: "-"}）")
        main.removeCallbacks(joinTimeout)
        main.postDelayed(joinTimeout, 10_000)
    }

    private fun handleSignal(type: String, payload: JSONObject) {
        if (!running) return
        when (type) {
            "room.state" -> {
                main.removeCallbacks(joinTimeout)
                val room = payload.optJSONObject("room") ?: return
                log("收到 room.state（${room.optString("roomCode")}）")
                val code = room.optString("roomCode")
                val dm = room.optBoolean("danmaku", true)
                if (dm != danmakuEnabled) {
                    danmakuEnabled = dm
                    main.post { listener?.onDanmakuEnabled(dm) }
                }
                val peers = room.optJSONArray("peers") ?: JSONArray()
                val self = appCtx?.let { DeviceId.get(it) }
                for (i in 0 until peers.length()) {
                    val p = peers.optJSONObject(i) ?: continue
                    val id = p.optString("deviceId")
                    if (id == self) continue
                    val role = p.optString("role")
                    if (role == "sender" || role == "both") {
                        if (remoteId != id) {
                            remoteId = id
                            log("发送端 ${p.optString("deviceName")} 已在房间")
                        }
                        break
                    }
                }
                val hasSender = remoteId != null
                main.post {
                    listener?.onState(
                        if (pendingApproval && !hasSender) "pending" else "joined",
                        when {
                            pendingApproval && !hasSender -> "等待房主批准加入…"
                            hasSender -> "等待发送端画面…"
                            code.isNotEmpty() -> "房间 $code"
                            else -> "已加入房间…"
                        },
                    )
                }
            }

            "room.pending" -> {
                main.removeCallbacks(joinTimeout)
                pendingApproval = true
                state("pending", "等待房主批准加入…")
            }

            "room.approved" -> {
                main.removeCallbacks(joinTimeout)
                pendingApproval = false
                state("joined", "房主已批准，等待画面…")
                log("房主已批准加入")
            }

            "room.rejected" -> endWith("房主拒绝了加入请求")

            "peer.joined" -> {
                val peer = payload.optJSONObject("peer") ?: return
                val id = peer.optString("deviceId")
                val self = appCtx?.let { DeviceId.get(it) }
                if (id.isEmpty() || id == self) return
                val role = peer.optString("role")
                if (role == "sender" || role == "both") {
                    remoteId = id
                    log("发送端加入：${peer.optString("deviceName")}")
                    state("joined", "等待发送端画面…")
                }
            }

            "peer.left" -> {
                val id = payload.optString("deviceId")
                if (id.isNotEmpty() && id == remoteId) {
                    teardownPc()
                    remoteId = null
                    log("发送端已离开")
                    state("sender_left", "发送端已离开，等待重新加入…")
                }
            }

            "rtc.offer" -> {
                val from = payload.optString("from")
                val sdp = payload.optString("sdp")
                if (from.isEmpty() || sdp.isEmpty()) return
                remoteId = from
                answerOffer(from, sdp)
            }

            "rtc.candidate" -> {
                val from = payload.optString("from")
                if (from.isEmpty() || from != remoteId) return
                val cand = payload.optString("candidate")
                if (cand.isEmpty()) return
                val ice = IceCandidate(
                    payload.optString("sdpMid", "0"),
                    payload.optInt("sdpMLineIndex", 0),
                    cand,
                )
                recvCandidates++
                if (recvCandidates == 1 || recvCandidates % 10 == 0) log("收到远端候选 x$recvCandidates")
                val current = pc
                if (current != null && current.remoteDescription != null) {
                    current.addIceCandidate(ice)
                } else {
                    pendingIce.add(ice)
                }
            }

            "rtc.restart" -> {
                // 发送端停止共享或主动重建：关闭本地会话，等待新的 offer
                if (payload.optString("from") == remoteId) {
                    teardownPc()
                    state("reconnecting", "发送端正在重建连接…")
                }
            }

            "relay.assign" -> {
                val turnUrl = payload.optString("turnUrl")
                if (turnUrl.isNotEmpty()) {
                    iceServers.clear()
                    iceServers.add(PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer())
                    iceServers.add(
                        PeerConnection.IceServer.builder(turnUrl)
                            .setUsername(payload.optString("username"))
                            .setPassword(payload.optString("credential"))
                            .createIceServer(),
                    )
                    log("已分配加密中继")
                }
            }

            "room.ended" -> endWith("房间已结束")
            "room.kicked" -> {
                val reason = payload.optString("reason", "")
                if (reason == "duplicate_device") {
                    log("旧信令连接已被新连接替换（快速重连），忽略")
                } else {
                    endWith("已被移出房间：$reason")
                }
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

            "error" -> {
                main.removeCallbacks(joinTimeout)
                val code = payload.optInt("code")
                val msg = payload.optString("message", "发生错误")
                log("服务端错误 $code: $msg")
                when (code) {
                    4003 -> main.post { listener?.onNeedPassword() }
                    4010, 5001 -> {
                        log("中继不可用（$code），等待直连重建")
                        state("reconnecting", "无中继可用，尝试直连重建…")
                    }
                    else -> endWith(msg)
                }
            }

            "app.disconnect" -> {
                teardownPc()
                state("reconnecting", "信令断开，正在重连…")
            }

            "pong", "stats.ack", "entitlement.update" -> Unit
        }
    }

    private fun answerOffer(from: String, sdp: String) {
        val f = factory ?: return
        // 发送端每次重新共享都会用新 PeerConnection 发新 offer，这里直接替换旧会话
        teardownPc()
        val cfg = PeerConnection.RTCConfiguration(iceServers).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
        }
        val newPc = f.createPeerConnection(cfg, pcObserver(from)) ?: run {
            log("创建 PeerConnection 失败")
            return
        }
        pc = newPc
        pendingIce.clear()

        newPc.setRemoteDescription(
            object : SdpObserver {
                override fun onSetSuccess() {
                    applyCodecPreferences(newPc)
                    flushPendingIce(newPc)
                    newPc.createAnswer(
                        object : SdpObserver {
                            override fun onCreateSuccess(desc: SessionDescription) {
                                newPc.setLocalDescription(
                                    object : SdpObserver {
                                        override fun onSetSuccess() {
                                            val local = newPc.localDescription ?: return
                                            signaling?.send(
                                                "rtc.answer",
                                                JSONObject().put("to", from).put("sdp", local.description),
                                            )
                                            log("已回复 answer")
                                        }

                                        override fun onSetFailure(error: String?) = log("setLocal(answer) 失败: $error")
                                        override fun onCreateSuccess(p0: SessionDescription?) {}
                                        override fun onCreateFailure(p0: String?) {}
                                    },
                                    desc,
                                )
                            }

                            override fun onCreateFailure(error: String?) = log("createAnswer 失败: $error")
                            override fun onSetSuccess() {}
                            override fun onSetFailure(error: String?) {}
                        },
                        MediaConstraints(),
                    )
                }

                override fun onSetFailure(error: String?) = log("setRemote(offer) 失败: $error")
                override fun onCreateSuccess(p0: SessionDescription?) {}
                override fun onCreateFailure(p0: String?) {}
            },
            SessionDescription(SessionDescription.Type.OFFER, sdp),
        )
        lastBytes = -1L
        lastTs = 0L
        relayTried = false
        state("joining", "正在协商画面…")
    }

    /**
     * 解码兜底：部分机型的 H.264 硬件解码器不接受发送端协商出来的 profile，
     * 表现为"ICE 已连接、RTP 也在收，但一帧都解不出来"（黑屏）。
     * 这时把应答里的视频编解码限制成 VP8（软件解码，全平台可用），让发送端改用 VP8。
     */
    private fun applyCodecPreferences(pc: PeerConnection) {
        if (!forceVp8) return
        val caps = runCatching {
            factory?.getRtpReceiverCapabilities(MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO)
        }.getOrNull() ?: return
        val vp8 = (caps.codecs ?: emptyList()).filter { (it.name ?: "").equals("VP8", ignoreCase = true) }
        if (vp8.isEmpty()) return
        for (transceiver in pc.getTransceivers()) {
            if (transceiver.isStopped) continue
            if (transceiver.mediaType != MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO) continue
            runCatching { transceiver.setCodecPreferences(vp8) }
        }
        log("已把接收编解码限制为 VP8")
    }

    private fun flushPendingIce(target: PeerConnection) {
        if (pendingIce.isEmpty()) return
        val queued = pendingIce.toList()
        pendingIce.clear()
        for (c in queued) target.addIceCandidate(c)
        log("补投 ${queued.size} 条远端候选")
    }

    private fun pcObserver(peerId: String): PeerConnection.Observer = object : PeerConnection.Observer {
        override fun onIceCandidate(candidate: IceCandidate) {
            if (candidate.sdp.isNullOrEmpty()) return
            sentCandidates++
            if (sentCandidates == 1 || sentCandidates % 10 == 0) log("收集到本地候选 x$sentCandidates")
            signaling?.send(
                "rtc.candidate",
                JSONObject()
                    .put("to", peerId)
                    .put("candidate", candidate.sdp)
                    .put("sdpMid", candidate.sdpMid)
                    .put("sdpMLineIndex", candidate.sdpMLineIndex),
            )
        }

        override fun onTrack(transceiver: RtpTransceiver?) {
            handleRemoteTrack(transceiver?.receiver?.track())
        }

        override fun onAddTrack(receiver: RtpReceiver?, mediaStreams: Array<out MediaStream>?) {
            handleRemoteTrack(receiver?.track())
        }

        override fun onConnectionChange(newState: PeerConnection.PeerConnectionState) {
            log("[viewer] 连接状态 $newState")
            main.post {
                when (newState) {
                    PeerConnection.PeerConnectionState.CONNECTED -> {
                        relayTried = false
                        if (connectedSince == 0L) connectedSince = System.currentTimeMillis()
                        // onTrack 偶尔会早于渲染器就绪/被漏掉，这里按接收器再兜底挂一次
                        attachExistingVideoTrack()
                        state("playing", "")
                    }

                    PeerConnection.PeerConnectionState.FAILED -> {
                        connectedSince = 0L
                        if (!running || relayTried) return@post
                        relayTried = true
                        signaling?.send("relay.assign", JSONObject())
                        remoteId?.let {
                            signaling?.send("rtc.restart", JSONObject().put("to", it).put("reason", "ice_failed"))
                        }
                        teardownPc()
                        state("reconnecting", "连接中断，正在重建…")
                    }

                    PeerConnection.PeerConnectionState.DISCONNECTED -> {
                        connectedSince = 0L
                        state("reconnecting", "连接不稳定，正在恢复…")
                    }

                    else -> Unit
                }
            }
        }

        override fun onSignalingChange(state: PeerConnection.SignalingState?) {}
        override fun onIceConnectionChange(state: PeerConnection.IceConnectionState?) {
            log("[viewer] ICE $state")
        }

        override fun onIceConnectionReceivingChange(receiving: Boolean) {}
        override fun onIceGatheringChange(state: PeerConnection.IceGatheringState?) {
            log("[viewer] ICE gathering $state")
        }
        override fun onIceCandidateError(error: IceCandidateErrorEvent?) {}
        override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>?) {}
        override fun onAddStream(stream: MediaStream?) {}
        override fun onRemoveStream(stream: MediaStream?) {}
        override fun onDataChannel(channel: DataChannel?) {}
        override fun onRenegotiationNeeded() {}
        override fun onSelectedCandidatePairChanged(event: CandidatePairChangeEvent?) {}
    }

    private fun handleRemoteTrack(track: MediaStreamTrack?) {
        if (track is VideoTrack) {
            if (videoTrack === track) return
            videoTrack = track
            log("收到远端视频轨")
            main.post {
                if (videoTrack !== track) return@post
                listener?.onVideoTrack(track)
                state("playing", "")
            }
        }
    }

    /** CONNECTED 后按接收器兜底查找视频轨（防止 onTrack 漏发导致永久黑屏） */
    private fun attachExistingVideoTrack() {
        val current = pc ?: return
        if (videoTrack != null) return
        for (receiver in current.getReceivers()) {
            val t = receiver.track()
            if (t is VideoTrack) {
                log("从接收器补挂视频轨")
                handleRemoteTrack(t)
                return
            }
        }
    }

    fun currentVideoTrack(): VideoTrack? = videoTrack

    private fun teardownPc() {
        val old = pc
        pc = null
        connectedSince = 0L
        lastDecodedFrames = -1L
        if (videoTrack != null) {
            videoTrack = null
            // 统一切回主线程，先摘渲染器再关闭 PC
            main.post { listener?.onVideoTrack(null) }
        }
        pendingIce.clear()
        runCatching { old?.close() }
    }

    private fun sampleStats() {
        val current = pc ?: return
        if (current.connectionState() != PeerConnection.PeerConnectionState.CONNECTED) return
        current.getStats { report: RTCStatsReport ->
            var bytes = 0L
            var fps = 0
            var rtt = 0
            var w = 0
            var h = 0
            var decoded = -1L
            var received = -1L
            var codecName = ""
            val codecMime = mutableMapOf<String, String>()
            for (s in report.statsMap.values) {
                if (s.type == "codec") {
                    codecMime[s.id] = (s.members["mimeType"] as? String) ?: ""
                }
            }
            for (s in report.statsMap.values) {
                val m = s.members
                when (s.type) {
                    "inbound-rtp" -> {
                        val kind = m["kind"] as? String ?: m["mediaType"] as? String
                        if (kind == "video") {
                            bytes = (m["bytesReceived"] as? Number)?.toLong() ?: 0L
                            fps = (m["framesPerSecond"] as? Number)?.toInt() ?: 0
                            w = (m["frameWidth"] as? Number)?.toInt() ?: 0
                            h = (m["frameHeight"] as? Number)?.toInt() ?: 0
                            decoded = (m["framesDecoded"] as? Number)?.toLong() ?: -1L
                            received = (m["framesReceived"] as? Number)?.toLong() ?: -1L
                            val cid = m["codecId"] as? String
                            codecName = (codecMime[cid] ?: "").substringAfter("/")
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
            val now = System.currentTimeMillis()
            var kbps = 0
            if (lastBytes >= 0 && now > lastTs && bytes >= lastBytes) {
                kbps = ((bytes - lastBytes) * 8 / (now - lastTs)).toInt()
            }
            lastBytes = bytes
            lastTs = now
            if (decoded >= 0) lastDecodedFrames = decoded
            if (received >= 0) lastReceivedFrames = received
            main.post { listener?.onStats(kbps, fps, rtt, w, h, codecName) }
            maybeRecoverFromNoFrames(now)
        }
    }

    /**
     * 已连接但拿不到可解码帧时自愈：
     * - 收到了 RTP 却解不出来 → 判定为解码器不兼容，切 VP8 重新协商；
     * - 连 RTP 都没收到 → 请求发送端重建会话（重新出关键帧）。
     */
    private fun maybeRecoverFromNoFrames(now: Long) {
        if (!running || connectedSince == 0L) return
        if (lastDecodedFrames > 0) return
        if (now - connectedSince < 6000) return
        if (noFrameRecoveries >= 3) return
        if (now - lastRecoveryAt < 10_000) return
        val peer = remoteId ?: return
        noFrameRecoveries++
        lastRecoveryAt = now
        val decodeStuck = lastReceivedFrames > 0 && lastDecodedFrames <= 0
        if (decodeStuck && !forceVp8) {
            forceVp8 = true
            log("已收到 ${lastReceivedFrames} 帧但解码为 0，切换到 VP8 重新协商（H.264 硬解不兼容）")
        } else {
            log("已连接 ${(now - connectedSince) / 1000}s 仍无视频帧，请求发送端重建会话（触发关键帧）")
        }
        signaling?.send("rtc.restart", JSONObject().put("to", peer).put("reason", "no_frames"))
    }

    private fun endWith(reason: String) {
        main.post { listener?.onEnded(reason) }
        stop()
    }

    private fun state(state: String, detail: String) {
        main.post { listener?.onState(state, detail) }
    }

    private fun log(line: String) {
        main.post { listener?.onLog(line) }
    }
}
