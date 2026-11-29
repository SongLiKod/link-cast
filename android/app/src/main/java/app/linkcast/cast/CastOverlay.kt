package app.linkcast.cast

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView

/**
 * 本机悬浮提示：只显示在发送端屏幕/其他应用上方，不进入 WebRTC 视频流。
 *
 * MediaProjection 会采集整个屏幕，因此这里使用 FLAG_SECURE 让该悬浮窗
 * 从系统截屏/录屏中排除（观看端看不到提示，最多看到一小块被遮挡区域）。
 */
object CastOverlay {
    private const val PREFS = "linkcast"
    private const val KEY_ENABLED = "overlayEnabled"

    private var view: View? = null
    private var windowManager: WindowManager? = null

    /** 只在每次投屏的第一次显示时写日志，避免自动恢复时刷屏 */
    @Volatile
    private var announced = false

    fun canDraw(ctx: Context): Boolean = Settings.canDrawOverlays(ctx)

    fun isEnabled(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_ENABLED, true)

    /** 用户手动开关（首页「后台运行与悬浮提示设置」），立即生效 */
    fun setEnabled(ctx: Context, enabled: Boolean) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_ENABLED, enabled)
            .apply()
        if (enabled) show(ctx) else hide()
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
        if (!isEnabled(ctx)) return
        if (view != null || !canDraw(ctx)) return
        val app = ctx.applicationContext
        val wm = app.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val density = app.resources.displayMetrics.density
        fun dp(v: Int) = (v * density + 0.5f).toInt()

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
        val root = object : LinearLayout(app) {
            override fun onDetachedFromWindow() {
                super.onDetachedFromWindow()
                // 悬浮窗被系统/目标应用移除时清掉引用，投屏期间的 1s tick 会自动补回来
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
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_SECURE,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(12)
            y = dp(84)
        }
        try {
            wm.addView(root, params)
            view = root
            windowManager = wm
            if (!announced) {
                announced = true
                CastEngine.logPublic("悬浮共享提示已显示（观看端不可见）")
            }
        } catch (t: Throwable) {
            CastEngine.logPublic("悬浮提示显示失败: ${t.message}（请检查悬浮窗权限）")
        }
    }

    @Synchronized
    fun hide() {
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
