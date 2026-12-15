package app.linkcast.cast

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * 真实启动 Android 内置单端口服务（HTTP + WebSocket 复用 8787），
 * 通过真实 TCP 连接访问本机回环与 Wi-Fi 局域网 IP，验证：
 * 1) 一个服务能直接打开接收页（HTML/JS）和 /healthz
 * 2) 同一端口 WebSocket 能创建/加入房间并转发 RTC 信令
 * 3) 绑定 0.0.0.0 后，用 wlan0 局域网 IP 也能访问
 */
class LocalServerTest {

    private val html = """<!doctype html><html><body><div id="root"></div></body></html>"""
    private val js = """console.log("linkcast");"""

    @Before
    fun setUp() {
        LocalServer.beaconEnabled = false
        LocalServer.assetLoader = { rel ->
            when (rel) {
                "index.html" -> html.toByteArray()
                "assets/app.js" -> js.toByteArray()
                else -> null
            }
        }
        LocalServer.stop()
    }

    @After
    fun tearDown() {
        LocalServer.stop()
        LocalServer.assetLoader = null
        LocalServer.beaconEnabled = true
    }

    private fun httpGet(url: String): Triple<Int, String?, ByteArray> {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 3000
        conn.readTimeout = 3000
        conn.requestMethod = "GET"
        val code = conn.responseCode
        val type = conn.contentType
        val bytes = (if (code in 200..299) conn.inputStream else conn.errorStream)?.use { it.readBytes() } ?: ByteArray(0)
        conn.disconnect()
        return Triple(code, type, bytes)
    }

    @Test
    fun singlePortServesHttpPageAndHealthOnLoopbackAndLanIp() {
        val err = LocalServer.start(null)
        assertNull("start failed: $err", err)
        assertTrue(LocalServer.isRunning())

        val (code, type, body) = httpGet("http://127.0.0.1:8787/")
        assertEquals(200, code)
        assertTrue(type.orEmpty().startsWith("text/html"))
        assertTrue(String(body).contains("id=\"root\""))

        val (jsCode, jsType, jsBody) = httpGet("http://127.0.0.1:8787/assets/app.js")
        assertEquals(200, jsCode)
        assertTrue(jsType.orEmpty().startsWith("text/javascript"))
        assertTrue(String(jsBody).contains("linkcast"))

        val (healthCode, _, healthBody) = httpGet("http://127.0.0.1:8787/healthz")
        assertEquals(200, healthCode)
        assertTrue(JSONObject(String(healthBody)).getBoolean("ok"))

        // 验证 0.0.0.0 通配绑定：用当前 Wi-Fi 局域网 IP 真实访问
        val lan = LocalServer.lanEntries()
        if (lan.isNotEmpty()) {
            val ip = lan.first().ip
            val (lanCode, _, lanBody) = httpGet("http://$ip:8787/healthz")
            assertEquals("LAN IP $ip should be reachable", 200, lanCode)
            assertTrue(JSONObject(String(lanBody)).getBoolean("ok"))
            val (lanPageCode, _, lanPageBody) = httpGet("http://$ip:8787/")
            assertEquals(200, lanPageCode)
            assertTrue(String(lanPageBody).contains("id=\"root\""))
            println("[LocalServerTest] LAN access OK: http://$ip:8787/ (iface=${lan.first().iface})")
        }
    }

    private class QueueListener : WebSocketListener() {
        val messages = LinkedBlockingQueue<String>()

        override fun onMessage(webSocket: WebSocket, text: String) {
            messages.put(text)
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            messages.put("""{"type":"__failure__","payload":{"message":"${t.message}"}}""")
        }
    }

    private fun connectWs(listener: QueueListener): WebSocket {
        val client = OkHttpClient.Builder()
            .connectTimeout(3, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .build()
        val ws = client.newWebSocket(Request.Builder().url("ws://127.0.0.1:8787").build(), listener)
        // 等连接建立（OkHttp 在 onOpen 前会缓冲 send，这里也等首条响应确认）
        Thread.sleep(200)
        return ws
    }

    private fun envelope(type: String, payload: JSONObject): String = JSONObject()
        .put("v", 1)
        .put("id", "m_${System.nanoTime()}")
        .put("ts", System.currentTimeMillis())
        .put("type", type)
        .put("payload", payload)
        .toString()

    private fun device(id: String, role: String): JSONObject = JSONObject()
        .put("deviceId", id)
        .put("deviceName", id)
        .put("platform", "android")
        .put("role", role)
        .put("caps", JSONObject())
        .put("conn", "none")
        .put("trust", "pending")
        .put("joinedAt", System.currentTimeMillis())

    private fun QueueListener.nextType(type: String, timeoutMs: Long = 5000): JSONObject {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val raw = messages.poll(deadline - System.currentTimeMillis(), TimeUnit.MILLISECONDS) ?: break
            val obj = JSONObject(raw)
            if (obj.optString("type") == type) return obj
        }
        throw AssertionError("did not receive message type=$type")
    }

    @Test
    fun samePortWebSocketSupportsCreateJoinAndRtcForwarding() {
        val err = LocalServer.start(null)
        assertNull("start failed: $err", err)

        val l1 = QueueListener()
        val ws1 = connectWs(l1)

        // 1) ping -> pong 验证同一端口 WebSocket 握手/帧收发正常
        assertTrue(ws1.send(envelope("ping", JSONObject().put("t", 1))))
        val pong = l1.nextType("pong")
        assertTrue(pong.getJSONObject("payload").has("t"))

        // 2) 发送端创建房间
        val create = JSONObject()
            .put("mode", "open")
            .put("device", device("sender-1", "sender"))
        assertTrue(ws1.send(envelope("room.create", create)))
        val state1 = l1.nextType("room.state")
        val roomCode = state1.getJSONObject("payload").getJSONObject("room").getString("roomCode")
        assertNotNull(roomCode)
        assertEquals(6, roomCode.length)

        // 3) 观看端按房间码加入
        val l2 = QueueListener()
        val ws2 = connectWs(l2)
        val join = JSONObject()
            .put("kind", "code")
            .put("roomCode", roomCode)
            .put("device", device("viewer-1", "receiver"))
        assertTrue(ws2.send(envelope("room.join", join)))
        val state2 = l2.nextType("room.state")
        assertEquals(roomCode, state2.getJSONObject("payload").getJSONObject("room").getString("roomCode"))
        l1.nextType("peer.joined")

        // 4) 观看端发 RTC offer，发送端应收到且带 from
        val offer = JSONObject().put("to", "sender-1").put("sdp", "v=0 fake-sdp")
        assertTrue(ws2.send(envelope("rtc.offer", offer)))
        val gotOffer = l1.nextType("rtc.offer")
        assertEquals("viewer-1", gotOffer.getJSONObject("payload").getString("from"))
        assertEquals("v=0 fake-sdp", gotOffer.getJSONObject("payload").getString("sdp"))

        ws2.close(1000, "bye")
        ws1.close(1000, "bye")
    }
}
