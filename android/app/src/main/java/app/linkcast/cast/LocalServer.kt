package app.linkcast.cast

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URLDecoder
import java.security.MessageDigest
import java.util.UUID
import kotlin.concurrent.thread

/**
 * Android 端内置「一键服务」（零外部依赖）：
 * - 单个 TCP 端口 8787 同时提供 HTTP 静态接收页（打包的 web/dist）与 WebSocket 信令
 * - 协议与 signaling-server 保持一致：房间创建/加入/审批/密码/踢人、RTC/控制转发、弹幕、心跳
 * - UDP 8789 自动发现广播（手机也可以作为被电脑/其他手机发现的宿主）
 *
 * 这样手机 App 不需要电脑先运行 Node 服务即可投屏/被观看。
 */
object LocalServer {
    const val SIGNAL_PORT = 8787
    const val WEB_PORT = 8787
    const val DISCOVERY_PORT = 8789

    private const val TAG = "LinkCastLocalServer"
    private const val PROTOCOL_VERSION = 1
    private const val HEARTBEAT_TIMEOUT_MS = 90_000L
    private const val ROOM_TTL_MS = 2 * 60 * 60 * 1000L
    private const val DEFAULT_MAX_PEERS = 4
    private const val RECONNECT_GRACE_MS = 30_000L
    private const val DANMAKU_MAX_LEN = 200
    private const val WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"

    private val lock = Any()
    private val conns = HashSet<Conn>()
    private val connByDevice = HashMap<String, Conn>()
    private val roomsById = HashMap<String, Room>()
    private val roomsByCode = HashMap<String, Room>()

    @Volatile
    var running: Boolean = false
        private set

    @Volatile
    var lastError: String? = null
        private set

    fun isRunning(): Boolean = running

    private var appContext: Context? = null
    /** 单元测试注入：读取 web 静态资源（生产环境从 APK assets/www 读取） */
    internal var assetLoader: ((String) -> ByteArray?)? = null
    /** 单元测试注入：关闭 UDP 广播，避免测试环境端口占用 */
    internal var beaconEnabled: Boolean = true
    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null
    private var cleanupThread: Thread? = null
    private var beaconSocket: DatagramSocket? = null
    private var beaconThread: Thread? = null

    private class Conn(
        val socket: Socket,
        val input: InputStream,
        val output: OutputStream,
    ) {
        @Volatile var closed: Boolean = false
        var deviceId: String = "anon_" + genId("c")
        var peer: JSONObject? = null
        var roomId: String? = null
        var pending: Boolean = false
        var lastBeatAt: Long = System.currentTimeMillis()
        var connectedAt: Long = System.currentTimeMillis()
        var sawMessage: Boolean = false
        var isOwner: Boolean = false
        val writeLock = Any()
    }

    private class Room(
        val roomId: String,
        val roomCode: String,
        val qrToken: String,
        val mode: String,
        val maxPeers: Int,
        val ownerDeviceId: String,
        var expiresAt: Long,
        private val passwordHash: String?,
    ) {
        val createdAt: Long = System.currentTimeMillis()
        var danmaku: Boolean = true
        val members = LinkedHashMap<String, Conn>()
        val pending = LinkedHashMap<String, Conn>()

        fun hasPassword(): Boolean = passwordHash != null

        fun verifyPassword(password: String?): Boolean {
            if (passwordHash == null) return true
            if (password == null) return false
            return sha256Hex("$roomId:$password") == passwordHash
        }

        fun join(conn: Conn) {
            conn.roomId = roomId
            conn.isOwner = conn.deviceId == ownerDeviceId
            conn.pending = false
            pending.remove(conn.deviceId)
            members[conn.deviceId] = conn
        }

        fun addPending(conn: Conn): Boolean {
            if (members.size + pending.size >= maxPeers) return false
            conn.roomId = roomId
            conn.pending = true
            pending[conn.deviceId] = conn
            return true
        }

        fun leave(conn: Conn): Boolean {
            val current = members[conn.deviceId]
            if (current !== conn) {
                if (pending[conn.deviceId] === conn) pending.remove(conn.deviceId)
                return false
            }
            members.remove(conn.deviceId)
            pending.remove(conn.deviceId)
            return true
        }
    }

    // ---------- 对外控制 ----------

    /** 启动内置服务；返回 null 表示成功，否则返回失败原因 */
    @Synchronized
    fun start(context: Context?): String? {
        if (running) return null
        appContext = context?.applicationContext
        val ss = try {
            // InetSocketAddress(port) = 0.0.0.0 wildcard，监听全部网卡（Wi-Fi/热点/以太网）
            ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(SIGNAL_PORT), 64)
            }
        } catch (t: Throwable) {
            val msg = "端口 $SIGNAL_PORT 启动失败（可能被其他程序占用）：${t.message}"
            lastError = msg
            return msg
        }
        serverSocket = ss
        lastError = null
        running = true
        acceptThread = thread(name = "LinkCastHttp", isDaemon = true) { acceptLoop(ss) }
        cleanupThread = thread(name = "LinkCastCleanup", isDaemon = true) { cleanupLoop() }
        startBeacon()
        Log.i(TAG, "local server started on ${ss.localSocketAddress} (wildcard all interfaces)")
        return null
    }

    @Synchronized
    fun stop() {
        if (!running) return
        running = false
        lastError = null
        runCatching { serverSocket?.close() }
        serverSocket = null
        runCatching { beaconSocket?.close() }
        beaconSocket = null
        synchronized(lock) {
            for (conn in conns.toList()) {
                runCatching { conn.socket.close() }
                conn.closed = true
            }
            conns.clear()
            connByDevice.clear()
            roomsById.clear()
            roomsByCode.clear()
        }
        acceptThread = null
        cleanupThread = null
        beaconThread = null
        Log.i(TAG, "local server stopped")
    }

    data class LanEntry(val iface: String, val ip: String)

    /** 过滤掉蜂窝(rmnet/ccmni/pdp)、VPN(tun)、隧道等不可被局域网访问的接口 */
    private fun isLanUsableIface(name: String): Boolean {
        val n = name.lowercase()
        val excluded = listOf(
            "rmnet", "ccmni", "pdp", "ppp", "tun", "tap", "dummy",
            "sit", "ip6tnl", "v4-", "clat", "ifb", "bridge",
        )
        return excluded.none { n.startsWith(it) }
    }

    private fun ifaceRank(name: String): Int {
        val n = name.lowercase()
        return when {
            n.startsWith("wlan") || n.startsWith("wifi") || n.startsWith("swlan") ||
                n.startsWith("softap") || n.startsWith("ap") || n.startsWith("eth") ||
                n.startsWith("en") -> 0
            n.startsWith("p2p") -> 2
            else -> 1
        }
    }

    fun lanEntries(): List<LanEntry> {
        val out = ArrayList<LanEntry>()
        runCatching {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return@runCatching
            for (iface in ifaces) {
                if (!iface.isUp || iface.isLoopback || !isLanUsableIface(iface.name)) continue
                for (addr in iface.inetAddresses) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress && !addr.isLinkLocalAddress) {
                        val h = addr.hostAddress ?: continue
                        out.add(LanEntry(iface.name, h))
                    }
                }
            }
        }
        out.sortWith(compareBy<LanEntry>({ ifaceRank(it.iface) }, { it.iface }, { it.ip }))
        return out
    }

    fun lanAddresses(): List<String> = lanEntries().map { it.ip }.distinct()

    fun primaryLanAddress(): String = lanAddresses().firstOrNull() ?: "127.0.0.1"

    /** 给其他设备浏览器打开 / 填入「电脑地址」用的基址 */
    fun receiverBase(): String = "http://${primaryLanAddress()}:$WEB_PORT"

    // ---------- 网络接入 ----------

    private fun acceptLoop(ss: ServerSocket) {
        while (running) {
            val socket = try {
                ss.accept()
            } catch (t: Throwable) {
                if (running) Log.w(TAG, "accept failed: ${t.message}")
                break
            }
            runCatching { socket.tcpNoDelay = true }
            thread(name = "LinkCastConn", isDaemon = true) {
                try {
                    handleSocket(socket)
                } catch (t: Throwable) {
                    if (running) Log.d(TAG, "conn closed: ${t.message}")
                } finally {
                    runCatching { socket.close() }
                }
            }
        }
    }

    private fun handleSocket(socket: Socket) {
        val input = socket.getInputStream()
        val output = socket.getOutputStream()
        val head = readHttpHead(input) ?: return
        val lines = head.split("\r\n")
        val requestLine = lines.firstOrNull() ?: return
        val parts = requestLine.split(" ")
        if (parts.size < 2) return
        val method = parts[0]
        val rawPath = parts[1]
        val headers = HashMap<String, String>()
        for (i in 1 until lines.size) {
            val line = lines[i]
            val idx = line.indexOf(':')
            if (idx <= 0) continue
            headers[line.substring(0, idx).trim().lowercase()] = line.substring(idx + 1).trim()
        }
        val upgrade = headers["upgrade"]?.lowercase()
        if (upgrade == "websocket" && headers["sec-websocket-key"] != null) {
            handleWebSocket(socket, input, output, headers["sec-websocket-key"]!!)
            return
        }
        serveHttp(output, method, rawPath)
    }

    /** 逐字节读取 HTTP 头，避免把 WebSocket 第一帧误读进缓冲 */
    private fun readHttpHead(input: InputStream): String? {
        val buf = ByteArrayOutputStream()
        var b1 = 0
        var b2 = 0
        var b3 = 0
        var b4 = 0
        while (buf.size() < 16 * 1024) {
            val b = input.read()
            if (b < 0) return if (buf.size() > 0) buf.toString("UTF-8") else null
            buf.write(b)
            b1 = b2
            b2 = b3
            b3 = b4
            b4 = b
            if (b1 == 13 && b2 == 10 && b3 == 13 && b4 == 10) {
                return buf.toString("UTF-8").trimEnd('\r', '\n')
            }
        }
        return null
    }

    private fun serveHttp(output: OutputStream, method: String, rawPath: String) {
        val pathOnly = rawPath.substringBefore("?")
        val query = rawPath.substringAfter("?", "")
        try {
            when (pathOnly) {
                "/healthz" -> {
                    val body = synchronized(lock) {
                        JSONObject()
                            .put("ok", true)
                            .put("rooms", roomsById.size)
                            .put("peers", connByDevice.size)
                            .put("local", true)
                    }.toString().toByteArray(Charsets.UTF_8)
                    writeHttp(output, "200 OK", "application/json; charset=utf-8", body, "no-store", method == "HEAD")
                    return
                }
                "/net" -> {
                    val body = netInfoJson(query).toString().toByteArray(Charsets.UTF_8)
                    writeHttp(output, "200 OK", "application/json; charset=utf-8", body, "no-store", method == "HEAD")
                    return
                }
                "/stats" -> {
                    val body = synchronized(lock) {
                        JSONObject()
                            .put("rooms", JSONArray())
                            .put("devices", JSONArray())
                    }.toString().toByteArray(Charsets.UTF_8)
                    writeHttp(output, "200 OK", "application/json; charset=utf-8", body, "no-store", method == "HEAD")
                    return
                }
            }
            val ctx = appContext
            val decoded = runCatching { URLDecoder.decode(pathOnly, "UTF-8") }.getOrDefault("/")
            val rel = when {
                decoded == "/" || decoded.isEmpty() -> "index.html"
                else -> decoded.trimStart('/')
            }
            if (rel.contains("..")) {
                writeHttp(output, "403 Forbidden", "text/plain; charset=utf-8", "forbidden".toByteArray(), "no-store", method == "HEAD")
                return
            }
            var bytes: ByteArray? = null
            var served = rel
            try {
                bytes = assetLoader?.invoke(rel)
                    ?: ctx?.assets?.open("www/$rel")?.use { it.readBytes() }
            } catch (_: Exception) {
                bytes = null
            }
            if (bytes == null) {
                // SPA 路由回退到 index.html
                try {
                    served = "index.html"
                    bytes = assetLoader?.invoke("index.html")
                        ?: ctx?.assets?.open("www/index.html")?.use { it.readBytes() }
                } catch (_: Exception) {
                    bytes = null
                }
            }
            if (bytes == null) {
                val msg = "LinkCast 本机服务已启动，但未找到内置网页资源。请重新构建安装包。"
                writeHttp(output, "404 Not Found", "text/plain; charset=utf-8", msg.toByteArray(Charsets.UTF_8), "no-store", method == "HEAD")
                return
            }
            val mime = mimeOf(served)
            val cache = if (served.endsWith("index.html")) "no-cache" else "public, max-age=3600"
            writeHttp(output, "200 OK", mime, bytes, cache, method == "HEAD")
        } catch (t: Throwable) {
            Log.d(TAG, "http error: ${t.message}")
        }
    }

    private fun writeHttp(
        output: OutputStream,
        status: String,
        contentType: String,
        body: ByteArray,
        cacheControl: String,
        headOnly: Boolean,
    ) {
        val header = buildString {
            append("HTTP/1.1 ").append(status).append("\r\n")
            append("Content-Type: ").append(contentType).append("\r\n")
            append("Content-Length: ").append(body.size).append("\r\n")
            append("Cache-Control: ").append(cacheControl).append("\r\n")
            append("Access-Control-Allow-Origin: *\r\n")
            append("Connection: close\r\n\r\n")
        }
        output.write(header.toByteArray(Charsets.UTF_8))
        if (!headOnly) output.write(body)
        output.flush()
    }

    private fun mimeOf(path: String): String {
        val ext = path.substringAfterLast('.', "").lowercase()
        return when (ext) {
            "html" -> "text/html; charset=utf-8"
            "js", "mjs" -> "text/javascript; charset=utf-8"
            "css" -> "text/css; charset=utf-8"
            "json", "map" -> "application/json; charset=utf-8"
            "svg" -> "image/svg+xml"
            "png" -> "image/png"
            "jpg", "jpeg" -> "image/jpeg"
            "ico" -> "image/x-icon"
            "woff" -> "font/woff"
            "woff2" -> "font/woff2"
            else -> "application/octet-stream"
        }
    }

    private fun netInfoJson(query: String): JSONObject {
        val params = HashMap<String, String>()
        for (pair in query.split("&")) {
            val idx = pair.indexOf('=')
            if (idx > 0) params[pair.substring(0, idx)] = URLDecoder.decode(pair.substring(idx + 1), "UTF-8")
        }
        // 本机服务的网页始终由同一个 :8787 端口托管，忽略外部误传的旧端口（如 5173）
        val webPort = WEB_PORT.toString()
        val webScheme = "http"
        val list = ArrayList<JSONObject>()
        runCatching {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return@runCatching
            for (iface in ifaces) {
                if (!iface.isUp || iface.isLoopback || !isLanUsableIface(iface.name)) continue
                for (addr in iface.inetAddresses) {
                    if (addr.isLoopbackAddress) continue
                    val isV6 = addr is Inet6Address
                    val address = (addr.hostAddress ?: continue).substringBefore("%")
                    val host = if (isV6) "[$address]" else address
                    val linkLocal = addr.isLinkLocalAddress
                    list.add(
                        JSONObject()
                            .put("iface", iface.name)
                            .put("family", if (isV6) "IPv6" else "IPv4")
                            .put("address", address)
                            .put("host", host)
                            .put("linkLocal", linkLocal)
                            .put("webUrl", "$webScheme://$host:$webPort/")
                            .put("signalUrl", "ws://$host:$SIGNAL_PORT")
                            .put("_rank", ifaceRank(iface.name)),
                    )
                }
            }
        }
        list.sortWith(
            compareBy<JSONObject> {
                val link = it.optBoolean("linkLocal")
                val ipv4 = it.optString("family") == "IPv4"
                it.optInt("_rank", 1) * 4 + (if (link) 2 else if (ipv4) 0 else 1)
            }.thenBy { it.optString("iface") },
        )
        for (item in list) item.remove("_rank")
        val arr = JSONArray()
        for (item in list) arr.put(item)
        return JSONObject()
            .put("ok", true)
            .put("hostname", "${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}")
            .put("webPort", webPort)
            .put("signalPort", SIGNAL_PORT)
            .put("webScheme", webScheme)
            .put("addresses", arr)
    }

    // ---------- WebSocket 协议 ----------

    private fun handleWebSocket(socket: Socket, input: InputStream, output: OutputStream, key: String) {
        val accept = java.util.Base64.getEncoder().encodeToString(sha1((key + WS_GUID).toByteArray(Charsets.UTF_8)))
        val resp = "HTTP/1.1 101 Switching Protocols\r\n" +
            "Upgrade: websocket\r\n" +
            "Connection: Upgrade\r\n" +
            "Sec-WebSocket-Accept: $accept\r\n\r\n"
        output.write(resp.toByteArray(Charsets.UTF_8))
        output.flush()
        runCatching { socket.soTimeout = 0 }

        val conn = Conn(socket, input, output)
        synchronized(lock) { conns.add(conn) }
        val fragments = ByteArrayOutputStream()
        var fragmentOpcode = -1
        try {
            while (running && !conn.closed) {
                val frame = readFrame(input) ?: break
                when (frame.opcode) {
                    0x0 -> {
                        if (fragmentOpcode == 0x1) {
                            fragments.write(frame.payload)
                            if (frame.fin) {
                                onTextMessage(conn, fragments.toString("UTF-8"))
                                fragments.reset()
                                fragmentOpcode = -1
                            }
                        }
                    }
                    0x1 -> {
                        if (frame.fin) {
                            onTextMessage(conn, String(frame.payload, Charsets.UTF_8))
                        } else {
                            fragments.reset()
                            fragments.write(frame.payload)
                            fragmentOpcode = 0x1
                        }
                    }
                    0x8 -> {
                        runCatching { synchronized(conn.writeLock) { wsSendClose(output, 1000, "") } }
                        break
                    }
                    0x9 -> runCatching { synchronized(conn.writeLock) { wsSendFrame(output, 0xA, frame.payload) } }
                    0xA -> Unit
                    else -> Unit
                }
            }
        } catch (t: Throwable) {
            if (running) Log.d(TAG, "ws read ended: ${t.message}")
        } finally {
            synchronized(lock) { dropConnLocked(conn, "disconnect") }
        }
    }

    private class Frame(val fin: Boolean, val opcode: Int, val payload: ByteArray)

    private fun readFrame(input: InputStream): Frame? {
        val b0 = input.read()
        if (b0 < 0) return null
        val b1 = input.read()
        if (b1 < 0) return null
        val fin = (b0 and 0x80) != 0
        val opcode = b0 and 0x0F
        val masked = (b1 and 0x80) != 0
        var len = (b1 and 0x7F).toLong()
        if (len == 126L) {
            val b = readFully(input, 2) ?: return null
            len = (((b[0].toInt() and 0xFF) shl 8) or (b[1].toInt() and 0xFF)).toLong()
        } else if (len == 127L) {
            val b = readFully(input, 8) ?: return null
            var v = 0L
            for (i in 0 until 8) v = (v shl 8) or (b[i].toLong() and 0xFF)
            len = v
        }
        if (len < 0 || len > 4 * 1024 * 1024) return null
        val mask = if (masked) readFully(input, 4) ?: return null else null
        val payload = readFully(input, len.toInt()) ?: return null
        if (mask != null) {
            for (i in payload.indices) payload[i] = (payload[i].toInt() xor mask[i % 4].toInt()).toByte()
        }
        return Frame(fin, opcode, payload)
    }

    private fun readFully(input: InputStream, len: Int): ByteArray? {
        val buf = ByteArray(len)
        var off = 0
        while (off < len) {
            val n = input.read(buf, off, len - off)
            if (n < 0) return null
            off += n
        }
        return buf
    }

    private fun wsSendFrame(output: OutputStream, opcode: Int, payload: ByteArray) {
        val header = ByteArrayOutputStream()
        header.write(0x80 or (opcode and 0x0F))
        val len = payload.size.toLong()
        when {
            len < 126 -> header.write(len.toInt())
            len <= 0xFFFF -> {
                header.write(126)
                header.write(((len shr 8) and 0xFF).toInt())
                header.write((len and 0xFF).toInt())
            }
            else -> {
                header.write(127)
                for (i in 7 downTo 0) header.write(((len shr (8 * i)) and 0xFF).toInt())
            }
        }
        output.write(header.toByteArray())
        output.write(payload)
        output.flush()
    }

    private fun wsSendClose(output: OutputStream, code: Int, reason: String) {
        val reasonBytes = reason.toByteArray(Charsets.UTF_8)
        val payload = ByteArray(2 + reasonBytes.size)
        payload[0] = ((code shr 8) and 0xFF).toByte()
        payload[1] = (code and 0xFF).toByte()
        System.arraycopy(reasonBytes, 0, payload, 2, reasonBytes.size)
        wsSendFrame(output, 0x8, payload)
    }

    private fun send(conn: Conn, type: String, payload: JSONObject) {
        if (conn.closed) return
        val env = JSONObject()
            .put("v", PROTOCOL_VERSION)
            .put("id", genId("m"))
            .put("ts", System.currentTimeMillis())
            .put("type", type)
            .put("payload", payload)
        val text = env.toString()
        synchronized(conn.writeLock) {
            if (conn.closed) return
            try {
                wsSendFrame(conn.output, 0x1, text.toByteArray(Charsets.UTF_8))
            } catch (t: Throwable) {
                conn.closed = true
            }
        }
    }

    private fun sendError(conn: Conn, code: Int, message: String, retryable: Boolean = false) {
        send(conn, "error", JSONObject().put("code", code).put("message", message).put("retryable", retryable))
    }

    private fun onTextMessage(conn: Conn, text: String) {
        synchronized(lock) {
            conn.sawMessage = true
            val parsed = try {
                JSONObject(text)
            } catch (_: Exception) {
                sendError(conn, 6001, "信封无效: not_json")
                return
            }
            val v = parsed.opt("v")
            val id = parsed.opt("id") as? String
            val ts = parsed.opt("ts")
            val type = parsed.opt("type") as? String
            val payload = parsed.opt("payload") as? JSONObject
            if (v !is Number || v.toInt() != PROTOCOL_VERSION) {
                sendError(conn, 6001, "信封无效: bad_version")
                return
            }
            if (id.isNullOrEmpty()) {
                sendError(conn, 6001, "信封无效: bad_id")
                return
            }
            if (ts !is Number) {
                sendError(conn, 6001, "信封无效: bad_ts")
                return
            }
            if (type.isNullOrEmpty()) {
                sendError(conn, 6001, "信封无效: bad_type")
                return
            }
            if (payload == null) {
                sendError(conn, 6001, "信封无效: bad_payload")
                return
            }
            conn.lastBeatAt = System.currentTimeMillis()
            try {
                dispatch(conn, type, payload)
            } catch (t: Throwable) {
                Log.w(TAG, "dispatch $type failed: ${t.message}")
                sendError(conn, 6000, "服务内部错误", true)
            }
        }
    }

    private fun dispatch(conn: Conn, type: String, payload: JSONObject) {
        when (type) {
            "room.create" -> handleCreate(conn, payload)
            "room.join" -> handleJoin(conn, payload)
            "room.leave" -> {
                val reason = payload.opt("reason") as? String ?: "leave"
                leaveRoomLocked(conn, reason)
            }
            "room.approve" -> handleApprove(conn, payload)
            "room.reject" -> handleReject(conn, payload)
            "room.kick" -> handleKick(conn, payload)
            "rtc.offer", "rtc.answer", "rtc.candidate", "rtc.restart" -> handleRtc(conn, type, payload)
            "ctrl.request", "ctrl.grant", "ctrl.revoke" -> handleCtrl(conn, type, payload)
            "room.danmaku" -> handleDanmakuSet(conn, payload)
            "danmaku.send" -> handleDanmakuSend(conn, payload)
            "relay.assign" -> sendError(conn, 5001, "中继服务未配置", true)
            "stats.report" -> {
                roomOf(conn)?.expiresAt = System.currentTimeMillis() + ROOM_TTL_MS
                send(conn, "stats.ack", JSONObject().put("ok", true))
            }
            "ping" -> {
                roomOf(conn)?.expiresAt = System.currentTimeMillis() + ROOM_TTL_MS
                send(conn, "pong", JSONObject().put("t", System.currentTimeMillis()))
            }
            else -> sendError(conn, 6001, "未知消息类型: $type")
        }
    }

    // ---------- 房间逻辑 ----------

    private fun roomOf(conn: Conn): Room? = conn.roomId?.let { roomsById[it] }

    private fun isPeer(o: JSONObject?): Boolean {
        if (o == null) return false
        val deviceId = o.opt("deviceId") as? String
        return !deviceId.isNullOrEmpty() &&
            o.opt("deviceName") is String &&
            o.opt("platform") is String &&
            o.opt("role") is String &&
            o.opt("caps") is JSONObject &&
            o.opt("joinedAt") is Number
    }

    private fun checkDuplicateDevice(conn: Conn, device: JSONObject) {
        val deviceId = device.optString("deviceId")
        val existing = connByDevice[deviceId]
        if (existing != null && existing !== conn) {
            send(existing, "room.kicked", JSONObject().put("reason", "duplicate_device"))
            dropConnLocked(existing, "disconnect", 4011, "duplicate device")
        }
    }

    private fun attachPeer(conn: Conn, device: JSONObject) {
        val deviceId = device.optString("deviceId")
        if (conn.deviceId != deviceId) {
            if (connByDevice[conn.deviceId] === conn) connByDevice.remove(conn.deviceId)
            conn.deviceId = deviceId
        }
        conn.peer = device
        connByDevice[deviceId] = conn
    }

    private fun handleCreate(conn: Conn, payload: JSONObject) {
        val device = payload.optJSONObject("device")
        if (!isPeer(device)) {
            sendError(conn, 6001, "invalid device payload")
            return
        }
        if (roomOf(conn) != null) leaveRoomLocked(conn, "recreate")
        checkDuplicateDevice(conn, device!!)
        attachPeer(conn, device)
        val mode = payload.optString("mode")
        if (mode != "open" && mode != "approval" && mode != "password") {
            sendError(conn, 6001, "invalid room mode")
            return
        }
        val desiredCode = (payload.opt("roomCode") as? String)?.trim().orEmpty()
        if (Regex("^\\d{6}$").matches(desiredCode)) {
            val existing = roomsByCode[desiredCode]
            if (existing != null) {
                val sameOwner = existing.ownerDeviceId == conn.deviceId
                val hasOtherLivePeer = existing.members.values.any { p ->
                    p.deviceId != conn.deviceId && connByDevice[p.deviceId] === p && !p.closed
                }
                if (sameOwner) {
                    existing.join(conn)
                    existing.expiresAt = System.currentTimeMillis() + ROOM_TTL_MS
                    conn.isOwner = true
                    send(conn, "room.state", JSONObject().put("room", roomSummary(existing)))
                    send(conn, "entitlement.update", JSONObject().put("entitlement", entitlement()))
                    broadcastRoom(existing, "peer.joined", JSONObject().put("peer", conn.peer), conn.deviceId)
                    return
                }
                if (!hasOtherLivePeer) {
                    deleteRoomLocked(existing)
                } else {
                    sendError(conn, 6001, "房间号已被占用")
                    return
                }
            }
        }
        val password = payload.opt("password") as? String
        if (mode == "password" && (password == null || password.length < 4)) {
            sendError(conn, 6001, "password mode requires password (>=4 chars)")
            return
        }
        val roomCode = if (desiredCode.isNotEmpty()) {
            if (!Regex("^\\d{6}$").matches(desiredCode)) {
                sendError(conn, 6001, "房间号必须为 6 位数字")
                return
            }
            desiredCode
        } else {
            generateRoomCode()
        }
        val roomId = genId("rm")
        val qrToken = "$roomId.${genId("qt").substring(3)}"
        val maxPeers = if (payload.has("maxPeers")) {
            payload.optInt("maxPeers", DEFAULT_MAX_PEERS).coerceIn(1, 16)
        } else {
            DEFAULT_MAX_PEERS
        }
        val ttlMs = if (payload.has("ttlMs")) payload.optLong("ttlMs", ROOM_TTL_MS) else ROOM_TTL_MS
        val pwdHash = if (mode == "password" && password != null) sha256Hex("$roomId:$password") else null
        val room = Room(
            roomId = roomId,
            roomCode = roomCode,
            qrToken = qrToken,
            mode = mode,
            maxPeers = maxPeers,
            ownerDeviceId = conn.deviceId,
            expiresAt = System.currentTimeMillis() + ttlMs,
            passwordHash = pwdHash,
        )
        roomsById[roomId] = room
        roomsByCode[roomCode] = room
        room.join(conn)
        conn.isOwner = true
        Log.i(TAG, "room created $roomCode mode=$mode by=${conn.deviceId}")
        send(conn, "room.state", JSONObject().put("room", roomSummary(room)))
        send(conn, "entitlement.update", JSONObject().put("entitlement", entitlement()))
    }

    private fun handleJoin(conn: Conn, payload: JSONObject) {
        val device = payload.optJSONObject("device")
        if (!isPeer(device)) {
            sendError(conn, 6001, "invalid device payload")
            return
        }
        val kind = payload.optString("kind")
        val room: Room?
        if (kind == "code") {
            val code = payload.optString("roomCode")
            if (!Regex("^\\d{6}$").matches(code)) {
                sendError(conn, 6001, "房间码应为 6 位数字")
                return
            }
            room = roomsByCode[code]
            if (room == null) {
                sendError(conn, 4001, "房间不存在")
                return
            }
        } else if (kind == "qr") {
            val token = payload.optString("qrToken")
            if (token.length < 8 || token.length > 96) {
                sendError(conn, 6001, "无效二维码载荷")
                return
            }
            val roomId = token.substringBefore(".")
            room = roomsById[roomId]
            if (room == null) {
                sendError(conn, 4001, "二维码已失效", true)
                return
            }
        } else {
            sendError(conn, 6001, "invalid join kind")
            return
        }
        if (System.currentTimeMillis() >= room.expiresAt) {
            deleteRoomLocked(room)
            sendError(conn, 4002, "房间已过期")
            return
        }
        if (roomOf(conn) != null) leaveRoomLocked(conn, "switch")
        checkDuplicateDevice(conn, device!!)
        attachPeer(conn, device)
        val joinPassword = payload.opt("password") as? String
        if (!room.verifyPassword(joinPassword)) {
            sendError(conn, 4003, "房间密码错误")
            return
        }
        if (room.mode == "approval" && conn.deviceId != room.ownerDeviceId) {
            if (!room.addPending(conn)) {
                sendError(conn, 4005, "房间已满员")
                return
            }
            val owner = room.members[room.ownerDeviceId]
            if (owner != null) {
                send(owner, "room.approval_request", JSONObject().put("peer", conn.peer))
            }
            send(conn, "room.pending", JSONObject().put("reason", "pending").put("roomId", room.roomId))
            send(
                conn,
                "room.state",
                JSONObject().put("room", roomSummary(room, emptyPeers = true)),
            )
            return
        }
        if (room.members.size >= room.maxPeers) {
            sendError(conn, 4005, "房间已满员")
            return
        }
        room.join(conn)
        room.expiresAt = System.currentTimeMillis() + ROOM_TTL_MS
        send(conn, "room.state", JSONObject().put("room", roomSummary(room)))
        send(conn, "entitlement.update", JSONObject().put("entitlement", entitlement()))
        broadcastRoom(room, "peer.joined", JSONObject().put("peer", conn.peer), conn.deviceId)
        Log.i(TAG, "peer ${conn.deviceId} joined ${room.roomCode}")
    }

    private fun requireRoom(conn: Conn): Room? {
        val room = roomOf(conn)
        if (room == null) sendError(conn, 4007, "尚未加入房间")
        return room
    }

    private fun handleApprove(conn: Conn, payload: JSONObject) {
        val room = requireRoom(conn) ?: return
        if (conn.deviceId != room.ownerDeviceId) {
            sendError(conn, 4007, "仅房主可审批")
            return
        }
        val deviceId = payload.optString("deviceId")
        val approved = room.pending[deviceId]
        if (approved == null) {
            sendError(conn, 6001, "该设备不在待审列表")
            return
        }
        room.pending.remove(deviceId)
        room.join(approved)
        room.expiresAt = System.currentTimeMillis() + ROOM_TTL_MS
        send(approved, "room.approved", JSONObject().put("roomId", room.roomId))
        send(approved, "room.state", JSONObject().put("room", roomSummary(room)))
        send(approved, "entitlement.update", JSONObject().put("entitlement", entitlement()))
        broadcastRoom(room, "peer.joined", JSONObject().put("peer", approved.peer), approved.deviceId)
    }

    private fun handleReject(conn: Conn, payload: JSONObject) {
        val room = requireRoom(conn) ?: return
        if (conn.deviceId != room.ownerDeviceId) {
            sendError(conn, 4007, "仅房主可审批")
            return
        }
        val deviceId = payload.optString("deviceId")
        val rejected = room.pending.remove(deviceId)
        if (rejected != null) {
            rejected.pending = false
            rejected.roomId = null
            send(rejected, "room.rejected", JSONObject().put("reason", "rejected_by_owner"))
        }
    }

    private fun handleKick(conn: Conn, payload: JSONObject) {
        val room = requireRoom(conn) ?: return
        if (conn.deviceId != room.ownerDeviceId) {
            sendError(conn, 4007, "仅房主可踢除设备")
            return
        }
        val target = payload.optString("deviceId")
        if (target == conn.deviceId) return
        val victim = room.members[target] ?: room.pending[target]
        if (victim == null) {
            sendError(conn, 6001, "设备不在此房间")
            return
        }
        send(victim, "room.kicked", JSONObject().put("reason", "kicked_by_owner"))
        dropConnLocked(victim, "kicked", 4003, "kicked")
    }

    private fun handleRtc(conn: Conn, type: String, payload: JSONObject) {
        val room = requireRoom(conn) ?: return
        val to = payload.opt("to") as? String
        if (to.isNullOrEmpty()) {
            sendError(conn, 6001, "invalid rtc payload")
            return
        }
        val sdp = payload.opt("sdp")
        val candidate = payload.opt("candidate")
        if (sdp != null && sdp !is String && sdp != JSONObject.NULL) {
            sendError(conn, 6001, "invalid rtc payload")
            return
        }
        if (candidate != null && candidate !is String && candidate != JSONObject.NULL) {
            sendError(conn, 6001, "invalid rtc payload")
            return
        }
        val target = room.members[to]
        if (target == null) {
            sendError(conn, 4007, "目标设备不在线", true)
            return
        }
        val candidateStr = candidate as? String
        val targetPlatform = target.peer?.optString("platform") ?: ""
        if (type == "rtc.candidate" && candidateStr != null &&
            candidateStr.contains(".local") && targetPlatform in listOf("android", "ios", "tv")
        ) {
            thread(name = "LinkCastMdns", isDaemon = true) {
                val resolved = resolveMdnsCandidate(candidateStr)
                val out = JSONObject(payload.toString()).put("from", conn.deviceId).put("candidate", resolved)
                send(target, type, out)
            }
            return
        }
        send(target, type, JSONObject(payload.toString()).put("from", conn.deviceId))
    }

    private fun resolveMdnsCandidate(candidate: String): String {
        val parts = candidate.split(" ")
        val host = parts.getOrNull(4)
        if (host == null || !host.lowercase().endsWith(".local")) return candidate
        var ip: String? = null
        val lookup = thread(name = "LinkCastMdnsLookup", isDaemon = true) {
            runCatching { ip = InetAddress.getByName(host).hostAddress }.getOrNull()
        }
        lookup.join(2000)
        val resolved = ip ?: return candidate
        val copy = parts.toMutableList()
        copy[4] = resolved
        return copy.joinToString(" ")
    }

    private fun handleCtrl(conn: Conn, type: String, payload: JSONObject) {
        val room = requireRoom(conn) ?: return
        val to = payload.optString("to")
        val target = room.members[to]
        if (target == null) {
            sendError(conn, 4007, "目标设备不在线", true)
            return
        }
        if ((type == "ctrl.grant" || type == "ctrl.revoke") &&
            payload.optString("scope") == "file" &&
            conn.deviceId != room.ownerDeviceId
        ) {
            sendError(conn, 4007, "仅房主可授予或收回文件上传权限")
            return
        }
        send(target, type, JSONObject(payload.toString()).put("from", conn.deviceId))
    }

    private fun handleDanmakuSet(conn: Conn, payload: JSONObject) {
        val room = requireRoom(conn) ?: return
        if (conn.deviceId != room.ownerDeviceId) {
            sendError(conn, 4007, "仅房主可设置弹幕开关")
            return
        }
        val enabled = payload.opt("enabled")
        if (enabled !is Boolean) {
            sendError(conn, 6001, "enabled 必须为布尔值")
            return
        }
        room.danmaku = enabled
        broadcastRoom(room, "room.danmaku", JSONObject().put("enabled", enabled))
    }

    private fun handleDanmakuSend(conn: Conn, payload: JSONObject) {
        val room = requireRoom(conn) ?: return
        if (!room.danmaku) {
            sendError(conn, 6001, "房主已关闭弹幕")
            return
        }
        val text = payload.optString("text")
            .replace(Regex("[\\r\\n\\t]+"), " ")
            .trim()
            .take(DANMAKU_MAX_LEN)
        if (text.isEmpty()) return
        val rawColor = payload.optString("color").trim()
        val color = if (Regex("^#[0-9a-fA-F]{6}$").matches(rawColor)) rawColor.uppercase() else null
        val msg = JSONObject()
            .put("id", genId("dm"))
            .put("from", conn.deviceId)
            .put("deviceName", conn.peer?.optString("deviceName") ?: "")
            .put("text", text)
            .put("ts", System.currentTimeMillis())
        if (color != null) msg.put("color", color)
        broadcastRoom(room, "danmaku.new", msg)
    }

    private fun broadcastRoom(room: Room, type: String, payload: JSONObject, exceptDeviceId: String? = null) {
        for (member in room.members.values.toList()) {
            if (member.deviceId == exceptDeviceId) continue
            send(member, type, payload)
        }
    }

    private fun leaveRoomLocked(conn: Conn, reason: String) {
        val room = roomOf(conn)
        val wasMember = room?.leave(conn) ?: false
        conn.roomId = null
        conn.isOwner = false
        conn.pending = false
        if (room == null) return
        if (!wasMember) return
        broadcastRoom(room, "peer.left", JSONObject().put("deviceId", conn.deviceId).put("reason", reason))
        if (room.members.isEmpty()) {
            if (reason == "disconnect" || reason == "heartbeat_timeout") {
                room.expiresAt = minOf(room.expiresAt, System.currentTimeMillis() + RECONNECT_GRACE_MS)
            } else {
                deleteRoomLocked(room)
            }
        }
    }

    private fun dropConnLocked(conn: Conn, reason: String, wsCode: Int? = null, wsReason: String = "") {
        if (!conns.remove(conn)) {
            conn.closed = true
            runCatching { conn.socket.close() }
            return
        }
        if (wsCode != null) {
            runCatching {
                synchronized(conn.writeLock) { wsSendClose(conn.output, wsCode, wsReason) }
            }
        }
        conn.closed = true
        leaveRoomLocked(conn, reason)
        if (connByDevice[conn.deviceId] === conn) connByDevice.remove(conn.deviceId)
        runCatching { conn.socket.close() }
    }

    private fun deleteRoomLocked(room: Room) {
        roomsById.remove(room.roomId)
        if (roomsByCode[room.roomCode] === room) roomsByCode.remove(room.roomCode)
    }

    private fun roomSummary(room: Room, emptyPeers: Boolean = false): JSONObject {
        val peers = JSONArray()
        if (!emptyPeers) {
            for (member in room.members.values) {
                member.peer?.let { peers.put(it) }
            }
        }
        return JSONObject()
            .put("roomId", room.roomId)
            .put("roomCode", room.roomCode)
            .put("qrToken", room.qrToken)
            .put("createdAt", room.createdAt)
            .put("expiresAt", room.expiresAt)
            .put("mode", room.mode)
            .put("state", "open")
            .put("ownerDeviceId", room.ownerDeviceId)
            .put("maxPeers", room.maxPeers)
            .put("hasPassword", room.hasPassword())
            .put("danmaku", room.danmaku)
            .put("peers", peers)
    }

    private fun entitlement(): JSONObject = JSONObject()
        .put("plan", "free")
        .put(
            "features",
            JSONObject()
                .put("relay", false)
                .put("ultrahd", false)
                .put("multiCast", false)
                .put("extendedDisplay", false)
                .put("cloudRecord", false)
                .put("sso", false),
        )
        .put("relayQuotaBytes", 0)
        .put("relayUsedBytes", 0)
        .put("expiresAt", JSONObject.NULL)

    private fun cleanupLoop() {
        while (running) {
            try {
                Thread.sleep(2000)
            } catch (_: InterruptedException) {
                break
            }
            if (!running) break
            synchronized(lock) {
                val now = System.currentTimeMillis()
                for (conn in conns.toList()) {
                    if (!conn.sawMessage && now - conn.connectedAt > 20_000) {
                        dropConnLocked(conn, "disconnect", 4007, "idle connection")
                        continue
                    }
                    if (now - conn.lastBeatAt > HEARTBEAT_TIMEOUT_MS) {
                        dropConnLocked(conn, "heartbeat_timeout", 4008, "heartbeat timeout")
                    }
                }
                for (room in roomsById.values.toList()) {
                    if (now >= room.expiresAt) {
                        for (member in room.members.values.toList()) {
                            send(member, "room.ended", JSONObject().put("reason", "expired"))
                            member.roomId = null
                        }
                        deleteRoomLocked(room)
                    }
                }
            }
        }
    }

    private fun generateRoomCode(): String {
        while (true) {
            val code = (100000 + (Math.random() * 900000).toInt()).toString()
            if (!roomsByCode.containsKey(code)) return code
        }
    }

    // ---------- UDP 自动发现广播 ----------

    private fun beaconPayload(): String = JSONObject()
        .put("service", "linkcast")
        .put("version", 1)
        .put("name", "${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}")
        .put("platform", "android")
        .put("signalPort", SIGNAL_PORT)
        .put("webPort", WEB_PORT.toString())
        .put("webScheme", "http")
        .toString()

    private fun broadcastBeacon(sock: DatagramSocket) {
        val data = beaconPayload().toByteArray(Charsets.UTF_8)
        val targets = LinkedHashSet<String>()
        targets.add("255.255.255.255")
        runCatching {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return@runCatching
            for (iface in ifaces) {
                if (!iface.isUp || iface.isLoopback) continue
                for (ia in iface.interfaceAddresses) {
                    val b = ia.broadcast
                    if (b is Inet4Address) b.hostAddress?.let { targets.add(it) }
                }
            }
        }
        for (addr in targets) {
            runCatching {
                sock.send(DatagramPacket(data, data.size, InetAddress.getByName(addr), DISCOVERY_PORT))
            }
        }
    }

    private fun startBeacon() {
        if (!beaconEnabled) return
        try {
            val sock = DatagramSocket(null).apply {
                reuseAddress = true
                broadcast = true
                bind(InetSocketAddress(DISCOVERY_PORT))
            }
            beaconSocket = sock
            beaconThread = thread(name = "LinkCastBeacon", isDaemon = true) {
                val buf = ByteArray(1024)
                var lastSend = 0L
                while (running) {
                    val now = System.currentTimeMillis()
                    if (now - lastSend >= 2000) {
                        broadcastBeacon(sock)
                        lastSend = now
                    }
                    try {
                        sock.soTimeout = 500
                        val packet = DatagramPacket(buf, buf.size)
                        sock.receive(packet)
                        val text = String(packet.data, 0, packet.length).trim()
                        if (text == "LINKCAST_DISCOVER") {
                            val reply = beaconPayload().toByteArray(Charsets.UTF_8)
                            runCatching {
                                sock.send(DatagramPacket(reply, reply.size, packet.address, packet.port))
                            }
                        }
                    } catch (_: SocketTimeoutException) {
                        // 继续循环，按 2 秒节流广播
                    } catch (_: Throwable) {
                        if (!running) break
                    }
                }
            }
        } catch (t: Throwable) {
            Log.d(TAG, "beacon disabled: ${t.message}")
        }
    }

    private fun httpOk(host: String): Boolean = runCatching {
        val h = if (host.contains(':') && !host.startsWith("[")) "[$host]" else host
        val conn = java.net.URL("http://$h:$SIGNAL_PORT/healthz").openConnection() as java.net.HttpURLConnection
        conn.connectTimeout = 2000
        conn.readTimeout = 2000
        conn.requestMethod = "GET"
        val ok = conn.responseCode == 200
        runCatching { conn.inputStream.close() }
        conn.disconnect()
        ok
    }.getOrDefault(false)

    /** 从 App 内部访问回环 + Wi-Fi 局域网地址，确认端口在所有网卡上真正可访问 */
    fun selfCheck(): Boolean {
        if (!httpOk("127.0.0.1")) return false
        val entries = lanEntries()
        if (entries.isEmpty()) return true
        return entries.any { httpOk(it.ip) }
    }

    // ---------- 工具 ----------

    private fun genId(prefix: String): String =
        prefix + "_" + UUID.randomUUID().toString().replace("-", "").take(16)

    private fun sha1(bytes: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-1").digest(bytes)

    private fun sha256Hex(text: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }
}
