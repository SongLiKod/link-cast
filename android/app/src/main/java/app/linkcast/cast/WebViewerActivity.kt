package app.linkcast.cast

import android.annotation.SuppressLint
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.net.Uri
import android.net.http.SslError
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.SslErrorHandler
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.FrameLayout
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat

/**
 * 网页内核观看（兜底方案）：
 * 直接加载 Web 接收页，用的是 Chrome 的 WebRTC 实现 —— 和电脑网页端完全同一条解码/渲染路径。
 *
 * 全屏支持：
 *  - 自身沉浸式（隐藏状态栏/导航栏）；
 *  - 支持网页里的 HTML5 全屏（requestFullscreen → onShowCustomView）；
 *  - 右上角「⛶」按钮可直接把页面里的 video 拉满整屏（不依赖页面自己的全屏按钮）。
 */
class WebViewerActivity : AppCompatActivity() {

    private var web: WebView? = null
    private var container: FrameLayout? = null
    private var fullscreenButton: Button? = null
    private var customView: View? = null
    private var customCallback: WebChromeClient.CustomViewCallback? = null
    /** 网页里的 <input type=file>：WebView 必须自己接管文件选择，否则点击没有任何反应 */
    private var fileChooserCallback: ValueCallback<Array<Uri>>? = null
    private val fileChooserLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val callback = fileChooserCallback ?: return@registerForActivityResult
            fileChooserCallback = null
            callback.onReceiveValue(
                WebChromeClient.FileChooserParams.parseResult(result.resultCode, result.data),
            )
        }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setBackgroundDrawable(ColorDrawable(Color.BLACK))
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val host = intent.getStringExtra(ViewerActivity.EXTRA_HOST) ?: ""
        val code = intent.getStringExtra(ViewerActivity.EXTRA_CODE)
        val token = intent.getStringExtra(ViewerActivity.EXTRA_TOKEN)
        if (host.isEmpty() || (code.isNullOrEmpty() && token.isNullOrEmpty())) {
            finish()
            return
        }
        val base = "https://$host:5173"
        val url = if (!token.isNullOrEmpty()) "$base/#/j/$token" else "$base/#/join?code=$code"

        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        container = root
        val view = WebView(this)
        web = view
        view.setBackgroundColor(Color.BLACK)
        view.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            cacheMode = WebSettings.LOAD_DEFAULT
            useWideViewPort = true
            loadWithOverviewMode = true
            allowFileAccess = true
            allowContentAccess = true
            // 缩放交给接收页自己的双指手势处理，禁止 WebView 把双指当成页面缩放
            setSupportZoom(false)
            builtInZoomControls = false
            displayZoomControls = false
            setTextZoom(100)
        }
        view.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(
                webView: WebView?,
                resultCallback: ValueCallback<Array<Uri>>?,
                fileChooserParams: WebChromeClient.FileChooserParams?,
            ): Boolean {
                fileChooserCallback?.onReceiveValue(null)
                fileChooserCallback = resultCallback
                if (fileChooserParams == null) {
                    fileChooserCallback = null
                    return false
                }
                return try {
                    fileChooserLauncher.launch(fileChooserParams.createIntent())
                    true
                } catch (e: Exception) {
                    fileChooserCallback = null
                    false
                }
            }

            override fun onShowCustomView(v: View?, callback: CustomViewCallback?) {
                if (v == null) return
                if (customView != null) {
                    callback?.onCustomViewHidden()
                    return
                }
                customView = v
                customCallback = callback
                fullscreenButton?.visibility = View.GONE
                root.addView(
                    v,
                    FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT,
                    ),
                )
                hideSystemBars()
            }

            override fun onHideCustomView() {
                val v = customView ?: return
                customView = null
                runCatching { root.removeView(v) }
                fullscreenButton?.visibility = View.VISIBLE
                customCallback?.onCustomViewHidden()
                customCallback = null
                hideSystemBars()
            }
        }
        view.webViewClient = object : WebViewClient() {
            override fun onReceivedSslError(v: WebView?, handler: SslErrorHandler?, error: SslError?) {
                // 接收页使用自签名证书
                handler?.proceed()
            }

            override fun onPageFinished(v: WebView?, url: String?) {
                super.onPageFinished(v, url)
                hideSystemBars()
            }
        }
        root.addView(
            view,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )

        // 强制全屏按钮：把页面里的 <video> 直接铺满整屏（页面自己的全屏按钮不一定生效）
        val fs = Button(this).apply {
            text = "⛶"
            textSize = 16f
            setTextColor(Color.WHITE)
            backgroundTintList = android.content.res.ColorStateList.valueOf(0x66000000)
            minWidth = 0
            minimumWidth = 0
            setPadding(dp(10), 0, dp(10), 0)
            setOnClickListener { toggleVideoFullscreen() }
        }
        fullscreenButton = fs
        root.addView(
            fs,
            FrameLayout.LayoutParams(dp(48), dp(40), Gravity.TOP or Gravity.END).apply {
                topMargin = dp(8)
                marginEnd = dp(8)
            },
        )

        setContentView(root)
        view.addJavascriptInterface(OrientationBridge(), "LinkCastAndroid")
        view.loadUrl(url)
        hideSystemBars()

        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    if (customView != null) {
                        (web?.webChromeClient)?.onHideCustomView()
                        return
                    }
                    if (web?.canGoBack() == true) web?.goBack() else finish()
                }
            },
        )
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemBars()
    }

    private fun hideSystemBars() {
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    /** 在「页面原样」和「画面铺满整屏」之间切换（保留页面右上角按钮/弹幕层） */
    private fun toggleVideoFullscreen() {
        val js = """
            (function(){
              var id='lc-fullscreen-style';
              var s=document.getElementById(id);
              if(s){
                s.remove();
                try{ window.dispatchEvent(new CustomEvent('linkcast:pseudo-fullscreen',{detail:{on:false}})); }catch(e){}
                return 'off';
              }
              s=document.createElement('style'); s.id=id;
              s.textContent=
                '.viewer-stage{position:fixed!important;left:0!important;top:0!important;'+
                'width:100vw!important;height:100vh!important;max-height:none!important;'+
                'border-radius:0!important;background:#000!important;z-index:2147483646!important}'+
                '.viewer-stage .cast-canvas{width:100%!important;height:100%!important;'+
                'min-height:0!important;aspect-ratio:auto!important;border-radius:0!important}'+
                '.viewer-stage .cast-canvas video{width:100%!important;height:100%!important;'+
                'max-height:none!important;object-fit:contain!important;background:#000!important}';
              (document.head||document.documentElement).appendChild(s);
              try{ window.dispatchEvent(new CustomEvent('linkcast:pseudo-fullscreen',{detail:{on:true}})); }catch(e){}
              return 'on';
            })()
        """.trimIndent()
        web?.evaluateJavascript(js, null)
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density + 0.5f).toInt()

    /**
     * 暴露给网页的桥：WebView 不支持 `screen.orientation.lock()`，
     * 网页上的「竖屏/横屏」按钮会退回到这里，由原生锁定 Activity 方向。
     */
    private inner class OrientationBridge {
        @android.webkit.JavascriptInterface
        fun lockOrientation(value: String) {
            runOnUiThread {
                requestedOrientation = when (value) {
                    "landscape" -> android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
                    "portrait" -> android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                    else -> android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                }
                hideSystemBars()
            }
        }

        @android.webkit.JavascriptInterface
        fun unlockOrientation() {
            runOnUiThread {
                requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                hideSystemBars()
            }
        }
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        // 横竖屏切换后保持沉浸式，全屏容器随窗口重新布局
        hideSystemBars()
    }

    override fun onDestroy() {
        fileChooserCallback?.onReceiveValue(null)
        fileChooserCallback = null
        web?.let {
            it.stopLoading()
            it.loadUrl("about:blank")
            it.destroy()
        }
        web = null
        customView = null
        super.onDestroy()
    }
}
