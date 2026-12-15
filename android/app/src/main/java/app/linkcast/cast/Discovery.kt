package app.linkcast.cast

import android.util.Log
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress

/**
 * 局域网自动发现：信令服务每 2 秒在 UDP 8789 广播一次，本机监听并列出「附近的电脑」，
 * 用户点一下即可填入地址，免手输 IP。
 */
object Discovery {

    data class Device(
        val name: String,
        val host: String,
        val signalPort: Int,
        val webPort: Int,
        val webScheme: String = "https",
        val platform: String,
    )

    const val PORT = 8789
    private const val TAG = "LinkCastDiscovery"
    private const val PROBE = "LINKCAST_DISCOVER"

    @Volatile
    private var running = false
    private var socket: DatagramSocket? = null
    private var thread: Thread? = null

    fun start(onDevice: (Device) -> Unit) {
        if (running) return
        running = true
        thread = Thread {
            var sock: DatagramSocket? = null
            try {
                sock = DatagramSocket(null).apply {
                    reuseAddress = true
                    broadcast = true
                    bind(InetSocketAddress(PORT))
                    soTimeout = 1500
                }
                socket = sock
                sendProbe(sock)
                val buf = ByteArray(4096)
                while (running) {
                    val packet = DatagramPacket(buf, buf.size)
                    try {
                        sock.receive(packet)
                    } catch (_: Exception) {
                        // 超时：再广播一次探测（部分网络会丢广播）
                        if (running) sendProbe(sock)
                        continue
                    }
                    val text = String(packet.data, 0, packet.length).trim()
                    if (!text.startsWith("{")) continue
                    val obj = runCatching { JSONObject(text) }.getOrNull() ?: continue
                    if (obj.optString("service") != "linkcast") continue
                    val host = (packet.address?.hostAddress ?: continue).removePrefix("/")
                    onDevice(
                        Device(
                            name = obj.optString("name", host),
                            host = host,
                            signalPort = obj.optInt("signalPort", 8787),
                            webPort = obj.optString("webPort", "5173").toIntOrNull() ?: 5173,
                            webScheme = obj.optString("webScheme", "https").takeIf { it == "http" || it == "https" } ?: "https",
                            platform = obj.optString("platform", ""),
                        ),
                    )
                }
            } catch (t: Throwable) {
                Log.d(TAG, "discovery stopped: ${t.message}")
            } finally {
                runCatching { sock?.close() }
                socket = null
            }
        }.also {
            it.isDaemon = true
            it.start()
        }
    }

    fun stop() {
        running = false
        runCatching { socket?.close() }
        socket = null
        thread = null
    }

    private fun sendProbe(sock: DatagramSocket) {
        runCatching {
            val data = PROBE.toByteArray()
            sock.send(DatagramPacket(data, data.size, InetAddress.getByName("255.255.255.255"), PORT))
        }
        runCatching {
            // 部分路由器屏蔽 255.255.255.255，补发一次本子网广播
            val ip = InetAddress.getLocalHost().hostAddress ?: return@runCatching
            val parts = ip.split(".")
            if (parts.size == 4) {
                val broadcast = "${parts[0]}.${parts[1]}.${parts[2]}.255"
                val data = PROBE.toByteArray()
                sock.send(DatagramPacket(data, data.size, InetAddress.getByName(broadcast), PORT))
            }
        }
    }
}
