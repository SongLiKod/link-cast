package app.linkcast.cast

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.os.Build
import android.util.Log
import org.webrtc.audio.JavaAudioDeviceModule

/**
 * 系统声音转发（FR-NATIVE-02 / AudioPlaybackCapture，Android 10+）。
 *
 * stream-webrtc-android 的 [JavaAudioDeviceModule] 只暴露 `setAudioSource(int)`，
 * 而回放捕获必须由 `AudioRecord.Builder.setAudioPlaybackCaptureConfig()` 构造，
 * 库内没有注入点（`WebRtcAudioRecord.createAudioRecordOnMOrHigher` 是私有静态方法）。
 * 因此这里在 **录音线程进入读循环之前** 的 `onWebRtcAudioRecordStart()` 回调里
 * （该回调由 `AudioRecordThread.run()` 同步调用，先于第一次 read），
 * 把库自建的麦克风 AudioRecord 换成同采样率/声道/格式的回放捕获 AudioRecord。
 * 线程每轮都重新读 `audioRecord` 字段，换流后下一轮即读到新实例。
 *
 * 安全兜底：换流前 ADM 保持 `setMicrophoneMute(true)`，只有换流成功才解除静音；
 * 换流失败时推给对端的是静音而不是麦克风，避免未经允许采集环境声。
 */
object SystemAudioCapture {

    private const val TAG = "LinkCastAudio"

    @Volatile
    private var projection: MediaProjection? = null

    /** 本次投屏是否要求转发系统声音 */
    @Volatile
    private var requested = false

    private var adm: JavaAudioDeviceModule? = null
    private var ours: AudioRecord? = null

    val supported: Boolean
        get() = Build.VERSION.SDK_INT >= 29

    fun configure(mp: MediaProjection?, enabled: Boolean) {
        projection = mp
        requested = enabled && supported
    }

    /** 换流是否生效（用于日志与能力核对） */
    fun isCasting(): Boolean = ours != null

    fun createDeviceModule(ctx: Context): JavaAudioDeviceModule {
        val module = JavaAudioDeviceModule.builder(ctx.applicationContext)
            .setAudioRecordStateCallback(
                object : JavaAudioDeviceModule.AudioRecordStateCallback {
                    override fun onWebRtcAudioRecordStart() = swapToPlaybackCapture()
                    override fun onWebRtcAudioRecordStop() = Unit
                },
            )
            .setAudioRecordErrorCallback(
                object : JavaAudioDeviceModule.AudioRecordErrorCallback {
                    override fun onWebRtcAudioRecordInitError(message: String) {
                        Log.w(TAG, "音频初始化失败: $message")
                    }

                    override fun onWebRtcAudioRecordStartError(
                        errorCode: JavaAudioDeviceModule.AudioRecordStartErrorCode,
                        message: String,
                    ) {
                        Log.w(TAG, "音频启动失败: $message")
                    }

                    override fun onWebRtcAudioRecordError(message: String) {
                        Log.w(TAG, "音频运行错误: $message")
                    }
                },
            )
            .createAudioDeviceModule()
        adm = module
        // 默认静音：换流成功前绝不把麦克风内容推给对端
        runCatching { module.setMicrophoneMute(true) }
        return module
    }

    // ---------- 换流 ----------

    private fun swapToPlaybackCapture() {
        if (!requested || !supported) return
        val module = adm ?: return
        try {
            // WebRtcAudioRecord 的类是包私有的，只能反射取它的 android.media.AudioRecord 字段
            val inputField = JavaAudioDeviceModule::class.java.getField("audioInput")
            val wrar = inputField.get(module) ?: return
            val recordField = wrar.javaClass.getDeclaredField("audioRecord")
            recordField.isAccessible = true
            val mic = recordField.get(wrar) as? AudioRecord ?: return
            if (mic === ours) return

            val rate = mic.sampleRate
            val channels = mic.channelCount
            val format = mic.audioFormat
            if (rate <= 0 || channels <= 0 || format != AudioFormat.ENCODING_PCM_16BIT) {
                Log.w(TAG, "跳过系统声音换流（rate=$rate ch=$channels fmt=$format）")
                return
            }

            val rec = buildPlaybackRecord(rate, channels) ?: return
            rec.startRecording()
            if (rec.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                runCatching { rec.release() }
                Log.w(TAG, "回放捕获启动失败（未授予麦克风权限？）")
                return
            }

            // 先换字段再释放麦克风：读循环尚未开始，换完即读新实例
            recordField.set(wrar, rec)
            ours = rec
            runCatching { mic.stop() }
            runCatching { mic.release() }
            runCatching { module.setMicrophoneMute(false) }
            CastEngine.logPublic("系统声音已转发（${rate}Hz / ${channels}ch）")
        } catch (t: Throwable) {
            Log.w(TAG, "系统声音换流失败: $t")
            CastEngine.logPublic("系统声音换流失败，本次仅投画面")
        }
    }

    private fun buildPlaybackRecord(rate: Int, channels: Int): AudioRecord? {
        if (!supported) return null
        val proj = projection ?: run {
            Log.w(TAG, "无 MediaProjection，无法捕获系统声音")
            return null
        }
        val channelMask =
            if (channels >= 2) AudioFormat.CHANNEL_IN_STEREO else AudioFormat.CHANNEL_IN_MONO
        val encoding = AudioFormat.ENCODING_PCM_16BIT
        val minBuf = AudioRecord.getMinBufferSize(rate, channelMask, encoding)
        if (minBuf <= 0) {
            Log.w(TAG, "getMinBufferSize 失败: $minBuf")
            return null
        }
        // 读循环按 10ms 精确取数，缓冲至少留 4 个周期避免欠载
        val tenMs = rate / 100 * channels * 2
        val buffer = maxOf(minBuf * 2, tenMs * 4, 16 * 1024)

        val configBuilder = AudioPlaybackCaptureConfiguration.Builder(proj)
        var usages = 0
        for (usage in intArrayOf(
            AudioAttributes.USAGE_MEDIA,
            AudioAttributes.USAGE_GAME,
            AudioAttributes.USAGE_UNKNOWN,
        )) {
            if (runCatching { configBuilder.addMatchingUsage(usage) }.isSuccess) usages++
        }
        if (usages == 0) {
            Log.w(TAG, "AudioPlaybackCaptureConfiguration 无可用 usage")
            return null
        }

        val rec = try {
            AudioRecord.Builder()
                .setAudioPlaybackCaptureConfig(configBuilder.build())
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(encoding)
                        .setSampleRate(rate)
                        .setChannelMask(channelMask)
                        .build(),
                )
                .setBufferSizeInBytes(buffer)
                .build()
        } catch (t: Throwable) {
            Log.w(TAG, "构建回放 AudioRecord 失败: $t")
            return null
        }
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            runCatching { rec.release() }
            Log.w(TAG, "回放 AudioRecord 未初始化")
            return null
        }
        return rec
    }

    // ---------- 清理 ----------

    fun shutdown() {
        val module = adm
        val rec = ours
        if (module != null && rec != null) {
            // 只在库仍持有该实例时兜底释放；已被库释放（字段为 null）则不要重复 release
            runCatching {
                val inputField = JavaAudioDeviceModule::class.java.getField("audioInput")
                val wrar = inputField.get(module) ?: return@runCatching
                val recordField = wrar.javaClass.getDeclaredField("audioRecord")
                recordField.isAccessible = true
                if (recordField.get(wrar) === rec) {
                    runCatching { rec.stop() }
                    runCatching { rec.release() }
                    recordField.set(wrar, null)
                }
            }
        }
        ours = null
        adm = null
        projection = null
        requested = false
    }
}
