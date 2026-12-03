package app.linkcast.cast

import android.content.Context
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * 鍗忚鍔╂墜锛氫俊灏佷笌鑳藉姏澹版槑涓?packages/protocol锛埪?锛変繚鎸佷竴鑷达紝
 * 鏈嶅姟绔互 isPeer/isCapability 杩愯鏃舵牎楠岋紝瀛楁缂哄け浼氳鎷掓敹銆?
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

    /** Android 鍙戦€佺鑳藉姏澹版槑锛團R-NATIVE-02 / FR-MODE-01 / FR-CTRL-01锛?*/
    fun capability(deviceName: String, systemAudio: Boolean = false): JSONObject {
        val codec = JSONObject().put("codec", "H264").put("profile", "high").put("hw", true)
        return JSONObject()
            .put("platform", "android")
            .put("role", "sender")
            .put("deviceName", deviceName)
            .put("version", BuildConfig.VERSION_NAME)
            .put("build", BuildConfig.VERSION_CODE)
            .put(
                "capture",
                JSONObject()
                    .put("screen", true)
                    // Android MediaProjection 鍙彁渚涙暣灞忛噰闆嗭紝娌℃湁绐楀彛/鏍囩椤电矑搴︼紙骞冲彴鑳藉姏锛岄潪鏈疄鐜帮級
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
                    // 绯荤粺绾ф敞鍏ュ凡瀹炵幇锛堟棤闅滅鏈嶅姟锛夛紝瀹為檯鐢熸晥浠ュ悗鍙版湇鍔″紑鍏充负鍑嗭紝鐣岄潰鏈夋槑纭彁绀?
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

    /** Android 瑙傜湅绔紙鍔犲叆鎴块棿锛夎澶囧０鏄庯細role=receiver锛屼笉閲囬泦銆佷笉娉ㄥ叆 */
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
            .put("version", BuildConfig.VERSION_NAME)
            .put("build", BuildConfig.VERSION_CODE)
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

/** 璁惧鏍囪瘑鎸佷箙鍖栵紙搂6.2锛?*/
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



