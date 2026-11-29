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
        fun onStats(kbps: Int, fps: Int, rttMs: Int, width: Int, height: Int)
        fun onDanmaku(fromName: String, text: String)
        fun onDanmakuEnabled(enabled: Boolean)
        fun onNeedPassword()
        fun onEnded(reason: String)
        fun onLog(line: String)
    }

    var listener: Listener? = null

    private val main = Handler(Looper.getMainLooper())
    private var appCtx: Context? = null
    private var eglContext: EglBase.Context? = null
    private var factory: PeerConnectionFactory? = null
    private var signaling: SignalingClient? = null
    private var pc: PeerConnection? = null
    private var videoTrack: VideoTrack? = null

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

    @Synchronized
    fun start(
        ctx: Context,
        host: String,
        code: String?,
        token: String?,
        pwd: String?,
        name: String,
        egl: EglBase.Context,
    ) {
        if (running) stop()
        appCtx = ctx.applicationContext
        this.host = host.trim()
        roomCode = code?.trim()?.takeIf { it.isNotEmpty() }
        qrToken = token?.trim()?.takeIf { it.isNotEmpty() }
        password = pwd
        deviceName = name
        eglContext = egl
        relayTried = false
        remoteId = null
        pendingApproval = false
        danmakuEnabled = true
        sentCandidates = 0
        recvCandidates = 0
        lastBytes = -1L
        lastTs = 0L
        running = true

        iceServers.clear()
        iceServers.add(PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer())

        try {
            WebRtcCore.ensure(ctx)
            val e = DefaultVideoEncoderFactory(egl, true, true)
            val d = DefaultVideoDecoderFactory(egl)
            factory = PeerConnectionFactory.builder()
                .setVideoEncoderFactory(e)
                .setVideoDecoderFactory(d)
                .createPeerConnectionFactory()
        } catch (ex: Exception) {
            log("WebRTC 初始化失败: ${ex.message}")
            running = false
            main.post { listener?.onEnded("WebRTC 初始化失败") }
            return
        }

        val url = "ws://$host:8787"
        log("连接信令 $url")
        signaling = SignalingClient(url, { type, payload -> handleSignal(type, payload) }, { status -> onSignalStatus(status) })
        signaling?.connect()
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
        runCatching { factory?.dispose() }
        factory = null
        pendingIce.clear()
        relayTried = false
        remoteId = null
        pendingApproval = false
        danmakuEnabled = true
        sentCandidates = 0
        recvCandidates = 0
        lastBytes = -1L
        lastTs = 0L
        main.post { listener?.onVideoTrack(null) }
        state("closed", "已退出观看")
        log("观看已停止")
    }

    fun submitPassword(pwd: String) {
        password = pwd
        join()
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
            "room.kicked" -> endWith("已被移出房间：${payload.optString("reason", "")}")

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
                        state("playing", "")
                    }

                    PeerConnection.PeerConnectionState.FAILED -> {
                        if (!running || relayTried) return@post
                        relayTried = true
                        signaling?.send("relay.assign", JSONObject())
                        remoteId?.let {
                            signaling?.send("rtc.restart", JSONObject().put("to", it).put("reason", "ice_failed"))
                        }
                        teardownPc()
                        state("reconnecting", "连接中断，正在重建…")
                    }

                    PeerConnection.PeerConnectionState.DISCONNECTED ->
                        state("reconnecting", "连接不稳定，正在恢复…")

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
            main.post {
                videoTrack = track
                listener?.onVideoTrack(track)
                state("playing", "")
            }
            log("收到远端视频轨")
        }
    }

    private fun teardownPc() {
        val old = pc
        pc = null
        if (videoTrack != null) {
            videoTrack = null
            // 主线程调用，先摘掉渲染器再关闭 PC，避免对已释放轨 removeSink
            listener?.onVideoTrack(null)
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
            main.post { listener?.onStats(kbps, fps, rtt, w, h) }
        }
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
