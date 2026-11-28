package app.linkcast.cast

import android.accessibilityservice.AccessibilityService
import android.view.accessibility.AccessibilityEvent

/**
 * 被控注入服务（FR-CTRL-01/04）。
 * 本服务不消费无障碍事件，只借它的两个能力：dispatchGesture（手势注入）与
 * performGlobalAction（返回/主页）。事件流仅用于保持服务存活。
 */
class LinkCastAccessibilityService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        ControlInjector.service = this
        ControlInjector.resetSession()
        CastEngine.logPublic("无障碍被控服务已连接，可接收观看端注入")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit

    override fun onInterrupt() = Unit

    override fun onDestroy() {
        if (ControlInjector.service === this) ControlInjector.service = null
        CastEngine.logPublic("无障碍被控服务已断开")
        super.onDestroy()
    }
}
