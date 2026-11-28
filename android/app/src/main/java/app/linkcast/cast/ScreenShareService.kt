package app.linkcast.cast

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper

/**
 * 投屏前台服务：持有 MediaProjection 生命周期（Android 14+ 要求
 * mediaProjection 类型前台服务运行期间才能采集），并在通知上提供「停止」。
 */
class ScreenShareService : Service() {

    companion object {
        const val CHANNEL_ID = "linkcast_cast"
        const val NOTIF_ID = 42
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        createChannel()
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIF_ID, buildNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(NOTIF_ID, buildNotification())
        }

        // 通知栏「停止」
        if (intent?.action == ACTION_STOP) {
            CastEngine.stopByUser()
            stopSelf()
            return START_NOT_STICKY
        }

        val resultCode = intent?.getIntExtra("resultCode", Activity.RESULT_CANCELED) ?: Activity.RESULT_CANCELED
        @Suppress("DEPRECATION")
        val data: Intent? =
            if (Build.VERSION.SDK_INT >= 33) intent?.getParcelableExtra("data", Intent::class.java)
            else intent?.getParcelableExtra("data")
        val host = intent?.getStringExtra("host") ?: ""
        val name = intent?.getStringExtra("deviceName") ?: "Android 手机"
        val receiverUrl = intent?.getStringExtra("receiverUrl") ?: ""
        val systemAudio = intent?.getBooleanExtra("systemAudio", false) ?: false
        val roomCodeInput = intent?.getStringExtra("roomCode") ?: ""

        if (resultCode != Activity.RESULT_OK || data == null || host.isEmpty()) {
            CastEngine.listener?.onLog("服务参数缺失，停止")
            stopSelf()
            return START_NOT_STICKY
        }

        val pm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val projection = pm.getMediaProjection(resultCode, data)
        if (projection == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        projection.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                // 系统侧停止（用户点系统停止按钮/权限撤销）
                stopSelf()
            }
        }, Handler(Looper.getMainLooper()))

        CastEngine.start(applicationContext, projection, data, host, name, receiverUrl, systemAudio, roomCodeInput)
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        if (CastEngine.isRunning()) {
            CastEngine.stopByUser()
        }
        super.onDestroy()
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val channel = NotificationChannel(CHANNEL_ID, "投屏服务", NotificationManager.IMPORTANCE_LOW)
            channel.setShowBadge(false)
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(): Notification {
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, ScreenShareService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val builder = if (Build.VERSION.SDK_INT >= 26) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return builder
            .setSmallIcon(android.R.drawable.ic_menu_slideshow)
            .setContentTitle("LinkCast 正在投屏")
            .setContentText("在电脑浏览器打开接收页，输入房间码即可观看")
            .setOngoing(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .addAction(Notification.Action.Builder(null, "停止", stopIntent).build())
            .build()
    }

    private val ACTION_STOP = "app.linkcast.cast.STOP"
}
