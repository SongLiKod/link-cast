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
 *  - 文件通道对入站 meta 回 meta_ack(ok=false)（v0.1 不接收文件，明确告知而非静默挂起）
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
        fun onLog(line: String)
    }

    var listener: Listener? = null

    private val main = Handler(Looper.getMainLooper())
    private var factory: PeerConnectionFactory? = null
    private var factoryInitialized = false
    private var eglBase: EglBase? = null
    private var textureHelper: SurfaceTextureHelper? = null
    private var videoSource: VideoSource? = null
    private var videoTrack: VideoTrack? = null
    private var capturer: VideoCapturer? = null
    private var projection: MediaProjection? = null
    private var signaling: SignalingClient? = null

    private val tickRunnable = object : Runnable {
        override fun run() {
            if (!running) return
            onTick()
            main.postDelayed(this, 1000)
        }
    }

    private var hostIp = ""
    private var deviceName = "Android"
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

    private fun log(line: String) {
        main.post { listener?.onLog(line) }
    }

    // ---------- 生命周期 ----------

    @Synchronized
    fun start(ctx: Context, mp: MediaProjection, permIntent: Intent, host: String, name: String) {
        if (running) return
        running = true
        appCtx = ctx.applicationContext
        hostIp = host
        deviceName = name
        projection = mp
        joinedOnce = false
        rejoinPending = false
        roomCode = ""
        linkUrl = ""
        // 必须在采集开始前注册（Android 14+ 要求）
        mp.registerCallback(projectionCallback, main)
        iceServers.clear()
        iceServers.add(
            PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer(),
        )

        try {
            initFactory(ctx)
        } catch (e: Exception) {
            log("WebRTC 初始化失败: ${e.message}")
            running = false
            return
        }

        // 屏幕采集（整屏，FR-MODE-01）
        try {
            val dm = ctx.resources.displayMetrics
            var w = dm.widthPixels and 1.inv()
            var h = dm.heightPixels and 1.inv()
            val longSide = maxOf(w, h)
            if (longSide > 1920) {
                val scale = 1920f / longSide
                w = (w * scale).toInt() and 1.inv()
                h = (h * scale).toInt() and 1.inv()
            }
            textureHelper = SurfaceTextureHelper.create("CaptureThread", eglBase!!.eglBaseContext)
            videoSource = factory!!.createVideoSource(true)
            // 该 fork 的构造签名为 (采集授权 Intent, MediaProjection.Callback)
            capturer = ScreenCapturerAndroid(permIntent, projectionCallback)
            capturer!!.initialize(textureHelper, ctx.applicationContext, videoSource!!.capturerObserver)
            capturer!!.startCapture(w, h, 30)
            videoTrack = factory!!.createVideoTrack("screen", videoSource)
            videoTrack!!.setEnabled(true)
            log("采集已启动 ${w}x${h}@30fps")
        } catch (e: Exception) {
            log("屏幕采集失败: ${e.message}")
            stopInternal(leaveRoom = false, stopProjection = true)
            return
        }

        connectSignaling()
        main.removeCallbacks(tickRunnable)
        main.postDelayed(tickRunnable, 1000)
    }

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            log("系统停止了屏幕采集")
            stopInternal(leaveRoom = true, stopProjection = false)
            main.post { listener?.onRoomClosed("采集已停止") }
        }
    }

    @Synchronized
    fun stopByUser() {
        if (!running) return
        log("用户停止投屏")
        stopInternal(leaveRoom = true, stopProjection = true)
        main.post { listener?.onRoomClosed("已停止") }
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
        videoTrack?.dispose()
        videoTrack = null
        videoSource?.dispose()
        videoSource = null
        textureHelper?.dispose()
        textureHelper = null
        runCatching { signaling?.close() }
        signaling = null
        if (stopProjection) runCatching { projection?.stop() }
        projection = null
        runCatching { factory?.dispose() }
        factory = null
        runCatching { eglBase?.release() }
        eglBase = null
        roomCode = ""
        joinedOnce = false
    }

    private fun initFactory(ctx: Context) {
        if (!factoryInitialized) {
            PeerConnectionFactory.initialize(
                PeerConnectionFactory.InitializationOptions.builder(ctx.applicationContext)
                    .setEnableInternalTracer(false)
                    .createInitializationOptions(),
            )
            factoryInitialized = true
        }
        eglBase = EglBase.create()
        val encoder = DefaultVideoEncoderFactory(eglBase!!.eglBaseContext, true, true)
        val decoder = DefaultVideoDecoderFactory(eglBase!!.eglBaseContext)
        factory = PeerConnectionFactory.builder()
            .setVideoEncoderFactory(encoder)
            .setVideoDecoderFactory(decoder)
            .createPeerConnectionFactory()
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
                    if (status == "open" && roomCode.isNotEmpty()) {
                        // 断线后重入同一房间（qrToken 定位，§6.5）
                        rejoinPending = true
                        signaling?.send(
                            "room.join",
                            JSONObject().put("kind", "qr").put("qrToken", roomQrToken).put("device", Msg.device(appCtx!!, deviceName)),
                        )
                        log("信令重连成功，正在重新加入房间…")
                    }
                }
            },
        )
        signaling?.connect()
    }

    private var appCtx: Context? = null

    private fun handleSignal(type: String, payload: JSONObject) {
        when (type) {
            "room.state" -> {
                val room = payload.optJSONObject("room") ?: return
                appCtx?.let { ctx ->
                    if (!running) return
                    if (roomCode.isEmpty()) {
                        roomCode = room.optString("roomCode")
                        roomQrToken = room.optString("qrToken")
                        linkUrl = "http://$hostIp:5173/#/join?code=$roomCode"
                        main.post { listener?.onRoomReady(roomCode, linkUrl) }
                        log("房间已创建：$roomCode")
                    }
                    // 同步观看端集合
                    val peers = room.optJSONArray("peers") ?: JSONArray_NULL
                    val remote = mutableMapOf<String, JSONObject>()
                    for (i in 0 until peers.length()) {
                        val p = peers.optJSONObject(i) ?: continue
                        if (p.optString("deviceId") != Msg.device(ctx, deviceName).optString("deviceId")) {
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
                pc.setRemoteDescription(descObserver("setRemote(answer)"), SessionDescription(SessionDescription.Type.ANSWER, sdp))
            }

            "rtc.candidate" -> {
                val from = payload.optString("from")
                val pc = pcs[from] ?: return
                val cand = payload.optString("candidate")
                if (cand.isNotEmpty()) {
                    pc.addIceCandidate(
                        IceCandidate(
                            payload.optString("sdpMid", "0"),
                            payload.optInt("sdpMLineIndex", 0),
                            cand,
                        ),
                    )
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

            "error" -> {
                val code = payload.optInt("code")
                val msg = payload.optString("message")
                log("服务端错误 $code: $msg")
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
        log(if (grant) "已授予控制权限（v0.1 仅记录事件）" else "已拒绝控制请求")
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
        lastBytes.remove(peerId)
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
                if (newState == PeerConnection.PeerConnectionState.FAILED) {
                    signaling?.send("relay.assign", JSONObject())
                    // 会话地图为主线程约束：切回主线程重建
                    main.post {
                        if (!running || !pcs.containsKey(peerId)) return@post
                        closePc(peerId)
                        createPcAndOffer(peerId)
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
                if (buffer.binary) return
                val bytes = ByteArray(buffer.data.remaining())
                buffer.data.get(bytes)
                val text = String(bytes)
                when (label) {
                    "ctrl" -> log("[$peerId] 控制事件：$text（v0.1 记录不注入）")
                    "file" -> handleFileFrame(ch, text)
                    else -> Unit
                }
            }
        })
    }

    private fun handleFileFrame(ch: DataChannel, text: String) {
        try {
            val f = JSONObject(text)
            if (f.optString("ch") == "file" && f.optString("t") == "meta") {
                val ack = JSONObject()
                    .put("ch", "file")
                    .put("t", "meta_ack")
                    .put("fileId", f.optString("fileId"))
                    .put("ok", false)
                    .put("reason", "Android v0.1 暂不支持接收文件")
                sendOn(ch, ack.toString())
                log("收到文件请求，已明确拒绝（v0.1 边界）")
            }
        } catch (_: Exception) {
        }
    }

    private fun sendOn(ch: DataChannel, text: String) {
        if (ch.state() != DataChannel.State.OPEN) return
        val buf = ByteBuffer.wrap(text.toByteArray())
        ch.send(DataChannel.Buffer(buf, false))
    }

    private fun descObserver(tag: String): SdpObserver = object : SdpObserver {
        override fun onSetSuccess() {}
        override fun onSetFailure(error: String?) = log("$tag set失败: $error")
        override fun onCreateSuccess(p0: SessionDescription?) {}
        override fun onCreateFailure(p0: String?) {}
    }

    // ---------- 统计与延迟采样（每 1s） ----------

    fun onTick() {
        if (!running) return
        statTick = System.currentTimeMillis()
        // meta 通道发延迟采样（接收页计算端到端延迟）
        val sample = JSONObject().put("ch", "meta").put("t", "latency.sample").put("captureTs", System.currentTimeMillis()).toString()
        for ((peerId, map) in channels) map["meta"]?.let { sendOn(it, sample) }

        var maxKbps = 0
        var anyFps = 0
        var anyRtt = 0
        var anyCodec = ""
        for ((peerId, pc) in pcs) {
            pc.getStats { report: RTCStatsReport ->
                val stats = report.statsMap
                var bytes = 0L
                var fps = 0
                var codecId = ""
                var rtt = 0
                var codecName = ""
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
                            val state = m["state"] as? String
                            if (state == "succeeded") {
                                val r = (m["currentRoundTripTime"] as? Number)?.toDouble()
                                if (r != null) rtt = maxOf(rtt, (r * 1000).toInt())
                            }
                        }
                        "codec" -> {
                            if (s.id == codecId) codecName = (m["mimeType"] as? String)?.substringAfter("/") ?: ""
                        }
                    }
                }
                val now = System.currentTimeMillis()
                val prev = lastBytes[peerId]
                var kbps = 0
                if (prev != null && now > prev.second && bytes >= prev.first) {
                    kbps = ((bytes - prev.first) * 8 / (now - prev.second)).toInt()
                }
                lastBytes[peerId] = bytes to now
                if (kbps > maxKbps) maxKbps = kbps
                if (fps > 0) anyFps = fps
                if (rtt > 0) anyRtt = rtt
                if (codecName.isNotEmpty()) anyCodec = codecName

                main.post { listener?.onStats(maxKbps, anyFps, anyRtt, anyCodec) }
            }
        }
        // 上报服务端（§6.4 stats.report）
        if (pcs.isNotEmpty()) {
            signaling?.send(
                "stats.report",
                JSONObject()
                    .put("stage", "encode")
                    .put("rttMs", anyRtt)
                    .put("lossPct", 0)
                    .put("bitrateKbps", maxKbps)
                    .put("fps", anyFps)
                    .put("e2eLatencyMs", 0),
            )
        }
    }

    fun bindContext(ctx: Context) {
        appCtx = ctx.applicationContext
    }

    fun isRunning(): Boolean = running
    fun roomCode(): String = roomCode
}
