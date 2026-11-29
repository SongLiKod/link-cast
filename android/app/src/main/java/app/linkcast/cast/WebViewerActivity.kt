package app.linkcast.cast

import android.annotation.SuppressLint
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.net.http.SslError
import android.os.Bundle
import android.view.ViewGroup
import android.webkit.SslErrorHandler
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity

/**
 * 网页内核观看（兜底方案）：
 * 直接加载 Web 接收页，用的是 Chrome 的 WebRTC 实现 —— 和电脑网页端完全同一条渲染/解码路径。
 * 当个别机型上原生观看端解不出画面时，可以点观看页右上角「🌐」走这条路绕开原生解码器。
 */
class WebViewerActivity : AppCompatActivity() {

    private var web: WebView? = null

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setBackgroundDrawable(ColorDrawable(Color.BLACK))

        val host = intent.getStringExtra(ViewerActivity.EXTRA_HOST) ?: ""
        val code = intent.getStringExtra(ViewerActivity.EXTRA_CODE)
        val token = intent.getStringExtra(ViewerActivity.EXTRA_TOKEN)
        if (host.isEmpty() || (code.isNullOrEmpty() && token.isNullOrEmpty())) {
            finish()
            return
        }
        val base = "https://$host:5173"
        val url = if (!token.isNullOrEmpty()) {
            "$base/#/j/$token"
        } else {
            "$base/#/join?code=$code"
        }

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
        }
        view.webChromeClient = WebChromeClient()
        view.webViewClient = object : WebViewClient() {
            override fun onReceivedSslError(v: WebView?, handler: SslErrorHandler?, error: SslError?) {
                // 接收页使用自签名证书
                handler?.proceed()
            }
        }
        setContentView(
            view,
            ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT),
        )
        view.loadUrl(url)

        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    if (web?.canGoBack() == true) web?.goBack() else finish()
                }
            },
        )
    }

    override fun onDestroy() {
        web?.let {
            it.stopLoading()
            it.loadUrl("about:blank")
            it.destroy()
        }
        web = null
        super.onDestroy()
    }
}
