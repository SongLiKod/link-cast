package app.linkcast.cast

import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * 从信令服务读取本机可访问地址（IPv4 可能有多个 / IPv6 / 主机名），
 * 供发送端首页展示「观看端该用哪个地址连接」。
 */
object NetInfo {

    data class Addr(
        val family: String,
        val host: String,
        val iface: String,
        val linkLocal: Boolean,
        val webUrl: String,
        val signalUrl: String,
    )

    private val client = OkHttpClient.Builder()
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(3, TimeUnit.SECONDS)
        .build()

    fun fetch(host: String, webPort: Int? = null): List<Addr> {
        if (host.isBlank()) return emptyList()
        val query = if (webPort != null) "?webPort=$webPort" else ""
        val url = "http://${Hosts.forUrl(host)}:8787/net$query"
        val body = runCatching {
            client.newCall(Request.Builder().url(url).build()).execute().use { it.body?.string() }
        }.getOrNull() ?: return emptyList()
        return parse(body)
    }

    fun parse(json: String): List<Addr> {
        return runCatching {
            val arr = JSONObject(json).optJSONArray("addresses") ?: return emptyList()
            val out = ArrayList<Addr>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                out += Addr(
                    family = o.optString("family", "IPv4"),
                    host = o.optString("host"),
                    iface = o.optString("iface"),
                    linkLocal = o.optBoolean("linkLocal", false),
                    webUrl = o.optString("webUrl"),
                    signalUrl = o.optString("signalUrl"),
                )
            }
            out
        }.getOrDefault(emptyList())
    }
}
