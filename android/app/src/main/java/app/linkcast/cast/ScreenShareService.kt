package app.linkcast.cast

import android.annotation.SuppressLint
import android.app.Activity
import android.app.DownloadManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.RemoteInput
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager

/**
 * 投屏前台服务：持有 MediaProjection 生命周期（Android 14+ 要求
 * mediaProjection 类型前台服务运行期间才能采集），并在通知上提供「停止」。
 * 同时持有 WakeLock 并尽量保持后台运行，避免视频全屏/切后台时采集中断。
 */
class ScreenShareService : Service() {

    companion object {
        const val CHANNEL_ID = "linkcast_cast"
        const val FILE_CHANNEL_ID = "linkcast_file_events"
        const val NOTIF_ID = 42
        private const val NOTIF_INTERRUPTED_ID = 43
        private const val NOTIF_FILE_REQUEST_ID = 44
        private const val NOTIF_FILE_EVENT_ID = 45
        /** 通知栏「发弹幕」直接回复的 RemoteInput key */
        private const val KEY_DANMAKU = "linkcast_danmaku_reply"
        private const val EXTRA_DEVICE_ID = "linkcast_device_id"

        /** 当前服务实例（用于把最新弹幕更新到常驻通知，作为悬浮窗不可用时的兜底） */
        @Volatile
        private var instance: ScreenShareService? = null

        @Volatile
        private var lastDanmaku = ""

        /** 收到弹幕时更新常驻通知：即使没有悬浮窗权限，下拉通知栏也能看到最新一条 */
        fun updateDanmaku(name: String, text: String) {
            lastDanmaku = if (name.isBlank()) text else "$name：$text"
            instance?.let { svc -> svc.main.post { svc.refreshNotification() } }
        }

        /** 观看端请求上传文件：高优先级通知，通知栏里可直接允许/拒绝 */
        fun notifyFileRequest(deviceId: String, deviceName: String) {
            instance?.main?.post { instance?.showFileRequest(deviceId, deviceName) }
        }

        fun notifyFileStarted(name: String, fromName: String) {
            instance?.main?.post {
                instance?.showFileEvent("正在接收文件", "「$fromName」正在发送：$name", false)
            }
        }

        fun notifyFileReceived(name: String, fromName: String) {
            instance?.main?.post {
                instance?.showFileEvent("已收到文件", "「$fromName」发送的 $name 已保存到下载目录", true)
            }
        }
    }

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    /** 注册 NetworkCallback 时会立刻回调一次 onAvailable，这不是“网络变化”，跳过 */
    private var skipFirstNetworkCallback = true
    private val main = Handler(Looper.getMainLooper())

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        createChannel()
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        CastOverlay.hide()
        unregisterNetworkCallback()
        releaseWifiLock()
        releaseWakeLock()
        // 系统回收服务/采集被停：保留房间身份，用户回来后可以重新加入原房间。
        // 用户主动「停止投屏」时 CastEngine 已经不在 running，这里不会覆盖已清除的身份。
        CastEngine.onServiceDestroyed()
        super.onDestroy()
    }

    @SuppressLint("WakelockTimeout")
    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(PowerManager::class.java)
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "LinkCast:cast").apply {
            setReferenceCounted(false)
            acquire()
        }
        CastEngine.logPublic("后台保持唤醒已启用")
    }

    private fun releaseWakeLock() {
        wakeLock?.let {
            if (it.isHeld) it.release()
        }
        wakeLock = null
    }

    /** Wi-Fi 高性能锁：息屏/后台时避免 Wi-Fi 进入省电模式导致推流断续 */
    @SuppressLint("WakelockTimeout")
    private fun acquireWifiLock() {
        if (wifiLock?.isHeld == true) return
        runCatching {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "LinkCast:wifi").apply {
                setReferenceCounted(false)
                acquire()
            }
            CastEngine.logPublic("Wi-Fi 高性能模式已启用")
        }
    }

    private fun releaseWifiLock() {
        runCatching { wifiLock?.let { if (it.isHeld) it.release() } }
        wifiLock = null
    }

    /**
     * 监听网络变化：切换 Wi-Fi/移动网络、路由器重连后，旧的 WebSocket 可能变成半开状态，
     * 这里主动让投屏引擎重连信令并重建会话，不需要用户手动刷新。
     */
    private fun registerNetworkCallback() {
        if (networkCallback != null) return
        runCatching {
            val cm = getSystemService(ConnectivityManager::class.java)
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    if (skipFirstNetworkCallback) {
                        // 注册回调时系统会立刻回调当前网络，跳过，避免刚连上信令就马上重连
                        skipFirstNetworkCallback = false
                        return
                    }
                    main.postDelayed({ if (CastEngine.isRunning()) CastEngine.onNetworkChanged() }, 1500)
                }
            }
            cm.registerDefaultNetworkCallback(cb)
            networkCallback = cb
        }
    }

    private fun unregisterNetworkCallback() {
        networkCallback?.let { cb ->
            runCatching {
                (getSystemService(ConnectivityManager::class.java)).unregisterNetworkCallback(cb)
            }
        }
        networkCallback = null
        skipFirstNetworkCallback = true
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        createChannel()
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIF_ID, buildNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(NOTIF_ID, buildNotification())
        }

        // 通知栏「允许/拒绝上传文件」
        val action = intent?.action
        if (action == ACTION_FILE_ALLOW || action == ACTION_FILE_DENY) {
            val deviceId = intent.getStringExtra(EXTRA_DEVICE_ID).orEmpty()
            if (deviceId.isNotEmpty()) {
                CastEngine.respondFileUpload(deviceId, action == ACTION_FILE_ALLOW)
            }
            getSystemService(NotificationManager::class.java).cancel(NOTIF_FILE_REQUEST_ID)
            return START_STICKY
        }

        // 系统重启服务但没有有效采集授权：提示用户重新开始，而不是静默失败
        if (intent == null) {
            CastOverlay.hide()
            unregisterNetworkCallback()
            releaseWifiLock()
            releaseWakeLock()
            notifyInterrupted()
            stopSelf()
            return START_NOT_STICKY
        }

        // 通知栏「停止」
        if (intent.action == ACTION_STOP) {
            CastOverlay.hide()
            unregisterNetworkCallback()
            releaseWifiLock()
            releaseWakeLock()
            CastEngine.stopByUser()
            stopSelf()
            return START_NOT_STICKY
        }

        // 通知栏「发弹幕」：在通知里直接输入，不必切回 App（不打断当前投屏内容）
        if (intent.action == ACTION_DANMAKU) {
            val results = RemoteInput.getResultsFromIntent(intent)
            val text = results?.getCharSequence(KEY_DANMAKU)?.toString()?.trim().orEmpty()
            if (text.isNotEmpty() && CastEngine.isRunning()) {
                CastEngine.sendDanmaku(text)
                CastEngine.logPublic("已从通知栏发送弹幕")
            }
            // 刷新通知，清空回复框
            runCatching {
                getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotification())
            }
            return START_STICKY
        }

        val resultCode = intent.getIntExtra("resultCode", Activity.RESULT_CANCELED)
        @Suppress("DEPRECATION")
        val data: Intent? =
            if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra("data", Intent::class.java)
            else intent.getParcelableExtra("data")
        val host = intent.getStringExtra("host") ?: ""
        val name = intent.getStringExtra("deviceName") ?: "Android 手机"
        val receiverUrl = intent.getStringExtra("receiverUrl") ?: ""
        val systemAudio = intent.getBooleanExtra("systemAudio", false)
        val roomCodeInput = intent.getStringExtra("roomCode") ?: ""
        // 「重新加入房间」：带上上次保存的 qrToken，信令连上后直接 room.join 回原房间
        val rejoinToken = intent.getStringExtra("rejoinToken") ?: ""

        if (resultCode != Activity.RESULT_OK || data == null || host.isEmpty()) {
            CastEngine.listener?.onLog("服务参数缺失，停止")
            CastOverlay.hide()
            unregisterNetworkCallback()
            releaseWifiLock()
            releaseWakeLock()
            stopSelf()
            return START_NOT_STICKY
        }

        val mode = intent.getStringExtra("roomMode") ?: "open"
        val password = intent.getStringExtra("roomPassword") ?: ""
        acquireWakeLock()
        acquireWifiLock()
        registerNetworkCallback()
        CastOverlay.show(this)
        CastEngine.start(
            applicationContext,
            data,
            host,
            name,
            receiverUrl,
            systemAudio,
            roomCodeInput,
            mode,
            password,
            rejoinToken,
        )
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // 用户从最近任务划掉 App 时不结束投屏服务
        CastEngine.logPublic("App 任务被移除，投屏服务继续在后台运行")
        super.onTaskRemoved(rootIntent)
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val channel = NotificationChannel(CHANNEL_ID, "投屏服务", NotificationManager.IMPORTANCE_LOW)
            channel.setShowBadge(false)
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(channel)
            val fileChannel = NotificationChannel(
                FILE_CHANNEL_ID,
                "文件传输提醒",
                NotificationManager.IMPORTANCE_HIGH,
            ).apply {
                description = "观看端请求上传文件 / 文件接收完成"
                enableVibration(true)
                setShowBadge(true)
            }
            nm.createNotificationChannel(fileChannel)
        }
    }

    private fun contentIntent(): PendingIntent = PendingIntent.getActivity(
        this,
        2,
        Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_IMMUTABLE,
    )

    /** 收到弹幕时刷新常驻通知（不需要悬浮窗权限也能在下拉通知里看到最新一条） */
    private fun refreshNotification() {
        runCatching {
            getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotification())
        }
    }

    private fun showFileRequest(deviceId: String, deviceName: String) {
        val nm = getSystemService(NotificationManager::class.java)
        val open = PendingIntent.getActivity(
            this,
            70,
            Intent(this, FilePanelActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val allow = PendingIntent.getService(
            this,
            71,
            Intent(this, ScreenShareService::class.java)
                .setAction(ACTION_FILE_ALLOW)
                .putExtra(EXTRA_DEVICE_ID, deviceId),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val deny = PendingIntent.getService(
            this,
            72,
            Intent(this, ScreenShareService::class.java)
                .setAction(ACTION_FILE_DENY)
                .putExtra(EXTRA_DEVICE_ID, deviceId),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val text = "「$deviceName」请求上传文件，允许后才能发送"
        val notification = fileNotificationBuilder()
            .setContentTitle("观看端请求上传文件")
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setContentIntent(open)
            .setCategory(Notification.CATEGORY_MESSAGE)
            .setAutoCancel(true)
            .setOnlyAlertOnce(false)
            .addAction(Notification.Action.Builder(null, "允许", allow).build())
            .addAction(Notification.Action.Builder(null, "拒绝", deny).build())
            .build()
        runCatching { nm.notify(NOTIF_FILE_REQUEST_ID, notification) }
    }

    private fun showFileEvent(title: String, text: String, received: Boolean) {
        val nm = getSystemService(NotificationManager::class.java)
        val openApp = PendingIntent.getActivity(
            this,
            73,
            Intent(this, FilePanelActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val builder = fileNotificationBuilder()
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setContentIntent(openApp)
            .setAutoCancel(true)
            .setOnlyAlertOnce(false)
        if (received) {
            val openDownloads = PendingIntent.getActivity(
                this,
                74,
                Intent(DownloadManager.ACTION_VIEW_DOWNLOADS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            builder.addAction(Notification.Action.Builder(null, "打开下载目录", openDownloads).build())
        }
        runCatching { nm.notify(NOTIF_FILE_EVENT_ID, builder.build()) }
    }

    private fun fileNotificationBuilder(): Notification.Builder {
        val builder = if (Build.VERSION.SDK_INT >= 26) {
            Notification.Builder(this, FILE_CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this).apply {
                setPriority(Notification.PRIORITY_HIGH)
                setDefaults(Notification.DEFAULT_ALL)
            }
        }
        return builder
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setColor(getColor(R.color.lc_primary))
    }

    private fun buildNotification(): Notification {
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, ScreenShareService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
        // 通知栏内联回复：直接发弹幕，不必切回 App
        val danmakuFlags = PendingIntent.FLAG_UPDATE_CURRENT or
            (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
        val danmakuPending = PendingIntent.getService(
            this,
            3,
            Intent(this, ScreenShareService::class.java).setAction(ACTION_DANMAKU),
            danmakuFlags,
        )
        val remoteInput = RemoteInput.Builder(KEY_DANMAKU)
            .setLabel("输入弹幕内容…")
            .build()
        val danmakuAction = Notification.Action.Builder(null, "发弹幕", danmakuPending)
            .addRemoteInput(remoteInput)
            .build()
        val builder = if (Build.VERSION.SDK_INT >= 26) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        val summary = if (lastDanmaku.isNotBlank()) "最新弹幕：$lastDanmaku" else "后台运行中 · 下拉可直接发弹幕，不必切回 App"
        return builder
            .setSmallIcon(android.R.drawable.ic_menu_slideshow)
            .setContentTitle("LinkCast 正在共享屏幕")
            .setContentText(summary)
            .setStyle(Notification.BigTextStyle().bigText(summary))
            .setContentIntent(contentIntent())
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .addAction(danmakuAction)
            .addAction(Notification.Action.Builder(null, "停止", stopIntent).build())
            .build()
    }

    private fun notifyInterrupted() {
        val nm = getSystemService(NotificationManager::class.java)
        val builder = if (Build.VERSION.SDK_INT >= 26) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        nm.notify(
            NOTIF_INTERRUPTED_ID,
            builder
                .setSmallIcon(android.R.drawable.ic_menu_slideshow)
                .setContentTitle("投屏已被系统中断")
                .setContentText("点击返回 App 重新开始共享")
                .setContentIntent(contentIntent())
                .setAutoCancel(true)
                .build(),
        )
    }

    private val ACTION_STOP = "app.linkcast.cast.STOP"
    private val ACTION_DANMAKU = "app.linkcast.cast.DANMAKU"
    private val ACTION_FILE_ALLOW = "app.linkcast.cast.FILE_ALLOW"
    private val ACTION_FILE_DENY = "app.linkcast.cast.FILE_DENY"
}
