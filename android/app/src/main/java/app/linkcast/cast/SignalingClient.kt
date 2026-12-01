package app.linkcast.cast

import android.os.Handler
import android.os.Looper
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.util.ArrayDeque
import java.util.concurrent.TimeUnit

/**
 * 信令 WebSocket 客户端：
 * - 出站队列（连接前/重连时缓冲，冲刷后按序发送）
 * - 心跳 ping 10s / 服务端 25s 判离（§6.5）
 * - 断线指数退避重连 0.5→15s（§6.5）
 * 回调统一投递到主线程。
 */
class SignalingClient(
    url: String,
    private val onMessage: (type: String, payload: JSONObject) -> Unit,
    private val onStatus: (status: String) -> Unit,
    /** 连接失败原因（用于日志，便于区分“服务没开/端口不通/被服务端关闭”） */
    private val onError: ((message: String) -> Unit)? = null,
) {
    private val client = OkHttpClient.Builder()
        .pingInterval(20, TimeUnit.SECONDS)
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.SECONDS)
        .build()

    @Volatile
    private var request: Request = Request.Builder().url(url).build()

    @Volatile
    private var ws: WebSocket? = null

    @Volatile
    private var closedByUser = false

    @Volatile
    private var connected = false

    /** 最近一次收到服务端消息的时间（用于发现半开连接） */
    @Volatile
    private var lastInboundAt = 0L

    private var attempt = 0
    private val main = Handler(Looper.getMainLooper())
    private val outbox = ArrayDeque<JSONObject>()
    private var pingRunnable: Runnable? = null

    val isConnected: Boolean get() = connected

    fun connect() {
        closedByUser = false
        openSocket()
    }

    /** 更新信令地址（用户改 IP 后重连） */
    fun updateUrl(url: String) {
        request = Request.Builder().url(url).build()
        if (!closedByUser) {
            ws?.close(1000, "url change")
            ws = null
            attempt = 0
            openSocket()
        }
    }

    private fun openSocket() {
        if (closedByUser) return
        main.post { onStatus(if (attempt == 0) "connecting" else "reconnecting") }
        ws = client.newWebSocket(request, listener)
    }

    fun send(type: String, payload: JSONObject) {
        val msg = Msg.envelope(type, payload)
        if (connected) {
            ws?.send(msg.toString())
        } else {
            synchronized(outbox) { outbox.addLast(msg) }
        }
    }

    fun close() {
        closedByUser = true
        stopPing()
        val socket = ws
        ws = null
        connected = false
        socket?.close(1000, "client close")
        main.post { onStatus("closed") }
    }

    private fun startPing() {
        stopPing()
        val r = object : Runnable {
            override fun run() {
                if (!connected) return
                // 半开连接：TCP 还在但服务端早已失联，主动断开触发重连
                val now = System.currentTimeMillis()
                if (lastInboundAt > 0 && now - lastInboundAt > 45_000) {
                    ws?.close(4000, "heartbeat timeout")
                    return
                }
                send("ping", JSONObject().put("t", now))
                main.postDelayed(this, 10_000)
            }
        }
        pingRunnable = r
        main.postDelayed(r, 10_000)
    }

    private fun stopPing() {
        pingRunnable?.let { main.removeCallbacks(it) }
        pingRunnable = null
    }

    private fun scheduleReconnect() {
        if (closedByUser) return
        attempt += 1
        val delay = (500L * (1L shl minOf(attempt - 1, 5))).coerceAtMost(15_000L)
        main.post { onStatus("reconnecting") }
        main.postDelayed({ if (!closedByUser) openSocket() }, delay)
    }

    private val listener = object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            connected = true
            lastInboundAt = System.currentTimeMillis()
            ws = webSocket
            attempt = 0
            main.post { onStatus("open") }
            startPing()
            // 冲刷出站队列
            val pending = synchronized(outbox) {
                val list = ArrayList(outbox)
                outbox.clear()
                list
            }
            for (msg in pending) webSocket.send(msg.toString())
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            lastInboundAt = System.currentTimeMillis()
            try {
                val m = JSONObject(text)
                val type = m.optString("type")
                val payload = m.optJSONObject("payload") ?: JSONObject()
                main.post {
                    try {
                        onMessage(type, payload)
                    } catch (e: Exception) {
                        // 单条处理异常不影响连接
                    }
                }
            } catch (_: Exception) {
                // 非 JSON 忽略
            }
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            val wasConnected = connected
            connected = false
            stopPing()
            main.post { onError?.invoke(t.message ?: t.javaClass.simpleName) }
            if (closedByUser) return
            main.post { onStatus("reconnecting") }
            if (ws === webSocket) ws = null
            scheduleReconnect()
            if (wasConnected) {
                main.post {
                    try {
                        onMessage("app.disconnect", JSONObject().put("reason", t.message ?: "ws failure"))
                    } catch (_: Exception) {
                    }
                }
            }
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            connected = false
            stopPing()
            if (ws === webSocket) ws = null
            if (code != 1000) main.post { onError?.invoke("服务端关闭连接 $code ${reason.take(60)}") }
            if (closedByUser) {
                main.post { onStatus("closed") }
            } else {
                scheduleReconnect()
            }
        }
    }
}
