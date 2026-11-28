package app.linkcast.cast

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Path
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import org.json.JSONObject
import java.util.concurrent.Executors
import kotlin.math.abs

/**
 * 系统级被控注入（FR-CTRL-01/04，V1.0 R-01）：
 * 把接收页回传的归一化控制帧翻译成 AccessibilityService 的手势 / 全局动作。
 *
 * 能力边界（与 README、界面提示一致）：
 *  - 点击 / 拖拽 / 滚轮 → dispatchGesture 注入（minSdk 26，GestureDescription）
 *  - Esc → 返回、Home → 主页（performGlobalAction，仅有的两个可用"按键"）
 *  - 其余按键：Android 不向第三方应用开放全局按键注入（需 INJECT_EVENTS 系统签名权限），只记录
 *  - 粘贴 → 对获得焦点的可编辑节点 ACTION_SET_TEXT（追加到末尾；精确落点需输入法）
 *
 * 手势采用「缓冲后一次性回放」：按下时只记录轨迹，抬起时用单条 stroke 回放整段。
 * 这样能拿到真正的 ACTION_UP —— dispatchGesture 会取消进行中的手势，分段续发会退化成
 * CANCEL+DOWN，长按会被拆成两次触发。代价是拖拽有 ≤800ms 的回放延迟。
 */
object ControlInjector {

    private const val TAG = "LinkCastCtrl"
    private const val MIN_TAP_MS = 60L
    private const val MAX_REPLAY_MS = 800L
    private const val WHEEL_DURATION_MS = 120L
    /** seq 跳变超过该值视为序列重开（重新授予控制后接收端从 1 重新计数） */
    private const val SEQ_RESTART_GAP = 512

    @Volatile
    var service: AccessibilityService? = null
        internal set

    private val main = Handler(Looper.getMainLooper())

    // ---- 会话状态（仅主线程访问） ----
    private var lastSeq = -1
    private var pressed = false
    private var downAt = 0L
    private val path = Path()
    private var lastX = 0f
    private var lastY = 0f
    private var moveCount = 0

    // ---- 手势串行化：dispatchGesture 会取消进行中的手势，排队避免互相打断 ----
    private var busy = false
    private var pendingTap: (() -> GestureDescription)? = null
    private var wheelAccum = 0f
    private var wheelX = 0f
    private var wheelY = 0f
    private var warnedNoService = false
    private var warnedKey = false
    private var warnedPaste = false
    private val pasteExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "LinkCastPaste").apply { isDaemon = true }
    }

    /** 授予控制时重置会话：接收端重新挂载捕获后 seq 从 1 重来，不能当作重放丢弃 */
    fun resetSession() {
        lastSeq = -1
        pressed = false
        pendingTap = null
        wheelAccum = 0f
        warnedNoService = false
        warnedKey = false
        warnedPaste = false
    }

    fun isServiceEnabled(ctx: Context): Boolean {
        val flat = Settings.Secure.getString(
            ctx.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
        ) ?: return false
        val self = ComponentName(ctx, LinkCastAccessibilityService::class.java)
        val pkg = ctx.packageName
        val simple = LinkCastAccessibilityService::class.java.simpleName
        return flat.split(':').any { raw ->
            val entry = raw.trim()
            // 兼容 flattenToString()（pkg/全类名）与 flattenToShortString()（pkg/.类名）两种写法
            entry.equals(self.flattenToString(), true) ||
                entry.equals(self.flattenToShortString(), true) ||
                (entry.startsWith("$pkg/", true) && entry.substringAfter('/').let {
                    it == simple || it.endsWith(".$simple", true)
                })
        }
    }

    fun openSettings(ctx: Context) {
        runCatching {
            ctx.startActivity(
                Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }.onFailure { Log.w(TAG, "打开无障碍设置失败: $it") }
    }

    private fun log(line: String) = CastEngine.logPublic(line)

    // ---------- ctrl 数据通道入口 ----------

    /**
     * ctrl 数据通道入口 —— 回调来自 WebRTC 数据通道线程，
     * 手势状态机（Path / seq / 排队）只在主线程访问，这里整体切线程。
     */
    fun onFrame(raw: String) {
        main.post {
            val f = try {
                JSONObject(raw)
            } catch (_: Exception) {
                return@post
            }
            if (f.optString("ch") != "ctrl") return@post
            handleFrame(f)
        }
    }

    private fun handleFrame(f: JSONObject) {
        val svc = service
        if (svc == null) {
            if (!warnedNoService) {
                warnedNoService = true
                log("收到控制事件，但无障碍服务未开启，未注入（首页「被控注入」可开启）")
            }
            return
        }

        val seq = f.optInt("seq", -1)
        if (seq >= 0) {
            if (lastSeq >= 0) {
                when {
                    seq <= lastSeq && lastSeq - seq <= SEQ_RESTART_GAP -> return // 乱序 / 重放
                    seq <= lastSeq -> lastSeq = -1 // 序列重开
                    seq - lastSeq > SEQ_RESTART_GAP -> lastSeq = -1 // 跳变过大，重开
                }
            }
            lastSeq = seq
        }

        when (f.optString("t")) {
            "mouse" -> when (f.optString("act")) {
                "down" -> beginGesture(svc, normX(svc, f), normY(svc, f))
                "up" -> endGesture(svc, normX(svc, f), normY(svc, f))
                "wheel" -> onWheel(svc, normX(svc, f), normY(svc, f), f.optDouble("delta", 0.0).toFloat())
            }

            "pointer" -> if (pressed) moveTo(normX(svc, f), normY(svc, f))
            "key" -> onKey(svc, f.optString("act"), f.optString("code"))
            "paste" -> onPaste(svc, f.optString("text"))
        }
    }

    private fun normX(svc: AccessibilityService, f: JSONObject): Float =
        f.optDouble("x", 0.5).toFloat().coerceIn(0f, 1f) * svc.resources.displayMetrics.widthPixels

    private fun normY(svc: AccessibilityService, f: JSONObject): Float =
        f.optDouble("y", 0.5).toFloat().coerceIn(0f, 1f) * svc.resources.displayMetrics.heightPixels

    // ---------- 手势状态机 ----------

    private fun beginGesture(@Suppress("UNUSED_PARAMETER") svc: AccessibilityService, x: Float, y: Float) {
        pressed = true
        downAt = System.currentTimeMillis()
        lastX = x
        lastY = y
        moveCount = 0
        path.reset()
        path.moveTo(x, y)
    }

    private fun moveTo(x: Float, y: Float) {
        if (!pressed) return
        // 位移 < 2px 不入轨迹：过滤接收端 30ms 节流带来的坐标抖动
        if (abs(x - lastX) + abs(y - lastY) < 2f) return
        path.lineTo(x, y)
        lastX = x
        lastY = y
        moveCount++
    }

    private fun endGesture(svc: AccessibilityService, x: Float, y: Float) {
        if (!pressed) return
        pressed = false
        if (abs(x - lastX) + abs(y - lastY) >= 2f) {
            path.lineTo(x, y)
            lastX = x
            lastY = y
            moveCount++
        }
        val elapsed = System.currentTimeMillis() - downAt
        // 回放时长贴近真实按压时长，但夹在 [60ms, 800ms]：
        // 下限保证手势有效，上限既覆盖长按阈值(≈500ms)又不让长时间拖拽卡住接收端
        val duration = elapsed.coerceIn(MIN_TAP_MS, MAX_REPLAY_MS)
        val stroke = GestureDescription.StrokeDescription(Path(path), 0, duration)
        submit(svc) { GestureDescription.Builder().addStroke(stroke).build() }
    }

    private fun onWheel(svc: AccessibilityService, x: Float, y: Float, delta: Float) {
        if (delta == 0f) return
        wheelAccum += delta
        wheelX = x
        wheelY = y
        pump(svc)
    }

    // ---------- 串行派发 ----------

    private fun submit(svc: AccessibilityService, build: () -> GestureDescription) {
        pendingTap = build
        pump(svc)
    }

    private fun pump(svc: AccessibilityService) {
        if (busy) return
        val gesture = try {
            when {
                pendingTap != null -> pendingTap!!.also { pendingTap = null }.invoke()
                wheelAccum != 0f -> buildWheel(svc) ?: return
                else -> return
            }
        } catch (t: Throwable) {
            Log.w(TAG, "构建手势失败: $t")
            return
        }
        busy = true
        // 回调由我们指定的 main handler 派发；服务已解绑时 dispatchGesture 会抛/返回 false
        val ok = try {
            svc.dispatchGesture(
                gesture,
                object : AccessibilityService.GestureResultCallback() {
                    override fun onCompleted(g: GestureDescription) = settled()
                    override fun onCancelled(g: GestureDescription) = settled()

                    private fun settled() {
                        busy = false
                        pump(svc)
                    }
                },
                main,
            )
        } catch (t: Throwable) {
            Log.w(TAG, "dispatchGesture 失败: $t")
            false
        }
        if (!ok) {
            busy = false
            pump(svc)
        }
    }

    private fun buildWheel(svc: AccessibilityService): GestureDescription? {
        val delta = wheelAccum
        if (delta == 0f) return null
        wheelAccum = 0f
        val m = svc.resources.displayMetrics
        val w = m.widthPixels.toFloat().coerceAtLeast(1f)
        val h = m.heightPixels.toFloat().coerceAtLeast(1f)
        // deltaY>0 = 页面向下滚 = 手指在屏幕上向上滑
        val span = (abs(delta) * 0.5f).coerceIn(40f, h / 3f)
        val dir = if (delta > 0) 1f else -1f
        val x = wheelX.coerceIn(0f, w - 1f)
        val startY = (wheelY + dir * span).coerceIn(0f, h - 1f)
        val endY = (wheelY - dir * span).coerceIn(0f, h - 1f)
        val p = Path().apply {
            moveTo(x, startY)
            lineTo(x, endY)
        }
        return GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(p, 0, WHEEL_DURATION_MS))
            .build()
    }

    // ---------- 按键 / 粘贴 ----------

    private fun onKey(svc: AccessibilityService, act: String, code: String) {
        if (act != "down") return // 只消费按下：抬起没有对应动作
        val action = when (code) {
            "Escape", "BrowserBack", "GoBack" -> AccessibilityService.GLOBAL_ACTION_BACK
            "Home" -> AccessibilityService.GLOBAL_ACTION_HOME
            else -> 0
        }
        if (action != 0) {
            // handleFrame 已在主线程
            runCatching { svc.performGlobalAction(action) }
                .onFailure { Log.w(TAG, "performGlobalAction 失败: $it") }
            return
        }
        if (!warnedKey) {
            warnedKey = true
            log("按键 $code 无法注入：Android 不向第三方开放全局按键注入，目前仅支持 Esc→返回、Home→主页")
        }
    }

    /** 粘贴涉及两次同步 binder 调用，放到后台线程避免卡主线程 */
    private fun onPaste(svc: AccessibilityService, text: String) {
        if (text.isEmpty()) return
        pasteExecutor.execute {
            val ok = runCatching { insertText(svc, text) }.getOrDefault(false)
            main.post {
                if (!warnedPaste) {
                    warnedPaste = true
                    log(
                        if (ok) "已把文本写入焦点输入框（追加到末尾；精确落点需输入法支持）"
                        else "粘贴失败：当前焦点不在可编辑文本框内",
                    )
                }
            }
        }
    }

    /** ACTION_SET_TEXT 是整段替换，先取原值再拼接以贴近"粘贴"语义 */
    private fun insertText(svc: AccessibilityService, text: String): Boolean {
        val root = svc.rootInActiveWindow ?: return false
        val focused = runCatching { root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) }.getOrNull()
            ?: return false
        if ((focused.actions and AccessibilityNodeInfo.ACTION_SET_TEXT) == 0) return false
        val current = focused.text?.toString() ?: ""
        val args = Bundle().apply {
            putCharSequence(
                AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                current + text,
            )
        }
        return focused.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }
}
