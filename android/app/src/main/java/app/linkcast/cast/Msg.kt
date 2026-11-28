package app.linkcast.cast

import android.content.Context
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * 协议助手：信封与能力声明与 packages/protocol（§6）保持一致，
 * 服务端以 isPeer/isCapability 运行时校验，字段缺失会被拒收。
 */
object Msg {
    const val VERSION = 1

    fun envelope(type: String, payload: JSONObject): JSONObject = JSONObject()
        .put("v", VERSION)
        .put("id", "m_" + UUID.randomUUID().toString().replace("-", "").take(16))
        .put("ts", System.currentTimeMillis())
        .put("type", type)
        .put("payload", payload)

    fun device(ctx: Context, deviceName: String, systemAudio: Boolean = false): JSONObject = JSONObject()
        .put("deviceId", DeviceId.get(ctx))
        .put("deviceName", deviceName)
        .put("platform", "android")
        .put("role", "sender")
        .put("caps", capability(deviceName, systemAudio))
        .put("conn", "none")
        .put("trust", "pending")
        .put("joinedAt", System.currentTimeMillis())

    /** Android 发送端能力声明（FR-NATIVE-02 / FR-MODE-01 / FR-CTRL-01） */
    fun capability(deviceName: String, systemAudio: Boolean = false): JSONObject {
        val codec = JSONObject().put("codec", "H264").put("profile", "high").put("hw", true)
        return JSONObject()
            .put("platform", "android")
            .put("role", "sender")
            .put("deviceName", deviceName)
            .put("version", "0.2.0")
            .put("build", 3)
            .put(
                "capture",
                JSONObject()
                    .put("screen", true)
                    // Android MediaProjection 只提供整屏采集，没有窗口/标签页粒度（平台能力，非未实现）
                    .put("window", false)
                    .put("tab", false)
                    .put("audioSystem", systemAudio && Build.VERSION.SDK_INT >= 29)
                    .put("audioMic", false)
                    .put("maxFps", JSONArray(listOf(30, 60)))
                    .put("maxRes", JSONObject().put("w", 1080).put("h", 2400)),
            )
            .put("codecs", JSONArray().put(codec))
            .put("decoders", JSONArray().put(codec))
            .put(
                "control",
                JSONObject()
                    // 系统级注入已实现（无障碍服务），实际生效以后台服务开关为准，界面有明确提示
                    .put("canReceiveInput", true)
                    .put("canSendInput", false)
                    .put("clipboard", false)
                    .put("fileDrag", false)
                    .put("gamepad", false),
            )
            .put("display", JSONObject().put("ratio", "fit").put("rotate", true))
            .put("recorder", JSONObject().put("formats", JSONArray(listOf("mp4"))).put("screenshot", false))
            .put("privacy", JSONObject().put("appBlacklist", false).put("notificationFilter", false))
    }

    /** Android 观看端（加入房间）设备声明：role=receiver，不采集、不注入 */
    fun viewerDevice(ctx: Context, deviceName: String): JSONObject = JSONObject()
        .put("deviceId", DeviceId.get(ctx))
        .put("deviceName", deviceName)
        .put("platform", "android")
        .put("role", "receiver")
        .put("caps", viewerCapability(deviceName))
        .put("conn", "none")
        .put("trust", "pending")
        .put("joinedAt", System.currentTimeMillis())

    fun viewerCapability(deviceName: String): JSONObject {
        val codec = JSONObject().put("codec", "H264").put("profile", "high").put("hw", true)
        return JSONObject()
            .put("platform", "android")
            .put("role", "receiver")
            .put("deviceName", deviceName)
            .put("version", "0.2.0")
            .put("build", 3)
            .put(
                "capture",
                JSONObject()
                    .put("screen", false)
                    .put("window", false)
                    .put("tab", false)
                    .put("audioSystem", false)
                    .put("audioMic", false)
                    .put("maxFps", JSONArray(listOf(30, 60)))
                    .put("maxRes", JSONObject().put("w", 1920).put("h", 1080)),
            )
            .put("codecs", JSONArray().put(codec))
            .put("decoders", JSONArray().put(codec))
            .put(
                "control",
                JSONObject()
                    .put("canReceiveInput", false)
                    .put("canSendInput", false)
                    .put("clipboard", false)
                    .put("fileDrag", false)
                    .put("gamepad", false),
            )
            .put("display", JSONObject().put("ratio", "fit").put("rotate", true))
            .put("recorder", JSONObject().put("formats", JSONArray()).put("screenshot", false))
            .put("privacy", JSONObject().put("appBlacklist", false).put("notificationFilter", false))
    }
}

/** 设备标识持久化（§6.2） */
object DeviceId {
    fun get(ctx: Context): String {
        val prefs = ctx.getSharedPreferences("linkcast", Context.MODE_PRIVATE)
        var id = prefs.getString("deviceId", null)
        if (id == null) {
            id = "dv_" + UUID.randomUUID().toString().replace("-", "").take(16)
            prefs.edit().putString("deviceId", id).apply()
        }
        return id
    }
}
