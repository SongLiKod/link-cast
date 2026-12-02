package app.linkcast.cast

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView

/**
 * 本机悬浮提示：只显示在发送端屏幕/其他应用上方，不进入 WebRTC 视频流。
 *
 * MediaProjection 会采集整个屏幕，唯一能把悬浮窗从采集里剔除的办法是 `FLAG_SECURE`，
 * 代价是被剔除的区域在观看端是一块**黑块**。所以提供三档：
 *  - dot  （默认）：14dp 小圆点，观看端只有一个小黑点，几乎看不见；
 *  - full        ：完整「● 正在共享屏幕」胶囊，观看端会有一块黑色遮挡；
 *  - off         ：完全关闭，只靠通知栏确认在投屏。
 */
object CastOverlay {
    private const val PREFS = "linkcast"
    private const val KEY_MODE = "overlayMode"
    /** 旧版本只存了开关，用于迁移 */
    private const val KEY_ENABLED = "overlayEnabled"

    const val MODE_OFF = "off"
    const val MODE_DOT = "dot"
    const val MODE_FULL = "full"

    private var view: View? = null
    private var windowManager: WindowManager? = null

    // ---- 悬浮弹幕（发送端在其他 App 里也能看到观众弹幕） ----
    private var danmakuView: TextView? = null
    private var danmakuWindowManager: WindowManager? = null
    private val danmakuHandler = Handler(Looper.getMainLooper())
    private val hideDanmakuRunnable = Runnable { hideDanmaku() }

    /** 只在每次投屏的第一次显示时写日志，避免自动恢复时刷屏 */
    @Volatile
    private var announced = false

    fun canDraw(ctx: Context): Boolean = Settings.canDrawOverlays(ctx)

    fun mode(ctx: Context): String {
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        p.getString(KEY_MODE, null)?.let { return it }
        // 默认关闭：FLAG_SECURE 悬浮窗在观看端必然是一块黑区，默认不打扰观看端
        return if (p.contains(KEY_ENABLED) && p.getBoolean(KEY_ENABLED, true)) MODE_DOT else MODE_OFF
    }

    fun isEnabled(ctx: Context): Boolean = mode(ctx) != MODE_OFF

    fun setMode(ctx: Context, mode: String) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_MODE, mode)
            .apply()
        hide()
        if (mode != MODE_OFF) show(ctx)
    }

    /** 兼容旧调用：true = 小圆点，false = 关闭 */
    fun setEnabled(ctx: Context, enabled: Boolean) {
        setMode(ctx, if (enabled) MODE_DOT else MODE_OFF)
    }

    fun modeLabel(ctx: Context): String = when (mode(ctx)) {
        MODE_OFF -> "已关闭（观看端没有任何遮挡）"
        MODE_FULL -> "完整文字条（观看端会有一块黑色遮挡）"
        else -> "小圆点（观看端只有一个小黑点）"
    }

    fun isShowing(): Boolean = view != null

    fun requestPermission(ctx: Context) {
        try {
            ctx.startActivity(
                Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:${ctx.packageName}"),
                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        } catch (_: Exception) {
            /* 设置页不可用时忽略 */
        }
    }

    @Synchronized
    fun show(ctx: Context) {
        val currentMode = mode(ctx)
        if (currentMode == MODE_OFF) return
        if (view != null || !canDraw(ctx)) return

        val app = ctx.applicationContext
        val wm = app.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val density = app.resources.displayMetrics.density
        fun dp(v: Int) = (v * density + 0.5f).toInt()

        val root: View = if (currentMode == MODE_DOT) {
            // 14dp 绿点 + 半透明描边，本机一眼可见，观看端只有一个小黑点
            object : View(app) {
                override fun onDetachedFromWindow() {
                    super.onDetachedFromWindow()
                    if (view === this) {
                        view = null
                        windowManager = null
                        CastEngine.logPublic("悬浮共享提示被移除，正在恢复…")
                    }
                }
            }.apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.parseColor("#00B42A"))
                    setStroke(dp(2), Color.parseColor("#E6FFFFFF"))
                }
            }
        } else {
            val dot = View(app).apply {
                layoutParams = LinearLayout.LayoutParams(dp(8), dp(8)).apply { marginEnd = dp(7) }
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.parseColor("#00B42A"))
                }
            }
            val label = TextView(app).apply {
                text = "正在共享屏幕"
                setTextColor(Color.WHITE)
                textSize = 12f
            }
            object : LinearLayout(app) {
                override fun onDetachedFromWindow() {
                    super.onDetachedFromWindow()
                    if (view === this) {
                        view = null
                        windowManager = null
                        CastEngine.logPublic("悬浮共享提示被移除，正在恢复…")
                    }
                }
            }.apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(11), dp(7), dp(12), dp(7))
                background = GradientDrawable().apply {
                    cornerRadius = dp(18).toFloat()
                    setColor(Color.parseColor("#CC1D2129"))
                    setStroke(dp(1), Color.parseColor("#6600B42A"))
                }
                addView(dot)
                addView(label)
            }
        }

        val isDot = currentMode == MODE_DOT
        val params = WindowManager.LayoutParams(
            if (isDot) dp(14) else WindowManager.LayoutParams.WRAP_CONTENT,
            if (isDot) dp(14) else WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_SECURE,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(6)
            y = if (isDot) dp(40) else dp(84)
        }
        try {
            wm.addView(root, params)
            view = root
            windowManager = wm
            if (!announced) {
                announced = true
                CastEngine.logPublic(
                    if (isDot) "本机悬浮提示已显示（小圆点，观看端最多一个小黑点）"
                    else "本机悬浮提示已显示（完整文字条，观看端会有一块黑色遮挡）",
                )
            }
        } catch (t: Throwable) {
            CastEngine.logPublic("悬浮提示显示失败: ${t.message}（请检查悬浮窗权限）")
        }
    }

    /**
     * 悬浮弹幕：投屏时用户通常正在看别的 App，看不到 App 内的弹幕列表。
     * 这里在屏幕底部短暂显示最新一条（5 秒后自动消失）。
     *
     * 注意：此悬浮窗**不加 FLAG_SECURE**，因此会出现在投屏画面里（观看端也能看到这一条）。
     * 这是有意的取舍：加 FLAG_SECURE 虽然不会进画面，但观看端会看到一块黑条。
     * 可在「投屏设置」里关闭。
     */
    fun showDanmaku(ctx: Context, name: String, text: String) {
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (!p.getBoolean("danmakuOverlay", true)) return
        showFloatingText(ctx, if (name.isBlank()) text else "$name：$text", 5000)
    }

    /**
     * 文件上传请求 / 文件接收提示：不依赖弹幕开关，悬浮窗权限可用时显示 8 秒。
     * 用户通常正在别的 App 里，看不到 App 内列表，所以和弹幕一样用悬浮提示兜底。
     */
    fun showFileNotice(ctx: Context, text: String) {
        showFloatingText(ctx, "📁 $text", 8000)
    }

    @Synchronized
    private fun showFloatingText(ctx: Context, text: String, durationMs: Long) {
        if (!canDraw(ctx)) return
        val app = ctx.applicationContext
        val wm = app.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val density = app.resources.displayMetrics.density
        fun dp(v: Int) = (v * density + 0.5f).toInt()

        val tv = danmakuView ?: TextView(app).apply {
            setTextColor(Color.WHITE)
            textSize = 13f
            maxLines = 3
            ellipsize = TextUtils.TruncateAt.END
            maxWidth = dp(340)
            setPadding(dp(12), dp(7), dp(12), dp(7))
            background = GradientDrawable().apply {
                cornerRadius = dp(16).toFloat()
                setColor(Color.parseColor("#CC000000"))
            }
        }.also { danmakuView = it }
        tv.text = text

        if (danmakuWindowManager == null) {
            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT,
            ).apply {
                gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                y = dp(96)
            }
            try {
                wm.addView(tv, params)
                danmakuWindowManager = wm
            } catch (t: Throwable) {
                CastEngine.logPublic("悬浮提示显示失败: ${t.message}（请检查悬浮窗权限）")
                danmakuView = null
                return
            }
        }
        danmakuHandler.removeCallbacks(hideDanmakuRunnable)
        danmakuHandler.postDelayed(hideDanmakuRunnable, durationMs)
    }

    @Synchronized
    fun hideDanmaku() {
        danmakuHandler.removeCallbacks(hideDanmakuRunnable)
        val wm = danmakuWindowManager
        val v = danmakuView
        danmakuWindowManager = null
        danmakuView = null
        if (wm != null && v != null) {
            runCatching { wm.removeView(v) }
        }
    }

    @Synchronized
    fun hide() {
        hideDanmaku()
        val wm = windowManager
        val v = view
        view = null
        windowManager = null
        announced = false
        if (wm != null && v != null) {
            try {
                wm.removeView(v)
            } catch (_: Exception) {
                /* noop */
            }
        }
    }
}
