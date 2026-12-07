package app.linkcast.cast

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CompoundButton
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat

/**
 * 投屏参数与传输设置（与 Web/Windows 发送端对齐）：
 * 画质档位、帧率、编码器、传输方式、系统声音、悬浮提示、观看内核、权限入口。
 *
 * 所有选项都写进 SharedPreferences("linkcast")，由 CastEngine / CastOverlay 读取；
 * 画质/帧率/编码/传输在下次「开始投屏」时生效。
 */
class SettingsActivity : AppCompatActivity() {

    private val prefs by lazy { getSharedPreferences("linkcast", MODE_PRIVATE) }

    private data class ExperiencePreset(
        val id: String,
        val label: String,
        val quality: String,
        val fps: String,
        val bitrate: String,
        val degradation: String,
        val profile: String,
        val codec: String,
    )

    /** 6 套一键体验模式；下方手动设置仍然保留，改任意一项会切回「自定义」 */
    private val experiencePresets = listOf(
        ExperiencePreset(
            "smart",
            "智能（推荐）：自动 1080p · 60fps · 20Mbps · 自动降档",
            "auto", "60", "auto", "balanced", "quality", "auto",
        ),
        ExperiencePreset(
            "clarity",
            "清晰优先：1080p · 30fps · 20Mbps · 保分辨率",
            "hd", "30", "20000", "resolution", "quality", "auto",
        ),
        ExperiencePreset(
            "smooth",
            "流畅优先：1080p · 60fps · 10Mbps · 保帧率",
            "hd", "60", "10000", "framerate", "quality", "auto",
        ),
        ExperiencePreset(
            "lowLatency",
            "低延迟：720p · 60fps · 8Mbps · 保帧率",
            "smooth", "60", "8000", "framerate", "quality", "auto",
        ),
        ExperiencePreset(
            "dataSaver",
            "省流量/弱网：720p · 30fps · 3Mbps · 兼容优先",
            "smooth", "30", "3000", "framerate", "compat", "auto",
        ),
        ExperiencePreset(
            "ultra",
            "极致高清：4K · 30fps · 30Mbps（仅局域网/高性能手机）",
            "uhd", "30", "30000", "resolution", "quality", "auto",
        ),
    )

    private val manualPresetKeys = setOf(
        "castQuality", "castFps", "castBitrate", "castDegradation", "h264Profile", "castCodec", "castScene",
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        title = "投屏设置"
        // 首次安装时补上默认值：帧率默认 60（游戏/影视更顺滑），
        // 否则单选按钮会因为"没有存过值"而错误地显示第一项（15fps）。
        prefs.edit()
            .putString("castFps", prefs.getString("castFps", "60") ?: "60")
            // 默认用 H.264 High Profile（同码率更清晰；老设备黑屏可在下面切回兼容）
            .putString("h264Profile", prefs.getString("h264Profile", "quality") ?: "quality")
            // 没有选择过 6 套体验模式时，默认是「自定义」，不覆盖已有手动设置
            .putString("castPreset", prefs.getString("castPreset", "custom") ?: "custom")
            .apply()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(24))
        }
        // 顶部标题（本 App 是 NoActionBar 主题，自己画一个）
        root.addView(
            TextView(this).apply {
                text = "投屏设置"
                textSize = 20f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setTextColor(ContextCompat.getColor(this@SettingsActivity, R.color.lc_text))
                setPadding(0, 0, 0, dp(4))
            },
        )
        root.addView(
            TextView(this).apply {
                text = "画质/帧率/编码/传输在下次「开始投屏」时生效"
                textSize = 11f
                setTextColor(ContextCompat.getColor(this@SettingsActivity, R.color.lc_text2))
                setPadding(0, 0, 0, dp(12))
            },
        )

        // ---- 6 套体验模式（新） ----
        card(root, "体验模式（6 套一键方案）") {
            val options = experiencePresets.map { it.id to it.label } +
                ("custom" to "自定义（使用下方手动设置，保留原有配置）")
            radio("castPreset", options) { id ->
                if (id == "custom") return@radio
                val preset = experiencePresets.find { it.id == id } ?: return@radio
                prefs.edit()
                    .putString("castQuality", preset.quality)
                    .putString("castFps", preset.fps)
                    .putString("castBitrate", preset.bitrate)
                    .putString("castDegradation", preset.degradation)
                    .putString("h264Profile", preset.profile)
                    .putString("castCodec", preset.codec)
                    .apply()
                CastEngine.refreshPlayoutHints()
                recreate()
            }
            hint(
                "方案会一次性写好画质/帧率/码率/降级策略；下方手动修改任意细节会自动切到「自定义」，原有设置不会被删除。",
            )
        }

        // ---- 旧版使用场景（保留） ----
        card(root, "旧版使用场景（保留，可继续使用）") {
            radio(
                "castScene",
                listOf(
                    "video" to "看视频/动画：1080p · 60fps · 20 Mbps（优先流畅）",
                    "text" to "看文档/PPT：1080p · 30fps · 12 Mbps（优先清晰）",
                    "save" to "省流量：720p · 30fps · 3 Mbps",
                ),
            ) { scene ->
                val p = prefs.edit()
                when (scene) {
                    "video" -> {
                        p.putString("castQuality", "hd")
                        p.putString("castFps", "60")
                        p.putString("castBitrate", "20000")
                        p.putString("castDegradation", "framerate")
                        p.putString("h264Profile", "quality")
                    }
                    "text" -> {
                        p.putString("castQuality", "hd")
                        p.putString("castFps", "30")
                        p.putString("castBitrate", "12000")
                        p.putString("castDegradation", "resolution")
                        p.putString("h264Profile", "quality")
                    }
                    "save" -> {
                        p.putString("castQuality", "smooth")
                        p.putString("castFps", "30")
                        p.putString("castBitrate", "auto")
                        p.putString("castDegradation", "framerate")
                        p.putString("h264Profile", "compat")
                    }
                }
                p.apply()
                // 刷新下面的具体选项，让用户看到场景写入了什么
                recreate()
            }
            hint("场景会一次性写好画质/帧率/码率/降级策略，下面的细节选项可以再单独覆盖；改完需重新开始投屏生效。")
        }

        // ---- 画质 ----
        card(root, "画质档位（采集分辨率 + 码率上限）") {
            radio(
                "castQuality",
                listOf(
                    "auto" to "自动（≤1920 长边 / 20 Mbps，最稳）",
                    "smooth" to "流畅（720p / 3 Mbps，最省 CPU）",
                    "hd" to "高清（1080p / 20 Mbps）",
                    "uhd" to "超清（4K / 30 Mbps，较吃性能）",
                ),
            )
            hint("投到电视/大屏建议「高清 1080p」以上；文字发虚多半是码率不够（Wi-Fi 建议 5GHz）。")
        }

        // ---- 帧率 ----
        card(root, "帧率") {
            radio(
                "castFps",
                listOf(
                    "15" to "15 fps（省流量）",
                    "24" to "24 fps（影视）",
                    "30" to "30 fps（省电，文字为主）",
                    "60" to "60 fps（推荐，游戏/影视更顺滑）",
                ),
            )
        }

        // ---- 码率 ----
        card(root, "码率上限") {
            radio(
                "castBitrate",
                listOf(
                    "auto" to "跟随画质档位（推荐）",
                    "1000" to "1 Mbps（弱网）",
                    "2000" to "2 Mbps",
                    "3000" to "3 Mbps（省流量）",
                    "4000" to "4 Mbps",
                    "8000" to "8 Mbps",
                    "10000" to "10 Mbps",
                    "12000" to "12 Mbps",
                    "20000" to "20 Mbps（局域网）",
                    "30000" to "30 Mbps（局域网高清）",
                ),
            )
        }

        // ---- 编码器 ----
        card(root, "视频编码") {
            radio(
                "castCodec",
                listOf(
                    "auto" to "自动（优先 H.264 硬件编码，不支持时用 VP8）",
                    "h264" to "H.264（推荐：硬件编码，清晰又省电）",
                    "vp8" to "VP8（软件编码，兼容性最强，画质略差）",
                    "vp9" to "VP9（需手机硬件支持，否则自动回退 VP8）",
                    "av1" to "AV1（极少数新机支持，否则自动回退 VP8）",
                ),
            )
            hint(
                "说明：状态栏显示的「视频编码」是实际协商结果。" +
                    "如果选了 H.264/VP9/AV1 仍显示 VP8，通常是本机没有对应硬件编码器（自动回退），或改动后没有重新开始投屏。" +
                    "改完编码请停止投屏再重新开始，日志里会打印「本机可用视频编码 / offer 视频编码 / 实际协商视频编码」。",
            )
        }

        // ---- H.264 画质模式 ----
        card(root, "H.264 画质模式（清晰度）") {
            radio(
                "h264Profile",
                listOf(
                    "quality" to "清晰优先（High Profile：同码率更清晰，推荐）",
                    "compat" to "兼容优先（baseline，老设备都能解）",
                ),
            )
            hint("清晰优先约提升 10~15% 压缩效率；极少数老观看端可能不兼容（出现黑屏就切回兼容）。改完需停止后重新开始投屏。")
        }

        // ---- 降级策略 ----
        card(root, "带宽不足时的降级策略") {
            radio(
                "castDegradation",
                listOf(
                    "framerate" to "保帧率（画面顺滑，降清晰度）",
                    "resolution" to "保清晰度（降帧率）",
                    "balanced" to "平衡（默认）",
                ),
            )
        }

        // ---- 网络场景 ----
        card(root, "网络场景（决定整套策略）") {
            radio(
                "networkMode",
                listOf(
                    "lan" to "局域网：A+B 零卡优先（动态缓冲/关键帧恢复/文件限速）",
                    "wan" to "公网：C 方案（需要服务端 SFU/QUIC 通道）",
                ),
            ) { CastEngine.refreshPlayoutHints() }
            hint("局域网按连续优先自动调节；公网 C 通道未接入时先使用大缓冲稳定回退，不会假装已走 C。")
        }

        // ---- 使用模式 ----
        card(root, "使用模式（观看优先 / 控制优先）") {
            radio(
                "usageMode",
                listOf(
                    "watch" to "观看模式：1.5–3 秒缓冲，优先完全不卡",
                    "control" to "控制模式：120–220ms 低延迟，可丢帧",
                ),
            ) { CastEngine.refreshPlayoutHints() }
            hint("观看模式适合看视频/文档；控制模式适合远程操作。切换后观看端会自动调整缓冲。")
        }

        // ---- 传输 ----
        card(root, "传输方式") {
            radio(
                "castTransport",
                listOf(
                    "auto" to "自动（优先 P2P 直连，失败再走中继）",
                    "relay" to "仅中继（强制走 TURN，需服务端已配置）",
                ),
            )
            hint("同一 Wi-Fi 下用「自动」即可；跨网络/公司网络可试「仅中继」。")
        }

        // ---- 系统声音 ----
        card(root, "声音") {
            switchRow("systemAudio", "转发系统声音（Android 10+，需麦克风权限）") { checked ->
                prefs.edit().putBoolean("systemAudio", checked).apply()
            }
        }

        // ---- 悬浮提示 ----
        card(root, "本机悬浮共享提示") {
            radio(
                "overlayMode",
                listOf(
                    CastOverlay.MODE_OFF to "关闭（观看端零遮挡，推荐）",
                    CastOverlay.MODE_DOT to "小圆点（观看端一个小黑点）",
                    CastOverlay.MODE_FULL to "文字条（观看端一块黑色遮挡）",
                ),
            ) {
                if (it != CastOverlay.MODE_OFF && !CastOverlay.canDraw(this@SettingsActivity)) {
                    CastOverlay.requestPermission(this@SettingsActivity)
                }
                // 立即按新样式重画
                CastOverlay.hide()
            }
            hint("原理：只能靠 FLAG_SECURE 把窗口从录制里剔除，被剔除的区域一定是黑色。")
        }

        // ---- 悬浮弹幕 ----
        card(root, "悬浮弹幕（投屏时也能看到观众弹幕）") {
            switchRow("danmakuOverlay", "在屏幕底部显示观众发来的最新弹幕") { checked ->
                prefs.edit().putBoolean("danmakuOverlay", checked).apply()
                if (checked && !CastOverlay.canDraw(this@SettingsActivity)) {
                    CastOverlay.requestPermission(this@SettingsActivity)
                }
                if (!checked) CastOverlay.hideDanmaku()
            }
            hint(
                "弹幕会在屏幕底部显示约 5 秒，需要悬浮窗权限。它没有加 FLAG_SECURE，所以也会出现在投屏画面里（观看端能看到这一条）。" +
                    "下拉通知栏点「发弹幕」即可直接发送，不用切回 App。",
            )
        }

        // ---- 观看内核 ----
        card(root, "手机作为观看端时使用的内核") {
            radio(
                "viewerEngine",
                listOf(
                    "native" to "原生（低延迟，个别机型可能解不出画面）",
                    "web" to "网页兼容（用 Chrome 内核，和电脑网页端一致）",
                ),
            )
            hint("原生黑屏时选「网页兼容」，加入房间后会直接打开网页观看页。")
        }

        // ---- 权限 ----
        card(root, "权限与后台") {
            button("允许忽略电池优化（后台更稳）") {
                openBatterySettings()
            }
            button("悬浮窗权限设置") {
                CastOverlay.requestPermission(this@SettingsActivity)
            }
            button("应用系统设置（自启动/后台运行）") {
                startActivity(
                    Intent(
                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:$packageName"),
                    ),
                )
            }
        }

        val scroll = ScrollView(this).apply { addView(root) }
        setContentView(scroll)
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(
            findViewById(android.R.id.content),
        ) { _, insets ->
            val bars = insets.getInsets(androidx.core.view.WindowInsetsCompat.Type.systemBars())
            scroll.setPadding(0, bars.top, 0, bars.bottom)
            insets
        }
    }

    override fun onSupportNavigateUp(): Boolean {
        finish()
        return true
    }

    // ---------- 小工具：用代码搭出和 Web 端一致的设置项 ----------

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density + 0.5f).toInt()

    private fun card(parent: LinearLayout, title: String, build: LinearLayout.() -> Unit) {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = ContextCompat.getDrawable(this@SettingsActivity, R.drawable.bg_card)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(12) }
        }
        card.addView(
            TextView(this).apply {
                text = title
                setTextColor(ContextCompat.getColor(this@SettingsActivity, R.color.lc_text))
                textSize = 14f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
            },
        )
        card.build()
        parent.addView(card)
    }

    private fun LinearLayout.hint(text: String) {
        addView(
            TextView(this@SettingsActivity).apply {
                this.text = text
                setTextColor(ContextCompat.getColor(this@SettingsActivity, R.color.lc_text2))
                textSize = 11f
                setPadding(0, dp(4), 0, 0)
            },
        )
    }

    private fun LinearLayout.radio(
        key: String,
        options: List<Pair<String, String>>,
        onChange: ((String) -> Unit)? = null,
    ) {
        val group = RadioGroup(this@SettingsActivity).apply {
            orientation = RadioGroup.VERTICAL
            setPadding(0, dp(6), 0, 0)
        }
        val current = prefs.getString(key, null)
        options.forEachIndexed { index, (value, label) ->
            val rb = RadioButton(this@SettingsActivity).apply {
                id = View.generateViewId()
                text = label
                textSize = 13f
                setTextColor(ContextCompat.getColor(this@SettingsActivity, R.color.lc_text))
                tag = value
                isChecked = if (current != null) current == value else index == 0
            }
            group.addView(rb)
        }
        group.setOnCheckedChangeListener { g, checkedId ->
            val rb = g.findViewById<RadioButton>(checkedId) ?: return@setOnCheckedChangeListener
            val value = rb.tag as? String ?: return@setOnCheckedChangeListener
            prefs.edit().putString(key, value).apply()
            if (key in manualPresetKeys) {
                val wasCustom = prefs.getString("castPreset", "custom") == "custom"
                prefs.edit().putString("castPreset", "custom").apply()
                if (key != "castScene") CastEngine.refreshPlayoutHints()
                if (key != "castScene" && !wasCustom) {
                    recreate()
                    return@setOnCheckedChangeListener
                }
            }
            onChange?.invoke(value)
        }
        addView(group)
    }

    private fun LinearLayout.switchRow(key: String, label: String, onChange: (Boolean) -> Unit) {
        val sw = Switch(this@SettingsActivity).apply {
            text = label
            textSize = 13f
            isChecked = prefs.getBoolean(key, true)
            setOnCheckedChangeListener { _: CompoundButton, checked: Boolean -> onChange(checked) }
        }
        addView(sw, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    }

    private fun LinearLayout.button(label: String, onClick: () -> Unit) {
        addView(
            Button(this@SettingsActivity).apply {
                text = label
                isAllCaps = false
                textSize = 12f
                setOnClickListener { onClick() }
            },
        )
    }

    private fun openBatterySettings() {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        if (pm.isIgnoringBatteryOptimizations(packageName)) {
            try {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            } catch (_: Exception) {
                /* noop */
            }
            return
        }
        try {
            startActivity(
                Intent(
                    Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:$packageName"),
                ),
            )
        } catch (_: Exception) {
            try {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            } catch (_: Exception) {
                /* noop */
            }
        }
    }
}
