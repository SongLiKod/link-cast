package app.linkcast.cast

import android.content.Context
import org.webrtc.PeerConnectionFactory

/** WebRTC 全局初始化只允许一次（发送端/观看端共用同一进程） */
object WebRtcCore {
    @Volatile
    private var initialized = false

    @Synchronized
    fun ensure(ctx: Context) {
        if (initialized) return
        PeerConnectionFactory.initialize(
            PeerConnectionFactory.InitializationOptions.builder(ctx.applicationContext)
                .setEnableInternalTracer(false)
                .createInitializationOptions(),
        )
        initialized = true
    }
}
